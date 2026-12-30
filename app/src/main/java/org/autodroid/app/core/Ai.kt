package org.autodroid.app.core

import java.time.*
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlinx.serialization.json.*

class AiError(m: String) : Exception(m)

/** Un dato che l'AI deve restituire. In una macro si salva come riga «nome|tipo|descrizione». */
data class AiField(val name: String, val type: String = "text", val desc: String = "") {
    val valid get() = AiSpec.NAME.matches(name)
    /** Valori ammessi per il tipo «choice», scritti nella descrizione separati da virgole. */
    val choices get() = desc.split(",").map { it.trim() }.filter { it.isNotEmpty() }.distinct()
}

/** Descrizione dei dati richiesti all'AI: dal testo salvato allo schema JSON, e controllo della risposta. */
object AiSpec {
    /** I servizi AI accettano solo questi caratteri nei nomi dei campi. */
    val NAME = Regex("[A-Za-z_][A-Za-z0-9_]{0,63}")
    val types get() = listOf("text" to tr("Testo", "Text"), "number" to tr("Numero", "Number"), "bool" to tr("Sì o no", "Yes or no"), "datetime" to tr("Data e ora", "Date and time"), "choice" to tr("Scelta tra valori", "One of several values"), "list" to tr("Elenco di testi", "List of texts"))

    fun parse(s: String): List<AiField> = s.lines().filter { it.isNotBlank() }.map { l -> l.split("|", limit = 3).let { AiField(it[0].trim(), it.getOrElse(1) { "text" }.trim().ifEmpty { "text" }, it.getOrElse(2) { "" }.trim()) } }
    fun format(l: List<AiField>) = l.joinToString("\n") { f -> listOf(f.name, f.type, f.desc).joinToString("|") { it.replace(Regex("[\\r\\n]+"), " ") } }

    fun check(l: List<AiField>) {
        l.firstOrNull { !it.valid }?.let { throw AiError(tr("Nome non valido per un dato da ottenere", "Invalid name for an output field") + ": «${it.name}». " + tr("Usa lettere senza accenti, numeri e _", "Use unaccented letters, digits and _")) }
        l.groupBy { it.name }.values.firstOrNull { it.size > 1 }?.let { throw AiError(tr("Dato ripetuto", "Duplicate output field") + ": ${it[0].name}") }
        l.firstOrNull { it.type == "choice" && it.choices.isEmpty() }?.let { throw AiError("${it.name}: " + tr("scrivi i valori ammessi separati da virgole", "write the allowed values separated by commas")) }
    }

    private fun arr(vararg s: String) = JsonArray(s.map { JsonPrimitive(it) })
    /** Tutti i campi sono obbligatori, ma possono valere null: così un dato assente non viene inventato. */
    fun schema(l: List<AiField>): JsonObject = buildJsonObject {
        put("type", "object")
        putJsonObject("properties") {
            for (f in l) putJsonObject(f.name) {
                when (f.type) {
                    "bool" -> put("type", "boolean")
                    "number" -> put("type", arr("number", "null"))
                    "list" -> { put("type", "array"); putJsonObject("items") { put("type", "string") } }
                    "choice" -> putJsonArray("anyOf") { addJsonObject { put("type", "string"); put("enum", arr(*f.choices.toTypedArray())) }; addJsonObject { put("type", "null") } }
                    else -> put("type", arr("string", "null"))
                }
                val d = when (f.type) { "datetime" -> (f.desc + " Local time, format: yyyy-MM-dd HH:mm. If the day is known but no exact time is given, return only the day: yyyy-MM-dd. null only if the day is unknown.").trim(); "choice" -> ""; else -> f.desc }
                if (d.isNotEmpty()) put("description", d)
            }
        }
        put("required", arr(*l.map { it.name }.toTypedArray())); put("additionalProperties", false)
    }

    /** Controlla la risposta: mai fidarsi che il servizio abbia rispettato lo schema. */
    fun read(l: List<AiField>, text: String): Map<String, Any?> {
        val body = text.trim().removePrefix("```json").removePrefix("```").removeSuffix("```").trim()
        val o = runCatching { Json.parseToJsonElement(body) as JsonObject }.getOrNull() ?: throw AiError(tr("L'AI non ha restituito dati leggibili", "The AI did not return readable data"))
        fun bad(f: AiField): Nothing = throw AiError(tr("L'AI ha restituito un valore non valido per", "The AI returned an invalid value for") + " «${f.name}»")
        return l.associate { f ->
            val v = o[f.name]; val p = v as? JsonPrimitive
            f.name to when {
                f.type == "list" -> (v as? JsonArray)?.map { (it as? JsonPrimitive)?.contentOrNull ?: bad(f) } ?: if (v == null || v is JsonNull) emptyList<String>() else bad(f)
                f.type == "bool" -> p?.booleanOrNull ?: bad(f)
                v == null || v is JsonNull -> null
                p == null -> bad(f)
                f.type == "number" -> p.doubleOrNull ?: bad(f)
                f.type == "datetime" -> if (p.content.isBlank()) null else dateTime(p.content) ?: bad(f)
                f.type == "choice" -> p.content.takeIf { it in f.choices } ?: bad(f)
                else -> p.content
            }
        }
    }
    private val DT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")
    private fun dateTime(s: String): String? {
        val t = s.trim().replace('T', ' ')
        if (Regex("""\d{4}-\d{2}-\d{2}""").matches(t)) return runCatching { LocalDate.parse(t).atStartOfDay().format(DT) }.getOrNull()
        val m = Regex("""(\d{4}-\d{2}-\d{2} \d{2}:\d{2})(?::\d{2}(?:\.\d+)?)?""").matchEntire(t) ?: return null
        // LocalDateTime con uuuu/STRICT non serve: LocalDate.parse rifiuta già il 31 febbraio.
        return runCatching { LocalDate.parse(m.groupValues[1].take(10)).atTime(LocalTime.parse(m.groupValues[1].drop(11))).format(DT) }.getOrNull()
    }

    /** I modelli sbagliano facilmente «venerdì prossimo»: si dà loro il calendario dei giorni seguenti. */
    fun clock(now: ZonedDateTime = ZonedDateTime.now()): String {
        val day = DateTimeFormatter.ofPattern("EEEE yyyy-MM-dd", Locale.ENGLISH)
        return "Now: ${now.format(day)} ${now.format(DateTimeFormatter.ofPattern("HH:mm"))} (${now.zone.id}).\nNext days: " + (1L..14L).joinToString(", ") { now.plusDays(it).format(day) } + "."
    }

    // ---- strumenti dell'agente ----

    /** {ai=nome: descrizione}: un valore che decide l'AI quando usa lo strumento. Tutto il resto lo fissa l'utente. */
    private val SLOT = Regex("""\{ai=([^{}:]*)(?::([^{}]*))?\}""")
    fun slots(n: Node): List<AiField> = n.walk().filter { it.enabled }.flatMap { it.p.values }.flatMap { v -> SLOT.findAll(v) }.map { AiField(it.groupValues[1].trim(), "text", it.groupValues[2].trim()) }
        .groupBy { it.name }.map { (_, l) -> l.maxBy { it.desc.length } }
    fun toolName(i: Int, type: String) = "t${i + 1}_" + type.filter { it.isLetterOrDigit() || it == '_' }.take(50)
}

/** Cosa accetta un servizio AI: le due forme supportate condividono schema dei dati e strumenti. */
class AiTool(val name: String, val desc: String, val schema: JsonObject, /** Falso quando i parametri facoltativi sono tanti: allora i valori si controllano qui, non nel servizio. */ val strict: Boolean = true)
