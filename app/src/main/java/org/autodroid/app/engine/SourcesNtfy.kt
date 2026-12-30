package org.autodroid.app.engine

import java.io.*
import java.net.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.serialization.json.Json
import org.autodroid.app.core.*

/** Una riga del flusso JSON di ntfy; null se non è un messaggio (keepalive, open, dati non validi). */
fun ntfyMessage(line: String): Map<String, String>? {
    val m = runCatching { Json.parseToJsonElement(line).toValue() }.getOrNull() as? Map<*, *> ?: return null
    if (m["event"] != "message") return null
    return mapOf("ntfy_id" to m["id"].show(), "ntfy_topic" to m["topic"].show(), "ntfy_title" to m["title"].show(), "ntfy_message" to m["message"].show(),
        "ntfy_priority" to (m["priority"]?.show() ?: "3"), "ntfy_tags" to (m["tags"] as? List<*>).orEmpty().joinToString(",") { it.show() }, "ntfy_click" to m["click"].show(),
        "ntfy_attachment" to m["attachment"].path("url").show())
}

data class NtfyTopic(val server: String, val topic: String, val token: String) {
    val valid get() = topic.matches(Regex("[A-Za-z0-9_-]{1,64}")) && (server.startsWith("https://") || server.startsWith("http://"))
    /** Per il registro: chi conosce il topic può inviare e leggere messaggi, quindi non si scrive per intero. */
    override fun toString() = "$server/${topic.take(3)}…"
}

/** Sottoscrizione permanente a un topic ntfy, con recupero dei messaggi persi durante la riconnessione. */
class NtfyClient(private val t: NtfyTopic, private val log: (String) -> Unit = {}, private val onMessage: (Map<String, String>) -> Unit) : Closeable {
    @Volatile private var con: HttpURLConnection? = null
    @Volatile private var closed = false
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private var since = (System.currentTimeMillis() / 1000).toString(); private val seen = LinkedHashSet<String>()

    private fun session(up: () -> Unit) {
        val c = URL("${t.server.trimEnd('/')}/${t.topic}/json?since=$since").openConnection() as HttpURLConnection; con = c
        try {
            // Nessun reindirizzamento: il token non deve raggiungere altri server.
            c.instanceFollowRedirects = false; c.connectTimeout = 15_000; c.readTimeout = 120_000
            if (t.token.isNotEmpty()) c.setRequestProperty("Authorization", "Bearer ${t.token}")
            val code = c.responseCode; if (code != 200) throw MqttError("HTTP $code", code in 400..499 && code != 429)
            up(); val r = BufferedReader(InputStreamReader(c.inputStream))
            while (!closed) {
                val l = readLine(r) ?: throw EOFException("Connessione chiusa dal server"); val m = ntfyMessage(l) ?: continue
                val id = m.getValue("ntfy_id"); if (id.isNotEmpty()) { if (!seen.add(id)) continue; since = id; if (seen.size > 200) seen.remove(seen.first()) }
                runCatching { onMessage(m) }.onFailure { log("ntfy: ${it.message}") }
            }
        } finally { c.disconnect(); con = null }
    }
    private fun readLine(r: Reader): String? { val sb = StringBuilder(); while (true) { val c = r.read(); if (c < 0) return null; if (c == '\n'.code) return sb.toString(); if (sb.length > 100_000) throw IOException("Messaggio troppo grande"); sb.append(c.toChar()) } }

    suspend fun run() = withContext(Dispatchers.IO) {
        var attempt = 0; var last = ""; var up = 0L
        while (!closed) {
            var fatal = false
            try { up = 0; session { up = System.nanoTime() } } catch (e: CancellationException) { throw e } catch (e: Exception) {
                if (closed) break
                fatal = (e as? MqttError)?.permanent == true
                // La chiusura periodica e i cambi di rete sono normali: si segnalano solo gli errori che si ripetono.
                val m = e.message ?: e.javaClass.simpleName; if ((fatal || attempt >= 3) && m != last) { last = m; log("$t: $m") }
            }
            if (closed) break
            if (up != 0L && System.nanoTime() - up > STABLE_NS) { attempt = 0; last = "" }
            withTimeoutOrNull(if (fatal) 300_000 else backoffMs(attempt++)) { wake.receive() }
        }
    }
    fun kick() { wake.trySend(Unit) }
    override fun close() { closed = true; wake.trySend(Unit); val c = con; Thread { runCatching { c?.disconnect() } }.start() }
}
