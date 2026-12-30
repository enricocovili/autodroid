package org.autodroid.app

import java.io.File
import org.autodroid.app.core.*
import org.autodroid.app.engine.*
import org.junit.Assert.*
import org.junit.BeforeClass
import org.junit.Test

class CatalogTest {
    companion object { @BeforeClass @JvmStatic fun reg() { if (Registry.all(Kind.ACTION).isEmpty()) registerActions(); if (Registry.all(Kind.CONSTRAINT).isEmpty()) registerConstraints() } }
    /** Identificatori elencati nel piano per una sezione, tutte le fasi. */
    private fun plan(section: String): Set<String> = File("../docs/PLAN.md").readText().substringAfter("\n## $section\n").substringBefore("\n## ").let { t -> Regex("`([a-z_0-9]+)`").findAll(t).map { it.groupValues[1] }.toSet() }

    @Test fun everyPlannedActionExists() = assertEquals(emptySet<String>(), plan("Actions") - Registry.all(Kind.ACTION).map { it.type }.toSet())
    @Test fun everyPlannedConstraintExists() = assertEquals(emptySet<String>(), plan("Constraints") - Registry.all(Kind.CONSTRAINT).map { it.type }.toSet())
    @Test fun nothingOutsideThePlan() { assertEquals(emptySet<String>(), Registry.all(Kind.ACTION).map { it.type }.toSet() - plan("Actions")); assertEquals(emptySet<String>(), Registry.all(Kind.CONSTRAINT).map { it.type }.toSet() - plan("Constraints")) }
    @Test fun fieldsAreConsistent() {
        for (d in Registry.all(Kind.ACTION) + Registry.all(Kind.CONSTRAINT)) {
            assertEquals("${d.type}: campi doppi", d.fields.size, d.fields.map { it.key }.toSet().size)
            for (f in d.fields) {
                f.showIf?.let { (k, s) -> val o = d.field(k) ?: throw AssertionError("${d.type}.${f.key}: showIf su $k inesistente"); if (o.options.isNotEmpty()) assertTrue("${d.type}.${f.key}: $s", o.options.map { it.first }.containsAll(s)) }
                if (f.options.isNotEmpty()) { assertEquals("${d.type}.${f.key}", f.options.size, f.options.map { it.first }.toSet().size); assertTrue(f.options.any { it.first == f.def }) }
            }
            assertTrue(d.type, if (d.kind == Kind.ACTION) d.run != null else d.check != null); d.summary(d.fresh())
        }
    }
    @Test fun systemValues() {
        val c = SystemValues.catalog; assertTrue(c.size > 100); assertEquals(c.size, c.map { it.first }.toSet().size); assertTrue(c.all { it.second.isNotBlank() && it.third.isNotBlank() })
        for ((t) in c) if ('=' !in t) SystemValues.get(t)
        assertNull(SystemValues.get("inesistente")); assertNull(SystemValues.get("a=b")); assertEquals("01:00:00", SystemValues.get("duration=3600")); assertTrue(Regex("\\d\\d").matches(SystemValues.get("minute") as String))
        assertEquals("{a=b}", Magic.resolve("{a=b}", Scope()).also { Magic.system = SystemValues::get }); assertEquals("01:01", Magic.resolve("{duration_min_secs={eval=60+1}}", Scope()))
    }
}
