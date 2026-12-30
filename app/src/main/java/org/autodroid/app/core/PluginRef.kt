package org.autodroid.app.core

import java.util.Base64
import kotlinx.serialization.json.*

class PluginDataError(m: String) : Exception(m)

/**
 * Configurazione di un plugin Tasker/Locale, salvata come JSON in un campo [FT.PLUGIN].
 * [bundle] contiene i valori scelti nella schermata del plugin; null = ancora da configurare (per esempio dopo un'importazione), diverso da vuoto.
 */
data class PluginRef(
    val pkg: String, /** Classe della schermata di configurazione: identifica il plugin anche nelle richieste REQUEST_QUERY. */ val activity: String,
    /** setting, condition oppure event. */ val kind: String, val name: String = "", val blurb: String = "",
    /** Attesa chiesta dal plugin, in millisecondi; 0 = non indicata. */ val timeout: Int = 0,
    /** Nomi dei valori che il plugin dichiara di restituire, senza «%». */ val gives: List<String> = emptyList(),
    val bundle: Map<String, Any?>? = null,
) {
    val title get() = name.ifBlank { activity.substringAfterLast('.') }
    val isEvent get() = kind == EVENT

    /** @throws PluginDataError se la configurazione contiene dati che non si possono salvare senza perdite. */
    fun encode(): String {
        val s = JsonObject(buildMap {
            put("pkg", JsonPrimitive(pkg)); put("activity", JsonPrimitive(activity)); put("kind", JsonPrimitive(kind))
            if (name.isNotEmpty()) put("name", JsonPrimitive(name)); if (blurb.isNotEmpty()) put("blurb", JsonPrimitive(blurb)); if (timeout > 0) put("timeout", JsonPrimitive(timeout))
            if (gives.isNotEmpty()) put("gives", JsonArray(gives.map(::JsonPrimitive))); bundle?.let { put("bundle", PluginData.encode(it)) }
        }).toString()
        if (s.length > MAX_CHARS) throw PluginDataError(tr("La configurazione del plugin è troppo grande", "The plugin configuration is too large"))
        return s
    }

    companion object {
        const val SETTING = "setting"; const val CONDITION = "condition"; const val EVENT = "event"
        /** Il protocollo Locale chiede ai plugin di restare sotto i 25 kB: qui c'è margine per quelli che lo superano. */
        const val MAX_CHARS = 200_000

        /** Null se il campo è vuoto. @throws PluginDataError se il testo non è una configurazione valida. */
        fun parse(v: String): PluginRef? {
            if (v.isBlank()) return null
            if (v.length > MAX_CHARS) bad()
            val o = try { Json.parseToJsonElement(v) } catch (e: Exception) { bad() } as? JsonObject ?: bad()
            fun s(k: String): String? = (o[k] ?: return null).let { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content ?: bad() }
            val pkg = s("pkg").orEmpty(); val act = s("activity").orEmpty(); val kind = s("kind").orEmpty()
            if (pkg.isBlank() || act.isBlank() || kind !in setOf(SETTING, CONDITION, EVENT)) bad()
            return PluginRef(pkg, act, kind, s("name").orEmpty(), s("blurb").orEmpty(), (o["timeout"] as? JsonPrimitive)?.intOrNull?.coerceAtLeast(0) ?: 0,
                (o["gives"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.contentOrNull }, o["bundle"]?.let { PluginData.decode(it as? JsonObject ?: bad()) })
        }
        private fun bad(): Nothing = throw PluginDataError(tr("Configurazione del plugin non valida: sceglilo di nuovo", "Invalid plugin configuration: choose the plugin again"))
        fun orNull(v: String): PluginRef? = try { parse(v) } catch (e: PluginDataError) { null }

        fun label(v: String): String {
            if (v.isBlank()) return ""
            val r = orNull(v) ?: return tr("configurazione non valida", "invalid configuration")
            return r.title + if (r.bundle == null) " (" + tr("da configurare", "to be configured") + ")" else if (r.blurb.isBlank()) "" else ": ${r.blurb}"
        }

        /** I valori scelti nel plugin possono contenere password in qualunque campo, e la descrizione spesso li ripete: si esporta solo quale plugin usare. */
        fun forExport(v: String): String = try { parse(v)?.copy(bundle = null, blurb = "")?.encode().orEmpty() } catch (e: PluginDataError) { "" }

        /** Tutto ciò che il file farebbe eseguire, per chi importa: la descrizione da sola potrebbe mentire. */
        fun describe(v: String): String {
            val r = orNull(v) ?: return v
            fun lines(m: Map<String, Any?>, pad: String): List<String> = m.flatMap { (k, x) -> @Suppress("UNCHECKED_CAST") if (x is Map<*, *>) listOf("$pad$k:") + lines(x as Map<String, Any?>, "$pad  ") else listOf("$pad$k = ${PluginData.show(x)}") }
            return (listOf("${r.title} (${r.pkg})", r.activity) + listOf(r.blurb).filter { it.isNotBlank() } + (r.bundle?.let { lines(it, "  ") } ?: listOf(tr("da configurare", "to be configured")))).joinToString("\n")
        }
    }
}

/**
 * Valori di un Bundle come JSON con il tipo scritto accanto, `{"chiave":{"t":"int","v":3}}`: un plugin che chiede un intero e trova un testo userebbe il valore predefinito senza dirlo.
 * I Bundle annidati diventano Map; tutto ciò che non è in elenco viene rifiutato, mai scartato in silenzio.
 */
object PluginData {
    private const val MAX_DEPTH = 10
    private fun num(n: Number) = JsonPrimitive(n)
    /** JSON non ha NaN e infinito: si scrivono come testo. */
    private fun real(n: Number) = if (n.toDouble().isFinite()) JsonPrimitive(n) else JsonPrimitive(n.toString())
    private fun str(s: Any?): JsonElement = if (s == null) JsonNull else JsonPrimitive(s as String)

    fun encode(m: Map<String, Any?>, depth: Int = 0): JsonObject {
        if (depth > MAX_DEPTH) throw PluginDataError(tr("La configurazione del plugin ha troppi livelli annidati", "The plugin configuration is nested too deeply"))
        return JsonObject(m.mapValues { (k, v) -> val (t, x) = one(k, v, depth); JsonObject(if (x == null) mapOf("t" to JsonPrimitive(t)) else mapOf("t" to JsonPrimitive(t), "v" to x)) })
    }
    private fun one(k: String, v: Any?, depth: Int): Pair<String, JsonElement?> = when (v) {
        null -> "null" to null
        is String -> "string" to JsonPrimitive(v); is Boolean -> "boolean" to JsonPrimitive(v); is Char -> "char" to JsonPrimitive(v.toString())
        is Int -> "int" to num(v); is Long -> "long" to num(v); is Short -> "short" to num(v); is Byte -> "byte" to num(v)
        is Double -> "double" to real(v); is Float -> "float" to real(v)
        is IntArray -> "int[]" to JsonArray(v.map(::num)); is LongArray -> "long[]" to JsonArray(v.map(::num)); is ShortArray -> "short[]" to JsonArray(v.map(::num)); is BooleanArray -> "boolean[]" to JsonArray(v.map(::JsonPrimitive))
        is DoubleArray -> "double[]" to JsonArray(v.map { real(it) }); is FloatArray -> "float[]" to JsonArray(v.map { real(it) })
        is ByteArray -> "byte[]" to JsonPrimitive(Base64.getEncoder().encodeToString(v)); is CharArray -> "char[]" to JsonPrimitive(String(v))
        is Array<*> -> if (v.javaClass.componentType == String::class.java) "string[]" to JsonArray(v.map(::str)) else refuse(k, v)
        is List<*> -> if (v.all { it == null || it is String }) "strings" to JsonArray(v.map(::str)) else if (v.all { it == null || it is Int }) "ints" to JsonArray(v.map { if (it == null) JsonNull else num(it as Int) }) else refuse(k, v)
        is Map<*, *> -> { if (v.keys.any { it !is String }) refuse(k, v); @Suppress("UNCHECKED_CAST") ("bundle" to encode(v as Map<String, Any?>, depth + 1)) }
        else -> refuse(k, v)
    }
    fun refuse(k: String, v: Any): Nothing = throw PluginDataError(tr("Questo plugin salva dati che AutoDroid non può conservare (campo «$k», tipo ${v.javaClass.simpleName})", "This plugin stores data AutoDroid cannot keep (field “$k”, type ${v.javaClass.simpleName})"))

    fun decode(o: JsonObject, depth: Int = 0): Map<String, Any?> { if (depth > MAX_DEPTH) bad(""); return o.mapValues { (k, e) -> try { value(e as JsonObject, depth) } catch (x: PluginDataError) { throw x } catch (x: Exception) { bad(k) } } }
    private fun bad(k: String): Nothing = throw PluginDataError(tr("Configurazione del plugin non valida: sceglilo di nuovo", "Invalid plugin configuration: choose the plugin again") + if (k.isEmpty()) "" else " («${k.take(60)}»)")

    /** Ogni conversione fallita solleva un'eccezione: un valore rovinato non deve diventare zero o vuoto. */
    private fun value(o: JsonObject, depth: Int): Any? {
        val t = o.getValue("t").jsonPrimitive.content; if (t == "null") return null
        val v = o.getValue("v")
        fun text(e: JsonElement) = e.jsonPrimitive.also { require(it.isString) }.content
        fun optional(e: JsonElement) = if (e is JsonNull) null else text(e)
        fun raw(e: JsonElement) = e.jsonPrimitive.also { require(it !is JsonNull) }.content
        fun <T> all(f: (JsonElement) -> T) = v.jsonArray.map(f)
        return when (t) {
            "string" -> text(v); "boolean" -> raw(v).toBooleanStrict(); "char" -> text(v).single()
            "int" -> raw(v).toInt(); "long" -> raw(v).toLong(); "short" -> raw(v).toShort(); "byte" -> raw(v).toByte(); "double" -> raw(v).toDouble(); "float" -> raw(v).toFloat()
            "int[]" -> all { raw(it).toInt() }.toIntArray(); "long[]" -> all { raw(it).toLong() }.toLongArray(); "short[]" -> all { raw(it).toShort() }.toShortArray(); "boolean[]" -> all { raw(it).toBooleanStrict() }.toBooleanArray()
            "double[]" -> all { raw(it).toDouble() }.toDoubleArray(); "float[]" -> all { raw(it).toFloat() }.toFloatArray()
            "byte[]" -> Base64.getDecoder().decode(text(v)); "char[]" -> text(v).toCharArray(); "string[]" -> all(::optional).toTypedArray()
            "strings" -> ArrayList(all(::optional)); "ints" -> ArrayList(all { if (it is JsonNull) null else raw(it).toInt() })
            "bundle" -> decode(v.jsonObject, depth + 1)
            else -> throw IllegalArgumentException(t)
        }
    }

    fun show(v: Any?): String = when (v) { null -> "null"; is ByteArray -> "${v.size} byte"; is String -> v; is Map<*, *> -> encode(@Suppress("UNCHECKED_CAST") (v as Map<String, Any?>)).toString(); else -> one("", v, 0).second.toString() }
}
