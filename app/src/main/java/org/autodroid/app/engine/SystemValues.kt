package org.autodroid.app.engine

import android.Manifest
import android.app.ActivityManager
import android.bluetooth.BluetoothManager
import android.content.ClipboardManager
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.hardware.camera2.CameraManager
import android.location.Location
import android.location.LocationManager
import android.media.AudioManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import android.os.*
import android.provider.Settings
import android.telephony.*
import java.net.*
import java.time.*
import java.time.format.TextStyle
import java.time.temporal.WeekFields
import java.util.Locale
import org.autodroid.app.BuildConfig
import org.autodroid.app.core.*
import org.autodroid.app.engine.Kit.ctx
import org.autodroid.app.engine.Kit.sys

/** Testo magico di sistema: {battery}, {ssid}, … null = token sconosciuto, "" = valore non disponibile adesso. */
object SystemValues {
    private val map = HashMap<String, () -> Any?>()
    private val list = ArrayList<Triple<String, String, String>>()
    /** (token, italiano, inglese) per l'elenco dei testi magici. */
    val catalog: List<Triple<String, String, String>> get() = list

    private fun v(token: String, it: String, en: String, f: () -> Any?) { map[token] = f; list += Triple(token, it, en) }
    private fun alias(token: String, of: String) { map[token] = map.getValue(of) }
    private fun note(token: String, it: String, en: String) { list += Triple(token, it, en) }

    fun get(token: String): Any? {
        val eq = token.indexOf('=')
        if (eq > 0) return param(token.take(eq).trim(), token.substring(eq + 1).trim())
        val f = map[token] ?: return null
        return runCatching { f() }.getOrNull() ?: ""
    }

    private fun param(k: String, arg: String): Any? = when (k) {
        "setting_system" -> runCatching { Settings.System.getString(ctx.contentResolver, arg) }.getOrNull() ?: ""
        "setting_secure" -> runCatching { Settings.Secure.getString(ctx.contentResolver, arg) }.getOrNull() ?: ""
        "setting_global" -> runCatching { Settings.Global.getString(ctx.contentResolver, arg) }.getOrNull() ?: ""
        "duration" -> arg.toDoubleOrNull()?.let { hms(it.toLong()) } ?: ""
        "duration_no_secs" -> arg.toDoubleOrNull()?.let { hms(it.toLong(), false) } ?: ""
        "duration_min_secs" -> arg.toDoubleOrNull()?.toLong()?.let { String.format(Locale.ROOT, "%02d:%02d", it / 60, it % 60) } ?: ""
        "stopwatch" -> (Stopwatches.elapsed(arg) / 1000).toDouble()
        "stopwatch_time" -> hms(Stopwatches.elapsed(arg) / 1000)
        else -> null
    }

    // ---- letture riusate anche dai vincoli ----
    private fun now() = ZonedDateTime.now()
    private fun p2(n: Int) = n.toString().padStart(2, '0')
    private fun r2(d: Double) = Math.round(d * 100) / 100.0
    private val bm get() = sys<BatteryManager>()
    fun batteryIntent(): Intent? = ctx.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
    private fun bi(k: String, d: Int = -1) = batteryIntent()?.getIntExtra(k, d) ?: d
    fun batteryLevel(): Int = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY).takeIf { it in 0..100 } ?: (bi(BatteryManager.EXTRA_LEVEL) * 100 / bi(BatteryManager.EXTRA_SCALE, 100).coerceAtLeast(1))
    fun batteryTemp(): Double = bi(BatteryManager.EXTRA_TEMPERATURE).let { if (it == -1) Double.NaN else it / 10.0 }
    /** ac, usb, wireless, dock oppure none. */
    fun plug(): String = when (bi(BatteryManager.EXTRA_PLUGGED, 0)) { 0, -1 -> "none"; BatteryManager.BATTERY_PLUGGED_AC -> "ac"; BatteryManager.BATTERY_PLUGGED_USB -> "usb"; BatteryManager.BATTERY_PLUGGED_WIRELESS -> "wireless"; else -> "dock" }
    // Alcuni produttori riportano mA invece di µA.
    private fun milliamps(p: Int): Double { val x = bm.getIntProperty(p); if (x == Int.MIN_VALUE || x == 0) return 0.0; return if (Math.abs(x) > 20_000) x / 1000.0 else if (Build.MANUFACTURER.equals("samsung", true)) x.toDouble() else x / 1000.0 }

    val conn get() = sys<ConnectivityManager>()
    fun caps(): NetworkCapabilities? = conn.run { getNetworkCapabilities(activeNetwork) }
    @Suppress("DEPRECATION") fun anyCaps(f: (NetworkCapabilities) -> Boolean) = conn.allNetworks.any { n -> conn.getNetworkCapabilities(n)?.let(f) == true }
    fun wifiOn(): Boolean = sys<WifiManager>().isWifiEnabled
    fun wifiConnected() = anyCaps { it.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) && !it.hasTransport(NetworkCapabilities.TRANSPORT_VPN) }
    @Suppress("DEPRECATION") private fun wifiInfo() = sys<WifiManager>().connectionInfo
    /** Vuoto se scollegato oppure se manca il permesso di posizione. */
    fun ssid(): String = wifiInfo()?.ssid?.takeIf { it != WifiManager.UNKNOWN_SSID && it != "0x" }?.removeSurrounding("\"").orEmpty()
    private fun addresses() = NetworkInterface.getNetworkInterfaces()?.toList().orEmpty().filter { it.isUp && !it.isLoopback }.sortedBy { n -> listOf("wlan", "eth", "rmnet", "ccmni").indexOfFirst { n.name.startsWith(it) }.let { if (it < 0) 9 else it } }.flatMap { it.inetAddresses.toList() }
    fun ip4() = addresses().filterIsInstance<Inet4Address>().firstOrNull()?.hostAddress.orEmpty()
    private fun ip6() = addresses().filterIsInstance<Inet6Address>().firstOrNull { !it.isLinkLocalAddress }?.hostAddress?.substringBefore('%').orEmpty()

    fun btOn() = sys<BluetoothManager>().adapter?.isEnabled == true
    /** Dispositivi collegati (indirizzo, nome). Richiede il permesso Bluetooth. */
    @Suppress("MissingPermission") fun btConnected(): List<Pair<String, String>> {
        val m = sys<BluetoothManager>(); val a = m.adapter ?: return emptyList()
        if (!a.isEnabled) return emptyList()
        val bonded = a.bondedDevices.orEmpty().filter { d -> runCatching { d.javaClass.getMethod("isConnected").invoke(d) as Boolean }.getOrDefault(false) }
        return (bonded + runCatching { m.getConnectedDevices(android.bluetooth.BluetoothProfile.GATT) }.getOrDefault(emptyList())).distinctBy { it.address }
            .map { it.address to ((if (Build.VERSION.SDK_INT >= 30) it.alias else null) ?: it.name ?: it.address) }
    }

    private val audio get() = sys<AudioManager>()
    private fun vol(stream: Int) = { audio.run { val lo = getStreamMinVolume(stream); val hi = getStreamMaxVolume(stream); if (hi <= lo) 0 else Math.round((getStreamVolume(stream) - lo) * 100f / (hi - lo)) } }
    fun volume(stream: Int): Int = vol(stream)()

    @Suppress("MissingPermission") fun lastLocation(): Location? = sys<LocationManager>().run { getProviders(true).mapNotNull { p -> runCatching { getLastKnownLocation(p) }.getOrNull() }.maxByOrNull { it.elapsedRealtimeNanos } }
    private fun loc(f: (Location) -> Any?): () -> Any? = { lastLocation()?.let(f) }
    /** Posizione per alba e tramonto. */
    private fun sun(rise: Boolean) = lastLocation()?.let { Schedule.nextSun(now(), it.latitude, it.longitude, rise, 0) }

    private val tel get() = sys<TelephonyManager>()
    @Suppress("MissingPermission", "DEPRECATION") fun cellId(): String = tel.allCellInfo.orEmpty().filter { it.isRegistered }.firstNotNullOfOrNull { c -> when (c) {
        is CellInfoNr -> (c.cellIdentity as? CellIdentityNr)?.nci?.takeIf { it != Long.MAX_VALUE }
        is CellInfoLte -> c.cellIdentity.ci.takeIf { it != Int.MAX_VALUE }?.toLong(); is CellInfoWcdma -> c.cellIdentity.cid.takeIf { it != Int.MAX_VALUE }?.toLong(); is CellInfoGsm -> c.cellIdentity.cid.takeIf { it != Int.MAX_VALUE }?.toLong()
        else -> null } }?.toString().orEmpty()
    @Suppress("MissingPermission", "DEPRECATION") private fun cellType(): String = when (tel.dataNetworkType) {
        TelephonyManager.NETWORK_TYPE_NR -> "5g"; TelephonyManager.NETWORK_TYPE_LTE -> "4g"
        TelephonyManager.NETWORK_TYPE_GPRS, TelephonyManager.NETWORK_TYPE_EDGE, TelephonyManager.NETWORK_TYPE_GSM, TelephonyManager.NETWORK_TYPE_CDMA, TelephonyManager.NETWORK_TYPE_1xRTT, TelephonyManager.NETWORK_TYPE_IDEN -> "2g"
        TelephonyManager.NETWORK_TYPE_UNKNOWN -> "none"; else -> "3g" }
    private fun simName(slot: Int): String = sys<SubscriptionManager>().let { m -> if (ctx.checkSelfPermission(Manifest.permission.READ_PHONE_STATE) != PackageManager.PERMISSION_GRANTED) (if (slot == 0) tel.simOperatorName else "") else @Suppress("MissingPermission") m.getActiveSubscriptionInfoForSimSlotIndex(slot)?.carrierName?.toString() }.orEmpty()

    /** Da accessibilità o dati di utilizzo; vuoto se nessuno dei due è disponibile. */
    fun foreground(): Pair<String, String> = Bridge.foreground().takeIf { it.first.isNotEmpty() } ?: ((org.autodroid.app.svc.A11yService.instance?.activeRoot()?.packageName?.toString() ?: usageForeground()) to "")
    private fun usageForeground(): String {
        if (!Needs.ok(ctx, Need.USAGE)) return ""
        val t = System.currentTimeMillis(); val ev = sys<android.app.usage.UsageStatsManager>().queryEvents(t - 6 * 3_600_000, t) ?: return ""
        val e = android.app.usage.UsageEvents.Event(); var p = ""
        while (ev.getNextEvent(e)) if (e.eventType == android.app.usage.UsageEvents.Event.ACTIVITY_RESUMED) p = e.packageName
        return p
    }
    @Suppress("DEPRECATION") private fun screen(): Pair<Int, Int> = android.graphics.Point().also { sys<android.hardware.display.DisplayManager>().getDisplay(android.view.Display.DEFAULT_DISPLAY).getRealSize(it) }.let { it.x to it.y }
    fun dark() = ctx.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
    private fun ram() = ActivityManager.MemoryInfo().also { sys<ActivityManager>().getMemoryInfo(it) }
    private fun gb(b: Long) = r2(b / 1073741824.0)
    private fun stat(f: (StatFs) -> Long): () -> Long = { f(StatFs(Environment.getDataDirectory().path)) }
    private fun ext(f: (StatFs) -> Long): Long? = ctx.getExternalFilesDirs(null).getOrNull(1)?.let { f(StatFs(it.path)) }
    private fun int(system: String) = Settings.System.getInt(ctx.contentResolver, system)
    private fun onOff(b: Boolean) = if (b) "on" else "off"

    init {
        v("hour_0", "Ora (00-23)", "Hour (00-23)") { p2(now().hour) }; v("hour", "Ora (0-23)", "Hour (0-23)") { now().hour }
        v("hour12", "Ora (1-12)", "Hour (1-12)") { (now().hour + 11) % 12 + 1 }; v("am_pm", "am o pm", "am or pm") { if (now().hour < 12) "am" else "pm" }
        v("minute", "Minuti (00-59)", "Minute (00-59)") { p2(now().minute) }; v("minute_no_zero", "Minuti senza zero", "Minute, no zero") { now().minute }
        v("second", "Secondi (00-59)", "Second (00-59)") { p2(now().second) }; v("second_no_zero", "Secondi senza zero", "Second, no zero") { now().second }
        v("dayofweek", "Giorno della settimana", "Day of week") { now().dayOfWeek.getDisplayName(TextStyle.FULL_STANDALONE, Locale.getDefault()) }
        v("dayofweek_en", "Giorno in inglese", "Day of week in English") { now().dayOfWeek.getDisplayName(TextStyle.FULL, Locale.ENGLISH) }; v("dayofweek_short_en", "Giorno in inglese, breve", "Short English day") { now().dayOfWeek.getDisplayName(TextStyle.SHORT, Locale.ENGLISH) }
        v("dayofweek_num_mon", "Giorno come numero (lunedì = 1)", "Day number (Monday = 1)") { now().dayOfWeek.value }; v("dayofweek_num_sun", "Giorno come numero (domenica = 1)", "Day number (Sunday = 1)") { now().dayOfWeek.value % 7 + 1 }
        v("dayofmonth", "Giorno del mese (01-31)", "Day of month (01-31)") { p2(now().dayOfMonth) }; v("dayofmonth_no_zero", "Giorno del mese senza zero", "Day of month, no zero") { now().dayOfMonth }
        v("month", "Nome del mese", "Month name") { now().month.getDisplayName(TextStyle.FULL_STANDALONE, Locale.getDefault()) }
        v("month_digit", "Mese (01-12)", "Month (01-12)") { p2(now().monthValue) }; v("month_digit_no_zero", "Mese senza zero", "Month, no zero") { now().monthValue }
        v("year", "Anno", "Year") { now().year }; v("week_of_year", "Settimana dell'anno", "Week of year") { now().get(WeekFields.ISO.weekOfWeekBasedYear()) }
        v("datetime", "Data e ora complete", "Date and time") { now().format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")) }
        note("date=dd/MM/yyyy", "Data nel formato scelto", "Date in a custom format"); note("time=HH:mm", "Ora nel formato scelto", "Time in a custom format")
        v("system_time", "Secondi Unix", "Unix time (seconds)") { (System.currentTimeMillis() / 1000).toDouble() }; v("system_time_ms", "Millisecondi Unix", "Unix time (ms)") { System.currentTimeMillis().toDouble() }
        v("next_sunrise_time", "Prossima alba", "Next sunrise") { sun(true)?.let { "${p2(it.hour)}:${p2(it.minute)}" } }; v("next_sunset_time", "Prossimo tramonto", "Next sunset") { sun(false)?.let { "${p2(it.hour)}:${p2(it.minute)}" } }
        v("next_sunrise_timestamp", "Prossima alba (Unix)", "Next sunrise (Unix)") { sun(true)?.toEpochSecond()?.toDouble() }; v("next_sunset_timestamp", "Prossimo tramonto (Unix)", "Next sunset (Unix)") { sun(false)?.toEpochSecond()?.toDouble() }
        v("uptime", "Tempo dall'accensione", "Uptime") { hms(SystemClock.elapsedRealtime() / 1000) }; v("uptime_secs", "Secondi dall'accensione", "Uptime in seconds") { (SystemClock.elapsedRealtime() / 1000).toDouble() }

        v("battery", "Batteria (%)", "Battery level (%)") { batteryLevel() }; alias("battery_int", "battery")
        v("battery_temp", "Temperatura batteria (°C)", "Battery temperature (°C)") { batteryTemp().takeIf { !it.isNaN() } }
        v("battery_voltage", "Tensione batteria (V)", "Battery voltage (V)") { bi(BatteryManager.EXTRA_VOLTAGE).let { if (it > 100) it / 1000.0 else it.toDouble() } }
        v("battery_current_now", "Corrente della batteria (mA)", "Battery current (mA)") { milliamps(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW) }; v("battery_current_average", "Corrente media (mA)", "Average current (mA)") { milliamps(BatteryManager.BATTERY_PROPERTY_CURRENT_AVERAGE) }
        v("charging_wattage", "Potenza di ricarica (W)", "Charging power (W)") { if (plug() == "none") 0.0 else r2(Math.abs(milliamps(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW)) / 1000 * bi(BatteryManager.EXTRA_VOLTAGE) / 1000) }
        v("power", "In carica (on/off)", "Power connected (on/off)") { onOff(plug() != "none") }; v("battery_plug_type", "Tipo di alimentazione", "Charger type") { plug() }
        v("battery_status", "Stato della batteria", "Battery status") { when (bi(BatteryManager.EXTRA_STATUS)) { 2 -> tr("In carica", "Charging"); 3 -> tr("In uso", "Discharging"); 4 -> tr("Non in carica", "Not charging"); 5 -> tr("Carica", "Full"); else -> tr("Sconosciuto", "Unknown") } }
        v("battery_health", "Salute della batteria", "Battery health") { when (bi(BatteryManager.EXTRA_HEALTH)) { 2 -> tr("Buona", "Good"); 3 -> tr("Surriscaldata", "Overheat"); 4 -> tr("Esaurita", "Dead"); 5 -> tr("Sovratensione", "Over voltage"); 7 -> tr("Fredda", "Cold"); else -> tr("Sconosciuta", "Unknown") } }
        v("battery_cycle_count", "Cicli di carica", "Charge cycles") { if (Build.VERSION.SDK_INT >= 34) bi(BatteryManager.EXTRA_CYCLE_COUNT) else -1 }
        v("charge_time_remaining", "Tempo alla carica completa", "Time until full") { bm.computeChargeTimeRemaining().takeIf { it > 0 }?.let { hms(it / 1000) } }; v("charge_time_remaining_secs", "Secondi alla carica completa", "Seconds until full") { bm.computeChargeTimeRemaining().let { if (it <= 0) -1.0 else (it / 1000).toDouble() } }
        v("battery_saver", "Risparmio energetico (on/off)", "Battery saver (on/off)") { onOff(sys<PowerManager>().isPowerSaveMode) }

        v("wifi_on", "Wi-Fi acceso (on/off)", "Wi-Fi enabled (on/off)") { onOff(wifiOn()) }; v("ssid", "Nome della rete Wi-Fi", "Wi-Fi network name") { ssid() }
        v("wifi_strength", "Segnale Wi-Fi (dBm)", "Wi-Fi signal (dBm)") { if (wifiConnected()) wifiInfo()?.rssi else null }
        v("ip", "Indirizzo IP locale", "Local IP address") { ip4() }; v("ip6", "Indirizzo IPv6", "IPv6 address") { ip6() }
        v("network_type", "Tipo di rete attiva", "Active network type") { caps().let { c -> when { c == null -> "none"; c.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"; c.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "cell"; c.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "ethernet"; c.hasTransport(NetworkCapabilities.TRANSPORT_VPN) -> "vpn"; else -> "other" } } }
        v("bluetooth_on", "Bluetooth acceso (on/off)", "Bluetooth enabled (on/off)") { onOff(btOn()) }; alias("bluetooth", "bluetooth_on")
        v("bluetooth_devices", "Dispositivi Bluetooth collegati", "Connected Bluetooth devices") { btConnected().joinToString(", ") { it.second } }
        v("airplane", "Modalità aereo (on/off)", "Airplane mode (on/off)") { onOff(Settings.Global.getInt(ctx.contentResolver, Settings.Global.AIRPLANE_MODE_ON, 0) == 1) }
        v("cell_connection_type", "Rete mobile (2g-5g)", "Mobile network (2g-5g)") { cellType() }; v("cell_signal_strength", "Segnale mobile (dBm)", "Mobile signal (dBm)") { tel.signalStrength?.cellSignalStrengths?.firstOrNull { it.dbm != Int.MAX_VALUE }?.dbm }
        v("cell_id", "Cella telefonica", "Cell ID") { cellId() }; v("mcc", "Codice paese dell'operatore", "Mobile country code") { tel.networkOperator?.take(3) }; v("mnc", "Codice rete dell'operatore", "Mobile network code") { tel.networkOperator?.drop(3) }
        v("sim_operator_name", "Operatore SIM 1", "SIM 1 operator") { simName(0) }; v("sim2_operator_name", "Operatore SIM 2", "SIM 2 operator") { simName(1) }
        v("http_server_port", "Porta del server HTTP", "HTTP server port") { Store.setting("http_port").ifBlank { "8765" } }

        v("vol_music", "Volume multimediale (%)", "Media volume (%)", vol(AudioManager.STREAM_MUSIC)); v("vol_ring", "Volume suoneria (%)", "Ringer volume (%)", vol(AudioManager.STREAM_RING)); v("vol_notif", "Volume notifiche (%)", "Notification volume (%)", vol(AudioManager.STREAM_NOTIFICATION))
        v("vol_alarm", "Volume sveglia (%)", "Alarm volume (%)", vol(AudioManager.STREAM_ALARM)); v("vol_system", "Volume di sistema (%)", "System volume (%)", vol(AudioManager.STREAM_SYSTEM)); v("vol_call", "Volume chiamata (%)", "Call volume (%)", vol(AudioManager.STREAM_VOICE_CALL)); v("vol_accessibility", "Volume accessibilità (%)", "Accessibility volume (%)", vol(AudioManager.STREAM_ACCESSIBILITY))
        v("ringer_mode", "Modalità suoneria", "Ringer mode") { when (audio.ringerMode) { AudioManager.RINGER_MODE_SILENT -> "silent"; AudioManager.RINGER_MODE_VIBRATE -> "vibrate"; else -> "normal" } }
        v("music_active", "Musica in riproduzione", "Music playing") { audio.isMusicActive }

        v("device_name", "Nome del dispositivo", "Device name") { Settings.Global.getString(ctx.contentResolver, Settings.Global.DEVICE_NAME) ?: Build.MODEL }; v("device_manufacturer", "Produttore", "Manufacturer") { Build.MANUFACTURER }; v("device_model", "Modello", "Model") { Build.MODEL }
        v("android_version", "Versione di Android", "Android version") { Build.VERSION.RELEASE }; v("android_version_sdk", "Livello API", "API level") { Build.VERSION.SDK_INT }
        v("language_code", "Lingua", "Language code") { Locale.getDefault().language }; v("country_code", "Paese", "Country code") { Locale.getDefault().country }
        v("screen_on", "Schermo acceso", "Screen on") { sys<PowerManager>().isInteractive }; v("screen_locked", "Schermo bloccato", "Screen locked") { Kit.locked() }
        v("screen_res", "Risoluzione schermo", "Screen resolution") { screen().let { "${it.first},${it.second}" } }; v("screen_res_x", "Larghezza schermo (px)", "Screen width (px)") { screen().first }; v("screen_res_y", "Altezza schermo (px)", "Screen height (px)") { screen().second }
        v("screen_timeout", "Spegnimento schermo (secondi)", "Screen timeout (seconds)") { int(Settings.System.SCREEN_OFF_TIMEOUT) / 1000 }; v("current_brightness", "Luminosità (0-255)", "Brightness (0-255)") { int(Settings.System.SCREEN_BRIGHTNESS) }
        v("dark_theme", "Tema scuro (on/off)", "Dark theme (on/off)") { onOff(dark()) }; v("torch", "Torcia (on/off)", "Torch (on/off)") { onOff(Bridge.torchOn) }
        v("fg_app_name", "App in primo piano", "Foreground app") { foreground().first.let { if (it.isEmpty()) "" else Kit.appName(it) } }; v("fg_app_package", "Pacchetto in primo piano", "Foreground package") { foreground().first }; v("fg_activity_class", "Schermata in primo piano", "Foreground activity") { foreground().second }
        v("clipboard", "Appunti (leggibili solo con AutoDroid aperto)", "Clipboard (readable only while AutoDroid is open)") { sys<ClipboardManager>().primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(ctx)?.toString() }

        v("ram_total", "RAM totale (GB)", "Total RAM (GB)") { gb(ram().totalMem) }; v("ram_available", "RAM libera (GB)", "Available RAM (GB)") { gb(ram().availMem) }
        val total = stat { it.totalBytes }; val free = stat { it.availableBytes }
        v("storage_internal_total", "Memoria totale (GB)", "Total storage (GB)") { gb(total()) }; v("storage_internal_free", "Memoria libera (GB)", "Free storage (GB)") { gb(free()) }
        v("storage_internal_total_bytes", "Memoria totale (byte)", "Total storage (bytes)") { total().toDouble() }; v("storage_internal_free_bytes", "Memoria libera (byte)", "Free storage (bytes)") { free().toDouble() }
        v("storage_external_total", "Scheda SD totale (GB)", "SD card total (GB)") { ext { it.totalBytes }?.let(::gb) }; v("storage_external_free", "Scheda SD libera (GB)", "SD card free (GB)") { ext { it.availableBytes }?.let(::gb) }

        v("last_loc_latlong", "Ultima posizione (lat,lon)", "Last location (lat,lon)", loc { "${it.latitude},${it.longitude}" }); v("last_loc_lat", "Ultima latitudine", "Last latitude", loc { it.latitude }); v("last_loc_long", "Ultima longitudine", "Last longitude", loc { it.longitude })
        v("last_loc_alt", "Ultima altitudine (m)", "Last altitude (m)", loc { r2(it.altitude) }); v("last_loc_accuracy", "Precisione (m)", "Accuracy (m)", loc { r2(it.accuracy.toDouble()) })
        v("last_loc_link", "Link alla mappa (OpenStreetMap)", "Map link (OpenStreetMap)", loc { Geo.osm(it.latitude, it.longitude) }); v("last_loc_link_google", "Link alla mappa (Google Maps)", "Map link (Google Maps)", loc { Geo.google(it.latitude, it.longitude) })
        v("last_loc_age_timestamp", "Momento dell'ultima posizione (Unix)", "Last location time (Unix)", loc { (it.time / 1000).toDouble() }); v("last_loc_speed_kmh", "Velocità (km/h)", "Speed (km/h)", loc { r2(it.speed * 3.6) }); v("last_loc_speed_mph", "Velocità (mph)", "Speed (mph)", loc { r2(it.speed * 2.23694) })

        v("macro_count", "Numero di macro", "Number of macros") { Store.macros.value.size }; v("macro_enabled_count", "Macro attive", "Enabled macros") { Store.macros.value.count { it.enabled } }; v("global_variable_count", "Variabili globali", "Global variables") { Store.globals.value.size }
        v("app_version", "Versione di AutoDroid", "AutoDroid version") { BuildConfig.VERSION_NAME }; v("guid", "Identificatore casuale", "Random ID") { java.util.UUID.randomUUID().toString() }; v("random", "Numero casuale 0-99", "Random number 0-99") { (0..99).random() }
        // Risolti da core/Magic: qui servono solo per l'elenco.
        for ((t, i, e) in listOf("macro_name|Nome della macro|Macro name", "macro_category|Categoria della macro|Macro category", "trigger_that_fired|Trigger scattato|Trigger that fired",
            "loop_iteration|Numero del giro (nei cicli)|Loop iteration", "iterator_value|Elemento corrente (Per ogni)|Current item (For each)", "iterator_array_index|Posizione corrente (Per ogni)|Current index (For each)", "iterator_dictionary_key|Chiave corrente (Per ogni)|Current key (For each)",
            "v=nome|Valore di una variabile|Variable value", "v=nome[chiave]|Elemento di un elenco o dizionario|List or dictionary entry", "size=nome|Numero di elementi|Number of entries", "strlen=nome|Lunghezza del testo|Text length", "vjson=nome|Variabile in formato JSON|Variable as JSON",
            "eval=1+2|Risultato di un calcolo|Calculation result", "stopwatch=nome|Secondi di un cronometro|Stopwatch, in seconds", "stopwatch_time=nome|Tempo di un cronometro|Stopwatch time", "duration=3600|Secondi come ore:minuti:secondi|Seconds as h:m:s", "setting_system=chiave|Impostazione di sistema|System setting", "setting_secure=chiave|Impostazione protetta|Secure setting", "setting_global=chiave|Impostazione globale|Global setting").map { it.split("|") }) note(t, i, e)
    }
}
