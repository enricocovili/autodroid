package org.autodroid.app.ui

import android.Manifest
import android.content.*
import android.content.pm.PackageManager
import android.graphics.Color as AColor
import android.os.Build
import android.os.Bundle
import android.speech.*
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import androidx.activity.*
import androidx.activity.compose.*
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.*
import androidx.compose.animation.core.*
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.*
import androidx.compose.foundation.text.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.*
import androidx.compose.ui.focus.*
import androidx.compose.ui.geometry.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.*
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.unit.dp
import androidx.lifecycle.*
import java.time.*
import java.util.Locale
import kotlinx.coroutines.*
import org.autodroid.app.core.*
import org.autodroid.app.engine.*
import org.autodroid.app.svc.toast

enum class AssistMode { IDLE, LISTEN, THINK }
sealed interface AssistLine {
    class You(val text: String) : AssistLine
    class Said(val text: String, val error: Boolean = false) : AssistLine
    class Did(val s: AssistStep, val state: String) : AssistLine
}
class AssistAsk(val title: String, val detail: String, val yes: String, val answer: CompletableDeferred<Boolean>)

/**
 * La finestra vocale. Non è esportata: dall'esterno si raggiunge solo l'alias EntryAssist (assistente digitale predefinito),
 * che non accetta alcun contenuto, quindi un'altra app può aprirla ma non farle eseguire nulla.
 */
class AssistActivity : ComponentActivity(), AssistUi {
    val lines = mutableStateListOf<AssistLine>()
    var mode by mutableStateOf(AssistMode.IDLE); private set
    var heard by mutableStateOf(""); private set
    var level by mutableFloatStateOf(0f); private set
    var ask by mutableStateOf<AssistAsk?>(null); private set
    var hint by mutableStateOf(""); private set
    var typing by mutableStateOf(false); private set
    var shown by mutableStateOf(false); private set
    private var prefix = ""; private var assistant: Assistant? = null; private var job: Job? = null; private var closing: Job? = null; private var voice: Job? = null
    private var rec: SpeechRecognizer? = null; private var noOffline = false
    private var perm: CompletableDeferred<Unit>? = null; private var back: CompletableDeferred<Unit>? = null
    private val askPerm = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { perm?.complete(Unit); perm = null }
    private val visible get() = lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        if (elsewhere(intent)) return finish()
        setContent {
            val dark = darkWanted()
            LaunchedEffect(dark) { SystemBarStyle.auto(AColor.TRANSPARENT, AColor.TRANSPARENT) { dark }.let { enableEdgeToEdge(it, it) }; if (Build.VERSION.SDK_INT >= 29) window.isNavigationBarContrastEnforced = false }
            AutoDroidTheme { AssistSheet(this) }
        }
        shown = true; if (b == null) begin(intent)
    }
    override fun onNewIntent(i: Intent) { super.onNewIntent(i); if (i.getBooleanExtra(FRONT, false)) return; if (elsewhere(i)) return finish(); setIntent(i); if (job?.isActive != true) begin(i) }

    private fun external(i: Intent) = i.component?.className?.endsWith("EntryAssist") == true
    /** Chi ha una macro con il trigger «Assistente digitale» continua ad avviarla come prima. */
    private fun elsewhere(i: Intent): Boolean {
        if (!external(i) || !Engine.active || Store.macros.value.none { m -> m.enabled && m.triggers.any { it.enabled && it.type == "assistant" } }) return false
        Sources.briefWake(this); Engine.emit("assistant"); return true
    }

    private fun begin(i: Intent) {
        closing?.cancel(); hush(); val q = if (external(i)) "" else i.getStringExtra(QUICK).orEmpty(); prefix = ""; hint = ""; heard = ""; typing = q == "type"
        when (q) {
            "agenda" -> return agenda()
            "event" -> { prefix = tr("Aggiungi questo al calendario: ", "Add this to the calendar: "); hint = tr("Che cosa, e quando?", "What, and when?") }
            "timer" -> { prefix = tr("Avvia un timer: ", "Start a timer: "); hint = tr("Quanto tempo?", "How long?") }
        }
        if (Ai.ready && q != "type") listen()
    }

    // ---- ascolto ----

    fun listen() {
        closing?.cancel(); typing = false; hush(); stopVoice(); if (ask == null) byVoice = true
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) { lifecycleScope.launch {
            request(listOf(Manifest.permission.RECORD_AUDIO))
            if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) listen() else { typing = true; hint = tr("Senza microfono puoi scrivere la richiesta", "Without the microphone you can type your request") }
        }; return }
        val offline = Build.VERSION.SDK_INT >= 31 && !noOffline && SpeechRecognizer.isOnDeviceRecognitionAvailable(this)
        if (!offline && !SpeechRecognizer.isRecognitionAvailable(this)) { typing = true; hint = tr("Su questo telefono manca il riconoscimento vocale: scrivi la richiesta", "This phone has no speech recognition: type your request"); return }
        val r = if (offline && Build.VERSION.SDK_INT >= 31) SpeechRecognizer.createOnDeviceSpeechRecognizer(this) else SpeechRecognizer.createSpeechRecognizer(this)
        rec = r; heard = ""; level = 0f; mode = AssistMode.LISTEN
        r.setRecognitionListener(object : RecognitionListener {
            private fun first(b: Bundle?) = b?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty().trim()
            override fun onReadyForSpeech(b: Bundle?) {}; override fun onBeginningOfSpeech() { hint = "" }; override fun onBufferReceived(b: ByteArray?) {}; override fun onEvent(t: Int, b: Bundle?) {}
            override fun onRmsChanged(v: Float) { level = ((v + 2f) / 12f).coerceIn(0f, 1f) }
            override fun onEndOfSpeech() { level = 0f }
            override fun onPartialResults(b: Bundle?) { if (rec === r) first(b).let { if (it.isNotEmpty()) heard = it } }
            override fun onResults(b: Bundle?) { if (rec !== r) return; val t = first(b).ifEmpty { heard }; stopVoice(); if (t.isEmpty()) unheard() else heardAll(t) }
            override fun onError(e: Int) {
                if (rec !== r) return; stopVoice()
                when {
                    // La lingua non è scaricata sul telefono, o il servizio locale non risponde: si passa a quello predefinito.
                    offline && e !in setOf(SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT) -> { noOffline = true; listen() }
                    e == SpeechRecognizer.ERROR_NO_MATCH || e == SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> if (heard.isNotEmpty()) heardAll(heard) else unheard()
                    else -> hint = tr("Riconoscimento vocale non riuscito: riprova o scrivi", "Speech recognition failed: try again or type") + " ($e)"
                }
            }
        })
        r.startListening(Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM).putExtra(RecognizerIntent.EXTRA_LANGUAGE, language()).putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true).putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, packageName))
    }
    /** Ciò che è stato detto: una richiesta, oppure la risposta alla domanda sullo schermo. */
    private fun heardAll(t: String) { if (ask != null) answered(t) else send(t) }
    private fun unheard() { hint = if (ask != null) tr("Non ho sentito. Tocca il microfono e di' sì o no.", "I did not hear you. Tap the microphone and say yes or no.") else tr("Non ho sentito nulla. Tocca il microfono e riprova.", "I did not hear anything. Tap the microphone and try again.") }
    private fun stopVoice() { val r = rec; rec = null; r?.runCatching { cancel(); destroy() }; level = 0f; if (mode == AssistMode.LISTEN) mode = if (job?.isActive == true) AssistMode.THINK else AssistMode.IDLE }
    /** Toccare di nuovo il microfono chiude la frase; senza parole, annulla. */
    fun endSpeech() { if (heard.isEmpty()) stopVoice() else { val t = heard; stopVoice(); heardAll(t) } }
    fun type() { hush(); if (ask == null) byVoice = false; stopVoice(); closing?.cancel(); typing = true }

    // ---- richiesta ----

    fun send(text: String) {
        val t = text.trim(); if (t.isEmpty()) return; if (ask != null) return answered(t); if (job?.isActive == true) return
        hush(); stopVoice(); closing?.cancel(); typing = false; heard = ""; hint = ""; lines += AssistLine.You(t); mode = AssistMode.THINK; val full = prefix + t; prefix = ""
        job = lifecycleScope.launch {
            try {
                val a = assistant ?: AssistDevice.assistant(this@AssistActivity).also { assistant = it }
                val r = Ai.guarded { a.ask(full) }; mode = AssistMode.IDLE; if (r.text.isNotEmpty()) lines += AssistLine.Said(r.text)
                // Fuori dalla finestra non si parla: nessun tocco potrebbe più interrompere la voce. Chi conta sull'ascolto trova il testo sullo schermo.
                if (!visible) { if (r.text.isNotEmpty() && (!r.left || aloud)) toast(this@AssistActivity, r.text); return@launch finish() }
                val next = { if (r.text.trimEnd().endsWith("?")) listen() else if (r.acted && !r.read) closeSoon() }
                if (aloud && r.text.isNotEmpty() && front) say(r.text, next) else next()
            } catch (e: CancellationException) { throw e } catch (e: Exception) {
                mode = AssistMode.IDLE; lines += AssistLine.Said(e.message ?: e.toString(), true); if (!visible) { toast(this@AssistActivity, e.message ?: e.toString()); finish() }
            }
        }
    }
    fun stop() { job?.cancel(); ask?.answer?.complete(false); ask = null; mode = AssistMode.IDLE }
    private fun closeSoon() { closing?.cancel(); closing = lifecycleScope.launch { delay(4500); dismiss() } }
    fun keepOpen() { closing?.cancel() }
    fun dismiss() { hush(); stopVoice(); shown = false; lifecycleScope.launch { delay(200); finish() } }
    private val aloud get() = Store.setting("assist_speak") == "true"
    /** Legge [t] e poi prosegue con [next]; se viene zittita, [next] non parte. Resta fuori da [job], così mentre parla si può già chiedere altro. */
    private fun say(t: String, next: () -> Unit) { voice?.cancel(); voice = lifecycleScope.launch {
        AssistDevice.run(Node("speak", mapOf("text" to "{ai=t}", "lang" to language().substringBefore('-'), "wait" to "true", "flush" to "true")), mapOf("ai:t" to t)); voice = null; next()
    } }
    fun hush() { voice?.cancel(); voice = null }
    /** Qualunque tocco zittisce la voce, anche su un punto vuoto. */
    override fun dispatchTouchEvent(e: MotionEvent): Boolean { if (e.actionMasked == MotionEvent.ACTION_DOWN) hush(); return super.dispatchTouchEvent(e) }
    /** Tendina delle notifiche, menu di spegnimento, un'altra finestra: l'utente sta facendo altro. */
    override fun onWindowFocusChanged(f: Boolean) { super.onWindowFocusChanged(f); front = f; if (!f) hush() }
    private var front = true

    /** Impegni di oggi, letti sul telefono senza passare dall'AI. */
    private fun agenda() {
        stopVoice(); lines += AssistLine.You(tr("Impegni di oggi", "Today's agenda")); mode = AssistMode.THINK
        job = lifecycleScope.launch {
            try {
                if (!Needs.ok(this@AssistActivity, Need.CALENDAR) && !grant(Need.CALENDAR)) { lines += AssistLine.Said(tr("Senza l'accesso al calendario non posso leggere gli impegni.", "Without calendar access I cannot read your agenda."), true); return@launch }
                val now = ZonedDateTime.now(); val end = now.toLocalDate().plusDays(1).atStartOfDay(now.zone)
                val st = AssistDevice.run(Node("calendar_read", mapOf("start" to "now", "hours" to "${maxOf(0.1, Duration.between(now, end).seconds / 3600.0)}", "give" to "list", "var" to AssistTools.OUT)))
                val l = (st.results[AssistTools.OUT] as? List<*>).orEmpty().filterIsInstance<Map<*, *>>()
                lines += if (st.errors.isNotEmpty()) AssistLine.Said(st.errors.first(), true) else AssistLine.Said(if (l.isEmpty()) tr("Nessun altro impegno per oggi.", "Nothing else today.") else l.joinToString("\n") { (if (it["all_day"] == true) tr("Tutto il giorno", "All day") else it["start"].toString().takeLast(5)) + "  " + it["title"] })
            } finally { mode = AssistMode.IDLE }
        }
    }

    // ---- domande dell'assistente ----

    override fun step(s: AssistStep) { runOnUiThread { val i = lines.indexOfFirst { it is AssistLine.Did && it.s === s }; val n = AssistLine.Did(s, s.state); if (i < 0) lines += n else lines[i] = n; if (s.state == "ok") window.decorView.performHapticFeedback(if (Build.VERSION.SDK_INT >= 30) HapticFeedbackConstants.CONFIRM else HapticFeedbackConstants.VIRTUAL_KEY) } }
    private suspend fun question(title: String, detail: String, yes: String): Boolean = withContext(Dispatchers.Main) {
        if (!visible) startActivity(Intent(this@AssistActivity, AssistActivity::class.java).putExtra(FRONT, true).addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or Intent.FLAG_ACTIVITY_SINGLE_TOP))
        val a = AssistAsk(title, detail, yes, CompletableDeferred()); ask = a; tries = 0; hint = ""; heard = ""
        askAloud(a, "$title. ${detail.replace("→", tr("diventa", "becomes")).replace("\n", ", ")}. " + tr("Sì o no?", "Yes or no?"))
        try { a.answer.await() } finally { if (ask === a) { ask = null; hush(); stopVoice(); hint = ""; heard = "" } }
    }
    /** Vero se l'ultima richiesta è stata detta e non scritta: solo allora il microfono si riapre per la risposta. */
    private var byVoice = false; private var tries = 0
    /** Legge la domanda e poi ascolta la risposta. I pulsanti restano sempre validi. */
    private fun askAloud(a: AssistAsk, t: String) {
        if (!aloud && !byVoice) return
        voice?.cancel(); voice = lifecycleScope.launch {
            // Dopo essere tornata davanti la finestra impiega un attimo; senza finestra non si parla e non si ascolta.
            if (!Kit.poll(3000, 100) { front && visible }) return@launch
            if (aloud) AssistDevice.run(Node("speak", mapOf("text" to "{ai=t}", "lang" to language().substringBefore('-'), "wait" to "true", "flush" to "true")), mapOf("ai:t" to t))
            voice = null; if (ask === a) hear()
        }
    }
    private fun hear() { if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED && SpeechRecognizer.isRecognitionAvailable(this)) { hint = tr("Di' sì o no", "Say yes or no"); listen() } }
    private fun answered(t: String) {
        val a = ask ?: return; stopVoice(); heard = ""; val r = SpokenAnswer.of(t)
        if (r != null) { a.answer.complete(r); return }
        val m = tr("Ho capito «$t». Rispondi sì o no.", "I heard “$t”. Please answer yes or no."); hint = m
        if (++tries < 3) askAloud(a, m)
    }
    override suspend fun confirm(p: AssistPlan) = question(p.label + "?", p.detail, tr("Conferma", "Confirm"))
    private suspend fun request(l: List<String>) { val d = CompletableDeferred<Unit>(); perm = d; askPerm.launch(l.toTypedArray()); d.await() }
    override suspend fun grant(n: Need): Boolean = withContext(Dispatchers.Main) {
        val l = Needs.permissions(n); if (l.isNotEmpty()) { request(l); if (Needs.ok(this@AssistActivity, n)) return@withContext true }
        if (!question(tr("Serve un accesso", "Access needed") + ": ${Needs.title(n)}", tr("Concedilo nella schermata che si apre, poi torna qui: la richiesta continua da sola.", "Grant it on the screen that opens, then come back: the request continues by itself."), tr("Apri", "Open"))) return@withContext false
        val d = CompletableDeferred<Unit>(); back = d
        if (settingsIntents(this@AssistActivity, n).none { open(it) } && !appDetails(this@AssistActivity)) { back = null; return@withContext false }
        d.await(); Kit.poll(1500) { Needs.ok(this@AssistActivity, n) }
    }
    fun openApp(where: String) { startActivity(Intent(this, MainActivity::class.java).putExtra(MainActivity.OPEN, where).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)); finish() }

    private var paused = false
    override fun onPause() { super.onPause(); paused = true; hush() }
    override fun onResume() { super.onResume(); if (paused) { paused = false; back?.complete(Unit); back = null } }
    /** Uscire equivale a chiudere, tranne mentre un'azione è in corso o l'utente sta concedendo un accesso. */
    override fun onStop() { super.onStop(); hush(); stopVoice(); if (job?.isActive != true && !isChangingConfigurations) finish() }
    override fun onDestroy() { hush(); stopVoice(); super.onDestroy() }
    override fun finish() { super.finish(); @Suppress("DEPRECATION") overridePendingTransition(0, 0) }

    companion object {
        private const val QUICK = "quick"; private const val FRONT = "front"
        /** [quick]: vuoto = ascolta, «type» = scrivi, «event», «timer», «agenda». */
        fun intent(c: Context, quick: String = "") = Intent(c, AssistActivity::class.java).putExtra(QUICK, quick).setData(android.net.Uri.fromParts("autodroid", "assist/$quick", null)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        /** La lingua dell'app, con la variante del telefono quando coincide. */
        fun language(): String { val l = android.content.res.Resources.getSystem().configuration.locales[0] ?: Locale.getDefault(); val want = Store.setting("assist_lang").ifEmpty { if (Lang.italian) "it" else "en" }; return if (l.language == want && l.country.isNotEmpty()) l.toLanguageTag() else if (want == "it") "it-IT" else "en-US" }
    }
}

// ---- aspetto ----

@Composable private fun AssistSheet(a: AssistActivity) {
    val k = LocalFocusRequester(); val scroll = rememberLazyListState(); val busy = a.mode == AssistMode.THINK && a.ask == null
    BackHandler { a.dismiss() }
    LaunchedEffect(a.lines.size, a.ask) { if (a.lines.isNotEmpty()) scroll.animateScrollToItem(a.lines.size - 1) }
    var up by remember { mutableStateOf(false) }; LaunchedEffect(Unit) { up = true }
    val dim by animateFloatAsState(if (up && a.shown) 0.4f else 0f, tween(200), label = "dim")
    Box(Modifier.fillMaxSize().drawBehind { drawRect(Color.Black, alpha = dim) }.pointerInput(Unit) { detectTapGestures { a.dismiss() } }.semantics { onClick(tr("Chiudi", "Close")) { a.dismiss(); true } }) {
        AnimatedVisibility(up && a.shown, Modifier.align(Alignment.BottomCenter).statusBarsPadding(), enter = slideInVertically(tween(260, easing = FastOutSlowInEasing)) { it }, exit = slideOutVertically(tween(180)) { it }) {
            Surface(Modifier.widthIn(max = 600.dp).fillMaxWidth().pointerInput(Unit) { detectTapGestures { a.keepOpen() } }, RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp), MaterialTheme.colorScheme.surfaceContainerLow) {
                Column(Modifier.windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Bottom + WindowInsetsSides.Horizontal)).padding(start = 24.dp, end = 24.dp, top = 20.dp, bottom = 16.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Circuit(a.mode, a.level, a.lines.lastOrNull().let { it is AssistLine.Did && it.state == "run" }); Spacer(Modifier.weight(1f))
                        Act(Icons.Outlined.Tune, tr("Impostazioni dell'assistente", "Assistant settings")) { a.openApp("assistant") }
                    }
                    if (!Ai.ready) NotReady(a) else {
                        LazyColumn(Modifier.fillMaxWidth().weight(1f, false).heightIn(max = 380.dp), scroll, contentPadding = PaddingValues(top = 8.dp)) { items(a.lines.size) { i -> LineView(a.lines[i], i == a.lines.lastIndex) } }
                        val live = a.heard.ifEmpty { a.hint.ifEmpty { if (a.mode == AssistMode.LISTEN) tr("Ti ascolto", "Listening") else if (a.lines.isEmpty()) tr("Che cosa faccio?", "What should I do?") else "" } }
                        if (!busy && live.isNotEmpty()) Text(live, Modifier.padding(top = 8.dp).semantics { liveRegion = LiveRegionMode.Polite }, style = if (a.lines.isEmpty() || a.heard.isNotEmpty()) MaterialTheme.typography.headlineSmall else MaterialTheme.typography.bodyLarge, color = if (a.heard.isNotEmpty()) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant)
                        a.ask?.let { q -> Question(q) }
                        if (a.lines.isEmpty() && a.heard.isEmpty() && a.hint.isEmpty()) Examples(a)
                        Entry(a, k, busy)
                    }
                }
            }
        }
    }
}
@Composable private fun LocalFocusRequester() = remember { FocusRequester() }

@Composable private fun LineView(l: AssistLine, last: Boolean) {
    val soft = MaterialTheme.colorScheme.onSurfaceVariant
    when (l) {
        is AssistLine.You -> Text(l.text, Modifier.padding(top = 12.dp), style = if (last) MaterialTheme.typography.headlineSmall else MaterialTheme.typography.titleMedium, color = if (last) MaterialTheme.colorScheme.onSurface else soft)
        is AssistLine.Said -> Text(l.text, Modifier.padding(top = 10.dp).semantics { liveRegion = LiveRegionMode.Polite }, style = MaterialTheme.typography.bodyLarge, color = if (l.error) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface)
        is AssistLine.Did -> Row(Modifier.fillMaxWidth().padding(top = 12.dp).clip(MaterialTheme.shapes.large).background(MaterialTheme.colorScheme.surfaceContainerHigh).padding(horizontal = 14.dp, vertical = 12.dp)) {
            Box(Modifier.size(24.dp), Alignment.Center) { when (l.state) {
                "run" -> CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                "ok" -> Icon(Icons.Outlined.Check, tr("Fatto", "Done"), tint = LocalPalette.current.ok)
                "no" -> Icon(Icons.Outlined.Block, tr("Annullato", "Cancelled"), tint = soft)
                else -> Icon(Icons.Outlined.ErrorOutline, tr("Non riuscito", "Failed"), tint = MaterialTheme.colorScheme.error)
            } }
            Column(Modifier.padding(start = 12.dp)) {
                Text(l.s.label, style = MaterialTheme.typography.titleMedium); if (l.s.detail.isNotEmpty()) Text(l.s.detail, style = MaterialTheme.typography.bodyMedium, color = soft)
                if (l.state == "error" && l.s.error.isNotEmpty()) Text(l.s.error, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
            }
        }
    }
}

@Composable private fun Question(q: AssistAsk) = Surface(Modifier.fillMaxWidth().padding(top = 14.dp), MaterialTheme.shapes.large, MaterialTheme.colorScheme.tertiaryContainer) { Column(Modifier.padding(16.dp)) {
    Text(q.title, Modifier.semantics { liveRegion = LiveRegionMode.Assertive }, style = MaterialTheme.typography.titleMedium)
    if (q.detail.isNotEmpty()) Text(q.detail, Modifier.padding(top = 4.dp).heightIn(max = 160.dp).verticalScroll(rememberScrollState()))
    Row(Modifier.fillMaxWidth().padding(top = 12.dp), Arrangement.spacedBy(8.dp, Alignment.End)) { TextButton({ q.answer.complete(false) }, colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.onTertiaryContainer)) { Text(tr("Annulla", "Cancel")) }; Button({ q.answer.complete(true) }) { Text(q.yes) } }
} }

@Composable private fun Examples(a: AssistActivity) = Column(Modifier.padding(top = 12.dp)) {
    for (t in listOf(tr("Accendi la torcia", "Turn on the torch"), tr("Dentista giovedì alle 15", "Dentist on Thursday at 3 pm"), tr("Timer di dieci minuti", "Ten minute timer")))
        Text(t, Modifier.fillMaxWidth().clip(MaterialTheme.shapes.small).clickable { a.send(t) }.padding(vertical = 13.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable private fun NotReady(a: AssistActivity) = Column(Modifier.padding(top = 12.dp)) {
    Text(tr("Manca il servizio AI", "The AI service is missing"), style = MaterialTheme.typography.headlineSmall)
    Text(tr("L'assistente capisce le richieste con Claude o con un modello sul tuo computer. Scegline uno nelle impostazioni.", "The assistant understands requests with Claude or a model on your computer. Choose one in the settings."), Modifier.padding(top = 6.dp, bottom = 16.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
    Button({ a.openApp("ai") }) { Text(tr("Configura", "Set up")) }
}

@Composable private fun Entry(a: AssistActivity, focus: FocusRequester, busy: Boolean) {
    var t by remember { mutableStateOf("") }; val listening = a.mode == AssistMode.LISTEN
    LaunchedEffect(a.typing) { if (a.typing) runCatching { focus.requestFocus() } }
    fun go() { val x = t; t = ""; a.send(x) }
    Row(Modifier.fillMaxWidth().padding(top = 18.dp), Arrangement.spacedBy(12.dp), Alignment.CenterVertically) {
        OutlinedTextField(t, { t = it; a.keepOpen() }, Modifier.weight(1f).focusRequester(focus).onFocusChanged { if (it.isFocused && !a.typing) a.type() }, placeholder = { Text(tr("Scrivi una richiesta", "Type a request")) }, enabled = !busy, singleLine = true, shape = RoundedCornerShape(28.dp), colors = fieldColors(),
            keyboardOptions = KeyboardOptions(KeyboardCapitalization.Sentences, imeAction = ImeAction.Send), keyboardActions = KeyboardActions(onSend = { go() }))
        val (icon, label) = when { busy -> Icons.Outlined.Stop to tr("Interrompi", "Stop"); t.isNotBlank() -> Icons.Outlined.ArrowUpward to tr("Invia", "Send"); listening -> Icons.Outlined.Check to tr("Ho finito di parlare", "Done speaking"); else -> Icons.Outlined.Mic to tr("Parla", "Speak") }
        FilledIconButton({ when { busy -> a.stop(); t.isNotBlank() -> go(); listening -> a.endSpeech(); else -> a.listen() } }, Modifier.size(56.dp), colors = IconButtonDefaults.filledIconButtonColors(MaterialTheme.colorScheme.primaryContainer, MaterialTheme.colorScheme.onPrimaryContainer)) { Icon(icon, label) }
    }
}

/** Il circuito dell'icona: il cerchio ascolta, il rombo ragiona, il quadrato esegue. Si accende la forma al lavoro. */
@Composable private fun Circuit(mode: AssistMode, level: Float, doing: Boolean) {
    val on = MaterialTheme.colorScheme.primary; val off = MaterialTheme.colorScheme.outlineVariant; val fill = MaterialTheme.colorScheme.primaryContainer
    val voice by animateFloatAsState(if (mode == AssistMode.LISTEN) level else 0f, spring(stiffness = Spring.StiffnessMediumLow), label = "voice")
    val turn = remember { Animatable(0f) }; val think = mode == AssistMode.THINK && !doing
    LaunchedEffect(think) { if (think) while (true) { turn.animateTo(turn.value + 90f, tween(520, easing = FastOutSlowInEasing)); delay(140) } else turn.snapTo(0f) }
    val label = when { doing -> tr("Eseguo", "Working"); think -> tr("Ragiono", "Thinking"); mode == AssistMode.LISTEN -> tr("Ascolto", "Listening"); else -> "" }
    Canvas(Modifier.size(132.dp, 40.dp).semantics { if (label.isNotEmpty()) { contentDescription = label; liveRegion = LiveRegionMode.Polite } }) {
        val y = size.height / 2; val r = 9.dp.toPx(); val x = listOf(20.dp.toPx(), size.width / 2, size.width - 20.dp.toPx()); val w = 2.dp.toPx()
        drawLine(off, Offset(x[0], y), Offset(x[2], y), w)
        val hear = mode == AssistMode.LISTEN
        if (hear) drawCircle(fill, r * (1.25f + voice * 0.95f), Offset(x[0], y), alpha = 0.45f)
        drawCircle(if (hear) on else off, r, Offset(x[0], y))
        rotate(45f + turn.value, Offset(x[1], y)) { drawRect(if (think) on else off, Offset(x[1] - r * 0.85f, y - r * 0.85f), Size(r * 1.7f, r * 1.7f)) }
        drawRoundRect(if (doing) on else off, Offset(x[2] - r, y - r), Size(r * 2, r * 2), CornerRadius(3.dp.toPx()))
    }
}
