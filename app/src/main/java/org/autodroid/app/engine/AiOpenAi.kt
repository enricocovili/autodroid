package org.autodroid.app.engine

import kotlinx.serialization.json.*
import org.autodroid.app.core.*

// Nessun import Android: provato in JVM contro un server finto.

internal fun JsonObject?.str(k: String) = (this?.get(k) as? JsonPrimitive)?.contentOrNull.orEmpty()
internal fun JsonObject?.int(k: String) = (this?.get(k) as? JsonPrimitive)?.intOrNull ?: 0
internal fun JsonObject?.obj(k: String) = this?.get(k) as? JsonObject
internal fun JsonObject?.arr(k: String) = (this?.get(k) as? JsonArray).orEmpty()
internal fun jsonObject(s: String) = runCatching { Json.parseToJsonElement(s) as JsonObject }.getOrNull()

/** Ciò che un modello ha dimostrato di accettare: i servizi compatibili con OpenAI non lo sono mai fino in fondo. */
internal data class AiFit(val level: Int, val effort: Boolean = true, val cap: Boolean = true)

/** Formati di OpenAI: Chat Completions, usato da quasi tutti gli altri servizi, e Responses. */
internal object OpenAi {
    /** Come il limite inviato a Claude: una risposta che non finisce mai non deve costare senza fine. */
    private const val CAP = 16_000
    private val REASONING = Regex("(gpt-([5-9]|\\d\\d)|o\\d).*")

    /** «Normale» è il valore predefinito di ogni servizio: non si invia, così i modelli che non ragionano lo accettano. */
    private fun effort(c: AiConfig, effort: String): String? = when {
        effort != "low" && effort != "high" || c.provider == "custom" -> null
        // «low» è ammesso solo da alcuni modelli di Mistral.
        c.provider == "mistral" && effort == "low" -> null
        c.provider == "openai" && !REASONING.matches(c.model) -> null
        else -> effort
    }
    private fun guide(schema: JsonObject) = "\nReply with only a JSON object, with no other text, that matches this JSON Schema:\n$schema"

    // ---- Chat Completions ----

    fun chat(c: AiConfig, p: AiProvider, system: String, messages: List<JsonElement>, tools: List<AiTool>, schema: JsonObject?, effort: String, fit: AiFit) = buildJsonObject {
        put("model", c.model); put("stream", false); if (p.cap != null && fit.cap) put(p.cap, CAP)
        // Lo schema sta anche nelle istruzioni: diversi servizi ignorano in silenzio response_format.
        putJsonArray("messages") { addJsonObject { put("role", "system"); put("content", if (schema == null) system else system + guide(schema)) }; messages.forEach { add(it) } }
        if (fit.effort) effort(c, effort)?.let { e -> if (c.provider == "openrouter") putJsonObject("reasoning") { put("effort", e) } else put("reasoning_effort", e) }
        if (schema != null && fit.level == 2) {
            putJsonObject("response_format") { put("type", "json_schema"); putJsonObject("json_schema") { put("name", "answer"); put("strict", true); put("schema", schema) } }
            // Lo stesso modello è offerto da più fornitori, e non tutti impongono lo schema.
            if (c.provider == "openrouter") putJsonObject("provider") { put("require_parameters", true) }
        } else if (schema != null && fit.level == 1) putJsonObject("response_format") { put("type", "json_object") }
        if (tools.isNotEmpty()) putJsonArray("tools") { for (t in tools) addJsonObject { put("type", "function"); putJsonObject("function") { put("name", t.name); put("description", t.desc); put("parameters", t.schema) } } }
    }
    fun chatResults(l: List<AiResult>) = l.map { r -> buildJsonObject { put("role", "tool"); put("tool_call_id", r.use.id); put("content", text(r)) } }
    private fun text(r: AiResult) = (if (r.error) "ERROR: " else "") + r.text.ifEmpty { "ok" }

    /** [keep] riceve il messaggio da rimandare. Resta intero: il ragionamento e le firme di DeepSeek, Gemini, Mistral e OpenRouter vanno restituiti come sono arrivati. */
    fun readChat(o: JsonObject, keep: (JsonElement) -> Unit): AiReply {
        val c = o.arr("choices").firstOrNull() as? JsonObject; val m = c.obj("message") ?: throw AiError(unreadable())
        val end = c.str("finish_reason")
        if (m.str("refusal").isNotBlank() || end == "content_filter") throw refused(m.str("refusal"))
        c.obj("error")?.let { throw AiError(tr("Il servizio AI ha risposto con un errore", "The AI service returned an error") + " (${it.str("message").take(300)})") }
        when (end) {
            "stop", "tool_calls", "function_call", "eos", "" -> {}
            "length", "model_length" -> throw cut()
            else -> throw AiError(tr("Risposta non completa", "Incomplete reply") + ": $end")
        }
        // Alcuni server non danno un id alle chiamate, ma lo pretendono nei risultati.
        val calls = m.arr("tool_calls").filterIsInstance<JsonObject>().map { t -> if (t.str("id").isEmpty()) JsonObject(t + ("id" to JsonPrimitive("call_" + newId().replace("-", "")))) else t }
        val back = m.filter { (k, v) -> k == "content" || v !is JsonNull && k != "tool_calls" } + ("role" to JsonPrimitive("assistant"))
        keep(JsonObject(if (calls.isEmpty()) back else back + ("tool_calls" to JsonArray(calls))))
        val u = o.obj("usage")
        return AiReply(content(m["content"]), calls.map { t -> t.obj("function").let { f -> use(t.str("id"), f.str("name"), f?.get("arguments")) } }, u.int("prompt_tokens"), u.int("completion_tokens"))
    }
    private val THINK = Regex("^\\s*<think>.*?</think>", RegexOption.DOT_MATCHES_ALL)
    private fun content(e: JsonElement?): String = when (e) {
        // Mistral separa il ragionamento dal testo in un elenco; i server locali a volte lo lasciano dentro il testo.
        is JsonArray -> e.filterIsInstance<JsonObject>().filter { it.str("type") == "text" }.joinToString("") { it.str("text") }.trim()
        is JsonPrimitive -> e.contentOrNull.orEmpty().replace(THINK, "").trim()
        else -> ""
    }
    /** Gli argomenti arrivano come testo. Se non si leggono lo strumento non parte: con valori mancanti farebbe altro da ciò che il modello voleva. */
    private fun use(id: String, name: String, args: JsonElement?): AiUse {
        val s = (args as? JsonPrimitive)?.contentOrNull.orEmpty(); val o = args as? JsonObject ?: if (s.isBlank()) JsonObject(emptyMap()) else jsonObject(s)
        return AiUse(id, name, o ?: JsonObject(emptyMap()), if (o == null) "The arguments are not a valid JSON object: call the tool again" else null)
    }

    // ---- Responses ----

    fun responses(c: AiConfig, p: AiProvider, system: String, messages: List<JsonElement>, tools: List<AiTool>, schema: JsonObject?, effort: String, fit: AiFit) = buildJsonObject {
        put("model", c.model); put("instructions", if (schema != null && fit.level < 2) system + guide(schema) else system); put("input", JsonArray(messages))
        // Il piano ChatGPT li pretende entrambi. Con la chiave, store falso evita che OpenAI conservi la conversazione.
        put("store", false); put("stream", true); if (p.cap != null && fit.cap) put(p.cap, CAP)
        if (fit.effort) effort(c, effort)?.let { putJsonObject("reasoning") { put("effort", it) } }
        if (schema != null && fit.level == 2) putJsonObject("text") { putJsonObject("format") { put("type", "json_schema"); put("name", "answer"); put("strict", true); put("schema", schema) } }
        if (tools.isNotEmpty()) {
            val l = JsonArray(tools.map { t -> buildJsonObject { put("type", "function"); put("name", t.name); put("description", t.desc); put("strict", t.strict); put("parameters", t.schema) } })
            // Il piano ChatGPT accetta le funzioni solo dentro un gruppo.
            if (c.provider == "chatgpt") putJsonArray("tools") { addJsonObject { put("type", "namespace"); put("name", "autodroid"); put("description", "Actions on the user's phone"); put("tools", l) } } else put("tools", l)
        }
    }
    fun responsesResults(l: List<AiResult>) = l.map { r -> buildJsonObject { put("type", "function_call_output"); put("call_id", r.use.id); put("output", text(r)) } }

    /** Dal flusso di eventi alla risposta finale; null se si è interrotto prima. */
    fun stream(body: String): JsonObject? {
        val items = java.util.TreeMap<Int, JsonElement>(); var end: JsonObject? = null
        for (l in body.lineSequence()) {
            if (!l.startsWith("data:")) continue
            val e = jsonObject(l.substring(5)) ?: continue
            when (e.str("type")) {
                "response.output_item.done" -> e["item"]?.let { items[e.int("output_index")] = it }
                "response.completed", "response.incomplete", "response.failed" -> end = e.obj("response")
                "error" -> end = buildJsonObject { put("status", "failed"); put("error", e.obj("error") ?: e) }
            }
        }
        val r = end ?: return null
        return if (r.arr("output").isEmpty() && items.isNotEmpty()) JsonObject(r + ("output" to JsonArray(items.values.toList()))) else r
    }
    fun readResponses(c: AiConfig, o: JsonObject, keep: (JsonElement) -> Unit): AiReply {
        when (val s = o.str("status")) {
            "completed" -> {}
            "failed" -> throw AiError(AiErrors.explain(c, HttpReply(200, emptyMap(), JsonObject(mapOf("error" to (o["error"] ?: JsonNull))).toString(), 0, "")))
            "incomplete" -> throw if (o.obj("incomplete_details").str("reason") == "content_filter") refused("") else cut()
            else -> throw AiError(tr("Risposta non completa", "Incomplete reply") + ": $s")
        }
        val out = o.arr("output").filterIsInstance<JsonObject>()
        val parts = out.filter { it.str("type") == "message" }.flatMap { it.arr("content") }.filterIsInstance<JsonObject>()
        parts.firstOrNull { it.str("type") == "refusal" }?.let { throw refused(it.str("refusal")) }
        out.forEach(keep); val u = o.obj("usage")
        return AiReply(parts.filter { it.str("type") == "output_text" }.joinToString("") { it.str("text") }.trim(), out.filter { it.str("type") == "function_call" }.map { use(it.str("call_id"), it.str("name"), it["arguments"]) }, u.int("input_tokens"), u.int("output_tokens"))
    }

    // ---- comune ----

    private fun refused(why: String) = AiError(tr("Il modello ha rifiutato la richiesta", "The model declined the request") + if (why.isBlank()) "" else " (${why.take(300)})")
    private fun cut() = AiError(tr("Risposta interrotta: il testo è troppo lungo", "Reply cut short: the text is too long"))
    fun unreadable() = tr("Risposta non leggibile", "Unreadable reply")

    /** Che cosa togliere dopo un rifiuto, oppure null se il motivo è un altro. Una richiesta rifiutata così non si paga. */
    fun simpler(c: AiConfig, p: AiProvider, r: HttpReply, schema: Boolean, effort: String, f: AiFit): AiFit? {
        if (r.code !in setOf(400, 404, 422)) return null
        val m = r.body.lowercase(); val nowhere = r.code == 404 && c.provider == "openrouter" && "no endpoints" in m
        if (r.code == 404 && !nowhere || Regex("model.{0,60}(not exist|not found)|(unknown|invalid) model|api[ _-]?key|context.?(length|window|size)|maximum context|too long").containsMatchIn(m)) return null
        return when {
            f.effort && effort(c, effort) != null && (nowhere && schema || Regex("reason|effort|think").containsMatchIn(m)) -> f.copy(effort = false)
            f.cap && p.cap != null && Regex("max_(completion_|output_)?tokens").containsMatchIn(m) -> f.copy(cap = false)
            schema && f.level > 0 -> f.copy(level = if (p.wire == AiWire.RESPONSES) 0 else f.level - 1)
            else -> null
        }
    }
}

/** Errori dei servizi in parole comprensibili. */
internal object AiErrors {
    private val CREDIT = setOf("insufficient_quota", "credit_balance_exhausted", "organization_spend_limit_exceeded", "project_spend_limit_exceeded", "api_key_spend_limit_exceeded", "organization_usage_limit_exceeded")
    private const val PLAN = "subscription_sharing_usage_limit_exceeded"
    /** Gemini a volte risponde con un elenco che contiene l'errore. */
    private fun root(s: String): JsonObject? = runCatching { Json.parseToJsonElement(s) }.getOrNull().let { (it as? JsonArray)?.firstOrNull() as? JsonObject ?: it as? JsonObject }
    /** Codice e tipo, dove il servizio li indica: più precisi dello stato HTTP. */
    private fun codes(o: JsonObject?) = o.obj("error").let { listOf(it.str("code"), it.str("type")) }
    /** Ripetere non serve: finché l'utente non interviene la risposta sarà la stessa. */
    fun final(r: HttpReply) = codes(root(r.body)).any { it in CREDIT || it == PLAN }

    fun explain(c: AiConfig, r: HttpReply, key: String = c.key): String {
        val o = root(r.body); val e = o.obj("error"); val codes = codes(o)
        var m = listOf(e.str("message"), o.str("error"), o.str("message"), o.str("detail"), (o.arr("detail").firstOrNull() as? JsonObject).str("msg")).firstOrNull { it.isNotEmpty() }.orEmpty()
        // Un server può ripetere la chiave ricevuta: il messaggio finisce nel registro e nello storico.
        if (key.isNotEmpty()) m = m.replace(key, "••••")
        m = m.take(300); val gpt = c.provider == "chatgpt"
        // Un errore può arrivare dentro una risposta 200: il vero stato è nel codice.
        val code = if (r.code == 200) e.int("code").takeIf { it >= 400 } ?: if ("rate_limit_exceeded" in codes) 429 else if ("server_error" in codes) 500 else 200 else r.code
        val why = when {
            PLAN in codes -> return tr("Hai raggiunto il limite del piano ChatGPT, o quello che hai dato ad AutoDroid: controlla su chatgpt.com/settings/usage", "You reached the limit of your ChatGPT plan, or the one you gave AutoDroid: check chatgpt.com/settings/usage")
            "subscription_sharing_user_not_eligible" in codes -> return tr("Il tuo account ChatGPT, o chi lo gestisce, non permette di usare il piano nelle altre app", "Your ChatGPT account, or whoever manages it, does not allow using the plan in other apps")
            gpt && code == 401 -> tr("L'accesso a ChatGPT non è più valido: accedi di nuovo in Impostazioni → Intelligenza artificiale", "The ChatGPT sign-in is no longer valid: sign in again in Settings → Artificial intelligence")
            codes.any { it in CREDIT } || code == 402 -> tr("Credito esaurito o problema di pagamento", "Out of credit or billing problem")
            // Gemini segnala una chiave errata con 400.
            code == 401 || code == 400 && "api key" in m.lowercase() -> tr("Chiave API non valida", "Invalid API key")
            // OpenRouter usa 403 anche per moderazione, limiti di spesa e aree escluse.
            code == 403 && (gpt || c.provider == "openrouter") -> tr("Il servizio non permette questa richiesta", "The service does not allow this request")
            code == 403 -> tr("Questa chiave non ha il permesso richiesto", "This key lacks the required permission")
            code == 404 -> tr("Modello o indirizzo inesistente", "Model or address not found") + ": ${c.model}"
            code == 413 -> tr("Il testo è troppo lungo per questo servizio", "The text is too long for this service")
            code == 429 -> tr("Troppe richieste o limite di spesa raggiunto", "Too many requests or spending limit reached")
            code in setOf(500, 502, 503, 504, 529) -> tr("Il servizio AI non è disponibile in questo momento", "The AI service is unavailable right now")
            code in 300..399 -> tr("Il server rimanda a un altro indirizzo: usa quello definitivo", "The server redirects elsewhere: use the final address")
            else -> tr("Il servizio AI ha risposto con un errore", "The AI service returned an error") + if (code == 200) "" else " $code"
        }
        return if (m.isEmpty()) why else "$why ($m)"
    }
}
