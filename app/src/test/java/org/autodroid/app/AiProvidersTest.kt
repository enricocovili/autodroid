package org.autodroid.app

import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.autodroid.app.core.*
import org.autodroid.app.engine.*
import org.junit.*
import org.junit.Assert.*

/** Servizi compatibili con OpenAI, contro un server finto. */
class AiProvidersTest {
    private class Got(val path: String, val auth: String?, val headers: Set<String>, val body: JsonObject)
    private val got = ArrayList<Got>(); private val replies = ArrayDeque<Triple<Int, String, Map<String, String>>>(); private lateinit var srv: HttpServer; private lateinit var base: String
    @Before fun up() {
        srv = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0); base = "http://127.0.0.1:${srv.address.port}/v1"
        srv.createContext("/") { x ->
            val b = x.requestBody.readBytes().decodeToString(); got += Got(x.requestURI.toString(), x.requestHeaders.getFirst("authorization"), x.requestHeaders.keys.map { it.lowercase() }.toSet(), if (b.isEmpty()) JsonObject(emptyMap()) else Json.parseToJsonElement(b).jsonObject)
            val (c, r, h) = replies.removeFirst(); h.forEach { (k, v) -> x.responseHeaders.add(k, v) }; x.sendResponseHeaders(c, r.toByteArray().size.toLong()); x.responseBody.use { it.write(r.toByteArray()) }
        }
        srv.start()
    }
    @After fun down() = srv.stop(0)
    private fun reply(body: String, code: Int = 200, headers: Map<String, String> = emptyMap()) { replies += Triple(code, body, headers) }
    private fun cfg(p: String, m: String = "m1", key: String = "k-$p") = AiConfig(p, base, key, m)
    private fun chat(c: AiConfig, tools: List<AiTool> = emptyList(), schema: JsonObject? = null, effort: String = "medium") = AiChat(c, "sys", tools, schema, effort) { HttpClient.send(it) }.apply { user("ciao") }
    private fun fails(f: suspend () -> Unit): String = runBlocking { try { f() } catch (e: AiError) { return@runBlocking e.message!! }; throw AssertionError("nessun errore") }
    private fun j(s: String) = Json.parseToJsonElement(s)
    private fun ok(text: String = "ok", end: String = "stop") = """{"choices":[{"message":{"role":"assistant","content":${JsonPrimitive(text)}},"finish_reason":"$end"}],"usage":{"prompt_tokens":5,"completion_tokens":2}}"""
    private fun sse(output: String, status: String = "completed", extra: String = "") = "event: x\ndata: {\"type\":\"response.created\"}\n\nevent: y\ndata: {\"type\":\"response.$status\",\"response\":{\"status\":\"$status\",\"output\":$output,\"usage\":{\"input_tokens\":5,\"output_tokens\":2}$extra}}\n\n"
    private fun say(t: String) = """[{"type":"message","role":"assistant","content":[{"type":"output_text","text":${JsonPrimitive(t)}}]}]"""
    private val f = listOf(AiField("luogo")); private val schema = AiSpec.schema(f); private val tool = AiTool("t1_x", "d", AiSpec.schema(listOf(AiField("a"))))
    private val chats = listOf("openrouter", "gemini", "deepseek", "mistral", "groq", "custom")
    private val keyed = chats + "openai"

    // ---- richieste ----

    @Test fun everyChatServiceGetsItsOwnRequest() = runBlocking {
        for (p in chats) {
            got.clear(); reply(ok(" ciao ")); val r = chat(cfg(p), listOf(tool)).send(); assertEquals(p, "ciao", r.text); assertEquals(5 to 2, r.tokensIn to r.tokensOut)
            val g = got.single(); assertEquals("/v1/chat/completions", g.path); assertEquals("Bearer k-$p", g.auth); assertFalse("x-api-key" in g.headers)
            assertEquals(p, j("""[{"role":"system","content":"sys"},{"role":"user","content":"ciao"}]"""), g.body["messages"])
            assertEquals(p, if (p in setOf("openrouter", "deepseek", "mistral")) 16000 else null, g.body["max_tokens"]?.jsonPrimitive?.int)
            val t = g.body["tools"]!!.jsonArray.single().jsonObject; assertEquals("function", t["type"]!!.jsonPrimitive.content); assertEquals("t1_x", t["function"]!!.jsonObject["name"]!!.jsonPrimitive.content); assertEquals(tool.schema, t["function"]!!.jsonObject["parameters"])
            // Il ragionamento «Normale» non si invia: i modelli che non ragionano lo rifiuterebbero.
            for (k in listOf("reasoning_effort", "reasoning", "response_format", "provider", "temperature", "store")) assertNull("$p $k", g.body[k])
        }
    }
    @Test fun effortUsesTheNameOfEachService() = runBlocking {
        suspend fun sent(p: String, e: String, m: String = "m1"): JsonObject { got.clear(); reply(if (p == "openai") sse(say("ok")) else ok()); chat(cfg(p, m), effort = e).send(); return got.single().body }
        for (p in listOf("gemini", "deepseek", "groq")) assertEquals(p, "low", sent(p, "low")["reasoning_effort"]!!.jsonPrimitive.content)
        assertEquals("high", sent("openrouter", "high")["reasoning"]!!.jsonObject["effort"]!!.jsonPrimitive.content)
        assertNull(sent("mistral", "low")["reasoning_effort"]); assertEquals("high", sent("mistral", "high")["reasoning_effort"]!!.jsonPrimitive.content); assertNull(sent("custom", "high")["reasoning_effort"])
        assertEquals("low", sent("openai", "low", "gpt-5.2")["reasoning"]!!.jsonObject["effort"]!!.jsonPrimitive.content); assertNull(sent("openai", "low", "gpt-4.1")["reasoning"])
    }
    @Test fun openAiUsesResponses() = runBlocking {
        reply(sse(say("ciao"))); val r = chat(cfg("openai", "gpt-5.2"), listOf(tool), schema).send(); assertEquals("ciao", r.text); assertEquals(5 to 2, r.tokensIn to r.tokensOut)
        val g = got.single(); assertEquals("/v1/responses", g.path); assertEquals("Bearer k-openai", g.auth); assertEquals("sys", g.body["instructions"]!!.jsonPrimitive.content); assertEquals(false, g.body["store"]!!.jsonPrimitive.boolean); assertEquals(16000, g.body["max_output_tokens"]!!.jsonPrimitive.int)
        assertEquals(j("""[{"role":"user","content":"ciao"}]"""), g.body["input"]); val t = g.body["tools"]!!.jsonArray.single().jsonObject; assertEquals("t1_x", t["name"]!!.jsonPrimitive.content); assertTrue(t["strict"]!!.jsonPrimitive.boolean)
        val fmt = g.body["text"]!!.jsonObject["format"]!!.jsonObject; assertEquals("json_schema", fmt["type"]!!.jsonPrimitive.content); assertEquals(schema, fmt["schema"])
    }
    @Test fun chatGptPlanFollowsItsLimits() = runBlocking {
        var n = 0; val c = AiConfig("chatgpt", base, "", "gpt-5.2") { "tok${++n}" }
        val call = """{"type":"function_call","namespace":"autodroid","name":"t1_x","call_id":"c1","arguments":"{\"a\":\"1\"}"}"""
        reply(sse("[$call]")); reply(sse(say("fatto"))); val x = chat(c, listOf(tool)); val r = x.send(); x.results(listOf(AiResult(r.uses.single(), "bene", false))); assertEquals("fatto", x.send().text)
        assertEquals("un accesso valido a ogni richiesta", listOf("Bearer tok1", "Bearer tok2"), got.map { it.auth })
        val b = got[0].body; for (k in listOf("max_output_tokens", "temperature", "previous_response_id")) assertNull(k, b[k]); assertEquals(true, b["stream"]!!.jsonPrimitive.boolean); assertEquals(false, b["store"]!!.jsonPrimitive.boolean)
        val s = b["tools"]!!.jsonArray.single().jsonObject; assertEquals("namespace", s["type"]!!.jsonPrimitive.content); assertEquals("t1_x", s["tools"]!!.jsonArray.single().jsonObject["name"]!!.jsonPrimitive.content)
        assertEquals(j("""[{"role":"user","content":"ciao"},$call,{"type":"function_call_output","call_id":"c1","output":"bene"}]"""), got[1].body["input"])
    }

    // ---- strumenti ----

    @Test fun severalToolsPerTurnKeepTheMessageIntact() = runBlocking {
        for (p in chats) {
            got.clear()
            val m = """{"role":"assistant","content":null,"reasoning_content":"penso","reasoning_details":[{"type":"x","data":"y"}],"tool_calls":[{"id":"a","type":"function","function":{"name":"t1_x","arguments":"{\"a\":\"1\"}"},"extra_content":{"google":{"thought_signature":"sig"}}},{"id":"b","type":"function","function":{"name":"t2_y","arguments":""}}]}"""
            reply("""{"choices":[{"message":$m,"finish_reason":"tool_calls"}]}"""); reply(ok("fatto"))
            val c = chat(cfg(p), listOf(tool)); val r = c.send(); assertEquals(listOf("a", "b"), r.uses.map { it.id }); assertEquals("1", r.uses[0].input["a"]!!.jsonPrimitive.content); assertTrue(r.uses[1].input.isEmpty() && r.uses[1].error == null)
            c.results(listOf(AiResult(r.uses[0], "", false), AiResult(r.uses[1], "no", true))); assertEquals("fatto", c.send().text)
            val l = got[1].body["messages"]!!.jsonArray; assertEquals(5, l.size); assertEquals("firme e ragionamento tornano come sono arrivati", j(m), l[2])
            assertEquals(j("""[{"role":"tool","tool_call_id":"a","content":"ok"},{"role":"tool","tool_call_id":"b","content":"ERROR: no"}]"""), JsonArray(l.drop(3)))
        }
    }
    @Test fun responsesItemsAreSentBackUnchanged() = runBlocking {
        val items = """[{"type":"reasoning","id":"r","encrypted_content":"zzz","summary":[]},{"type":"function_call","call_id":"c1","name":"t1_x","arguments":"{}"},{"type":"function_call","call_id":"c2","name":"t1_x","arguments":"{}"}]"""
        reply(sse(items)); reply(sse(say("fatto"))); val c = chat(cfg("openai"), listOf(tool)); val r = c.send(); assertEquals(listOf("c1", "c2"), r.uses.map { it.id }); c.results(r.uses.map { AiResult(it, "ok", false) }); assertEquals("fatto", c.send().text)
        val l = got[1].body["input"]!!.jsonArray; assertEquals(j(items), JsonArray(l.subList(1, 4))); assertEquals(6, l.size)
    }
    @Test fun unreadableArgumentsAreReportedAndMissingIdsFilled() = runBlocking {
        reply("""{"choices":[{"message":{"content":"","tool_calls":[{"function":{"name":"t1_x","arguments":"{\"a\":"}},{"function":{"name":"t1_x","arguments":{"a":"2"}}}]},"finish_reason":"tool_calls"}]}"""); reply(ok())
        val c = chat(cfg("custom"), listOf(tool)); val (a, b) = c.send().uses; assertNotNull("lo strumento non deve partire con valori mancanti", a.error); assertNull(b.error); assertEquals("2", b.input["a"]!!.jsonPrimitive.content)
        assertTrue(a.id.isNotEmpty() && b.id.isNotEmpty() && a.id != b.id); c.results(listOf(AiResult(a, a.error!!, true), AiResult(b, "", false))); c.send()
        val l = got[1].body["messages"]!!.jsonArray; assertEquals(listOf(a.id, b.id), l[2].jsonObject["tool_calls"]!!.jsonArray.map { it.jsonObject["id"]!!.jsonPrimitive.content }); assertEquals(a.id, l[3].jsonObject["tool_call_id"]!!.jsonPrimitive.content)
    }

    // ---- dati strutturati ----

    @Test fun structuredDataStartsFromWhatTheServiceSupports() = runBlocking {
        for (p in chats) {
            got.clear(); reply(ok("```json\n{\"luogo\":\"Roma\"}\n```")); assertEquals(mapOf("luogo" to "Roma"), AiSpec.read(f, chat(cfg(p), schema = schema).send().text))
            val b = got.single().body; val r = b["response_format"]!!.jsonObject; assertEquals(p, if (p == "deepseek") "json_object" else "json_schema", r["type"]!!.jsonPrimitive.content)
            assertTrue("lo schema è anche nelle istruzioni", "JSON Schema" in b["messages"]!!.jsonArray[0].jsonObject["content"]!!.jsonPrimitive.content); assertEquals(p == "openrouter", "provider" in b)
        }
    }
    @Test fun structuredDataFallsBackAndRemembers() = runBlocking {
        val no = """{"error":{"message":"This model does not support response_format"}}"""
        reply(no, 400); reply(no, 400); reply(ok("{\"luogo\":null}")); assertEquals(mapOf("luogo" to null), AiSpec.read(f, chat(cfg("groq", "vecchio"), schema = schema).send().text))
        assertEquals(listOf("json_schema", "json_object", null), got.map { it.body["response_format"]?.jsonObject?.get("type")?.jsonPrimitive?.content })
        got.clear(); reply(ok("{\"luogo\":null}")); chat(cfg("groq", "vecchio"), schema = schema).send(); assertNull("non si ripetono richieste già rifiutate", got.single().body["response_format"])
        got.clear(); reply(ok("{}")); chat(cfg("groq", "altro"), schema = schema).send(); assertNotNull(got.single().body["response_format"])
        got.clear(); reply("""{"error":{"code":404,"message":"No endpoints found that can handle the requested parameters."}}""", 404); reply(ok("{}")); chat(cfg("openrouter", "z"), schema = schema).send(); assertEquals("json_object", got[1].body["response_format"]!!.jsonObject["type"]!!.jsonPrimitive.content); assertNull(got[1].body["provider"])
        got.clear(); reply(no, 400); reply(sse(say("{}"))); chat(cfg("openai", "gpt-3"), schema = schema).send(); assertNull(got[1].body["text"]); assertTrue("JSON Schema" in got[1].body["instructions"]!!.jsonPrimitive.content)
    }
    @Test fun unsupportedEffortAndLimitAreDropped() = runBlocking {
        reply("""{"error":{"message":"`reasoning_effort` is not supported with this model"}}""", 400); reply(ok()); chat(cfg("groq", "q"), effort = "high").send(); assertNotNull(got[0].body["reasoning_effort"]); assertNull(got[1].body["reasoning_effort"])
        got.clear(); reply("""{"error":{"message":"max_tokens is too large"}}""", 400); reply(ok()); chat(cfg("mistral", "q")).send(); assertNull(got[1].body["max_tokens"])
    }
    @Test fun otherRefusalsAreNotRepeated() {
        for (m in listOf("The model `x` does not exist", "Invalid API key", "maximum context length is 8192 tokens")) { got.clear(); reply("""{"error":{"message":"$m"}}""", 400); fails { chat(cfg("groq", "n"), schema = schema).send() }; assertEquals(m, 1, got.size) }
        got.clear(); reply("""{"error":{"message":"messages: wrong"}}""", 400); fails { chat(cfg("groq", "n")).send() }; assertEquals(1, got.size)
    }

    // ---- errori ----

    @Test fun badEndingsAreErrors() {
        for (p in chats) for ((end, say) in listOf("length" to tr("troppo lungo", "too long"), "content_filter" to tr("rifiutato", "declined"), "error" to "error")) { reply(ok("mezzo", end)); assertTrue("$p $end", say in fails { chat(cfg(p)).send() }) }
        reply("""{"choices":[{"message":{"content":null,"refusal":"non posso"},"finish_reason":"stop"}]}"""); assertTrue("non posso" in fails { chat(cfg("custom")).send() })
        reply("""{"choices":[{"message":{"content":"mezzo"},"error":{"code":502,"message":"rotto"}}]}"""); assertTrue("rotto" in fails { chat(cfg("openrouter")).send() })
        reply("""{"error":{"code":402,"message":"finito"}}"""); assertTrue(fails { chat(cfg("openrouter")).send() }.startsWith(tr("Credito esaurito", "Out of credit"))); reply("<html>"); fails { chat(cfg("custom")).send() }
        reply(sse("[]", "incomplete", ",\"incomplete_details\":{\"reason\":\"max_output_tokens\"}")); assertTrue(tr("troppo lungo", "too long") in fails { chat(cfg("openai")).send() })
        reply(sse("[]", "failed", ",\"error\":{\"code\":\"insufficient_quota\",\"message\":\"zero\"}")); assertTrue(fails { chat(cfg("openai")).send() }.startsWith(tr("Credito esaurito", "Out of credit")))
        reply("""data: {"type":"response.output_item.done","output_index":0,"item":{"type":"function_call","call_id":"c","name":"t","arguments":"{}"}}""" + "\n\n"); assertTrue("un flusso interrotto non esegue nulla", tr("interrotta", "interrupted") in fails { chat(cfg("openai")).send() })
        reply(sse("""[{"type":"message","content":[{"type":"refusal","refusal":"mai"}]}]""")); assertTrue("mai" in fails { chat(cfg("openai")).send() })
    }
    @Test fun itemsSentOneByOneAreCollected() = runBlocking {
        reply("""data: {"type":"response.output_item.done","output_index":0,"item":${say("ciao").trim('[').removeSuffix("]")}}""" + "\n\n" + sse("[]")); assertEquals("ciao", chat(cfg("openai")).send().text)
    }
    @Test fun errorBodiesOfEveryShapeAreRead() {
        fun e(p: String, code: Int, body: String) = AiErrors.explain(cfg(p), HttpReply(code, emptyMap(), body, 0, ""))
        assertTrue(e("mistral", 422, """{"detail":[{"msg":"campo"}]}""").endsWith("(campo)")); assertTrue("Unauthorized" in e("mistral", 401, """{"detail":"Unauthorized"}"""))
        assertTrue(e("gemini", 400, """[{"error":{"code":400,"message":"API key not valid. Please pass a valid API key."}}]""").startsWith(tr("Chiave API non valida", "Invalid API key")))
        assertTrue(e("deepseek", 402, """{"error":{"message":"Insufficient Balance"}}""").startsWith(tr("Credito esaurito", "Out of credit"))); assertTrue(tr("indirizzo", "address") in e("custom", 301, ""))
        assertFalse("la chiave ripetuta dal server non finisce nel registro", "k-custom" in e("custom", 401, """{"error":"wrong key k-custom"}"""))
    }
    @Test fun exhaustedCreditIsNotRetriedButRateLimitIs() = runBlocking {
        reply("""{"error":{"type":"insufficient_quota","message":"x"}}""", 429); assertTrue(fails { chat(cfg("openai")).send() }.startsWith(tr("Credito esaurito", "Out of credit"))); assertEquals(1, got.size)
        got.clear(); reply("""{"error":{"code":"subscription_sharing_usage_limit_exceeded"}}""", 429); assertTrue("chatgpt.com/settings/usage" in fails { chat(cfg("chatgpt")).send() }); assertEquals(1, got.size)
        got.clear(); reply("{}", 429, mapOf("retry-after" to "0")); reply(ok()); chat(cfg("groq")).send(); assertEquals(2, got.size)
    }
    @Test fun thoughtsAreNotPartOfTheAnswer() = runBlocking {
        reply(ok("<think>\nvediamo\n</think>\n\nciao")); assertEquals("ciao", chat(cfg("custom")).send().text)
        reply("""{"choices":[{"message":{"content":[{"type":"thinking","thinking":[{"type":"text","text":"mm"}]},{"type":"text","text":"ciao"}]},"finish_reason":"stop"}]}"""); assertEquals("ciao", chat(cfg("mistral")).send().text)
    }

    // ---- elenco dei modelli ----

    @Test fun modelListsAreReadAndFiltered() = runBlocking {
        suspend fun list(c: AiConfig, body: String): List<String> { got.clear(); reply(body); return AiChat.models(c) { HttpClient.send(it) } }
        assertEquals(listOf("gpt-5.2"), list(cfg("openai"), """{"data":[{"id":"gpt-5.2"},{"id":"text-embedding-3"},{"id":"whisper-1"}]}""")); assertEquals("/v1/models", got.single().path); assertEquals("Bearer k-openai", got.single().auth)
        assertEquals(listOf("a"), list(cfg("groq"), """{"data":[{"id":"a","active":true},{"id":"b","active":false}]}""")); assertEquals(listOf("a"), list(cfg("mistral"), """{"data":[{"id":"a","capabilities":{"completion_chat":true,"function_calling":true}},{"id":"b","capabilities":{"completion_chat":false}}]}"""))
        assertEquals("nel servizio personalizzato decide l'utente", listOf("my-embed"), list(cfg("custom"), """{"data":[{"id":"my-embed"}]}"""))
        assertEquals(listOf("s"), list(AiConfig("chatgpt", base, "", "") { "tok" }, """{"models":[{"slug":"s","visibility":"list"},{"slug":"h","visibility":"hide"}]}""")); assertEquals("Bearer tok", got.single().auth)
        got.clear(); reply("""{"data":{}}"""); reply("""{"data":[{"id":"a","supported_parameters":["tools"]},{"id":"b","supported_parameters":["seed"]}]}"""); assertEquals(listOf("a"), AiChat.models(cfg("openrouter")) { HttpClient.send(it) }); assertEquals(listOf("/v1/key", "/v1/models"), got.map { it.path })
        got.clear(); reply("{}", 401); fails { AiChat.models(cfg("openrouter")) { HttpClient.send(it) } }; assertEquals("l'elenco pubblico non dimostra che la chiave è valida", 1, got.size)
        reply("nope", 404); assertTrue(AiChat.models(cfg("custom")) { HttpClient.send(it) }.isEmpty()); reply("nope", 404); fails { AiChat.models(cfg("groq")) { HttpClient.send(it) } }; reply("<html>"); fails { AiChat.models(cfg("custom")) { HttpClient.send(it) } }; Unit
    }

    // ---- impostazioni e chiavi ----

    @Test fun oldSettingsStillWork() {
        fun of(vararg s: Pair<String, String>) = s.toMap().let { m -> AiProviders.config({ m[it].orEmpty() }) }
        val c = of("ai_provider" to "claude", "ai_api_key" to " sk-ant ", "ai_model" to "claude-haiku-5-5", "ai_url" to "http://192.168.1.2:11434")!!
        assertEquals(listOf("claude", AiChat.CLAUDE, "sk-ant", "claude-haiku-5-5"), listOf(c.provider, c.base, c.key, c.model))
        val o = of("ai_provider" to "ollama", "ai_api_key" to "sk-ant", "ai_url" to "http://pc:11434", "ai_local_model" to "qwen3:8b")!!; assertEquals(listOf("ollama", "http://pc:11434", "", "qwen3:8b"), listOf(o.provider, o.base, o.key, o.model))
        assertNull(of()); assertNull(of("ai_provider" to "claude", "ai_model" to "x")); assertNull(of("ai_provider" to "boh"))
    }
    @Test fun eachKeyGoesOnlyToItsOwnService() {
        val m = AiProviders.all.filter { it.keyed }.associate { it.keyName to "key-${it.id}" } + AiProviders.all.associate { it.modelName to "m" } + mapOf("ai_url" to "http://pc:11434", "ai_url_custom" to "https://ai.example.com")
        assertEquals("un nome per ogni chiave", AiProviders.all.count { it.keyed }, AiProviders.all.filter { it.keyed }.map { it.keyName }.toSet().size)
        for (p in AiProviders.all.filter { it.keyed }) {
            val c = AiProviders.config({ if (it == "ai_provider") p.id else m[it].orEmpty() })!!; assertEquals("key-${p.id}", c.key); if (p.id != "custom") assertEquals(p.base, c.base)
            assertTrue(c.base.startsWith("https://")); assertTrue("nascosta nello storico e nelle esportazioni", isSecretKey(p.keyName))
        }
        assertEquals("", AiProviders.config({ if (it == "ai_provider") "ollama" else m[it].orEmpty() })!!.key); assertTrue(isSecretKey(AiProviders.CHATGPT) && isSecretKey("ai_login_secret"))
    }
    @Test fun changingServerRemovesTheKey() {
        fun k(a: String, b: String) = AiProviders.keyAfter(a, b, "k")
        assertEquals("k", k("", "https://a.com")); assertEquals("k", k("https://a.com/v1", "https://A.com:443/v2"))
        for (b in listOf("https://b.com/v1", "http://a.com/v1", "https://a.com:8443/v1", "https://a.com.evil.org", "https://a.com@evil.org", "boh", "")) assertEquals(b, "", k("https://a.com/v1", b))
    }
    @Test fun keysNeverTravelInClearOverTheInternet() {
        for (h in listOf("localhost", "127.0.0.1", "10.1.2.3", "172.16.0.1", "192.168.1.5", "169.254.1.1", "100.64.0.1", "[::1]", "[fd00::1]", "[fe80::1]", "pc", "pc.local", "nas.lan", "x.home.arpa")) assertTrue(h, AiProviders.safe("http://$h:1234/v1"))
        for (h in listOf("example.com", "8.8.8.8", "172.32.0.1", "192.169.1.1", "100.128.0.1", "[2001:db8::1]", "134744072", "0x08080808", "010.8.8.8", "10.0.0.1.example.com", "192.168.1.5.nip.io")) { assertFalse(h, AiProviders.safe("http://$h:1234/v1")); assertTrue(h, AiProviders.safe("https://$h/v1")) }
        val m = mutableMapOf("ai_provider" to "custom", "ai_model_custom" to "m", "ai_url_custom" to "http://example.com", "ai_api_key_custom" to "k"); val get = { k: String -> m[k].orEmpty() }
        assertEquals(AiProviders.PLAIN, AiProviders.problem(get)); assertNull(AiProviders.config(get)); m["ai_api_key_custom"] = ""; assertNotNull("senza chiave non c'è nulla da proteggere", AiProviders.config(get))
        // Anche se una configurazione arrivasse fin lì, la richiesta non parte.
        var sent = 0; val c = AiConfig("custom", "http://example.com/v1", "k", "m"); fails { AiChat(c, "s") { sent++; HttpReply(200, emptyMap(), ok(), 0, "") }.apply { user("x") }.send() }; fails { AiChat.models(c) { sent++; HttpReply(200, emptyMap(), "{}", 0, "") } }; assertEquals(0, sent)
    }
    @Test fun redirectsAreNotFollowed() {
        for (p in keyed) { got.clear(); reply("", 307, mapOf("location" to "$base/altrove")); fails { chat(cfg(p)).send() }; reply("", 302, mapOf("location" to "$base/altrove")); fails { AiChat.models(cfg(p)) { HttpClient.send(it) } }; assertEquals(p, 2, got.size) }
    }
    @Test fun customAddressIsCompleted() {
        assertEquals("http://192.168.1.10:1234/v1", AiProviders.base(" http://192.168.1.10:1234/ ")); assertEquals("https://x.com/openai/v1", AiProviders.base("https://x.com/openai/v1/chat/completions"))
        for (b in listOf("", "pc:1234", "ftp://x", "http://", "https://u:p@x.com", "https://x.com/?k=1", "https://x.com/a b")) assertNull(b, AiProviders.base(b))
    }
    @Test fun missingPiecesAreExplained() {
        val m = mutableMapOf("ai_provider" to "groq"); val get = { k: String -> m[k].orEmpty() }; assertEquals(tr("Inserisci la chiave API", "Enter the API key"), AiProviders.problem(get))
        m["ai_api_key_groq"] = "a\nb"; assertNotNull(AiProviders.problem(get, false)); m["ai_api_key_groq"] = "k"; assertNull("per la verifica il modello non serve", AiProviders.problem(get, false)); assertNotNull(AiProviders.problem(get)); m["ai_model_groq"] = "m"; assertNull(AiProviders.problem(get))
        m["ai_provider"] = "chatgpt"; m["ai_model_chatgpt"] = "m"; assertEquals(tr("Accedi con ChatGPT", "Sign in with ChatGPT"), AiProviders.problem(get)); m["ai_provider"] = ""; assertNull(AiProviders.problem(get))
    }
}
