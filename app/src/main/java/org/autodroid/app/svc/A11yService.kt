package org.autodroid.app.svc

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.accessibilityservice.FingerprintGestureController
import android.annotation.SuppressLint
import android.content.*
import android.graphics.PixelFormat
import android.media.AudioManager
import android.os.Build
import android.view.*
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import org.autodroid.app.core.*
import org.autodroid.app.engine.*

/** Le azioni usano [instance] direttamente. Gli eventi richiesti al sistema sono solo quelli dei trigger attivi. */
class A11yService : AccessibilityService() {
    private val scope = MainScope()
    override fun onServiceConnected() { instance = this; configure(); clipboard().addPrimaryClipChangedListener(clipChanged); Sources.poke(); scope.launch { Store.settings.map { it["assist_handle"] == "true" }.distinctUntilChanged().collect { nav.show(it) } } }
    private val nav by lazy { NavHold(this) }
    override fun onConfigurationChanged(c: android.content.res.Configuration) { super.onConfigurationChanged(c); nav.show(Store.setting("assist_handle") == "true") }
    override fun onUnbind(i: Intent?): Boolean { close(); return super.onUnbind(i) }
    override fun onDestroy() { close(); super.onDestroy() }
    override fun onInterrupt() {}
    /** Contenuto dell'app davanti. Android a volte non indica la finestra attiva, per esempio appena cambia app: allora si cerca nell'elenco. */
    fun activeRoot(): android.view.accessibility.AccessibilityNodeInfo? = rootInActiveWindow ?: runCatching {
        val w = windows.orEmpty().filter { it.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_APPLICATION }
        (w.firstOrNull { it.isActive } ?: w.firstOrNull { it.isFocused } ?: w.firstOrNull())?.root
    }.getOrNull()
    private fun close() { if (instance !== this) return; instance = null; nav.show(false); scope.cancel(); clipboard().removePrimaryClipChangedListener(clipChanged); unFinger(); Sources.poke() }
    private fun has(t: String) = live?.of(t)?.isNotEmpty() == true

    fun configure() {
        val info = serviceInfo ?: return; var ev = 0; var fl = BASE_FLAGS
        if (has("app_foreground")) ev = ev or AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
        if (has("ui_click")) ev = ev or AccessibilityEvent.TYPE_VIEW_CLICKED or AccessibilityEvent.TYPE_VIEW_LONG_CLICKED
        if (has("screen_text")) ev = ev or AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED or AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED
        if (has("keyboard")) ev = ev or AccessibilityEvent.TYPE_WINDOWS_CHANGED
        if (has("clipboard")) ev = ev or AccessibilityEvent.TYPE_VIEW_CLICKED or AccessibilityEvent.TYPE_WINDOWS_CHANGED
        if (has("volume_key") || has("media_button")) fl = fl or AccessibilityServiceInfo.FLAG_REQUEST_FILTER_KEY_EVENTS
        if (has("fingerprint_gesture")) fl = fl or AccessibilityServiceInfo.FLAG_REQUEST_FINGERPRINT_GESTURES
        if (info.eventTypes != ev || info.flags != fl) { info.eventTypes = ev; info.flags = fl; info.notificationTimeout = 100; serviceInfo = info }
        if (has("fingerprint_gesture")) finger() else unFinger()
        if (has("keyboard")) ime.push(imeVisible())
        lastText = null
    }

    override fun onAccessibilityEvent(e: AccessibilityEvent) {
        val pkg = e.packageName?.toString().orEmpty()
        when (e.eventType) {
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> { if (has("app_foreground")) foreground(pkg, e.className?.toString().orEmpty()); if (has("screen_text")) readSoon() }
            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED -> if (has("screen_text")) readSoon()
            AccessibilityEvent.TYPE_WINDOWS_CHANGED -> { if (has("keyboard")) { val v = imeVisible(); ime.push(v) }; if (has("clipboard") && Build.VERSION.SDK_INT >= 33 && windows.any { it.title?.contains("clipboard", true) == true }) readClipboard() }
            AccessibilityEvent.TYPE_VIEW_CLICKED, AccessibilityEvent.TYPE_VIEW_LONG_CLICKED -> {
                val text = e.text.joinToString(" "); val desc = e.contentDescription?.toString().orEmpty()
                if (has("ui_click")) live?.emitIf("ui_click", "ui_kind" to if (e.eventType == AccessibilityEvent.TYPE_VIEW_CLICKED) "click" else "long", "ui_text" to text, "ui_description" to desc, "ui_view_id" to runCatching { e.source?.viewIdResourceName }.getOrNull(), "ui_app_package" to pkg)
                if (has("clipboard") && listOf(text, desc).any { it.trim().equals(getString(android.R.string.copy), true) || it.trim().equals(getString(android.R.string.cut), true) }) readClipboard()
            }
        }
    }

    // ---- app in primo piano: contano solo le activity, non finestre di sistema, tastiere o avvisi ----
    private val isActivity = ConcurrentHashMap<String, Boolean>()
    private fun foreground(pkg: String, cls: String) {
        if (pkg.isEmpty() || cls.isEmpty()) return
        val real = isActivity.getOrPut("$pkg/$cls") { if (isActivity.size > 500) isActivity.clear(); runCatching { packageManager.getActivityInfo(ComponentName(pkg, cls), 0) }.isSuccess }
        if (real) Foreground.update(pkg, cls, this)
        else if (pkg != packageName && windows.any { it.isActive && it.type == AccessibilityWindowInfo.TYPE_APPLICATION && it.root?.packageName == pkg }) Foreground.update(pkg, "", this)
    }

    private val ime = OnChange<Boolean>(null) { _, v -> Engine.emit("keyboard", "state" to if (v) "on" else "off") }
    private fun imeVisible() = runCatching { windows.any { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD } }.getOrDefault(false)

    // ---- testo sullo schermo: al massimo una lettura ogni 500 ms, con un tetto alla dimensione ----
    private var reading: Job? = null; private var again = false; private var lastText: Pair<String, String>? = null
    private fun readSoon() {
        if (reading?.isActive == true) { again = true; return }
        reading = scope.launch {
            do {
                again = false; delay(500)
                val wanted = live?.of("screen_text").orEmpty().map { it.a.list("app") }; if (wanted.isEmpty()) return@launch
                val (pkg, text) = withContext(Dispatchers.Default) { val r = activeRoot(); val p = r?.packageName?.toString().orEmpty(); p to if (r == null || wanted.none { it.isEmpty() || p in it }) "" else StringBuilder().also { collect(r, it, intArrayOf(1500), 0) }.toString() }
                val old = lastText; lastText = pkg to text
                if (pkg.isNotEmpty() && old != null && old != pkg to text) live?.emitIf("screen_text", "screen_text" to text, "screen_text_prev" to old.second, "screen_app_package" to pkg, "screen_app_prev" to old.first)
            } while (again)
        }
    }
    private fun collect(n: AccessibilityNodeInfo, out: StringBuilder, left: IntArray, depth: Int) {
        if (left[0]-- <= 0 || depth > 60 || out.length > 30_000 || !n.isVisibleToUser) return
        if (!n.isPassword) { val t = n.text ?: n.contentDescription; if (!t.isNullOrBlank()) out.append(t.toString().replace('\n', ' ').trim()).append('\n') }
        for (i in 0 until n.childCount) n.getChild(i)?.let { collect(it, out, left, depth + 1) }
    }

    // ---- tasti ----
    private var hold: Job? = null; private var long = false; private var clicks = 0; private var clickKey = ""; private var clickJob: Job? = null
    override fun onKeyEvent(e: KeyEvent): Boolean {
        val vol = when (e.keyCode) { KeyEvent.KEYCODE_VOLUME_UP -> "up"; KeyEvent.KEYCODE_VOLUME_DOWN -> "down"; else -> null }
        if (vol != null) {
            val mine = live?.of("volume_key").orEmpty().filter { it.a.raw("key") == vol }; if (mine.isEmpty()) return false
            val block = mine.any { it.a.bool("consume") }; fun press(p: String) = live?.emitIf("volume_key", "volume_key" to vol, "volume_key_press" to p)
            if (e.action == KeyEvent.ACTION_DOWN && e.repeatCount == 0) { long = false; hold?.cancel(); hold = scope.launch { delay(600); long = true; press("long") } }
            else if (e.action == KeyEvent.ACTION_UP) {
                hold?.cancel()
                if (!long) { press("short")
                    // Il tasto è bloccato per una sola delle due pressioni: l'altra deve continuare a regolare il volume.
                    if (block && mine.none { it.a.raw("press") == "short" && it.a.bool("consume") }) getSystemService(AudioManager::class.java).adjustSuggestedStreamVolume(if (vol == "up") AudioManager.ADJUST_RAISE else AudioManager.ADJUST_LOWER, AudioManager.USE_DEFAULT_STREAM_TYPE, AudioManager.FLAG_SHOW_UI) }
            }
            return block
        }
        val key = when (e.keyCode) { KeyEvent.KEYCODE_HEADSETHOOK, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_MEDIA_PLAY, KeyEvent.KEYCODE_MEDIA_PAUSE -> "play"; KeyEvent.KEYCODE_MEDIA_NEXT -> "next"; KeyEvent.KEYCODE_MEDIA_PREVIOUS -> "prev"; else -> return false }
        val mine = live?.of("media_button").orEmpty().filter { it.a.raw("key").let { k -> k == "any" || k == key } }; if (mine.isEmpty()) return false
        if (e.action == KeyEvent.ACTION_UP) {
            clicks = if (clickKey == key && clickJob?.isActive == true) clicks + 1 else 1; clickKey = key; clickJob?.cancel()
            clickJob = scope.launch { delay(450); live?.emitIf("media_button", "media_button" to key, "media_button_presses" to clicks) }
        }
        return mine.any { it.a.bool("consume") }
    }

    private var fingerCb: FingerprintGestureController.FingerprintGestureCallback? = null
    private fun finger() {
        if (fingerCb != null) return
        val k = fingerprintGestureController; if (!k.isGestureDetectionAvailable) Store.log("I", "", tr("Gesti sull'impronta: non disponibili adesso o non supportati da questo telefono", "Fingerprint gestures: unavailable now or not supported by this phone"))
        fingerCb = object : FingerprintGestureController.FingerprintGestureCallback() {
            override fun onGestureDetected(g: Int) { Engine.emit("fingerprint_gesture", "state" to when (g) { FingerprintGestureController.FINGERPRINT_GESTURE_SWIPE_UP -> "up"; FingerprintGestureController.FINGERPRINT_GESTURE_SWIPE_DOWN -> "down"; FingerprintGestureController.FINGERPRINT_GESTURE_SWIPE_LEFT -> "left"; else -> "right" }) }
        }.also { k.registerFingerprintGestureCallback(it, null) }
    }
    private fun unFinger() { fingerCb?.let { cb -> fingerCb = null; runCatching { fingerprintGestureController.unregisterFingerprintGestureCallback(cb) } } }

    // ---- appunti: Android li mostra solo all'app con il focus, quindi si apre per un istante una finestra invisibile di 1 pixel ----
    private fun clipboard() = getSystemService(ClipboardManager::class.java)
    private val clipChanged = ClipboardManager.OnPrimaryClipChangedListener { if (has("clipboard")) emitClip() }
    private var lastClip = ""; private var lastClipAt = 0L; private var clipJob: Job? = null
    private fun emitClip(): Boolean {
        val d = clipboard().primaryClip ?: return false; if (d.itemCount == 0) return false
        // Le password copiate dai gestori sono marcate come sensibili: non si leggono.
        if (d.description.extras?.getBoolean("android.content.extra.IS_SENSITIVE") == true) return true
        val t = d.getItemAt(0).coerceToText(this)?.toString().orEmpty().take(100_000); val now = System.currentTimeMillis()
        if (t.isEmpty() || t == lastClip && now - lastClipAt < 3000) return true
        lastClip = t; lastClipAt = now; live?.emitIf("clipboard", "clipboard" to t); return true
    }
    @SuppressLint("ViewConstructor") private fun readClipboard() {
        if (clipJob?.isActive == true) return
        clipJob = scope.launch {
            delay(250); val wm = getSystemService(WindowManager::class.java); val got = CompletableDeferred<Unit>()
            val v = object : View(this@A11yService) { override fun onWindowFocusChanged(f: Boolean) { if (f) got.complete(Unit) } }
            val p = WindowManager.LayoutParams(1, 1, WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY, WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL, PixelFormat.TRANSLUCENT)
            try { wm.addView(v, p); if (withTimeoutOrNull(800) { got.await() } != null) emitClip() } catch (e: CancellationException) { throw e } catch (e: Exception) { Store.log("E", "", "${tr("Appunti", "Clipboard")}: ${e.message}") } finally { runCatching { wm.removeViewImmediate(v) } }
            delay(1500) // l'anteprima di sistema resta visibile: non rileggere in continuazione
        }
    }

    companion object {
        /** Sempre attivi perché servono alle azioni (lettura dello schermo e delle finestre); da soli non generano eventi. */
        private const val BASE_FLAGS = AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
        @Volatile var instance: A11yService? = null
        /** Trigger da servire; impostato da Sources. */
        @Volatile var live: Live? = null
    }
}
