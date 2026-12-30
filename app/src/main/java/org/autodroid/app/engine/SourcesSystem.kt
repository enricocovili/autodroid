package org.autodroid.app.engine

import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.content.*
import android.content.res.Configuration
import android.hardware.camera2.CameraManager
import android.hardware.display.DisplayManager
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.net.*
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.nfc.NfcAdapter
import android.os.*
import android.provider.Settings
import android.telephony.*
import android.view.Display
import kotlinx.coroutines.*
import org.autodroid.app.core.*
import rikka.shizuku.Shizuku

private fun flagOn(c: Context, name: String) = Settings.Global.getInt(c.contentResolver, name, 0) == 1

/** Lo stato della torcia serve anche ad azioni e vincoli e non costa nulla: è l'unico ascoltatore sempre attivo. */
fun watchTorch(c: Context) {
    val on = HashSet<String>()
    val ch = OnChange<Boolean>(null) { _, v -> Engine.emit("torch", "state" to if (v) "on" else "off"); org.autodroid.app.svc.AssistWidget.refresh(c) }
    c.getSystemService(CameraManager::class.java).registerTorchCallback(object : CameraManager.TorchCallback() {
        override fun onTorchModeChanged(id: String, enabled: Boolean) {
            if (enabled) on += id else on -= id
            Bridge.torchOn = on.isNotEmpty()
            ch.push(on.isNotEmpty())
        }
    }, Handler(Looper.getMainLooper()))
}

fun systemSources(): List<Source> = listOf(
    Source("Wi-Fi", "wifi_state") {
        val ch = onOff("wifi_state", c.getSystemService(WifiManager::class.java).isWifiEnabled)
        receiver(WifiManager.WIFI_STATE_CHANGED_ACTION) { i -> when (i.getIntExtra(WifiManager.EXTRA_WIFI_STATE, -1)) { WifiManager.WIFI_STATE_ENABLED -> ch.push(true); WifiManager.WIFI_STATE_DISABLED -> ch.push(false) } }
    },
    Source("Rete Wi-Fi", "wifi_ssid") { wifiNetworks() },
    Source("Bluetooth", "bluetooth") {
        val ch = onOff("bluetooth", c.getSystemService(android.bluetooth.BluetoothManager::class.java).adapter?.isEnabled)
        receiver(BluetoothAdapter.ACTION_STATE_CHANGED, BluetoothDevice.ACTION_ACL_CONNECTED, BluetoothDevice.ACTION_ACL_DISCONNECTED, exported = true) { i ->
            if (i.action == BluetoothAdapter.ACTION_STATE_CHANGED) when (i.getIntExtra(BluetoothAdapter.EXTRA_STATE, -1)) { BluetoothAdapter.STATE_ON -> ch.push(true); BluetoothAdapter.STATE_OFF -> ch.push(false) }
            else {
                @Suppress("DEPRECATION") val d = i.getParcelableExtra<BluetoothDevice>(BluetoothDevice.EXTRA_DEVICE)
                val name = try { d?.alias ?: d?.name } catch (e: SecurityException) { null }
                Engine.emit("bluetooth", "state" to if (i.action == BluetoothDevice.ACTION_ACL_CONNECTED) "connected" else "disconnected", "bt_name" to name, "bt_address" to d?.address)
            }
        }
    },
    Source("Rete", "network", "ip_change") { defaultNetwork() },
    Source("VPN", "vpn") {
        val cm = c.getSystemService(ConnectivityManager::class.java); val up = HashSet<Network>()
        @Suppress("DEPRECATION") cm.allNetworks.filterTo(up) { cm.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true }
        val ch = onOff("vpn", up.isNotEmpty())
        network(NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_VPN).removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN).removeCapability(NetworkCapabilities.NET_CAPABILITY_TRUSTED).build(), object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(n: Network) { up += n; ch.push(true) }
            override fun onLost(n: Network) { up -= n; ch.push(up.isNotEmpty()) }
        })
    },
    Source("Modalità aereo", "airplane") {
        val ch = onOff("airplane", flagOn(c, Settings.Global.AIRPLANE_MODE_ON)); receiver(Intent.ACTION_AIRPLANE_MODE_CHANGED) { ch.push(it.getBooleanExtra("state", flagOn(c, Settings.Global.AIRPLANE_MODE_ON))) }
    },
    Source("Hotspot", "hotspot") {
        // Azione non documentata ma stabile da Android 4: 11 = spento, 13 = attivo.
        var ch: OnChange<Boolean>? = null
        val first = receiver("android.net.wifi.WIFI_AP_STATE_CHANGED", exported = true) { i -> when (i.getIntExtra("wifi_state", -1)) { 13 -> ch?.push(true); 11 -> ch?.push(false) } }
        ch = onOff("hotspot", first?.getIntExtra("wifi_state", 11) == 13)
    },
    Source("NFC", "nfc_state") {
        val ad = NfcAdapter.getDefaultAdapter(c) ?: fail(tr("NFC non presente", "NFC not available")); val ch = onOff("nfc_state", ad.isEnabled)
        receiver(NfcAdapter.ACTION_ADAPTER_STATE_CHANGED, exported = true) { when (it.getIntExtra(NfcAdapter.EXTRA_ADAPTER_STATE, -1)) { NfcAdapter.STATE_ON -> ch.push(true); NfcAdapter.STATE_OFF -> ch.push(false) } }
    },
    Source("USB", "usb_device") {
        receiver(UsbManager.ACTION_USB_DEVICE_ATTACHED, UsbManager.ACTION_USB_DEVICE_DETACHED) { i ->
            @Suppress("DEPRECATION") val d = i.getParcelableExtra<UsbDevice>(UsbManager.EXTRA_DEVICE)
            Engine.emit("usb_device", "state" to if (i.action == UsbManager.ACTION_USB_DEVICE_ATTACHED) "on" else "off", "usb_name" to listOfNotNull(d?.manufacturerName, d?.productName).joinToString(" ").ifEmpty { d?.deviceName }, "usb_vendor" to d?.vendorId, "usb_product" to d?.productId)
        }
    },
    Source("DNS privato", "private_dns") {
        fun read() = Settings.Global.getString(c.contentResolver, "private_dns_mode").orEmpty().ifEmpty { "opportunistic" } to Settings.Global.getString(c.contentResolver, "private_dns_specifier").orEmpty()
        val ch = OnChange(read()) { _, v -> Engine.emit("private_dns", "state" to v.first, "dns_mode" to v.first, "dns_host" to if (v.first == "hostname") v.second else "") }
        observe(Settings.Global.getUriFor("private_dns_mode"), Settings.Global.getUriFor("private_dns_specifier")) { ch.push(read()) }
    },

    Source("Batteria", "battery_level", "battery_temp", "power") {
        val lvl = OnChange<Int>(null) { o, n -> Engine.emit("battery_level", "battery_level" to n, "battery_level_prev" to o) }
        val temp = OnChange<Int>(null) { o, n -> emitIf("battery_temp", "battery_temp" to n / 10.0, "battery_temp_prev" to o / 10.0) }
        val plug = OnChange<Int>(null) { o, n -> if ((o == 0) != (n == 0)) Engine.emit("power", "state" to if (n != 0) "on" else "off", "power_source" to when (if (n != 0) n else o) { BatteryManager.BATTERY_PLUGGED_AC -> "ac"; BatteryManager.BATTERY_PLUGGED_WIRELESS -> "wireless"; BatteryManager.BATTERY_PLUGGED_USB -> "usb"; else -> "dock" }) }
        receiver(Intent.ACTION_BATTERY_CHANGED) { i ->
            val s = i.getIntExtra(BatteryManager.EXTRA_SCALE, 100).coerceAtLeast(1); i.getIntExtra(BatteryManager.EXTRA_LEVEL, -1).let { if (it >= 0) lvl.push(it * 100 / s) }
            i.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE).let { if (it != Int.MIN_VALUE) temp.push(it) }; plug.push(i.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0))
        }
    },
    Source("Risparmio energetico", "battery_saver") {
        val pm = c.getSystemService(PowerManager::class.java); val ch = onOff("battery_saver", pm.isPowerSaveMode); receiver(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED) { ch.push(pm.isPowerSaveMode) }
    },
    Source("Base", "dock") {
        // Il broadcast è persistente: quello già presente è lo stato iniziale, non un evento.
        val now = c.registerReceiver(null, IntentFilter(Intent.ACTION_DOCK_EVENT))?.getIntExtra(Intent.EXTRA_DOCK_STATE, 0) ?: 0
        val ch = OnChange(now) { o, n -> if ((o == 0) != (n == 0)) Engine.emit("dock", "state" to if (n != 0) "on" else "off", "dock_type" to if (maxOf(o, n) == Intent.EXTRA_DOCK_STATE_CAR) "car" else "desk") }
        receiver(Intent.ACTION_DOCK_EVENT) { ch.push(it.getIntExtra(Intent.EXTRA_DOCK_STATE, 0)) }
    },
    Source("Tema scuro", "dark_theme") {
        fun dark(k: Configuration) = k.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
        val ch = onOff("dark_theme", dark(c.resources.configuration))
        val cb = object : ComponentCallbacks { override fun onConfigurationChanged(k: Configuration) = ch.push(dark(k)); @Deprecated("") override fun onLowMemory() {} }
        c.registerComponentCallbacks(cb); onStop { c.unregisterComponentCallbacks(cb) }
    },
    Source("Fotocamera", "camera_used") {
        val cm = c.getSystemService(CameraManager::class.java); val busy = HashSet<String>(); val seen = HashSet<String>()
        val cb = object : CameraManager.AvailabilityCallback() {
            // La prima segnalazione per ogni fotocamera è lo stato iniziale.
            override fun onCameraUnavailable(id: String) { val first = seen.add(id); if (busy.add(id) && !first && busy.size == 1) Engine.emit("camera_used", "state" to "on", "camera_id" to id) }
            override fun onCameraAvailable(id: String) { seen.add(id); if (busy.remove(id) && busy.isEmpty()) Engine.emit("camera_used", "state" to "off", "camera_id" to id) }
        }
        cm.registerAvailabilityCallback(cb, main); onStop { cm.unregisterAvailabilityCallback(cb) }
    },
    Source("Impostazioni", "setting_change", key = ::byParams) {
        for (x in acts) try {
            val t = x.a.raw("table"); val name = x.a["name"].trim(); if (name.isEmpty()) continue; val r = c.contentResolver
            fun read() = when (t) { "secure" -> Settings.Secure.getString(r, name); "global" -> Settings.Global.getString(r, name); else -> Settings.System.getString(r, name) }.orEmpty()
            val u = when (t) { "secure" -> Settings.Secure.getUriFor(name); "global" -> Settings.Global.getUriFor(name); else -> Settings.System.getUriFor(name) }
            val ch = OnChange(read()) { o, n -> fire(x, mapOf("setting_name" to name, "setting_value" to n, "setting_prev" to o)) }
            observe(u) { ch.push(read()) }
        } catch (e: SecurityException) { Store.log("E", x.macro?.name ?: "", "${x.def.label}: ${tr("Android non permette di leggere questa impostazione", "Android does not allow reading this setting")}") }
    },
    Source("Lingua e ora", "locale_time_change") {
        receiver(Intent.ACTION_TIMEZONE_CHANGED, Intent.ACTION_TIME_CHANGED, Intent.ACTION_LOCALE_CHANGED) { Engine.emit("locale_time_change", "state" to when (it.action) { Intent.ACTION_TIMEZONE_CHANGED -> "zone"; Intent.ACTION_TIME_CHANGED -> "time"; else -> "locale" }) }
    },
    Source("Shizuku", "shizuku_state") {
        val ch = onOff("shizuku_state", Shell.shizukuRunning())
        val up = Shizuku.OnBinderReceivedListener { ch.push(true) }; val down = Shizuku.OnBinderDeadListener { ch.push(false) }
        Shizuku.addBinderReceivedListener(up); Shizuku.addBinderDeadListener(down); onStop { Shizuku.removeBinderReceivedListener(up); Shizuku.removeBinderDeadListener(down) }
    },
    Source("Log di sistema", "logcat") { scope.launch(Dispatchers.IO) { logcat() } },
    Source("SIM", "sim_change") {
        val tm = c.getSystemService(TelephonyManager::class.java)
        fun st(slot: Int) = when (tm.getSimState(slot)) { TelephonyManager.SIM_STATE_READY -> "ready"; TelephonyManager.SIM_STATE_ABSENT -> "absent"; else -> null }
        @Suppress("DEPRECATION") val n = if (Build.VERSION.SDK_INT >= 30) tm.activeModemCount else tm.phoneCount
        val ch = (0 until n).map { slot -> OnChange(st(slot)) { _, v -> Engine.emit("sim_change", "state" to v, "sim_slot" to slot + 1) } }
        receiver("android.intent.action.SIM_STATE_CHANGED", exported = true) { ch.forEachIndexed { i, x -> st(i)?.let(x::push) } }
    },

    Source("Schermo", "screen") {
        val ch = onOff("screen", c.getSystemService(PowerManager::class.java).isInteractive); receiver(Intent.ACTION_SCREEN_ON, Intent.ACTION_SCREEN_OFF) { ch.push(it.action == Intent.ACTION_SCREEN_ON) }
    },
    Source("Sblocco", "unlock") { receiver(Intent.ACTION_USER_PRESENT) { Engine.emit("unlock") } },
    Source("Rotazione automatica", "rotation") {
        fun read() = Settings.System.getInt(c.contentResolver, Settings.System.ACCELEROMETER_ROTATION, 0) == 1
        val ch = onOff("rotation", read()); observe(Settings.System.getUriFor(Settings.System.ACCELEROMETER_ROTATION)) { ch.push(read()) }
    },
    Source("Orientamento", "orientation") {
        val dm = c.getSystemService(DisplayManager::class.java)
        @Suppress("DEPRECATION") fun read(): String { val m = android.util.DisplayMetrics(); dm.getDisplay(Display.DEFAULT_DISPLAY)?.getRealMetrics(m); return if (m.widthPixels > m.heightPixels) "landscape" else "portrait" }
        val ch = OnChange(read()) { _, v -> Engine.emit("orientation", "state" to v) }
        val l = object : DisplayManager.DisplayListener { override fun onDisplayChanged(id: Int) { if (id == Display.DEFAULT_DISPLAY) ch.push(read()) }; override fun onDisplayAdded(id: Int) {}; override fun onDisplayRemoved(id: Int) {} }
        dm.registerDisplayListener(l, main); onStop { dm.unregisterDisplayListener(l) }
    },
    Source("Salvaschermo", "dream") { receiver(Intent.ACTION_DREAMING_STARTED, Intent.ACTION_DREAMING_STOPPED) { Engine.emit("dream", "state" to if (it.action == Intent.ACTION_DREAMING_STARTED) "on" else "off") } },
)

private fun Live.network(r: NetworkRequest, cb: ConnectivityManager.NetworkCallback) { val cm = c.getSystemService(ConnectivityManager::class.java); cm.registerNetworkCallback(r, cb, main); onStop { cm.unregisterNetworkCallback(cb) } }

private fun Live.wifiNetworks() {
    val cm = c.getSystemService(ConnectivityManager::class.java); val wm = c.getSystemService(WifiManager::class.java)
    val names = HashMap<Network, String>(); val unnamed = HashSet<Network>(); var warned = false
    @Suppress("DEPRECATION") val initial = cm.allNetworks.toHashSet() // già connesse all'avvio: non sono eventi
    @Suppress("DEPRECATION") fun ssid(k: NetworkCapabilities) = ((k.transportInfo as? WifiInfo) ?: wm.connectionInfo)?.ssid.orEmpty().let { if (it == WifiManager.UNKNOWN_SSID) "" else it.removeSurrounding("\"") }
    fun caps(n: Network, k: NetworkCapabilities) {
        val s = ssid(k); val old = names[n]
        if (s.isEmpty() && !warned) { warned = true; Store.log("E", "", "Wi-Fi: ${tr("nome della rete non disponibile: servono Posizione \"sempre\" e la localizzazione attiva", "network name unavailable: needs Location \"always\" and location turned on")}") }
        if (old != null && (old == s || s.isEmpty())) return
        names[n] = s
        if (n in initial) { initial -= n; return }
        fun up(name: String) = Engine.emit("wifi_ssid", "state" to "connected", "ssid" to name)
        // Il nome può arrivare un attimo dopo la connessione: si aspetta prima di segnalarla senza nome.
        if (s.isNotEmpty()) { if (unnamed.remove(n)) return; up(s) } else scope.launch(Dispatchers.Main) { delay(3000); if (names[n] == "") { unnamed += n; up("") } }
    }
    fun lost(n: Network) { initial -= n; unnamed -= n; names.remove(n)?.let { Engine.emit("wifi_ssid", "state" to "disconnected", "ssid" to it) } }
    val cb = if (Build.VERSION.SDK_INT >= 31) object : ConnectivityManager.NetworkCallback(FLAG_INCLUDE_LOCATION_INFO) {
        override fun onCapabilitiesChanged(n: Network, k: NetworkCapabilities) = caps(n, k); override fun onLost(n: Network) = lost(n)
    } else object : ConnectivityManager.NetworkCallback() {
        override fun onCapabilitiesChanged(n: Network, k: NetworkCapabilities) = caps(n, k); override fun onLost(n: Network) = lost(n)
    }
    network(NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI).removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET).build(), cb)
}

private fun Live.defaultNetwork() {
    val cm = c.getSystemService(ConnectivityManager::class.java)
    fun type(k: NetworkCapabilities?) = when { k == null -> "none"; k.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"; k.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "ethernet"; k.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "mobile"; k.hasTransport(NetworkCapabilities.TRANSPORT_VPN) -> "vpn"; else -> "other" }
    fun ip(p: LinkProperties?) = p?.linkAddresses.orEmpty().map { it.address }.filter { !it.isLoopbackAddress && !it.isLinkLocalAddress }.let { l -> l.firstOrNull { it is java.net.Inet4Address } ?: l.firstOrNull() }?.hostAddress.orEmpty()
    val net = OnChange(type(cm.getNetworkCapabilities(cm.activeNetwork))) { o, n -> Engine.emit("network", "state" to n, "network_type" to n, "network_prev" to o) }
    val addr = OnChange(ip(cm.getLinkProperties(cm.activeNetwork))) { o, n -> if (n.isNotEmpty()) Engine.emit("ip_change", "ip_address" to n, "ip_prev" to o) }
    // Nel passaggio tra due reti c'è un attimo senza rete: "nessuna rete" vale solo se dura.
    var gone: Job? = null
    val cb = object : ConnectivityManager.NetworkCallback() {
        override fun onCapabilitiesChanged(n: Network, k: NetworkCapabilities) { gone?.cancel(); net.push(type(k)) }
        override fun onLinkPropertiesChanged(n: Network, p: LinkProperties) { ip(p).let { if (it.isNotEmpty()) addr.push(it) } }
        override fun onLost(n: Network) { gone?.cancel(); gone = scope.launch { delay(3000); net.push("none") } }
    }
    cm.registerDefaultNetworkCallback(cb, main); onStop { cm.unregisterNetworkCallback(cb) }
}

/** Con Shizuku o root si interroga il log a intervalli (dal 13 Android può bloccare la lettura diretta in background); altrimenti si legge il flusso. */
private suspend fun Live.logcat() {
    fun line(l: String) { val x = parseLogLine(l) ?: return; if (x.pid != Process.myPid().toString()) emitIf("logcat", "logcat_message" to x.msg, "logcat_tag" to x.tag, "logcat_level" to x.level) }
    var last = "%d.%03d".format(System.currentTimeMillis() / 1000, System.currentTimeMillis() % 1000); var seen = emptySet<String>()
    var proc: java.lang.Process? = null; onStop { proc?.destroy() }
    while (currentCoroutineContext().isActive) {
        if (Shell.privileged()) {
            val r = try { Shell.priv("logcat -d -v epoch -T ${Shell.q(last)}", 20) } catch (e: CancellationException) { throw e } catch (e: Exception) { error(e); delay(60_000); continue }
            if (!r.ok) { error(ActionError(r.out.take(200))); delay(60_000); continue }
            val lines = r.out.lines(); for (l in lines) if (l !in seen) line(l)
            lines.lastOrNull { parseLogLine(it) != null }?.let { x -> last = parseLogLine(x)!!.ts; seen = lines.filter { parseLogLine(it)?.ts == last }.toSet() }
            delay(4000)
        } else {
            val p = ProcessBuilder("logcat", "-v", "epoch", "-T", "1").redirectErrorStream(true).start(); proc = p
            try { p.inputStream.bufferedReader().useLines { it.forEach(::line) } } catch (e: java.io.IOException) { if (!currentCoroutineContext().isActive) return } finally { p.destroy() }
            delay(30_000)
        }
    }
}
