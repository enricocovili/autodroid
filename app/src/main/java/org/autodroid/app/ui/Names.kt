package org.autodroid.app.ui

import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.pm.*
import android.hardware.*
import android.util.LruCache
import androidx.compose.runtime.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.platform.LocalContext
import androidx.core.graphics.drawable.toBitmap
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import org.autodroid.app.core.*

class AppItem(val pkg: String, val label: String, val launchable: Boolean)

/** Elenco delle app: nomi e icone si caricano fuori dal thread principale e una volta sola. */
object Apps {
    val list = MutableStateFlow<List<AppItem>?>(null)
    val names = list.map { l -> l.orEmpty().associate { it.pkg to it.label } }
    private val icons = LruCache<String, ImageBitmap>(150)
    suspend fun load(c: Context) = withContext(Dispatchers.IO) {
        val pm = c.packageManager
        val launch = pm.queryIntentActivities(android.content.Intent(android.content.Intent.ACTION_MAIN).addCategory(android.content.Intent.CATEGORY_LAUNCHER), 0).mapTo(HashSet()) { it.activityInfo.packageName }
        list.value = pm.getInstalledApplications(0).map { AppItem(it.packageName, it.loadLabel(pm).toString(), it.packageName in launch) }.sortedBy { it.label.lowercase() }
    }
    fun cached(p: String): ImageBitmap? = icons[p]
    suspend fun icon(c: Context, p: String): ImageBitmap? = icons[p] ?: withContext(Dispatchers.IO) { runCatching { c.packageManager.getApplicationIcon(p).toBitmap(96, 96).asImageBitmap().also { icons.put(p, it) } }.getOrNull() }
}

/** Dispositivi associati: indirizzo e nome. Vuoto senza permesso. */
@SuppressLint("MissingPermission") fun pairedDevices(c: Context): List<Pair<String, String>> =
    runCatching { c.getSystemService(BluetoothManager::class.java)?.adapter?.bondedDevices.orEmpty().map { it.address to (it.alias() ?: it.name ?: it.address) }.sortedBy { it.second.lowercase() } }.getOrDefault(emptyList())
@SuppressLint("MissingPermission") private fun android.bluetooth.BluetoothDevice.alias() = if (android.os.Build.VERSION.SDK_INT >= 30) alias else null

/** Sensori del telefono, uno per tipo: il valore salvato è il numero del tipo Android. */
fun sensors(c: Context): List<Pair<String, String>> = c.getSystemService(SensorManager::class.java).let { sm -> sm.getSensorList(Sensor.TYPE_ALL).map { it.type }.distinct().mapNotNull { sm.getDefaultSensor(it) }.map { it.type.toString() to sensorName(it) } }
private fun sensorName(s: Sensor) = when (s.type) {
    Sensor.TYPE_ACCELEROMETER -> tr("Accelerometro", "Accelerometer"); Sensor.TYPE_LIGHT -> tr("Luce ambientale", "Ambient light"); Sensor.TYPE_PROXIMITY -> tr("Prossimità", "Proximity")
    Sensor.TYPE_GYROSCOPE -> tr("Giroscopio", "Gyroscope"); Sensor.TYPE_MAGNETIC_FIELD -> tr("Campo magnetico", "Magnetic field"); Sensor.TYPE_PRESSURE -> tr("Pressione atmosferica", "Air pressure")
    Sensor.TYPE_GRAVITY -> tr("Gravità", "Gravity"); Sensor.TYPE_LINEAR_ACCELERATION -> tr("Accelerazione lineare", "Linear acceleration"); Sensor.TYPE_ROTATION_VECTOR -> tr("Vettore di rotazione", "Rotation vector")
    Sensor.TYPE_RELATIVE_HUMIDITY -> tr("Umidità", "Humidity"); Sensor.TYPE_AMBIENT_TEMPERATURE -> tr("Temperatura ambiente", "Ambient temperature"); Sensor.TYPE_STEP_COUNTER -> tr("Contapassi", "Step counter"); Sensor.TYPE_HEART_RATE -> tr("Battito cardiaco", "Heart rate")
    else -> s.name
}

fun placeLabel(v: String) = v.split(",").map { it.trim() }.let { p -> if (p.size < 2) v else tr("${p[0]}, ${p[1]}", "${p[0]}, ${p[1]}") + (p.getOrNull(2)?.takeIf { it.isNotEmpty() }?.let { tr(" entro $it m", " within $it m") } ?: "") }

/** Traduce i valori salvati (pacchetti, id, indirizzi) in nomi leggibili per i riassunti. */
@Composable fun rememberNamer(): (FT, String) -> String {
    val c = LocalContext.current; val macros by Store.macros.collectAsStateWithLifecycle(); val apps by remember { Apps.names }.collectAsStateWithLifecycle(emptyMap()); val t = Access.tick.intValue
    LaunchedEffect(Unit) { if (Apps.list.value == null) Apps.load(c) }
    val bt by produceState(emptyMap<String, String>(), t) { value = withContext(Dispatchers.IO) { pairedDevices(c).toMap() } }
    val sens by produceState(emptyMap<String, String>()) { value = withContext(Dispatchers.IO) { sensors(c).toMap() } }
    return remember(macros, apps, bt, sens) { { f, v -> when (f) {
        FT.APPS -> v.split(",").map { it.trim() }.filter { it.isNotEmpty() }.let { l -> l.take(3).joinToString(", ") { apps[it] ?: it } + if (l.size > 3) " +${l.size - 3}" else "" }
        FT.MACRO -> v.split(",").joinToString(", ") { r -> macros.firstOrNull { it.id == r.trim() }?.name ?: if (Regex("[0-9a-f]{8}-[0-9a-f]{4}").matches(r.trim())) tr("macro eliminata", "deleted macro") else r }
        FT.BT -> bt[v] ?: v; FT.SENSOR -> sens[v] ?: v; FT.PLACE -> placeLabel(v); FT.SCENE -> sceneName(v)
        else -> v
    } } }
}
