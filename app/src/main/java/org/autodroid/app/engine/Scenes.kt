package org.autodroid.app.engine

import android.content.*
import android.content.res.Configuration
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Bundle
import android.view.*
import android.view.WindowManager.LayoutParams as LP
import android.widget.FrameLayout
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import androidx.lifecycle.*
import androidx.savedstate.*
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import org.autodroid.app.core.*
import org.autodroid.app.engine.Kit.action
import org.autodroid.app.engine.Kit.constraint
import org.autodroid.app.engine.Kit.ctx
import org.autodroid.app.engine.Kit.need
import org.autodroid.app.engine.Kit.required
import org.autodroid.app.engine.Kit.save
import org.autodroid.app.engine.Kit.want
import org.autodroid.app.ui.*

/** Finestre create dall'utente. Tutto lo stato vive sul thread principale; [ids] si legge ovunque. */
internal object Scenes {
    /** [why]: button, outside, back, timeout, macro, replaced. */
    class Closed(val why: String, val button: String, val values: Map<String, Any>)
    class Shown(val run: SceneRun, val window: SceneWindow, val live: Boolean) { val closed = CompletableDeferred<Closed>(); val jobs = SupervisorJob() }
    private val shown = LinkedHashMap<String, Shown>()
    val ids = MutableStateFlow<Set<String>>(emptySet())
    /** Falso a schermo spento o bloccato: le scene spariscono e smettono di aggiornarsi. */
    private val awake = MutableStateFlow(true)
    private val screen = object : BroadcastReceiver() { override fun onReceive(c: Context, i: Intent) = look() }
    private fun look() { awake.value = Kit.interactive() && !Kit.locked(); shown.values.forEach { it.window.visible(awake.value) } }

    private fun emit(what: String, s: Scene, element: String, value: String, fields: Map<String, Any>) =
        Engine.emit(Event("scene_event", mapOf("scene" to s.name, "scene_id" to s.id, "event" to what, "element" to element, "value" to value.take(20_000)) + fields.entries.associate { "field_" + magicKey(it.key) to it.value.show().take(20_000) }))

    /** [live] falso per le prove dall'editor: non avvia macro e non tocca le variabili. */
    suspend fun show(s: Scene, scope: Scope, l: SceneLayout = s.layout, seconds: Double = 0.0, live: Boolean = true): Shown {
        need(Need.OVERLAY)
        if (!Kit.interactive() || Kit.locked()) fail(tr("Lo schermo è spento o bloccato: le scene non compaiono sopra il blocco schermo", "The screen is off or locked: scenes never appear over the lock screen"))
        s.problems().firstOrNull { it.second }?.let { fail(it.first) }
        // Senza il blocco in corso: ciò che si scrive nella scena non finisce nello storico delle esecuzioni.
        val own = Scope(scope.macro, scope.event, scope.locals, scope.iter); var me: SceneRun? = null
        val run = withContext(Dispatchers.Default) { if (live) SceneRun(s, own, { k, v -> Store.setVar(k, v, own) }, { what, i, v -> emit(what, s, i.name.ifEmpty { me?.text(i, "text").orEmpty() }, v, me?.results().orEmpty()) }).also { me = it; it.start() } else SceneRun(s, own) }
        // Interrotta proprio mentre la finestra si apre: chi ha chiamato non la riceve e non potrebbe più chiuderla.
        var made: Shown? = null
        return try { Kit.ui {
            close(s.id, "replaced")
            lateinit var x: Shown
            val w = SceneWindow(run, l.copy(block = l.block && !l.full), { why -> close(s.id, why, "", x) }) { i -> run.press(i); if (i.on("close")) close(s.id, "button", i.name.ifEmpty { run.text(i, "text") }, x) }
            x = Shown(run, w, live)
            try { w.open() } catch (e: Exception) { w.release(); fail(tr("Android non ha permesso di mostrare la scena", "Android did not allow the scene to be shown") + ": ${e.message?.take(150) ?: e.javaClass.simpleName}") }
            if (shown.isEmpty()) runCatching { ctx.registerReceiver(screen, IntentFilter().apply { addAction(Intent.ACTION_SCREEN_OFF); addAction(Intent.ACTION_SCREEN_ON); addAction(Intent.ACTION_USER_PRESENT) }) }
            made = x; shown[s.id] = x; ids.value = shown.keys.toSet(); look()
            val jobs = CoroutineScope(x.jobs + Dispatchers.Default + CoroutineExceptionHandler { _, e -> Store.log("E", scope.macro?.name ?: "", "${s.name}: ${e.message}") })
            jobs.launch { run.watch(awake) }
            if (seconds > 0) jobs.launch { delay((seconds * 1000).toLong()); withContext(Dispatchers.Main) { close(s.id, "timeout", "", x) } }
            if (live) emit("opened", s, "", "", run.results())
            x
        } } catch (e: CancellationException) { made?.let { withContext(NonCancellable) { hide(s.id, it) } }; throw e }
    }

    /** Con [only] chiude soltanto quella finestra e non una più recente della stessa scena. */
    private fun close(id: String, why: String, button: String = "", only: Shown? = null) {
        val x = shown[id] ?: return; if (only != null && x !== only) return
        shown.remove(id); ids.value = shown.keys.toSet(); x.jobs.cancel(); x.run.flush(); val v = x.run.results(); x.window.release()
        if (shown.isEmpty()) runCatching { ctx.unregisterReceiver(screen) }
        if (x.live) emit("closed", x.run.scene, button, why, v)
        x.closed.complete(Closed(why, button, v))
    }
    /** Nullo = tutte. */
    suspend fun hide(id: String? = null, only: Shown? = null) = Kit.ui { (if (id == null) shown.keys.toList() else listOf(id)).forEach { close(it, "macro", only = only) } }
}

/** Riscrive la scena quando cambia una variabile che usa e, per ora e valori del telefono, a intervalli. Solo mentre è visibile. */
internal suspend fun SceneRun.watch(on: Flow<Boolean>) = on.collectLatest { v -> if (v) coroutineScope {
    launch { combine(Store.globals.map { g -> deps.vars.map { g[it] } }.distinctUntilChanged(), Store.localWrites) { _, _ -> }.conflate().collect { refresh(); delay(80) } }
    if (deps.every > 0) launch { while (true) { delay(deps.every * 1000L); refresh() } }
} }

/** Compose fuori da un'activity: la finestra porta con sé ciclo di vita e stato salvato. */
private class Owner : SavedStateRegistryOwner {
    private val life = LifecycleRegistry(this); private val saved = SavedStateRegistryController.create(this)
    override val lifecycle: Lifecycle get() = life
    override val savedStateRegistry get() = saved.savedStateRegistry
    fun start() { saved.performRestore(null as Bundle?); life.currentState = Lifecycle.State.RESUMED }
    fun visible(on: Boolean) { if (life.currentState != Lifecycle.State.DESTROYED) life.currentState = if (on) Lifecycle.State.RESUMED else Lifecycle.State.CREATED }
    fun end() { life.currentState = Lifecycle.State.DESTROYED }
}

/** Una finestra sopra le altre app. Se blocca i tocchi occupa tutto lo schermo, altrimenti solo il riquadro. */
internal class SceneWindow(private val run: SceneRun, private val l: SceneLayout, private val close: (String) -> Unit, private val press: (SceneItem) -> Unit) {
    private val c: Context = if (Build.VERSION.SDK_INT >= 30) ctx.createDisplayContext(ctx.getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY)).createWindowContext(LP.TYPE_APPLICATION_OVERLAY, null) else ctx
    private val wm = c.getSystemService(WindowManager::class.java); private val owner = Owner(); private val wide = l.full || l.block; private val keys = run.scene.focusable || wide
    private var typing = false; private var added = false
    private val back: Any? = if (Build.VERSION.SDK_INT >= 33) OnBackInvokedCallback { close("back") } else null

    private val root = object : FrameLayout(ContextThemeWrapper(c, android.R.style.Theme_DeviceDefault_Light_NoActionBar)) {
        override fun dispatchKeyEvent(e: KeyEvent): Boolean {
            if (e.keyCode == KeyEvent.KEYCODE_BACK) { if (e.action == KeyEvent.ACTION_UP && !e.isCanceled) this@SceneWindow.close("back"); return true }
            return super.dispatchKeyEvent(e)
        }
        // La tastiera è un'altra finestra: scrivere non equivale a toccare fuori dalla scena.
        override fun onTouchEvent(e: MotionEvent): Boolean { if (e.actionMasked == MotionEvent.ACTION_OUTSIDE && l.outside && !keyboard()) this@SceneWindow.close("outside"); return super.onTouchEvent(e) }
        override fun onConfigurationChanged(n: Configuration) { super.onConfigurationChanged(n); if (added) runCatching { wm.updateViewLayout(this, params()) } }
        override fun onAttachedToWindow() { super.onAttachedToWindow(); if (Build.VERSION.SDK_INT >= 33 && keys) findOnBackInvokedDispatcher()?.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT, back as OnBackInvokedCallback) }
        override fun onDetachedFromWindow() { if (Build.VERSION.SDK_INT >= 33 && keys) findOnBackInvokedDispatcher()?.unregisterOnBackInvokedCallback(back as OnBackInvokedCallback); super.onDetachedFromWindow() }
        fun keyboard() = if (Build.VERSION.SDK_INT >= 30) rootWindowInsets?.isVisible(WindowInsets.Type.ime()) == true else typing || run.scene.flat().any { it.type == "web" }
    }

    private fun params(): LP {
        val dm = c.resources.displayMetrics
        fun of(px: Int, pc: Int) = px * pc.coerceIn(20, 100) / 100
        val flags = LP.FLAG_HARDWARE_ACCELERATED or (if (keys) 0 else LP.FLAG_NOT_FOCUSABLE) or (if (wide) 0 else LP.FLAG_NOT_TOUCH_MODAL or LP.FLAG_WATCH_OUTSIDE_TOUCH) or if (l.block) LP.FLAG_DIM_BEHIND else 0
        return LP(if (wide) LP.MATCH_PARENT else of(dm.widthPixels, l.width), if (wide) LP.MATCH_PARENT else if (l.height > 0) of(dm.heightPixels, l.height) else LP.WRAP_CONTENT, LP.TYPE_APPLICATION_OVERLAY, flags, PixelFormat.TRANSLUCENT).apply {
            dimAmount = 0.4f; softInputMode = LP.SOFT_INPUT_ADJUST_RESIZE; title = "AutoDroid"
            if (!wide) { val edge = (l.margin * dm.density).toInt()
                @Suppress("RtlHardcoded") run { gravity = when (l.h) { "left" -> Gravity.LEFT; "right" -> Gravity.RIGHT; else -> Gravity.CENTER_HORIZONTAL } or when (l.v) { "top" -> Gravity.TOP; "bottom" -> Gravity.BOTTOM; else -> Gravity.CENTER_VERTICAL } }
                if (l.h == "left" || l.h == "right") x = edge; if (l.v == "top" || l.v == "bottom") y = edge }
        }
    }

    fun open() {
        root.setViewTreeLifecycleOwner(owner); root.setViewTreeSavedStateRegistryOwner(owner); owner.start()
        root.addView(ComposeView(root.context).apply { setContent { AutoDroidTheme {
            if (wide) SceneStage(run, l, false, Modifier.fillMaxSize(), { typing = it }, press) { if (l.outside && !l.full) this@SceneWindow.close("outside") }
            else SceneCard(run, l, false, Modifier, { typing = it }, press)
        } } })
        wm.addView(root, params()); added = true
    }
    fun visible(on: Boolean) { root.visibility = if (on) View.VISIBLE else View.GONE; owner.visible(on) }
    fun release() { owner.end(); if (added) { added = false; runCatching { wm.removeView(root) } } }
}

// ---- blocchi ----

private val sceneField = Field("scene", "Scena", "Scene", FT.SCENE)
private val anyScene = Field("scene", "Scena (vuoto = tutte)", "Scene (empty = any)", FT.SCENE)
private fun isScene(ref: String, e: Event) = ref.isBlank() || ref == e["scene_id"] || Store.scene(ref)?.id == e["scene_id"]

internal fun sceneTriggers() {
    trig("scene_event", Cat.USER, "Scena: pulsante o campo usato", "Scene: button or field used", choice("event", "Quando", "When", "pressed|Si preme un pulsante|A button is pressed", "changed|Cambia un valore|A value changes", "opened|Si apre|It opens", "closed|Si chiude|It closes"), anyScene,
        text("element", "Nome dell'elemento (vuoto = tutti)", "Item name (empty = any)", hint = tr("ok, annulla", "ok, cancel"), showIf = "event" to setOf("pressed", "changed", "closed")),
        gives = "scene element value scene_id field_*") { a, e -> a.raw("event") == e["event"] && isScene(a.raw("scene"), e) && (e["event"] == "opened" || a.list("element").let { l -> l.isEmpty() || l.any { it.equals(e["element"], true) } }) }
}

internal fun sceneActions() {
    val waits = "wait" to setOf("true")
    action("scene_show", Cat.USER, "Mostra scena", "Show scene", sceneField, choice("pos", "Posizione", "Position", "scene|Come nella scena|As designed", "top|In alto|Top", "center|Al centro|Centre", "bottom|In basso|Bottom", "full|A tutto schermo|Full screen"),
        Field("width", "Larghezza (% dello schermo, vuoto = come nella scena)", "Width (% of screen, empty = as designed)", FT.NUM, showIf = "pos" to setOf("scene", "top", "center", "bottom")), numb("seconds", "Chiudi dopo (secondi, 0 = mai)", "Close after (seconds, 0 = never)", "0"),
        flag("wait", "Attendi che venga chiusa", "Wait until it is closed"),
        Field("var", "Pulsante che l'ha chiusa nella variabile", "Button that closed it to variable", FT.VAR, showIf = waits), Field("var_values", "Valori inseriti nella variabile (dizionario)", "Entered values to variable (dictionary)", FT.VAR, showIf = waits), needs = setOf(Need.OVERLAY)) { a ->
        val ref = a.required("scene"); val s = Store.scene(ref) ?: fail(tr("La scena non esiste più", "The scene no longer exists")); a.scope.step?.input("scene", s.name)
        val w = a.num("width").toInt(); val pos = a["pos"]; val secs = a.num("seconds"); val wait = a.bool("wait")
        val l = s.layout.let { if (pos == "full") it.copy(full = true) else it.copy(full = it.full && pos == "scene" && w <= 0, v = if (pos == "scene") it.v else pos, width = if (w > 0) w.coerceIn(20, 100) else it.width) }
        val x = Scenes.show(s, a.scope, l, secs)
        if (!wait) return@action
        val r = try { if (secs > 0) x.closed.await() else Engine.idle { x.closed.await() } } catch (e: CancellationException) { withContext(NonCancellable) { Scenes.hide(s.id, x) }; throw e }
        a.save(r.button); a.save(r.values, "var_values")
    }
    action("scene_hide", Cat.USER, "Nascondi scena", "Hide scene", Field("scene", "Scena (vuoto = tutte)", "Scene (empty = all)", FT.SCENE)) { a ->
        val ref = a["scene"]; if (ref.isBlank()) Scenes.hide() else Scenes.hide((Store.scene(ref) ?: fail(tr("La scena non esiste più", "The scene no longer exists"))).id)
    }
}

internal fun sceneConstraints() {
    constraint("scene_shown", Cat.USER, "Scena visibile", "Scene shown", anyScene, choice("state", "Condizione", "Condition", "on|È visibile|Is shown", "off|Non è visibile|Is not shown")) { a ->
        val ref = a["scene"]; val on = Scenes.ids.value; a.want(if (ref.isBlank()) on.isNotEmpty() else (Store.scene(ref)?.id ?: ref) in on)
    }
}

/** Gli eventi nascono dalle finestre stesse: non serve alcun ascoltatore. */
internal fun sceneSources(): List<Source> = emptyList()
