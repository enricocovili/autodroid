package org.autodroid.app

import java.util.Collections
import kotlinx.coroutines.*
import org.autodroid.app.core.*
import org.autodroid.app.engine.*
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

class EngineTest {
    companion object {
        val out: MutableList<String> = Collections.synchronizedList(ArrayList())
        init {
            fun act(t: String, container: Boolean = false, run: suspend (Args) -> Unit = {}) = Registry.add(Def(Kind.ACTION, t, Cat.FLOW, t, t, emptyList(), emptySet(), container = container, run = run))
            for (t in listOf("if", "while", "repeat", "foreach", "break", "continue", "stop", "wait_until")) act(t, true)
            act("t_say") { out += it["m"] }; act("t_boom") { throw ActionError("bum") }; act("t_sleep") { delay(it.num("ms").toLong()) }
            act("t_inc") { Store.setVar(it["v"], (Magic.variable(it["v"], it.scope).numOrNull() ?: 0.0) + 1, it.scope) }
            Registry.add(Def(Kind.CONSTRAINT, "t_expr", Cat.FLOW, "e", "e", emptyList(), emptySet(), check = { Magic.eval(it.raw("e"), it.scope).truthy() }))
            Registry.add(Def(Kind.TRIGGER, "t_ev", Cat.FLOW, "t", "t", emptyList(), emptySet(), match = { a, e -> a["k"].isEmpty() || a["k"] == e["k"] }))
            Registry.add(Def(Kind.TRIGGER, "macro_error", Cat.MACRO, "err", "err", emptyList(), emptySet()))
        }
    }
    @Before fun reset() { out.clear(); Store.macros.value = emptyList(); Magic.global = { Store.globals.value[it] }; Magic.system = { null } }

    private fun say(m: String, vararg c: Node) = Node("t_say", mapOf("m" to m), constraints = c.toList())
    private fun ex(e: String) = Node("t_expr", mapOf("e" to e))
    private fun macro(vararg a: Node, locals: Map<String, Any?> = emptyMap(), mode: RunMode = RunMode.PARALLEL) = Macro(name = "m", actions = a.toList(), mode = mode, locals = locals.mapValues { it.value.toJson() })
    private fun run(m: Macro) = runBlocking { withTimeout(5000) { Engine.start(m, Scope(m), "test")?.join() }; out.toList() }
    private fun waitFor(c: () -> Boolean) = runBlocking { withTimeout(5000) { while (!c()) delay(10) } }

    @Test fun ifElseAndActionConstraint() = assertEquals(listOf("else", "ok"), run(macro(
        Node("if", constraints = listOf(ex("1>2")), children = listOf(say("then")), orElse = listOf(say("else"))), say("no", ex("false")), say("ok", ex("true")))))

    @Test fun repeatWithBreakInsideIf() = assertEquals(listOf("1", "2", "fine"), run(macro(
        Node("repeat", mapOf("count" to "5"), children = listOf(Node("if", constraints = listOf(ex("loop_iteration == 3")), children = listOf(Node("break"))), say("{loop_iteration}"))), say("fine"))))

    @Test fun whileOnLocalVariable() = assertEquals(listOf("1", "2", "3"), run(macro(
        Node("while", constraints = listOf(ex("n < 3")), children = listOf(Node("t_inc", mapOf("v" to "n")), say("{lv=n}"))), locals = mapOf("n" to 0.0))))

    @Test fun foreachAndContinue() = assertEquals(listOf("0a", "2c"), run(macro(
        Node("foreach", mapOf("list" to "l"), children = listOf(Node("if", constraints = listOf(ex("iterator_value == 'b'")), children = listOf(Node("continue"))), say("{iterator_array_index}{iterator_value}"))),
        locals = mapOf("l" to listOf("a", "b", "c")))))

    @Test fun errorContinuesUnlessAskedToStop() {
        assertEquals(listOf("dopo"), run(macro(Node("t_boom"), say("dopo")))); out.clear()
        assertEquals(emptyList<String>(), run(macro(Node("t_boom", mapOf("_onError" to "stop")), say("dopo"))))
    }
    @Test fun stopInsideLoopEndsMacro() = assertEquals(listOf("a"), run(macro(Node("repeat", mapOf("count" to "3"), children = listOf(say("a"), Node("stop"))), say("mai"))))

    @Test fun waitUntilTimesOut() { val r = run(macro(Node("wait_until", mapOf("timeout" to "0.2", "var" to "ok"), constraints = listOf(ex("false"))), say("{lv=ok}"), locals = mapOf("ok" to ""))); assertEquals(listOf("false"), r) }

    @Test fun triggerSelectsMacroAndPassesText() {
        Store.macros.value = listOf(
            macro(say("si {k} {testo}")).copy(id = "1", triggers = listOf(Node("t_ev", mapOf("k" to "x")))),
            macro(say("altro")).copy(id = "2", triggers = listOf(Node("t_ev", mapOf("k" to "y")))),
            macro(say("spenta")).copy(id = "3", enabled = false, triggers = listOf(Node("t_ev"))),
            macro(say("vincolo")).copy(id = "4", constraints = listOf(ex("false")), triggers = listOf(Node("t_ev"))))
        Engine.emit("t_ev", "k" to "x", "testo" to "{v=segreto}"); waitFor { out.isNotEmpty() }; Thread.sleep(100)
        assertEquals(listOf("si x {v=segreto}"), out.toList())
    }
    @Test fun macroErrorTrigger() {
        Store.macros.value = listOf(macro(say("{macro_error_text}")).copy(id = "e", triggers = listOf(Node("macro_error"))))
        run(macro(Node("t_boom"))); waitFor { out.isNotEmpty() }; assertEquals(listOf("t_boom: bum"), out.toList())
    }
    @Test fun runModes() = runBlocking {
        fun m(mode: RunMode) = macro(say("a"), Node("t_sleep", mapOf("ms" to "150")), say("b"), mode = mode)
        suspend fun two(mode: RunMode): String { out.clear(); val m = m(mode); val j = listOfNotNull(Engine.start(m, Scope(m), "1").also { delay(50) }, Engine.start(m, Scope(m), "2")); j.joinAll(); return out.joinToString("") }
        assertEquals("aabb", two(RunMode.PARALLEL)); assertEquals("ab", two(RunMode.SKIP)); assertEquals("aab", two(RunMode.RESTART)); assertEquals("abab", two(RunMode.QUEUE))
    }
    @Test fun cancelStopsInfiniteLoopAndClearsState() = runBlocking {
        val m = macro(Node("while")); val j = Engine.start(m, Scope(m), "t")!!; delay(50); assertTrue(m.id in Engine.runningIds.value)
        Engine.cancel(m.id); withTimeout(2000) { j.join() }; delay(20); assertFalse(m.id in Engine.runningIds.value)
    }
    @Test fun runawayMacroIsBlocked() { val m = macro(say("x")); val j = (1..100).mapNotNull { Engine.start(m, Scope(m), "t") }; runBlocking { j.joinAll() }; assertEquals(40, j.size); assertEquals(40, out.size) }
}
