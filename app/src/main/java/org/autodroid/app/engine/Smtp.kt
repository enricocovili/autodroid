package org.autodroid.app.engine

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.IDN
import java.net.InetSocketAddress
import java.net.Socket
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Base64
import java.util.Locale
import java.util.UUID
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

// Nessun import Android: provato in JVM contro un server finto.

class SmtpError(m: String, cause: Throwable? = null) : Exception(m, cause)
/** [security]: "tls" (TLS implicito) oppure "starttls". Non esiste una modalità in chiaro. */
class SmtpConfig(val host: String, val port: Int, val security: String, val user: String, val pass: String, val from: String)
class Attachment(val name: String, val mime: String, val data: ByteArray)
class Mail(val to: List<String>, val subject: String, val body: String, val cc: List<String> = emptyList(), val bcc: List<String> = emptyList(), val html: Boolean = false, val attachment: Attachment? = null)

/** Indirizzo "Nome <a@b.it>" oppure "a@b.it". */
class Address(val name: String, val mail: String) {
    fun header() = if (name.isEmpty()) "<$mail>" else "${Mime.word(name)} <$mail>"
    companion object {
        // Controllo a mano: le regex di Android (ICU) e quelle della JVM trattano diversamente alcuni simboli.
        private fun ascii(c: Char) = c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9'
        private fun valid(m: String): Boolean { val at = m.lastIndexOf('@'); return at > 0 && m.take(at).all { ascii(it) || it in ".!#$%&'*+/=?^_`{|}~-" } && m.substring(at + 1).split('.').all { l -> l.isNotEmpty() && l.all { ascii(it) || it == '-' } } }
        fun parse(s: String): Address {
            val t = s.trim(); val m = Regex("""(.*)<([^<>]*)>""").matchEntire(t)
            val name = m?.groupValues?.get(1)?.trim()?.trim('"').orEmpty(); val raw = (m?.groupValues?.get(2) ?: t).trim()
            val at = raw.lastIndexOf('@')
            val mail = if (at < 0) raw else raw.take(at) + "@" + runCatching { IDN.toASCII(raw.substring(at + 1)) }.getOrDefault("?")
            if (!valid(mail)) throw SmtpError("Indirizzo email non valido: ${Mime.clean(raw).take(80)}")
            return Address(name, mail)
        }
        fun list(s: String) = s.split(',', ';', '\n').map { it.trim() }.filter { it.isNotEmpty() }
    }
}

object Mime {
    private val b64 = Base64.getEncoder()
    private val body64 = Base64.getMimeEncoder(76, "\r\n".toByteArray())
    /** Un'intestazione non può contenere a capo o caratteri di controllo: è la difesa dall'iniezione. */
    fun clean(s: String) = s.replace(Regex("""[\r\n\t]+"""), " ").filter { it.code >= 32 && it.code != 127 }.trim()

    /** Testo di intestazione: ASCII semplice com'è, altrimenti encoded-word RFC 2047 senza spezzare caratteri. */
    fun word(s0: String): String {
        val s = clean(s0)
        if (s.length <= 60 && s.all { it in ' '..'~' && it !in "\"\\()<>[]:;@,=?" }) return s
        val out = ArrayList<String>(); val cur = ByteArrayOutputStream(); var i = 0
        while (i < s.length) {
            val cp = s.codePointAt(i); val b = String(Character.toChars(cp)).toByteArray()
            if (cur.size() + b.size > 42) { out += b64.encodeToString(cur.toByteArray()); cur.reset() }
            cur.write(b); i += Character.charCount(cp)
        }
        out += b64.encodeToString(cur.toByteArray())
        return out.joinToString("\r\n ") { "=?UTF-8?B?$it?=" }
    }
    private fun subject(s: String) = clean(s).let { if (it.length <= 60 && it.all { c -> c in ' '..'~' } && "=?" !in it) it else word(it) }

    fun build(from: Address, m: Mail, date: ZonedDateTime = ZonedDateTime.now(), id: String = UUID.randomUUID().toString()): String {
        val h = ArrayList<String>()
        h += "Date: " + date.format(DateTimeFormatter.ofPattern("EEE, d MMM yyyy HH:mm:ss Z", Locale.ENGLISH))
        h += "From: " + from.header()
        h += "Message-ID: <$id@${from.mail.substringAfter('@')}>"
        if (m.to.isNotEmpty()) h += "To: " + m.to.joinToString(",\r\n ") { Address.parse(it).header() }
        if (m.cc.isNotEmpty()) h += "Cc: " + m.cc.joinToString(",\r\n ") { Address.parse(it).header() }
        h += "Subject: " + subject(m.subject); h += "MIME-Version: 1.0"
        val textHead = "Content-Type: text/${if (m.html) "html" else "plain"}; charset=UTF-8\r\nContent-Transfer-Encoding: base64"
        val text = body64.encodeToString(m.body.replace("\r\n", "\n").replace("\n", "\r\n").toByteArray())
        val a = m.attachment ?: return h.joinToString("\r\n") + "\r\n$textHead\r\n\r\n$text\r\n"
        val bound = "=_autodroid_$id"
        val n = clean(a.name).ifEmpty { "file" }; val ascii = n.map { if (it in ' '..'~' && it !in "\"\\;") it else '_' }.joinToString("")
        val mime = a.mime.takeIf { Regex("""[\w.+-]+/[\w.+-]+""").matches(it) } ?: "application/octet-stream"
        val star = java.net.URLEncoder.encode(n, "UTF-8").replace("+", "%20").replace("*", "%2A")
        return h.joinToString("\r\n") + "\r\nContent-Type: multipart/mixed; boundary=\"$bound\"\r\n\r\n--$bound\r\n$textHead\r\n\r\n$text\r\n" +
            "--$bound\r\nContent-Type: $mime\r\nContent-Transfer-Encoding: base64\r\nContent-Disposition: attachment; filename=\"$ascii\";\r\n filename*=UTF-8''$star\r\n\r\n${body64.encodeToString(a.data)}\r\n--$bound--\r\n"
    }

    /** RFC 5321 §4.5.2: raddoppia il punto a inizio riga; ogni a capo diventa CRLF e il testo termina con CRLF. */
    fun dotStuff(s: String): String = s.replace("\r\n", "\n").replace('\r', '\n').removeSuffix("\n").split("\n").joinToString("\r\n", postfix = "\r\n") { if (it.startsWith(".")) ".$it" else it }
}

class SmtpClient(private val c: SmtpConfig, private val ssl: SSLSocketFactory = SSLSocketFactory.getDefault() as SSLSocketFactory, private val verifier: HostnameVerifier? = null, private val timeoutMs: Int = 30_000) {
    private lateinit var sock: Socket
    private lateinit var ins: InputStream
    private lateinit var out: OutputStream

    private class Reply(val code: Int, val lines: List<String>) { val text get() = Mime.clean(lines.joinToString(" ")).take(300) }

    private fun line(): String {
        val b = ByteArrayOutputStream()
        while (true) {
            val x = ins.read(); if (x < 0) throw SmtpError("Il server ha chiuso la connessione")
            if (x == '\n'.code) return b.toString("UTF-8").trimEnd('\r')
            if (b.size() > 4000) throw SmtpError("Risposta del server troppo lunga"); b.write(x)
        }
    }
    private fun reply(): Reply {
        val l = ArrayList<String>()
        while (true) {
            val s = line(); val code = s.take(3).toIntOrNull() ?: throw SmtpError("Risposta non SMTP dal server")
            l += s.drop(4); if (s.getOrNull(3) != '-') return Reply(code, l)
            if (l.size > 100) throw SmtpError("Risposta del server troppo lunga")
        }
    }
    private fun raw(s: String) { out.write((s + "\r\n").toByteArray()); out.flush() }
    /** [what] descrive il passo negli errori: i comandi con credenziali non vengono mai riportati. */
    private fun cmd(s: String, want: Int, what: String): Reply {
        require('\r' !in s && '\n' !in s) { "CRLF in un comando SMTP" }
        raw(s); return expect(want, what)
    }
    private fun expect(want: Int, what: String): Reply = reply().also { if (it.code / 100 != want) throw SmtpError("$what: ${it.code} ${it.text}") }

    private fun attach(s: Socket) { sock = s; ins = s.getInputStream().buffered(); out = s.getOutputStream().buffered() }
    private fun tls(plain: Socket): SSLSocket {
        val s = ssl.createSocket(plain, c.host, c.port, true) as SSLSocket
        s.useClientMode = true
        s.sslParameters = s.sslParameters.apply { endpointIdentificationAlgorithm = "HTTPS" }
        s.enabledProtocols = s.supportedProtocols.filter { it == "TLSv1.2" || it == "TLSv1.3" }.toTypedArray()
        s.startHandshake()
        if (verifier != null && !verifier.verify(c.host, s.session)) throw SmtpError("Il certificato del server non corrisponde a ${c.host}")
        return s
    }

    fun send(m: Mail) {
        val from = Address.parse(c.from.ifBlank { c.user })
        val rcpt = (m.to + m.cc + m.bcc).map { Address.parse(it).mail }.distinct()
        if (rcpt.isEmpty()) throw SmtpError("Nessun destinatario")
        val data = Mime.dotStuff(Mime.build(from, m))
        val plain = Socket()
        try {
            plain.connect(InetSocketAddress(c.host, c.port), timeoutMs); plain.soTimeout = timeoutMs
            attach(if (c.security == "tls") tls(plain) else plain)
            expect(2, "Connessione rifiutata")
            // Un nome fisso evita di rivelare l'indirizzo locale.
            var caps = cmd("EHLO [127.0.0.1]", 2, "EHLO").lines
            if (c.security != "tls") {
                if (caps.none { it.trim().equals("STARTTLS", true) }) throw SmtpError("Il server non offre STARTTLS: invio annullato, le credenziali non viaggiano mai in chiaro")
                cmd("STARTTLS", 2, "STARTTLS")
                if (ins.available() > 0) throw SmtpError("Dati inattesi prima della cifratura: connessione interrotta")
                attach(tls(plain)); caps = cmd("EHLO [127.0.0.1]", 2, "EHLO").lines
            }
            if (c.user.isNotEmpty()) auth(caps)
            cmd("MAIL FROM:<${from.mail}>", 2, "Mittente rifiutato")
            for (r in rcpt) cmd("RCPT TO:<$r>", 2, "Destinatario rifiutato ($r)")
            cmd("DATA", 3, "DATA")
            out.write(data.toByteArray()); raw("."); expect(2, "Messaggio rifiutato")
            runCatching { cmd("QUIT", 2, "QUIT") }
        } catch (e: SmtpError) { throw e
        } catch (e: javax.net.ssl.SSLException) { throw SmtpError("Connessione sicura non riuscita (certificato o porta errati): ${e.message}", e)
        } catch (e: java.net.UnknownHostException) { throw SmtpError("Server non trovato: ${c.host}", e)
        } catch (e: java.net.SocketTimeoutException) { throw SmtpError("Il server non risponde (tempo scaduto)", e)
        } catch (e: java.io.IOException) { throw SmtpError("Errore di rete: ${e.message}", e)
        } finally { runCatching { if (::sock.isInitialized) sock.close() }; runCatching { plain.close() } }
    }

    private fun auth(caps: List<String>) {
        check(sock is SSLSocket)
        val mech = caps.firstOrNull { it.startsWith("AUTH", true) }?.uppercase()?.split(' ', '=').orEmpty()
        val e = Base64.getEncoder(); val bad = "Accesso rifiutato (controlla utente e password; con Gmail serve una password per le app)"
        when {
            "PLAIN" in mech -> cmd("AUTH PLAIN " + e.encodeToString("\u0000${c.user}\u0000${c.pass}".toByteArray()), 2, bad)
            "LOGIN" in mech -> { cmd("AUTH LOGIN", 3, bad); cmd(e.encodeToString(c.user.toByteArray()), 3, bad); cmd(e.encodeToString(c.pass.toByteArray()), 2, bad) }
            else -> throw SmtpError("Il server non offre un metodo di accesso supportato (PLAIN o LOGIN)")
        }
    }
}
