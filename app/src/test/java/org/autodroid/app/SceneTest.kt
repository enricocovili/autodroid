package org.autodroid.app

import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.*
import org.autodroid.app.core.*
import org.autodroid.app.engine.*
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

class SceneTest {
    companion object { init { registerTriggers(); registerActions(); registerConstraints() } }
    private val vars = HashMap<String, JsonElement>()
    @Before fun reset() { vars.clear(); Magic.global = { vars[it] }; Magic.system = { if (it == "battery") 80 else null }; Store.scenes.value = emptyList() }

    private fun item(type: String, name: String = "", vararg p: Pair<String, String>, children: List<SceneItem> = emptyList()) = SCENE_KINDS.first { it.type == type }.fresh(name).let { it.copy(p = it.p + p, children = children) }
    private fun scene(vararg i: SceneItem, name: String = "S") = Scene(name = name, items = i.toList())
    private fun show(s: Scene) = Node("scene_show", mapOf("scene" to s.id))
    private fun run(s: Scene, scope: Scope = Scope(), events: MutableList<String> = ArrayList()) = SceneRun(s, scope, { k, v -> if (scope.locals.containsKey(k)) scope.locals[k] = v.toJson() else vars[k] = v.toJson() }, { w, i, v -> events += "$w:${i.name}:$v" })
    private fun import(json: String, have: List<Macro> = emptyList(), scenes: List<Scene> = emptyList()) = ImportExport.prepare(ImportExport.parse(json), have, emptySet(), scenes)

    // ---- formato ----

    @Test fun savedScenesSurviveAndNewerFieldsAreIgnored() {
        val s = scene(item("text", "", "text" to "Ciao"), item("row", "", children = listOf(item("button", "ok")))).copy(layout = SceneLayout(width = 40, outside = false, bg = "#112233"))
        val l = ListSerializer(Scene.serializer()); assertEquals(listOf(s), AppJson.decodeFromString(l, AppJson.encodeToString(l, listOf(s))))
        val x = AppJson.decodeFromString(Scene.serializer(), """{"id":"a","name":"N","nuovo":1,"layout":{"width":50,"ombra":true},"items":[{"type":"futuro","zz":[1]}]}""")
        assertEquals(50, x.layout.width); assertTrue(x.layout.block); assertNull(x.items[0].kind); assertEquals("", x.items[0].raw("text")); SceneRun(x, Scope())
    }

    // ---- esportazione e importazione ----

    @Test fun onlyUsedScenesTravelWithMacros() {
        val a = scene(name = "A"); val b = scene(name = "B"); val c = scene(name = "C"); val all = listOf(a, b, c)
        val m = Macro(name = "M", triggers = listOf(Node("scene_event", mapOf("scene" to "b"))), actions = listOf(Node("if", children = listOf(show(a)))))
        assertEquals(listOf(a, b), usedScenes(listOf(m), all)); assertEquals(listOf("M"), sceneUsers(b, listOf(m), all).map { it.name }); assertTrue(sceneUsers(c, listOf(m, Macro(triggers = listOf(Node("scene_event")))), all).isEmpty())
        assertEquals(listOf("X"), missingScenes(listOf(Macro(actions = listOf(show(a), Node("scene_hide", mapOf("scene" to "X"))))), all))
    }
    @Test fun importGivesNewIdsAndKeepsReferences() {
        val s = scene(item("button", "ok"), name = "Luci"); val m = Macro(name = "M", triggers = listOf(Node("scene_event", mapOf("scene" to "luci", "element" to "ok"))), actions = listOf(show(s), Node("scene_hide")))
        val p = import(ImportExport.export(listOf(m), emptyMap(), listOf(s)).json, listOf(m), listOf(s)); val n = p.scenes.single()
        assertEquals("Luci (2)", n.name); assertNotEquals(s.id, n.id); assertNotEquals(s.items[0].id, n.items[0].id); assertEquals("ok", n.items[0].name)
        assertEquals(n.id, p.macros[0].actions[0].p["scene"]); assertEquals(n.id, p.macros[0].triggers[0].p["scene"]); assertTrue(p.missingScenes.isEmpty())
    }
    @Test fun aSceneOnThePhoneIsFoundWhenTheFileHasNone() {
        val s = scene(name = "Luci"); val m = Macro(name = "M", actions = listOf(show(s)))
        val json = ImportExport.export(listOf(m)).json; assertFalse("scenes" in Json.parseToJsonElement(json).jsonObject)
        assertEquals(s.id, import(json, scenes = listOf(s)).macros[0].actions[0].p["scene"]); assertTrue(import(json, scenes = listOf(s)).missingScenes.isEmpty()); assertEquals(listOf(s.id), import(json).missingScenes)
    }
    @Test fun duplicatingAMacroKeepsItsScene() { val s = scene(); assertEquals(s.id, ImportExport.remap(listOf(Macro(name = "M", actions = listOf(show(s)))))[0].actions[0].p["scene"]) }
    @Test fun scenesAloneCanBeImported() { val p = import(ImportExport.export(emptyList(), emptyMap(), listOf(scene(item("text"), name = "Sola"))).json); assertEquals("Sola", p.scenes.single().name); assertTrue(p.macros.isEmpty()) }
    @Test fun skippedMacrosDoNotBringTheirScenes() {
        val a = scene(name = "A"); val b = scene(name = "B"); val c = scene(name = "C"); val p = import(ImportExport.export(listOf(Macro(name = "1", actions = listOf(show(a), show(b))), Macro(name = "2", actions = listOf(show(b)))), emptyMap(), listOf(a, b, c)).json)
        assertEquals(listOf("B", "C"), p.scenesWithout(setOf(p.macros[0].id)).map { it.name }); assertEquals(3, p.scenesWithout(emptySet()).size)
    }
    @Test fun malformedScenesAreCountedAndTheRestImported() {
        val big = """{"name":"G","items":[${List(2_001) { """{"type":"text"}""" }.joinToString(",")}]}"""
        val deep = """{"name":"R","items":[{"type":"row","children":[${List(2_001) { """{"type":"text"}""" }.joinToString(",")}]}]}"""
        val p = import("""{"macros":[{"name":"M"}],"scenes":[3,{"items":7},{"name":"Buona"},{"name":"T","items":[{"p":{}}]},$big,$deep]}""")
        assertEquals("M", p.macros.single().name); assertEquals("Buona", p.scenes.single().name); assertEquals(5, p.badScenes)
        assertEquals(1, import("""{"macros":[{"name":"M"}],"scenes":"x"}""").badScenes); assertEquals(0, import("""{"macros":[{"name":"M"}],"scenes":null}""").badScenes)
        import("""{"macros":[{"name":"M"}],"scenes":[${List(1_001) { "{}" }.joinToString(",")}]}""").let { assertEquals(1, it.macros.size); assertEquals(1_000, it.scenes.size); assertEquals(1, it.badScenes) }
        assertThrows(ImportError::class.java) { ImportExport.parse("""{"macros":[],"scenes":[1]}""") }
    }
    @Test fun importedScenesAreBroughtWithinLimits() {
        val s = import("""{"macros":[],"scenes":[{"id":"x","name":"${"n".repeat(500)}","layout":{"width":-5,"height":900,"opacity":300,"margin":-1,"h":"su","v":"top","bg":"rosso"},"items":[
            {"id":"1","type":"button","name":"a,[b]"},{"id":"1","type":"input","name":"AB"},{"type":"slider"},{"type":"text","p":{"text":"${"x".repeat(30_000)}"}},{"type":"row","children":[{"type":"row","children":[{"type":"switch","name":"ab"}]},{"type":"spacer"}]}]}]}""").scenes.single()
        assertEquals(80, s.name.length); assertEquals(SceneLayout(width = 20, height = 100, h = "center", v = "top", margin = 0, bg = "", opacity = 100), s.layout)
        assertEquals(listOf("ab", "AB2", "slider", "", "", "ab3", ""), s.flat().map { it.name }); assertEquals(s.flat().size, s.flat().map { it.id }.toSet().size)
        assertEquals(30_000, s.items[3].raw("text").length); assertTrue(s.items.last().children.none { it.type == "row" })
    }
    @Test fun buttonsKeepTheIdentityTheirTriggersUse() {
        val s = scene(item("button", "", "text" to "OK"), item("button", "vai"), item("button", "vai"), item("input", "a"), item("input", "a")).sanitized()
        assertEquals(listOf("", "vai", "vai", "a", "a2"), s.items.map { it.name })
    }
    @Test fun openScenesFollowTheStopwatch() { assertEquals(1, magicDeps("Tempo {stopwatch_time=giro}").every); assertEquals(1, magicDeps("{stopwatch={v=nome}}").let { assertEquals(setOf("nome"), it.vars); it.every }) }
    @Test fun credentialsInScenesNeverLeaveAndWebPagesAreShown() {
        val s = scene(item("web", "", "url" to "https://x.y/?token=S1&q={v=dato}"), item("input", "p", "kind" to "password", "value" to "S2", "var" to "password"), item("input", "api_key", "value" to "S3"), item("input", "t", "value" to "{v=t}", "var" to "token"), item("input", "ok", "value" to "resta"))
        val e = ImportExport.export(emptyList(), emptyMap(), listOf(s)); for (x in listOf("S1", "S2", "S3")) assertFalse(x, x in e.json); assertTrue("resta" in e.json && "{v=t}" in e.json); assertEquals(3, e.redacted.size)
        val p = import(e.json); assertEquals(1, p.sensitive.size); assertTrue("x.y" in p.sensitive[0].detail); assertEquals(setOf("dato", "t"), p.missingVars.toSet())
        assertEquals(listOf("t"), import(ImportExport.export(listOf(Macro(name = "M", locals = mapOf("dato" to JsonPrimitive(1)))), emptyMap(), listOf(s)).json).missingVars)
    }

    // ---- modifiche ----

    @Test fun stepsGoInAndOutOfRows() {
        val a = item("text"); val b = item("button", "b"); val r = item("row", children = listOf(b)); val s = scene(a, r)
        val into = s.step(a.id, true); assertEquals(listOf(a, b), into.items.single().children); assertEquals(s, into.step(a.id, false))
        val out = s.step(b.id, true); assertEquals(listOf(a.id, r.id, b.id), out.items.map { it.id }); assertEquals(listOf(b), out.step(b.id, false).items[1].children)
        val r2 = item("row"); assertEquals(listOf(r2, r), scene(r, r2).step(r2.id, false).items); assertEquals(s, s.step(a.id, false)); assertEquals(s, s.step(r.id, true))
    }
    @Test fun duplicatesGetTheirOwnIdsAndNames() {
        val s = scene(item("row", children = listOf(item("button", "ok"), item("switch", "ok2")))); val d = s.duplicate(s.items[0].id)
        assertEquals(listOf("", "ok", "ok2", "", "ok3", "ok22"), d.flat().map { it.name }); assertEquals(6, d.flat().map { it.id }.toSet().size)
        assertEquals(3, s.duplicate(s.items[0].children[0].id).items.single().children.size)
    }
    @Test fun problemsThatBlockAScene() {
        assertTrue(scene().problems().single().second); assertTrue(scene(item("input", "x", "kind" to "password", "var" to "dati")).problems().single().second); assertTrue(scene(item("input", "x", "kind" to "password", "var" to "password")).problems().isEmpty())
        assertFalse(scene(item("button", "a"), item("switch", "A")).problems().single().second)
        val free = scene(item("text")).copy(layout = SceneLayout(block = false, outside = false)); assertFalse(free.problems().single().second); assertTrue(free.add(item("button", "x")).problems().isEmpty())
    }

    // ---- valori ----

    @Test fun typedTextIsSavedOnlyWhenConfirmed() {
        val ev = ArrayList<String>(); val i = item("input", "nome", "var" to "n"); vars["n"] = JsonPrimitive("Ada"); val r = run(scene(i), events = ev)
        assertEquals("Ada", r.values.value[i.id]); r.change(i, "Lu"); r.change(i, "Luca"); assertTrue(ev.isEmpty()); assertEquals("Ada", vars["n"]!!.jsonPrimitive.content)
        r.commit(i); r.commit(i); assertEquals(listOf("changed:nome:Luca"), ev); assertEquals("Luca", vars["n"]!!.jsonPrimitive.content)
        vars["n"] = JsonPrimitive("Eva"); r.refresh(); assertEquals("Eva", r.values.value[i.id])
    }
    @Test fun otherChangesDoNotEraseWhatIsBeingTyped() {
        val i = item("input", "nome", "value" to "{v=a}"); vars["a"] = JsonPrimitive("x"); val r = run(scene(i, item("text", "", "text" to "{v=b}")))
        r.change(i, "scritto"); vars["b"] = JsonPrimitive("1"); vars["a"] = JsonPrimitive("y"); r.refresh(); assertEquals("scritto", r.values.value[i.id])
        r.commit(i); vars["b"] = JsonPrimitive("2"); r.refresh(); assertEquals("scritto", r.values.value[i.id]); vars["a"] = JsonPrimitive("z"); r.refresh(); assertEquals("z", r.values.value[i.id])
    }
    @Test fun pressingAButtonDeliversPendingValuesFirst() {
        val ev = ArrayList<String>(); val n = item("input", "eta", "kind" to "number", "var" to "e"); val b = item("button", "ok", "text" to "Vai {v=chi}"); vars["chi"] = JsonPrimitive("via"); val r = run(scene(n, b), events = ev)
        r.change(n, "12,5"); r.press(b); assertEquals(listOf("changed:eta:12.5", "pressed:ok:Vai via"), ev); assertEquals(12.5, vars["e"]!!.jsonPrimitive.double, 0.0); assertEquals(mapOf<String, Any>("eta" to 12.5), r.results())
        r.change(n, "dodici"); assertEquals("", r.out(n))
    }
    @Test fun passwordsReachOnlyTheirVariable() {
        val ev = ArrayList<String>(); val i = item("input", "accesso", "kind" to "password", "var" to "password"); vars["password"] = JsonPrimitive("vecchia"); val r = run(scene(i), events = ev)
        assertEquals("", r.values.value[i.id]); r.start(); assertEquals("vecchia", vars["password"]!!.jsonPrimitive.content)
        r.change(i, "S1"); r.flush(); assertEquals("S1", vars["password"]!!.jsonPrimitive.content); assertFalse(ev.any { "S1" in it }); assertEquals(1, ev.size); assertTrue(r.results().isEmpty()); assertTrue(r.deps.vars.isEmpty())
        val e = Event("variable", mapOf("variable_name" to "password", "variable_value" to "S1", "variable_prev" to "S0")); val rec = RunTrace(Macro(name = "M"), "", e, false).rec().vars
        assertEquals("password", rec["variable_name"]); assertFalse(rec.values.any { it.startsWith("S") }); assertEquals("S1", RunTrace(Macro(), "", e.copy(vars = e.vars + ("variable_name" to "x")), false).rec().vars["variable_value"])
    }
    @Test fun openingAlignsLinkedVariables() {
        val s = scene(item("slider", "v", "var" to "vol", "min" to "10"), item("switch", "l", "var" to "luce", "value" to "true"), item("switch", "gia", "var" to "gia"), item("input", "t", "var" to "testo")); vars["gia"] = JsonPrimitive(true); vars["luce"] = JsonPrimitive(false)
        val r = run(s); r.start(); assertEquals(10.0, vars["vol"]!!.jsonPrimitive.double, 0.0); assertEquals("true", vars["luce"]!!.jsonPrimitive.content); assertFalse("testo" in vars); assertEquals(mapOf("v" to 10.0, "l" to true, "gia" to true, "t" to ""), r.results())
    }
    @Test fun localVariablesOfTheMacroAreUsed() {
        val scope = Scope(Macro(name = "M", locals = mapOf("n" to JsonPrimitive(1))), Event("sms", mapOf("sms_name" to "Ada"))); val i = item("slider", "s", "var" to "n"); val t = item("text", "", "text" to "{sms_name} {lv=n} {macro_name}")
        val r = run(scene(i, t), scope); assertEquals("Ada 1 M", r.text(t, "text")); r.change(i, 7.2); r.commit(i); r.refresh(); assertEquals("Ada 7 M", r.text(t, "text")); assertTrue(vars.isEmpty()); assertEquals(0, r.deps.every); assertEquals(setOf("n"), r.deps.vars)
    }
    @Test fun numbersAndSliders() {
        val p = item("progress", "", "value" to "a*2", "max" to "{v=m}"); vars["a"] = JsonPrimitive(3); vars["m"] = JsonPrimitive("boh"); val r = run(scene(p)); assertEquals(6.0, r.num(p, "value", 0.0), 0.0); assertEquals(100.0, r.num(p, "max", 100.0), 0.0); assertEquals(setOf("a", "m"), r.deps.vars)
        assertEquals(0.3, snap(0.31, 0.0, 1.0, 0.1), 0.0); assertEquals(9.0, snap(99.0, 0.0, 10.0, 3.0), 0.0); assertEquals(5.0, snap(1.0, 5.0, 2.0, 1.0), 0.0); assertEquals(0.123457, snap(0.1234567, 0.0, 1.0, 0.0), 1e-9); assertEquals(2.0, snap(Double.NaN, 2.0, 3.0, 1.0), 0.0)
    }
    @Test fun colours() { assertEquals(0xFF112233.toInt(), sceneColor("#123")); assertEquals(0xFF112233.toInt(), sceneColor(" 112233")); assertEquals(0x80112233.toInt(), sceneColor("#80112233")); for (x in listOf("", "#", "rosso", "#12345", "{v=x}")) assertNull(x, sceneColor(x)) }

    // ---- dipendenze del testo magico ----

    @Test fun textDependsOnTheVariablesItNames() {
        fun d(s: String, vararg fixed: String) = magicDeps(s, fixed.toSet()).let { it.vars to it.every }
        assertEquals(emptySet<String>() to 0, d("ciao {} { \"a\": 1 }")); assertEquals(setOf("a", "b", "i") to 0, d("{v=a} {lv=b[x][{v=i}]} {size=a}")); assertEquals(setOf("x", "y") to 0, d("{eval={v=x}+{lv=y}*2}"))
        assertEquals(setOf("x", "battery") to 10, d("{eval=max(x, battery)+'z'}")); assertEquals(emptySet<String>() to 10, d("{battery}")); assertEquals(emptySet<String>() to 0, d("{sms_name}", "sms_name"))
        assertEquals(1, d("{date=HH:mm:ss}").second); assertEquals(5, d("{date=HH:mm 'secs'}").second); assertEquals(1, d("{battery} {second}").second); assertEquals(setOf("t") to 0, d("{duration={v=t}}"))
    }

    // ---- blocchi ----

    @Test fun triggerFilters() {
        val s = scene(name = "Luci"); Store.scenes.value = listOf(s); val d = Registry.get(Kind.TRIGGER, "scene_event")!!
        fun hit(p: Map<String, String>, vararg v: Pair<String, String>): Boolean { val e = Event("scene_event", mapOf("scene" to "Luci", "scene_id" to s.id, "event" to "pressed", "element" to "ok") + v); return d.match!!(Args(Node("scene_event", p), d, Scope(Macro(), e)), e) }
        assertTrue(hit(emptyMap())); assertTrue(hit(mapOf("scene" to s.id, "element" to "annulla, OK"))); assertTrue(hit(mapOf("scene" to "luci"))); assertFalse(hit(mapOf("scene" to "altra"))); assertFalse(hit(mapOf("element" to "annulla"))); assertFalse(hit(mapOf("event" to "changed")))
        assertTrue(hit(mapOf("event" to "opened", "element" to "ok"), "event" to "opened", "element" to ""))
    }
}
