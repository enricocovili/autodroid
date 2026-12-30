package org.autodroid.app

import java.io.File
import java.time.*
import org.autodroid.app.core.*
import org.autodroid.app.engine.*
import org.junit.Assert.*
import org.junit.Test

class DataTest {
    private fun bad(m: String = "", f: () -> Any?) { assertThrows(m, ActionError::class.java) { f() } }

    @Test fun textOps() {
        fun t(op: String, s: String, a: String = "", b: String = "") = TextOps.run(op, s, a, b)
        assertEquals("L'Isola Che Non C'è", t("capitalize", "l'isola che NON c'è").toString().replace("L'isola", "L'Isola")); assertEquals("a-b", t("replace", "a.b", ".", "-")); assertEquals("b-a", t("regex_replace", "a.b", "(\\w)\\.(\\w)", "$2-$1"))
        assertEquals("42", t("regex_find", "id=42;", "id=(\\d+)")); assertEquals("id=42", t("regex_find", "id=42;", "id=(\\d+)", "0")); assertEquals("", t("regex_find", "x", "\\d")); assertEquals(listOf("1", "22"), t("regex_all", "1 a 22", "\\d+")); bad { t("regex_find", "x", "(") }; bad { t("regex_find", "a", "a", "3") }
        assertEquals(listOf("a", "b"), t("split", "a\nb", "\\n")); assertEquals("cd", t("substring", "abcd", "-2")); assertEquals("bc", t("substring", "abcd", "1", "2")); assertEquals("", t("substring", "ab", "9")); assertEquals("007", t("pad", "7", "3"))
        assertEquals("a%20b%26%C3%A8", t("url_enc", "a b&è")); assertEquals("a b&è", t("url_dec", "a%20b%26%C3%A8")); assertEquals("è€", t("b64_dec", t("b64_enc", "è€") as String)); bad { t("b64_dec", "!!") }
        assertEquals("a\nb & c", t("html_strip", "<p>a</p><script>x</script><b>b</b> &amp; c")); assertEquals("900150983cd24fb0d6963f7d28e17f72", t("md5", "abc")); assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad", t("sha256", "abc"))
        assertEquals("f7bc83f430538424b13298e6aa6fb143ef4d59a14946175997479dbc2d1a3cd8", t("hmac256", "The quick brown fox jumps over the lazy dog", "key")); assertEquals(8, (t("random", "", "8") as String).length)
    }
    @Test fun math() { assertEquals(2.35, mathOp("round", 2.345000001, 2.0), 1e-9); assertEquals(1.0, mathOp("mod", 7.0, 3.0), 0.0); bad { mathOp("div", 1.0, 0.0) } }
    @Test fun arrays() {
        val l = listOf("b", "a", 10.0, 9.0); fun r(c: Any?, op: String, k: String = "", v: Any? = null) = Arrays.run(c, op, k, v)
        assertEquals(l + "z", r(l, "add", v = "z").first); assertEquals(listOf("x"), r(null, "add", v = "x").first); assertEquals(listOf(9.0, 10.0, "a", "b"), r(l, "sort").first); assertEquals(9.0, r(l, "get", "-1").second); bad { r(l, "get", "4") }; bad { r(l, "get", "x") }
        assertEquals(listOf("b", 10.0, 9.0) to "a", r(l, "remove", "1")); assertEquals(true, r(l, "contains", v = "10").second); assertEquals(-1.0, r(l, "index_of", v = "q").second); assertEquals("b;a;10;9", r(l, "join", v = ";").second); bad { r(emptyList<Any>(), "pop_first") }
        assertEquals(mapOf("k" to 1.0), r(null, "set", "k", 1.0).first); assertEquals(mapOf("k" to 1.0, "j" to 2.0), r(mapOf("k" to 1.0), "set", "j", 2.0).first); assertEquals(listOf("k"), r(mapOf("k" to 1.0), "keys").second); bad { r("testo", "add", v = 1.0) }; bad { r(mapOf("k" to 1), "sort") }
    }
    @Test fun crypto() {
        val c = Crypto.encrypt("segreto è 🎉", "pw"); assertEquals("segreto è 🎉", Crypto.decrypt(c, "pw")); assertNotEquals(c, Crypto.encrypt("segreto è 🎉", "pw")); bad { Crypto.decrypt(c, "altro") }; bad { Crypto.decrypt("ciao", "pw") }; bad { Crypto.decrypt("AD1:aaaa", "pw") }
        val i = c.length - 6; bad("manomesso") { Crypto.decrypt(c.replaceRange(i, i + 1, if (c[i] == 'A') "B" else "A"), "pw") }
    }
    @Test fun pathsStayInside() {
        val b = File(System.getProperty("java.io.tmpdir"), "adroid"); assertEquals(File(b, "a/b.txt").canonicalFile, Paths.resolve(b, "a/b.txt")); assertEquals("/sdcard/x", Paths.resolve(b, "/sdcard/x").path)
        for (p in listOf("../x", "a/../../x", "", "..", "a\u0000b")) bad(p) { Paths.resolve(b, p) }
        assertTrue(Paths.glob("*.jpg").matches("a.JPG")); assertFalse(Paths.glob("*.jpg").matches("ajpg")); assertTrue(Paths.glob("f?o*").matches("foo(1)"))
    }
    @Test fun dates() {
        val now = LocalDateTime.parse("2026-12-29T10:00:00").atZone(ZoneId.of("Europe/Rome")); fun w(s: String) = parseWhen(s, now).toLocalDateTime().toString()
        assertEquals("2026-12-29T18:30", w("18:30")); assertEquals("2026-12-30T09:05", w("9:05")); assertEquals("2026-12-29T10:30", w("+30")); assertEquals("2027-01-02T08:00", w("2027-01-02 8:00")); assertEquals("2027-01-02T08:00", w("2/1/2027 08:00")); assertEquals("2027-01-02T00:00", w("2027-01-02")); assertEquals("2027-01-02T08:00", w("2027-01-02T08:00"))
        for (s in listOf("domani", "25:00", "2027-13-01", "2027-01-01 25:00")) bad(s) { parseWhen(s, now) }; assertEquals("26:01:05", hms(93665))
    }
    @Test fun coordsAndNumbers() {
        assertEquals(540f, coord("50%", 1080)); assertEquals(1079f, coord("100%", 1080)); assertEquals(10f, coord("10", 1080)); bad { coord("2000", 1080) }; bad { coord("x", 1080) }
        assertEquals("393331234567", waNumber("+39 333 123-4567", "39")); assertEquals("393331234567", waNumber("333 1234567", "+39")); assertEquals("44123456789", waNumber("0044123456789", "39")); bad { waNumber("12", "") }
        assertEquals("n" to 5, parseExtra("int:n=5")); assertEquals("a:b" to "c=d", parseExtra("a:b=c=d")); bad { parseExtra("int:n=x") }; bad { parseExtra("x") }
    }
    /** Il comando viene eseguito davvero: un valore ostile deve arrivare come semplice testo in ogni contesto. */
    @Test fun shellValuesAreNeverCode() {
        val evil = "a'b\"; echo PWNED \$(echo PWNED2) `echo PWNED3` * \\"; fun sh(c: String) = Shell.runProcess(listOf("sh", "-c", shellTemplate(c) { if (it == "{x}") evil else it }), 5).out
        assertEquals(evil, sh("printf %s {x}")); assertEquals(evil, sh("printf %s \"{x}\"")); assertEquals(evil, sh("printf %s '{x}'")); assertEquals("<$evil>", sh("printf '<%s>' \"\$(printf %s \"{x}\")\""))
        assertEquals("b", sh("echo 'a b' | awk '{print \$2}'")); assertEquals("ok", sh("{ echo ok; }")); assertEquals("v", sh("y=v; echo \${y}")); assertFalse("PWNED2\n" in sh("echo \"\$(echo {x})\"") + "\n")
    }
    @Test fun dayRules() {
        assertTrue(dayMatches("1, 28-31", LocalDate.of(2026, 12, 29))); assertFalse(dayMatches("ultimo", LocalDate.of(2026, 12, 30))); assertTrue(dayMatches("ultimo", LocalDate.of(2028, 2, 29))); bad { dayMatches("x", LocalDate.now()) }
        val r = ZoneId.of("Europe/Rome"); fun at(s: String) = LocalDateTime.parse(s).atZone(r)
        assertTrue(isDaytime(at("2026-12-29T12:00:00"), 41.9, 12.5, 0, 0)); assertFalse(isDaytime(at("2026-12-29T18:00:00"), 41.9, 12.5, 0, 0)); assertTrue(isDaytime(at("2026-12-29T17:30:00"), 41.9, 12.5, 0, 120)); assertTrue(isDaytime(at("2026-06-21T01:00:00"), 80.0, 12.5, 0, 0)); assertFalse(isDaytime(at("2026-12-21T12:00:00"), 80.0, 12.5, 0, 0))
    }
}
