package org.autodroid.app

import kotlinx.serialization.json.*
import org.autodroid.app.core.*
import org.autodroid.app.engine.*
import org.autodroid.app.ui.*
import org.junit.Assert.*
import org.junit.BeforeClass
import org.junit.Test

/** Logica dell'interfaccia sui cataloghi veri. */
class UiLogicTest {
    companion object { @BeforeClass @JvmStatic fun reg() { registerTriggers(); registerActions(); registerConstraints() } }
    private val defs = Kind.entries.flatMap { Registry.all(it) }

    @Test fun templateTokensExist() {
        val system = SystemValues.catalog.map { it.first }.toSet()
        for (t in Templates.all) { val m = t.build(); for (x in m.typed()) for (v in x.node.p.values) for (tok in Regex("""\{([a-z_]+)\}""").findAll(v).map { it.groupValues[1] }) assertTrue("${t.it}: {$tok}", tok in system || tok in m.givenTokens()) }
    }
    @Test fun credentialFieldsAreRecognised() {
        val secret = defs.flatMap { d -> d.fields.filter { isSecretKey(it.key) && it.type == FT.TEXT }.map { "${d.type}.${it.key}" } }.toSet()
        assertEquals(setOf("ntfy.token", "http.pass", "ntfy_send.token", "telegram_bot.token", "encrypt.pass", "wifi.pass", "hotspot_set.pass"), secret)
        val m = Macro(name = "M", actions = defs.filter { it.kind == Kind.ACTION }.map { d -> Node(d.type, d.fields.filter { isSecretKey(it.key) && it.type == FT.TEXT }.associate { it.key to "SEGRETO" }) })
        val e = ImportExport.export(listOf(m)); assertFalse("SEGRETO" in e.json); assertEquals(6, e.redacted.size)
        val http = Registry.get(Kind.ACTION, "http")!!; assertFalse("SEGRETO" in http.summary(Node("http", mapOf("pass" to "SEGRETO"))))
    }
    @Test fun everyTypeIsSearchableInBothLanguages() {
        fun hit(k: Kind, q: String) = searchDefs(Registry.all(k), q).map { it.type }
        for (d in defs) { assertTrue(d.type, d.type in hit(d.kind, d.it)); assertTrue(d.type, d.type in hit(d.kind, d.en)) }
        assertEquals("torch", hit(Kind.ACTION, "torcia").first()); assertTrue("dnd" in hit(Kind.TRIGGER, "NON DISTURBARE")); assertEquals(emptyList<String>(), hit(Kind.ACTION, "zzz")); assertTrue("airplane" in hit(Kind.TRIGGER, "modalita aereo"))
    }
    @Test fun containersMatchTheCatalog() { for (d in defs) assertEquals("${d.kind} ${d.type}", d.container, isContainer(d.kind, d.type)) }
    @Test fun typedValues() {
        assertEquals("12.5", parseTyped(VarType.NUMBER, "12,5").toString()); assertNull(parseTyped(VarType.NUMBER, "x")); assertNull(parseTyped(VarType.JSON, "3")); assertEquals(VarType.JSON, typeOf(parseTyped(VarType.JSON, "[1]")))
        assertEquals(VarType.TEXT, typeOf(parseTyped(VarType.TEXT, "12"))); assertTrue(validVarName("città_2")); for (s in listOf("", "2a", "a b", "a.b", "true")) assertFalse(s, validVarName(s))
    }
    @Test fun dropOnlyWhereItMakesSense() {
        val inner = Node("log"); val box = Node("if", children = listOf(inner)); val m = Macro(triggers = listOf(Node("boot")), actions = listOf(box, Node("log")))
        val rows = flatten(m.triggers, Kind.TRIGGER, ListRef(null, Slot.TRIGGERS)) + flatten(m.actions, Kind.ACTION, ListRef(null, Slot.ACTIONS))
        assertNull(dropTarget(rows, 0, inner.id, m)); assertNull(dropTarget(rows, rows.indexOfFirst { it.key == "n:${inner.id}" }, box.id, m)); assertEquals(Slot.ACTIONS, dropTarget(rows, rows.lastIndex, box.id, m)!!.ref.slot); assertNull(dropTarget(rows, 99, inner.id, m))
    }
    @Test fun magicPanelFollowsTheBlockPosition() {
        val inner = Node("log"); val m = Macro(triggers = listOf(Node("webhook")), actions = listOf(Node("foreach", children = listOf(inner)), Node("log")), locals = mapOf("d" to buildJsonObject { put("k", 1) }))
        fun toks(id: String) = magicGroups(m, id, emptyMap()).flatMap { it.items }.map { it.token }
        toks(inner.id).let { assertTrue("iterator_value" in it && "webhook_body" in it && "v=d[k]" in it && it.none { t -> '*' in t }) }; assertFalse("iterator_value" in toks(m.actions[1].id)); assertFalse("webhook_body" in toks(m.triggers[0].id))
    }
}
