package org.autodroid.app.svc

import android.app.*
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import org.autodroid.app.R
import org.autodroid.app.core.*
import org.autodroid.app.engine.*
import org.autodroid.app.ui.MainActivity

/** Tiene vivo il processo mentre ci sono macro attive. Gli ascoltatori stanno in [Sources]. */
class MainService : Service() {
    private val scope = MainScope()
    override fun onBind(i: Intent?) = null

    override fun onCreate() {
        super.onCreate(); running = true
        getSystemService(NotificationManager::class.java).createNotificationChannel(NotificationChannel(CHANNEL, tr("Servizio attivo", "Service running"), NotificationManager.IMPORTANCE_MIN).apply { setShowBadge(false) })
        if (!foreground()) return
        scope.launch { combine(Store.macros.map { count() }, Engine.runningIds.map { it.isNotEmpty() }) { a, b -> a to b }.distinctUntilChanged().drop(1).collect { delay(300); getSystemService(NotificationManager::class.java).notify(ID, notification()) } }
    }
    /** Ogni startForegroundService esige una chiamata a startForeground, anche se il servizio era già attivo. */
    override fun onStartCommand(i: Intent?, f: Int, id: Int): Int { if (foreground() && !needed()) stopSelf(); return START_STICKY }
    private fun foreground(): Boolean = try { ServiceCompat.startForeground(this, ID, notification(), if (Build.VERSION.SDK_INT >= 34) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else 0); warned = false; true }
        catch (e: IllegalStateException) { refused(e); stopSelf(); false } catch (e: SecurityException) { refused(e); stopSelf(); false }
    override fun onDestroy() { running = false; scope.cancel(); super.onDestroy() }

    private fun notification(): Notification {
        val n = count(); val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val b = NotificationCompat.Builder(this, CHANNEL).setSmallIcon(R.drawable.ic_stat).setContentTitle(if (n == 0 && AiSignIn.waiting) tr("Accesso in corso nel browser", "Signing in with the browser") else if (n == 1) tr("1 macro attiva", "1 active macro") else tr("$n macro attive", "$n active macros")).setContentIntent(open).setOngoing(true).setShowWhen(false).setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_MIN).setCategory(Notification.CATEGORY_SERVICE).setVisibility(NotificationCompat.VISIBILITY_SECRET)
        val stop = PendingIntent.getBroadcast(this, 2, Intent(this, CmdReceiver::class.java).setAction(CmdReceiver.STOP_ALL), PendingIntent.FLAG_IMMUTABLE)
        return b.addAction(0, tr("Interrompi tutto", "Stop all"), stop).build()
    }

    companion object {
        const val CHANNEL = "service"; const val ID = 1
        @Volatile var running = false; private set
        @Volatile private var warned = false
        private fun count() = Store.macros.value.count { it.enabled }
        /** Durante un accesso il processo deve restare vivo: il browser torna a un indirizzo servito da qui. */
        private fun needed() = Engine.active && count() > 0 || AiSignIn.waiting
        /** All'avvio del telefono il primo tentativo può fallire e il secondo riuscire: si avvisa solo se dopo un minuto il servizio manca ancora. */
        private fun refused(e: Exception) { if (!warned) { warned = true; Engine.bg.launch { delay(60_000); if (running || !needed()) warned = false else Store.log("E", "", tr("Android ha rifiutato l'avvio in background: apri AutoDroid una volta ed escludila dal risparmio batteria", "Android refused the background start: open AutoDroid once and exempt it from battery optimisation") + " (${e.javaClass.simpleName})") } } }

        /** Avvia o ferma il servizio secondo necessità. Dal background Android può rifiutare: si riprova alla prossima occasione. */
        fun ensure(c: Context) {
            val need = needed(); if (need == running) return
            val i = Intent(c, MainService::class.java)
            // ForegroundServiceStartNotAllowedException (Android 12+) deriva da IllegalStateException.
            if (need) try { c.startForegroundService(i) } catch (e: IllegalStateException) { refused(e) } catch (e: SecurityException) { refused(e) } else c.stopService(i)
        }
    }
}
