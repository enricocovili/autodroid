package org.autodroid.app.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.*
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.util.Locale
import org.autodroid.app.core.*
import org.autodroid.app.engine.*

private fun megabytes(b: Long) = "%.1f MB".format(if (Lang.italian) Locale.ITALIAN else Locale.ENGLISH, b / 1e6)

@Composable fun LanguageScreen() {
    val have by OcrData.installed.collectAsStateWithLifecycle(); val busy by OcrData.busy.collectAsStateWithLifecycle(); val error by OcrData.error.collectAsStateWithLifecycle()
    var add by rememberSaveable { mutableStateOf(false) }; var remove by remember { mutableStateOf<OcrLang?>(null) }
    LaunchedEffect(Unit) { OcrData.load() }
    SettingsForm(tr("Testo, traduzione e trascrizione", "Text, translation and transcription"), linkedMapOf("translate_url" to "", "translate_token" to "", "stt_url" to "", "stt_model" to "whisper-1", "stt_token" to ""), { f ->
        when {
            f["translate_url"]!!.let { it.isNotBlank() && !LanguageApi.valid(it) } || f["stt_url"]!!.let { it.isNotBlank() && !LanguageApi.valid(it) } -> tr("Gli indirizzi devono iniziare con https:// o http://", "Addresses must start with https:// or http://")
            f["stt_url"]!!.isNotBlank() && f["stt_model"]!!.isBlank() -> tr("Indica il modello per la trascrizione", "Enter the transcription model")
            else -> null
        }
    }) { get, set ->
        item { Heading(tr("Leggere il testo nelle immagini", "Reading text in pictures"), Modifier.padding(top = 0.dp)) }
        item { Text(tr("La lettura avviene sul telefono: le immagini non vengono inviate. Serve almeno una lingua, scaricata da GitHub dal progetto Tesseract.", "Reading happens on the phone: pictures are not sent anywhere. At least one language is needed, downloaded from the Tesseract project on GitHub."), Modifier.padding(bottom = 12.dp), color = MaterialTheme.colorScheme.onSurfaceVariant) }
        val shown = OcrLangs.all.filter { it.code in have || it.code in busy }.sortedBy { it.label }
        if (shown.isNotEmpty()) item { Panel(Modifier.padding(bottom = 12.dp)) { shown.forEachIndexed { i, l ->
            if (i > 0) Divide()
            Line(l.label, if (l.code in busy) tr("Scaricamento in corso", "Downloading") + ", ${megabytes(l.size)}" else "${l.code} · ${megabytes(l.size)}") { if (l.code in busy) CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 2.dp) else Act(Icons.Outlined.Delete, tr("Elimina", "Delete") + " ${l.label}") { remove = l } }
        } } }
        item { OutlinedButton({ add = true }) { Text(if (have.isEmpty()) tr("Scarica una lingua", "Download a language") else tr("Scarica un'altra lingua", "Download another language")) }; error?.let { Hint(it, true) }
            if (have.size > 2) Hint(tr("Con molte lingue insieme la lettura rallenta: nel blocco puoi sceglierne una sola.", "Reading slows down with many languages together: you can choose just one in the block.")) }

        item { Heading(tr("Traduzione", "Translation")) }
        item { Text(tr("Il testo da tradurre viene inviato al server indicato qui, compatibile con LibreTranslate, che puoi installare anche su un tuo computer. Se nel blocco scegli l'AI, viene inviato invece al servizio AI configurato.", "The text to translate is sent to the server set here, compatible with LibreTranslate, which you can also run on your own computer. If the block uses the AI, it is sent to the configured AI service instead."), Modifier.padding(bottom = 16.dp), color = MaterialTheme.colorScheme.onSurfaceVariant) }
        item { Plain("tu", tr("Server di traduzione", "Translation server"), get("translate_url"), "https://…", type = KeyboardType.Uri) { set("translate_url", it) } }
        item { Plain("tk", tr("Chiave del server di traduzione", "Translation server key"), get("translate_token"), tr("Facoltativa", "Optional"), secret = true, type = KeyboardType.Password) { set("translate_token", it) } }

        item { Heading(tr("Trascrizione", "Transcription"), Modifier.padding(top = 0.dp)) }
        item { Text(tr("Il file audio intero viene inviato al server indicato qui, compatibile con l'API di trascrizione di OpenAI (Whisper): può essere un servizio a pagamento o un tuo computer. Massimo 25 MB per file.", "The whole audio file is sent to the server set here, compatible with the OpenAI transcription API (Whisper): it can be a paid service or your own computer. Up to 25 MB per file."), Modifier.padding(bottom = 16.dp), color = MaterialTheme.colorScheme.onSurfaceVariant) }
        item { Plain("su", tr("Server di trascrizione", "Transcription server"), get("stt_url"), "http://192.168.1.10:8000", type = KeyboardType.Uri) { set("stt_url", it) } }
        item { Plain("sm", tr("Modello", "Model"), get("stt_model"), "whisper-1", type = KeyboardType.Uri) { set("stt_model", it) } }
        item { Plain("sk", tr("Chiave del server di trascrizione", "Transcription server key"), get("stt_token"), tr("Facoltativa", "Optional"), secret = true, type = KeyboardType.Password) { set("stt_token", it) } }
        if (listOf("translate_url", "stt_url").any { get(it).trim().startsWith("http://", true) }) item { Hint(tr("Con http:// testo, audio e chiave viaggiano in chiaro: usalo solo nella tua rete.", "With http:// text, audio and key travel unencrypted: use it only on your own network.")) }
    }
    if (add) AddLanguage(have, busy) { add = false }
    remove?.let { l -> Confirm(tr("Eliminare ${l.label}?", "Delete ${l.label}?"), tr("I blocchi che la usano daranno errore finché non la scarichi di nuovo.", "Blocks that use it will fail until you download it again."), tr("Elimina", "Delete"), danger = true, onDismiss = { remove = null }) { OcrData.delete(l) } }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable private fun AddLanguage(have: Set<String>, busy: Set<String>, close: () -> Unit) = ModalBottomSheet(close, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true), containerColor = MaterialTheme.colorScheme.surface) {
    var q by rememberSaveable { mutableStateOf("") }
    Column(Modifier.fillMaxHeight(.92f).imePadding()) {
        Row(Modifier.padding(horizontal = 20.dp), verticalAlignment = Alignment.CenterVertically) { Text(tr("Scarica una lingua", "Download a language"), Modifier.weight(1f), style = MaterialTheme.typography.titleLarge); Button(close) { Text(tr("Fatto", "Done")) } }
        SearchBox(q, tr("Cerca per nome o codice", "Search by name or code"), Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) { q = it }
        val list = remember(q, have) { OcrLangs.all.filter { l -> l.code !in have && q.trim().let { l.label.contains(it, true) || l.code.contains(it, true) } }.sortedBy { it.label } }
        LazyColumn(Modifier.weight(1f), contentPadding = PaddingValues(bottom = 24.dp)) {
            if (list.isEmpty()) item { Text(tr("Nessuna lingua trovata", "No languages found"), Modifier.padding(20.dp)) }
            items(list, { it.code }) { l ->
                val on = l.code in busy
                Line(l.label, "${l.code} · ${megabytes(l.size)}", onClick = if (on) null else ({ OcrData.download(l) })) { if (on) CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 2.dp) else Icon(Icons.Outlined.Download, tr("Scarica", "Download"), tint = MaterialTheme.colorScheme.primary) }
            }
        }
    }
}
