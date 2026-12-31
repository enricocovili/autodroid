package org.autodroid.app.engine

import java.net.URI
import org.autodroid.app.core.*

// Nessun import Android: provato in JVM.

/** Linguaggio con cui si parla a un servizio. CHAT = Chat Completions, lo standard di fatto; RESPONSES = quello più recente di OpenAI. */
enum class AiWire { CLAUDE, OLLAMA, CHAT, RESPONSES }

/**
 * [base] vuota = la scrive l'utente. [cap] è il nome del limite di token in uscita, null se è meglio non inviarlo.
 * [level]: 2 = schema JSON imposto dal servizio, 1 = solo JSON valido, 0 = solo istruzioni.
 */
class AiProvider(val id: String, val wire: AiWire, val base: String, /** Dove si crea la chiave. */ val site: String = "", val hint: String = "", val cap: String? = null, val level: Int = 2) {
    // I nomi di Claude e Ollama sono quelli della 0.1.0: chi aggiorna non deve reinserire nulla.
    val keyName get() = if (id == "claude") "ai_api_key" else "ai_api_key_$id"
    val modelName get() = when (id) { "claude" -> "ai_model"; "ollama" -> "ai_local_model"; else -> "ai_model_$id" }
    /** Vuoto se l'indirizzo è fisso. */
    val urlName get() = if (base.isNotEmpty()) "" else if (id == "ollama") "ai_url" else "ai_url_$id"
    /** Usa una chiave: obbligatoria, tranne che per «custom». */
    val keyed get() = id != "ollama" && id != "chatgpt"
}

object AiProviders {
    /** Sessione ChatGPT: vale come una credenziale. */
    const val CHATGPT = "ai_chatgpt_token"
    private const val OPENAI = "https://api.openai.com/v1"
    val all = listOf(
        AiProvider("claude", AiWire.CLAUDE, AiChat.CLAUDE, "platform.claude.com", "sk-ant-…"),
        AiProvider("openai", AiWire.RESPONSES, OPENAI, "platform.openai.com", "sk-…", cap = "max_output_tokens"),
        AiProvider("openrouter", AiWire.CHAT, "https://openrouter.ai/api/v1", "openrouter.ai", "sk-or-…", cap = "max_tokens"),
        AiProvider("gemini", AiWire.CHAT, "https://generativelanguage.googleapis.com/v1beta/openai", "aistudio.google.com"),
        AiProvider("deepseek", AiWire.CHAT, "https://api.deepseek.com", "platform.deepseek.com", "sk-…", cap = "max_tokens", level = 1),
        AiProvider("mistral", AiWire.CHAT, "https://api.mistral.ai/v1", "console.mistral.ai", cap = "max_tokens"),
        // Groq conta il limite richiesto nella quota al minuto: con un valore alto rifiuterebbe richieste piccole.
        AiProvider("groq", AiWire.CHAT, "https://api.groq.com/openai/v1", "console.groq.com", "gsk_…"),
        AiProvider("chatgpt", AiWire.RESPONSES, OPENAI),
        AiProvider("ollama", AiWire.OLLAMA, ""),
        AiProvider("custom", AiWire.CHAT, ""),
    )
    fun of(id: String) = all.firstOrNull { it.id == id }

    /** Null se manca qualcosa: vedi [problem]. [token] fornisce l'accesso a ChatGPT, che scade ogni ora. */
    fun config(get: (String) -> String, model: Boolean = true, token: (suspend () -> String)? = null): AiConfig? {
        val p = of(get("ai_provider")) ?: return null
        if (problem(get, model) != null) return null
        return AiConfig(p.id, when (p.id) { "ollama" -> get(p.urlName).trim(); "custom" -> base(get(p.urlName))!!; else -> p.base }, if (p.keyed) get(p.keyName).trim() else "", get(p.modelName).trim(), if (p.id == "chatgpt") token else null)
    }

    /** Che cosa manca per usare il servizio scelto; null se niente. [model] falso = basta ciò che serve per la verifica. */
    fun problem(get: (String) -> String, model: Boolean = true): String? {
        val p = of(get("ai_provider")) ?: return if (get("ai_provider").isEmpty()) null else tr("Servizio AI sconosciuto", "Unknown AI service")
        val key = if (p.keyed) get(p.keyName).trim() else ""
        return when {
            p.id == "ollama" && get(p.urlName).trim().let { !it.startsWith("http://") && !it.startsWith("https://") } -> tr("L'indirizzo deve iniziare con http:// o https://", "The address must start with http:// or https://")
            p.id == "custom" && base(get(p.urlName)) == null -> tr("Scrivi l'indirizzo del servizio: inizia con http:// o https:// e non contiene nome utente né parametri", "Enter the service address: it starts with http:// or https:// and has no user name or parameters")
            p.id == "chatgpt" && !ChatGptSession.read(get(CHATGPT)).usable -> tr("Accedi con ChatGPT", "Sign in with ChatGPT")
            p.keyed && p.id != "custom" && key.isEmpty() -> tr("Inserisci la chiave API", "Enter the API key")
            key.any { it <= ' ' || it > '~' } -> tr("La chiave contiene spazi o caratteri non validi", "The key contains spaces or invalid characters")
            key.isNotEmpty() && p.id == "custom" && !safe(base(get(p.urlName))!!) -> PLAIN
            !model || get(p.modelName).isNotBlank() -> null
            p.id == "claude" -> tr("Scegli il modello", "Choose the model")
            else -> tr("Indica il modello: con «Verifica» vedi quelli disponibili", "Enter the model: “Check” lists the available ones")
        }
    }
    val PLAIN get() = tr("Con http:// la chiave viaggerebbe in chiaro su Internet: usa https://, oppure un indirizzo della tua rete", "With http:// the key would travel unencrypted over the Internet: use https://, or an address on your own network")

    /** Indirizzo a cui si aggiungono /models e /chat/completions. Senza percorso si usa /v1, come LM Studio, llama.cpp e vLLM; null se non valido. */
    fun base(url: String): String? {
        val b = url.trim().trimEnd('/').removeSuffix("/chat/completions").trimEnd('/')
        if (!LanguageApi.valid(b) || origin(b) == null) return null
        return if ('/' in b.substringAfter("://")) b else "$b/v1"
    }
    private fun uri(url: String) = runCatching { URI(url.trim()) }.getOrNull()?.takeIf { it.host != null && it.scheme != null && it.rawUserInfo == null }
    private fun origin(url: String): String? = uri(url)?.let { u -> val s = u.scheme.lowercase(); "$s://${u.host.lowercase()}:${if (u.port > 0) u.port else if (s == "https") 443 else 80}" }

    /** La chiave è stata data per un certo server: se l'indirizzo passa a un altro si toglie, mai inviarla altrove. */
    fun keyAfter(old: String, new: String, key: String) = if (old.isBlank() || origin(old) != null && origin(old) == origin(new)) key else ""

    /** Una chiave può viaggiare in chiaro solo nella rete locale. */
    fun safe(url: String): Boolean = uri(url)?.let { it.scheme.equals("https", true) || local(it.host) } == true
    /** Si guarda il nome, senza chiedere al DNS: nel dubbio non è locale. */
    fun local(host: String): Boolean {
        val h = host.lowercase().trim('[', ']').substringBefore('%').trimEnd('.')
        if (':' in h) return h == "::1" || Regex("f[cd][0-9a-f]{2}:.*|fe[89ab][0-9a-f]:.*").matches(h)
        // «010» per alcuni sistemi è 8: si accettano solo numeri scritti nel modo normale.
        val n = h.split('.').map { s -> s.toIntOrNull()?.takeIf { it in 0..255 && "$it" == s } ?: -1 }
        if (n.size == 4 && -1 !in n) return n[0] == 10 || n[0] == 127 || n[0] == 192 && n[1] == 168 || n[0] == 172 && n[1] in 16..31 || n[0] == 169 && n[1] == 254 || n[0] == 100 && n[1] in 64..127
        // Senza punti è un nome della rete di casa, ma un numero come 134744072 è un indirizzo Internet.
        return if ('.' in h) listOf(".local", ".lan", ".home", ".internal", ".home.arpa", ".localhost").any { h.endsWith(it) } else h.isNotEmpty() && h[0] in 'a'..'z'
    }

    /** Modelli che non conversano: nell'elenco sarebbero solo d'intralcio. */
    val NOT_CHAT = Regex("embed|whisper|tts|dall-e|imagen|-image|image-|veo-|sora|realtime|moderation|transcri|rerank|guard|-ocr|-audio|babbage|davinci|lyria", RegexOption.IGNORE_CASE)
}
