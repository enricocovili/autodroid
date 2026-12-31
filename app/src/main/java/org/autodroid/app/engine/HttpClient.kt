package org.autodroid.app.engine

import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.Base64

// Nessun import Android: provato in JVM.

class HttpCall(val url: String, val method: String = "GET", val headers: List<Pair<String, String>> = emptyList(), val body: ByteArray? = null, val timeoutMs: Int = 30_000, val follow: Boolean = true, val file: File? = null, val maxBytes: Long = 2_000_000,
    /** Falso = si chiede sempre una copia nuova; alcune piattaforme aggiungono da sole «Cache-Control: no-cache». */ val caches: Boolean = false)
class HttpReply(val code: Int, val headers: Map<String, String>, val body: String, val bytes: Long, val url: String)

object HttpClient {
    /** Una intestazione per voce: "Nome: valore". Un a capo dentro un valore (testo esterno) diventa spazio, mai una nuova intestazione. */
    fun headers(rows: List<String>): List<Pair<String, String>> = rows.map { it.replace(Regex("[\\r\\n]+"), " ").trim() }.filter { it.isNotEmpty() }.map {
        val i = it.indexOf(':'); if (i <= 0) throw IOException("Intestazione non valida (usa Nome: valore): ${it.take(40)}")
        it.take(i).trim() to it.substring(i + 1).trim()
    }
    fun basic(user: String, pass: String) = "Authorization" to "Basic " + Base64.getEncoder().encodeToString("$user:$pass".toByteArray())

    fun send(r: HttpCall): HttpReply {
        var url = URL(if (r.url.contains("://")) r.url else "https://${r.url}"); val origin = url
        var method = r.method; var body = r.body
        if (body != null && method in setOf("GET", "HEAD")) throw IOException("Il metodo $method non prevede un corpo")
        for (hop in 0..10) {
            if (url.protocol != "http" && url.protocol != "https") throw IOException("Protocollo non ammesso: ${url.protocol}")
            val c = url.openConnection() as HttpURLConnection
            try {
                c.requestMethod = method; c.connectTimeout = r.timeoutMs; c.readTimeout = r.timeoutMs; c.instanceFollowRedirects = false; c.useCaches = r.caches
                // Le credenziali, anche in intestazioni personalizzate, non seguono un redirect verso un altro server o verso http.
                val same = url.host.equals(origin.host, true) && url.port == origin.port && url.protocol == origin.protocol
                for ((k, v) in r.headers) if (same || k.lowercase() in setOf("accept", "accept-language", "content-type", "user-agent")) c.addRequestProperty(k, v)
                body?.let { c.doOutput = true; c.setFixedLengthStreamingMode(it.size); c.outputStream.use { o -> o.write(it) } }
                val code = c.responseCode
                val loc = c.getHeaderField("Location")
                if (r.follow && code in setOf(301, 302, 303, 307, 308) && loc != null) {
                    if (code == 303 || (code <= 302 && method == "POST")) { if (method != "HEAD") method = "GET"; body = null }
                    url = URL(url, loc); continue
                }
                val h = LinkedHashMap<String, String>(); c.headerFields.forEach { (k, v) -> if (k != null) h[k.lowercase()] = v.reversed().joinToString(", ") }
                val ins: InputStream? = if (code >= 400) c.errorStream else c.inputStream
                if (method == "HEAD" || ins == null) return HttpReply(code, h, "", 0, url.toString())
                val declared = c.contentLengthLong; if (declared > r.maxBytes) throw IOException("Risposta troppo grande: $declared byte (limite ${r.maxBytes})")
                ins.use {
                    if (r.file != null && code < 400) {
                        val part = File(r.file.path + ".part")
                        try {
                            val n = part.outputStream().use { o -> copy(it, o, r.maxBytes) }
                            if (r.file.exists() && !r.file.delete() || !part.renameTo(r.file)) throw IOException("Impossibile scrivere ${r.file.name}")
                            return HttpReply(code, h, "", n, url.toString())
                        } finally { part.delete() }
                    }
                    val b = java.io.ByteArrayOutputStream(); val n = copy(it, b, r.maxBytes)
                    val cs = Regex("""charset="?([\w.:-]+)""", RegexOption.IGNORE_CASE).find(h["content-type"].orEmpty())?.groupValues?.get(1)?.let { s -> runCatching { charset(s) }.getOrNull() } ?: Charsets.UTF_8
                    return HttpReply(code, h, b.toByteArray().toString(cs), n, url.toString())
                }
            } finally { c.disconnect() }
        }
        throw IOException("Troppi reindirizzamenti")
    }

    private fun copy(i: InputStream, o: java.io.OutputStream, max: Long): Long {
        val b = ByteArray(16384); var t = 0L
        while (true) { val n = i.read(b); if (n < 0) return t; t += n; if (t > max) throw IOException("Risposta oltre il limite di $max byte"); o.write(b, 0, n) }
    }
}
