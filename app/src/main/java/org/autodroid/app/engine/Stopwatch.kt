package org.autodroid.app.engine

import android.content.Context
import android.os.SystemClock
import android.provider.Settings
import org.autodroid.app.core.*
import org.autodroid.app.engine.Kit.action
import org.autodroid.app.engine.Kit.constraint
import org.autodroid.app.engine.Kit.required
import org.autodroid.app.engine.Kit.warn

/** I tre orologi del telefono: [mono] non dipende dall'ora impostata ma riparte da zero a ogni accensione, contata da [boot] (-1 = contatore non disponibile). */
class Clocks(val mono: Long, val wall: Long, val boot: Int)

/**
 * Cronometro: [acc] millisecondi già contati e, se [running], l'istante dell'ultima ripresa su entrambi gli orologi.
 * Finché il telefono resta acceso conta solo [mono]; l'ora di sistema serve soltanto a misurare il tempo passato durante un riavvio.
 */
data class Watch(val acc: Long = 0, val running: Boolean = false, val mono: Long = 0, val wall: Long = 0, val boot: Int = 0) {
    fun sameBoot(c: Clocks) = c.mono >= mono && (c.boot == boot || c.boot < 0 || boot < 0)
    fun elapsed(c: Clocks): Long = if (!running) acc else acc + if (sameBoot(c)) c.mono - mono else (c.wall - wall).coerceAtLeast(0)
    /** Sposta il riferimento ad adesso: un cambio dell'ora fatto prima di un riavvio non falserà il conteggio. */
    fun anchored(c: Clocks) = if (running) Watch(elapsed(c), true, c.mono, c.wall, c.boot) else this
    fun resume(c: Clocks) = if (running) this else Watch(acc, true, c.mono, c.wall, c.boot)
    fun pause(c: Clocks) = if (running) Watch(elapsed(c)) else this
    /** Millisecondi che mancano a [target]: null se è fermo, zero o meno se il tempo è già stato raggiunto. */
    fun left(target: Long, c: Clocks): Long? = if (running) target - elapsed(c) else null

    override fun toString() = "$acc|$running|$mono|$wall|$boot"
    companion object {
        fun parse(s: String?): Watch? = s?.split("|")?.takeIf { it.size == 5 }?.let { p -> Watch(p[0].toLongOrNull() ?: return null, p[1] == "true", p[2].toLongOrNull() ?: return null, p[3].toLongOrNull() ?: return null, p[4].toIntOrNull() ?: return null) }
        /** Effetto di un comando; [w] null = cronometro mai avviato o azzerato. */
        fun apply(op: String, w: Watch?, c: Clocks): Watch? = when (op) {
            "start" -> (w ?: Watch()).resume(c)
            "pause" -> w?.pause(c)
            "resume" -> w?.resume(c)
            "reset" -> null
            "restart" -> Watch().resume(c)
            else -> fail(tr("Comando sconosciuto", "Unknown command") + ": $op")
        }
    }
}

fun stopwatchMs(value: Double, unit: String): Long? = value.takeIf { it > 0 && it < 1e9 }?.let { (it * when (unit) { "h" -> 3_600_000; "min" -> 60_000; else -> 1000 }).toLong() }

/** Cronometri salvati su disco per nome, senza distinguere maiuscole e minuscole. */
object Stopwatches {
    private val c get() = Kit.ctx
    private fun prefs() = c.getSharedPreferences("stopwatches", Context.MODE_PRIVATE)
    private fun clocks() = Clocks(SystemClock.elapsedRealtime(), System.currentTimeMillis(), Settings.Global.getInt(c.contentResolver, Settings.Global.BOOT_COUNT, -1))
    private fun key(name: String) = name.trim().lowercase()

    @Synchronized fun get(name: String): Watch? {
        val w = Watch.parse(prefs().getString("w_" + key(name), null)) ?: return null; val c = clocks()
        // Alla prima lettura dopo un riavvio si torna subito a contare con l'orologio che non dipende dall'ora impostata.
        return if (w.running && !w.sameBoot(c)) w.anchored(c).also { prefs().edit().putString("w_" + key(name), it.toString()).apply() } else w
    }
    fun elapsed(name: String): Long = get(name)?.elapsed(clocks()) ?: 0

    fun command(name: String, op: String) {
        TimeHub.run() // un traguardo già raggiunto ma in attesa dell'allarme non va perso
        synchronized(this) {
            val old = get(name); val new = Watch.apply(op, old, clocks()); val e = prefs().edit()
            if (new == null) e.remove("w_" + key(name)) else e.putString("w_" + key(name), new.toString())
            // Ripartendo da zero ogni traguardo torna valido.
            if (op == "reset" || op == "restart") e.remove("done_" + key(name))
            e.commit()
        }
        TimeHub.run()
    }

    private fun target(x: Act) = stopwatchMs(x.a.num("value"), x.a.raw("unit"))
    private fun mark(x: Act) = "${x.id}@${target(x)}"
    private fun done(name: String): Set<String> = prefs().getStringSet("done_" + key(name), null).orEmpty()

    /** Ora prevista per il traguardo del trigger, null se il cronometro è fermo o il traguardo è già passato. */
    @Synchronized fun next(x: Act, now: Long): Long? {
        val name = x.a["name"]; val c = clocks(); val w = get(name)?.anchored(c) ?: return null
        if (w.running) prefs().edit().putString("w_" + key(name), w.toString()).apply()
        val t = target(x) ?: fail(tr("tempo non valido", "invalid time"))
        return w.left(t, c)?.takeIf { it > 0 && mark(x) !in done(name) }?.let { now + it }
    }
    /** Alla sveglia: i valori per la macro se il traguardo è davvero raggiunto, una volta sola per ogni conteggio. */
    @Synchronized fun reached(x: Act): Map<String, String>? {
        val name = x.a["name"]; val left = get(name)?.left(target(x) ?: return null, clocks()) ?: return null
        if (left > 500 || mark(x) in done(name)) return null
        prefs().edit().putStringSet("done_" + key(name), done(name) + mark(x)).commit()
        val s = elapsed(name) / 1000
        return mapOf("stopwatch_name" to name.trim(), "stopwatch_secs" to maxOf(s, target(x)!! / 1000).toString(), "stopwatch_time" to hms(maxOf(s, target(x)!! / 1000)))
    }
}

private val nameField get() = text("name", "Nome del cronometro", "Stopwatch name", "timer")
private fun unit(showIf: Pair<String, Set<String>>? = null) = choice("unit", "Unità", "Unit", "min|Minuti|Minutes", "s|Secondi|Seconds", "h|Ore|Hours", showIf = showIf)

internal fun stopwatchTriggers() =
    trig("stopwatch", Cat.TIME, "Cronometro", "Stopwatch", nameField, numb("value", "Quando raggiunge", "When it reaches", "5"), unit(), gives = "stopwatch_name stopwatch_time stopwatch_secs") { a, e -> e["trigger_id"] == a.node.id }

internal fun stopwatchActions() =
    action("stopwatch_set", Cat.TIME, "Cronometro", "Stopwatch", nameField, choice("op", "Comando", "Command", "start|Avvia|Start", "pause|Metti in pausa|Pause", "resume|Riprendi|Resume", "reset|Azzera e ferma|Reset and stop", "restart|Azzera e avvia|Reset and start")) { a ->
        val name = a.required("name"); val op = a["op"]
        if (Stopwatches.get(name) == null) when (op) {
            "resume" -> fail(tr("Il cronometro «$name» non è mai stato avviato", "The stopwatch “$name” was never started"))
            "pause" -> a.warn(tr("il cronometro «$name» non è avviato", "the stopwatch “$name” is not started"))
        }
        Stopwatches.command(name, op)
    }

internal fun stopwatchConstraints() {
    val time = "is" to setOf("least", "less")
    constraint("stopwatch", Cat.TIME, "Cronometro", "Stopwatch", nameField, choice("is", "Condizione", "Condition", "running|In funzione|Running", "paused|In pausa|Paused", "zero|Azzerato|Reset", "least|Segna almeno|Shows at least", "less|Segna meno di|Shows less than"),
        numb("value", "Tempo", "Time", "5", showIf = time), unit(time)) { a ->
        val name = a.required("name"); val w = Stopwatches.get(name)
        fun reached() = Stopwatches.elapsed(name) >= (stopwatchMs(a.num("value"), a["unit"]) ?: fail(tr("Tempo non valido", "Invalid time")))
        when (a["is"]) { "running" -> w?.running == true; "paused" -> w?.running == false; "zero" -> w == null; "least" -> reached(); else -> !reached() }
    }
}

/** Nessuna sorgente propria: il trigger usa gli allarmi di [TimeHub], vedi [timeSource]. */
internal fun stopwatchSources(): List<Source> = emptyList()
