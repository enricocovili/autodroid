package org.autodroid.app.engine

import android.annotation.SuppressLint
import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.Bundle
import android.os.CancellationSignal
import android.os.Handler
import android.os.Looper
import kotlinx.coroutines.*
import org.autodroid.app.core.*
import org.autodroid.app.engine.Kit.ctx
import org.autodroid.app.engine.Kit.need
import org.autodroid.app.engine.Kit.sys

/** Letture una tantum di sensori, posizione e torcia, sempre con un tempo massimo. */
internal object Probe {
    private val main = Handler(Looper.getMainLooper())

    /** [ref]: numero del tipo di sensore Android oppure il suo nome. */
    fun sensor(ref: String): Sensor {
        val m = sys<SensorManager>(); val r = ref.trim(); val t = r.toDoubleOrNull()?.toInt()
        return (if (t != null) m.getDefaultSensor(t) ?: m.getDefaultSensor(t, true) else m.getSensorList(Sensor.TYPE_ALL).run { firstOrNull { it.stringType == r || it.name.equals(r, true) } ?: firstOrNull { it.stringType.substringAfterLast('.') == r } }) ?: fail(tr("Sensore non presente su questo telefono", "Sensor not available on this phone"))
    }
    suspend fun read(s: Sensor, timeoutMs: Long = 3000): FloatArray {
        if (s.reportingMode == Sensor.REPORTING_MODE_ONE_SHOT) fail(tr("Questo sensore segnala solo eventi, non un valore", "This sensor only reports events, not a value"))
        val m = sys<SensorManager>(); val d = CompletableDeferred<FloatArray>()
        val l = object : SensorEventListener { override fun onSensorChanged(e: SensorEvent) { d.complete(e.values.clone()) }; override fun onAccuracyChanged(s: Sensor?, a: Int) {} }
        try {
            if (!m.registerListener(l, s, SensorManager.SENSOR_DELAY_NORMAL, main)) fail(tr("Sensore non disponibile (manca un permesso?)", "Sensor unavailable (missing permission?)"))
            return withTimeoutOrNull(timeoutMs) { d.await() } ?: fail(tr("Il sensore non ha risposto in tempo", "The sensor did not respond in time"))
        } finally { m.unregisterListener(l) }
    }

    /** Posizione attuale; [maxAgeMs] accetta una lettura recente già disponibile. */
    @SuppressLint("MissingPermission") suspend fun location(accuracy: String, timeoutMs: Long, maxAgeMs: Long = 0): Location {
        need(Need.LOCATION); val m = sys<LocationManager>()
        if (!m.isLocationEnabled) fail(tr("La posizione è disattivata", "Location is turned off"))
        fun fresh() = SystemValues.lastLocation()?.takeIf { android.os.SystemClock.elapsedRealtimeNanos() - it.elapsedRealtimeNanos < maxAgeMs * 1_000_000 }
        if (maxAgeMs > 0) fresh()?.let { return it }
        val on = m.getProviders(true); val fused = if (Build.VERSION.SDK_INT >= 31) LocationManager.FUSED_PROVIDER else ""
        val want = when (accuracy) { "gps" -> listOf(LocationManager.GPS_PROVIDER); "network" -> listOf(LocationManager.NETWORK_PROVIDER); else -> listOf(fused, LocationManager.NETWORK_PROVIDER, LocationManager.GPS_PROVIDER) }.filter { it in on }
        if (want.isEmpty()) fail(tr("Nessuna fonte di posizione disponibile", "No location provider available"))
        val d = CompletableDeferred<Location>(); val sig = CancellationSignal()
        val ls = want.map { p -> object : LocationListener { override fun onLocationChanged(l: Location) { d.complete(l) }; override fun onProviderDisabled(x: String) {}; override fun onProviderEnabled(x: String) {}
            @Deprecated("API 29") override fun onStatusChanged(x: String?, s: Int, b: Bundle?) {} } to p }
        try {
            for ((l, p) in ls) if (Build.VERSION.SDK_INT >= 30) m.getCurrentLocation(p, sig, ctx.mainExecutor) { r -> if (r != null) d.complete(r) } else @Suppress("DEPRECATION") m.requestSingleUpdate(p, l, Looper.getMainLooper())
            return withTimeoutOrNull(timeoutMs) { d.await() } ?: fail(tr("Posizione non trovata in tempo (in background serve «Consenti sempre»)", "No location fix in time (background use requires “Allow all the time”)"))
        } finally { sig.cancel(); ls.forEach { m.removeUpdates(it.first) } }
    }

    fun torchCamera(): String = sys<CameraManager>().run { cameraIdList.filter { getCameraCharacteristics(it).get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true }.let { l -> l.firstOrNull { getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK } ?: l.firstOrNull() } } ?: fail(tr("Questo telefono non ha la torcia", "This phone has no torch"))
    /** Lo stato arriva subito alla registrazione del callback. null = fotocamera in uso. */
    suspend fun torch(): Boolean? {
        val id = torchCamera(); val d = CompletableDeferred<Boolean?>(); val m = sys<CameraManager>()
        val cb = object : CameraManager.TorchCallback() { override fun onTorchModeChanged(c: String, on: Boolean) { if (c == id) d.complete(on) }; override fun onTorchModeUnavailable(c: String) { if (c == id) d.complete(null) } }
        m.registerTorchCallback(cb, main); return try { withTimeoutOrNull(1500) { d.await() } } finally { m.unregisterTorchCallback(cb) }
    }

    /** Luogo "lat,lon" oppure "lat,lon,raggio" (accetta anche ';' e spazi). */
    fun place(s: String): Triple<Double, Double, Double?> {
        val n = s.split(',', ';', ' ').filter { it.isNotBlank() }.map { it.trim().toDoubleOrNull() }
        val la = n.getOrNull(0); val lo = n.getOrNull(1); if (la == null || lo == null || la !in -90.0..90.0 || lo !in -180.0..180.0) fail(tr("Luogo non valido (usa latitudine,longitudine)", "Invalid place (use latitude,longitude)"))
        return Triple(la, lo, n.getOrNull(2))
    }
}
