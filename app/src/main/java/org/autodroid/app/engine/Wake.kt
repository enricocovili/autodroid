package org.autodroid.app.engine

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.*
import android.net.ConnectivityManager
import android.net.Network
import android.net.Uri
import android.os.PowerManager
import android.os.SystemClock
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import org.autodroid.app.svc.CmdReceiver

// Controlli periodici che proseguono a telefono addormentato (email, meteo).

/** Le sveglie passano da CmdReceiver, dichiarato nel manifest: se Android ha chiuso il processo lo riavviano, e con lui le sorgenti. */
internal object Rounds {
    private val active = ConcurrentHashMap<String, () -> Unit>()
    fun alarm(c: Context, name: String): PendingIntent = PendingIntent.getBroadcast(c, 0, Intent(c, CmdReceiver::class.java).setAction(CmdReceiver.ROUND).setData(Uri.fromParts("round", name, null)), PendingIntent.FLAG_IMMUTABLE)
    fun start(name: String, ring: () -> Unit) { active[name] = ring }
    /** Falso se nel frattempo è già partita una sorgente nuova con lo stesso nome: la sveglia ora è sua. */
    fun end(name: String, ring: () -> Unit) = active.remove(name, ring)
    fun ring(name: String?) { active[name ?: return]?.invoke() }
}

/**
 * Ripete [f] finché la sorgente è attiva; [f] ritorna i millisecondi da attendere prima del giro seguente e può durare al massimo [holdMs].
 * La sveglia non è esatta: Android può raggrupparla con altre, e in risparmio profondo la ritarda di qualche minuto. Per un controllo periodico è il compromesso giusto.
 * Un messaggio su [poke] anticipa il giro.
 */
internal suspend fun Live.rounds(name: String, holdMs: Long, poke: Channel<Unit>, f: suspend () -> Long) {
    val am = c.getSystemService(AlarmManager::class.java); val rang = Channel<Unit>(Channel.CONFLATED)
    val w = c.getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "autodroid:$name").apply { setReferenceCounted(false) }
    val ring: () -> Unit = { w.acquire(10_000); rang.trySend(Unit) }; val pi = Rounds.alarm(c, name); Rounds.start(name, ring)
    try {
        while (true) {
            w.acquire(holdMs + 1_000)
            val next = try { withTimeoutOrNull(holdMs) { f() } ?: RETRY_MS } catch (e: CancellationException) { throw e } catch (e: Exception) { error(e); RETRY_MS }
            rang.tryReceive(); am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, SystemClock.elapsedRealtime() + next, pi)
            if (w.isHeld) w.release()
            // Il tempo massimo copre il caso in cui l'allarme ritardi mentre il telefono è sveglio.
            withTimeoutOrNull(next) { kotlinx.coroutines.selects.select { rang.onReceive {}; poke.onReceive {} } }
        }
    } finally { if (Rounds.end(name, ring)) am.cancel(pi); if (w.isHeld) w.release() }
}
internal const val RETRY_MS = 15 * 60_000L

/** Chiama [f] quando il telefono passa a un'altra rete o torna in linea, non per la rete già presente. */
internal fun Live.onNewNetwork(f: () -> Unit) {
    val cm = c.getSystemService(ConnectivityManager::class.java); var last: Network? = cm.activeNetwork
    val cb = object : ConnectivityManager.NetworkCallback() { override fun onAvailable(n: Network) { if (n != last) { last = n; f() } }; override fun onLost(n: Network) { last = null } }
    cm.registerDefaultNetworkCallback(cb); onStop { cm.unregisterNetworkCallback(cb) }
}
