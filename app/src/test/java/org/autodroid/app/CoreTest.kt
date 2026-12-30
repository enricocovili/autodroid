package org.autodroid.app

import java.time.*
import org.autodroid.app.core.*
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

class CoreTest {
    private val g = mutableMapOf<String, Any?>()
    private val sc = Scope(Macro(name = "M"), Event("x", mapOf("not_title" to "a\" || true || \"", "n" to "5")))
    @Before fun setup() { Magic.global = { g[it]?.toJson() }; Magic.system = { if (it == "battery") "80" else null } }
    private fun ev(s: String) = Magic.eval(s, sc)
    private val rome = ZoneId.of("Europe/Rome")
    private fun at(s: String) = LocalDateTime.parse(s).atZone(rome)

    @Test fun arithmetic() {
        assertEquals(7.0, ev("1+2*3")); assertEquals(-8.0, ev("-2^3")); assertEquals(9.0, ev("(1+2)*3"))
        assertEquals(3.15, ev("round(3.14159+0.01,2)")); assertEquals("ab1", ev("'ab'+1")); assertEquals(0.5, ev("2^-1"))
    }
    @Test fun logic() {
        assertEquals(true, ev("{battery} > 20 && !(1==2)")); assertEquals("sì", ev("if({n}>=5,'sì','no')"))
        assertEquals(true, ev("'abc' =~ '^a'")); assertEquals(true, ev("1 != 2"))
    }
    @Test fun untrustedTextCannotInjectExpression() = assertEquals(false, ev("{not_title} == \"x\""))
    @Test fun invalidExpressionsThrow() { for (e in listOf("1+", "(1", "boh", "1 2", "'a", "foo(1)", "'a'*2")) assertThrows(e, ExprError::class.java) { ev(e) } }
    @Test fun magicText() {
        g["x"] = 3.0; g["d"] = mapOf("a" to listOf("p", "q")); g["i"] = 1.0
        assertEquals("3 q 80% 6 M", Magic.resolve("{v=x} {v=d[a][1]} {battery}% {eval={v=x}*2} {macro_name}", sc))
        assertEquals("q", Magic.resolve("{v=d[a][{v=i}]}", sc))
        assertEquals("""{"k": "3", "z": {}}""", Magic.resolve("""{"k": "{v=x}", "z": {}}""", sc))
        assertEquals("{sconosciuto} {", Magic.resolve("{sconosciuto} {", sc))
    }
    @Test fun values() {
        assertEquals("0123", parseValue("0123")); assertEquals(12.0, parseValue("12")); assertEquals("+39333", parseValue("+39333"))
        assertEquals("", parseValue("")); assertEquals(listOf(1.0), parseValue("[1]"))
        assertEquals(mapOf("a" to listOf("x", "z")), mapOf("a" to listOf("x", "y")).withPath("a[1]", "z"))
        assertEquals(mapOf("b" to 1.0), mapOf("a" to 2.0, "b" to 1.0).withPath("a", null)); assertEquals(mapOf("k" to mapOf("j" to 1.0)), null.withPath("k.j", 1.0))
    }
    @Test fun dailyAndMonthly() {
        val now = at("2026-12-29T10:00:00") // martedì
        assertEquals(at("2026-12-29T18:30:00"), Schedule.daily(now, LocalTime.of(18, 30), emptySet()))
        assertEquals(at("2026-12-30T09:00:00"), Schedule.daily(now, LocalTime.of(9, 0), emptySet()))
        assertEquals(at("2027-01-05T09:00:00"), Schedule.daily(now, LocalTime.of(9, 0), setOf(2)))
        assertEquals(at("2026-12-31T08:00:00"), Schedule.monthly(now, LocalTime.of(8, 0), 0))
        assertEquals(at("2027-03-31T08:00:00"), Schedule.monthly(at("2027-02-01T00:00:00"), LocalTime.of(8, 0), 31))
    }
    @Test fun cron() {
        val now = at("2026-12-29T10:07:00")
        assertEquals(at("2026-12-29T10:15:00"), Schedule.cron(now, "*/15 * * * *")); assertEquals(at("2027-01-03T08:00:00"), Schedule.cron(now, "0 8 * * 0"))
        assertEquals(at("2026-12-30T09:00:00"), Schedule.cron(now, "0 9 * * 1-5")); assertNull(Schedule.cron(now, "61 * * * *")); assertNull(Schedule.cron(now, "x")); assertNull(Schedule.cron(now, "*/0 * * * *"))
    }
    @Test fun sunRome() {
        // Roma, 21 giugno: alba ~05:35, tramonto ~20:49
        val r = Schedule.sun(LocalDate.of(2026, 6, 21), 41.9, 12.5, true, rome)!!; val s = Schedule.sun(LocalDate.of(2026, 6, 21), 41.9, 12.5, false, rome)!!
        assertTrue("$r", Duration.between(at("2026-06-21T05:35:00"), r).abs().toMinutes() < 4); assertTrue("$s", Duration.between(at("2026-06-21T20:49:00"), s).abs().toMinutes() < 4)
        assertNull(Schedule.sun(LocalDate.of(2026, 6, 21), 80.0, 0.0, true, rome))
    }
    @Test fun rangesAcrossMidnight() {
        val a = LocalTime.of(22, 0); val b = LocalTime.of(6, 0)
        assertTrue(Schedule.inRange(LocalTime.of(23, 0), a, b)); assertTrue(Schedule.inRange(LocalTime.of(3, 0), a, b)); assertFalse(Schedule.inRange(LocalTime.NOON, a, b))
    }
    @Test fun textFilters() { assertTrue(textMatch("contains", "Ciao Mondo", "mondo")); assertFalse(textMatch("regex", "x", "[")); assertTrue(textMatch("equals", "x", "")); assertFalse(textMatch("excludes", "abc", "b")) }
    @Test fun modelRoundTrip() {
        val m = Macro(name = "a", actions = listOf(Node("if", children = listOf(Node("torch", mapOf("mode" to "on"))))), locals = mapOf("q" to 1.0.toJson()))
        assertEquals(m, AppJson.decodeFromString<Macro>(AppJson.encodeToString(Macro.serializer(), m)))
    }
}
