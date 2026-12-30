package org.autodroid.app.engine

import android.accessibilityservice.AccessibilityService as AS
import android.accessibilityservice.GestureDescription
import android.content.ContentValues
import android.graphics.Bitmap
import android.graphics.Path
import android.graphics.Point
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import android.view.Display
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.*
import org.autodroid.app.core.*
import org.autodroid.app.engine.Kit.a11y
import org.autodroid.app.engine.Kit.action
import org.autodroid.app.engine.Kit.ctx
import org.autodroid.app.engine.Kit.io
import org.autodroid.app.engine.Kit.poll
import org.autodroid.app.engine.Kit.required
import org.autodroid.app.engine.Kit.requireUnlocked
import org.autodroid.app.engine.Kit.save
import org.autodroid.app.engine.Kit.sys
import org.autodroid.app.engine.Kit.warn

/** Lettura e gesti sullo schermo tramite accessibilità. Mai a schermo bloccato. */
internal object Ui {
    @Suppress("DEPRECATION") fun size(): Point = Point().also { sys<android.hardware.display.DisplayManager>().getDisplay(Display.DEFAULT_DISPLAY).getRealSize(it) }
    suspend fun gesture(ms: Long, path: Path) {
        requireUnlocked(); val s = a11y(); val d = CompletableDeferred<Boolean>()
        val g = GestureDescription.Builder().addStroke(GestureDescription.StrokeDescription(path, 0, ms.coerceIn(1, GestureDescription.getMaxGestureDuration()))).build()
        Kit.ui { if (!s.dispatchGesture(g, object : AS.GestureResultCallback() { override fun onCompleted(x: GestureDescription?) { d.complete(true) }; override fun onCancelled(x: GestureDescription?) { d.complete(false) } }, null)) d.complete(false) }
        if (withTimeoutOrNull(ms + 5000) { d.await() } != true) fail(tr("Gesto interrotto (forse lo schermo è stato toccato)", "Gesture interrupted (maybe the screen was touched)"))
    }
    fun point(x: Float, y: Float) = Path().apply { moveTo(x, y); lineTo(x, y) }

    suspend fun root(): AccessibilityNodeInfo { val s = a11y(); var r: AccessibilityNodeInfo? = null; poll(3_000, 200) { r = s.activeRoot(); r != null }; return r ?: fail(hidden()) }
    private fun hidden() = tr("Schermata non leggibile: l'app davanti può nasconderla ai servizi di accessibilità", "Screen not readable: the app in front may hide it from accessibility services")
    /** Prima la finestra attiva, poi le altre; la barra di stato e la tastiera sono escluse. */
    private fun roots(): List<AccessibilityNodeInfo> { val s = a11y(); val act = s.activeRoot()
        return (listOfNotNull(act) + s.windows.orEmpty().filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION && !it.isActive }.mapNotNull { it.root }).distinct() }
    fun walk(n: AccessibilityNodeInfo, budget: IntArray = intArrayOf(5000)): Sequence<AccessibilityNodeInfo> = sequence { if (--budget[0] < 0) return@sequence; yield(n); for (i in 0 until n.childCount) n.getChild(i)?.let { yieldAll(walk(it, budget)) } }
    fun label(n: AccessibilityNodeInfo): String = if (n.isPassword) "" else n.text?.toString().orEmpty().ifEmpty { n.contentDescription?.toString().orEmpty() }
    fun find(a: Args): AccessibilityNodeInfo? {
        val f = a.required("text"); val by = a["by"]; val m = a["mode"]; val nth = a.int("index", 1).coerceAtLeast(1)
        return roots().asSequence().flatMap { walk(it) }.filter { it.isVisibleToUser && if (by == "id") it.viewIdResourceName.orEmpty().let { id -> id == f || id.substringAfter(":id/") == f } else label(it).let { l -> l.isNotEmpty() && textMatch(m, l, f) } }.drop(nth - 1).firstOrNull()
    }
    suspend fun await(a: Args): AccessibilityNodeInfo? { requireUnlocked(); a11y(); var n: AccessibilityNodeInfo? = null; poll((a.num("timeout", 5.0).coerceIn(0.0, 300.0) * 1000).toLong(), 300) { n = find(a); n != null }; if (n == null && a11y().activeRoot() == null) a.warn(hidden()); return n }
    fun bounds(n: AccessibilityNodeInfo) = Rect().also { n.getBoundsInScreen(it) }
    val fields = arrayOf(text("text", "Testo da cercare", "Text to find"), choice("by", "Cerca", "Search", "text|Testo o descrizione|Text or description", "id|Identificatore dell'elemento|Element ID"), choice("mode", "Confronto", "Match", "contains|Contiene|Contains", "equals|Uguale|Equals", "starts|Inizia con|Starts with", "regex|Regex|Regex", showIf = "by" to setOf("text")),
        numb("index", "Quale, se ce n'è più di uno", "Which one, if several", "1"), numb("timeout", "Attendi fino a (secondi)", "Wait up to (seconds)", "5"))

    suspend fun screenshot(): String {
        if (Build.VERSION.SDK_INT < 30) fail(tr("Serve Android 11 o successivo", "Requires Android 11 or later"))
        val s = a11y(); val d = CompletableDeferred<Bitmap?>(); var code = 0
        s.takeScreenshot(Display.DEFAULT_DISPLAY, ctx.mainExecutor, object : AS.TakeScreenshotCallback {
            override fun onSuccess(r: AS.ScreenshotResult) { d.complete(r.hardwareBuffer.use { b -> Bitmap.wrapHardwareBuffer(b, r.colorSpace)?.copy(Bitmap.Config.ARGB_8888, false) }) }
            override fun onFailure(e: Int) { code = e; d.complete(null) }
        })
        val bmp = withTimeoutOrNull(10_000) { d.await() } ?: fail(when (code) { AS.ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT -> tr("Troppi screenshot ravvicinati", "Screenshots taken too quickly"); 6 -> tr("L'app in primo piano vieta gli screenshot", "The foreground app blocks screenshots"); else -> tr("Screenshot non riuscito", "Screenshot failed") + " ($code)" })
        return io {
            val r = ctx.contentResolver; val v = ContentValues().apply { put(MediaStore.Images.Media.DISPLAY_NAME, "AutoDroid_${LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss_SSS"))}.png"); put(MediaStore.Images.Media.MIME_TYPE, "image/png"); put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/AutoDroid"); put(MediaStore.Images.Media.IS_PENDING, 1) }
            val u = r.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, v) ?: fail(tr("Impossibile salvare l'immagine", "Cannot save the picture"))
            try { r.openOutputStream(u)!!.use { if (!bmp.compress(Bitmap.CompressFormat.PNG, 100, it)) fail(tr("Impossibile salvare l'immagine", "Cannot save the picture")) }; r.update(u, ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }, null, null) } catch (e: Throwable) { r.delete(u, null, null); throw e } finally { bmp.recycle() }
            u.toString()
        }
    }
}

internal fun screenActions() {
    val c = Cat.UI; val n = setOf(Need.A11Y)
    val globals = listOfNotNull("back|Indietro|Back" to AS.GLOBAL_ACTION_BACK, "home|Home|Home" to AS.GLOBAL_ACTION_HOME, "recents|App recenti|Recent apps" to AS.GLOBAL_ACTION_RECENTS, "notifications|Apri le notifiche|Open notifications" to AS.GLOBAL_ACTION_NOTIFICATIONS, "quick|Apri le impostazioni rapide|Open quick settings" to AS.GLOBAL_ACTION_QUICK_SETTINGS,
        if (Build.VERSION.SDK_INT >= 31) "close_shade|Chiudi le notifiche|Close notifications" to AS.GLOBAL_ACTION_DISMISS_NOTIFICATION_SHADE else null, "power|Menu di spegnimento|Power menu" to AS.GLOBAL_ACTION_POWER_DIALOG, "lock|Blocca lo schermo|Lock screen" to AS.GLOBAL_ACTION_LOCK_SCREEN, "split|Schermo diviso|Split screen" to AS.GLOBAL_ACTION_TOGGLE_SPLIT_SCREEN, "screenshot|Screenshot di sistema|System screenshot" to AS.GLOBAL_ACTION_TAKE_SCREENSHOT)
    val byKey = globals.associate { it.first.substringBefore('|') to it.second }
    action("global_key", c, "Premi pulsante di sistema", "Press system button", choice("key", "Pulsante", "Button", *globals.map { it.first }.toTypedArray()), needs = n) { a -> if (!a11y().performGlobalAction(byKey[a["key"]] ?: fail(tr("Pulsante non disponibile su questa versione di Android", "Button not available on this Android version")))) fail(tr("Android ha rifiutato il comando", "Android refused the command")) }
    val xy = arrayOf(text("x", "Posizione orizzontale (pixel o %)", "Horizontal position (pixels or %)", "50%"), text("y", "Posizione verticale (pixel o %)", "Vertical position (pixels or %)", "50%"))
    fun Args.at() = Ui.size().let { Ui.point(coord(this["x"], it.x), coord(this["y"], it.y)) }
    action("tap", c, "Tocca un punto", "Tap a point", *xy, needs = n) { a -> Ui.gesture(60, a.at()) }
    action("long_press", c, "Tieni premuto un punto", "Long press a point", *xy, numb("ms", "Durata (ms)", "Duration (ms)", "800"), needs = n) { a -> Ui.gesture(a.num("ms", 800.0).toLong(), a.at()) }
    action("swipe", c, "Scorri col dito", "Swipe", *xy, text("x2", "Arrivo orizzontale (pixel o %)", "End horizontal (pixels or %)", "50%"), text("y2", "Arrivo verticale (pixel o %)", "End vertical (pixels or %)", "20%"), numb("ms", "Durata (ms)", "Duration (ms)", "300"), needs = n) { a ->
        val s = Ui.size(); Ui.gesture(a.num("ms", 300.0).toLong(), a.at().apply { lineTo(coord(a["x2"], s.x), coord(a["y2"], s.y)) })
    }
    action("click_text", c, "Tocca un elemento", "Tap an element", *Ui.fields, flag("long", "Tieni premuto", "Long press"), needs = n) { a ->
        val t = Ui.await(a) ?: fail(tr("Elemento non trovato", "Element not found") + ": ${a["text"].take(60)}"); val long = a.bool("long")
        val hit = generateSequence(t) { it.parent }.take(8).firstOrNull { if (long) it.isLongClickable else it.isClickable }
        if (hit?.performAction(if (long) AccessibilityNodeInfo.ACTION_LONG_CLICK else AccessibilityNodeInfo.ACTION_CLICK) == true) return@action
        val b = Ui.bounds(t); if (b.isEmpty) fail(tr("Elemento non toccabile", "Element cannot be tapped")); Ui.gesture(if (long) 800 else 60, Ui.point(b.exactCenterX(), b.exactCenterY()))
    }
    action("type_text", c, "Scrivi in un campo", "Type into a field", multi("text", "Testo", "Text"), choice("mode", "Modo", "Mode", "replace|Sostituisci il contenuto|Replace content", "append|Aggiungi in fondo|Append"), flag("enter", "Poi premi Invio (Android 11+)", "Then press Enter (Android 11+)"), needs = n) { a ->
        requireUnlocked(); val r = Ui.root()
        val f = r.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)?.takeIf { it.isEditable } ?: Ui.walk(r).filter { it.isEditable && it.isVisibleToUser }.toList().singleOrNull() ?: fail(tr("Nessun campo di testo selezionato", "No text field focused"))
        val old = if (a["mode"] == "append" && !f.isShowingHintText) f.text?.toString().orEmpty() else ""
        if (!f.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, old + a["text"]) })) fail(tr("Il campo non accetta testo", "The field does not accept text"))
        if (a.bool("enter")) { delay(200); if (Build.VERSION.SDK_INT < 30 || !f.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)) fail(tr("Testo scritto, ma Invio non è disponibile", "Text typed, but Enter is not available")) }
    }
    action("read_screen", c, "Leggi il testo sullo schermo", "Read screen text", choice("give", "Risultato", "Result", "text|Testo a righe|Lines of text", "list|Elenco|List"), variable(), needs = n) { a ->
        requireUnlocked(); val r = Ui.root()
        val l = Ui.walk(r).filter { it.isVisibleToUser }.map { Ui.label(it) }.filter { it.isNotBlank() }.toList(); a.save(if (a["give"] == "list") l else l.joinToString("\n"))
    }
    action("find_text", c, "Cerca un elemento sullo schermo", "Find element on screen", *Ui.fields, variable("var", "Trovato (vero/falso) nella variabile", "Found (true/false) to variable"), variable("var_text", "Testo dell'elemento nella variabile", "Element text to variable"), variable("var_pos", "Posizione x,y nella variabile", "Position x,y to variable"), needs = n) { a ->
        val t = Ui.await(a); a.save(t != null); a.save(t?.let { Ui.label(it) } ?: "", "var_text"); a.save(t?.let { Ui.bounds(it) }?.let { "${it.centerX()},${it.centerY()}" } ?: "", "var_pos")
    }
    action("screenshot", c, "Cattura lo schermo", "Take screenshot", variable("var", "Indirizzo dell'immagine nella variabile", "Picture address to variable"), needs = n) { a -> a.save(Ui.screenshot()) }
}
