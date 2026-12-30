package org.autodroid.app.svc

import android.app.Activity
import android.app.AlertDialog
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.app.PendingIntent
import android.content.*
import android.net.Uri
import android.nfc.NdefMessage
import android.nfc.NfcAdapter
import android.nfc.Tag
import android.os.Build
import android.os.Bundle
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.util.SizeF
import android.widget.RemoteViews
import java.io.File
import kotlinx.coroutines.*
import org.autodroid.app.R
import org.autodroid.app.core.*
import org.autodroid.app.engine.*
import org.autodroid.app.ui.AssistActivity

/**
 * Punto d'ingresso invisibile. L'activity non è esportata: le altre app raggiungono solo gli alias (condivisione, testo, link, NFC),
 * ognuno abilitato soltanto se una macro attiva usa il trigger corrispondente. L'avvio diretto di un trigger non è possibile dagli alias.
 */
class EntryActivity : Activity() {
    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        try { handle(intent) } catch (e: Exception) { Store.log("E", "", "Ingresso: ${e.message}") }
        finish()
    }
    private fun handle(i: Intent) {
        Sources.briefWake(this)
        when (i.component?.className?.substringAfterLast('.')) {
            "EntryActivity" -> if (i.action == RUN) i.getStringExtra("id")?.let { runTrigger(this, it) }
            "EntryShare" -> share(i)
            "EntrySelection" -> i.getCharSequenceExtra(Intent.EXTRA_PROCESS_TEXT)?.let { Engine.emit("text_selection", "selected_text" to it.toString()) }
            "EntryLink" -> i.data?.takeIf { it.scheme == "autodroid" && it.isHierarchical }?.let { u ->
                val path = (u.host.orEmpty() + u.path.orEmpty()).trim('/')
                Engine.emit(Event("link", u.queryParameterNames.take(50).associate { "link_param_" + magicKey(it) to u.getQueryParameter(it).orEmpty() } + mapOf("link_path" to path, "link_url" to u.toString()))) }
            "EntryNfc" -> nfc(i)
        }
    }
    @Suppress("DEPRECATION") private fun nfc(i: Intent) {
        val tag = i.getParcelableExtra<Tag>(NfcAdapter.EXTRA_TAG) ?: return; val id = (tag.id ?: ByteArray(0)).joinToString("") { "%02X".format(it) }
        val text = i.getParcelableArrayExtra(NfcAdapter.EXTRA_NDEF_MESSAGES).orEmpty().filterIsInstance<NdefMessage>().flatMap { it.records.toList() }.joinToString("\n") { ndefRecord(String(it.type), it.payload) }
        Store.log("I", "", tr("Tag NFC letto", "NFC tag read") + ": $id"); Engine.emit("nfc_tag", "nfc_id" to id, "nfc_text" to text)
    }
    @Suppress("DEPRECATION") private fun share(i: Intent) {
        val uris = if (i.action == Intent.ACTION_SEND_MULTIPLE) i.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM).orEmpty() else listOfNotNull(i.getParcelableExtra<Uri>(Intent.EXTRA_STREAM))
        val vars = mapOf("shared_text" to i.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString().orEmpty(), "shared_subject" to i.getStringExtra(Intent.EXTRA_SUBJECT).orEmpty(), "shared_type" to i.type.orEmpty())
        // Solo content://: un file:// potrebbe puntare ai file privati di AutoDroid. Si apre adesso perché il permesso scade con l'activity.
        val open = uris.filter { it.scheme == "content" && it.authority?.substringAfterLast('@')?.startsWith(packageName) != true }.take(20).mapNotNull { u -> runCatching { contentResolver.openInputStream(u) }.getOrNull()?.let { fileName(u) to it } }
        if (uris.isNotEmpty() && open.isEmpty()) return Store.log("E", "", tr("File condiviso non leggibile", "Shared file cannot be read"))
        val dir = File(cacheDir, "shared")
        Engine.bg.launch(Dispatchers.IO) {
            dir.mkdirs(); dir.listFiles()?.filter { System.currentTimeMillis() - it.lastModified() > 86_400_000 }?.forEach { it.delete() }
            val files = open.mapNotNull { (n, s) -> val f = File(dir, "${newId()}_$n"); try { s.use { a -> f.outputStream().use { o -> a.copyTo(o) } }; f.path } catch (e: java.io.IOException) { f.delete(); Store.log("E", "", "${tr("Copia del file condiviso", "Copying shared file")}: ${e.message}"); null } }
            if (open.isEmpty() || files.isNotEmpty()) Engine.emit(Event("share", vars + ("shared_file" to files.joinToString("\n"))))
        }
    }
    private fun fileName(u: Uri): String = (runCatching { contentResolver.query(u, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)?.use { if (it.moveToFirst()) it.getString(0) else null } }.getOrNull() ?: "file").replace(Regex("[^\\p{L}\\p{N}._ -]"), "_").trimStart('.').takeLast(80).ifEmpty { "file" }
    companion object { const val RUN = "org.autodroid.RUN" }
}

// ---- widget ----

class TriggerWidget : AppWidgetProvider() {
    override fun onUpdate(c: Context, m: AppWidgetManager, ids: IntArray) = ids.forEach { draw(c, m, it) }
    override fun onDeleted(c: Context, ids: IntArray) = statePrefs(c).edit().apply { ids.forEach { remove("widget_$it") } }.apply()
    companion object {
        fun refresh(c: Context) = AppWidgetManager.getInstance(c)?.let { m -> m.getAppWidgetIds(ComponentName(c, TriggerWidget::class.java)).forEach { draw(c, m, it) } }
        fun draw(c: Context, m: AppWidgetManager, wid: Int) {
            val id = statePrefs(c).getString("widget_$wid", null); val hit = id?.let { Sources.find(it) }; val v = RemoteViews(c.packageName, R.layout.widget)
            v.setTextViewText(R.id.widget_label, hit?.let { (mac, n) -> n.p["label"].orEmpty().ifBlank { mac.name } } ?: tr("Tocca per scegliere", "Tap to set up"))
            // Senza un trigger valido il tocco riapre la scelta.
            val pi = if (hit != null) PendingIntent.getBroadcast(c, wid, Intent(c, CmdReceiver::class.java).setAction(CmdReceiver.RUN).putExtra("id", id), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
                else PendingIntent.getActivity(c, wid, Intent(c, WidgetConfig::class.java).putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, wid).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            v.setOnClickPendingIntent(R.id.widget_root, pi); m.updateAppWidget(wid, v)
        }
    }
}

/** Widget dell'assistente: microfono, richiesta scritta e quattro scorciatoie. La torcia e gli impegni non passano dall'AI. */
class AssistWidget : AppWidgetProvider() {
    override fun onUpdate(c: Context, m: AppWidgetManager, ids: IntArray) = ids.forEach { draw(c, m, it) }
    override fun onAppWidgetOptionsChanged(c: Context, m: AppWidgetManager, id: Int, o: Bundle) = draw(c, m, id)
    companion object {
        fun refresh(c: Context) { AppWidgetManager.getInstance(c)?.let { m -> m.getAppWidgetIds(ComponentName(c, AssistWidget::class.java)).forEach { draw(c, m, it) } } }
        private fun draw(c: Context, m: AppWidgetManager, id: Int) {
            if (Build.VERSION.SDK_INT >= 31) return m.updateAppWidget(id, RemoteViews(mapOf(SizeF(40f, 40f) to view(c, R.layout.assist_mini), SizeF(170f, 40f) to view(c, R.layout.assist_bar), SizeF(210f, 105f) to view(c, R.layout.assist_full))))
            val o = m.getAppWidgetOptions(id); val w = o.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, 250); val h = o.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT, 110)
            m.updateAppWidget(id, view(c, if (w < 170) R.layout.assist_mini else if (h < 105 || w < 210) R.layout.assist_bar else R.layout.assist_full))
        }
        private fun view(c: Context, layout: Int) = RemoteViews(c.packageName, layout).apply {
            fun open(v: Int, q: String) = setOnClickPendingIntent(v, PendingIntent.getActivity(c, 0, AssistActivity.intent(c, q), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
            open(R.id.w_mic, ""); if (layout == R.layout.assist_mini) return@apply
            open(R.id.w_ask, "type"); setTextViewText(R.id.w_ask, tr("Che cosa faccio?", "What should I do?")); if (layout == R.layout.assist_bar) return@apply
            open(R.id.w_event, "event"); open(R.id.w_timer, "timer"); open(R.id.w_agenda, "agenda")
            setOnClickPendingIntent(R.id.w_torch, PendingIntent.getBroadcast(c, 0, Intent(c, CmdReceiver::class.java).setAction(CmdReceiver.TORCH), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
            for ((v, t) in listOf(R.id.w_torch_text to tr("Torcia", "Torch"), R.id.w_event_text to tr("Evento", "Event"), R.id.w_timer_text to "Timer", R.id.w_agenda_text to tr("Oggi", "Today"))) setTextViewText(v, t)
            // Il launcher riusa le viste già disegnate: anche i colori da spenta vanno sempre indicati.
            val on = Bridge.torchOn; val ink = c.getColor(if (on) R.color.w_on_mic else R.color.w_text)
            setInt(R.id.w_torch, "setBackgroundResource", if (on) R.drawable.w_tile_on_bg else R.drawable.w_tile_bg); setInt(R.id.w_torch_icon, "setColorFilter", ink); setTextColor(R.id.w_torch_text, ink)
        }
    }
}

/** Scelta del trigger da collegare a un widget appena aggiunto. */
class WidgetConfig : Activity() {
    override fun onCreate(b: Bundle?) {
        super.onCreate(b); setResult(RESULT_CANCELED)
        val wid = intent.getIntExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, AppWidgetManager.INVALID_APPWIDGET_ID); if (wid == AppWidgetManager.INVALID_APPWIDGET_ID) return finish()
        val l = Store.macros.value.flatMap { m -> m.triggers.filter { it.type == "widget" }.map { m to it } }
        val d = AlertDialog.Builder(this).setTitle(tr("Macro da avviare", "Macro to run")).setOnCancelListener { finish() }.setOnDismissListener { finish() }
        if (l.isEmpty()) d.setMessage(tr("Nessuna macro ha il trigger «Widget premuto». Aggiungilo a una macro e poi riprova.", "No macro has the “Widget tapped” trigger. Add it to a macro, then try again.")).setPositiveButton(android.R.string.ok, null)
        else d.setItems(l.map { (m, n) -> n.p["label"].orEmpty().let { t -> if (t.isBlank() || t == m.name || t == "AutoDroid") m.name else "$t (${m.name})" } }.toTypedArray()) { _, k ->
            statePrefs(this).edit().putString("widget_$wid", l[k].second.id).apply(); TriggerWidget.draw(this, AppWidgetManager.getInstance(this), wid)
            setResult(RESULT_OK, Intent().putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, wid)) }
        d.show()
    }
}

// ---- riquadri rapidi ----

abstract class TriggerTile(private val slot: Int) : TileService() {
    private fun nodes() = if (!Engine.active) emptyList() else Store.macros.value.filter { it.enabled }.flatMap { it.triggers }.filter { it.type == "tile" && it.enabled && (it.p["slot"] ?: "1") == slot.toString() }
    private val key = "tile_$slot"
    override fun onStartListening() = draw()
    private fun draw() {
        val t = qsTile ?: return; val n = nodes(); t.label = n.firstOrNull()?.p?.get("label")?.ifBlank { null } ?: "AutoDroid $slot"
        t.state = if (n.isEmpty()) Tile.STATE_UNAVAILABLE else if (n.any { it.p["toggle"] == "true" } && statePrefs(this).getBoolean(key, false)) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        t.updateTile()
    }
    override fun onClick() {
        val n = nodes(); if (n.isEmpty()) return draw()
        val on = !statePrefs(this).getBoolean(key, false); if (n.any { it.p["toggle"] == "true" }) statePrefs(this).edit().putBoolean(key, on).apply()
        n.forEach { Sources.fireNode(it.id, "tile", mapOf("tile_state" to if (it.p["toggle"] == "true") (if (on) "on" else "off") else "")) }; draw()
    }
}
class Tile1 : TriggerTile(1)
class Tile2 : TriggerTile(2)
class Tile3 : TriggerTile(3)
class Tile4 : TriggerTile(4)
class Tile5 : TriggerTile(5)
