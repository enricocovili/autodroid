package org.autodroid.app.engine

import android.app.Activity
import android.app.Application
import android.content.*
import android.content.pm.PackageManager
import android.database.ContentObserver
import android.net.Uri
import android.os.*
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import org.autodroid.app.core.*
import org.autodroid.app.svc.*

/** Un trigger attivo: nodo, macro e parametri con testo magico risolto. */
class Act(val macro: Macro?, val n: Node, val def: Def, scope: Scope = Scope(macro)) { val a = Args(n, def, scope); val id get() = n.id }

/** Contesto di una sorgente in funzione: tutto ciò che registra viene annullato da [stop]. */
class Live(val c: Context, @Volatile var acts: List<Act>, private val name: String) {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default + CoroutineExceptionHandler { _, e -> error(e) })
    val main = Handler(Looper.getMainLooper())
    private val stops = ArrayList<() -> Unit>()
    fun onStop(f: () -> Unit) { synchronized(stops) { stops += f } }
    fun stop() { scope.cancel(); synchronized(stops) { stops.asReversed().toList().also { stops.clear() } }.forEach { runCatching(it).onFailure(::error) } }
    fun of(type: String) = acts.filter { it.n.type == type }
    fun error(e: Throwable) = Store.log("E", "", "$name: ${e.message ?: e.javaClass.simpleName}")
    fun log(m: String) = Store.log("I", "", m)

    /** [exported] serve per i broadcast di sistema inviati da processi diversi da system (telefono, Bluetooth, NFC). */
    fun receiver(vararg actions: String, exported: Boolean = false, scheme: String? = null, f: (Intent) -> Unit): Intent? {
        val r = object : BroadcastReceiver() { override fun onReceive(c: Context, i: Intent) { runCatching { f(i) }.onFailure(::error) } }
        val fl = IntentFilter().apply { actions.forEach(::addAction); scheme?.let(::addDataScheme) }
        val sticky = if (Build.VERSION.SDK_INT >= 33) c.registerReceiver(r, fl, if (exported) Context.RECEIVER_EXPORTED else Context.RECEIVER_NOT_EXPORTED) else c.registerReceiver(r, fl)
        onStop { c.unregisterReceiver(r) }; return sticky
    }
    fun observe(vararg uris: Uri, descendants: Boolean = false, f: () -> Unit) {
        val o = object : ContentObserver(main) { override fun onChange(self: Boolean) { runCatching(f).onFailure(::error) } }
        uris.forEach { c.contentResolver.registerContentObserver(it, descendants, o) }; onStop { c.contentResolver.unregisterContentObserver(o) }
    }
    /** Evento di stato acceso/spento, emesso solo ai cambiamenti rispetto a [now]. */
    fun onOff(type: String, now: Boolean?): OnChange<Boolean> = OnChange(now) { _, v -> Engine.emit(type, "state" to if (v) "on" else "off") }

    /** Emette solo se un trigger attivo corrisponde: evita di intasare il motore con sorgenti molto frequenti. */
    fun emitIf(type: String, vars: Map<String, String>) { val e = Event(type, vars); if (of(type).any { Sources.matches(it.n, it.def, it.a.scope, e) }) Engine.emit(e) }
    fun emitIf(type: String, vararg v: Pair<String, Any?>) = emitIf(type, v.associate { it.first to it.second.show() })

    /** Evento destinato a un solo trigger, dopo averne verificato i filtri. */
    fun fire(x: Act, vars: Map<String, String> = emptyMap()): Boolean {
        val e = Event(x.n.type, vars + ("trigger_id" to x.id))
        if (!Sources.matches(x.n, x.def, x.a.scope, e)) return false
        Sources.fireNode(x.id, x.n.type, vars); return true
    }
}

/**
 * [types] trigger serviti; [key] riassume ciò che, cambiando, richiede un riavvio (null = non serve).
 * Se la chiave resta uguale, la sorgente continua a girare e riceve solo l'elenco aggiornato dei trigger.
 */
class Source(val name: String, vararg val types: String, val key: (List<Act>) -> Any? = { if (it.isEmpty()) null else true }, val start: Live.() -> Unit)

/** Chiave per le sorgenti che dipendono dai parametri dei singoli trigger. */
fun byParams(l: List<Act>): Any? = if (l.isEmpty()) null else l.map { x -> x.id to x.def.fields.associate { it.key to x.a[it.key] } }.toSet()

/** Avvia e ferma gli ascoltatori di sistema in base ai trigger delle macro attive. */
object Sources {
    /** Dentro "Attendi un trigger" questi partono solo quando l'attesa comincia. */
    private val whileWaiting = setOf("time", "month_day", "interval", "cron", "sun", "calendar")
    private class Run(val key: Any, val live: Live)
    private val running = HashMap<Source, Run>()
    private val waiting = MutableStateFlow<Map<String, Act>>(emptyMap())
    private val pokes = MutableStateFlow(0)
    private var enabledBefore: Map<String, Pair<String, Boolean>>? = null
    private lateinit var app: Application

    /** Componenti esportati, abilitati solo finché una macro attiva li usa. */
    private val components = mapOf("svc.SmsReceiver" to "sms", "svc.CallReceiver" to "call_", "svc.EntryShare" to "share", "svc.EntrySelection" to "text_selection", "svc.EntryLink" to "link", "svc.EntryNfc" to "nfc_tag", "svc.PluginReceiver" to "plugin_event")

    fun start(c: Context) {
        app = c.applicationContext as Application
        Store.onVariable = { n, old, new -> Engine.emit("variable", "variable_name" to n, "variable_value" to new, "variable_prev" to old) }
        runCatching { watchTorch(app) }.onFailure { Store.log("E", "", "Torcia: ${it.message}") }
        Bridge.foreground = { Foreground.now(app) }
        bridgeMqtt()
        app.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            // Al ritorno nell'app i permessi possono essere cambiati e il servizio può ripartire.
            override fun onActivityResumed(a: Activity) { poke(); MainService.ensure(app) }
            override fun onActivityCreated(a: Activity, b: android.os.Bundle?) {}; override fun onActivityStarted(a: Activity) {}; override fun onActivityPaused(a: Activity) {}
            override fun onActivityStopped(a: Activity) {}; override fun onActivitySaveInstanceState(a: Activity, b: android.os.Bundle) {}; override fun onActivityDestroyed(a: Activity) {}
        })
        Engine.bg.launch { keepCpuAwake() }
        Engine.bg.launch {
            var first = true
            combine(Store.macros, Store.settings, Store.globals, waiting, pokes) { _, _, _, _, _ -> }.conflate().collect {
                try { sync() } catch (e: CancellationException) { throw e } catch (e: Throwable) { Store.log("E", "", "Sorgenti: $e") }
                if (first) { first = false; Engine.emit("app_started") }
                delay(150)
            }
        }
    }

    /** Ricontrolla permessi e sorgenti. */
    fun poke() { pokes.update { it + 1 } }

    private fun act(m: Macro?, n: Node) = Registry.get(Kind.TRIGGER, n.type)?.let { Act(m, n, it) }
    private fun active(): List<Act> {
        if (!Engine.active) return emptyList()
        val own = Store.macros.value.filter { it.enabled }.flatMap { m ->
            val inWait = m.actions.asSequence().flatMap { it.walk() }.filter { it.type == "wait_trigger" && it.enabled }.flatMap { it.children }.filter { it.type !in whileWaiting }
            (m.triggers.asSequence() + inWait).filter { it.enabled }.mapNotNull { act(m, it) }.toList()
        }
        return (waiting.value.values + own).distinctBy { it.id }
    }

    private suspend fun sync() {
        val acts = active(); val used = acts.map { it.n.type }.toSet()
        for ((cls, type) in components) component(cls, used.any { if (type.endsWith("_")) it.startsWith(type) else it == type })
        // Fino alla 0.1.0 era acceso solo con il trigger «assistente»: ora apre l'assistente vocale e deve restare disponibile.
        component("svc.EntryAssist", true)
        val slots = Store.macros.value.flatMap { m -> m.triggers.filter { it.type == "tile" }.map { it.p["slot"] ?: "1" } }.toSet()
        for (i in 1..5) component("svc.Tile$i", "$i" in slots)

        for (s in sources) {
            currentCoroutineContext().ensureActive()
            val mine = acts.filter { it.n.type in s.types }; val cur = running[s]
            val base = try { s.key(mine) } catch (e: Exception) { Store.log("E", "", "${s.name}: ${e.message}"); continue }
            // I permessi fanno parte della chiave: appena concessi, la sorgente riparte.
            val needs = mine.flatMap { it.def.needs }.toSet().associateWith { runCatching { Needs.ok(app, it) }.getOrDefault(false) }
            val key = base?.let { it to needs }
            if (cur?.key == key) { cur?.live?.acts = mine; continue }
            if (cur != null) { cur.live.stop(); running.remove(s) }
            if (key == null) continue
            for ((n, ok) in needs) if (!ok) Store.log("E", mine.filter { n in it.def.needs }.mapNotNull { it.macro?.name }.distinct().joinToString(), "${s.name}: ${tr("manca l'accesso", "missing access")} «${Needs.title(n)}»")
            val live = Live(app, mine, s.name)
            try { s.start(live) } catch (e: Throwable) { live.error(e) }
            running[s] = Run(key, live)
        }
        TimeHub.forget(app)
        // Una zona non più sorvegliata va dimenticata: riattivando la macro non deve scattare per uno stato vecchio.
        statePrefs(app).let { p -> p.all.keys.filter { k -> listOf("fence_", "beacon_").any { t -> k.startsWith(t) && acts.none { k.startsWith("$t${it.id}_") } } }.takeIf { it.isNotEmpty() }?.let { l -> p.edit().apply { l.forEach(::remove) }.apply() } }

        val now = Store.macros.value.associate { it.id to (it.name to it.enabled) }
        enabledBefore?.let { old -> for ((id, v) in now) if (old[id]?.second?.let { it != v.second } == true) Engine.emit("macro_enabled", "state" to if (v.second) "on" else "off", "enabled_macro" to v.first, "enabled_macro_id" to id) }
        enabledBefore = now
        MainService.ensure(app)
    }

    private fun component(cls: String, on: Boolean) {
        val n = ComponentName(app.packageName, "org.autodroid.app.$cls"); val want = if (on) PackageManager.COMPONENT_ENABLED_STATE_ENABLED else PackageManager.COMPONENT_ENABLED_STATE_DISABLED
        runCatching { if (app.packageManager.getComponentEnabledSetting(n) != want) app.packageManager.setComponentEnabledSetting(n, want, PackageManager.DONT_KILL_APP) }.onFailure { Store.log("E", "", "$cls: ${it.message}") }
    }

    fun matches(n: Node, d: Def, s: Scope, e: Event): Boolean = try { d.match?.invoke(Args(n, d, s), e) ?: true } catch (x: Exception) { Store.log("E", s.macro?.name ?: "", "${d.label}: ${x.message}"); false }

    /** Scatto mirato: raggiunge sia la macro con quel trigger sia le azioni "Attendi un trigger" in corso. */
    fun fireNode(id: String, type: String, vars: Map<String, String> = emptyMap(), blocked: () -> Unit = {}) {
        if (!Engine.active) return
        Engine.emitTo(id, vars, blocked); Engine.events.tryEmit(Event(type, vars + ("trigger_id" to id)))
    }
    /** Trigger attivi di un tipo, per widget, riquadri e scorciatoie. */
    fun find(id: String): Pair<Macro, Node>? = Store.macros.value.firstNotNullOfOrNull { m -> m.triggers.firstOrNull { it.id == id }?.let { m to it } }

    suspend fun await(nodes: List<Node>, scope: Scope, timeoutMs: Long): Event? {
        val l = nodes.filter { it.enabled }.mapNotNull { n -> Registry.get(Kind.TRIGGER, n.type)?.let { n to it } }
        if (l.isEmpty()) fail(tr("Nessun trigger da attendere", "No trigger to wait for"))
        if (!Engine.active) fail(tr("AutoDroid è in pausa", "AutoDroid is paused"))
        // Id propri dell'attesa: due esecuzioni parallele non si disturbano, e gli intervalli partono da adesso.
        val mine = l.associate { (n, d) -> (n.id + ":" + newId()) to (n to d) }
        val acts = mine.mapValues { (k, v) -> Act(scope.macro, v.first.copy(id = if (v.first.type in whileWaiting || scope.macro?.enabled != true) k else v.first.id), v.second, scope) }
        suspend fun hit(e: Event): Event? {
            for (x in acts.values) if (x.n.type == e.type && matches(x.n, x.def, scope.withEvent(e), e)) {
                val ev = e.copy(vars = e.vars + mapOf("trigger_that_fired" to x.def.label, "trigger_id" to x.n.id.substringBefore(':')))
                if (Engine.checkAll(x.n.constraints, scope.withEvent(ev))) return ev
            }
            return null
        }
        val f = Engine.events.onSubscription { waiting.update { w -> w + acts } }.mapNotNull { hit(it) }
        try { return if (timeoutMs > 0) withTimeoutOrNull(timeoutMs) { f.first() } else f.first() } finally { waiting.update { it - acts.keys } }
    }

    /** Tiene sveglia la CPU mentre una macro lavora, non mentre attende (al massimo 10 minuti, rinnovati a ogni avvio o ripresa). */
    private suspend fun keepCpuAwake() {
        val wl = app.getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "autodroid:macro").apply { setReferenceCounted(false) }
        Engine.busy.collect { if (it > 0) wl.acquire(600_000) else if (wl.isHeld) wl.release() }
    }
    /** Copre l'intervallo tra la consegna di un evento di sistema e l'avvio della macro. */
    fun briefWake(c: Context) = runCatching { c.getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "autodroid:event").acquire(3_000) }

    private val sources = listOf(timeSource(), httpSource(), mqttSource(), ntfySource()) + systemSources() + audioSources() + sensorSources() + locationSources() + appSources() + userSources() + fileSources() +
        mailSources() + weatherSources() + hueSources() + stopwatchSources() + beaconSources() + carSources() + pluginSources() + sceneSources()
}

/** Attende uno dei [nodes] (trigger). Ritorna l'evento, oppure null allo scadere di [timeoutMs] (0 = senza limite). */
suspend fun awaitTrigger(nodes: List<Node>, scope: Scope, timeoutMs: Long): Event? = Sources.await(nodes, scope, timeoutMs)

fun appLabel(c: Context, pkg: String): String = runCatching { c.packageManager.run { getApplicationLabel(getApplicationInfo(pkg, 0)).toString() } }.getOrDefault(pkg)

/** Piccole preferenze interne delle sorgenti (stati da ricordare tra un avvio e l'altro). */
fun statePrefs(c: Context): SharedPreferences = c.getSharedPreferences("sources", Context.MODE_PRIVATE)

/** Nome del contatto, vuoto se sconosciuto o se manca il permesso. */
fun contactName(c: Context, number: String): String {
    if (number.isBlank() || c.checkSelfPermission(android.Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) return ""
    val u = Uri.withAppendedPath(android.provider.ContactsContract.PhoneLookup.CONTENT_FILTER_URI, Uri.encode(number))
    return runCatching { c.contentResolver.query(u, arrayOf(android.provider.ContactsContract.PhoneLookup.DISPLAY_NAME), null, null, null)?.use { if (it.moveToFirst()) it.getString(0) else null } }.getOrNull().orEmpty()
}
