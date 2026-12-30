package org.autodroid.app.engine

import android.Manifest
import android.annotation.SuppressLint
import android.app.NotificationManager
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.hardware.Sensor
import android.hardware.usb.UsbManager
import android.location.LocationManager
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.net.NetworkCapabilities
import android.nfc.NfcAdapter
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.telephony.TelephonyManager
import android.view.accessibility.AccessibilityWindowInfo
import java.time.*
import org.autodroid.app.core.*
import org.autodroid.app.engine.Kit.constraint
import org.autodroid.app.engine.Kit.ctx
import org.autodroid.app.engine.Kit.io
import org.autodroid.app.engine.Kit.need
import org.autodroid.app.engine.Kit.required
import org.autodroid.app.engine.Kit.sys
import org.autodroid.app.engine.Kit.want

private val state = onOff(toggle = false)
private val op = choice("op", "Confronto", "Compare", *comparators)
private val opNum = choice("op", "Confronto", "Compare", *(comparators.filterNot { it.startsWith("contains") || it.startsWith("=~") }.toTypedArray()))
private fun Args.cmp(actual: Double, k: String = "value"): Boolean { if (actual.isNaN()) fail(tr("Valore non disponibile", "Value not available")); return compare(actual, this["op"], num(k)) }
private val yesNo = choice("is", "Condizione", "Condition", "yes|Sì|Yes", "no|No|No")
private fun Args.isYes(b: Boolean) = (this["is"] != "no") == b

/** Vero se [now] è di giorno; gli scostamenti in minuti spostano alba e tramonto. */
internal fun isDaytime(now: ZonedDateTime, lat: Double, lon: Double, offRise: Long, offSet: Long): Boolean {
    val d = now.toLocalDate(); val r = Schedule.sun(d, lat, lon, true, now.zone); val s = Schedule.sun(d, lat, lon, false, now.zone)
    // Ai poli il sole può non sorgere o non tramontare: decide la stagione.
    if (r == null || s == null) return (now.monthValue in 4..9) == (lat > 0)
    return now >= r.plusMinutes(offRise) && now < s.plusMinutes(offSet)
}
/** Giorno del mese: elenco "1,15,20-25,ultimo". */
internal fun dayMatches(spec: String, d: LocalDate): Boolean = spec.split(",").map { it.trim().lowercase() }.filter { it.isNotEmpty() }.any { p ->
    if (p in setOf("ultimo", "last", "0")) d.dayOfMonth == d.lengthOfMonth() else { val a = p.substringBefore("-").trim().toIntOrNull(); val b = p.substringAfter("-").trim().toIntOrNull(); if (a == null || b == null) fail(tr("Giorno non valido", "Invalid day") + ": $p"); d.dayOfMonth in a..b }
}

fun registerConstraints() { logicConstraints(); timeConstraints(); connectivityConstraints(); deviceConstraints(); audioConstraints(); sensorConstraints(); appConstraints(); macroConstraints(); stopwatchConstraints(); carConstraints(); pluginConstraints(); sceneConstraints() }

private fun logicConstraints() {
    val c = Cat.FLOW; val never: suspend (Args) -> Boolean = { fail("Gestito dall'Engine") }
    constraint("and", c, "Tutte queste condizioni", "All of these", container = true, check = never)
    constraint("or", c, "Almeno una di queste", "Any of these", container = true, check = never)
    constraint("xor", c, "Esattamente una di queste", "Exactly one of these", container = true, check = never)
    constraint("not", c, "Nessuna di queste", "None of these", container = true, check = never)
    constraint("compare", Cat.DATA, "Confronta due valori", "Compare two values", text("a", "Primo valore", "First value", hint = "{battery}"), op, text("b", "Secondo valore", "Second value")) { a -> compare(a["a"], a["op"], a["b"]) }
    constraint("expression", Cat.DATA, "Espressione vera", "Expression is true", Field("expr", "Espressione", "Expression", FT.EXPR, hint = "{battery} > 20 && x == 1")) { a -> Magic.eval(a.raw("expr").ifBlank { fail(tr("Manca l'espressione", "Missing expression")) }, a.scope).truthy() }
    constraint("variable", Cat.DATA, "Valore di una variabile", "Variable value", Field("var", "Variabile", "Variable", FT.VAR), op, text("value", "Valore", "Value")) { a -> if (a.raw("var").isBlank()) fail(tr("Scegli la variabile", "Choose the variable")); compare(Magic.variable(a.raw("var"), a.scope), a["op"], a["value"]) }
}

@SuppressLint("MissingPermission")
private fun timeConstraints() {
    val c = Cat.TIME
    constraint("time_range", c, "Fascia oraria", "Time range", time("from", "Dalle", "From", "08:00"), time("to", "Alle", "To", "20:00")) { a -> Schedule.inRange(LocalTime.now(), Schedule.time(a["from"]), Schedule.time(a["to"])) }
    constraint("weekday", c, "Giorno della settimana", "Day of week", Field("days", "Giorni", "Days", FT.DAYS, "1,2,3,4,5")) { a -> Schedule.days(a["days"]).let { it.isEmpty() || LocalDate.now().dayOfWeek.value in it } }
    constraint("day_of_month", c, "Giorno del mese", "Day of month", text("days", "Giorni (es. 1,15,20-25,ultimo)", "Days (e.g. 1,15,20-25,last)", "1")) { a -> dayMatches(a["days"], LocalDate.now()) }
    val names = tr("gennaio febbraio marzo aprile maggio giugno luglio agosto settembre ottobre novembre dicembre", "January February March April May June July August September October November December").split(" ")
    constraint("month", c, "Mese dell'anno", "Month of year", choice("from", "Da", "From", *names.mapIndexed { i, s -> "${i + 1}|$s" }.toTypedArray()), choice("to", "A", "To", *names.mapIndexed { i, s -> "${i + 1}|$s" }.toTypedArray())) { a -> val m = LocalDate.now().monthValue; val f = a.int("from", 1); val t = a.int("to", 1); if (f <= t) m in f..t else m >= f || m <= t }
    constraint("sun_range", c, "Giorno o notte", "Day or night", choice("when", "Quando", "When", "day|Dall'alba al tramonto|Sunrise to sunset", "night|Dal tramonto all'alba|Sunset to sunrise"), numb("rise", "Sposta l'alba di (minuti)", "Shift sunrise by (minutes)", "0"), numb("set", "Sposta il tramonto di (minuti)", "Shift sunset by (minutes)", "0"),
        Field("place", "Luogo (vuoto = ultima posizione nota)", "Place (empty = last known location)", FT.PLACE), needs = setOf(Need.LOCATION)) { a ->
        val (la, lo) = if (a["place"].isNotBlank()) Probe.place(a["place"]).let { it.first to it.second } else { need(Need.LOCATION); SystemValues.lastLocation()?.let { it.latitude to it.longitude } ?: fail(tr("Posizione sconosciuta: indica un luogo", "Unknown location: set a place")) }
        (a["when"] == "day") == isDaytime(ZonedDateTime.now(), la, lo, a.num("rise").toLong(), a.num("set").toLong())
    }
    constraint("uptime", c, "Tempo dall'accensione", "Time since boot", opNum, numb("value", "Minuti", "Minutes", "5")) { a -> a.cmp(SystemClock.elapsedRealtime() / 60000.0) }
    constraint("calendar_busy", c, "Evento in calendario adesso", "Calendar event now", text("filter", "Titolo contiene (vuoto = qualsiasi)", "Title contains (empty = any)"), flag("busy", "Solo eventi che mi segnano occupato", "Only events marked busy", true), flag("allday", "Considera anche gli eventi di un giorno intero", "Include all-day events"), yesNo, needs = setOf(Need.CALENDAR)) { a ->
        need(Need.CALENDAR); val t = System.currentTimeMillis()
        a.isYes(io { calendarEvents(t, t + 1000) }.any { e -> (!a.bool("busy") || e["busy"] == true) && (a.bool("allday") || e["all_day"] != true) && textMatch("contains", e["title"].show(), a["filter"]) })
    }
}

private fun connectivityConstraints() {
    val c = Cat.CONN; val loc = setOf(Need.LOCATION, Need.BG_LOCATION)
    constraint("wifi", c, "Wi-Fi", "Wi-Fi", choice("state", "Stato", "State", "connected|Collegato|Connected", "disconnected|Non collegato|Disconnected", "ssid|Collegato a una di queste reti|Connected to one of these", "notssid|Non collegato a queste reti|Not connected to these", "on|Acceso|Turned on", "off|Spento|Turned off"),
        text("ssid", "Nomi delle reti (separati da virgola)", "Network names (comma separated)", showIf = "state" to setOf("ssid", "notssid")), needs = loc) { a ->
        when (val s = a["state"]) {
            "on" -> SystemValues.wifiOn(); "off" -> !SystemValues.wifiOn(); "connected" -> SystemValues.wifiConnected(); "disconnected" -> !SystemValues.wifiConnected()
            else -> { val l = a["ssid"].split(",").map { it.trim() }.filter { it.isNotEmpty() }; if (l.isEmpty()) fail(tr("Indica il nome della rete", "Enter the network name"))
                if (!SystemValues.wifiConnected()) return@constraint s == "notssid"
                val now = SystemValues.ssid(); if (now.isEmpty()) fail(tr("Nome della rete non leggibile: servono il permesso di posizione «Consenti sempre» e la posizione attiva", "Network name unreadable: needs location permission “Allow all the time” and location on"))
                (now in l) == (s == "ssid") }
        }
    }
    constraint("bluetooth", c, "Bluetooth", "Bluetooth", choice("state", "Stato", "State", "connected|Dispositivo collegato|Device connected", "disconnected|Dispositivo non collegato|Device not connected", "on|Acceso|Turned on", "off|Spento|Turned off"), Field("device", "Dispositivo (vuoto = qualsiasi)", "Device (empty = any)", FT.BT, showIf = "state" to setOf("connected", "disconnected")), needs = setOf(Need.BT)) { a ->
        when (a["state"]) { "on" -> SystemValues.btOn(); "off" -> !SystemValues.btOn()
            else -> { need(Need.BT); val w = a["device"].split(",").map { it.trim() }.filter { it.isNotEmpty() }; SystemValues.btConnected().any { (ad, nm) -> w.isEmpty() || w.any { it.equals(ad, true) || it.equals(nm, true) } } == (a["state"] == "connected") } }
    }
    constraint("network", c, "Tipo di connessione", "Connection type", choice("type", "Tipo", "Type", "any|Internet disponibile|Internet available", "none|Nessuna connessione|No connection", "wifi|Wi-Fi|Wi-Fi", "cell|Rete mobile|Mobile data", "ethernet|Cavo Ethernet|Ethernet", "unmetered|Senza limiti di traffico|Unmetered")) { a ->
        val n = SystemValues.caps(); fun t(x: Int) = n?.hasTransport(x) == true
        when (a["type"]) { "any" -> n?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true; "none" -> n == null; "wifi" -> t(NetworkCapabilities.TRANSPORT_WIFI); "cell" -> t(NetworkCapabilities.TRANSPORT_CELLULAR); "ethernet" -> t(NetworkCapabilities.TRANSPORT_ETHERNET); else -> n?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) == true }
    }
    constraint("vpn", c, "VPN", "VPN", state) { a -> a.want(SystemValues.anyCaps { it.hasTransport(NetworkCapabilities.TRANSPORT_VPN) }) }
    constraint("airplane", c, "Modalità aereo", "Airplane mode", state) { a -> a.want(airplaneOn()) }
    constraint("nfc", c, "NFC", "NFC", state) { a -> a.want((NfcAdapter.getDefaultAdapter(ctx) ?: fail(tr("NFC non presente", "NFC not available"))).isEnabled) }
    constraint("ip", c, "Indirizzo IP del telefono", "Phone IP address", matchMode(), text("value", "Valore", "Value", hint = "192.168.1.")) { a -> io { textMatch(a["mode"], SystemValues.ip4(), a["value"]) } }
    constraint("roaming", c, "Roaming", "Roaming", state) { a -> a.want(sys<TelephonyManager>().isNetworkRoaming) }
    constraint("hotspot", c, "Hotspot Wi-Fi", "Wi-Fi hotspot", state) { a -> a.want(hotspotOn() ?: fail(tr("Stato dell'hotspot non leggibile su questo telefono", "Hotspot state unreadable on this phone"))) }
    constraint("cell_tower", c, "Cella telefonica", "Cell tower", text("ids", "Codici delle celle (separati da virgola)", "Cell IDs (comma separated)", hint = "{cell_id}"), yesNo, needs = loc) { a -> need(Need.LOCATION); val id = SystemValues.cellId(); if (id.isEmpty()) fail(tr("Cella non leggibile", "Cell not readable")); a.isYes(id in a.required("ids").split(",").map { it.trim() }) }
}

private fun deviceConstraints() {
    val c = Cat.DEVICE; val s = Cat.SCREEN
    constraint("battery", c, "Livello della batteria", "Battery level", opNum, numb("value", "Percentuale", "Percent", "20")) { a -> a.cmp(SystemValues.batteryLevel().toDouble()) }
    constraint("battery_temp", c, "Temperatura della batteria", "Battery temperature", opNum, numb("value", "Gradi °C", "Degrees °C", "40")) { a -> a.cmp(SystemValues.batteryTemp()) }
    constraint("power", c, "Alimentazione", "Power", choice("state", "Stato", "State", "on|In carica|Connected", "off|Non in carica|Disconnected", "ac|Alimentatore|AC charger", "usb|USB|USB", "wireless|Senza fili|Wireless")) { a -> val p = SystemValues.plug(); when (val s = a["state"]) { "on" -> p != "none"; "off" -> p == "none"; else -> p == s } }
    constraint("battery_saver", c, "Risparmio energetico", "Battery saver", state) { a -> a.want(sys<PowerManager>().isPowerSaveMode) }
    constraint("dark_theme", s, "Tema scuro", "Dark theme", state) { a -> a.want(SystemValues.dark()) }
    constraint("torch", c, "Torcia", "Torch", state) { a -> a.want(Probe.torch() ?: false) }
    constraint("setting", c, "Impostazione di Android", "Android setting", choice("table", "Gruppo", "Table", "system|Sistema|System", "secure|Protette|Secure", "global|Globali|Global"), text("key", "Nome", "Key"), op, text("value", "Valore", "Value")) { a ->
        val k = a.required("key").trim(); val r = ctx.contentResolver; compare(when (a["table"]) { "secure" -> Settings.Secure.getString(r, k); "global" -> Settings.Global.getString(r, k); else -> Settings.System.getString(r, k) }, a["op"], a["value"])
    }
    constraint("usb_device", c, "Dispositivo USB collegato", "USB device connected", text("name", "Nome contiene (vuoto = qualsiasi)", "Name contains (empty = any)"), yesNo) { a -> a.isYes(sys<UsbManager>().deviceList.values.any { textMatch("contains", listOfNotNull(it.productName, it.manufacturerName, it.deviceName).joinToString(" "), a["name"]) }) }
    constraint("screen", s, "Schermo", "Screen", choice("state", "Stato", "State", "on|Acceso|On", "off|Spento|Off")) { a -> a.want(Kit.interactive()) }
    constraint("locked", s, "Blocco schermo", "Screen lock", choice("state", "Stato", "State", "on|Bloccato|Locked", "off|Sbloccato|Unlocked")) { a -> a.want(Kit.locked()) }
    constraint("orientation", s, "Orientamento", "Orientation", choice("is", "Orientamento", "Orientation", "portrait|Verticale|Portrait", "landscape|Orizzontale|Landscape")) { a -> (ctx.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE) == (a["is"] == "landscape") }
    constraint("auto_rotate", s, "Rotazione automatica", "Auto-rotate", state) { a -> a.want(Settings.System.getInt(ctx.contentResolver, Settings.System.ACCELEROMETER_ROTATION, 0) == 1) }
    constraint("brightness", s, "Luminosità", "Brightness", opNum, numb("value", "Percentuale", "Percent", "50")) { a -> a.cmp(Settings.System.getInt(ctx.contentResolver, Settings.System.SCREEN_BRIGHTNESS) / 2.55) }
    constraint("keyboard", s, "Tastiera sullo schermo", "On-screen keyboard", choice("state", "Stato", "State", "on|Visibile|Visible", "off|Nascosta|Hidden"), needs = setOf(Need.A11Y)) { a -> a.want(Kit.a11y().windows.orEmpty().any { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD }) }
}

private val BT_OUT = setOfNotNull(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, AudioDeviceInfo.TYPE_BLUETOOTH_SCO, AudioDeviceInfo.TYPE_HEARING_AID, AudioDeviceInfo.TYPE_BLE_HEADSET, AudioDeviceInfo.TYPE_BLE_SPEAKER)
private val WIRED = setOf(AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_WIRED_HEADPHONES, AudioDeviceInfo.TYPE_USB_HEADSET, AudioDeviceInfo.TYPE_LINE_ANALOG)

private fun audioConstraints() {
    val c = Cat.AUDIO; fun m() = sys<AudioManager>()
    constraint("headset", c, "Cuffie", "Headphones", choice("type", "Tipo", "Type", "any|Qualsiasi|Any", "wired|Con filo|Wired", "bluetooth|Bluetooth|Bluetooth"), choice("state", "Stato", "State", "on|Collegate|Connected", "off|Scollegate|Disconnected")) { a ->
        val t = m().getDevices(AudioManager.GET_DEVICES_OUTPUTS).map { it.type }; val w = t.any { it in WIRED }; val b = t.any { it in BT_OUT }; a.want(when (a["type"]) { "wired" -> w; "bluetooth" -> b; else -> w || b })
    }
    constraint("music", c, "Musica in riproduzione", "Music playing", state) { a -> a.want(m().isMusicActive) }
    constraint("volume", c, "Livello del volume", "Volume level", streamField, opNum, numb("value", "Percentuale", "Percent", "50")) { a -> a.cmp(SystemValues.volume(streams.getValue(a["stream"])).toDouble()) }
    constraint("ringer", c, "Modalità suoneria", "Ringer mode", choice("mode", "Modalità", "Mode", "normal|Suoneria|Ring", "vibrate|Vibrazione|Vibrate", "silent|Silenzioso|Silent")) { a -> SystemValues.get("ringer_mode") == a["mode"] }
    constraint("dnd", c, "Non disturbare", "Do Not Disturb", choice("state", "Stato", "State", "on|Attivo|On", "off|Disattivo|Off", "priority|Solo priorità|Priority only", "alarms|Solo sveglie|Alarms only", "none|Silenzio totale|Total silence")) { a ->
        val f = sys<NotificationManager>().currentInterruptionFilter; if (f == NotificationManager.INTERRUPTION_FILTER_UNKNOWN) fail(tr("Stato non leggibile", "State unreadable"))
        when (a["state"]) { "off" -> f == NotificationManager.INTERRUPTION_FILTER_ALL; "priority" -> f == NotificationManager.INTERRUPTION_FILTER_PRIORITY; "alarms" -> f == NotificationManager.INTERRUPTION_FILTER_ALARMS; "none" -> f == NotificationManager.INTERRUPTION_FILTER_NONE; else -> f != NotificationManager.INTERRUPTION_FILTER_ALL }
    }
    constraint("mic_used", c, "Microfono in uso", "Microphone in use", state) { a -> a.want(m().activeRecordingConfigurations.isNotEmpty()) }
    @Suppress("DEPRECATION") constraint("speakerphone", c, "Vivavoce", "Speakerphone", state) { a -> a.want(m().isSpeakerphoneOn) }
}

private fun sensorConstraints() {
    val c = Cat.SENSOR
    suspend fun one(t: Int) = Probe.read(Probe.sensor("$t"))
    constraint("light", c, "Luce ambientale", "Ambient light", opNum, numb("value", "Lux", "Lux", "50")) { a -> a.cmp(one(Sensor.TYPE_LIGHT)[0].toDouble()) }
    constraint("proximity", c, "Sensore di prossimità", "Proximity sensor", choice("state", "Stato", "State", "on|Coperto|Covered", "off|Libero|Uncovered")) { a -> val s = Probe.sensor("${Sensor.TYPE_PROXIMITY}"); a.want(Probe.read(s)[0] < minOf(s.maximumRange, 5f)) }
    constraint("facing", c, "Posizione del telefono", "Phone facing", choice("is", "Posizione", "Position", "up|Schermo verso l'alto|Face up", "down|Schermo verso il basso|Face down", "upright|In verticale|Upright")) { a -> val v = one(Sensor.TYPE_ACCELEROMETER); when (a["is"]) { "up" -> v[2] > 8; "down" -> v[2] < -8; else -> v[1] > 7 } }
    constraint("sensor", c, "Valore di un sensore", "Sensor value", Field("sensor", "Sensore", "Sensor", FT.SENSOR), numb("axis", "Quale valore (1 = primo)", "Which value (1 = first)", "1"), opNum, numb("value", "Valore", "Value")) { a -> val v = Probe.read(Probe.sensor(a.required("sensor"))); a.cmp((v.getOrNull(a.int("axis", 1) - 1) ?: fail(tr("Il sensore non ha questo valore", "The sensor does not have this value"))).toDouble()) }
    constraint("location", Cat.LOCATION, "Mi trovo in un luogo", "I am at a place", Field("place", "Luogo", "Place", FT.PLACE), numb("radius", "Raggio in metri (se non indicato nel luogo)", "Radius in metres (if not set in the place)", "150"), yesNo, needs = setOf(Need.LOCATION, Need.BG_LOCATION)) { a ->
        val (la, lo, r) = Probe.place(a.required("place")); val l = Probe.location("any", 15_000, 60_000); a.isYes(Schedule.distance(la, lo, l.latitude, l.longitude) <= (r ?: a.num("radius", 150.0)))
    }
    constraint("gps", Cat.LOCATION, "Posizione attiva", "Location turned on", state) { a -> a.want(sys<LocationManager>().isLocationEnabled) }
}

@Suppress("DEPRECATION") @SuppressLint("MissingPermission")
private fun appConstraints() {
    val c = Cat.APPS; fun enabled(p: String) = runCatching { ctx.packageManager.getApplicationInfo(p, 0).enabled }.getOrNull()
    constraint("app_foreground", c, "App in primo piano", "App in foreground", Field("app", "App", "Apps", FT.APPS), yesNo, needs = setOf(Need.FG_APP)) { a -> val w = with(Kit) { a.pkgs() }; val f = io { SystemValues.foreground().first }; if (f.isEmpty()) fail(tr("App in primo piano sconosciuta: serve l'accessibilità o l'accesso ai dati di utilizzo", "Foreground app unknown: needs accessibility or usage access")); a.isYes(f in w) }
    constraint("app_installed", c, "App installata", "App installed", Field("app", "App", "Apps", FT.APPS), text("pkg", "Oppure nome del pacchetto", "Or package name"), yesNo) { a -> val l = a.list("app") + listOf(a["pkg"].trim()).filter { it.isNotEmpty() }; if (l.isEmpty()) fail(tr("Nessuna app scelta", "No app selected")); a.isYes(l.all { enabled(it) != null }) }
    constraint("app_enabled", c, "App attiva o bloccata", "App enabled or disabled", Field("app", "App", "Apps", FT.APPS), choice("state", "Stato", "State", "on|Attiva|Enabled", "off|Bloccata|Disabled")) { a -> with(Kit) { a.pkgs() }.all { a.want(enabled(it) ?: fail(tr("App non installata", "App not installed") + ": $it")) } }
    constraint("notification", Cat.NOTIF, "Notifica presente", "Notification present", apps(), matchMode(), text("filter", "Titolo o testo (vuoto = qualsiasi)", "Title or text (empty = any)"), yesNo, needs = setOf(Need.LISTENER)) { a -> a.isYes(Notifs.matches(a).isNotEmpty()) }
    constraint("call_state", Cat.COMM, "Stato della chiamata", "Call state", choice("is", "Stato", "State", "idle|Nessuna chiamata|No call", "ringing|Sta squillando|Ringing", "active|Chiamata in corso|In a call"), needs = setOf(Need.PHONE)) { a ->
        if (ctx.checkSelfPermission(Manifest.permission.READ_PHONE_STATE) != PackageManager.PERMISSION_GRANTED) need(Need.PHONE)
        when (sys<TelephonyManager>().callState) { TelephonyManager.CALL_STATE_RINGING -> "ringing"; TelephonyManager.CALL_STATE_OFFHOOK -> "active"; else -> "idle" } == a["is"]
    }
    constraint("sim", Cat.COMM, "SIM", "SIM", choice("state", "Stato", "State", "on|Presente e pronta|Present and ready", "off|Assente|Absent", "operator|Operatore|Operator"), text("name", "Nome dell'operatore contiene", "Operator name contains", showIf = "state" to setOf("operator"))) { a ->
        val t = sys<TelephonyManager>(); if (a["state"] == "operator") textMatch("contains", listOf(SystemValues.get("sim_operator_name"), SystemValues.get("sim2_operator_name")).joinToString(" "), a.required("name")) else a.want(t.simState == TelephonyManager.SIM_STATE_READY)
    }
}

private fun macroConstraints() {
    val c = Cat.MACRO; val macro = Field("macro", "Macro", "Macro", FT.MACRO); fun find(a: Args) = Store.findMacro(a.required("macro")) ?: fail(tr("Macro inesistente", "Macro not found"))
    constraint("macro_enabled", c, "Macro attiva o disattivata", "Macro enabled or disabled", macro, state) { a -> a.want(find(a).enabled) }
    constraint("macro_running", c, "Macro in esecuzione", "Macro running", macro, yesNo) { a -> a.isYes(find(a).id in Engine.runningIds.value) }
    constraint("macro_recent", c, "Macro eseguita di recente", "Macro ran recently", macro, numb("seconds", "Negli ultimi (secondi)", "In the last (seconds)", "60"), yesNo) { a -> val t = Engine.lastRun[find(a).id]; a.isYes(t != null && System.currentTimeMillis() - t <= a.num("seconds", 60.0) * 1000) }
    constraint("trigger_fired", c, "Trigger che ha avviato la macro", "Trigger that started the macro", text("trigger", "Nome del trigger, oppure la sua posizione (1 = primo)", "Trigger name, or its position (1 = first)")) { a ->
        val w = a.required("trigger").trim(); val e = a.scope.event; val i = w.toIntOrNull()
        if (i != null) a.scope.macro?.triggers?.getOrNull(i - 1)?.id.let { it != null && it == e?.get("trigger_id") } else e != null && (w == e["trigger_id"] || w.equals(e.type, true) || textMatch("contains", e["trigger_that_fired"], w))
    }
    constraint("mqtt_value", Cat.WEB, "Ultimo valore MQTT", "Last MQTT value", text("topic", "Argomento", "Topic"), op, text("value", "Valore", "Value"), needs = setOf(Need.MQTT)) { a -> compare(Bridge.mqttLast(a.required("topic")) ?: fail(tr("Nessun valore ricevuto finora per questo argomento", "No value received yet for this topic")), a["op"], a["value"]) }
    constraint("shizuku", Cat.DEVICE, "Shizuku pronto", "Shizuku ready", state) { a -> a.want(Shell.shizukuGranted()) }
    constraint("root", Cat.DEVICE, "Root utilizzabile", "Root available", state) { a -> a.want(Shell.useRoot) }
}
