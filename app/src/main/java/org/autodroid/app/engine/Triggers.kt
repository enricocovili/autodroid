package org.autodroid.app.engine

import org.autodroid.app.core.*
import org.autodroid.app.core.Cat.*

/*
 * Catalogo dei trigger. Convenzioni degli eventi:
 * - "trigger_id": evento mirato, vale solo per il nodo con quell'id;
 * - "state": nuovo stato nei trigger acceso/spento e simili;
 * - "x" e "x_prev": valore e valore precedente nei trigger a soglia, così il confronto resta senza stato.
 */

internal typealias Match = (Args, Event) -> Boolean

internal fun trig(type: String, cat: Cat, it: String, en: String, vararg f: Field, needs: Set<Need> = emptySet(), gives: String = "", match: Match? = null) =
    Registry.add(Def(Kind.TRIGGER, type, cat, it, en, f.toList(), needs, gives.split(" ").filter { s -> s.isNotEmpty() }, match = match))

private val targeted: Match = { a, e -> e["trigger_id"] == a.node.id }
private fun state(a: Args, e: Event, k: String = "state") = a.raw(k).let { it == "any" || it == e["state"] }
private val sameState: Match = { a, e -> state(a, e) }
private const val ANY = "any|A ogni cambiamento|On any change"
private fun states(vararg o: String, k: String = "state") = choice(k, "Quando", "When", *o)
private fun onOffAny(on: String, off: String) = states("on|$on", "off|$off", ANY)

private fun levels(k: String, unit: String, def: String, any: Boolean = true) = arrayOf(
    choice("op", "Quando", "When", *listOfNotNull("below|Scende fino a|Drops to", "above|Sale fino a|Rises to", if (any) ANY else null).toTypedArray()),
    numb(k, "Valore ($unit)", "Value ($unit)", def, showIf = "op" to setOf("below", "above")))
private fun level(a: Args, e: Event, k: String, field: String = "value") = a.raw("op").let { op -> crossed(op, e.num("${k}_prev"), e.num(k), if (op == "any") 0.0 else a.num(field)) }

private fun filter(it: String = "Testo (vuoto = qualsiasi)", en: String = "Text (empty = any)", k: String = "text", m: String = "mode") = arrayOf(text(k, it, en), matchMode(m))
/** Confronto su più campi: "non contiene" deve valere per tutti, gli altri per almeno uno. */
private fun texts(a: Args, k: String, m: String, vararg t: String) = a[k].let { f -> if (a.raw(m) == "excludes") t.all { textMatch("excludes", it, f) } else t.any { textMatch(a.raw(m), it, f) } }

private val phoneField = text("number", "Numero o nome del contatto (vuoto = tutti)", "Number or contact name (empty = any)", hint = "+39 333 1234567, Mario")
private val phone: Match = { a, e -> phoneMatch(a["number"], e["call_number"], e["call_name"]) }
private val btField = Field("device", "Dispositivo (vuoto = tutti)", "Device (empty = any)", FT.BT, showIf = "state" to setOf("connected", "disconnected"))
private fun days() = Field("days", "Giorni (vuoto = tutti)", "Days (empty = all)", FT.DAYS)
private fun macroField() = Field("macro", "Macro (vuoto = tutte)", "Macro (empty = any)", FT.MACRO)
private fun macroIs(a: Args, id: String, name: String) = a.raw("macro").let { r -> r.isBlank() || r == id || (Store.findMacro(r)?.id ?: r) == id || r.equals(name, true) && id.isEmpty() }

/** Per il trigger sui sensori: "0", "1", "2" sono gli assi, "mag" il modulo del vettore. */
fun sensorValue(v: List<Double>, axis: String) = if (axis == "mag") kotlin.math.sqrt(v.sumOf { it * it }) else v.getOrElse(axis.toIntOrNull() ?: 0) { Double.NaN }

fun registerTriggers() {
    time(); connectivity(); web(); notifications(); telephony(); device(); screen(); audio(); sensors(); location(); appsAndUi(); user(); macros(); files()
    mailTriggers(); weatherTriggers(); hueTriggers(); stopwatchTriggers(); beaconTriggers(); carTriggers(); pluginTriggers(); sceneTriggers()
}

private fun time() {
    trig("time", TIME, "Ora del giorno", "Time of day", time("time", "Ora", "Time", "08:00"), days(), match = targeted)
    trig("month_day", TIME, "Giorno del mese", "Day of month", numb("day", "Giorno (0 = ultimo del mese)", "Day (0 = last of month)", "1"), time("time", "Ora", "Time", "08:00"), match = targeted)
    trig("interval", TIME, "A intervalli regolari", "At regular intervals", numb("every", "Ogni", "Every", "15"), choice("unit", "Unità", "Unit", "min|Minuti|Minutes", "h|Ore|Hours", "s|Secondi|Seconds"), match = targeted)
    trig("cron", TIME, "Pianificazione cron", "Cron schedule", text("cron", "Minuto ora giorno mese giorno-settimana", "Minute hour day month weekday", "*/30 8-20 * * 1-5", "0 9 * * 1"), match = targeted)
    trig("sun", TIME, "Alba o tramonto", "Sunrise or sunset", choice("event", "Evento", "Event", "rise|Alba|Sunrise", "set|Tramonto|Sunset"), numb("offset", "Minuti dopo (negativo = prima)", "Minutes after (negative = before)", "0"),
        Field("place", "Luogo (vuoto = ultima posizione nota)", "Place (empty = last known location)", FT.PLACE, hint = "41.90,12.50"), days(), match = targeted)
    trig("calendar", TIME, "Evento del calendario", "Calendar event", choice("event", "Quando", "When", "start|Inizia|Starts", "end|Finisce|Ends"), numb("before", "Minuti di anticipo", "Minutes before", "0"),
        *filter("Titolo (vuoto = tutti)", "Title (empty = any)"), text("calendar", "Nome del calendario (vuoto = tutti)", "Calendar name (empty = any)"), flag("allday", "Anche eventi di un giorno intero", "Include all-day events"),
        needs = setOf(Need.CALENDAR), gives = "calendar_title calendar_description calendar_location calendar_start calendar_end calendar_name", match = targeted)
}

private fun connectivity() {
    trig("wifi_state", CONN, "Wi-Fi acceso o spento", "Wi-Fi turned on or off", onOffAny("Si accende|Turns on", "Si spegne|Turns off"), gives = "state", match = sameState)
    trig("wifi_ssid", CONN, "Connessione a una rete Wi-Fi", "Wi-Fi network connection", states("connected|Si connette|Connects", "disconnected|Si disconnette|Disconnects", ANY),
        multi("ssid", "Nomi delle reti, uno per riga (vuoto = tutte)", "Network names, one per line (empty = any)"), needs = setOf(Need.LOCATION, Need.BG_LOCATION), gives = "ssid state") { a, e ->
        val l = a["ssid"].split("\n").map { it.trim() }.filter { it.isNotEmpty() }; state(a, e) && (l.isEmpty() || e["ssid"] in l) }
    trig("bluetooth", CONN, "Bluetooth", "Bluetooth", states("connected|Un dispositivo si connette|A device connects", "disconnected|Un dispositivo si disconnette|A device disconnects", "on|Si accende|Turns on", "off|Si spegne|Turns off"), btField,
        needs = setOf(Need.BT), gives = "bt_name bt_address state") { a, e ->
        val l = a.list("device"); state(a, e) && (e["state"] == "on" || e["state"] == "off" || l.isEmpty() || l.any { d -> e["bt_address"].let { it.isNotEmpty() && d.contains(it, true) } || d.equals(e["bt_name"], true) }) }
    trig("network", CONN, "Cambio di rete", "Network change", states("wifi|Passa al Wi-Fi|Switches to Wi-Fi", "mobile|Passa ai dati mobili|Switches to mobile data", "ethernet|Passa a Ethernet|Switches to Ethernet", "none|Resta senza rete|Loses connection", "back|Torna la connessione|Connection is back", ANY),
        gives = "network_type network_prev") { a, e -> state(a, e) || a.raw("state") == "back" && e["network_prev"] == "none" }
    trig("vpn", CONN, "VPN", "VPN", onOffAny("Si connette|Connects", "Si disconnette|Disconnects"), gives = "state", match = sameState)
    trig("airplane", CONN, "Modalità aereo", "Airplane mode", onOffAny("Si attiva|Turns on", "Si disattiva|Turns off"), gives = "state", match = sameState)
    trig("hotspot", CONN, "Hotspot Wi-Fi", "Wi-Fi hotspot", onOffAny("Si attiva|Turns on", "Si disattiva|Turns off"), gives = "state", match = sameState)
    trig("nfc_state", CONN, "NFC acceso o spento", "NFC turned on or off", onOffAny("Si accende|Turns on", "Si spegne|Turns off"), gives = "state", match = sameState)
    trig("nfc_tag", CONN, "Tag NFC avvicinato", "NFC tag scanned", text("tag", "Codice del tag (vuoto = tutti; lo trovi nel log)", "Tag code (empty = any; shown in the log)"), gives = "nfc_id nfc_text") { a, e ->
        a["tag"].filter { it.isLetterOrDigit() }.let { it.isEmpty() || it.equals(e["nfc_id"], true) } }
    trig("ip_change", CONN, "Cambio di indirizzo IP", "IP address change", gives = "ip_address ip_prev")
    trig("usb_device", CONN, "Dispositivo USB", "USB device", onOffAny("Viene collegato|Is attached", "Viene scollegato|Is detached"), text("name", "Nome contiene (vuoto = tutti)", "Name contains (empty = any)", hint = "Logitech"), gives = "usb_name usb_vendor usb_product state") { a, e -> state(a, e) && textMatch("contains", e["usb_name"], a["name"]) }
    trig("private_dns", CONN, "DNS privato", "Private DNS", states("hostname|Passa a un server scelto|Switches to a custom server", "opportunistic|Passa ad automatico|Switches to automatic", "off|Viene disattivato|Is turned off", ANY), gives = "dns_mode dns_host", match = sameState)
    trig("cell_tower", CONN, "Cella telefonica", "Cell tower", states("enter|Entra in zona|Comes in range", "exit|Esce dalla zona|Goes out of range"), multi("cells", "Codici delle celle, uno per riga", "Cell IDs, one per line", hint = "{cell_ids}"),
        needs = setOf(Need.LOCATION, Need.BG_LOCATION), gives = "cell_ids cell_ids_prev") { a, e ->
        val l = a["cells"].split("\n", ",").map { it.trim() }.filter { it.isNotEmpty() }.toSet(); val now = e["cell_ids"].split(",").any { it in l }; val was = e["cell_ids_prev"].split(",").any { it in l }
        if (a.raw("state") == "exit") was && !now else now && !was }
}

private fun web() {
    val given = "webhook_path webhook_method webhook_body webhook_ip webhook_param_*"
    val path = text("path", "Percorso dell'indirizzo", "URL path", "macro", "http://telefono:8765/macro?token=…")
    val method = choice("method", "Metodo", "Method", "any|Qualsiasi|Any", "GET", "POST")
    trig("webhook", WEB, "Richiesta HTTP ricevuta", "HTTP request received", path, method, needs = setOf(Need.HTTP), gives = given, match = targeted)
    trig("webhook_response", WEB, "Richiesta HTTP con risposta dalla macro", "HTTP request answered by the macro", path, method, needs = setOf(Need.HTTP), gives = "$given http_request_id", match = targeted)
    trig("ntfy", WEB, "Messaggio ntfy ricevuto", "ntfy message received", text("topic", "Topic", "Topic", hint = "un nome lungo e difficile da indovinare"), text("server", "Server", "Server", "https://ntfy.sh"), text("token", "Token di accesso (facoltativo)", "Access token (optional)"), *filter(),
        gives = "ntfy_message ntfy_title ntfy_topic ntfy_tags ntfy_priority ntfy_click ntfy_attachment ntfy_id") { a, e -> targeted(a, e) && texts(a, "text", "mode", e["ntfy_message"], e["ntfy_title"]) }
    trig("mqtt", WEB, "Messaggio MQTT ricevuto", "MQTT message received", text("topic", "Topic (ammessi + e #)", "Topic (+ and # allowed)", hint = "casa/+/temperatura"), *filter(), flag("retained", "Anche messaggi conservati dal broker", "Include messages retained by the broker"),
        needs = setOf(Need.MQTT), gives = "mqtt_topic mqtt_payload mqtt_retained") { a, e -> MqttCodec.matches(a["topic"].trim(), e["mqtt_topic"]) && (e["mqtt_retained"] != "true" || a.bool("retained")) && texts(a, "text", "mode", e["mqtt_payload"]) }
}

private fun notifications() {
    trig("notification", NOTIF, "Notifica ricevuta o rimossa", "Notification received or removed", states("posted|Arriva|Arrives", "removed|Viene rimossa|Is removed"), apps(), *filter("Titolo (vuoto = qualsiasi)", "Title (empty = any)", "title", "title_mode"), *filter(),
        flag("ongoing", "Anche notifiche permanenti", "Include ongoing notifications"), flag("dup", "Anche ripetizioni e riepiloghi di gruppo", "Include repeats and group summaries"), flag("own", "Anche notifiche di AutoDroid", "Include AutoDroid's own notifications"),
        needs = setOf(Need.LISTENER), gives = "not_title notification not_text_big not_app_name not_app_package not_sub_text not_ticker not_channel not_category not_action_names not_key not_id") { a, e ->
        state(a, e) && a.appMatches("app", e["not_app_package"]) && (e["not_ongoing"] != "true" || a.bool("ongoing")) && (e["not_duplicate"] != "true" || a.bool("dup")) && (e["not_own"] != "true" || a.bool("own")) &&
            textMatch(a.raw("title_mode"), e["not_title"], a["title"]) && texts(a, "text", "mode", e["notification"], e["not_text_big"]) }
    trig("notif_button", NOTIF, "Pulsante di una notifica di AutoDroid premuto", "Button on an AutoDroid notification pressed", text("button", "Testo del pulsante (vuoto = tutti)", "Button label (empty = any)"), gives = "button_text notif_id") { a, e -> textMatch("equals", e["button_text"], a["button"].trim()) }
}

private fun telephony() {
    val need = setOf(Need.PHONE, Need.CONTACTS); val g = "call_number call_name"
    trig("sms", COMM, "SMS ricevuto", "SMS received", phoneField, *filter(), needs = setOf(Need.SMS_RX, Need.CONTACTS), gives = "sms_number sms_name sms_message") { a, e -> phoneMatch(a["number"], e["sms_number"], e["sms_name"]) && textMatch(a.raw("mode"), e["sms_message"], a["text"]) }
    trig("call_incoming", COMM, "Chiamata in arrivo", "Incoming call", phoneField, needs = need, gives = g, match = phone)
    trig("call_outgoing", COMM, "Chiamata in uscita", "Outgoing call", phoneField, needs = need, gives = g, match = phone)
    trig("call_active", COMM, "Chiamata in corso", "Call active", phoneField, needs = need, gives = g, match = phone)
    trig("call_ended", COMM, "Chiamata terminata", "Call ended", phoneField, needs = need, gives = "$g call_duration call_type", match = phone)
    trig("call_missed", COMM, "Chiamata persa", "Missed call", phoneField, needs = need, gives = g, match = phone)
    trig("sim_change", COMM, "SIM inserita o rimossa", "SIM inserted or removed", states("ready|Viene riconosciuta|Becomes ready", "absent|Viene rimossa|Is removed", ANY), gives = "sim_slot state", match = sameState)
}

private fun device() {
    trig("boot", DEVICE, "Accensione del telefono", "Phone started")
    trig("battery_level", DEVICE, "Livello batteria", "Battery level", *levels("value", "%", "20"), gives = "battery_level battery_level_prev") { a, e -> level(a, e, "battery_level") }
    trig("battery_temp", DEVICE, "Temperatura batteria", "Battery temperature", *levels("value", "°C", "40", false), gives = "battery_temp battery_temp_prev") { a, e -> level(a, e, "battery_temp") }
    trig("power", DEVICE, "Caricatore", "Charger", onOffAny("Viene collegato|Is connected", "Viene scollegato|Is disconnected"), choice("source", "Tipo", "Type", "any|Qualsiasi|Any", "ac|Presa di corrente|Wall charger", "usb|USB", "wireless|Senza fili|Wireless"), gives = "power_source state") { a, e -> state(a, e) && (a.raw("source") == "any" || a.raw("source") == e["power_source"]) }
    trig("battery_saver", DEVICE, "Risparmio energetico", "Battery saver", onOffAny("Si attiva|Turns on", "Si disattiva|Turns off"), gives = "state", match = sameState)
    trig("dock", DEVICE, "Base di ricarica o auto", "Dock", onOffAny("Viene agganciato|Is docked", "Viene sganciato|Is undocked"), gives = "dock_type state", match = sameState)
    trig("dark_theme", DEVICE, "Tema scuro", "Dark theme", onOffAny("Si attiva|Turns on", "Si disattiva|Turns off"), gives = "state", match = sameState)
    trig("torch", DEVICE, "Torcia", "Flashlight", onOffAny("Si accende|Turns on", "Si spegne|Turns off"), gives = "state", match = sameState)
    trig("camera_used", DEVICE, "Fotocamera in uso", "Camera in use", onOffAny("Inizia a essere usata|Starts being used", "Viene liberata|Is released"), gives = "camera_id state", match = sameState)
    trig("setting_change", DEVICE, "Impostazione di sistema modificata", "System setting changed", choice("table", "Tabella", "Table", "system|Sistema|System", "secure|Protette|Secure", "global|Globali|Global"), text("name", "Nome dell'impostazione", "Setting name", hint = "screen_brightness"), text("value", "Nuovo valore (vuoto = qualsiasi)", "New value (empty = any)"),
        gives = "setting_name setting_value setting_prev") { a, e -> targeted(a, e) && a["value"].let { it.isEmpty() || it == e["setting_value"] } }
    trig("locale_time_change", DEVICE, "Lingua, ora o fuso modificati", "Language, time or time zone changed", states("any|Uno qualsiasi|Any of these", "zone|Fuso orario|Time zone", "time|Orologio|Clock", "locale|Lingua|Language"), gives = "state", match = sameState)
    trig("shizuku_state", DEVICE, "Shizuku", "Shizuku", onOffAny("Si avvia|Starts", "Si ferma|Stops"), gives = "state", match = sameState)
    trig("failed_login", DEVICE, "Tentativo di sblocco fallito", "Failed unlock attempt", numb("count", "Ogni quanti tentativi", "Every how many attempts", "1"), needs = setOf(Need.ADMIN), gives = "failed_attempts") { a, e -> e.num("failed_attempts").let { n -> !n.isNaN() && n.toInt() % a.int("count", 1).coerceAtLeast(1) == 0 } }
    trig("logcat", DEVICE, "Riga nel log di sistema", "System log line", text("tag", "Componente (vuoto = tutti)", "Component (empty = any)"), *filter("Messaggio", "Message"), needs = setOf(Need.LOGS), gives = "logcat_message logcat_tag logcat_level") { a, e -> (a["tag"].isBlank() || a["tag"].equals(e["logcat_tag"], true)) && textMatch(a.raw("mode"), e["logcat_message"], a["text"]) }
}

private fun screen() {
    trig("screen", SCREEN, "Schermo acceso o spento", "Screen on or off", onOffAny("Si accende|Turns on", "Si spegne|Turns off"), gives = "state", match = sameState)
    trig("unlock", SCREEN, "Telefono sbloccato", "Phone unlocked")
    trig("rotation", SCREEN, "Rotazione automatica", "Auto-rotate", onOffAny("Si attiva|Turns on", "Si disattiva|Turns off"), gives = "state", match = sameState)
    trig("orientation", SCREEN, "Orientamento dello schermo", "Screen orientation", states("portrait|Diventa verticale|Becomes portrait", "landscape|Diventa orizzontale|Becomes landscape", ANY), gives = "state", match = sameState)
    trig("dream", SCREEN, "Salvaschermo", "Screen saver", onOffAny("Si avvia|Starts", "Si ferma|Stops"), gives = "state", match = sameState)
}

private fun audio() {
    trig("headset", AUDIO, "Cuffie o altoparlante", "Headphones or speaker", onOffAny("Si collegano|Connect", "Si scollegano|Disconnect"), choice("kind", "Tipo", "Type", "any|Qualsiasi|Any", "wired|Con filo|Wired", "bluetooth|Bluetooth", "usb|USB"), gives = "headset_name headset_type state") { a, e -> state(a, e) && a.raw("kind").let { it == "any" || it == e["headset_type"] } }
    trig("media_track", AUDIO, "Cambio di brano", "Track changed", apps(), *filter("Titolo o artista (vuoto = qualsiasi)", "Title or artist (empty = any)"), needs = setOf(Need.LISTENER), gives = "track_name track_artist track_album track_duration track_app_name track_app_package") { a, e -> a.appMatches("app", e["track_app_package"]) && texts(a, "text", "mode", e["track_name"], e["track_artist"]) }
    trig("playback", AUDIO, "Riproduzione audio", "Audio playback", onOffAny("Inizia|Starts", "Si ferma|Stops"), gives = "state", match = sameState)
    trig("mic_used", AUDIO, "Microfono in uso", "Microphone in use", onOffAny("Inizia a essere usato|Starts being used", "Viene liberato|Is released"), gives = "state", match = sameState)
    trig("volume", AUDIO, "Volume modificato", "Volume changed", choice("stream", "Volume", "Volume", "any|Qualsiasi|Any", "music|Multimediale|Media", "ring|Suoneria|Ring", "notification|Notifiche|Notifications", "alarm|Sveglia|Alarm", "call|Chiamata|Call", "system|Sistema|System"),
        choice("op", "Quando", "When", ANY, "below|Scende fino a|Drops to", "above|Sale fino a|Rises to"), numb("value", "Valore (%)", "Value (%)", "50", showIf = "op" to setOf("below", "above")), gives = "volume_stream volume_level volume_level_prev") { a, e -> a.raw("stream").let { it == "any" || it == e["volume_stream"] } && level(a, e, "volume_level") }
    trig("ringer", AUDIO, "Modalità suoneria", "Ringer mode", states("normal|Diventa suoneria|Becomes ring", "vibrate|Diventa vibrazione|Becomes vibrate", "silent|Diventa silenzioso|Becomes silent", ANY), gives = "state", match = sameState)
    trig("dnd", AUDIO, "Non disturbare", "Do Not Disturb", onOffAny("Si attiva|Turns on", "Si disattiva|Turns off"), gives = "dnd_mode state", match = sameState)
    trig("media_button", AUDIO, "Tasto delle cuffie con filo", "Wired headset button", choice("key", "Tasto", "Button", "any|Qualsiasi|Any", "play|Riproduci/pausa|Play/pause", "next|Successivo|Next", "prev|Precedente|Previous"), choice("press", "Pressione", "Press", "1|Una volta|Once", "2|Due volte|Twice", "3|Tre volte|Three times"), flag("consume", "Blocca la funzione normale", "Block the normal function"),
        needs = setOf(Need.A11Y), gives = "media_button media_button_presses") { a, e -> a.raw("key").let { it == "any" || it == e["media_button"] } && a.raw("press") == e["media_button_presses"] }
}

private fun sensors() {
    trig("shake", SENSOR, "Telefono scosso", "Phone shaken", choice("force", "Forza necessaria", "Force needed", "2.0|Media|Medium", "1.6|Leggera|Light", "2.8|Forte|Strong"), Field("awake", "Funziona anche a schermo spento (consuma più batteria)", "Also works with the screen off (uses more battery)", FT.BOOL, def = "false"), gives = "shake_force") { a, e -> e.num("shake_force") >= a.num("force", 2.0) }
    trig("flip", SENSOR, "Telefono capovolto", "Phone flipped", states("down|Schermo verso il basso|Face down", "up|Schermo verso l'alto|Face up", ANY), Field("awake", "Funziona anche a schermo spento (consuma più batteria)", "Also works with the screen off (uses more battery)", FT.BOOL, def = "false"), gives = "state", match = sameState)
    trig("proximity", SENSOR, "Sensore di prossimità", "Proximity sensor", states("near|Viene coperto|Is covered", "far|Viene scoperto|Is uncovered", ANY), gives = "state", match = sameState)
    trig("light", SENSOR, "Luce ambientale", "Ambient light", *levels("value", "lux", "10", false), Field("awake", "Funziona anche a schermo spento (consuma più batteria)", "Also works with the screen off (uses more battery)", FT.BOOL, def = "false"), gives = "light light_prev") { a, e -> level(a, e, "light") }
    trig("sensor", SENSOR, "Valore di un sensore", "Sensor value", Field("sensor", "Sensore", "Sensor", FT.SENSOR), choice("axis", "Asse", "Axis", "0|X o valore unico|X or single value", "1|Y", "2|Z", "mag|Intensità totale|Magnitude"), *levels("value", "SI", "0", false), Field("awake", "Funziona anche a schermo spento (consuma più batteria)", "Also works with the screen off (uses more battery)", FT.BOOL, def = "false"),
        gives = "sensor_name sensor_value sensor_value_prev sensor_values") { a, e -> targeted(a, e) && level(a, e, "sensor_value") }
    trig("steps", SENSOR, "Passi", "Steps", choice("what", "Quando", "When", "daily|Raggiungi nella giornata|You reach in a day", "every|Ogni tanti passi|Every so many steps"), numb("count", "Passi", "Steps", "10000"), needs = setOf(Need.STEPS), gives = "steps_today steps_today_prev") { a, e ->
        val n = a.num("count"); val p = e.num("steps_today_prev"); val c = e.num("steps_today")
        n >= 1 && if (a.raw("what") == "every") c > p && kotlin.math.floor(c / n) > kotlin.math.floor(p / n) else p < n && c >= n }
}

private fun location() {
    trig("geofence", LOCATION, "Arrivo o partenza da un luogo", "Arriving at or leaving a place", states("enter|Arrivo|Arriving", "exit|Partenza|Leaving"), Field("place", "Luogo", "Place", FT.PLACE, hint = "41.9028,12.4964"), numb("radius", "Raggio in metri, almeno 100 (se non indicato nel luogo)", "Radius in metres, at least 100 (if not set in the place)", "200"),
        needs = setOf(Need.LOCATION, Need.BG_LOCATION), gives = "geofence_lat geofence_lon geofence_distance geofence_link geofence_link_google state") { a, e -> targeted(a, e) && state(a, e) }
    trig("gps_state", LOCATION, "Posizione attiva o disattiva", "Location turned on or off", onOffAny("Si attiva|Turns on", "Si disattiva|Turns off"), gives = "state", match = sameState)
}

private fun appsAndUi() {
    trig("app_foreground", APPS, "App aperta o chiusa", "App opened or closed", states("open|Viene aperta|Is opened", "close|Viene lasciata|Is left"), apps(), needs = setOf(Need.FG_APP), gives = "fg_app_package fg_app_name fg_activity fg_prev_package fg_prev_name") { a, e ->
        if (a.raw("state") == "close") e["fg_prev_package"].let { it.isNotEmpty() && a.appMatches("app", it) } else a.appMatches("app", e["fg_app_package"]) }
    trig("app_installed", APPS, "App installata, aggiornata o rimossa", "App installed, updated or removed", states("added|Installata|Installed", "updated|Aggiornata|Updated", "removed|Rimossa|Removed", ANY), apps(), gives = "app_package app_name state") { a, e -> state(a, e) && a.appMatches("app", e["app_package"]) }
    trig("app_enabled", APPS, "App abilitata o disabilitata", "App enabled or disabled", onOffAny("Viene abilitata|Is enabled", "Viene disabilitata|Is disabled"), apps(), gives = "app_package app_name state") { a, e -> state(a, e) && a.appMatches("app", e["app_package"]) }

    trig("ui_click", UI, "Tocco su un elemento dello schermo", "Tap on a screen element", choice("kind", "Tocco", "Tap", "click|Breve|Short", "long|Prolungato|Long"), apps(), *filter("Testo dell'elemento", "Element text"), text("view", "Identificatore dell'elemento (facoltativo)", "Element ID (optional)"),
        needs = setOf(Need.A11Y), gives = "ui_text ui_description ui_view_id ui_app_package") { a, e -> a.raw("kind") == e["ui_kind"] && a.appMatches("app", e["ui_app_package"]) && texts(a, "text", "mode", e["ui_text"], e["ui_description"]) && a["view"].let { v -> v.isBlank() || e["ui_view_id"] == v || e["ui_view_id"].endsWith("/$v") } }
    trig("screen_text", UI, "Testo sullo schermo", "Text on screen", states("appears|Compare|Appears", "gone|Scompare|Disappears"), text("text", "Testo", "Text"), matchMode(), apps(), needs = setOf(Need.A11Y), gives = "screen_text screen_app_package") { a, e ->
        val f = a["text"]; val mode = a.raw("mode"); fun has(k: String, app: String) = a.appMatches("app", e[app]) && if (mode == "excludes") e[k].split("\n").all { textMatch(mode, it, f) } else e[k].split("\n").any { textMatch(mode, it, f) }
        val now = has("screen_text", "screen_app_package"); val was = has("screen_text_prev", "screen_app_prev"); f.isNotEmpty() && if (a.raw("state") == "gone") was && !now else now && !was }
    trig("keyboard", UI, "Tastiera a schermo", "On-screen keyboard", onOffAny("Compare|Appears", "Scompare|Disappears"), needs = setOf(Need.A11Y), gives = "state", match = sameState)
    trig("volume_key", UI, "Tasto del volume", "Volume key", choice("key", "Tasto", "Key", "up|Volume su|Volume up", "down|Volume giù|Volume down"), choice("press", "Pressione", "Press", "short|Breve|Short", "long|Prolungata|Long"), flag("consume", "Non cambiare il volume", "Do not change the volume"),
        needs = setOf(Need.A11Y), gives = "volume_key volume_key_press") { a, e -> a.raw("key") == e["volume_key"] && a.raw("press") == e["volume_key_press"] }
    trig("fingerprint_gesture", UI, "Gesto sul sensore di impronte", "Fingerprint sensor gesture", states("down|Verso il basso|Swipe down", "up|Verso l'alto|Swipe up", "left|Verso sinistra|Swipe left", "right|Verso destra|Swipe right", ANY), needs = setOf(Need.A11Y), gives = "state", match = sameState)
    trig("clipboard", UI, "Testo copiato (limitato da Android)", "Text copied (limited by Android)", *filter(), needs = setOf(Need.A11Y), gives = "clipboard") { a, e -> textMatch(a.raw("mode"), e["clipboard"], a["text"]) }
}

private fun user() {
    val label = text("label", "Nome mostrato", "Displayed name", "AutoDroid")
    trig("manual", USER, "Solo avvio manuale", "Manual start only", match = targeted)
    trig("widget", USER, "Widget premuto", "Widget tapped", label, match = targeted)
    trig("tile", USER, "Riquadro delle impostazioni rapide", "Quick settings tile", choice("slot", "Riquadro", "Tile", "1|AutoDroid 1", "2|AutoDroid 2", "3|AutoDroid 3", "4|AutoDroid 4", "5|AutoDroid 5"), label, flag("toggle", "Interruttore acceso/spento", "On/off switch"), gives = "tile_state", match = targeted)
    trig("shortcut", USER, "Scorciatoia nella schermata Home", "Home screen shortcut", label, match = targeted)
    trig("floating_button", USER, "Pulsante sempre visibile", "Floating button", text("label", "Testo o emoji", "Text or emoji", "⚡"), numb("size", "Dimensione", "Size", "52"), numb("alpha", "Opacità (%)", "Opacity (%)", "85"), text("color", "Colore", "Colour", "#5B4BDB"), needs = setOf(Need.OVERLAY), match = targeted)
    trig("share", USER, "Contenuto condiviso con AutoDroid", "Content shared to AutoDroid", choice("kind", "Contenuto", "Content", "any|Qualsiasi|Any", "text|Testo o link|Text or link", "file|File o immagine|File or image"), *filter(), gives = "shared_text shared_subject shared_file shared_type") { a, e ->
        a.raw("kind").let { it == "any" || (it == "file") == e["shared_file"].isNotEmpty() } && texts(a, "text", "mode", e["shared_text"], e["shared_subject"]) }
    trig("text_selection", USER, "Testo selezionato in un'app", "Text selected in an app", *filter(), gives = "selected_text") { a, e -> textMatch(a.raw("mode"), e["selected_text"], a["text"]) }
    trig("link", USER, "Link autodroid:// aperto", "autodroid:// link opened", text("path", "Nome del link", "Link name", "macro", "autodroid://macro?testo=ciao"), gives = "link_path link_url link_param_*") { a, e -> a["path"].trim('/', ' ').let { it.isNotEmpty() && it.equals(e["link_path"], true) } }
    trig("intent", USER, "Intent ricevuto da un'altra app", "Broadcast intent received", text("action", "Azione", "Action", hint = "com.esempio.EVENTO"), gives = "intent_action intent_data intent_extra_*") { a, e -> a["action"].trim().let { it.isNotEmpty() && it == e["intent_action"] } }
    trig("assistant", USER, "Assistente digitale richiamato", "Digital assistant invoked")
}

private fun macros() {
    trig("variable", DATA, "Variabile modificata", "Variable changed", Field("var", "Variabile globale", "Global variable", FT.VAR), choice("op", "Quando", "When", ANY, *comparators), text("value", "Valore", "Value", showIf = "op" to comparators.map { it.substringBefore('|') }.toSet()), flag("repeat", "A ogni modifica finché la condizione è vera", "On every change while the condition is true"),
        gives = "variable_name variable_value variable_prev") { a, e ->
        fun ok(v: String) = a.raw("op").let { op -> compare(v, op, a["value"]) }
        a.raw("var").substringBefore('[').substringBefore('.').trim() == e["variable_name"] && (a.raw("op") == "any" || ok(e["variable_value"]) && (a.bool("repeat") || a.raw("op") in setOf("==", "contains", "=~") || !ok(e["variable_prev"]))) }
    trig("macro_finished", MACRO, "Un'altra macro è terminata", "Another macro finished", macroField(), gives = "finished_macro finished_macro_id") { a, e -> e["finished_macro_id"] != a.scope.macro?.id && macroIs(a, e["finished_macro_id"], e["finished_macro"]) }
    trig("macro_error", MACRO, "Errore in una macro", "Error in a macro", macroField(), gives = "macro_error_text macro_error_macro_name") { a, e -> macroIs(a, Store.findMacro(e["macro_error_macro_name"])?.id ?: "", e["macro_error_macro_name"]) }
    trig("macro_enabled", MACRO, "Macro attivata o disattivata", "Macro enabled or disabled", onOffAny("Viene attivata|Is enabled", "Viene disattivata|Is disabled"), macroField(), gives = "enabled_macro enabled_macro_id state") { a, e -> state(a, e) && macroIs(a, e["enabled_macro_id"], e["enabled_macro"]) }
    trig("app_started", MACRO, "Avvio di AutoDroid", "AutoDroid started")
}

private fun files() {
    trig("file_changed", FILES, "File creato, modificato o eliminato", "File created, changed or deleted", text("path", "Cartella o file", "Folder or file", hint = "/sdcard/Download"), states("created|Viene creato|Is created", "modified|Viene modificato|Is changed", "deleted|Viene eliminato|Is deleted", ANY), text("name", "Nome contiene (vuoto = tutti)", "Name contains (empty = any)", hint = "*.pdf"),
        needs = setOf(Need.FILES), gives = "file_path file_name state") { a, e -> targeted(a, e) && state(a, e) && a["name"].let { n -> if (n.any { it == '*' || it == '?' }) Paths.glob(n).matches(e["file_name"]) else textMatch("contains", e["file_name"], n) } }
    trig("photo_taken", FILES, "Nuova foto o schermata", "New photo or screenshot", choice("kind", "Tipo", "Type", "photo|Foto|Photo", "screenshot|Schermata|Screenshot", "any|Qualsiasi immagine|Any image"), needs = setOf(Need.IMAGES), gives = "photo_path photo_uri photo_name") { a, e -> a.raw("kind").let { it == "any" || it == e["photo_kind"] } }
}
