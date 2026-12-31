package org.autodroid.app.ui

import android.app.Activity
import android.content.*
import android.net.Uri
import android.os.Build
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.*
import androidx.compose.ui.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.net.*
import kotlinx.coroutines.*
import org.autodroid.app.BuildConfig
import org.autodroid.app.core.*
import org.autodroid.app.engine.*

private tailrec fun Context.activity(): Activity? = this as? Activity ?: (this as? ContextWrapper)?.baseContext?.activity()

@Composable fun SettingsTab() {
    val nav = LocalNav.current; val c = LocalContext.current; val s by Store.settings.collectAsStateWithLifecycle(); val share = rememberExporter(); val import = rememberImporter(); val t = Access.tick.intValue
    val macros by Store.macros.collectAsStateWithLifecycle(); val globals by Store.globals.collectAsStateWithLifecycle(); val scenes by Store.scenes.collectAsStateWithLifecycle()
    val miss = rememberMissing(remember(macros) { macros.filter { it.enabled }.flatMap { it.needs() }.toSet() })
    Page(tr("Impostazioni", "Settings"), null) { pad ->
        PageList(pad) {
            item { Heading(tr("Accessi", "Access"), Modifier.padding(top = 0.dp)); Panel {
                Line(tr("Permessi", "Permissions"), if (miss.isEmpty()) tr("Le macro attive hanno tutto ciò che serve", "Enabled macros have everything they need") else if (miss.size == 1) tr("Alle macro attive manca un accesso", "Enabled macros are missing one access") else tr("Alle macro attive mancano ${miss.size} accessi", "Enabled macros are missing ${miss.size} accesses"), Icons.Outlined.LockOpen, { nav.push(Route.Permissions) }, if (miss.isEmpty()) MaterialTheme.colorScheme.onSurfaceVariant else LocalPalette.current.warn); Divide()
                Line(tr("Shizuku e root", "Shizuku and root"), remember(t, s) { privState() }, Icons.Outlined.Terminal, { nav.push(Route.Privileged) })
            } }
            item { Heading(tr("Assistente", "Assistant")); Panel { Line(tr("Assistente vocale", "Voice assistant"), tr("Comanda il telefono a voce: widget, gesto e assistente predefinito", "Control the phone by voice: widget, gesture and default assistant"), Icons.Outlined.Mic, { nav.push(Route.Assistant) }); Divide()
                Line(tr("Lettura ad alta voce", "Reading aloud"), tr("Voce femminile o maschile e velocità, per macro e assistente", "Female or male voice and speed, for macros and assistant"), Icons.Outlined.RecordVoiceOver, { nav.push(Route.Voice) }) } }
            item { Heading(tr("Collegamenti", "Connections")); Panel {
                Line(tr("Intelligenza artificiale", "Artificial intelligence"), remember(s) { Ai.config()?.let { c -> Ai.MODELS.firstOrNull { it.first == c.model }?.second ?: c.model } } ?: tr("Non configurata", "Not configured"), Icons.Outlined.AutoAwesome, { nav.push(Route.Ai) }); Divide()
                Line(tr("Server HTTP", "HTTP server"), if (s["http_on"] == "true") tr("Attivo sulla porta ${httpPort()}", "Enabled on port ${httpPort()}") else tr("Spento", "Off"), Icons.Outlined.Dns, { nav.push(Route.Http) }); Divide()
                Line("MQTT", s["mqtt_host"].orEmpty().ifBlank { tr("Non configurato", "Not configured") }, Icons.Outlined.Hub, { nav.push(Route.Mqtt) }); Divide()
                Line(tr("Email in uscita (SMTP)", "Outgoing email (SMTP)"), s["smtp_host"].orEmpty().ifBlank { tr("Non configurata", "Not configured") }, Icons.Outlined.Mail, { nav.push(Route.Smtp) }); Divide()
                Line(tr("Email in arrivo (IMAP)", "Incoming email (IMAP)"), s["imap_host"].orEmpty().ifBlank { tr("Non configurata", "Not configured") }, Icons.Outlined.Inbox, { nav.push(Route.Imap) }); Divide()
                Line("Philips Hue", if (s["hue_token"].orEmpty().isBlank()) tr("Non collegato", "Not connected") else s["hue_host"].orEmpty(), Icons.Outlined.Lightbulb, { nav.push(Route.Hue) }); Divide()
                Line(tr("Testo, traduzione e trascrizione", "Text, translation and transcription"), tr("Lingue per leggere le immagini e server facoltativi", "Languages for reading pictures and optional servers"), Icons.Outlined.Translate, { nav.push(Route.Language) }); Divide()
                Line(tr("ntfy, Telegram e meteo", "ntfy, Telegram and weather"), tr("Server e credenziali usati quando il blocco non li indica", "Server and credentials used when a block does not set them"), Icons.Outlined.Key, { nav.push(Route.Services) })
            } }
            item { Heading(tr("Schermate personalizzate", "Custom screens")); Panel { Line(tr("Scene", "Scenes"), tr("Finestre create da te, mostrate dalle macro", "Windows you design, shown by macros"), Icons.Outlined.Widgets, { nav.push(Route.Scenes) }) } }
            item { Heading(tr("Aspetto", "Appearance")); Panel(Modifier) { Column(Modifier.padding(start = 16.dp, end = 16.dp, top = 16.dp)) {
                Labeled(tr("Tema", "Theme")) { SelectBox(tr("Tema", "Theme"), s["theme"] ?: "system", listOf("system" to tr("Come il sistema", "Follow system"), "light" to tr("Chiaro", "Light"), "dark" to tr("Scuro", "Dark"))) { Store.setSetting("theme", it); (c.activity() as? MainActivity)?.syncNightMode() } }
                Labeled(tr("Lingua", "Language")) { SelectBox(tr("Lingua", "Language"), s["lang"] ?: "", listOf("" to tr("Come il sistema", "Follow system"), "it" to "Italiano", "en" to "English")) { Store.setSetting("lang", it); applyLanguage(); org.autodroid.app.svc.AssistWidget.refresh(c); c.activity()?.recreate() } }
            }; if (Build.VERSION.SDK_INT >= 31) { Divide(); SwitchLine(tr("Colori dello sfondo", "Wallpaper colours"), tr("Usa i colori del telefono al posto di quelli di AutoDroid", "Use the phone's colours instead of AutoDroid's"), s["dynamic"] == "true") { Store.setSetting("dynamic", it.toString()) } } } }
            item { Heading(tr("Copia di sicurezza", "Backup")); Panel {
                Line(tr("Esporta tutto", "Export everything"), tr("Macro, variabili e scene in un file. Impostazioni e credenziali non sono incluse.", "Macros, variables and scenes in one file. Settings and credentials are not included."), Icons.Outlined.FileUpload, if (macros.isEmpty() && globals.isEmpty() && scenes.isEmpty()) null else ({ share(macros, globals, true, scenes) })); Divide()
                Line(tr("Importa da file", "Import from file"), tr("Vedi il contenuto prima di confermare", "Review the content before confirming"), Icons.Outlined.FileOpen, { import.file() })
            } }
            item { Heading(tr("Informazioni", "About")); Panel { Line("AutoDroid ${BuildConfig.VERSION_NAME}", tr("Codice aperto, licenza MIT. Nessuna telemetria.", "Open source, MIT licence. No telemetry."), Icons.Outlined.Info); Divide(); Line(tr("Licenze open source", "Open source licences"), tr("Librerie, caratteri e dati usati da AutoDroid", "Libraries, typeface and data used by AutoDroid"), Icons.Outlined.Gavel, { nav.push(Route.Licences) }) } }
        }
    }
}

// ---- permessi ----

@Composable fun PermissionsScreen() {
    val nav = LocalNav.current; val c = LocalContext.current; val t = Access.tick.intValue; val grant = rememberGrant(); val macros by Store.macros.collectAsStateWithLifecycle()
    val used = remember(macros) { macros.filter { it.enabled }.flatMap { it.needs() }.toSet() + Need.NOTIF }; val battery = remember(t) { batteryExempt(c) }
    val hidden = setOf(Need.HTTP, Need.MQTT, Need.SMTP, Need.AI, Need.IMAP, Need.HUE)
    Page(tr("Permessi", "Permissions"), { nav.pop() }) { pad ->
        PageList(pad) {
            item { Text(tr("Concedi solo ciò che serve alle tue macro. Puoi revocare tutto dalle impostazioni di Android.", "Grant only what your macros need. You can revoke everything from Android settings."), color = MaterialTheme.colorScheme.onSurfaceVariant) }
            item { Heading(tr("Funzionamento in background", "Running in the background")); Panel {
                Line(tr("Nessun limite di batteria", "No battery limit"), tr("Senza questa esclusione Android può fermare le macro a schermo spento", "Without this exemption Android may stop macros while the screen is off"), onClick = { if (!battery) askBatteryExemption(c) }) { if (battery) Icon(Icons.Outlined.CheckCircle, tr("Concesso", "Granted"), tint = LocalPalette.current.ok) else OutlinedButton({ askBatteryExemption(c) }) { Text(tr("Concedi", "Grant")) } }
            } }
            item { Heading(tr("Usati dalle macro attive", "Used by enabled macros")); Panel { (used - hidden).sorted().forEachIndexed { i, n -> if (i > 0) Divide(); NeedLine(n, grant) } } }
            item { Heading(tr("Altri accessi", "Other access")); Panel { (Need.entries.toSet() - used - hidden).sorted().forEachIndexed { i, n -> if (i > 0) Divide(); NeedLine(n, grant) } } }
            if (Build.VERSION.SDK_INT >= 33) item { Heading(tr("Un'opzione è grigia?", "Is an option greyed out?")); Panel { Column(Modifier.padding(16.dp)) {
                Text(tr("Android 13 e successivi bloccano alcuni accessi alle app installate da file. ", "Android 13 and later block some access for apps installed from a file. ") + restrictedHelp()); Spacer(Modifier.height(12.dp)); OutlinedButton({ appDetails(c) }) { Text(tr("Apri informazioni app", "Open app info")) }
            } } }
        }
    }
}

private fun privState() = when { Shell.useRoot -> tr("Root in uso", "Using root"); Shell.shizukuGranted() -> tr("Shizuku pronto", "Shizuku ready"); Shell.shizukuRunning() -> tr("Shizuku da autorizzare", "Shizuku needs authorisation"); else -> tr("Non configurato", "Not configured") }

@Composable fun PrivilegedScreen() {
    val nav = LocalNav.current; val c = LocalContext.current; val say = LocalSay.current; val scope = rememberCoroutineScope(); val s by Store.settings.collectAsStateWithLifecycle(); val t = Access.tick.intValue
    val pkg = "moe.shizuku.privileged.api"; val installed = remember(t) { c.packageManager.getLaunchIntentForPackage(pkg) }; val running = remember(t) { Shell.shizukuRunning() }; val granted = remember(t) { Shell.shizukuGranted() }; var busy by remember { mutableStateOf(false) }
    Page(tr("Shizuku e root", "Shizuku and root"), { nav.pop() }) { pad ->
        PageList(pad) {
            item { Text(tr("Android impedisce alle app di cambiare in silenzio Wi-Fi, Bluetooth, dati mobili e modalità aereo. Shizuku, un'app open source, dà ad AutoDroid gli stessi poteri di un computer collegato via ADB, senza root.", "Android stops apps from silently switching Wi-Fi, Bluetooth, mobile data and airplane mode. Shizuku, an open source app, gives AutoDroid the same powers as a computer connected via ADB, without root."), color = MaterialTheme.colorScheme.onSurfaceVariant) }
            item { Heading("Shizuku"); Panel { Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(when { granted -> tr("Pronto: attivo e autorizzato.", "Ready: running and authorised."); running -> tr("Attivo. Autorizza AutoDroid a usarlo.", "Running. Authorise AutoDroid to use it."); installed != null -> tr("Installato ma non attivo. Aprilo e avvialo: dopo ogni riavvio del telefono va riattivato.", "Installed but not running. Open it and start it: it must be restarted after every reboot."); else -> tr("Non installato. Scaricalo dal sito ufficiale, avvialo e torna qui.", "Not installed. Download it from the official site, start it and come back.") })
                when { granted -> {}; running -> Button({ Shell.requestShizuku() }) { Text(tr("Autorizza", "Authorise")) }; installed != null -> Button({ c.open(installed) }) { Text(tr("Apri Shizuku", "Open Shizuku")) }; else -> Button({ c.open(Intent(Intent.ACTION_VIEW, Uri.parse("https://shizuku.rikka.app/"))) }) { Text(tr("Vai al sito di Shizuku", "Go to the Shizuku site")) } }
            } } }
            item { Heading("Root"); Panel { SwitchLine(tr("Usa root al posto di Shizuku", "Use root instead of Shizuku"), if (Shell.rootPresent) tr("Il gestore root chiederà conferma al primo comando", "The root manager asks for confirmation on the first command") else tr("Su questo telefono non è stato trovato il comando su", "The su command was not found on this phone"), s["root"] == "true" && Shell.rootPresent, enabled = Shell.rootPresent) { Store.setSetting("root", it.toString()); Access.bump() } } }
            item { Spacer(Modifier.height(16.dp)); OutlinedButton({ busy = true; scope.launch { try { say(Shell.must("id").take(120)) } catch (e: CancellationException) { throw e } catch (e: Exception) { say(e.message ?: e.toString()) }; busy = false } }, enabled = !busy) { Text(tr("Verifica con un comando innocuo", "Check with a harmless command")) } }
        }
    }
}

// ---- collegamenti ----

fun localAddress(): String? = runCatching { NetworkInterface.getNetworkInterfaces().toList().filter { it.isUp && !it.isLoopback }.sortedByDescending { it.name.startsWith("wlan") }.flatMap { it.inetAddresses.toList() }.firstOrNull { it is Inet4Address && it.isSiteLocalAddress }?.hostAddress }.getOrNull()

private val formSaver = mapSaver<SnapshotStateMapHolder>({ it.m.toMap() }, { r -> SnapshotStateMapHolder(r.mapValues { it.value.toString() }) })
class SnapshotStateMapHolder(init: Map<String, String>) { val m = mutableStateMapOf<String, String>().apply { putAll(init) } }

/** Impostazioni che si applicano solo premendo Salva, per non riavviare la connessione a ogni lettera digitata. */
@Composable fun SettingsForm(title: String, defaults: Map<String, String>, check: (Map<String, String>) -> String?, content: androidx.compose.foundation.lazy.LazyListScope.(get: (String) -> String, set: (String, String) -> Unit) -> Unit) {
    val nav = LocalNav.current; val say = LocalSay.current
    val saved = Store.settings.collectAsStateWithLifecycle().value; fun old(k: String) = saved[k] ?: defaults[k]!!
    val f = rememberSaveable(saver = formSaver) { SnapshotStateMapHolder(defaults.keys.associateWith { old(it) }) }.m
    // Un valore cambiato altrove, come una chiave ottenuta accedendo dal browser, vince sul modulo: altrimenti Salva lo cancellerebbe.
    val base = rememberSaveable(saver = formSaver) { SnapshotStateMapHolder(f.toMap()) }.m
    LaunchedEffect(saved) { for (k in defaults.keys) old(k).let { if (it != base[k]) { base[k] = it; f[k] = it } } }
    val dirty = defaults.keys.any { f[it] != old(it) }; val err = check(f)
    fun save(): Boolean { if (err != null) { say(err); return false }; Store.setSettings(defaults.keys.associateWith { k -> f[k]!!.let { if (isSecretKey(k)) it else it.trim() } }); defaults.keys.forEach { f[it] = Store.setting(it) }; say(tr("Impostazioni salvate", "Settings saved")); return true }
    val back = unsavedGuard(dirty, { if (save()) nav.pop() }) { nav.pop() }
    Page(title, back, actions = { Button({ save() }, Modifier.padding(end = 8.dp), enabled = dirty) { Text(tr("Salva", "Save")) } }) { pad -> PageList(pad) { content({ f[it]!! }, { k, v -> f[k] = v }); if (err != null && dirty) item("err") { Hint(err, true) } } }
}

@Composable fun HttpScreen() {
    val c = LocalContext.current; val copy = rememberCopy(); val s by Store.settings.collectAsStateWithLifecycle(); val t = Access.tick.intValue; val say = LocalSay.current
    val ip by produceState<String?>(null, t) { value = withContext(Dispatchers.IO) { localAddress() } }; var renew by rememberSaveable { mutableStateOf(false) }
    SettingsForm(tr("Server HTTP", "HTTP server"), mapOf("http_port" to httpPort().toString()), { if (it["http_port"]!!.trim().toIntOrNull() !in 1024..65535) tr("La porta deve essere tra 1024 e 65535", "The port must be between 1024 and 65535") else null }) { get, set ->
        item { Text(tr("Riceve webhook dai dispositivi della stessa rete e avvia le macro con il trigger corrispondente. Da Internet non è raggiungibile: per quello usa il trigger ntfy.", "Receives webhooks from devices on the same network and starts macros with the matching trigger. It cannot be reached from the Internet: use the ntfy trigger for that."), Modifier.padding(bottom = 16.dp), color = MaterialTheme.colorScheme.onSurfaceVariant) }
        item { Panel(Modifier.padding(bottom = 20.dp)) { SwitchLine(tr("Server attivo", "Server enabled"), on = s["http_on"] == "true") { on ->
            if (on) { if (Store.setting("http_token").isBlank()) Store.setSetting("http_token", newHttpToken()); if (Store.setting("http_port").isBlank()) Store.setSetting("http_port", httpPort().toString()) }
            Store.setSetting("http_on", on.toString())
        } } }
        item { Plain("port", tr("Porta", "Port"), get("http_port"), type = KeyboardType.Number) { set("http_port", it.filter { x -> x.isDigit() }.take(5)) } }
        val token = s["http_token"].orEmpty()
        if (token.isNotEmpty()) item { Labeled(tr("Token di accesso", "Access token")) { CodeBox(token) { copy(token, true) }; Hint(tr("Ogni richiesta deve includerlo. Trattalo come una password.", "Every request must include it. Treat it like a password.")); TextButton({ renew = true }) { Text(tr("Genera un nuovo token", "Generate a new token")) } } }
        if (s["http_on"] == "true") item { Labeled(tr("Indirizzo nella rete locale", "Local network address")) { val u = ip?.let { "http://$it:${httpPort()}/" }; if (u != null) CodeBox(u) { copy(u) } else Text(tr("Il telefono non è collegato a una rete locale.", "The phone is not connected to a local network.")); Hint(tr("Aggiungi il percorso scelto nel trigger e il token, per esempio …/macro?token=TOKEN, oppure l'intestazione Authorization: Bearer TOKEN.", "Add the path chosen in the trigger and the token, for example …/macro?token=TOKEN, or the header Authorization: Bearer TOKEN.")); Hint(tr("Può cambiare quando il telefono si ricollega. Il traffico non è cifrato: usalo solo in reti fidate.", "It may change when the phone reconnects. Traffic is not encrypted: use it only on trusted networks.")) } }
    }
    if (renew) Confirm(tr("Generare un nuovo token?", "Generate a new token?"), tr("Chi usa quello attuale non potrà più avviare le macro finché non lo aggiorni.", "Anyone using the current one can no longer start macros until you update it."), tr("Genera", "Generate"), onDismiss = { renew = false }) { Store.setSetting("http_token", newHttpToken()); say(tr("Nuovo token attivo", "New token active")) }
}

private fun portError(p: String) = if (p.trim().toIntOrNull() !in 1..65535) tr("La porta deve essere tra 1 e 65535", "The port must be between 1 and 65535") else null

@Composable fun MqttScreen() = SettingsForm("MQTT", linkedMapOf("mqtt_port" to "1883", "mqtt_tls" to "false", "mqtt_user" to "", "mqtt_pass" to "", "mqtt_host" to ""), { f -> portError(f["mqtt_port"]!!) ?: if ("/" in f["mqtt_host"]!! || " " in f["mqtt_host"]!!.trim()) tr("Scrivi solo il nome del server, senza mqtt:// o percorsi", "Enter only the server name, without mqtt:// or paths") else null }) { get, set ->
    item { Text(tr("Collega un broker, per esempio quello di Home Assistant. Lascia vuoto il server per disattivare MQTT.", "Connect a broker, for example the one in Home Assistant. Leave the server empty to turn MQTT off."), Modifier.padding(bottom = 16.dp), color = MaterialTheme.colorScheme.onSurfaceVariant) }
    item { Plain("h", "Server", get("mqtt_host"), "192.168.1.10", type = KeyboardType.Uri) { set("mqtt_host", it) } }
    item { Panel(Modifier.padding(bottom = 20.dp)) { SwitchLine(tr("Connessione cifrata (TLS)", "Encrypted connection (TLS)"), on = get("mqtt_tls") == "true") { set("mqtt_tls", it.toString()); if (get("mqtt_port") == (if (it) "1883" else "8883")) set("mqtt_port", if (it) "8883" else "1883") } } }
    item { Plain("p", tr("Porta", "Port"), get("mqtt_port"), type = KeyboardType.Number) { set("mqtt_port", it) } }
    item { Plain("u", tr("Utente", "User"), get("mqtt_user"), tr("Facoltativo", "Optional"), type = KeyboardType.Email) { set("mqtt_user", it) } }
    item { Plain("w", "Password", get("mqtt_pass"), tr("Facoltativa", "Optional"), secret = true, type = KeyboardType.Password) { set("mqtt_pass", it) } }
}

@Composable fun SmtpScreen() = SettingsForm(tr("Email in uscita (SMTP)", "Outgoing email (SMTP)"), linkedMapOf("smtp_port" to "587", "smtp_security" to "starttls", "smtp_user" to "", "smtp_pass" to "", "smtp_from" to "", "smtp_host" to ""), { f -> portError(f["smtp_port"]!!) ?: if (f["smtp_host"]!!.isNotBlank() && "@" !in f["smtp_from"]!!) tr("Inserisci l'indirizzo del mittente", "Enter the sender address") else null }) { get, set ->
    item { Text(tr("Serve per inviare email dalle macro senza aprire altre app. Con Gmail e altri servizi occorre una password per le app, non quella dell'account.", "Used to send email from macros without opening other apps. Gmail and other services need an app password, not your account password."), Modifier.padding(bottom = 16.dp), color = MaterialTheme.colorScheme.onSurfaceVariant) }
    item { Plain("h", "Server", get("smtp_host"), "smtp.example.com", type = KeyboardType.Uri) { set("smtp_host", it) } }
    item { Labeled(tr("Sicurezza", "Security")) { val ports = mapOf("starttls" to "587", "tls" to "465"); SelectBox(tr("Sicurezza", "Security"), get("smtp_security"), listOf("starttls" to "STARTTLS", "tls" to "SSL/TLS")) { if (get("smtp_port") == ports[get("smtp_security")]) set("smtp_port", ports[it]!!); set("smtp_security", it) } } }
    item { Plain("p", tr("Porta", "Port"), get("smtp_port"), type = KeyboardType.Number) { set("smtp_port", it) } }
    item { Plain("u", tr("Utente", "User"), get("smtp_user"), type = KeyboardType.Email) { set("smtp_user", it) } }
    item { Plain("w", "Password", get("smtp_pass"), secret = true, type = KeyboardType.Password) { set("smtp_pass", it) } }
    item { Plain("f", tr("Indirizzo del mittente", "Sender address"), get("smtp_from"), "nome@example.com", type = KeyboardType.Email) { set("smtp_from", it) } }
}

@Composable fun ServicesScreen() = SettingsForm(tr("ntfy, Telegram e meteo", "ntfy, Telegram and weather"), linkedMapOf("ntfy_server" to "", "ntfy_token" to "", "telegram_token" to "", "weather_url" to ""), { f -> if (listOf("ntfy_server", "weather_url").any { k -> f[k]!!.trim().let { it.isNotEmpty() && !it.startsWith("https://") && !it.startsWith("http://") } }) tr("L'indirizzo del server deve iniziare con https://", "The server address must start with https://") else null }) { get, set ->
    item { Text(tr("Valori usati dalle azioni «Invia con ntfy» e «Messaggio Telegram» quando i campi corrispondenti sono vuoti. Così le credenziali restano fuori dalle macro.", "Used by the “Send with ntfy” and “Telegram message” actions when their fields are empty. This keeps credentials out of your macros."), Modifier.padding(bottom = 16.dp), color = MaterialTheme.colorScheme.onSurfaceVariant) }
    item { Plain("ns", tr("Server ntfy", "ntfy server"), get("ntfy_server"), "https://ntfy.sh", type = KeyboardType.Uri) { set("ntfy_server", it) } }
    item { Plain("nt", tr("Token di accesso ntfy", "ntfy access token"), get("ntfy_token"), tr("Facoltativo", "Optional"), secret = true, type = KeyboardType.Password) { set("ntfy_token", it) } }
    item { Plain("tt", tr("Token del bot Telegram", "Telegram bot token"), get("telegram_token"), tr("Lo fornisce @BotFather", "Provided by @BotFather"), secret = true, type = KeyboardType.Password) { set("telegram_token", it) } }
    item { Plain("wu", tr("Server meteo", "Weather server"), get("weather_url"), "https://api.open-meteo.com", type = KeyboardType.Uri) { set("weather_url", it) }; Hint(tr("Cambialo solo se usi un tuo server Open-Meteo. I blocchi del meteo gli inviano il luogo, arrotondato a circa 1 km.", "Change it only if you run your own Open-Meteo server. The weather blocks send it the place, rounded to about 1 km.")) }
}
