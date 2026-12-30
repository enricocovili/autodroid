package org.autodroid.app

import org.autodroid.app.core.*
import org.junit.Assert.*
import org.junit.Test

class TreeTest {
    private fun n(id: String, type: String = "log", then: List<Node> = emptyList(), otherwise: List<Node> = emptyList(), c: List<Node> = emptyList()) = Node(type, id = id, children = then, orElse = otherwise, constraints = c)
    private val root = ListRef(null, Slot.ACTIONS)
    private val m = Macro(triggers = listOf(n("t", "shake")), actions = listOf(n("a"), n("if", "if", listOf(n("b"), n("c")), listOf(n("d")), listOf(n("k", "or", listOf(n("k1", "wifi"))))), n("e")))
    /** Forma compatta: a if(b c|d) e */
    private fun show(l: List<Node>): String = l.joinToString(" ") { x -> x.id + if (x.children.isEmpty() && x.orElse.isEmpty()) "" else "(" + show(x.children) + (if (x.orElse.isEmpty()) "" else "|" + show(x.orElse)) + ")" }
    private val Macro.s get() = show(actions)

    @Test fun locateKnowsKindAndParents() {
        assertEquals(Kind.CONSTRAINT, m.locate("k1")!!.kind); assertEquals(listOf("if", "k"), m.locate("k1")!!.ancestors.map { it.id })
        assertEquals(Kind.ACTION, m.kindOf(ListRef("if", Slot.ELSE))); assertEquals(Kind.CONSTRAINT, m.kindOf(ListRef("if", Slot.CONSTRAINTS))); assertNull(m.locate("zz"))
    }
    @Test fun moveAcrossLists() {
        assertEquals("if(b c a|d) e", m.move("a", ListRef("if", Slot.CHILDREN), 2).s); assertEquals("a if(b|d) c e", m.move("c", root, 2).s)
        assertEquals("if(b c|d) a e", m.move("a", root, 2).s); assertEquals("e a if(b c|d)", m.move("e", root, 0).s)
    }
    @Test fun impossibleMovesChangeNothing() {
        assertSame(m, m.move("if", ListRef("if", Slot.CHILDREN), 0)); assertSame(m, m.move("a", ListRef(null, Slot.TRIGGERS), 0)); assertSame(m, m.move("a", ListRef("if", Slot.CONSTRAINTS), 0)); assertSame(m, m.move("a", root, 1))
    }
    @Test fun stepWalksThroughEveryPositionAndBack() {
        val seen = ArrayList<String>(); var x = m
        while (true) { val y = x.step("a", true); if (y === x) break; x = y; seen += x.s }
        assertEquals(listOf("if(a b c|d) e", "if(b a c|d) e", "if(b c a|d) e", "if(b c|a d) e", "if(b c|d a) e", "if(b c|d) a e", "if(b c|d) e a"), seen)
        while (true) { val y = x.step("a", false); if (y === x) break; x = y }
        assertEquals(m.s, x.s)
    }
    @Test fun conditionsStayInTheirBlock() = assertSame(m, m.step("k", true))
    @Test fun editRemoveDuplicate() {
        assertEquals("a if(b|d) e", m.remove("c").s); val d = m.duplicate("if"); assertEquals(4, d.actions.size); assertNotEquals("if", d.actions[2].id)
        assertEquals(d, d.uniqueIds()); assertEquals("off", m.editNode("k1") { it.copy(p = mapOf("s" to "off")) }.locate("k1")!!.node.p["s"])
        val dup = m.copy(actions = m.actions + n("a")).uniqueIds(); assertEquals("a", dup.actions[0].id); assertNotEquals("a", dup.actions[3].id)
    }
    @Test fun rowsFollowTheTree() {
        val r = flatten(m.actions, Kind.ACTION, root)
        assertEquals(listOf("n:a", "n:if", "n:b", "n:c", "e:if:CHILDREN", "x:if", "n:d", "e:if:ELSE", "n:e", "e:null:ACTIONS"), r.map { it.key })
        assertEquals(1, r[2].depth); assertEquals(listOf("n:a", "n:if", "n:e", "e:null:ACTIONS"), flatten(m.actions, Kind.ACTION, root, setOf("if")).map { it.key })
        assertEquals("a if(b c x|d) e", m.insert(r[5].ref, r[5].index, listOf(n("x"))).s)
    }
    @Test fun typedWalkSeparatesHomonyms() {
        val x = Macro(actions = listOf(n("1", "wifi")), constraints = listOf(n("2", "wifi").copy(enabled = false)))
        assertEquals(listOf(Kind.ACTION, Kind.CONSTRAINT), x.typed().map { it.kind }.toList()); assertEquals(1, x.typed(true).count())
        assertEquals(Kind.TRIGGER, Macro(actions = listOf(n("w", "wait_trigger", listOf(n("s", "sms"))))).locate("s")!!.kind)
    }
}
