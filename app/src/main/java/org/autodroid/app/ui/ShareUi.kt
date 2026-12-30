package org.autodroid.app.ui

import android.content.*
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.*
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import java.io.File
import kotlinx.coroutines.*
import kotlinx.serialization.json.JsonElement
import org.autodroid.app.core.*
import org.autodroid.app.engine.Needs

/** Provider dedicato: espone soltanto la cartella dei file da condividere. */
class ExportProvider : FileProvider()

private fun fileName(l: List<Macro>, sc: List<Scene>) = (if (l.size == 1) l[0].name else if (l.isEmpty() && sc.size == 1) sc[0].name else "autodroid-" + java.time.LocalDate.now()).replace(Regex("[^\\p{L}\\p{N} _-]"), "").trim().take(60).ifEmpty { "macro" } + ".json"

/** Le scene usate dalle macro partono sempre con loro; [scenes] ne aggiunge altre, anche senza macro. [save] vero salva un file, altrimenti apre la condivisione. */
fun interface Exporter { fun run(macros: List<Macro>, vars: Map<String, JsonElement>, save: Boolean, scenes: List<Scene>) }
operator fun Exporter.invoke(macros: List<Macro>, vars: Map<String, JsonElement>, save: Boolean, scenes: List<Scene> = emptyList()) = run(macros, vars, save, scenes)
@Composable fun rememberExporter(): Exporter {
    val c = LocalContext.current; val say = LocalSay.current; val scope = rememberCoroutineScope()
    // Il contenuto passa da un file: la scelta della destinazione può terminare il processo.
    val pending = remember { File(c.cacheDir, "export/pending.json") }; var ask by remember { mutableStateOf<Triple<Exported, String, Boolean>?>(null) }
    val saver = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri: Uri? ->
        if (uri != null) scope.launch {
            val r = withContext(Dispatchers.IO) { runCatching { val o = c.contentResolver.openOutputStream(uri, "wt") ?: error(tr("file non scrivibile", "file is not writable")); o.use { out -> pending.inputStream().use { it.copyTo(out) } } } }
            r.onSuccess { say(tr("File salvato", "File saved")) }.onFailure { say(tr("File non salvato", "File not saved") + ": ${it.message}") }
        }
    }
    fun go(e: Exported, name: String, save: Boolean) { scope.launch {
        val f = File(c.cacheDir, "export/${if (save) "pending.json" else name}")
        val r = withContext(Dispatchers.IO) { runCatching { f.parentFile!!.let { d -> d.deleteRecursively(); d.mkdirs() }; f.writeText(e.json) } }
        if (r.isFailure) { say(tr("Esportazione non riuscita", "Export failed") + ": ${r.exceptionOrNull()?.message}"); return@launch }
        if (save) saver.launch(name) else {
            val uri = FileProvider.getUriForFile(c, "${c.packageName}.export", f)
            val i = Intent(Intent.ACTION_SEND).setType("application/json").putExtra(Intent.EXTRA_STREAM, uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION); i.clipData = ClipData.newRawUri(null, uri)
            if (!c.open(Intent.createChooser(i, null))) say(tr("Nessuna app può ricevere il file", "No app can receive the file"))
        }
    } }
    ask?.let { (e, n, s) ->
        fun list(l: List<String>) = l.distinct().let { x -> x.take(12).joinToString("\n") + if (x.size > 12) "\n…" else "" }
        val t = listOfNotNull(
            if (e.redacted.isEmpty()) null else tr("Per sicurezza questi campi vengono esportati vuoti e andranno reinseriti:", "For safety these fields are exported empty and must be entered again:") + "\n\n" + list(e.redacted),
            if (e.review.isEmpty()) null else tr("Qui il testo è libero e potrebbe contenere password o token. Controlla prima di condividere:", "These contain free text that may include passwords or tokens. Check before sharing:") + "\n\n" + list(e.review))
        Confirm(if (e.redacted.isEmpty()) tr("Prima di esportare", "Before exporting") else tr("Credenziali rimosse", "Credentials removed"), t.joinToString("\n\n"), if (s) tr("Salva file", "Save file") else tr("Condividi", "Share"), onDismiss = { ask = null }) { go(e, n, s) }
    }
    return Exporter { l, v, save, sc -> val all = (sc + usedScenes(l, Store.scenes.value)).distinctBy { it.id }; val e = ImportExport.export(l, v, all); val n = fileName(l, all); if (e.redacted.isEmpty() && e.review.isEmpty()) go(e, n, save) else ask = Triple(e, n, save) }
}

class Importer(val file: () -> Unit, val clipboard: () -> Unit)
private fun importFile(c: Context) = File(c.cacheDir, "import.json")

@Composable fun rememberImporter(): Importer {
    val c = LocalContext.current; val nav = LocalNav.current; val say = LocalSay.current; val scope = rememberCoroutineScope()
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri != null) scope.launch {
            val r = withContext(Dispatchers.IO) { runCatching { (c.contentResolver.openInputStream(uri) ?: error(tr("file non leggibile", "file is not readable"))).use { i ->
                importFile(c).outputStream().use { o -> val b = ByteArray(65536); var n = 0L; while (true) { val k = i.read(b); if (k < 0) break; n += k; if (n > 4L * ImportExport.MAX_CHARS) error(tr("il file è troppo grande", "the file is too large")); o.write(b, 0, k) } }
            } } }
            r.onSuccess { nav.push(Route.Import) }.onFailure { say(tr("Impossibile leggere il file", "Cannot read the file") + ": ${it.message}") }
        }
    }
    return Importer({ try { pick.launch(arrayOf("application/json", "text/plain", "application/octet-stream", "*/*")) } catch (e: ActivityNotFoundException) { say(tr("Nessun selettore di file disponibile", "No file picker available")) } }) {
        val s = c.getSystemService(ClipboardManager::class.java).primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(c)?.toString().orEmpty()
        if (s.isBlank()) say(tr("Gli appunti sono vuoti", "The clipboard is empty")) else { importFile(c).writeText(s); nav.push(Route.Import) }
    }
}

@Composable fun ImportScreen() {
    val c = LocalContext.current; val nav = LocalNav.current; val say = LocalSay.current; var over by rememberSaveable { mutableStateOf(false) }
    val res by produceState<Result<ImportPreview>?>(null) { value = withContext(Dispatchers.Default) { runCatching { ImportExport.prepare(ImportExport.parse(importFile(c).readText()), Store.macros.value, Store.globals.value.keys, Store.scenes.value) } } }
    val p = res?.getOrNull()
    var skip by remember { mutableStateOf(emptySet<String>()) }
    Page(tr("Importa", "Import"), { nav.pop() }) { pad ->
        if (res == null) { Box(Modifier.fillMaxSize(), Alignment.Center) { CircularProgressIndicator() }; return@Page }
        PageList(pad, gap = 12.dp) {
            if (p == null) { item { Empty(tr("Impossibile importare", "Cannot import"), res?.exceptionOrNull()?.message ?: "", Icons.Outlined.ErrorOutline) { Button({ nav.pop() }) { Text(tr("Torna indietro", "Go back")) } } }; return@PageList }
            if (p.macros.isNotEmpty()) item { Text(tr("Le macro importate restano disattivate: controllale e attivale tu.", "Imported macros stay disabled: review them and enable them yourself."), color = MaterialTheme.colorScheme.onSurfaceVariant) }
            if (p.sensitive.isNotEmpty()) item { Panel(color = MaterialTheme.colorScheme.errorContainer) { Column(Modifier.padding(16.dp)) {
                Text(tr("Controlla questi blocchi", "Check these blocks"), style = MaterialTheme.typography.titleMedium); Text(tr("Possono inviare dati, costare denaro o eseguire codice. Importale solo se ti fidi di chi ha creato il file.", "They can send data, cost money or run code. Import them only if you trust whoever made the file."))
                for (u in p.sensitive) { Spacer(Modifier.height(12.dp)); Text("${u.label} (${u.macro})", style = MaterialTheme.typography.titleSmall); if (u.detail.isNotEmpty()) LongDetail(u.detail) }
            } } }
            if (p.macros.isNotEmpty()) item { Panel { p.macros.forEachIndexed { i, m -> if (i > 0) Divide()
                Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 8.dp, top = 12.dp, bottom = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) { Text(m.name, style = MaterialTheme.typography.titleSmall); if (m.description.isNotBlank()) Text(m.description, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 3, overflow = TextOverflow.Ellipsis); Spacer(Modifier.height(8.dp)); Circuit(m) }
                    if (p.macros.size > 1) Checkbox(m.id !in skip, { on -> skip = if (on) skip - m.id else skip + m.id })
                } } } }
            val scenes = p.scenesWithout(skip)
            if (scenes.isNotEmpty()) item { Info(tr("Scene che verranno aggiunte", "Scenes that will be added"), scenes.joinToString("\n") { s -> val n = s.flat().size; "${s.name} (" + (if (n == 1) tr("1 elemento", "1 item") else tr("$n elementi", "$n items")) + ")" }) }
            if (p.badScenes > 0) item { Info(tr("Scene non leggibili", "Unreadable scenes"), if (p.badScenes == 1) tr("Una scena del file è danneggiata o troppo grande e non verrà importata.", "One scene in the file is damaged or too large and will not be imported.") else tr("${p.badScenes} scene del file sono danneggiate o troppo grandi e non verranno importate.", "${p.badScenes} scenes in the file are damaged or too large and will not be imported."), true) }
            if (p.missingScenes.isNotEmpty()) item { Info(tr("Scene citate ma non presenti", "Referenced scenes not found"), p.missingScenes.joinToString("\n") { sceneName(it) }, true) }
            if (p.needs.isNotEmpty()) item { Info(tr("Accessi richiesti", "Access required"), p.needs.sorted().joinToString("\n") { Needs.title(it) }) }
            if (p.unknown.isNotEmpty()) item { Info(tr("Blocchi non disponibili in questa versione", "Blocks unavailable in this version"), p.unknown.joinToString(", "), true) }
            if (p.missingMacros.isNotEmpty()) item { Info(tr("Macro citate ma non presenti", "Referenced macros not found"), p.missingMacros.joinToString(", "), true) }
            if (p.missingVars.isNotEmpty()) item { Info(tr("Variabili usate ma non definite", "Variables used but not defined"), p.missingVars.joinToString(", "), true) }
            if (p.newVars.isNotEmpty()) item { Info(tr("Nuove variabili globali", "New global variables"), p.newVars.entries.joinToString("\n") { "${it.key} = " + if (isSecretKey(it.key)) "••••" else it.value.toValue().show().take(80) }) }
            if (p.clashingVars.isNotEmpty()) item { Panel { SwitchLine(tr("Sostituisci le variabili già presenti", "Replace existing variables"), p.clashingVars.keys.joinToString(", "), over) { over = it } } }
            item { val l = p.macros.filter { it.id !in skip }
                Button({
                    scenes.forEach { Store.putScene(it) }; l.forEach { Store.put(it) }; p.newVars.forEach { (k, v) -> Store.setGlobal(k, v.toValue()) }; if (over) p.clashingVars.forEach { (k, v) -> Store.setGlobal(k, v.toValue()) }
                    importFile(c).delete(); nav.home(if (l.isEmpty() && scenes.isEmpty()) 1 else 0); say(if (l.isEmpty() && scenes.isNotEmpty()) tr("Scene importate: le trovi nelle impostazioni", "Scenes imported: find them in settings") else if (l.isEmpty()) tr("Variabili importate", "Variables imported") else if (l.size == 1) tr("Macro importata, disattivata", "Macro imported, disabled") else tr("${l.size} macro importate, disattivate", "${l.size} macros imported, disabled"))
                }, Modifier.fillMaxWidth().heightIn(min = 52.dp), enabled = l.isNotEmpty() || p.macros.isEmpty()) { Text(if (p.macros.isEmpty() && scenes.isNotEmpty()) (if (p.newVars.isEmpty() && p.clashingVars.isEmpty()) tr("Importa le scene", "Import scenes") else tr("Importa scene e variabili", "Import scenes and variables")) else if (p.macros.isEmpty()) tr("Importa le variabili", "Import variables") else if (l.size == 1) tr("Importa la macro", "Import macro") else tr("Importa ${l.size} macro", "Import ${l.size} macros")) }
            }
        }
    }
}
/** Mai troncare in silenzio: un comando può nascondere la parte pericolosa dopo molte righe innocue. */
@Composable private fun LongDetail(s: String) {
    var all by remember(s) { mutableStateOf(false) }
    Text(if (all) s else s.take(1500), style = MaterialTheme.typography.bodySmall, fontFamily = Mono)
    if (!all && s.length > 1500) TextButton({ all = true }) { Text(tr("Il testo continua: mostra gli altri ${s.length - 1500} caratteri", "There is more text: show the other ${s.length - 1500} characters"), color = MaterialTheme.colorScheme.error) }
}
@Composable private fun Info(t: String, s: String, warn: Boolean = false) = Panel { Column(Modifier.padding(16.dp)) { Text(t, style = MaterialTheme.typography.titleSmall, color = if (warn) LocalPalette.current.warn else Color.Unspecified); Text(s, Modifier.padding(top = 4.dp)) } }
