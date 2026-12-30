package org.autodroid.app.engine

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.*
import android.database.Cursor
import android.os.Build
import android.provider.CalendarContract.Instances
import java.time.*
import kotlinx.coroutines.*
import org.autodroid.app.core.*
import org.autodroid.app.svc.CmdReceiver

private const val LATE_MS = 5 * 60_000L // un allarme perso si recupera solo entro 5 minuti

fun timeSource() = Source("Orario", "time", "month_day", "interval", "cron", "sun", "calendar", "stopwatch", key = ::byParams) { TimeHub.attach(this); onStop { TimeHub.detach(this) } }

/**
 * Tiene un piano "trigger → prossimo scatto" salvato su disco e un solo allarme di sistema, per il più vicino.
 * Allarme, avvio del processo e cambio d'ora passano tutti da [run], che è serializzata: nessuno scatto doppio.
 */
object TimeHub {
    private class Plan(val key: String, val at: Long, val last: Long) {
        override fun toString() = "$at|$last|$key"
        companion object { fun parse(s: String?) = s?.split("|", limit = 3)?.takeIf { it.size == 3 }?.let { Plan(it[2], it[0].toLongOrNull() ?: 0, it[1].toLongOrNull() ?: 0) } }
    }
    private var live: Live? = null
    /** Un cronometro può mancare di pochi secondi al traguardo, meno del preavviso minimo di un allarme: si attende anche nel processo. */
    private var soon: Job? = null
    private val tickers = HashMap<String, Job>(); private val tickAt = HashMap<String, Long>()
    private fun prefs(c: Context) = c.getSharedPreferences("alarms", Context.MODE_PRIVATE)

    @Synchronized fun attach(l: Live) {
        live = l; run()
        l.receiver(Intent.ACTION_TIME_CHANGED, Intent.ACTION_TIMEZONE_CHANGED) { l.scope.launch { replan(null) } }
        if (l.of("calendar").isNotEmpty()) l.observe(android.provider.CalendarContract.CONTENT_URI, descendants = true) { l.scope.launch { delay(2000); replan("calendar") } }
    }
    @Synchronized fun detach(l: Live) { if (live !== l) return; tickers.values.forEach { it.cancel() }; tickers.clear(); soon?.cancel(); live = null; arm(l.c, null) }

    /** Dopo un cambio d'ora o di fuso si ricalcola tutto; [last] evita di ripetere uno scatto appena avvenuto. */
    @Synchronized private fun replan(type: String?) {
        val l = live ?: return; val p = prefs(l.c); val now = System.currentTimeMillis(); val e = p.edit()
        for (x in l.acts) if (type == null || x.n.type == type) Plan.parse(p.getString(x.id, null))?.let { old ->
            if (old.at !in (now - LATE_MS)..now) e.putString(x.id, Plan("", 0, if (old.last in (now - 86_400_000)..(now + 600_000)) old.last else 0).toString())
        }
        e.commit(); run()
    }

    private fun keyOf(x: Act) = x.n.type + x.def.fields.joinToString("") { "\u0001" + x.a[it.key] }.hashCode()

    @Synchronized fun run() {
        val l = live ?: return; val p = prefs(l.c); val e = p.edit(); val now = System.currentTimeMillis(); var next = Long.MAX_VALUE
        val ids = l.acts.map { it.id }.toSet()
        p.all.keys.filter { it !in ids }.forEach { e.remove(it) }
        tickAt.keys.retainAll(ids); (tickers.keys - ids).forEach { tickers.remove(it)?.cancel() }
        for (x in l.acts) try {
            val short = if (x.n.type == "interval") intervalMs { x.a[it] }?.takeIf { it < 60_000 } else null
            if (short != null) { if (x.id !in tickers) tickers[x.id] = ticker(l, x, short); continue }
            val key = keyOf(x); var plan = Plan.parse(p.getString(x.id, null))
            if (plan != null && plan.key == key && plan.at <= now + 500) {
                // In risparmio energetico Android ritarda gli allarmi: un intervallo scatta comunque una volta, un orario ormai passato no ma si segnala.
                val late = now - plan.at
                if (late <= LATE_MS || x.n.type == "interval" || x.n.type == "stopwatch") { fire(l, x, plan.at); plan = Plan(key, 0, if (late <= LATE_MS) plan.at else now) }
                else { Store.log("E", x.macro?.name ?: "", "${x.def.label}: ${tr("saltato, Android lo ha consegnato con ${late / 60_000} minuti di ritardo", "skipped, Android delivered it ${late / 60_000} minutes late")}"); plan = Plan(key, 0, 0) }
                plan = plan(l, x, key, now, plan.last)
            } else if (plan == null || plan.key != key || plan.at - now > 0 && x.n.type in setOf("calendar", "stopwatch")) plan = plan(l, x, key, now, plan?.last ?: 0)
            e.putString(x.id, plan.toString()); next = minOf(next, plan.at)
        } catch (ex: Exception) { Store.log("E", x.macro?.name ?: "", "${x.def.label}: ${ex.message}") }
        e.commit(); arm(l.c, next.takeIf { it != Long.MAX_VALUE })
        soon?.cancel(); soon = if (next - now < 60_000 && l.of("stopwatch").isNotEmpty()) l.scope.launch { delay(next - now); run() } else null
    }

    /** Sotto il minuto Android non garantisce gli allarmi: si conta nel processo, conservando il passo tra un riavvio e l'altro della sorgente. */
    private fun ticker(l: Live, x: Act, ms: Long): Job {
        fun now() = android.os.SystemClock.elapsedRealtime()
        var at = tickAt[x.id]?.takeIf { it - now() in 0..ms } ?: (now() + ms); tickAt[x.id] = at
        return l.scope.launch { while (true) { delay(at - now()); l.fire(x); at = maxOf(at + ms, now()); synchronized(TimeHub) { if (isActive) tickAt[x.id] = at } } }
    }
    /** Nessun trigger a tempo attivo: i piani vecchi non devono scattare quando una macro viene riattivata. */
    @Synchronized fun forget(c: Context) { if (live == null) { tickAt.clear(); prefs(c).let { if (it.all.isNotEmpty()) it.edit().clear().apply() } } }

    private fun plan(l: Live, x: Act, key: String, now: Long, last: Long): Plan {
        val from = Instant.ofEpochMilli(maxOf(now, if (x.n.type == "sun" && last > 0) last + 1_800_000 else last)).atZone(ZoneId.systemDefault())
        val at = if (x.n.type == "calendar") CalendarQuery.next(l.c, x, from.toInstant().toEpochMilli()) else if (x.n.type == "stopwatch") Stopwatches.next(x, now) else {
            // Gli intervalli mantengono il passo anche se l'allarme arriva in ritardo.
            val step = if (x.n.type == "interval") intervalMs { x.a[it] } else null
            if (step != null && last in 1..now && now - last < step) last + step
            else nextTime(x.n.type, { x.a[it] }, from) { lastLocation(l.c)?.let { it.latitude to it.longitude } }?.toInstant()?.toEpochMilli()
                ?: run { Store.log("E", x.macro?.name ?: "", "${x.def.label}: ${if (x.n.type == "sun") tr("indica un luogo o concedi la posizione", "set a place or grant location access") else tr("orario non valido", "invalid schedule")}"); null }
        }
        // Nessuno scatto calcolabile: si riprova tra 6 ore senza far partire la macro (chiave vuota).
        return if (at != null) Plan(key, at, last) else Plan("", now + 6 * 3_600_000, last)
    }

    private fun fire(l: Live, x: Act, at: Long) { when (x.n.type) {
        "calendar" -> CalendarQuery.at(l.c, x, at).forEach { l.fire(x, it) }
        "stopwatch" -> Stopwatches.reached(x)?.let { l.fire(x, it) }
        else -> l.fire(x)
    } }

    private fun arm(c: Context, at: Long?) {
        val am = c.getSystemService(AlarmManager::class.java)
        val pi = PendingIntent.getBroadcast(c, 1, Intent(c, CmdReceiver::class.java).setAction(CmdReceiver.ALARM), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        if (at == null) return am.cancel(pi)
        val exact = Build.VERSION.SDK_INT < 31 || am.canScheduleExactAlarms()
        try { if (exact) am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi) else am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi) }
        catch (e: SecurityException) { am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi) }
    }
}

private object CalendarQuery {
    private val cols = arrayOf(Instances.TITLE, Instances.DESCRIPTION, Instances.EVENT_LOCATION, Instances.BEGIN, Instances.END, Instances.CALENDAR_DISPLAY_NAME, Instances.ALL_DAY)
    private class Ev(val at: Long, val vars: Map<String, String>)

    private fun query(c: Context, x: Act, from: Long, to: Long): List<Ev> {
        val before = (x.a.num("before") * 60_000).toLong(); val end = x.a.raw("event") == "end"; val out = ArrayList<Ev>()
        val u = Instances.CONTENT_URI.buildUpon().also { ContentUris.appendId(it, from + before - 86_400_000); ContentUris.appendId(it, to + before + 86_400_000) }.build()
        c.contentResolver.query(u, cols, null, null, null)?.use { q ->
            fun s(i: Int) = q.getString(i).orEmpty()
            while (q.moveToNext()) {
                val all = q.getInt(6) == 1; if (all && !x.a.bool("allday")) continue
                // Gli eventi di un giorno intero sono salvati in UTC: si riportano alla mezzanotte locale.
                fun t(i: Int) = q.getLong(i).let { v -> if (all) Instant.ofEpochMilli(v).atZone(ZoneOffset.UTC).toLocalDate().atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli() else v }
                val at = t(if (end) 4 else 3) - before
                if (at !in from..to || !textMatch(x.a.raw("mode"), s(0), x.a["text"]) || !textMatch("contains", s(5), x.a["calendar"])) continue
                fun show(v: Long) = Instant.ofEpochMilli(v).atZone(ZoneId.systemDefault()).toLocalDateTime().toString().replace('T', ' ')
                out += Ev(at, mapOf("calendar_title" to s(0), "calendar_description" to s(1), "calendar_location" to s(2), "calendar_start" to show(t(3)), "calendar_end" to show(t(4)), "calendar_name" to s(5)))
            }
        }
        return out
    }
    fun at(c: Context, x: Act, at: Long) = query(c, x, at, at).map { it.vars }
    /** Prossimo evento entro 30 giorni; oltre, l'osservatore del calendario e il ricontrollo periodico bastano. */
    fun next(c: Context, x: Act, now: Long): Long? = query(c, x, now + 1, now + 30L * 86_400_000).minOfOrNull { it.at }
}
