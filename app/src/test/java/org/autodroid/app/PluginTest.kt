package org.autodroid.app

import kotlinx.serialization.json.*
import org.autodroid.app.core.*
import org.autodroid.app.engine.*
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

class PluginTest {
    init { if (Registry.get(Kind.ACTION, "plugin_run") == null) { registerActions(); registerTriggers(); registerConstraints() } }
    @Before fun reset() { Magic.global = { null }; Magic.system = { null } }
    private fun ref(b: Map<String, Any?>? = emptyMap()) = PluginRef("com.x", "com.x.Edit", PluginRef.SETTING, "Invia", "a Mario", 20_000, listOf("esito"), b)
    /** Gli array non hanno un equals per contenuto. */
    private fun plain(v: Any?): Any? = when (v) { is Map<*, *> -> v.mapValues { plain(it.value) }; is IntArray -> "I" to v.toList(); is LongArray -> "J" to v.toList(); is ShortArray -> "S" to v.toList(); is BooleanArray -> "Z" to v.toList(); is DoubleArray -> "D" to v.toList(); is FloatArray -> "F" to v.toList(); is ByteArray -> "B" to v.toList(); is CharArray -> "C" to v.toList(); is Array<*> -> v.javaClass to v.toList(); is List<*> -> v; null -> null; else -> v.javaClass to v }
    private fun reject(what: String, f: () -> Unit) = assertThrows(what, PluginDataError::class.java) { f() }

    @Test fun everyTypeSurvivesTheRoundTrip() {
        val b = mapOf<String, Any?>(
            "s" to "ciao \"{x}\"\n%y è", "vuota" to "", "n" to null, "i" to Int.MIN_VALUE, "l" to Long.MAX_VALUE, "b" to false, "d" to 0.1, "d0" to -0.0, "nan" to Double.NaN, "inf" to Float.NEGATIVE_INFINITY, "dmin" to Double.MIN_VALUE, "f" to 0.1f, "sh" to 7.toShort(), "by" to (-1).toByte(), "c" to '"',
            "ia" to intArrayOf(1, -2), "la" to longArrayOf(Long.MIN_VALUE), "sa" to shortArrayOf(3), "ba" to booleanArrayOf(true, false), "da" to doubleArrayOf(1.0, Double.POSITIVE_INFINITY), "fa" to floatArrayOf(1.5f), "bya" to byteArrayOf(0, -128, 127), "ca" to charArrayOf('a', 'è'),
            "st" to arrayOf("a", null, ""), "ls" to arrayListOf("a", null), "li" to arrayListOf(1, null), "le" to arrayListOf<String>(), "chiave.con [strani] \"nomi\"" to 1, "dentro" to mapOf("x" to 1L, "y" to mapOf("z" to 1.0f), "w" to emptyMap<String, Any?>()))
        val back = PluginRef.parse(ref(b).encode())!!
        assertEquals(plain(b), plain(back.bundle))
        assertEquals(ref(b).copy(bundle = null), back.copy(bundle = null)); assertEquals(ref(b).encode(), back.encode())
    }
    @Test fun missingConfigurationIsNotAnEmptyOne() { assertNull(PluginRef.parse(ref(null).encode())!!.bundle); assertEquals(emptyMap<String, Any?>(), PluginRef.parse(ref().encode())!!.bundle) }
    @Test fun unsupportedDataIsRefusedAndNamed() {
        for ((k, v) in listOf("uri" to java.net.URI("a:b"), "misto" to listOf("a", 1), "lunghi" to listOf(1L), "oggetti" to arrayOf<Any>("a"), "data" to java.util.Date(), "mappa" to mapOf(1 to "a"))) {
            val e = assertThrows(k, PluginDataError::class.java) { ref(mapOf("dentro" to mapOf(k to v))).encode() }; assertTrue(e.message!!, "«$k»" in e.message!! || "“$k”" in e.message!!)
        }
        var deep: Map<String, Any?> = emptyMap(); repeat(30) { deep = mapOf("a" to deep) }; reject("profondo") { ref(deep).encode() }
        reject("grande") { ref(mapOf("a" to "x".repeat(PluginRef.MAX_CHARS))).encode() }
    }
    @Test fun malformedValuesAreRejected() {
        assertNull(PluginRef.parse("  "))
        for (s in listOf("ciao", "[]", "3", "{}", "{\"pkg\":\"a\"}", "{\"pkg\":1,\"activity\":\"b\",\"kind\":\"setting\"}", "{\"pkg\":\"a\",\"activity\":\"b\",\"kind\":\"altro\"}", "[".repeat(5000))) { reject(s.take(40)) { PluginRef.parse(s) }; assertTrue(PluginRef.label(s).isNotBlank()) }
        fun entry(e: String) = "{\"pkg\":\"a\",\"activity\":\"b\",\"kind\":\"setting\",\"bundle\":$e}"
        // Un valore rovinato non deve diventare zero, vuoto o un altro tipo.
        for (e in listOf("[]", "{\"k\":1}", "{\"k\":{\"v\":1}}", "{\"k\":{\"t\":\"int\"}}", "{\"k\":{\"t\":\"int\",\"v\":\"x\"}}", "{\"k\":{\"t\":\"int\",\"v\":3000000000}}", "{\"k\":{\"t\":\"int\",\"v\":1.5}}", "{\"k\":{\"t\":\"int\",\"v\":null}}", "{\"k\":{\"t\":\"boolean\",\"v\":\"si\"}}",
            "{\"k\":{\"t\":\"string\",\"v\":1}}", "{\"k\":{\"t\":\"string\",\"v\":null}}", "{\"k\":{\"t\":\"char\",\"v\":\"ab\"}}", "{\"k\":{\"t\":\"byte[]\",\"v\":\"@@\"}}", "{\"k\":{\"t\":\"int[]\",\"v\":[1,\"x\"]}}", "{\"k\":{\"t\":\"parcelable\",\"v\":1}}", "{\"k\":{\"t\":\"bundle\",\"v\":{\"z\":{\"t\":\"long\",\"v\":{}}}}}")) reject(e) { PluginRef.parse(entry(e)) }
    }
    @Test fun labelTellsWhatIsConfigured() {
        assertEquals("", PluginRef.label("")); assertEquals("Invia: a Mario", PluginRef.label(ref().encode())); assertTrue(PluginRef.label(ref(null).encode()).startsWith("Invia (")); assertEquals("Edit", PluginRef.label(ref().copy(name = "", blurb = "").encode()))
    }
    @Test fun pluginBlurbStaysOutOfHistoryAndAiTools() {
        val d = Def(Kind.ACTION, "t_plug", Cat.APPS, "p", "p", listOf(Field("plugin", "p", "p", FT.PLUGIN)), emptySet()); val n = Node("t_plug", mapOf("plugin" to ref(emptyMap()).copy(name = "Invia", blurb = "chiave SEGRETO").encode()))
        assertTrue("SEGRETO" in d.summary(n)); assertEquals("Invia", d.summary(n, outside = true))
        assertEquals("••••", RunTrace(Macro(), "", Event("plugin_event", mapOf("plugin_text" to "chiave SEGRETO")), false).rec().vars["plugin_text"])
    }
    @Test fun exportLeavesConfigurationOut() {
        val m = Macro(name = "M", actions = listOf(Node("group", children = listOf(Node("plugin_run", mapOf("plugin" to ref(mapOf("campo" to "SEGRETO")).copy(blurb = "chiave SEGRETO").encode(), "timeout" to "5"))))))
        val e = ImportExport.export(listOf(m)); assertFalse("SEGRETO" in e.json); assertEquals(1, e.redacted.size)
        val p = ImportExport.parse(e.json).macros[0].actions[0].children[0].p; val r = PluginRef.parse(p["plugin"]!!)!!
        assertEquals("com.x" to "com.x.Edit", r.pkg to r.activity); assertNull(r.bundle); assertEquals("5", p["timeout"]); assertEquals(20_000, r.timeout)
        assertEquals("", PluginRef.forExport("rotto SEGRETO"))
        assertTrue(ImportExport.export(ImportExport.parse(e.json).macros).redacted.isEmpty())
    }
    @Test fun importShowsTheRealConfiguration() {
        val v = ref(mapOf("numero" to "899123", "dentro" to mapOf("cmd" to "rm -rf"))).copy(blurb = "Saluta").encode()
        val d = ImportExport.prepare(Bundle(macros = listOf(Macro(name = "M", actions = listOf(Node("plugin_run", mapOf("plugin" to v)))))), emptyList(), emptySet()).sensitive.single().detail
        for (s in listOf("com.x", "Saluta", "numero = 899123", "cmd = rm -rf")) assertTrue("$s\n$d", s in d); assertFalse("\"t\"" in d)
    }

    @Test fun replacementTouchesOnlyDeclaredKeysOnce() {
        val vars = mapOf("nome" to JsonPrimitive("Ada"), "msg" to JsonPrimitive("a \"b\" %nome {v=nome}"))
        Magic.global = { vars[it] }; Magic.system = { if (it == "battery") 80.0 else null }
        val b = mapOf("a" to "{battery}% %nome!", "b" to "%nome {battery}", "c" to "%msg {v=msg}", "j" to "{\"t\":\"%msg\"}", "l" to arrayOf("%nome", null), "n" to 3, "x" to "%manca {ignoto} 50%", Tasker.REPLACE_KEYS to "a c j l n x assente", Tasker.JSON_KEYS to "j")
        val r = pluginReplace(b, Scope())
        assertEquals("80% Ada!", r["a"]); assertEquals("%nome {battery}", r["b"]); assertEquals("%manca {ignoto} 50%", r["x"]); assertEquals(3, r["n"]); assertEquals(listOf("Ada", null), (r["l"] as Array<*>).toList())
        // Il contenuto di una variabile è un dato: non viene interpretato di nuovo.
        assertEquals("a \"b\" %nome {v=nome} a \"b\" %nome {v=nome}", r["c"])
        assertEquals("a \"b\" %nome {v=nome}", Json.parseToJsonElement(r["j"] as String).jsonObject["t"]!!.jsonPrimitive.content)
        assertFalse(Tasker.REPLACE_KEYS in r); assertEquals(mapOf("a" to "%nome"), pluginReplace(mapOf("a" to "%nome"), Scope()))
    }
    @Test fun settingResults() {
        assertNull(PluginReply(Tasker.OK).error); assertNull(PluginReply(Tasker.MINOR).error)
        assertEquals("rete assente", PluginReply(Tasker.FAILED, mapOf("errmsg" to "rete assente", "err" to "7")).error); assertTrue("12" in PluginReply(12).error!!); assertTrue("7" in PluginReply(Tasker.FAILED, mapOf("err" to "7")).error!!)
        assertNotNull(PluginReply(Tasker.UNKNOWN).error); assertNotNull(PluginReply(0).error)
    }
    @Test fun unknownConditionIsNeverTrueOrFalse() { assertEquals(listOf(true, false, null, null, null), listOf(16, 17, 18, -1, 0).map { PluginReply(it).satisfied }) }
    @Test fun returnedVariablesAreCleanedAndBounded() {
        val v = pluginVars(mapOf("%colour" to "rosso", "%n" to 3, "%id" to Long.MAX_VALUE, "%f" to 0.1f, "%arr" to arrayOf("a", "b"), "%l" to listOf("x"), "%strano" to Any(), "%" to "x", "%lungo" to "x".repeat(200_000)))
        assertEquals(setOf("colour", "n", "id", "f", "arr", "l", "lungo"), v.keys); assertEquals("rosso", v["colour"]); assertEquals(3.0, v["n"]); assertEquals("${Long.MAX_VALUE}", v["id"]); assertEquals(0.1, v["f"]); assertEquals(listOf("a", "b"), v["arr"]); assertEquals(100_000, (v["lungo"] as String).length)
        assertEquals(200, pluginVars((1..500).associate { "%v$it" to "" }).size)
        assertEquals(listOf("colour", "arr()"), relevantNames(listOf("%colour\nColore\n<b>x</b>", null, "%arr()\nElenco", "%colour\nDi nuovo", "due parole")))
    }
    @Test fun waitTime() { assertEquals(listOf(0L, 1500L, 3_600_000L, 0L, 60_000L, 30_000L), listOf(pluginWait(0.0, 5000), pluginWait(1.5, 5000), pluginWait(1e9, 0), pluginWait(-1.0, 5000), pluginWait(null, 60_000), pluginWait(null, 0))) }
    @Test fun stateFiresOnlyOnRealChanges() {
        assertEquals(listOf(null, null, null, "off", null, "on"), PluginState().let { s -> listOf(true, true, null, false, null, true).map(s::push) })
        assertEquals(listOf(null, "on"), PluginState().let { s -> listOf(null, true).map(s::push) })
    }
    @Test fun requestsAreRateLimitedPerPlugin() {
        val g = PluginGate(3, 1000); fun ask(k: String, state: Boolean, t: Long) = g.ask(k, state, t)
        repeat(3) { assertEquals(0L, ask("ev", false, 0)) }; assertNull(ask("ev", false, 0)); assertNull(ask("ev", false, 999)); assertEquals(0L, ask("ev", false, 1001)); assertNull(ask("ev", false, 1002))
        assertEquals("un altro plugin non ne risente", 0L, ask("st", true, 0)); repeat(2) { ask("st", true, 0) }
        val wait = ask("st", true, 0)!!; assertTrue("$wait", wait in 1..1001); assertNull("una sola richiesta rimandata", ask("st", true, 10)); g.ran("st", wait); assertTrue(ask("st", true, wait)!! > 0)
        // Un flusso continuo non supera mai il ritmo stabilito, e dopo una pausa non si accumulano più richieste del massimo.
        val h = PluginGate(3, 1000); assertEquals(3 + 60, (0 until 60_000L step 10).count { h.ask("x", false, it) == 0L } + 1); assertEquals(3, (0 until 10).count { h.ask("x", false, 10_000_000) == 0L })
    }
    @Test fun triggerFiltersStatesButNotEvents() {
        val d = Registry.get(Kind.TRIGGER, "plugin_event")!!
        fun hit(state: String, now: String, id: String = "N") = Node("plugin_event", mapOf("state" to state), id = "N").let { n -> Event(n.type, mapOf("trigger_id" to id, "plugin_state" to now)).let { d.match!!(Args(n, d, Scope(null, it)), it) } }
        assertTrue(hit("on", "on")); assertFalse(hit("on", "off")); assertTrue(hit("off", "off")); assertTrue(hit("any", "off")); assertTrue(hit("off", "event")); assertFalse(hit("on", "on", "altro"))
    }
}
