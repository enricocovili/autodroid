package org.autodroid.app

import com.sun.net.httpserver.HttpServer
import java.io.File
import java.io.IOException
import java.net.InetSocketAddress
import org.autodroid.app.engine.*
import org.junit.*
import org.junit.Assert.*

class HttpClientTest {
    private lateinit var s: HttpServer; private lateinit var other: HttpServer; private val auth = mutableListOf<String?>()
    private val base get() = "http://127.0.0.1:${s.address.port}"
    private fun server() = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    @Before fun up() {
        s = server(); other = server()
        s.createContext("/echo") { x -> val b = x.requestBody.readBytes(); val o = "${x.requestMethod}|${x.requestHeaders.getFirst("X-A")}|${x.requestHeaders.getFirst("Content-Type")}|${String(b)}".toByteArray(); x.responseHeaders.add("X-R", "sì".take(1)); x.sendResponseHeaders(200, o.size.toLong()); x.responseBody.use { it.write(o) } }
        s.createContext("/go") { x -> x.responseHeaders.add("Location", "/echo"); x.sendResponseHeaders(302, -1); x.close() }
        s.createContext("/away") { x -> x.responseHeaders.add("Location", "http://127.0.0.1:${other.address.port}/a"); x.sendResponseHeaders(302, -1); x.close() }
        s.createContext("/loop") { x -> x.responseHeaders.add("Location", "/loop"); x.sendResponseHeaders(302, -1); x.close() }
        s.createContext("/file") { x -> x.responseHeaders.add("Location", "file:///etc/passwd"); x.sendResponseHeaders(302, -1); x.close() }
        s.createContext("/no") { x -> val o = "manca".toByteArray(); x.sendResponseHeaders(404, o.size.toLong()); x.responseBody.use { it.write(o) } }
        s.createContext("/big") { x -> x.sendResponseHeaders(200, 0); runCatching { x.responseBody.use { o -> repeat(100) { o.write(ByteArray(10_000)) } } } }
        other.createContext("/a") { x -> auth += x.requestHeaders.getFirst("Authorization"); x.sendResponseHeaders(200, 2); x.responseBody.use { it.write("ok".toByteArray()) } }
        s.start(); other.start()
    }
    @After fun down() { s.stop(0); other.stop(0) }

    @Test fun postAndHeaders() {
        val r = HttpClient.send(HttpCall("$base/echo", "POST", HttpClient.headers(listOf("X-A: 1\r\nX-B: iniettato", "Content-Type: a/b")), "però".toByteArray()))
        assertEquals(200, r.code); assertEquals("POST|1 X-B: iniettato|a/b|però", r.body); assertEquals("s", r.headers["x-r"])
    }
    @Test fun redirects() {
        assertTrue(HttpClient.send(HttpCall("$base/go", "POST", body = "x".toByteArray())).body.startsWith("GET|")); assertEquals(302, HttpClient.send(HttpCall("$base/go", follow = false)).code)
        for (p in listOf("loop", "file")) assertThrows(IOException::class.java) { HttpClient.send(HttpCall("$base/$p")) }
    }
    @Test fun credentialsDoNotFollowToAnotherServer() { HttpClient.send(HttpCall("$base/away", headers = listOf(HttpClient.basic("u", "p")))); assertEquals(listOf<String?>(null), auth) }
    @Test fun errorsKeepTheBody() { val r = HttpClient.send(HttpCall("$base/no")); assertEquals(404, r.code); assertEquals("manca", r.body) }
    @Test fun downloadLimitLeavesNoPartialFile() {
        val f = File.createTempFile("scarico", ".bin"); f.writeText("vecchio")
        assertThrows(IOException::class.java) { HttpClient.send(HttpCall("$base/big", file = f, maxBytes = 50_000)) }; assertEquals("vecchio", f.readText()); assertFalse(File(f.path + ".part").exists())
        assertEquals(1_000_000, HttpClient.send(HttpCall("$base/big", file = f, maxBytes = 2_000_000)).bytes); assertEquals(1_000_000, f.length()); f.delete()
    }
    @Test fun badInput() { assertThrows(IOException::class.java) { HttpClient.headers(listOf("senza due punti")) }; assertThrows(IOException::class.java) { HttpClient.send(HttpCall("$base/echo", "GET", body = ByteArray(1))) }; assertThrows(IOException::class.java) { HttpClient.send(HttpCall("ftp://x/")) } }
}
