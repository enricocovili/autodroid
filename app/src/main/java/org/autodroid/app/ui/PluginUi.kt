package org.autodroid.app.ui

import android.app.Activity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.*
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.*
import org.autodroid.app.core.*
import org.autodroid.app.engine.ActionError
import org.autodroid.app.engine.Kit
import org.autodroid.app.engine.PluginChoice
import org.autodroid.app.engine.PluginHost

/** Scelta di un plugin installato e apertura della sua schermata di configurazione. Il valore cambia solo quando il plugin conferma. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable fun PluginField(d: Def?, value: String, onChange: (String) -> Unit) {
    val label = tr("Plugin", "Plugin"); val ref = remember(value) { PluginRef.orNull(value) }
    var open by rememberSaveable { mutableStateOf(false) }; var error by rememberSaveable { mutableStateOf<String?>(null) }
    // Plugin in corso di configurazione, senza i suoi valori: deve sopravvivere alla morte del processo mentre l'altra app è in primo piano.
    var pending by rememberSaveable { mutableStateOf("") }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
        val r = PluginRef.orNull(pending); pending = ""
        if (r != null && res.resultCode == Activity.RESULT_OK) try { onChange(PluginHost.edited(r, res.data).encode()); error = null } catch (e: PluginDataError) { error = e.message }
    }
    fun edit(r: PluginRef) {
        error = null
        try {
            val i = PluginHost.editIntent(r, Store.globals.value.keys + Drafts.current.value?.macro?.locals?.keys.orEmpty()); pending = r.copy(bundle = null, blurb = "", gives = emptyList()).encode(); launcher.launch(i)
        } catch (e: ActionError) { error = e.message } catch (e: PluginDataError) { error = e.message
        } catch (e: RuntimeException) { pending = ""; error = tr("La schermata del plugin non si apre", "The plugin's screen does not open") + ": ${e.message?.take(150) ?: e.javaClass.simpleName}" }
    }

    if (ref == null) BoxButton(if (value.isBlank()) tr("Scegli un plugin", "Choose a plugin") else PluginRef.label(value), label, Icons.Outlined.Extension, true) { open = true }
    else {
        val app by produceState(ref.pkg, ref.pkg) { this.value = withContext(Dispatchers.IO) { Kit.appName(ref.pkg) } }
        Panel {
            Line(ref.title, app + if (ref.blurb.isBlank()) "" else "\n${ref.blurb}", trailing = { AppIcon(ref.pkg, Modifier.size(38.dp)) })
            Row(Modifier.padding(start = 12.dp, end = 12.dp, bottom = 10.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (ref.bundle == null) Button({ edit(ref) }) { Text(tr("Configura", "Configure")) } else OutlinedButton({ edit(ref) }) { Text(tr("Configura", "Configure")) }
                TextButton({ open = true }) { Text(tr("Cambia plugin", "Change plugin")) }
            }
        }
        if (ref.bundle == null) Hint(tr("Manca la configurazione: le macro condivise non la contengono, perché può includere password.", "The configuration is missing: shared macros leave it out because it may include passwords."), true)
        if (ref.gives.isNotEmpty() && ref.bundle != null) Hint(tr("Valori che può restituire: ", "Values it can return: ") + ref.gives.joinToString(", "))
        if (d?.kind == Kind.ACTION && ref.bundle != null) Hint(tr("Nei campi del plugin puoi scrivere valori magici come {battery}, oppure %nome per una variabile, se il plugin li accetta.", "In the plugin's fields you can write magic values such as {battery}, or %name for a variable, if the plugin accepts them."))
    }
    error?.let { Hint(it, true) }

    if (open) ModalBottomSheet({ open = false }, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true), containerColor = MaterialTheme.colorScheme.surface) {
        val list by produceState<List<PluginChoice>?>(null) { this.value = withContext(Dispatchers.IO) { runCatching { PluginHost.installed(d?.kind) }.getOrDefault(emptyList()) } }
        Text(tr("Scegli un plugin", "Choose a plugin"), Modifier.padding(horizontal = 20.dp), style = MaterialTheme.typography.titleLarge)
        val l = list
        if (l == null) Box(Modifier.fillMaxWidth().padding(32.dp), Alignment.Center) { CircularProgressIndicator() }
        else if (l.isEmpty()) Text(tr("Nessuna app installata offre plugin Tasker o Locale adatti a questo blocco.", "No installed app offers Tasker or Locale plugins for this block."), Modifier.padding(20.dp))
        else LazyColumn(contentPadding = PaddingValues(top = 8.dp, bottom = 24.dp)) {
            items(l, { "${it.kind} ${it.pkg} ${it.activity}" }) { x ->
                Row(Modifier.fillMaxWidth().clickable(role = Role.Button) {
                    open = false
                    // Riscegliere lo stesso plugin non deve far perdere la configurazione già fatta.
                    edit(ref?.takeIf { it.pkg == x.pkg && it.activity == x.activity && it.kind == x.kind } ?: PluginRef(x.pkg, x.activity, x.kind, x.name))
                }.heightIn(min = 60.dp).padding(horizontal = 20.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                    AppIcon(x.pkg, Modifier.size(38.dp)); Spacer(Modifier.width(16.dp))
                    Column(Modifier.weight(1f)) { Text(x.name.ifEmpty { x.app }); Text(x.app + when { d?.kind != Kind.TRIGGER -> ""; x.kind == PluginRef.EVENT -> tr(" · evento", " · event"); else -> tr(" · stato", " · state") }, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                }
            }
        }
    }
}
