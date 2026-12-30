package org.autodroid.app.core

import java.util.Collections
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.serialization.Serializable

/** Un blocco eseguito: cosa ha ricevuto e cosa ha prodotto. [state]: run, ok, error, skip, stop. */
@Serializable data class StepRec(val node: String, val type: String, val label: String, val depth: Int, val t: Long, val ms: Long = 0, val state: String = "run", val input: Map<String, String> = emptyMap(), val output: Map<String, String> = emptyMap(), val msg: String = "")
/** Un'esecuzione della macro. [state]: run, ok, error, stop, cancel. */
@Serializable data class RunRec(val id: String, val macro: String, val name: String, val why: String, val t: Long, val ms: Long = 0, val state: String = "run", val event: String = "", val vars: Map<String, String> = emptyMap(), val steps: List<StepRec> = emptyList(), /** Blocchi eseguiti ma non registrati, nei cicli lunghi. */ val more: Int = 0)

/** Raccoglie i dati di un blocco mentre viene eseguito. */
class Step(private val trace: RunTrace?, val parent: Step?, val node: Node, private val label: String) {
    val depth: Int = (parent?.depth ?: -1) + 1
    private val t = System.currentTimeMillis(); private val t0 = System.nanoTime()
    private val input = Collections.synchronizedMap(LinkedHashMap<String, String>()); private val output = Collections.synchronizedMap(LinkedHashMap<String, String>())
    /** Risultati ed errori di questo blocco e di quelli che contiene: servono all'agente per sapere com'è andato uno strumento. */
    val results: MutableMap<String, Any?> = Collections.synchronizedMap(LinkedHashMap()); val errors: MutableList<String> = Collections.synchronizedList(ArrayList())
    @Volatile var state = "run"; @Volatile var msg = ""; @Volatile private var ms = 0L
    private val slot = trace?.add(this) ?: false

    fun begin() { if (slot) trace?.publish() }
    fun input(k: String, v: String) { if (slot && input.size < 40) input[k] = if (isSecretKey(k)) (if (v.isEmpty()) "" else "••••") else ImportExport.redact(v).take(Runs.TEXT) }
    /** Un valore scritto come password non resta nello storico e non arriva a un agente AI, comunque si chiami la variabile. */
    fun hide(k: String) { if (k in output) output[k] = "••••"; var s: Step? = this; while (s != null) { if (k in s.results) s.results[k] = "••••"; s = s.parent } }
    fun output(k: String, v: Any?) {
        if (slot && output.size < 40) output[k] = if (isSecretKey(k)) "••••" else v.show().take(Runs.TEXT)
        var s: Step? = this; while (s != null) { s.results[k] = v; s = s.parent }
    }
    fun error(m: String) { msg = m; state = "error"; var s: Step? = this; while (s != null) { if (s.errors.size < 5) s.errors += m; s = s.parent }; trace?.failed = true }
    fun end(s: String = "ok") { if (state == "run") state = s; ms = (System.nanoTime() - t0) / 1_000_000; if (slot) trace?.publish() }
    fun rec() = StepRec(node.id, node.type, label, depth, t, ms, state, synchronized(input) { LinkedHashMap(input) }, synchronized(output) { LinkedHashMap(output) }, msg)
}

class RunTrace(private val macro: Macro, private val why: String, private val event: Event?, /** Falso per le prove di un singolo blocco: si leggono ma non entrano nello storico. */ private val keep: Boolean = true) {
    private val id = newId(); private val t = System.currentTimeMillis(); private val t0 = System.nanoTime(); private val steps = ArrayList<Step>(); private var more = 0
    @Volatile var failed = false; private var state = "run"; private var ms = 0L; private var version = 0L
    @Synchronized fun add(s: Step): Boolean = if (steps.size < Runs.STEPS) steps.add(s) else { more++; false }
    @Synchronized fun rec() = RunRec(id, macro.id, macro.name, why, t, ms, state, event?.type.orEmpty(), event?.vars.orEmpty().let { x -> val hidden = isSecretKey(x["variable_name"].orEmpty()); x.mapValues { (k, v) -> if (isSecretKey(k) || k == "plugin_text" /* il riassunto di un plugin ripete spesso ciò che si è scritto nella sua configurazione */ || hidden && (k == "variable_value" || k == "variable_prev")) "••••" else v.take(Runs.TEXT) } }, steps.map { it.rec() }, more)
    @Synchronized fun publish() { if (keep) Runs.put(rec()) }
    @Synchronized fun end(s: String) { state = if (s == "ok" && failed) "error" else s; ms = (System.nanoTime() - t0) / 1_000_000; publish() }
}

/** Storico delle esecuzioni, solo sul telefono: può contenere messaggi e dati personali, quindi non entra mai nelle esportazioni. */
object Runs {
    const val TEXT = 4000; const val STEPS = 100; private const val PER_MACRO = 10; private const val TOTAL = 80
    val list = MutableStateFlow<List<RunRec>>(emptyList())
    /** Scrittura su disco, impostata da [Store]. */
    var persist: () -> Unit = {}
    val on get() = Store.setting("runs_on", "true") == "true"
    private val cleared = AtomicLong(0)

    fun put(r: RunRec) {
        if (r.t < cleared.get()) return
        list.update { old ->
            if (old.any { it.id == r.id }) old.map { if (it.id == r.id) r else it }
            // Una macro che scatta spesso non deve cancellare lo storico delle altre.
            else { var n = 0; (listOf(r) + old).filter { it.macro != r.macro || ++n <= PER_MACRO }.take(TOTAL) }
        }
        if (r.state != "run") persist()
    }
    fun clear() { cleared.set(System.currentTimeMillis()); list.value = emptyList(); persist() }
    fun of(macro: String) = list.value.filter { it.macro == macro }
    fun lastStep(macro: String, node: String): StepRec? = list.value.asSequence().filter { it.macro == macro }.flatMap { r -> r.steps.asReversed() }.firstOrNull { it.node == node && it.state != "run" }
    fun lastTrigger(macro: String): RunRec? = list.value.firstOrNull { it.macro == macro && it.vars.isNotEmpty() && it.event != "manual" }

    /** Contesto per provare un blocco con i dati veri dell'ultima esecuzione: testi del trigger e variabili locali prodotte dai blocchi. */
    fun replay(m: Macro, trace: RunTrace? = null): Scope {
        val r = lastTrigger(m.id) ?: of(m.id).firstOrNull(); val s = Scope(m, r?.let { Event(it.event, it.vars) }, trace = trace)
        r?.steps?.forEach { x -> x.output.forEach { (k, v) -> val name = k.substringBefore('[').substringBefore('.'); if (name == k && s.locals.containsKey(k) && v.length < TEXT) s.locals[k] = parseValue(v).toJson() } }
        return s
    }
}
