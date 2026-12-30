package org.autodroid.app

import java.io.*
import java.net.*
import java.util.concurrent.*
import kotlin.random.Random
import kotlinx.coroutines.*
import org.autodroid.app.engine.*
import org.junit.Assert.*
import org.junit.Test

class NetTest {
    private fun parse(s: String) = Http.parse(s.toByteArray().inputStream())
    private fun bad(code: Int, s: String) { try { parse(s); throw AssertionError("accettata: ${s.take(60)}") } catch (e: HttpBad) { assertEquals(s.take(60), code, e.code) } }

    @Test fun parsesRequests() {
        val r = parse("GET /casa/luce%20uno?x=1&n=a+b%26c&vuoto HTTP/1.1\r\nHost: a\r\nX-Y:  z \r\n\r\n")!!
        assertEquals("casa/luce uno", r.path); assertEquals(listOf("x" to "1", "n" to "a b&c", "vuoto" to ""), r.query); assertEquals("z", r.headers["x-y"]); assertNull(parse(""))
        assertEquals("perché", parse("POST /a HTTP/1.1\r\nContent-Length: 7\r\n\r\nperché")!!.text)
        assertEquals("ciao mondo", parse("POST /a HTTP/1.1\r\nTransfer-Encoding: chunked\r\n\r\n5\r\nciao \r\n5;x=y\r\nmondo\r\n0\r\n\r\n")!!.text)
        assertEquals("a", parse("GET http://host:80/a HTTP/1.1\n\n")!!.path); assertEquals("casa/più", parse("GET /casa/più HTTP/1.1\r\n\r\n")!!.path)
    }
    @Test fun rejectsMalformedRequests() {
        for (s in listOf("GET\r\n\r\n", "GET / HTTP/1.1 x\r\n\r\n", "get / HTTP/1.1\r\n\r\n", "GET / FTP/1.1\r\n\r\n", "GET a HTTP/1.1\r\n\r\n", "GET /%zz HTTP/1.1\r\n\r\n", "GET /%4 HTTP/1.1\r\n\r\n", "GET /?a=% HTTP/1.1\r\n\r\n", "GET / HTTP/1.1\r\nsenza-due-punti\r\n\r\n", "GET / HTTP/1.1\r\nA: b\r\n", "GET / HTTP/1.1\r\n A: b\r\n\r\n",
            "POST / HTTP/1.1\r\nContent-Length: -1\r\n\r\n", "POST / HTTP/1.1\r\nContent-Length: 5\r\n\r\nabc", "POST / HTTP/1.1\r\nContent-Length: 1\r\nContent-Length: 2\r\n\r\nab", "POST / HTTP/1.1\r\nContent-Length: 3\r\nTransfer-Encoding: chunked\r\n\r\n0\r\n\r\n", "POST / HTTP/1.1\r\nTransfer-Encoding: chunked\r\n\r\nzz\r\n", "POST / HTTP/1.1\r\nTransfer-Encoding: chunked\r\n\r\n2\r\nabcd\r\n0\r\n\r\n")) bad(400, s)
        bad(413, "POST / HTTP/1.1\r\nContent-Length: 99999999\r\n\r\n"); bad(413, "POST / HTTP/1.1\r\nTransfer-Encoding: chunked\r\n\r\nfffffff\r\n"); bad(431, "GET /${"a".repeat(9000)} HTTP/1.1\r\n\r\n"); bad(431, "GET / HTTP/1.1\r\n${"A: b\r\n".repeat(100)}\r\n"); bad(501, "POST / HTTP/1.1\r\nTransfer-Encoding: gzip\r\n\r\n")
    }
    @Test fun fuzzNeverCrashes() {
        val rnd = Random(1); val seed = "POST /a%20b?token=x HTTP/1.1\r\nContent-Length: 4\r\nTransfer-Encoding: chunked\r\n\r\n4\r\n{\"a\"\r\n0\r\n\r\n".toByteArray()
        repeat(5000) { val b = seed.copyOf(); repeat(rnd.nextInt(1, 6)) { b[rnd.nextInt(b.size)] = rnd.nextInt(256).toByte() }; try { Http.parse(b.copyOf(rnd.nextInt(b.size + 1)).inputStream())?.let { Http.vars(it) } } catch (e: HttpBad) {} }
    }
    @Test fun variablesFromQueryFormAndJson() {
        fun v(type: String, body: String) = Http.vars(parse("POST /p?token=segreto&q=1 HTTP/1.1\r\nContent-Type: $type\r\nContent-Length: ${body.toByteArray().size}\r\n\r\n$body")!!)
        val j = v("application/json", """{"nome":"Al","n":3,"sub":{"k":[1,2]},"a-b":true}"""); assertEquals("Al", j["webhook_param_nome"]); assertEquals("3", j["webhook_param_n"]); assertEquals("""{"k":[1,2]}""", j["webhook_param_sub"]); assertEquals("true", j["webhook_param_a_b"]); assertEquals("1", j["webhook_param_q"])
        assertFalse(j.values.any { "segreto" in it }); assertFalse("webhook_param_token" in j); assertEquals("b c", v("application/x-www-form-urlencoded", "a=b+c")["webhook_param_a"])
        for (x in listOf("{", "{\"a\":", "{\"a\":" + "[".repeat(100_000), "[1]", "{}", "")) assertEquals(x, v("application/json", x)["webhook_body"])
    }
    @Test fun responsesCannotBeSplit() { val s = String(Http.encode(HttpRes(200, "x", "text/html\r\nSet-Cookie: a=b"))); assertFalse(s.contains("\nSet-Cookie")); assertTrue(String(Http.encode(HttpRes(9999))).startsWith("HTTP/1.1 500")) }

    private fun call(port: Int, path: String, auth: String? = null, method: String = "GET", body: String? = null): Pair<Int, String> {
        val c = URL("http://127.0.0.1:$port$path").openConnection() as HttpURLConnection; c.requestMethod = method; auth?.let { c.setRequestProperty("Authorization", it) }; if (body != null) { c.doOutput = true; c.outputStream.write(body.toByteArray()) }
        val code = c.responseCode; return code to (if (code < 400) c.inputStream else c.errorStream)?.reader()?.readText().orEmpty()
    }
    @Test fun serverRequiresToken() {
        HttpServer(0, { "t0k" }, readMs = 700) { r -> if (r.path == "boom") error("x") else HttpRes(201, r.path + ":" + r.text, "application/json") }.use { s ->
            assertEquals(401, call(s.port, "/a").first); assertEquals(401, call(s.port, "/a?token=no").first); assertEquals(401, call(s.port, "/a?token=t0k", "Bearer no").first)
            assertEquals(201 to "a:", call(s.port, "/a?token=t0k")); assertEquals(201 to "a/b:ciao", call(s.port, "/a/b", "Bearer t0k", "POST", "ciao")); assertEquals(405, call(s.port, "/a?token=t0k", method = "DELETE").first); assertEquals(500, call(s.port, "/boom?token=t0k").first)
            Socket("127.0.0.1", s.port).use { k -> k.getOutputStream().write("GET /a HTTP/1.1\r\nX".toByteArray()); val t = System.nanoTime(); assertTrue(k.getInputStream().bufferedReader().readLine().contains("408")); assertTrue((System.nanoTime() - t) / 1_000_000 < 3000) }
        }
        HttpServer(0, { "" }) { HttpRes(200) }.use { assertEquals(401, call(it.port, "/a?token=").first) } // senza token configurato non passa nessuno
    }
    @Test fun serverLimitsConnections() {
        val gate = CountDownLatch(1)
        HttpServer(0, { "t" }, maxConn = 2) { gate.await(5, TimeUnit.SECONDS); HttpRes(200) }.use { s ->
            val f = (1..2).map { CompletableFuture.supplyAsync { call(s.port, "/a?token=t").first } }; Thread.sleep(400); assertEquals(503, call(s.port, "/a?token=t").first); gate.countDown(); f.forEach { assertEquals(200, it.get(5, TimeUnit.SECONDS)) }
        }
    }
    @Test fun pendingAnswers() {
        val p = HttpPending(); assertEquals("ok", p.await("a", 2000) { CompletableFuture.runAsync { assertTrue(p.respond("a", HttpRes(200, "ok"))) } }.body); assertEquals(504, p.await("b", 50) {}.code); assertFalse(p.respond("b", HttpRes(200)))
    }

    // ---- MQTT ----
    @Test fun mqttCodec() {
        val m = MqttCodec.message(MqttCodec.read(MqttCodec.publish("a/è", "ciao".toByteArray(), 1, true, 77).inputStream())); assertEquals("a/è", m.topic); assertEquals("ciao", m.text); assertEquals(1, m.qos); assertTrue(m.retain); assertEquals(77, m.pid)
        for (n in listOf(0, 1, 121, 127, 128, 16_383, 16_384, 200_000)) assertEquals(n, MqttCodec.read(MqttCodec.packet(3, 0, ByteArray(n)).inputStream()).body.size)
        assertArrayEquals(byteArrayOf(0x10, 21, 0, 4) + "MQTT".toByteArray() + byteArrayOf(4, 0xC2.toByte(), 0, 60, 0, 1) + "i".toByteArray() + byteArrayOf(0, 1) + "u".toByteArray() + byteArrayOf(0, 3) + "pwd".toByteArray(), MqttCodec.connect("i", "u", "pwd", 60))
        assertThrows(IOException::class.java) { MqttCodec.read(byteArrayOf(0x30, -1, -1, -1, -1, 1).inputStream()) }; assertThrows(IOException::class.java) { MqttCodec.read(byteArrayOf(0x30, 5, 0).inputStream()) }; assertThrows(IOException::class.java) { MqttCodec.message(MqttPacket(3, 0, byteArrayOf(0, 9, 1))) }; assertThrows(IOException::class.java) { MqttCodec.publish("a/#", ByteArray(0), 0, false, 0) }
    }
    @Test fun mqttTopics() {
        for ((f, t) in listOf("a/b" to "a/b", "a/+" to "a/b", "a/#" to "a", "a/#" to "a/b/c", "#" to "x/y", "+/+" to "a/b", "+" to "a", "a/+/c" to "a//c")) assertTrue("$f $t", MqttCodec.matches(f, t))
        for ((f, t) in listOf("a/b" to "a", "a/+" to "a", "a/+" to "a/b/c", "+" to "a/b", "#" to "\$SYS/x", "+/x" to "\$SYS/x", "a/b" to "a/B")) assertFalse("$f $t", MqttCodec.matches(f, t))
        assertTrue(MqttCodec.validFilter("a/+/#")); for (f in listOf("", "a/#/b", "a#", "a+/b")) assertFalse(f, MqttCodec.validFilter(f))
    }

    /** Broker finto: accetta le connessioni, registra i pacchetti e inoltra ciò che il test gli chiede. */
    private class Broker(val code: Int = 0) : Closeable {
        val server = ServerSocket(0); val got = LinkedBlockingQueue<MqttPacket>(); @Volatile var peer: Socket? = null; val port get() = server.localPort; @Volatile var ack = true
        init { Thread { while (!server.isClosed) try { val s = server.accept(); peer = s; Thread { try { while (true) { val p = MqttCodec.read(s.getInputStream()); when (p.type) {
            1 -> send(byteArrayOf(0x20, 2, 0, code.toByte())); 8 -> send(byteArrayOf(0x90.toByte(), 3, p.body[0], p.body[1], 1)); 3 -> if (ack && p.flags and 6 == 2) send(MqttCodec.puback(MqttCodec.message(p).pid)); 12 -> send(byteArrayOf(0xD0.toByte(), 0)) }; got += p } } catch (e: IOException) {} }.start() } catch (e: IOException) {} }.start() }
        fun send(b: ByteArray) = synchronized(this) { peer!!.getOutputStream().run { write(b); flush() } }
        fun next(type: Int): MqttPacket { val end = System.nanoTime() + 6_000_000_000; while (true) { val p = got.poll(end - System.nanoTime(), TimeUnit.NANOSECONDS) ?: throw AssertionError("pacchetto $type non arrivato"); if (p.type == type) return p } }
        override fun close() { server.close(); peer?.close() }
    }
    private fun cfg(b: Broker) = MqttCfg("127.0.0.1", b.port, false, "u", "segreta")

    @Test fun mqttClientAgainstFakeBroker() = Broker().use { b ->
        val msgs = LinkedBlockingQueue<MqttMsg>(); val logs = CopyOnWriteArrayList<String>(); val c = MqttClient(cfg(b), listOf("casa/#"), 2, { logs += it }) { msgs += it }
        val scope = CoroutineScope(Dispatchers.IO); scope.launch { c.run() }
        try {
            b.next(1); b.next(8); b.send(MqttCodec.publish("casa/t", "21".toByteArray(), 1, false, 9)); val m = msgs.poll(3, TimeUnit.SECONDS)!!; assertEquals("casa/t", m.topic); assertEquals("21", m.text); assertEquals(9, MqttCodec.u16(b.next(4).body, 0))
            runBlocking { c.publish("casa/x", "on", 1, true) }; assertEquals("on", MqttCodec.message(b.next(3)).text); b.next(12) // PINGREQ entro metà keepalive
            b.peer!!.close(); b.next(1); b.next(8); b.send(MqttCodec.publish("casa/dopo", ByteArray(0), 0, false, 0)); assertEquals("casa/dopo", msgs.poll(3, TimeUnit.SECONDS)!!.topic) // riconnessione
            assertFalse(logs.any { "segreta" in it })
        } finally { c.close(); scope.cancel() }
    }
    @Test fun mqttPublishOnceAndErrors() {
        Broker().use { b -> runBlocking { withTimeout(5000) { MqttClient.publishOnce(cfg(b), "a", "ciao", 1, false) } }; assertEquals("ciao", MqttCodec.message(b.next(3)).text) }
        Broker(5).use { b -> val e = assertThrows(IOException::class.java) { runBlocking { withTimeout(5000) { MqttClient.publishOnce(cfg(b), "a", "x", 0, false) } } }; assertTrue("${e.message}", "non autorizzato" in e.message!!) }
    }

    // ---- ntfy ----
    @Test fun ntfyLines() {
        val m = ntfyMessage("""{"id":"x1","time":1,"event":"message","topic":"t","message":"ciao","title":"T","tags":["a","b"],"priority":5}""")!!; assertEquals("ciao", m["ntfy_message"]); assertEquals("a,b", m["ntfy_tags"]); assertEquals("5", m["ntfy_priority"])
        for (l in listOf("", "{", "[]", """{"event":"keepalive"}""", "null")) assertNull(l, ntfyMessage(l)); assertTrue(NtfyTopic("https://ntfy.sh", "abc_1", "").valid); assertFalse(NtfyTopic("https://ntfy.sh", "a/b", "").valid); assertFalse(NtfyTopic("file:///x", "a", "").valid); assertFalse("tk" in NtfyTopic("https://n", "a", "tk").toString())
    }
    @Test fun ntfyStreamReconnectsWithoutDuplicates() {
        val reqs = LinkedBlockingQueue<String>(); val got = LinkedBlockingQueue<String>(); val srv = ServerSocket(0)
        fun ev(id: String) = """{"id":"$id","event":"message","topic":"t","message":"m$id"}""" + "\n"
        Thread { var n = 0; while (!srv.isClosed) try { srv.accept().use { s -> val r = s.getInputStream().bufferedReader(); val h = generateSequence { r.readLine()?.ifEmpty { null } }.toList(); reqs += h.joinToString("\n"); s.getOutputStream().write(("HTTP/1.1 200 OK\r\nConnection: close\r\n\r\n" + if (n++ == 0) ev("1") else ev("1") + ev("2")).toByteArray()) } } catch (e: IOException) {} }.start()
        val c = NtfyClient(NtfyTopic("http://127.0.0.1:${srv.localPort}", "t", "tok")) { got += it.getValue("ntfy_message") }; val scope = CoroutineScope(Dispatchers.IO); scope.launch { c.run() }
        try { assertEquals("m1", got.poll(4, TimeUnit.SECONDS)); assertTrue(reqs.poll(1, TimeUnit.SECONDS)!!.contains("Bearer tok")); assertEquals("m2", got.poll(5, TimeUnit.SECONDS)); assertTrue(reqs.poll(1, TimeUnit.SECONDS)!!.startsWith("GET /t/json?since=1 ")) } finally { c.close(); scope.cancel(); srv.close() }
    }
}
