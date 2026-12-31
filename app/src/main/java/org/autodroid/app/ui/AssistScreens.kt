package org.autodroid.app.ui

import android.app.role.RoleManager
import android.appwidget.AppWidgetManager
import android.content.*
import android.provider.Settings
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.*
import org.autodroid.app.core.*
import org.autodroid.app.engine.*
import org.autodroid.app.svc.*

private val assistNeeds = listOf(Need.MIC, Need.CALENDAR, Need.CONTACTS, Need.CALL, Need.SMS_TX, Need.LISTENER, Need.DND, Need.WRITE_SETTINGS, Need.LOCATION, Need.CAMERA, Need.OVERLAY, Need.A11Y, Need.SHELL)

@Composable fun AssistScreen() {
    val nav = LocalNav.current; val c = LocalContext.current; val say = LocalSay.current; val s by Store.settings.collectAsStateWithLifecycle(); val t = Access.tick.intValue; val grant = rememberGrant()
    val gestures = remember(t) { NavHold.gestures(c) }; val a11y = rememberOk(Need.A11Y); val hold = s["assist_handle"] == "true"
    val mine = remember(t) { c.getSystemService(RoleManager::class.java).isRoleHeld(RoleManager.ROLE_ASSISTANT) }
    Page(tr("Assistente vocale", "Voice assistant"), { nav.pop() }) { pad -> PageList(pad) {
        item { Text(tr("Parla e AutoDroid esegue: appuntamenti, promemoria, sveglie, timer, torcia, chiamate, messaggi, volume, app, indicazioni e le tue macro. Chiamate e messaggi partono solo dopo la tua conferma.", "Speak and AutoDroid does it: events, reminders, alarms, timers, torch, calls, messages, volume, apps, directions and your macros. Calls and messages only go out after you confirm."), Modifier.padding(bottom = 16.dp), color = MaterialTheme.colorScheme.onSurfaceVariant) }
        item { Button({ if (Ai.ready) c.startActivity(AssistActivity.intent(c)) else nav.push(Route.Ai) }) { Icon(if (Ai.ready) Icons.Outlined.Mic else Icons.Outlined.AutoAwesome, null, Modifier.size(20.dp)); Spacer(Modifier.width(8.dp)); Text(if (Ai.ready) tr("Prova", "Try it") else tr("Collega un servizio AI", "Connect an AI service")) } }
        item { Heading(tr("Come aprirlo", "How to open it")); Panel {
            Line(tr("Widget nella schermata Home", "Home screen widget"), tr("Microfono, torcia, appuntamento, timer e impegni di oggi", "Microphone, torch, event, timer and today's agenda"), Icons.Outlined.Widgets, {
                val m = AppWidgetManager.getInstance(c); if (!m.isRequestPinAppWidgetSupported || !m.requestPinAppWidget(ComponentName(c, AssistWidget::class.java), null, null)) say(tr("Tieni premuto sulla schermata Home e scegli Widget, poi AutoDroid", "Hold the Home screen and choose Widgets, then AutoDroid"))
            }); Divide()
            SwitchLine(tr("Tieni premuta la linea in basso", "Hold the line at the bottom"), when { !gestures -> tr("Serve la navigazione a gesti: con i tre pulsanti lì c'è il tasto Home", "Needs gesture navigation: with three buttons the Home button is there"); !a11y -> tr("Serve il servizio di accessibilità di AutoDroid", "Needs AutoDroid's accessibility service"); else -> tr("Da qualsiasi app, a telefono sbloccato", "From any app, while the phone is unlocked") }, hold && gestures, Icons.Outlined.TouchApp, gestures) { on -> Store.setSetting("assist_handle", on.toString()); if (on && !a11y) grant(Need.A11Y) }
            if (hold && gestures) { Divide(); Column(Modifier.padding(16.dp)) {
                Text(tr("Lo stesso gesto apre «Cerchia e cerca» di Google, che ha la precedenza finché è attivo. Per usare AutoDroid, disattiva «Tieni premuta la barra per cercare» nelle impostazioni di Android.", "The same gesture opens Google's Circle to Search, which takes priority while it is on. To use AutoDroid, turn off “Hold handle to search” in Android settings."), style = MaterialTheme.typography.bodyMedium)
                Spacer(Modifier.height(12.dp)); OutlinedButton({ if (!c.open(Intent("com.android.settings.GESTURE_NAVIGATION_SETTINGS")) && !c.open(Intent("com.android.settings.NAVIGATION_MODE_SETTINGS"))) c.open(Intent(Settings.ACTION_DISPLAY_SETTINGS)) }) { Text(tr("Apri le impostazioni dei gesti", "Open gesture settings")) }
            } }; Divide()
            Line(tr("Assistente predefinito di Android", "Android's default assistant"), if (mine) tr("AutoDroid è l'assistente del telefono", "AutoDroid is the phone's assistant") else tr("Sostituisce Gemini: si apre scorrendo da un angolo in basso o tenendo premuto il tasto di accensione", "Replaces Gemini: opens by swiping from a bottom corner or holding the power button"), Icons.Outlined.Assistant, { if (!c.open(Intent(Settings.ACTION_VOICE_INPUT_SETTINGS))) c.open(Intent(Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS)) }) { if (mine) Icon(Icons.Outlined.CheckCircle, tr("Attivo", "Active"), tint = LocalPalette.current.ok) }
        } }
        item { Heading(tr("Voce", "Voice")); Panel {
            Column(Modifier.padding(start = 16.dp, end = 16.dp, top = 16.dp)) { Labeled(tr("Lingua in cui parli", "Language you speak")) { SelectBox(tr("Lingua in cui parli", "Language you speak"), s["assist_lang"] ?: "", listOf("" to tr("Come l'app", "Same as the app"), "it" to "Italiano", "en" to "English")) { Store.setSetting("assist_lang", it) } } }; Divide()
            SwitchLine(tr("Leggi le risposte ad alta voce", "Read replies aloud"), on = s["assist_speak"] == "true") { Store.setSetting("assist_speak", it.toString()) }; Divide()
            Line(tr("Voce e velocità", "Voice and speed"), tr("Come AutoDroid legge ad alta voce", "How AutoDroid reads aloud"), onClick = { nav.push(Route.Voice) })
        } }
        item { Heading(tr("Privacy", "Privacy")); Panel { Column(Modifier.padding(16.dp)) { Text(tr("La voce diventa testo sul telefono, se la lingua è scaricata; altrimenti con il riconoscimento vocale predefinito di Android. Il testo della richiesta, e ciò che serve per risponderti come gli impegni o le notifiche che chiedi di leggere, viene inviato al servizio AI che hai scelto. Ogni richiesta conta nel limite giornaliero.", "Speech becomes text on the phone if the language is downloaded; otherwise Android's default speech recognition is used. The text of your request, and what is needed to answer such as the events or notifications you ask it to read, is sent to the AI service you chose. Every request counts towards the daily limit.")) } } }
        item { Heading(tr("Accessi", "Access")); Text(tr("Se ne manca uno, l'assistente lo chiede quando serve.", "If one is missing, the assistant asks for it when needed."), Modifier.padding(bottom = 8.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
            Panel { assistNeeds.forEachIndexed { i, n -> if (i > 0) Divide(); NeedLine(n, grant) } } }
    } }
}

// ---- licenze ----

class Licence(val name: String, val by: String, val id: String, val file: String, val url: String)
/** Una riga per componente: nome | autore | licenza | file del testo | indirizzo. */
fun readLicences(s: String): List<Licence> = s.lines().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") }.map { l -> l.split("|").map { it.trim() }.let { Licence(it[0], it[1], it[2], it[3], it[4]) } }

@Composable fun LicencesScreen() {
    val nav = LocalNav.current; val c = LocalContext.current
    val l by produceState(emptyList<Licence>()) { value = withContext(Dispatchers.IO) { readLicences(c.assets.open("licenses/index.txt").bufferedReader().readText()) } }
    Page(tr("Licenze open source", "Open source licences"), { nav.pop() }) { pad -> PageList(pad) {
        item { Text(tr("AutoDroid esiste grazie a questi progetti. Tocca una voce per leggere la licenza completa. I dati meteo sono di Open-Meteo.com, con licenza CC BY 4.0. La mappa per scegliere un luogo è di © OpenStreetMap contributors, con licenza ODbL.", "AutoDroid exists thanks to these projects. Tap one to read its full licence. Weather data by Open-Meteo.com, under CC BY 4.0. The map used to choose a place is by © OpenStreetMap contributors, under the ODbL."), Modifier.padding(bottom = 16.dp), color = MaterialTheme.colorScheme.onSurfaceVariant) }
        items(l.size) { i -> val x = l[i]; Line(x.name, "${x.by}\n${x.id}", onClick = { nav.push(Route.Licence(x.name, x.file, x.url)) }); Divide() }
    } }
}
@Composable fun LicenceScreen(r: Route.Licence) {
    val nav = LocalNav.current; val c = LocalContext.current
    // I testi lunghi si dividono in paragrafi: un solo testo di centinaia di righe rallenterebbe lo scorrimento.
    val t by produceState(emptyList<String>()) { value = withContext(Dispatchers.IO) { runCatching { c.assets.open("licenses/${r.file}").bufferedReader().readText() }.getOrDefault("").split(Regex("\n\\s*\n")).filter { it.isNotBlank() } } }
    Page(r.name, { nav.pop() }) { pad -> PageList(pad) {
        item { TextButton({ c.open(Intent(Intent.ACTION_VIEW, android.net.Uri.parse(r.url))) }, contentPadding = PaddingValues(0.dp)) { Text(r.url) } }
        items(t.size) { Text(t[it].trimEnd(), Modifier.padding(bottom = 12.dp), style = MaterialTheme.typography.bodySmall) }
    } }
}
