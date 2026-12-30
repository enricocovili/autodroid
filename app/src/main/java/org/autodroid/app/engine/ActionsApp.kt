package org.autodroid.app.engine

import android.content.ComponentName
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.TextView
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.*
import org.autodroid.app.core.*
import org.autodroid.app.engine.Kit.action
import org.autodroid.app.engine.Kit.ctx
import org.autodroid.app.engine.Kit.launch
import org.autodroid.app.engine.Kit.need
import org.autodroid.app.engine.Kit.pkgs
import org.autodroid.app.engine.Kit.required
import org.autodroid.app.engine.Kit.save
import org.autodroid.app.engine.Kit.sys

internal val oneApp = Field("app", "App", "App", FT.APPS, hint = "single")

internal fun appActions() {
    val c = Cat.APPS; val pm = { ctx.packageManager }
    action("app_launch", c, "Apri app", "Launch app", oneApp, flag("fresh", "Riparti dalla schermata iniziale", "Restart from the first screen"), needs = setOf(Need.OVERLAY)) { a ->
        val p = a.pkgs().first(); val i = pm().getLaunchIntentForPackage(p) ?: fail(tr("App non installata o senza schermata da aprire", "App not installed or has nothing to open") + ": $p")
        launch(i.also { if (a.bool("fresh")) it.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TASK) })
    }
    action("app_info", c, "Informazioni su un'app", "App information", oneApp, choice("what", "Cosa fare", "What to do", "read|Leggi versione e stato|Read version and state", "open|Apri la pagina nelle impostazioni|Open its settings page"), variable()) { a ->
        val p = a.pkgs().first()
        if (a["what"] == "open") return@action launch(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", p, null)))
        val i = try { pm().getPackageInfo(p, 0) } catch (e: android.content.pm.PackageManager.NameNotFoundException) { null }
        a.save(if (i == null) mapOf("package" to p, "installed" to false) else mapOf("package" to p, "installed" to true, "name" to Kit.appName(p), "version" to i.versionName.orEmpty(), "version_code" to i.longVersionCode.toDouble(), "enabled" to (i.applicationInfo?.enabled == true), "system" to ((i.applicationInfo?.flags ?: 0) and ApplicationInfo.FLAG_SYSTEM != 0), "updated" to (i.lastUpdateTime / 1000).toDouble()))
    }
    action("apps_list", c, "Elenca le app installate", "List installed apps", choice("which", "Quali", "Which", "launch|Con icona|Launchable", "user|Installate dall'utente|User installed", "all|Tutte|All"), choice("give", "Risultato", "Result", "name|Nomi|Names", "package|Pacchetti|Packages", "map|Dizionario pacchetto → nome|Dictionary package → name"), variable()) { a ->
        val w = a["which"]; val l = Kit.io { (if (w == "launch") pm().queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0).map { it.activityInfo.applicationInfo } else pm().getInstalledApplications(0).filter { w == "all" || it.flags and ApplicationInfo.FLAG_SYSTEM == 0 }).associate { it.packageName to pm().getApplicationLabel(it).toString() }.entries.sortedBy { it.value.lowercase() } }
        a.save(when (a["give"]) { "package" -> l.map { it.key }; "map" -> l.associate { it.key to it.value }; else -> l.map { it.value } })
    }
    action("intent_send", c, "Invia intent", "Send intent", choice("target", "Tipo", "Target", "activity|Activity|Activity", "broadcast|Broadcast|Broadcast", "service|Servizio|Service"), text("action", "Azione", "Action"), text("pkg", "Pacchetto", "Package"), text("cls", "Classe", "Class"), text("data", "Dati (URI)", "Data (URI)"), text("mime", "Tipo MIME", "MIME type"), text("cat", "Categorie (separate da virgola)", "Categories (comma separated)"),
        multi("extras", "Extra, uno per riga (nome=testo, int:nome=5, bool:nome=true)", "Extras, one per line (name=text, int:name=5, bool:name=true)"), text("flags", "Flag numerici", "Numeric flags")) { a ->
        val i = Intent(); a["action"].trim().let { if (it.isNotEmpty()) i.action = it }; val p = a["pkg"].trim(); val k = a["cls"].trim()
        if (k.isNotEmpty()) { if (p.isEmpty()) fail(tr("Con la classe serve anche il pacchetto", "A class also needs the package")); i.component = ComponentName(p, if (k.startsWith(".")) p + k else k) } else if (p.isNotEmpty()) i.setPackage(p)
        val d = a["data"].trim(); val m = a["mime"].trim(); if (d.isNotEmpty() || m.isNotEmpty()) i.setDataAndType(if (d.isEmpty()) null else Uri.parse(d), m.ifEmpty { null })
        a["cat"].split(",").map { it.trim() }.filter { it.isNotEmpty() }.forEach { i.addCategory(it) }
        a.rows("extras").mapNotNull { parseExtra(it) }.forEach { (n, v) -> when (v) { is Int -> i.putExtra(n, v); is Long -> i.putExtra(n, v); is Float -> i.putExtra(n, v); is Double -> i.putExtra(n, v); is Boolean -> i.putExtra(n, v); else -> i.putExtra(n, v.toString()) } }
        a["flags"].trim().let { if (it.isNotEmpty()) i.addFlags((if (it.startsWith("0x")) it.drop(2).toLongOrNull(16) else it.toLongOrNull())?.toInt() ?: fail(tr("Flag non validi", "Invalid flags"))) }
        try { when (a["target"]) { "broadcast" -> ctx.sendBroadcast(i); "service" -> ctx.startService(i) ?: fail(tr("Servizio non trovato", "Service not found")); else -> launch(i) } } catch (e: SecurityException) { fail(tr("Non consentito dall'app di destinazione", "Not allowed by the target app") + ": ${e.message?.take(150)}") } catch (e: IllegalStateException) { fail(tr("Android non permette di avviare questo servizio dal background", "Android does not allow starting this service from the background")) }
    }
}

/** Testi mostrati sopra le altre app. */
internal object Overlays {
    private val shown = ConcurrentHashMap<String, Pair<View, Job?>>()
    private fun wm() = sys<WindowManager>()
    private fun color(s: String, d: Int) = if (s.isBlank()) d else runCatching { Color.parseColor(s.trim().let { if (it.startsWith("#") || it.any { c -> c.isLetter() && c.lowercaseChar() !in 'a'..'f' }) it else "#$it" }) }.getOrElse { fail(tr("Colore non valido (usa #RRGGBB)", "Invalid colour (use #RRGGBB)")) }
    suspend fun hide(id: String?) = Kit.ui { (if (id == null) shown.keys.toList() else listOf(id)).forEach { k -> shown.remove(k)?.let { (v, j) -> j?.cancel(); runCatching { wm().removeView(v) } } } }
    suspend fun show(a: Args) {
        need(Need.OVERLAY); val id = a["id"].ifBlank { "default" }; val dp = ctx.resources.displayMetrics.density; val fg = color(a["color"], Color.WHITE); val bg = color(a["bg"], 0xCC202124.toInt()); val size = a.num("size", 18.0).coerceIn(6.0, 200.0).toFloat(); val text = a["text"]
        val tap = a.bool("tap"); val secs = a.num("seconds"); val dy = (a.num("offset") * Ui.size().y / 100).toInt()
        val lp = WindowManager.LayoutParams(WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or (if (tap) 0 else WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE), PixelFormat.TRANSLUCENT).apply { gravity = Gravity.CENTER_HORIZONTAL or when (a["pos"]) { "top" -> Gravity.TOP; "bottom" -> Gravity.BOTTOM; else -> Gravity.CENTER_VERTICAL }; y = dy
            // Da Android 12 i tocchi attraversano un overlay solo se è abbastanza trasparente.
            if (!tap) alpha = 0.8f }
        hide(id)
        Kit.ui {
            val v = TextView(ctx).apply { setText(text); setTextColor(fg); setTextSize(TypedValue.COMPLEX_UNIT_SP, size); val p = (12 * dp).toInt(); setPadding(p, p / 2, p, p / 2); background = GradientDrawable().apply { setColor(bg); cornerRadius = 12 * dp } }
            if (tap) v.setOnClickListener { Engine.bg.launch { hide(id) } }
            wm().addView(v, lp); shown[id] = v to if (secs > 0) Engine.bg.launch { delay((secs * 1000).toLong()); shown[id]?.takeIf { it.first === v }?.let { hide(id) } } else null
        }
    }
}

internal fun userActions() {
    val c = Cat.USER; val n = setOf(Need.OVERLAY)
    val title = text("title", "Titolo", "Title"); val to = numb("timeout", "Tempo massimo in secondi (0 = nessuno)", "Timeout in seconds (0 = none)", "0"); val cancel = choice("cancel", "Se annulli o scade il tempo", "If cancelled or timed out", "stop|Termina la macro|Stop macro", "continue|Continua|Continue")
    fun Args.none() { if (this["cancel"] == "stop") throw StopMacro() }
    action("dialog", c, "Mostra finestra", "Show dialog", title, multi("text", "Testo", "Text"), text("b1", "Pulsante 1", "Button 1", "OK"), text("b2", "Pulsante 2 (facoltativo)", "Button 2 (optional)"), text("b3", "Pulsante 3 (facoltativo)", "Button 3 (optional)"), to, cancel, variable("var", "Pulsante premuto nella variabile", "Pressed button to variable"), needs = n) { a ->
        val r = Dialogs.ask(a, Dialogs.Spec("message", a["title"], a["text"], buttons = listOf(a["b1"].ifBlank { "OK" }, a["b2"], a["b3"]).filter { it.isNotBlank() })); a.save(r?.text ?: ""); if (r == null) a.none()
    }
    action("dialog_input", c, "Chiedi un testo", "Ask for text", title, multi("text", "Domanda", "Question"), text("initial", "Valore iniziale", "Initial value"), choice("type", "Tipo", "Type", "text|Testo|Text", "multi|Testo su più righe|Multi-line text", "number|Numero|Number", "password|Password|Password"), to, cancel, variable(), needs = n) { a ->
        val r = Dialogs.ask(a, Dialogs.Spec("input", a["title"], a["text"], input = a["type"], initial = a["initial"])) ?: return@action run { a.save(""); a.none() }
        a.save(if (a["type"] == "number") r.text.trim().replace(',', '.').toDoubleOrNull() ?: fail(tr("Non è un numero", "Not a number")) else r.text)
        if (a["type"] == "password") a.scope.step?.hide(a.raw("var").trim())
    }
    action("dialog_choice", c, "Chiedi di scegliere", "Ask to choose", title, multi("options", "Opzioni, una per riga (oppure un elenco)", "Options, one per line (or a list)"), flag("multi", "Permetti più scelte", "Allow multiple choices"), to, cancel, variable("var", "Scelta nella variabile", "Choice to variable"), variable("var_index", "Posizione della scelta nella variabile", "Choice index to variable"), needs = n) { a ->
        val o = a["options"].let { s -> (parseValue(s) as? List<*>)?.map { it.show() } ?: s.lines().filter { it.isNotBlank() } }; if (o.isEmpty()) fail(tr("Nessuna opzione da mostrare", "No options to show"))
        val m = a.bool("multi"); val r = Dialogs.ask(a, Dialogs.Spec("choice", a["title"].ifBlank { tr("Scegli", "Choose") }, options = o, multi = m))
        if (r == null) { a.save(if (m) emptyList<String>() else ""); a.save(if (m) emptyList<Double>() else -1.0, "var_index"); return@action a.none() }
        a.save(if (m) r.picked.map { o[it] } else o[r.picked[0]]); a.save(if (m) r.picked.map { it.toDouble() } else r.picked[0].toDouble(), "var_index")
    }
    action("voice_input", c, "Chiedi a voce", "Voice input", text("text", "Domanda", "Question"), text("lang", "Lingua (vuoto = del telefono, es. it-IT)", "Language (empty = phone, e.g. en-GB)"), to, cancel, variable(), needs = n) { a -> val r = Dialogs.ask(a, Dialogs.Spec("voice", text = a["text"], initial = a["lang"].trim())); a.save(r?.text ?: ""); if (r == null) a.none() }
    action("overlay_text", c, "Mostra testo sopra le app", "Show floating text", multi("text", "Testo", "Text"), text("id", "Identificatore (per aggiornarlo o toglierlo)", "ID (to update or hide it)"), choice("pos", "Posizione", "Position", "top|In alto|Top", "center|Al centro|Centre", "bottom|In basso|Bottom"), numb("offset", "Distanza dal bordo (% dello schermo)", "Distance from edge (% of screen)", "8"), numb("seconds", "Nascondi dopo (secondi, 0 = mai)", "Hide after (seconds, 0 = never)", "5"),
        numb("size", "Dimensione del testo", "Text size", "18"), text("color", "Colore del testo", "Text colour", "#FFFFFF"), text("bg", "Colore di sfondo", "Background colour", "#CC202124"), flag("tap", "Un tocco lo chiude", "Tap to close", true), needs = n) { a -> Overlays.show(a) }
    action("overlay_hide", c, "Nascondi testo sopra le app", "Hide floating text", text("id", "Identificatore (vuoto = tutti)", "ID (empty = all)")) { a -> Overlays.hide(a["id"].ifBlank { null }) }
}
