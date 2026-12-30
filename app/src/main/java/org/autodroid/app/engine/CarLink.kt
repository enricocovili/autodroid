package org.autodroid.app.engine

import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import org.autodroid.app.core.*
import org.autodroid.app.engine.Kit.constraint
import org.autodroid.app.engine.Kit.io

/**
 * Collegamento all'auto senza librerie Google. Protocollo di androidx.car.app.connection.CarConnection:
 * un broadcast avvisa che qualcosa è cambiato, il valore si legge dal content provider dell'app Android Auto.
 */
object CarLink {
    const val UPDATED = "androidx.car.app.connection.action.CAR_CONNECTION_UPDATED"; private const val STATE = "CarConnectionState"
    private val uri: Uri get() = Uri.parse("content://androidx.car.app.connection")
    /** 0 = scollegato, 1 = l'app gira nell'auto (Android Automotive), 2 = Android Auto proietta sullo schermo dell'auto. */
    fun kind(v: Int?) = when (v) { 1 -> "native"; 2 -> "projection"; else -> "none" }
    fun automotive(c: Context) = c.packageManager.hasSystemFeature(PackageManager.FEATURE_AUTOMOTIVE)
    /** Senza Android Auto installato il provider non esiste: equivale a scollegato. */
    fun read(c: Context): String = if (automotive(c)) "native" else kind(c.contentResolver.query(uri, arrayOf(STATE), null, null, null)?.use { q -> val i = q.getColumnIndex(STATE); if (i >= 0 && q.moveToFirst()) q.getInt(i) else null })
}

internal fun carTriggers() =
    trig("android_auto", Cat.CONN, "Android Auto", "Android Auto", choice("state", "Quando", "When", "connected|Si collega all'auto|Connects to the car", "disconnected|Si scollega dall'auto|Disconnects from the car", "any|A ogni cambiamento|On any change"), gives = "state") { a, e -> a.raw("state").let { it == "any" || it == e["state"] } }

internal fun carConstraints() =
    constraint("android_auto", Cat.CONN, "Android Auto", "Android Auto", choice("state", "Stato", "State", "connected|Collegato all'auto|Connected to the car", "disconnected|Non collegato|Not connected", "native|AutoDroid è installato nell'auto (Android Automotive)|AutoDroid is installed in the car (Android Automotive)")) { a ->
        val k = io { CarLink.read(Kit.ctx) }
        when (a["state"]) { "connected" -> k == "projection"; "native" -> k == "native"; else -> k == "none" }
    }

internal fun carSources(): List<Source> = listOf(Source("Android Auto", "android_auto") {
    if (CarLink.automotive(c)) fail(tr("qui AutoDroid è installato nell'auto, non c'è un collegamento Android Auto da seguire", "AutoDroid is installed in the car here, there is no Android Auto connection to follow"))
    val ch = OnChange<String>(null) { _, v -> Sources.briefWake(c); Engine.emit("android_auto", "state" to if (v == "none") "disconnected" else "connected") }
    // Le letture passano da una sola coda: due avvisi ravvicinati non possono invertirsi.
    val ask = Channel<Unit>(Channel.CONFLATED); ask.trySend(Unit)
    receiver(CarLink.UPDATED, exported = true) { Sources.briefWake(c); ask.trySend(Unit) }
    scope.launch { for (x in ask) try { ch.push(CarLink.read(c)) } catch (e: Exception) { if (e is kotlinx.coroutines.CancellationException) throw e; error(e) } }
})
