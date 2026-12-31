package org.autodroid.app.ui

import android.annotation.SuppressLint
import android.content.Context
import android.location.*
import android.os.*
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.*
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume
import kotlinx.coroutines.*
import org.autodroid.app.core.*
import org.autodroid.app.engine.Needs

fun Field.visible(d: Def, n: Node) = showIf?.let { (k, s) -> (n.p[k] ?: d.field(k)?.def ?: "") in s } ?: true

@Composable fun Labeled(label: String, content: @Composable ColumnScope.() -> Unit) = Column(Modifier.fillMaxWidth().padding(bottom = 18.dp)) {
    Text(label, Modifier.padding(bottom = 6.dp).clearAndSetSemantics { }, style = MaterialTheme.typography.titleSmall); content()
}

/** Editor di un parametro, scelto dal tipo del campo. [onMany] scrive più parametri insieme: la mappa cambia luogo e raggio, che possono essere campi distinti. */
@Composable fun FieldEditor(f: Field, d: Def?, n: Node, m: Macro, onMany: ((Map<String, String>) -> Unit)? = null, onChange: (String) -> Unit) {
    val c = LocalContext.current; val v = n.p[f.key] ?: f.def; val key = n.id + f.key
    val globals by Store.globals.collectAsStateWithLifecycle(); val groups = { magicGroups(m, n.id, globals) }
    when (f.type) {
        FT.TEXT, FT.MULTI -> Labeled(f.label) { MagicField(key, f.label, v, f.hint, onChange, groups, multi = f.type == FT.MULTI, secret = isSecretKey(f.key), uri = "url" in f.key.lowercase()) }
        FT.NUM -> Labeled(f.label) { MagicField(key, f.label, v, f.hint, onChange, groups, number = true); if (v.isNotBlank() && v.trim().toDoubleOrNull() == null) ExprPreview(v, m) }
        FT.EXPR -> Labeled(f.label) { MagicField(key, f.label, v, f.hint, onChange, groups, mono = true, multi = true, lines = 1); if (v.isNotBlank()) ExprPreview(v, m) }
        FT.BOOL -> Box(Modifier.padding(bottom = 12.dp)) { Panel { SwitchLine(f.label, if ('{' in v) tr("Deciso da un valore: ", "Decided by a value: ") + v else null, on = v == "true") { onChange(it.toString()) } } }
        FT.CHOICE -> Labeled(f.label) {
            if (f.options.size <= 4) FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) { for ((k, _, _) in f.options) FilterChip(k == v, { onChange(k) }, { Text(f.optLabel(k), Modifier.padding(vertical = 8.dp)) }, leadingIcon = if (k == v) ({ Icon(Icons.Outlined.Check, null, Modifier.size(18.dp)) }) else null) }
            else SelectBox(f.label, v, f.options.map { it.first to f.optLabel(it.first) }, onPick = onChange)
        }
        FT.DAYS -> Labeled(f.label) { DaysField(v, onChange); if (Schedule.days(v).isEmpty() && "(" !in f.label) Hint(tr("Nessun giorno scelto: vale tutti i giorni", "No day selected: applies every day")) }
        FT.TIME -> Labeled(f.label) { TimeField(f.label, v, onChange) }
        FT.APPS -> Labeled(f.label) { AppsField(f.label, v, f.hint == "single", onChange) }
        FT.VAR -> Labeled(f.label) { VarField(key, f.label, v, m, onChange) }
        FT.MACRO -> Labeled(f.label) {
            val macros by Store.macros.collectAsStateWithLifecycle()
            val opts = remember(macros, m.id) { listOf("" to tr("Nessuna scelta", "None selected")) + (if (macros.none { it.id == m.id }) listOf(m.id to tr("Questa macro", "This macro")) else emptyList()) + macros.sortedBy { it.name.lowercase() }.map { it.id to if (it.id == m.id) tr("${it.name} (questa)", "${it.name} (this one)") else it.name } }
            val shown = macros.firstOrNull { it.id == v || it.name.equals(v, true) }?.id ?: v
            SelectBox(f.label, shown, opts, onPick = onChange)
            if (v.isNotEmpty() && opts.none { it.first == shown }) Hint(tr("Questa macro non esiste più: scegline un'altra.", "This macro no longer exists: choose another one."), true)
        }
        FT.SENSOR -> Labeled(f.label) { val l by produceState(emptyList<Pair<String, String>>()) { value = withContext(Dispatchers.IO) { sensors(c) } }; SelectBox(f.label, v, listOf("" to tr("Scegli un sensore", "Choose a sensor")) + l, onPick = onChange) }
        FT.BT -> Labeled(f.label) {
            val t = Access.tick.intValue; val l by produceState(emptyList<Pair<String, String>>(), t) { value = withContext(Dispatchers.IO) { pairedDevices(c) } }
            SelectBox(f.label, v, listOf("" to tr("Qualsiasi dispositivo", "Any device")) + l, onPick = onChange)
            if (l.isEmpty()) Hint(if (rememberOk(Need.BT)) tr("Nessun dispositivo associato, oppure il Bluetooth è spento.", "No paired devices, or Bluetooth is off.") else tr("Concedi l'accesso ai dispositivi Bluetooth per vedere l'elenco.", "Grant access to Bluetooth devices to see the list."))
        }
        FT.PLUGIN -> Labeled(f.label) { PluginField(d, v, onChange) }
        FT.HUE -> Labeled(f.label) { HueField(f.label, f.hint, v, onChange) }
        FT.SCENE -> Labeled(f.label) { SceneField(f.label, v, onChange) }
        FT.FIELDS -> Labeled(f.label) { FieldsEditor(key, v, onChange) }
        FT.PLACE -> Labeled(f.label) {
            val own = d?.field("radius"); PlaceField(key, f.label, v, own == null && d?.kind != null && f.hint.split(",").size > 2, own?.let { n.p["radius"] ?: it.def }, if (d?.type == "geofence") 100.0 else 10.0, groups, onChange) { s, r -> if (onMany == null) onChange(s) else onMany(mapOf(f.key to s) + if (r != null) mapOf("radius" to r) else emptyMap()) }
        }
    }
}

@Composable fun Hint(t: String, error: Boolean = false) = Text(t, Modifier.padding(top = 6.dp).semantics { liveRegion = LiveRegionMode.Polite }, style = MaterialTheme.typography.bodySmall, color = if (error) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)

@Composable fun MagicField(key: String, label: String, value: String, hint: String, onChange: (String) -> Unit, groups: (() -> List<MagicGroup>)?, multi: Boolean = false, mono: Boolean = false, number: Boolean = false, secret: Boolean = false, uri: Boolean = false, lines: Int = 3) {
    var tf by rememberSaveable(key, stateSaver = TextFieldValue.Saver) { mutableStateOf(TextFieldValue(value)) }
    var focused by remember { mutableStateOf(false) }; var sheet by rememberSaveable(key) { mutableStateOf(false) }; var peek by remember { mutableStateOf(false) }
    // Il valore esterno prevale solo quando non si sta scrivendo, per non perdere caratteri.
    LaunchedEffect(value, focused) { if (!focused && !sheet && tf.text != value) tf = TextFieldValue(value) }
    fun set(t: TextFieldValue) { val old = tf.text; tf = t; if (t.text != old) onChange(t.text) }
    val plainNumber = number && (tf.text.isBlank() || tf.text.trim().toDoubleOrNull() != null || tf.text.trim() in setOf("-", "."))
    OutlinedTextField(tf, { t -> set(if (number && plainNumber) t.copy(t.text.replace(',', '.')) else t) }, Modifier.fillMaxWidth().onFocusChanged { focused = it.isFocused }.semantics { contentDescription = label },
        placeholder = if (hint.isNotEmpty() && hint != "single") ({ Text(hint) }) else null, singleLine = !multi, minLines = if (multi) lines else 1, maxLines = if (multi) 12 else 1,
        textStyle = MaterialTheme.typography.bodyLarge.let { if (mono) it.copy(fontFamily = Mono) else it }, visualTransformation = if (secret && !peek && '{' !in tf.text) PasswordVisualTransformation() else VisualTransformation.None,
        keyboardOptions = KeyboardOptions(capitalization = if (mono || secret || uri || number) KeyboardCapitalization.None else KeyboardCapitalization.Sentences, autoCorrectEnabled = !(mono || secret || uri),
            keyboardType = when { plainNumber -> KeyboardType.Decimal; secret -> KeyboardType.Password; uri -> KeyboardType.Uri; else -> KeyboardType.Text }),
        trailingIcon = if (groups == null && !secret) null else ({ Row {
            if (secret) Act(if (peek) Icons.Outlined.VisibilityOff else Icons.Outlined.Visibility, if (peek) tr("Nascondi", "Hide") else tr("Mostra", "Show")) { peek = !peek }
            if (plainNumber) Act(Icons.Outlined.Exposure, tr("Cambia segno", "Change sign")) { val s = tf.text.trim().let { if (it.startsWith("-")) it.drop(1) else "-$it" }; set(TextFieldValue(s, TextRange(s.length))) }
            if (groups != null) Act(Icons.Outlined.DataObject, tr("Inserisci un valore in $label", "Insert a value in $label"), tint = MaterialTheme.colorScheme.primary) { sheet = true }
        } }), colors = fieldColors())
    if (sheet && groups != null) MagicSheet(remember { groups() }, { sheet = false }) { tok ->
        val a = tf.selection.min.coerceIn(0, tf.text.length); val b = tf.selection.max.coerceIn(0, tf.text.length)
        set(TextFieldValue(tf.text.substring(0, a) + tok + tf.text.substring(b), TextRange(a + tok.length))); sheet = false
    }
}

/** Valore dell'espressione adesso, oppure l'errore. I testi del trigger non esistono ancora: si verifica solo la sintassi. */
@Composable private fun ExprPreview(src: String, m: Macro) {
    val r by produceState<Pair<String, Boolean>?>(null, src, m.locals) {
        delay(250)
        value = withContext(Dispatchers.Default) {
            val late = m.givenTokens() + setOf("trigger_that_fired", "trigger_id", "iterator_value", "iterator_array_index", "iterator_dictionary_key", "loop_iteration")
            val open = late.any { Regex("(?<![A-Za-z0-9_])${Regex.escape(it)}" + if (it.endsWith("_")) "" else "(?![A-Za-z0-9_])").containsMatchIn(src) }
            try {
                val v = Magic.eval(src, Scope(m, Event("preview", (late + Regex("[A-Za-z0-9_]+").findAll(src).map { it.value }.filter { w -> late.any { it.endsWith("_") && w.startsWith(it) } }).associateWith { "1" }))).show()
                (if (open) tr("Formula corretta. Il valore dipende dal trigger o dal ciclo.", "Valid formula. The value depends on the trigger or loop.") else tr("Ora vale: ", "Current value: ") + v.take(200).ifEmpty { tr("vuoto", "empty") }) to false
            } catch (e: Exception) { (e.message ?: e.toString()) to true }
        }
    }
    r?.let { Hint(it.first, it.second) }
}

@Composable private fun DaysField(v: String, onChange: (String) -> Unit) {
    val on = Schedule.days(v)
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        for (d in 1..7) { val sel = d in on
            Box(Modifier.weight(1f).height(48.dp).clip(MaterialTheme.shapes.small).background(if (sel) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceContainerLowest).border(1.dp, if (sel) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant, MaterialTheme.shapes.small)
                .toggleable(sel, role = Role.Checkbox) { onChange((if (sel) on - d else on + d).sorted().joinToString(",")) }, Alignment.Center) { Text(dayName(d), style = MaterialTheme.typography.labelLarge, color = if (sel) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurface, textAlign = TextAlign.Center) }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable private fun TimeField(label: String, v: String, onChange: (String) -> Unit) {
    var open by rememberSaveable { mutableStateOf(false) }
    BoxButton(v.ifEmpty { tr("Scegli l'ora", "Choose a time") }, label, Icons.Outlined.Schedule, v.isEmpty()) { open = true }
    if (open) {
        val t = Schedule.time(v); val s = rememberTimePickerState(t.hour, t.minute, true)
        TimePickerDialog({ open = false }, confirmButton = { Button({ onChange("%02d:%02d".format(java.util.Locale.ROOT, s.hour, s.minute)); open = false }) { Text(tr("Imposta", "Set")) } }, title = { Text(label, style = MaterialTheme.typography.titleMedium) }, dismissButton = { TextButton({ open = false }) { Text(tr("Annulla", "Cancel")) } }) { TimePicker(s) }
    }
}

// ---- app ----

@Composable fun AppIcon(pkg: String, modifier: Modifier = Modifier) {
    val c = LocalContext.current; val b by produceState<ImageBitmap?>(Apps.cached(pkg), pkg) { value = Apps.icon(c, pkg) }
    b?.let { Image(it, null, modifier) } ?: Box(modifier, Alignment.Center) { Icon(Icons.Outlined.Android, null, tint = MaterialTheme.colorScheme.outline) }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable private fun AppsField(label: String, v: String, single: Boolean, onChange: (String) -> Unit) {
    val sel = v.split(",").map { it.trim() }.filter { it.isNotEmpty() }; val apps by Apps.list.collectAsStateWithLifecycle(); var open by rememberSaveable { mutableStateOf(false) }; val c = LocalContext.current
    LaunchedEffect(open) { if (open || Apps.list.value == null) Apps.load(c) }
    BoxButton(if (sel.isEmpty()) tr("Nessuna app scelta", "No app selected") else sel.joinToString(", ") { p -> apps?.firstOrNull { it.pkg == p }?.label ?: p }, label, Icons.Outlined.Apps, sel.isEmpty()) { open = true }
    if (open) ModalBottomSheet({ open = false }, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true), containerColor = MaterialTheme.colorScheme.surface) {
        var q by rememberSaveable { mutableStateOf("") }; var all by rememberSaveable { mutableStateOf(false) }; val first = remember { sel.toSet() }
        Column(Modifier.fillMaxHeight(.92f).imePadding()) {
            Row(Modifier.padding(horizontal = 20.dp), verticalAlignment = Alignment.CenterVertically) { Text(if (single) tr("Scegli un'app", "Choose an app") else tr("Scegli le app", "Choose apps"), Modifier.weight(1f), style = MaterialTheme.typography.titleLarge); Button({ open = false }) { Text(tr("Fatto", "Done")) } }
            SearchBox(q, tr("Cerca per nome o pacchetto", "Search by name or package"), Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) { q = it }
            SwitchLine(tr("Mostra anche i componenti di sistema", "Also show system components"), on = all) { all = it }
            val list = apps
            if (list == null) Box(Modifier.fillMaxWidth().padding(32.dp), Alignment.Center) { CircularProgressIndicator() }
            else {
                val shown = remember(list, q, all) { list.filter { (all || it.launchable || it.pkg in first) && (q.isBlank() || it.label.contains(q.trim(), true) || it.pkg.contains(q.trim(), true)) }.sortedBy { it.pkg !in first } }
                LazyColumn(Modifier.weight(1f), contentPadding = PaddingValues(bottom = 24.dp)) {
                    if (shown.isEmpty()) item { Text(tr("Nessuna app trovata", "No apps found"), Modifier.padding(20.dp)) }
                    items(shown, { it.pkg }) { a ->
                        val on = a.pkg in sel
                        Row(Modifier.fillMaxWidth().toggleable(on, role = if (single) Role.RadioButton else Role.Checkbox) { onChange((if (single) (if (on) emptyList() else listOf(a.pkg)) else if (on) sel - a.pkg else sel + a.pkg).joinToString(",")) }.heightIn(min = 60.dp).padding(horizontal = 20.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                            AppIcon(a.pkg, Modifier.size(38.dp)); Spacer(Modifier.width(16.dp))
                            Column(Modifier.weight(1f)) { Text(a.label, maxLines = 1, overflow = TextOverflow.Ellipsis); Text(a.pkg, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis) }
                            if (single) RadioButton(on, null) else Checkbox(on, null)
                        }
                    }
                }
            }
        }
    }
}

// ---- variabili ----

@Composable private fun VarField(key: String, label: String, v: String, m: Macro, onChange: (String) -> Unit) {
    val globals by Store.globals.collectAsStateWithLifecycle(); var open by remember { mutableStateOf(false) }; var create by rememberSaveable { mutableStateOf(false) }
    var tf by rememberSaveable(key, stateSaver = TextFieldValue.Saver) { mutableStateOf(TextFieldValue(v)) }; var focused by remember { mutableStateOf(false) }
    LaunchedEffect(v, focused) { if (!focused && tf.text != v) tf = TextFieldValue(v) }
    fun set(s: String) { tf = TextFieldValue(s, TextRange(s.length)); onChange(s) }
    Box {
        OutlinedTextField(tf, { val o = tf.text; tf = it; if (it.text != o) onChange(it.text) }, Modifier.fillMaxWidth().onFocusChanged { focused = it.isFocused }.semantics { contentDescription = label }, singleLine = true, placeholder = { Text(tr("Nome della variabile", "Variable name")) },
            keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, keyboardType = KeyboardType.Ascii), colors = fieldColors(), trailingIcon = { Act(Icons.Outlined.ArrowDropDown, tr("Scegli una variabile", "Choose a variable")) { open = true } })
        DropdownMenu(open, { open = false }) {
            DropdownMenuItem({ Text(tr("Nuova variabile", "New variable")) }, { open = false; create = true }, leadingIcon = { Icon(Icons.Outlined.Add, null) })
            if (v.isNotEmpty()) DropdownMenuItem({ Text(tr("Nessuna variabile", "No variable")) }, { open = false; set("") }, leadingIcon = { Icon(Icons.Outlined.Close, null) })
            if (m.locals.isNotEmpty() || globals.isNotEmpty()) Divide()
            for (k in m.locals.keys.sorted()) DropdownMenuItem({ Text(k) }, { open = false; set(k) }, trailingIcon = { Text(tr("macro", "macro"), style = MaterialTheme.typography.bodySmall) })
            for (k in (globals.keys - m.locals.keys).sorted()) DropdownMenuItem({ Text(k) }, { open = false; set(k) }, trailingIcon = { Text(tr("globale", "global"), style = MaterialTheme.typography.bodySmall) })
        }
    }
    val name = v.substringBefore('[').substringBefore('.').trim()
    if (name.isNotEmpty() && name !in m.locals && name !in globals) Hint(tr("«$name» non esiste ancora: diventerà una variabile globale quando una macro ci scriverà.", "“$name” does not exist yet: it becomes a global variable once a macro writes to it."))
    // Fuori dall'editor di una macro (per esempio in una scena) non c'è una bozza a cui aggiungere variabili locali.
    val own = Drafts.current.value?.macro?.id == m.id
    if (create) VarDialog(null, null, if (own) m.locals.keys else globals.keys, globals.keys, allowLocal = if (own) true else null, { create = false }) { n, x, local -> if (local) Drafts.update { it.copy(locals = it.locals + (n to x.toJson())) } else Store.setGlobal(n, x); set(n); create = false }
}

// ---- luogo ----

fun noLocation() = tr("Posizione non disponibile. Attiva la geolocalizzazione e riprova, meglio all'aperto.", "Location unavailable. Turn on location and try again, preferably outdoors.")

/** Coordinate, oppure un testo libero quando il luogo viene da una variabile. */
@Composable private fun PlaceField(key: String, label: String, v: String, radius: Boolean, own: String?, minRadius: Double, groups: () -> List<MagicGroup>, onChange: (String) -> Unit, onPick: (String, String?) -> Unit) {
    var free by rememberSaveable(key) { mutableStateOf('{' in v) }
    if (free) {
        MagicField(key, label, v, tr("latitudine,longitudine", "latitude,longitude"), onChange, groups, mono = true)
        TextButton({ if ('{' in v) onChange(""); free = false }) { Text(tr("Scrivi le coordinate", "Enter coordinates")) }
    } else Coordinates(key, v, radius, own, minRadius, { free = true }, onChange, onPick)
}

/** Il raggio compare qui solo se il blocco non ha un campo proprio, il cui valore è [own]. */
@Composable private fun Coordinates(key: String, v: String, radius: Boolean, own: String?, minRadius: Double, free: () -> Unit, onChange: (String) -> Unit, onPick: (String, String?) -> Unit) {
    val c = LocalContext.current; val scope = rememberCoroutineScope(); val grant = rememberGrant(); val ok = rememberOk(Need.LOCATION)
    val p = v.split(',', ';').map { it.trim() }; var a by rememberSaveable(key) { mutableStateOf(p.getOrElse(0) { "" }) }; var b by rememberSaveable(key) { mutableStateOf(p.getOrElse(1) { "" }) }; var r by rememberSaveable(key) { mutableStateOf(p.getOrElse(2) { "" }) }; val withRadius = rememberSaveable(key) { radius || p.size > 2 }
    var busy by remember { mutableStateOf(false) }; var err by remember { mutableStateOf<String?>(null) }
    var map by rememberSaveable(key) { mutableStateOf(false) }
    fun text() = if (a.isBlank() && b.isBlank()) "" else "$a,$b" + if (r.isBlank()) "" else ",$r"
    fun out() = onChange(text())
    fun num(s: String) = s.replace(',', '.').filter { it.isDigit() || it == '.' || it == '-' }
    @Composable fun RowScope.box(l: String, x: String, set: (String) -> Unit) = OutlinedTextField(x, { set(num(it)); out() }, Modifier.weight(1f), label = { Text(l) }, singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal), colors = fieldColors())
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) { box(tr("Latitudine", "Latitude"), a) { a = it }; box(tr("Longitudine", "Longitude"), b) { b = it } }
    Spacer(Modifier.height(8.dp))
    if (withRadius) { Row { box(tr("Raggio in metri", "Radius in metres"), r) { r = it } }; Spacer(Modifier.height(8.dp)) }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        FilledTonalButton({ map = true }, Modifier.weight(1f).heightIn(min = 48.dp)) { Icon(Icons.Outlined.Map, null, Modifier.size(18.dp)); Spacer(Modifier.width(8.dp)); Text(tr("Scegli sulla mappa", "Pick on map"), textAlign = TextAlign.Center) }
        Box(Modifier.weight(1f)) { OutlinedButton({
            if (!ok) grant(Need.LOCATION) else { busy = true; err = null; scope.launch {
                val l = currentLocation(c); busy = false
                if (l == null) err = noLocation() else { a = Geo.coord(l.latitude); b = Geo.coord(l.longitude); out() }
            } }
        }, enabled = !busy, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) { if (busy) CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp) else Text(tr("Usa posizione attuale", "Use current location"), textAlign = TextAlign.Center) } }
    }
    err?.let { Hint(it, true) }
    val la = a.toDoubleOrNull(); val lo = b.toDoubleOrNull()
    if ((a.isNotBlank() || b.isNotBlank()) && (la == null || lo == null || la !in -90.0..90.0 || lo !in -180.0..180.0)) Hint(tr("Coordinate incomplete o fuori intervallo", "Coordinates are incomplete or out of range"), true)
    else if (r.isNotBlank() && r.toDoubleOrNull().let { it == null || it <= 0 }) Hint(tr("Il raggio deve essere maggiore di zero", "The radius must be greater than zero"), true)
    val at = if (la != null && lo != null && Geo.valid(la, lo)) la to lo else null
    Row { if (at != null) MapMenu(at.first, at.second, tr("Apri nella mappa", "Open in maps")); TextButton(free) { Text(tr("Usa una variabile", "Use a variable")) } }
    Hint(tr("«Scegli sulla mappa» scarica le immagini da openstreetmap.org, che vede quale zona guardi.", "“Pick on map” downloads images from openstreetmap.org, which sees the area you view."))
    // Il raggio scritto insieme al luogo prevale su quello del campo separato, come durante l'esecuzione.
    if (map) MapPicker(at, (if (withRadius && r.isNotBlank()) r else own)?.trim()?.toDoubleOrNull()?.takeIf { it > 0 } ?: if (withRadius && own == null) 200.0 else null, minRadius, { map = false }) { p, m ->
        map = false; if (p != null) { a = Geo.coord(p.first); b = Geo.coord(p.second) }
        val inside = withRadius && (own == null || r.isNotBlank()); if (m != null && inside) r = m.toString()
        onPick(if (p != null || m != null && inside) text() else v, m?.takeIf { !inside }?.toString())
    }
}

@SuppressLint("MissingPermission")
suspend fun currentLocation(c: Context): Location? {
    if (!Needs.ok(c, Need.LOCATION)) return null
    val lm = c.getSystemService(LocationManager::class.java)
    val providers = listOf(if (Build.VERSION.SDK_INT >= 31) LocationManager.FUSED_PROVIDER else "", LocationManager.NETWORK_PROVIDER, LocationManager.GPS_PROVIDER).filter { it.isNotEmpty() && runCatching { lm.isProviderEnabled(it) }.getOrDefault(false) }
    for (p in providers) {
        val l = withTimeoutOrNull(15_000) { suspendCancellableCoroutine<Location?> { k ->
            val once = AtomicBoolean(); fun give(x: Location?) { if (once.compareAndSet(false, true)) k.resume(x) }
            try {
                if (Build.VERSION.SDK_INT >= 30) { val s = CancellationSignal(); k.invokeOnCancellation { s.cancel() }; lm.getCurrentLocation(p, s, c.mainExecutor) { give(it) } }
                else { val li = object : LocationListener { override fun onLocationChanged(x: Location) = give(x); @Deprecated("") override fun onStatusChanged(a: String?, b: Int, e: android.os.Bundle?) {}; override fun onProviderEnabled(a: String) {}; override fun onProviderDisabled(a: String) = give(null) }
                    k.invokeOnCancellation { lm.removeUpdates(li) }; @Suppress("DEPRECATION") lm.requestSingleUpdate(p, li, Looper.getMainLooper()) }
            } catch (e: Exception) { give(null) }
        } }
        if (l != null) return l
    }
    return providers.mapNotNull { runCatching { lm.getLastKnownLocation(it) }.getOrNull() }.filter { System.currentTimeMillis() - it.time < 10 * 60_000 }.maxByOrNull { it.time }
}
