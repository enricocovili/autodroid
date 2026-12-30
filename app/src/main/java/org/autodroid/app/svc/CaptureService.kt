package org.autodroid.app.svc

import android.app.*
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import kotlinx.coroutines.*
import org.autodroid.app.R
import org.autodroid.app.core.*
import org.autodroid.app.engine.*
import org.autodroid.app.ui.MainActivity

/** Registrazione audio o video in corso, sempre con una notifica e il pulsante per fermarla. La avvia solo CaptureActivity mentre è visibile. */
class CaptureService : Service() {
    private val scope = MainScope(); private var active: Take? = null; private var since: Long? = null
    override fun onBind(i: Intent?) = null

    override fun onStartCommand(i: Intent?, f: Int, id: Int): Int {
        if (i?.action == STOP) { val t = active; if (t == null) stopSelf(id) else t.ask(Why.USER); return START_NOT_STICKY }
        // Da Android 14 anche una notifica permanente si può scorrere via: finché si registra deve restare visibile.
        if (i?.action == SHOW) { val t = active; if (t == null) stopSelf(id) else getSystemService(NotificationManager::class.java).notify(ID, notification(t)); return START_NOT_STICKY }
        val t = Captures.current?.takeIf { it.id == i?.getStringExtra("id") }
        if (t != null && t === active) return START_NOT_STICKY
        // Chi avvia un servizio in primo piano deve comunque ricevere startForeground, anche se nel frattempo ha rinunciato.
        val refused = foreground(t, i?.getIntExtra("types", 0) ?: 0)
        if (t == null || !t.accept()) { if (active == null) { ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE); stopSelf(id) }; return START_NOT_STICKY }
        if (refused != null) { t.finish(End(null, Why.ERROR, refused)); stopSelf(id); return START_NOT_STICKY }
        active = t
        scope.launch {
            val e = try { record(t) } catch (e: Throwable) { End(null, Why.ERROR, e.message ?: e.javaClass.simpleName) }
            // Prima si libera la notifica, poi si annuncia la fine: una nuova registrazione può partire subito dopo.
            active = null; since = null; ServiceCompat.stopForeground(this@CaptureService, ServiceCompat.STOP_FOREGROUND_REMOVE); t.finish(e); report(t, e); stopSelf(id)
        }
        return START_NOT_STICKY
    }
    /** Il lavoro non si annulla: deve chiudere il file. */
    override fun onDestroy() { active?.ask(Why.SYSTEM); super.onDestroy() }

    private fun foreground(t: Take?, types: Int): String? = try { ServiceCompat.startForeground(this, ID, notification(t), if (Build.VERSION.SDK_INT >= 30) types else 0); null }
        // ForegroundServiceStartNotAllowedException (Android 12+) deriva da IllegalStateException.
        catch (e: IllegalStateException) { refusal(e) } catch (e: SecurityException) { refusal(e) }
    private fun refusal(e: Exception) = tr("Android ha rifiutato l'uso di fotocamera o microfono dallo sfondo", "Android refused camera or microphone use from the background") + " (${e.javaClass.simpleName})"

    private suspend fun record(t: Take): End {
        if (t.stop.isCompleted) return End(null, t.stop.await())
        val bytes = CaptureRules.room(Saved.free()) ?: fail(CaptureRules.full())
        val wl = getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "autodroid:capture").apply { setReferenceCounted(false); acquire(t.max + 90_000) }
        var warned = false
        val silent = { if (!warned) { warned = true; Store.log("W", t.macro, "${t.kind.label}: " + tr("Android sta registrando silenzio. Il microfono è bloccato nelle impostazioni rapide oppure lo usa un'altra app", "Android is recording silence. The microphone is blocked in quick settings or used by another app")) } }
        val r = if (t.kind == Medium.VIDEO) VideoRecording(t, { t.ask(it) }, silent) else AudioRecording(t, { t.ask(it) }, silent)
        try {
            val u = Kit.io { Saved.create(t.kind) }; var keep = false
            try {
                val pfd = Kit.io { contentResolver.openFileDescriptor(u, "rw") } ?: fail(tr("Impossibile salvare il file", "Cannot save the file"))
                val why: Why; val ms: Long
                try {
                    try {
                        r.start(pfd, bytes); val t0 = SystemClock.elapsedRealtime(); t.started.complete(u.toString())
                        since = System.currentTimeMillis(); getSystemService(NotificationManager::class.java).notify(ID, notification(t))
                        withTimeoutOrNull(t.max) { t.stop.await() } ?: t.ask(Why.TIME)
                        why = t.stop.await(); ms = SystemClock.elapsedRealtime() - t0
                        // Chiudere subito dopo l'avvio lascia un file vuoto.
                        if (ms < 1_000 && why.expected) delay(1_000 - ms)
                        keep = withTimeoutOrNull(15_000) { r.stop() } ?: false
                    } finally { r.free() }
                } finally { withContext(Dispatchers.IO) { runCatching { pfd.close() } } }
                keep = keep || Kit.io { Saved.playable(u) }
                if (!keep) return End(null, why, tr("Nessun dato registrato", "Nothing was recorded") + ": ${why.label}")
                Kit.io { Saved.publish(u) } // se non riesce il file è comunque completo: non si elimina
                return End(u.toString(), why, ms = ms)
            } finally { if (!keep) Kit.io { Saved.drop(u) } }
        } finally { if (wl.isHeld) wl.release() }
    }

    /** Se la macro non sta aspettando, l'esito si legge solo nel log. */
    private fun report(t: Take, e: End) {
        if (e.uri != null) Store.log("I", t.macro, "${t.kind.label}: ${tr("salvata", "saved")}, ${CaptureRules.clock(e.ms)}, ${e.why.label}")
        else if (t.started.isCompleted && !t.wait) Store.log("E", t.macro, "${t.kind.label}: ${e.error ?: e.why.label}")
    }

    private fun notification(t: Take?): Notification {
        getSystemService(NotificationManager::class.java).createNotificationChannel(NotificationChannel(CHANNEL, tr("Registrazioni", "Recordings"), NotificationManager.IMPORTANCE_LOW).apply { setShowBadge(false) })
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        fun command(k: Int, a: String) = PendingIntent.getService(this, k, Intent(this, CaptureService::class.java).setAction(a), PendingIntent.FLAG_IMMUTABLE)
        val from = since
        return NotificationCompat.Builder(this, CHANNEL).setSmallIcon(R.drawable.ic_stat).setContentTitle((t?.kind?.label ?: "AutoDroid") + " " + tr("in corso", "in progress"))
            .setContentText(listOfNotNull(t?.macro?.ifBlank { null }, t?.let { tr("massimo", "maximum") + " ${CaptureRules.clock(it.max)}" }).joinToString(" · ")).setContentIntent(open).setOngoing(true).setSilent(true)
            .setCategory(Notification.CATEGORY_SERVICE).setVisibility(NotificationCompat.VISIBILITY_PUBLIC).setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setDeleteIntent(command(2, SHOW))
            .apply { if (from != null) setUsesChronometer(true).setWhen(from).setShowWhen(true) else setShowWhen(false) }.addAction(0, tr("Ferma", "Stop"), command(1, STOP)).build()
    }

    companion object {
        const val CHANNEL = "capture"; const val ID = 7; private const val STOP = "org.autodroid.CAPTURE_STOP"; private const val SHOW = "org.autodroid.CAPTURE_SHOW"
        /** Da chiamare con l'app visibile: è ciò che permette al servizio di usare fotocamera e microfono anche dopo. */
        internal fun start(c: Context, t: Take) {
            val types = if (Build.VERSION.SDK_INT < 30) 0 else (if (t.kind == Medium.VIDEO) ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA else 0) or (if (t.sound) ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE else 0)
            try { c.startForegroundService(Intent(c, CaptureService::class.java).putExtra("id", t.id).putExtra("types", types)) }
            catch (e: IllegalStateException) { t.finish(End(null, Why.ERROR, tr("Android ha rifiutato l'avvio della registrazione", "Android refused to start the recording"))) } catch (e: SecurityException) { t.finish(End(null, Why.ERROR, tr("Android ha rifiutato l'avvio della registrazione", "Android refused to start the recording"))) }
        }
    }
}
