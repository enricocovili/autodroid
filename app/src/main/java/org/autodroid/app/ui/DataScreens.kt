package org.autodroid.app.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.*
import androidx.compose.ui.*
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.serialization.json.*
import org.autodroid.app.core.*

enum class VarType { TEXT, NUMBER, BOOL, JSON; val label get() = when (this) { TEXT -> tr("Testo", "Text"); NUMBER -> tr("Numero", "Number"); BOOL -> tr("Sì/no", "Yes/no"); JSON -> tr("Elenco o dizionario (JSON)", "List or dictionary (JSON)") } }
fun typeOf(v: JsonElement?): VarType = when (v) { null, JsonNull -> VarType.TEXT; is JsonPrimitive -> if (v.isString) VarType.TEXT else if (v.booleanOrNull != null) VarType.BOOL else VarType.NUMBER; else -> VarType.JSON }
/** Converte il testo digitato nel tipo scelto; nullo se non è valido. */
fun parseTyped(t: VarType, s: String): JsonElement? = when (t) {
    VarType.TEXT -> JsonPrimitive(s); VarType.BOOL -> JsonPrimitive(s == "true")
    VarType.NUMBER -> s.trim().replace(',', '.').toDoubleOrNull()?.takeIf { it.isFinite() }?.toJson()
    VarType.JSON -> runCatching { Json.parseToJsonElement(s) }.getOrNull()?.takeIf { it is JsonArray || it is JsonObject }
}
/** Il nome deve funzionare sia in {v=nome} sia dentro le espressioni. */
fun validVarName(s: String) = Regex("""[\p{L}_][\p{L}\p{N}_]*""").matches(s) && s.lowercase() !in setOf("true", "false", "null", "pi")

/** [allowLocal] nullo = l'ambito è già deciso da chi apre la finestra. */
@Composable fun VarDialog(name: String?, value: JsonElement?, locals: Set<String>, globals: Set<String>, allowLocal: Boolean?, close: () -> Unit, save: (String, Any?, Boolean) -> Unit) {
    var n by rememberSaveable { mutableStateOf(name ?: "") }; var t by rememberSaveable { mutableStateOf(typeOf(value)) }; var local by rememberSaveable { mutableStateOf(false) }
    var s by rememberSaveable { mutableStateOf(if (value is JsonArray || value is JsonObject) AppJson.encodeToString(JsonElement.serializer(), value) else value?.toValue().show()) }
    val taken = name == null && n in (if (allowLocal == null) (if (locals === globals) globals else locals) else if (local) locals else globals); val v = parseTyped(t, s)
    val okName = validVarName(n)
    AlertDialog(close, title = { Text(if (name == null) tr("Nuova variabile", "New variable") else name) }, text = {
        Column(Modifier.verticalScroll(rememberScrollState())) {
            if (name == null) {
                Plain("vn", tr("Nome", "Name"), n, tr("Per esempio contatore", "For example counter"), type = KeyboardType.Ascii) { n = it.trim() }
                if (n.isNotEmpty() && !okName) Hint(tr("Usa lettere, numeri e _ senza spazi; il primo carattere non può essere un numero.", "Use letters, numbers and _ without spaces; the first character cannot be a number."), true) else if (taken) Hint(tr("Questo nome è già usato.", "This name is already in use."), true)
                if (allowLocal == true) Labeled(tr("Disponibile", "Available")) { SelectBox(tr("Disponibile", "Available"), local.toString(), listOf("false" to tr("In tutte le macro (globale)", "In all macros (global)"), "true" to tr("Solo in questa macro (locale)", "Only in this macro (local)"))) { local = it == "true" } }
            }
            Labeled(tr("Tipo", "Type")) { SelectBox(tr("Tipo", "Type"), t.name, VarType.entries.map { it.name to it.label }) { x -> t = VarType.valueOf(x); if (t == VarType.JSON && parseTyped(t, s) == null) s = "[]" else if (t == VarType.BOOL && s != "true") s = "false" } }
            if (t == VarType.BOOL) Labeled(tr("Valore", "Value")) { SelectBox(tr("Valore", "Value"), s, listOf("true" to tr("Sì (true)", "Yes (true)"), "false" to tr("No (false)", "No (false)"))) { s = it } }
            else Plain("vv$t", tr("Valore", "Value"), s, lines = if (t == VarType.NUMBER || isSecretKey(n)) 1 else if (t == VarType.JSON) 4 else 2, secret = isSecretKey(n) && t == VarType.TEXT, type = when (t) { VarType.NUMBER -> KeyboardType.Decimal; VarType.JSON -> KeyboardType.Ascii; else -> KeyboardType.Text }) { s = it }
            if (v == null) Hint(if (t == VarType.NUMBER) tr("Scrivi un numero, per esempio 12.5", "Enter a number, for example 12.5") else tr("Scrivi un JSON valido, per esempio [1, 2] o {\"chiave\": \"valore\"}", "Enter valid JSON, for example [1, 2] or {\"key\": \"value\"}"), true)
        }
    }, confirmButton = { Button({ save(n, v!!.toValue(), local) }, enabled = v != null && okName && !taken) { Text(tr("Salva", "Save")) } }, dismissButton = { TextButton(close) { Text(tr("Annulla", "Cancel")) } })
}

@Composable fun VarLine(name: String, v: JsonElement, open: () -> Unit, delete: () -> Unit) {
    val shown = if (isSecretKey(name) && typeOf(v) == VarType.TEXT) "••••••" else v.toValue().show().replace('\n', ' ').take(160).ifEmpty { tr("vuota", "empty") }
    Row(Modifier.fillMaxWidth().clickable(onClick = open).heightIn(min = 60.dp).padding(start = 16.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Icon(when (typeOf(v)) { VarType.TEXT -> Icons.Outlined.TextFields; VarType.NUMBER -> Icons.Outlined.Numbers; VarType.BOOL -> Icons.Outlined.ToggleOn; VarType.JSON -> Icons.Outlined.DataObject }, typeOf(v).label, Modifier.size(22.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
        Column(Modifier.weight(1f).padding(horizontal = 16.dp, vertical = 8.dp)) { Text(name, style = MaterialTheme.typography.titleSmall); Text(shown, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis) }
        if (!isSecretKey(name)) remember(v) { Geo.find(v.toValue()) }?.let { (la, lo) -> MapMenu(la, lo) }
        Act(Icons.Outlined.Delete, tr("Elimina $name", "Delete $name"), tint = MaterialTheme.colorScheme.onSurfaceVariant, onClick = delete)
    }
}

@Composable fun VariablesTab() {
    val g by Store.globals.collectAsStateWithLifecycle(); val macros by Store.macros.collectAsStateWithLifecycle(); val say = LocalSay.current
    var edit by rememberSaveable { mutableStateOf<String?>(null) }; var q by rememberSaveable { mutableStateOf("") }; var del by rememberSaveable { mutableStateOf<String?>(null) }
    fun users(n: String): List<String> { val r = Regex("""(?<![\p{L}\p{N}_])${Regex.escape(n)}(?![\p{L}\p{N}_])"""); return macros.filter { m -> n !in m.locals && m.typed().any { x -> x.node.p.any { (k, v) -> val t = Registry.get(x.kind, x.node.type)?.field(k)?.type; (t == FT.VAR || t == FT.EXPR || t == FT.NUM || '{' in v) && r.containsMatchIn(v) } } }.map { it.name } }
    fun delete(n: String) { val old = g[n]; Store.setGlobal(n, null); say(tr("Variabile eliminata", "Variable deleted"), tr("Annulla", "Undo")) { Store.setGlobal(n, old) } }
    Page(tr("Variabili globali", "Global variables"), null, fab = { if (g.isNotEmpty()) ExtendedFloatingActionButton({ edit = "" }, containerColor = MaterialTheme.colorScheme.primaryContainer, contentColor = MaterialTheme.colorScheme.onPrimaryContainer) { Icon(Icons.Outlined.Add, null); Spacer(Modifier.width(10.dp)); Text(tr("Nuova variabile", "New variable")) } }) { pad ->
        val shown = g.entries.filter { it.key.contains(q.trim(), true) }.sortedBy { it.key.lowercase() }
        PageList(pad, extraBottom = 96.dp) {
            if (g.isEmpty()) item { Empty(tr("Nessuna variabile", "No variables"), tr("Le variabili conservano un valore tra un avvio e l'altro e sono condivise da tutte le macro.", "Variables keep a value between runs and are shared by all macros."), Icons.Outlined.DataObject) { Button({ edit = "" }) { Text(tr("Crea una variabile", "Create a variable")) } } }
            else {
                if (g.size > 6) item("q") { SearchBox(q, tr("Cerca una variabile", "Search variables"), Modifier.padding(bottom = 12.dp)) { q = it } }
                items(shown, { it.key }) { (k, v) -> Column(Modifier.animateItem()) { VarLine(k, v, { edit = k }) { if (users(k).isEmpty()) delete(k) else del = k }; Divide() } }
            }
        }
    }
    edit?.let { k -> VarDialog(k.ifEmpty { null }, g[k], g.keys, g.keys, null, { edit = null }) { n, v, _ -> Store.setGlobal(n, v); edit = null } }
    del?.let { k -> Confirm(tr("Eliminare «$k»?", "Delete “$k”?"), tr("È usata da: ", "Used by: ") + users(k).joinToString(", "), tr("Elimina", "Delete"), true, onDismiss = { del = null }) { delete(k) } }
}

// ---- registro ----

@Composable fun LogTab() {
    val log by Store.log.collectAsStateWithLifecycle(); val copy = rememberCopy(); val say = LocalSay.current
    var q by rememberSaveable { mutableStateOf("") }; var level by rememberSaveable { mutableStateOf("") }; var macro by rememberSaveable { mutableStateOf("") }; var ask by rememberSaveable { mutableStateOf(false) }
    val levels = remember(log) { log.map { it.level }.distinct().sorted() }; val names = remember(log) { log.map { it.macro }.filter { it.isNotEmpty() }.distinct().sortedBy { it.lowercase() } }
    val shown = remember(log, q, level, macro) { log.asReversed().filter { (level.isEmpty() || it.level == level) && (macro.isEmpty() || it.macro == macro) && (q.isBlank() || it.msg.contains(q.trim(), true) || it.macro.contains(q.trim(), true)) } }
    fun line(e: LogEntry) = "${Store.fmt(e.t)} ${e.level} ${e.macro.ifEmpty { "AutoDroid" }}: ${e.msg}"
    val nav = LocalNav.current; val runs by Runs.list.collectAsStateWithLifecycle()
    Page(tr("Registro", "Log"), null, actions = {
        Act(Icons.Outlined.ContentCopy, tr("Copia le voci mostrate", "Copy the entries shown"), enabled = shown.isNotEmpty()) { copy(shown.asReversed().joinToString("\n") { line(it) }) }
        Act(Icons.Outlined.DeleteSweep, tr("Svuota il registro", "Clear the log"), enabled = log.isNotEmpty()) { ask = true }
    }) { pad ->
        PageList(pad) {
            item("runs") { Panel(Modifier.padding(bottom = 12.dp)) { Line(tr("Esecuzioni", "Runs"), if (runs.isEmpty()) tr("I dati passati da ogni blocco, esecuzione per esecuzione", "The data each block handled, run by run") else tr("${runs.size} conservate, con i dati di ogni blocco", "${runs.size} kept, with the data of every block"), Icons.Outlined.History, { nav.push(Route.Runs("")) }) } }
            if (log.isEmpty()) item { Empty(tr("Il registro è vuoto", "The log is empty"), tr("Qui compaiono avvii, esiti ed errori delle macro.", "Macro runs, results and errors appear here."), Icons.Outlined.ReceiptLong) }
            else {
                item("q") { SearchBox(q, tr("Cerca nel registro", "Search the log")) { q = it } }
                item("f") { Row(Modifier.padding(vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    SelectBox(tr("Macro", "Macro"), macro, listOf("" to tr("Tutte le macro", "All macros")) + names.map { it to it }, Modifier.weight(1.4f)) { macro = it }
                    SelectBox(tr("Livello", "Level"), level, listOf("" to tr("Tutto", "All")) + levels.map { it to levelName(it) }, Modifier.weight(1f)) { level = it }
                } }
                if (shown.isEmpty()) item { Empty(tr("Nessuna voce corrisponde ai filtri", "No entries match the filters"), "", Icons.Outlined.SearchOff) { OutlinedButton({ q = ""; level = ""; macro = "" }) { Text(tr("Togli i filtri", "Clear filters")) } } }
                items(shown) { e ->
                    val bad = e.level == "E"; val col = if (bad) MaterialTheme.colorScheme.error else if (e.level == "W") LocalPalette.current.warn else Color.Unspecified
                    Row(Modifier.fillMaxWidth().clickable(onClickLabel = tr("Copia", "Copy")) { copy(line(e)) }.heightIn(min = 48.dp).padding(horizontal = 4.dp, vertical = 8.dp)) {
                        Column(Modifier.weight(1f)) { Text(e.msg, color = col); Text(Store.fmt(e.t) + "  " + e.macro.ifEmpty { "AutoDroid" }, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                        if (bad || e.level == "W") Icon(Icons.Outlined.ErrorOutline, levelName(e.level), Modifier.size(20.dp), tint = col)
                    }
                    Divide()
                }
            }
        }
    }
    if (ask) Confirm(tr("Svuotare il registro?", "Clear the log?"), tr("Tutte le ${log.size} voci verranno eliminate.", "All ${log.size} entries will be deleted."), tr("Svuota", "Clear"), true, onDismiss = { ask = false }) { Store.clearLog() }
}
private fun levelName(l: String) = when (l) { "E" -> tr("Errori", "Errors"); "W" -> tr("Avvisi", "Warnings"); "I" -> tr("Attività", "Activity"); "D" -> "Debug"; else -> l }
