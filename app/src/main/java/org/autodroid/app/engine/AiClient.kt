package org.autodroid.app.engine

import java.io.IOException
import java.net.ConnectException
import java.net.UnknownHostException
import kotlinx.coroutines.delay
import kotlinx.serialization.json.*
import org.autodroid.app.core.*

// Nessun import Android: provato in JVM contro un server finto.

/** [provider]: «claude» oppure «ollama». */
class AiConfig(val provider: String, val base: String, val key: String, val model: String)
class AiUse(val id: String, val name: String, val input: JsonObject)
class AiReply(val text: String, val uses: List<AiUse>, val tokensIn: Int, val tokensOut: Int)
class AiResult(val use: AiUse, val text: String, val error: Boolean)

/**
 * Una conversazione con un modello. I messaggi si aggiungono soltanto, e le risposte si rimandano intere:
 * Claude rifiuta una cronologia modificata.
 */
class AiChat(private val cfg: AiConfig, private val system: String, private val tools: List<AiTool> = emptyList(), private val schema: JsonObject? = null, private val effort: String = "medium", private val io: suspend (HttpCall) -> HttpReply) {
    private val claude = cfg.provider == "claude"
    private val messages = ArrayList<JsonElement>()

    fun user(text: String) { messages += buildJsonObject { put("role", "user"); put("content", text) } }
    /** Tutti i risultati di un turno vanno in un solo messaggio, nello stesso ordine delle richieste. */
    fun results(l: List<AiResult>) {
        if (claude) messages += buildJsonObject { put("role", "user"); putJsonArray("content") { for (r in l) addJsonObject { put("type", "tool_result"); put("tool_use_id", r.use.id); put("content", r.text.ifEmpty { "ok" }); if (r.error) put("is_error", true) } } }
        else for (r in l) messages += buildJsonObject { put("role", "tool"); put("tool_name", r.use.name); put("content", (if (r.error) "ERROR: " else "") + r.text.ifEmpty { "ok" }) }
    }

    suspend fun send(): AiReply {
        var o = post(); 
        // Capita di rado e la documentazione consiglia di rifare la richiesta: quel contenuto non va usato.
        if (claude && o.str("stop_reason") == "schema_enforcement_failed") o = post()
        return if (claude) readClaude(o) else readOllama(o)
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

    private fun request(): HttpCall {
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
        return HttpCall(cfg.base.trimEnd('/') + if (claude) "/v1/messages" else "/api/chat", "POST", headers(cfg) + (if (fallback) listOf("anthropic-beta" to "server-side-fallback-2026-07-01") else emptyList()) + ("content-type" to "application/json"), body.toString().toByteArray(), if (claude) 180_000 else 300_000, follow = false)
    }
    /** Se un filtro di sicurezza rifiuta per errore, un altro modello Claude completa la richiesta. Haiku non lo prevede. */
    private val fallback = claude && (cfg.model.startsWith("claude-opus-5") || cfg.model.startsWith("claude-sonnet-5-"))

    private suspend fun post(): JsonObject {
        var wait = 2000L
        repeat(3) { i ->
            val last = i == 2
            val r = try { io(request()) } catch (e: IOException) {
                // Solo se la richiesta non è mai arrivata: dopo una scadenza potrebbe essere già stata eseguita e pagata.
                if (last || !(e is ConnectException || e is UnknownHostException)) throw e
                delay(wait); wait *= 3; return@repeat
            }
            if (r.code in 200..299) return parse(r.body) ?: throw AiError(tr("Risposta non leggibile", "Unreadable reply"))
            val after = r.headers["retry-after"]?.toDoubleOrNull()?.times(1000)?.toLong()
            if (last || r.code !in setOf(429, 500, 502, 503, 504, 529) || (after ?: 0) > 60_000) throw AiError(explain(cfg, r))
            delay(after?.coerceAtLeast(500) ?: wait); wait *= 3
        }
        error("")
    }

    companion object {
        const val CLAUDE = "https://api.anthropic.com"
        private fun JsonObject?.str(k: String) = (this?.get(k) as? JsonPrimitive)?.contentOrNull.orEmpty()
        private fun JsonObject?.int(k: String) = (this?.get(k) as? JsonPrimitive)?.intOrNull ?: 0
        private fun parse(s: String) = runCatching { Json.parseToJsonElement(s) as JsonObject }.getOrNull()
        private fun headers(c: AiConfig) = if (c.provider == "claude") listOf("x-api-key" to c.key, "anthropic-version" to "2026-10-21") else emptyList()

        fun explain(c: AiConfig, r: HttpReply): String {
            val o = parse(r.body); val m = ((o?.get("error") as? JsonObject).str("message").ifEmpty { o.str("error") }).take(300)
            val why = when (r.code) {
                401 -> tr("Chiave API non valida", "Invalid API key"); 402 -> tr("Credito esaurito o problema di pagamento", "Out of credit or billing problem"); 403 -> tr("Questa chiave non ha il permesso richiesto", "This key lacks the required permission")
                404 -> tr("Modello o indirizzo inesistente", "Model or address not found") + ": ${c.model}"; 429 -> tr("Troppe richieste o limite di spesa raggiunto", "Too many requests or spending limit reached"); 500, 502, 503, 504, 529 -> tr("Il servizio AI non è disponibile in questo momento", "The AI service is unavailable right now")
                else -> tr("Il servizio AI ha risposto con un errore", "The AI service returned an error") + " ${r.code}"
            }
            return if (m.isEmpty()) why else "$why ($m)"
        }

        /** Elenco dei modelli disponibili: verifica chiave e indirizzo senza consumare credito. */
        suspend fun models(c: AiConfig, io: suspend (HttpCall) -> HttpReply): List<String> {
            val r = io(HttpCall(c.base.trimEnd('/') + if (c.provider == "claude") "/v1/models?limit=100" else "/api/tags", headers = headers(c), timeoutMs = 20_000, follow = false))
            if (r.code !in 200..299) throw AiError(explain(c, r))
            val l = parse(r.body)?.get(if (c.provider == "claude") "data" else "models") as? JsonArray ?: throw AiError(tr("A questo indirizzo non risponde un servizio AI", "No AI service answers at this address"))
            return l.mapNotNull { (it as? JsonObject).str(if (c.provider == "claude") "id" else "name").ifEmpty { null } }
        }
    }
}
