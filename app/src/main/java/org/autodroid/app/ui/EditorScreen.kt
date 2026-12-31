package org.autodroid.app.ui

import androidx.compose.animation.*
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Undo
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.input.*
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import org.autodroid.app.core.*
import org.autodroid.app.engine.*

private val setSaver = listSaver<Set<String>, String>({ it.toList() }, { it.toSet() })
private val RunMode.label get() = when (this) { RunMode.PARALLEL -> tr("Avvia un'altra copia in parallelo", "Run another copy in parallel"); RunMode.SKIP -> tr("Ignora il nuovo avvio", "Ignore the new run"); RunMode.RESTART -> tr("Interrompi e ricomincia", "Stop and restart"); RunMode.QUEUE -> tr("Mettila in coda", "Queue it") }

@Composable fun EditorScreen() {
    val nav = LocalNav.current; val say = LocalSay.current; val d by Drafts.current.collectAsStateWithLifecycle(); val undo by Drafts.canUndo.collectAsStateWithLifecycle(); val share = rememberExporter()
    val shown = remember { arrayOf(d) }; d?.let { shown[0] = it } // durante l'uscita animata la bozza è già chiusa
    val top = LocalIsTop.current
    LaunchedEffect(d == null, top) { if (d == null && top) nav.home() }
    val draft = shown[0] ?: return; val m = draft.macro
    fun save() { val new = draft.isNew; Drafts.save()?.let { say(if (new) tr("Macro creata", "Macro created") else tr("Macro salvata", "Macro saved")) }; nav.home() }
    val back = unsavedGuard(d?.dirty == true, ::save) { Drafts.close(); nav.home() }
    var folded by rememberSaveable(stateSaver = setSaver) { mutableStateOf(emptySet()) }
    val tg = remember(m.triggers) { flatten(m.triggers, Kind.TRIGGER, ListRef(null, Slot.TRIGGERS)) }; val ac = remember(m.actions, folded) { flatten(m.actions, Kind.ACTION, ListRef(null, Slot.ACTIONS), folded) }; val co = remember(m.constraints, folded) { flatten(m.constraints, Kind.CONSTRAINT, ListRef(null, Slot.CONSTRAINTS), folded) }
    val needs = remember(m) { m.needs() }; val ops = rememberTreeOps(needs, { folded = if (it in folded) folded - it else folded + it }) { folded = folded - it }
    Page(if (draft.isNew) tr("Nuova macro", "New macro") else tr("Modifica macro", "Edit macro"), back, actions = {
        Act(Icons.AutoMirrored.Outlined.Undo, tr("Annulla l'ultima modifica", "Undo last change"), enabled = undo) { Drafts.undo() }
        Button(::save, enabled = draft.dirty || draft.isNew) { Text(tr("Salva", "Save")) }
        OverflowMenu(tr("Altre opzioni", "More options")) { listOf(
            MenuEntry(tr("Esegui ora", "Run now"), Icons.Outlined.PlayArrow, enabled = m.actions.isNotEmpty()) { runNow(m.copy(name = m.name.ifBlank { tr("Macro senza nome", "Unnamed macro") }), say) },
            MenuEntry(tr("Esecuzioni e dati", "Runs and data"), Icons.Outlined.History) { nav.push(Route.Runs(m.id)) },
            MenuEntry(tr("Condividi", "Share"), Icons.Outlined.Share) { share(listOf(m), emptyMap(), false) },
        ) + if (draft.isNew) emptyList() else listOf(MenuEntry(tr("Elimina macro", "Delete macro"), Icons.Outlined.Delete, danger = true) { val old = Store.macro(m.id); Engine.cancel(m.id); Store.delete(m.id); Drafts.close(); nav.home(); if (old != null) say(tr("«${old.name}» eliminata", "“${old.name}” deleted"), tr("Annulla", "Undo")) { Store.put(old) } }) }
    }) { pad ->
        TreeColumn(pad, m, tg + ac + co) {
            item("details") { Details(m, draft.isNew) }
            item("needs") { MissingNeeds(needs, Modifier.padding(top = 12.dp), tr("Accessi da concedere", "Access to grant")) }
            section(Kind.TRIGGER, m.triggers.size, tr("Basta che ne scatti uno", "Any one of them starts the macro"))
            treeRows(tg, ops) { tr("Aggiungi trigger", "Add trigger") }
            section(Kind.ACTION, m.actions.size, tr("Eseguite dall'alto in basso", "Run from top to bottom"))
            treeRows(ac, ops) { r -> if (r.kind == Kind.TRIGGER) tr("Aggiungi trigger da attendere", "Add trigger to wait for") else if (r.ref.parent != null && m.locate(r.ref.parent)?.node?.type == "ai_agent") tr("Aggiungi strumento per l'agente", "Add tool for the agent") else if (r.ref.slot == Slot.ELSE) tr("Aggiungi azione alternativa", "Add alternative action") else if (r.ref.parent != null) tr("Aggiungi azione qui dentro", "Add action inside") else tr("Aggiungi azione", "Add action") }
            section(Kind.CONSTRAINT, m.constraints.size, tr("Devono valere tutti", "All of them must hold"))
            treeRows(co, ops) { r -> if (r.ref.parent != null) tr("Aggiungi vincolo al gruppo", "Add constraint to group") else tr("Aggiungi vincolo", "Add constraint") }
            item("locals") { Locals(m) }
        }
    }
}

private fun LazyListScope.section(k: Kind, n: Int, hint: String) = item("s:$k") {
    val t = LocalPalette.current.of(k)
    Row(Modifier.fillMaxWidth().padding(top = 28.dp, bottom = 6.dp).semantics(mergeDescendants = true) { heading() }, verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.width(40.dp), Alignment.Center) { Surface(Modifier.size(if (k == Kind.CONSTRAINT) 18.dp else 16.dp), shape = k.shape.let { if (k == Kind.ACTION) MaterialTheme.shapes.extraSmall else it }, color = t.color) {} }
        Column(Modifier.padding(start = 12.dp)) { Text(k.title, style = MaterialTheme.typography.titleLarge, color = t.color); if (n > 1 || n == 1 && k == Kind.CONSTRAINT) Text(hint, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
    }
}

@Composable private fun Details(m: Macro, isNew: Boolean) {
    var open by rememberSaveable { mutableStateOf(false) }; val macros by Store.macros.collectAsStateWithLifecycle()
    val cats = remember(macros) { macros.map { it.category.trim() }.filter { it.isNotEmpty() }.distinct().sorted() }
    Column {
        Plain(m.id + "name", tr("Nome", "Name"), m.name, tr("Se lo lasci vuoto lo compone l'app", "Leave empty and the app will name it")) { v -> Drafts.update("name") { it.copy(name = v) } }
        Row(Modifier.fillMaxWidth().clip(MaterialTheme.shapes.small).clickable { open = !open }.heightIn(min = 48.dp).padding(horizontal = 4.dp).semantics { stateDescription = if (open) tr("espansi", "expanded") else tr("compressi", "collapsed") }, verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) { Text(tr("Categoria, descrizione e riavvio", "Category, description and rerun"), style = MaterialTheme.typography.titleSmall); if (!open) listOf(m.category, m.description).filter { it.isNotBlank() }.takeIf { it.isNotEmpty() }?.let { Text(it.joinToString(". "), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis) } }
            Icon(if (open) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore, null)
        }
        AnimatedVisibility(open) { Column(Modifier.padding(top = 8.dp)) {
            Plain(m.id + "cat", tr("Categoria", "Category"), m.category, tr("Per esempio Casa, Lavoro, Auto", "For example Home, Work, Car")) { v -> Drafts.update("cat") { it.copy(category = v) } }
            if (cats.any { it != m.category }) FlowRow(Modifier.padding(bottom = 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) { cats.filter { it != m.category }.take(8).forEach { c -> SuggestionChip({ Drafts.update { it.copy(category = c) } }, { Text(c) }) } }
            Plain(m.id + "desc", tr("Descrizione", "Description"), m.description, "", lines = 2) { v -> Drafts.update("desc") { it.copy(description = v) } }
            Labeled(tr("Se riparte mentre è già in esecuzione", "If it starts again while running")) { SelectBox(tr("Se riparte mentre è già in esecuzione", "If it starts again while running"), m.mode.name, RunMode.entries.map { it.name to it.label }) { v -> Drafts.update { it.copy(mode = RunMode.valueOf(v)) } } }
        } }
    }
}

/** Campo di testo semplice, senza valori magici. */
@Composable fun Plain(key: String, label: String, value: String, hint: String = "", lines: Int = 1, secret: Boolean = false, type: KeyboardType = KeyboardType.Text, onChange: (String) -> Unit) = Labeled(label) {
    var s by rememberSaveable(key) { mutableStateOf(value) }; var focused by remember { mutableStateOf(false) }; var peek by remember { mutableStateOf(false) }
    LaunchedEffect(value, focused) { if (!focused && s != value) s = value }
    OutlinedTextField(s, { s = it; onChange(it) }, Modifier.fillMaxWidth().focusWatch { focused = it }.semantics { contentDescription = label }, placeholder = { if (hint.isNotEmpty()) Text(hint) }, singleLine = lines == 1, minLines = lines, maxLines = if (lines == 1) 1 else 8,
        visualTransformation = if (secret && !peek) PasswordVisualTransformation() else VisualTransformation.None, keyboardOptions = KeyboardOptions(capitalization = if (type == KeyboardType.Text) KeyboardCapitalization.Sentences else KeyboardCapitalization.None, keyboardType = type, autoCorrectEnabled = type == KeyboardType.Text),
        trailingIcon = if (secret) ({ Act(if (peek) Icons.Outlined.VisibilityOff else Icons.Outlined.Visibility, if (peek) tr("Nascondi", "Hide") else tr("Mostra", "Show")) { peek = !peek } }) else null, colors = fieldColors())
}

@Composable private fun Locals(m: Macro) {
    var edit by rememberSaveable { mutableStateOf<String?>(null) }; val globals by Store.globals.collectAsStateWithLifecycle(); val say = LocalSay.current
    Column(Modifier.padding(top = 28.dp)) {
        Text(tr("Variabili locali", "Local variables"), Modifier.semantics { heading() }, style = MaterialTheme.typography.titleLarge)
        Text(tr("Esistono solo in questa macro e ripartono dal valore iniziale a ogni avvio.", "They exist only in this macro and restart from their initial value on every run."), Modifier.padding(bottom = 8.dp), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        m.locals.entries.sortedBy { it.key }.forEach { (k, v) -> VarLine(k, v, { edit = k }) { Drafts.update { it.copy(locals = it.locals - k) }; say(tr("Variabile eliminata", "Variable deleted"), tr("Annulla", "Undo")) { Drafts.update { it.copy(locals = it.locals + (k to v)) } } } }
        TextButton({ edit = "" }, Modifier.heightIn(min = 48.dp)) { Icon(Icons.Outlined.Add, null); Spacer(Modifier.width(8.dp)); Text(tr("Aggiungi variabile locale", "Add local variable")) }
    }
    edit?.let { k -> VarDialog(k.ifEmpty { null }, m.locals[k], m.locals.keys, globals.keys, null, { edit = null }) { n, v, _ -> Drafts.update { it.copy(locals = it.locals + (n to v.toJson())) }; edit = null } }
}

// ---- selettore ----

/** Ricerca nelle due lingue: vince chi inizia con il testo cercato, poi chi lo contiene. */
fun searchDefs(defs: List<Def>, q: String): List<Def> {
    val w = fold(q).split(" ").filter { it.isNotEmpty() }; if (w.isEmpty()) return defs
    return defs.mapNotNull { d ->
        val name = fold(d.it + " " + d.en); val all = name + " " + fold(d.cat.it + " " + d.cat.en + " " + d.type + " " + d.fields.joinToString(" ") { it.it + " " + it.en + " " + it.options.joinToString(" ") { o -> o.second + " " + o.third } })
        if (w.any { it !in all }) null else d to when { w.all { x -> name.split(" ").any { it.startsWith(x) } } -> 0; w.all { it in name } -> 1; else -> 2 }
    }.sortedBy { it.second }.map { it.first }
}
private fun fold(s: String) = java.text.Normalizer.normalize(s.lowercase(), java.text.Normalizer.Form.NFD).replace(Regex("\\p{M}+"), "").replace('_', ' ')

@Composable fun PickerScreen(ref: ListRef, index: Int) {
    val nav = LocalNav.current; val d by Drafts.current.collectAsStateWithLifecycle(); val m = d?.macro
    val kind = remember { m?.kindOf(ref) } ?: run { LaunchedEffect(Unit) { nav.pop() }; return }
    var q by rememberSaveable { mutableStateOf("") }; var cat by rememberSaveable { mutableStateOf<Cat?>(null) }; val tone = LocalPalette.current.of(kind)
    val all = remember { Registry.all(kind) }; val cats = remember { all.map { it.cat }.distinct().sorted() }; val list = remember(q, cat) { searchDefs(all.filter { cat == null || it.cat == cat }, q) }
    val missing = rememberMissing(remember { all.flatMap { it.needs }.toSet() }).toSet()
    fun choose(x: Def) { val n = x.fresh(); Drafts.update { it.insert(ref, index, listOf(n)) }; if (x.fields.isNotEmpty() || x.needs.any { it in missing } || kind == Kind.ACTION && x.type in CONDITIONAL) nav.replace(Route.Block(n.id)) else nav.pop() }
    Page(when (kind) { Kind.TRIGGER -> tr("Aggiungi trigger", "Add trigger"); Kind.ACTION -> tr("Aggiungi azione", "Add action"); Kind.CONSTRAINT -> tr("Aggiungi vincolo", "Add constraint") }, { nav.pop() }) { pad ->
        PageList(pad) {
            item("q") { SearchBox(q, tr("Cerca tra ${all.size} voci", "Search ${all.size} entries")) { q = it } }
            item("cats") { LazyRow(Modifier.padding(vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) { items(cats) { c -> FilterChip(c == cat, { cat = if (c == cat) null else c }, { Text(c.label, Modifier.padding(vertical = 8.dp)) }, leadingIcon = { Icon(c.icon, null, Modifier.size(18.dp)) }) } } }
            if (list.isEmpty()) item { Empty(tr("Nessun risultato", "No results"), if (cat != null) tr("Prova a cercare in tutte le categorie.", "Try searching all categories.") else tr("Prova con un'altra parola, anche in inglese.", "Try another word, in Italian too."), Icons.Outlined.SearchOff) { if (cat != null) OutlinedButton({ cat = null }) { Text(tr("Tutte le categorie", "All categories")) } } }
            val groups = if (q.isBlank()) list.groupBy { it.cat }.toSortedMap() else mapOf(null to list)
            for ((c, defs) in groups) {
                if (c != null) item("h:$c") { Heading(c.label) }
                items(defs, { it.type }) { x ->
                    Row(Modifier.fillMaxWidth().clip(MaterialTheme.shapes.medium).clickable(role = Role.Button) { choose(x) }.heightIn(min = 60.dp).padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                        Box(Modifier.width(40.dp), Alignment.Center) { KindBadge(kind, x.cat.icon) }
                        Column(Modifier.weight(1f).padding(start = 14.dp)) {
                            Text(x.label, style = MaterialTheme.typography.bodyLarge)
                            if (x.needs.isNotEmpty()) x.needs.filter { it in missing }.let { miss -> Text(if (miss.isEmpty()) tr("Accessi già concessi", "Access already granted") else tr("Richiede: ", "Requires: ") + miss.joinToString(", ") { Needs.title(it) }, style = MaterialTheme.typography.bodySmall, color = if (miss.isEmpty()) MaterialTheme.colorScheme.onSurfaceVariant else LocalPalette.current.warn) }
                        }
                        Icon(Icons.Outlined.Add, null, Modifier.padding(horizontal = 12.dp), tint = tone.color)
                    }
                }
            }
        }
    }
}

// ---- configurazione di un blocco ----

@Composable fun BlockScreen(id: String) {
    val nav = LocalNav.current; val d by Drafts.current.collectAsStateWithLifecycle()
    // Durante l'uscita animata il blocco può non esistere più: si continua a mostrare l'ultima versione.
    val keep = remember { arrayOfNulls<Pair<Macro, Spot>>(1) }; remember(d) { d?.macro?.let { m -> m.locate(id)?.let { keep[0] = m to it } } }
    val top = LocalIsTop.current; val gone = d?.macro?.locate(id) == null
    LaunchedEffect(gone, top) { if (gone && top) nav.pop() }
    val (m, spot) = keep[0] ?: return; val n = spot.node; val kind = spot.kind; val def = Registry.get(kind, n.type); val say = LocalSay.current
    var folded by rememberSaveable(stateSaver = setSaver) { mutableStateOf(emptySet()) }
    val conditional = kind == Kind.ACTION && n.type in CONDITIONAL; val logic = kind == Kind.CONSTRAINT && n.type in LOGIC; val waits = kind == Kind.ACTION && n.type == "wait_trigger"
    // Condizioni, gruppo logico o trigger attesi si modificano qui; le azioni interne restano nell'editor.
    val rows = remember(n, folded) {
        (if (logic || waits) flatten(n.children, childKind(kind, n.type), ListRef(n.id, Slot.CHILDREN), folded) else emptyList()) + if (kind != Kind.CONSTRAINT) flatten(n.constraints, Kind.CONSTRAINT, ListRef(n.id, Slot.CONSTRAINTS), folded) else emptyList()
    }
    val needs = remember(n) { def?.needs.orEmpty() + (n.constraints + if (logic || waits) n.children else emptyList()).flatMap { c -> c.typed(if (waits && c in n.children) Kind.TRIGGER else Kind.CONSTRAINT, true).flatMap { Registry.get(it.kind, it.node.type)?.needs.orEmpty() } } }
    val ops = rememberTreeOps(needs, { folded = if (it in folded) folded - it else folded + it }) { folded = folded - it }
    fun delete() { Drafts.update { it.remove(id) }; say(tr("Blocco eliminato", "Block deleted"), tr("Annulla", "Undo")) { Drafts.update { x -> if (x.locate(id) == null) x.insert(spot.ref, spot.index, listOf(n)) else x } } }
    fun edit(tag: String? = null, f: (Node) -> Node) = Drafts.update(tag) { it.editNode(id, f) }
    Page(def?.label ?: n.type, { nav.pop() }, subtitle = def?.cat?.label, actions = {
        if (kind == Kind.ACTION && def != null && n.type !in setOf("break", "continue", "stop")) Act(Icons.Outlined.PlayArrow, tr("Prova questa azione", "Test this action")) { ops.test(n) }
        Button({ nav.pop() }, Modifier.padding(end = 8.dp)) { Text(tr("Fatto", "Done")) }
    }) { pad ->
        TreeColumn(pad, m, rows) {
            item("needs") { MissingNeeds(needs, Modifier.padding(bottom = 16.dp), tr("Per funzionare questo blocco ha bisogno di:", "To work, this block needs:")) }
            if (def == null) item("unknown") { Text(tr("Questo blocco non esiste in questa versione dell'app: verrà ignorato durante l'esecuzione.", "This block does not exist in this version of the app: it is skipped when the macro runs."), color = MaterialTheme.colorScheme.error) }
            else items(def.fields.filter { it.visible(def, n) }, { "f:${it.key}" }) { f -> Box(Modifier.animateItem()) { FieldEditor(f, def, n, m, { x -> edit("f:$id:${f.key}") { it.copy(p = it.p + x) } }) { v -> edit("f:$id:${f.key}") { it.copy(p = it.p + (f.key to v)) } } } }
            if (kind == Kind.ACTION && spot.ancestors.lastOrNull()?.type == "ai_agent") item("tool") {
                Plain("tool:$id", tr("Quando l'agente deve usarlo", "When the agent should use it"), n.p["_tool"].orEmpty(), tr("Per esempio: crea un evento nel calendario", "For example: creates a calendar event"), lines = 2) { v -> edit("tool:$id") { it.copy(p = if (v.isBlank()) it.p - "_tool" else it.p + ("_tool" to v)) } }
                Hint(tr("Nei campi qui sopra scrivi {ai=nome: descrizione} dove deve decidere l'AI. Ciò che scrivi normalmente resta fisso.", "In the fields above write {ai=name: description} where the AI should decide. Anything you write normally stays fixed.")); Spacer(Modifier.height(16.dp))
            }
            if (kind == Kind.TRIGGER && n.type == "shortcut") item("pin") { PinShortcut(n, m) }
            if (kind == Kind.TRIGGER && Need.HTTP in def?.needs.orEmpty()) item("url") { WebhookUrl(n.p["path"] ?: def?.field("path")?.def ?: "") }
            if (logic) { item("lt") { BlockHead(Kind.CONSTRAINT, tr("Vincoli del gruppo", "Constraints in the group"), when (n.type) { "or" -> tr("Ne basta uno", "Any one is enough"); "xor" -> tr("Esattamente uno", "Exactly one"); "not" -> tr("Nessuno deve valere", "None may hold"); else -> tr("Devono valere tutti", "All must hold") }) }; treeRows(rows, ops) { tr("Aggiungi vincolo", "Add constraint") } }
            if (waits) { item("wt") { BlockHead(Kind.TRIGGER, tr("Trigger da attendere", "Triggers to wait for"), tr("La macro prosegue quando ne scatta uno", "The macro continues when one fires")) }; treeRows(rows.filter { it.ref.slot == Slot.CHILDREN || it.kind == Kind.TRIGGER }, ops) { tr("Aggiungi trigger", "Add trigger") } }
            if (kind != Kind.CONSTRAINT) {
                item("ct") { BlockHead(Kind.CONSTRAINT, if (conditional) tr("Condizione", "Condition") else tr("Vincoli di questo blocco", "Constraints for this block"), when {
                    !conditional -> if (kind == Kind.TRIGGER) tr("Il trigger vale solo se sono tutti soddisfatti", "The trigger only counts if all of them hold") else tr("L'azione viene saltata se non sono tutti soddisfatti", "The action is skipped unless all of them hold")
                    n.constraints.isEmpty() -> tr("Senza vincoli la condizione è sempre vera", "With no constraints the condition is always true"); else -> tr("Vera quando valgono tutti", "True when all of them hold") }) }
                treeRows(rows.filter { it.kind == Kind.CONSTRAINT }, ops) { tr("Aggiungi vincolo", "Add constraint") }
            }
            item("more") { Column(Modifier.padding(top = 24.dp)) {
                if (kind == Kind.ACTION && isContainer(kind, n.type) && !waits) Hint(if (n.type == "ai_agent") tr("Gli strumenti dell'agente si aggiungono dall'editor della macro: può usare solo quelli.", "Add the agent's tools from the macro editor: it can use only those.") else tr("Le azioni contenute in questo blocco si aggiungono dall'editor della macro.", "Add the actions inside this block from the macro editor."))
                if (kind == Kind.ACTION) LastData(m.id, n, def)
                Panel(Modifier.padding(top = 12.dp)) {
                    SwitchLine(tr("Blocco attivo", "Block enabled"), tr("Se lo spegni resta nella macro ma viene ignorato", "When off it stays in the macro but is ignored"), n.enabled) { on -> edit { it.copy(enabled = on) } }
                    if (kind == Kind.ACTION && def != null && def.cat != Cat.FLOW) { Divide(); SwitchLine(tr("Ferma la macro in caso di errore", "Stop the macro on error"), tr("Altrimenti l'errore va nel registro e si passa all'azione successiva", "Otherwise the error is logged and the next action runs"), n.p["_onError"] == "stop") { on -> edit { it.copy(p = if (on) it.p + ("_onError" to "stop") else it.p - "_onError") } } }
                }
                TextButton({ delete() }, Modifier.padding(top = 8.dp).heightIn(min = 48.dp), colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)) { Icon(Icons.Outlined.Delete, null); Spacer(Modifier.width(8.dp)); Text(tr("Elimina blocco", "Delete block")) }
            } }
        }
    }
}

@Composable private fun BlockHead(k: Kind, t: String, hint: String) = Column(Modifier.padding(top = 16.dp, bottom = 6.dp)) { Text(t, Modifier.semantics { heading() }, style = MaterialTheme.typography.titleMedium, color = LocalPalette.current.of(k).color); Text(hint, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }

/** La scorciatoia punta al trigger salvato: prima di aggiungerla la macro deve esistere. */
@Composable private fun PinShortcut(n: Node, m: Macro) {
    val c = LocalContext.current; val say = LocalSay.current; val macros by Store.macros.collectAsStateWithLifecycle(); val saved = macros.any { x -> x.id == m.id && x.triggers.any { it.id == n.id } }
    Column(Modifier.padding(bottom = 16.dp)) {
        OutlinedButton({ if (!Shortcuts.pin(c, n.id, n.p["label"].orEmpty().ifBlank { m.name })) say(tr("Questa schermata Home non permette di aggiungere scorciatoie", "This Home screen does not allow adding shortcuts")) }, Modifier.heightIn(min = 48.dp), enabled = saved) { Icon(Icons.Outlined.AddToHomeScreen, null); Spacer(Modifier.width(8.dp)); Text(tr("Aggiungi scorciatoia alla Home", "Add shortcut to Home")) }
        if (!saved) Hint(tr("Salva la macro, poi torna qui per aggiungerla alla Home.", "Save the macro, then come back here to add it to Home."))
    }
}

@Composable private fun WebhookUrl(path: String) {
    val s by Store.settings.collectAsStateWithLifecycle(); if (s["http_on"] != "true") return
    val copy = rememberCopy(); val t = Access.tick.intValue; val ip by produceState<String?>(null, t) { value = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { localAddress() } }
    val base = "http://${ip ?: return}:${httpPort()}/${path.trim('/', ' ')}"
    if ('{' !in path) Labeled(tr("Indirizzo da chiamare", "Address to call")) { CodeBox("$base?token=…") { copy("$base?token=${s["http_token"].orEmpty()}", true) }; Hint(tr("La copia include il token di accesso: trattala come una password.", "The copy includes the access token: treat it like a password.")) }
}
