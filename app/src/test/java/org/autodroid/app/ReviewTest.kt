package org.autodroid.app

import java.net.InetSocketAddress
import java.net.Socket
import java.time.*
import java.util.Collections
import kotlinx.coroutines.*
import org.autodroid.app.core.*
import org.autodroid.app.engine.*
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

/** Un test per ogni difetto trovato dalla revisione del 29/12/2026. */
class ReviewTest {
    companion object {
        val out: MutableList<String> = Collections.synchronizedList(ArrayList())
        init {
            fun act(t: String, container: Boolean = false, run: suspend (Args) -> Unit = {}) = Registry.add(Def(Kind.ACTION, t, Cat.FLOW, t, t, emptyList(), emptySet(), container = container, run = run))
            act("parallel", true); act("while", true); act("t_say") { out += it["m"] }; act("t_idle") { Engine.idle { out += "idle ${Engine.busy.value}" } ; out += "busy ${Engine.busy.value}" }
            fun con(t: String, f: suspend () -> Boolean) = Registry.add(Def(Kind.CONSTRAINT, t, Cat.FLOW, t, t, emptyList(), emptySet(), check = { f() }))
            con("t_true") { true }; con("t_false") { false }; con("t_err") { throw ActionError("posizione spenta") }; con("t_slow") { delay(1500); true }
            Registry.add(Def(Kind.TRIGGER, "t_ev", Cat.FLOW, "t", "t", emptyList(), emptySet()))
        }
    }
    @Before fun reset() { out.clear(); Store.macros.value = emptyList(); Magic.global = { null }; Magic.system = { null } }
    private fun n(t: String, vararg c: Node) = Node(t, children = c.toList())
    private fun say(m: String) = Node("t_say", mapOf("m" to m))
    private fun ok(vararg l: Node) = runBlocking { Engine.checkAll(l.toList(), Scope(null)) }
    private fun waitFor(ms: Long = 5000, c: () -> Boolean) = runBlocking { withTimeout(ms) { while (!c()) delay(10) } }

    @Test fun slowConstraintDoesNotDelayOtherMacros() {
        Store.macros.value = listOf(
            Macro(id = "a", name = "lenta", triggers = listOf(Node("t_ev")), constraints = listOf(Node("t_slow")), actions = listOf(say("lenta"))),
            Macro(id = "b", name = "veloce", triggers = listOf(Node("t_ev")), actions = listOf(say("veloce"))))
        Engine.emit("t_ev"); waitFor(1000) { "veloce" in out }; assertFalse("lenta" in out); waitFor { "lenta" in out }
    }
    @Test fun eventsOfOneMacroStayInOrder() {
        Store.macros.value = listOf(Macro(id = "o", name = "o", mode = RunMode.QUEUE, triggers = listOf(Node("t_ev")), actions = listOf(say("{k}"))))
        for (i in 1..5) { Engine.emit("t_ev", "k" to "$i"); Thread.sleep(30) }
        waitFor { out.size == 5 }; assertEquals(listOf("1", "2", "3", "4", "5"), out.toList())
    }
    @Test fun failedConstraintIsNeverSatisfied() {
        assertFalse(ok(n("not", Node("t_err")))); assertFalse(ok(n("xor", Node("t_true"), Node("t_err")))); assertFalse(ok(n("or", Node("t_false"), Node("t_err")))); assertFalse(ok(n("not", n("and", Node("t_true"), Node("t_err")))))
        assertTrue(ok(n("or", Node("t_err"), Node("t_true")))); assertTrue(ok(n("not", Node("t_false")))); assertFalse(ok(n("not", Node("inesistente"))))
        assertTrue(ok(n("not", Node("t_true").copy(enabled = false))))
    }
    @Test fun parallelBranchCanBeStopped() = runBlocking {
        val m = Macro(id = "p", name = "p", actions = listOf(n("parallel", Node("while"))))
        Engine.start(m, Scope(m), "t")!!.join(); delay(50); assertTrue("p" in Engine.runningIds.value); assertTrue(Engine.busy.value > 0)
        Engine.cancel("p"); withTimeout(2000) { while ("p" in Engine.runningIds.value || Engine.busy.value != 0) delay(10) }
    }
    @Test fun waitingMacroLetsTheCpuSleep() = runBlocking {
        val m = Macro(id = "w", name = "w", actions = listOf(Node("t_idle"))); Engine.start(m, Scope(m), "t")!!.join()
        assertEquals(listOf("idle 0", "busy 1"), out.toList()); assertEquals(0, Engine.busy.value)
    }
    @Test fun expressionsShortCircuit() {
        fun e(s: String) = Expr(s, { "" }, { if (it == "x") "" else throw ExprError("letta $it") }).eval()
        assertEquals(true, e("x == '' || num(x) > 5")); assertEquals(false, e("x != '' && num(x) + y > 5")); assertEquals(true, e("(1 > 2 && y) || 3 == 3"))
        assertThrows(ExprError::class.java) { e("true || (") }; assertThrows(ExprError::class.java) { e("false || y") }
    }
    @Test fun codesAreNotTurnedIntoNumbers() {
        for (s in listOf("123E4567", "1.10", "12345678901234567890", "0123", "1.", "NaN", "Infinity")) assertEquals(s, parseValue(s))
        for ((s, v) in listOf("12" to 12.0, "-3.5" to -3.5, "0" to 0.0, "0.6" to 0.6)) assertEquals(v, parseValue(s))
    }
    @Test fun cronKeepsRunningWhenTheHourRepeats() {
        val z = ZoneId.of("Europe/Rome"); val first = LocalDateTime.of(2026, 10, 25, 2, 55).atZone(z)
        assertEquals(300, Duration.between(first, Schedule.cron(first, "*/5 * * * *")).seconds)
        assertEquals(LocalDate.of(2026, 10, 26), Schedule.cron(LocalDateTime.of(2026, 10, 25, 2, 30).atZone(z), "30 2 * * *")!!.toLocalDate())
    }
    @Test fun customTokenDoesNotFollowRedirect() {
        val seen = Collections.synchronizedList(ArrayList<String>())
        fun srv(f: (com.sun.net.httpserver.HttpExchange) -> Unit) = com.sun.net.httpserver.HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply { createContext("/") { x -> f(x); x.close() }; start() }
        val b = srv { x -> seen += x.requestHeaders.keys.map { it.lowercase() }; x.sendResponseHeaders(200, -1) }
        val a = srv { x -> x.responseHeaders.add("Location", "http://127.0.0.1:${b.address.port}/"); x.sendResponseHeaders(307, -1) }
        try { HttpClient.send(HttpCall(url = "http://127.0.0.1:${a.address.port}/", headers = listOf("X-Api-Key" to "s", "Accept" to "a/b"))) } finally { a.stop(0); b.stop(0) }
        assertTrue("accept" in seen); assertFalse("x-api-key" in seen)
    }

    @org.junit.Test fun avvioContatoUnaVoltaSola() {
        val f = org.autodroid.app.svc.Boot::fresh; val lungo = 90_000_000L
        org.junit.Assert.assertTrue(f(7, 8, lungo))      // sbloccato molto dopo il riavvio
        org.junit.Assert.assertFalse(f(8, 8, 1_000L))    // arresto forzato poco dopo l'avvio
        org.junit.Assert.assertFalse(f(null, 8, lungo))  // app appena installata
        org.junit.Assert.assertTrue(f(null, 8, 60_000L))
        org.junit.Assert.assertFalse(f(8, -1, lungo))
    }
}
