package org.autodroid.app.engine

import java.util.Locale
import kotlinx.serialization.json.*
import org.autodroid.app.core.*

// Nessun import Android: provato in JVM contro un server finto.

/** Richieste e risposte dei servizi di traduzione (LibreTranslate) e trascrizione (Whisper). */
object LanguageApi {
    /** Lingue proposte nei blocchi; le altre si scrivono come codice. */
    val LANGS = arrayOf("it|Italiano|Italian", "en|Inglese|English", "fr|Francese|French", "de|Tedesco|German", "es|Spagnolo|Spanish", "pt|Portoghese|Portuguese", "nl|Olandese|Dutch", "pl|Polacco|Polish", "ro|Rumeno|Romanian", "sq|Albanese|Albanian",
        "el|Greco|Greek", "tr|Turco|Turkish", "ru|Russo|Russian", "uk|Ucraino|Ukrainian", "cs|Ceco|Czech", "hu|Ungherese|Hungarian", "bg|Bulgaro|Bulgarian", "sv|Svedese|Swedish", "da|Danese|Danish", "nb|Norvegese|Norwegian", "fi|Finlandese|Finnish",
        "ar|Arabo|Arabic", "he|Ebraico|Hebrew", "hi|Hindi|Hindi", "zh|Cinese|Chinese", "ja|Giapponese|Japanese", "ko|Coreano|Korean", "other|Altra (scrivi il codice)|Other (enter the code)")
    const val MAX_TEXT = 100_000
    /** Limite dei servizi più diffusi; oltre, il file starebbe a fatica in memoria. */
    const val MAX_AUDIO = 25_000_000

    /** Solo un codice: finisce nelle istruzioni per l'AI e nelle richieste, quindi non può contenere altro testo. */
    fun code(choice: String, other: String): String {
        val c = (if (choice == "other") other else choice).trim()
        if (c.isEmpty()) fail(tr("Scrivi il codice della lingua, per esempio «ca»", "Enter the language code, for example “ca”"))
        if (!Regex("[A-Za-z]{2,4}(-[A-Za-z0-9]{2,8}){0,2}").matches(c)) fail(tr("Codice di lingua non valido", "Invalid language code") + ": ${c.take(20)}")
        return c
    }

    /** Accetta sia l'indirizzo del server sia quello completo: chi copia dalla documentazione usa l'uno o l'altro. */
    fun endpoint(base: String, path: String): String {
        val b = base.trim().trimEnd('/'); if (!valid(b)) fail(tr("L'indirizzo del server deve iniziare con http:// o https://", "The server address must start with http:// or https://"))
        if (b.endsWith(path)) return b
        val first = "/" + path.trim('/').substringBefore('/')
        return if (path != first && b.endsWith(first)) b + path.removePrefix(first) else b + path
    }
    fun valid(url: String) = Regex("https?://[^\\s/?#]+[^\\s?#]*", RegexOption.IGNORE_CASE).matches(url.trim())

    // ---- traduzione ----

    fun translateCall(base: String, key: String, text: String, from: String, to: String): HttpCall {
        if (text.length > MAX_TEXT) fail(tr("Testo troppo lungo: massimo $MAX_TEXT caratteri", "Text too long: maximum $MAX_TEXT characters"))
        val body = buildJsonObject { put("q", text); put("source", from); put("target", to); put("format", "text"); if (key.isNotBlank()) put("api_key", key.trim()) }
        // La chiave sta nel corpo: un reindirizzamento la porterebbe a un altro server.
        return HttpCall(endpoint(base, "/translate"), "POST", listOf("Content-Type" to "application/json; charset=utf-8", "Accept" to "application/json"), body.toString().toByteArray(), 60_000, follow = false)
    }
    /** Traduzione e lingua di partenza (quella riconosciuta dal server, se la dice). */
    fun translated(r: HttpReply, from: String): Pair<String, String> {
        val o = answer(r); val t = (o["translatedText"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: fail(unreadable())
        val d = ((o["detectedLanguage"] as? JsonObject)?.get("language") as? JsonPrimitive)?.contentOrNull?.take(20)
        return t to (d ?: if (from == "auto") "" else from)
    }

    /** Il testo da tradurre viaggia separato dalle istruzioni, come nelle altre azioni AI. */
    suspend fun aiTranslate(cfg: AiConfig, text: String, from: String, to: String, io: suspend (HttpCall) -> HttpReply): Pair<String, String> {
        if (text.length > MAX_TEXT) fail(tr("Testo troppo lungo: massimo $MAX_TEXT caratteri", "Text too long: maximum $MAX_TEXT characters"))
        fun name(c: String) = Locale.forLanguageTag(c).getDisplayName(Locale.ENGLISH).ifBlank { c } + " ($c)"
        val fields = listOf(AiField("translation", "text", "The complete translation, and nothing else"), AiField("language", "text", "ISO 639-1 code of the language the material is written in"))
        val chat = AiChat(cfg, Ai.system("Translate faithfully."), schema = AiSpec.schema(fields), effort = "low", io = io)
        chat.user(Ai.message("Translate the whole material " + (if (from == "auto") "" else "from ${name(from)} ") + "into ${name(to)}. Keep line breaks, names, numbers, links and emoji. Do not summarise, explain or answer it. If it is already in that language, return it unchanged.", text))
        val m = AiSpec.read(fields, chat.send().text)
        return (m["translation"] as? String ?: throw AiError(unreadable())) to (if (from == "auto") (m["language"] as? String).orEmpty().take(20) else from)
    }

    // ---- trascrizione ----

    /** Il server riconosce il formato dall'estensione. Il nome vero del file non serve e può essere personale: non si invia. */
    fun audioName(name: String, mimeExt: String?): String {
        val e = name.substringAfterLast('.', "").lowercase().takeIf { Regex("[a-z0-9]{2,5}").matches(it) } ?: mimeExt?.lowercase()?.takeIf { Regex("[a-z0-9]{2,5}").matches(it) } ?: "m4a"
        // I messaggi vocali di WhatsApp sono Ogg con un'estensione che molti server rifiutano.
        return "audio." + if (e in setOf("opus", "oga")) "ogg" else e
    }
    fun multipart(boundary: String, fields: List<Pair<String, String>>, name: String, mime: String, data: ByteArray): ByteArray {
        val type = mime.takeIf { Regex("[A-Za-z0-9.+-]+/[A-Za-z0-9.+-]+").matches(it) } ?: "application/octet-stream"
        val head = (fields.joinToString("") { (k, v) -> "--$boundary\r\nContent-Disposition: form-data; name=\"$k\"\r\n\r\n$v\r\n" } + "--$boundary\r\nContent-Disposition: form-data; name=\"file\"; filename=\"$name\"\r\nContent-Type: $type\r\n\r\n").toByteArray()
        val tail = "\r\n--$boundary--\r\n".toByteArray()
        return ByteArray(head.size + data.size + tail.size).also { head.copyInto(it); data.copyInto(it, head.size); tail.copyInto(it, head.size + data.size) }
    }
    fun transcribeCall(base: String, model: String, key: String, name: String, mime: String, data: ByteArray, lang: String, prompt: String, timeoutMs: Int, boundary: String = "autodroid-" + newId() + newId()): HttpCall {
        if (data.isEmpty()) fail(tr("Il file audio è vuoto", "The audio file is empty"))
        if (model.isBlank()) fail(tr("Manca il modello per la trascrizione. ", "The transcription model is missing. ") + PAGE)
        // Whisper usa il codice generico per il norvegese e non conosce le varianti regionali.
        val l = lang.substringBefore('-').lowercase().let { if (it == "nb" || it == "nn") "no" else it }
        val f = listOfNotNull("model" to model.trim(), "response_format" to "json", if (lang == "auto") null else "language" to l, if (prompt.isBlank()) null else "prompt" to prompt.trim().take(1000)).map { (k, v) -> k to if (k == "prompt") v else v.replace(Regex("[\\r\\n]+"), " ") }
        val h = listOf("Content-Type" to "multipart/form-data; boundary=$boundary", "Accept" to "application/json") + if (key.isBlank()) emptyList() else listOf("Authorization" to "Bearer " + key.trim())
        return HttpCall(endpoint(base, "/v1/audio/transcriptions"), "POST", h, multipart(boundary, f, name, mime, data), timeoutMs, follow = false)
    }
    fun transcribed(r: HttpReply): String = (answer(r)["text"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim() ?: fail(unreadable())

    // ---- comune ----

    val PAGE get() = tr("Controlla Impostazioni → Testo, traduzione e trascrizione", "Check Settings → Text, translation and transcription")
    private fun unreadable() = tr("Il server ha risposto in un formato non riconosciuto", "The server replied in an unknown format")
    private fun json(s: String) = runCatching { Json.parseToJsonElement(s) as JsonObject }.getOrNull()
    private fun answer(r: HttpReply): JsonObject = if (r.code in 200..299) json(r.body) ?: fail(unreadable()) else fail(explain(r))
    fun explain(r: HttpReply): String {
        val o = json(r.body); fun s(e: JsonElement?) = (e as? JsonPrimitive)?.contentOrNull.orEmpty()
        val m = ((o?.get("error") as? JsonObject)?.let { s(it["message"]) } ?: s(o?.get("error"))).ifEmpty { s(o?.get("detail")) }.replace(Regex("\\s+"), " ").trim().take(300)
        val why = when (r.code) {
            in 300..399 -> tr("Il server rimanda a un altro indirizzo: usa quello definitivo", "The server redirects elsewhere: use the final address"); 401, 403 -> tr("Il server ha rifiutato la chiave o la richiesta", "The server rejected the key or the request")
            404 -> tr("A questo indirizzo il servizio non c'è, oppure il modello non esiste", "No such service at this address, or the model does not exist"); 413 -> tr("Il contenuto è troppo grande per il server", "The content is too large for the server"); 429 -> tr("Troppe richieste, o credito esaurito", "Too many requests, or out of credit")
            in 500..599 -> tr("Il server ha un problema", "The server has a problem") + " (${r.code})"; else -> tr("Il server ha risposto con un errore", "The server returned an error") + " ${r.code}"
        }
        return if (m.isEmpty()) why else "$why: $m"
    }
}
