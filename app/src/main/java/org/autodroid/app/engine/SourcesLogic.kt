package org.autodroid.app.engine

import java.security.MessageDigest
import java.time.*
import java.time.temporal.ChronoUnit
import kotlin.math.*
import org.autodroid.app.core.*

// Logica pura delle sorgenti di eventi: nessun import Android, tutta coperta da test.

/** Attraversamento di una soglia tra due campioni; senza campione precedente non scatta mai. */
fun crossed(op: String, prev: Double, cur: Double, limit: Double): Boolean = when {
    prev.isNaN() || cur.isNaN() -> false
    op == "above" -> prev < limit && cur >= limit
    op == "below" -> prev > limit && cur <= limit
    else -> prev != cur
}

/** Chiama [f] solo quando il valore cambia davvero. Con [cur] null il primo campione fa da riferimento e non scatta. */
class OnChange<T : Any>(private var cur: T?, private val f: (old: T, new: T) -> Unit) {
    fun push(v: T) {
        val old: T?
        synchronized(this) { old = cur; cur = v }
        if (old != null && old != v) f(old, v)
    }
}

/** Filtro su numeri di telefono o nomi, separati da virgola. Ignora prefisso internazionale, spazi e trattini. */
fun phoneMatch(filter: String, number: String, name: String): Boolean {
    val l = filter.split(",", "\n").map { it.trim() }.filter { it.isNotEmpty() }
    return l.isEmpty() || l.any { f ->
        val a = f.filter { it.isDigit() }; val b = number.filter { it.isDigit() }
        val looksNumber = f.none { it.isLetter() } && a.isNotEmpty()
        if (looksNumber && a.length >= 7 && b.length >= 7 && number.none { it.isLetter() }) a.takeLast(9) == b.takeLast(9)
        else if (looksNumber) a == b && number.none { it.isLetter() }
        else f.equals(number.trim(), true) || (name.isNotEmpty() && name.contains(f, true))
    }
}

/** Ricostruisce il tipo di chiamata dalla sequenza degli stati del telefono. */
class CallTracker {
    private var state = "IDLE"; private var incoming = false; private var answered = false; private var number = ""; private var since = 0L
    @Synchronized fun push(s: String, num: String, now: Long): List<Pair<String, Map<String, String>>> {
        val prev = state; val out = ArrayList<Pair<String, Map<String, String>>>()
        fun add(t: String, n: String = number, extra: Map<String, String> = emptyMap()) { out += t to (mapOf("call_number" to n) + extra) }
        when (s) {
            "RINGING" -> if (prev == "IDLE") { incoming = true; answered = false; number = num; since = now; add("call_incoming") }
                else if (prev == "OFFHOOK") { state = s; add("call_incoming", num) ; state = "OFFHOOK"; return out } // avviso di chiamata: quella in corso continua
            "OFFHOOK" -> if (prev != "OFFHOOK") {
                if (prev == "IDLE") { incoming = false; number = num; add("call_outgoing") } else if (num.isNotEmpty()) number = num
                answered = true; since = now; add("call_active")
            }
            "IDLE" -> if (prev == "RINGING") add("call_missed", extra = mapOf("call_since" to since.toString()))
                else if (prev == "OFFHOOK") add("call_ended", extra = mapOf("call_duration" to ((now - since) / 1000).toString(), "call_type" to if (incoming) "incoming" else "outgoing"))
            else -> return out
        }
        state = s; return out
    }
}

/** Scossa = almeno 3 picchi oltre 1,6 g entro 900 ms. Ritorna la forza (in g) quando riconosce il gesto. */
class ShakeDetector {
    private val peaks = ArrayDeque<Pair<Long, Double>>(); private var quietUntil = 0L; private var above = false
    fun push(x: Float, y: Float, z: Float, ms: Long): Double? {
        val g = sqrt((x * x + y * y + z * z).toDouble()) / 9.81
        if (g < 1.3) above = false
        if (g < 1.6 || ms < quietUntil) return null
        if (above) { if (peaks.isNotEmpty() && g > peaks.last().second) peaks[peaks.size - 1] = peaks.last().first to g; return null }
        above = true; peaks.addLast(ms to g)
        while (peaks.isNotEmpty() && ms - peaks.first().first > 900) peaks.removeFirst()
        if (peaks.size < 3) return null
        val f = peaks.sumOf { it.second } / peaks.size; peaks.clear(); quietUntil = ms + 1000; return f
    }
}

/** Passi del giorno a partire dal contatore hardware, che si azzera al riavvio del telefono. */
data class StepDay(val day: Long, val counter: Long, val today: Long) {
    fun push(day: Long, counter: Long): StepDay {
        val delta = if (counter >= this.counter) counter - this.counter else counter
        return if (day == this.day) StepDay(day, counter, today + delta) else StepDay(day, counter, delta)
    }
    override fun toString() = "$day,$counter,$today"
    companion object { fun parse(s: String) = s.split(",").mapNotNull { it.toLongOrNull() }.takeIf { it.size == 3 }?.let { StepDay(it[0], it[1], it[2]) } }
}

/** Dentro o fuori dall'area, con margine per non oscillare sul bordo. Posizione troppo imprecisa = stato invariato. */
fun insideFence(was: Boolean?, distance: Double, accuracy: Double, radius: Double): Boolean? = when {
    accuracy > max(radius * 2, 300.0) -> was
    distance <= radius -> true
    distance - min(accuracy, radius) > radius * 1.1 + 20 -> false
    else -> was
}

/** Luogo nel formato "lat,lon" (accetta anche testo attorno, raggio o separatore ';'). */
fun parsePlace(s: String): Pair<Double, Double>? {
    val n = Regex("""-?\d+(?:\.\d+)?""").findAll(s).map { it.value.toDouble() }.take(2).toList()
    return if (n.size == 2 && n[0] in -90.0..90.0 && n[1] in -180.0..180.0) n[0] to n[1] else null
}

/** Raggio facoltativo in metri, terzo numero di "lat,lon,raggio". */
fun placeRadius(s: String): Double? = s.split(",", ";").getOrNull(2)?.trim()?.toDoubleOrNull()?.takeIf { it > 0 }

/** Prossimo scatto di un trigger a tempo. [p] legge i parametri, [here] fornisce la posizione per alba e tramonto. */
fun nextTime(type: String, p: (String) -> String, now: ZonedDateTime, here: () -> Pair<Double, Double>?): ZonedDateTime? = when (type) {
    "time" -> Schedule.daily(now, Schedule.time(p("time")), Schedule.days(p("days")))
    "month_day" -> p("day").trim().toDoubleOrNull()?.toInt()?.takeIf { it in 0..31 }?.let { Schedule.monthly(now, Schedule.time(p("time")), it) }
    "cron" -> Schedule.cron(now, p("cron"))
    "interval" -> intervalMs(p)?.let { now.plus(it, ChronoUnit.MILLIS) }
    "sun" -> (parsePlace(p("place")) ?: here())?.let { (la, lo) ->
        val days = Schedule.days(p("days")); val off = p("offset").trim().toDoubleOrNull()?.toLong() ?: 0
        var t = now; var r: ZonedDateTime? = null
        for (i in 0 until 370) { r = Schedule.nextSun(t, la, lo, p("event") != "set", off) ?: break; if (days.isEmpty() || r.dayOfWeek.value in days) break; t = r }
        r
    }
    else -> null
}
fun intervalMs(p: (String) -> String): Long? {
    val n = p("every").trim().toDoubleOrNull()?.takeIf { it > 0 && it < 1e7 } ?: return null
    return (n * when (p("unit")) { "s" -> 1000; "h" -> 3_600_000; else -> 60_000 }).toLong().coerceAtLeast(1000)
}

/** I nomi del testo magico ammettono solo lettere ASCII, cifre e trattino basso. */
fun magicKey(s: String) = s.map { if (it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9') it else '_' }.joinToString("").take(64)

/** Confronto a tempo costante, senza rivelare neppure la lunghezza. Un valore atteso vuoto non corrisponde mai. */
fun secretEquals(expected: String, given: String): Boolean {
    fun h(s: String) = MessageDigest.getInstance("SHA-256").digest(s.toByteArray())
    return MessageDigest.isEqual(h(expected), h(given)) && expected.isNotEmpty()
}

/** Contenuto di un record NDEF: testo ('T') o indirizzo ('U'). */
fun ndefRecord(type: String, payload: ByteArray): String = when {
    payload.isEmpty() -> ""
    type == "T" -> { val h = payload[0].toInt(); val start = 1 + (h and 0x3f); if (start > payload.size) "" else String(payload, start, payload.size - start, if (h and 0x80 != 0) Charsets.UTF_16 else Charsets.UTF_8) }
    type == "U" -> listOf("", "http://www.", "https://www.", "http://", "https://", "tel:", "mailto:").getOrElse(payload[0].toInt()) { "" } + String(payload, 1, payload.size - 1)
    else -> String(payload)
}

class LogLine(val ts: String, val pid: String, val level: String, val tag: String, val msg: String)
private val logRx = Regex("""^\s*(\d+\.\d+)\s+(\d+)\s+\d+\s+([VDIWEFA])\s+(.*?)\s*: (.*)$""")
/** Riga di `logcat -v epoch`. */
fun parseLogLine(l: String): LogLine? = logRx.find(l)?.groupValues?.let { LogLine(it[1], it[2], it[3], it[4], it[5]) }

/** Attesa crescente tra i tentativi di riconnessione: 2, 4, 8 … 300 secondi. */
fun backoffMs(attempt: Int): Long = min(300_000L, 2000L shl attempt.coerceIn(0, 8))
