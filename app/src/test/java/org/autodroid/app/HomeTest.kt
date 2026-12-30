package org.autodroid.app

import java.io.*
import java.net.*
import java.security.KeyStore
import java.util.concurrent.*
import javax.net.ssl.*
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import org.autodroid.app.core.*
import org.autodroid.app.engine.*
import org.junit.Assert.*
import org.junit.BeforeClass
import org.junit.Test

/** Cronometro, beacon, Android Auto e Philips Hue: logica pura e un bridge finto su TLS. */
class HomeTest {
    // ---- cronometro ----
    private fun at(mono: Long, wall: Long, boot: Int = 1) = Clocks(mono, wall, boot)

    @Test fun stopwatchCountsAndPauses() {
        var w = Watch.apply("start", null, at(1000, 0))!!; assertEquals(5000, w.elapsed(at(6000, 0))); assertEquals(w, Watch.apply("start", w, at(6000, 0)))
        w = Watch.apply("pause", w, at(6000, 0))!!; assertEquals(5000, w.elapsed(at(99_000, 0))); assertNull(w.left(9000, at(99_000, 0)))
        w = Watch.apply("resume", w, at(100_000, 0))!!; assertEquals(7000, w.elapsed(at(102_000, 0))); assertEquals(2000L, w.left(9000, at(102_000, 0))); assertEquals(-1000L, w.left(6000, at(102_000, 0)))
        assertEquals(0, Watch.apply("restart", w, at(102_000, 0))!!.elapsed(at(102_000, 0))); assertNull(Watch.apply("reset", w, at(102_000, 0))); assertNull(Watch.apply("pause", null, at(1, 1)))
        assertEquals(w, Watch.parse(w.toString())); for (s in listOf(null, "", "1|true|2", "x|true|1|1|1")) assertNull(Watch.parse(s))
    }
    @Test fun stopwatchIgnoresClockChangesAndSurvivesReboot() {
        val day = 86_400_000L; val w = Watch.apply("start", null, at(1000, 10 * day))!!
        assertEquals(4000, w.elapsed(at(5000, 3 * day))) // orologio spostato indietro
        assertEquals(60_000, w.elapsed(at(500, 10 * day + 60_000, 2))) // riavvio: conta anche il tempo a telefono spento
        assertEquals(60_000, w.elapsed(at(900_000, 10 * day + 60_000, 2))) // acceso da più tempo di prima
        assertEquals(60_000, w.copy(boot = -1).elapsed(at(500, 10 * day + 60_000, -1))) // senza contatore: l'orologio interno è ripartito
        assertEquals(0, w.elapsed(at(500, 0, 2))) // ora non ancora impostata: mai negativo
        // Ora cambiata prima del riavvio: il riferimento era già stato spostato.
        assertEquals(4000 + 60_000, w.anchored(at(5000, 3 * day)).elapsed(at(10, 3 * day + 60_000, 2)))
    }
    @Test fun stopwatchUnits() { assertEquals(90_000L, stopwatchMs(1.5, "min")); assertEquals(3_600_000L, stopwatchMs(1.0, "h")); assertEquals(500L, stopwatchMs(0.5, "s")); for (v in listOf(0.0, -1.0, Double.NaN, 1e12)) assertNull(stopwatchMs(v, "s")) }

    // ---- beacon ----
    private fun hex(s: String) = Beacons.hex(s.replace(" ", ""))
    private val flags = "020106"; private val uuid = "f7826da6-4fa2-4e98-8024-bc5b71e0893e"
    private val iBeacon = hex(flags + "1aff4c000215" + uuid.replace("-", "") + "0102ff03c5" + "0000") // major 258, minor 65283, -59 dBm
    private val ns = "00112233445566778899"; private val uid = hex("$flags 0303aafe 1716aafe 00 ee $ns 0a0b0c0d0e0f 0000")
    private val url = hex("$flags 0303aafe 0d16aafe 10 f1 03 676f6f 07 2f6162")

    private fun beacon(b: ByteArray) = Beacons.parse(b)!!
    /** Come fa ScanFilter: i dati devono coincidere dove la maschera è attiva. */
    private fun chip(f: BeaconFilter, payload: ByteArray) = f.bytes().let { (d, m) -> assertEquals(d.size, m.size); payload.size >= d.size && d.indices.all { (payload[it].toInt() and m[it].toInt()) == (d[it].toInt() and m[it].toInt()) } }

    @Test fun parsesBeacons() {
        beacon(iBeacon).let { assertEquals("ibeacon", it.type); assertEquals(uuid, it.uuid); assertEquals(258, it.major); assertEquals(65283, it.minor); assertEquals(-59, it.tx); assertEquals("$uuid/258/65283", it.id) }
        beacon(uid).let { assertEquals(ns, it.namespace); assertEquals("0a0b0c0d0e0f", it.instance); assertEquals(-59, it.tx) }
        assertEquals("https://goo.com/ab", beacon(url).url)
    }
    @Test fun rejectsBrokenAdvertisements() {
        for (i in 0 until iBeacon.size - 2) Beacons.parse(iBeacon.copyOf(i)); for (i in uid.indices) Beacons.parse(uid.copyOf(i)); assertNull(Beacons.parse(iBeacon.copyOf(20)))
        for (s in listOf("", "00", "ff", "02ff", "03ff4c00", "1aff4c0002", "0416aafe10", "0516aafe10f1", "0616aafe10f109", "1aff4d000215" + "00".repeat(21))) assertNull(s, Beacons.parse(hex(s)))
        val r = java.util.Random(7); repeat(20_000) { Beacons.parse(ByteArray(r.nextInt(62)).also(r::nextBytes)) }
    }
    @Test fun beaconFilters() {
        fun f(vararg p: Pair<String, String>) = BeaconFilter.of { mapOf(*p)[it].orEmpty() }
        val any = f("kind" to "ibeacon"); val exact = f("kind" to "ibeacon", "uuid" to uuid.uppercase(), "major" to "258", "minor" to "65283"); val other = f("kind" to "ibeacon", "minor" to "3")
        val ad = beacon(iBeacon); val body = iBeacon.copyOfRange(7, 7 + 23)
        for ((x, ok) in listOf(any to true, exact to true, other to false)) { assertEquals(ok, x.matches(ad, "")); assertEquals(ok, chip(x, body)) }
        val u = f("kind" to "eddystone_uid", "instance" to "0A0B0C0D0E0F"); assertTrue(u.matches(beacon(uid), "")); assertFalse(u.matches(ad, "")); assertTrue(chip(u, uid.copyOfRange(11, uid.size))); assertFalse(chip(f("kind" to "eddystone_uid", "namespace" to "ff112233445566778899"), uid.copyOfRange(11, uid.size)))
        assertTrue(f("kind" to "eddystone_url", "url" to "GOO.com").matches(beacon(url), "")); assertFalse(f("kind" to "eddystone_url").matches(beacon(uid), ""))
        val a = f("kind" to "address", "address" to "aa-bb-cc-dd-ee-0f"); assertEquals("AA:BB:CC:DD:EE:0F", a.address); assertTrue(a.matches(null, "AA:BB:CC:DD:EE:0F")); assertFalse(a.matches(ad, "AA:BB:CC:DD:EE:00"))
        for (p in listOf(listOf("kind" to "ibeacon", "uuid" to "123"), listOf("kind" to "ibeacon", "major" to "70000"), listOf("kind" to "ibeacon", "minor" to "x"), listOf("kind" to "eddystone_uid", "instance" to "zz0000000000"), listOf("kind" to "address"))) assertThrows("$p", ActionError::class.java) { f(*p.toTypedArray()) }
    }
    @Test fun beaconDistance() {
        assertEquals(1.0, Beacons.distance(-59, -59)!!, 1e-9); assertEquals(10.0, Beacons.distance(-59, -79)!!, 1e-9); assertNull(Beacons.distance(null, -60)); assertNull(Beacons.distance(-59, 127))
        assertEquals("10", beacon(iBeacon).vars("AA", -79)["beacon_distance"]); assertEquals("", BeaconAd("address", "AA").vars("AA", -79)["beacon_distance"]); assertEquals("", BeaconAd("address", "AA").vars("AA", -79)["beacon_major"])
    }
    @Test fun beaconPresence() {
        val here = BeaconPresence(null, 60_000, 0); assertFalse(here.sighted(5000)); assertEquals(65_000L, here.deadline()); assertFalse(here.tick(64_000)); assertTrue(here.tick(65_000)); assertNull(here.deadline()); assertFalse(here.tick(200_000)); assertTrue(here.sighted(300_000)); assertFalse(here.sighted(301_000))
        val far = BeaconPresence(null, 60_000, 0); assertFalse(far.tick(20_000)); assertFalse(far.tick(31_000)); assertTrue(far.sighted(40_000))
        assertTrue(BeaconPresence(null, 60_000, 0).sighted(40_000)) // CPU addormentata: il controllo non è mai passato
        val saved = BeaconPresence(true, 60_000, 1000); assertFalse(saved.sighted(2000)); saved.resume(500_000); assertFalse(saved.tick(550_000)); assertTrue(saved.tick(560_000))
    }

    // ---- Android Auto ----
    @Test fun carConnectionValues() { assertEquals(listOf("none", "none", "native", "projection", "none"), listOf(null, 0, 1, 2, 9).map { CarLink.kind(it) }) }

    // ---- Philips Hue ----
    private val lamp = "11111111-2222-3333-4444-555555555555"; private val room = "21111111-2222-3333-4444-555555555555"; private val grp = "31111111-2222-3333-4444-555555555555"; private val scene = "41111111-2222-3333-4444-555555555555"
    private val dev = "51111111-2222-3333-4444-555555555555"; private val pir = "61111111-2222-3333-4444-555555555555"; private val btn = "71111111-2222-3333-4444-555555555555"
    private val resources = """{"errors":[],"data":[{"id":"$lamp","type":"light","metadata":{"name":"Lampada | studio"},"on":{"on":false}},
        {"id":"$room","type":"room","metadata":{"name":"Salotto"},"services":[{"rid":"$grp","rtype":"grouped_light"}]},{"id":"$grp","type":"grouped_light","on":{"on":true}},
        {"id":"$scene","type":"scene","metadata":{"name":"Relax"},"group":{"rid":"$room","rtype":"room"}},{"id":"$dev","type":"device","metadata":{"name":"Ingresso"}},
        {"id":"$pir","type":"motion","owner":{"rid":"$dev","rtype":"device"},"motion":{"motion_report":{"changed":"x","motion":false}}},{"id":"$btn","type":"button","owner":{"rid":"$dev"},"metadata":{"control_id":2}},{"id":"b","type":"boh"},7]}"""
    private val model get() = HueModel.parse(Json.parseToJsonElement(resources))

    @Test fun hueBodies() {
        assertEquals("""{"on":{"on":true},"dimming":{"brightness":40.0},"color":{"xy":{"x":0.6401,"y":0.33}},"dynamics":{"duration":1500}}""", Hue.lightBody(true, 40.0, Hue.xy("#FF0000"), 300, 1500).toString())
        assertEquals("""{"on":{"on":false}}""", Hue.lightBody(false, 40.0, 0.1 to 0.1, 300, null).toString()); assertEquals("""{"color_temperature":{"mirek":370}}""", Hue.lightBody(null, null, null, Hue.mirek(2700.0), null).toString())
        assertEquals(153, Hue.mirek(9000.0)); assertEquals(500, Hue.mirek(0.0)); assertNull(Hue.xy("#000000")); assertNull(Hue.xy("rosso")); assertEquals(0.3127, Hue.xy("ffffff")!!.first, 0.001)
        assertEquals("""{"recall":{"action":"dynamic_palette","dimming":{"brightness":20.0},"duration":2000}}""", Hue.sceneBody(false, true, 20.0, 2000).toString()); assertEquals("""{"recall":{"action":"activate"}}""", Hue.sceneBody(true, true, 20.0, 2000).toString())
        assertThrows(IOException::class.java) { Hue.safeId("../../api") }; assertEquals("192.168.1.2", Hue.host(" https://192.168.1.2/ ")); for (s in listOf("", "a/b", "a b", "u@h", "h:x")) assertNull(s, Hue.host(s))
    }
    @Test fun hueModel() {
        val m = model; assertEquals("Lampada   studio", m.find("light", lamp)!!.name); assertEquals(grp, m.find("group", "salotto")!!.act); assertEquals("Salotto · Relax", m.find("scene", "$scene|Vecchio nome")!!.name); assertEquals(room, m.find("group", "sparito|Salotto")!!.id)
        assertEquals("Ingresso", m.of("motion").single().name); assertEquals(2, m.of("button").single().control); assertNull(m.find("light", "Salotto")); assertEquals(0, HueModel.parse(JsonNull).items.size)
    }
    private fun update(id: String, body: String, type: String = "update") = """[{"creationtime":"t","id":"e","type":"$type","data":[{"id":"$id",$body}]}]"""
    @Test fun hueEvents() {
        val t = HueTracker(model); fun p(id: String, b: String) = t.push(update(id, b)).events
        assertEquals("on", p(lamp, """"on":{"on":true}""").single()["state"]); assertTrue(p(lamp, """"on":{"on":true}""").isEmpty()); assertTrue(p(lamp, """"dimming":{"brightness":5}""").isEmpty())
        p(grp, """"on":{"on":false}""").single().let { assertEquals("group", it["hue_type"]); assertEquals(room, it["hue_id"]); assertEquals("off", it["state"]) }
        assertEquals("detected", p(pir, """"motion":{"motion_report":{"changed":"y","motion":true},"motion":true}""").single()["state"]); assertEquals("clear", p(pir, """"motion":{"motion":false}""").single()["state"])
        val press = """"button":{"button_report":{"updated":"1","event":"initial_press"},"last_event":"initial_press"}"""; assertEquals("2", p(btn, press).single()["hue_button"]); assertTrue(p(btn, press).isEmpty()); assertEquals(1, p(btn, press.replace("\"1\"", "\"2\"")).size)
        assertTrue(t.push(update(lamp, """"x":1""", "delete")).stale); for (s in listOf("", "{", "null", "{}", "[1]", """[{"type":"update"}]""")) assertTrue(s, t.push(s).events.isEmpty())
        p(lamp, """"on":{"on":true}"""); assertEquals(setOf("light off"), t.replace(model).filter { it["hue_id"] == lamp }.map { "${it["hue_type"]} ${it["state"]}" }.toSet()); assertTrue(t.replace(model).isEmpty())
        t.replace(model); assertEquals("on", p(lamp, """"on":{"on":true}""").single()["state"])
    }
    @Test fun sseFraming() { val s = SseParser(); assertNull(s.push(": hi")); assertNull(s.push("")); assertNull(s.push("id: 1:0")); assertNull(s.push("data: [1,")); assertNull(s.push("data:2]")); assertEquals("[1,\n2]", s.push("")); assertNull(s.push("")); assertThrows(IOException::class.java) { SseParser(10).push("data: 0123456789") } }
    @Test fun hueTriggerFilters() {
        if (Registry.get(Kind.TRIGGER, "hue") == null) registerTriggers(); val d = Registry.get(Kind.TRIGGER, "hue")!!; Hue.model.value = null
        fun hit(p: Map<String, String>, vararg v: Pair<String, String>) = Event("hue", mapOf(*v)).let { e -> d.match!!(Args(Node("hue", p), d, Scope(event = e)), e) }
        val on = arrayOf("hue_type" to "light", "hue_id" to lamp, "hue_name" to "Studio", "state" to "on")
        assertTrue(hit(emptyMap(), *on)); assertTrue(hit(mapOf("light" to "$lamp|Altro"), *on)); assertTrue(hit(mapOf("light" to "studio"), *on)); assertFalse(hit(mapOf("light" to "$room|Cucina"), *on)); assertFalse(hit(mapOf("state" to "off"), *on)); assertFalse(hit(mapOf("source" to "group"), *on))
        val b = arrayOf("hue_type" to "button", "hue_id" to btn, "state" to "long_press"); assertFalse(hit(mapOf("source" to "button"), *b)); assertTrue(hit(mapOf("source" to "button", "press" to "long_press"), *b)); assertTrue(hit(mapOf("source" to "motion"), "hue_type" to "motion", "state" to "detected"))
        try { Hue.model.value = HueModel(listOf(HueItem("light", lamp, "Studio"), HueItem("light", room, "Studio"))); assertFalse(hit(mapOf("light" to "$room|Studio"), *on)) } finally { Hue.model.value = null }
    }

    companion object {
        const val ID = "ecb5fafffe000001"; lateinit var good: SSLContext; lateinit var evil: SSLContext
        @BeforeClass @JvmStatic fun certs() { good = context(ID); evil = context(ID) }
        /** Certificato autofirmato con l'id del bridge come nome, senza indirizzo: come quello vero. */
        private fun context(cn: String): SSLContext {
            val f = File.createTempFile("hue", ".p12").apply { delete() }
            try {
                val p = ProcessBuilder(System.getProperty("java.home") + "/bin/keytool", "-genkeypair", "-alias", "a", "-keyalg", "EC", "-dname", "CN=$cn,O=Philips Hue,C=NL", "-validity", "2", "-storetype", "PKCS12", "-keystore", f.path, "-storepass", "password").redirectErrorStream(true).start()
                val o = p.inputStream.bufferedReader().readText(); check(p.waitFor() == 0) { o }
                val ks = KeyStore.getInstance("PKCS12").apply { f.inputStream().use { load(it, "password".toCharArray()) } }
                return SSLContext.getInstance("TLS").apply { init(KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply { init(ks, "password".toCharArray()) }.keyManagers, null, null) }
            } finally { f.delete() }
        }
    }

    /** Bridge finto: pulsante, elenco, comandi e flusso di eventi. */
    private inner class Bridge(ctx: SSLContext = good, port: Int = 0, val id: String = ID) : Closeable {
        val server = ctx.serverSocketFactory.createServerSocket(port, 10, InetAddress.getByName("127.0.0.1")); val host get() = "127.0.0.1:${server.localPort}"
        val seen = LinkedBlockingQueue<String>(); @Volatile var pressed = false; @Volatile var stream: Socket? = null; val streams = LinkedBlockingQueue<Socket>(); @Volatile var warning = ""
        init { Thread { while (!server.isClosed) try { val s = server.accept(); Thread { try { serve(s) } catch (e: IOException) { runCatching { s.close() } } }.start() } catch (e: IOException) {} }.start() }
        private fun serve(s: Socket) {
            val r = s.getInputStream().bufferedReader(); val first = r.readLine() ?: return; var len = 0; var key = ""
            while (true) { val l = r.readLine() ?: return; if (l.isEmpty()) break; if (l.startsWith("Content-Length:", true)) len = l.substringAfter(':').trim().toInt(); if (l.startsWith("hue-application-key:", true)) key = l.substringAfter(':').trim() }
            val body = CharArray(len).also { var i = 0; while (i < len) i += r.read(it, i, len - i) }.concatToString(); val (m, path) = first.split(" "); seen += "$m $path $body".trim()
            fun say(code: Int, t: String) { s.getOutputStream().write("HTTP/1.1 $code X\r\nContent-Type: application/json\r\nContent-Length: ${t.toByteArray().size}\r\nConnection: close\r\n\r\n$t".toByteArray()); s.close() }
            when {
                path == "/api/0/config" -> say(200, """{"name":"Casa","bridgeid":"${id.uppercase()}"}""")
                path == "/api" -> say(200, if (pressed) """[{"success":{"username":"chiave-segreta-1"}}]""" else """[{"error":{"type":101,"address":"","description":"link button not pressed"}}]""")
                key != "chiave-segreta-1" -> say(403, "<html>")
                path.startsWith("/eventstream") -> { s.getOutputStream().run { write("HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\nConnection: close\r\n\r\n: hi\n\n".toByteArray()); flush() }; stream = s; streams += s }
                path == "/clip/v2/resource" -> say(200, resources)
                m == "GET" -> say(200, """{"errors":[],"data":[{"id":"$lamp","on":{"on":true}}]}""")
                "boom" in body -> say(400, """{"errors":[{"description":"no"}],"data":[]}""")
                else -> say(if (warning.isEmpty()) 200 else 207, """{"errors":[${if (warning.isEmpty()) "" else """{"description":"$warning"}"""}],"data":[]}""")
            }
        }
        fun event(json: String) = stream!!.getOutputStream().run { write("id: 1:0\ndata: $json\n\n".toByteArray()); flush() }
        fun waitFor(prefix: String): String { val end = System.nanoTime() + 5_000_000_000; while (true) { val x = seen.poll(end - System.nanoTime(), TimeUnit.NANOSECONDS) ?: throw AssertionError("$prefix non arrivata"); if (x.startsWith(prefix)) return x } }
        override fun close() { server.close(); streams.forEach { runCatching { it.close() } } }
    }
    private fun paired(b: Bridge) = Hue.meet(b.host).first.copy(key = "chiave-segreta-1")

    @Test fun huePairingPinsTheCertificate() = Bridge().use { b ->
        val (cfg, info) = Hue.meet(b.host); assertEquals(ID, info.id); assertEquals("Casa", info.name); assertEquals(64, cfg.cert.length)
        assertNull(Hue.pair(cfg)); b.pressed = true; assertEquals("chiave-segreta-1", Hue.pair(cfg)); assertEquals(5, Hue.load(cfg.copy(key = "chiave-segreta-1")).items.size)
        assertFalse("segreta" in cfg.copy(key = "chiave-segreta-1").toString())
        assertTrue(assertThrows(HueError::class.java) { Hue.load(cfg.copy(key = "sbagliata")) }.permanent)
    }
    @Test fun hueRefusesOtherCertificates() {
        val cfg = Bridge().use { paired(it) }
        Bridge(evil).use { b -> val e = assertThrows(HueError::class.java) { Hue.load(cfg.copy(host = b.host)) }; assertTrue(e.permanent); assertTrue("la richiesta non deve partire", b.seen.isEmpty()) }
        Bridge(id = "ffffffffffffffff").use { b -> assertThrows(HueError::class.java) { Hue.meet(b.host) } } // nome del certificato diverso dall'id dichiarato
        ServerSocket(0).use { s -> Thread { runCatching { s.accept().use { it.getOutputStream().write("ciao\r\n".toByteArray()) } } }.start(); assertThrows(IOException::class.java) { Hue.peek("127.0.0.1:${s.localPort}") } }
    }
    @Test fun hueActionTalksToTheBridge() = Bridge().use { b ->
        if (Registry.get(Kind.ACTION, "hue_set") == null) registerActions(); val d = Registry.get(Kind.ACTION, "hue_set")!!; val cfg = paired(b)
        fun run(vararg p: Pair<String, String>) = runBlocking { d.run!!(Args(Node("hue_set", mapOf(*p)), d, Scope())) }
        try {
            Store.settings.value = mapOf("hue_host" to cfg.host, "hue_token" to cfg.key, "hue_cert" to cfg.cert); Hue.model.value = null
            run("light" to "lampada   studio", "state" to "toggle", "transition" to "0.5"); assertEquals("""PUT /clip/v2/resource/light/$lamp {"on":{"on":false},"dynamics":{"duration":500}}""", b.waitFor("PUT"))
            run("target" to "group", "group" to "$room|Salotto", "brightness" to "30", "color_mode" to "white", "kelvin" to "4000"); assertEquals("""PUT /clip/v2/resource/grouped_light/$grp {"on":{"on":true},"dimming":{"brightness":30.0},"color_temperature":{"mirek":250}}""", b.waitFor("PUT"))
            b.warning = "soft off"; run("target" to "scene", "scene" to "$scene|x"); assertEquals("""PUT /clip/v2/resource/scene/$scene {"recall":{"action":"active"}}""", b.waitFor("PUT")); assertTrue(Store.log.value.any { "soft off" in it.msg })
            for (p in listOf(arrayOf("light" to "Assente"), arrayOf("light" to lamp, "state" to "same"), arrayOf("light" to lamp, "brightness" to "0"), arrayOf("light" to lamp, "color_mode" to "color", "color" to "x"), arrayOf("target" to "scene"))) assertThrows(p.toList().toString(), ActionError::class.java) { run(*p) }
            assertFalse(b.seen.any { it.startsWith("PUT") })
        } finally { Store.settings.value = emptyMap(); Hue.model.value = null }
    }
    @Test fun hueStreamReconnects() = Bridge().use { b ->
        val got = LinkedBlockingQueue<Map<String, String>>(); val c = HueClient(paired(b)) { got += it }; val scope = CoroutineScope(Dispatchers.IO); scope.launch { c.run() }
        try {
            b.streams.poll(5, TimeUnit.SECONDS)!!; b.waitFor("GET /clip/v2/resource"); b.event(update(lamp, """"on":{"on":true}""")); assertEquals("on", got.poll(5, TimeUnit.SECONDS)!!["state"])
            b.stream!!.close(); b.streams.poll(8, TimeUnit.SECONDS)!!; b.event(update(pir, """"motion":{"motion_report":{"motion":true}}""")); assertEquals("detected", got.poll(5, TimeUnit.SECONDS)!!["state"]); assertTrue(got.isEmpty())
        } finally { c.close(); scope.cancel() }
    }
    @Test fun hueTickReplacesOnlySilentConnections() = Bridge().use { b ->
        val logs = CopyOnWriteArrayList<String>(); val c = HueClient(paired(b), { logs += it }) {}; val scope = CoroutineScope(Dispatchers.IO); scope.launch { c.run() }
        try {
            b.streams.poll(5, TimeUnit.SECONDS)!!; b.waitFor("GET /clip/v2/resource"); Thread.sleep(300)
            runBlocking { withTimeout(8000) { c.tick() } }; assertNull(b.streams.poll(300, TimeUnit.MILLISECONDS)) // ha appena parlato
            runBlocking { withTimeout(8000) { c.tick() } }; assertNotNull(b.streams.poll(3, TimeUnit.SECONDS)); assertEquals(emptyList<String>(), logs.toList())
        } finally { c.close(); scope.cancel() }
    }
    @Test fun hueQuietStreamReopensWithoutErrors() = Bridge().use { b ->
        val logs = CopyOnWriteArrayList<String>(); val c = HueClient(paired(b), { logs += it }, silenceMs = 400) {}; val scope = CoroutineScope(Dispatchers.IO); scope.launch { c.run() }
        try { repeat(4) { assertNotNull(b.streams.poll(3, TimeUnit.SECONDS)) }; assertEquals(emptyList<String>(), logs.toList()) } finally { c.close(); scope.cancel() }
    }
}
