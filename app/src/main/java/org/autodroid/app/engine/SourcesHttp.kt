package org.autodroid.app.engine

import java.io.*
import java.net.*
import java.util.concurrent.*
import kotlinx.serialization.json.Json
import org.autodroid.app.core.*

// Server HTTP locale minimo: solo librerie Java, provato in JVM.

class HttpReq(val method: String, val path: String, val query: List<Pair<String, String>>, val headers: Map<String, String>, val body: ByteArray, val ip: String = "") {
    val text get() = body.decodeToString()
}
class HttpRes(val code: Int, val body: String = "", val type: String = "text/plain; charset=utf-8")
class HttpBad(val code: Int, m: String) : IOException(m)

object Http {
    const val MAX_LINE = 8192; const val MAX_HEADERS = 64; const val MAX_BODY = 1_000_000

    private fun line(s: InputStream): String? {
        val b = ByteArrayOutputStream()
        while (true) {
            val c = s.read()
            if (c < 0) return if (b.size() == 0) null else throw HttpBad(400, "Richiesta incompleta")
            if (c == '\n'.code) return b.toString("ISO-8859-1").removeSuffix("\r")
            if (b.size() >= MAX_LINE) throw HttpBad(431, "Riga troppo lunga")
            b.write(c)
        }
    }

    /** null = connessione chiusa senza inviare nulla. [onContinue] risponde a "Expect: 100-continue". */
    fun parse(s: InputStream, ip: String = "", onContinue: () -> Unit = {}): HttpReq? {
        val first = line(s) ?: return null
        val p = first.split(" ")
        if (p.size != 3 || !p[2].startsWith("HTTP/1.") || p[0].isEmpty() || p[0].any { it !in 'A'..'Z' }) throw HttpBad(400, "Richiesta non valida")
        val h = HashMap<String, String>(); var n = 0
        while (true) {
            val l = line(s) ?: throw HttpBad(400, "Richiesta incompleta"); if (l.isEmpty()) break
            if (++n > MAX_HEADERS) throw HttpBad(431, "Troppe intestazioni")
            val i = l.indexOf(':'); if (i <= 0 || l[0].isWhitespace() || l[i - 1].isWhitespace()) throw HttpBad(400, "Intestazione non valida")
            val k = l.substring(0, i).lowercase(); val v = l.substring(i + 1).trim()
            if (k in h && (k == "content-length" || k == "transfer-encoding" || k == "authorization")) throw HttpBad(400, "Intestazione ripetuta")
            h[k] = v
        }
        val chunked = h["transfer-encoding"]?.let { if (it.equals("chunked", true)) true else throw HttpBad(501, "Codifica non supportata") } ?: false
        if (chunked && "content-length" in h) throw HttpBad(400, "Lunghezza ambigua")
        val len = h["content-length"]?.let { v -> v.takeIf { it.isNotEmpty() && it.length < 12 && it.all { c -> c in '0'..'9' } }?.toLong() ?: throw HttpBad(400, "Lunghezza non valida") } ?: 0
        if (len > MAX_BODY) throw HttpBad(413, "Corpo troppo grande")
        if (h["expect"].equals("100-continue", true)) onContinue()
        val body = if (chunked) chunks(s) else exact(s, len.toInt())
        // Forma assoluta (proxy): si tiene solo il percorso.
        val target = if (p[1].startsWith("http://", true)) "/" + p[1].substring(7).substringAfter('/', "") else p[1]
        if (!target.startsWith("/")) throw HttpBad(400, "Percorso non valido")
        val raw = target.substringBefore('#')
        return HttpReq(p[0], decode(raw.substringBefore('?'), false).trim('/'), form(raw.substringAfter('?', "")), h, body, ip)
    }

    private fun exact(s: InputStream, n: Int): ByteArray {
        val b = ByteArray(n); var i = 0
        while (i < n) { val r = s.read(b, i, n - i); if (r < 0) throw HttpBad(400, "Corpo incompleto"); i += r }
        return b
    }
    private fun chunks(s: InputStream): ByteArray {
        val out = ByteArrayOutputStream()
        while (true) {
            val size = (line(s) ?: throw HttpBad(400, "Corpo incompleto")).substringBefore(';').trim().takeIf { it.length in 1..8 && it.all { c -> c.isLetterOrDigit() } }?.toLongOrNull(16) ?: throw HttpBad(400, "Blocco non valido")
            if (size == 0L) { var n = 0; while (!line(s).isNullOrEmpty()) if (++n > MAX_HEADERS) throw HttpBad(431, "Troppe intestazioni"); return out.toByteArray() }
            if (out.size() + size > MAX_BODY) throw HttpBad(413, "Corpo troppo grande")
            out.write(exact(s, size.toInt())); if (line(s) != "") throw HttpBad(400, "Blocco non valido")
        }
    }

    fun decode(s: String, plus: Boolean): String {
        if ('%' !in s && !(plus && '+' in s)) return String(s.toByteArray(Charsets.ISO_8859_1), Charsets.UTF_8)
        val o = ByteArrayOutputStream(); var i = 0
        while (i < s.length) {
            val c = s[i]
            if (c == '%') {
                val v = if (i + 3 <= s.length) s.substring(i + 1, i + 3).takeIf { t -> t.all { it.digitToIntOrNull(16) != null } }?.toInt(16) else null
                o.write(v ?: throw HttpBad(400, "Codifica % non valida")); i += 3
            } else { o.write(if (plus && c == '+') ' '.code else c.code); i++ }
        }
        return o.toString("UTF-8")
    }
    fun form(s: String): List<Pair<String, String>> = s.split("&").filter { it.isNotEmpty() }.take(200).map { decode(it.substringBefore('='), true) to decode(it.substringAfter('=', ""), true) }

    /** Token da "Authorization: Bearer" oppure da ?token=. */
    fun token(r: HttpReq): String = r.headers["authorization"]?.takeIf { it.startsWith("Bearer ", true) }?.substring(7)?.trim() ?: r.query.firstOrNull { it.first == "token" }?.second ?: ""

    /** Query e corpo (modulo o oggetto JSON) come testo magico. Il token non viene mai esposto alle macro. */
    fun vars(r: HttpReq): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        fun put(k: String, v: String) { if (k.isNotEmpty() && out.size < 200) out["webhook_param_" + magicKey(k)] = v }
        r.query.forEach { (k, v) -> if (k != "token") put(k, v) }
        val type = r.headers["content-type"].orEmpty().lowercase(); val body = r.text; val t = body.trim()
        if ("x-www-form-urlencoded" in type && !t.startsWith("{")) runCatching { form(t) }.getOrNull()?.forEach { put(it.first, it.second) }
        else if (t.startsWith("{") && depth(t) <= 50) (runCatching { Json.parseToJsonElement(t).toValue() }.getOrNull() as? Map<*, *>)?.forEach { (k, v) -> put(k.toString(), v.show()) }
        return out + mapOf("webhook_path" to r.path, "webhook_method" to r.method, "webhook_body" to body, "webhook_ip" to r.ip)
    }
    /** Limite di annidamento: un JSON ostile non deve esaurire lo stack. */
    private fun depth(s: String): Int { var d = 0; var m = 0; for (c in s) { if (c == '{' || c == '[') m = maxOf(m, ++d) else if (c == '}' || c == ']') d-- }; return m }

    private val reasons = mapOf(200 to "OK", 201 to "Created", 204 to "No Content", 302 to "Found", 400 to "Bad Request", 401 to "Unauthorized", 403 to "Forbidden", 404 to "Not Found", 405 to "Method Not Allowed", 408 to "Request Timeout", 413 to "Content Too Large", 431 to "Request Header Fields Too Large", 500 to "Internal Server Error", 501 to "Not Implemented", 503 to "Service Unavailable", 504 to "Gateway Timeout")
    fun encode(r: HttpRes, head: Boolean = false): ByteArray {
        val code = r.code.takeIf { it in 200..599 } ?: 500
        val b = if (code == 204 || code == 304) ByteArray(0) else r.body.toByteArray()
        val type = r.type.filter { it in ' '..'~' }.ifBlank { "text/plain; charset=utf-8" }
        val h = "HTTP/1.1 $code ${reasons[code] ?: "Status"}\r\nContent-Type: $type\r\nContent-Length: ${b.size}\r\nCache-Control: no-store\r\nX-Content-Type-Options: nosniff\r\nConnection: close\r\n\r\n"
        return h.toByteArray(Charsets.ISO_8859_1) + if (head) ByteArray(0) else b
    }
}

/** Una connessione per richiesta, al massimo [maxConn] insieme, 15 secondi in tutto per ricevere la richiesta. */
class HttpServer(port: Int, private val token: () -> String, private val maxConn: Int = 16, private val readMs: Long = 15_000, /** Raggiungibile solo da questo telefono, senza token: chi risponde controlla da sé la richiesta. */ private val local: Boolean = false, private val onError: (Throwable) -> Unit = {}, private val handler: (HttpReq) -> HttpRes) : Closeable {
    private val server = ServerSocket().apply { reuseAddress = true; bind(if (local) InetSocketAddress(InetAddress.getByName("127.0.0.1"), port) else InetSocketAddress(port), 32) }
    private val pool = ThreadPoolExecutor(0, maxConn, 30, TimeUnit.SECONDS, SynchronousQueue()) { r -> Thread(r, "http").apply { isDaemon = true } }
    val port get() = server.localPort

    init {
        Thread({
            while (!server.isClosed) {
                val s = try { server.accept() } catch (e: IOException) { if (server.isClosed) break; onError(e); Thread.sleep(500); continue }
                try { pool.execute { s.use { runCatching { serve(it) } } } } catch (e: RejectedExecutionException) {
                    runCatching { s.getOutputStream().write(Http.encode(HttpRes(503, "Troppe richieste\n"))) }; runCatching { s.close() }
                }
            }
        }, "http-accept").apply { isDaemon = true }.start()
    }

    private class Limited(private val s: Socket, private val src: InputStream, private val end: Long) : InputStream() {
        private fun arm() { val left = (end - System.nanoTime()) / 1_000_000; if (left <= 0) throw SocketTimeoutException(); s.soTimeout = left.toInt().coerceAtLeast(1) }
        override fun read(): Int { arm(); return src.read() }
        override fun read(b: ByteArray, o: Int, l: Int): Int { arm(); return src.read(b, o, l) }
    }

    private fun serve(s: Socket) {
        val out = s.getOutputStream(); val input = BufferedInputStream(Limited(s, s.getInputStream(), System.nanoTime() + readMs * 1_000_000))
        var head = false
        val res = try {
            val r = Http.parse(input, s.inetAddress?.hostAddress.orEmpty().substringBefore('%')) { out.write("HTTP/1.1 100 Continue\r\n\r\n".toByteArray()); out.flush() } ?: return
            head = r.method == "HEAD"
            when {
                !local && !secretEquals(token(), Http.token(r)) -> HttpRes(401, "Token mancante o errato\n")
                r.method != "GET" && r.method != "POST" -> HttpRes(405, "Metodo non supportato\n")
                else -> handler(r)
            }
        } catch (e: HttpBad) { HttpRes(e.code, "${e.message}\n") } catch (e: SocketTimeoutException) { HttpRes(408, "Tempo scaduto\n") } catch (e: IOException) { return } catch (e: Exception) { onError(e); HttpRes(500, "Errore interno\n") }
        out.write(Http.encode(res, head)); out.flush()
        // Svuota ciò che resta per non troncare la risposta con un reset.
        runCatching { s.shutdownOutput(); s.soTimeout = 300; val b = ByteArray(4096); var n = 0; val end = System.nanoTime() + 1_000_000_000; while (n < 65536 && System.nanoTime() < end) { val k = s.getInputStream().read(b); if (k < 0) break; n += k } }
    }

    override fun close() { runCatching { server.close() }; pool.shutdownNow() }
}

/** Richieste in attesa di una risposta decisa dalla macro. */
class HttpPending {
    private val map = ConcurrentHashMap<String, CompletableFuture<HttpRes>>()
    fun respond(id: String, r: HttpRes) = map[id]?.complete(r) ?: false
    fun await(id: String, timeoutMs: Long, start: () -> Unit): HttpRes {
        val f = CompletableFuture<HttpRes>(); map[id] = f
        return try { start(); f.get(timeoutMs, TimeUnit.MILLISECONDS) } catch (e: TimeoutException) { HttpRes(504, "Nessuna risposta dalla macro\n") } finally { map.remove(id) }
    }
}
