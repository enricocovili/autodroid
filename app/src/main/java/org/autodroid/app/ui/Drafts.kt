package org.autodroid.app.ui

import android.util.AtomicFile
import java.io.File
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.autodroid.app.core.*

/** Macro in modifica. [base] è la versione salvata; nullo se la macro non è mai stata salvata e va considerata modificata. */
@Serializable data class Draft(val macro: Macro, val base: Macro?, val isNew: Boolean) { val dirty get() = macro != base }

/** Una sola bozza alla volta, copiata su file: sopravvive a rotazione e morte del processo. */
object Drafts {
    val current = MutableStateFlow<Draft?>(null)
    val canUndo = MutableStateFlow(false)
    val clipboard = MutableStateFlow<Placed?>(null)
    private val history = ArrayDeque<Macro>()
    private var lastTag: String? = null
    private var file: File? = null
    private val json = Json { ignoreUnknownKeys = true }

    @OptIn(FlowPreview::class) fun init(dir: File, scope: CoroutineScope) {
        if (file != null) return
        file = File(dir, "draft.json")
        if (current.value == null) current.value = runCatching { json.decodeFromString<Draft>(AtomicFile(file!!).readFully().decodeToString()) }.getOrNull()
        scope.launch(Dispatchers.IO) { current.drop(1).debounce(500).collect { flush() } }
    }

    @Synchronized fun flush() {
        val a = AtomicFile(file ?: return); val d = current.value
        // La bozza si elimina solo quando la macro salvata è davvero su disco.
        if (d == null) { if (Store.synced()) a.delete(); return }
        val o = a.startWrite()
        try { o.write(json.encodeToString(Draft.serializer(), d).toByteArray()); a.finishWrite(o) } catch (e: Exception) { a.failWrite(o); Store.log("E", d.macro.name, tr("Bozza non salvata su file", "Draft not written to file") + ": ${e.message}") }
    }

    fun open(m: Macro, isNew: Boolean = false, template: Boolean = false) { val u = m.uniqueIds(); reset(); current.value = Draft(u, if (template) null else u, isNew) }
    fun close() { reset(); current.value = null }
    private fun reset() { history.clear(); lastTag = null; canUndo.value = false }

    /** [tag] uguale al precedente = stessa modifica che continua (es. digitazione): un solo passo di annullamento. */
    fun update(tag: String? = null, f: (Macro) -> Macro) {
        val d = current.value ?: return; val n = f(d.macro); if (n == d.macro) return
        if (tag == null || tag != lastTag) { history.addLast(d.macro); if (history.size > 60) history.removeFirst() }
        lastTag = tag; canUndo.value = true; current.value = d.copy(macro = n)
    }
    fun undo() { val m = history.removeLastOrNull() ?: return; lastTag = null; canUndo.value = history.isNotEmpty(); current.update { it?.copy(macro = m) } }

    /** Salva e restituisce la macro salvata. */
    fun save(): Macro? {
        val d = current.value ?: return null
        val m = if (d.macro.name.isBlank()) d.macro.copy(name = autoName(d.macro)) else d.macro.copy(name = d.macro.name.trim())
        Store.put(m); close(); return m
    }
    private fun autoName(m: Macro): String {
        val t = m.triggers.firstOrNull()?.let { Registry.get(Kind.TRIGGER, it.type)?.label }; val a = m.actions.firstOrNull()?.let { Registry.get(Kind.ACTION, it.type)?.label }
        return listOfNotNull(t, a).joinToString(", ").ifEmpty { tr("Macro senza nome", "Unnamed macro") }
    }
}
