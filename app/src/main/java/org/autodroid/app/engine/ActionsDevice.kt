package org.autodroid.app.engine

import android.annotation.SuppressLint
import android.app.WallpaperManager
import android.content.Intent
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioAttributes
import android.os.Build
import android.os.PowerManager
import android.os.VibrationAttributes
import android.os.VibrationEffect
import android.os.Vibrator
import android.provider.AlarmClock
import android.provider.Settings
import java.util.Calendar
import kotlinx.coroutines.*
import org.autodroid.app.core.*
import org.autodroid.app.engine.Kit.action
import org.autodroid.app.engine.Kit.ctx
import org.autodroid.app.engine.Kit.io
import org.autodroid.app.engine.Kit.launch
import org.autodroid.app.engine.Kit.need
import org.autodroid.app.engine.Kit.required
import org.autodroid.app.engine.Kit.sys
import org.autodroid.app.engine.Kit.target
import org.autodroid.app.engine.Kit.warn
import org.autodroid.app.engine.Kit.save

internal object Awake {
    private var lock: PowerManager.WakeLock? = null
    @Suppress("DEPRECATION") @Synchronized fun set(on: Boolean, ms: Long, bright: Boolean) {
        lock?.let { if (it.isHeld) it.release() }; lock = null
        if (on) lock = sys<PowerManager>().newWakeLock((if (bright) PowerManager.SCREEN_BRIGHT_WAKE_LOCK else PowerManager.SCREEN_DIM_WAKE_LOCK) or PowerManager.ON_AFTER_RELEASE, "autodroid:awake").apply { setReferenceCounted(false); acquire(ms) }
    }
    val on get() = lock?.isHeld == true
}

private fun system(k: String, v: Int) { need(Need.WRITE_SETTINGS); if (!Settings.System.putInt(ctx.contentResolver, k, v)) fail(tr("Android ha rifiutato la modifica", "Android refused the change")) }

@SuppressLint("MissingPermission")
internal fun deviceActions() {
    val c = Cat.DEVICE; val w = setOf(Need.WRITE_SETTINGS)
    action("torch", c, "Torcia", "Torch", onOff(), numb("level", "Intensità % (vuoto = normale, Android 13+)", "Brightness % (empty = normal, Android 13+)")) { a ->
        val m = sys<CameraManager>(); val id = Probe.torchCamera(); val on = a.target(if (a["state"] == "toggle") Probe.torch() ?: fail(tr("La fotocamera è in uso", "The camera is in use")) else null)
        try {
            val max = if (Build.VERSION.SDK_INT >= 33) m.getCameraCharacteristics(id).get(CameraCharacteristics.FLASH_INFO_STRENGTH_MAXIMUM_LEVEL) ?: 1 else 1
            if (on && a["level"].isNotBlank() && Build.VERSION.SDK_INT >= 33 && max > 1) m.turnOnTorchWithStrengthLevel(id, Math.round(a.num("level").coerceIn(1.0, 100.0) * max / 100).toInt().coerceIn(1, max))
            else { if (on && a["level"].isNotBlank()) a.warn(tr("intensità non regolabile su questo telefono", "brightness is not adjustable on this phone")); m.setTorchMode(id, on) }
        } catch (e: android.hardware.camera2.CameraAccessException) { fail(tr("Torcia non disponibile: la fotocamera è in uso", "Torch unavailable: the camera is in use")) }
        Bridge.torchOn = on
    }
    action("vibrate", c, "Vibrazione", "Vibrate", choice("pattern", "Schema", "Pattern", "single|Singola|Single", "double|Doppia|Double", "triple|Tripla|Triple", "sos|SOS|SOS", "custom|Personalizzato|Custom"), numb("ms", "Durata (ms)", "Duration (ms)", "200", showIf = "pattern" to setOf("single")), text("custom", "Pausa,vibra,pausa,vibra… (ms)", "Pause,vibrate,pause,vibrate… (ms)", "0,300,200,300", showIf = "pattern" to setOf("custom"))) { a ->
        val t = when (a["pattern"]) { "single" -> longArrayOf(0, a.num("ms", 200.0).coerceIn(1.0, 60_000.0).toLong()); "double" -> longArrayOf(0, 200, 150, 200); "triple" -> longArrayOf(0, 200, 150, 200, 150, 200); "sos" -> longArrayOf(0, 150, 100, 150, 100, 150, 300, 450, 100, 450, 100, 450, 300, 150, 100, 150, 100, 150)
            else -> a["custom"].split(",").map { it.trim().toLongOrNull()?.takeIf { v -> v in 0..60_000 } ?: fail(tr("Schema di vibrazione non valido", "Invalid vibration pattern")) }.toLongArray() }
        val v = sys<Vibrator>(); if (!v.hasVibrator()) fail(tr("Questo dispositivo non vibra", "This device cannot vibrate"))
        val e = VibrationEffect.createWaveform(t, -1)
        // In background Android ammette solo vibrazioni di tipo allarme o notifica.
        if (Build.VERSION.SDK_INT >= 33) v.vibrate(e, VibrationAttributes.createForUsage(VibrationAttributes.USAGE_ALARM)) else @Suppress("DEPRECATION") v.vibrate(e, AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ALARM).build())
    }
    action("brightness", Cat.SCREEN, "Luminosità", "Brightness", choice("mode", "Modo", "Mode", "set|Imposta livello|Set level", "auto|Automatica|Automatic", "manual|Disattiva automatica|Turn off automatic"), numb("level", "Livello %", "Level %", "50", showIf = "mode" to setOf("set")), needs = w) { a ->
        if (a["mode"] == "auto") return@action system(Settings.System.SCREEN_BRIGHTNESS_MODE, 1)
        system(Settings.System.SCREEN_BRIGHTNESS_MODE, 0); if (a["mode"] == "set") system(Settings.System.SCREEN_BRIGHTNESS, Math.round(a.num("level", 50.0).coerceIn(0.0, 100.0) * 2.55).toInt().coerceAtLeast(1))
    }
    action("screen_timeout", Cat.SCREEN, "Spegnimento automatico schermo", "Screen timeout", numb("seconds", "Dopo quanti secondi", "After how many seconds", "60"), needs = w) { a -> val s = a.num("seconds"); if (!(s >= 1)) fail(tr("Durata non valida", "Invalid duration")); system(Settings.System.SCREEN_OFF_TIMEOUT, (s * 1000).coerceAtMost(Int.MAX_VALUE.toDouble()).toInt()) }
    action("auto_rotate", Cat.SCREEN, "Rotazione automatica", "Auto-rotate", onOff(), choice("angle", "Orientamento quando è disattivata", "Orientation when off", "|Non cambiare|Leave as is", "0|Verticale|Portrait", "1|Orizzontale|Landscape", "3|Orizzontale invertito|Reverse landscape"), needs = w) { a ->
        val on = a.target(Settings.System.getInt(ctx.contentResolver, Settings.System.ACCELEROMETER_ROTATION, 0) == 1); system(Settings.System.ACCELEROMETER_ROTATION, if (on) 1 else 0); if (!on && a["angle"].isNotEmpty()) system(Settings.System.USER_ROTATION, a.int("angle"))
    }
    action("wallpaper", Cat.SCREEN, "Cambia sfondo", "Set wallpaper", text("file", "Immagine (file)", "Picture (file)"), choice("where", "Dove", "Where", "3|Schermata Home e blocco|Home and lock", "1|Solo Home|Home only", "2|Solo blocco|Lock only")) { a ->
        val m = sys<WallpaperManager>(); if (!m.isSetWallpaperAllowed) fail(tr("Cambio sfondo non consentito", "Wallpaper changes are not allowed"))
        io { Files.open(a.required("file")).use { if (m.setStream(it, null, true, a.int("where", 3)) == 0) fail(tr("Sfondo non impostato", "Wallpaper not set")) } }
    }
    action("setting_system", c, "Modifica impostazione di sistema", "Change system setting", text("key", "Nome", "Key", hint = "font_scale"), text("value", "Valore", "Value"), needs = w) { a ->
        val k = a.required("key").trim(); val v = a["value"]
        try { need(Need.WRITE_SETTINGS); Settings.System.putString(ctx.contentResolver, k, v) } catch (e: Exception) {
            // Android consente alle app solo le chiavi pubbliche; le altre passano da Shizuku o root.
            if (!Shell.privileged()) fail(if (e is ActionError) e.message!! else tr("Android non permette alle app di modificare questa impostazione senza Shizuku o root", "Android does not let apps change this setting without Shizuku or root")); Shell.must("settings put system ${Shell.q(k)} ${Shell.q(v)}")
        }
        if (Settings.System.getString(ctx.contentResolver, k) != v) fail(tr("Il valore non è cambiato", "The value did not change"))
    }
    action("keep_awake", Cat.SCREEN, "Mantieni lo schermo acceso", "Keep screen on", onOff(), numb("minutes", "Per quanti minuti", "For how many minutes", "10"), flag("bright", "Alla massima visibilità (non attenuare)", "Full brightness (do not dim)", true)) { a -> Awake.set(a.target(Awake.on), (a.num("minutes", 10.0).coerceIn(0.1, 1440.0) * 60_000).toLong(), a.bool("bright")) }
    action("alarm_set", c, "Imposta sveglia", "Set alarm", time("time", "Ora", "Time", "07:00"), Field("days", "Giorni (vuoto = una volta)", "Days (empty = once)", FT.DAYS), text("label", "Etichetta", "Label"), needs = setOf(Need.OVERLAY)) { a ->
        val t = Schedule.time(a["time"]); val d = ArrayList(Schedule.days(a["days"]).map { it % 7 + Calendar.SUNDAY })
        launch(Intent(AlarmClock.ACTION_SET_ALARM).putExtra(AlarmClock.EXTRA_HOUR, t.hour).putExtra(AlarmClock.EXTRA_MINUTES, t.minute).putExtra(AlarmClock.EXTRA_MESSAGE, a["label"]).putExtra(AlarmClock.EXTRA_SKIP_UI, true).also { if (d.isNotEmpty()) it.putExtra(AlarmClock.EXTRA_DAYS, d) })
    }
    action("timer_set", c, "Avvia timer", "Start timer", numb("seconds", "Durata (secondi)", "Duration (seconds)", "300"), text("label", "Etichetta", "Label"), needs = setOf(Need.OVERLAY)) { a ->
        val s = a.int("seconds"); if (s !in 1..86400) fail(tr("Durata non valida (da 1 secondo a 24 ore)", "Invalid duration (1 second to 24 hours)"))
        launch(Intent(AlarmClock.ACTION_SET_TIMER).putExtra(AlarmClock.EXTRA_LENGTH, s).putExtra(AlarmClock.EXTRA_MESSAGE, a["label"]).putExtra(AlarmClock.EXTRA_SKIP_UI, true))
    }
}

internal fun locationActions() {
    val need = setOf(Need.LOCATION, Need.BG_LOCATION); val acc = choice("accuracy", "Precisione", "Accuracy", "any|La più veloce|Fastest", "gps|Alta (GPS)|High (GPS)", "network|Approssimativa (reti)|Approximate (networks)"); val to = numb("timeout", "Tempo massimo (secondi)", "Timeout (seconds)", "30")
    suspend fun Args.where() = Probe.location(this["accuracy"], (num("timeout", 30.0).coerceIn(1.0, 600.0) * 1000).toLong())
    action("location_get", Cat.LOCATION, "Rileva la posizione", "Get location", acc, to, choice("give", "Risultato", "Result", "text|Testo latitudine,longitudine|Text latitude,longitude", "map|Dizionario con tutti i dati|Dictionary with all data", "osm|Link a OpenStreetMap|OpenStreetMap link", "google|Link a Google Maps|Google Maps link"), variable(), needs = need) { a ->
        val l = a.where(); val osm = Geo.osm(l.latitude, l.longitude); val google = Geo.google(l.latitude, l.longitude)
        a.save(when (a["give"]) { "text" -> "${l.latitude},${l.longitude}"; "osm" -> osm; "google" -> google; else -> mapOf("lat" to l.latitude, "lon" to l.longitude, "accuracy" to l.accuracy.toDouble(), "altitude" to l.altitude, "speed_kmh" to l.speed * 3.6, "time" to (l.time / 1000).toDouble(), "link" to osm, "link_google" to google) })
    }
    action("location_share", Cat.LOCATION, "Condividi la posizione", "Share location", choice("how", "Come", "How", "share|Scegli l'app|Choose app", "sms|SMS|SMS"), text("number", "Numero", "Number", showIf = "how" to setOf("sms")), text("text", "Testo prima del link", "Text before the link"),
        choice("map", "Mappa del link", "Map for the link", "osm|OpenStreetMap", "google|Google Maps", "both|Entrambe|Both"), acc, to, needs = need) { a ->
        val l = a.where(); val osm = Geo.osm(l.latitude, l.longitude); val google = Geo.google(l.latitude, l.longitude)
        val t = (a["text"] + " " + when (a["map"]) { "google" -> google; "both" -> "$google $osm"; else -> osm }).trim()
        if (a["how"] == "sms") Sms.send(Args(Node("sms_send", mapOf("number" to a["number"], "text" to t)), Registry.get(Kind.ACTION, "sms_send")!!, a.scope))
        else launch(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, t), null))
    }
    action("sensor_read", Cat.SENSOR, "Leggi un sensore", "Read sensor", Field("sensor", "Sensore", "Sensor", FT.SENSOR), numb("timeout", "Tempo massimo (secondi)", "Timeout (seconds)", "3"), variable()) { a ->
        val v = Probe.read(Probe.sensor(a.required("sensor")), (a.num("timeout", 3.0).coerceIn(0.2, 60.0) * 1000).toLong()).map { Math.round(it * 10000.0) / 10000.0 }; a.save(if (v.size == 1) v[0] else v)
    }
}
