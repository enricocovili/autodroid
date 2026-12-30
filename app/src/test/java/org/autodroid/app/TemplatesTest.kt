package org.autodroid.app

import org.autodroid.app.core.*
import org.autodroid.app.engine.*
import org.junit.Assert.*
import org.junit.Test

/** Ogni modello pronto deve usare blocchi, campi e opzioni che esistono davvero. */
class TemplatesTest {
    @Test fun templatesUseExistingBlocks() {
        if (Registry.all(Kind.ACTION).isEmpty()) registerActions(); if (Registry.all(Kind.CONSTRAINT).isEmpty()) registerConstraints(); if (Registry.all(Kind.TRIGGER).isEmpty()) registerTriggers()
        val bad = ArrayList<String>()
        fun check(n: Node, k: Kind, t: String) {
            val d = Registry.get(k, n.type) ?: run { bad += "$t: manca $k ${n.type}"; return }
            for ((p, v) in n.p) if (!p.startsWith("_")) { val f = d.field(p); if (f == null) bad += "$t: ${n.type}.$p non esiste" else if (f.options.isNotEmpty() && f.options.none { it.first == v }) bad += "$t: ${n.type}.$p=$v non valido" }
            n.constraints.forEach { check(it, Kind.CONSTRAINT, t) }; (n.children + n.orElse).forEach { check(it, k, t) }
        }
        for (t in Templates.all) t.build().let { m -> m.triggers.forEach { check(it, Kind.TRIGGER, t.it) }; m.actions.forEach { check(it, Kind.ACTION, t.it) }; m.constraints.forEach { check(it, Kind.CONSTRAINT, t.it) } }
        assertEquals("", bad.joinToString("\n"))
    }
}
