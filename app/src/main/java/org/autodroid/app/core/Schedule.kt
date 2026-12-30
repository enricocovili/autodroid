package org.autodroid.app.core

import java.time.*
import java.time.temporal.ChronoUnit
import kotlin.math.*

/** Calcolo puro del prossimo scatto dei trigger a tempo. */
object Schedule {
    fun time(s: String): LocalTime = s.split(":").let { LocalTime.of(it.getOrNull(0)?.trim()?.toIntOrNull()?.coerceIn(0, 23) ?: 0, it.getOrNull(1)?.trim()?.toIntOrNull()?.coerceIn(0, 59) ?: 0) }
    fun days(s: String): Set<Int> = s.split(",").mapNotNull { it.trim().toIntOrNull() }.toSet()

    /** [days] 1=lunedì … 7=domenica; vuoto = tutti. */
    fun daily(now: ZonedDateTime, at: LocalTime, days: Set<Int>): ZonedDateTime =
        (0L..8L).map { now.toLocalDate().plusDays(it).atTime(at).atZone(now.zone) }
            .first { it > now && (days.isEmpty() || it.dayOfWeek.value in days) }

    /** [day] 1..31, oppure 0 per l'ultimo giorno del mese. */
    fun monthly(now: ZonedDateTime, at: LocalTime, day: Int): ZonedDateTime = (0L..12L).asSequence()
        .map { YearMonth.from(now).plusMonths(it) }.filter { day <= it.lengthOfMonth() }
        .map { (if (day <= 0) it.atEndOfMonth() else it.atDay(day)).atTime(at).atZone(now.zone) }.first { it > now }

    /** Cron a 5 campi: minuto ora giorno mese giornoSettimana (0 o 7 = domenica). */
    fun cron(now: ZonedDateTime, expr: String): ZonedDateTime? {
        val f = expr.trim().split(Regex("\\s+")); if (f.size != 5) return null
        fun set(s: String, lo: Int, hi: Int): Set<Int>? = runCatching {
            s.split(",").flatMap { part ->
                val step = part.substringAfter("/", "1").toInt().also { require(it > 0) }; val r = part.substringBefore("/")
                val range = when { r == "*" -> lo..hi; "-" in r -> r.substringBefore("-").toInt()..r.substringAfter("-").toInt(); "/" in part -> r.toInt()..hi; else -> r.toInt()..r.toInt() }
                require(range.first >= lo && range.last <= hi); range step step
            }.toSet()
        }.getOrNull()
        val mi = set(f[0], 0, 59) ?: return null; val h = set(f[1], 0, 23) ?: return null; val dom = set(f[2], 1, 31) ?: return null
        val mo = set(f[3], 1, 12) ?: return null; val dow = set(f[4], 0, 7)?.map { if (it == 0) 7 else it }?.toSet() ?: return null
        var d = now.toLocalDate()
        repeat(366 * 5) {
            val okDom = d.dayOfMonth in dom; val okDow = d.dayOfWeek.value in dow
            val ok = if (f[2] != "*" && f[4] != "*") okDom || okDow else okDom && okDow
            if (ok && d.monthValue in mo) for (hh in h.sorted()) for (mm in mi.sorted()) { val t = d.atTime(hh, mm).atZone(now.zone); if (t > now) return t
                // Al ritorno all'ora solare un'ora si ripete: le pianificazioni valide a ogni ora continuano anche nella seconda.
                if (f[1].startsWith("*")) t.withLaterOffsetAtOverlap().let { if (it > now) return it } }
            d = d.plusDays(1)
        }
        return null
    }

    /** Alba/tramonto (algoritmo NOAA semplificato, precisione ~1-2 minuti). null = notte o giorno polare. */
    fun sun(date: LocalDate, lat: Double, lon: Double, rise: Boolean, zone: ZoneId): ZonedDateTime? {
        val n = date.toEpochDay() + 2440587.5 + 0.5 - 2451545.0 + 0.0008
        val js = ceil(n - 0.5) - lon / 360
        val m = (357.5291 + 0.98560028 * js).mod(360.0); val mr = Math.toRadians(m)
        val c = 1.9148 * sin(mr) + 0.02 * sin(2 * mr) + 0.0003 * sin(3 * mr)
        val l = Math.toRadians((m + c + 180 + 102.9372).mod(360.0))
        val transit = 2451545.0 + js + 0.0053 * sin(mr) - 0.0069 * sin(2 * l)
        val dec = asin(sin(l) * sin(Math.toRadians(23.44))); val la = Math.toRadians(lat)
        val cosW = (sin(Math.toRadians(-0.833)) - sin(la) * sin(dec)) / (cos(la) * cos(dec))
        if (cosW !in -1.0..1.0) return null
        val w = Math.toDegrees(acos(cosW)) / 360
        return Instant.ofEpochMilli((((if (rise) transit - w else transit + w) - 2440587.5) * 86400000).toLong()).atZone(zone).truncatedTo(ChronoUnit.SECONDS)
    }

    fun nextSun(now: ZonedDateTime, lat: Double, lon: Double, rise: Boolean, offsetMin: Long): ZonedDateTime? =
        (-1L..366L).asSequence().mapNotNull { sun(now.toLocalDate().plusDays(it), lat, lon, rise, now.zone)?.plusMinutes(offsetMin) }.firstOrNull { it > now }

    fun inRange(t: LocalTime, from: LocalTime, to: LocalTime) = if (from <= to) t >= from && t < to else t >= from || t < to

    fun distance(la1: Double, lo1: Double, la2: Double, lo2: Double): Double {
        val a = sin(Math.toRadians(la2 - la1) / 2).pow(2) + cos(Math.toRadians(la1)) * cos(Math.toRadians(la2)) * sin(Math.toRadians(lo2 - lo1) / 2).pow(2)
        return 2 * 6371000 * asin(sqrt(a))
    }
}
