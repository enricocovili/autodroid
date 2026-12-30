package org.autodroid.app.engine

import java.io.*
import java.net.*
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel

// Client MQTT 3.1.1 minimo (QoS 0 e 1), solo librerie Java, provato in JVM contro un broker finto.

class MqttMsg(val topic: String, val payload: ByteArray, val qos: Int, val retain: Boolean, val dup: Boolean, val pid: Int) { val text get() = payload.decodeToString() }
class MqttPacket(val type: Int, val flags: Int, val body: ByteArray)
class MqttError(m: String, val permanent: Boolean = false) : IOException(m)

object MqttCodec {
    const val MAX = 4_000_000
    val PING = byteArrayOf(0xC0.toByte(), 0); val DISCONNECT = byteArrayOf(0xE0.toByte(), 0)

    private class Out : ByteArrayOutputStream() {
        fun u16(v: Int) = apply { write(v shr 8); write(v and 0xff) }
        fun str(s: String) = bin(s.toByteArray())
        fun bin(b: ByteArray) = apply { if (b.size > 65535) throw MqttError("Testo troppo lungo", true); u16(b.size); write(b) }
    }
    fun packet(type: Int, flags: Int, body: ByteArray): ByteArray {
        if (body.size > MAX) throw MqttError("Messaggio troppo grande", true)
        val o = Out(); o.write(type shl 4 or flags); var n = body.size
        do { var b = n % 128; n /= 128; if (n > 0) b = b or 128; o.write(b) } while (n > 0)
        o.write(body); return o.toByteArray()
    }
    fun connect(id: String, user: String, pass: String, keepAliveSec: Int): ByteArray {
        val o = Out().str("MQTT"); o.write(4)
        var f = 2; if (user.isNotEmpty()) { f = f or 0x80; if (pass.isNotEmpty()) f = f or 0x40 }
        o.write(f); o.u16(keepAliveSec).str(id); if (user.isNotEmpty()) { o.str(user); if (pass.isNotEmpty()) o.str(pass) }
        return packet(1, 0, o.toByteArray())
    }
    fun subscribe(pid: Int, topics: List<String>, qos: Int): ByteArray { val o = Out().u16(pid); topics.forEach { o.str(it); o.write(qos) }; return packet(8, 2, o.toByteArray()) }
    fun publish(topic: String, payload: ByteArray, qos: Int, retain: Boolean, pid: Int): ByteArray {
        if (topic.isEmpty() || '+' in topic || '#' in topic || '\u0000' in topic) throw MqttError("Topic non valido per la pubblicazione", true)
        val o = Out().str(topic); if (qos > 0) o.u16(pid); o.write(payload); return packet(3, (qos shl 1) or (if (retain) 1 else 0), o.toByteArray())
    }
    fun puback(pid: Int) = packet(4, 0, Out().u16(pid).toByteArray())

    /** Legge un pacchetto; [first] è il primo byte già ricevuto. */
    fun read(s: InputStream, first: Int = s.read()): MqttPacket {
        fun b(): Int = s.read().also { if (it < 0) throw EOFException("Connessione chiusa dal broker") }
        if (first < 0) throw EOFException("Connessione chiusa dal broker")
        var len = 0; var shift = 0
        while (true) { val v = b(); len = len or ((v and 127) shl shift); if (v and 128 == 0) break; shift += 7; if (shift > 21) throw MqttError("Lunghezza non valida") }
        if (len > MAX) throw MqttError("Messaggio troppo grande")
        val body = ByteArray(len); var i = 0
        while (i < len) { val r = s.read(body, i, len - i); if (r < 0) throw EOFException("Connessione chiusa dal broker"); i += r }
        return MqttPacket(first shr 4, first and 15, body)
    }
    fun u16(b: ByteArray, i: Int): Int { if (i + 2 > b.size) throw MqttError("Pacchetto troncato"); return (b[i].toInt() and 255 shl 8) or (b[i + 1].toInt() and 255) }
    fun message(p: MqttPacket): MqttMsg {
        val n = u16(p.body, 0); var i = 2 + n; if (i > p.body.size) throw MqttError("Pacchetto troncato")
        val topic = String(p.body, 2, n); val qos = p.flags shr 1 and 3; if (qos == 3) throw MqttError("QoS non valido")
        val pid = if (qos > 0) u16(p.body, i).also { i += 2 } else 0
        return MqttMsg(topic, p.body.copyOfRange(i, p.body.size), qos, p.flags and 1 == 1, p.flags and 8 == 8, pid)
    }

    fun validFilter(f: String): Boolean = f.isNotEmpty() && '\u0000' !in f && f.split("/").let { l -> l.withIndex().all { (i, s) -> ('+' !in s || s == "+") && ('#' !in s || (s == "#" && i == l.lastIndex)) } }
    fun matches(filter: String, topic: String): Boolean {
        val f = filter.split("/"); val t = topic.split("/")
        if (topic.startsWith("$") && (f[0] == "+" || f[0] == "#")) return false
        for ((i, s) in f.withIndex()) { if (s == "#") return true; if (i >= t.size || (s != "+" && s != t[i])) return false }
        return f.size == t.size
    }
    fun refused(code: Int) = when (code) { 1 -> "versione del protocollo non supportata"; 2 -> "identificativo rifiutato"; 3 -> "broker non disponibile"; 4 -> "utente o password errati"; 5 -> "non autorizzato"; else -> "codice $code" }
}

data class MqttCfg(val host: String, val port: Int, val tls: Boolean, val user: String, val pass: String) {
    override fun toString() = "$host:$port" // mai le credenziali
}

class MqttClient(private val cfg: MqttCfg, private val filters: List<String>, private val keepAliveSec: Int = 120, private val log: (String) -> Unit = {}, private val onMessage: (MqttMsg) -> Unit = {}) : Closeable {
    private val id = "autodroid-" + java.util.UUID.randomUUID().toString().take(8)
    @Volatile private var socket: Socket? = null
    @Volatile private var closed = false
    @Volatile private var lastSent = 0L
    @Volatile var connected = false; private set
    private val pids = AtomicInteger(1); private val acks = ConcurrentHashMap<Int, CompletableDeferred<Unit>>()
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private fun pid(): Int { while (true) { val p = pids.updateAndGet { it % 65535 + 1 }; if (!acks.containsKey(p)) return p } }

    private fun send(b: ByteArray) { val s = socket ?: throw MqttError("Non connesso"); synchronized(this) { s.getOutputStream().run { write(b); flush() } }; lastSent = System.nanoTime() }

    private fun open(): InputStream {
        val raw = Socket(); socket = raw
        if (closed) throw MqttError("Chiuso")
        raw.connect(InetSocketAddress(cfg.host, cfg.port), 15_000); raw.tcpNoDelay = true; raw.soTimeout = 20_000
        val s = if (!cfg.tls) raw else (SSLSocketFactory.getDefault() as SSLSocketFactory).createSocket(raw, cfg.host, cfg.port, true).let { it as SSLSocket
            it.sslParameters = it.sslParameters.apply { endpointIdentificationAlgorithm = "HTTPS" }; it.startHandshake(); it }
        socket = s; if (closed) { s.close(); throw MqttError("Chiuso") }
        val input = BufferedInputStream(s.getInputStream())
        send(MqttCodec.connect(id, cfg.user, cfg.pass, keepAliveSec))
        val p = MqttCodec.read(input); if (p.type != 2 || p.body.size < 2) throw MqttError("Risposta inattesa dal broker")
        val code = p.body[1].toInt(); if (code != 0) throw MqttError("Connessione rifiutata: " + MqttCodec.refused(code), code != 3)
        return input
    }

    private fun session(up: () -> Unit) {
        try {
            val input = open(); val s = socket!!
            if (filters.isNotEmpty()) send(MqttCodec.subscribe(pid(), filters, 1))
            connected = true; up()
            val half = keepAliveSec * 500L; var pinged = false
            while (!closed) {
                s.soTimeout = half.toInt().coerceAtLeast(1)
                val first = try { input.read() } catch (e: SocketTimeoutException) { if (pinged) throw MqttError("Il broker non risponde"); -2 }
                if (first != -2) {
                    pinged = false; s.soTimeout = 30_000
                    val p = MqttCodec.read(input, first)
                    when (p.type) {
                        3 -> { val m = MqttCodec.message(p); if (m.qos == 1) send(MqttCodec.puback(m.pid)); runCatching { onMessage(m) }.onFailure { log("Messaggio MQTT: ${it.message}") } }
                        4 -> acks.remove(MqttCodec.u16(p.body, 0))?.complete(Unit)
                        9 -> p.body.drop(2).forEachIndexed { i, b -> if (b.toInt() and 0x80 != 0) log("Il broker ha rifiutato il topic ${filters.getOrNull(i)}") }
                    }
                }
                if (first == -2 || System.nanoTime() - lastSent > half * 1_000_000) { send(MqttCodec.PING); pinged = first == -2 }
            }
        } finally { connected = false; runCatching { socket?.close() }; socket = null; val l = acks.values.toList(); acks.clear(); l.forEach { it.completeExceptionally(MqttError("Connessione persa")) } }
    }

    /** Resta connesso finché non viene chiuso, riprovando con attese crescenti. */
    suspend fun run() = withContext(Dispatchers.IO) {
        var attempt = 0; var last = ""; var since = 0L
        while (!closed) {
            var fatal = false
            try { since = 0; session { since = System.nanoTime(); log("Connesso a $cfg") } } catch (e: CancellationException) { throw e } catch (e: Exception) {
                if (closed) break
                fatal = (e as? MqttError)?.permanent == true
                // Un solo avviso per lo stesso errore ripetuto.
                val m = e.message ?: e.javaClass.simpleName; if (m != last) { last = m; log("$cfg: $m") }
            }
            if (closed) break
            // Solo una connessione durata riporta le attese al minimo: un broker che accetta e chiude subito non va martellato.
            if (since != 0L && System.nanoTime() - since > STABLE_NS) { attempt = 0; last = "" }
            withTimeoutOrNull(if (fatal) 300_000 else backoffMs(attempt++)) { wake.receive() }
        }
    }
    /** La rete è tornata: riprova subito. */
    fun kick() { wake.trySend(Unit) }

    suspend fun publish(topic: String, payload: String, qos: Int, retain: Boolean) = withContext(Dispatchers.IO) {
        val q = qos.coerceIn(0, 1); val p = if (q > 0) pid() else 0; val b = MqttCodec.publish(topic, payload.toByteArray(), q, retain, p)
        if (q == 0) return@withContext send(b)
        val d = CompletableDeferred<Unit>(); acks[p] = d
        try { send(b); withTimeoutOrNull(15_000) { d.await() } ?: throw MqttError("Il broker non ha confermato il messaggio") } finally { acks.remove(p) }
    }
    override fun close() { closed = true; connected = false; wake.trySend(Unit); val s = socket; Thread { runCatching { s?.let { if (!it.isClosed) { it.soTimeout = 1; it.getOutputStream().write(MqttCodec.DISCONNECT) } } }; runCatching { s?.close() } }.start() }

    companion object {
        /** Connessione usa e getta, quando nessun trigger MQTT tiene aperto il client. */
        suspend fun publishOnce(cfg: MqttCfg, topic: String, payload: String, qos: Int, retain: Boolean): Unit = coroutineScope {
            val up = CompletableDeferred<Unit>(); val c = MqttClient(cfg, emptyList())
            val j = launch(Dispatchers.IO) { try { c.session { up.complete(Unit) } } catch (e: Exception) { up.completeExceptionally(e) } }
            try { withTimeoutOrNull(30_000) { up.await() } ?: throw MqttError("Il broker non risponde"); c.publish(topic, payload, qos, retain) } finally { c.close(); j.cancel() }
        }
    }
}

internal const val STABLE_NS = 60_000_000_000L
