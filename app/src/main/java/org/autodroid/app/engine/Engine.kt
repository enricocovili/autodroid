package org.autodroid.app.engine

import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.autodroid.app.core.*

class StopMacro : Exception()
private class BreakLoop : Exception()
private class ContinueLoop : Exception()
class ActionError(m: String) : Exception(m)
fun fail(m: String): Nothing = throw ActionError(m)

/** Riceve eventi, seleziona le macro, verifica i vincoli ed esegue le azioni. */
object Engine {
    val bg = CoroutineScope(SupervisorJob() + Dispatchers.Default + CoroutineExceptionHandler { _, e -> Store.log("E", "", "Errore interno: $e") })
    val events = MutableSharedFlow<Event>(extraBufferCapacity = 256)
    private val running = ConcurrentHashMap<String, MutableList<Job>>()
    val runningIds = MutableStateFlow<Set<String>>(emptySet())
    private val queues = ConcurrentHashMap<String, Mutex>()
    private val recent = ConcurrentHashMap<String, ArrayDeque<Long>>()
    val lastRun = ConcurrentHashMap<String, Long>()
    private val queue = Channel<suspend () -> Unit>(Channel.UNLIMITED)
    /** Una fila per macro: i vincoli lenti di una non rallentano le altre, e gli eventi della stessa restano in ordine. */
    private val gates = ConcurrentHashMap<String, Mutex>()

    private class Busy(val on: Boolean) : AbstractCoroutineContextElement(Busy) { companion object : CoroutineContext.Key<Busy> }
    /** Quante esecuzioni stanno lavorando davvero: solo queste tengono sveglia la CPU, non quelle in attesa. */
    val busy = MutableStateFlow(0)
    private suspend fun <T> working(f: suspend () -> T): T { busy.update { it + 1 }; try { return withContext(Busy(true)) { f() } } finally { busy.update { it - 1 } } }
    /** Attesa lunga: la CPU può dormire. Chi la usa deve prevedere un allarme o un evento di sistema che la risvegli. */
    suspend fun <T> idle(f: suspend () -> T): T {
        if (currentCoroutineContext()[Busy]?.on != true) return f()
        busy.update { it - 1 }; try { return withContext(Busy(false)) { f() } } finally { busy.update { it + 1 } }
    }

    init { bg.launch { for (f in queue) runCatching { f() }.onFailure { Store.log("E", "", "Evento: $it") } } }

    val active get() = Store.setting("active", "true") == "true"

    fun emit(type: String, vararg v: Pair<String, Any?>) = emit(Event(type, v.associate { it.first to it.second.show() }))
    fun emit(e: Event) {
        if (!active) return
        events.tryEmit(e)
        queue.trySend { dispatch(e) }
    }

    /** Scatto mirato (allarmi, webhook, widget…): solo il trigger con quell'id. */
    fun emitTo(nodeId: String, vars: Map<String, String> = emptyMap(), /** Chiamato se la macro non parte per i suoi vincoli. */ blocked: () -> Unit = {}) {
        if (!active) return
        val m = Store.macros.value.firstOrNull { m -> m.enabled && m.triggers.any { it.id == nodeId } } ?: return
        val n = m.triggers.first { it.id == nodeId }; if (!n.enabled) return
        queue.trySend { fire(m, listOf(n), Event(n.type, vars), blocked) }
    }

    private fun dispatch(e: Event) {
        for (m in Store.macros.value) if (m.enabled) fire(m, m.triggers.filter { n ->
            if (!n.enabled || n.type != e.type) return@filter false
            val d = Registry.get(Kind.TRIGGER, n.type) ?: return@filter false
            try { d.match?.invoke(Args(n, d, Scope(m, e)), e) ?: true } catch (x: Exception) { Store.log("E", m.name, "${d.label}: ${x.message}"); false }
        }, e)
    }

    /** Avvia la macro per il primo dei trigger [hits] con i vincoli soddisfatti. */
    private fun fire(m: Macro, hits: List<Node>, e: Event, blocked: () -> Unit = {}) {
        if (hits.isEmpty()) return
        val gate = gates.getOrPut(m.id) { Mutex() }
        // UNDISPATCHED: il posto nella fila si prende qui, nell'ordine di arrivo; yield sposta poi il lavoro su un altro thread.
        bg.launch(start = CoroutineStart.UNDISPATCHED) { gate.withLock { yield(); working { if (hits.none { tryFire(m, it, e) }) blocked() } } }
    }

    private suspend fun tryFire(m: Macro, n: Node, e: Event): Boolean {
        val d = Registry.get(Kind.TRIGGER, n.type)
        val ev = e.copy(vars = e.vars + mapOf("trigger_that_fired" to (d?.label ?: n.type), "trigger_id" to n.id))
        val s = Scope(m, ev)
        if (!checkAll(n.constraints, s)) return false
        if (!checkAll(m.constraints, s)) { Store.log("I", m.name, tr("Trigger ricevuto ma vincoli non soddisfatti", "Triggered but constraints not met") + ": ${d?.label}"); return false }
        if (!active) return false
        start(m, s, d?.label ?: n.type); return true
    }

    fun start(m: Macro, scope: Scope, why: String): Job? {
        val now = System.currentTimeMillis()
        // Protezione dai cicli (es. una macro che si riattiva da sola).
        val q = recent.getOrPut(m.id) { ArrayDeque() }
        synchronized(q) {
            while (q.isNotEmpty() && now - q.first() > 10_000) q.removeFirst()
            if (q.size >= 40) { if (q.size == 40) { q.addLast(now); Store.log("E", m.name, tr("Bloccata: oltre 40 avvii in 10 secondi", "Blocked: over 40 runs in 10 seconds")) }; return null }
            q.addLast(now)
        }
        val list = running.getOrPut(m.id) { java.util.Collections.synchronizedList(ArrayList()) }
        when (m.mode) {
            RunMode.SKIP -> if (list.any { it.isActive }) { Store.log("I", m.name, tr("Già in esecuzione: ignorata", "Already running: skipped")); return null }
            RunMode.RESTART -> list.toList().forEach { it.cancel() }
            else -> {}
        }
        lastRun[m.id] = now
        return track(m.id) {
            if (m.mode == RunMode.QUEUE) queues.getOrPut(m.id) { Mutex() }.withLock { working { runLogged(m, scope, why) } } else working { runLogged(m, scope, why) }
        }
    }
    /** Lancia un lavoro della macro [id] che «Ferma», «Ricomincia» e lo stato «In esecuzione» possono vedere. */
    private fun track(id: String, f: suspend () -> Unit): Job {
        val list = running.getOrPut(id) { java.util.Collections.synchronizedList(ArrayList()) }
        val job = bg.launch(start = CoroutineStart.LAZY) { f() }
        synchronized(list) { list.add(job); runningIds.update { it + id } }
        job.invokeOnCompletion { synchronized(list) { list.remove(job); if (list.isEmpty()) runningIds.update { it - id } } }
        job.start(); return job
    }

    private suspend fun runLogged(m: Macro, scope: Scope, why: String) {
        Store.log("I", m.name, "▶ $why"); val t = System.nanoTime()
        val trace = if (Runs.on) RunTrace(m, why, scope.event) else null; trace?.publish(); var end = "cancel"
        try {
            runList(m.actions, Scope(scope.macro, scope.event, scope.locals, scope.iter, trace)); end = "ok"
            Store.log("I", m.name, "✓ ${(System.nanoTime() - t) / 1_000_000} ms")
        } catch (e: StopMacro) { end = "stop"; Store.log("I", m.name, tr("■ Terminata da azione", "■ Stopped by action"))
        } catch (e: CancellationException) { Store.log("I", m.name, tr("■ Interrotta", "■ Cancelled")); throw e
        } catch (e: BreakLoop) { end = "ok" } catch (e: ContinueLoop) { end = "ok" } finally { trace?.end(end) }
        if (m.triggers.none { it.type == "macro_finished" }) emit("macro_finished", "finished_macro" to m.name, "finished_macro_id" to m.id)
    }

    /** Ferma anche la registrazione audio o video avviata dalla macro, che può durare più della macro stessa. */
    fun cancel(id: String) { running[id]?.toList()?.forEach { it.cancel() }; Captures.macroStopped(id) }
    fun cancelAll() { running.keys.forEach { cancel(it) }; Captures.macroStopped(null) }

    /** null = non verificabile (errore). Un vincolo che non si può verificare non è mai soddisfatto, nemmeno dentro «Nessuna di queste». */
    private suspend fun test(n: Node, s: Scope): Boolean? {
        val sub = n.children.filter { it.enabled }
        return when (n.type) {
            "and" -> all(sub, s)
            "or" -> if (sub.isEmpty()) true else any(sub, s)
            "xor" -> { var c = 0; var bad = false; for (x in sub) when (test(x, s)) { true -> c++; false -> {}; null -> bad = true }; if (bad) null else c == 1 }
            "not" -> any(sub, s)?.not()
            else -> {
                val d = Registry.get(Kind.CONSTRAINT, n.type) ?: return null.also { Store.log("E", s.macro?.name ?: "", tr("Vincolo sconosciuto", "Unknown constraint") + ": ${n.type}") }
                try { d.check!!(Args(n, d, s)) } catch (e: CancellationException) { throw e } catch (e: Exception) { Store.log("E", s.macro?.name ?: "", "${d.label}: ${e.message}"); null }
            }
        }
    }
    private suspend fun all(l: List<Node>, s: Scope): Boolean? { var r: Boolean? = true; for (n in l) when (test(n, s)) { true -> {}; false -> return false; null -> r = null }; return r }
    private suspend fun any(l: List<Node>, s: Scope): Boolean? { var r: Boolean? = false; for (n in l) when (test(n, s)) { true -> return true; false -> {}; null -> r = null }; return r }
    suspend fun checkAll(l: List<Node>, s: Scope): Boolean = all(l.filter { it.enabled }, s) == true

    suspend fun runList(l: List<Node>, s: Scope) { for (n in l) { currentCoroutineContext().ensureActive(); if (n.enabled) runStep(n, s) } }

    private suspend fun loopBody(n: Node, s: Scope, i: Int, extra: Map<String, Any?> = emptyMap()): Boolean {
        currentCoroutineContext().ensureActive(); yield()
        return try { runList(n.children, s.with(extra + ("loop_iteration" to (i + 1).toDouble()))); true } catch (e: ContinueLoop) { true } catch (e: BreakLoop) { false }
    }

    /** Esegue un solo blocco e ne restituisce esito e risultati: è così che un agente usa uno strumento. */
    suspend fun runStep(n: Node, s: Scope): Step {
        val d = Registry.get(Kind.ACTION, n.type); val st = Step(s.trace, s.step, n, d?.label ?: n.type); st.begin()
        try { runNode(n, s.at(st), d, st); st.end() }
        catch (e: StopMacro) { st.end("stop"); throw e } catch (e: BreakLoop) { st.end(); throw e } catch (e: ContinueLoop) { st.end(); throw e } catch (e: CancellationException) { st.end("stop"); throw e }
        return st
    }

    private suspend fun runNode(n: Node, s: Scope, def: Def?, st: Step) {
        val d = def ?: run { val m = tr("Azione sconosciuta", "Unknown action") + ": ${n.type}"; st.error(m); Store.log("E", s.macro?.name ?: "", m); return }
        val a = Args(n, d, s)
        when (n.type) {
            "if" -> { val yes = checkAll(n.constraints, s); st.msg = if (yes) tr("Condizione vera", "Condition true") else tr("Condizione falsa", "Condition false"); return runList(if (yes) n.children else n.orElse, s) }
            "while" -> { var i = 0; while (checkAll(n.constraints, s) && loopBody(n, s, i)) i++; return }
            "do_while" -> { var i = 0; do { if (!loopBody(n, s, i)) break; i++ } while (checkAll(n.constraints, s)); return }
            "wait_until" -> {
                val to = a.num("timeout"); val ok = if (to > 0) withTimeoutOrNull((to * 1000).toLong()) { while (!checkAll(n.constraints, s)) delay(500); true } else { while (!checkAll(n.constraints, s)) delay(500); true }
                Store.setVar(a["var"], ok == true, s); return
            }
        }
        if (!checkAll(n.constraints, s)) { st.state = "skip"; st.msg = tr("Saltata: vincoli non soddisfatti", "Skipped: constraints not met"); return }
        try {
            when (n.type) {
                "repeat" -> { val c = a.int("count", 1); for (i in 0 until c) if (!loopBody(n, s, i)) break }
                "foreach" -> {
                    val items = when (val v = Magic.variable(a.raw("list"), s)) {
                        is List<*> -> v.mapIndexed { i, x -> i.toDouble() to x }
                        is Map<*, *> -> v.entries.map { it.key to it.value }
                        else -> v.show().split("\n").filter { it.isNotEmpty() }.mapIndexed { i, x -> i.toDouble() to x }
                    }
                    for ((i, kv) in items.withIndex()) if (!loopBody(n, s, i, mapOf("iterator_value" to kv.second, "iterator_dictionary_key" to kv.first, "iterator_array_index" to i.toDouble()))) break
                }
                "parallel" -> track(s.macro?.id ?: "") { working { try { runList(n.children, s) } catch (_: StopMacro) {} catch (_: BreakLoop) {} catch (_: ContinueLoop) {} } }
                "group" -> runList(n.children, s)
                "break" -> throw BreakLoop(); "continue" -> throw ContinueLoop(); "stop" -> throw StopMacro()
                else -> d.run!!(a)
            }
        } catch (e: CancellationException) { throw e } catch (e: StopMacro) { throw e } catch (e: BreakLoop) { throw e } catch (e: ContinueLoop) { throw e
        } catch (e: Throwable) {
            val msg = "${d.label}: ${e.message ?: e.javaClass.simpleName}"
            st.error(e.message ?: e.javaClass.simpleName); Store.log("E", s.macro?.name ?: "", msg)
            if (s.event?.type != "macro_error") emit("macro_error", "macro_error_text" to msg, "macro_error_macro_name" to s.macro?.name)
            if (n.p["_onError"] == "stop") throw StopMacro()
        }
    }
}
