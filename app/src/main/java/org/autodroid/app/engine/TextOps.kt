package org.autodroid.app.engine

import java.io.File
import java.net.URLDecoder
import java.net.URLEncoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.*
import java.time.format.DateTimeFormatter
import java.util.Base64
import java.util.Locale
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec
import org.autodroid.app.core.*

// Logica pura delle azioni su dati: nessun import Android.

private fun ByteArray.hex() = joinToString("") { "%02x".format(it) }

object TextOps {
    /** Operazioni "valore|it|en" per il campo di scelta. [p1] e [p2] sono i parametri dell'operazione. */
    val ops = arrayOf("upper|Tutto maiuscolo|Upper case", "lower|Tutto minuscolo|Lower case", "capitalize|Iniziali maiuscole|Capitalise words", "trim|Togli spazi ai bordi|Trim",
        "replace|Sostituisci testo|Replace text", "regex_replace|Sostituisci con regex|Regex replace", "regex_find|Estrai con regex|Regex extract", "regex_all|Estrai tutte le corrispondenze|Regex extract all",
        "split|Dividi in elenco|Split to list", "lines|Dividi in righe|Split lines", "substring|Parte del testo|Substring", "before|Testo prima di|Text before", "after|Testo dopo|Text after", "length|Lunghezza|Length", "reverse|Al contrario|Reverse", "pad|Riempi a sinistra|Pad left",
        "url_enc|Codifica URL|URL encode", "url_dec|Decodifica URL|URL decode", "b64_enc|Codifica Base64|Base64 encode", "b64_dec|Decodifica Base64|Base64 decode", "html_strip|Togli HTML|Strip HTML",
        "md5|Hash MD5|MD5 hash", "sha1|Hash SHA-1|SHA-1 hash", "sha256|Hash SHA-256|SHA-256 hash", "sha512|Hash SHA-512|SHA-512 hash", "hmac256|HMAC SHA-256|HMAC SHA-256", "random|Testo casuale|Random text")
    val p1Ops = setOf("replace", "regex_replace", "regex_find", "regex_all", "split", "substring", "before", "after", "pad", "hmac256", "random")
    val p2Ops = setOf("replace", "regex_replace", "regex_find", "regex_all", "substring", "pad")

    fun run(op: String, s: String, p1: String = "", p2: String = ""): Any? = when (op) {
        "upper" -> s.uppercase(); "lower" -> s.lowercase(); "trim" -> s.trim(); "reverse" -> s.reversed()
        "capitalize" -> Regex("""\p{L}[\p{L}\p{M}'’]*""").replace(s) { m -> m.value.lowercase().replaceFirstChar { it.titlecase() } }
        "replace" -> if (p1.isEmpty()) fail("Manca il testo da cercare") else s.replace(p1, p2)
        "regex_replace" -> rx(p1).replace(s, p2)
        "regex_find" -> { val g = p2.trim().ifEmpty { null }?.let { it.toIntOrNull() ?: fail("Il gruppo deve essere un numero") }
            rx(p1).find(s)?.let { m -> val v = m.groupValues; if (g == null) v.getOrElse(1) { v[0] } else v.getOrNull(g) ?: fail("Gruppo $g inesistente") } ?: "" }
        "regex_all" -> { val g = p2.trim().toIntOrNull(); rx(p1).findAll(s).map { m -> m.groupValues.let { v -> v.getOrNull(g ?: 0) ?: "" } }.toList() }
        "split" -> if (p1.isEmpty()) fail("Manca il separatore") else s.split(p1.replace("\\n", "\n").replace("\\t", "\t"))
        "lines" -> s.lines()
        "substring" -> { val from = p1.trim().toDoubleOrNull()?.toInt() ?: 0; val a = if (from < 0) (s.length + from).coerceAtLeast(0) else from.coerceAtMost(s.length)
            s.substring(a).let { r -> p2.trim().toDoubleOrNull()?.toInt()?.let { r.take(it.coerceAtLeast(0)) } ?: r } }
        "before" -> s.substringBefore(p1, ""); "after" -> s.substringAfter(p1, "")
        "length" -> s.length.toDouble()
        "pad" -> s.padStart(p1.trim().toDoubleOrNull()?.toInt()?.coerceIn(0, 10_000) ?: fail("Lunghezza non valida"), p2.firstOrNull() ?: '0')
        "url_enc" -> URLEncoder.encode(s, "UTF-8").replace("+", "%20"); "url_dec" -> try { URLDecoder.decode(s, "UTF-8") } catch (e: IllegalArgumentException) { fail("Testo URL non valido") }
        "b64_enc" -> Base64.getEncoder().encodeToString(s.toByteArray())
        "b64_dec" -> try { Base64.getDecoder().decode(s.filterNot { it.isWhitespace() }.replace('-', '+').replace('_', '/')).decodeToString() } catch (e: IllegalArgumentException) { fail("Base64 non valido") }
        "html_strip" -> s.replace(Regex("""(?is)<(script|style)\b.*?</\1>"""), "").replace(Regex("""(?i)<br\s*/?>|</p>|</div>|</li>"""), "\n").replace(Regex("<[^>]*>"), "")
            .replace("&nbsp;", " ").replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"").replace("&#39;", "'").replace("&amp;", "&").trim()
        "md5" -> hash("MD5", s); "sha1" -> hash("SHA-1", s); "sha256" -> hash("SHA-256", s); "sha512" -> hash("SHA-512", s)
        "hmac256" -> if (p1.isEmpty()) fail("Manca la chiave") else Mac.getInstance("HmacSHA256").run { init(SecretKeySpec(p1.toByteArray(), "HmacSHA256")); doFinal(s.toByteArray()).hex() }
        "random" -> { val r = SecureRandom(); val abc = s.ifEmpty { "ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz23456789" }; (1..(p1.trim().toDoubleOrNull()?.toInt() ?: 16).coerceIn(1, 10_000)).map { abc[r.nextInt(abc.length)] }.joinToString("") }
        else -> fail("Operazione sconosciuta: $op")
    }
    private fun rx(p: String) = try { if (p.isEmpty()) fail("Manca l'espressione regolare") else Regex(p) } catch (e: java.util.regex.PatternSyntaxException) { fail("Espressione regolare non valida: ${e.description}") }
    private fun hash(alg: String, s: String) = MessageDigest.getInstance(alg).digest(s.toByteArray()).hex()
}

/** Calcolo su un numero: [cur] è il valore attuale, [v] l'operando. */
fun mathOp(op: String, cur: Double, v: Double): Double = when (op) {
    "add" -> cur + v; "sub" -> cur - v; "mul" -> cur * v
    "div" -> if (v == 0.0) fail("Divisione per zero") else cur / v
    "mod" -> if (v == 0.0) fail("Divisione per zero") else cur % v
    "pow" -> Math.pow(cur, v); "min" -> minOf(cur, v); "max" -> maxOf(cur, v)
    "round" -> Math.pow(10.0, v).let { Math.floor(cur * it + .5) / it }
    "abs" -> Math.abs(cur)
    else -> fail("Operazione sconosciuta: $op")
}

/** Elenchi e dizionari. Ritorna (nuovo contenuto oppure null se invariato, risultato). */
object Arrays {
    val ops = arrayOf("add|Aggiungi in fondo|Append", "insert|Inserisci in posizione|Insert at", "set|Imposta elemento|Set entry", "get|Leggi elemento|Get entry", "remove|Togli elemento (posizione o chiave)|Remove entry", "remove_value|Togli valore|Remove value",
        "pop_first|Estrai il primo|Take first", "pop_last|Estrai l'ultimo|Take last", "contains|Contiene il valore?|Contains value?", "index_of|Posizione del valore|Index of value", "size|Numero di elementi|Size", "join|Unisci in testo|Join to text",
        "sort|Ordina crescente|Sort ascending", "sort_desc|Ordina decrescente|Sort descending", "reverse|Inverti ordine|Reverse", "shuffle|Mescola|Shuffle", "unique|Togli doppioni|Remove duplicates", "merge|Aggiungi un altro elenco|Merge", "keys|Elenco delle chiavi|Keys", "values|Elenco dei valori|Values", "clear|Svuota|Clear")
    val keyOps = setOf("insert", "set", "get", "remove"); val valueOps = setOf("add", "insert", "set", "remove_value", "contains", "index_of", "join", "merge"); val outOps = setOf("get", "remove", "pop_first", "pop_last", "contains", "index_of", "size", "join", "keys", "values")

    private val order = Comparator<Any?> { a, b -> val x = a.numOrNull(); val y = b.numOrNull(); if (x != null && y != null) x.compareTo(y) else if (x != null) -1 else if (y != null) 1 else a.show().compareTo(b.show(), true) }

    fun run(cur: Any?, op: String, key: String, value: Any?): Pair<Any?, Any?> {
        if (cur != null && cur != "" && cur !is List<*> && cur !is Map<*, *>) fail("La variabile non è un elenco né un dizionario")
        val map = cur as? Map<*, *>; val list = (cur as? List<*>) ?: emptyList<Any?>()
        fun seq(what: String) { if (map != null) fail("$what non si applica a un dizionario") }
        fun idx(max: Int): Int { val i = key.trim().toDoubleOrNull()?.toInt() ?: fail("Posizione non valida: '${key.take(40)}'"); val j = if (i < 0) list.size + i else i; if (j !in 0..max) fail("Posizione $i fuori dall'elenco (${list.size} elementi)"); return j }
        return when (op) {
            "add" -> { seq("Aggiungi in fondo"); (list + listOf(value)) to null }
            "insert" -> { seq("Inserisci"); list.toMutableList().apply { add(idx(list.size), value) } to null }
            "set" -> if (map != null || (list.isEmpty() && key.trim().toDoubleOrNull() == null)) { if (key.isBlank()) fail("Manca la chiave"); LinkedHashMap(map ?: emptyMap<Any?, Any?>()).apply { put(key, value) } to null }
                else { val i = idx(list.size); list.toMutableList().apply { if (i == size) add(value) else set(i, value) } to null }
            "get" -> null to if (map != null) map[key] else list[idx(list.size - 1)]
            "remove" -> if (map != null) map.filterKeys { it != key } to map[key] else { val i = idx(list.size - 1); list.filterIndexed { k, _ -> k != i } to list[i] }
            "remove_value" -> if (map != null) map.filterValues { !looseEq(it, value) } to null else list.filterNot { looseEq(it, value) } to null
            "pop_first" -> { seq("Estrai"); if (list.isEmpty()) fail("L'elenco è vuoto"); list.drop(1) to list.first() }
            "pop_last" -> { seq("Estrai"); if (list.isEmpty()) fail("L'elenco è vuoto"); list.dropLast(1) to list.last() }
            "contains" -> null to (map?.values ?: list).any { looseEq(it, value) }
            "index_of" -> null to if (map != null) map.entries.firstOrNull { looseEq(it.value, value) }?.key.show() else list.indexOfFirst { looseEq(it, value) }.toDouble()
            "size" -> null to (map?.size ?: list.size).toDouble()
            "join" -> null to (map?.entries?.map { "${it.key}=${it.value.show()}" } ?: list.map { it.show() }).joinToString(value.show().replace("\\n", "\n").replace("\\t", "\t"))
            "sort" -> { seq("Ordina"); list.sortedWith(order) to null }
            "sort_desc" -> { seq("Ordina"); list.sortedWith(order.reversed()) to null }
            "reverse" -> { seq("Inverti ordine"); list.reversed() to null }
            "shuffle" -> { seq("Mescola"); list.shuffled() to null }
            "unique" -> { seq("Togli doppioni"); list.distinctBy { it.show() } to null }
            "merge" -> when { value is Map<*, *> && list.isEmpty() -> (LinkedHashMap(map ?: emptyMap<Any?, Any?>()).apply { putAll(value) }) to null; value is List<*> && map == null -> (list + value) to null; else -> fail("I due contenuti non sono dello stesso tipo") }
            "keys" -> null to (map?.keys?.toList() ?: list.indices.map { it.toDouble() })
            "values" -> null to (map?.values?.toList() ?: list)
            "clear" -> (if (map != null) emptyMap<String, Any?>() else emptyList<Any?>()) to null
            else -> fail("Operazione sconosciuta: $op")
        }
    }
}

/** AES-256-GCM con chiave PBKDF2-HMAC-SHA256. Formato: "AD1:" + base64(sale 16 | iv 12 | testo cifrato e tag). */
object Crypto {
    private const val ITER = 210_000
    private fun key(pass: String, salt: ByteArray): SecretKeySpec {
        if (pass.isEmpty()) fail("Manca la password")
        val s = PBEKeySpec(pass.toCharArray(), salt, ITER, 256)
        return SecretKeySpec(SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(s).encoded, "AES")
    }
    fun encrypt(text: String, pass: String): String {
        val r = SecureRandom(); val salt = ByteArray(16).also(r::nextBytes); val iv = ByteArray(12).also(r::nextBytes)
        val c = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, key(pass, salt), GCMParameterSpec(128, iv)) }
        return "AD1:" + Base64.getEncoder().encodeToString(salt + iv + c.doFinal(text.toByteArray()))
    }
    fun decrypt(text: String, pass: String): String {
        val t = text.trim(); if (!t.startsWith("AD1:")) fail("Il testo non è stato cifrato da AutoDroid")
        val b = try { Base64.getDecoder().decode(t.drop(4)) } catch (e: IllegalArgumentException) { fail("Testo cifrato danneggiato") }
        if (b.size < 44) fail("Testo cifrato danneggiato")
        val c = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.DECRYPT_MODE, key(pass, b.copyOf(16)), GCMParameterSpec(128, b, 16, 12)) }
        return try { c.doFinal(b, 28, b.size - 28).decodeToString() } catch (e: java.security.GeneralSecurityException) { fail("Password errata o testo modificato") }
    }
}

object Paths {
    /** Percorso relativo = dentro [base] e senza uscirne; assoluto = com'è. */
    fun resolve(base: File, p: String): File {
        val t = p.trim().removePrefix("file://"); if (t.isEmpty()) fail("Manca il percorso del file")
        if ('\u0000' in t) fail("Percorso non valido")
        if (t.startsWith("/")) return File(t).canonicalFile
        val b = base.canonicalFile; val f = File(b, t).canonicalFile
        if (f != b && !f.path.startsWith(b.path + "/")) fail("Un percorso relativo non può uscire dalla cartella dell'app")
        return f
    }
    fun glob(p: String) = Regex(p.split("*").joinToString(".*") { s -> s.split("?").joinToString(".") { if (it.isEmpty()) "" else Regex.escape(it) } }, RegexOption.IGNORE_CASE)
}

/** Data scritta dall'utente: "now", "+30" (minuti), "18:30" (la prossima), "2026-12-31 18:30", "31/12/2026 18:30" oppure secondi Unix. */
fun parseWhen(s: String, now: ZonedDateTime = ZonedDateTime.now()): ZonedDateTime {
    val t = s.trim().replace(Regex("""(\d)[T ]+(\d)"""), "$1 $2")
    if (t.isEmpty() || t == "now") return now
    Regex("""\+\s*(\d{1,7})""").matchEntire(t)?.let { return now.plusMinutes(it.groupValues[1].toLong()) }
    if (Regex("""\d{9,11}""").matches(t)) return Instant.ofEpochSecond(t.toLong()).atZone(now.zone)
    try {
        if (Regex("""\d{1,2}:\d{2}""").matches(t)) return LocalTime.parse(t.padStart(5, '0')).let { h -> now.toLocalDate().atTime(h).atZone(now.zone).let { if (it <= now) now.toLocalDate().plusDays(1).atTime(h).atZone(now.zone) else it } }
        for (f in listOf("yyyy-M-d", "d/M/yyyy")) {
            val m = Regex("""(\S+)(?: (\d{1,2}):(\d{2})(?::\d{2})?)?""").matchEntire(t) ?: break
            val d = runCatching { LocalDate.parse(m.groupValues[1], DateTimeFormatter.ofPattern(f)) }.getOrNull() ?: continue
            return d.atTime(m.groupValues[2].ifEmpty { "0" }.toInt(), m.groupValues[3].ifEmpty { "0" }.toInt()).atZone(now.zone)
        }
    } catch (e: DateTimeException) { }
    fail("Data non riconosciuta: '${t.take(40)}' (esempi: 18:30, 2026-12-31 18:30, +30)")
}

/** Secondi → 1:02:03. */
fun hms(sec: Long, secs: Boolean = true): String = String.format(Locale.ROOT, if (secs) "%02d:%02d:%02d" else "%02d:%02d", sec / 3600, sec / 60 % 60, sec % 60)

/** Coordinata in pixel ("540") o percentuale ("50%"). */
fun coord(s: String, size: Int): Float {
    val t = s.trim(); val v = t.removeSuffix("%").trim().replace(',', '.').toFloatOrNull() ?: fail("Coordinata non valida: '${t.take(20)}'")
    val p = if (t.endsWith("%")) v * size / 100 else v
    if (p < 0 || p > size) fail("Coordinata fuori dallo schermo: ${t.take(20)}")
    return p.coerceAtMost(size - 1f)
}

/** Numero per WhatsApp: solo cifre con prefisso internazionale. */
fun waNumber(num: String, prefix: String): String {
    val t = num.trim(); val d = t.filter { it.isDigit() }; val p = prefix.filter { it.isDigit() }
    val r = if (t.startsWith("+")) d else if (d.startsWith("00")) d.drop(2) else p + d
    if (r.length !in 7..15) fail("Numero di telefono non valido: serve anche il prefisso internazionale, es. +39 333 1234567")
    return r
}

/** Extra di un intent, uno per riga: "nome=testo", "int:nome=5", "bool:nome=true", "long:", "float:", "double:". */
fun parseExtra(row: String): Pair<String, Any>? {
    if (row.isBlank()) return null
    val i = row.indexOf('='); if (i <= 0) fail("Extra non valido (usa nome=valore): ${row.take(40)}")
    val l = row.take(i).trim(); val v = row.substring(i + 1).trim(); val t = l.substringBefore(':', ""); val k = if (t in TYPES) l.substringAfter(':') else l
    return k to (when (t) { "int" -> v.toIntOrNull(); "long" -> v.toLongOrNull(); "float" -> v.toFloatOrNull(); "double" -> v.toDoubleOrNull(); "bool" -> v.toBooleanStrictOrNull(); else -> v } ?: fail("Valore non valido per l'extra $k"))
}
private val TYPES = setOf("int", "long", "float", "double", "bool")

/**
 * Comando shell con testo magico: i valori viaggiano in variabili d'ambiente (M0, M1…) e la shell non li rilegge mai come codice,
 * qualunque sia il punto del comando in cui compaiono.
 */
fun shellTemplate(cmd: String, resolve: (String) -> String): String {
    val vars = ArrayList<String>(); val o = StringBuilder(); var q = ' '; var i = 0
    // Le virgolette ricominciano da capo dentro $( … ) e ( … ).
    val outer = ArrayDeque<Char>()
    while (i < cmd.length) {
        val c = cmd[i]
        if (c == '{' && cmd.getOrNull(i - 1) != '$') {
            val e = matchBrace(cmd, i)
            if (e > 0) {
                val t = cmd.substring(i, e + 1); val v = resolve(t)
                if (v != t) {
                    val n = "\${AD_M${vars.size}}"; vars += v.replace("\u0000", "")
                    o.append(when (q) { '\'' -> "'\"$n\"'"; '"' -> n; else -> "\"$n\"" }); i = e + 1; continue
                }
            }
        }
        if (c == '\\' && q != '\'' && i + 1 < cmd.length) { o.append(c).append(cmd[i + 1]); i += 2; continue }
        if (q == ' ' && c == '(' || q == '"' && c == '(' && cmd.getOrNull(i - 1) == '$') { outer.addLast(q); q = ' ' }
        else if (q == ' ' && c == ')') q = outer.removeLastOrNull() ?: ' '
        else if (q == ' ' && (c == '\'' || c == '"')) q = c else if (c == q) q = ' '
        o.append(c); i++
    }
    return vars.withIndex().joinToString("") { (k, v) -> "AD_M$k=${Shell.q(v)}; " } + o
}
