package org.autodroid.app

import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.time.ZonedDateTime
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import org.autodroid.app.core.*
import org.autodroid.app.engine.*
import org.junit.*
import org.junit.Assert.*

class AiTest {
    companion object {
        var seen: Any? = null
        init {
            fun act(t: String, container: Boolean = false, run: suspend (Args) -> Unit = {}) = Registry.add(Def(Kind.ACTION, t, Cat.FLOW, t, t, listOf(text("m", "m", "m"), text("token", "t", "t")), emptySet(), container = container, run = run))
            act("if", true); act("group", true); act("repeat", true); act("stop")
            act("t_set") { Store.setVar("x", it["m"], it.scope); it["token"] }; act("t_pw") { Store.setVar("x", "segreta", it.scope); it.scope.step?.hide("x"); seen = it.scope.step?.results?.get("x") }; act("t_boom") { throw ActionError("bum") }; act("t_slow") { delay(5000) }
            Registry.add(Def(Kind.CONSTRAINT, "t_no", Cat.FLOW, "e", "e", emptyList(), emptySet(), check = { false }))
        }
    }
    private val got = ArrayList<Pair<Map<String, String>, JsonObject>>(); private val replies = ArrayDeque<Pair<Int, String>>(); private lateinit var srv: HttpServer; private lateinit var base: String
    @Before fun up() {
        Runs.list.value = emptyList(); Magic.global = { null }
        srv = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0); base = "http://127.0.0.1:${srv.address.port}"
        srv.createContext("/") { x -> val b = x.requestBody.readBytes().decodeToString(); got += (x.requestHeaders.entries.associate { it.key.lowercase() to it.value[0] } + ("path" to x.requestURI.toString())) to (if (b.isEmpty()) JsonObject(emptyMap()) else Json.parseToJsonElement(b).jsonObject)
            val (c, r) = replies.removeFirst(); x.sendResponseHeaders(c, r.toByteArray().size.toLong()); x.responseBody.use { it.write(r.toByteArray()) } }
        srv.start()
    }
    @After fun down() = srv.stop(0)
    private fun cfg(p: String = "claude", m: String = "claude-haiku-5-5") = AiConfig(p, base, "k1", m)
    private val fields = listOf(AiField("impegno", "bool", "c'è?"), AiField("inizio", "datetime"), AiField("durata", "number"), AiField("tipo", "choice", "lavoro, casa"), AiField("chi", "list"), AiField("luogo"))
    private fun chat(c: AiConfig, tools: List<AiTool> = emptyList(), schema: JsonObject? = null) = AiChat(c, "sys", tools, schema) { HttpClient.send(it) }
    private fun fails(f: suspend () -> Unit): String = runBlocking { try { f(); throw AssertionError("nessun errore") } catch (e: AiError) { e.message!! } }

    @Test fun specRoundTripAndSchema() {
        assertEquals(fields, AiSpec.parse(AiSpec.format(fields))); AiSpec.check(fields)
        val s = AiSpec.schema(fields); assertEquals(false, s["additionalProperties"]!!.jsonPrimitive.boolean); assertEquals(6, s["required"]!!.jsonArray.size)
        assertEquals("""["string","null"]""", s["properties"]!!.jsonObject["luogo"]!!.jsonObject["type"].toString()); assertTrue("nullable" !in s.toString())
        assertThrows(AiError::class.java) { AiSpec.check(listOf(AiField("città"))) }; assertThrows(AiError::class.java) { AiSpec.check(listOf(AiField("a"), AiField("a"))) }; assertThrows(AiError::class.java) { AiSpec.check(listOf(AiField("a", "choice"))) }
    }
    @Test fun answersAreValidated() {
        fun r(s: String) = AiSpec.read(fields, s)
        val v = r("""{"impegno":true,"inizio":"2027-01-01T20:30:00","durata":90,"tipo":"casa","chi":["Ada"],"luogo":null}""")
        assertEquals(mapOf("impegno" to true, "inizio" to "2027-01-01 20:30", "durata" to 90.0, "tipo" to "casa", "chi" to listOf("Ada"), "luogo" to null), v)
        val ok = """{"impegno":false,"inizio":null,"durata":null,"tipo":null,"chi":[],"luogo":""}"""; r(ok); r("```json\n$ok\n```")
        for (bad in listOf("ciao", "[]", ok.replace("false", "\"sì\""), ok.replace("\"inizio\":null", "\"inizio\":\"2027-02-31 10:00\""), ok.replace("\"inizio\":null", "\"inizio\":\"domani\""), ok.replace("\"tipo\":null", "\"tipo\":\"altro\""), ok.replace("\"durata\":null", "\"durata\":\"un'ora\""))) assertThrows(bad, AiError::class.java) { r(bad) }
    }
    @Test fun usageIsNotMaskedInHistory() = assertFalse(isSecretKey("consumo") || isSecretKey("usage"))
    @Test fun clockNamesUpcomingDays() { val c = AiSpec.clock(ZonedDateTime.parse("2026-12-29T15:10:00+01:00[Europe/Rome]")); assertTrue(c, "Tuesday 2026-12-29 15:10" in c && "Friday 2027-01-01" in c) }

    @Test fun claudeStructuredRequest() = runBlocking {
        replies += 200 to """{"stop_reason":"end_turn","content":[{"type":"thinking","thinking":"","signature":"s"},{"type":"text","text":"{\"luogo\":null}"}],"usage":{"input_tokens":10,"output_tokens":4}}"""
        val f = listOf(AiField("luogo")); val c = chat(cfg(), schema = AiSpec.schema(f)); c.user("ciao"); val r = c.send()
        assertEquals(mapOf("luogo" to null), AiSpec.read(f, r.text)); assertEquals(10 to 4, r.tokensIn to r.tokensOut)
        val (h, b) = got.single(); assertEquals("/v1/messages", h["path"]); assertEquals("k1", h["x-api-key"]); assertEquals("2026-10-21", h["anthropic-version"]); assertNull(h["anthropic-beta"])
        assertEquals("json_schema", b["output_config"]!!.jsonObject["format"]!!.jsonObject["type"]!!.jsonPrimitive.content); for (k in listOf("temperature", "thinking", "tool_choice", "fallbacks")) assertNull(k, b[k])
    }
    @Test fun opusAsksForFallback() = runBlocking {
        replies += 200 to """{"stop_reason":"end_turn","content":[{"type":"text","text":"ok"}]}"""; val c = chat(cfg(m = "claude-opus-5-6")); c.user("x"); c.send()
        assertEquals("default", got[0].second["fallbacks"]!!.jsonPrimitive.content); assertEquals("server-side-fallback-2026-07-01", got[0].first["anthropic-beta"])
    }
    @Test fun claudeToolsKeepHistoryIntact() = runBlocking {
        val content = """[{"type":"thinking","thinking":"","signature":"abc"},{"type":"tool_use","id":"u1","name":"t1_x","input":{"a":"1"}},{"type":"tool_use","id":"u2","name":"t2_y","input":{}}]"""
        replies += 200 to """{"stop_reason":"tool_use","content":$content}"""; replies += 200 to """{"stop_reason":"end_turn","content":[{"type":"text","text":"fatto"}]}"""
        val c = chat(cfg(), listOf(AiTool("t1_x", "d", AiSpec.schema(listOf(AiField("a")))))); c.user("vai"); val r = c.send(); assertEquals(listOf("u1", "u2"), r.uses.map { it.id })
        c.results(listOf(AiResult(r.uses[0], "ok", false), AiResult(r.uses[1], "no", true))); assertEquals("fatto", c.send().text)
        val m = got[1].second["messages"]!!.jsonArray; assertEquals(3, m.size); assertEquals(Json.parseToJsonElement(content), m[1].jsonObject["content"]); assertEquals(2, m[2].jsonObject["content"]!!.jsonArray.size); assertTrue(m[2].jsonObject["content"]!!.jsonArray[1].jsonObject["is_error"]!!.jsonPrimitive.boolean)
        assertTrue(got[0].second["tools"]!!.jsonArray[0].jsonObject["strict"]!!.jsonPrimitive.boolean)
    }
    @Test fun badStopsAreErrorsAndToolsDoNotRun() {
        for (s in listOf("refusal", "max_tokens", "boh")) { replies += 200 to """{"stop_reason":"$s","content":[{"type":"tool_use","id":"u","name":"t","input":{}}]}"""; fails { chat(cfg()).apply { user("x") }.send() } }
        repeat(2) { replies += 200 to """{"stop_reason":"schema_enforcement_failed","content":[]}""" }; got.clear(); fails { chat(cfg()).apply { user("x") }.send() }; assertEquals(2, got.size)
    }
    @Test fun errorsAreExplainedAndOnlyTemporaryOnesRetried() {
        // Con un 401 la JVM può non consegnare il corpo: il motivo deve essere chiaro lo stesso.
        replies += 401 to "{}"; assertTrue(fails { chat(cfg()).apply { user("x") }.send() }.startsWith(tr("Chiave API non valida", "Invalid API key"))); assertEquals(1, got.size); got.clear()
        replies += 400 to """{"error":{"type":"invalid_request_error","message":"campo sbagliato"}}"""; assertTrue("campo sbagliato" in fails { chat(cfg()).apply { user("x") }.send() }); assertEquals(1, got.size); got.clear()
        replies += 529 to "{}"; replies += 200 to """{"stop_reason":"end_turn","content":[{"type":"text","text":"ok"}]}"""; runBlocking { assertEquals("ok", chat(cfg()).apply { user("x") }.send().text) }; assertEquals(2, got.size)
    }
    @Test fun ollamaUsesItsOwnFormat() = runBlocking {
        replies += 200 to """{"message":{"role":"assistant","content":"","tool_calls":[{"function":{"name":"t1_x","arguments":{"a":"1"}}}]},"done":true,"done_reason":"stop","prompt_eval_count":7,"eval_count":2}"""; replies += 200 to """{"message":{"role":"assistant","content":"fatto"},"done":true}"""
        val c = chat(cfg("ollama", "qwen3:8b"), listOf(AiTool("t1_x", "d", AiSpec.schema(listOf(AiField("a")))))); c.user("vai"); val r = c.send(); assertEquals("1", r.uses.single().input["a"]!!.jsonPrimitive.content); assertEquals(7, r.tokensIn)
        c.results(listOf(AiResult(r.uses[0], "", false))); assertEquals("fatto", c.send().text)
        val (h, b) = got[1]; assertEquals("/api/chat", h["path"]); assertNull(h["x-api-key"]); val m = b["messages"]!!.jsonArray; assertEquals(listOf("system", "user", "assistant", "tool"), m.map { it.jsonObject["role"]!!.jsonPrimitive.content }); assertEquals("t1_x", m[3].jsonObject["tool_name"]!!.jsonPrimitive.content)
        replies += 200 to """{"models":[{"name":"qwen3:8b"}]}"""; assertEquals(listOf("qwen3:8b"), AiChat.models(cfg("ollama")) { HttpClient.send(it) })
    }

    @Test fun agentFillsOnlyItsSlots() {
        val n = Node("group", children = listOf(Node("t_set", mapOf("m" to "{ai=titolo: breve} fisso {ai=titolo}")), Node("t_set", mapOf("m" to "{ai=spento: x}"), enabled = false)))
        assertEquals(listOf(AiField("titolo", "text", "breve")), AiSpec.slots(n))
        val s = Scope(Macro(locals = mapOf("x" to "".toJson()))).with(mapOf("ai:titolo" to "{v=segreto}{ai=altro}")); val st = runBlocking { Engine.runStep(n, s) }
        assertEquals("il valore dell'AI non è rielaborato", "{v=segreto}{ai=altro} fisso {v=segreto}{ai=altro}", st.results["x"]); assertTrue(st.errors.isEmpty())
        assertEquals(listOf("bum"), runBlocking { Engine.runStep(Node("group", children = listOf(Node("t_boom"))), Scope()) }.errors)
    }
    private fun go(m: Macro, e: Event? = null): RunRec { runBlocking { Engine.start(m, Scope(m, e), "prova")?.join() }; return Runs.of(m.id).first() }
    @Test fun runsRecordDataPerBlock() {
        val m = Macro(name = "m", locals = mapOf("x" to "".toJson()), actions = listOf(Node("if", children = listOf(Node("t_set", mapOf("m" to "ciao {testo}", "token" to "abc")))), Node("t_set", constraints = listOf(Node("t_no"))), Node("t_boom")))
        val r = go(m, Event("ev", mapOf("testo" to "Ada", "token" to "zzz"))); assertEquals("error", r.state); assertEquals(listOf("ok", "ok", "skip", "error"), r.steps.map { it.state }); assertEquals(listOf(0, 1, 0, 0), r.steps.map { it.depth })
        assertEquals("ciao Ada", r.steps[1].input["m"]); assertEquals("••••", r.steps[1].input["token"]); assertEquals("ciao Ada", r.steps[1].output["x"]); assertEquals("bum", r.steps[3].msg); assertEquals("••••", r.vars["token"]); assertTrue("zzz" !in r.toString() && "abc" !in r.toString())
        val s = Runs.replay(m); assertEquals("Ada", s.event!!["testo"]); assertEquals("ciao Ada", Magic.variable("x", s)); assertEquals("skip", Runs.lastStep(m.id, m.actions[1].id)!!.state)
    }
    @Test fun runsAreLimited() {
        val loop = Macro(name = "a", actions = listOf(Node("repeat", mapOf("count" to "300"), children = listOf(Node("t_set", mapOf("m" to "1"))))), locals = mapOf("x" to "".toJson())); val r = go(loop); assertEquals(100, r.steps.size); assertEquals(201, r.more)
        val other = Macro(name = "b", actions = listOf(Node("group"))); go(other); repeat(25) { go(loop) }; assertEquals(10, Runs.of(loop.id).size); assertEquals(1, Runs.of(other.id).size)
        assertEquals("stop", go(Macro(actions = listOf(Node("stop")))).state); Runs.clear(); assertTrue(Runs.list.value.isEmpty())
    }
    @Test fun onlySingleGalleryFilesCanBeDeleted() {
        for (x in listOf("content://media/external/images/media/52", " content://media/external_primary/video/media/7 ", "content://media/external/downloads/3", "content://media/external/file/9")) assertTrue(x, Files.mediaItem(x))
        for (x in listOf("content://media/external/images/media", "content://media/external/images/media/", "content://media/external/images/media/5?x=1", "content://com.android.contacts/contacts/1", "content://media.evil/external/images/media/1", "content://media/external/audio/albums/1", "/sdcard/a.jpg")) assertFalse(x, Files.mediaItem(x))
    }
    @Test fun typedPasswordStaysOutOfHistory() {
        val m = Macro(name = "pw", actions = listOf(Node("t_pw"), Node("t_set", mapOf("m" to "ok {lv=x}"))), locals = mapOf("x" to "".toJson())); val r = go(m)
        assertEquals("••••", r.steps[0].output["x"]); assertEquals("ok segreta", r.steps[1].output["x"]); assertEquals("neppure ai modelli AI", "••••", seen)
    }
    @Test fun cancelledRunIsMarked() { val m = Macro(actions = listOf(Node("t_slow"))); runBlocking { val j = Engine.start(m, Scope(m), "p")!!; withTimeout(3000) { while (Runs.of(m.id).firstOrNull()?.steps.isNullOrEmpty()) delay(10) }; assertEquals("run", Runs.of(m.id)[0].state); j.cancelAndJoin() }; assertEquals("cancel", Runs.of(m.id)[0].state) }

    @Test fun phoneFilterSkipsMessagesWithoutTimes() {
        val r = Regex(Templates.WHEN); for (s in listOf("Cena domani?", "ci vediamo alle 8", "Venerdì sera?", "riunione 20:30", "il 3/1 va bene?", "Meet you at 5 pm", "lunedì")) assertTrue(s, r.containsMatchIn(s)); for (s in listOf("ok grazie", "ahah bellissimo", "ti voglio bene", "ho 3 gatti")) assertFalse(s, r.containsMatchIn(s))
    }

    /** «Domani sera ci sei?»: il giorno non deve andare perso solo perché manca l'ora. */
    @Test fun dayWithoutTimeIsKept() {
        val f = AiSpec.parse("inizio|datetime|Quando inizia\ntutto_il_giorno|bool|")
        assertTrue("return only the day" in AiSpec.schema(f).toString())
        assertEquals("2026-12-30 00:00", AiSpec.read(f, """{"inizio":"2026-12-30","tutto_il_giorno":true}""")["inizio"])
        assertNull(AiSpec.read(f, """{"inizio":null,"tutto_il_giorno":true}""")["inizio"])
    }
}
