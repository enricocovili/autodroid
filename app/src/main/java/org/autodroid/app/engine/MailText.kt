package org.autodroid.app.engine

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset

// Lettura delle email ricevute: intestazioni, struttura MIME, testo. Nessun import Android.
// Tutto ciò che arriva qui lo ha scritto uno sconosciuto: ogni funzione accetta qualsiasi contenuto e lavora in tempo lineare.

/** Parte di un messaggio come descritta da BODYSTRUCTURE. [section] è il numero da chiedere al server. */
class MailPart(val section: String, val type: String, val sub: String, val params: Map<String, String>, val id: String, val enc: String, val disp: String, val dispParams: Map<String, String>, val kids: List<MailPart>) {
    val multi get() = type == "multipart"
    val file get() = MailText.fileName(dispParams, "filename").ifEmpty { MailText.fileName(params, "name") }
}

object MailText {
    const val MAX_TEXT = 50_000
    private const val MAX_PARTS = 500
    private const val MAX_DEPTH = 30
    private val win1252: Charset = runCatching { Charset.forName("windows-1252") }.getOrDefault(Charsets.ISO_8859_1)

    // ---- caratteri ----

    /** null = sconosciuto o non dichiarato: si indovina dal contenuto. */
    private fun charsetOf(name: String): Charset? = when (val n = name.trim().trim('"', '\'').lowercase().substringBefore('*')) {
        "", "us-ascii", "ascii", "unknown-8bit", "x-unknown", "default" -> null
        "iso-8859-1", "iso8859-1", "latin1" -> win1252 // come fanno i browser: molti programmi dichiarano il primo e usano il secondo
        "gb2312", "gbk" -> runCatching { Charset.forName("GB18030") }.getOrNull()
        else -> runCatching { Charset.forName(n) }.getOrNull()
    }
    fun decode(b: ByteArray, charset: String = "", truncated: Boolean = false): String {
        val cs = charsetOf(charset)
        if (cs != null) return String(b, cs).let { if (truncated) it.trimEnd('\uFFFD') else it }
        // Un testo tagliato può finire a metà carattere: si tolgono al massimo 3 byte.
        for (cut in 0..if (truncated) minOf(3, b.size) else 0) try { return Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(b, 0, b.size - cut)).toString() } catch (e: CharacterCodingException) {}
        return String(b, win1252)
    }
    private fun latin(s: String) = s.toByteArray(Charsets.ISO_8859_1)

    /** Base64 tollerante: ignora i caratteri estranei e il finale incompleto di un testo tagliato. */
    fun base64(b: ByteArray): ByteArray {
        val o = ByteArrayOutputStream(b.size * 3 / 4 + 3); var acc = 0; var bits = 0
        for (x in b) {
            val v = when (val c = x.toInt().toChar()) { in 'A'..'Z' -> c - 'A'; in 'a'..'z' -> c - 'a' + 26; in '0'..'9' -> c - '0' + 52; '+', '-' -> 62; '/', '_' -> 63; '=' -> { acc = 0; bits = 0; continue }; else -> continue }
            acc = (acc shl 6 or v) and 0xFFFFFF; bits += 6; if (bits >= 8) { bits -= 8; o.write(acc shr bits and 0xFF) }
        }
        return o.toByteArray()
    }
    private fun hex(b: Byte) = Character.digit(b.toInt().toChar(), 16)
    /** Quoted-printable; con [q] la variante delle intestazioni, dove «_» è uno spazio. Le sequenze errate restano come sono. */
    fun quoted(b: ByteArray, q: Boolean = false): ByteArray {
        val o = ByteArrayOutputStream(b.size); var i = 0
        while (i < b.size) {
            val c = b[i].toInt().toChar()
            if (c == '=' && i + 2 < b.size && hex(b[i + 1]) >= 0 && hex(b[i + 2]) >= 0) { o.write(hex(b[i + 1]) shl 4 or hex(b[i + 2])); i += 3; continue }
            if (c == '=' && !q) {
                // A capo morbido, anche con spazi prima della fine della riga.
                var j = i + 1; while (j < b.size && (b[j] == 32.toByte() || b[j] == 9.toByte() || b[j] == 13.toByte())) j++
                if (j >= b.size || b[j] == 10.toByte()) { i = j + 1; continue }
            }
            o.write(if (q && c == '_') 32 else b[i].toInt()); i++
        }
        return o.toByteArray()
    }
    fun body(b: ByteArray, enc: String, charset: String, truncated: Boolean): String =
        decode(when (enc.trim().lowercase()) { "base64" -> base64(b); "quoted-printable" -> quoted(b); else -> b }, charset, truncated)

    // ---- intestazioni ----

    private val word = Regex("""=\?([^?\s]{1,60})\?([bBqQ])\?([^?\r\n]*)\?=""")
    /** Testo leggibile di un'intestazione letta come ISO-8859-1: parole codificate (RFC 2047) e byte grezzi. Sempre su una riga. */
    fun words(s: String): String {
        val out = StringBuilder(); var at = 0; val buf = ByteArrayOutputStream(); var cs = ""
        fun flush() { if (buf.size() > 0) { out.append(decode(buf.toByteArray(), cs)); buf.reset() } }
        for (m in word.findAll(s)) {
            val gap = s.substring(at, m.range.first); val c = m.groupValues[1].lowercase()
            // Tra due parole codificate gli spazi non contano, e un carattere può essere spezzato a metà.
            if (gap.isNotBlank() || at == 0) { flush(); out.append(decode(latin(gap))) } else if (c != cs) flush()
            cs = c; val raw = latin(m.groupValues[3]); buf.write(if (m.groupValues[2].equals("b", true)) base64(raw) else quoted(raw, true)); at = m.range.last + 1
        }
        flush(); out.append(decode(latin(s.substring(at)))); return Mime.clean(out.toString())
    }
    /** Intestazioni ISO-8859-1 con nome minuscolo e righe riunite; di quelle ripetute vale la prima. */
    fun headers(b: ByteArray): Map<String, String> {
        val out = LinkedHashMap<String, String>(); var name = ""; val v = StringBuilder()
        fun flush() { if (name.isNotEmpty() && name !in out) out[name] = v.toString().trim(); name = ""; v.setLength(0) }
        for (l in String(b, Charsets.ISO_8859_1).split('\n')) {
            val r = l.trimEnd('\r'); if (r.isEmpty()) break
            if (r[0] == ' ' || r[0] == '\t') v.append(' ').append(r.trim()) else { flush(); val i = r.indexOf(':'); if (i > 0) { name = r.take(i).trim().lowercase(); v.append(r, i + 1, r.length) } }
        }
        flush(); return out
    }
    /**
     * Elenco di indirizzi: nome e indirizzo. La divisione avviene PRIMA di decodificare i nomi,
     * altrimenti un nome che contiene «<altro@indirizzo>» potrebbe spacciarsi per il mittente.
     */
    fun addresses(s: String, max: Int = 100): List<Pair<String, String>> {
        val out = ArrayList<Pair<String, String>>(); val text = StringBuilder(); val note = StringBuilder(); var addr: StringBuilder? = null; var quote = false; var angle = false; var deep = 0; var i = 0
        fun flush() {
            val t = text.toString().trim(); val a = addr?.toString()?.trim()
            val mail = Mime.clean(decode(latin(a ?: t))).filterNot { it.isWhitespace() }.take(320); val name = words(if (a != null) t else note.toString()).trim('"', ' ').take(200)
            if (mail.isNotEmpty() && ('@' in mail || a != null)) out += name to mail
            text.setLength(0); note.setLength(0); addr = null
        }
        while (i < s.length && out.size < max) {
            val c = s[i++]
            when {
                c == '\\' && (quote || deep > 0) && i < s.length -> { val n = s[i++]; if (deep > 0) note.append(n) else text.append(n) }
                quote -> if (c == '"') quote = false else text.append(c)
                deep > 0 -> { if (c == '(') deep++ else if (c == ')') deep--; if (deep > 0) note.append(c) }
                angle -> if (c == '>') angle = false else addr!!.append(c)
                c == '"' -> quote = true
                c == '(' -> deep = 1
                c == '<' -> if (addr == null) { addr = StringBuilder(); angle = true }
                c == ',' || c == ';' -> flush()
                c == ':' && addr == null -> text.setLength(0) // nome di un gruppo
                else -> text.append(c)
            }
        }
        if (out.size < max) flush(); return out
    }
    /** Nome di file da parametri semplici, codificati (RFC 2231) o divisi in più pezzi. */
    fun fileName(p: Map<String, String>, key: String): String {
        fun pct(s: String): ByteArray { val b = latin(s); val o = ByteArrayOutputStream(); var i = 0; while (i < b.size) { if (b[i] == '%'.code.toByte() && i + 2 < b.size && hex(b[i + 1]) >= 0 && hex(b[i + 2]) >= 0) { o.write(hex(b[i + 1]) shl 4 or hex(b[i + 2])); i += 3 } else o.write(b[i++].toInt()) }; return o.toByteArray() }
        fun ext(s: String) = s.split("'", limit = 3).let { if (it.size == 3) decode(pct(it[2]), it[0]) else decode(pct(s)) }
        val r = p["$key*"]?.let(::ext) ?: if ("$key*0" in p || "$key*0*" in p) {
            val o = ByteArrayOutputStream(); var cs = ""
            for (i in 0 until 50) { val e = p["$key*$i*"]; if (e != null) { val x = if (i == 0) e.split("'", limit = 3).let { if (it.size == 3) { cs = it[0]; it[2] } else e } else e; o.write(pct(x)) } else o.write(latin(p["$key*$i"] ?: break)) }
            decode(o.toByteArray(), cs)
        } else p[key]?.let(::words).orEmpty()
        return Mime.clean(r).take(200)
    }

    // ---- struttura ----

    private fun str(x: Any?) = when (x) { is String -> x; is ByteArray -> String(x, Charsets.ISO_8859_1); else -> "" }
    private fun params(x: Any?): Map<String, String> = (x as? List<*>).orEmpty().chunked(2).filter { it.size == 2 }.take(100).associate { str(it[0]).lowercase() to str(it[1]) }
    /** Da BODYSTRUCTURE già scomposta in liste annidate. null se non ha senso. */
    fun structure(x: Any?): MailPart? {
        var count = 0
        fun part(l: List<*>, at: String, depth: Int): MailPart? {
            if (l.isEmpty() || ++count > MAX_PARTS || depth > MAX_DEPTH) return null
            fun disp(i: Int) = (l.getOrNull(i) as? List<*>).orEmpty()
            if (l[0] is List<*>) {
                val kids = l.takeWhile { it is List<*> }; val n = kids.size; val d = disp(n + 2)
                return MailPart(at, "multipart", str(l.getOrNull(n)).lowercase(), params(l.getOrNull(n + 1)), "", "", str(d.getOrNull(0)).lowercase(), params(d.getOrNull(1)), kids.mapIndexedNotNull { i, k -> part(k as List<*>, if (at.isEmpty()) "${i + 1}" else "$at.${i + 1}", depth + 1) })
            }
            val t = str(l[0]).lowercase(); val s = str(l.getOrNull(1)).lowercase()
            val d = disp(if (t == "text") 9 else if (t == "message" && s == "rfc822") 11 else 8)
            return MailPart(at.ifEmpty { "1" }, t, s, params(l.getOrNull(2)), str(l.getOrNull(3)), str(l.getOrNull(5)), str(d.getOrNull(0)).lowercase(), params(d.getOrNull(1)), emptyList())
        }
        return (x as? List<*>)?.let { part(it, "", 0) }
    }
    /** Parti che possono contenere il testo del messaggio, dalla preferita: testo semplice, poi HTML. */
    fun bodies(p: MailPart, root: Boolean = true): List<MailPart> = when {
        p.multi && p.sub == "alternative" -> p.kids.flatMap { bodies(it, false) }.sortedBy { it.sub != "plain" }
        p.multi -> p.kids.firstNotNullOfOrNull { k -> bodies(k, false).takeIf { it.isNotEmpty() } }.orEmpty()
        p.type == "text" && (p.sub == "plain" || p.sub == "html") && p.disp != "attachment" && (root || p.file.isEmpty()) -> listOf(p)
        else -> emptyList()
    }
    /** Nomi degli allegati. Esclude immagini incorporate nel testo e firme digitali. */
    fun attachments(root: MailPart): List<String> {
        val body = bodies(root).toSet(); val out = ArrayList<String>()
        fun walk(p: MailPart, related: Boolean) {
            if (p.multi) return p.kids.forEach { walk(it, p.sub == "related") }
            if (p in body || p.sub in setOf("pgp-signature", "pkcs7-signature", "x-pkcs7-signature") || related && p.type == "image" && p.id.isNotEmpty() && p.disp != "attachment") return
            val f = p.file; if (p.disp == "attachment" || f.isNotEmpty() || p.type == "message" && p.sub == "rfc822") out += f.ifEmpty { Mime.clean("${p.type}/${p.sub}").take(100) }
        }
        walk(root, false); return out.take(50)
    }

    // ---- testo ----

    /** Toglie i caratteri di controllo, uniforma gli a capo e limita la lunghezza. */
    fun tidy(s: String): String = s.replace("\r\n", "\n").replace('\r', '\n').filter { it == '\n' || it == '\t' || it.code >= 32 && it.code != 127 && it.code !in 0x80..0x9F }.trim().let { if (it.length <= MAX_TEXT) it else it.take(MAX_TEXT).let { t -> if (t.last().isHighSurrogate()) t.dropLast(1) else t } }

    private val block = setOf("p", "div", "tr", "li", "ul", "ol", "table", "blockquote", "section", "article", "header", "footer", "h1", "h2", "h3", "h4", "h5", "h6", "hr", "pre")
    private val hidden = setOf("script", "style", "head", "title", "noscript", "template", "svg")
    /** Riduce l'HTML a testo leggendolo una volta sola. Collegamenti e immagini spariscono: nulla viene scaricato. */
    fun html(s: String): String {
        val o = StringBuilder(); var i = 0; var space = false; var closers = true; val absent = HashSet<String>()
        fun put(c: Char) { if (c.isWhitespace() || c == '\u00A0') space = true else { if (space && o.isNotEmpty() && o.last() != '\n') o.append(' '); space = false; o.append(c) } }
        fun line() { space = false; if (o.isNotEmpty() && o.last() != '\n') o.append('\n') }
        while (i < s.length && o.length < MAX_TEXT * 2) {
            val c = s[i]; val n = s.getOrElse(i + 1) { ' ' }
            if (c == '<' && closers && (n.isLetter() || n == '/' || n == '!' || n == '?')) {
                if (s.startsWith("<!--", i)) { val e = s.indexOf("-->", i + 4); if (e < 0) break; i = e + 3; continue }
                val e = s.indexOf('>', i); if (e < 0) { closers = false; continue }
                val shut = n == '/'; var j = i + if (shut) 2 else 1; val from = j; while (j < e && j - from < 20 && s[j].isLetterOrDigit()) j++
                val tag = s.substring(from, j).lowercase(); val self = s[e - 1] == '/'; i = e + 1
                if (!shut && !self && tag in hidden && tag !in absent) { val z = s.indexOf("</$tag", i, ignoreCase = true); if (z >= 0) i = z else { absent += tag; if (tag == "script" || tag == "style") break } }
                else if (tag == "br") { space = false; o.append('\n') } else if (tag in block) line() else if (tag == "td" || tag == "th") space = true
                continue
            }
            if (c == '&') { val e = (i + 2..minOf(i + 32, s.length - 1)).firstOrNull { s[it] == ';' }; val v = e?.let { entity(s.substring(i + 1, it)) }; if (v != null) { v.forEach(::put); i = e + 1; continue } }
            put(c); i++
        }
        return o.toString().lines().joinToString("\n") { it.trim() }.replace(Regex("\n{3,}"), "\n\n").trim()
    }
    private val latinNames = ("nbsp iexcl cent pound curren yen brvbar sect uml copy ordf laquo not shy reg macr deg plusmn sup2 sup3 acute micro para middot cedil sup1 ordm raquo frac14 frac12 frac34 iquest " +
        "Agrave Aacute Acirc Atilde Auml Aring AElig Ccedil Egrave Eacute Ecirc Euml Igrave Iacute Icirc Iuml ETH Ntilde Ograve Oacute Ocirc Otilde Ouml times Oslash Ugrave Uacute Ucirc Uuml Yacute THORN szlig " +
        "agrave aacute acirc atilde auml aring aelig ccedil egrave eacute ecirc euml igrave iacute icirc iuml eth ntilde ograve oacute ocirc otilde ouml divide oslash ugrave uacute ucirc uuml yacute thorn yuml").split(" ").withIndex().associate { (i, n) -> n to (160 + i).toChar().toString() }
    private val otherNames = mapOf("amp" to "&", "lt" to "<", "gt" to ">", "quot" to "\"", "apos" to "'", "euro" to "€", "hellip" to "…", "ndash" to "–", "mdash" to "—", "lsquo" to "‘", "rsquo" to "’", "sbquo" to "‚", "ldquo" to "“", "rdquo" to "”", "bdquo" to "„", "bull" to "•", "trade" to "™", "rarr" to "→", "larr" to "←", "zwnj" to "", "zwj" to "", "ensp" to " ", "emsp" to " ", "thinsp" to " ")
    private fun entity(n: String): String? {
        if (n.startsWith("#")) { val cp = (if (n.getOrNull(1)?.lowercaseChar() == 'x') n.drop(2).toIntOrNull(16) else n.drop(1).toIntOrNull()) ?: return null; return if (cp in 1..0x10FFFF && cp !in 0xD800..0xDFFF) String(Character.toChars(cp)) else "" }
        return otherNames[n] ?: latinNames[n]
    }
}

/** Nomi delle cartelle IMAP: UTF-7 modificato (RFC 3501, 5.1.3). */
object FolderName {
    private const val ABC = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+,"
    fun encode(s: String): String {
        val o = StringBuilder(); var i = 0
        while (i < s.length) {
            val c = s[i]
            if (c in ' '..'~') { o.append(if (c == '&') "&-" else c.toString()); i++; continue }
            var j = i; while (j < s.length && s[j] !in ' '..'~') j++
            o.append('&'); var acc = 0; var bits = 0
            for (x in s.substring(i, j)) { acc = (acc shl 16 or x.code) and 0x3FFFFF; bits += 16; while (bits >= 6) { bits -= 6; o.append(ABC[acc shr bits and 63]) } }
            if (bits > 0) o.append(ABC[acc shl (6 - bits) and 63]); o.append('-'); i = j
        }
        return o.toString()
    }
    fun decode(s: String): String {
        val o = StringBuilder(); var i = 0
        while (i < s.length) {
            val e = if (s[i] == '&') s.indexOf('-', i) else -1
            if (e < 0) { o.append(s[i++]); continue }
            if (e == i + 1) o.append('&') else { var acc = 0; var bits = 0; for (c in s.substring(i + 1, e)) { val v = ABC.indexOf(c); if (v < 0) continue; acc = (acc shl 6 or v) and 0x3FFFFF; bits += 6; if (bits >= 16) { bits -= 16; o.append((acc shr bits and 0xFFFF).toChar()) } } }
            i = e + 1
        }
        return o.toString()
    }
    fun norm(s: String) = s.trim().ifEmpty { "INBOX" }.let { if (it.equals("INBOX", true)) "INBOX" else it }
}

/** Filtro sul mittente. Con una chiocciola vale solo l'indirizzo: il nome lo sceglie chi scrive e potrebbe imitarne uno. */
fun senderMatch(mode: String, filter: String, mail: String, name: String): Boolean = when {
    '@' in filter || name.isEmpty() -> textMatchTrim(mode, mail, filter)
    mode == "excludes" -> textMatchTrim(mode, mail, filter) && textMatchTrim(mode, name, filter)
    else -> textMatchTrim(mode, mail, filter) || textMatchTrim(mode, name, filter)
}
private fun textMatchTrim(mode: String, t: String, f: String) = org.autodroid.app.core.textMatch(mode, t, f.trim())
