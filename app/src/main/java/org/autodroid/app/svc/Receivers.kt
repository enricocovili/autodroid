package org.autodroid.app.svc

import android.app.admin.DeviceAdminReceiver
import android.app.admin.DevicePolicyManager
import android.content.*
import android.os.SystemClock
import android.os.UserHandle
import android.provider.CallLog
import android.provider.Settings
import android.provider.Telephony
import android.telephony.TelephonyManager
import android.widget.Toast
import kotlinx.coroutines.*
import org.autodroid.app.core.*
import org.autodroid.app.engine.*

/** Esegue [f] fuori dal thread principale tenendo vivo il receiver. */
private fun BroadcastReceiver.work(f: suspend () -> Unit) {
    val r = goAsync()
    Engine.bg.launch { try { withTimeoutOrNull(8_000) { f() } } catch (e: Exception) { Store.log("E", "", "${this@work.javaClass.simpleName}: ${e.message}") } finally { r.finish() } }
}

/** Avvio del telefono e aggiornamento dell'app. Le sorgenti le avvia già App.onCreate. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) {
        if (i.action != Intent.ACTION_BOOT_COMPLETED && i.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        Sources.briefWake(c); MainService.ensure(c); Sources.poke()
        if (i.action == Intent.ACTION_BOOT_COMPLETED && Boot.isNew(c)) Engine.emit("boot")
    }
}

/** Da Android 15 BOOT_COMPLETED arriva anche quando l'app riparte dopo un arresto forzato: conta solo un avvio mai visto. */
object Boot {
    private const val EARLY = 600_000L
    private fun now(c: Context) = Settings.Global.getInt(c.contentResolver, Settings.Global.BOOT_COUNT, -1)
    private fun prefs(c: Context) = c.getSharedPreferences("boot", Context.MODE_PRIVATE)
    /** [seen] = ultimo avvio già gestito, null se mai registrato; [now] = -1 se il contatore non è disponibile. */
    fun fresh(seen: Int?, now: Int, uptime: Long) = if (seen == null || now < 0) uptime < EARLY else now != seen
    /** Alla prima esecuzione, a telefono già acceso da tempo, l'avvio in corso non è una novità. */
    fun init(c: Context) { if (!prefs(c).contains("count") && SystemClock.elapsedRealtime() >= EARLY) prefs(c).edit().putInt("count", now(c)).apply() }
    fun isNew(c: Context): Boolean {
        val p = prefs(c); val n = now(c); val r = fresh(if (p.contains("count")) p.getInt("count", -1) else null, n, SystemClock.elapsedRealtime())
        p.edit().putInt("count", n).commit(); return r
    }
}

/** Comandi interni (non esportato): allarmi, notifica del servizio, widget. */
class CmdReceiver : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) {
        when (i.action) {
            ALARM -> { Sources.briefWake(c); MainService.ensure(c); work { TimeHub.run() } }
            BEACON -> { if (Beacons.onIntent == null) Sources.briefWake(c); MainService.ensure(c); work { Beacons.onIntent?.invoke(i) } }
            ROUND -> { Sources.briefWake(c); MainService.ensure(c); Rounds.ring(i.data?.schemeSpecificPart) }
            STOP_ALL -> { Engine.cancelAll(); Store.log("I", "", tr("Tutte le macro interrotte dalla notifica", "All macros stopped from the notification")) }
            TORCH -> AssistDevice.toggleTorch()
            RUN -> i.getStringExtra("id")?.let { runTrigger(c, it) }
        }
    }
    companion object {
        const val ALARM = "org.autodroid.ALARM"; const val STOP_ALL = "org.autodroid.STOP_ALL"; const val RUN = "org.autodroid.RUN"; const val BEACON = "org.autodroid.BEACON"; const val ROUND = "org.autodroid.ROUND"; const val TORCH = "org.autodroid.TORCH"
    }
}

/** Avvio esplicito dell'utente da widget, riquadro o scorciatoia: se non può partire, lo dice. */
fun runTrigger(c: Context, id: String, vars: Map<String, String> = emptyMap()) {
    val (m, n) = Sources.find(id) ?: return toast(c, tr("Questo trigger non esiste più", "This trigger no longer exists"))
    if (!Engine.active) return toast(c, tr("AutoDroid è in pausa", "AutoDroid is paused"))
    if (!m.enabled || !n.enabled) return toast(c, "${m.name}: ${tr("macro disattivata", "macro is disabled")}")
    Sources.fireNode(id, n.type, vars) { toast(c, "${m.name}: ${tr("non parte, i suoi vincoli non sono soddisfatti", "not started, its constraints are not met")}") }
}
fun toast(c: Context, s: String) { android.os.Handler(android.os.Looper.getMainLooper()).post { Toast.makeText(c.applicationContext, s, Toast.LENGTH_SHORT).show() } }

class SmsReceiver : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) {
        if (i.action != Telephony.Sms.Intents.SMS_RECEIVED_ACTION) return
        val parts = Telephony.Sms.Intents.getMessagesFromIntent(i)?.filterNotNull().orEmpty(); if (parts.isEmpty()) return
        val from = parts[0].displayOriginatingAddress.orEmpty(); val text = parts.joinToString("") { it.displayMessageBody.orEmpty() }
        Sources.briefWake(c); work { Engine.emit("sms", "sms_number" to from, "sms_name" to contactName(c, from), "sms_message" to text) }
    }
}

class CallReceiver : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) {
        if (i.action != TelephonyManager.ACTION_PHONE_STATE_CHANGED) return
        val state = i.getStringExtra(TelephonyManager.EXTRA_STATE) ?: return
        // Con il registro chiamate Android manda due avvisi, con e senza numero: si usa solo quello completo.
        @Suppress("DEPRECATION") val key = TelephonyManager.EXTRA_INCOMING_NUMBER
        if (c.checkSelfPermission(android.Manifest.permission.READ_CALL_LOG) == 0 && !i.hasExtra(key)) return
        val events = tracker.push(state, i.getStringExtra(key).orEmpty(), System.currentTimeMillis()); if (events.isEmpty()) return
        Sources.briefWake(c)
        work { for ((t, v) in events) { if (t == "call_missed" && rejected(c, v["call_since"]?.toLongOrNull() ?: 0)) continue; Engine.emit(Event(t, v - "call_since" + ("call_name" to contactName(c, v["call_number"].orEmpty())))) } }
    }
    /** Il registro distingue una chiamata persa da una rifiutata o risposta altrove. */
    private suspend fun rejected(c: Context, since: Long): Boolean {
        if (c.checkSelfPermission(android.Manifest.permission.READ_CALL_LOG) != 0) return false
        repeat(4) {
            delay(1000)
            val type = runCatching { c.contentResolver.query(CallLog.Calls.CONTENT_URI, arrayOf(CallLog.Calls.TYPE), "${CallLog.Calls.DATE} >= ?", arrayOf((since - 5000).toString()), "${CallLog.Calls.DATE} DESC")?.use { if (it.moveToFirst()) it.getInt(0) else null } }.getOrNull()
            if (type != null) return type != CallLog.Calls.MISSED_TYPE
        }
        return false
    }
    companion object { private val tracker = CallTracker() }
}

/** Amministratore del dispositivo con il solo permesso di vedere i tentativi di sblocco. */
class AdminReceiver : DeviceAdminReceiver() {
    override fun onPasswordFailed(c: Context, i: Intent, user: UserHandle) {
        val n = runCatching { c.getSystemService(DevicePolicyManager::class.java).currentFailedPasswordAttempts }.getOrDefault(1)
        Sources.briefWake(c); Engine.emit("failed_login", "failed_attempts" to n)
    }
}
