package org.autodroid.app.engine

import java.io.*
import java.net.*
import java.time.OffsetDateTime
import java.time.format.DateTimeFormatterBuilder
import java.util.Locale
import javax.net.ssl.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.*
import org.autodroid.app.core.tr

// Client IMAP4rev1 minimo in sola lettura (EXAMINE e BODY.PEEK: nessun messaggio diventa letto). Nessun import Android: provato in JVM contro un server finto.

/** [permanent]: riprovare subito non serve (password errata, cartella inesistente). [passing]: il server è occupato, non dipende da ciò che si è chiesto. [doubtful]: rifiuto senza un motivo riconoscibile, può essere un guasto momentaneo. */
class ImapError(m: String, val permanent: Boolean = false, cause: Throwable? = null, val passing: Boolean = false, val doubtful: Boolean = false) : IOException(m, cause)
/** [security]: "tls" (TLS implicito) oppure "starttls". Non esiste una modalità in chiaro. */
data class ImapCfg(val host: String, val port: Int, val security: String, val user: String, val pass: String) {
    override fun toString() = "$host:$port" // mai le credenziali
}
/** Punto raggiunto in una cartella: gli UID valgono solo insieme alla loro UIDVALIDITY. */
data class ImapMark(val validity: Long, val last: Long) {
    override fun toString() = "$validity:$last"
    companion object { fun parse(s: String?) = s?.split(":")?.mapNotNull { it.toLongOrNull() }?.takeIf { it.size == 2 }?.let { ImapMark(it[0], it[1]) } }
}
class ImapBox(val validity: Long, val next: Long, val exists: Int)
class ImapMail(val uid: Long, val date: OffsetDateTime?, val from: String, val fromName: String, val to: String, val cc: String, val subject: String, val text: String, val attachments: List<String>)

/** Errore in parole comprensibili, senza credenziali. */
fun imapReason(e: Throwable, host: String): String = when (e) {
    is ImapError -> e.message!!
    is SSLException -> tr("Connessione sicura non riuscita (certificato o porta errati)", "Secure connection failed (wrong certificate or port)") + ": ${e.message?.take(150)}"
    is UnknownHostException -> tr("Server non trovato", "Server not found") + ": $host"
    is SocketTimeoutException -> tr("Il server non risponde (tempo scaduto)", "The server is not responding (timeout)")
    is EOFException -> tr("Il server ha chiuso la connessione", "The server closed the connection")
    else -> tr("Errore di rete", "Network error") + ": ${e.message?.take(150) ?: e.javaClass.simpleName}"
}

/** Una connessione. I metodi sono bloccanti e per un solo thread, tranne [done] e [close]. */
class ImapConnection(private val c: ImapCfg, private val ssl: SSLSocketFactory = SSLSocketFactory.getDefault() as SSLSocketFactory, private val verifier: HostnameVerifier? = null, private val timeoutMs: Int = 30_000) : Closeable {
    @Volatile private var sock: Socket? = null
    @Volatile private var closed = false
    private lateinit var ins: InputStream
    private lateinit var out: OutputStream
    private var seq = 0; private var budget = 0; private var exists = 0
    var caps: Set<String> = emptySet(); private set
    /** Il server ha annunciato nuovi messaggi dopo l'ultima ricerca. */
    var fresh = false
    val canIdle get() = "IDLE" in caps

    // ---- lettura ----

    private class Buf : ByteArrayOutputStream() { fun at(i: Int) = buf[i].toInt() }
    /** Risposta completa; [lits]: posizione della graffa → inizio e lunghezza dei dati letterali. */
    private class Raw(val b: ByteArray, val lits: Map<Int, IntArray>) {
        fun text(from: Int = 0) = String(b, from, b.size - from, Charsets.ISO_8859_1)
        val first get() = b.indexOf(32).let { if (it < 0) text() else String(b, 0, it, Charsets.ISO_8859_1) }
    }
    private class Status(val kind: String, val code: String, val text: String)

    private fun byte(): Int = ins.read().also { if (it < 0) throw EOFException() }
    private fun spend(n: Int) { budget -= n; if (budget < 0) throw ImapError(tr("Risposta del server troppo grande", "Server response too large")) }
    private fun response(first: Int = byte()): Raw {
        val b = Buf(); val lits = HashMap<Int, IntArray>(); var x = first
        while (true) {
            val start = b.size()
            while (x != 10) { spend(1); b.write(x); x = byte() }
            var end = b.size(); if (end > start && b.at(end - 1) == 13) end--
            // Un {n} a fine riga annuncia n byte grezzi, poi la risposta continua.
            var i = end - 1; var n = -1L
            if (i > start && b.at(i) == '}'.code) { i--; if (b.at(i) == '+'.code) i--; var mul = 1L; while (i >= start && b.at(i) in 48..57 && mul <= 1_000_000_000) { n = maxOf(n, 0) + (b.at(i) - 48) * mul; mul *= 10; i-- }; if (i < start || b.at(i) != '{'.code) n = -1 }
            if (n < 0) return Raw(b.toByteArray().copyOf(end), lits)
            if (n > budget) spend(Int.MAX_VALUE); spend(n.toInt())
            val d = ByteArray(n.toInt()); var r = 0; while (r < d.size) { val k = ins.read(d, r, d.size - r); if (k < 0) throw EOFException(); r += k }
            lits[i] = intArrayOf(b.size(), d.size); b.write(d); x = byte()
        }
    }
    /** Elementi di una risposta: String per gli atomi, ByteArray per i testi, List per le parentesi, null per NIL. */
    private class Tokens(val r: Raw, var i: Int) {
        private val b = r.b; private var n = 0
        private fun bad(): Nothing = throw ImapError(tr("Risposta del server non comprensibile", "Unreadable server response"))
        fun list(depth: Int = 0): List<Any?> {
            if (depth > 60) bad(); val l = ArrayList<Any?>()
            while (true) {
                while (i < b.size && b[i] == 32.toByte()) i++
                if (i >= b.size) { if (depth > 0) bad(); return l }
                if (++n > 200_000) bad()
                when (b[i].toInt().toChar()) {
                    '(' -> { i++; l.add(list(depth + 1)) }
                    ')' -> { if (depth == 0) bad(); i++; return l }
                    '"' -> { i++; val o = ByteArrayOutputStream(); while (true) { if (i >= b.size) bad(); if (b[i] == '"'.code.toByte()) break; if (b[i] == '\\'.code.toByte()) i++; if (i >= b.size) bad(); o.write(b[i++].toInt()) }; i++; l.add(o.toByteArray()) }
                    else -> { val z = r.lits[i]; if (z != null) { i = z[0] + z[1]; l.add(b.copyOfRange(z[0], i)) } else l.add(atom()) }
                }
            }
        }
        private fun atom(): String? {
            val s = i; var square = false
            while (i < b.size) { val c = b[i].toInt().toChar(); if (square) { if (c == ']') square = false } else if (c == '[') square = true else if (c == ' ' || c == '(' || c == ')' || c == '"') break; i++ }
            return String(b, s, i - s, Charsets.ISO_8859_1).takeUnless { it.equals("NIL", true) }
        }
    }
    private fun status(r: Raw): Status? {
        val p = r.text(r.first.length).trim().split(" ", limit = 2); val k = p[0].uppercase(); if (k !in setOf("OK", "NO", "BAD", "BYE", "PREAUTH")) return null
        val t = p.getOrElse(1) { "" }; val e = if (t.startsWith("[")) t.indexOf(']') else -1
        return Status(k, if (e > 0) t.substring(1, e) else "", Mime.clean(MailText.decode(t.substring(e + 1).toByteArray(Charsets.ISO_8859_1))).take(200))
    }
    /** Gestisce una riga che inizia con «*». */
    private fun untagged(r: Raw, on: (List<Any?>) -> Unit, onCode: (String) -> Unit) {
        val s = status(r)
        if (s != null) { if (s.kind == "BYE") throw ImapError(tr("Il server ha chiuso la connessione", "The server closed the connection") + ": ${s.text}", passing = true); if (s.code.isNotEmpty()) onCode(s.code); return }
        val l = Tokens(r, 1).list(); val n = (l.getOrNull(0) as? String)?.toIntOrNull()
        if (n != null) when ((l.getOrNull(1) as? String)?.uppercase()) { "EXISTS" -> { if (n > exists) fresh = true; exists = n }; "EXPUNGE" -> if (exists > 0) exists-- }
        on(l)
    }

    // ---- comandi ----

    private class Arg(val b: ByteArray)
    private fun arg(s: String) = Arg(s.toByteArray())
    private fun write(b: ByteArray) = synchronized(this) { out.write(b); out.flush() }
    private fun tag() = "a${++seq}"
    /** Invia un comando e legge fino alla sua conclusione. [what] descrive il passo negli errori: il comando, che può contenere credenziali, non compare mai. */
    private fun cmd(what: String, vararg parts: Any, on: (List<Any?>) -> Unit = {}, onCode: (String) -> Unit = {}): Status {
        budget = MAX; val tag = tag(); val o = ByteArrayOutputStream(); o.write(tag.toByteArray())
        for (p in parts) {
            o.write(32)
            if (p is Arg) {
                // Tra virgolette solo ciò che lo standard ammette; tutto il resto viaggia come dati letterali di lunghezza dichiarata.
                if (p.b.size < 900 && p.b.all { it in 32..126 }) { o.write(34); p.b.forEach { if (it == '"'.code.toByte() || it == '\\'.code.toByte()) o.write(92); o.write(it.toInt()) }; o.write(34) }
                else {
                    o.write("{${p.b.size}}\r\n".toByteArray()); write(o.toByteArray()); o.reset()
                    while (true) { val r = response(); if (r.first == "+") break; if (r.first == "*") untagged(r, on, onCode) else throw refused(what, status(r)) }
                    o.write(p.b)
                }
            } else (p as String).let { require('\r' !in it && '\n' !in it) { "CRLF" }; o.write(it.toByteArray()) }
        }
        o.write("\r\n".toByteArray()); write(o.toByteArray())
        while (true) {
            val r = response(); if (r.first == "*") { untagged(r, on, onCode); continue }
            if (r.first != tag) throw ImapError(tr("Risposta inattesa dal server", "Unexpected server response"))
            val s = status(r); if (s?.kind != "OK") throw refused(what, s); return s
        }
    }
    private fun refused(what: String, s: Status?) = ImapRefused("$what: ${s?.text?.ifEmpty { null } ?: tr("rifiutato dal server", "refused by the server")}", s?.code.orEmpty())
    private class ImapRefused(val m: String, val code: String) : IOException(m) { val busy = code.uppercase().let { c -> listOf("UNAVAILABLE", "INUSE", "LIMIT", "SERVERBUG", "OVERQUOTA", "THROTTLED").any { c.startsWith(it) } } }
    private inline fun <T> plain(f: () -> T): T = try { f() } catch (e: ImapRefused) { throw ImapError(e.m, cause = e, passing = e.busy) }

    private fun attach(s: Socket) { sock = s; ins = s.getInputStream().buffered(); out = s.getOutputStream().buffered(); if (closed) { runCatching { s.close() }; throw EOFException() } }
    private fun tls(p: Socket): SSLSocket {
        val s = ssl.createSocket(p, c.host, c.port, true) as SSLSocket
        s.useClientMode = true; s.sslParameters = s.sslParameters.apply { endpointIdentificationAlgorithm = "HTTPS" }
        s.enabledProtocols = s.supportedProtocols.filter { it == "TLSv1.2" || it == "TLSv1.3" }.toTypedArray(); s.startHandshake()
        if (verifier != null && !verifier.verify(c.host, s.session)) throw ImapError(tr("Il certificato del server non corrisponde a", "The server certificate does not match") + " ${c.host}", true)
        return s
    }
    private fun capability() { val l = HashSet<String>(); cmd("CAPABILITY", "CAPABILITY", on = { if ((it.getOrNull(0) as? String).equals("CAPABILITY", true)) it.drop(1).forEach { x -> (x as? String)?.let { l += it.uppercase() } } }); caps = l }

    /** Collega, cifra e accede. */
    fun open() = plain {
        val p = Socket(); sock = p; if (closed) throw EOFException()
        p.connect(InetSocketAddress(c.host, c.port), timeoutMs); p.soTimeout = timeoutMs; p.tcpNoDelay = true
        attach(if (c.security == "starttls") p else tls(p)); budget = 10_000
        val hello = status(response()) ?: throw ImapError(tr("Il server non risponde come un server IMAP", "The server does not answer like an IMAP server"))
        if (hello.kind != "OK" && hello.kind != "PREAUTH") throw ImapError(tr("Connessione rifiutata", "Connection refused") + ": ${hello.text}")
        if (c.security == "starttls") {
            capability()
            if (hello.kind == "PREAUTH" || "STARTTLS" !in caps) throw ImapError(tr("Il server non offre STARTTLS: accesso annullato, le credenziali non viaggiano mai in chiaro", "The server does not offer STARTTLS: sign-in cancelled, credentials are never sent unencrypted"), true)
            cmd("STARTTLS", "STARTTLS")
            if (ins.available() > 0) throw ImapError(tr("Dati inattesi prima della cifratura: connessione interrotta", "Unexpected data before encryption: connection aborted"), true)
            attach(tls(p))
        }
        if (hello.kind != "PREAUTH") {
            check(sock is SSLSocket); capability()
            if ("LOGINDISABLED" in caps) throw ImapError(tr("Il server non accetta l'accesso con password", "The server does not accept password sign-in"), true)
            if ('\u0000' in c.user + c.pass) throw ImapError(tr("Utente o password non validi", "Invalid user or password"), true)
            try { cmd(tr("Accesso rifiutato", "Sign-in refused"), "LOGIN", arg(c.user), arg(c.pass)) }
            // Alcuni rifiuti sono momentanei (troppe connessioni, servizio occupato): gli altri dipendono da utente e password.
            catch (e: ImapRefused) { throw ImapError(e.m + if (e.busy) "" else tr(". Controlla utente e password: molti servizi chiedono una password per le app", ". Check user and password: many services need an app password"), !e.busy) }
        }
        capability()
    }

    /** Apre la cartella in sola lettura. */
    fun examine(folder: String): ImapBox {
        var v = 0L; var n = 0L; exists = 0
        try { cmd("EXAMINE", "EXAMINE", arg(FolderName.encode(folder)), onCode = { val p = it.split(" "); val x = p.getOrNull(1)?.toLongOrNull() ?: 0; when (p[0].uppercase()) { "UIDVALIDITY" -> v = x; "UIDNEXT" -> n = x } }) }
        catch (e: ImapRefused) { throw ImapError(tr("Cartella non accessibile", "Folder not accessible") + " «$folder». ${e.m}", !e.busy, doubtful = e.code.uppercase().substringBefore(' ') !in setOf("NONEXISTENT", "NOPERM", "TRYCREATE")) }
        fresh = false; return ImapBox(v, n, exists)
    }
    private fun search(q: String): List<Long> { val l = ArrayList<Long>(); plain { cmd("SEARCH", "UID SEARCH $q", on = { r -> if ((r.getOrNull(0) as? String).equals("SEARCH", true)) r.drop(1).forEach { x -> (x as? String)?.toLongOrNull()?.takeIf { it in 1..UID_MAX }?.let { l += it } } }) }; return l }
    /** Messaggi oltre [last], dal più vecchio. «n:*» comprende sempre l'ultimo messaggio, anche se precede n. */
    fun newUids(last: Long): List<Long> { fresh = false; return if (last >= UID_MAX) emptyList() else search("UID ${last + 1}:*").filter { it > last }.distinct().sorted() }
    fun lastUid(): Long = search("UID *").maxOrNull() ?: 0

    private fun fetch(uid: Long, what: String): Map<String, Any?>? {
        var m: Map<String, Any?>? = null
        plain { cmd("FETCH", "UID FETCH $uid ($what)", on = { r ->
            // Il server può intercalare avvisi su altri messaggi.
            if ((r.getOrNull(1) as? String).equals("FETCH", true)) (r.getOrNull(2) as? List<*>)?.let { l ->
                val x = l.chunked(2).filter { it.size == 2 && it[0] is String }.associate { (it[0] as String).uppercase().let { k -> if (k.startsWith("BODY[")) "BODY[]" else k } to it[1] }
                if (x["UID"] == uid.toString()) m = m.orEmpty() + x }
        }) }
        return m
    }
    /** Intestazioni e testo di un messaggio, senza allegati e senza segnarlo come letto. null se nel frattempo è stato eliminato. [bare]: solo le intestazioni, quando la struttura è illeggibile. */
    fun mail(uid: Long, bare: Boolean = false): ImapMail? {
        val a = fetch(uid, "UID INTERNALDATE${if (bare) "" else " BODYSTRUCTURE"} BODY.PEEK[HEADER.FIELDS (FROM TO CC SUBJECT)]<0.$HEADER>") ?: return null
        val h = MailText.headers(a["BODY[]"] as? ByteArray ?: ByteArray(0)); val root = MailText.structure(a["BODYSTRUCTURE"])
        var text = ""
        for (p in root?.let { MailText.bodies(it) }.orEmpty().take(2)) {
            val max = if (p.sub == "html") HTML else TEXT; val b = fetch(uid, "UID BODY.PEEK[${p.section}]<0.$max>")?.get("BODY[]") as? ByteArray ?: continue
            val t = MailText.body(b, p.enc, p.params["charset"].orEmpty(), b.size >= max); text = MailText.tidy(if (p.sub == "html") MailText.html(t) else t); if (text.isNotEmpty()) break
        }
        val from = MailText.addresses(h["from"].orEmpty(), 1).firstOrNull(); fun list(k: String) = MailText.addresses(h[k].orEmpty()).joinToString(", ") { it.second }
        val date = (a["INTERNALDATE"] as? ByteArray)?.let { runCatching { OffsetDateTime.parse(String(it).trim(), DATE) }.getOrNull() }
        return ImapMail(uid, date, from?.second.orEmpty(), from?.first.orEmpty(), list("to"), list("cc"), MailText.words(h["subject"].orEmpty()).take(1000), text, root?.let { MailText.attachments(it) }.orEmpty())
    }
    /** Cartelle apribili, per aiutare a scriverne il nome. */
    fun folders(): List<String> {
        val l = ArrayList<String>()
        plain { cmd("LIST", "LIST \"\" \"*\"", on = { r -> if ((r.getOrNull(0) as? String).equals("LIST", true) && r.size >= 4 && (r[1] as? List<*>).orEmpty().none { (it as? String).equals("\\Noselect", true) || (it as? String).equals("\\NonExistent", true) }) (r[3] as? String ?: (r[3] as? ByteArray)?.let { String(it) })?.let { l += Mime.clean(FolderName.decode(it)).take(200) } }) }
        return l.take(500)
    }

    // ---- attesa ----

    @Volatile var idling = false; private set
    private var asked = false; private var sent = false
    /**
     * Attende novità al massimo per [maxMs]. false = il server rifiuta IDLE.
     * [busy] segnala quando arrivano dati e quando si torna ad aspettare, per tenere sveglia la CPU solo in quei momenti.
     */
    fun idle(maxMs: Int, busy: (Boolean) -> Unit = {}): Boolean {
        val s = sock ?: throw EOFException(); budget = 100_000; val tag = tag(); write("$tag IDLE\r\n".toByteArray())
        while (true) { val r = response(); if (r.first == "+") break; if (r.first == "*") untagged(r, {}, {}) else return false }
        synchronized(this) { sent = false; idling = true; if (asked || fresh) sendDone() }
        try {
            while (true) {
                s.soTimeout = if (synchronized(this) { sent }) timeoutMs else maxMs
                val first = try { byte() } catch (e: SocketTimeoutException) { if (synchronized(this) { sent }) throw e; done(); continue }
                busy(true); s.soTimeout = timeoutMs; budget = 100_000; val r = response(first)
                if (r.first == tag) { if (status(r)?.kind != "OK") throw ImapError("IDLE"); return true }
                if (r.first == "*") untagged(r, {}, {})
                if (fresh) done() else if (!synchronized(this) { sent }) busy(false)
            }
        } finally { synchronized(this) { idling = false; asked = false }; runCatching { s.soTimeout = timeoutMs } }
    }
    private fun sendDone() { if (!sent) { sent = true; write("DONE\r\n".toByteArray()) } }
    /** Interrompe l'attesa, anche da un altro thread. Se non è ancora iniziata, la prossima finisce subito. */
    fun done() = synchronized(this) { asked = true; if (idling) sendDone() }

    fun logout() { runCatching { cmd("LOGOUT", "LOGOUT") } }
    override fun close() { closed = true; runCatching { sock?.close() } }

    companion object {
        private const val MAX = 4_000_000; private const val HEADER = 32_768; private const val TEXT = 100_000; private const val HTML = 300_000; private const val UID_MAX = 4_294_967_295L
        private val DATE = DateTimeFormatterBuilder().parseCaseInsensitive().appendPattern("d-MMM-yyyy HH:mm:ss Z").toFormatter(Locale.ENGLISH)
    }
}

/**
 * Sorveglia una cartella finché non viene chiuso. Con [idle] resta collegato e viene avvisato dal server; altrimenti si collega solo quando [tick] lo chiede.
 * [load] e [save] conservano il punto raggiunto tra un avvio e l'altro: si salva prima di segnalare il messaggio, quindi nessuno viene segnalato due volte.
 * [clock] deve contare anche il tempo in cui il telefono dorme.
 */
class ImapWatcher(private val connect: () -> ImapConnection, private val host: String, private val folder: String, private val idle: Boolean, private val load: () -> ImapMark?, private val save: (ImapMark) -> Unit, private val clock: () -> Long = System::currentTimeMillis, private val busy: (Boolean) -> Unit = {}, private val pauseMs: Long = 350, private val deadMs: Long = 20_000, private val waitMs: (Int) -> Long = ::backoffMs, private val skipMs: Long = 300_000, private val log: (String) -> Unit = {}, private val problem: (String) -> Unit = log, private val onMail: (ImapMail) -> Unit) : Closeable {
    @Volatile private var con: ImapConnection? = null
    @Volatile private var closed = false
    /** Accesso rifiutato: si aspetta senza insistere, per non far bloccare l'account. */
    @Volatile private var barred = false
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private val rests = MutableStateFlow(0)
    private var badUid = 0L; private var badTries = 0; private var badSince = 0L; private var noIdle = false

    private fun rest() { busy(false); rests.update { it + 1 } }

    private fun base(c: ImapConnection, b: ImapBox) {
        val m = load(); if (m != null && m.validity == b.validity && (b.next == 0L || m.last < b.next)) return
        if (m != null) log(tr("il server ha rinumerato la cartella: si riparte dai messaggi che arrivano da adesso", "the server renumbered the folder: starting again from messages arriving now"))
        save(ImapMark(b.validity, if (b.next > 0) b.next - 1 else if (b.exists == 0) 0 else c.lastUid()))
    }
    private fun check(c: ImapConnection, validity: Long) {
        do {
            val all = c.newUids(load()?.last ?: 0); val l = all.takeLast(BATCH)
            if (l.size < all.size) log(tr("${all.size} messaggi nuovi insieme: si considerano solo gli ultimi $BATCH", "${all.size} new messages at once: only the latest $BATCH are used"))
            for (u in l) {
                if (closed) return
                busy(true)
                val m = try { c.mail(u, badUid == u && badTries >= 2) } catch (e: ImapError) {
                    // Un messaggio che il server non sa consegnare non deve bloccare i successivi: dal terzo tentativo si chiedono solo le intestazioni e, se il rifiuto dura da qualche minuto, si salta. Gli errori di rete e un server occupato non contano.
                    if (e.passing) throw e
                    if (badUid != u) { badUid = u; badTries = 0; badSince = clock() }; if (++badTries < 3 || clock() - badSince in 0 until skipMs) throw e
                    problem(tr("messaggio illeggibile saltato", "unreadable message skipped") + " (UID $u): ${e.message}"); null
                } catch (e: RuntimeException) { problem(tr("messaggio illeggibile saltato", "unreadable message skipped") + " (UID $u): $e"); null }
                if (closed) return
                save(ImapMark(validity, u)); if (m != null) runCatching { onMail(m) }.onFailure { problem("${it.message}") }
                if (l.size > 20) Thread.sleep(pauseMs) // il motore blocca una macro oltre 40 avvii in 10 secondi
            }
        } while (c.fresh && !closed)
    }

    suspend fun run() = withContext(Dispatchers.IO) {
        var attempt = 0; var last = ""; var said = false
        while (!closed) {
            var up = -1L; var fatal = false
            while (wake.tryReceive().isSuccess) {}
            busy(true)
            try {
                val c = connect(); con = c; if (closed) c.close()
                c.use {
                    c.open(); val b = c.examine(folder); base(c, b); check(c, b.validity); up = clock()
                    if (!said || last.isNotEmpty()) { said = true; last = ""; log(tr("collegato", "connected")) }
                    if (idle && !c.canIdle && !noIdle) { noIdle = true; log(tr("il server non avvisa delle novità (IDLE): si controlla a intervalli", "the server does not push news (IDLE): checking at intervals")) }
                    while (idle && !noIdle && !closed) { rest(); if (!c.idle(IDLE_MS, busy)) noIdle = true; busy(true); check(c, b.validity) }
                    if (!closed) c.logout()
                }
                con = null; attempt = 0; if (closed) break
                rest(); wake.receive(); continue
            } catch (e: CancellationException) { throw e } catch (e: Exception) {
                if (closed) break
                fatal = e is ImapError && e.permanent && !(e.doubtful && attempt < 8)
                // Le interruzioni isolate sono normali (cambio di rete, chiusura del server): si segnalano gli errori che si ripetono.
                val m = imapReason(e, host); if ((fatal || attempt >= 2) && m != last) { last = m; problem(m) }
            } finally { con = null }
            if (up >= 0 && clock() - up > STABLE_MS) { attempt = 0; if (!fatal) continue }
            barred = fatal; rest()
            if (fatal) { val from = clock(); while (!closed && clock() - from in 0 until BARRED_MS) withTimeoutOrNull(BARRED_MS) { wake.receive() }; barred = false }
            else withTimeoutOrNull(waitMs(attempt++)) { wake.receive() }
        }
        busy(false)
    }

    /** Controlla adesso e ritorna a lavoro finito, al massimo dopo un minuto. Una connessione che non risponde viene rifatta. */
    suspend fun tick(): Unit = withContext(Dispatchers.IO) {
        val r = rests.value; wake.trySend(Unit); if (barred || closed) return@withContext
        val c = con; runCatching { c?.done() }
        if (withTimeoutOrNull(deadMs) { rests.first { it != r } } != null) return@withContext
        if (c != null && con === c && c.idling) c.close()
        withTimeoutOrNull(60_000 - deadMs) { rests.first { it != r } }
    }
    override fun close() { closed = true; wake.trySend(Unit); val c = con; Thread { c?.close() }.start() }

    companion object {
        const val BATCH = 200
        /** Lo standard chiede di rinnovare IDLE prima di 29 minuti. */
        const val IDLE_MS = 28 * 60_000
        private const val STABLE_MS = 60_000L; private const val BARRED_MS = 30 * 60_000L
    }
}
