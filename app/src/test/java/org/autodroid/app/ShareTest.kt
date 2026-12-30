package org.autodroid.app

import kotlinx.serialization.json.*
import org.autodroid.app.core.*
import org.junit.Assert.*
import org.junit.Test

class ShareTest {
    companion object {
        // Def finti, con id che non esistono nei cataloghi reali.
        private val once = listOf(
            Def(Kind.ACTION, "t_macro", Cat.MACRO, "Avvia macro", "Run macro", listOf(Field("macro", "Macro", "Macro", FT.MACRO)), emptySet()),
            Def(Kind.ACTION, "t_send", Cat.WEB, "Invia", "Send", listOf(text("url", "URL", "URL"), multi("headers", "Intestazioni", "Headers"), text("bot_token", "Token", "Token"), variable()), setOf(Need.SMTP)),
            Def(Kind.CONSTRAINT, "t_fired", Cat.MACRO, "Trigger", "Trigger", listOf(text("trigger", "Trigger", "Trigger")), setOf(Need.LOCATION)),
        ).forEach { Registry.add(it) }
    }
    private fun export(vararg m: Macro, v: Map<String, JsonElement> = emptyMap()) = ImportExport.export(m.toList(), v)
    private fun import(s: String, have: List<Macro> = emptyList(), g: Set<String> = emptySet()) = ImportExport.prepare(ImportExport.parse(s), have, g)

    @Test fun roundTripGivesNewDisabledMacrosWithCoherentReferences() {
        val t = Node("shake"); val b = Macro(name = "B")
        val a = Macro(name = "A", triggers = listOf(t), actions = listOf(Node("t_macro", mapOf("macro" to b.id)), Node("if", constraints = listOf(Node("t_fired", mapOf("trigger" to t.id))), children = listOf(Node("t_macro", mapOf("macro" to "b"))))))
        val p = import(export(a, b).json, have = listOf(a, b))
        val (a2, b2) = p.macros
        assertTrue(p.macros.none { it.enabled }); assertNotEquals(a.id, a2.id); assertEquals("A (2)", a2.name); assertEquals("B (2)", b2.name)
        assertEquals(b2.id, a2.actions[0].p["macro"]); assertEquals(b2.id, a2.actions[1].children[0].p["macro"])
        assertEquals(a2.triggers[0].id, a2.actions[1].constraints[0].p["trigger"]); assertNotEquals(t.id, a2.triggers[0].id)
        assertTrue(p.missingMacros.isEmpty()); assertTrue(Need.LOCATION in p.needs)
        val ids = p.macros.flatMap { m -> m.allNodes().map { it.id } }; assertEquals(ids.size, ids.toSet().size)
    }
    @Test fun duplicateIdsInAFileBecomeUnique() {
        val m = import("""{"macros":[{"id":"x","name":"M","actions":[{"type":"torch","id":"1"},{"type":"torch","id":"1"}]},{"id":"x","name":"M"}]}""").macros
        assertEquals(2, m.map { it.id }.toSet().size); assertEquals(2, m[0].actions.map { it.id }.toSet().size); assertEquals("M (2)", m[1].name)
    }
    @Test fun credentialsNeverLeave() {
        val n = Node("t_send", mapOf("bot_token" to "S1", "url" to "https://u:S2@x.y/a?token=S3&q=1", "headers" to "Accept: */*\nAuthorization: Bearer S4\nX-Api-Key: {v=k}"))
        val e = export(Macro(name = "M", actions = listOf(Node("group", children = listOf(n))), locals = mapOf("password" to JsonPrimitive("S5"))), v = mapOf("api_key" to JsonPrimitive("S6"), "ok" to JsonPrimitive(1)))
        for (s in listOf("S1", "S2", "S3", "S4", "S5", "S6")) assertFalse(s, s in e.json)
        assertTrue("{v=k}" in e.json && "q=1" in e.json && "Accept: */*" in e.json); assertEquals(5, e.redacted.size)
        assertEquals("{v=t}", ImportExport.parse(export(Macro(name = "M", actions = listOf(Node("t_send", mapOf("bot_token" to "{v=t}"))))).json).macros[0].actions[0].p["bot_token"])
    }
    @Test fun hiddenCredentialsNeverLeave() {
        val l = listOf(
            Node("shell", mapOf("cmd" to "curl -H 'Authorization: Bearer S1' -H \"X-Api-Key: S2\" https://x.y")),
            Node("var_set", mapOf("var" to "api_token", "value" to "S3")), Node("var_set", mapOf("var" to "colore", "value" to "rosso")),
            Node("http", mapOf("url" to "https://hooks.slack.com/services/T0/B0/S4", "body" to "{\"authorization\": \"S5\", \"a\": 1}")),
            Node("http", mapOf("url" to "https://api.telegram.org/bot12:S6/send")), Node("ntfy_send", mapOf("topic" to "S7", "text" to "ciao")))
        val e = export(Macro(name = "M", triggers = listOf(Node("ntfy", mapOf("topic" to "S8"))), actions = l))
        for (i in 1..8) assertFalse("S$i", "S$i" in e.json)
        for (x in listOf("rosso", "ciao", "https://x.y", "\\\"a\\\": 1")) assertTrue(x, x in e.json)
        assertEquals(2, e.review.size)
    }
    @Test fun previewShowsRemoteTriggersAndWholeCommands() {
        val long = " ".repeat(5000) + "rm -rf /sdcard"
        val p = import(export(Macro(name = "M", triggers = listOf(Node("mqtt", mapOf("topic" to "casa"))), actions = listOf(Node("shell", mapOf("cmd" to long)), Node("open_url", mapOf("url" to "https://x/?d={clipboard}"))))).json)
        assertEquals(3, p.sensitive.size); assertTrue(p.sensitive.any { "rm -rf" in it.detail })
    }
    @Test fun formatIsWrittenExplicitly() { val o = Json.parseToJsonElement(export(Macro(name = "M")).json).jsonObject; assertEquals("autodroid", o["format"]!!.jsonPrimitive.content); assertEquals("1", o["version"]!!.jsonPrimitive.content) }
    @Test fun badFilesAreRejected() {
        for (s in listOf("", "ciao", "{}", "[]", "[1]", "{\"macros\":[]}", "{\"macros\":3}", "{\"format\":\"altro\",\"macros\":[{}]}", "{\"version\":9,\"macros\":[{}]}", "{\"macroList\":[]}", "[".repeat(50_000))) assertThrows(s.take(30), ImportError::class.java) { ImportExport.parse(s) }
    }
    @Test fun previewReportsRisksAndGaps() {
        val m = Macro(name = "M", actions = listOf(Node("shell", mapOf("cmd" to "rm {v=dir} {v=loc} {v=esiste}"), enabled = false), Node("t_macro", mapOf("macro" to "Sparita")), Node("t_send", mapOf("var" to "scritta", "url" to "{v=scritta}"))), locals = mapOf("loc" to JsonPrimitive(1)))
        val p = import(export(m, v = mapOf("esiste" to JsonPrimitive(2), "nuova" to JsonPrimitive(3))).json, g = setOf("esiste"))
        assertEquals(1, p.sensitive.size); assertTrue("rm {v=dir}" in p.sensitive[0].detail); assertTrue("shell" in p.unknown)
        assertEquals(listOf("Sparita"), p.missingMacros); assertEquals(listOf("dir"), p.missingVars); assertEquals(setOf("nuova"), p.newVars.keys); assertEquals(setOf("esiste"), p.clashingVars.keys)
    }
}
