package org.autodroid.app.engine

import android.annotation.SuppressLint
import android.content.*
import android.content.pm.ComponentInfo
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Parcel
import android.os.SystemClock
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.autodroid.app.core.*
import org.autodroid.app.engine.Kit.action
import org.autodroid.app.engine.Kit.constraint
import org.autodroid.app.engine.Kit.ctx
import org.autodroid.app.engine.Kit.io
import org.autodroid.app.engine.Kit.save
import org.autodroid.app.engine.Kit.warn
import org.autodroid.app.svc.PluginReceiver

private val pluginField = Field("plugin", "Plugin", "Plugin", FT.PLUGIN)

/** Il campo si legge grezzo: può contenere password, che non devono finire nello storico delle esecuzioni. */
private fun Args.plugin(): PluginRef {
    val r = try { PluginRef.parse(raw("plugin")) } catch (e: PluginDataError) { fail(e.message!!) } ?: fail(tr("Scegli un plugin", "Choose a plugin"))
    scope.step?.let { if (it.node === node) it.input("plugin", r.title) }
    if (r.bundle == null) fail(tr("Il plugin «${r.title}» è da configurare: apri il blocco e tocca Configura", "The plugin “${r.title}” is not configured: open the block and tap Configure"))
    return r
}

internal fun pluginActions() {
    action("plugin_run", Cat.APPS, "Esegui un plugin Tasker/Locale", "Run a Tasker/Locale plugin", pluginField,
        numb("timeout", "Attesa massima in secondi (vuoto = decisa dal plugin, 0 = non attendere)", "Longest wait in seconds (empty = set by the plugin, 0 = do not wait)"),
        variable("var", "Salva i valori restituiti in un dizionario", "Save the returned values to a dictionary")) { a ->
        val r = a.plugin(); val wait = pluginWait(if (a["timeout"].isBlank()) null else a.num("timeout"), r.timeout)
        val reply = PluginHost.fire(r, pluginReplace(r.bundle!!, a.scope), wait) ?: return@action
        reply.error?.let { fail(it) }
        if (reply.code == Tasker.MINOR) a.warn(reply.vars["errmsg"].show().ifBlank { tr("il plugin segnala problemi minori", "the plugin reports minor problems") }.take(500))
        a.save(reply.vars)
    }
}

internal fun pluginConstraints() {
    constraint("plugin_state", Cat.APPS, "Stato di un plugin Tasker/Locale", "Tasker/Locale plugin state", pluginField, choice("is", "Condizione", "Condition", "yes|Soddisfatta|Satisfied", "no|Non soddisfatta|Not satisfied"),
        numb("timeout", "Attesa massima in secondi", "Longest wait in seconds", "10"), variable("var", "Salva i valori restituiti in un dizionario", "Save the returned values to a dictionary")) { a ->
        val r = a.plugin(); val reply = PluginHost.query(r, pluginReplace(r.bundle!!, a.scope), (a.num("timeout", 10.0).coerceIn(1.0, 60.0) * 1000).toLong())
        // Sconosciuto non è mai soddisfatto: con un errore il motore blocca anche «Nessuna di queste».
        val ok = reply.satisfied ?: fail(tr("Il plugin «${r.title}» non sa dire se la condizione è vera", "The plugin “${r.title}” cannot tell whether the condition holds"))
        a.save(reply.vars); (a["is"] != "no") == ok
    }
}

internal fun pluginTriggers() = trig("plugin_event", Cat.APPS, "Evento o stato di un plugin Tasker/Locale", "Tasker/Locale plugin event or state", pluginField,
    choice("state", "Se il plugin controlla uno stato, scatta quando", "If the plugin checks a state, fire when", "on|Diventa vero|It becomes true", "off|Diventa falso|It becomes false", "any|A ogni cambiamento|It changes"),
    numb("poll", "Ricontrolla lo stato ogni (minuti, 0 = solo quando avvisa il plugin)", "Recheck the state every (minutes, 0 = only when the plugin notifies)", "15"),
    gives = "plugin_name plugin_text plugin_state plugin_var_*") { a, e -> e["trigger_id"] == a.node.id && e["plugin_state"].let { it == "event" || a.raw("state") == "any" || a.raw("state") == it } }

internal fun pluginSources() = listOf(Source("Plugin", "plugin_event", key = { l -> if (l.isEmpty()) null else l.map { Triple(it.id, it.a.raw("plugin"), it.a.raw("poll")) }.toSet() }) { PluginWatch(this).start() })

/** Una schermata di configurazione offerta da un'app installata. */
class PluginChoice(val kind: String, val pkg: String, val activity: String, val name: String, val app: String)

/** Dialogo con i plugin. Tutti gli invii sono espliciti, verso il componente trovato nel pacchetto scelto dall'utente. */
@SuppressLint("QueryPermissionsNeeded")
object PluginHost {
    private val main = Handler(Looper.getMainLooper())

    fun kinds(k: Kind?) = when (k) { Kind.TRIGGER -> listOf(PluginRef.EVENT to Tasker.EDIT_EVENT, PluginRef.CONDITION to Tasker.EDIT_CONDITION); Kind.CONSTRAINT -> listOf(PluginRef.CONDITION to Tasker.EDIT_CONDITION); else -> listOf(PluginRef.SETTING to Tasker.EDIT_SETTING) }
    fun editAction(kind: String) = when (kind) { PluginRef.EVENT -> Tasker.EDIT_EVENT; PluginRef.CONDITION -> Tasker.EDIT_CONDITION; else -> Tasker.EDIT_SETTING }

    fun installed(k: Kind?): List<PluginChoice> = kinds(k).flatMap { (kind, act) -> ctx.packageManager.queryIntentActivities(Intent(act), 0).filter { usable(it.activityInfo) }.map { PluginChoice(kind, it.activityInfo.packageName, it.activityInfo.name, it.loadLabel(ctx.packageManager).toString().trim(), Kit.appName(it.activityInfo.packageName)) } }
        .distinctBy { Triple(it.kind, it.pkg, it.activity) }.sortedWith(compareBy({ it.app.lowercase() }, { it.name.lowercase() }))
    private fun usable(i: ComponentInfo) = i.packageName != ctx.packageName && i.exported && i.enabled && i.applicationInfo.enabled
    private fun permitted(p: String?) = p == null || ctx.checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED

    /** Solo schermate che l'app dichiara davvero come plugin: una macro importata non può far aprire altro. */
    fun editIntent(r: PluginRef, variables: Collection<String>): Intent {
        if (ctx.packageManager.queryIntentActivities(Intent(editAction(r.kind)).setPackage(r.pkg), 0).none { it.activityInfo.name == r.activity && usable(it.activityInfo) }) missing(r)
        val names = variables.filter { it.matches(Regex("""[A-Za-z0-9]\w+[A-Za-z0-9]""")) }.distinct().sorted().take(200)
        return Intent(editAction(r.kind)).setComponent(ComponentName(r.pkg, r.activity)).putExtra(Tasker.BREADCRUMB, "AutoDroid").putExtra(Tasker.HOST_CAPABILITIES, Tasker.CAPABILITIES)
            .putExtra(Tasker.RELEVANT_VARIABLES, names.map { "%$it" }.toTypedArray()).apply { r.bundle?.let { putExtra(Tasker.BUNDLE, toBundle(it)); putExtra(Tasker.BLURB, r.blurb) } }
    }
    private fun missing(r: PluginRef): Nothing {
        if (runCatching { ctx.packageManager.getApplicationInfo(r.pkg, 0) }.isFailure) fail(tr("L'app del plugin non è installata", "The plugin's app is not installed") + ": ${r.pkg}")
        fail(tr("L'app «${Kit.appName(r.pkg)}» non offre più questo plugin", "The app “${Kit.appName(r.pkg)}” no longer offers this plugin") + ": ${r.title}")
    }

    /** Legge il risultato della schermata del plugin. @throws PluginDataError se i dati non si possono salvare. */
    fun edited(r: PluginRef, i: Intent?): PluginRef {
        val none = tr("Il plugin non ha restituito alcuna configurazione", "The plugin returned no configuration")
        try {
            val x = i?.extras ?: throw PluginDataError(none); val b = x.getBundle(Tasker.BUNDLE) ?: throw PluginDataError(none)
            return r.copy(blurb = x.getString(Tasker.BLURB).orEmpty().trim().take(1000), timeout = x.getInt(Tasker.REQUESTED_TIMEOUT, 0).coerceIn(0, 3_600_000), gives = relevantNames(x.getStringArray(Tasker.RELEVANT_VARIABLES).orEmpty().toList()), bundle = toValues(b)).also { it.encode() }
        } catch (e: PluginDataError) { throw e } catch (e: RuntimeException) { throw unreadable(e) }
    }
    /** Un oggetto di una classe che solo il plugin conosce fa fallire la lettura con BadParcelableException. */
    private fun unreadable(e: Exception) = PluginDataError(tr("Questo plugin salva dati che AutoDroid non può leggere", "This plugin stores data AutoDroid cannot read") + " (${e.javaClass.simpleName})")

    // ---- Bundle e valori ----

    @Suppress("DEPRECATION") private fun toValues(b: Bundle): Map<String, Any?> = b.keySet().associate { k -> (k ?: PluginData.refuse("null", b)) to when (val v = b.get(k)) { is Bundle -> toValues(v); is Map<*, *> -> PluginData.refuse(k, v); else -> v } }
    @Suppress("UNCHECKED_CAST") private fun toBundle(m: Map<String, Any?>): Bundle = Bundle().apply { for ((k, v) in m) when (v) {
        null -> putString(k, null); is String -> putString(k, v); is Boolean -> putBoolean(k, v); is Char -> putChar(k, v); is Int -> putInt(k, v); is Long -> putLong(k, v); is Short -> putShort(k, v); is Byte -> putByte(k, v); is Double -> putDouble(k, v); is Float -> putFloat(k, v)
        is IntArray -> putIntArray(k, v); is LongArray -> putLongArray(k, v); is ShortArray -> putShortArray(k, v); is BooleanArray -> putBooleanArray(k, v); is DoubleArray -> putDoubleArray(k, v); is FloatArray -> putFloatArray(k, v); is ByteArray -> putByteArray(k, v); is CharArray -> putCharArray(k, v)
        is Array<*> -> putStringArray(k, v as Array<String?>); is List<*> -> if (v.any { it is Int }) putIntegerArrayList(k, ArrayList(v as List<Int?>)) else putStringArrayList(k, ArrayList(v as List<String?>))
        is Map<*, *> -> putBundle(k, toBundle(v as Map<String, Any?>)); else -> PluginData.refuse(k, v)
    } }
    /** Dati illeggibili nella risposta non fanno fallire l'azione: si perdono solo quei valori. */
    @Suppress("DEPRECATION") private fun vars(x: Bundle?): Map<String, Any?> = runCatching { val b = x?.getBundle(Tasker.VARIABLES) ?: return emptyMap(); pluginVars(b.keySet().filterNotNull().associateWith { k -> runCatching { b.get(k) }.getOrNull() }) }.getOrDefault(emptyMap())

    // ---- invio ----

    private fun <T : ComponentInfo> pick(l: List<ResolveInfo>, get: (ResolveInfo) -> T?, perm: (T) -> String?): T? {
        val c = l.mapNotNull(get).filter(::usable); return c.firstOrNull { permitted(perm(it)) } ?: if (c.isEmpty()) null else fail(tr("Il plugin accetta solo app con un permesso particolare", "The plugin only accepts apps holding a special permission") + ": ${perm(c[0])}")
    }
    private fun receiver(r: PluginRef, action: String) = pick(ctx.packageManager.queryBroadcastReceivers(Intent(action).setPackage(r.pkg), 0), { it.activityInfo }) { it.permission }
    private fun service(r: PluginRef, action: String): ServiceInfo? = ctx.packageManager.queryIntentServices(Intent(action).setPackage(r.pkg), PackageManager.GET_META_DATA).mapNotNull { it.serviceInfo }.firstOrNull { usable(it) && permitted(it.permission) }

    /** INCLUDE_STOPPED_PACKAGES: il plugin l'ha scelto l'utente, deve rispondere anche se la sua app non è mai stata aperta. */
    private fun intent(action: String, r: PluginRef, values: Map<String, Any?>) = Intent(action).putExtra(Tasker.BUNDLE, toBundle(values)).putExtra(Tasker.BLURB, r.blurb).putExtra(Tasker.HOST_CAPABILITIES, Tasker.CAPABILITIES).addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES or Intent.FLAG_RECEIVER_FOREGROUND)

    private suspend fun ordered(i: Intent, initial: Int): PluginReply {
        val d = CompletableDeferred<PluginReply>()
        ctx.sendOrderedBroadcast(i, null, object : BroadcastReceiver() { override fun onReceive(c: Context, x: Intent) { d.complete(PluginReply(resultCode, vars(getResultExtras(false)))) } }, main, initial, null, null)
        return d.await()
    }

    suspend fun query(r: PluginRef, values: Map<String, Any?>, waitMs: Long, data: Bundle? = null): PluginReply = io {
        val c = receiver(r, Tasker.QUERY_CONDITION) ?: missing(r)
        val i = intent(Tasker.QUERY_CONDITION, r, values).setComponent(ComponentName(c.packageName, c.name)); if (data != null) i.putExtra(Tasker.PASS_THROUGH, data)
        withTimeoutOrNull(waitMs) { ordered(i, Tasker.COND_UNKNOWN) } ?: PluginReply(Tasker.COND_UNKNOWN)
    }

    /** Null se non si attende l'esito ([waitMs] = 0). */
    suspend fun fire(r: PluginRef, values: Map<String, Any?>, waitMs: Long): PluginReply? = io {
        val rx = receiver(r, Tasker.FIRE_SETTING); val sv = service(r, Tasker.FIRE_SETTING); if (rx == null && sv == null) missing(r)
        val i = intent(Tasker.FIRE_SETTING, r, values); val toReceiver = rx?.let { ComponentName(it.packageName, it.name) }
        if (waitMs <= 0 && toReceiver != null) { ctx.sendBroadcast(i.setComponent(toReceiver)); return@io null }
        val done = CompletableDeferred<PluginReply>()
        // Il plugin che finisce più tardi risponde con questo intent. L'azione casuale, valida una volta sola, impedisce ad altre app di rispondere al suo posto.
        val answer = ctx.packageName + ".PLUGIN_DONE." + ByteArray(16).also(SecureRandom()::nextBytes).joinToString("") { "%02x".format(it) }
        val listener = object : BroadcastReceiver() { override fun onReceive(c: Context, x: Intent) { runCatching { val code = x.getIntExtra(Tasker.RESULT_CODE, Tasker.UNKNOWN); if (code != Tasker.PENDING) done.complete(PluginReply(code, vars(x.extras))) } } }
        if (Build.VERSION.SDK_INT >= 33) ctx.registerReceiver(listener, IntentFilter(answer), Context.RECEIVER_EXPORTED) else @SuppressLint("UnspecifiedRegisterReceiverFlag") ctx.registerReceiver(listener, IntentFilter(answer))
        // Senza attesa resta da aspettare solo che il servizio parta.
        val limit = if (waitMs <= 0) 6000 else waitMs.coerceAtLeast(1000); var sent = false
        i.putExtra(Tasker.COMPLETION_INTENT, Intent(answer).setPackage(ctx.packageName).toUri(Intent.URI_INTENT_SCHEME)).putExtra(Tasker.HINTS, Bundle().apply { putInt(Tasker.HINT_TIMEOUT, limit.toInt()) })
        var link: ServiceConnection? = null
        try {
            withTimeoutOrNull(limit) {
                val started = sv != null && start(sv, i) { link = it }
                if (!started) { if (toReceiver == null) fail(tr("Android non ha permesso di avviare il plugin in background", "Android did not allow starting the plugin in the background")); ordered(i.setComponent(toReceiver), Tasker.OK).let { if (it.code != Tasker.PENDING) done.complete(it) } }
                sent = true; if (waitMs <= 0) null else done.await()
            } ?: if (waitMs <= 0 && sent) null else fail(tr("Il plugin «${r.title}» non ha risposto entro ${limit / 1000} secondi", "The plugin “${r.title}” did not answer within ${limit / 1000} seconds"))
        } finally { runCatching { ctx.unregisterReceiver(listener) }; link?.let { runCatching { ctx.unbindService(it) } } }
    }

    /**
     * Da Android 12 un plugin in background non può avviare da solo il proprio servizio in primo piano: il collegamento gli presta la priorità di AutoDroid.
     * Falso se il servizio non è partito: in quel caso non è stato eseguito nulla e si può usare il receiver.
     */
    private suspend fun start(s: ServiceInfo, base: Intent, bound: (ServiceConnection) -> Unit): Boolean {
        val i = Intent(base).setComponent(ComponentName(s.packageName, s.name)); val ready = CompletableDeferred<Boolean>()
        val conn = object : ServiceConnection {
            override fun onServiceConnected(n: ComponentName, b: IBinder) { ready.complete(true) }; override fun onNullBinding(n: ComponentName) { ready.complete(true) }
            override fun onServiceDisconnected(n: ComponentName) {}; override fun onBindingDied(n: ComponentName) { ready.complete(false) }
        }
        bound(conn)
        val linked = try { ctx.bindService(Intent().setComponent(i.component), conn, Context.BIND_AUTO_CREATE) } catch (e: SecurityException) { false }
        val up = linked && withTimeoutOrNull(5000) { ready.await() } == true
        val can = up && s.metaData?.let { it.getBoolean(Tasker.META_CAN_BIND, false) || it.getString(Tasker.META_CAN_BIND) == "true" } == true
        fun go(f: () -> ComponentName?) = try { f() != null } catch (e: IllegalStateException) { false } catch (e: SecurityException) { false }
        if (can && go { ctx.startService(Intent(i).putExtra(Tasker.CAN_BIND, true)) }) return true
        return go { if (s.applicationInfo.targetSdkVersion >= 26) ctx.startForegroundService(i) else ctx.startService(i) }
    }
}

/** Richiesta di ricontrollo arrivata da un'altra app: non è affidabile, serve solo a decidere quali plugin interrogare. */
class PluginRequest(val activity: String, val data: Bundle?, val at: Long)

/** Coda tra il receiver e la sorgente: all'avvio del processo la richiesta può arrivare prima che la sorgente sia pronta. */
object PluginRequests {
    private const val MAX_DATA = 100_000
    val queue = Channel<PluginRequest>(32, BufferOverflow.DROP_OLDEST)
    private val gate = PluginGate()
    private val warned = ConcurrentHashMap<String, Long>()

    /** Plugin della sorgente in funzione: comprende le attese delle macro avviate a mano. */
    @Volatile var live: List<PluginRef> = emptyList()
    @Volatile private var saved: Pair<List<Macro>, List<PluginRef>>? = null

    /** Le macro si rileggono solo quando cambiano: una raffica di richieste non deve costare. */
    private fun used(activity: String): List<PluginRef> {
        if (!Engine.active) return emptyList()
        val m = Store.macros.value
        val l = saved?.takeIf { it.first === m }?.second ?: m.filter { it.enabled }.flatMap { it.allNodes() }.filter { it.type == "plugin_event" && it.enabled }.mapNotNull { PluginRef.orNull(it.p["plugin"].orEmpty()) }.also { saved = m to it }
        return (live + l).filter { it.activity == activity }
    }

    /** [sender] è noto solo da Android 14 e solo se il mittente lo permette: quando c'è, deve essere il plugin stesso. */
    fun offer(c: Context, i: Intent, sender: String?) {
        if (i.action != Tasker.REQUEST_QUERY) return
        val cls = runCatching { i.getStringExtra(Tasker.ACTIVITY) }.getOrNull()?.takeIf { it.length in 1..300 } ?: return
        val refs = used(cls).filter { sender == null || sender == it.pkg }; if (refs.isEmpty()) return
        val state = refs.none { it.isEvent }; val now = SystemClock.elapsedRealtime()
        when (val wait = gate.ask(cls, state, now)) {
            null -> { if (!state && (warned[cls] ?: -60_000L) <= now - 60_000) { warned[cls] = now; Store.log("W", "", "${refs[0].title}: " + tr("troppi eventi ravvicinati, alcuni sono stati ignorati", "too many events in a short time, some were ignored")) } }
            0L -> {
                val data = runCatching { i.getBundleExtra(Tasker.PASS_THROUGH) }.getOrNull()
                if (data != null && size(data) > MAX_DATA) { Store.log("W", "", "${refs[0].title}: " + tr("evento ignorato, contiene troppi dati", "event ignored, it carries too much data")); return }
                Sources.briefWake(c); queue.trySend(PluginRequest(cls, data, now))
            }
            else -> Engine.bg.launch { delay(wait); gate.ran(cls, SystemClock.elapsedRealtime()); queue.trySend(PluginRequest(cls, null, SystemClock.elapsedRealtime())) }
        }
    }
    private fun size(b: Bundle): Int { val p = Parcel.obtain(); return try { p.writeBundle(b); p.dataSize() } catch (e: RuntimeException) { Int.MAX_VALUE } finally { p.recycle() } }
}

/** Interroga i plugin dei trigger attivi: all'avvio, quando lo chiedono e, per gli stati, a intervalli. */
private class PluginWatch(private val live: Live) {
    private class One(val x: Act, val r: PluginRef) { val state = PluginState(); val turn = Mutex(); val waiting = AtomicInteger(); @Volatile var problem = "" }

    fun start() {
        val all = live.acts.mapNotNull { x -> val r = try { PluginRef.parse(x.a.raw("plugin")) } catch (e: PluginDataError) { live.error(e); null }
            if (r?.bundle == null) { Store.log("E", x.macro?.name ?: "", "${x.def.label}: " + tr("plugin da scegliere o configurare", "plugin to be chosen or configured")); null } else One(x, r) }
        if (all.isEmpty()) return
        // I plugin inviano la richiesta anche senza destinatario, e Android la consegna solo a un receiver registrato qui; quello del manifest riceve le richieste dirette.
        val rx = PluginReceiver(); val f = IntentFilter(Tasker.REQUEST_QUERY)
        if (Build.VERSION.SDK_INT >= 33) live.c.registerReceiver(rx, f, Context.RECEIVER_EXPORTED) else @SuppressLint("UnspecifiedRegisterReceiverFlag") live.c.registerReceiver(rx, f)
        PluginRequests.live = all.map { it.r }; live.onStop { PluginRequests.live = emptyList(); live.c.unregisterReceiver(rx) }
        for (o in all) {
            // Il primo controllo fa da riferimento e avvia il plugin; senza dati passati un plugin di eventi risponde che non è successo nulla.
            check(o, null, first = true)
            val every = o.x.a.num("poll", 15.0); if (!o.r.isEvent && every > 0) live.scope.launch { while (true) { delay((every.coerceAtLeast(1.0) * 60_000).toLong()); check(o, null) } }
        }
        live.scope.launch { for (q in PluginRequests.queue) if (SystemClock.elapsedRealtime() - q.at < 30_000) all.filter { it.r.activity == q.activity }.forEach { check(it, q.data) } }
    }

    /** Un controllo alla volta per trigger, nell'ordine di arrivo; se il plugin non risponde le richieste non si accumulano senza limite. */
    private fun check(o: One, data: Bundle?, first: Boolean = false) {
        if (o.waiting.incrementAndGet() > 20) { o.waiting.decrementAndGet(); return }
        live.scope.launch(start = CoroutineStart.UNDISPATCHED) { try { o.turn.withLock { yield(); ask(o, data, first) } } finally { o.waiting.decrementAndGet() } }
    }
    private suspend fun ask(o: One, data: Bundle?, first: Boolean) {
        val reply = try { PluginHost.query(o.r, pluginReplace(o.r.bundle!!, o.x.a.scope), 12_000, data).also { o.problem = "" } } catch (e: CancellationException) { throw e } catch (e: Exception) {
            val m = e.message ?: e.javaClass.simpleName; if (m != o.problem) { o.problem = m; Store.log("E", o.x.macro?.name ?: "", "${o.x.def.label}: $m") }; return
        }
        val s = if (o.r.isEvent) (if (reply.satisfied == true && !first) "event" else return) else o.state.push(reply.satisfied) ?: return
        live.fire(o.x, mapOf("plugin_name" to o.r.title, "plugin_text" to o.r.blurb, "plugin_state" to s) + reply.vars.entries.associate { "plugin_var_" + magicKey(it.key) to it.value.show() })
    }
}
