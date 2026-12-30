package org.autodroid.app.engine

import android.webkit.MimeTypeMap
import java.io.IOException
import org.autodroid.app.core.*
import org.autodroid.app.engine.Kit.action
import org.autodroid.app.engine.Kit.io
import org.autodroid.app.engine.Kit.need
import org.autodroid.app.engine.Kit.required
import org.autodroid.app.engine.Kit.save

private fun server(k: String, what: String) = Store.setting(k).trim().ifEmpty { fail(what + ". " + LanguageApi.PAGE) }
private val other = setOf("other")
private fun Args.lang(k: String) = LanguageApi.code(this[k], this["${k}_other"])

internal fun languageActions() {
    val L = LanguageApi.LANGS
    action("translate", Cat.DATA, "Traduci testo", "Translate text", multi("text", "Testo", "Text"), choice("service", "Servizio", "Service", "server|Server di traduzione|Translation server", "ai|Servizio AI configurato|Configured AI service"),
        choice("from", "Dalla lingua", "From language", "auto|Riconosci da solo|Detect automatically", *L), text("from_other", "Codice della lingua di partenza", "Source language code", hint = "ca", showIf = "from" to other),
        choice("to", "Alla lingua", "To language", *L), text("to_other", "Codice della lingua di arrivo", "Target language code", hint = "ca", showIf = "to" to other),
        variable("var", "Traduzione nella variabile", "Translation to variable"), variable("var_from", "Lingua di partenza nella variabile", "Source language to variable")) { a ->
        val t = a.required("text"); val from = a.lang("from"); val to = a.lang("to")
        val (out, src) = if (a["service"] == "ai") { need(Need.AI); Ai.guarded { LanguageApi.aiTranslate(Ai.config()!!, t, from, to, Ai::call) } }
        else { val c = LanguageApi.translateCall(server("translate_url", tr("Nessun server di traduzione configurato", "No translation server configured")), Store.setting("translate_token"), t, from, to); LanguageApi.translated(net { HttpClient.send(c) }, from) }
        a.save(out); a.save(src, "var_from")
    }
    action("transcribe", Cat.AUDIO, "Trascrivi audio", "Transcribe audio", text("path", "File audio", "Audio file", hint = "note/vocale.m4a"), choice("lang", "Lingua parlata", "Spoken language", "auto|Riconosci da sola|Detect automatically", *L), text("lang_other", "Codice della lingua", "Language code", hint = "ca", showIf = "lang" to other),
        text("prompt", "Nomi e parole insolite, facoltativo", "Unusual names and words, optional"), numb("timeout", "Tempo massimo (secondi)", "Timeout (seconds)", "300"), variable()) { a ->
        val url = server("stt_url", tr("Nessun server di trascrizione configurato", "No transcription server configured")); val lang = a.lang("lang"); val path = a.required("path")
        val (name, mime, data) = io { try { Files.read(path, LanguageApi.MAX_AUDIO) } catch (e: IOException) { fail(tr("Errore sul file", "File error") + ": ${e.message?.take(200)}") } catch (e: SecurityException) { fail(tr("Accesso al file negato", "File access denied")) } }
        val c = LanguageApi.transcribeCall(url, Store.setting("stt_model"), Store.setting("stt_token"), LanguageApi.audioName(name, MimeTypeMap.getSingleton().getExtensionFromMimeType(mime)), mime, data, lang, a["prompt"], (a.num("timeout", 300.0) * 1000).coerceIn(5_000.0, 1_800_000.0).toInt())
        a.save(LanguageApi.transcribed(net { HttpClient.send(c) }))
    }
}
