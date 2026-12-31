package org.autodroid.app.ui

import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.input.*
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.*
import org.autodroid.app.core.*
import org.autodroid.app.engine.*

// ---- servizio AI ----

private fun aiOptions() = listOf("" to tr("Nessuno", "None"), "claude" to tr("Claude (Anthropic, a consumo)", "Claude (Anthropic, pay as you go)"), "openai" to tr("OpenAI (a consumo)", "OpenAI (pay as you go)"), "openrouter" to tr("OpenRouter (molti modelli, a consumo)", "OpenRouter (many models, pay as you go)"),
    "gemini" to "Google Gemini", "deepseek" to "DeepSeek", "mistral" to "Mistral", "groq" to "Groq", "chatgpt" to tr("Abbonamento ChatGPT (sperimentale)", "ChatGPT plan (experimental)"), "ollama" to tr("Modello sul tuo computer (Ollama)", "Model on your computer (Ollama)"),
    "custom" to tr("Avanzato: altro servizio compatibile con OpenAI", "Advanced: other OpenAI-compatible service"))
private val aiDefaults = mapOf("ai_daily" to Ai.DAILY, "ai_provider" to "") + AiProviders.all.flatMap { p -> listOfNotNull(p.keyName.takeIf { p.keyed }, p.modelName, p.urlName.ifEmpty { null }) }.associateWith { "" }

@Composable fun AiScreen() {
    val c = LocalContext.current; val scope = rememberCoroutineScope(); val s by Store.settings.collectAsStateWithLifecycle(); val login by AiSignIn.state.collectAsStateWithLifecycle()
    var busy by remember { mutableStateOf(false) }; var ok by remember { mutableStateOf<String?>(null) }; var bad by remember { mutableStateOf<String?>(null) }; var local by remember { mutableStateOf<List<String>>(emptyList()) }
    fun reset() { ok = null; bad = null; local = emptyList() }
    // La sessione ChatGPT non fa parte del modulo: la scrive solo l'accesso.
    fun full(get: (String) -> String): (String) -> String = { if (it == AiProviders.CHATGPT) s[it].orEmpty() else get(it) }
    SettingsForm(tr("Intelligenza artificiale", "Artificial intelligence"), aiDefaults, { f ->
        if ((f["ai_daily"]!!.toIntOrNull() ?: 0) !in 1..100_000) tr("Il limite giornaliero deve essere almeno 1", "The daily limit must be at least 1") else AiProviders.problem(full { f[it].orEmpty() })
    }) { get, set ->
        val p = AiProviders.of(get("ai_provider")); val id = p?.id.orEmpty()
        item { Text(tr("Usato dall'assistente vocale e dai blocchi «Chiedi all'AI» e «Agente AI». I blocchi inviano solo il testo che indichi, e solo quando la macro viene eseguita; l'assistente invia le tue richieste e ciò che gli chiedi di leggere.", "Used by the voice assistant and by the “Ask the AI” and “AI agent” blocks. Blocks only send the text you set, and only when the macro runs; the assistant sends your requests and what you ask it to read."), Modifier.padding(bottom = 16.dp), color = MaterialTheme.colorScheme.onSurfaceVariant) }
        item { Labeled(tr("Servizio", "Service")) { SelectBox(tr("Servizio", "Service"), id, aiOptions()) { set("ai_provider", it); reset() } } }
        if (id == "openrouter") item(key = "in_openrouter") { SignInBox("openrouter", login, tr("Accedi con OpenRouter", "Sign in with OpenRouter"), tr("OpenRouter crea una chiave solo per AutoDroid: nella sua pagina puoi darle un limite di spesa. In alternativa incolla una chiave qui sotto.", "OpenRouter creates a key just for AutoDroid: on its page you can give it a spending limit. Or paste a key below."), if (get(p!!.keyName).isNotBlank()) tr("Collegato. Premi «Verifica» per vedere i modelli.", "Connected. Press “Check” to see the models.") else null) { AiSignIn.start(c, "openrouter") } }
        if (id == "chatgpt") item(key = "in_chatgpt") { ChatGptBox(login, ChatGptSession.read(s[AiProviders.CHATGPT].orEmpty())) }
        if (id == "custom") {
            item { Plain("u_custom", tr("Indirizzo del servizio", "Service address"), get(p!!.urlName), "http://192.168.1.10:1234/v1", type = KeyboardType.Uri) { set(p.keyName, AiProviders.keyAfter(get(p.urlName), it, get(p.keyName))); set(p.urlName, it) } }
            item { Hint(tr("Per LM Studio, llama.cpp, vLLM e ogni servizio con le stesse API di OpenAI. Senza percorso si usa /v1. Se cambi server la chiave viene tolta, così non arriva a quello nuovo.", "For LM Studio, llama.cpp, vLLM and any service with the same API as OpenAI. Without a path, /v1 is used. If you change server the key is removed, so it never reaches the new one."))
                if (get(p!!.urlName).trim().startsWith("http://", true)) Hint(tr("Con http:// i testi viaggiano in chiaro: usalo solo in una rete di cui ti fidi.", "With http:// texts travel unencrypted: only use it on a network you trust.")); Spacer(Modifier.height(18.dp)) }
        }
        if (p?.keyed == true) {
            item(key = "k_$id") { Plain("k_$id", tr("Chiave API", "API key"), get(p.keyName), if (id == "custom") tr("Facoltativa", "Optional") else p.hint, secret = true, type = KeyboardType.Password) { set(p.keyName, it) } }
            item { val safe = tr("Resta su questo telefono e non viene mai esportata: chi può leggere i dati dell'app può però usarla, quindi imposta un limite di spesa.", "It stays on this phone and is never exported, but anyone who can read the app's data could use it, so set a spending limit.")
                Hint(when (id) { "claude" -> tr("Si crea su platform.claude.com ed è separata dall'abbonamento a Claude. ", "Create it at platform.claude.com; it is separate from a Claude subscription. ") + safe
                    "openai" -> tr("Si crea su platform.openai.com ed è separata dall'abbonamento a ChatGPT. ", "Create it at platform.openai.com; it is separate from a ChatGPT subscription. ") + safe
                    "custom" -> tr("Serve solo se il server la chiede. Resta su questo telefono e non viene mai esportata.", "Only needed if the server asks for it. It stays on this phone and is never exported."); else -> tr("Si crea su ${p.site}. ", "Create it at ${p.site}. ") + safe }); Spacer(Modifier.height(18.dp)) }
        }
        if (id == "claude") item { Labeled(tr("Modello", "Model")) {
            SelectBox(tr("Modello", "Model"), get("ai_model"), listOf("" to tr("Scegli un modello", "Choose a model")) + Ai.MODELS.map { it.first to "${it.second}, ${it.third}" }) { set("ai_model", it) }
            Hint(tr("Prezzo per milione di token, in ingresso e in uscita (dicembre 2026). Haiku basta per estrarre dati dai messaggi; Opus conserva i dati 30 giorni presso Anthropic.", "Price per million tokens, input and output (December 2026). Haiku is enough to extract data from messages; Opus requires Anthropic to keep data for 30 days."))
        } }
        if (id == "ollama") {
            item { Plain("u", tr("Indirizzo del computer", "Computer address"), get("ai_url"), "http://192.168.1.10:11434", type = KeyboardType.Uri) { set("ai_url", it) } }
            item { Hint(tr("Ollama di solito risponde solo al computer stesso: avvialo con OLLAMA_HOST=0.0.0.0:11434. Non chiede password, quindi usalo solo in una rete di cui ti fidi.", "Ollama normally answers only its own computer: start it with OLLAMA_HOST=0.0.0.0:11434. It has no password, so only use it on a network you trust.")); Spacer(Modifier.height(18.dp)) }
        }
        if (p != null && id != "claude") {
            val m = get(p.modelName)
            item(key = "m_$id") { Plain("m_$id", tr("Modello", "Model"), m, if (id == "ollama") "qwen3:8b" else "", type = KeyboardType.Uri) { set(p.modelName, it) }
                if (local.isEmpty() && id != "ollama") Hint(tr("Premi «Verifica» per scegliere dall'elenco. Per l'agente e l'assistente serve un modello che sappia usare strumenti.", "Press “Check” to choose from the list. The agent and the assistant need a model that can use tools.")) }
            if (local.isNotEmpty()) item {
                // L'elenco può avere centinaia di voci: ciò che si scrive nel campo le filtra.
                val l = if (m.isBlank() || m in local) local.sortedByDescending { it == m } else local.filter { m.trim().lowercase() in it.lowercase() }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) { l.take(20).forEach { n -> FilterChip(m == n, { set(p.modelName, n) }, { Text(n) }) } }
                if (l.size > 20) Hint(tr("Altri ${l.size - 20}: scrivi una parte del nome per trovarli.", "${l.size - 20} more: type part of the name to find them.")) }
            item { Spacer(Modifier.height(16.dp)) }
        }
        if (p != null) {
            item { Plain("d", tr("Richieste massime al giorno", "Maximum requests per day"), get("ai_daily"), type = KeyboardType.Number) { set("ai_daily", it.filter { c -> c.isDigit() }.take(6)) }
                Hint(tr("Protegge da una macro che si ripete per errore. Oggi: ", "Protects you from a macro that repeats by mistake. Today: ") + remember(s) { Ai.used() }); Spacer(Modifier.height(18.dp)) }
            item {
                val miss = AiProviders.problem(full(get), false)
                OutlinedButton({
                    val x = Ai.config(false, full(get)) ?: return@OutlinedButton; busy = true; ok = null; bad = null
                    scope.launch {
                        try {
                            val l = Ai.guarded { AiChat.models(x) { Kit.io { HttpClient.send(it) } } }; if (id != "claude") local = l
                            if (l.isEmpty()) bad = tr("Il server risponde ma non elenca modelli: controlla l'indirizzo e scrivi tu il nome del modello", "The server answers but lists no models: check the address and type the model name yourself")
                            else if (x.model.isEmpty() || x.model in l || id == "ollama" && "${x.model}:latest" in l) ok = tr("Collegamento riuscito", "Connection successful") + if (x.model.isEmpty()) tr(". Ora scegli il modello.", ". Now choose the model.") else "" else bad = tr("Il servizio risponde, ma questo modello non è nell'elenco", "The service answers, but this model is not in its list") + ": ${x.model}"
                        } catch (e: CancellationException) { throw e } catch (e: Exception) { bad = e.message ?: e.toString() }
                        busy = false
                    }
                }, enabled = !busy && miss == null) { if (busy) { CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp); Spacer(Modifier.width(8.dp)) }; Text(tr("Verifica (gratis)", "Check (free)")) }
                miss?.let { Hint(it) }; ok?.let { Hint(it) }; bad?.let { Hint(it, true) }
            }
        }
    }
}

/** Accesso con il browser: pulsante, attesa ed esito. */
@Composable private fun SignInBox(provider: String, login: SignIn?, label: String, about: String, done: String?, start: () -> Unit) {
    val x = login?.takeIf { it.provider == provider }; var url by remember { mutableStateOf("") }; var wrong by remember { mutableStateOf(false) }
    Column(Modifier.padding(bottom = 18.dp)) {
        when (x?.step) {
            "wait" -> {
                Text(tr("Completa l'accesso nel browser, poi torna qui.", "Complete the sign-in in the browser, then come back here."), Modifier.padding(bottom = 12.dp))
                Plain("paste_$provider", tr("Il browser mostra un errore? Ricarica la pagina, oppure copia qui il suo indirizzo", "Does the browser show an error? Reload the page, or copy its address here"), url, "http://…", type = KeyboardType.Uri) { url = it; wrong = false }
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) { Button({ wrong = !AiSignIn.paste(url) }, enabled = url.isNotBlank()) { Text(tr("Continua", "Continue")) }; TextButton({ AiSignIn.cancel() }) { Text(tr("Annulla", "Cancel")) } }
                if (wrong) Hint(tr("Non è l'indirizzo di questo accesso", "This is not the address of this sign-in"), true)
            }
            "busy" -> Row(verticalAlignment = Alignment.CenterVertically) { CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp); Text(tr("Completo l'accesso…", "Completing the sign-in…"), Modifier.padding(start = 12.dp)) }
            else -> { Text(about, Modifier.padding(bottom = 12.dp)); Button(start) { Text(label) }; if (x?.step == "error") Hint(x.msg, true) else done?.let { Hint(it) } }
        }
    }
}

/** Uso del piano ChatGPT, secondo le regole di OpenAI per le app open source. */
@Composable private fun ChatGptBox(login: SignIn?, a: ChatGptSession) {
    val c = LocalContext.current; val say = LocalSay.current; val scope = rememberCoroutineScope(); val welcome by Store.settings.collectAsStateWithLifecycle()
    fun usage() { c.open(Intent(Intent.ACTION_VIEW, Uri.parse("https://chatgpt.com/settings/usage"))) }
    Panel(Modifier.padding(bottom = 16.dp), color = MaterialTheme.colorScheme.tertiaryContainer) { Column(Modifier.padding(16.dp)) {
        Text(tr("Sperimentale", "Experimental"), style = MaterialTheme.typography.titleSmall)
        Text(tr("Non è ancora stato provato su un telefono vero. In alternativa usa OpenAI con una chiave API.", "It has not been tried on a real phone yet. The alternative is OpenAI with an API key."), style = MaterialTheme.typography.bodyMedium)
    } }
    if (a.usable && login?.takeIf { it.provider == "chatgpt" }?.step !in setOf("wait", "busy")) Column(Modifier.padding(bottom = 18.dp)) {
        Text(tr("Stai usando il tuo piano ChatGPT", "Using ChatGPT plan") + if (a.email.isEmpty()) "" else ": ${a.email}")
        Row { TextButton(::usage, contentPadding = PaddingValues(end = 12.dp)) { Text(tr("Gestisci l'utilizzo", "Manage usage")) }
            TextButton({ scope.launch { val sure = withContext(Dispatchers.IO) { AiSignIn.signOut() }; say(if (sure) tr("Accesso chiuso", "Signed out") else tr("Uscita fatta sul telefono, ma OpenAI non l'ha confermata: puoi scollegare AutoDroid nelle impostazioni di ChatGPT", "Signed out on the phone, but OpenAI did not confirm it: you can disconnect AutoDroid in ChatGPT's settings")) } }) { Text(tr("Esci", "Sign out")) } }
    } else {
        SignInBox("chatgpt", login, tr("Continua con ChatGPT", "Continue with ChatGPT"), if (a.signed) tr("L'accesso c'è, ma manca il permesso di usare il piano.", "You are signed in, but permission to use the plan is missing.") else tr("Le richieste AI usano ciò che è incluso nel tuo piano ChatGPT, entro il limite che scegli nelle sue impostazioni. AutoDroid non vede le tue conversazioni.", "AI requests use what is included in your ChatGPT plan, within the limit you choose in its settings. AutoDroid cannot see your conversations."), null) { AiSignIn.start(c, "chatgpt", ask = a.signed) }
        if (!a.signed && a.sub.isNotEmpty() && login?.step !in setOf("wait", "busy")) TextButton({ AiSignIn.start(c, "chatgpt", other = true) }) { Text(tr("Usa un altro account", "Use another account")) }
    }
    if (a.usable && welcome["ai_chatgpt_welcome"] != "true") AlertDialog({ Store.setSetting("ai_chatgpt_welcome", "true") }, title = { Text(tr("Stai usando il tuo piano ChatGPT", "You're using your ChatGPT plan")) },
        text = { Text(tr("Le richieste AI di AutoDroid useranno il tuo piano ChatGPT. Puoi controllare e limitare l'utilizzo nelle impostazioni di ChatGPT.", "AutoDroid's AI requests will use your ChatGPT plan. You can check and limit usage in ChatGPT's settings.")) },
        confirmButton = { Button({ Store.setSetting("ai_chatgpt_welcome", "true") }) { Text(tr("Ho capito", "Got it")) } })
}

// ---- dati da ottenere ----

@Composable fun FieldsEditor(key: String, v: String, onChange: (String) -> Unit) {
    // Una riga appena aggiunta non ha ancora un nome: resta qui finché il testo salvato non cambia da fuori.
    var rows by remember(key) { mutableStateOf(AiSpec.parse(v)) }; LaunchedEffect(v) { if (AiSpec.format(rows.filter { it.name.isNotEmpty() }) != v) rows = AiSpec.parse(v) }
    fun put(l: List<AiField>) { rows = l; onChange(AiSpec.format(l.filter { it.name.isNotEmpty() })) }
    if (rows.isEmpty()) Hint(tr("Senza dati elencati l'AI risponde con un testo libero.", "With no data listed the AI replies with free text."))
    rows.forEachIndexed { i, f ->
        fun set(n: AiField) = put(rows.mapIndexed { j, x -> if (j == i) n else x })
        Panel(Modifier.padding(bottom = 8.dp)) { Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                OutlinedTextField(f.name, { t -> set(f.copy(name = t.trim().replace(Regex("[^A-Za-z0-9_]"), "_").take(64))) }, Modifier.weight(1f), label = { Text(tr("Nome", "Name")) }, singleLine = true, isError = f.name.isNotEmpty() && (!f.valid || rows.count { it.name == f.name } > 1), keyboardOptions = KeyboardOptions(autoCorrectEnabled = false), colors = fieldColors())
                Act(Icons.Outlined.Close, tr("Togli «${f.name}»", "Remove “${f.name}”")) { put(rows.filterIndexed { j, _ -> j != i }) }
            }
            SelectBox(tr("Tipo di dato", "Data type"), f.type, AiSpec.types) { set(f.copy(type = it)) }
            OutlinedTextField(f.desc, { set(f.copy(desc = it.replace('\n', ' '))) }, Modifier.fillMaxWidth(), label = { Text(if (f.type == "choice") tr("Valori ammessi, separati da virgole", "Allowed values, separated by commas") else tr("Che cosa deve contenere", "What it should contain")) }, maxLines = 4, colors = fieldColors())
        } }
    }
    TextButton({ rows = rows + AiField("") }, Modifier.heightIn(min = 48.dp), enabled = rows.none { it.name.isEmpty() }) { Icon(Icons.Outlined.Add, null); Spacer(Modifier.width(8.dp)); Text(tr("Aggiungi dato", "Add data")) }
}

// ---- esecuzioni ----

@Composable private fun stateOf(s: String): Triple<androidx.compose.ui.graphics.vector.ImageVector, Color, String> = when (s) {
    "ok" -> Triple(Icons.Outlined.CheckCircle, LocalPalette.current.ok, tr("Riuscita", "Succeeded")); "error" -> Triple(Icons.Outlined.ErrorOutline, MaterialTheme.colorScheme.error, tr("Con errori", "With errors"))
    "run" -> Triple(Icons.Outlined.Pending, MaterialTheme.colorScheme.primary, tr("In corso", "Running")); "skip" -> Triple(Icons.Outlined.RemoveCircleOutline, MaterialTheme.colorScheme.onSurfaceVariant, tr("Saltata", "Skipped"))
    "cancel" -> Triple(Icons.Outlined.Cancel, LocalPalette.current.warn, tr("Interrotta", "Cancelled")); else -> Triple(Icons.Outlined.StopCircle, MaterialTheme.colorScheme.onSurfaceVariant, tr("Terminata prima della fine", "Ended early"))
}
/** Un'esecuzione tagliata dalla chiusura dell'app non ha una durata nota. */
private fun RunRec.time() = if (state == "run" || state == "cancel" && ms == 0L) "" else took(ms)
/** I valori scelti da un elenco si mostrano come nell'editor, non con il loro codice. */
private fun readable(d: Def?, m: Map<String, String>) = m.mapValues { (k, v) -> d?.field(k)?.takeIf { it.options.isNotEmpty() }?.optLabel(v) ?: v }
/** Solo i dati che il trigger mette a disposizione della macro: il resto serve al funzionamento interno. */
private fun given(r: RunRec): Map<String, String> {
    val g = Registry.get(Kind.TRIGGER, r.event)?.gives?.map { it.substringBefore('|') } ?: return r.vars - setOf("trigger_id", "trigger_that_fired")
    return r.vars.filterKeys { k -> g.any { if (it.endsWith("*")) k.startsWith(it.dropLast(1)) else k == it } }
}
private fun took(ms: Long) = when { ms < 1000 -> "$ms ms"; ms < 60_000 -> "%.1f s".format(ms / 1000.0); ms < 3_600_000 -> "${ms / 60_000} min"; else -> "${ms / 3_600_000} h ${ms / 60_000 % 60} min" }

@Composable fun RunLine(r: RunRec, showName: Boolean) {
    val nav = LocalNav.current; val (icon, col, label) = stateOf(r.state)
    Row(Modifier.fillMaxWidth().clip(MaterialTheme.shapes.small).clickable { nav.push(Route.Run(r.id)) }.heightIn(min = 60.dp).padding(horizontal = 4.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Icon(icon, label, tint = col)
        Column(Modifier.weight(1f).padding(start = 14.dp)) {
            Text(if (showName) r.name.ifBlank { tr("Macro senza nome", "Unnamed macro") } else r.why, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text((if (showName) r.why + "  " else "") + Store.fmt(r.t) + r.time().let { if (it.isEmpty()) "" else "  $it" }, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        Icon(Icons.Outlined.ChevronRight, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
    }
    Divide()
}

/** [macro] vuoto = tutte. */
@Composable fun RunsScreen(macro: String) {
    val nav = LocalNav.current; val all by Runs.list.collectAsStateWithLifecycle(); val s by Store.settings.collectAsStateWithLifecycle(); var ask by rememberSaveable { mutableStateOf(false) }
    val l = remember(all, macro) { all.filter { macro.isEmpty() || it.macro == macro } }
    Page(tr("Esecuzioni", "Runs"), { nav.pop() }, subtitle = Store.macro(macro)?.name, actions = { if (macro.isEmpty()) Act(Icons.Outlined.DeleteSweep, tr("Elimina lo storico", "Delete the history"), enabled = l.isNotEmpty()) { ask = true } }) { pad ->
        PageList(pad) {
            if (macro.isEmpty()) item { Panel(Modifier.padding(bottom = 12.dp)) { SwitchLine(tr("Conserva i dati delle esecuzioni", "Keep run data"), tr("Resta solo sul telefono, ma può contenere messaggi e altri dati personali letti dalle macro. Si conservano le ultime 10 esecuzioni di ogni macro.", "Stays on the phone only, but may contain messages and other personal data read by macros. The last 10 runs of each macro are kept."), s["runs_on"] != "false") { Store.setSetting("runs_on", it.toString()) } } }
            if (l.isEmpty()) item { Empty(tr("Nessuna esecuzione", "No runs"), tr("Quando la macro parte, qui vedi che cosa ha ricevuto e prodotto ogni blocco.", "When the macro runs, you see here what each block received and produced."), Icons.Outlined.History) }
            items(l.size, { l[it].id }) { RunLine(l[it], macro.isEmpty()) }
        }
    }
    if (ask) Confirm(tr("Eliminare lo storico?", "Delete the history?"), tr("I dati di ${l.size} esecuzioni verranno eliminati.", "Data from ${l.size} runs will be deleted."), tr("Elimina", "Delete"), true, onDismiss = { ask = false }) { Runs.clear() }
}

@Composable fun RunScreen(id: String) {
    val nav = LocalNav.current; val say = LocalSay.current; val all by Runs.list.collectAsStateWithLifecycle(); val keep = remember { arrayOfNulls<RunRec>(1) }; all.firstOrNull { it.id == id }?.let { keep[0] = it }
    val r = keep[0] ?: run { LaunchedEffect(Unit) { nav.pop() }; return }; val macros by Store.macros.collectAsStateWithLifecycle(); val m = macros.firstOrNull { it.id == r.macro }; var ask by rememberSaveable { mutableStateOf(false) }
    Page(r.name.ifBlank { tr("Esecuzione", "Run") }, { nav.pop() }, subtitle = Store.fmt(r.t), actions = {
        if (m != null) Act(Icons.Outlined.Replay, tr("Ripeti con gli stessi dati", "Run again with the same data")) { ask = true }
    }) { pad ->
        PageList(pad) {
            item { val (icon, col, label) = stateOf(r.state); Row(Modifier.padding(bottom = 12.dp), verticalAlignment = Alignment.CenterVertically) { Icon(icon, null, tint = col); Text(label + r.time().let { if (it.isEmpty()) "" else ", $it" }, Modifier.padding(start = 10.dp), style = MaterialTheme.typography.titleMedium) } }
            item { StepCard(LocalPalette.current.of(Kind.TRIGGER).color, r.why, tr("Trigger", "Trigger"), null, "", emptyMap(), given(r), 0, true) { it } }
            items(r.steps.size, { it }) { i -> val x = r.steps[i]; val d = Registry.get(Kind.ACTION, x.type)
                StepCard(LocalPalette.current.of(Kind.ACTION).color, x.label, if (x.state == "run") tr("in corso", "running") else took(x.ms), x.state, x.msg, readable(d, x.input), x.output, x.depth, x.state == "error" || x.type.startsWith("ai_")) { k -> d?.field(k)?.label ?: k } }
            if (r.more > 0) item { Hint(tr("Altri ${r.more} blocchi eseguiti non sono mostrati.", "${r.more} more executed blocks are not shown.")) }
        }
    }
    if (ask && m != null) Confirm(tr("Ripetere l'esecuzione?", "Run again?"), tr("«${m.name}» verrà eseguita davvero, con i dati di questo trigger e i blocchi come sono adesso.", "“${m.name}” will really run, with this trigger's data and the blocks as they are now."), tr("Esegui", "Run"), onDismiss = { ask = false }) {
        if (Engine.start(m, Scope(m, Event(r.event, r.vars)), tr("Ripetuta: ", "Run again: ") + r.why.substringAfterLast(": ")) != null) { say(tr("Avviata", "Started")); nav.replace(Route.Runs(m.id)) } else say(tr("Non avviata: controlla il registro", "Not started: check the log"))
    }
}

@Composable private fun StepCard(tone: Color, title: String, detail: String, state: String?, msg: String, input: Map<String, String>, output: Map<String, String>, depth: Int, start: Boolean, label: (String) -> String) {
    var open by rememberSaveable { mutableStateOf(start) }; val has = input.values.any { it.isNotEmpty() } || output.isNotEmpty()
    Panel(Modifier.padding(start = (minOf(depth, 5) * 16).dp, bottom = 8.dp), onClick = if (has) ({ open = !open }) else null) { Column(Modifier.fillMaxWidth().padding(14.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (state == null) Icon(Icons.Outlined.Bolt, null, Modifier.size(22.dp), tint = tone) else stateOf(state).let { (i, c, l) -> Icon(i, l, Modifier.size(22.dp), tint = c) }
            Column(Modifier.weight(1f).padding(start = 12.dp)) { Text(title, style = MaterialTheme.typography.titleSmall); Text(detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
            if (has) Icon(if (open) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore, if (open) tr("Nascondi i dati", "Hide data") else tr("Mostra i dati", "Show data"))
        }
        if (msg.isNotEmpty()) Text(msg, Modifier.padding(top = 6.dp), style = MaterialTheme.typography.bodyMedium, color = if (state == "error") MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
        if (open) { DataTable(tr("Ricevuto", "Received"), input, label); DataTable(if (state == null) tr("Dati del trigger", "Trigger data") else tr("Prodotto", "Produced"), output) { it } }
    } }
}

/** I dizionari, come la risposta dell'AI, si mostrano una voce per riga. */
@Composable fun DataTable(title: String, data: Map<String, String>, label: (String) -> String) {
    val copy = rememberCopy()
    val rows = remember(data) { data.filterValues { it.isNotEmpty() }.flatMap { (k, v) -> val m = if (v.startsWith("{")) parseValue(v) as? Map<*, *> else null; if (m == null) listOf(Triple(k, null as String?, v)) else m.map { Triple(k, it.key.toString() as String?, it.value.show().ifEmpty { "—" }) } } }; if (rows.isEmpty()) return
    Text(title, Modifier.padding(top = 12.dp, bottom = 4.dp), style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
    remember(data) { data.values.firstNotNullOfOrNull { Geo.find(parseValue(it)) } }?.let { (la, lo) -> MapMenu(la, lo, tr("Apri nella mappa", "Open in maps")) }
    rows.forEach { (k, sub, v) -> Column(Modifier.fillMaxWidth().clip(MaterialTheme.shapes.extraSmall).clickable(onClickLabel = tr("Copia", "Copy")) { copy(v) }.padding(vertical = 4.dp)) {
        Text(label(k) + if (sub == null) "" else "[$sub]", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant); Text(v, maxLines = 12, overflow = TextOverflow.Ellipsis) } }
}

/** Dentro un blocco: che cosa ha ricevuto e prodotto l'ultima volta. */
@Composable fun LastData(macro: String, n: Node, def: Def?) {
    val all by Runs.list.collectAsStateWithLifecycle(); val x = remember(all, macro, n.id) { Runs.lastStep(macro, n.id) } ?: return; val (icon, col, label) = stateOf(x.state)
    Panel(Modifier.padding(top = 16.dp)) { Column(Modifier.fillMaxWidth().padding(16.dp)) {
        Text(tr("Ultima esecuzione", "Last run"), Modifier.semantics { heading() }, style = MaterialTheme.typography.titleMedium)
        Row(Modifier.padding(top = 4.dp), verticalAlignment = Alignment.CenterVertically) { Icon(icon, null, Modifier.size(18.dp), tint = col); Text("$label, ${Store.fmt(x.t)}", Modifier.padding(start = 8.dp), style = MaterialTheme.typography.bodySmall) }
        if (x.msg.isNotEmpty()) Text(x.msg, Modifier.padding(top = 6.dp), color = if (x.state == "error") MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
        DataTable(tr("Ricevuto", "Received"), readable(def, x.input)) { def?.field(it)?.label ?: it }; DataTable(tr("Prodotto", "Produced"), x.output) { it }
    } }
}
