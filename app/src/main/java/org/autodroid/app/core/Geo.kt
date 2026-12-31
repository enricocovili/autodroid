package org.autodroid.app.core

import java.math.BigDecimal
import java.util.Locale
import kotlin.math.*

// Coordinate, link alle mappe e proiezione di Mercatore. Nessun import Android: provato in JVM.

object Geo {
    /** Stesso raggio di [Schedule.distance]: il cerchio disegnato coincide con l'area controllata. */
    const val EARTH = 6_371_000.0
    fun valid(lat: Double, lon: Double) = lat in -90.0..90.0 && lon in -180.0..180.0
    /** Sei decimali (circa 10 cm), sempre con il punto. */
    fun coord(d: Double): String = "%.6f".format(Locale.ROOT, d)
    /** Come toString, ma mai in notazione scientifica: «1.0E-5» in un link non funziona. */
    private fun plain(d: Double) = BigDecimal(d.toString()).toPlainString()

    fun osm(lat: Double, lon: Double) = plain(lat).let { a -> plain(lon).let { o -> "https://www.openstreetmap.org/?mlat=$a&mlon=$o#map=17/$a/$o" } }
    fun google(lat: Double, lon: Double) = "https://www.google.com/maps/search/?api=1&query=${plain(lat)}%2C${plain(lon)}"
    /** Il punto ripetuto in «q» fa comparire un segnaposto, non solo la zona. */
    fun uri(lat: Double, lon: Double) = plain(lat).let { a -> plain(lon).let { o -> "geo:$a,$o?q=$a,$o" } }

    private val pair = Regex("""\s*(-?\d{1,2}\.\d{3,})\s*[,;]\s*(-?\d{1,3}\.\d{3,})\s*(?:[,;]\s*\d+(?:\.\d+)?\s*)?""")
    /** Riconosce una posizione in un valore salvato: testo «lat,lon» con almeno tre decimali (per non confondere altri numeri) o dizionario con lat e lon. */
    fun find(v: Any?): Pair<Double, Double>? = when (v) {
        is String -> pair.matchEntire(v)?.let { m -> m.groupValues[1].toDouble() to m.groupValues[2].toDouble() }
        is Map<*, *> -> (v["lat"] as? Number)?.let { a -> (v["lon"] as? Number)?.let { o -> a.toDouble() to o.toDouble() } }
        else -> null
    }?.takeIf { valid(it.first, it.second) }

    /** Raggio arrotondato a due cifre significative, comodo da leggere. */
    fun nice(r: Double): Long = 10.0.pow(floor(log10(r.coerceAtLeast(10.0))) - 1).let { ((r / it).roundToLong() * it).roundToLong() }
}

data class Tile(val z: Int, val x: Int, val y: Int) {
    /** Riquadro più grande di [k] livelli, che contiene questo. */
    fun up(k: Int) = Tile(z - k, x shr k, y shr k)
}
/** Riquadro sullo schermo, in dp dall'angolo in alto a sinistra. Lo stesso [tile] può comparire più volte se si vede più di un giro del mondo. */
class TileSpot(val tile: Tile, val left: Double, val top: Double, val size: Double)

/** Mappa centrata in un punto: [x] e [y] vanno da 0 a 1 (da ovest a est, da nord a sud). Le misure sono in dp. */
data class MapCam(val x: Double, val y: Double, val zoom: Double) {
    val lat get() = Math.toDegrees(atan(sinh(PI * (1 - 2 * y))))
    val lon get() = x * 360 - 180
    /** Lato del mondo intero. */
    private val world get() = SIDE * 2.0.pow(zoom)

    /** Porta al centro il punto distante [dx],[dy] dal centro. Oltre il 180° meridiano si prosegue dall'altro lato; ai poli ci si ferma. */
    fun shift(dx: Double, dy: Double) = copy(x = (x + dx / world).mod(1.0), y = (y + dy / world).coerceIn(0.0, 1.0))
    fun zoomBy(d: Double) = copy(zoom = (zoom + d).coerceIn(MIN, MAX))
    fun span(metres: Double) = metres / (2 * PI * Geo.EARTH * cos(Math.toRadians(lat))) * world

    fun tiles(w: Double, h: Double): List<TileSpot> {
        if (w <= 0 || h <= 0) return emptyList()
        val z = zoom.roundToInt(); val n = 1 shl z; val s = world / n; val cx = x * n; val cy = y * n
        fun range(c: Double, side: Double) = floor(c - side / 2 / s).toInt() until ceil(c + side / 2 / s).toInt()
        return range(cy, h).filter { it in 0 until n }.flatMap { ty -> range(cx, w).map { tx -> TileSpot(Tile(z, tx.mod(n), ty), w / 2 + (tx - cx) * s, h / 2 + (ty - cy) * s, s) } }
    }

    companion object {
        const val SIDE = 256.0; const val MIN = 1.0; const val MAX = 19.0
        /** Oltre questa latitudine la mappa quadrata non arriva. */
        const val MAX_LAT = 85.05112877980659
        fun at(lat: Double, lon: Double, zoom: Double) = MapCam(((lon + 180) / 360).mod(1.0), Math.toRadians(lat.coerceIn(-MAX_LAT, MAX_LAT)).let { ((1 - asinh(tan(it)) / PI) / 2).coerceIn(0.0, 1.0) }, zoom.coerceIn(MIN, MAX))
        /** Ingrandimento con cui un cerchio di [metres] occupa circa due terzi di [side]. */
        fun fit(lat: Double, metres: Double, side: Double) = log2(side / 3 / at(lat, 0.0, MIN).span(metres.coerceAtLeast(1.0))).let { (it + MIN).coerceIn(MIN, 17.0) }
    }
}
