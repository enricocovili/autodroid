package org.autodroid.app

import kotlinx.coroutines.*
import org.autodroid.app.core.*
import org.autodroid.app.engine.*
import org.junit.Assert.*
import org.junit.Test

class AwaitTriggerTest {
    init { if (Registry.get(Kind.TRIGGER, "time") == null) registerTriggers() }
    private val scope = Scope(Macro(name = "M", enabled = true), locals = java.util.concurrent.ConcurrentHashMap(mapOf("soglia" to 20.0.toJson())))
    private fun low(prev: Int, now: Int) = Engine.emit("battery_level", "battery_level" to now, "battery_level_prev" to prev)

    @Test fun returnsTheMatchingEventWithRuntimeVariables() = runBlocking {
        val n = listOf(Node("battery_level", mapOf("op" to "below", "value" to "{v=soglia}"), id = "B"), Node("unlock", id = "U", enabled = false))
        val r = async(Dispatchers.Default) { awaitTrigger(n, scope, 5000) }; delay(300)
        Engine.emit("unlock"); low(50, 40); delay(100); assertFalse(r.isCompleted); low(21, 20)
        val e = r.await()!!; assertEquals("20", e["battery_level"]); assertEquals("B", e["trigger_id"]); assertTrue(e["trigger_that_fired"].isNotEmpty())
    }
    @Test fun targetedEventsOfOtherNodesAreIgnored() = runBlocking {
        val r = async(Dispatchers.Default) { awaitTrigger(listOf(Node("webhook", id = "W")), scope, 5000) }; delay(300)
        Sources.fireNode("X", "webhook"); delay(100); assertFalse(r.isCompleted); Sources.fireNode("W", "webhook", mapOf("webhook_body" to "ok")); assertEquals("ok", r.await()!!["webhook_body"])
    }
    @Test fun timesOutAndRejectsEmptyLists() = runBlocking {
        assertNull(awaitTrigger(listOf(Node("unlock")), scope, 100)); try { awaitTrigger(emptyList(), scope, 100); throw AssertionError("accettato") } catch (e: ActionError) {}
    }
}
