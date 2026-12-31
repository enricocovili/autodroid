package org.autodroid.app

import com.sun.net.httpserver.HttpServer
import java.io.File
import java.io.IOException
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import org.autodroid.app.core.*
import org.autodroid.app.engine.*
import org.junit.*
import org.junit.Assert.*

class MapTest {
    // ---- link e testo ----

    @Test fun linksAreReadyToOpen() {
        assertEquals("https://www.openstreetmap.org/?mlat=45.464211&mlon=9.191383#map=17/45.464211/9.191383", Geo.osm(45.464211, 9.191383))
        assertEquals("https://www.google.com/maps/search/?api=1&query=-33.8688%2C151.2093", Geo.google(-33.8688, 151.2093)); assertEquals("geo:45.0,-9.5?q=45.0,-9.5", Geo.uri(45.0, -9.5))
        for (l in listOf(Geo.osm(0.00001, -0.00002), Geo.google(0.00001, -0.00002), Geo.uri(0.00001, -0.00002))) { assertFalse(l, "E-" in l); assertTrue(l, "0.00001" in l && "-0.00002" in l) }
    }
    @Test fun numbersUseADotInEveryLanguage() {
        val old = Locale.getDefault()
        try { for (l in listOf("it", "de", "ar", "fa")) { Locale.setDefault(Locale.forLanguageTag(l)); assertEquals("45.464211", Geo.coord(45.4642111)); assertEquals("-9.500000", Geo.coord(-9.5)); assertTrue("45.5" in Geo.google(45.5, 9.0)) } } finally { Locale.setDefault(old) }
        assertEquals(45.464211 to -9.5, parsePlace("${Geo.coord(45.464211)},${Geo.coord(-9.5)}"))
    }
    @Test fun recognisesSavedPlaces() {
        assertEquals(45.4642 to 9.1913, Geo.find("45.4642,9.1913")); assertEquals(-33.8688 to 151.2093, Geo.find(" -33.8688; 151.2093; 200 ")); assertEquals(45.0 to 9.0, Geo.find(mapOf("lat" to 45.0, "lon" to 9.0, "accuracy" to 5.0)))
        for (x in listOf("1.5,2.5", "3,4", "95.1234,9.1234", "45.1234,190.1234", "45.1234", "via 45.1234,9.1234", "", 5.0, null, mapOf("lat" to 45.0), mapOf("lat" to 200.0, "lon" to 9.0), listOf(45.0, 9.0))) assertNull("$x", Geo.find(x))
    }
    @Test fun radiusIsRounded() { assertEquals(120L, Geo.nice(123.4)); assertEquals(200L, Geo.nice(199.6)); assertEquals(4600L, Geo.nice(4567.0)); assertEquals(3L, Geo.nice(3.0)); assertEquals(10_000L, Geo.nice(10_000.0)) }

    // ---- proiezione ----

    @Test fun projectionGoesBackAndForth() {
        for (la in listOf(-85.0, -33.8688, 0.0, 45.464211, 85.0)) for (lo in listOf(-179.9999, -70.0, 0.0, 9.191383, 179.9999)) MapCam.at(la, lo, 15.0).let { assertEquals(la, it.lat, 1e-9); assertEquals(lo, it.lon, 1e-9) }
        // Il primo è l'esempio di wiki.openstreetmap.org/wiki/Slippy_map_tilenames.
        fun mid(la: Double, lo: Double, z: Int) = MapCam.at(la, lo, z.toDouble()).tiles(1.0, 1.0).first().tile
        assertEquals(Tile(18, 232798, 103246), mid(35.6590699, 139.7006793, 18)); assertEquals(Tile(15, 17220, 11727), mid(45.4642, 9.1913, 15)); assertEquals(Tile(1, 0, 0), mid(60.0, -90.0, 1)); assertEquals(Tile(1, 1, 1), mid(-60.0, 90.0, 1))
    }
    @Test fun polesAndExtremes() {
        for (la in listOf(90.0, 89.0)) MapCam.at(la, 0.0, 3.0).let { assertEquals(MapCam.MAX_LAT, it.lat, 1e-6); assertTrue(it.tiles(400.0, 800.0).all { s -> s.tile.y in 0..7 }) }
        val up = MapCam.at(80.0, 10.0, 2.0).shift(0.0, -1e6); assertEquals(0.0, up.y, 0.0); assertEquals(MapCam.MAX_LAT, up.lat, 1e-6); assertTrue(up.span(1000.0).isFinite())
        assertEquals(-MapCam.MAX_LAT, up.shift(0.0, 1e7).lat, 1e-6); assertTrue(Geo.valid(up.lat, up.lon)); assertEquals(MapCam.MAX, up.zoomBy(99.0).zoom, 0.0); assertEquals(MapCam.MIN, up.zoomBy(-99.0).zoom, 0.0); assertTrue(up.tiles(0.0, 0.0).isEmpty())
    }
    @Test fun crossesTheAntimeridian() {
        val c = MapCam.at(-17.0, 179.99, 10.0); val e = c.shift(50.0, 0.0); assertTrue("${e.lon}", e.lon in -180.0..-179.9); assertEquals(179.99, e.shift(-50.0, 0.0).lon, 1e-9)
        val t = c.tiles(400.0, 400.0).map { it.tile.x }.toSet(); assertTrue("$t", 0 in t && 1023 in t); assertTrue(t.all { it in 0..1023 }); assertTrue(Geo.valid(0.0, MapCam.at(0.0, 180.0, 5.0).lon))
    }
    @Test fun tilesCoverTheScreen() {
        for (z in listOf(1.0, 2.49, 2.5, 15.3, 19.0)) { val l = MapCam.at(45.0, 9.0, z).tiles(411.0, 700.0)
            assertTrue(l.minOf { it.left } <= 0 && l.maxOf { it.left + it.size } >= 411); assertTrue("$z: ${l.size}", l.size <= 24); assertTrue(l.all { it.size in 181.0..363.0 }) }
        assertEquals(Tile(13, 4305, 2931), Tile(15, 17220, 11724).up(2))
    }
    @Test fun radiusMatchesTheCheckedDistance() {
        for (la in listOf(0.0, 45.0, -70.0)) { val c = MapCam.at(la, 9.0, 14.0); val east = c.shift(c.span(500.0), 0.0); assertEquals(500.0, Schedule.distance(c.lat, c.lon, east.lat, east.lon), 0.5) }
        for (r in listOf(100.0, 5000.0)) assertEquals(100.0, MapCam.at(45.0, 9.0, MapCam.fit(45.0, r, 300.0)).span(r), 0.01)
    }

    // ---- riquadri ----

    private lateinit var s: HttpServer; private lateinit var dir: File; private var now = 1_000_000_000_000L; private val asked = CopyOnWriteArrayList<Map<String, String>>()
    private val png = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 13, 10, 26, 10, 10, 1, 2); private var code = 200; private var body = png; private var reply = mapOf("Cache-Control" to "max-age=3600", "ETag" to "\"a1\"")
    @Before fun up() {
        dir = Files.createTempDirectory("riquadri").toFile().resolve("tiles"); s = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        s.createContext("/") { x -> asked += x.requestHeaders.entries.associate { it.key.lowercase() to it.value.joinToString() } + ("path" to x.requestURI.toString()); reply.forEach { (k, v) -> x.responseHeaders.add(k, v) }
            if (code == 304) x.sendResponseHeaders(304, -1) else { x.sendResponseHeaders(code, body.size.toLong()); x.responseBody.write(body) }; x.close() }; s.start()
    }
    @After fun down() { s.stop(0); dir.parentFile?.deleteRecursively() }
    private fun store() = TileStore(dir, "AutoDroid/1 (org.autodroid.app)", "http://127.0.0.1:${s.address.port}", { now }); private val tile = Tile(15, 17220, 11724)

    @Test fun requestFollowsTheServerPolicy() {
        assertTrue(TileStore.SERVER == "https://tile.openstreetmap.org"); assertArrayEquals(png, store().get(tile)); val q = asked.single()
        assertEquals("/15/17220/11724.png", q["path"]); assertEquals("AutoDroid/1 (org.autodroid.app)", q["user-agent"]); for (k in listOf("cache-control", "pragma", "referer", "if-none-match")) assertNull(k, q[k])
    }
    @Test fun tilesAreKeptUntilTheyExpireThenRevalidated() {
        store().get(tile); now += 3_599_000; assertArrayEquals(png, store().get(tile)); assertEquals("dal telefono", 1, asked.size); assertTrue(store().run { fresh(cached(tile)!!) })
        now += 2_000; assertFalse(store().run { fresh(cached(tile)!!) }); code = 304; assertArrayEquals(png, store().get(tile)); assertEquals("\"a1\"", asked[1]["if-none-match"])
        store().get(tile); assertEquals("scadenza rinnovata", 2, asked.size)
        now += 4_000_000; code = 200; body = png + 9; assertArrayEquals(png + 9, store().get(tile)); assertArrayEquals(png + 9, store().cached(tile)!!.png)
    }
    @Test fun failuresKeepTheOldCopy() {
        store().get(tile); now += 4_000_000; code = 503; assertEquals(503, assertThrows(TileError::class.java) { store().get(tile) }.code)
        code = 200; body = "<html>Accedi al Wi-Fi</html>".toByteArray(); assertThrows(IOException::class.java) { store().get(tile) }; assertArrayEquals(png, store().cached(tile)!!.png)
        s.stop(0); assertThrows(IOException::class.java) { store().get(tile) }; assertArrayEquals(png, store().cached(tile)!!.png); assertEquals("nessun file provvisorio", 1, dir.list()!!.size)
        dir.listFiles()!!.single().writeText("rovinato"); assertNull(store().cached(tile))
    }
    @Test fun expiryComesFromTheServer() {
        fun u(vararg h: Pair<String, String>) = TileStore.until(mapOf(*h), now) - now
        assertEquals(100_000L, u("cache-control" to "max-age=100, stale-if-error=604800")); assertEquals(40_000L, u("cache-control" to "public, max-age=100", "age" to "60")); assertEquals(0L, u("cache-control" to "max-age=100", "age" to "900")); assertEquals(0L, u("cache-control" to "no-cache"))
        assertEquals(1_000_000L, u("expires" to "Sun, 09 Sep 2001 02:03:20 GMT")); assertEquals(0L, u("expires" to "0")); assertEquals(7 * 86_400_000L, u())
        reply = mapOf("Cache-Control" to "no-store"); store().get(tile); assertNull(store().cached(tile))
    }
    @Test fun oldestTilesAreRemovedFirst() {
        for (i in 0 until 5) { store().get(Tile(3, i, 0)); now += 10_000 }; store().cached(Tile(3, 0, 0)); val one = dir.listFiles()!!.first().length()
        store().trim(one * 3); assertEquals(setOf("3_0_0", "3_3_0", "3_4_0"), dir.list()!!.toSet())
    }

    // ---- blocchi ----

    @Test fun blocksKeepTheirDefaultsAndOfferLinks() {
        locationActions(); val get = Registry.get(Kind.ACTION, "location_get")!!; val share = Registry.get(Kind.ACTION, "location_share")!!
        assertEquals("text", get.field("give")!!.def); assertEquals(listOf("text", "map", "osm", "google"), get.field("give")!!.options.map { it.first }); assertEquals("osm", share.field("map")!!.def)
    }
}
