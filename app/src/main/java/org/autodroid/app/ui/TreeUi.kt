package org.autodroid.app.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.*
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.*
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.*
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.*
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlin.math.roundToInt
import kotlinx.coroutines.*
import org.autodroid.app.core.*
import org.autodroid.app.engine.*

/** Descrizione di un vincolo in una frase, con i gruppi logici. */
fun describe(n: Node, names: (FT, String) -> String): String {
    if (n.type in LOGIC) {
        if (n.children.isEmpty()) return Registry.get(Kind.CONSTRAINT, n.type)?.label ?: n.type
        val inner = n.children.filter { it.enabled }.map { describe(it, names) }
        return when (n.type) {
            "or" -> inner.joinToString(tr(" oppure ", " or ")).let { if (inner.size > 1) "($it)" else it }
            "xor" -> tr("solo uno tra ", "exactly one of ") + inner.joinToString(", ", "(", ")")
            "not" -> tr("non ", "not ") + inner.joinToString(tr(" né ", " nor "), "(", ")")
            else -> inner.joinToString(tr(" e ", " and ")).let { if (inner.size > 1) "($it)" else it }
        }
    }
    val d = Registry.get(Kind.CONSTRAINT, n.type) ?: return n.type
    return d.label + d.summary(n, name = names).let { if (it.isEmpty()) "" else " ($it)" }
}
fun describeAll(l: List<Node>, names: (FT, String) -> String) = l.filter { it.enabled }.joinToString(tr(" e ", " and ")) { describe(it, names) }

/** Dove finisce il blocco [id] se rilasciato nello spazio che precede la riga [gap]; nullo se non è possibile. */
fun dropTarget(rows: List<TreeRow>, gap: Int, id: String, macro: Macro): TreeRow? {
    val r = rows.getOrNull(gap) ?: return null; val s = macro.locate(id) ?: return null
    return r.takeIf { it.kind == s.kind && s.node.walk().none { n -> n.id == r.ref.parent } }
}

private class Drag(val id: String, val title: String, val kind: Kind, val icon: androidx.compose.ui.graphics.vector.ImageVector)
val LocalDragged = compositionLocalOf<String?> { null }

/** Elenco con blocchi trascinabili dalla maniglia a destra. Il gesto vive qui e non nella riga, così resiste allo scorrimento automatico. */
@Composable fun TreeColumn(pad: PaddingValues, macro: Macro, rows: List<TreeRow>, state: LazyListState = rememberLazyListState(), extraBottom: Dp = 24.dp, content: LazyListScope.() -> Unit) {
    val den = LocalDensity.current; val haptic = LocalHapticFeedback.current; val dir = LocalLayoutDirection.current
    val all by rememberUpdatedState(rows); val m by rememberUpdatedState(macro)
    var drag by remember { mutableStateOf<Drag?>(null) }; var pos by remember { mutableStateOf(Offset.Zero) }; var size by remember { mutableStateOf(IntSize.Zero) }
    val endPad = with(den) { (pad.calculateEndPadding(dir) + 16.dp).toPx() }; val maxW = with(den) { 720.dp.toPx() }; val grip = with(den) { 48.dp.toPx() }
    fun yInList(y: Float) = y + state.layoutInfo.viewportStartOffset
    val target by remember { derivedStateOf {
        val d = drag ?: return@derivedStateOf null
        val y = yInList(pos.y); val it = state.layoutInfo.visibleItemsInfo.firstOrNull { i -> y >= i.offset && y < i.offset + i.size } ?: return@derivedStateOf null
        val i = all.indexOfFirst { r -> r.key == it.key }; if (i < 0) return@derivedStateOf null
        val after = y > it.offset + it.size / 2 && all[i] !is EndRow
        dropTarget(all, if (after) i + 1 else i, d.id, m)?.let { r -> r to (if (after) it.offset + it.size else it.offset) - state.layoutInfo.viewportStartOffset }
    } }
    LaunchedEffect(target?.first?.key) { if (drag != null && target != null) haptic.performHapticFeedback(HapticFeedbackType.SegmentFrequentTick) }
    LaunchedEffect(drag != null) {
        val edge = with(den) { 72.dp.toPx() }; val top = with(den) { pad.calculateTopPadding().toPx() }; val bottom = with(den) { pad.calculateBottomPadding().toPx() }
        while (drag != null) {
            withFrameNanos { }
            val up = edge - (pos.y - top); val down = edge - (size.height - bottom - pos.y)
            if (up > 0) state.scrollBy(-up.coerceAtMost(edge) / 5) else if (down > 0) state.scrollBy(down.coerceAtMost(edge) / 5)
        }
    }
    Box(Modifier.fillMaxSize().onSizeChanged { size = it }.pointerInput(endPad, maxW) {
        awaitEachGesture {
            val down = awaitFirstDown(false, PointerEventPass.Initial)
            val right = (this.size.width + minOf(this.size.width.toFloat(), maxW)) / 2 - endPad
            if (down.position.x !in right - grip..right) return@awaitEachGesture
            val y = yInList(down.position.y); val hit = state.layoutInfo.visibleItemsInfo.firstOrNull { y >= it.offset && y < it.offset + it.size } ?: return@awaitEachGesture
            val row = all.firstOrNull { it.key == hit.key } as? NodeRow ?: return@awaitEachGesture
            down.consume(); pos = down.position
            val def = Registry.get(row.kind, row.node.type)
            drag = Drag(row.node.id, def?.label ?: row.node.type, row.kind, def?.cat?.icon ?: Icons.Outlined.Extension); haptic.performHapticFeedback(HapticFeedbackType.LongPress)
            var dropped = false
            try {
                while (true) {
                    val c = awaitPointerEvent(PointerEventPass.Initial).changes.firstOrNull { it.id == down.id } ?: break
                    c.consume(); pos = c.position
                    if (!c.pressed) { dropped = true; break }
                }
                if (dropped) target?.first?.let { t -> Drafts.update { it.move(row.node.id, t.ref, t.index) } }
            } finally { drag = null }
        }
    }) {
        CompositionLocalProvider(LocalDragged provides drag?.id) { PageList(pad, state, extraBottom = extraBottom, content = content) }
        drag?.let { d ->
            val tone = LocalPalette.current.of(d.kind)
            target?.let { (r, y) ->
                val left = (size.width - minOf(size.width.toFloat(), maxW)) / 2 + with(den) { (pad.calculateStartPadding(dir) + 16.dp + indent(r.depth) + 18.dp).toPx() }
                Box(Modifier.offset { IntOffset(left.roundToInt(), y - 2.dp.roundToPx()) }.width(with(den) { (size.width - left - endPad).toDp() }.coerceAtLeast(40.dp)).height(4.dp).background(tone.color, CircleShape))
            }
            Surface(Modifier.offset { IntOffset(32.dp.roundToPx(), (pos.y - 28.dp.toPx()).roundToInt()) }.widthIn(max = 260.dp), shape = MaterialTheme.shapes.medium, color = MaterialTheme.colorScheme.surfaceContainerHighest, shadowElevation = 6.dp) {
                Row(Modifier.padding(10.dp), verticalAlignment = Alignment.CenterVertically) { KindBadge(d.kind, d.icon, size = 30.dp); Spacer(Modifier.width(12.dp)); Text(d.title, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis) }
            }
        }
    }
}

// ---- righe ----

/** Oltre il sesto livello il rientro si ferma, per lasciare spazio al testo. */
private fun indent(depth: Int) = (minOf(depth, 6) * 22).dp
private const val AXIS = 20

/** Il filo che unisce i blocchi: una linea per livello, con una derivazione all'ingresso di un gruppo. */
private fun Modifier.wire(depth: Int, color: Color, first: Boolean, last: Boolean, node: Boolean = true) = drawBehind {
    val w = 2.dp.toPx(); fun x(d: Int) = (indent(d) + AXIS.dp).toPx()
    val d = minOf(depth, 6)
    for (k in 0 until d) drawLine(color, Offset(x(k), 0f), Offset(x(k), size.height), w)
    if (!node) return@drawBehind
    val cy = size.height / 2
    if (d > 0 && first) drawPath(Path().apply { moveTo(x(d - 1), 0f); cubicTo(x(d - 1), cy * .5f, x(d), cy * .2f, x(d), cy) }, color, style = Stroke(w))
    else if (!first) drawLine(color, Offset(x(d), 0f), Offset(x(d), cy), w)
    if (!last) drawLine(color, Offset(x(d), cy), Offset(x(d), size.height), w)
}

class TreeOps(val names: (FT, String) -> String, val missing: Set<Need>, val open: (String) -> Unit, val add: (ListRef, Int) -> Unit, val test: (Node) -> Unit, val fold: (String) -> Unit, val reveal: (String) -> Unit, val say: Say)

@Composable fun rememberTreeOps(needs: Set<Need>, fold: (String) -> Unit = {}, reveal: (String) -> Unit = {}): TreeOps {
    val nav = LocalNav.current; val say = LocalSay.current; val names = rememberNamer(); val miss = rememberMissing(needs).toSet(); val test = rememberTester()
    val f by rememberUpdatedState(fold); val r by rememberUpdatedState(reveal)
    return TreeOps(names, miss, { nav.push(Route.Block(it)) }, { ref, i -> nav.push(Route.Picker(ref, i)) }, test, { f(it) }, { r(it) }, say)
}

fun LazyListScope.treeRows(rows: List<TreeRow>, ops: TreeOps, addLabel: (EndRow) -> String) = items(rows, { it.key }, { it::class }) { r ->
    when (r) { is NodeRow -> NodeLine(r, ops); is ElseRow -> ElseLine(r); is EndRow -> EndLine(r, ops, addLabel(r)) }
}

@Composable private fun LazyItemScope.NodeLine(r: NodeRow, ops: TreeOps) {
    val n = r.node; val def = Registry.get(r.kind, n.type); val tone = LocalPalette.current.of(r.kind); val warn = LocalPalette.current.warn
    val clip by Drafts.clipboard.collectAsStateWithLifecycle(); val dragged = LocalDragged.current == n.id
    fun step(down: Boolean): Boolean { val before = Drafts.current.value?.macro ?: return false; Drafts.update { it.step(n.id, down) }; val now = Drafts.current.value?.macro; now?.locate(n.id)?.ancestors?.forEach { ops.reveal(it.id) }; return now != before }
    fun delete() { val s = Drafts.current.value?.macro?.locate(n.id) ?: return; Drafts.update { it.remove(n.id) }; ops.say(tr("Blocco eliminato", "Block deleted"), tr("Annulla", "Undo")) { Drafts.update { m -> if (m.locate(n.id) == null) m.insert(s.ref, s.index, listOf(s.node)) else m } } }
    val label = def?.label ?: tr("Blocco non disponibile: ${n.type}", "Unavailable block: ${n.type}")
    val up = tr("Sposta su", "Move up"); val dn = tr("Sposta giù", "Move down")
    Row(Modifier.animateItem().fillMaxWidth().alpha(if (dragged) .35f else 1f).clip(MaterialTheme.shapes.medium).clickable { ops.open(n.id) }
        .semantics(mergeDescendants = true) { stateDescription = r.kind.one + if (r.off) tr(", disattivato", ", disabled") else ""; customActions = listOf(CustomAccessibilityAction(up) { step(false) }, CustomAccessibilityAction(dn) { step(true) }) }
        .wire(r.depth, tone.color.copy(alpha = .4f), r.index == 0, false).heightIn(min = 64.dp).padding(start = indent(r.depth)), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.width(40.dp), Alignment.Center) { KindBadge(r.kind, def?.cat?.icon ?: Icons.Outlined.HelpOutline, off = r.off || def == null) }
        Column(Modifier.weight(1f).padding(start = 12.dp, top = 8.dp, bottom = 8.dp).alpha(if (r.off) .6f else 1f)) {
            Text(label, style = MaterialTheme.typography.titleSmall, color = if (def == null) MaterialTheme.colorScheme.error else Color.Unspecified)
            val small = MaterialTheme.typography.bodySmall; val muted = MaterialTheme.colorScheme.onSurfaceVariant
            def?.summary(n, name = ops.names)?.takeIf { it.isNotEmpty() }?.let { Text(it, style = small, color = muted, maxLines = 2, overflow = TextOverflow.Ellipsis) }
            if (r.kind == Kind.ACTION && n.type in CONDITIONAL) {
                val c = describeAll(n.constraints, ops.names)
                Text(if (c.isEmpty()) tr("Nessuna condizione: tocca per aggiungerla", "No condition: tap to add one") else c, style = small, color = if (c.isEmpty()) warn else LocalPalette.current.constraint.color, maxLines = 3, overflow = TextOverflow.Ellipsis)
            } else if (n.constraints.any { it.enabled }) Text(tr("Solo se ", "Only if ") + describeAll(n.constraints, ops.names), style = small, color = LocalPalette.current.constraint.color, maxLines = 2, overflow = TextOverflow.Ellipsis)
            if (r.collapsed) Text((n.children.size + n.orElse.size).let { tr("$it blocchi nascosti", "$it hidden blocks") }, style = small, color = muted)
            if (!n.enabled) Text(tr("Disattivato", "Disabled"), style = small, color = muted)
            def?.needs?.firstOrNull { it in ops.missing }?.let { Text(tr("Manca: ", "Missing: ") + Needs.title(it), style = small, color = warn) }
        }
        if (isContainer(r.kind, n.type) && (r.collapsed || n.children.isNotEmpty() || n.orElse.isNotEmpty())) Act(if (r.collapsed) Icons.Outlined.UnfoldMore else Icons.Outlined.UnfoldLess, if (r.collapsed) tr("Espandi", "Expand") else tr("Comprimi", "Collapse"), tint = MaterialTheme.colorScheme.onSurfaceVariant) { ops.fold(n.id) }
        OverflowMenu(tr("Opzioni di $label", "Options for $label")) {
            buildList {
                if (r.kind == Kind.ACTION && def != null && n.type !in setOf("break", "continue", "stop")) add(MenuEntry(tr("Prova", "Test"), Icons.Outlined.PlayArrow) { ops.test(n) })
                add(MenuEntry(tr("Duplica", "Duplicate"), Icons.Outlined.ContentCopy) { Drafts.update { it.duplicate(n.id) } })
                add(MenuEntry(tr("Copia", "Copy"), Icons.Outlined.ContentPaste) { Drafts.clipboard.value = Placed(n, r.kind); ops.say(tr("Blocco copiato: puoi incollarlo anche in un'altra macro", "Block copied: you can also paste it in another macro")) })
                clip?.takeIf { it.kind == r.kind }?.let { c -> add(MenuEntry(tr("Incolla sotto", "Paste below"), Icons.Outlined.ContentPasteGo) { Drafts.update { it.insert(r.ref, r.index + 1, listOf(c.node.withFreshIds())) } }) }
                add(MenuEntry(up, Icons.Outlined.ArrowUpward) { step(false) }); add(MenuEntry(dn, Icons.Outlined.ArrowDownward) { step(true) })
                add(if (n.enabled) MenuEntry(tr("Disattiva", "Disable"), Icons.Outlined.VisibilityOff) { Drafts.update { it.editNode(n.id) { x -> x.copy(enabled = false) } } } else MenuEntry(tr("Attiva", "Enable"), Icons.Outlined.Visibility) { Drafts.update { it.editNode(n.id) { x -> x.copy(enabled = true) } } })
                add(MenuEntry(tr("Elimina", "Delete"), Icons.Outlined.Delete, danger = true) { delete() })
            }
        }
        // Il trascinamento è gestito da TreeColumn; per TalkBack ci sono le azioni «Sposta».
        Box(Modifier.size(48.dp).clearAndSetSemantics { }, Alignment.Center) { Icon(Icons.Outlined.DragIndicator, null, tint = MaterialTheme.colorScheme.outline) }
    }
}

@Composable private fun LazyItemScope.ElseLine(r: ElseRow) {
    val tone = LocalPalette.current.of(r.kind)
    Box(Modifier.animateItem().fillMaxWidth().wire(r.depth, tone.color.copy(alpha = .4f), false, true, node = false).padding(start = indent(r.depth) + 11.dp, top = 6.dp, bottom = 2.dp)) { Text(tr("Altrimenti", "Otherwise"), style = MaterialTheme.typography.titleSmall, color = tone.color) }
}

@Composable private fun LazyItemScope.EndLine(r: EndRow, ops: TreeOps, label: String) {
    val tone = LocalPalette.current.of(r.kind); val clip by Drafts.clipboard.collectAsStateWithLifecycle()
    Row(Modifier.animateItem().fillMaxWidth().wire(r.depth, tone.color.copy(alpha = .4f), r.index == 0, true).padding(start = indent(r.depth)), verticalAlignment = Alignment.CenterVertically) {
        Row(Modifier.weight(1f).heightIn(min = 52.dp).clip(MaterialTheme.shapes.medium).clickable(role = Role.Button) { ops.add(r.ref, r.index) }, verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.width(40.dp), Alignment.Center) { Box(Modifier.size(26.dp).background(MaterialTheme.colorScheme.surface, r.kind.shape).border(1.5.dp, tone.color, r.kind.shape), Alignment.Center) { Icon(Icons.Outlined.Add, null, Modifier.size(if (r.kind == Kind.CONSTRAINT) 14.dp else 18.dp), tint = tone.color) } }
            Text(label, Modifier.padding(start = 12.dp), style = MaterialTheme.typography.labelLarge, color = tone.color)
        }
        clip?.takeIf { it.kind == r.kind }?.let { c -> TextButton({ Drafts.update { it.insert(r.ref, r.index, listOf(c.node.withFreshIds())) } }) { Text(tr("Incolla", "Paste")) } }
    }
}

// ---- prova di una singola azione ----

private class TestRun(val node: Node, val label: String) { var job: Job? = null; var done by mutableStateOf(false); var errors by mutableStateOf<List<String>>(emptyList()); var steps by mutableStateOf<List<StepRec>>(emptyList()) }

@Composable fun rememberTester(): (Node) -> Unit {
    var ask by remember { mutableStateOf<Node?>(null) }; var run by remember { mutableStateOf<TestRun?>(null) }; val names = rememberNamer()
    fun start(n: Node) {
        val m = Drafts.current.value?.macro ?: return; val label = Registry.get(Kind.ACTION, n.type)?.label ?: n.type
        val r = TestRun(n, label); run = r
        val name = tr("Prova", "Test") + ": " + m.name.ifBlank { label }; val since = System.currentTimeMillis()
        // I vincoli del blocco si ignorano, altrimenti la prova potrebbe non fare nulla.
        val node = n.copy(enabled = true, constraints = if (n.type in CONDITIONAL) n.constraints else emptyList())
        r.job = Engine.bg.launch {
            // Con i dati veri dell'ultima esecuzione il blocco si prova senza aspettare che il trigger scatti di nuovo.
            val trace = RunTrace(m.copy(name = name), label, null, keep = false)
            try { Engine.runList(listOf(node), Runs.replay(m.copy(name = name), trace)) } catch (e: CancellationException) { throw e } catch (_: Exception) { /* fine anticipata: StopMacro, break, continue */ }
            r.steps = trace.rec().steps; r.errors = Store.log.value.filter { it.t >= since && it.level == "E" && it.macro == name }.map { it.msg }; r.done = true
        }
    }
    ask?.let { n -> Confirm(tr("Eseguire davvero l'azione?", "Really run this action?"), n.typed(Kind.ACTION).filter { it.kind == Kind.ACTION && it.node.type in SENSITIVE_ACTIONS }.joinToString("\n") { x -> Registry.get(Kind.ACTION, x.node.type)?.let { "${it.label}: ${it.summary(x.node, name = names)}" } ?: x.node.type } + "\n\n" + tr("La prova ha effetti reali: messaggi, chiamate e comandi partono subito.", "The test has real effects: messages, calls and commands are sent immediately."), tr("Esegui", "Run"), onDismiss = { ask = null }) { start(n) } }
    run?.let { r ->
        AlertDialog({ r.job?.cancel(); run = null }, title = { Text(r.label) }, text = {
            when {
                !r.done -> Row(verticalAlignment = Alignment.CenterVertically) { CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 3.dp); Spacer(Modifier.width(16.dp)); Text(tr("In esecuzione…", "Running…")) }
                r.errors.isEmpty() -> Column(Modifier.verticalScroll(rememberScrollState())) {
                    Text(if (Drafts.current.value?.macro?.let { Runs.lastTrigger(it.id) } != null) tr("Completata senza errori, con i dati dell'ultima esecuzione.", "Completed without errors, using data from the last run.") else tr("Completata senza errori. I testi che dipendono dal trigger restano vuoti o invariati finché la macro non è partita almeno una volta.", "Completed without errors. Text that depends on the trigger stays empty or unchanged until the macro has run at least once."))
                    r.steps.filter { it.output.isNotEmpty() }.take(10).forEach { x -> DataTable(x.label, x.output) { it } }
                }
                else -> Text(r.errors.joinToString("\n"), color = MaterialTheme.colorScheme.error)
            }
        }, confirmButton = { TextButton({ r.job?.cancel(); run = null }) { Text(if (r.done) tr("Chiudi", "Close") else tr("Interrompi", "Stop")) } })
    }
    return { n -> if (n.typed(Kind.ACTION).any { it.kind == Kind.ACTION && it.node.type in SENSITIVE_ACTIONS }) ask = n else start(n) }
}
