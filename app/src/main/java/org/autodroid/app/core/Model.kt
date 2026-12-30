package org.autodroid.app.core

import java.util.UUID
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
import kotlinx.serialization.json.*

fun newId(): String = UUID.randomUUID().toString().take(13)

/** Un blocco configurato: trigger, azione o vincolo. Il significato dipende da [type]. */
@Serializable
data class Node(
    val type: String,
    val p: Map<String, String> = emptyMap(),
    val id: String = newId(),
    val enabled: Boolean = true,
    /** Vincoli del singolo blocco; per if/while/attendi sono la condizione. */
    val constraints: List<Node> = emptyList(),
    val children: List<Node> = emptyList(),
    val orElse: List<Node> = emptyList(),
) {
    fun withFreshIds(): Node = copy(
        id = newId(),
        constraints = constraints.map { it.withFreshIds() },
        children = children.map { it.withFreshIds() },
        orElse = orElse.map { it.withFreshIds() },
    )
}

/** Cosa fare se la macro riparte mentre è già in esecuzione. */
@Serializable enum class RunMode { PARALLEL, SKIP, RESTART, QUEUE }

@Serializable
data class Macro(
    val id: String = newId(),
    val name: String = "",
    val category: String = "",
    val description: String = "",
    val enabled: Boolean = true,
    val mode: RunMode = RunMode.PARALLEL,
    val triggers: List<Node> = emptyList(),
    val actions: List<Node> = emptyList(),
    val constraints: List<Node> = emptyList(),
    val locals: Map<String, JsonElement> = emptyMap(),
) {
    fun allNodes(): Sequence<Node> = (triggers + actions + constraints).asSequence().flatMap { it.walk() }
}

fun Node.walk(): Sequence<Node> = sequence {
    yield(this@walk)
    (constraints + children + orElse).forEach { yieldAll(it.walk()) }
}

@Serializable
data class Bundle(val format: String = "autodroid", val version: Int = 1, val macros: List<Macro>, val variables: Map<String, JsonElement> = emptyMap(), val scenes: List<Scene> = emptyList(),
    /** Scene del file che non è stato possibile leggere. */ @Transient val badScenes: Int = 0)

/** Evento emesso da una sorgente; [vars] diventa testo magico nella macro. */
data class Event(val type: String, val vars: Map<String, String> = emptyMap()) {
    operator fun get(k: String) = vars[k] ?: ""
    fun num(k: String) = vars[k]?.toDoubleOrNull() ?: Double.NaN
}

val AppJson = Json { ignoreUnknownKeys = true; encodeDefaults = false; prettyPrint = true; isLenient = true }

// ---- valori delle variabili: String, Double, Boolean, List, Map ----

fun JsonElement.toValue(): Any? = when (this) {
    JsonNull -> null
    is JsonPrimitive -> if (isString) content else booleanOrNull ?: doubleOrNull ?: content
    is JsonArray -> map { it.toValue() }
    is JsonObject -> mapValues { it.value.toValue() }
}

fun Any?.toJson(): JsonElement = when (this) {
    null -> JsonNull
    is JsonElement -> this
    is Boolean -> JsonPrimitive(this)
    is Double -> if (isNaN() || isInfinite()) JsonPrimitive(toString()) else if (this % 1.0 == 0.0 && kotlin.math.abs(this) < 1e15) JsonPrimitive(toLong()) else JsonPrimitive(this)
    is Number -> JsonPrimitive(this)
    is Map<*, *> -> JsonObject(entries.associate { it.key.toString() to it.value.toJson() })
    is Iterable<*> -> JsonArray(map { it.toJson() })
    else -> JsonPrimitive(toString())
}

fun Any?.show(): String = when (this) {
    null -> ""
    is String -> this
    is Double, is Map<*, *>, is Iterable<*> -> toJson().let { if (it is JsonPrimitive) it.content else it.toString() }
    else -> toString()
}

/** Interpreta un testo digitato: numero, booleano, JSON oppure stringa. È un numero solo se riscriverlo dà lo stesso testo: codici come «0123», «1.10» o «12E4» restano intatti. */
fun parseValue(s: String): Any? {
    val t = s.trim()
    return t.toDoubleOrNull()?.takeIf { it.isFinite() && it.show() == t }
        ?: when {
            t == "true" -> true
            t == "false" -> false
            (t.startsWith("{") && t.endsWith("}")) || (t.startsWith("[") && t.endsWith("]")) ->
                runCatching { Json.parseToJsonElement(t).toValue() }.getOrDefault(s)
            else -> s
        }
}

/** Passi di un percorso; tra quadre il punto fa parte della chiave: `[com.app].x` → «com.app», «x». */
private val STEP = Regex("""\[([^\[\]]+)]|[^.\[\]]+""")
private fun segments(path: String) = STEP.findAll(path).map { m -> m.groupValues[1].ifEmpty { m.value }.trim().trim('"', '\'') }.toList()

/** Percorso tipo `a.b[0].c` dentro una struttura. */
fun Any?.path(path: String): Any? {
    var cur = this
    segments(path).forEach { k ->
        cur = when (val c = cur) {
            is Map<*, *> -> c[k]
            is List<*> -> k.toIntOrNull()?.let { c.getOrNull(it) }
            else -> null
        }
    }
    return cur
}

/** Ritorna una copia della struttura con [value] scritto in [path] (null = rimuovi). */
fun Any?.withPath(path: String, value: Any?): Any? {
    fun set(cur: Any?, keys: List<String>): Any? {
        if (keys.isEmpty()) return value
        val k = keys[0]
        if (cur is List<*>) {
            val i = k.toIntOrNull() ?: cur.size
            val l = cur.toMutableList()
            val nv = set(l.getOrNull(i), keys.drop(1))
            if (nv == null && keys.size == 1) { if (i in l.indices) l.removeAt(i) } else if (i in l.indices) l[i] = nv else l.add(nv)
            return l
        }
        val m = LinkedHashMap<String, Any?>()
        (cur as? Map<*, *>)?.forEach { (a, b) -> m[a.toString()] = b }
        val nv = set(m[k], keys.drop(1))
        if (nv == null && keys.size == 1) m.remove(k) else m[k] = nv
        return m
    }
    return set(this, segments(path))
}
