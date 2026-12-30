package org.autodroid.app

import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.KeyStore
import java.time.ZonedDateTime
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import javax.net.ssl.*
import org.autodroid.app.engine.*
import org.junit.AfterClass
import org.junit.Assert.*
import org.junit.BeforeClass
import org.junit.Test

class SmtpTest {
    /** Server SMTP finto con certificato autofirmato valido solo per "localhost". */
    private class Fake(val tls: Boolean, val caps: List<String> = listOf("AUTH PLAIN LOGIN"), val offerStartTls: Boolean = true, val rejectRcpt: String? = null, val authOk: Boolean = true, val inject: Boolean = false) : AutoCloseable {
        val seen = CopyOnWriteArrayList<String>(); val clear = CopyOnWriteArrayList<String>(); @Volatile var data = ""
        val server: ServerSocket = if (tls) ctx.serverSocketFactory.createServerSocket(0, 5, InetAddress.getByName("127.0.0.1")) else ServerSocket(0, 5, InetAddress.getByName("127.0.0.1"))
        val port get() = server.localPort
        private val t = Thread { runCatching { while (true) server.accept().use { runCatching { serve(it) } } } }.apply { isDaemon = true; start() }
        private fun serve(s0: Socket) {
            var s = s0; var enc = tls; var r = s.getInputStream().bufferedReader(); fun say(x: String) { s.getOutputStream().write((x + "\r\n").toByteArray()); s.getOutputStream().flush() }
            say("220 finto ESMTP")
            while (true) {
                val l = r.readLine() ?: return; seen += l; if (!enc) clear += l
                when {
                    l.startsWith("EHLO") -> { val c = listOf("localhost") + (if (!enc && offerStartTls) listOf("STARTTLS") else emptyList()) + (if (enc) caps else emptyList()) + "8BITMIME"; c.forEachIndexed { i, x -> say("250" + (if (i < c.size - 1) "-" else " ") + x) } }
                    l == "STARTTLS" -> { say(if (inject) "220 ok\r\n250 iniettato" else "220 ok"); s = (ctx.socketFactory as SSLSocketFactory).createSocket(s, null, s.port, true).also { (it as SSLSocket).useClientMode = false; it.startHandshake() }; r = s.getInputStream().bufferedReader(); enc = true }
                    l.startsWith("AUTH PLAIN") -> say(if (authOk) "235 ok" else "535 5.7.8 no")
                    l == "AUTH LOGIN" -> { say("334 VXNlcg=="); seen += r.readLine(); say("334 UGFzcw=="); seen += r.readLine(); say("235 ok") }
                    l.startsWith("RCPT") -> say(if (rejectRcpt != null && rejectRcpt in l) "550 sconosciuto" else "250 ok")
                    l == "DATA" -> { say("354 vai"); val b = StringBuilder(); while (true) { val d = r.readLine(); if (d == ".") break; b.append(if (d.startsWith("..")) d.drop(1) else d).append("\r\n") }; data = b.toString(); say("250 preso") }
                    l == "QUIT" -> { say("221 ciao"); return }
                    else -> say("250 ok")
                }
            }
        }
        override fun close() { server.close(); t.interrupt() }
    }

    companion object {
        lateinit var ctx: SSLContext; lateinit var dir: File
        @BeforeClass @JvmStatic fun cert() {
            dir = File.createTempFile("smtp", "").apply { delete(); mkdirs() }; val f = File(dir, "k.p12")
            val p = ProcessBuilder(System.getProperty("java.home") + "/bin/keytool", "-genkeypair", "-alias", "a", "-keyalg", "EC", "-dname", "CN=localhost", "-ext", "san=dns:localhost", "-validity", "2", "-storetype", "PKCS12", "-keystore", f.path, "-storepass", "password").redirectErrorStream(true).start()
            val o = p.inputStream.bufferedReader().readText(); check(p.waitFor() == 0) { o }
            val ks = KeyStore.getInstance("PKCS12").apply { f.inputStream().use { load(it, "password".toCharArray()) } }
            ctx = SSLContext.getInstance("TLS").apply { init(KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply { init(ks, "password".toCharArray()) }.keyManagers, TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(ks) }.trustManagers, null) }
        }
        @AfterClass @JvmStatic fun clean() { dir.deleteRecursively() }
    }

    private fun client(f: Fake, host: String = "localhost", sec: String = if (f.tls) "tls" else "starttls", user: String = "io@x.it", pass: String = "sègreta") = SmtpClient(SmtpConfig(host, f.port, sec, user, pass, "Enrico Ü <io@x.it>"), ctx.socketFactory, timeoutMs = 4000)
    private val mail = Mail(listOf("a@b.it"), "Però €", "ciao\n.punto\n..due", cc = listOf("c@b.it"), bcc = listOf("segreto@b.it"))
    private fun b64(s: String) = Base64.getEncoder().encodeToString(s.toByteArray())
    private fun decodeWords(h: String) = Regex("""=\?UTF-8\?B\?(.*?)\?=(\r\n )?""").replace(h) { String(Base64.getDecoder().decode(it.groupValues[1])) }

    @Test fun implicitTls() = Fake(true).use { f ->
        client(f).send(mail)
        assertTrue(f.seen.contains("AUTH PLAIN " + b64("\u0000io@x.it\u0000sègreta"))); assertTrue("MAIL FROM:<io@x.it>" in f.seen)
        assertEquals(3, f.seen.count { it.startsWith("RCPT") }); assertFalse("Il Ccn non deve comparire", "segreto@b.it" in f.data)
        assertTrue("Cc: <c@b.it>" in f.data); assertEquals("Però €", decodeWords(f.data.substringAfter("Subject: ").substringBefore("\r\nMIME")))
        assertEquals("ciao\r\n.punto\r\n..due", String(Base64.getMimeDecoder().decode(f.data.substringAfter("\r\n\r\n")))); assertTrue(f.clear.isEmpty())
    }
    @Test fun startTlsNeverSendsCredentialsInClear() = Fake(false, listOf("AUTH LOGIN")).use { f ->
        client(f).send(mail); assertEquals(listOf("EHLO [127.0.0.1]", "STARTTLS"), f.clear.toList()); assertTrue(b64("sègreta") in f.seen); assertTrue(f.data.isNotEmpty())
    }
    @Test fun refusesWithoutStartTls() = Fake(false, offerStartTls = false).use { f ->
        val e = assertThrows(SmtpError::class.java) { client(f).send(mail) }; assertTrue(e.message!!, "STARTTLS" in e.message!!); assertEquals(1, f.seen.size)
    }
    @Test fun refusesInjectedPlaintext() = Fake(false, inject = true).use { f -> assertThrows(SmtpError::class.java) { client(f).send(mail) }; assertTrue(f.seen.none { it.startsWith("AUTH") || it.startsWith("MAIL") }) }
    @Test fun wrongHostNameIsRejected() = Fake(true).use { f -> val e = assertThrows(SmtpError::class.java) { client(f, "127.0.0.1").send(mail) }; assertTrue(e.message!!, "certificato" in e.message!!); assertTrue(f.seen.isEmpty()) }
    @Test fun wrongHostNameIsRejectedOnStartTls() = Fake(false).use { f -> assertThrows(SmtpError::class.java) { client(f, "127.0.0.1").send(mail) }; assertTrue(f.seen.none { it.startsWith("AUTH") }) }
    @Test fun untrustedCertificateIsRejected() = Fake(true).use { f -> assertThrows(SmtpError::class.java) { SmtpClient(SmtpConfig("localhost", f.port, "tls", "u", "p", "a@b.it"), timeoutMs = 4000).send(mail) }; assertTrue(f.seen.isEmpty()) }
    @Test fun badPasswordMessageHidesCredentials() = Fake(true, authOk = false).use { f -> val e = assertThrows(SmtpError::class.java) { client(f).send(mail) }; assertTrue("535" in e.message!!); assertFalse(b64("sègreta") in e.message!! || "sègreta" in e.message!!) }
    @Test fun rejectedRecipient() = Fake(true, rejectRcpt = "c@b.it").use { f -> val e = assertThrows(SmtpError::class.java) { client(f).send(mail) }; assertTrue("c@b.it" in e.message!!); assertEquals("", f.data) }
    @Test fun attachmentArrivesIntact() = Fake(true).use { f ->
        val d = ByteArray(5000) { (it * 7).toByte() }; client(f).send(Mail(listOf("Mario Rossi <a@b.it>"), "x", "corpo", attachment = Attachment("foto è\r\nX: y.jpg", "image/jpeg", d)))
        val b = Regex("boundary=\"(.*?)\"").find(f.data)!!.groupValues[1]; val part = f.data.split("--$b")[2]
        assertArrayEquals(d, Base64.getMimeDecoder().decode(part.substringAfter("\r\n\r\n").trim())); assertTrue("filename*=UTF-8''foto%20%C3%A8%20X%3A%20y.jpg" in part); assertTrue(f.data.trimEnd().endsWith("--$b--"))
    }
    @Test fun headersCannotBeInjected() {
        val s = Mime.build(Address("Io\r\nBcc: x@y.z", "io@x.it"), Mail(listOf("a@b.it"), "Ciao\r\nBcc: altro@z.it\n\nCorpo falso", "t"), ZonedDateTime.parse("2026-12-29T10:00:00+01:00"))
        val head = s.substringBefore("\r\n\r\n"); assertTrue(head.lines().none { it.startsWith("Bcc") || it.startsWith("Corpo") }); assertTrue("Date: Tue, 29 Dec 2026 10:00:00 +0100" in head)
        for (bad in listOf("a@b.it\r\nRCPT TO:<x@y.z>", "a@b.it> <c@d.e", "senza chiocciola", "a b@c.it", "")) assertThrows(bad, SmtpError::class.java) { Address.parse(bad) }
        assertEquals("a@xn--perch-fsa.it", Address.parse("a@perché.it").mail)
    }
    @Test fun longSubjectsFoldWithoutBreakingCharacters() {
        val t = "Promemoria: città 🎉 ".repeat(12).trim(); val h = Mime.word(t); assertTrue(h.split("\r\n ").all { it.length <= 75 }); assertEquals(t, decodeWords(h)); assertFalse('\uFFFD' in decodeWords(h))
    }
    @Test fun dotStuffing() { assertEquals("a\r\n..\r\n..b\r\n", Mime.dotStuff("a\n.\n.b")); assertEquals("a\r\n", Mime.dotStuff("a\r\n")) }
}
