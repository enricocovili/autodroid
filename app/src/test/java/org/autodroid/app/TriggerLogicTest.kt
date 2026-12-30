package org.autodroid.app

import java.time.*
import org.autodroid.app.core.*
import org.autodroid.app.engine.*
import org.junit.Assert.*
import org.junit.Test

class TriggerLogicTest {
    init { if (Registry.get(Kind.TRIGGER, "time") == null) registerTriggers() }
    private fun hit(type: String, p: Map<String, String>, vararg v: Pair<String, String>): Boolean { val d = Registry.get(Kind.TRIGGER, type)!!; val n = Node(type, p, id = "N"); val e = Event(type, mapOf(*v)); return d.match?.invoke(Args(n, d, Scope(Macro(name = "M"), e)), e) ?: true }

    @Test fun catalogueCoversThePlan() {
        val plan = ("time month_day interval cron sun calendar wifi_state wifi_ssid bluetooth network vpn airplane hotspot nfc_state nfc_tag ip_change usb_device webhook webhook_response ntfy mqtt notification notif_button " +
            "sms call_incoming call_outgoing call_active call_ended call_missed sim_change boot battery_level battery_temp power battery_saver dock dark_theme torch camera_used setting_change locale_time_change screen unlock rotation orientation dream " +
            "headset media_track playback mic_used volume ringer dnd media_button shake flip proximity light sensor steps geofence gps_state app_foreground app_installed app_enabled ui_click screen_text keyboard volume_key fingerprint_gesture clipboard " +
            "manual widget tile shortcut floating_button share text_selection link intent assistant variable macro_finished macro_error macro_enabled app_started file_changed photo_taken logcat failed_login shizuku_state cell_tower private_dns stopwatch android_auto beacon email_received hue plugin_event scene_event weather").split(" ").toSet()
        val have = Registry.all(Kind.TRIGGER).map { it.type }.toSet(); assertEquals(emptySet<String>(), plan - have); assertEquals(emptySet<String>(), have - plan)
        for (d in Registry.all(Kind.TRIGGER)) { assertTrue(d.type, d.it.isNotBlank() && d.en.isNotBlank()); assertEquals(d.type, d.fields.size, d.fields.map { it.key }.toSet().size); d.fields.forEach { f -> f.showIf?.let { assertNotNull("${d.type}.${f.key}", d.field(it.first)) } } }
    }
    @Test fun targetedEventsReachOnlyTheirNode() { assertTrue(hit("time", emptyMap(), "trigger_id" to "N")); assertFalse(hit("time", emptyMap(), "trigger_id" to "X")); assertFalse(hit("webhook", emptyMap())) }
    @Test fun thresholdsFireOnlyWhenCrossed() {
        assertFalse(crossed("below", Double.NaN, 10.0, 20.0)); assertTrue(crossed("below", 21.0, 20.0, 20.0)); assertFalse(crossed("below", 20.0, 19.0, 20.0)); assertTrue(crossed("above", 79.0, 81.0, 80.0)); assertFalse(crossed("above", 81.0, 82.0, 80.0))
        val p = mapOf("op" to "below", "value" to "20")
        assertTrue(hit("battery_level", p, "battery_level" to "20", "battery_level_prev" to "21")); assertFalse(hit("battery_level", p, "battery_level" to "15")); assertFalse(hit("battery_level", p, "battery_level" to "30", "battery_level_prev" to "10"))
        assertTrue(hit("battery_level", mapOf("op" to "any"), "battery_level" to "30", "battery_level_prev" to "29"))
        assertTrue(hit("steps", mapOf("what" to "every", "count" to "100"), "steps_today" to "205", "steps_today_prev" to "199")); assertFalse(hit("steps", mapOf("what" to "every", "count" to "100"), "steps_today" to "199", "steps_today_prev" to "150"))
    }
    @Test fun onChangeSkipsFirstSample() { val l = ArrayList<String>(); val c = OnChange<Int>(null) { a, b -> l += "$a>$b" }; listOf(1, 1, 2, 2, 1).forEach(c::push); assertEquals(listOf("1>2", "2>1"), l); val k = OnChange(false) { _, b -> l += "$b" }; k.push(true); assertEquals("true", l.last()) }
    @Test fun notificationFilters() {
        val base = arrayOf("state" to "posted", "not_app_package" to "com.whatsapp", "not_title" to "Mario", "notification" to "Ciao", "not_text_big" to "Ciao\nCome va")
        assertTrue(hit("notification", emptyMap(), *base)); assertTrue(hit("notification", mapOf("app" to "a.b,com.whatsapp", "title" to "mario", "text" to "come va"), *base)); assertFalse(hit("notification", mapOf("app" to "a.b"), *base))
        assertFalse(hit("notification", mapOf("text" to "come", "mode" to "excludes"), *base)); assertTrue(hit("notification", mapOf("text" to "xyz", "mode" to "excludes"), *base))
        for (k in listOf("not_ongoing" to "ongoing", "not_duplicate" to "dup", "not_own" to "own")) { assertFalse(hit("notification", emptyMap(), *base, k.first to "true")); assertTrue(hit("notification", mapOf(k.second to "true"), *base, k.first to "true")) }
        assertFalse(hit("notification", mapOf("state" to "removed"), *base))
    }
    @Test fun phoneNumbers() {
        assertTrue(phoneMatch("", "", "")); assertTrue(phoneMatch("333 123 4567", "+393331234567", "")); assertTrue(phoneMatch("Luca, mario", "+39000", "Mario Rossi")); assertFalse(phoneMatch("333 123 4567", "+393331234568", ""))
        assertTrue(phoneMatch("INPS", "inps", "")); assertFalse(phoneMatch("INPS", "+393331234567", "")); assertTrue(phoneMatch("112", "112", "")); assertFalse(phoneMatch("112", "3331112112", ""))
    }
    @Test fun callSequences() {
        fun run(vararg s: String) = CallTracker().let { t -> s.withIndex().flatMap { (i, x) -> t.push(x, "123", i * 1000L).map { it.first } } }
        assertEquals(listOf("call_incoming", "call_active", "call_ended"), run("RINGING", "RINGING", "OFFHOOK", "IDLE")); assertEquals(listOf("call_incoming", "call_missed"), run("RINGING", "IDLE", "IDLE"))
        assertEquals(listOf("call_outgoing", "call_active", "call_ended"), run("OFFHOOK", "IDLE")); assertEquals(listOf("call_outgoing", "call_active", "call_incoming", "call_ended"), run("OFFHOOK", "RINGING", "OFFHOOK", "IDLE")); assertEquals(emptyList<String>(), run("IDLE", "BOH"))
        val t = CallTracker(); t.push("RINGING", "5", 0); t.push("OFFHOOK", "", 1000); val e = t.push("IDLE", "", 61_000).single(); assertEquals("60", e.second["call_duration"]); assertEquals("5", e.second["call_number"]); assertEquals("incoming", e.second["call_type"])
    }
    @Test fun shake() {
        val d = ShakeDetector(); var n = 0; for (i in 0 until 100) if (d.push(0f, 0f, 9.81f, i * 20L) != null) n++; assertEquals(0, n)
        for (i in 0 until 40) if (d.push(if (i % 5 == 0) 25f else 0f, 0f, 9.81f, 3000 + i * 40L) != null) n++; assertTrue("$n", n in 1..2)
        val s = ShakeDetector(); assertNull(s.push(30f, 0f, 0f, 0)); assertNull(s.push(0f, 0f, 9f, 50)); assertNull(s.push(30f, 0f, 0f, 5000)) // urti isolati
    }
    @Test fun stepsAcrossDaysAndReboots() {
        var s = StepDay(10, 1000, 50).push(10, 1010); assertEquals(60, s.today); s = s.push(10, 5); assertEquals(65, s.today); s = s.push(11, 25); assertEquals(20, s.today); assertEquals(s, StepDay.parse(s.toString())); assertNull(StepDay.parse("x"))
    }
    @Test fun geofence() {
        assertEquals(true, insideFence(null, 50.0, 20.0, 200.0)); assertEquals(true, insideFence(true, 230.0, 20.0, 200.0)); assertEquals(false, insideFence(true, 400.0, 30.0, 200.0)); assertEquals(true, insideFence(true, 5000.0, 2000.0, 200.0)); assertNull(insideFence(null, 215.0, 30.0, 200.0))
        assertEquals(41.9 to 12.5, parsePlace("41.9, 12.5")); assertEquals(-33.0 to 151.0, parsePlace("-33;151;200")); assertEquals(250.0, placeRadius("41.9,12.5,250")!!, 0.0); assertNull(placeRadius("41.9,12.5")); assertNull(parsePlace("Roma")); assertNull(parsePlace("200,10"))
    }
    @Test fun nextTimes() {
        val rome = ZoneId.of("Europe/Rome"); val now = LocalDateTime.parse("2026-12-29T10:00:00").atZone(rome); fun next(t: String, vararg p: Pair<String, String>) = nextTime(t, { mapOf(*p)[it].orEmpty() }, now) { null }?.toLocalDateTime()?.toString()
        assertEquals("2026-12-30T08:00", next("time", "time" to "08:00")); assertEquals("2026-12-31T08:00", next("month_day", "time" to "08:00", "day" to "0")); assertEquals("2026-12-29T10:15", next("interval", "every" to "15", "unit" to "min"))
        assertNull(next("interval", "every" to "0")); assertNull(next("month_day", "day" to "40")); assertNull(next("cron", "cron" to "boh")); assertNull(next("sun", "place" to ""))
        val sunset = next("sun", "place" to "41.9,12.5", "event" to "set", "offset" to "-30")!!; assertTrue(sunset, sunset.startsWith("2026-12-29T16:1")); assertTrue(next("sun", "place" to "41.9,12.5", "event" to "rise", "days" to "7")!!.startsWith("2027-01-03T07"))
        assertEquals(1000L, intervalMs { if (it == "every") "0.1" else "s" })
    }
    @Test fun variableTrigger() {
        fun v(op: String, value: String, old: String, new: String, vararg x: Pair<String, String>) = hit("variable", mapOf("var" to "t", "op" to op, "value" to value, *x), "variable_name" to "t", "variable_value" to new, "variable_prev" to old)
        assertTrue(v(">", "10", "9", "11")); assertFalse(v(">", "10", "11", "12")); assertTrue(v(">", "10", "11", "12", "repeat" to "true")); assertTrue(v("==", "si", "no", "si")); assertTrue(v("any", "", "a", "b")); assertFalse(hit("variable", mapOf("var" to "z"), "variable_name" to "t"))
    }
    @Test fun appsScreenAndLinks() {
        val e = arrayOf("fg_app_package" to "a", "fg_prev_package" to "b"); assertTrue(hit("app_foreground", mapOf("app" to "a"), *e)); assertFalse(hit("app_foreground", mapOf("app" to "b"), *e)); assertTrue(hit("app_foreground", mapOf("app" to "b", "state" to "close"), *e))
        val s = arrayOf("screen_text" to "Ordine\nPagato", "screen_text_prev" to "Ordine", "screen_app_package" to "p", "screen_app_prev" to "p"); assertTrue(hit("screen_text", mapOf("text" to "pagato"), *s)); assertFalse(hit("screen_text", mapOf("text" to "ordine"), *s)); assertFalse(hit("screen_text", mapOf("text" to ""), *s)); assertTrue(hit("screen_text", mapOf("text" to "pagato", "mode" to "equals"), *s))
        assertTrue(hit("link", mapOf("path" to "/luci"), "link_path" to "luci")); assertFalse(hit("link", mapOf("path" to ""), "link_path" to "")); assertFalse(hit("intent", mapOf("action" to ""), "intent_action" to ""))
        assertTrue(hit("cell_tower", mapOf("cells" to "12\n13"), "cell_ids" to "13,9", "cell_ids_prev" to "9")); assertTrue(hit("network", mapOf("state" to "back"), "state" to "wifi", "network_prev" to "none"))
        assertTrue(hit("wifi_ssid", mapOf("ssid" to "Casa, sala\nUfficio"), "state" to "connected", "ssid" to "Casa, sala"))
    }
    @Test fun mqttRetainedIgnoredByDefault() { val p = mapOf("topic" to "casa/+"); assertTrue(hit("mqtt", p, "mqtt_topic" to "casa/luce", "mqtt_payload" to "on")); assertFalse(hit("mqtt", p, "mqtt_topic" to "casa/luce", "mqtt_retained" to "true")); assertTrue(hit("mqtt", p + ("retained" to "true"), "mqtt_topic" to "casa/luce", "mqtt_retained" to "true")) }
    @Test fun smallParsers() {
        assertEquals("ciao", ndefRecord("T", byteArrayOf(2) + "itciao".toByteArray())); assertEquals("https://a.it", ndefRecord("U", byteArrayOf(4) + "a.it".toByteArray())); assertEquals("", ndefRecord("T", byteArrayOf(63))); assertEquals("", ndefRecord("U", ByteArray(0)))
        val l = parseLogLine("1735460000.123  1234  5678 I ActivityManager: Start: proc x")!!; assertEquals("ActivityManager", l.tag); assertEquals("Start: proc x", l.msg); assertEquals("1234", l.pid); assertNull(parseLogLine("--------- beginning of main"))
        assertEquals("a_b_c", magicKey("a-b c")); assertTrue(secretEquals("abc", "abc")); assertFalse(secretEquals("abc", "abd")); assertFalse(secretEquals("", "")); assertEquals(2000L, backoffMs(0)); assertEquals(300_000L, backoffMs(40))
    }
}
