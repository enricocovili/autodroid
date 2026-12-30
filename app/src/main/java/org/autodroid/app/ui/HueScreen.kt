package org.autodroid.app.ui

import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.catch
import org.autodroid.app.core.*
import org.autodroid.app.engine.*

private const val SEARCH_MS = 15_000L
private const val PRESS_MS = 60_000L

private fun reason(e: Throwable) = when (e) {
    is java.net.SocketTimeoutException, is java.net.ConnectException, is java.net.NoRouteToHostException -> tr("Il bridge non risponde: controlla che il telefono sia nella stessa rete", "The bridge is not responding: check that the phone is on the same network")
    is java.net.UnknownHostException -> tr("Indirizzo non trovato", "Address not found")
    else -> e.message?.take(200) ?: e.javaClass.simpleName
}

@Composable fun HueScreen() {
    val nav = LocalNav.current; val c = LocalContext.current; val say = LocalSay.current; val scope = rememberCoroutineScope()
    val s by Store.settings.collectAsStateWithLifecycle(); val model by Hue.model.collectAsStateWithLifecycle()
    val linked = s["hue_token"].orEmpty().isNotEmpty() && s["hue_host"].orEmpty().isNotEmpty()
    var err by remember { mutableStateOf<String?>(null) }; var forget by rememberSaveable { mutableStateOf(false) }
    var searching by remember { mutableStateOf(false) }; val found = remember { mutableStateListOf<HueFound>() }; var typed by rememberSaveable { mutableStateOf("") }
    var pairing by remember { mutableStateOf<Job?>(null) }; var press by remember { mutableStateOf(false) }; var round by remember { mutableIntStateOf(0) }

    fun connect(text: String) {
        val host = Hue.host(text) ?: run { err = tr("Scrivi solo l'indirizzo del bridge, per esempio 192.168.1.20", "Enter only the bridge address, for example 192.168.1.20"); return }
        err = null; press = false
        pairing = scope.launch {
            try {
                val (cfg, info) = withContext(Dispatchers.IO) { Hue.meet(host) }
                press = true
                val key = withTimeoutOrNull(PRESS_MS) { var k: String? = null; while (k == null) { k = withContext(Dispatchers.IO) { Hue.pair(cfg) }; if (k == null) delay(1500) }; k }
                if (key == null) err = tr("Il pulsante non è stato premuto in tempo. Riprova.", "The button was not pressed in time. Try again.")
                else { Hue.save(cfg.copy(key = key), info); say(tr("Bridge collegato", "Bridge connected")) }
            } catch (e: CancellationException) { throw e } catch (e: Exception) { err = reason(e) } finally { pairing = null; press = false }
        }
    }
    LaunchedEffect(linked, round) {
        err = null
        if (linked) try { Hue.refresh() } catch (e: CancellationException) { throw e } catch (e: Exception) { err = reason(e) }
        else { found.clear(); searching = true; try { withTimeoutOrNull(SEARCH_MS) { hueBridges(c).catch { err = reason(it) }.collect { b -> if (found.none { it.host == b.host }) found += b } } } finally { searching = false } }
    }

    Page("Philips Hue", { nav.pop() }) { pad -> PageList(pad) {
        item { Text(tr("AutoDroid parla direttamente con il bridge nella rete di casa, senza account e senza passare da Internet. Fuori casa le luci non sono raggiungibili.", "AutoDroid talks directly to the bridge on your home network, with no account and without going through the Internet. Lights cannot be reached when you are away."), Modifier.padding(bottom = 16.dp), color = MaterialTheme.colorScheme.onSurfaceVariant) }
        if (linked) {
            item { Panel {
                Line(s["hue_name"].orEmpty().ifEmpty { "Hue Bridge" }, s["hue_host"].orEmpty() + s["hue_id"].orEmpty().let { if (it.isEmpty()) "" else " · $it" }, Icons.Outlined.Lightbulb); Divide()
                Line(tr("Aggiorna l'elenco", "Refresh the list"), if (err == null && model == null) tr("Lettura in corso…", "Reading…") else null, Icons.Outlined.Refresh, { round++ }); Divide()
                Line(tr("Dimentica questo bridge", "Forget this bridge"), tr("Serve anche per abbinarlo di nuovo o usarne un altro", "Also needed to pair it again or use another one"), Icons.Outlined.LinkOff, { forget = true })
            } }
            err?.let { e -> item { Hint(e, true) } }
            model?.let { m -> for ((kind, title) in listOf("light" to tr("Lampade", "Lights"), "group" to tr("Stanze e zone", "Rooms and zones"), "scene" to tr("Scene", "Scenes"), "motion" to tr("Sensori di movimento", "Motion sensors"), "button" to tr("Pulsanti", "Buttons"))) {
                val l = m.of(kind); if (l.isNotEmpty()) item(kind) { Heading("$title (${l.size})"); Panel { Column(Modifier.padding(horizontal = 16.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) { l.forEach { Text(it.name, style = MaterialTheme.typography.bodyMedium) } } } }
            } }
        } else if (pairing != null) item { Panel { Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(if (press) tr("Premi il pulsante rotondo sul bridge", "Press the round button on the bridge") else tr("Collegamento al bridge…", "Connecting to the bridge…"), style = MaterialTheme.typography.titleMedium)
            if (press) Text(tr("Hai un minuto. AutoDroid ricorderà il certificato di questo bridge e rifiuterà qualunque altro apparecchio che si presenti al suo posto.", "You have one minute. AutoDroid will remember this bridge's certificate and refuse any other device posing as it."), color = MaterialTheme.colorScheme.onSurfaceVariant)
            LinearProgressIndicator(Modifier.fillMaxWidth()); OutlinedButton({ pairing?.cancel() }) { Text(tr("Annulla", "Cancel")) }
        } } }
        else {
            item { Heading(tr("Bridge nella rete", "Bridges on the network"), Modifier.padding(top = 0.dp)); Panel {
                found.forEach { b -> Line(b.name.ifEmpty { "Hue Bridge" }, b.host, Icons.Outlined.Lightbulb, { connect(b.host) }) { Text(tr("Collega", "Connect"), color = MaterialTheme.colorScheme.primary) }; Divide() }
                if (searching) Line(tr("Ricerca in corso…", "Searching…"), null, Icons.Outlined.Search) { CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp) }
                else Line(tr("Cerca di nuovo", "Search again"), if (found.isEmpty()) tr("Nessun bridge trovato. Il telefono deve usare il Wi-Fi di casa.", "No bridge found. The phone must be on your home Wi-Fi.") else null, Icons.Outlined.Search, { round++ })
            } }
            item { Spacer(Modifier.height(20.dp)); Plain("host", tr("Oppure scrivi l'indirizzo", "Or enter the address"), typed, "192.168.1.20", type = KeyboardType.Uri) { typed = it }; Button({ connect(typed) }, enabled = typed.isNotBlank()) { Text(tr("Collega", "Connect")) } }
            err?.let { e -> item { Hint(e, true) } }
        }
    } }
    if (forget) Confirm(tr("Dimenticare il bridge?", "Forget the bridge?"), tr("Le macro che usano le luci Hue smetteranno di funzionare finché non ne abbini uno. L'autorizzazione resta sul bridge: puoi rimuoverla dall'app Philips Hue.", "Macros using Hue lights stop working until you pair one again. The authorisation stays on the bridge: you can remove it from the Philips Hue app."), tr("Dimentica", "Forget"), danger = true, onDismiss = { forget = false }) { Hue.forget() }
}

/** Scelta tra gli elementi veri del bridge. [kind] è il tipo di elemento, il valore salvato «id|nome». */
@Composable fun HueField(label: String, kind: String, v: String, onChange: (String) -> Unit) {
    val ok = rememberOk(Need.HUE); val model by Hue.model.collectAsStateWithLifecycle(); var err by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(ok) { if (ok && Hue.model.value == null) try { err = null; Hue.refresh() } catch (e: CancellationException) { throw e } catch (e: Exception) { err = reason(e) } }
    val l = model?.of(kind).orEmpty(); val cur = if (v.isBlank()) null else model?.find(kind, v)
    SelectBox(label, cur?.let { "${it.id}|${it.name}" } ?: v, listOf("" to tr("Nessuna scelta", "None selected")) + l.map { "${it.id}|${it.name}" to it.name } + (if (v.isNotBlank() && cur == null) listOf(v to v.substringAfter('|')) else emptyList()), onPick = onChange)
    when {
        !ok -> Hint(tr("Collega il bridge nelle impostazioni per scegliere dall'elenco.", "Connect the bridge in the settings to choose from the list."))
        err != null -> Hint(err!!, true)
        v.isNotBlank() && model != null && cur == null -> Hint(tr("Questo elemento non esiste più sul bridge: scegline un altro.", "This item no longer exists on the bridge: choose another one."), true)
        model != null && l.isEmpty() -> Hint(tr("Il bridge non ha elementi di questo tipo.", "The bridge has no items of this kind."))
    }
}
