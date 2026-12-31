package org.autodroid.app.ui

import android.content.Context
import android.content.Intent
import android.graphics.BitmapFactory
import android.net.Uri
import android.util.LruCache
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.*
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Place
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.*
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.*
import java.io.File
import kotlin.math.*
import kotlinx.coroutines.*
import org.autodroid.app.BuildConfig
import org.autodroid.app.core.*
import org.autodroid.app.engine.*

// ---- apri in una mappa ----

private fun Context.web(url: String) = open(Intent(Intent.ACTION_VIEW, Uri.parse(url)))

/** Apre un punto nell'app di mappe, in Google Maps o in OpenStreetMap. Senza app di mappe si passa al browser. [text] vuoto = solo icona. */
@Composable fun MapMenu(lat: Double, lon: Double, text: String? = null) {
    val c = LocalContext.current; val say = LocalSay.current; var open by remember { mutableStateOf(false) }; val label = tr("Apri nella mappa", "Open in maps")
    fun go(f: () -> Boolean) { open = false; if (!f()) say(tr("Nessuna app può aprire la mappa", "No app can open the map")) }
    Box {
        if (text == null) Act(Icons.Outlined.Map, label, tint = MaterialTheme.colorScheme.primary) { open = true }
        else TextButton({ open = true }) { Icon(Icons.Outlined.Map, null, Modifier.size(18.dp)); Spacer(Modifier.width(8.dp)); Text(text) }
        DropdownMenu(open, { open = false }) {
            DropdownMenuItem({ Text(tr("App di mappe", "Maps app")) }, { go { c.open(Intent(Intent.ACTION_VIEW, Uri.parse(Geo.uri(lat, lon)))) || c.web(Geo.osm(lat, lon)) } }, leadingIcon = { Icon(Icons.Outlined.Place, null) })
            DropdownMenuItem({ Text("Google Maps") }, { go { c.web(Geo.google(lat, lon)) } }, leadingIcon = { Icon(Icons.Outlined.Public, null) })
            DropdownMenuItem({ Text("OpenStreetMap") }, { go { c.web(Geo.osm(lat, lon)) } }, leadingIcon = { Icon(Icons.Outlined.Public, null) })
        }
    }
}

// ---- riquadri ----

/** Immagini della mappa aperta. Le letture dal disco e dalla rete avvengono solo per i riquadri visibili. */
private class MapTiles(c: Context) {
    private val store = TileStore(File(c.cacheDir, "tiles"), "AutoDroid/${BuildConfig.VERSION_NAME} (${BuildConfig.APPLICATION_ID})")
    private val mem = LruCache<Tile, ImageBitmap>(96); private val net = Dispatchers.IO.limitedParallelism(4)
    /** Cambia a ogni immagine arrivata: chi disegna la legge per ridisegnare. */
    var version by mutableIntStateOf(0); private set
    val failed = mutableStateMapOf<Tile, Boolean>()
    /** Il server ha rifiutato: niente altre richieste finché l'utente non riprova. */
    var refused by mutableStateOf(false); private set

    operator fun get(t: Tile): ImageBitmap? = mem[t]
    suspend fun trim() = withContext(Dispatchers.IO) { store.trim() }
    fun retry() { failed.clear(); refused = false }
    private suspend fun show(t: Tile, png: ByteArray) {
        val b = withContext(Dispatchers.Default) { BitmapFactory.decodeByteArray(png, 0, png.size)?.asImageBitmap() } ?: throw java.io.IOException("PNG"); mem.put(t, b); version++
    }
    suspend fun load(t: Tile) {
        if (mem[t] != null) return
        val old = withContext(Dispatchers.IO) { store.cached(t) }; if (old != null) runCatching { show(t, old.png) }.onFailure { if (it is CancellationException) throw it }
        if (old != null && store.fresh(old)) return
        if (refused) { if (old == null) failed[t] = true; return }
        // Chi scorre o ingrandisce in fretta non scarica i riquadri di passaggio.
        delay(200)
        try { show(t, withContext(net) { store.get(t) }); failed.remove(t) }
        catch (e: CancellationException) { throw e } catch (e: Exception) { if (e is TileError) refused = true; if (old == null) failed[t] = true }
    }
}

private val camSaver = listSaver<MutableState<MapCam>, Double>({ it.value.run { listOf(x, y, zoom) } }, { mutableStateOf(MapCam(it[0], it[1], it[2])) })
private val Pin = Color(0xFFB8322A)
private fun metres(r: Double) = if (r < 1000) "${r.roundToLong()} m" else "%.1f km".format(r / 1000)

/**
 * Scelta di un punto: il segnaposto resta al centro e si muove la mappa. [radius] nullo = luogo senza raggio.
 * [done] riceve il punto e il raggio solo se sono stati cambiati, così un valore scritto a mano resta com'era.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable fun MapPicker(start: Pair<Double, Double>?, radius: Double?, minRadius: Double, close: () -> Unit, done: (Pair<Double, Double>?, Long?) -> Unit) {
    val c = LocalContext.current; val den = LocalDensity.current.density.toDouble(); val scope = rememberCoroutineScope(); val grant = rememberGrant(); val ok = rememberOk(Need.LOCATION)
    val tiles = remember { MapTiles(c.applicationContext) }; var retry by remember { mutableIntStateOf(0) }
    var r by rememberSaveable { mutableStateOf(radius?.coerceAtLeast(minRadius)) }; var newRadius by rememberSaveable { mutableStateOf(false) }; var moved by rememberSaveable { mutableStateOf(false) }
    // Senza un punto si parte dal mondo intero: la zona in cui ci si trova si chiede solo toccando il pulsante.
    val state = rememberSaveable(saver = camSaver) { mutableStateOf(if (start == null) MapCam.at(25.0, 10.0, 1.5) else MapCam.at(start.first, start.second, r?.let { MapCam.fit(start.first, it, 300.0) } ?: 15.0)) }; var cam by state
    var size by remember { mutableStateOf(IntSize.Zero) }; var busy by remember { mutableStateOf(false) }; var err by remember { mutableStateOf<String?>(null) }
    fun move(x: MapCam) { cam = x; moved = true; err = null }
    fun here() { if (!ok) grant(Need.LOCATION) else { busy = true; err = null; scope.launch {
        val l = currentLocation(c); busy = false
        if (l == null) err = noLocation() else move(MapCam.at(l.latitude, l.longitude, r?.let { MapCam.fit(l.latitude, it, 300.0) } ?: max(cam.zoom, 16.0)))
    } } }
    val spots by remember { derivedStateOf { cam.tiles(size.width / den, size.height / den) } }; val wanted by remember { derivedStateOf { spots.map { it.tile }.distinct() } }
    LaunchedEffect(Unit) { tiles.trim() }
    for (t in wanted) key(t) { LaunchedEffect(retry) { tiles.load(t) } }

    ModalBottomSheet(close, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true), sheetGesturesEnabled = false, dragHandle = null, containerColor = MaterialTheme.colorScheme.surface) {
        Column(Modifier.fillMaxHeight(.92f)) {
            Row(Modifier.padding(start = 4.dp, end = 16.dp, top = 8.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Act(Icons.Outlined.Close, tr("Chiudi", "Close"), onClick = close); Text(tr("Scegli sulla mappa", "Pick on map"), Modifier.weight(1f).padding(horizontal = 4.dp).semantics { heading() }, style = MaterialTheme.typography.titleLarge)
                Button({ done(if (moved) cam.lat to cam.lon else null, r?.takeIf { newRadius }?.roundToLong()) }, enabled = start != null || moved) { Text(tr("Usa questo", "Use this")) }
            }
            Box(Modifier.weight(1f).fillMaxWidth().clipToBounds().background(Color(0xFFDDE4DF)).onSizeChanged { size = it }) {
                val step = 80.0
                Canvas(Modifier.fillMaxSize()
                    // Con due dita si ingrandisce attorno al segnaposto, che così non si sposta dal punto scelto.
                    .pointerInput(Unit) { detectTransformGestures { _, pan, z, _ -> if (z != 1f) cam = cam.zoomBy(log2(z.toDouble())) else if (pan != Offset.Zero) move(cam.shift(-pan.x / den, -pan.y / den)) } }
                    .pointerInput(Unit) {
                        fun to(o: Offset) = cam.shift((o.x - this.size.width / 2.0) / den, (o.y - this.size.height / 2.0) / den)
                        detectTapGestures(onDoubleTap = { move(to(it).zoomBy(1.0)) }) { move(to(it)) }
                    }
                    .semantics {
                        contentDescription = tr("Mappa. Il segnaposto è al centro", "Map. The pin is at the centre")
                        customActions = listOf(Triple(tr("Sposta a nord", "Move north"), 0.0, -step), Triple(tr("Sposta a sud", "Move south"), 0.0, step), Triple(tr("Sposta a ovest", "Move west"), -step, 0.0), Triple(tr("Sposta a est", "Move east"), step, 0.0))
                            .map { (l, x, y) -> CustomAccessibilityAction(l) { move(cam.shift(x, y)); true } }
                    }) {
                    tiles.version
                    for (s in spots) {
                        // I bordi si arrotondano uno per uno: nessuna fessura tra i riquadri.
                        val x = (s.left * den).roundToInt(); val y = (s.top * den).roundToInt(); val to = IntSize(((s.left + s.size) * den).roundToInt() - x, ((s.top + s.size) * den).roundToInt() - y)
                        // In attesa del riquadro si mostra la parte corrispondente di uno meno dettagliato.
                        for (k in 0..min(5, s.tile.z)) { val b = tiles[s.tile.up(k)] ?: continue; val part = max(1, b.width shr k); val m = (1 shl k) - 1
                            drawImage(b, IntOffset((s.tile.x and m) * part, (s.tile.y and m) * part), IntSize(part, part), IntOffset(x, y), to); break }
                    }
                    r?.let { val px = (cam.span(it) * den).coerceAtMost(20_000.0).toFloat(); drawCircle(Pin.copy(alpha = .16f), px); drawCircle(Pin, px, style = Stroke(2.dp.toPx())) }
                    drawCircle(Color.White, 5.dp.toPx()); drawCircle(Pin, 3.dp.toPx())
                }
                // La punta dell'icona, a 22/24 dell'altezza, cade sul centro.
                Icon(Icons.Filled.Place, null, Modifier.align(Alignment.Center).offset(y = (-18).dp).size(44.dp), tint = Pin)
                if (tiles.failed.isNotEmpty() && wanted.any { it in tiles.failed }) Surface(Modifier.align(Alignment.TopCenter).padding(12.dp).semantics { liveRegion = LiveRegionMode.Polite }, shape = MaterialTheme.shapes.medium, color = MaterialTheme.colorScheme.errorContainer) {
                    Row(Modifier.padding(start = 14.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(if (tiles.refused) tr("Il server della mappa ha rifiutato la richiesta", "The map server refused the request") else tr("Mappa non scaricata: controlla la connessione", "Map not downloaded: check the connection"), Modifier.weight(1f, false), style = MaterialTheme.typography.bodySmall)
                        TextButton({ tiles.retry(); retry++ }) { Text(tr("Riprova", "Retry")) }
                    }
                }
                Column(Modifier.align(Alignment.CenterEnd).padding(end = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    MapKey(Icons.Outlined.Add, tr("Ingrandisci", "Zoom in")) { cam = cam.zoomBy(1.0) }; MapKey(Icons.Outlined.Remove, tr("Riduci", "Zoom out")) { cam = cam.zoomBy(-1.0) }
                    MapKey(Icons.Outlined.MyLocation, tr("Usa posizione attuale", "Use current location"), busy) { here() }
                }
                Text("© OpenStreetMap contributors", Modifier.align(Alignment.BottomEnd).background(Color.White.copy(alpha = .85f)).clickable(onClickLabel = tr("Apri la licenza", "Open the licence")) { c.web("https://www.openstreetmap.org/copyright") }.padding(horizontal = 6.dp, vertical = 3.dp), color = Color(0xFF14201B), style = MaterialTheme.typography.labelSmall)
            }
            Column(Modifier.padding(horizontal = 20.dp, vertical = 12.dp)) {
                val at = if (moved || start == null) cam.lat to cam.lon else start
                Text(if (start == null && !moved) tr("Sposta la mappa o tocca un punto", "Move the map or tap a point") else "${Geo.coord(at.first)}, ${Geo.coord(at.second)}", Modifier.semantics { liveRegion = LiveRegionMode.Polite }, style = MaterialTheme.typography.titleSmall)
                r?.let { v ->
                    val lo = ln(minRadius); val hi = ln(max(10_000.0, radius ?: 0.0)); val label = tr("Raggio: ", "Radius: ") + metres(v)
                    Text(label, Modifier.clearAndSetSemantics { }, style = MaterialTheme.typography.bodySmall)
                    Slider(((ln(v) - lo) / (hi - lo)).toFloat().coerceIn(0f, 1f), { f ->
                        val x = Geo.nice(exp(lo + f * (hi - lo))).toDouble().coerceAtLeast(minRadius); r = x; newRadius = true
                        // Il cerchio deve restare visibile.
                        cam = cam.copy(zoom = min(cam.zoom, MapCam.fit(cam.lat, x, 300.0) + 0.5))
                    }, Modifier.semantics { contentDescription = label })
                }
                if (start != null && !moved && abs(start.first) > MapCam.MAX_LAT) Hint(tr("La mappa arriva a 85° di latitudine: oltre, scrivi le coordinate a mano.", "The map stops at 85° of latitude: beyond that, type the coordinates."))
                err?.let { Hint(it, true) }
            }
        }
    }
}

@Composable private fun MapKey(icon: ImageVector, label: String, busy: Boolean = false, onClick: () -> Unit) = Surface(onClick, Modifier.size(48.dp), enabled = !busy, shape = MaterialTheme.shapes.medium, color = MaterialTheme.colorScheme.surfaceContainerLowest, border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)) {
    Box(contentAlignment = Alignment.Center) { if (busy) CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp) else Icon(icon, label) }
}
