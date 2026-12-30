package org.autodroid.app.core

import kotlinx.serialization.Serializable

/** Operazioni pure sull'albero dei blocchi di una macro, usate dall'editor. */
@Serializable enum class Slot { TRIGGERS, ACTIONS, CONSTRAINTS, CHILDREN, ELSE }

/** Una lista di blocchi: della macro ([parent] nullo) oppure interna a un blocco. */
@Serializable data class ListRef(val parent: String?, val slot: Slot)

/** Blocchi in cui [Node.constraints] è la condizione e non un filtro. */
val CONDITIONAL = setOf("if", "while", "do_while", "wait_until")
val LOGIC = setOf("and", "or", "xor", "not")
val LOOPS = setOf("while", "do_while", "repeat", "foreach")
private val CONTAINERS = setOf("if", "while", "do_while", "repeat", "foreach", "parallel", "group", "wait_trigger")

fun isContainer(kind: Kind, type: String) = when (kind) {
    Kind.TRIGGER -> false
    Kind.CONSTRAINT -> type in LOGIC
    Kind.ACTION -> type != "wait_until" && (type in CONTAINERS || Registry.get(kind, type)?.container == true)
}

/** Tipo dei blocchi in [Node.children]: i figli di `wait_trigger` sono trigger. */
fun childKind(kind: Kind, type: String) = if (kind == Kind.ACTION && type == "wait_trigger") Kind.TRIGGER else kind

class Placed(val node: Node, val kind: Kind)

fun Node.typed(kind: Kind, onlyEnabled: Boolean = false): Sequence<Placed> = sequence {
    if (onlyEnabled && !enabled) return@sequence
    yield(Placed(this@typed, kind))
    for (n in constraints) yieldAll(n.typed(Kind.CONSTRAINT, onlyEnabled))
    for (n in children) yieldAll(n.typed(childKind(kind, type), onlyEnabled))
    for (n in orElse) yieldAll(n.typed(kind, onlyEnabled))
}

/** Tutti i blocchi con il loro tipo: lo stesso id può esistere sia come azione sia come vincolo. */
fun Macro.typed(onlyEnabled: Boolean = false): Sequence<Placed> =
    triggers.asSequence().flatMap { it.typed(Kind.TRIGGER, onlyEnabled) } +
        actions.asSequence().flatMap { it.typed(Kind.ACTION, onlyEnabled) } +
        constraints.asSequence().flatMap { it.typed(Kind.CONSTRAINT, onlyEnabled) }

fun Macro.needs(onlyEnabled: Boolean = true): Set<Need> =
    typed(onlyEnabled).flatMap { p -> Registry.get(p.kind, p.node.type)?.needs.orEmpty() }.toSet()

class Spot(val node: Node, val kind: Kind, val ref: ListRef, val index: Int, val ancestors: List<Node>)

fun Macro.locate(id: String): Spot? {
    fun search(l: List<Node>, kind: Kind, ref: ListRef, up: List<Node>): Spot? {
        l.forEachIndexed { i, n ->
            if (n.id == id) return Spot(n, kind, ref, i, up)
            val a = up + n
            search(n.constraints, Kind.CONSTRAINT, ListRef(n.id, Slot.CONSTRAINTS), a)?.let { return it }
            search(n.children, childKind(kind, n.type), ListRef(n.id, Slot.CHILDREN), a)?.let { return it }
            search(n.orElse, kind, ListRef(n.id, Slot.ELSE), a)?.let { return it }
        }
        return null
    }
    return search(triggers, Kind.TRIGGER, ListRef(null, Slot.TRIGGERS), emptyList())
        ?: search(actions, Kind.ACTION, ListRef(null, Slot.ACTIONS), emptyList())
        ?: search(constraints, Kind.CONSTRAINT, ListRef(null, Slot.CONSTRAINTS), emptyList())
}

fun Macro.kindOf(ref: ListRef): Kind? = when {
    ref.slot == Slot.CONSTRAINTS -> Kind.CONSTRAINT
    ref.parent == null -> if (ref.slot == Slot.TRIGGERS) Kind.TRIGGER else Kind.ACTION
    else -> locate(ref.parent)?.let { if (ref.slot == Slot.ELSE) it.kind else childKind(it.kind, it.node.type) }
}

private fun Node.map(f: (Node) -> Node): Node = f(this).let { n ->
    n.copy(constraints = n.constraints.map { it.map(f) }, children = n.children.map { it.map(f) }, orElse = n.orElse.map { it.map(f) })
}
private fun Macro.map(f: (Node) -> Node) = copy(triggers = triggers.map { it.map(f) }, actions = actions.map { it.map(f) }, constraints = constraints.map { it.map(f) })

fun Macro.edit(ref: ListRef, f: (List<Node>) -> List<Node>): Macro = if (ref.parent == null) when (ref.slot) {
    Slot.TRIGGERS -> copy(triggers = f(triggers)); Slot.ACTIONS -> copy(actions = f(actions)); Slot.CONSTRAINTS -> copy(constraints = f(constraints)); else -> this
} else editNode(ref.parent) {
    when (ref.slot) { Slot.CONSTRAINTS -> it.copy(constraints = f(it.constraints)); Slot.CHILDREN -> it.copy(children = f(it.children)); Slot.ELSE -> it.copy(orElse = f(it.orElse)); else -> it }
}

fun Macro.list(ref: ListRef): List<Node> { var r = emptyList<Node>(); edit(ref) { r = it; it }; return r }
fun Macro.editNode(id: String, f: (Node) -> Node) = map { if (it.id == id) f(it) else it }
fun Macro.insert(ref: ListRef, index: Int, nodes: List<Node>) = edit(ref) { l -> index.coerceIn(0, l.size).let { l.take(it) + nodes + l.drop(it) } }
fun Macro.remove(id: String): Macro = locate(id)?.let { s -> edit(s.ref) { l -> l.filter { it.id != id } } } ?: this
fun Macro.duplicate(id: String): Macro = locate(id)?.let { insert(it.ref, it.index + 1, listOf(it.node.withFreshIds())) } ?: this

/** Sposta un blocco alla posizione [index] di [to] (indice riferito alla lista prima dello spostamento). */
fun Macro.move(id: String, to: ListRef, index: Int): Macro {
    val s = locate(id) ?: return this
    if (kindOf(to) != s.kind || to.parent != null && s.node.walk().any { it.id == to.parent }) return this
    val at = if (to == s.ref && index > s.index) index - 1 else index
    if (to == s.ref && at == s.index) return this
    return remove(id).insert(to, at, listOf(s.node))
}

/** Un passo su o giù, entrando e uscendo dai contenitori. */
fun Macro.step(id: String, down: Boolean): Macro {
    val s = locate(id) ?: return this
    val l = list(s.ref); val parent = s.ancestors.lastOrNull()
    val near = l.getOrNull(if (down) s.index + 1 else s.index - 1)
    if (near != null) {
        val enter = isContainer(s.kind, near.type) && childKind(s.kind, near.type) == s.kind
        return when {
            !enter -> move(id, s.ref, if (down) s.index + 2 else s.index - 1)
            down -> move(id, ListRef(near.id, Slot.CHILDREN), 0)
            near.type == "if" && s.kind == Kind.ACTION -> move(id, ListRef(near.id, Slot.ELSE), near.orElse.size)
            else -> move(id, ListRef(near.id, Slot.CHILDREN), near.children.size)
        }
    }
    if (parent == null || s.ref.slot == Slot.CONSTRAINTS) return this
    if (down && s.ref.slot == Slot.CHILDREN && parent.type == "if" && s.kind == Kind.ACTION) return move(id, ListRef(parent.id, Slot.ELSE), 0)
    if (!down && s.ref.slot == Slot.ELSE) return move(id, ListRef(parent.id, Slot.CHILDREN), parent.children.size)
    val p = locate(parent.id) ?: return this
    return move(id, p.ref, if (down) p.index + 1 else p.index)
}

/** Garantisce id unici dentro la macro: servono come chiavi e come destinazione degli eventi. */
fun Macro.uniqueIds(): Macro { val seen = HashSet<String>(); return map { if (it.id.isNotBlank() && seen.add(it.id)) it else it.copy(id = newId()).also { n -> seen.add(n.id) } } }

// ---- righe dell'editor ----

/** Ogni riga indica anche dove finisce un blocco rilasciato subito prima di essa. */
sealed interface TreeRow { val ref: ListRef; val index: Int; val depth: Int; val kind: Kind; val key: String }
class NodeRow(val node: Node, override val kind: Kind, override val ref: ListRef, override val index: Int, override val depth: Int, val collapsed: Boolean, val off: Boolean) : TreeRow { override val key get() = "n:${node.id}" }
class ElseRow(val parent: Node, override val kind: Kind, override val ref: ListRef, override val index: Int, override val depth: Int) : TreeRow { override val key get() = "x:${parent.id}" }
class EndRow(override val kind: Kind, override val ref: ListRef, override val index: Int, override val depth: Int) : TreeRow { override val key get() = "e:${ref.parent}:${ref.slot}" }

fun flatten(nodes: List<Node>, kind: Kind, ref: ListRef, collapsed: Set<String> = emptySet(), depth: Int = 0, off: Boolean = false): List<TreeRow> = buildList {
    nodes.forEachIndexed { i, n ->
        val box = isContainer(kind, n.type); val shut = box && n.id in collapsed; val dim = off || !n.enabled
        add(NodeRow(n, kind, ref, i, depth, shut, dim))
        if (!box || shut) return@forEachIndexed
        val inner = ListRef(n.id, Slot.CHILDREN)
        addAll(flatten(n.children, childKind(kind, n.type), inner, collapsed, depth + 1, dim))
        if (kind == Kind.ACTION && n.type == "if") {
            add(ElseRow(n, kind, inner, n.children.size, depth + 1))
            addAll(flatten(n.orElse, kind, ListRef(n.id, Slot.ELSE), collapsed, depth + 1, dim))
        }
    }
    add(EndRow(kind, ref, nodes.size, depth))
}
