package org.autodroid.app.engine

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import java.io.*
import java.net.*
import java.security.MessageDigest
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import javax.net.ssl.*
import kotlin.math.pow
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.*
import kotlinx.serialization.json.*
import org.autodroid.app.core.*
import org.autodroid.app.engine.Kit.action
import org.autodroid.app.engine.Kit.warn

// ---- connessione al bridge: solo librerie Java, provata in JVM contro un bridge finto ----

class HueError(m: String, val permanent: Boolean = false) : IOException(m)

/** Bridge abbinato. [cert] è l'impronta SHA-256 del suo certificato, salvata all'abbinamento. */
data class HueCfg(val host: String, val key: String, val cert: String) { override fun toString() = host /* mai la chiave */ }

/**
 * Il certificato del bridge è firmato da Signify o da sé stesso, con l'id del bridge al posto dell'indirizzo: le verifiche normali fallirebbero.
 * Si accetta un solo certificato, quello visto all'abbinamento; qualunque altro interrompe la connessione prima di inviare dati.
 */
private class Pin(val want: String?) : X509TrustManager {
    @Volatile var seen: X509Certificate? = null
    override fun checkServerTrusted(chain: Array<X509Certificate>, type: String?) {
        seen = chain[0]
        if (want == null || !MessageDigest.isEqual(want.toByteArray(), Hue.fingerprint(chain[0]).toByteArray())) throw CertificateException("Certificato del bridge non riconosciuto")
    }
    override fun checkClientTrusted(chain: Array<X509Certificate>, type: String?) = throw CertificateException()
    override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
    val factory: SSLSocketFactory by lazy { SSLContext.getInstance("TLS").apply { init(null, arrayOf(this@Pin), null) }.socketFactory }
}

object Hue {
    const val MAX = 8_000_000
    fun fingerprint(c: X509Certificate) = MessageDigest.getInstance("SHA-256").digest(c.encoded).joinToString("") { "%02x".format(it) }
    fun commonName(c: X509Certificate) = Regex("(?:^|,)\\s*CN=([^,]+)", RegexOption.IGNORE_CASE).find(c.subjectX500Principal.name)?.groupValues?.get(1)?.trim().orEmpty()
    /** Indirizzo scritto a mano o trovato in rete: solo nome o IPv4, con porta facoltativa. */
    fun host(s: String): String? = s.trim().removePrefix("https://").removePrefix("http://").trimEnd('/').takeIf { Regex("[A-Za-z0-9._-]{1,253}(:\\d{1,5})?").matches(it) }

    /** Legge il certificato presentato: la connessione si interrompe sempre lì, senza fidarsi e senza scambiare dati. */
    fun peek(host: String): X509Certificate {
        val pin = Pin(null)
        val (h, p) = host.split(":").let { it[0] to (it.getOrNull(1)?.toInt() ?: 443) }
        Socket().use { raw ->
            raw.connect(InetSocketAddress(h, p), 8_000); raw.soTimeout = 8_000
            try { (pin.factory.createSocket(raw, h, p, true) as SSLSocket).use { it.startHandshake() } } catch (e: IOException) { if (pin.seen == null) throw e }
        }
        return pin.seen ?: throw HueError(tr("Il bridge non ha presentato un certificato", "The bridge presented no certificate"))
    }

    fun open(cfg: HueCfg, path: String, timeoutMs: Int = 10_000): HttpsURLConnection {
        val c = URL("https://${cfg.host}$path").openConnection() as HttpsURLConnection
        c.sslSocketFactory = Pin(cfg.cert).factory
        // Il nome nel certificato è l'id del bridge, non l'indirizzo: l'identità è già garantita dall'impronta, qui ricontrollata.
        c.hostnameVerifier = HostnameVerifier { _, s -> runCatching { fingerprint(s.peerCertificates[0] as X509Certificate) == cfg.cert }.getOrDefault(false) }
        c.instanceFollowRedirects = false; c.useCaches = false; c.connectTimeout = 8_000; c.readTimeout = timeoutMs
        if (cfg.key.isNotEmpty()) c.setRequestProperty("hue-application-key", cfg.key)
        return c
    }
    /** Il bridge ha un certificato diverso da quello dell'abbinamento: può essere un aggiornamento oppure un altro apparecchio. */
    fun changed() = HueError(tr("il bridge presenta un certificato diverso da quello dell'abbinamento. Se lo hai aggiornato o sostituito, abbinalo di nuovo", "the bridge presents a different certificate from the one seen at pairing. If you updated or replaced it, pair it again"), true)
    fun explain(e: Exception): Exception = if (e is SSLException && generateSequence<Throwable>(e) { it.cause }.take(8).any { it is CertificateException }) changed() else e

    /** Una richiesta; ritorna stato e JSON. */
    fun call(cfg: HueCfg, method: String, path: String, body: JsonElement? = null): Pair<Int, JsonElement> {
        val c = open(cfg, path)
        try {
            c.requestMethod = method
            body?.toString()?.toByteArray()?.let { b -> c.doOutput = true; c.setRequestProperty("Content-Type", "application/json"); c.setFixedLengthStreamingMode(b.size); c.outputStream.use { it.write(b) } }
            val code = c.responseCode; val o = ByteArrayOutputStream()
            (if (code >= 400) c.errorStream else c.inputStream)?.use { i -> val b = ByteArray(16384); while (true) { val n = i.read(b); if (n < 0) break; o.write(b, 0, n); if (o.size() > MAX) throw HueError(tr("risposta troppo grande", "response too large")) } }
            if (code == 401 || code == 403) throw HueError(tr("il bridge non riconosce più AutoDroid: abbinalo di nuovo", "the bridge no longer recognises AutoDroid: pair it again"), true)
            if (code == 429 || code == 503) throw HueError(tr("il bridge è occupato, troppi comandi insieme", "the bridge is busy, too many commands at once"))
            return code to (runCatching { Json.parseToJsonElement(o.toString("UTF-8")) }.getOrNull() ?: if (code >= 400) JsonNull else throw HueError(tr("risposta non valida dal bridge", "invalid response from the bridge")))
        } catch (e: SSLException) { throw explain(e) } finally { c.disconnect() }
    }
    fun errors(j: JsonElement): List<String> = (j.toValue().path("errors") as? List<*>).orEmpty().map { it.path("description").show().take(200) }.filter { it.isNotEmpty() }
    /** Chiamata alla API v2. I messaggi che accompagnano un esito positivo, per esempio una lampada senza corrente, tornano come avvisi. */
    fun v2(cfg: HueCfg, method: String, path: String, body: JsonElement? = null, warn: (String) -> Unit = {}): JsonElement {
        val (code, j) = call(cfg, method, "/clip/v2/resource$path", body); val err = errors(j)
        if (code == 404) throw HueError(tr("elemento non trovato sul bridge, oppure bridge troppo vecchio per la API v2", "item not found on the bridge, or bridge too old for API v2"))
        if (code >= 300) throw HueError(err.firstOrNull() ?: "HTTP $code")
        err.forEach(warn); return j
    }
    fun load(cfg: HueCfg): HueModel = HueModel.parse(v2(cfg, "GET", ""))

    // ---- abbinamento ----

    class Info(val id: String, val name: String)
    fun info(cfg: HueCfg): Info = call(cfg, "GET", "/api/0/config").second.toValue().let { j -> Info(j.path("bridgeid").show().lowercase().ifEmpty { throw HueError(tr("a questo indirizzo non risponde un bridge Hue", "no Hue bridge answers at this address")) }, j.path("name").show().take(80)) }

    /** Fissa il certificato e controlla che il nome che contiene sia l'id dichiarato dal bridge. */
    fun meet(host: String): Pair<HueCfg, Info> {
        val cert = peek(host); val cfg = HueCfg(host, "", fingerprint(cert)); val i = info(cfg)
        if (!commonName(cert).equals(i.id, true)) throw HueError(tr("il certificato non appartiene a questo bridge", "the certificate does not belong to this bridge"))
        return cfg to i
    }
    /** Chiede la chiave; null finché nessuno ha premuto il pulsante sul bridge. */
    fun pair(cfg: HueCfg): String? {
        val r = (call(cfg, "POST", "/api", buildJsonObject { put("devicetype", "autodroid#android") }).second.toValue() as? List<*>)?.firstOrNull()
        r.path("success.username").show().takeIf { Regex("[A-Za-z0-9_-]{10,128}").matches(it) }?.let { return it }
        if (r.path("error.type").show() == "101") return null
        throw HueError(r.path("error.description").show().take(200).ifEmpty { tr("abbinamento non riuscito", "pairing failed") })
    }

    // ---- comandi ----

    private val uuid = Regex("[0-9a-fA-F]{8}(-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}")
    /** L'id finisce nell'indirizzo della richiesta: si accetta solo la forma prevista. */
    fun safeId(s: String) = s.takeIf { uuid.matches(it) } ?: throw HueError(tr("identificatore non valido", "invalid identifier"))

    /** Coordinate cromatiche CIE di un colore «#RRGGBB». */
    fun xy(color: String): Pair<Double, Double>? {
        val h = color.trim().removePrefix("#").let { if (it.length == 8) it.drop(2) else it }; if (h.length != 6 || h.any { Character.digit(it, 16) < 0 }) return null
        val (r, g, b) = h.chunked(2).map { it.toInt(16) / 255.0 }.map { if (it > 0.04045) ((it + 0.055) / 1.055).pow(2.4) else it / 12.92 }
        val x = r * 0.4124 + g * 0.3576 + b * 0.1805; val y = r * 0.2126 + g * 0.7152 + b * 0.0722; val z = r * 0.0193 + g * 0.1192 + b * 0.9505; val s = x + y + z
        fun r4(d: Double) = Math.round(d * 10_000) / 10_000.0
        return if (s == 0.0) null else r4(x / s) to r4(y / s)
    }
    /** Le lampade usano i mired (un milione diviso i kelvin), da 153 a 500. */
    fun mirek(kelvin: Double) = Math.round(1e6 / kelvin.coerceAtLeast(1.0)).toInt().coerceIn(153, 500)

    /** Corpo per una lampada o un gruppo. Spegnendo non si mandano luminosità e colore. */
    fun lightBody(on: Boolean?, brightness: Double?, xy: Pair<Double, Double>?, mirek: Int?, transitionMs: Long?): JsonObject = buildJsonObject {
        if (on != null) putJsonObject("on") { put("on", on) }
        if (on != false) {
            brightness?.let { putJsonObject("dimming") { put("brightness", it.coerceIn(1.0, 100.0)) } }
            if (xy != null) putJsonObject("color") { putJsonObject("xy") { put("x", xy.first); put("y", xy.second) } } else mirek?.let { putJsonObject("color_temperature") { put("mirek", it) } }
        }
        transitionMs?.let { putJsonObject("dynamics") { put("duration", it.coerceIn(0, 6_000_000)) } }
    }
    fun sceneBody(smart: Boolean, dynamic: Boolean, brightness: Double?, transitionMs: Long?): JsonObject = buildJsonObject { putJsonObject("recall") {
        put("action", if (smart) "activate" else if (dynamic) "dynamic_palette" else "active")
        if (!smart) { brightness?.let { putJsonObject("dimming") { put("brightness", it.coerceIn(1.0, 100.0)) } }; transitionMs?.let { put("duration", it.coerceIn(0, 6_000_000)) } }
    } }

    // ---- impostazioni ----

    fun cfg(): HueCfg? = HueCfg(Store.setting("hue_host").trim(), Store.setting("hue_token"), Store.setting("hue_cert")).takeIf { it.host.isNotEmpty() && it.key.isNotEmpty() && it.cert.isNotEmpty() }
    fun save(cfg: HueCfg, i: Info) { Store.setSetting("hue_cert", cfg.cert); Store.setSetting("hue_id", i.id); Store.setSetting("hue_name", i.name); Store.setSetting("hue_host", cfg.host); Store.setSetting("hue_token", cfg.key); model.value = null }
    fun forget() { for (k in listOf("hue_token", "hue_host", "hue_cert", "hue_id", "hue_name")) Store.setSetting(k, ""); model.value = null }
    /** Ultimo elenco letto, per l'editor e per tradurre i nomi. */
    val model = MutableStateFlow<HueModel?>(null)
    suspend fun refresh(): HueModel { val c = cfg() ?: fail(tr("Bridge Hue non collegato: abbinalo nelle impostazioni", "Hue bridge not connected: pair it in the settings")); return withContext(Dispatchers.IO) { load(c) }.also { model.value = it } }
}

/** Un elemento del bridge. [kind]: light, group, scene, motion, button. [act] è la risorsa da comandare o osservare: per una stanza è il suo grouped_light. */
class HueItem(val kind: String, val id: String, val name: String, val act: String = id, val on: Boolean? = null, val smart: Boolean = false, val control: Int = 0, val home: Boolean = false)

/** Elenco di ciò che il bridge conosce, ricavato da /clip/v2/resource. */
class HueModel(val items: List<HueItem>) {
    private val byAct = items.associateBy { it.act }
    fun act(id: String) = byAct[id]
    fun of(kind: String) = items.filter { it.kind == kind }
    /** [ref] è «id|nome» scelto dall'elenco, oppure un nome o un id scritti a mano. Se l'id non esiste più si prova con il nome. */
    fun find(kind: String, ref: String): HueItem? { val id = ref.substringBefore('|').trim(); val name = ref.substringAfter('|').trim(); val l = of(kind); return l.firstOrNull { it.id == id } ?: l.firstOrNull { it.name.equals(name, true) } }

    companion object {
        fun parse(j: JsonElement): HueModel {
            val all = (j.toValue().path("data") as? List<*>).orEmpty().filterIsInstance<Map<*, *>>()
            fun Map<*, *>.id() = this["id"].show()
            fun Map<*, *>.name() = path("metadata.name").show().replace(Regex("[|\\n\\r]"), " ").trim().take(80)
            val byId = all.associateBy { it.id() }
            fun owner(m: Map<*, *>) = byId[m.path("owner.rid").show()]?.name().orEmpty()
            val out = all.mapNotNull { m -> val id = m.id(); when (m["type"]) {
                "light" -> HueItem("light", id, m.name().ifEmpty { owner(m) }.ifEmpty { id.take(8) }, on = m.path("on.on") as? Boolean)
                "room", "zone", "bridge_home" -> (m["services"] as? List<*>).orEmpty().firstOrNull { it.path("rtype") == "grouped_light" }?.path("rid")?.show()?.let { g -> (m["type"] == "bridge_home").let { home -> HueItem("group", id, if (home) tr("Tutta la casa", "Whole home") else m.name(), g, byId[g]?.path("on.on") as? Boolean, home = home) } }
                "scene", "smart_scene" -> HueItem("scene", id, listOf(byId[m.path("group.rid").show()]?.name().orEmpty(), m.name()).filter { it.isNotEmpty() }.joinToString(" · "), smart = m["type"] == "smart_scene")
                "motion" -> HueItem("motion", id, owner(m).ifEmpty { id.take(8) }, on = motion(m))
                "button" -> { val n = (m.path("metadata.control_id") as? Double)?.toInt() ?: 1; HueItem("button", id, owner(m).ifEmpty { id.take(8) } + tr(", tasto $n", ", button $n"), control = n) }
                else -> null
            } }
            return HueModel(out.sortedBy { it.name.lowercase() })
        }
        /** I firmware recenti usano i «report»; i campi vecchi restano come ripiego. */
        fun motion(m: Any?): Boolean? = m.path("motion.motion_report.motion") as? Boolean ?: m.path("motion.motion") as? Boolean
        fun press(m: Any?): String = m.path("button.button_report.event").show().ifEmpty { m.path("button.last_event").show() }
    }
}

/** Ricompone gli eventi «text/event-stream» riga per riga: restituisce i dati quando l'evento è completo. */
class SseParser(private val max: Int = 4_000_000) {
    private val data = StringBuilder()
    fun push(line: String): String? {
        if (line.isEmpty()) return data.toString().also { data.setLength(0) }.ifEmpty { null }
        if (line.startsWith("data:")) { if (data.length + line.length > max) throw HueError("Evento troppo grande"); if (data.isNotEmpty()) data.append('\n'); data.append(line.substring(5).removePrefix(" ")) }
        return null
    }
}

/** Trasforma gli aggiornamenti del bridge in eventi per i trigger, solo quando qualcosa cambia davvero. */
class HueTracker(model: HueModel) {
    var model = model; private set
    private val state = HashMap<String, Boolean>(); private val pressed = HashMap<String, String>()
    init { replace(model) }
    /** Rilegge tutto e ritorna ciò che è cambiato rispetto a prima: sta a chi chiama decidere se è ancora un evento di adesso. */
    fun replace(m: HueModel): List<Map<String, String>> {
        val old = HashMap(state); model = m; state.clear(); m.items.forEach { i -> i.on?.let { state[i.act] = it } }
        return m.items.filter { i -> i.on != null && i.kind in setOf("light", "group", "motion") && old[i.act].let { it != null && it != i.on } }.distinctBy { it.kind to it.act }
            .map { i -> mapOf("hue_type" to i.kind, "hue_name" to i.name, "hue_id" to i.id, "state" to if (i.kind == "motion") (if (i.on == true) "detected" else "clear") else if (i.on == true) "on" else "off") }
    }

    class Out(val events: List<Map<String, String>>, /** Lampade o stanze aggiunte o rimosse: l'elenco va riletto. */ val stale: Boolean)
    fun push(json: String): Out {
        val l = runCatching { Json.parseToJsonElement(json).toValue() }.getOrNull() as? List<*> ?: return Out(emptyList(), false)
        val out = ArrayList<Map<String, String>>(); var stale = false
        for (e in l) {
            when (e.path("type")) { "add", "delete" -> { stale = true; continue }; "update" -> {}; else -> continue }
            for (d in (e.path("data") as? List<*>).orEmpty()) {
                val i = model.act(d.path("id").show()) ?: continue
                fun vars(vararg v: Pair<String, String>) = mapOf("hue_type" to i.kind, "hue_name" to i.name, "hue_id" to i.id) + v
                when (i.kind) {
                    "light", "group" -> (d.path("on.on") as? Boolean)?.let { v -> if (state.put(i.act, v) != v) out += vars("state" to if (v) "on" else "off") }
                    "motion" -> HueModel.motion(d)?.let { v -> if (state.put(i.act, v) != v) out += vars("state" to if (v) "detected" else "clear") }
                    "button" -> HueModel.press(d).let { p -> val stamp = d.path("button.button_report.updated").show()
                        // Lo stesso rapporto può arrivare due volte; senza orario non c'è modo di distinguerlo.
                        if (p.isNotEmpty() && (stamp.isEmpty() || pressed.put(i.id, "$stamp $p") != "$stamp $p")) out += vars("state" to p, "hue_button" to i.control.toString()) }
                }
            }
        }
        return Out(out, stale)
    }
}

/** Flusso di eventi del bridge, sempre aperto finché serve, con attese crescenti tra i tentativi. */
class HueClient(private val cfg: HueCfg, private val log: (String) -> Unit = {}, private val onModel: (HueModel) -> Unit = {}, private val silenceMs: Int = 300_000, private val onEvent: (Map<String, String>) -> Unit) : Closeable {
    @Volatile private var con: HttpsURLConnection? = null
    @Volatile private var closed = false
    private val wake = Channel<Unit>(Channel.CONFLATED); private var tracker: HueTracker? = null
    /** Connessione chiusa da noi per rinnovarla. */
    @Volatile private var renewing = false
    @Volatile private var heard = 0L
    private val ups = MutableStateFlow(0)

    /** [soft]: la connessione precedente era solo silenziosa, quindi i cambiamenti avvenuti mentre si riapriva valgono come eventi. Dopo un'interruzione vera no. */
    private fun session(soft: Boolean, up: () -> Unit) {
        val c = Hue.open(cfg, "/eventstream/clip/v2", silenceMs); con = c
        try {
            c.setRequestProperty("Accept", "text/event-stream")
            val code = try { c.responseCode } catch (e: SSLException) { throw Hue.explain(e) }
            if (code != 200) throw HueError(if (code == 401 || code == 403) tr("il bridge non riconosce più AutoDroid: abbinalo di nuovo", "the bridge no longer recognises AutoDroid: pair it again") else "HTTP $code", code in 400..499 && code != 429)
            // Prima si apre il flusso e poi si legge lo stato: ciò che cambia nel mezzo resta in coda e non si perde.
            fun tell(l: List<Map<String, String>>) = l.forEach { e -> runCatching { onEvent(e) }.onFailure { log("${it.message}") } }
            fun reload(news: Boolean) { val m = Hue.load(cfg); val l = tracker?.replace(m) ?: emptyList<Map<String, String>>().also { tracker = HueTracker(m) }; onModel(m); if (news) tell(l) }
            reload(soft); up(); heard++; ups.update { it + 1 }; var stale = false
            val r = BufferedReader(InputStreamReader(c.inputStream)); val sse = SseParser(); var read = System.nanoTime()
            while (!closed) {
                val data = sse.push(readLine(r) ?: throw EOFException(tr("connessione chiusa dal bridge", "connection closed by the bridge"))) ?: continue
                heard++; val o = tracker!!.push(data); tell(o.events); stale = stale || o.stale
                // Più aggiunte ravvicinate: si rilegge al massimo ogni 5 secondi, senza dimenticare le ultime.
                if (stale && System.nanoTime() - read > 5_000_000_000) { stale = false; read = System.nanoTime(); reload(true) }
            }
        } finally { c.disconnect(); con = null }
    }
    private fun readLine(r: Reader): String? { val sb = StringBuilder(); while (true) { val c = r.read(); if (c < 0) return null; if (c == '\n'.code) return sb.toString().removeSuffix("\r"); if (sb.length > 4_000_000) throw HueError("Evento troppo grande"); sb.append(c.toChar()) } }

    suspend fun run() = withContext(Dispatchers.IO) {
        var attempt = 0; var last = ""; var soft = false
        while (!closed) {
            var up = 0L; var fatal = false; var quiet = false
            try { session(soft) { up = System.nanoTime() } } catch (e: CancellationException) { throw e } catch (e: Exception) {
                if (closed) break
                // Un bridge silenzioso è normale: dopo un po' si riapre la connessione, che potrebbe essere caduta senza avviso.
                quiet = up != 0L && (e is SocketTimeoutException || renewing); fatal = (e as? HueError)?.permanent == true
                val m = e.message ?: e.javaClass.simpleName; if (!quiet && (fatal || attempt >= 3) && m != last) { last = m; log(m) }
            }
            if (closed) break
            renewing = false; soft = quiet || soft && up == 0L && attempt == 0
            if (quiet || up != 0L && System.nanoTime() - up > STABLE_NS) { attempt = 0; last = "" }
            if (!quiet) withTimeoutOrNull(if (fatal) 300_000 else backoffMs(attempt++)) { wake.receive() }
        }
    }
    fun kick() { wake.trySend(Unit) }
    private var before = -1L
    /**
     * Da chiamare a intervalli con la CPU sveglia: se dall'ultima volta non è arrivato nulla rifà la connessione, che può essere caduta senza avviso mentre il telefono dormiva.
     * Ritorna quando è di nuovo collegato, o dopo [maxMs].
     */
    suspend fun tick(maxMs: Long = 25_000) {
        val c = con; val n = ups.value; if (c != null && heard != before) { before = heard; return }
        if (c != null) { renewing = true; Thread { runCatching { c.disconnect() } }.start() } else kick()
        withTimeoutOrNull(maxMs) { ups.first { it != n } }; before = heard
    }
    override fun close() { closed = true; wake.trySend(Unit); val c = con; Thread { runCatching { c?.disconnect() } }.start() }
}

// ---- Android ----

class HueFound(val host: String, val id: String, val name: String)
/** Bridge annunciati nella rete locale. Il servizio di sistema risolve un nome alla volta. */
fun hueBridges(c: Context): Flow<HueFound> = callbackFlow {
    val nsd = c.getSystemService(NsdManager::class.java); val queue = Channel<NsdServiceInfo>(20)
    val l = object : NsdManager.DiscoveryListener {
        override fun onServiceFound(s: NsdServiceInfo) { queue.trySend(s) }
        override fun onStartDiscoveryFailed(t: String?, e: Int) { close(HueError(tr("ricerca in rete non riuscita (codice $e)", "network search failed (code $e)"))) }
        override fun onServiceLost(s: NsdServiceInfo) {}; override fun onDiscoveryStarted(t: String?) {}; override fun onDiscoveryStopped(t: String?) {}; override fun onStopDiscoveryFailed(t: String?, e: Int) {}
    }
    nsd.discoverServices("_hue._tcp", NsdManager.PROTOCOL_DNS_SD, l)
    launch { for (s in queue) {
        val done = CompletableDeferred<NsdServiceInfo?>()
        @Suppress("DEPRECATION") nsd.resolveService(s, object : NsdManager.ResolveListener { override fun onServiceResolved(i: NsdServiceInfo) { done.complete(i) }; override fun onResolveFailed(i: NsdServiceInfo?, e: Int) { done.complete(null) } })
        val i = withTimeoutOrNull(5_000) { done.await() } ?: continue
        @Suppress("DEPRECATION") val a = (i.host as? Inet4Address)?.hostAddress ?: continue
        send(HueFound(if (i.port in setOf(0, 80, 443)) a else "$a:${i.port}", i.attributes["bridgeid"]?.decodeToString().orEmpty().lowercase().take(32), i.serviceName.orEmpty().take(80)))
    } }
    awaitClose { runCatching { nsd.stopServiceDiscovery(l) } }
}

private fun item(kind: String, it: String, en: String, key: String = kind, showIf: Pair<String, Set<String>>) = Field(key, it, en, FT.HUE, hint = kind, showIf = showIf)

internal fun hueActions() {
    val lit = "target" to setOf("light", "group", "all")
    action("hue_set", Cat.WEB, "Luci Philips Hue", "Philips Hue lights", choice("target", "Che cosa", "What", "light|Una lampada|A light", "group|Una stanza o zona|A room or zone", "all|Tutta la casa|Whole home", "scene|Una scena|A scene"),
        item("light", "Lampada", "Light", showIf = "target" to setOf("light")), item("group", "Stanza o zona", "Room or zone", showIf = "target" to setOf("group")), item("scene", "Scena", "Scene", showIf = "target" to setOf("scene")),
        choice("state", "Stato", "State", "on|Accendi|Turn on", "off|Spegni|Turn off", "toggle|Inverti|Toggle", "same|Lascia com'è|Leave as is", showIf = lit), Field("dynamic", "Colori in movimento", "Moving colours", FT.BOOL, "false", showIf = "target" to setOf("scene")),
        numb("brightness", "Luminosità da 1 a 100 (%, vuoto = invariata)", "Brightness from 1 to 100 (%, empty = unchanged)"),
        choice("color_mode", "Colore", "Colour", "none|Non cambiare|Do not change", "color|Colore|Colour", "white|Bianco caldo o freddo|Warm or cool white", showIf = lit),
        text("color", "Colore (#RRGGBB)", "Colour (#RRGGBB)", "#FF8800", showIf = "color_mode" to setOf("color")), numb("kelvin", "Temperatura in kelvin (2000 calda, 6500 fredda)", "Temperature in kelvin (2000 warm, 6500 cool)", "2700", showIf = "color_mode" to setOf("white")),
        numb("transition", "Durata del passaggio in secondi (vuoto = normale)", "Transition time in seconds (empty = normal)"), needs = setOf(Need.HUE)) { a ->
        val cfg = Hue.cfg() ?: fail(tr("Bridge Hue non collegato: abbinalo nelle impostazioni", "Hue bridge not connected: pair it in the settings")); val target = a["target"]; val kind = if (target == "all") "group" else target
        val bright = a["brightness"].trim().takeIf { it.isNotEmpty() }?.let { a.num("brightness") }; val ms = a["transition"].trim().takeIf { it.isNotEmpty() }?.let { (a.num("transition") * 1000).toLong() }
        if (bright != null && bright !in 1.0..100.0) fail(tr("La luminosità va da 1 a 100: per spegnere scegli «Spegni»", "Brightness goes from 1 to 100: choose “Turn off” to switch off"))
        val ref = if (target == "all") "" else a[kind].ifBlank { fail(tr("Scegli che cosa comandare", "Choose what to control")) }
        net { try {
            // Le lampade cambiano di rado: l'elenco già letto basta, e si rilegge solo se manca qualcosa.
            fun find(m: HueModel?) = if (target == "all") m?.items?.firstOrNull { it.home } else m?.find(kind, ref)
            val i = find(Hue.model.value) ?: find(Hue.load(cfg).also { Hue.model.value = it }) ?: throw HueError(tr("«${ref.substringAfter('|')}» non esiste sul bridge", "“${ref.substringAfter('|')}” does not exist on the bridge"))
            if (kind == "scene") Hue.v2(cfg, "PUT", "/${if (i.smart) "smart_scene" else "scene"}/${Hue.safeId(i.id)}", Hue.sceneBody(i.smart, a.bool("dynamic"), bright, ms)) { a.warn(it) }
            else {
                val path = "/${if (kind == "group") "grouped_light" else "light"}/${Hue.safeId(i.act)}"
                val on = when (a["state"]) { "on" -> true; "off" -> false; "same" -> null; else -> !(Hue.v2(cfg, "GET", path).toValue().path("data[0].on.on") as? Boolean ?: throw HueError(tr("stato attuale non leggibile", "current state unreadable"))) }
                val xy = if (a["color_mode"] == "color") Hue.xy(a["color"]) ?: throw HueError(tr("colore non valido: usa #RRGGBB, il nero non è ammesso", "invalid colour: use #RRGGBB, black is not allowed")) else null
                val body = Hue.lightBody(on, bright, xy, if (a["color_mode"] == "white") Hue.mirek(a.num("kelvin", 2700.0)) else null, ms)
                if (body.keys.all { it == "dynamics" }) throw HueError(tr("non c'è nulla da cambiare", "there is nothing to change"))
                Hue.v2(cfg, "PUT", path, body) { a.warn(it) }
            }
        } catch (e: HueError) { fail("Hue: ${e.message}") } }
    }
}

internal fun hueTriggers() {
    val lit = "source" to setOf("light", "group")
    trig("hue", Cat.WEB, "Philips Hue", "Philips Hue", choice("source", "Che cosa", "What", "light|Una lampada|A light", "group|Una stanza o zona|A room or zone", "motion|Un sensore di movimento|A motion sensor", "button|Un pulsante|A button"),
        item("light", "Lampada (vuoto = tutte)", "Light (empty = any)", showIf = "source" to setOf("light")), item("group", "Stanza o zona (vuoto = tutte)", "Room or zone (empty = any)", showIf = "source" to setOf("group")),
        item("motion", "Sensore (vuoto = tutti)", "Sensor (empty = any)", showIf = "source" to setOf("motion")), item("button", "Pulsante (vuoto = tutti)", "Button (empty = any)", showIf = "source" to setOf("button")),
        choice("state", "Quando", "When", "on|Si accende|Turns on", "off|Si spegne|Turns off", "any|A ogni cambiamento|On any change", showIf = lit),
        choice("motion_state", "Quando", "When", "detected|Rileva un movimento|Detects motion", "clear|Il movimento finisce|Motion ends", "any|A ogni cambiamento|On any change", showIf = "source" to setOf("motion")),
        choice("press", "Pressione", "Press", "initial_press|Appena premuto|As soon as pressed", "short_release|Pressione breve|Short press", "long_press|Tenuto premuto|Held down", "long_release|Rilasciato dopo averlo tenuto|Released after holding", "double_short_release|Due volte|Twice", "any|Qualsiasi|Any", showIf = "source" to setOf("button")),
        needs = setOf(Need.HUE), gives = "hue_name hue_type hue_id hue_button state", match = ::hueMatches)
}
internal fun hueMatches(a: Args, e: Event): Boolean {
    val kind = a.raw("source"); val want = a.raw(when (kind) { "motion" -> "motion_state"; "button" -> "press"; else -> "state" }); val ref = a[kind]
    if (e["hue_type"] != kind || want != "any" && want != e["state"]) return false
    // L'elenco del bridge decide a chi corrisponde la scelta: due lampade possono avere lo stesso nome.
    Hue.model.value?.find(kind, ref)?.let { return it.id == e["hue_id"] }
    return (ref.isBlank() || ref.substringBefore('|').trim() == e["hue_id"] || ref.substringAfter('|').trim().equals(e["hue_name"], true))
}

internal fun hueSources(): List<Source> = listOf(Source("Philips Hue", "hue", key = { l -> if (l.isEmpty()) null else Hue.cfg() ?: "" }) {
    val cfg = Hue.cfg() ?: return@Source // l'accesso mancante è già segnalato
    val client = HueClient(cfg, { Store.log("E", "", "Philips Hue: $it") }, { Hue.model.value = it }) { v -> Sources.briefWake(c); emitIf("hue", v) }
    onStop { client.close() }; onNetwork { client.kick() }; scope.launch { client.run() }; var first = true
    scope.launch { rounds("hue", 30_000, Channel()) { if (first) first = false else client.tick(); 15 * 60_000L } }
})
