package org.autodroid.app.ui

import android.annotation.SuppressLint
import android.app.Activity
import android.content.*
import android.net.Uri
import android.os.*
import android.os.Bundle
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.*
import org.autodroid.app.BuildConfig
import org.autodroid.app.core.*
import org.autodroid.app.engine.*
import org.autodroid.app.svc.*
import rikka.shizuku.Shizuku

/** Aumenta quando lo stato degli accessi può essere cambiato (ritorno nell'app, Shizuku, risposta a una richiesta). */
object Access {
    val tick = mutableIntStateOf(0)
    fun bump() { Handler(Looper.getMainLooper()).post { tick.intValue++ } }
    private val received = Shizuku.OnBinderReceivedListener { bump() }
    private val dead = Shizuku.OnBinderDeadListener { bump() }
    private val result = Shizuku.OnRequestPermissionResultListener { _, _ -> bump() }
    fun register() = runCatching { Shizuku.addBinderReceivedListenerSticky(received); Shizuku.addBinderDeadListener(dead); Shizuku.addRequestPermissionResultListener(result) }
    fun unregister() = runCatching { Shizuku.removeBinderReceivedListener(received); Shizuku.removeBinderDeadListener(dead); Shizuku.removeRequestPermissionResultListener(result) }
}

@Composable fun rememberOk(n: Need): Boolean {
    val c = LocalContext.current; val s by Store.settings.collectAsStateWithLifecycle(); val t = Access.tick.intValue
    return remember(n, s, t) { Needs.ok(c, n) }
}
@Composable fun rememberMissing(needs: Set<Need>): List<Need> {
    val c = LocalContext.current; val s by Store.settings.collectAsStateWithLifecycle(); val t = Access.tick.intValue
    return remember(needs, s, t) { needs.filterNot { Needs.ok(c, it) }.sorted() }
}

fun batteryExempt(c: Context) = c.getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(c.packageName)
@SuppressLint("BatteryLife") fun askBatteryExemption(c: Context) {
    if (!c.open(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:${c.packageName}")))) c.open(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
}
fun appDetails(c: Context) = c.open(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${c.packageName}")))
fun Context.open(i: Intent) = try { startActivity(i); true } catch (e: Exception) { false }
fun adbCommand(n: Need) = "adb shell pm grant ${BuildConfig.APPLICATION_ID} ${Needs.adbPermission(n)}"

/** Perché serve, detto con ciò che l'utente ottiene. */
fun needReason(n: Need) = when (n) {
    Need.NOTIF -> tr("Per gli avvisi delle macro e per restare attiva in background", "For macro alerts and to stay active in the background")
    Need.LISTENER -> tr("Per reagire alle notifiche, leggerle e rispondere", "To react to notifications, read them and reply")
    Need.A11Y -> tr("Per sapere quale app è aperta, leggere e toccare lo schermo", "To know which app is open, read and tap the screen")
    Need.OVERLAY -> tr("Per mostrare finestre e aprire app dal background", "To show windows and open apps from the background")
    Need.WRITE_SETTINGS -> tr("Per luminosità, timeout dello schermo e rotazione", "For brightness, screen timeout and rotation")
    Need.DND -> tr("Per attivare Non disturbare e la modalità silenziosa", "To switch Do Not Disturb and silent mode")
    Need.LOCATION -> tr("Per la posizione e per leggere il nome della rete Wi-Fi", "For location and to read the Wi-Fi network name")
    Need.BG_LOCATION -> tr("Scegli «Consenti sempre»: le macro lavorano ad app chiusa", "Choose “Allow all the time”: macros run while the app is closed")
    Need.SMS_RX -> tr("Per reagire agli SMS in arrivo", "To react to incoming SMS"); Need.SMS_TX -> tr("Per inviare SMS dalle macro", "To send SMS from macros")
    Need.PHONE -> tr("Per reagire alle chiamate e leggerne il numero", "To react to calls and read their number"); Need.CALL -> tr("Per avviare chiamate dalle macro", "To place calls from macros")
    Need.CONTACTS -> tr("Per trovare nomi e numeri", "To look up names and numbers"); Need.CALENDAR -> tr("Per leggere e creare eventi", "To read and create events")
    Need.BT -> tr("Per riconoscere i dispositivi associati", "To recognise paired devices"); Need.USAGE -> tr("Per sapere quale app è in uso", "To know which app is in use")
    Need.FILES -> tr("Per leggere e scrivere file ovunque nella memoria", "To read and write files anywhere in storage"); Need.IMAGES -> tr("Per accorgersi delle nuove foto", "To notice new photos")
    Need.STEPS -> tr("Per contare i passi", "To count steps"); Need.SHELL -> tr("Per ciò che Android nega alle app: Wi-Fi, dati mobili, modalità aereo", "For what Android denies to apps: Wi-Fi, mobile data, airplane mode")
    Need.SECURE -> tr("Per modificare le impostazioni protette senza altri passaggi", "To change protected settings without further steps"); Need.LOGS -> tr("Per i trigger basati sul log di Android", "For triggers based on the Android log")
    Need.FG_APP -> tr("Basta uno dei due: accesso ai dati di utilizzo oppure servizio di accessibilità", "Either one is enough: usage access or the accessibility service")
    Need.ADMIN -> tr("Facoltativo: serve solo a contare gli sblocchi falliti. AutoDroid non può bloccare né cancellare il telefono", "Optional: only used to count failed unlocks. AutoDroid cannot lock or wipe the phone")
    Need.CAMERA -> tr("Per scattare foto, registrare video e leggere codici QR", "To take photos, record video and read QR codes"); Need.MIC -> tr("Per registrare audio e l'audio dei video", "To record audio and the sound of videos")
    Need.IMAP -> tr("Per reagire alle email in arrivo", "To react to incoming email"); Need.HUE -> tr("Per controllare le luci Hue nella rete di casa", "To control Hue lights on your home network")
    Need.AI -> tr("Scegli un servizio AI oppure un modello sul tuo computer", "Choose an AI service or a model on your own computer")
    Need.HTTP -> tr("Per ricevere webhook dalla rete locale", "To receive webhooks from the local network"); Need.MQTT -> tr("Per ricevere e inviare messaggi MQTT", "To receive and send MQTT messages"); Need.SMTP -> tr("Per inviare email senza aprire altre app", "To send email without opening other apps")
}

fun settingsIntents(c: Context, n: Need): List<Intent> = buildList {
    val key = ":settings:fragment_args_key"
    fun highlight(i: Intent, v: String) = i.putExtra(key, v).putExtra(":settings:show_fragment_args", Bundle().apply { putString(key, v) })
    if (n == Need.LISTENER && Build.VERSION.SDK_INT >= 30) add(Intent(Settings.ACTION_NOTIFICATION_LISTENER_DETAIL_SETTINGS).putExtra(Settings.EXTRA_NOTIFICATION_LISTENER_COMPONENT_NAME, ComponentName(c, NotifService::class.java).flattenToString()))
    Needs.intent(n)?.let { add(if (n == Need.A11Y) highlight(it, ComponentName(c, A11yService::class.java).flattenToString()) else it) }
    // Alcuni produttori non accettano l'intent con il pacchetto.
    Needs.intent(n)?.takeIf { it.data != null }?.let { add(Intent(it.action)) }
}

/** Restituisce la funzione che avvia la concessione di un accesso, qualunque sia la strada richiesta da Android. */
@Composable fun rememberGrant(): (Need) -> Unit {
    val c = LocalContext.current; val nav = LocalNav.current
    var asked by rememberSaveable { mutableStateOf<Need?>(null) }; var blocked by rememberSaveable { mutableStateOf<Need?>(null) }; var adb by rememberSaveable { mutableStateOf<Need?>(null) }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        Access.bump(); val n = asked; asked = null
        if (n != null && !Needs.ok(c, n) && (c as? Activity)?.let { a -> Needs.permissions(n).none { p -> a.shouldShowRequestPermissionRationale(p) } } != false) blocked = n
    }
    blocked?.let { n ->
        AlertDialog({ blocked = null }, title = { Text(Needs.title(n)) },
            text = { Text(tr("Android non mostra più la richiesta. Apri le informazioni dell'app, tocca Autorizzazioni e concedi l'accesso.", "Android no longer shows the request. Open the app info, tap Permissions and grant access.") +
                if (Build.VERSION.SDK_INT >= 33 && n in setOf(Need.SMS_RX, Need.SMS_TX, Need.PHONE)) "\n\n" + restrictedHelp() else "") },
            confirmButton = { Button({ blocked = null; appDetails(c) }) { Text(tr("Informazioni app", "App info")) } }, dismissButton = { TextButton({ blocked = null }) { Text(tr("Annulla", "Cancel")) } })
    }
    adb?.let { AdbDialog(it) { adb = null } }
    return { n ->
        when {
            n == Need.SHELL -> nav.push(Route.Privileged); n == Need.HTTP -> nav.push(Route.Http); n == Need.MQTT -> nav.push(Route.Mqtt); n == Need.SMTP -> nav.push(Route.Smtp); n == Need.AI -> nav.push(Route.Ai); n == Need.IMAP -> nav.push(Route.Imap); n == Need.HUE -> nav.push(Route.Hue)
            Needs.adbPermission(n) != null -> adb = n
            Needs.permissions(n).isNotEmpty() && !Needs.ok(c, n) -> {
                // La posizione in background si può chiedere solo dopo quella in uso.
                val first = if (n == Need.BG_LOCATION && !Needs.ok(c, Need.LOCATION)) Need.LOCATION else n
                asked = first; launcher.launch(Needs.permissions(first).toTypedArray())
            }
            else -> if (settingsIntents(c, n).none { c.open(it) } && !appDetails(c)) Store.log("E", "", tr("Schermata di sistema non disponibile", "System screen not available") + ": ${Needs.title(n)}")
        }
    }
}

fun restrictedHelp() = tr("Se l'opzione è grigia o compare «Impostazione con limitazioni»: apri le informazioni dell'app, tocca i tre puntini in alto e scegli «Consenti impostazioni con limitazioni». La voce compare solo dopo aver provato ad attivare l'accesso una prima volta.",
    "If the option is greyed out or “Restricted setting” appears: open the app info, tap the three dots at the top and choose “Allow restricted settings”. The entry only appears after you have tried to enable the access once.")

@Composable private fun AdbDialog(n: Need, close: () -> Unit) {
    val scope = rememberCoroutineScope(); val say = LocalSay.current; val copy = rememberCopy()
    var busy by remember { mutableStateOf(false) }; var error by remember { mutableStateOf<String?>(null) }; val direct = Shell.privileged()
    AlertDialog(close, title = { Text(Needs.title(n)) }, text = {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(if (direct) tr("Shizuku o root sono pronti: puoi concederlo subito. Basta una volta.", "Shizuku or root is ready: you can grant it now. Once is enough.")
            else tr("Android lo concede solo da un computer. Collega il telefono con il debug USB attivo ed esegui questo comando, una volta sola. In alternativa configura Shizuku.", "Android only grants this from a computer. Connect the phone with USB debugging on and run this command once. Alternatively, set up Shizuku."))
            CodeBox(adbCommand(n)) { copy(adbCommand(n)) }
            error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        }
    }, confirmButton = {
        if (direct) Button({
            busy = true; error = null
            scope.launch {
                try { Shell.must("pm grant ${Shell.q(BuildConfig.APPLICATION_ID)} ${Shell.q(Needs.adbPermission(n)!!)}"); Access.bump(); say(tr("Accesso concesso", "Access granted")); close() }
                catch (e: CancellationException) { throw e } catch (e: Exception) { error = e.message ?: e.toString() }
                busy = false
            }
        }, enabled = !busy) { Text(tr("Concedi", "Grant")) } else Button({ copy(adbCommand(n)); close() }) { Text(tr("Copia comando", "Copy command")) }
    }, dismissButton = { TextButton(close) { Text(tr("Chiudi", "Close")) } })
}
