package org.autodroid.app.engine

import android.os.SystemClock
import java.io.IOException
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import org.autodroid.app.core.*
import org.autodroid.app.engine.Kit.action
import org.autodroid.app.engine.Kit.need
import org.autodroid.app.engine.Kit.save

private val cache = WeatherCache(clock = SystemClock::elapsedRealtime)
private fun place() = Field("place", "Luogo, inviato a Open-Meteo con circa 1 km di precisione (vuoto = ultima posizione nota; nei trigger serve la posizione «Consenti sempre»)", "Place, sent to Open-Meteo to within about 1 km (empty = last known location; triggers need location “all the time”)", FT.PLACE, hint = "41.90,12.50")
private const val MIN_EVERY = 15

internal fun weatherTriggers() {
    trig("weather", Cat.LOCATION, "Meteo", "Weather", choice("what", "Che cosa", "What", "temperature|Temperatura|Temperature", "rain_probability|Probabilità di pioggia nell'ora|Chance of rain this hour", "rain|Pioggia o neve caduta|Rain or snow fallen", "wind|Vento|Wind", "condition|Condizione|Condition"),
        choice("op", "Quando", "When", "above|Sale fino a|Rises to", "below|Scende fino a|Drops to", showIf = "what" to WeatherApi.VALUES), numb("value", "Valore (°C, %, mm o km/h)", "Value (°C, %, mm or km/h)", "30", showIf = "what" to WeatherApi.VALUES),
        choice("cond", "Diventa", "Becomes", "rain|Pioggia o temporale|Rain or thunderstorm", "storm|Temporale|Thunderstorm", "snow|Neve|Snow", "clear|Sereno|Clear", showIf = "what" to setOf("condition")),
        place(), numb("every", "Controlla ogni (minuti, almeno $MIN_EVERY)", "Check every (minutes, at least $MIN_EVERY)", "30"),
        gives = "weather_description weather_condition weather_temperature weather_feels_like weather_humidity weather_wind weather_rain weather_rain_probability weather_code") { a, e ->
        e["trigger_id"] == a.node.id && WeatherApi.fires(a.raw("what"), a.raw("op"), a.num("value"), a.raw("cond"), e) }
}

internal fun weatherActions() {
    action("weather_get", Cat.LOCATION, "Leggi il meteo", "Get the weather", place(), choice("day", "Periodo", "Period", "now|Adesso|Now", "today|Previsione di oggi|Today's forecast", "tomorrow|Previsione di domani|Tomorrow's forecast"),
        choice("give", "Risultato", "Result", "text|Testo|Text", "data|Dizionario con i valori|Dictionary of values"), variable()) { a ->
        val (la, lo) = if (a["place"].isNotBlank()) Probe.place(a["place"]).let { it.first to it.second } else { need(Need.LOCATION); SystemValues.lastLocation()?.let { it.latitude to it.longitude } ?: fail(tr("Posizione sconosciuta: indica un luogo", "Unknown location: set a place")) }
        val r = net { cache.get(WeatherApi.url(Store.setting("weather_url"), la, lo)) }.of(a["day"])
        if (r.isEmpty()) fail(tr("Il servizio meteo non ha dati per questo periodo", "The weather service has no data for this period"))
        a.save(if (a["give"] == "data") r else WeatherApi.text(r, a["day"]))
    }
}

// ---- sorgente ----

/** Luogo di un trigger, già arrotondato: chi sceglie lo stesso luogo condivide richiesta e ultimo valore. "" = posizione del telefono, null = non valido. */
private fun spot(x: Act): String? = x.a["place"].trim().let { s -> if (s.isEmpty()) "" else parsePlace(s)?.let { (la, lo) -> WeatherApi.round(la, lo).let { "${it.first},${it.second}" } } }
private fun every(x: Act) = x.a.num("every", 30.0).let { if (it.isNaN()) 30.0 else it }.coerceIn(MIN_EVERY.toDouble(), 1440.0).toLong() * 60_000
private fun key(l: List<Act>): Any? {
    val spots = l.groupBy(::spot); val keep = spots.keys.mapNotNull { it?.let { s -> "weather_$s" } }.toSet()
    // Un luogo non più seguito va dimenticato: riattivando la macro non deve scattare per un confronto con valori vecchi.
    statePrefs(Kit.ctx).let { p -> p.all.keys.filter { it.startsWith("weather_") && it !in keep }.takeIf { it.isNotEmpty() }?.let { old -> p.edit().apply { old.forEach(::remove) }.apply() } }
    return if (l.isEmpty()) null else spots.mapValues { (_, v) -> v.minOf(::every) } to Store.setting("weather_url")
}

internal fun weatherSources(): List<Source> = listOf(Source("Meteo", "weather", key = ::key) {
    val p = statePrefs(c); val poke = Channel<Unit>(Channel.CONFLATED); val due = HashMap<String, Long>(); val said = HashMap<String, String>()
    acts.filter { spot(it) == null }.forEach { Store.log("E", it.macro?.name ?: "", "${it.def.label}: ${tr("luogo non valido (usa latitudine,longitudine)", "invalid place (use latitude,longitude)")}") }

    fun look(s: String, here: List<Act>) {
        val (la, lo) = if (s.isNotEmpty()) parsePlace(s)!! else lastLocation(c)?.let { it.latitude to it.longitude } ?: throw IOException(if (Needs.ok(c, Need.LOCATION) && !Needs.ok(c, Need.BG_LOCATION)) tr("ad app chiusa la posizione non è leggibile: indica un luogo oppure concedi la posizione «Consenti sempre»", "location is not readable while the app is closed: set a place, or allow location “all the time”") else tr("indica un luogo o concedi la posizione", "set a place or grant location access"))
        val old = WeatherApi.load(p.getString("weather_$s", null)); val new = WeatherApi.merge(old, cache.get(WeatherApi.url(Store.setting("weather_url"), la, lo)).now)
        p.edit().putString("weather_$s", WeatherApi.save(new)).commit()
        val v = WeatherApi.vars(old, new); here.forEach { fire(it, v) }
    }
    // Con una rete nuova si ritentano subito solo i luoghi rimasti senza risposta.
    val online = java.util.concurrent.atomic.AtomicBoolean(); onNewNetwork { online.set(true); poke.trySend(Unit) }
    scope.launch(Dispatchers.IO) { rounds("weather", 60_000, poke) {
        val groups = acts.groupBy(::spot).filterKeys { it != null }; val now = SystemClock.elapsedRealtime()
        if (online.getAndSet(false)) said.keys.forEach(due::remove)
        for ((s, l) in groups) if ((due[s!!] ?: 0) <= now + 60_000) {
            due[s] = try { look(s, l); said.remove(s); now + l.minOf(::every) }
                catch (e: IOException) { val m = e.message ?: e.javaClass.simpleName; if (said.put(s, m) != m) Store.log("E", l.mapNotNull { it.macro?.name }.distinct().joinToString(), "${tr("Meteo", "Weather")}: $m"); now + RETRY_MS }
        }
        // Un luogo non valido non fa consumare batteria: si riparte solo quando la macro cambia.
        ((groups.keys.minOfOrNull { due[it!!]!! } ?: (now + 86_400_000)) - SystemClock.elapsedRealtime()).coerceAtLeast(60_000)
    } }
})
