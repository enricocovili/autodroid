package org.autodroid.app.engine

import android.annotation.SuppressLint
import android.app.UiModeManager
import android.bluetooth.BluetoothManager
import android.content.Intent
import android.location.LocationManager
import android.net.wifi.WifiManager
import android.nfc.NfcAdapter
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import android.telephony.TelephonyManager
import kotlinx.coroutines.delay
import org.autodroid.app.core.*
import org.autodroid.app.engine.Kit.action
import org.autodroid.app.engine.Kit.ctx
import org.autodroid.app.engine.Kit.launch
import org.autodroid.app.engine.Kit.pkgs
import org.autodroid.app.engine.Kit.poll
import org.autodroid.app.engine.Kit.required
import org.autodroid.app.engine.Kit.save
import org.autodroid.app.engine.Kit.sys
import org.autodroid.app.engine.Kit.target
import org.autodroid.app.engine.Kit.warn
import org.autodroid.app.svc.A11yService

private val sdk = Build.VERSION.SDK_INT
private fun secureOk() = Needs.ok(ctx, Need.SECURE)

/** Applica uno stato con un comando privilegiato e verifica che sia cambiato davvero. */
private suspend fun Args.apply(on: Boolean, state: () -> Boolean?, waitMs: Long = 8000, cmd: suspend () -> Unit) {
    if (state() == on) return
    cmd(); if (!poll(waitMs) { state().let { it == null || it == on } }) fail(tr("Comando eseguito, ma lo stato non è cambiato", "Command executed, but the state did not change"))
}
/** Ripiego dichiarato: senza privilegi si può solo aprire la schermata giusta. */
private fun Args.panel(vararg i: Intent) {
    val t = i.firstOrNull { it.resolveActivity(ctx.packageManager) != null } ?: i.last(); launch(t)
    warn(tr("senza Shizuku o root Android non permette di cambiarlo in automatico: ho aperto la schermata, completa tu", "without Shizuku or root Android does not allow changing this automatically: the settings screen was opened, finish there"))
}

internal fun airplaneOn() = Settings.Global.getInt(ctx.contentResolver, Settings.Global.AIRPLANE_MODE_ON, 0) == 1
/** Metodo di sistema non pubblico ma leggibile; null se il telefono non lo espone. */
internal fun hotspotOn(): Boolean? = runCatching { sys<WifiManager>().let { it.javaClass.getMethod("isWifiApEnabled").invoke(it) as Boolean } }.getOrNull()

@Suppress("DEPRECATION") @SuppressLint("MissingPermission")
internal fun privilegedActions() {
    val c = Cat.CONN; val n = setOf(Need.SHELL)
    action("wifi", c, "Wi-Fi", "Wi-Fi", choice("state", "Operazione", "Operation", "on|Attiva|Turn on", "off|Disattiva|Turn off", "toggle|Inverti|Toggle", "connect|Connetti a una rete|Connect to a network"), text("ssid", "Nome della rete", "Network name", showIf = "state" to setOf("connect")), choice("security", "Protezione", "Security", "wpa2|WPA2|WPA2", "wpa3|WPA3|WPA3", "open|Aperta|Open", showIf = "state" to setOf("connect")), text("pass", "Password della rete", "Network password", showIf = "state" to setOf("connect")), needs = n) { a ->
        val m = sys<WifiManager>(); val set: suspend (Boolean) -> Unit = { on -> Shell.must(if (sdk >= 30) "cmd wifi set-wifi-enabled ${if (on) "enabled" else "disabled"}" else "svc wifi ${if (on) "enable" else "disable"}") }
        if (a["state"] == "connect") {
            val s = a.required("ssid"); if (sdk < 30) fail(tr("Serve Android 11 o successivo", "Requires Android 11 or later"))
            if (!Shell.privileged()) return@action a.panel(Intent(Settings.Panel.ACTION_WIFI), Intent(Settings.ACTION_WIFI_SETTINGS))
            a.apply(true, { m.isWifiEnabled }) { set(true) }
            val sec = a["security"]; val r = Shell.priv("cmd wifi connect-network ${Shell.q(s)} $sec" + if (sec == "open") "" else " " + Shell.q(a.required("pass")))
            // L'output può ripetere la password: non va nel log.
            if (!r.ok || "fail" in r.out.lowercase()) fail(tr("Connessione rifiutata: controlla nome, protezione e password", "Connection refused: check name, security and password"))
            if (!poll(25_000, 500) { SystemValues.wifiConnected() && SystemValues.ssid().let { it == s || it.isEmpty() } }) fail(tr("La rete non si è collegata entro 25 secondi", "The network did not connect within 25 seconds")); return@action
        }
        val on = a.target(m.isWifiEnabled); if (!Shell.privileged()) { if (m.isWifiEnabled != on) a.panel(Intent(Settings.Panel.ACTION_WIFI), Intent(Settings.ACTION_WIFI_SETTINGS)); return@action }
        a.apply(on, { m.isWifiEnabled }) { set(on) }
    }
    action("bluetooth_toggle", c, "Bluetooth", "Bluetooth", onOff(), needs = if (sdk >= 33) n else setOf(Need.BT)) { a ->
        val b = sys<BluetoothManager>().adapter ?: fail(tr("Bluetooth non presente", "Bluetooth not available")); val on = a.target(b.isEnabled); if (b.isEnabled == on) return@action
        if (Shell.privileged()) return@action a.apply(on, { b.isEnabled }, 12_000) { val w = if (on) "enable" else "disable"; Shell.must(if (sdk >= 31) "cmd bluetooth_manager $w || svc bluetooth $w" else "svc bluetooth $w") }
        // Fino ad Android 12 un'app può ancora accenderlo e spegnerlo da sola.
        if (sdk < 33) { Kit.need(Need.BT); return@action a.apply(on, { b.isEnabled }, 12_000) { if (!(if (on) b.enable() else b.disable())) fail(tr("Android ha rifiutato la modifica", "Android refused the change")) } }
        a.panel(Intent(Settings.ACTION_BLUETOOTH_SETTINGS))
    }
    action("mobile_data", c, "Dati mobili", "Mobile data", onOff(), needs = n) { a ->
        val st = { runCatching { sys<TelephonyManager>().isDataEnabled }.getOrNull() }; val on = a.target(st()); if (!Shell.privileged()) return@action a.panel(Intent(Settings.Panel.ACTION_INTERNET_CONNECTIVITY), Intent(Settings.ACTION_WIRELESS_SETTINGS))
        a.apply(on, st) { Shell.must("svc data ${if (on) "enable" else "disable"}") }
    }
    action("airplane_set", c, "Modalità aereo", "Airplane mode", onOff(), needs = n) { a ->
        val on = a.target(airplaneOn()); if (!Shell.privileged()) { if (airplaneOn() != on) a.panel(Intent(Settings.ACTION_AIRPLANE_MODE_SETTINGS)); return@action }
        a.apply(on, { airplaneOn() }) { Shell.must(if (sdk >= 30) "cmd connectivity airplane-mode ${if (on) "enable" else "disable"}" else "settings put global airplane_mode_on ${if (on) 1 else 0} && am broadcast -a android.intent.action.AIRPLANE_MODE --ez state $on") }
    }
    action("hotspot_set", c, "Hotspot Wi-Fi", "Wi-Fi hotspot", onOff(), text("ssid", "Nome della rete (per attivare)", "Network name (to turn on)", "AutoDroid"), text("pass", "Password (almeno 8 caratteri)", "Password (at least 8 characters)"), needs = n) { a ->
        val on = a.target(hotspotOn()); if (!Shell.privileged() || sdk < 30) return@action a.panel(Intent("android.settings.TETHER_SETTINGS"), Intent().setClassName("com.android.settings", "com.android.settings.TetherSettings"), Intent(Settings.ACTION_WIRELESS_SETTINGS))
        if (on) { val p = a.required("pass"); if (p.length !in 8..63) fail(tr("La password deve avere da 8 a 63 caratteri", "The password must be 8 to 63 characters")); a.apply(true, { hotspotOn() }, 12_000) { if (!Shell.priv("cmd wifi start-softap ${Shell.q(a.required("ssid"))} wpa2 ${Shell.q(p)}").ok) fail(tr("Android ha rifiutato l'avvio dell'hotspot", "Android refused to start the hotspot")) } }
        else a.apply(false, { hotspotOn() }, 12_000) { Shell.must("cmd wifi stop-softap") }
    }
    action("nfc_set", c, "NFC", "NFC", onOff(), needs = n) { a ->
        val f = NfcAdapter.getDefaultAdapter(ctx) ?: fail(tr("NFC non presente", "NFC not available")); val on = a.target(f.isEnabled); if (!Shell.privileged()) { if (f.isEnabled != on) a.panel(Intent(Settings.Panel.ACTION_NFC), Intent(Settings.ACTION_NFC_SETTINGS)); return@action }
        a.apply(on, { f.isEnabled }) { val w = if (on) "enable" else "disable"; Shell.must("svc nfc $w || cmd nfc $w-nfc") }
    }
    action("location_mode", Cat.LOCATION, "Attiva o disattiva la posizione", "Turn location on or off", onOff(), needs = setOf(Need.SECURE)) { a ->
        val m = sys<LocationManager>(); val on = a.target(m.isLocationEnabled)
        if (secureOk()) return@action a.apply(on, { m.isLocationEnabled }) { Settings.Secure.putInt(ctx.contentResolver, Settings.Secure.LOCATION_MODE, if (on) Settings.Secure.LOCATION_MODE_HIGH_ACCURACY else Settings.Secure.LOCATION_MODE_OFF) }
        if (Shell.privileged()) return@action a.apply(on, { m.isLocationEnabled }) { Shell.must(if (sdk >= 30) "cmd location set-location-enabled $on" else "settings put secure location_mode ${if (on) 3 else 0}") }
        if (m.isLocationEnabled != on) a.panel(Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS))
    }
    action("battery_saver_set", Cat.DEVICE, "Risparmio energetico", "Battery saver", onOff(), needs = setOf(Need.SECURE)) { a ->
        val p = sys<PowerManager>(); val on = a.target(p.isPowerSaveMode); if (p.isPowerSaveMode == on) return@action
        if (on && SystemValues.plug() != "none") fail(tr("Android non attiva il risparmio energetico durante la ricarica", "Android does not enable battery saver while charging"))
        if (secureOk()) return@action a.apply(on, { p.isPowerSaveMode }) { Settings.Global.putInt(ctx.contentResolver, "low_power", if (on) 1 else 0) }
        if (Shell.privileged()) return@action a.apply(on, { p.isPowerSaveMode }) { Shell.must("cmd power set-mode ${if (on) 1 else 0}") }
        a.panel(Intent(Settings.ACTION_BATTERY_SAVER_SETTINGS))
    }
    action("dark_theme_set", Cat.SCREEN, "Tema scuro", "Dark theme", choice("state", "Stato", "State", "on|Attiva|Turn on", "off|Disattiva|Turn off", "toggle|Inverti|Toggle", "auto|Automatico|Automatic"), needs = n) { a ->
        val m = sys<UiModeManager>(); val auto = a["state"] == "auto"; val st = { m.nightMode == UiModeManager.MODE_NIGHT_YES }; val on = !auto && a.target(SystemValues.dark())
        if (!Shell.privileged()) return@action a.panel(Intent(Settings.ACTION_DISPLAY_SETTINGS))
        if (auto) Shell.must("cmd uimode night auto") else a.apply(on, st) { Shell.must("cmd uimode night ${if (on) "yes" else "no"}") }
    }
    action("screen_power", Cat.SCREEN, "Accendi o spegni lo schermo", "Turn screen on or off", onOff(), needs = setOf(Need.A11Y)) { a ->
        val p = sys<PowerManager>(); val on = a.target(p.isInteractive)
        a.apply(on, { p.isInteractive }, 3000) { when {
            Shell.privileged() -> Shell.must("input keyevent ${if (on) "KEYCODE_WAKEUP" else "KEYCODE_SLEEP"}")
            on -> { val w = p.newWakeLock(PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP or PowerManager.ON_AFTER_RELEASE, "autodroid:screen"); w.acquire(3000) }
            else -> if (!(A11yService.instance ?: fail(tr("Per spegnere lo schermo serve l'accessibilità, Shizuku o root", "Turning the screen off requires accessibility, Shizuku or root"))).performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_LOCK_SCREEN)) fail(tr("Android ha rifiutato il comando", "Android refused the command"))
        } }
    }
    fun Args.others() = pkgs().also { l -> if (ctx.packageName in l) fail(tr("AutoDroid non può agire su se stesso", "AutoDroid cannot act on itself")) }
    action("app_stop", Cat.APPS, "Chiudi forzatamente un'app", "Force stop app", Field("app", "App", "Apps", FT.APPS), needs = n) { a -> a.others().forEach { Shell.must("am force-stop ${Shell.q(it)}") } }
    action("app_enable", Cat.APPS, "Blocca o sblocca un'app", "Disable or enable app", Field("app", "App", "Apps", FT.APPS), onOff(), needs = n) { a ->
        a.others().forEach { p -> val st = { runCatching { ctx.packageManager.getApplicationInfo(p, 0).enabled }.getOrNull() }; if (st() == null) fail(tr("App non installata", "App not installed") + ": $p"); val on = a.target(st()); a.apply(on, st) { Shell.must(if (on) "pm enable --user current ${Shell.q(p)}" else "pm disable-user --user current ${Shell.q(p)}") } }
    }
    action("app_clear", Cat.APPS, "Cancella tutti i dati di un'app", "Clear all app data", Field("app", "App", "Apps", FT.APPS), needs = n) { a -> a.others().forEach { p -> Shell.must("pm clear --user current ${Shell.q(p)}").let { if ("Success" !in it) fail(it.take(200)) } } }
    action("shell", Cat.DEVICE, "Comando shell", "Shell command", multi("cmd", "Comando", "Command", hint = tr("I testi magici sono dati, non codice: non metterli in comandi annidati come sh -c", "Magic text is data, not code: keep it out of nested commands such as sh -c")), choice("as", "Esegui come", "Run as", "app|App normale|Normal app", "priv|Shizuku o root|Shizuku or root"), numb("timeout", "Tempo massimo (secondi)", "Timeout (seconds)", "30"), flag("strict", "Segnala errore se il comando fallisce", "Report an error if the command fails", true), variable("var", "Risultato nella variabile", "Output to variable"), variable("var_code", "Codice di uscita nella variabile", "Exit code to variable")) { a ->
        val cmd = shellTemplate(a.raw("cmd").ifBlank { fail(tr("Manca il comando", "Missing command")) }) { Magic.resolve(it, a.scope) }; val t = a.int("timeout", 30).coerceIn(1, 3600)
        val r = if (a["as"] == "priv") Shell.priv(cmd, t) else Shell.plain(cmd, t); a.save(r.out); a.save(r.code.toDouble(), "var_code")
        if (!r.ok && a.bool("strict")) fail(tr("codice di uscita", "exit code") + " ${r.code}: ${r.out.take(200)}")
    }
    action("reboot", Cat.DEVICE, "Riavvia o spegni il telefono", "Reboot or power off", choice("mode", "Operazione", "Operation", "reboot|Riavvia|Reboot", "off|Spegni|Power off", "recovery|Riavvia in recovery|Reboot to recovery", "bootloader|Riavvia nel bootloader|Reboot to bootloader"), needs = n) { a ->
        Store.log("W", a.scope.macro?.name ?: "", a.def.field("mode")!!.optLabel(a["mode"])); delay(1800) // il log viene scritto prima dello spegnimento
        Shell.must(when (a["mode"]) { "off" -> "svc power shutdown"; "recovery" -> "svc power reboot recovery"; "bootloader" -> "svc power reboot bootloader"; else -> "svc power reboot" })
    }
    action("setting_secure", Cat.DEVICE, "Modifica impostazione protetta", "Change secure setting", choice("table", "Gruppo", "Table", "secure|Protette (secure)|Secure", "global|Globali (global)|Global"), text("key", "Nome", "Key"), text("value", "Valore (vuoto = elimina)", "Value (empty = delete)"), needs = setOf(Need.SECURE)) { a ->
        val t = a["table"]; val k = a.required("key").trim(); val v = a["value"]; val r = ctx.contentResolver; fun cur() = if (t == "global") Settings.Global.getString(r, k) else Settings.Secure.getString(r, k)
        val done = v.isNotEmpty() && secureOk() && runCatching { if (t == "global") Settings.Global.putString(r, k, v) else Settings.Secure.putString(r, k, v) }.getOrDefault(false)
        if (!done) { if (!Shell.privileged()) Kit.need(Need.SECURE); Shell.must(if (v.isEmpty()) "settings delete $t ${Shell.q(k)}" else "settings put $t ${Shell.q(k)} ${Shell.q(v)}") }
        if (!poll(1500) { cur().orEmpty() == v }) fail(tr("Il valore non è cambiato: Android può averlo rifiutato", "The value did not change: Android may have refused it"))
    }
    action("font_scale", Cat.SCREEN, "Dimensione dei caratteri", "Font size", numb("scale", "Percentuale (100 = normale)", "Percent (100 = normal)", "100"), needs = setOf(Need.WRITE_SETTINGS)) { a ->
        val s = a.num("scale", 100.0) / 100; if (s !in 0.5..3.0) fail(tr("Valore non valido (da 50 a 300)", "Invalid value (50 to 300)"))
        if (Settings.System.canWrite(ctx)) Settings.System.putFloat(ctx.contentResolver, Settings.System.FONT_SCALE, s.toFloat()) else if (Shell.privileged()) Shell.must("settings put system font_scale $s") else Kit.need(Need.WRITE_SETTINGS)
    }
    action("display_density", Cat.SCREEN, "Dimensione degli elementi sullo schermo", "Display size", choice("mode", "Operazione", "Operation", "set|Imposta densità|Set density", "reset|Ripristina quella originale|Restore default"), numb("dpi", "Densità (dpi, più basso = più piccolo)", "Density (dpi, lower = smaller)", "420", showIf = "mode" to setOf("set")), needs = n) { a ->
        if (a["mode"] == "reset") return@action run { Shell.must("wm density reset") }; val d = a.int("dpi"); if (d !in 120..900) fail(tr("Densità non valida (da 120 a 900)", "Invalid density (120 to 900)")); Shell.must("wm density $d")
    }
}
