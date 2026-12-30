package org.autodroid.app.engine

import android.annotation.SuppressLint
import android.content.*
import android.content.pm.ShortcutInfo
import android.content.pm.ShortcutManager
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.Icon

import android.os.FileObserver
import android.provider.MediaStore
import android.view.*
import android.widget.TextView
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs
import kotlinx.coroutines.*
import org.autodroid.app.R
import org.autodroid.app.core.*
import org.autodroid.app.svc.*

fun userSources(): List<Source> = listOf(
    Source("Pulsante mobile", "floating_button", key = ::byParams) { acts.forEach(::floating) },
    Source("Widget", "widget", key = ::byParams) { TriggerWidget.refresh(c); onStop { TriggerWidget.refresh(c) } },
    Source("Scorciatoie", "shortcut", key = ::byParams) {
        // Compaiono tenendo premuta l'icona dell'app e da lì si trascinano nella Home.
        val sm = c.getSystemService(ShortcutManager::class.java)
        sm.dynamicShortcuts = acts.take(minOf(4, sm.maxShortcutCountPerActivity)).map { Shortcuts.info(c, it.id, it.a["label"].ifBlank { it.macro?.name.orEmpty() }) }
        onStop { sm.removeAllDynamicShortcuts() }
    },
    Source("Intent", "intent", key = { l -> l.map { it.a["action"].trim() }.filter { it.isNotEmpty() }.toSet().ifEmpty { null } }) {
        val actions = acts.map { it.a["action"].trim() }.filter { it.isNotEmpty() }.distinct()
        receiver(*actions.toTypedArray(), exported = true) { i ->
            val x = LinkedHashMap<String, String>(); x["intent_action"] = i.action.orEmpty(); x["intent_data"] = i.dataString.orEmpty()
            // Dati di altre app: possono contenere oggetti illeggibili.
            runCatching { i.extras?.let { b -> b.keySet().take(100).forEach { k -> @Suppress("DEPRECATION") runCatching { x["intent_extra_" + magicKey(k)] = b.get(k).let { v -> if (v is Array<*>) v.joinToString(",") else v?.toString().orEmpty() }.take(20_000) } } } }
            Engine.emit(Event("intent", x))
        }
    },
)

object Shortcuts {
    fun info(c: Context, triggerId: String, label: String): ShortcutInfo = ShortcutInfo.Builder(c, "t_$triggerId").setShortLabel(label.ifBlank { "AutoDroid" }.take(40)).setIcon(Icon.createWithResource(c, R.mipmap.ic_launcher))
        .setIntent(Intent(c, EntryActivity::class.java).setAction(EntryActivity.RUN).putExtra("id", triggerId).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)).build()
    /** Chiede al launcher di aggiungere la scorciatoia alla Home. false = il launcher non lo permette. */
    fun pin(c: Context, triggerId: String, label: String): Boolean = c.getSystemService(ShortcutManager::class.java).let { it.isRequestPinShortcutSupported && it.requestPinShortcut(info(c, triggerId, label), null) }
}

@SuppressLint("ClickableViewAccessibility", "RtlHardcoded")
private fun Live.floating(x: Act) {
    if (!android.provider.Settings.canDrawOverlays(c)) return
    val wm = c.getSystemService(WindowManager::class.java); val p = statePrefs(c); val dp = c.resources.displayMetrics.density; val size = (x.a.num("size", 52.0).coerceIn(24.0, 160.0) * dp).toInt()
    val lp = WindowManager.LayoutParams(size, size, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS, PixelFormat.TRANSLUCENT).apply {
        gravity = Gravity.TOP or Gravity.LEFT; this.x = p.getInt("fx_${x.id}", (8 * dp).toInt()); y = p.getInt("fy_${x.id}", (200 * dp).toInt()) }
    var view: View? = null
    main.post {
        val bg = runCatching { Color.parseColor(x.a["color"].trim()) }.getOrDefault(0xFF5B4BDB.toInt())
        val v = TextView(c).apply {
            val label = x.a["label"]; text = label; contentDescription = label.ifBlank { x.macro?.name }; gravity = Gravity.CENTER; maxLines = 2; setTextColor(if (Color.luminance(bg) > 0.5) Color.BLACK else Color.WHITE); textSize = if (label.length <= 2) size / dp * 0.42f else size / dp * 0.22f
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(bg) }; alpha = (x.a.num("alpha", 85.0) / 100).coerceIn(0.1, 1.0).toFloat()
        }
        val slop = ViewConfiguration.get(c).scaledTouchSlop; var dx = 0f; var dy = 0f; var sx = 0; var sy = 0; var moved = false
        v.setOnTouchListener { _, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> { dx = e.rawX; dy = e.rawY; sx = lp.x; sy = lp.y; moved = false }
                MotionEvent.ACTION_MOVE -> { if (abs(e.rawX - dx) > slop || abs(e.rawY - dy) > slop) moved = true; if (moved) { lp.x = sx + (e.rawX - dx).toInt(); lp.y = sy + (e.rawY - dy).toInt(); wm.updateViewLayout(v, lp) } }
                MotionEvent.ACTION_UP -> if (moved) p.edit().putInt("fx_${x.id}", lp.x).putInt("fy_${x.id}", lp.y).apply() else { v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY); fire(x) }
            }
            true
        }
        // Dopo una rotazione o un cambio di schermo il pulsante non deve restare fuori vista.
        val m = c.resources.displayMetrics; lp.x = lp.x.coerceIn(0, maxOf(0, m.widthPixels - size)); lp.y = lp.y.coerceIn(0, maxOf(0, m.heightPixels - size))
        try { wm.addView(v, lp); view = v } catch (e: Exception) { error(e) }
    }
    onStop { main.post { view?.let { runCatching { wm.removeView(it) } } } }
}

// ---- file ----

fun fileSources(): List<Source> = listOf(
    Source("File", "file_changed", key = ::byParams) {
        for (x in acts) {
            val path = x.a["path"].trim().replaceFirst(Regex("^/sdcard(?=/|$)"), "/storage/emulated/0"); if (path.isEmpty()) continue
            val f = File(path); val parent = f.parentFile
            if (!f.isDirectory && parent?.isDirectory != true) { Store.log("E", x.macro?.name ?: "", "${x.def.label}: ${tr("cartella inesistente o non accessibile", "folder missing or not accessible")}: $path"); continue }
            val mask = FileObserver.CREATE or FileObserver.MOVED_TO or FileObserver.CLOSE_WRITE or FileObserver.DELETE or FileObserver.MOVED_FROM
            fun watch(d: File, on: (Int, String) -> Unit): FileObserver {
                val o = object : FileObserver(d, mask) { override fun onEvent(e: Int, n: String?) { if (n != null) on(e and ALL_EVENTS, n) } }
                o.startWatching(); onStop { o.stopWatching() }; return o
            }
            fun emit(d: File, e: Int, n: String) {
                val st = when (e) { FileObserver.CREATE, FileObserver.MOVED_TO -> "created"; FileObserver.CLOSE_WRITE -> "modified"; FileObserver.DELETE, FileObserver.MOVED_FROM -> "deleted"; else -> return }
                fire(x, mapOf("state" to st, "file_name" to n, "file_path" to File(d, n).path))
            }
            // Gli eventi arrivano tutti dallo stesso thread di FileObserver.
            var inside: FileObserver? = null
            fun enter(late: Boolean) {
                inside?.stopWatching(); val seen: MutableSet<String> = ConcurrentHashMap.newKeySet(); val until = System.nanoTime() + 2_000_000_000
                inside = watch(f) { e, n -> if (e != FileObserver.CREATE || !late || System.nanoTime() > until || seen.add(n)) emit(f, e, n) }
                // File già presenti nella cartella appena comparsa, senza ripetere quelli visti anche come evento.
                if (late) f.list()?.forEach { if (seen.add(it)) emit(f, FileObserver.CREATE, it) }
            }
            if (f.isDirectory) enter(false)
            // Si osserva anche la cartella superiore: un file può essere sostituito, una cartella creata dopo o ricreata.
            if (parent?.isDirectory == true) watch(parent) { e, n ->
                if (n == f.name) {
                    if ((e == FileObserver.CREATE || e == FileObserver.MOVED_TO) && f.isDirectory) enter(true)
                    else if (inside == null) emit(parent, e, n)
                    else if (e == FileObserver.DELETE || e == FileObserver.MOVED_FROM) { inside?.stopWatching(); inside = null }
                }
            }
        }
    },
    Source("Foto", "photo_taken") {
        val u = MediaStore.Images.Media.EXTERNAL_CONTENT_URI; val seen: MutableSet<Long> = ConcurrentHashMap.newKeySet()
        fun ids(sel: String?, args: Array<String>?, f: (android.database.Cursor) -> Unit) = c.contentResolver.query(u, arrayOf(MediaStore.Images.Media._ID, MediaStore.Images.Media.DISPLAY_NAME, MediaStore.Images.Media.RELATIVE_PATH, @Suppress("DEPRECATION") MediaStore.Images.Media.DATA), sel, args, MediaStore.Images.Media._ID)?.use { while (it.moveToNext()) f(it) }
        var base = 0L; ids(null, null) { base = it.getLong(0) }
        fun check() = synchronized(seen) {
            // Le foto ancora in scrittura non compaiono: si riprova alla modifica successiva.
            ids("${MediaStore.Images.Media._ID} > ? AND ${MediaStore.Images.Media.IS_PENDING} = 0", arrayOf(base.toString())) { q ->
                val id = q.getLong(0); if (!seen.add(id)) return@ids
                val dir = q.getString(2).orEmpty(); val kind = if (dir.contains("screenshot", true)) "screenshot" else if (dir.startsWith("DCIM", true)) "photo" else "other"
                Engine.emit("photo_taken", "photo_kind" to kind, "photo_name" to q.getString(1), "photo_path" to q.getString(3), "photo_uri" to ContentUris.withAppendedId(u, id).toString())
            }
        }
        var j: Job? = null; observe(u, descendants = true) { j?.cancel(); j = scope.launch(Dispatchers.IO) { delay(400); check() } }
    },
)
