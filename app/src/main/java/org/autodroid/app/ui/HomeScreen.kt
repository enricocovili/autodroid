package org.autodroid.app.ui

import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.*
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.*
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.*
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.time.*
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.*
import org.autodroid.app.core.*
import org.autodroid.app.engine.*

private class Tab(val label: String, val icon: androidx.compose.ui.graphics.vector.ImageVector)

@OptIn(ExperimentalLayoutApi::class)
@Composable fun HomeScreen() {
    var tab by rememberSaveable { mutableIntStateOf(0) }; val holder = rememberSaveableStateHolder()
    val nav = LocalNav.current; LaunchedEffect(nav.tab) { nav.tab?.let { tab = it; nav.tab = null } }
    val tabs = listOf(Tab("Macro".let { tr(it, "Macros") }, Icons.Outlined.Bolt), Tab(tr("Variabili", "Variables"), Icons.Outlined.DataObject), Tab(tr("Registro", "Log"), Icons.Outlined.ReceiptLong), Tab(tr("Impostazioni", "Settings"), Icons.Outlined.Tune))
    BackHandler(tab != 0 && LocalIsTop.current) { tab = 0 }
    val body = @Composable { holder.SaveableStateProvider(tab) { when (tab) { 0 -> MacrosTab(); 1 -> VariablesTab(); 2 -> LogTab(); else -> SettingsTab() } } }
    if (LocalConfiguration.current.screenWidthDp >= 600) Row(Modifier.fillMaxSize()) {
        NavigationRail(containerColor = MaterialTheme.colorScheme.surfaceContainer, windowInsets = WindowInsets.safeDrawing.only(WindowInsetsSides.Vertical + WindowInsetsSides.Start)) { Spacer(Modifier.weight(1f)); tabs.forEachIndexed { i, t -> NavigationRailItem(tab == i, { tab = i }, { Icon(t.icon, null) }, label = { Text(t.label) }) }; Spacer(Modifier.weight(1f)) }
        Box(Modifier.weight(1f).consumeWindowInsets(WindowInsets.safeDrawing.only(WindowInsetsSides.Start))) { body() }
    } else {
        val ime = WindowInsets.isImeVisible
        Column(Modifier.fillMaxSize()) {
            Box(Modifier.weight(1f).then(if (ime) Modifier else Modifier.consumeWindowInsets(WindowInsets.navigationBars))) { body() }
            // Con la tastiera aperta la barra ruberebbe spazio ai risultati della ricerca.
            if (!ime) NavigationBar(containerColor = MaterialTheme.colorScheme.surfaceContainer) { tabs.forEachIndexed { i, t -> NavigationBarItem(tab == i, { tab = i }, { Icon(t.icon, null) }, label = { Text(t.label, maxLines = 1) }) } }
        }
    }
}

fun ago(t: Long, now: Long = System.currentTimeMillis()): String {
    val m = (now - t) / 60_000; val z = ZoneId.systemDefault(); val d = Instant.ofEpochMilli(t).atZone(z); val today = Instant.ofEpochMilli(now).atZone(z).toLocalDate(); val h = d.format(DateTimeFormatter.ofPattern("HH:mm"))
    return when { m < 1 -> tr("adesso", "just now"); m < 60 -> tr("$m min fa", "$m min ago"); d.toLocalDate() == today -> tr("oggi alle $h", "today at $h"); d.toLocalDate() == today.minusDays(1) -> tr("ieri alle $h", "yesterday at $h"); else -> d.format(DateTimeFormatter.ofPattern("dd/MM/yyyy")) + " " + h }
}

/** Apre l'editor, chiedendo prima cosa fare di un'eventuale bozza rimasta in sospeso. */
@Composable fun rememberOpenMacro(): (Macro, Boolean, Boolean) -> Unit {
    val nav = LocalNav.current; var pending by remember { mutableStateOf<Triple<Macro, Boolean, Boolean>?>(null) }
    fun go(x: Triple<Macro, Boolean, Boolean>) { Drafts.open(x.first, x.second, x.third); if (nav.top.route == Route.Templates) nav.replace(Route.Editor) else nav.push(Route.Editor) }
    pending?.let { p ->
        val d = Drafts.current.collectAsStateWithLifecycle().value
        AlertDialog({ pending = null }, title = { Text(tr("Hai una bozza non salvata", "You have an unsaved draft")) }, text = { Text(tr("«${d?.macro?.name?.ifBlank { "Senza nome" }}» ha modifiche non salvate. Vuoi riprenderla o scartarla?", "“${d?.macro?.name?.ifBlank { "Unnamed" }}” has unsaved changes. Resume or discard it?")) },
            confirmButton = { Button({ pending = null; nav.push(Route.Editor) }) { Text(tr("Riprendi la bozza", "Resume draft")) } }, dismissButton = { TextButton({ pending = null; go(p) }) { Text(tr("Scarta la bozza", "Discard draft"), color = MaterialTheme.colorScheme.error) } })
    }
    return { m, new, template -> val x = Triple(m, new, template); if (Drafts.current.value?.dirty == true) pending = x else go(x) }
}

@Composable private fun MacrosTab() {
    val nav = LocalNav.current; val say = LocalSay.current; val c = LocalContext.current; val open = rememberOpenMacro(); val share = rememberExporter(); val import = rememberImporter()
    val macros by Store.macros.collectAsStateWithLifecycle(); val running by Engine.runningIds.collectAsStateWithLifecycle(); val s by Store.settings.collectAsStateWithLifecycle(); val log by Store.log.collectAsStateWithLifecycle(); val draft by Drafts.current.collectAsStateWithLifecycle()
    val active = (s["active"] ?: "true") == "true"; val folded = remember(s["ui_folded"]) { s["ui_folded"].orEmpty().split("\n").filter { it.isNotEmpty() }.toSet() }
    var q by rememberSaveable { mutableStateOf("") }; val tick = Access.tick.intValue
    val missing by produceState(emptyMap<String, Set<Need>>(), macros, tick, s) { value = withContext(Dispatchers.Default) { val bad = Need.entries.filterNot { Needs.ok(c, it) }.toSet(); macros.associate { it.id to (it.needs() intersect bad) } } }
    val last = remember(log, running) { log.filter { it.msg.startsWith("▶") }.associate { it.macro to it.t } }
    fun setActive(on: Boolean) { Store.setSetting("active", on.toString()); if (!on) say(tr("Macro in pausa: nessun trigger viene ascoltato", "Macros paused: no triggers are being listened to")) }

    Page(tr("Macro", "Macros"), null, actions = {
        Switch(active, { setActive(it) }, Modifier.semantics { contentDescription = tr("Interruttore generale delle macro", "Master switch for macros") })
        OverflowMenu(tr("Altre opzioni", "More options")) { listOf(
            MenuEntry(tr("Modelli pronti", "Templates"), Icons.Outlined.AutoAwesomeMotion) { nav.push(Route.Templates) }, MenuEntry(tr("Importa da file", "Import from file"), Icons.Outlined.FileOpen) { import.file() }, MenuEntry(tr("Importa dagli appunti", "Import from clipboard"), Icons.Outlined.ContentPaste) { import.clipboard() },
            MenuEntry(tr("Ferma tutte le macro in esecuzione", "Stop all running macros"), Icons.Outlined.Stop, enabled = running.isNotEmpty()) { Engine.cancelAll() },
        ) }
    }, fab = { if (macros.isNotEmpty()) ExtendedFloatingActionButton({ open(Macro(), true, false) }, containerColor = MaterialTheme.colorScheme.primaryContainer, contentColor = MaterialTheme.colorScheme.onPrimaryContainer) { Icon(Icons.Outlined.Add, null); Spacer(Modifier.width(10.dp)); Text(tr("Nuova macro", "New macro")) } },
        subtitle = if (macros.isEmpty()) null else if (!active) tr("In pausa", "Paused") else macros.count { it.enabled }.let { n -> tr("$n attive su ${macros.size}", "$n of ${macros.size} enabled") }) { pad ->
        val words = q.trim().lowercase().split(" ").filter { it.isNotEmpty() }
        val groups = remember(macros, q) { macros.filter { m -> words.all { w -> w in m.name.lowercase() || w in m.category.lowercase() || w in m.description.lowercase() || m.typed().any { x -> Registry.get(x.kind, x.node.type)?.let { w in it.it.lowercase() || w in it.en.lowercase() } == true } } }.sortedBy { it.name.lowercase() }.groupBy { it.category.trim() }.toSortedMap(compareBy({ it.isEmpty() }, { it.lowercase() }, { it })) }
        PageList(pad, extraBottom = 96.dp) {
            item("banner") { Column {
                if (!active) Notice(Icons.Outlined.PauseCircle, tr("Le macro sono in pausa", "Macros are paused"), tr("Finché non le riattivi, nessun trigger viene ascoltato.", "No triggers are listened to until you resume them."), tr("Riattiva", "Resume")) { setActive(true) }
                draft?.takeIf { it.dirty && nav.stack.none { e -> e.route == Route.Editor } }?.let { d -> Notice(Icons.Outlined.EditNote, tr("Bozza non salvata", "Unsaved draft"), d.macro.name.ifBlank { tr("Macro senza nome", "Unnamed macro") }, tr("Riprendi", "Resume"), tr("Scarta", "Discard") to { Drafts.close() }) { nav.push(Route.Editor) } }
                SetupNotice(s["setup_done"] == "true")
            } }
            if (macros.isEmpty()) emptyMacros { open(it, true, true) }
            else {
                item("search") { SearchBox(q, tr("Cerca per nome, categoria o blocco", "Search by name, category or block"), Modifier.padding(bottom = 4.dp)) { q = it } }
                if (groups.isEmpty()) item("none") { Empty(tr("Nessuna macro trovata", "No macros found"), tr("Nessun risultato per «$q».", "No results for “$q”."), Icons.Outlined.SearchOff) { OutlinedButton({ q = "" }) { Text(tr("Cancella ricerca", "Clear search")) } } }
                for ((cat, list) in groups) {
                    val key = cat.ifEmpty { "\u0000" }; val shut = key in folded && words.isEmpty(); val flat = groups.size == 1 && cat.isEmpty()
                    if (!flat) item("c:$cat") {
                        Row(Modifier.animateItem().fillMaxWidth().clip(MaterialTheme.shapes.small).clickable(enabled = words.isEmpty()) { Store.setSetting("ui_folded", (if (shut) folded - key else folded + key).joinToString("\n")) }.heightIn(min = 52.dp).padding(start = 4.dp, top = 8.dp).semantics { heading(); stateDescription = if (shut) tr("compressa", "collapsed") else tr("espansa", "expanded") }, verticalAlignment = Alignment.CenterVertically) {
                            Text(cat.ifEmpty { tr("Senza categoria", "No category") }, style = MaterialTheme.typography.titleMedium); Spacer(Modifier.width(8.dp)); Text("${list.size}", color = MaterialTheme.colorScheme.onSurfaceVariant); Spacer(Modifier.weight(1f)); if (words.isEmpty()) Icon(if (shut) Icons.Outlined.ExpandMore else Icons.Outlined.ExpandLess, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    } else item("gap") { Spacer(Modifier.height(8.dp)) }
                    if (!shut) items(list, { "m:${it.id}" }) { m ->
                        MacroCard(m, m.id in running, Engine.lastRun[m.id] ?: last[m.name], missing[m.id].orEmpty(), active, Modifier.animateItem().padding(bottom = 10.dp), { open(m, false, false) }) { listOf(
                            if (m.id in running) MenuEntry(tr("Ferma", "Stop"), Icons.Outlined.Stop) { Engine.cancel(m.id) } else MenuEntry(tr("Esegui ora", "Run now"), Icons.Outlined.PlayArrow) { runNow(m, say) },
                            MenuEntry(tr("Duplica", "Duplicate"), Icons.Outlined.ContentCopy) { Store.put(ImportExport.remap(listOf(m), macros.mapTo(HashSet()) { it.name })[0].copy(enabled = false)); say(tr("Copia creata, disattivata", "Copy created, disabled")) },
                            MenuEntry(tr("Condividi", "Share"), Icons.Outlined.Share) { share(listOf(m), emptyMap(), false) },
                            MenuEntry(tr("Elimina", "Delete"), Icons.Outlined.Delete, danger = true) { Engine.cancel(m.id); Store.delete(m.id); say(tr("«${m.name}» eliminata", "“${m.name}” deleted"), tr("Annulla", "Undo")) { Store.put(m) } },
                        ) }
                    }
                }
            }
        }
    }
}

fun runNow(m: Macro, say: Say) {
    val why = tr("Avvio manuale", "Manual run")
    if (Engine.start(m, Scope(m, Event("manual", mapOf("trigger_that_fired" to why))), why) != null) say(tr("Avviata", "Started")) else say(tr("Non avviata: controlla il registro", "Not started: check the log"))
}

@Composable fun Notice(icon: androidx.compose.ui.graphics.vector.ImageVector, title: String, text: String, action: String, other: Pair<String, () -> Unit>? = null, run: () -> Unit) = Panel(Modifier.padding(bottom = 12.dp), MaterialTheme.colorScheme.tertiaryContainer) {
    Row(Modifier.padding(start = 16.dp, end = 16.dp, top = 14.dp)) { Icon(icon, null); Spacer(Modifier.width(12.dp)); Column { Text(title, style = MaterialTheme.typography.titleSmall); Text(text, style = MaterialTheme.typography.bodyMedium) } }
    Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp), Arrangement.End) { other?.let { TextButton(it.second) { Text(it.first) } }; TextButton(run) { Text(action) } }
}

@Composable private fun SetupNotice(done: Boolean) {
    val c = LocalContext.current; val nav = LocalNav.current; val t = Access.tick.intValue
    val notif = rememberOk(Need.NOTIF); val battery = remember(t) { batteryExempt(c) }
    if (done || notif && battery) return
    Notice(Icons.Outlined.TaskAlt, tr("Completa la configurazione", "Finish setting up"), when { !notif && !battery -> tr("Consenti le notifiche e togli il limite di batteria, così Android non ferma le macro.", "Allow notifications and lift the battery limit so Android does not stop your macros."); !notif -> tr("Consenti le notifiche per ricevere gli avvisi delle macro.", "Allow notifications to receive macro alerts."); else -> tr("Togli il limite di batteria, altrimenti Android può fermare le macro in background.", "Lift the battery limit, or Android may stop macros in the background.") },
        tr("Configura", "Set up"), tr("Più tardi", "Not now") to { Store.setSetting("setup_done", "true") }) { nav.push(Route.Permissions) }
}

private fun LazyListScope.emptyMacros(use: (Macro) -> Unit) {
    item("empty") { val nav = LocalNav.current
        Column(Modifier.padding(top = 12.dp, bottom = 20.dp)) {
            Text(tr("Quando succede qualcosa, fai qualcos'altro", "When something happens, do something else"), style = MaterialTheme.typography.headlineMedium); Spacer(Modifier.height(16.dp))
            for (k in listOf(Triple(Kind.TRIGGER, tr("Trigger", "Trigger"), tr("ciò che avvia la macro", "what starts the macro")), Triple(Kind.CONSTRAINT, tr("Vincoli", "Constraints"), tr("quando è permesso che parta", "when it is allowed to run")), Triple(Kind.ACTION, tr("Azioni", "Actions"), tr("ciò che il telefono fa", "what the phone does"))))
                Row(Modifier.heightIn(min = 44.dp), verticalAlignment = Alignment.CenterVertically) { Box(Modifier.width(36.dp), Alignment.Center) { KindBadge(k.first, when (k.first) { Kind.TRIGGER -> Icons.Outlined.Sensors; Kind.CONSTRAINT -> Icons.Outlined.Schedule; else -> Icons.Outlined.Bolt }, size = 28.dp) }; Spacer(Modifier.width(12.dp)); Text(k.second, style = MaterialTheme.typography.titleSmall); Spacer(Modifier.width(8.dp)); Text(k.third, color = MaterialTheme.colorScheme.onSurfaceVariant) }
            Spacer(Modifier.height(16.dp)); val open = rememberOpenMacro()
            Button({ open(Macro(), true, false) }, Modifier.heightIn(min = 48.dp)) { Icon(Icons.Outlined.Add, null); Spacer(Modifier.width(8.dp)); Text(tr("Crea la prima macro", "Create your first macro")) }
            Heading(tr("Oppure parti da un modello", "Or start from a template"), Modifier.padding(top = 12.dp))
        }
    }
    items(Templates.all.take(5), { "t:${it.en}" }) { t -> TemplateCard(t, Modifier.padding(bottom = 10.dp)) { use(t.build()) } }
    item("all") { val nav = LocalNav.current; TextButton({ nav.push(Route.Templates) }, Modifier.heightIn(min = 48.dp)) { Text(tr("Vedi tutti i ${Templates.all.size} modelli", "See all ${Templates.all.size} templates")) } }
}

@Composable private fun MacroCard(m: Macro, running: Boolean, last: Long?, missing: Set<Need>, active: Boolean, modifier: Modifier, open: () -> Unit, menu: () -> List<MenuEntry>) {
    val warn = LocalPalette.current.warn; val live = m.enabled && active
    Panel(modifier, onClick = open) {
        Row(Modifier.padding(start = 16.dp, top = 8.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(m.name, style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis, color = if (live) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant)
                if (running) Row(verticalAlignment = Alignment.CenterVertically) { CircularProgressIndicator(Modifier.size(12.dp), strokeWidth = 2.dp); Spacer(Modifier.width(8.dp)); Text(tr("In esecuzione", "Running"), style = MaterialTheme.typography.bodySmall) }
                else Text(if (last != null) tr("Ultimo avvio ", "Last run ") + ago(last) else tr("Mai avviata", "Never run"), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Switch(m.enabled, { Store.setEnabled(m.id, it) }, Modifier.semantics { contentDescription = tr("Attiva ${m.name}", "Enable ${m.name}") })
            OverflowMenu(tr("Opzioni di ${m.name}", "Options for ${m.name}"), menu)
        }
        Circuit(m, Modifier.padding(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 12.dp), !live)
        if (missing.isNotEmpty() && m.enabled) Row(Modifier.padding(start = 16.dp, end = 16.dp, bottom = 12.dp), verticalAlignment = Alignment.CenterVertically) { Icon(Icons.Outlined.Lock, null, Modifier.size(16.dp), tint = warn); Spacer(Modifier.width(8.dp)); Text((if (missing.size == 1) tr("Manca un accesso: ", "Missing access: ") else tr("Mancano ${missing.size} accessi: ", "${missing.size} accesses missing: ")) + missing.joinToString(", ") { Needs.title(it) }, style = MaterialTheme.typography.bodySmall, color = warn, maxLines = 2, overflow = TextOverflow.Ellipsis) }
    }
}

/** La macro in miniatura: trigger, vincoli e azioni infilati sullo stesso filo, nell'ordine in cui agiscono. */
@Composable fun Circuit(m: Macro, modifier: Modifier = Modifier, off: Boolean = false) {
    fun icon(k: Kind, n: Node) = Registry.get(k, n.type)?.cat?.icon ?: Icons.Outlined.Extension
    val t = m.triggers.filter { it.enabled }; val c = m.constraints.filter { it.enabled }; val a = m.actions.filter { it.enabled }
    val nodes = t.take(3).map { Kind.TRIGGER to icon(Kind.TRIGGER, it) } + c.take(2).map { Kind.CONSTRAINT to icon(Kind.CONSTRAINT, it) } + a.take(4).map { Kind.ACTION to icon(Kind.ACTION, it) }
    val more = t.size + c.size + a.size - nodes.size; val wire = MaterialTheme.colorScheme.outlineVariant
    val say = tr("${t.size} trigger, ${c.size} vincoli, ${a.size} azioni", "${t.size} triggers, ${c.size} constraints, ${a.size} actions")
    if (nodes.isEmpty()) { Text(tr("Ancora nessun blocco", "No blocks yet"), modifier, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant); return }
    Row(modifier.clearAndSetSemantics { contentDescription = say }, verticalAlignment = Alignment.CenterVertically) {
        Row(Modifier.drawBehind { drawLine(wire, Offset(4.dp.toPx(), size.height / 2), Offset(size.width - 4.dp.toPx(), size.height / 2), 2.dp.toPx()) }, Arrangement.spacedBy(8.dp), Alignment.CenterVertically) { nodes.forEach { (k, i) -> Box(Modifier.size(28.dp), Alignment.Center) { KindBadge(k, i, size = 26.dp, off = off) } } }
        if (more > 0) Text("+$more", Modifier.padding(start = 8.dp), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable fun TemplateCard(t: Template, modifier: Modifier = Modifier, use: () -> Unit) = Panel(modifier, onClick = use) {
    Column(Modifier.padding(16.dp)) { Text(t.title, style = MaterialTheme.typography.titleMedium); Text(t.desc, Modifier.padding(top = 2.dp, bottom = 12.dp), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant); Circuit(remember(t) { t.build() }) }
}

@Composable fun TemplatesScreen() {
    val nav = LocalNav.current; val open = rememberOpenMacro()
    Page(tr("Modelli pronti", "Templates"), { nav.pop() }) { pad ->
        PageList(pad, gap = 10.dp) {
            item { Text(tr("Il modello si apre nell'editor: controllalo, completa i campi e salvalo.", "The template opens in the editor: review it, fill in the fields and save it."), Modifier.padding(bottom = 6.dp), color = MaterialTheme.colorScheme.onSurfaceVariant) }
            items(Templates.all, { it.en }) { t -> TemplateCard(t) { open(t.build(), true, true) } }
        }
    }
}
