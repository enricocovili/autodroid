package org.autodroid.app.engine

import android.accessibilityservice.AccessibilityService
import android.app.AlarmManager
import android.app.Notification
import android.content.Intent
import android.os.Bundle
import android.os.SystemClock
import android.provider.AlarmClock
import android.service.notification.StatusBarNotification
import android.view.accessibility.AccessibilityNodeInfo
import java.time.Instant
import java.time.ZoneId
import kotlinx.coroutines.delay
import org.autodroid.app.core.*
import org.autodroid.app.engine.Kit.action
import org.autodroid.app.engine.Kit.ctx
import org.autodroid.app.engine.Kit.launch
import org.autodroid.app.engine.Kit.need
import org.autodroid.app.engine.Kit.poll
import org.autodroid.app.engine.Kit.save
import org.autodroid.app.engine.Kit.sys
import org.autodroid.app.svc.A11yService

/** Significato dei pulsanti nelle notifiche dell'orologio. Senza Android: provato in JVM. */
object ClockKeys {
    enum class Key { STOP, PAUSE, RESUME, ADD }
    private val words = listOf(
        Key.ADD to listOf("add", "aggiungi", "+"), Key.PAUSE to listOf("pause", "pausa", "metti in pausa", "sospendi"), Key.RESUME to listOf("resume", "start", "continue", "riprendi", "avvia", "continua"),
        Key.STOP to listOf("reset", "stop", "cancel", "delete", "dismiss", "azzera", "reimposta", "ripristina", "interrompi", "ferma", "annulla", "elimina", "ignora"))
    private val others = listOf("lap", "snooze", "giro", "parziale", "posticipa", "ritarda")
    /** Le maiuscole più probabili per un nome detto a voce. */
    fun spellings(s: String): List<String> = s.trim().let { t -> if (t.isEmpty()) emptyList() else listOf(t, t.lowercase().replaceFirstChar { it.uppercase() }, t.lowercase(), t.lowercase().split(" ").joinToString(" ") { w -> w.replaceFirstChar { it.uppercase() } }).distinct() }
    fun of(label: String): Key? = label.trim().lowercase().let { l -> words.firstOrNull { (_, w) -> w.any { l.startsWith(it) } }?.first }
    /** Vero solo per un timer: gli stessi pulsanti compaiono anche per sveglie e cronometro, che non vanno toccati. */
    fun isTimer(channel: String, labels: List<String>): Boolean {
        if (labels.any { l -> others.any { l.trim().lowercase().startsWith(it) } }) return false
        val c = channel.lowercase(); return labels.any { of(it) == Key.ADD } || "timer" in c && "alarm" !in c && "stopwatch" !in c
    }
    /** Il pulsante da premere adesso per arrivare a [want]. Un timer che scorre di solito va prima messo in pausa. */
    fun next(want: Key, labels: List<String>): Int? {
        fun at(k: Key) = labels.indexOfFirst { of(it) == k }.takeIf { it >= 0 }
        return at(want) ?: if (want == Key.STOP) at(Key.PAUSE) else null
    }
}

/** Un timer avviato. [title] è vuoto se l'orologio non lo comunica: succede ai timer in pausa. */
class RunningTimer(val title: String, val left: Long?, val paused: Boolean)

/**
 * Timer dell'app Orologio. Android permette alle app di avviarli, non di fermare quelli in corso: si usano i pulsanti della loro notifica.
 * Con più timer la notifica ne ha uno solo, che li azzera tutti: per sceglierne uno serve la schermata dell'orologio.
 * Si dichiara riuscito solo ciò che l'orologio conferma.
 */
internal object Timers {
    private fun clocks() = ctx.packageManager.queryIntentActivities(Intent(AlarmClock.ACTION_SET_TIMER), 0).map { it.activityInfo.packageName }.toSet()
    private fun labels(s: StatusBarNotification) = s.notification.actions.orEmpty().map { it.title?.toString().orEmpty() }
    private fun notifs(): List<StatusBarNotification> { val p = clocks(); return Notifs.active().filter { it.packageName in p && it.notification.flags and Notification.FLAG_GROUP_SUMMARY == 0 && ClockKeys.isTimer(it.notification.channelId.orEmpty(), labels(it)) } }
    /** Da Android 17 nomi e tempi stanno in un elenco di misure, una per timer, invece che nel titolo. */
    @Suppress("DEPRECATION") private fun timers(s: StatusBarNotification): List<RunningTimer> {
        val x = s.notification.extras; val m = runCatching { x.getParcelableArrayList<Bundle>("android.metrics") }.getOrNull().orEmpty()
        if (m.isNotEmpty()) return m.map { b ->
            val v = b.getBundle("value"); val hold = v?.takeIf { it.containsKey("pausedDuration") }?.getLong("pausedDuration"); val zero = v?.takeIf { it.containsKey("zeroElapsedRealtime") }?.getLong("zeroElapsedRealtime")
            RunningTimer(if (hold != null) "" else b.getCharSequence("label")?.toString().orEmpty(), (hold ?: zero?.minus(SystemClock.elapsedRealtime()))?.div(1000), hold != null)
        }
        val paused = labels(s).any { ClockKeys.of(it) == ClockKeys.Key.RESUME }
        val left = if (!paused && x.getBoolean(Notification.EXTRA_SHOW_CHRONOMETER) && x.getBoolean(Notification.EXTRA_CHRONOMETER_COUNT_DOWN)) (s.notification.`when` - System.currentTimeMillis()) / 1000 else null
        return listOf(RunningTimer(Notifs.title(s).ifEmpty { Notifs.text(s) }, left, paused))
    }
    fun read(): List<Map<String, Any?>> = notifs().flatMap { timers(it) }.map { mapOf("title" to it.title, "paused" to it.paused, "seconds_left" to it.left?.toDouble()) }

    suspend fun press(want: ClockKeys.Key, label: String) {
        val q = label.trim(); val n = notifs(); val l = n.flatMap { timers(it) }
        if (l.isEmpty()) fail(tr("Nessun timer in corso (con la schermata dell'orologio aperta non è visibile)", "No timer is running (it is not visible while the Clock screen is open)"))
        if (q.isNotEmpty() && l.all { it.title.isNotEmpty() && !it.title.contains(q, true) }) fail(tr("Nessun timer si chiama", "No timer is called") + " «$q». " + tr("In corso", "Running") + ": " + l.joinToString { it.title })
        if (l.size == 1 || q.isEmpty() && want == ClockKeys.Key.STOP) byNotification(want, n) else onScreen(want, q)
    }

    private suspend fun byNotification(want: ClockKeys.Key, first: List<StatusBarNotification>) {
        val todo = first.map { it.key }.toMutableSet(); var pressed = 0
        // Due passaggi (pausa, poi azzera), più un margine se la notifica cambia forma nel frattempo.
        for (round in 0 until 4) {
            val now = notifs().filter { it.key in todo }; if (now.isEmpty()) break
            for (s in now) {
                val before = labels(s); val i = ClockKeys.next(want, before); if (i == null) { todo -= s.key; continue }
                Kit.send(s.notification.actions[i].actionIntent ?: silent()); pressed++
                if (!poll(2500, 100) { notifs().none { it.key == s.key && labels(it) == before } }) silent()
                if (want != ClockKeys.Key.STOP) todo -= s.key
            }
        }
        if (pressed == 0) fail(already(want))
        if (want == ClockKeys.Key.STOP && notifs().any { x -> first.any { it.key == x.key } }) fail(tr("Il timer è ancora presente", "The timer is still there"))
    }
    private fun silent(): Nothing = fail(tr("L'orologio non ha risposto", "The clock did not respond"))
    private fun already(want: ClockKeys.Key) = when (want) { ClockKeys.Key.PAUSE -> tr("Il timer è già in pausa", "The timer is already paused"); ClockKeys.Key.RESUME -> tr("Il timer sta già scorrendo", "The timer is already running"); else -> tr("La notifica del timer non ha un pulsante per fermarlo", "The timer notification has no button to stop it") }

    /** L'orologio resta davanti dopo aver eseguito: si torna dov'era l'utente, se l'accessibilità lo permette. */
    fun leave() { val a = A11yService.instance ?: return; if (a.activeRoot()?.packageName?.toString() in clocks()) a.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK) }
    private fun id(n: AccessibilityNodeInfo) = n.viewIdResourceName.orEmpty().substringAfter(":id/")
    private fun said(n: AccessibilityNodeInfo) = n.contentDescription?.toString().orEmpty()
    /** Preme i pulsanti nella schermata Timer. I timer avviati sono in cima e solo loro hanno il pulsante per azzerare. */
    private suspend fun onScreen(want: ClockKeys.Key, q: String) {
        if (A11yService.instance == null) fail(tr("Ci sono più timer: per sceglierne uno serve il servizio di accessibilità di AutoDroid. Senza, si possono solo azzerare tutti insieme", "Several timers are running: picking one needs AutoDroid's accessibility service. Without it they can only be reset all together"))
        Kit.requireUnlocked(); val p = clocks(); launch(Intent(AlarmClock.ACTION_SHOW_TIMERS))
        fun nodes(): List<AccessibilityNodeInfo> = A11yService.instance?.activeRoot()?.takeIf { it.packageName?.toString() in p }?.let { r -> Ui.walk(r).filter { it.isVisibleToUser }.toList() }.orEmpty()
        try {
            if (!poll(5000) { nodes().any { id(it) == "timer_label" } }) fail(tr("La schermata dei timer di questo orologio non è riconosciuta", "This clock's timer screen is not recognised"))
            for (k in 0 until 12) { if (nodes().firstOrNull { it.isScrollable }?.performAction(AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD) != true) break; delay(250) }
            delay(300); val seen = nodes(); fun button(l: List<AccessibilityNodeInfo>, i: String, name: String) = l.firstOrNull { id(it) == i && said(it).endsWith(name) }
            val live = seen.filter { id(it) == "timer_label" }.map { it.text?.toString().orEmpty() to said(it) }.filter { button(seen, "reset_button", it.second) != null }
            val named = live.filter { q.isEmpty() || it.first.contains(q, true) || it.second.contains(q, true) }; val exact = named.filter { it.first.equals(q, true) || it.second.equals(q, true) }
            val hit = exact.ifEmpty { named }
            if (hit.isEmpty()) fail(tr("Nessun timer si chiama", "No timer is called") + " «$q». " + tr("In corso", "Running") + ": " + live.joinToString { it.first })
            if (q.isNotEmpty() && hit.size > 1) fail(tr("Più timer corrispondono", "Several timers match") + ": " + hit.joinToString { it.first })
            var pressed = 0
            for ((_, name) in hit) {
                val b = button(nodes(), if (want == ClockKeys.Key.STOP) "reset_button" else "play_pause_button", name) ?: silent()
                if (want != ClockKeys.Key.STOP && ClockKeys.of(said(b)) != want) continue
                val was = said(b); if (!b.performAction(AccessibilityNodeInfo.ACTION_CLICK)) silent(); pressed++
                if (!poll(2500, 100) { nodes().let { l -> l.isNotEmpty() && l.none { id(it) == id(b) && said(it) == was } } }) silent()
            }
            if (pressed == 0) fail(already(want))
        } finally { leave() }
    }
}

private fun nextAlarm(): Long? = sys<AlarmManager>().nextAlarmClock?.triggerTime
private const val DAY = 86_400_000L

internal fun clockActions() {
    val c = Cat.DEVICE; val l = setOf(Need.LISTENER)
    action("timer_control", c, "Ferma o metti in pausa un timer", "Stop or pause a timer", choice("op", "Operazione", "Operation", "cancel|Ferma e azzera|Stop and reset", "pause|Metti in pausa|Pause", "resume|Riprendi|Resume"), text("label", "Nome del timer (vuoto = tutti)", "Timer name (empty = all)"), needs = l) { a ->
        need(Need.LISTENER); Timers.press(when (a["op"]) { "pause" -> ClockKeys.Key.PAUSE; "resume" -> ClockKeys.Key.RESUME; else -> ClockKeys.Key.STOP }, a["label"])
    }
    action("timer_read", c, "Leggi i timer in corso", "Read running timers", variable(), needs = l) { a -> need(Need.LISTENER); a.save(Timers.read()) }
    action("alarm_dismiss", c, "Disattiva sveglia", "Turn off alarm", choice("which", "Quale", "Which", "next|La prossima|The next one", "time|Quella di un orario|The one at a time", "label|Quella con un'etichetta|The one with a label", "all|Tutte quelle delle prossime 24 ore|All in the next 24 hours"),
        Field("time", "Ora", "Time", FT.TIME, "07:00", showIf = "which" to setOf("time")), text("label", "Etichetta contiene", "Label contains", showIf = "which" to setOf("label")), needs = setOf(Need.OVERLAY)) { a ->
        val before = nextAlarm(); val w = a["which"]; val i = Intent(AlarmClock.ACTION_DISMISS_ALARM).putExtra(AlarmClock.EXTRA_SKIP_UI, true)
        if (before == null) fail(tr("Nessuna sveglia attiva", "No alarm is on"))
        val at = before?.let { Instant.ofEpochMilli(it).atZone(ZoneId.systemDefault()).toLocalTime() }; val t = if (w == "time") Schedule.time(a["time"]) else null
        val sure = w == "next" || w == "all" || t != null && at != null && t.hour == at.hour && t.minute == at.minute
        // L'orologio rifiuta le sveglie più lontane, ma solo con un messaggio suo: meglio un errore chiaro.
        if (sure && before - System.currentTimeMillis() > DAY) fail(tr("L'orologio permette di disattivare da fuori solo le sveglie delle prossime 24 ore: apri l'app Orologio", "The clock only lets other apps turn off alarms in the next 24 hours: open the Clock app"))
        when (w) {
            "time" -> i.putExtra(AlarmClock.EXTRA_ALARM_SEARCH_MODE, AlarmClock.ALARM_SEARCH_MODE_TIME).putExtra(AlarmClock.EXTRA_HOUR, t!!.hour).putExtra(AlarmClock.EXTRA_MINUTES, t.minute) // con EXTRA_IS_PM l'orologio rifiuta le ore oltre le 12
            "label" -> i.putExtra(AlarmClock.EXTRA_ALARM_SEARCH_MODE, AlarmClock.ALARM_SEARCH_MODE_LABEL)
            "all" -> i.putExtra(AlarmClock.EXTRA_ALARM_SEARCH_MODE, AlarmClock.ALARM_SEARCH_MODE_ALL)
            else -> i.putExtra(AlarmClock.EXTRA_ALARM_SEARCH_MODE, AlarmClock.ALARM_SEARCH_MODE_NEXT)
        }
        // Android rivela solo la prossima sveglia: se non cambia, l'orologio può non averne trovata nessuna, e non lo dice.
        // L'orologio di Google confronta l'etichetta lettera per lettera, maiuscole comprese: a voce non si possono indicare.
        val names = if (w == "label") ClockKeys.spellings(a["label"]).ifEmpty { fail(tr("Etichetta vuota", "Empty label")) } else listOf(null)
        var ok = false
        for (n in names) { launch(if (n == null) i else Intent(i).putExtra(AlarmClock.EXTRA_MESSAGE, n)); ok = poll(if (n == null) 4000 else 2000) { nextAlarm() != before }; if (ok) break }
        delay(600)
        if (ok) Timers.leave() else fail(if (sure) tr("La sveglia risulta ancora attiva: controlla nell'app Orologio", "The alarm still looks on: check in the Clock app") else tr("Non posso confermare che la sveglia sia stata disattivata: indica l'orario invece del nome, o controlla nell'app Orologio", "I cannot confirm that the alarm was turned off: give its time instead of its name, or check in the Clock app"))
    }
}
