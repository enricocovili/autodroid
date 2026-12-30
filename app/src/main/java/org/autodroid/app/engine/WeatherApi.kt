package org.autodroid.app.engine

import java.io.IOException
import java.util.Locale
import kotlin.math.roundToLong
import kotlinx.serialization.json.*
import org.autodroid.app.core.*

// Meteo da Open-Meteo (o da un suo server proprio): indirizzo, lettura della risposta, condizioni. Nessun import Android.

/** Valori adesso, oggi e domani. Chiavi uguali a quelle del dizionario di `weather_get`; un dato assente manca. */
class WeatherReport(val now: Map<String, Any?>, val today: Map<String, Any?>, val tomorrow: Map<String, Any?>) {
    fun of(day: String) = when (day) { "today" -> today; "tomorrow" -> tomorrow; else -> now }
}

object WeatherApi {
    const val SERVER = "https://api.open-meteo.com"
    /** Due decimali, circa un chilometro: basta per il meteo e non rivela l'indirizzo esatto. */
    fun round(lat: Double, lon: Double): Pair<Double, Double> = ((lat * 100).roundToLong() / 100.0) to ((lon * 100).roundToLong() / 100.0)
    fun url(server: String, lat: Double, lon: Double): String {
        val s = server.trim().trimEnd('/').ifEmpty { SERVER }; if (!s.startsWith("https://") && !s.startsWith("http://")) throw IOException(tr("l'indirizzo del server meteo deve iniziare con https://", "the weather server address must start with https://"))
        val (la, lo) = round(lat, lon)
        return (if (s.endsWith("/v1/forecast")) s else "$s/v1/forecast") + "?latitude=%.2f&longitude=%.2f".format(Locale.ROOT, la, lo) +
            "&current=temperature_2m,apparent_temperature,relative_humidity_2m,precipitation,weather_code,wind_speed_10m&hourly=precipitation_probability,relative_humidity_2m" +
            "&daily=weather_code,temperature_2m_mean,temperature_2m_min,temperature_2m_max,apparent_temperature_mean,precipitation_sum,precipitation_probability_max,wind_speed_10m_max&forecast_days=2&timezone=auto"
    }
    /** Le intestazioni predefinite di Android rivelano il modello del telefono: qui se ne invia una generica. */
    fun call(url: String) = HttpCall(url, headers = listOf("User-Agent" to "AutoDroid", "Accept" to "application/json"), timeoutMs = 15_000, follow = false, maxBytes = 200_000)

    fun read(r: HttpReply): WeatherReport {
        val o = runCatching { Json.parseToJsonElement(r.body) as? JsonObject }.getOrNull()
        if (r.code != 200) throw IOException("HTTP ${r.code}" + ((o?.get("reason") as? JsonPrimitive)?.contentOrNull?.let { ": " + Mime.clean(it).take(200) } ?: ""))
        fun bad(): Nothing = throw IOException(tr("risposta del servizio meteo non comprensibile", "unreadable response from the weather service"))
        val cur = o?.get("current") as? JsonObject ?: bad(); val hours = o["hourly"] as? JsonObject; val days = o["daily"] as? JsonObject
        fun num(x: JsonElement?) = (x as? JsonPrimitive)?.takeIf { !it.isString }?.doubleOrNull?.takeIf { it.isFinite() }
        fun list(x: JsonObject?, k: String) = (x?.get(k) as? JsonArray).orEmpty()
        val times = list(hours, "time").map { (it as? JsonPrimitive)?.contentOrNull.orEmpty() }; val prob = list(hours, "precipitation_probability"); val hum = list(hours, "relative_humidity_2m")
        // La probabilità a una certa ora riguarda i 60 minuti precedenti: per l'ora in corso vale quella successiva.
        val h = (cur["time"] as? JsonPrimitive)?.contentOrNull.orEmpty().take(13).let { t -> if (t.length < 13) -1 else times.indexOfFirst { it.startsWith(t) } }
        fun make(vararg v: Pair<String, Double?>, code: Double?): Map<String, Any?> = LinkedHashMap<String, Any?>().apply { v.forEach { (k, x) -> if (x != null) put(k, x) }; if (code != null) { put("code", code); put("condition", condition(code.toInt())); put("description", describe(code.toInt())) } }
        fun day(i: Int): Map<String, Any?> {
            val date = (list(days, "time").getOrNull(i) as? JsonPrimitive)?.contentOrNull ?: return emptyMap(); fun d(k: String) = num(list(days, k).getOrNull(i))
            val wet = times.indices.filter { times[it].startsWith(date) }.mapNotNull { num(hum.getOrNull(it)) }
            return mapOf("date" to Mime.clean(date).take(20)) + make("temperature" to d("temperature_2m_mean"), "temperature_min" to d("temperature_2m_min"), "temperature_max" to d("temperature_2m_max"), "feels_like" to d("apparent_temperature_mean"),
                "humidity" to wet.takeIf { it.isNotEmpty() }?.average()?.roundToLong()?.toDouble(), "wind" to d("wind_speed_10m_max"), "rain" to d("precipitation_sum"), "rain_probability" to d("precipitation_probability_max"), code = d("weather_code"))
        }
        val now = make("temperature" to num(cur["temperature_2m"]), "feels_like" to num(cur["apparent_temperature"]), "humidity" to num(cur["relative_humidity_2m"]), "wind" to num(cur["wind_speed_10m"]), "rain" to num(cur["precipitation"]),
            "rain_probability" to if (h < 0) null else num(prob.getOrNull(h + 1)) ?: num(prob.getOrNull(h)), code = num(cur["weather_code"]))
        if (now.isEmpty()) bad(); return WeatherReport(now, day(0), day(1))
    }

    /** Condizione generale da un codice WMO. */
    fun condition(code: Int) = when (code) { 0, 1 -> "clear"; 2, 3 -> "clouds"; 45, 48 -> "fog"; in 51..67, in 80..82 -> "rain"; in 71..77, 85, 86 -> "snow"; in 95..99 -> "storm"; else -> "other" }
    fun describe(code: Int) = when (code) {
        0 -> tr("sereno", "clear sky"); 1 -> tr("quasi sereno", "mainly clear"); 2 -> tr("parzialmente nuvoloso", "partly cloudy"); 3 -> tr("coperto", "overcast"); 45 -> tr("nebbia", "fog"); 48 -> tr("nebbia con brina", "freezing fog")
        51 -> tr("pioviggine leggera", "light drizzle"); 53 -> tr("pioviggine", "drizzle"); 55 -> tr("pioviggine intensa", "heavy drizzle"); 56, 57 -> tr("pioviggine gelata", "freezing drizzle")
        61 -> tr("pioggia leggera", "light rain"); 63 -> tr("pioggia", "rain"); 65 -> tr("pioggia forte", "heavy rain"); 66, 67 -> tr("pioggia gelata", "freezing rain")
        71 -> tr("neve leggera", "light snow"); 73 -> tr("neve", "snow"); 75 -> tr("neve forte", "heavy snow"); 77 -> tr("granelli di neve", "snow grains")
        80 -> tr("rovesci leggeri", "light showers"); 81 -> tr("rovesci", "showers"); 82 -> tr("rovesci violenti", "violent showers"); 85 -> tr("rovesci di neve", "snow showers"); 86 -> tr("forti rovesci di neve", "heavy snow showers")
        95 -> tr("temporale", "thunderstorm"); 96, 99 -> tr("temporale con grandine", "thunderstorm with hail"); 97 -> tr("forte temporale", "heavy thunderstorm"); else -> tr("condizione sconosciuta", "unknown condition") + " ($code)"
    }
    /** Frase pronta da leggere o inviare. */
    fun text(m: Map<String, Any?>, day: String): String {
        fun n(k: String) = (m[k] as? Double)?.let { v -> (if (k.startsWith("temp") || k == "feels_like" || k == "wind") v.roundToLong().toDouble() else v).show().let { if (Lang.italian) it.replace('.', ',') else it } }
        val l = ArrayList<String>(); (m["description"] as? String)?.let { l += it }
        if (day == "now") { n("temperature")?.let { t -> l += "$t °C" + (n("feels_like")?.takeIf { it != t }?.let { tr(" (percepiti $it °C)", " (feels like $it °C)") } ?: "") } }
        else n("temperature_min")?.let { a -> n("temperature_max")?.let { b -> l += tr("da $a a $b °C", "$a to $b °C") } }
        n("humidity")?.let { l += tr("umidità $it%", "humidity $it%") }; n("wind")?.let { l += if (day == "now") tr("vento $it km/h", "wind $it km/h") else tr("vento fino a $it km/h", "wind up to $it km/h") }
        n("rain")?.takeIf { it != "0" }?.let { l += tr("precipitazioni $it mm", "precipitation $it mm") }; n("rain_probability")?.let { l += tr("probabilità di pioggia $it%", "chance of rain $it%") }
        return l.joinToString(", ").replaceFirstChar { it.uppercase() }
    }

    // ---- trigger ----

    val VALUES = setOf("temperature", "wind", "rain", "rain_probability")
    /** Un temporale vale anche come pioggia: chi deve ritirare il bucato vuole saperlo comunque. */
    private fun isIt(want: String, cond: String) = cond == want || want == "rain" && cond == "storm"
    fun fires(what: String, op: String, limit: Double, cond: String, e: Event): Boolean =
        if (what in VALUES) crossed(op, e.num("weather_${what}_prev"), e.num("weather_$what"), limit)
        else e["weather_condition_prev"].let { it.isNotEmpty() && !isIt(cond, it) } && isIt(cond, e["weather_condition"])

    /** Campione da ricordare: un dato mancante conserva il valore precedente, così nessun passaggio va perso. */
    fun merge(old: Map<String, String>, now: Map<String, Any?>): Map<String, String> = old + now.mapValues { it.value.show() }
    fun vars(old: Map<String, String>, new: Map<String, String>): Map<String, String> = new.mapKeys { "weather_${it.key}" } + (VALUES + "condition").mapNotNull { k -> old[k]?.let { "weather_${k}_prev" to it } }
    fun save(m: Map<String, String>) = JsonObject(m.mapValues { JsonPrimitive(it.value) }).toString()
    fun load(s: String?): Map<String, String> = s?.let { runCatching { Json.parseToJsonElement(it).jsonObject.mapValues { v -> v.value.jsonPrimitive.content } }.getOrNull() }.orEmpty()
}

/** Ultime risposte: macro e azioni sullo stesso luogo condividono una sola richiesta. */
class WeatherCache(private val maxAgeMs: Long = 10 * 60_000, private val clock: () -> Long, private val send: (HttpCall) -> HttpReply = HttpClient::send) {
    private val seen = LinkedHashMap<String, Pair<Long, WeatherReport>>()
    fun get(url: String): WeatherReport {
        synchronized(seen) { seen[url] }?.let { (t, r) -> if (clock() - t in 0 until maxAgeMs) return r }
        val r = WeatherApi.read(send(WeatherApi.call(url)))
        synchronized(seen) { seen.remove(url); seen[url] = clock() to r; while (seen.size > 20) seen.remove(seen.keys.first()) }
        return r
    }
}
