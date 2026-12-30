package org.autodroid.app

import java.io.*
import java.net.*
import java.security.KeyStore
import java.time.ZoneId
import java.util.concurrent.*
import javax.net.ssl.*
import kotlin.random.Random
import kotlinx.coroutines.*
import org.autodroid.app.core.*
import org.autodroid.app.engine.*
import org.junit.*
import org.junit.Assert.*

class ImapTest {
    private class Msg(val uid: Long, val head: String, val structure: String, val parts: Map<String, ByteArray>)

    /** Server IMAP finto con certificato autofirmato valido solo per "localhost". [slow] manda le risposte un byte alla volta. */
    private class Fake(val tls: Boolean = true, val idle: Boolean = true, val slow: Boolean = false, val login: String = "OK fatto", val offerStartTls: Boolean = true, val inject: Boolean = false) : AutoCloseable {
        val seen = CopyOnWriteArrayList<String>(); val clear = CopyOnWriteArrayList<String>(); val box = CopyOnWriteArrayList<Msg>(); val logins = CopyOnWriteArrayList<Pair<String, String>>(); val sessions = CopyOnWriteArrayList<Session>()
        @Volatile var validity = 7L; @Volatile var nextUid = 1L; @Volatile var uidNext = true; @Volatile var mute = false; @Volatile var hook: ((Session, String, String) -> Boolean)? = null
        val server: ServerSocket = if (tls) ctx.serverSocketFactory.createServerSocket(0, 9, InetAddress.getByName("127.0.0.1")) else ServerSocket(0, 9, InetAddress.getByName("127.0.0.1"))
        init { Thread { runCatching { while (true) { val s = server.accept(); Session(s).also { sessions += it; Thread { runCatching { it.serve() }; runCatching { it.s.close() } }.apply { isDaemon = true; start() } } } } }.apply { isDaemon = true; start() } }

        fun add(head: String, structure: String = """("TEXT" "PLAIN" ("CHARSET" "utf-8") NIL NIL "8BIT" 4 1)""", parts: Map<String, ByteArray> = mapOf("1" to "ciao".toByteArray()), announce: Boolean = true) {
            box += Msg(nextUid++, head, structure, parts); if (announce) sessions.forEach { s -> if (s.idling) runCatching { s.say("* ${box.size} EXISTS") } }
        }
        fun plain(subject: String, from: String = "Mario <mario@x.it>") = add("From: $from\r\nTo: io@x.it\r\nSubject: $subject\r\n\r\n")

        inner class Session(@Volatile var s: Socket) {
            @Volatile var idling = false; var enc = tls; lateinit var ins: InputStream
            fun raw(b: ByteArray) = synchronized(this) { val o = s.getOutputStream(); if (slow) b.forEach { o.write(it.toInt()); o.flush() } else { o.write(b); o.flush() } }
            fun say(x: String) = raw((x + "\r\n").toByteArray())
            private fun line(): String? { val b = ByteArrayOutputStream(); while (true) { val c = ins.read(); if (c < 0) return null; if (c == 10) return b.toString("UTF-8").trimEnd('\r'); b.write(c) } }
            /** Argomenti di LOGIN ed EXAMINE: tra virgolette, letterali o semplici. */
            private fun args(first: String): List<String> {
                val out = ArrayList<String>(); var l = first; var i = 0
                while (i < l.length) when {
                    l[i] == ' ' -> i++
                    l[i] == '"' -> { val b = StringBuilder(); i++; while (l[i] != '"') { if (l[i] == '\\') i++; b.append(l[i++]) }; i++; out += b.toString() }
                    l[i] == '{' -> { val n = l.substring(i + 1).trimEnd('}').toInt(); say("+ pronto"); out += String(ins.readNBytes(n)); l = line()!!; i = 0 }
                    else -> { val e = l.indexOf(' ', i).let { if (it < 0) l.length else it }; out += l.substring(i, e); i = e }
                }
                return out
            }
            fun serve() {
                s.tcpNoDelay = true; ins = s.getInputStream().buffered(); say("* OK [CAPABILITY IMAP4rev1] finto {non letterale")
                while (true) {
                    val l = line() ?: return; seen += l; if (!enc) clear += l; val (tag, rest) = l.split(" ", limit = 2).let { it[0] to it.getOrElse(1) { "" } }
                    if (mute) continue
                    if (hook?.invoke(this, tag, rest) == true) continue
                    when {
                        rest == "CAPABILITY" -> { say("* CAPABILITY IMAP4rev1" + (if (!enc && offerStartTls) " STARTTLS LOGINDISABLED" else "") + if (idle) " IDLE" else ""); say("$tag OK") }
                        rest == "STARTTLS" -> { say(if (inject) "$tag OK\r\n* OK iniettato" else "$tag OK"); s = (ctx.socketFactory as SSLSocketFactory).createSocket(s, null, s.port, true).also { (it as SSLSocket).useClientMode = false; it.startHandshake() }; ins = s.getInputStream().buffered(); enc = true }
                        rest.startsWith("LOGIN") -> { val a = args(rest.drop(5)); logins += a[0] to a[1]; say("$tag $login") }
                        rest.startsWith("EXAMINE") -> { val f = args(rest.drop(7))[0]; if (f == "Manca") say("$tag NO [NONEXISTENT] non esiste") else { say("* FLAGS (\\Seen)"); say("* ${box.size} EXISTS"); say("* OK [UIDVALIDITY $validity] ok"); if (uidNext) say("* OK [UIDNEXT $nextUid] ok"); say("$tag OK [READ-ONLY] fatto") } }
                        rest.startsWith("LIST") -> { say("* LIST (\\HasNoChildren) \"/\" INBOX"); say("* LIST (\\Noselect) \"/\" \"[Gmail]\""); val n = "Citt&AOA- \"x\""; say("* LIST () \"/\" {${n.length}}\r\n$n"); say("$tag OK") }
                        rest.startsWith("UID SEARCH UID") -> { val from = rest.substringAfterLast(' ').substringBefore(':'); val last = box.lastOrNull()?.uid; val r = if (from == "*") listOfNotNull(last) else (box.map { it.uid }.filter { it >= from.toLong() } + listOfNotNull(last)).distinct(); say("* SEARCH" + r.joinToString("") { " $it" }); say("$tag OK") }
                        rest.startsWith("UID FETCH") -> fetch(tag, rest)
                        rest == "IDLE" -> { say("+ idling"); idling = true; val d = line() ?: return; seen += d; idling = false; if (!mute) say("$tag OK finito") }
                        rest == "LOGOUT" -> { say("* BYE ciao"); say("$tag OK"); return }
                        else -> say("$tag BAD $rest")
                    }
                }
            }
            private fun fetch(tag: String, rest: String) {
                val uid = rest.split(" ")[2].toLong(); val i = box.indexOfFirst { it.uid == uid }; say("* 1 FETCH (FLAGS (\\Seen) UID 999)")
                if (i >= 0) {
                    val m = box[i]; val sec = Regex("""BODY\.PEEK\[([^\]]*)]<0\.(\d+)>""").find(rest)!!.groupValues; val header = sec[1].startsWith("HEADER")
                    val d = (if (header) m.head.toByteArray() else m.parts[sec[1]] ?: ByteArray(0)).let { it.copyOf(minOf(it.size, sec[2].toInt())) }
                    raw(("* ${i + 1} FETCH (UID $uid" + (if ("INTERNALDATE" in rest) " INTERNALDATE \" 7-Dec-2026 10:20:30 +0000\"" else "") + (if ("BODYSTRUCTURE" in rest) " BODYSTRUCTURE ${m.structure}" else "") + " BODY[${sec[1]}]<0> {${d.size}}\r\n").toByteArray() + d + ")\r\n".toByteArray())
                }
                say("$tag OK")
            }
        }
        override fun close() { server.close(); sessions.forEach { runCatching { it.s.close() } } }
    }

    companion object {
        lateinit var ctx: SSLContext; lateinit var dir: File
        @BeforeClass @JvmStatic fun cert() {
            Lang.italian = true; dir = File.createTempFile("imap", "").apply { delete(); mkdirs() }; val f = File(dir, "k.p12")
            val p = ProcessBuilder(System.getProperty("java.home") + "/bin/keytool", "-genkeypair", "-alias", "a", "-keyalg", "EC", "-dname", "CN=localhost", "-ext", "san=dns:localhost", "-validity", "2", "-storetype", "PKCS12", "-keystore", f.path, "-storepass", "password").redirectErrorStream(true).start()
            val o = p.inputStream.bufferedReader().readText(); check(p.waitFor() == 0) { o }
            val ks = KeyStore.getInstance("PKCS12").apply { f.inputStream().use { load(it, "password".toCharArray()) } }
            ctx = SSLContext.getInstance("TLS").apply { init(KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply { init(ks, "password".toCharArray()) }.keyManagers, TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(ks) }.trustManagers, null) }
        }
        @AfterClass @JvmStatic fun clean() { dir.deleteRecursively() }
    }

    private fun con(f: Fake, host: String = "localhost", user: String = "io@x.it", pass: String = "segreta") = ImapConnection(ImapCfg(host, f.server.localPort, if (f.tls) "tls" else "starttls", user, pass), ctx.socketFactory, timeoutMs = 3000)
    private fun <T> on(f: Fake, user: String = "io@x.it", pass: String = "segreta", g: (ImapConnection) -> T): T = con(f, user = user, pass = pass).use { it.open(); g(it) }
    private inline fun <reified T : Throwable> fails(noinline g: () -> Unit): T = assertThrows(T::class.java, g)

    /** Un osservatore con la sua memoria su «disco», che sopravvive ai riavvii. */
    private inner class Run(val f: Fake, val mark: Array<ImapMark?> = arrayOf(null), idle: Boolean = true, folder: String = "INBOX") : AutoCloseable {
        val got = LinkedBlockingQueue<ImapMail>(); val logs = CopyOnWriteArrayList<String>(); val scope = CoroutineScope(Dispatchers.IO)
        val w = ImapWatcher({ con(f) }, "localhost", folder, idle, { mark[0] }, { mark[0] = it }, pauseMs = 1, deadMs = 1500, waitMs = { minOf(300L, 50L shl it) }, skipMs = 1500, log = { logs += it }) { got += it }
        init { scope.launch { w.run() } }
        fun next(s: Long = 8) = got.poll(s, TimeUnit.SECONDS)?.subject
        fun quiet(ms: Long = 400) = assertNull(got.poll(ms, TimeUnit.MILLISECONDS)?.subject)
        fun ready() = until { mark[0] != null && f.sessions.any { it.idling } }
        override fun close() { w.close(); scope.cancel() }
    }
    private fun until(f: () -> Boolean) { val end = System.nanoTime() + 8_000_000_000; while (!f()) { if (System.nanoTime() > end) throw AssertionError("condizione mai raggiunta"); Thread.sleep(10) } }

    // ---- accesso ----

    @Test fun credentialsAreQuotedOrLiteral() = Fake().use { f ->
        for ((u, p) in listOf("io@x.it" to "a\"b\\c d", "io" to "", "ìo@x.it" to "pàss\"wörd€", "io" to "riga\r\na1 LOGOUT")) { on(f, u, p) {}; assertEquals(u to p, f.logins.last()) }
        assertTrue(f.clear.isEmpty())
    }
    @Test fun startTlsNeverSendsCredentialsInClear() {
        Fake(tls = false).use { f -> on(f) { it.examine("INBOX") }; assertEquals(listOf("a1 CAPABILITY", "a2 STARTTLS"), f.clear.toList()); assertEquals("segreta", f.logins.single().second) }
        Fake(tls = false, offerStartTls = false).use { f -> val e = fails<ImapError> { on(f) {} }; assertTrue(e.message!!, "STARTTLS" in e.message!! && e.permanent); assertTrue(f.logins.isEmpty()) }
        Fake(tls = false, inject = true).use { f -> fails<IOException> { on(f) {} }; assertTrue(f.logins.isEmpty()) }
    }
    @Test fun certificateAndHostNameAreChecked() {
        Fake().use { f -> val e = fails<SSLException> { con(f, "127.0.0.1").use { it.open() } }; assertTrue("certificato" in imapReason(e, "h")); assertTrue(f.seen.isEmpty()) }
        Fake().use { f -> fails<SSLException> { ImapConnection(ImapCfg("localhost", f.server.localPort, "tls", "u", "p"), timeoutMs = 3000).use { it.open() } }; assertTrue(f.seen.isEmpty()) }
        Fake(tls = false).use { f -> fails<SSLException> { con(f, "127.0.0.1").use { it.open() } }; assertTrue(f.logins.isEmpty()) }
    }
    @Test fun refusedLoginHidesCredentials() {
        Fake(login = "NO [AUTHENTICATIONFAILED] credenziali errate").use { f -> val e = fails<ImapError> { on(f) {} }; assertTrue(e.permanent); assertTrue("credenziali errate" in e.message!! && "segreta" !in e.message!!) }
        Fake(login = "NO [UNAVAILABLE] riprova").use { f -> assertFalse(fails<ImapError> { on(f) {} }.permanent) }
    }
    @Test fun foldersAreListedAndEncoded() = Fake(slow = true).use { f ->
        on(f) { c -> assertEquals(listOf("INBOX", "Città \"x\""), c.folders()); c.examine("Città \"x\""); assertTrue(fails<ImapError> { c.examine("Manca") }.permanent) }
        assertTrue(f.seen.any { it.endsWith("EXAMINE \"Citt&AOA- \\\"x\\\"\"") })
        for (s in listOf("INBOX", "A&B", "日本語", "Posta 🎉 x", "&&", "è")) assertEquals(s, FolderName.decode(FolderName.encode(s))); assertEquals("&ZeVnLIqe-", FolderName.encode("日本語")); assertEquals("A&-B", FolderName.encode("A&B"))
    }

    // ---- messaggi ----

    @Test fun readsMultipartMailByteByByteWithoutTouchingAttachments() = Fake(slow = true).use { f ->
        f.add("From: =?utf-8?Q?Perch=C3=A9?= <a@b.it>\r\nTo: Io <io@x.it>,\r\n \"Tu, forse\" <tu@x.it>\r\nSubject: =?utf-8?B?UGVy?=\r\n =?utf-8?B?w7I=?= 5) {3}\r\n\r\n",
            """((("TEXT" "PLAIN" ("CHARSET" "iso-8859-1") NIL NIL "QUOTED-PRINTABLE" 9 1)("TEXT" "HTML" ("CHARSET" "utf-8") NIL NIL "7BIT" 9 1) "ALTERNATIVE" ("BOUNDARY" "x"))("APPLICATION" "PDF" ("NAME" "fattura.pdf") NIL NIL "BASE64" 99999 NIL ("ATTACHMENT" ("FILENAME" {11}""" + "\r\nfattura.pdf" + """))) "MIXED" ("BOUNDARY" "y"))""", mapOf("1.1" to "citt=E0 =\r\n) {5}\r\na1 OK".toByteArray(), "2" to ByteArray(10)))
        val m = on(f) { it.examine("INBOX"); it.mail(1)!! }
        assertEquals("a@b.it", m.from); assertEquals("Perché", m.fromName); assertEquals("io@x.it, tu@x.it", m.to); assertEquals("Però 5) {3}", m.subject); assertEquals("città ) {5}\na1 OK", m.text); assertEquals(listOf("fattura.pdf"), m.attachments)
        assertEquals("2026-12-07 11:20", mailVars(m, "INBOX", ZoneId.of("Europe/Rome"))["mail_date"])
        assertTrue("mai segnato come letto", f.seen.none { "SELECT" in it || "STORE" in it || "BODY[" in it }); assertTrue("allegato non richiesto", f.seen.none { "[2]" in it })
    }
    @Test fun emptyPlainTextFallsBackToHtmlAndSizesAreLimited() = Fake().use { f ->
        f.add("Subject: a\r\n\r\n", """(("TEXT" "PLAIN" NIL NIL NIL "7BIT" 2 1)("TEXT" "HTML" NIL NIL NIL "7BIT" 9 1) "ALTERNATIVE")""", mapOf("1" to " \r\n".toByteArray(), "2" to "<p>uno</p><p>due &egrave;</p>".toByteArray()))
        f.add("Subject: b\r\n\r\n", parts = mapOf("1" to "è".repeat(200_000).toByteArray()))
        on(f) { c -> c.examine("INBOX"); assertEquals("uno\n\ndue è", c.mail(1)!!.text.replace(Regex("\n+"), "\n\n")); val t = c.mail(2)!!.text; assertEquals(MailText.MAX_TEXT, t.length); assertTrue(t.all { it == 'è' }); assertNull(c.mail(77)) }
    }
    @Test fun hostileServersCannotExhaustMemory() {
        fun answer(x: String) = Fake().use { f -> f.hook = { s, _, r -> if (r.startsWith("UID SEARCH")) { s.say(x); true } else false }; on(f) { it.examine("INBOX"); fails<IOException> { it.newUids(0) } } }
        answer("* SEARCH {4000000000}"); answer("* SEARCH {99999999999999999999}"); answer("* X " + "(".repeat(5000)); answer("* X (1 \"a"); answer("a999 OK"); answer("* BYE basta"); answer("* X " + "a".repeat(4_100_000))
    }

    // ---- sorveglianza ----

    @Test fun oldMailIsIgnoredAndNewMailArrivesThroughIdle() = Fake().use { f ->
        f.plain("vecchio"); Run(f).use { r -> r.ready(); r.quiet(); f.plain("uno"); assertEquals("uno", r.next()); until { f.sessions.last().idling }; f.plain("due"); f.plain("tre"); assertEquals("due", r.next()); assertEquals("tre", r.next()); r.quiet(); assertEquals(1, f.sessions.size); assertEquals(ImapMark(7, 4), r.mark[0]) }
    }
    @Test fun mailArrivedWhileAwayIsNotLostNorRepeated() = Fake().use { f ->
        f.plain("vecchio"); val mark = arrayOf<ImapMark?>(null); Run(f, mark).use { it.ready() }
        f.plain("durante"); Run(f, mark).use { r -> assertEquals("durante", r.next()); until { f.sessions.last().idling }; r.quiet()
            f.sessions.last().s.close(); f.plain("caduta"); assertEquals("caduta", r.next()); r.quiet() }
        Run(f, mark).use { r -> until { f.sessions.last().idling }; r.quiet() }
    }
    @Test fun renumberedFolderStartsAgainFromNow() = Fake().use { f ->
        repeat(3) { f.plain("v$it") }; val mark = arrayOf<ImapMark?>(ImapMark(6, 1)); Run(f, mark).use { r -> r.ready(); r.quiet(); assertEquals(ImapMark(7, 3), mark[0]); assertTrue(r.logs.any { "rinumerato" in it }); f.plain("nuovo"); assertEquals("nuovo", r.next()) }
        mark[0] = ImapMark(7, 900); Run(f, mark).use { r -> until { mark[0]!!.last == 4L }; until { f.sessions.last().idling }; f.plain("dopo"); assertEquals("dopo", r.next()) }
    }
    @Test fun worksWithoutUidNext() = Fake().use { f -> f.uidNext = false; f.plain("a"); f.plain("b"); Run(f).use { r -> r.ready(); assertEquals(ImapMark(7, 2), r.mark[0]); f.plain("c"); assertEquals("c", r.next()) } }
    @Test fun pollingConnectsOnlyWhenAsked() {
        for (idle in listOf(true, false)) Fake(idle = !idle).use { f -> Run(f, idle = idle).use { r ->
            until { f.seen.any { "LOGOUT" in it } }; f.plain("x"); r.quiet(); assertEquals(1, f.sessions.size)
            runBlocking { withTimeout(8000) { r.w.tick() } }; assertEquals("x", r.next(1)); assertEquals(2, f.sessions.size); assertTrue(f.seen.none { it.endsWith(" IDLE") })
        } }
    }
    @Test fun tickRenewsIdleAndFindsUnannouncedMail() = Fake().use { f ->
        Run(f).use { r -> r.ready(); f.add("Subject: zitto\r\n\r\n", announce = false); r.quiet(); runBlocking { withTimeout(8000) { r.w.tick() } }; assertEquals("zitto", r.next(1)); assertEquals(1, f.sessions.size); assertTrue("DONE" in f.seen) }
    }
    @Test fun deadConnectionIsReplaced() = Fake().use { f ->
        Run(f).use { r -> r.ready(); f.mute = true; f.add("Subject: perso\r\n\r\n", announce = false)
            val t = Thread { runBlocking { r.w.tick() } }.apply { start() }; until { "DONE" in f.seen }; f.mute = false; assertEquals("perso", r.next(30)); t.join(5000); assertTrue(f.sessions.size >= 2) }
    }
    @Test fun unreadableMailDoesNotBlockTheNext() = Fake().use { f ->
        Run(f).use { r -> r.ready()
            f.hook = { s, tag, x -> if (x.startsWith("UID FETCH 1 ")) { s.say("$tag NO rovinato"); true } else false }
            f.add("Subject: a\r\n\r\n"); f.add("Subject: storta\r\n\r\n", "((((", announce = false); f.plain("buona")
            assertEquals("storta", r.next(40)); assertEquals("buona", r.next(20)); assertTrue(r.logs.any { "saltato" in it }); assertEquals(3L, r.mark[0]!!.last) }
    }
    @Test fun busyServerDoesNotLoseMail() = Fake().use { f ->
        Run(f).use { r -> r.ready(); var n = 0; f.hook = { s, tag, x -> if (x.startsWith("UID FETCH") && n++ < 8) { s.say(if (n % 2 == 0) "$tag NO [UNAVAILABLE] occupato" else "* BYE riavvio"); true } else false }; f.plain("salva"); assertEquals("salva", r.next()); r.quiet() }
    }
    @Test fun shortRefusalsDoNotLoseMail() = Fake().use { f ->
        // Rifiuti senza codice o per limiti superati, più di tre di fila ma per poco tempo.
        Run(f).use { r -> r.ready(); var n = 0; var k = 0; f.hook = { s, tag, x -> if (x.startsWith("UID FETCH") && n++ < 4 || x.startsWith("EXAMINE") && n > 0 && k++ < 2) { s.say("$tag NO " + if (n % 2 == 0) "[OVERQUOTA] troppo traffico" else "Server Unavailable. 15"); true } else false }
            f.plain("salva"); assertEquals("salva", r.next()); assertTrue(r.logs.none { "saltato" in it }) }
    }
    @Test fun wrongPasswordIsNotRepeated() = Fake(login = "NO [AUTHENTICATIONFAILED] no").use { f ->
        Run(f).use { r -> until { r.logs.isNotEmpty() }; repeat(3) { runBlocking { withTimeout(3000) { r.w.tick() } } }; Thread.sleep(300); assertEquals(1, f.logins.size); assertTrue(r.logs.none { "segreta" in it }) }
    }
    @Test fun floodIsLimited() = Fake().use { f ->
        val mark = arrayOf<ImapMark?>(ImapMark(7, 0)); repeat(260) { f.plain("m$it") }
        Run(f, mark).use { r -> assertEquals("m60", r.next()); until { mark[0]!!.last == 260L }; until { r.got.size == 199 }; assertTrue(r.logs.any { "260" in it }) }
    }

    // ---- trigger ----

    @Test fun triggerFilters() {
        if (Registry.get(Kind.TRIGGER, "email_received") == null) mailTriggers()
        val d = Registry.get(Kind.TRIGGER, "email_received")!!; val v = mapOf("mail_folder" to "INBOX", "mail_from" to "ladro@y.it", "mail_from_name" to "capo@x.it", "mail_subject" to "Fattura 12", "mail_text" to "in allegato", "mail_attachments" to "f.pdf")
        fun hit(vararg p: Pair<String, String>) = Event(d.type, v).let { e -> d.match!!(Args(Node(d.type, mapOf(*p)), d, Scope(Macro(), e)), e) }
        assertTrue(hit()); assertTrue(hit("folder" to " inbox ")); assertFalse(hit("folder" to "Lavoro")); assertTrue(hit("subject" to "fattura", "subject_mode" to "starts", "text" to "ALLEGATO", "attach" to "yes")); assertFalse(hit("attach" to "no")); assertFalse(hit("text" to "allegato", "mode" to "excludes"))
        assertFalse("il nome non può imitare un indirizzo", hit("from" to "capo@x.it")); assertTrue(hit("from" to "ladro@y.it", "from_mode" to "equals")); assertTrue(hit("from" to "capo")); assertFalse(hit("from" to "capo", "from_mode" to "excludes"))
        assertTrue(isSecretKey("imap_pass")); assertFalse("segreta" in ImapCfg("h", 1, "tls", "u", "segreta").toString())
    }

    // ---- testo ----

    @Test fun headerWords() {
        fun w(s: String) = MailText.words(String(s.toByteArray(), Charsets.ISO_8859_1))
        assertEquals("a b", w("=?utf-8?q?a?= b")); assertEquals("ab", w("=?utf-8?q?a?=  =?iso-8859-1?q?b?=")); assertEquals("€", w("=?utf-8?B?4oI=?= =?utf-8?B?rA==?=")); assertEquals("a_b c", w("=?UTF-8*it?Q?a=5Fb_c?=")); assertEquals("però", w("però")); assertEquals("“x”", w("=?windows-1252?Q?=93x=94?="))
        assertEquals("=?boh", w("=?boh")); assertEquals("a X: y", w("=?utf-8?q?a=0D=0AX:_y?=")); assertEquals("日本", w("=?ISO-2022-JP?B?GyRCRnxLXBsoQg==?=")); assertEquals("è", w("=?charset-inventato?q?=C3=A8?="))
        val h = MailText.headers("From: a@b\r\nSubject: uno\r\n\tdue\r\nfrom: falso@x\r\nrotta\r\n\r\nSubject: corpo".toByteArray()); assertEquals("a@b", h["from"]); assertEquals("uno due", h["subject"])
    }
    @Test fun addressesCannotBeForgedByNames() {
        assertEquals(listOf("capo@x.it <capo@x.it>" to "ladro@y.it"), MailText.addresses("=?utf-8?q?capo=40x.it_=3Ccapo=40x.it=3E?= <ladro@y.it>")); assertEquals("ladro@y.it", MailText.addresses("\"capo@x.it\\\" <capo@x.it>, \" <ladro@y.it>").single().second)
        assertEquals(listOf("" to "a@b", "Bo" to "c@d"), MailText.addresses("a@b, c@d (Bo)")); assertEquals(listOf("" to "a@b", "" to "c@d"), MailText.addresses("Amici: a@b, c@d;")); assertTrue(MailText.addresses("undisclosed-recipients:;").isEmpty())
        for (s in listOf("", "<", "\"", "(", "<<>>", ",,,", "a\\")) MailText.addresses(s)
    }
    @Test fun bodiesAndCharsets() {
        fun b(s: ByteArray, enc: String, cs: String = "", cut: Boolean = false) = MailText.body(s, enc, cs, cut)
        assertEquals("a=b c=zz", b("a=3Db =  \r\nc=zz=".toByteArray(), "Quoted-Printable")); assertEquals("ciao", b("Y2 lh\r\nbw=".toByteArray(), "BASE64")); assertEquals("ciao", b("Y2lhb29".toByteArray(), "base64").take(4)); assertEquals("però", b("però".toByteArray(Charsets.ISO_8859_1), "8bit")); assertEquals("a", b("aè".toByteArray().copyOf(2), "8bit", "utf-8", true)); assertEquals("a", b("aè".toByteArray().copyOf(2), "8bit", "", true))
    }
    @Test fun htmlToText() {
        assertEquals("Ciao & <b> € è\nriga due\nA B", MailText.html("<html><head><title>no</title><style>p{a>b}</style></head><body><!-- via --><p>Ciao   &amp;\r\n&lt;b&gt; &euro; &#232;</p><div>riga<br/></div>".replace("riga<br/>", "riga due") + "<script>alert('x')</script><table><tr><td>A</td><td>B</td></tr></table></body>"))
        assertEquals("1 < 2 && 3 &boh; x", MailText.html("1 < 2 && 3 &boh; x")); assertEquals("a", MailText.html("a<script>b")); assertEquals("a<b", MailText.html("a<b")); assertEquals("", MailText.html("&#xD800;&#0;"))
        // Contenuti ostili: il tempo deve restare lineare.
        val t = System.nanoTime(); for (s in listOf("<", "&", "<!--", "<style>", "<svg>", "<a \"", "&#", "</", "<br>", "\n", "=?a?b?")) { val x = s.repeat(300_000 / s.length); MailText.html(x); MailText.words(x.take(32_768)); MailText.addresses(x.take(32_768)) }; assertTrue((System.nanoTime() - t) / 1_000_000 < 5000)
    }
    @Test fun attachmentNames() {
        fun l(vararg x: Any?) = listOf(*x)
        val text = l("text", "plain", null, null, null, "7bit", "1", "1")
        fun leaf(t: String, s: String, name: List<Any?>?, disp: List<Any?>?, id: String? = null) = l(t, s, name, id, null, "base64", "9", null, disp)
        val m = MailText.structure(l(l(l("text", "html", null, null, null, "7bit", "1", "1"), leaf("image", "png", l("name", "logo.png"), l("inline", null), "<1>"), "related"), leaf("image", "jpeg", null, l("attachment", l("filename*0*", "utf-8''fo%C3%A8", "filename*1", " 1.jpg"))), leaf("application", "pgp-signature", l("name", "s.asc"), l("attachment", null)), leaf("application", "zip", l("name", "=?utf-8?q?=C3=A8.zip?="), null), leaf("application", "pdf", null, l("attachment", null)), l("message", "rfc822", null, null, null, "7bit", "9", null, text, "1", null, null), "mixed"))!!
        assertEquals(listOf("foè 1.jpg", "è.zip", "application/pdf", "message/rfc822"), MailText.attachments(m)); assertEquals(listOf("1.1"), MailText.bodies(m).map { it.section })
        assertEquals("a/b c", MailText.fileName(mapOf("filename*" to "UTF-8''a%2Fb%0Ac"), "filename")); var deep: Any? = text; repeat(200) { deep = l(deep, "mixed") }; MailText.structure(deep); assertNull(MailText.structure("x")); assertNull(MailText.structure(emptyList<Any>()))
    }
    @Test fun fuzzNeverCrashes() {
        val r = Random(3); val seed = "=?utf-8?Q?a=C3=A8?= \"x\\\" <a@b>, (c) <p>&egrave;<style>&#x41;</style>=\r\n&AOA-".toByteArray()
        repeat(5000) { val b = seed.copyOf(); repeat(r.nextInt(1, 8)) { b[r.nextInt(b.size)] = r.nextInt(256).toByte() }; val s = String(b, Charsets.ISO_8859_1); MailText.words(s); MailText.addresses(s); MailText.html(s); MailText.headers(b); MailText.body(b, "base64", s.take(9), true); MailText.body(b, "quoted-printable", "", true); FolderName.decode(s); MailText.fileName(mapOf("n*0*" to s, "n*1*" to s), "n") }
    }
}
