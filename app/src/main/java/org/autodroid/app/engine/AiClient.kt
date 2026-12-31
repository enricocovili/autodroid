package org.autodroid.app.engine

import java.io.IOException
import java.net.ConnectException
import java.net.UnknownHostException
import kotlinx.coroutines.delay
import kotlinx.serialization.json.*
import org.autodroid.app.core.*

// Nessun import Android: provato in JVM contro un server finto.

/** [provider]: vedi [AiProviders]. [token], se c'è, sostituisce la chiave: dà un accesso ancora valido a ogni richiesta. */
class AiConfig(val provider: String, val base: String, val key: String, val model: String, val token: (suspend () -> String)? = null) {
    /** Stesso servizio e stesso accesso: una conversazione iniziata altrove non può continuare qui. */
    fun same(o: AiConfig) = provider == o.provider && base == o.base && key == o.key && model == o.model
}
/** [error]: il modello ha scritto valori illeggibili; si rimanda a lui senza eseguire nulla. */
class AiUse(val id: String, val name: String, val input: JsonObject, val error: String? = null)
class AiReply(val text: String, val uses: List<AiUse>, val tokensIn: Int, val tokensOut: Int)
class AiResult(val use: AiUse, val text: String, val error: Boolean)

/**
 * Una conversazione con un modello. I messaggi si aggiungono soltanto, e le risposte si rimandano intere:
 * Claude rifiuta una cronologia modificata.
 */
class AiChat(private val cfg: AiConfig, private val system: String, private val tools: List<AiTool> = emptyList(), private val schema: JsonObject? = null, private val effort: String = "medium", private val io: suspend (HttpCall) -> HttpReply) {
    private val provider = AiProviders.of(cfg.provider) ?: throw AiError(tr("Servizio AI sconosciuto", "Unknown AI service"))
    private val wire = provider.wire; private val claude = wire == AiWire.CLAUDE
    private var fit = known[fitKey] ?: AiFit(provider.level)
    private val fitKey get() = "${cfg.provider}|${cfg.base}|${cfg.model}"
    private val messages = ArrayList<JsonElement>()

    fun user(text: String) { messages += buildJsonObject { put("role", "user"); put("content", text) } }
    /** Tutti i risultati di un turno vanno in un solo messaggio, nello stesso ordine delle richieste. */
    fun results(l: List<AiResult>) {
        if (claude) messages += buildJsonObject { put("role", "user"); putJsonArray("content") { for (r in l) addJsonObject { put("type", "tool_result"); put("tool_use_id", r.use.id); put("content", r.text.ifEmpty { "ok" }); if (r.error) put("is_error", true) } } }
        else if (wire == AiWire.CHAT) messages += OpenAi.chatResults(l)
        else if (wire == AiWire.RESPONSES) messages += OpenAi.responsesResults(l)
        else for (r in l) messages += buildJsonObject { put("role", "tool"); put("tool_name", r.use.name); put("content", (if (r.error) "ERROR: " else "") + r.text.ifEmpty { "ok" }) }
    }

    suspend fun send(): AiReply {
        var o = post(); 
        // Capita di rado e la documentazione consiglia di rifare la richiesta: quel contenuto non va usato.
        if (claude && o.str("stop_reason") == "schema_enforcement_failed") o = post()
        return when (wire) { AiWire.CLAUDE -> readClaude(o); AiWire.OLLAMA -> readOllama(o); AiWire.CHAT -> OpenAi.readChat(o) { messages += it }; AiWire.RESPONSES -> OpenAi.readResponses(cfg, o) { messages += it } }
    }

    private fun readClaude(o: JsonObject): AiReply {
        when (val r = o.str("stop_reason")) {
            "end_turn", "tool_use", "stop_sequence" -> {}
            "refusal" -> throw AiError(tr("Claude ha rifiutato la richiesta per motivi di sicurezza", "Claude declined the request for safety reasons"))
            "max_tokens", "model_context_window_exceeded" -> throw AiError(tr("Risposta interrotta: il testo è troppo lungo", "Reply cut short: the text is too long"))
            "schema_enforcement_failed" -> throw AiError(tr("L'AI non è riuscita a rispettare i dati richiesti: semplifica istruzioni e campi", "The AI could not match the requested data: simplify the instructions and fields"))
            else -> throw AiError(tr("Risposta non completa", "Incomplete reply") + ": $r")
        }
        val content = o["content"] as? JsonArray ?: throw AiError(tr("Risposta non leggibile", "Unreadable reply"))
        messages += buildJsonObject { put("role", "assistant"); put("content", content) }
        val blocks = content.filterIsInstance<JsonObject>(); val texts = blocks.filter { it.str("type") == "text" }.map { it.str("text") }
        val uses = if (o.str("stop_reason") == "tool_use") blocks.filter { it.str("type") == "tool_use" }.map { AiUse(it.str("id"), it.str("name"), it["input"] as? JsonObject ?: JsonObject(emptyMap())) } else emptyList()
        val u = o["usage"] as? JsonObject
        return AiReply(if (schema != null) texts.lastOrNull().orEmpty() else texts.joinToString("").trim(), uses, u.int("input_tokens") + u.int("cache_read_input_tokens") + u.int("cache_creation_input_tokens"), u.int("output_tokens"))
    }

    private fun readOllama(o: JsonObject): AiReply {
        if (o.str("done_reason") == "length") throw AiError(tr("Risposta interrotta: il testo è troppo lungo", "Reply cut short: the text is too long"))
        val m = o["message"] as? JsonObject ?: throw AiError(tr("Risposta non leggibile", "Unreadable reply")); messages += m
        val uses = (m["tool_calls"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonObject)?.get("function") as? JsonObject }.mapIndexed { i, f -> AiUse("$i", f.str("name"), f["arguments"] as? JsonObject ?: JsonObject(emptyMap())) }
        return AiReply(m.str("content").trim(), uses, o.int("prompt_eval_count"), o.int("eval_count"))
    }

    private fun request(key: String): HttpCall {
        // Gli eventi di una risposta lunga occupano molto più del testo che portano.
        fun call(path: String, body: JsonObject) = HttpCall(cfg.base.trimEnd('/') + path, "POST", headers(cfg, key) + ("content-type" to "application/json"), body.toString().toByteArray(), 300_000, follow = false, maxBytes = 30_000_000)
        if (wire == AiWire.CHAT) return call("/chat/completions", OpenAi.chat(cfg, provider, system, messages, tools, schema, effort, fit))
        if (wire == AiWire.RESPONSES) return call("/responses", OpenAi.responses(cfg, provider, system, messages, tools, schema, effort, fit))
        val body = if (claude) buildJsonObject {
            put("model", cfg.model); put("max_tokens", 16000); put("system", system); put("messages", JsonArray(messages))
            putJsonObject("output_config") { put("effort", effort); schema?.let { putJsonObject("format") { put("type", "json_schema"); put("schema", it) } } }
            if (tools.isNotEmpty()) putJsonArray("tools") { for (t in tools) addJsonObject { put("name", t.name); put("description", t.desc); if (t.strict) put("strict", true); put("input_schema", t.schema) } }
            if (fallback) put("fallbacks", "default")
        } else buildJsonObject {
            put("model", cfg.model); put("stream", false)
            putJsonArray("messages") { addJsonObject { put("role", "system"); put("content", system) }; messages.forEach { add(it) } }
            schema?.let { put("format", it); putJsonObject("options") { put("temperature", 0) } }
            if (tools.isNotEmpty()) putJsonArray("tools") { for (t in tools) addJsonObject { put("type", "function"); putJsonObject("function") { put("name", t.name); put("description", t.desc); put("parameters", t.schema) } } }
        }
        return HttpCall(cfg.base.trimEnd('/') + if (claude) "/v1/messages" else "/api/chat", "POST", headers(cfg, key) + (if (fallback) listOf("anthropic-beta" to "server-side-fallback-2026-07-01") else emptyList()) + ("content-type" to "application/json"), body.toString().toByteArray(), if (claude) 180_000 else 300_000, follow = false)
    }
    /** Se un filtro di sicurezza rifiuta per errore, un altro modello Claude completa la richiesta. Haiku non lo prevede. */
    private val fallback = claude && (cfg.model.startsWith("claude-opus-5") || cfg.model.startsWith("claude-sonnet-5-"))

    private suspend fun post(): JsonObject {
        var wait = 2000L; var i = 0
        while (true) {
            val last = i == 2; val key = cfg.token?.invoke() ?: cfg.key
            val r = try { io(request(key)) } catch (e: IOException) {
                // Solo se la richiesta non è mai arrivata: dopo una scadenza potrebbe essere già stata eseguita e pagata.
                if (last || !(e is ConnectException || e is UnknownHostException)) throw e
                i++; delay(wait); wait *= 3; continue
            }
            if (r.code in 200..299) {
                val o = if (wire == AiWire.RESPONSES) OpenAi.stream(r.body) ?: throw AiError(tr("La risposta si è interrotta a metà", "The reply was interrupted")) else jsonObject(r.body) ?: throw AiError(OpenAi.unreadable())
                if (wire == AiWire.CHAT && "choices" !in o && "error" in o) throw AiError(AiErrors.explain(cfg, r))
                known[fitKey] = fit; return o
            }
            // Ogni passo toglie qualcosa dalla richiesta, quindi i tentativi finiscono.
            val less = if (wire == AiWire.CHAT || wire == AiWire.RESPONSES) OpenAi.simpler(cfg, provider, r, schema != null, effort, fit) else null
            if (less != null) { fit = less; continue }
            val after = r.headers["retry-after"]?.toDoubleOrNull()?.times(1000)?.toLong()
            if (last || r.code !in setOf(429, 500, 502, 503, 504, 529) || (after ?: 0) > 60_000 || AiErrors.final(r)) throw AiError(AiErrors.explain(cfg, r, key))
            i++; delay(after?.coerceAtLeast(500) ?: wait); wait *= 3
        }
    }

    companion object {
        const val CLAUDE = "https://api.anthropic.com"
        /** Per indirizzo e modello, finché l'app resta aperta: evita di ripetere richieste già rifiutate. */
        private val known = java.util.concurrent.ConcurrentHashMap<String, AiFit>()
        /** Unico punto da cui una chiave parte: l'indirizzo accanto è sempre quello della stessa configurazione. */
        private fun headers(c: AiConfig, key: String): List<Pair<String, String>> = when {
            c.provider == "ollama" || key.isEmpty() -> emptyList()
            !AiProviders.safe(c.base) -> throw AiError(AiProviders.PLAIN)
            c.provider == "claude" -> listOf("x-api-key" to key, "anthropic-version" to "2026-10-21")
            else -> listOf("authorization" to "Bearer $key")
        }

        /** Elenco dei modelli disponibili: verifica chiave e indirizzo senza consumare credito. Vuoto se il servizio non lo offre. */
        suspend fun models(c: AiConfig, io: suspend (HttpCall) -> HttpReply): List<String> {
            val p = AiProviders.of(c.provider) ?: return emptyList(); val h = headers(c, c.token?.invoke() ?: c.key)
            suspend fun get(path: String) = io(HttpCall(c.base.trimEnd('/') + path, headers = h, timeoutMs = 20_000, follow = false, maxBytes = 20_000_000))
            // L'elenco di OpenRouter è pubblico: la chiave si verifica a parte.
            if (c.provider == "openrouter") get("/key").let { if (it.code !in 200..299) throw AiError(AiErrors.explain(c, it)) }
            val r = get(when (p.wire) { AiWire.CLAUDE -> "/v1/models?limit=100"; AiWire.OLLAMA -> "/api/tags"; else -> "/models" })
            if (c.provider == "custom" && r.code in setOf(404, 405, 501)) return emptyList()
            if (r.code !in 200..299) throw AiError(AiErrors.explain(c, r))
            val o = jsonObject(r.body); val gpt = c.provider == "chatgpt"
            val l = o?.get(if (p.wire == AiWire.OLLAMA || gpt) "models" else "data") as? JsonArray ?: throw AiError(tr("A questo indirizzo non risponde un servizio AI", "No AI service answers at this address"))
            return l.filterIsInstance<JsonObject>().filter { usable(c, it) }.mapNotNull { it.str(when { p.wire == AiWire.OLLAMA -> "name"; gpt -> "slug"; else -> "id" }).ifEmpty { null } }
        }
        /** Dove il servizio lo dice, solo modelli che conversano e usano strumenti: gli altri fallirebbero nell'agente e nell'assistente. */
        private fun usable(c: AiConfig, m: JsonObject): Boolean = when (c.provider) {
            "claude", "ollama", "custom" -> true
            "chatgpt" -> m.str("visibility").let { it.isEmpty() || it == "list" }
            "openrouter" -> "supported_parameters" !in m || m.arr("supported_parameters").any { (it as? JsonPrimitive)?.contentOrNull == "tools" }
            "mistral" -> m.obj("capabilities")?.let { it.str("completion_chat") != "false" && it.str("function_calling") != "false" } ?: true
            else -> m.str("active") != "false" && !AiProviders.NOT_CHAT.containsMatchIn(m.str("id"))
        }
    }
}
