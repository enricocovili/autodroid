package org.autodroid.app.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.ImageDecoder
import android.net.Uri
import android.webkit.*
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.*
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.*
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.*
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.*
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.io.File
import kotlinx.coroutines.*
import org.autodroid.app.core.*

private fun ink(back: Color) = if (back.luminance() > 0.4f) Color(0xFF14201B) else Color.White
val SceneLayout.alignment: Alignment get() = BiasAlignment(when (h) { "left" -> -1f; "right" -> 1f; else -> 0f }, when (v) { "top" -> -1f; "bottom" -> 1f; else -> 0f })

/** Il riquadro della scena, identico nella finestra vera e nell'anteprima. [preview]: le pagine web non si aprono e i pulsanti non fanno nulla. */
@Composable fun SceneCard(run: SceneRun, l: SceneLayout, preview: Boolean, modifier: Modifier = Modifier, typing: (Boolean) -> Unit = {}, press: (SceneItem) -> Unit = {}) {
    val back = sceneColor(l.bg)?.let { Color(it) } ?: MaterialTheme.colorScheme.surfaceContainerLow; val focus = LocalFocusManager.current
    // Con uno sfondo quasi trasparente il testo si legge su ciò che sta sotto: il colore dello sfondo non conta più.
    val fg = if (sceneColor(l.bg) != null) ink(back.copy(alpha = 1f)) else MaterialTheme.colorScheme.onSurface
    val shape = if (l.full) RectangleShape else MaterialTheme.shapes.large
    // I tocchi sul riquadro non sono «fuori dalla scena»: chiudono solo la tastiera.
    Surface(modifier.pointerInput(Unit) { detectTapGestures { focus.clearFocus() } }, shape, back.copy(alpha = back.alpha * l.opacity.coerceIn(0, 100) / 100f), fg, border = if (l.full || l.opacity < 30) null else BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(16.dp), Arrangement.spacedBy(10.dp)) {
            for (i in run.scene.items) key(i.id) { if (i.type == "row") SceneRow(run, i, preview, typing, press) else Element(run, i, preview, Modifier.fillMaxWidth(), typing, press) }
        }
    }
}

private val COMPACT = setOf("button", "image", "spacer")
@Composable private fun SceneRow(run: SceneRun, r: SceneItem, preview: Boolean, typing: (Boolean) -> Unit, press: (SceneItem) -> Unit) = Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(8.dp), Alignment.CenterVertically) {
    for (i in r.children) key(i.id) {
        val fill = r.on("equal") && i.type != "spacer" || i.type !in COMPACT
        Element(run, i, preview, if (fill) Modifier.weight(1f) else Modifier, typing, press, inRow = true, tight = !fill)
    }
}

@Composable private fun Element(run: SceneRun, i: SceneItem, preview: Boolean, m: Modifier, typing: (Boolean) -> Unit, press: (SceneItem) -> Unit, inRow: Boolean = false, tight: Boolean = false) {
    val texts by run.texts.collectAsStateWithLifecycle(); val values by run.values.collectAsStateWithLifecycle()
    fun t(k: String) = run.text(i, k, texts)
    fun n(k: String, d: Double) = run.num(i, k, d, texts)
    val tint = sceneColor(t("color"))?.let { Color(it) }; val v = values[i.id]
    when (i.type) {
        "text" -> { val size = n("size", 17.0).coerceIn(6.0, 120.0)
            Text(t("text"), m, color = tint ?: Color.Unspecified, fontSize = size.sp, lineHeight = (size * 1.3).sp, fontWeight = if (i.on("bold")) FontWeight.SemiBold else null, textAlign = when (i.raw("align")) { "center" -> TextAlign.Center; "end" -> TextAlign.End; else -> TextAlign.Start }) }
        "button" -> { val label = t("text"); val b = m.heightIn(min = 48.dp); val go = { press(i) }
            when (i.raw("style")) {
                "outlined" -> OutlinedButton(go, b, colors = ButtonDefaults.outlinedButtonColors(contentColor = tint ?: LocalContentColor.current), border = BorderStroke(1.dp, tint ?: LocalContentColor.current.copy(alpha = .5f))) { Text(label, textAlign = TextAlign.Center) }
                "text" -> TextButton(go, b, colors = ButtonDefaults.textButtonColors(contentColor = tint ?: LocalContentColor.current)) { Text(label, textAlign = TextAlign.Center) }
                else -> Button(go, b, colors = if (tint != null) ButtonDefaults.buttonColors(containerColor = tint, contentColor = ink(tint)) else ButtonDefaults.buttonColors()) { Text(label, textAlign = TextAlign.Center) }
            } }
        "switch" -> Row(m.toggleable(v == true, role = Role.Switch) { run.change(i, it); run.commit(i) }.heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) { Text(t("text"), Modifier.weight(1f)); Spacer(Modifier.width(8.dp)); Switch(v == true, null) }
        "slider" -> { val lo = n("min", 0.0); val hi = n("max", 100.0).let { if (it > lo) it else lo + 1 }; val x = (v as? Double ?: lo).coerceIn(lo, hi); val label = t("text")
            Column(m) {
                Row(Modifier.fillMaxWidth()) { Text(label, Modifier.weight(1f)); Text(x.show(), Modifier.padding(start = 8.dp)) }
                Slider(x.toFloat(), { run.change(i, it.toDouble()) }, Modifier.semantics { contentDescription = label }, valueRange = lo.toFloat()..hi.toFloat(), onValueChangeFinished = { run.commit(i) })
            } }
        "input" -> Input(run, i, v?.show().orEmpty(), t("text"), t("hint"), m, typing)
        "progress" -> { val label = t("text"); val max = n("max", 100.0); val now = t("value").toDoubleOrNull(); val c = tint ?: MaterialTheme.colorScheme.primary
            Column(m) {
                if (label.isNotBlank()) Text(label, Modifier.padding(bottom = 6.dp)); val s = Modifier.fillMaxWidth().height(8.dp).semantics { if (label.isNotBlank()) contentDescription = label }
                if (now == null) LinearProgressIndicator(s, color = c) else LinearProgressIndicator({ if (max > 0) (now / max).coerceIn(0.0, 1.0).toFloat() else 0f }, s, color = c)
            } }
        "image" -> Picture(t("url"), n("height", 0.0).let { if (it <= 0 && tight) 48.0 else it }, i.raw("fit") == "cover", t("desc"), m)
        "web" -> { val h = n("height", 300.0).coerceIn(60.0, 2000.0).dp; if (preview) Placeholder(tr("Pagina web", "Web page") + "\n" + t("url").ifBlank { "https://" }, m.height(h)) else Web(t("url").trim(), i.on("js"), m.height(h)) }
        "spacer" -> n("height", 12.0).coerceIn(0.0, 1000.0).dp.let { Spacer(if (inRow) Modifier.width(it) else Modifier.height(it)) }
        else -> if (preview) Placeholder(tr("Elemento sconosciuto: ", "Unknown item: ") + i.type, m)
    }
}

@Composable private fun Placeholder(s: String, m: Modifier) = Box(m.border(1.dp, LocalContentColor.current.copy(alpha = .3f), MaterialTheme.shapes.small).padding(12.dp), Alignment.Center) { Text(s, style = MaterialTheme.typography.bodySmall, textAlign = TextAlign.Center) }

@Composable private fun Input(run: SceneRun, i: SceneItem, value: String, label: String, hint: String, m: Modifier, typing: (Boolean) -> Unit) {
    val kind = i.raw("kind"); val hide = kind == "password"; val multi = kind == "multi"
    var tf by remember { mutableStateOf(TextFieldValue(value)) }
    // Il testo cambia da fuori solo quando cambia la variabile; il cursore resta dov'è durante la digitazione.
    LaunchedEffect(value, run) { if (tf.text != value) tf = TextFieldValue(value, androidx.compose.ui.text.TextRange(value.length)); delay(700); run.commit(i) }
    DisposableEffect(Unit) { onDispose { typing(false) } }
    val c = LocalContentColor.current
    OutlinedTextField(tf, { tf = it; run.change(i, it.text) }, m.focusWatch { typing(it); if (!it) run.commit(i) }, label = if (label.isNotBlank()) ({ Text(label) }) else null, placeholder = if (hint.isNotBlank()) ({ Text(hint) }) else null, singleLine = !multi, minLines = if (multi) 3 else 1, maxLines = if (multi) 8 else 1,
        visualTransformation = if (hide) PasswordVisualTransformation() else VisualTransformation.None,
        keyboardOptions = KeyboardOptions(keyboardType = when (kind) { "number" -> KeyboardType.Decimal; "password" -> KeyboardType.Password; else -> KeyboardType.Text }, autoCorrectEnabled = kind == "text" || multi, capitalization = if (kind == "text" || multi) KeyboardCapitalization.Sentences else KeyboardCapitalization.None),
        colors = OutlinedTextFieldDefaults.colors(focusedTextColor = c, unfocusedTextColor = c, unfocusedLabelColor = c.copy(alpha = .8f), focusedLabelColor = c, unfocusedPlaceholderColor = c.copy(alpha = .6f), focusedPlaceholderColor = c.copy(alpha = .6f), cursorColor = c, focusedBorderColor = c, unfocusedBorderColor = c.copy(alpha = .5f)))
}

/** Solo file e contenuti del telefono: un'immagine non fa mai partire richieste in rete. */
private fun decode(c: Context, s: String): ImageBitmap {
    val src = when { s.startsWith("content://") || s.startsWith("file://") -> ImageDecoder.createSource(c.contentResolver, Uri.parse(s)); s.startsWith("/") -> ImageDecoder.createSource(File(s.replaceFirst(Regex("^/sdcard(?=/)"), "/storage/emulated/0"))); else -> error("") }
    return ImageDecoder.decodeBitmap(src) { d, info, _ -> d.setTargetSampleSize(maxOf(1, maxOf(info.size.width, info.size.height) / 1600)) }.asImageBitmap()
}
@Composable private fun Picture(src: String, height: Double, cover: Boolean, desc: String, m: Modifier) {
    val c = LocalContext.current; val img by produceState<Result<ImageBitmap>?>(null, src) { value = if (src.isBlank()) null else withContext(Dispatchers.IO) { runCatching { decode(c, src.trim()) } } }
    val s = if (height > 0) m.height(height.coerceAtMost(2000.0).dp) else m
    img?.getOrNull()?.let { Image(it, desc.ifBlank { null }, if (height > 0) s else m.aspectRatio(it.width.toFloat() / it.height), contentScale = if (cover) ContentScale.Crop else ContentScale.Fit) }
        ?: if (src.isBlank() || img?.isFailure == true) Placeholder(if (src.isBlank()) tr("Immagine non scelta", "No image chosen") else tr("Immagine non leggibile", "Image cannot be read"), s) else Spacer(s.heightIn(min = 48.dp))
}

/** Pagina isolata: niente file locali, niente finestre, niente collegamenti verso altre app. */
@SuppressLint("SetJavaScriptEnabled")
@Composable private fun Web(url: String, js: Boolean, m: Modifier) {
    var dead by remember { mutableStateOf(false) }; val ok = url.startsWith("https://", true) || url.startsWith("http://", true)
    if (!ok || dead) return Placeholder(if (dead) tr("La pagina si è chiusa per un errore", "The page closed because of an error") else tr("Indirizzo non valido: deve iniziare con https://", "Invalid address: it must start with https://"), m)
    // Una pagina nascosta non deve continuare a suonare o a scaricare.
    val web = remember { arrayOfNulls<WebView>(1) }; val life = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(life) {
        val o = LifecycleEventObserver { _, e -> if (e == Lifecycle.Event.ON_PAUSE) web[0]?.onPause() else if (e == Lifecycle.Event.ON_RESUME) web[0]?.onResume() }
        life.addObserver(o); onDispose { life.removeObserver(o) }
    }
    // Il componente WebView può mancare o essere in aggiornamento: l'errore non deve chiudere l'app.
    AndroidView<android.view.View>({ c -> try { WebView(c).apply {
        settings.apply { javaScriptEnabled = js; domStorageEnabled = js; allowFileAccess = false; allowContentAccess = false; setGeolocationEnabled(false); mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW; setSupportMultipleWindows(false); builtInZoomControls = true; displayZoomControls = false }
        webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(v: WebView, r: WebResourceRequest) = r.url.scheme?.lowercase() !in setOf("http", "https")
            // Senza questa risposta Android chiuderebbe tutta l'app insieme alla pagina.
            override fun onRenderProcessGone(v: WebView, d: RenderProcessGoneDetail): Boolean { dead = true; return true }
        }
    }.also { web[0] = it } } catch (e: Exception) { Store.log("E", "", tr("Pagina web nella scena non disponibile", "Web page in the scene not available") + ": ${e.message?.take(150)}"); dead = true; android.view.View(c) } },
        m, onRelease = { web[0] = null; (it as? WebView)?.apply { stopLoading(); destroy() } }) { if (it is WebView && it.tag != url) { it.tag = url; it.loadUrl(url) } }
}

/** La finestra a tutto schermo: riquadro nella posizione scelta e, attorno, lo spazio che può chiuderla. */
@Composable fun SceneStage(run: SceneRun, l: SceneLayout, preview: Boolean, modifier: Modifier = Modifier, typing: (Boolean) -> Unit = {}, press: (SceneItem) -> Unit = {}, outside: () -> Unit = {}) = BoxWithConstraints(modifier.pointerInput(Unit) { detectTapGestures { outside() } }, l.alignment) {
    if (l.full) SceneCard(run, l, preview, Modifier.fillMaxSize(), typing, press)
    else SceneCard(run, l, preview, Modifier.padding(l.margin.dp.coerceAtMost(maxWidth / 4)).fillMaxWidth(l.width.coerceIn(20, 100) / 100f).then(if (l.height > 0) Modifier.height(maxHeight * (l.height.coerceAtMost(100) / 100f)) else Modifier), typing, press)
}
