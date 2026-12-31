package org.autodroid.app.ui

import android.content.Intent
import android.provider.Settings
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.OpenInNew
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.util.Locale
import kotlin.math.roundToInt
import kotlinx.coroutines.*
import org.autodroid.app.core.*
import org.autodroid.app.engine.*

/** Voce e velocità della lettura ad alta voce. Toccare una voce la sceglie e la fa sentire. */
@Composable fun VoiceScreen() {
    val nav = LocalNav.current; val c = LocalContext.current; val say = LocalSay.current; val scope = rememberCoroutineScope(); val s by Store.settings.collectAsStateWithLifecycle(); val tick = Access.tick.intValue
    var lang by rememberSaveable { mutableStateOf(AssistActivity.language().substringBefore('-')) }
    var all by remember { mutableStateOf<List<SpeechVoice>?>(null) }; var error by remember { mutableStateOf("") }; var step by remember { mutableStateOf<Pair<Int, Int>?>(null) }
    val ui = if (Lang.italian) Locale.ITALIAN else Locale.ENGLISH; val chosen = s[Voices.key(lang)].orEmpty(); var speed by remember { mutableFloatStateOf(s["tts_speed"]?.toFloatOrNull() ?: 1f) }
    LaunchedEffect(tick, lang) {
        try { error = ""; val l = Voice.list(); all = l; Voice.measure(l.filter { it.lang == lang }) { i, n -> step = i to n } } catch (e: CancellationException) { throw e } catch (e: Exception) { error = e.message ?: e.toString() } finally { step = null }
    }
    fun country(v: SpeechVoice) = Locale.Builder().setRegion(v.country.takeIf { Regex("[A-Za-z]{2}|[0-9]{3}").matches(it) }).build().getDisplayCountry(ui)
    var playing by remember { mutableStateOf<Job?>(null) }
    fun play(name: String) { playing?.cancel(); playing = scope.launch {
        if (Voice.muted()) say(tr("Il volume multimediale è a zero", "Media volume is at zero"))
        try { Voice.preview(Locale.forLanguageTag(lang), name) } catch (e: CancellationException) { throw e } catch (e: Exception) { say(e.message ?: e.toString()) }
    } }
    /** Zittisce solo la prova: una macro potrebbe star leggendo. */
    fun hush() { if (playing != null) { playing?.cancel(); playing = null; Voice.stop() } }
    DisposableEffect(Unit) { onDispose { hush() } }
    Page(tr("Lettura ad alta voce", "Reading aloud"), { nav.pop() }) { pad -> PageList(pad) {
        item { Text(tr("Vale per il blocco «Leggi ad alta voce» e per le risposte dell'assistente. Le voci sono quelle del motore di sintesi del telefono.", "Applies to the “Speak text” block and to the assistant's replies. The voices come from the phone's speech engine."), Modifier.padding(bottom = 16.dp), color = MaterialTheme.colorScheme.onSurfaceVariant) }
        val l = all
        if (l != null && l.isNotEmpty()) {
            item {
                val shown = "%.1f×".format(ui, speed)
                Labeled(tr("Velocità", "Speed") + ": $shown") { Slider(speed, { speed = (it * 10).roundToInt() / 10f }, Modifier.semantics { contentDescription = tr("Velocità", "Speed"); stateDescription = shown }, valueRange = .5f..2f, steps = 14, onValueChangeFinished = { Store.setSetting("tts_speed", speed.toString()); play(chosen) }) }
            }
            item { Labeled(tr("Lingua", "Language")) {
                SelectBox(tr("Lingua", "Language"), lang, (l.filter { it.ready }.map { it.lang } + lang).distinct().map { it to Locale.forLanguageTag(it).getDisplayLanguage(ui).replaceFirstChar { x -> x.titlecase(ui) } }.sortedBy { it.second }) { hush(); lang = it }
            } }
            item { Panel { VoiceLine(tr("Automatica", "Automatic"), tr("Quella predefinita del telefono", "The phone's default"), chosen.isEmpty()) { Store.setSetting(Voices.key(lang), ""); play("") } } }
            val busy = step
            if (busy != null) item { Column(Modifier.padding(vertical = 20.dp)) {
                Text(tr("Distinguo le voci maschili da quelle femminili: ${busy.first + 1} di ${busy.second}", "Telling male voices from female ones: ${busy.first + 1} of ${busy.second}"), style = MaterialTheme.typography.bodyMedium); Spacer(Modifier.height(10.dp))
                LinearProgressIndicator({ busy.first.toFloat() / busy.second }, Modifier.fillMaxWidth())
            } } else {
                val mine = l.filter { it.lang == lang && it.ready }.sortedWith(compareBy({ country(it) }, { Voices.twin(it.name) }, { it.online })); val groups = mine.groupBy { Voice.known(it.name).orEmpty() }
                for ((g, title, one) in listOf(Triple(Voices.FEMALE, tr("Femminili", "Female"), tr("Voce femminile", "Female voice")), Triple(Voices.MALE, tr("Maschili", "Male"), tr("Voce maschile", "Male voice")), Triple("", tr("Altre", "Other"), tr("Voce", "Voice")))) {
                    val v = groups[g] ?: continue; val numbers = v.map { Voices.twin(it.name) }.distinct()
                    item(g) { Heading(title); Panel { v.forEachIndexed { i, x ->
                        if (i > 0) Divide()
                        VoiceLine("$one ${numbers.indexOf(Voices.twin(x.name)) + 1}", listOf(country(x), if (x.online) tr("online: il testo passa dai server del motore", "online: the text goes through the engine's servers") else tr("sul telefono", "on the phone")).filter { it.isNotEmpty() }.joinToString(" · "), x.name == chosen) { Store.setSetting(Voices.key(lang), x.name); play(x.name) }
                    } } }
                }
            }
        } else if (error.isEmpty() && l == null) item { LinearProgressIndicator(Modifier.fillMaxWidth()) }
        if (error.isNotEmpty() || l?.isEmpty() == true) item { Hint(error.ifEmpty { tr("Il motore di sintesi non ha voci", "The speech engine has no voices") }, true) }
        item { Heading(tr("Altre voci", "More voices")); Panel { Line(tr("Impostazioni di sintesi vocale di Android", "Android text-to-speech settings"), tr("Scarica altre voci o cambia motore", "Download more voices or change the engine"), Icons.AutoMirrored.Outlined.OpenInNew, { if (!c.open(Intent("com.android.settings.TTS_SETTINGS"))) c.open(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }) } }
    } }
}

@Composable private fun VoiceLine(title: String, detail: String, on: Boolean, pick: () -> Unit) = Row(Modifier.selectable(on, role = Role.RadioButton, onClick = pick).fillMaxWidth().heightIn(min = 60.dp).padding(horizontal = 16.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
    RadioButton(on, null); Spacer(Modifier.width(16.dp))
    Column(Modifier.weight(1f)) { Text(title, style = MaterialTheme.typography.bodyLarge); Text(detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
}
