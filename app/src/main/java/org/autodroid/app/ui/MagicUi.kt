package org.autodroid.app.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.*
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.serialization.json.*
import org.autodroid.app.core.*

/** Testi magici di sistema: segnaposto senza graffe, etichetta italiana, etichetta inglese. Collegato all'avvio dell'app. */
@Volatile var systemMagicCatalog: () -> List<Triple<String, String, String>> = { emptyList() }

class MagicItem(val token: String, val label: String)
class MagicGroup(val title: String, val items: List<MagicItem>)

private val iterators get() = listOf(MagicItem("loop_iteration", tr("Numero del giro, da 1", "Loop count, from 1")))
private val foreachItems get() = listOf(MagicItem("iterator_value", tr("Elemento corrente", "Current item")), MagicItem("iterator_array_index", tr("Posizione, da 0", "Position, from 0")), MagicItem("iterator_dictionary_key", tr("Chiave dell'elemento", "Item key")))

/** Trigger che possono aver dato origine alla macro, compresi quelli attesi con `wait_trigger`. */
fun Macro.givenTokens(): Set<String> = typed().filter { it.kind == Kind.TRIGGER }.flatMap { Registry.get(Kind.TRIGGER, it.node.type)?.gives.orEmpty() }.map { it.substringBefore('|').substringBefore('*') }.toSet()

fun magicGroups(m: Macro, nodeId: String, globals: Map<String, JsonElement>): List<MagicGroup> = buildList {
    val spot = m.locate(nodeId)
    if (spot?.kind != Kind.TRIGGER) m.typed().filter { it.kind == Kind.TRIGGER }.mapNotNull { Registry.get(Kind.TRIGGER, it.node.type) }.distinctBy { it.type }.filter { it.gives.isNotEmpty() }.forEach { d ->
        add(MagicGroup(tr("Dal trigger «${d.label}»", "From trigger “${d.label}”"), d.gives.map { g -> g.split("|").let { p -> MagicItem(p[0].replace("*", tr("nome", "name")), if (p.size > 1) tr(p[1], p.getOrElse(2) { p[1] }) else if (p[0].endsWith("*")) tr("Parametro ricevuto: sostituisci «nome»", "Received parameter: replace “name”") else "") } }))
    }
    val up = spot?.ancestors.orEmpty().filter { it.type in LOOPS }
    if (up.isNotEmpty()) add(MagicGroup(tr("Ciclo", "Loop"), (if (up.any { it.type == "foreach" }) foreachItems else emptyList()) + iterators))
    if (spot?.ancestors.orEmpty().any { it.type == "ai_agent" }) add(MagicGroup(tr("Lo decide l'agente", "Decided by the agent"), listOf(MagicItem(tr("ai=nome: che cosa scrivere", "ai=name: what to write"), tr("Un valore scelto dall'AI: cambia nome e descrizione", "A value chosen by the AI: change name and description")))))
    m.typed().filter { it.kind == Kind.ACTION && it.node.type == "ai_ask" && it.node.id != nodeId && it.node.p["var"].orEmpty().isNotBlank() }.forEach { p ->
        val v = p.node.p["var"]!!.trim(); val f = AiSpec.parse(p.node.p["out"].orEmpty()); if (f.isNotEmpty()) add(MagicGroup(tr("Dall'AI, in «$v»", "From the AI, in “$v”"), f.map { MagicItem("v=$v[${it.name}]", it.desc.ifEmpty { it.name }.take(80)) }))
    }
    fun vars(v: Map<String, JsonElement>) = v.entries.sortedBy { it.key.lowercase() }.flatMap { (k, x) ->
        listOf(MagicItem("v=$k", x.toValue().show().replace('\n', ' ').take(60))) + ((x as? JsonObject)?.entries.orEmpty().take(30).map { (s, y) -> MagicItem("v=$k[$s]", y.toValue().show().replace('\n', ' ').take(60)) })
    }
    if (m.locals.isNotEmpty()) add(MagicGroup(tr("Variabili di questa macro", "Variables in this macro"), vars(m.locals)))
    if (globals.isNotEmpty()) add(MagicGroup(tr("Variabili globali", "Global variables"), vars(globals)))
    add(MagicGroup(tr("Data, calcoli e macro", "Date, calculations and macro"), listOf(
        MagicItem("date=HH:mm", tr("Ora attuale", "Current time")), MagicItem("date=dd/MM/yyyy", tr("Data di oggi", "Today's date")), MagicItem("date=EEEE", tr("Giorno della settimana", "Day of the week")),
        MagicItem("eval=1+1", tr("Risultato di un calcolo", "Result of a calculation")), MagicItem("macro_name", tr("Nome di questa macro", "Name of this macro")), MagicItem("trigger_that_fired", tr("Trigger che ha avviato la macro", "Trigger that started the macro")),
    )))
    systemMagicCatalog().takeIf { it.isNotEmpty() }?.let { l -> add(MagicGroup(tr("Telefono", "Phone"), l.map { MagicItem(it.first.removeSurrounding("{", "}"), tr(it.second, it.third)) })) }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable fun MagicSheet(groups: List<MagicGroup>, close: () -> Unit, pick: (String) -> Unit) {
    var q by rememberSaveable { mutableStateOf("") }
    ModalBottomSheet(close, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true), containerColor = MaterialTheme.colorScheme.surface) {
        Column(Modifier.fillMaxHeight(.88f).imePadding()) {
            Text(tr("Inserisci un valore", "Insert a value"), Modifier.padding(horizontal = 20.dp), style = MaterialTheme.typography.titleLarge)
            Text(tr("Al suo posto comparirà il contenuto reale quando la macro viene eseguita.", "It is replaced by the real content when the macro runs."), Modifier.padding(horizontal = 20.dp, vertical = 4.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
            SearchBox(q, tr("Cerca un valore", "Search values"), Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) { q = it }
            val shown = remember(q, groups) { val w = q.lowercase().split(" ").filter { it.isNotBlank() }; groups.mapNotNull { g -> g.items.filter { i -> w.all { it in i.token.lowercase() || it in i.label.lowercase() || it in g.title.lowercase() } }.takeIf { it.isNotEmpty() }?.let { MagicGroup(g.title, it) } } }
            LazyColumn(Modifier.weight(1f), contentPadding = PaddingValues(bottom = 24.dp)) {
                if (shown.isEmpty()) item { Text(tr("Nessun valore corrisponde a «$q»", "No value matches “$q”"), Modifier.padding(20.dp), color = MaterialTheme.colorScheme.onSurfaceVariant) }
                shown.forEachIndexed { gi, g ->
                    item(key = "g$gi") { Text(g.title, Modifier.padding(start = 20.dp, end = 20.dp, top = 16.dp, bottom = 4.dp).semantics { heading() }, style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary) }
                    items(g.items.size, key = { "$gi:$it:${g.items[it].token}" }) { i ->
                        val x = g.items[i]
                        Column(Modifier.fillMaxWidth().clickable { pick("{${x.token}}") }.heightIn(min = 48.dp).padding(horizontal = 20.dp, vertical = 7.dp), verticalArrangement = Arrangement.Center) {
                            Text(x.label.ifEmpty { x.token }, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text("{${x.token}}", style = MaterialTheme.typography.bodySmall, fontFamily = Mono, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
            }
        }
    }
}
