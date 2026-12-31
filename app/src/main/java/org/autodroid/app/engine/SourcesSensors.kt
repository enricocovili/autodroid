package org.autodroid.app.engine

import android.annotation.SuppressLint
import android.content.Context
import android.hardware.*
import android.location.*
import android.os.*
import android.telephony.*
import java.time.LocalDate
import kotlinx.coroutines.*
import org.autodroid.app.core.*

/** Quasi tutti i sensori tacciono quando la CPU dorme: tenerla sveglia è una scelta esplicita di chi crea la macro. */
private val withAwake = { l: List<Act> -> if (l.isEmpty()) null else l.any { it.a.bool("awake") } }
private fun Live.stayAwake() {
    if (acts.none { it.a.bool("awake") }) return
    @SuppressLint("WakelockTimeout") val w = c.getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "autodroid:sensor").apply { acquire() }
    onStop { w.release() }
}

private fun Live.sensor(s: Sensor?, us: Int, what: String, latencyUs: Int = 0, f: (SensorEvent) -> Unit) {
    if (s == null) fail("$what: ${tr("sensore non presente", "sensor not available")}")
    val sm = c.getSystemService(SensorManager::class.java)
    val l = object : SensorEventListener { override fun onSensorChanged(e: SensorEvent) { runCatching { f(e) }.onFailure(::error) }; override fun onAccuracyChanged(s: Sensor?, a: Int) {} }
    if (!sm.registerListener(l, s, us, latencyUs, main)) fail("$what: ${tr("il sistema ha rifiutato il sensore", "the system refused the sensor")}")
    onStop { sm.unregisterListener(l) }
}
private fun Live.sensorOf(type: Int, wake: Boolean = false) = c.getSystemService(SensorManager::class.java).let { (if (wake) it.getDefaultSensor(type, true) else null) ?: it.getDefaultSensor(type) }

/** Il parametro può contenere il tipo numerico, il tipo testuale o il nome del sensore. */
fun findSensor(c: Context, ref: String): Sensor? {
    val sm = c.getSystemService(SensorManager::class.java); val r = ref.trim(); if (r.isEmpty()) return null
    r.toDoubleOrNull()?.toInt()?.let { return sm.getDefaultSensor(it) }
    return sm.getSensorList(Sensor.TYPE_ALL).let { l -> l.firstOrNull { it.stringType == r } ?: l.firstOrNull { it.name.equals(r, true) } }
}

fun sensorSources(): List<Source> = listOf(
    Source("Scuotimento", "shake", key = withAwake) { stayAwake(); val d = ShakeDetector(); sensor(sensorOf(Sensor.TYPE_ACCELEROMETER), 20_000, "Accelerometro") { e -> d.push(e.values[0], e.values[1], e.values[2], e.timestamp / 1_000_000)?.let { emitIf("shake", "shake_force" to it) } } },
    Source("Capovolgimento", "flip", key = withAwake) {
        stayAwake()
        val ch = OnChange<String>(null) { _, v -> Engine.emit("flip", "state" to v) }; var cand = ""; var since = 0L
        // La posizione deve restare stabile per mezzo secondo.
        sensor(sensorOf(Sensor.TYPE_ACCELEROMETER), 200_000, "Accelerometro") { e ->
            val v = if (e.values[2] > 8.5) "up" else if (e.values[2] < -8.5) "down" else ""; val t = e.timestamp / 1_000_000
            if (v != cand) { cand = v; since = t } else if (v.isNotEmpty() && t - since >= 500) ch.push(v)
        }
    },
    Source("Prossimità", "proximity") { val ch = OnChange<String>(null) { _, v -> Engine.emit("proximity", "state" to v) }; val s = sensorOf(Sensor.TYPE_PROXIMITY, true); sensor(s, SensorManager.SENSOR_DELAY_NORMAL, "Prossimità") { e -> ch.push(if (e.values[0] < minOf(5f, s!!.maximumRange)) "near" else "far") } },
    Source("Luce", "light", key = withAwake) { stayAwake(); val ch = OnChange<Double>(null) { o, n -> emitIf("light", "light" to n, "light_prev" to o) }; sensor(sensorOf(Sensor.TYPE_LIGHT), 500_000, "Luce") { e -> ch.push(Math.round(e.values[0] * 10) / 10.0) } },
    Source("Sensore", "sensor", key = ::byParams) {
        stayAwake()
        for ((ref, l) in acts.groupBy { it.a["sensor"].trim() }) {
            if (ref.isEmpty()) { Store.log("E", l.first().macro?.name ?: "", tr("Scegli un sensore nel trigger", "Pick a sensor in the trigger")); continue }
            val s = findSensor(c, ref); val prev = HashMap<String, Double>()
            sensor(s, 200_000, ref) { e ->
                val v = e.values.map { it.toDouble() }
                for (x in l) { val n = sensorValue(v, x.a.raw("axis")); val o = prev.put(x.id, n) ?: continue; if (o != n && !n.isNaN()) fire(x, mapOf("sensor_name" to s!!.name, "sensor_value" to n.show(), "sensor_value_prev" to o.show(), "sensor_values" to v.joinToString(",") { it.show() })) }
            }
        }
    },
    Source("Passi", "steps") {
        val p = statePrefs(c); var st = StepDay.parse(p.getString("steps", "").orEmpty())
        sensor(sensorOf(Sensor.TYPE_STEP_COUNTER, true), SensorManager.SENSOR_DELAY_NORMAL, "Contapassi", 30_000_000) { e ->
            val day = LocalDate.now().toEpochDay(); val n = e.values[0].toLong(); val old = st
            // Se i dati salvati non sono di oggi non si sa quanti passi sono di stamattina: si parte da zero.
            val new = if (old == null || old.day < day - 1) StepDay(day, n, 0) else old.push(day, n)
            if (new != old) { st = new; p.edit().putString("steps", new.toString()).apply(); if (old != null) emitIf("steps", "steps_today" to new.today, "steps_today_prev" to if (old.day == day) old.today else 0) }
        }
    },
)

// ---- posizione ----

private fun allowed(c: Context) = c.checkSelfPermission(android.Manifest.permission.ACCESS_FINE_LOCATION) == 0 || c.checkSelfPermission(android.Manifest.permission.ACCESS_COARSE_LOCATION) == 0

@SuppressLint("MissingPermission")
fun lastLocation(c: Context): Location? { if (!allowed(c)) return null; val lm = c.getSystemService(LocationManager::class.java); return lm.allProviders.mapNotNull { runCatching { lm.getLastKnownLocation(it) }.getOrNull() }.maxByOrNull { it.elapsedRealtimeNanos } }

fun locationSources(): List<Source> = listOf(
    Source("Zona geografica", "geofence", key = ::byParams) { geofence() },
    Source("Localizzazione", "gps_state") {
        val lm = c.getSystemService(LocationManager::class.java); val ch = onOff("gps_state", lm.isLocationEnabled); receiver(LocationManager.MODE_CHANGED_ACTION, LocationManager.PROVIDERS_CHANGED_ACTION) { ch.push(lm.isLocationEnabled) }
    },
    Source("Celle telefoniche", "cell_tower") { scope.launch { cells() } },
)

/**
 * Zone calcolate sulle posizioni di rete (e GPS dove non c'è altro). Più il confine è lontano, più raro è il controllo.
 * Lo stato dentro/fuori resta salvato: uscire mentre il processo è fermo viene notato alla ripartenza.
 */
@SuppressLint("MissingPermission")
private fun Live.geofence() {
    if (!allowed(c)) return
    val lm = c.getSystemService(LocationManager::class.java); val p = statePrefs(c)
    class Fence(val x: Act, val lat: Double, val lon: Double, val r: Double, val key: String)
    val fences = acts.mapNotNull { x ->
        val at = parsePlace(x.a["place"]); val r = (placeRadius(x.a["place"]) ?: x.a.num("radius", 200.0)).coerceIn(100.0, 100_000.0)
        if (at == null) { Store.log("E", x.macro?.name ?: "", "${x.def.label}: ${tr("luogo non valido (usa latitudine,longitudine)", "invalid place (use latitude,longitude)")}"); null }
        else Fence(x, at.first, at.second, r, "fence_${x.id}_${at.first}_${at.second}_$r")
    }
    if (fences.isEmpty()) return
    val providers = lm.allProviders.let { l -> if (Build.VERSION.SDK_INT >= 31 && LocationManager.FUSED_PROVIDER in l) listOf(LocationManager.FUSED_PROVIDER) else listOf(LocationManager.NETWORK_PROVIDER).filter { it in l }.ifEmpty { listOf(LocationManager.GPS_PROVIDER).filter { it in l } } }
    if (providers.isEmpty()) fail(tr("nessuna fonte di posizione disponibile", "no location provider available"))
    var every = 0L; lateinit var listener: LocationListener
    fun request(ms: Long) { every = ms; lm.removeUpdates(listener); providers.forEach { lm.requestLocationUpdates(it, ms, 0f, listener, Looper.getMainLooper()) } }
    fun onFix(l: Location) {
        var nearest = Double.MAX_VALUE; val acc = if (l.hasAccuracy()) l.accuracy.toDouble() else 200.0
        for (f in fences) {
            val d = Schedule.distance(l.latitude, l.longitude, f.lat, f.lon); nearest = minOf(nearest, kotlin.math.abs(d - f.r))
            val was = if (p.contains(f.key)) p.getBoolean(f.key, false) else null; val now = insideFence(was, d, acc, f.r) ?: continue
            if (now == was) continue
            p.edit().putBoolean(f.key, now).apply()
            if (was != null) fire(f.x, mapOf("state" to if (now) "enter" else "exit", "geofence_lat" to l.latitude.toString(), "geofence_lon" to l.longitude.toString(), "geofence_distance" to d.toInt().toString(),
                "geofence_link" to Geo.osm(l.latitude, l.longitude), "geofence_link_google" to Geo.google(l.latitude, l.longitude)))
        }
        // Tempo minimo per raggiungere il confine a circa 110 km/h, tra 1 e 10 minuti.
        val ms = (nearest / 30 * 1000).toLong().coerceIn(60_000, 600_000); if (ms < every / 2 || ms > every * 2) request(ms)
    }
    listener = object : LocationListener {
        override fun onLocationChanged(l: Location) { runCatching { onFix(l) }.onFailure(::error) }
        override fun onProviderEnabled(s: String) {}; override fun onProviderDisabled(s: String) {}
        @Deprecated("") override fun onStatusChanged(s: String?, i: Int, b: android.os.Bundle?) {}
    }
    main.post { try { request(60_000) } catch (e: Exception) { error(e) } }
    onStop { main.post { lm.removeUpdates(listener) } }
    val valid = fences.map { it.key }.toSet(); p.all.keys.filter { it.startsWith("fence_") && it !in valid }.forEach { p.edit().remove(it).apply() }
}

@SuppressLint("MissingPermission")
private suspend fun Live.cells() {
    val tm = c.getSystemService(TelephonyManager::class.java)
    if (c.checkSelfPermission(android.Manifest.permission.ACCESS_FINE_LOCATION) != 0) return
    val ch = OnChange<Set<String>>(null) { o, n -> emitIf("cell_tower", "cell_ids" to n.joinToString(","), "cell_ids_prev" to o.joinToString(",")) }
    poll(60_000) {
        tm.requestCellInfoUpdate(c.mainExecutor, object : TelephonyManager.CellInfoCallback() {
            override fun onCellInfo(l: MutableList<CellInfo>) {
                val ids = l.mapNotNull { i -> when (i) {
                    is CellInfoLte -> i.cellIdentity.ci.takeIf { it != Int.MAX_VALUE }?.toString(); is CellInfoNr -> (i.cellIdentity as CellIdentityNr).nci.takeIf { it != Long.MAX_VALUE }?.toString()
                    is CellInfoGsm -> i.cellIdentity.cid.takeIf { it != Int.MAX_VALUE }?.toString(); is CellInfoWcdma -> i.cellIdentity.cid.takeIf { it != Int.MAX_VALUE }?.toString(); else -> null } }.toSet()
                if (ids.isNotEmpty()) ch.push(ids) // un elenco vuoto è di solito un errore momentaneo, non un'uscita
            }
        })
    }
}

/** Ripete [f] a intervalli finché la sorgente è attiva; un errore non interrompe il ciclo. */
suspend fun Live.poll(ms: Long, f: suspend () -> Unit) { while (currentCoroutineContext().isActive) { try { f() } catch (e: CancellationException) { throw e } catch (e: Exception) { error(e) }; delay(ms) } }
