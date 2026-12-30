package org.autodroid.app.engine

import android.annotation.SuppressLint
import android.app.AlarmManager
import android.app.PendingIntent
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.bluetooth.le.*
import android.content.*
import android.location.LocationManager
import android.os.Build
import android.os.ParcelUuid
import android.os.SystemClock
import kotlin.math.pow
import kotlinx.serialization.json.*
import kotlinx.coroutines.*
import org.autodroid.app.core.*
import org.autodroid.app.svc.CmdReceiver

// ---- logica pura ----

/** Un annuncio riconosciuto. [tx] è la potenza attesa a un metro (dBm), null se l'annuncio non la dichiara. */
data class BeaconAd(val type: String, val id: String, val uuid: String = "", val major: Int = -1, val minor: Int = -1, val namespace: String = "", val instance: String = "", val url: String = "", val tx: Int? = null) {
    fun vars(address: String, rssi: Int): Map<String, String> = mapOf("beacon_type" to type, "beacon_id" to id, "beacon_uuid" to uuid, "beacon_major" to major.takeIf { it >= 0 }.show(), "beacon_minor" to minor.takeIf { it >= 0 }.show(),
        "beacon_namespace" to namespace, "beacon_instance" to instance, "beacon_url" to url, "beacon_address" to address, "beacon_rssi" to rssi.toString(), "beacon_distance" to Beacons.distance(tx, rssi)?.let { (Math.round(it * 10) / 10.0).show() }.orEmpty())
}

/** Filtri di un trigger. I campi vuoti valgono «qualsiasi»; [prefix] e [mask] descrivono i byte da cercare nell'annuncio. */
class BeaconFilter(val kind: String, val uuid: String = "", val major: Int? = null, val minor: Int? = null, val namespace: String = "", val instance: String = "", val url: String = "", val address: String = "") {
    fun matches(ad: BeaconAd?, from: String): Boolean = if (kind == "address") from.equals(address, true) else ad != null && ad.type == kind && (uuid.isEmpty() || ad.uuid.equals(uuid, true)) && (major == null || ad.major == major) && (minor == null || ad.minor == minor) &&
        (namespace.isEmpty() || ad.namespace == namespace) && (instance.isEmpty() || ad.instance == instance) && ad.url.contains(url, true)

    /** Dati e maschera per il filtro del chip Bluetooth: con lo schermo spento Android lascia lavorare solo le scansioni filtrate. */
    fun bytes(): Pair<ByteArray, ByteArray> {
        val d = ArrayList<Byte>(); val m = ArrayList<Byte>()
        fun put(b: ByteArray, known: Boolean = true) { b.forEach { d += if (known) it else 0; m += if (known) -1 else 0 } }
        fun u16(v: Int?) = put(byteArrayOf(((v ?: 0) shr 8).toByte(), (v ?: 0).toByte()), v != null)
        when (kind) {
            "ibeacon" -> { put(byteArrayOf(2, 0x15)); put(if (uuid.isEmpty()) ByteArray(16) else Beacons.hex(uuid.replace("-", "")), uuid.isNotEmpty()); u16(major); u16(minor) }
            "eddystone_uid" -> { put(byteArrayOf(0)); put(ByteArray(1), false); put(if (namespace.isEmpty()) ByteArray(10) else Beacons.hex(namespace), namespace.isNotEmpty()); put(if (instance.isEmpty()) ByteArray(6) else Beacons.hex(instance), instance.isNotEmpty()) }
            "eddystone_url" -> put(byteArrayOf(0x10))
        }
        return d.toByteArray() to m.toByteArray()
    }

    companion object {
        private fun part(s: String, digits: Int, it: String, en: String): String = s.trim().removePrefix("0x").filter { it != '-' && it != ':' && it != ' ' }.lowercase().also { h -> if (h.isNotEmpty() && (h.length != digits || h.any { Character.digit(it, 16) < 0 })) fail(tr("$it non valido: servono $digits cifre esadecimali", "invalid $en: it needs $digits hexadecimal digits")) }
        private fun number(s: String, name: String): Int? = s.trim().ifEmpty { null }?.let { it.toDoubleOrNull()?.toInt()?.takeIf { n -> n in 0..65535 } ?: fail(tr("$name deve essere tra 0 e 65535", "$name must be between 0 and 65535")) }
        /** Legge i campi del trigger; un valore scritto male è un errore, non un filtro ignorato. */
        fun of(p: (String) -> String): BeaconFilter = when (val k = p("kind")) {
            "ibeacon" -> BeaconFilter(k, uuid = part(p("uuid"), 32, "UUID", "UUID").let { if (it.isEmpty()) "" else Beacons.uuid(it) }, major = number(p("major"), "major"), minor = number(p("minor"), "minor"))
            "eddystone_uid" -> BeaconFilter(k, namespace = part(p("namespace"), 20, "namespace", "namespace"), instance = part(p("instance"), 12, "instance", "instance"))
            "eddystone_url" -> BeaconFilter(k, url = p("url").trim())
            else -> BeaconFilter("address", address = part(p("address"), 12, "indirizzo", "address").ifEmpty { fail(tr("manca l'indirizzo Bluetooth", "missing Bluetooth address")) }.chunked(2).joinToString(":").uppercase())
        }
    }
}

object Beacons {
    const val APPLE = 0x004C; const val EDDYSTONE = 0xFEAA
    fun hex(s: String) = s.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
    private fun ByteArray.text(from: Int, to: Int) = (from until to).joinToString("") { "%02x".format(this[it]) }
    fun uuid(h: String) = listOf(0..7, 8..11, 12..15, 16..19, 20..31).joinToString("-") { h.substring(it) }
    private val schemes = listOf("http://www.", "https://www.", "http://", "https://")
    private val ends = listOf(".com", ".org", ".edu", ".net", ".info", ".biz", ".gov").let { l -> l.map { "$it/" } + l }

    /** Cerca iBeacon ed Eddystone tra le strutture «lunghezza, tipo, dati» di un annuncio. I byte arrivano da chiunque sia vicino: ogni lunghezza è verificata. */
    fun parse(r: ByteArray): BeaconAd? {
        var i = 0
        while (i < r.size) {
            val len = r[i].toInt() and 255; if (len == 0 || i + len >= r.size) return null
            val type = r[i + 1].toInt() and 255; val d = r.copyOfRange(i + 2, i + 1 + len)
            if (d.size >= 2) { val code = (d[0].toInt() and 255) or (d[1].toInt() and 255 shl 8); val b = d.copyOfRange(2, d.size)
                (if (type == 0xFF && code == APPLE) apple(b) else if (type == 0x16 && code == EDDYSTONE) eddystone(b) else null)?.let { return it } }
            i += len + 1
        }
        return null
    }
    private fun u16(b: ByteArray, i: Int) = (b[i].toInt() and 255 shl 8) or (b[i + 1].toInt() and 255)
    private fun apple(b: ByteArray): BeaconAd? {
        if (b.size < 23 || b[0].toInt() != 2 || b[1].toInt() != 0x15) return null
        val u = uuid(b.text(2, 18)); val major = u16(b, 18); val minor = u16(b, 20)
        return BeaconAd("ibeacon", "$u/$major/$minor", uuid = u, major = major, minor = minor, tx = b[22].toInt())
    }
    /** Eddystone dichiara la potenza a zero metri: a un metro sono 41 dBm in meno. */
    private fun eddystone(b: ByteArray): BeaconAd? = when {
        b.size >= 18 && b[0].toInt() == 0 -> { val n = b.text(2, 12); val x = b.text(12, 18); BeaconAd("eddystone_uid", "$n/$x", namespace = n, instance = x, tx = b[1] - 41) }
        b.size >= 3 && b[0].toInt() == 0x10 -> schemes.getOrNull(b[2].toInt())?.let { s ->
            val u = s + b.drop(3).joinToString("") { c -> ends.getOrNull(c.toInt()) ?: if (c in 0x21..0x7e) c.toInt().toChar().toString() else "" }; BeaconAd("eddystone_url", u, url = u, tx = b[1] - 41) }
        else -> null
    }
    /** Stima in metri in campo libero: muri e corpo umano la falsano facilmente di due o tre volte. */
    fun distance(tx: Int?, rssi: Int): Double? = if (tx == null || rssi >= 0 || rssi < -126) null else 10.0.pow((tx - rssi) / 20.0)

    /** Consegna alla sorgente attiva ciò che arriva dal sistema: risultati della scansione o la sveglia per controllare le uscite. */
    @Volatile internal var onIntent: ((Intent) -> Unit)? = null
}

/**
 * Presenza di un beacon per un trigger. Gli annunci si perdono spesso: è uscito solo dopo [away] ms di silenzio.
 * Lo stato iniziale è ignoto: ciò che si vede entro [LEARN] dall'avvio era già lì e non fa scattare nulla.
 */
class BeaconPresence(var inside: Boolean?, private val away: Long, now: Long) {
    private var start = now; private var seen = now
    /** Ritorna vero se è appena entrato. */
    fun sighted(now: Long): Boolean { seen = now; val was = inside; if (was == null && now - start > LEARN) { inside = true; return true }; inside = true; return was == false }
    /** Ritorna vero se è appena uscito. */
    fun tick(now: Long): Boolean { val was = inside; if (was == null) { if (now - start > LEARN) inside = false } else if (was && now - seen >= away) { inside = false; return true }; return false }
    /** Quando ricontrollare; null se non c'è nulla da attendere. */
    fun deadline(): Long? = when (inside) { null -> start + LEARN + 1; true -> seen + away; false -> null }
    /** Il Bluetooth era spento: il silenzio di quel periodo non è un'uscita. */
    fun resume(now: Long) { seen = now; if (inside == null) start = now }
    companion object { const val LEARN = 30_000L }
}

// ---- sorgente ----

/** Molto meno dell'assenza minima (15 s), così un gruppo in arrivo non sembra un'uscita. */
private const val BATCH_MS = 5_000L
private const val LAST = "#last"

@SuppressLint("MissingPermission")
private fun Live.beacons() {
    val bm = c.getSystemService(BluetoothManager::class.java); val adapter = bm?.adapter ?: fail(tr("questo telefono non ha il Bluetooth", "this phone has no Bluetooth"))
    if (!c.packageManager.hasSystemFeature(android.content.pm.PackageManager.FEATURE_BLUETOOTH_LE)) fail(tr("Bluetooth a basso consumo non disponibile", "Bluetooth Low Energy not available"))
    val needs = acts.flatMap { it.def.needs }.toSet(); if (needs.any { !Needs.ok(c, it) }) return // già segnalato: la sorgente riparte appena concessi
    fun now() = SystemClock.elapsedRealtime()

    class Watcher(val x: Act, val f: BeaconFilter, val p: BeaconPresence, val floor: Int, val key: String) { var last: Map<String, String> = emptyMap() }
    // Lo stato sopravvive alla chiusura del processo, ma non a un cambio dei filtri né a una macro disattivata: vedi la pulizia in Sources.sync.
    val prefs = statePrefs(c)
    val list = acts.mapNotNull { x ->
        try {
            val key = "beacon_${x.id}_" + x.def.fields.filter { it.key != "state" && it.key != "away" }.map { x.a[it.key] }.hashCode()
            val was = if (prefs.contains(key)) prefs.getBoolean(key, false) else null
            Watcher(x, BeaconFilter.of { x.a[it] }, BeaconPresence(was, (x.a.num("away", 60.0) * 1000).toLong().coerceIn(15_000, 3_600_000), now()), x.a["min_rssi"].trim().toDoubleOrNull()?.toInt() ?: -200, key).also { w ->
                // Se il telefono è già nel raggio e il beacon non si vede più, l'uscita deve comunque dire quale beacon era.
                if (was == true) runCatching { w.last = Json.parseToJsonElement(prefs.getString(key + LAST, "{}")!!).jsonObject.mapValues { it.value.jsonPrimitive.content } }
            }
        } catch (e: ActionError) { Store.log("E", x.macro?.name ?: "", "${x.def.label}: ${e.message}"); null }
    }
    prefs.edit().apply { prefs.all.keys.filter { k -> k.startsWith("beacon_") && list.none { k.removeSuffix(LAST) == it.key } }.forEach { remove(it) } }.apply()
    if (list.isEmpty()) return

    val am = c.getSystemService(AlarmManager::class.java); val lm = c.getSystemService(LocationManager::class.java)
    fun intent(action: String, code: Int, flags: Int) = PendingIntent.getBroadcast(c, code, Intent(c, CmdReceiver::class.java).setAction(action), flags or PendingIntent.FLAG_UPDATE_CURRENT)
    // Il sistema aggiunge i risultati all'intent: deve essere modificabile. È esplicito, quindi nessun'altra app può riceverlo.
    val scanPi = intent(CmdReceiver.BEACON, 3, if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0); val alarmPi = intent(CmdReceiver.BEACON, 4, PendingIntent.FLAG_IMMUTABLE)
    // A gruppi, se il chip Bluetooth lo permette: accanto a un beacon arriverebbe altrimenti un annuncio al secondo.
    var batch = if (adapter.isOffloadedFilteringSupported && adapter.isOffloadedScanBatchingSupported) BATCH_MS else 0L
    var timer: Job? = null; var alarmAt = 0L; var on = false; val lock = Any()

    fun moved(w: Watcher, enter: Boolean) { Sources.briefWake(c); fire(w.x, w.last + ("state" to if (enter) "enter" else "exit")) }
    fun save(w: Watcher) = w.p.inside?.let { v -> if (!prefs.contains(w.key) || prefs.getBoolean(w.key, false) != v) prefs.edit().putBoolean(w.key, v).putString(w.key + LAST, JsonObject(w.last.mapValues { JsonPrimitive(it.value) }).toString()).apply() }
    /** Un solo timer nel processo e, per quando la CPU dorme, un solo allarme: si riarma quando serve, non a ogni annuncio. */
    fun check() {
        synchronized(lock) {
            if (!on) return
            // Senza localizzazione Android tace: non è un'uscita, e finché resta spenta non c'è nulla da controllare.
            if (!lm.isLocationEnabled) { list.forEach { it.p.resume(now()) }; timer?.cancel(); timer = null; am.cancel(alarmPi); alarmAt = 0; return }
            for (w in list) { if (w.p.tick(now())) moved(w, false); save(w) }
            val next = list.mapNotNull { it.p.deadline() }.minOrNull(); timer?.cancel(); timer = null
            if (next == null) { am.cancel(alarmPi); alarmAt = 0; return }
            val at = maxOf(next, now() + 1000); timer = scope.launch { delay(at - now()); check() }
            if (list.any { it.p.inside == true } && (alarmAt <= now() || at < alarmAt)) {
                alarmAt = at
                // Non esatto: si ripete per tutto il tempo passato accanto al beacon. A telefono addormentato l'uscita può arrivare con qualche minuto di ritardo.
                am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, at, alarmPi)
            }
        }
    }
    fun sighted(r: ScanResult) {
        val from = r.device.address.orEmpty(); val ad = r.scanRecord?.bytes?.let(Beacons::parse); var changed = false
        synchronized(lock) {
            for (w in list) if (r.rssi >= w.floor && w.f.matches(ad, from)) {
                w.last = (ad ?: BeaconAd("address", from)).vars(from, r.rssi); val was = w.p.inside
                if (w.p.sighted(now())) moved(w, true); if (was != w.p.inside) { save(w); changed = true }
            }
        }
        if (changed) check()
    }
    fun scan() {
        val s = adapter.bluetoothLeScanner ?: return
        val filters = list.map { w -> ScanFilter.Builder().apply {
            val (d, m) = w.f.bytes(); val sv = ParcelUuid.fromString("0000feaa-0000-1000-8000-00805f9b34fb")
            when (w.f.kind) { "ibeacon" -> setManufacturerData(Beacons.APPLE, d, m); "address" -> setDeviceAddress(w.f.address); else -> setServiceData(sv, d, m) }
        }.build() }.distinct()
        runCatching { s.stopScan(scanPi) } // una scansione rimasta da un processo precedente avrebbe i filtri vecchi
        fun start() = s.startScan(filters, ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_POWER).setReportDelay(batch).build(), scanPi)
        var e = start(); if (e != 0 && e != ScanCallback.SCAN_FAILED_ALREADY_STARTED && batch > 0) { batch = 0; e = start() }
        if (e != 0 && e != ScanCallback.SCAN_FAILED_ALREADY_STARTED) fail(tr("Android ha rifiutato la scansione Bluetooth (codice $e)", "Android refused the Bluetooth scan (code $e)"))
        synchronized(lock) { on = true; list.forEach { it.p.resume(now()) } }; check()
    }
    fun halt() { synchronized(lock) { on = false; timer?.cancel(); timer = null; alarmAt = 0 }; am.cancel(alarmPi); runCatching { adapter.bluetoothLeScanner?.stopScan(scanPi) } }

    val handler: (Intent) -> Unit = { i ->
        val e = i.getIntExtra(BluetoothLeScanner.EXTRA_ERROR_CODE, 0)
        if (e != 0) Store.log("E", "", "Beacon: ${tr("scansione Bluetooth interrotta (codice $e)", "Bluetooth scan stopped (code $e)")}")
        @Suppress("DEPRECATION") val l = i.getParcelableArrayListExtra<ScanResult>(BluetoothLeScanner.EXTRA_LIST_SCAN_RESULT)
        if (l == null) check() else l.forEach(::sighted)
    }
    Beacons.onIntent = handler
    onStop { if (Beacons.onIntent === handler) Beacons.onIntent = null; halt() }
    receiver(BluetoothAdapter.ACTION_STATE_CHANGED, exported = true) { i -> when (i.getIntExtra(BluetoothAdapter.EXTRA_STATE, -1)) { BluetoothAdapter.STATE_ON -> scan(); BluetoothAdapter.STATE_TURNING_OFF, BluetoothAdapter.STATE_OFF -> halt() } }
    receiver(LocationManager.MODE_CHANGED_ACTION, exported = true) { synchronized(lock) { list.forEach { it.p.resume(now()) } }; check() }
    if (!lm.isLocationEnabled) Store.log("E", "", "Beacon: ${tr("la localizzazione del telefono è spenta, Android non mostra i beacon finché non la attivi", "the phone's location is off, Android hides beacons until you turn it on")}")
    if (adapter.isEnabled) scan() else log("Beacon: ${tr("in attesa che il Bluetooth venga acceso", "waiting for Bluetooth to be turned on")}")
}

internal fun beaconTriggers() {
    val ib = "kind" to setOf("ibeacon"); val uid = "kind" to setOf("eddystone_uid")
    trig("beacon", Cat.LOCATION, "Beacon Bluetooth", "Bluetooth beacon", choice("state", "Quando", "When", "enter|Entra nel raggio|Comes in range", "exit|Esce dal raggio|Goes out of range", "any|A ogni cambiamento|On any change"),
        choice("kind", "Tipo", "Type", "ibeacon|iBeacon", "eddystone_uid|Eddystone UID", "eddystone_url|Eddystone URL", "address|Indirizzo Bluetooth|Bluetooth address"),
        text("uuid", "UUID (vuoto = qualsiasi)", "UUID (empty = any)", hint = "f7826da6-4fa2-4e98-8024-bc5b71e0893e", showIf = ib), numb("major", "Major (vuoto = qualsiasi)", "Major (empty = any)", showIf = ib), numb("minor", "Minor (vuoto = qualsiasi)", "Minor (empty = any)", showIf = ib),
        text("namespace", "Namespace, 20 cifre esadecimali (vuoto = qualsiasi)", "Namespace, 20 hex digits (empty = any)", showIf = uid), text("instance", "Instance, 12 cifre esadecimali (vuoto = qualsiasi)", "Instance, 12 hex digits (empty = any)", showIf = uid),
        text("url", "L'indirizzo web contiene (vuoto = qualsiasi)", "Web address contains (empty = any)", showIf = "kind" to setOf("eddystone_url")), text("address", "Indirizzo del dispositivo", "Device address", hint = "AA:BB:CC:DD:EE:FF", showIf = "kind" to setOf("address")),
        numb("away", "Secondi senza segnale per considerarlo uscito", "Seconds without signal to consider it gone", "60"), numb("min_rssi", "Segnale minimo in dBm, per esempio -80 (vuoto = qualsiasi)", "Minimum signal in dBm, for example -80 (empty = any)"),
        needs = setOf(Need.BT, Need.LOCATION, Need.BG_LOCATION), gives = "beacon_id beacon_distance beacon_rssi beacon_type beacon_uuid beacon_major beacon_minor beacon_namespace beacon_instance beacon_url beacon_address state") { a, e ->
        e["trigger_id"] == a.node.id && a.raw("state").let { it == "any" || it == e["state"] } }
}
internal fun beaconSources(): List<Source> = listOf(Source("Beacon", "beacon", key = ::byParams) { beacons() })
