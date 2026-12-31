package org.autodroid.app.core

import android.util.AtomicFile
import java.io.File
import java.text.SimpleDateFormat
import java.util.*
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.flow.*
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.*
import kotlinx.serialization.json.*

@Serializable data class LogEntry(val t: Long, val level: String, val macro: String, val msg: String)

/** Stato persistente in file JSON privati dell'app. */
object Store {
    private lateinit var dir: File
    private val io = Executors.newSingleThreadExecutor()
    /** Il registro ha un thread suo: la sua attesa non deve ritardare macro e variabili. */
    private val logIo = Executors.newSingleThreadScheduledExecutor()
    private val queued = ConcurrentHashMap.newKeySet<String>()
    @Volatile private var failed = false
    val macros = MutableStateFlow<List<Macro>>(emptyList())
    val scenes = MutableStateFlow<List<Scene>>(emptyList())
    val globals = MutableStateFlow<Map<String, JsonElement>>(emptyMap())
    val settings = MutableStateFlow<Map<String, String>>(emptyMap())
    val log = MutableStateFlow<List<LogEntry>>(emptyList())
    /** Cresce a ogni scrittura di una variabile locale: le scene aperte da una macro in corso si aggiornano. */
    val localWrites = MutableStateFlow(0L)
    /** Notifica i cambi di variabile (nome, vecchio, nuovo). */
    var onVariable: (String, Any?, Any?) -> Unit = { _, _, _ -> }

    private val sm = MapSerializer(String.serializer(), String.serializer())
    private val vm = MapSerializer(String.serializer(), JsonElement.serializer())

    fun init(filesDir: File) {
        dir = filesDir
        macros.value = load("macros.json", ListSerializer(Macro.serializer()), emptyList())
        scenes.value = load("scenes.json", ListSerializer(Scene.serializer()), emptyList())
        globals.value = load("variables.json", vm, emptyMap())
        settings.value = load("settings.json", sm, emptyMap())
        log.value = load("log.json", ListSerializer(LogEntry.serializer()), emptyList())
        // Un'esecuzione ancora «in corso» nel file è stata interrotta dalla chiusura del processo.
        Runs.list.value = load(RUNS, ListSerializer(RunRec.serializer()), emptyList()).map { r -> if (r.state == "run") r.copy(state = "cancel") else r }; Runs.persist = ::saveRuns
    }

    private fun <T> load(n: String, s: KSerializer<T>, d: T): T {
        val f = File(dir, n)
        val txt = runCatching { AtomicFile(f).readFully().decodeToString() }.getOrNull() ?: return d
        return runCatching { AppJson.decodeFromString(s, txt) }.getOrElse {
            // Non sovrascrivere mai dati illeggibili: si conserva una copia.
            f.copyTo(File(dir, "$n.corrupt-${System.currentTimeMillis()}"), true); d
        }
    }
    /** [v] si legge al momento della scrittura: l'ultima scrittura contiene sempre lo stato più recente, e quelle in coda per lo stesso file si fondono. */
    private fun <T> save(n: String, s: KSerializer<T>, v: () -> T) { if (queued.add(n)) io.execute { queued.remove(n); write(n, s, v()) } }
    private fun <T> write(n: String, s: KSerializer<T>, v: T) {
        val a = AtomicFile(File(dir, n)); var o: java.io.FileOutputStream? = null
        try { o = a.startWrite(); o.write(AppJson.encodeToString(s, v).toByteArray()); a.finishWrite(o); if (n != LOG && n != RUNS) failed = false }
        catch (e: Exception) { o?.let(a::failWrite); if (n != LOG && n != RUNS) { failed = true; log("E", "", tr("Salvataggio non riuscito", "Save failed") + " ($n): ${e.message}") } }
    }
    /** Attende le scritture in coda. Falso se l'ultima non è riuscita. */
    fun synced(): Boolean { io.submit {}.get(); return !failed }
    private const val LOG = "log.json"; private const val RUNS = "runs.json"
    private var pendingRuns = false
    /** Al massimo una scrittura ogni 10 secondi: le macro frequenti non devono consumare batteria e memoria. */
    @Synchronized private fun saveRuns() { if (!pendingRuns) { pendingRuns = true; logIo.schedule({ synchronized(this) { pendingRuns = false }; write(RUNS, ListSerializer(RunRec.serializer()), Runs.list.value) }, if (Runs.list.value.isEmpty()) 0 else 10, TimeUnit.SECONDS) } }

    fun macro(id: String) = macros.value.firstOrNull { it.id == id }
    /** Le azioni possono indicare una macro per id (scelta da elenco) o per nome. */
    fun findMacro(ref: String) = macro(ref) ?: macros.value.firstOrNull { it.name.equals(ref, true) }
    fun put(m: Macro) { macros.update { l -> if (l.any { it.id == m.id }) l.map { if (it.id == m.id) m else it } else l + m }; saveMacros() }
    fun delete(id: String) { macros.update { l -> l.filter { it.id != id } }; saveMacros() }
    fun setEnabled(id: String, on: Boolean) = macro(id)?.let { if (it.enabled != on) put(it.copy(enabled = on)) }
    private fun saveMacros() = save("macros.json", ListSerializer(Macro.serializer())) { macros.value }

    fun scene(ref: String) = scenes.value.find(ref)
    fun putScene(s: Scene) { scenes.update { l -> if (l.any { it.id == s.id }) l.map { if (it.id == s.id) s else it } else l + s }; saveScenes() }
    fun deleteScene(id: String) { scenes.update { l -> l.filter { it.id != id } }; saveScenes() }
    private fun saveScenes() = save("scenes.json", ListSerializer(Scene.serializer())) { scenes.value }

    fun setGlobal(name: String, v: Any?) {
        val old = globals.value[name]; val nv = v?.toJson()
        if (old == nv) return
        globals.update { if (nv == null) it - name else it + (name to nv) }
        save("variables.json", vm) { globals.value }
        onVariable(name, old?.toValue(), v)
    }

    fun setting(k: String, d: String = "") = settings.value[k] ?: d
    /** Tutti insieme: chi legge non vede mai un indirizzo nuovo con una chiave vecchia. */
    fun setSettings(m: Map<String, String>) { settings.update { it + m }; save("settings.json", sm) { settings.value } }
    fun setSetting(k: String, v: String) { settings.update { it + (k to v) }; save("settings.json", sm) { settings.value } }

    private var pendingLog = false
    @Synchronized fun log(level: String, macro: String, msg: String) {
        log.update { (it + LogEntry(System.currentTimeMillis(), level, macro, msg.take(2000))).takeLast(1000) }
        if (!pendingLog) { pendingLog = true; logIo.schedule({ synchronized(this) { pendingLog = false }; write(LOG, ListSerializer(LogEntry.serializer()), log.value) }, 1500, TimeUnit.MILLISECONDS) }
    }
    fun clearLog() { log.value = emptyList(); logIo.execute { AtomicFile(File(dir, LOG)).delete() } }
    fun fmt(t: Long): String = SimpleDateFormat("dd/MM HH:mm:ss", Locale.getDefault()).format(Date(t))

    /** Variabile: locale se dichiarata nella macro, altrimenti globale. [ref] può avere un percorso, es. lista[0]. */
    fun setVar(ref: String, v: Any?, scope: Scope) {
        if (ref.isBlank()) return
        scope.step?.output(ref.trim(), v)
        val name = ref.substringBefore('[').substringBefore('.').trim(); val rest = Magic.resolve(ref.trim().drop(name.length), scope)
        val local = scope.locals.containsKey(name)
        val nv = if (rest.isEmpty()) v else (if (local) scope.locals[name] else globals.value[name])?.toValue().withPath(rest, v)
        if (local) { if (nv == null) scope.locals.remove(name) else scope.locals[name] = nv.toJson(); localWrites.update { it + 1 } } else setGlobal(name, nv)
    }
}
