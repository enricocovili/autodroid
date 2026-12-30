package org.autodroid.app

import com.sun.net.httpserver.HttpServer
import java.io.IOException
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import org.autodroid.app.core.*
import org.autodroid.app.engine.*
import org.junit.*
import org.junit.Assert.*

class WeatherTest {
    private lateinit var s: HttpServer; private val asked = CopyOnWriteArrayList<String>(); private val agents = CopyOnWriteArrayList<String?>(); private var code = 200; private var body = ""
    private val base get() = "http://127.0.0.1:${s.address.port}"
    private fun hours(f: (Int, Int) -> String) = (0..1).flatMap { d -> (0..23).map { h -> f(d, h) } }.joinToString(",", "[", "]")
    private val good = """{"latitude":45.46,"current_units":{"temperature_2m":"°C"},"current":{"time":"2026-12-30T11:15","interval":900,"temperature_2m":4.6,"apparent_temperature":1.2,"relative_humidity_2m":81,"precipitation":0.30,"weather_code":61,"wind_speed_10m":12.4},
        "hourly":{"time":${hours { d, h -> "\"2026-12-%02dT%02d:00\"".format(30 + d, h) }},"precipitation_probability":${hours { d, h -> "${d * 10 + h}" }},"relative_humidity_2m":${hours { d, _ -> if (d == 0) "80" else "null" }}},
        "daily":{"time":["2026-12-30","2026-12-31"],"weather_code":[61,95],"temperature_2m_mean":[4.0,2.5],"temperature_2m_min":[1.2,-0.4],"temperature_2m_max":[6.6,5.0],"apparent_temperature_mean":[1.0,null],"precipitation_sum":[3.5,0.0],"precipitation_probability_max":[90,20],"wind_speed_10m_max":[20.0,9.4]}}"""
    @Before fun up() {
        Lang.italian = true; body = good; s = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        s.createContext("/") { x -> asked += x.requestURI.toString(); agents += x.requestHeaders.getFirst("User-Agent"); val o = body.toByteArray(); if (code == 302) x.responseHeaders.add("Location", "$base/altrove"); x.sendResponseHeaders(code, o.size.toLong()); x.responseBody.use { it.write(o) } }; s.start()
    }
    @After fun down() = s.stop(0)
    private fun cache(clock: () -> Long = { 0 }) = WeatherCache(clock = clock)

    @Test fun readsCurrentAndForecast() {
        val r = cache().get(WeatherApi.url("$base/", 45.464211, 9.191383)); assertTrue(asked.single().startsWith("/v1/forecast?latitude=45.46&longitude=9.19&")); assertEquals("AutoDroid", agents.single())
        assertEquals(4.6, r.now["temperature"]); assertEquals("rain", r.now["condition"]); assertEquals("pioggia leggera", r.now["description"]); assertEquals("ora in corso, 11-12", 12.0, r.now["rain_probability"]); assertEquals(81.0, r.now["humidity"])
        assertEquals("2026-12-31", r.tomorrow["date"]); assertEquals("storm", r.tomorrow["condition"]); assertEquals(80.0, r.today["humidity"]); assertFalse("humidity" in r.tomorrow); assertFalse("feels_like" in r.tomorrow)
        assertEquals("Pioggia leggera, 5 °C (percepiti 1 °C), umidità 81%, vento 12 km/h, precipitazioni 0,3 mm, probabilità di pioggia 12%", WeatherApi.text(r.now, "now")); assertEquals("Temporale, da 0 a 5 °C, vento fino a 9 km/h, probabilità di pioggia 20%", WeatherApi.text(r.tomorrow, "tomorrow"))
        assertEquals("""{"date":"2026-12-31","temperature":2.5}""", r.tomorrow.filterKeys { it == "date" || it == "temperature" }.toJson().toString())
    }
    @Test fun requestsAreShared() { var t = 0L; val c = cache { t }; val u = WeatherApi.url(base, 45.4641, 9.19); assertEquals(u, WeatherApi.url(base, 45.4599, 9.1949)); c.get(u); t = 9 * 60_000; c.get(u); assertEquals(1, asked.size); t = 11 * 60_000; c.get(u); assertEquals(2, asked.size) }
    @Test fun errorsAreClear() {
        fun err(k: Int, b: String): String { code = k; body = b; return assertThrows(IOException::class.java) { cache().get(WeatherApi.url(base, 1.0, 2.0)) }.message!! }
        assertEquals("HTTP 400: Latitude fuori scala", err(400, """{"error":true,"reason":"Latitude\nfuori scala"}""")); assertEquals("HTTP 500", err(500, "<html>")); for (b in listOf("", "[]", "{}", """{"current":[]}""", """{"current":{"temperature_2m":"x"}}""", "[".repeat(5000))) assertTrue(b.take(20), "comprensibile" in err(200, b))
        assertTrue("limite" in err(200, "x".repeat(300_000)) || "grande" in err(200, "x".repeat(300_000))); val n = asked.size; assertEquals("HTTP 302", err(302, "")); assertEquals("nessun reindirizzamento", n + 1, asked.size)
        assertThrows(IOException::class.java) { WeatherApi.url("ftp://x", 1.0, 2.0) }; assertTrue(WeatherApi.url("", -33.8688, 151.2093).startsWith("https://api.open-meteo.com/v1/forecast?latitude=-33.87&longitude=151.21&")); assertTrue(WeatherApi.url("http://casa:8080/v1/forecast/", 1.0, 2.0).startsWith("http://casa:8080/v1/forecast?"))
    }
    @Test fun triggerFiresOnlyOnCrossings() {
        if (Registry.get(Kind.TRIGGER, "weather") == null) weatherTriggers(); val d = Registry.get(Kind.TRIGGER, "weather")!!; var last = emptyMap<String, String>()
        fun step(p: Map<String, String>, vararg now: Pair<String, Any?>): Boolean { val new = WeatherApi.merge(last, mapOf(*now)); val e = Event("weather", WeatherApi.vars(last, new) + ("trigger_id" to "N")); last = WeatherApi.load(WeatherApi.save(new)); return d.match!!(Args(Node("weather", p, id = "N"), d, Scope(Macro(), e)), e) }
        val hot = mapOf("what" to "temperature", "op" to "above", "value" to "30"); assertFalse("primo campione", step(hot, "temperature" to 35.0)); assertFalse(step(hot, "temperature" to 29.5)); assertFalse("dato assente", step(hot)); assertTrue(step(hot, "temperature" to 30.0)); assertFalse(step(hot, "temperature" to 31.0))
        last = emptyMap(); val rain = mapOf("what" to "condition", "cond" to "rain"); assertFalse(step(rain, "condition" to "rain")); assertFalse(step(rain, "condition" to "storm")); assertFalse(step(rain, "condition" to "clouds")); assertTrue(step(rain, "condition" to "storm")); val snow = rain + ("cond" to "snow"); assertTrue(step(snow, "condition" to "snow")); assertFalse(step(snow, "condition" to "snow"))
        val prob = mapOf("what" to "rain_probability", "op" to "above", "value" to "60"); assertFalse(step(prob, "rain_probability" to 10.0)); assertTrue(step(prob, "rain_probability" to 60.0))
        assertEquals(emptyMap<String, String>(), WeatherApi.load("rotto"))
    }
    @Test fun everyCodeHasADescriptionInBothLanguages() { for (c in listOf(0, 1, 2, 3, 45, 48, 51, 53, 55, 56, 57, 61, 63, 65, 66, 67, 71, 73, 75, 77, 80, 81, 82, 85, 86, 95, 96, 97, 99)) { assertNotEquals("other", WeatherApi.condition(c)); val i = WeatherApi.describe(c); Lang.italian = false; val e = WeatherApi.describe(c); Lang.italian = true; assertNotEquals(i, e); assertFalse("$c", "(" in i) }; assertEquals("other", WeatherApi.condition(4)) }
}
