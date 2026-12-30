package org.autodroid.app.ui

import android.content.*
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.*
import org.autodroid.app.core.*
import org.autodroid.app.engine.*

/** Nome per i riassunti: gli id salvati nelle macro non dicono nulla a chi legge. */
fun sceneName(id: String): String = Store.scene(id)?.name ?: if (Regex("[0-9a-f]{8}-[0-9a-f]{4}").matches(id.trim())) tr("scena eliminata", "deleted scene") else id

private val SceneItem.icon: ImageVector get() = sceneIcon(type)
private fun sceneIcon(t: String): ImageVector = when (t) {
    "text" -> Icons.Outlined.TextFields; "button" -> Icons.Outlined.SmartButton; "input" -> Icons.Outlined.Edit; "switch" -> Icons.Outlined.ToggleOn; "slider" -> Icons.Outlined.Tune; "progress" -> Icons.Outlined.HourglassBottom
    "image" -> Icons.Outlined.Image; "web" -> Icons.Outlined.Language; "spacer" -> Icons.Outlined.Expand; "row" -> Icons.Outlined.ViewColumn; else -> Icons.Outlined.Extension
}
private fun count(n: Int) = if (n == 1) tr("1 elemento", "1 item") else tr("$n elementi", "$n items")

// ---- scelta in un blocco ----

@Composable fun SceneField(label: String, value: String, onChange: (String) -> Unit) {
    val nav = LocalNav.current; val scenes by Store.scenes.collectAsStateWithLifecycle(); var wanted by rememberSaveable { mutableStateOf("") }
    // Una scena creata da qui viene scelta da sola al ritorno, se è stata salvata.
    LaunchedEffect(scenes, wanted) { if (wanted.isNotEmpty() && scenes.any { it.id == wanted }) { onChange(wanted); wanted = "" } }
    val s = scenes.find(value); val optional = "(" in label
    SelectBox(label, s?.id ?: value, listOf("" to if (optional) tr("Tutte le scene", "All scenes") else tr("Scegli una scena", "Choose a scene")) + scenes.sortedBy { it.name.lowercase() }.map { it.id to it.name }, onPick = onChange)
    if (value.isNotBlank() && s == null) Hint(tr("Questa scena non esiste più: scegline un'altra.", "This scene no longer exists: choose another one."), true)
    s?.flat()?.map { it.name }?.filter { it.isNotEmpty() }?.takeIf { it.isNotEmpty() }?.let { Hint(tr("Elementi: ", "Items: ") + it.joinToString(", ")) }
    Row { if (s != null) TextButton({ nav.push(Route.SceneEdit(s.id)) }, Modifier.heightIn(min = 48.dp)) { Text(tr("Modifica la scena", "Edit scene")) }
        TextButton({ newId().let { wanted = it; nav.push(Route.SceneEdit(it)) } }, Modifier.heightIn(min = 48.dp)) { Text(tr("Nuova scena", "New scene")) } }
}

// ---- elenco ----

@Composable fun ScenesScreen() {
    val nav = LocalNav.current; val say = LocalSay.current; val scenes by Store.scenes.collectAsStateWithLifecycle(); val macros by Store.macros.collectAsStateWithLifecycle(); val share = rememberExporter(); val scope = rememberCoroutineScope()
    var del by rememberSaveable { mutableStateOf<String?>(null) }; var rename by rememberSaveable { mutableStateOf<String?>(null) }
    val users = remember(scenes, macros) { scenes.associate { s -> s.id to sceneUsers(s, macros, scenes).map { it.name } } }
    fun create() = nav.push(Route.SceneEdit(newId()))
    fun delete(s: Scene) { scope.launch { Scenes.hide(s.id) }; Store.deleteScene(s.id); say(tr("«${s.name}» eliminata", "“${s.name}” deleted"), tr("Annulla", "Undo")) { Store.putScene(s) } }
    Page(tr("Scene", "Scenes"), { nav.pop() }, fab = { if (scenes.isNotEmpty()) ExtendedFloatingActionButton({ create() }, containerColor = MaterialTheme.colorScheme.primaryContainer, contentColor = MaterialTheme.colorScheme.onPrimaryContainer) { Icon(Icons.Outlined.Add, null); Spacer(Modifier.width(10.dp)); Text(tr("Nuova scena", "New scene")) } }) { pad ->
        PageList(pad, gap = 10.dp, extraBottom = 96.dp) {
            if (scenes.isEmpty()) item { Empty(tr("Nessuna scena", "No scenes"), tr("Una scena è una finestra che disegni tu: testi, pulsanti, campi. Una macro la mostra sopra le altre app, e i suoi pulsanti possono avviare altre macro.", "A scene is a window you design: text, buttons, fields. A macro shows it over other apps, and its buttons can start other macros."), Icons.Outlined.Widgets) { Button({ create() }) { Text(tr("Crea una scena", "Create a scene")) } } }
            items(scenes.sortedBy { it.name.lowercase() }, { it.id }) { s -> val used = users[s.id].orEmpty()
                Panel(Modifier.animateItem(), onClick = { nav.push(Route.SceneEdit(s.id)) }) { Row(Modifier.padding(start = 16.dp, top = 8.dp, bottom = 8.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) { Text(s.name, style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        Text(count(s.flat().size) + ", " + if (used.isEmpty()) tr("non usata da nessuna macro", "not used by any macro") else tr("usata da ", "used by ") + used.joinToString(", "), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis) }
                    OverflowMenu(tr("Opzioni di ${s.name}", "Options for ${s.name}")) { listOf(
                        MenuEntry(tr("Rinomina", "Rename"), Icons.Outlined.Edit) { rename = s.id },
                        MenuEntry(tr("Duplica", "Duplicate"), Icons.Outlined.ContentCopy) { Store.putScene(s.sanitized().copy(name = freeName(s.name, scenes.map { it.name }))); say(tr("Copia creata", "Copy created")) },
                        MenuEntry(tr("Condividi", "Share"), Icons.Outlined.Share) { share(emptyList(), emptyMap(), false, listOf(s)) },
                        MenuEntry(tr("Elimina", "Delete"), Icons.Outlined.Delete, danger = true) { if (used.isEmpty()) delete(s) else del = s.id },
                    ) }
                } }
            }
        }
    }
    del?.let { id -> scenes.firstOrNull { it.id == id }?.let { s -> Confirm(tr("Eliminare «${s.name}»?", "Delete “${s.name}”?"), tr("È usata da: ", "Used by: ") + users[id].orEmpty().joinToString(", ") + tr(". Quelle azioni daranno errore.", ". Those actions will fail."), tr("Elimina", "Delete"), true, onDismiss = { del = null }) { delete(s) } } }
    rename?.let { id -> scenes.firstOrNull { it.id == id }?.let { s -> var n by rememberSaveable(id) { mutableStateOf(s.name) }; val taken = scenes.any { it.id != id && it.name.equals(n.trim(), true) }
        AlertDialog({ rename = null }, title = { Text(tr("Rinomina la scena", "Rename scene")) }, text = { Column { Plain("rn$id", tr("Nome", "Name"), n) { n = it }; if (taken) Hint(tr("Questo nome è già usato.", "This name is already in use."), true) } },
            confirmButton = { Button({ Store.putScene(s.copy(name = n.trim())); rename = null }, enabled = n.isNotBlank() && !taken) { Text(tr("Salva", "Save")) } }, dismissButton = { TextButton({ rename = null }) { Text(tr("Annulla", "Cancel")) } }) } }
}

// ---- editor ----

/** Un documento molto grande farebbe superare ad Android il limite dello stato salvato, chiudendo l'app: in quel caso si rinuncia al recupero. */
private val sceneSaver = Saver<Scene, String>({ s -> AppJson.encodeToString(Scene.serializer(), s).takeIf { it.length < 200_000 } }, { s -> runCatching { AppJson.decodeFromString(Scene.serializer(), s) }.getOrNull() })

@Composable fun SceneEditScreen(id: String) {
    val nav = LocalNav.current; val say = LocalSay.current; val saved by Store.scenes.collectAsStateWithLifecycle(); val base = saved.firstOrNull { it.id == id }; val scope = rememberCoroutineScope(); val ok = rememberOk(Need.OVERLAY); val grant = rememberGrant()
    var s by rememberSaveable(stateSaver = sceneSaver) { mutableStateOf(base ?: Scene(id)) }; var open by rememberSaveable { mutableStateOf<String?>(null) }; var left by remember { mutableStateOf(false) }
    val list = rememberLazyListState(); val start = remember { Scene(id) }
    fun update(f: (Scene) -> Scene) { s = f(s) }
    fun finalName() = s.name.trim().ifEmpty { tr("Scena", "Scene") }.let { n -> freeName(n, saved.filter { it.id != id }.map { it.name }) }
    fun leave() { left = true; nav.pop() }
    fun save() { val new = base == null; val n = s.copy(name = finalName()); s = n; Store.putScene(n); say(if (new) tr("Scena creata", "Scene created") else tr("Scena salvata", "Scene saved")); leave() }
    fun test() { if (!ok) return grant(Need.OVERLAY); val now = s.copy(name = finalName()); scope.launch { try { Scenes.show(now, Scope(), live = false) } catch (e: ActionError) { say(e.message.orEmpty()) } } }
    val dirty = !left && s != (base ?: start); val back = unsavedGuard(dirty && open == null, ::save, ::leave)
    val run by produceState<SceneRun?>(null, s) { val r = withContext(Dispatchers.Default) { SceneRun(s, Scope()) }; value = r; withContext(Dispatchers.Default) { r.watch(kotlinx.coroutines.flow.flowOf(true)) } }
    val item = open?.let { s.item(it) }
    if (item != null) { BackHandler(LocalIsTop.current) { open = null }; return ItemPage(s, item, run, { open = null }, { open = it }, ::update) }
    Page(if (base == null) tr("Nuova scena", "New scene") else tr("Modifica scena", "Edit scene"), back, actions = {
        Act(Icons.Outlined.PlayArrow, tr("Prova la scena", "Try the scene"), enabled = s.items.isNotEmpty(), onClick = ::test)
        Button(::save, Modifier.padding(end = 8.dp), enabled = dirty) { Text(tr("Salva", "Save")) }
    }) { pad ->
        PageList(pad, list) {
            item("preview") { Preview(run, s.layout, 300) }
            item("name") { Spacer(Modifier.height(16.dp)); Plain("n$id", tr("Nome", "Name"), s.name, tr("Per esempio Luci di casa", "For example Home lights")) { v -> update { it.copy(name = v.take(80)) } } }
            if (s.items.isNotEmpty()) items(s.problems().distinct(), { "p:${it.first}" }) { (t, bad) -> Hint(t, bad); Spacer(Modifier.height(8.dp)) }
            item("ih") { Heading(tr("Elementi", "Items"), Modifier.padding(top = 0.dp)); Hint(tr("Dall'alto in basso. Dentro una riga stanno uno accanto all'altro.", "From top to bottom. Inside a row they sit side by side.")); Spacer(Modifier.height(8.dp)) }
            for (i in s.items) {
                item("i:${i.id}") { ItemRow(s, i, false, Modifier.animateItem(), { open = i.id }, ::update) }
                if (i.type == "row") { items(i.children, { "i:${it.id}" }) { x -> ItemRow(s, x, true, Modifier.animateItem(), { open = x.id }, ::update) }; item("a:${i.id}") { AddItem(s, i.id) { x -> update { it.add(x, i.id) }; open = x.id } } }
            }
            item("add") { AddItem(s, null) { x -> update { it.add(x) }; if (x.type != "row") open = x.id } }
            item("lh") { Heading(tr("Finestra", "Window")) }
            item("layout") { LayoutEditor(s.layout) { l -> update { it.copy(layout = l) } } }
        }
    }
}

/** Uno schermo in miniatura, disegnato dallo stesso codice della finestra vera. */
@Composable private fun Preview(run: SceneRun?, l: SceneLayout, height: Int) = Box(Modifier.fillMaxWidth().height(height.dp).clip(MaterialTheme.shapes.large).background(if (l.block && !l.full) MaterialTheme.colorScheme.outline else MaterialTheme.colorScheme.surfaceContainerHighest).semantics { paneTitle = tr("Anteprima", "Preview") }, Alignment.Center) {
    if (run == null) return@Box
    if (run.scene.items.isEmpty()) Text(tr("Qui vedi la scena mentre la componi", "The scene appears here as you build it"), Modifier.padding(24.dp), color = MaterialTheme.colorScheme.onSurface) else SceneStage(run, l, true, Modifier.fillMaxSize())
}

@Composable private fun ItemRow(s: Scene, i: SceneItem, inner: Boolean, m: Modifier, open: () -> Unit, update: ((Scene) -> Scene) -> Unit) {
    val say = LocalSay.current; val title = i.name.ifEmpty { i.kind?.label ?: i.type }
    val detail = listOfNotNull(if (i.name.isEmpty()) null else i.kind?.label, (i.raw("text").ifBlank { i.raw("url") }).replace('\n', ' ').takeIf { it.isNotBlank() }, if (i.type == "row") count(i.children.size) else null).joinToString(": ").take(100)
    Row(m.fillMaxWidth().padding(start = if (inner) 28.dp else 0.dp).clip(MaterialTheme.shapes.medium).clickable(role = Role.Button, onClick = open).heightIn(min = 56.dp), verticalAlignment = Alignment.CenterVertically) {
        Icon(i.icon, null, Modifier.padding(start = 4.dp).size(22.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
        Column(Modifier.weight(1f).padding(horizontal = 14.dp)) { Text(title, maxLines = 1, overflow = TextOverflow.Ellipsis); if (detail.isNotEmpty()) Text(detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis) }
        Act(Icons.Outlined.KeyboardArrowUp, tr("Sposta su $title", "Move $title up"), enabled = s.step(i.id, false) != s) { update { it.step(i.id, false) } }
        Act(Icons.Outlined.KeyboardArrowDown, tr("Sposta giù $title", "Move $title down"), enabled = s.step(i.id, true) != s) { update { it.step(i.id, true) } }
        OverflowMenu(tr("Opzioni di $title", "Options for $title")) { listOf(
            MenuEntry(tr("Duplica", "Duplicate"), Icons.Outlined.ContentCopy) { update { it.duplicate(i.id) } },
            MenuEntry(tr("Elimina", "Delete"), Icons.Outlined.Delete, danger = true) { val old = s; update { it.remove(i.id) }; say(tr("Elemento eliminato", "Item deleted"), tr("Annulla", "Undo")) { update { now -> if (now == old.remove(i.id)) old else now.add(i) } } },
        ) }
    }
}

@Composable private fun AddItem(s: Scene, row: String?, add: (SceneItem) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box(Modifier.padding(start = if (row != null) 28.dp else 0.dp)) {
        TextButton({ open = true }, Modifier.heightIn(min = 48.dp)) { Icon(Icons.Outlined.Add, null); Spacer(Modifier.width(8.dp)); Text(if (row != null) tr("Aggiungi nella riga", "Add to the row") else tr("Aggiungi elemento", "Add item")) }
        DropdownMenu(open, { open = false }) { for (k in SCENE_KINDS) if (row == null || k.type !in setOf("row", "web")) DropdownMenuItem({ Text(k.label) }, {
            open = false; add(k.fresh(if (k.type in SCENE_CONTROLS || k.type == "button") freeName(sceneItemName(k.label.lowercase()), s.flat().map { it.name }, true) else ""))
        }, leadingIcon = { Icon(sceneIcon(k.type), null) }) }
    }
}

@Composable private fun ItemPage(s: Scene, i: SceneItem, run: SceneRun?, close: () -> Unit, go: (String) -> Unit, update: ((Scene) -> Scene) -> Unit) {
    val k = i.kind; val node = Node(i.type, i.p, i.id); val def = remember(k) { k?.let { Def(Kind.ACTION, it.type, Cat.USER, it.it, it.en, it.fields, emptySet()) } }; val named = i.control || i.type == "button"
    fun set(key: String, v: String) = update { it.edit(i.id) { x -> x.copy(p = x.p + (key to v)) } }
    Page(k?.label ?: i.type, close, subtitle = s.name.ifBlank { tr("Scena senza nome", "Unnamed scene") }, actions = { Button(close, Modifier.padding(end = 8.dp)) { Text(tr("Fatto", "Done")) } }) { pad ->
        PageList(pad) {
            item("preview") { Preview(run, s.layout, 220); Spacer(Modifier.height(16.dp)) }
            if (def == null) item { Text(tr("Questo elemento non esiste in questa versione dell'app: non viene mostrato.", "This item does not exist in this version of the app: it is not shown."), color = MaterialTheme.colorScheme.error) }
            if (named) item("name") { Plain("nm${i.id}", tr("Nome dell'elemento", "Item name"), i.name, type = KeyboardType.Text) { v -> update { it.edit(i.id) { x -> x.copy(name = sceneItemName(v).trimEnd()) } } }
                Hint(if (i.type == "button") tr("Serve ai trigger per riconoscere questo pulsante. Lettere, numeri, spazi, - e _.", "Triggers use it to recognise this button. Letters, numbers, spaces, - and _.") else tr("Serve ai trigger e per ritrovare il valore inserito. Lettere, numeri, spazi, - e _.", "Used by triggers and to find the entered value. Letters, numbers, spaces, - and _."))
                if (s.flat().any { it.id != i.id && it.name.isNotEmpty() && it.name.equals(i.name, true) }) Hint(tr("Un altro elemento ha già questo nome.", "Another item already has this name."), true); Spacer(Modifier.height(18.dp)) }
            if (def != null) items(def.fields.filter { it.visible(def, node) }, { "f:${it.key}" }) { f -> when {
                f.key == "color" -> Labeled(f.label) { ColorField(i.id, f.label, i.raw("color"), true) { set("color", it) } }
                i.type == "image" && f.key == "url" -> { FieldEditor(f, def, node, Macro()) { set(f.key, it) }; PickImage { set("url", it) } }
                else -> FieldEditor(f, def, node, Macro()) { set(f.key, it) }
            } }
            if (i.secret) item("secret") { Hint(tr("Il testo scritto qui non compare negli eventi, nei valori restituiti né nello storico: arriva solo nella variabile collegata, che deve avere un nome come «password» o «token».", "Text typed here never appears in events, returned values or run history: it only reaches the linked variable, whose name must be like “password” or “token”.")); Spacer(Modifier.height(12.dp)) }
            if (def != null && i.type != "spacer" && i.type != "row") item("magic") { Hint(tr("Puoi usare anche le variabili locali e i testi del trigger della macro che mostra la scena, per esempio {lv=nome}. I testi si aggiornano quando le variabili cambiano.", "You can also use local variables and trigger texts of the macro that shows the scene, for example {lv=name}. Texts update when the variables change.")) }
            if (i.type == "row") { items(i.children, { "i:${it.id}" }) { x -> ItemRow(s, x, false, Modifier.animateItem(), { go(x.id) }, update) }; item("add") { AddItem(s, i.id) { x -> update { it.add(x, i.id) }; go(x.id) } } }
            item("del") { TextButton({ update { it.remove(i.id) }; close() }, Modifier.padding(top = 16.dp).heightIn(min = 48.dp), colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)) { Icon(Icons.Outlined.Delete, null); Spacer(Modifier.width(8.dp)); Text(tr("Elimina elemento", "Delete item")) } }
        }
    }
}

@Composable private fun PickImage(pick: (String) -> Unit) {
    val c = LocalContext.current; val say = LocalSay.current
    val l = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { u -> if (u != null) {
        // Senza il permesso permanente l'immagine sparirebbe al riavvio del telefono.
        runCatching { c.contentResolver.takePersistableUriPermission(u, Intent.FLAG_GRANT_READ_URI_PERMISSION) }.onFailure { say(tr("Questa app non concede un accesso permanente: l'immagine potrebbe sparire", "This app does not grant lasting access: the image may disappear")) }; pick(u.toString()) } }
    OutlinedButton({ try { l.launch(arrayOf("image/*")) } catch (e: ActivityNotFoundException) { say(tr("Nessun selettore di file disponibile", "No file picker available")) } }, Modifier.padding(bottom = 18.dp).heightIn(min = 48.dp)) { Icon(Icons.Outlined.Image, null); Spacer(Modifier.width(8.dp)); Text(tr("Scegli un'immagine", "Choose an image")) }
}

private val SWATCHES = listOf("#FFFFFF", "#14201B", "#1B3B30", "#F2C14E", "#B8322A", "#1D5BB0", "#2B7440", "#5B4BDB")
/** [magic]: il colore può dipendere da una variabile, per esempio {v=colore}. */
@Composable private fun ColorField(key: String, label: String, v: String, magic: Boolean, onChange: (String) -> Unit) {
    val globals by Store.globals.collectAsStateWithLifecycle()
    MagicField("c$key$label", label, v, "#RRGGBB", onChange, if (magic) ({ magicGroups(Macro(), "", globals) }) else null, uri = true)
    FlowRow(Modifier.padding(top = 8.dp), Arrangement.spacedBy(4.dp)) { for (x in SWATCHES) { val on = x.equals(v.trim(), true)
        Box(Modifier.size(48.dp).clip(CircleShape).clickable(role = Role.Button) { onChange(if (on) "" else x) }.semantics { contentDescription = "$label $x"; selected = on }.padding(6.dp).background(Color(sceneColor(x)!!), CircleShape).border(if (on) 3.dp else 1.dp, if (on) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline, CircleShape)) } }
    if (v.isNotBlank() && !(magic && '{' in v) && sceneColor(v) == null) Hint(tr("Colore non valido: usa #RRGGBB, oppure #AARRGGBB per la trasparenza.", "Invalid colour: use #RRGGBB, or #AARRGGBB for transparency."), true)
}

@Composable private fun LayoutEditor(l: SceneLayout, set: (SceneLayout) -> Unit) = Column {
    @Composable fun amount(label: String, v: Int, range: IntRange, shown: String, f: (Int) -> Unit) = Labeled("$label: $shown") { Slider(v.toFloat(), { f(Math.round(it)) }, Modifier.semantics { contentDescription = label }, valueRange = range.first.toFloat()..range.last.toFloat()) }
    Panel(Modifier.padding(bottom = 18.dp)) {
        SwitchLine(tr("A tutto schermo", "Full screen"), null, l.full) { set(l.copy(full = it)) }
        if (!l.full) { Divide(); SwitchLine(tr("Blocca il resto dello schermo", "Block the rest of the screen"), if (l.block) tr("L'app sotto non riceve tocchi e viene oscurata", "The app below gets no touches and is dimmed") else tr("Puoi continuare a usare l'app sotto", "You can keep using the app below"), l.block) { set(l.copy(block = it)) }
            Divide(); SwitchLine(tr("Un tocco fuori la chiude", "A tap outside closes it"), tr("Anche il tasto Indietro la chiude, tranne quando la scena non blocca lo schermo e non ha campi di testo", "The Back button closes it too, except when the scene does not block the screen and has no text fields"), l.outside) { set(l.copy(outside = it)) } }
    }
    if (!l.full) {
        Labeled(tr("Posizione verticale", "Vertical position")) { SelectBox(tr("Posizione verticale", "Vertical position"), l.v, listOf("top" to tr("In alto", "Top"), "center" to tr("Al centro", "Centre"), "bottom" to tr("In basso", "Bottom"))) { set(l.copy(v = it)) } }
        Labeled(tr("Posizione orizzontale", "Horizontal position")) { SelectBox(tr("Posizione orizzontale", "Horizontal position"), l.h, listOf("left" to tr("A sinistra", "Left"), "center" to tr("Al centro", "Centre"), "right" to tr("A destra", "Right"))) { set(l.copy(h = it)) } }
        amount(tr("Larghezza", "Width"), l.width, 20..100, "${l.width}%") { set(l.copy(width = it)) }
        amount(tr("Altezza", "Height"), l.height, 0..100, if (l.height < 10) tr("quanto serve", "as needed") else "${l.height}%") { set(l.copy(height = if (it < 10) 0 else it)) }
        amount(tr("Distanza dai bordi", "Distance from edges"), l.margin, 0..100, "${l.margin}") { set(l.copy(margin = it)) }
    }
    Labeled(tr("Colore di sfondo", "Background colour")) { ColorField("layout", tr("Colore di sfondo", "Background colour"), l.bg, false) { set(l.copy(bg = it)) } }
    amount(tr("Opacità dello sfondo", "Background opacity"), l.opacity, 0..100, "${l.opacity}%") { set(l.copy(opacity = it)) }
}
