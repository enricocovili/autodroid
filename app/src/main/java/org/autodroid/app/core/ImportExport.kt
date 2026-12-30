package org.autodroid.app.core

import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.*

class ImportError(m: String) : Exception(m)

/** Nomi di campi e variabili che contengono credenziali: mascherati a schermo e mai esportati. */
fun isSecretKey(k: String): Boolean = k.lowercase().let { s -> listOf("pass", "pwd", "secret", "token", "apikey", "api_key", "credential").any { it in s } || s == "auth" || s == "pin" || s.startsWith("authoriz") }

/** Azioni da mostrare per intero prima di importare: inviano dati, costano denaro o eseguono codice. */
val SENSITIVE_ACTIONS = setOf("shell", "sms_send", "call", "http", "javascript", "email_smtp", "whatsapp", "telegram_bot", "ntfy_send", "mqtt_send", "udp", "intent_send", "file_op", "app_clear", "ai_ask", "ai_agent", "plugin_run", "translate", "transcribe")

/** In più, prima di importare: azioni che possono pubblicare dati, premere pulsanti al posto dell'utente o cambiare file e protezioni. */
private val IMPORT_ACTIONS = SENSITIVE_ACTIONS + setOf("location_share", "notif_reply", "notif_action", "open_url", "share_text", "click_text", "type_text", "tap", "long_press", "swipe", "file_read", "file_write", "setting_secure", "setting_system", "app_stop", "app_enable", "reboot", "call_answer", "email_compose", "photo_take", "video_record", "audio_record")
/** Trigger che permettono a chi ha creato il file di avviare la macro da lontano. */
private val REMOTE_TRIGGERS = setOf("ntfy", "mqtt")
/** Blocchi con testo libero, dove una credenziale può sfuggire ai controlli automatici. */
private val FREE_TEXT = setOf("shell", "javascript", "http")

class Exported(val json: String, /** Campi svuotati, da reinserire a mano. */ val redacted: List<String>, /** Blocchi con codice o indirizzi da ricontrollare prima di condividere. */ val review: List<String> = emptyList())
class SensitiveUse(val macro: String, val label: String, val detail: String)
class ImportPreview(
    val macros: List<Macro>, val needs: Set<Need>, val sensitive: List<SensitiveUse>,
    /** Blocchi non presenti in questa versione. */ val unknown: List<String>,
    /** Macro citate ma assenti sia dal file sia dal telefono. */ val missingMacros: List<String>,
    /** Variabili lette ma mai definite. */ val missingVars: List<String>,
    val newVars: Map<String, JsonElement>, val clashingVars: Map<String, JsonElement>,
    /** Con id nuovi, già citati dalle [macros]. */ val scenes: List<Scene> = emptyList(), val missingScenes: List<String> = emptyList(), /** Illeggibili, quindi scartate. */ val badScenes: Int = 0,
) {
    /** Le scene usate solo da macro escluse non si aggiungono; quelle che nessuna macro del file usa sì. */
    fun scenesWithout(skip: Set<String>): List<Scene> { val out = usedScenes(macros.filter { it.id in skip }, scenes) - usedScenes(macros.filter { it.id !in skip }, scenes).toSet(); return scenes - out.toSet() }
}

object ImportExport {
    const val MAX_CHARS = 8_000_000
    private const val MAX_DEPTH = 100
    private val idShape = Regex("[0-9a-f]{8}-[0-9a-f]{4}")
    private val varRef = Regex("""\{(?:l?v|size|strlen)=\s*([\p{L}_][\p{L}\p{N}_]*)""")
    private val onlyVar = Regex("""\s*\{l?v=[^{}]+\}\s*""")
    private val secretHeader = Regex("""(?i)(\b(?:authorization|proxy-authorization|cookie|x-api-key|x-auth-token|api-key)["']?\s*[:=]\s*["']?)(?!["']?\{l?v=)(?=[^\s"'])[^"'\r\n]+""")
    /** Servizi che mettono il segreto nel percorso: Slack, Discord, Telegram, IFTTT. */
    private val secretPath = Regex("""(?i)(hooks\.slack\.com/services/|discord(?:app)?\.com/api/webhooks/|api\.telegram\.org/bot|maker\.ifttt\.com/trigger/[^\s"']*?/key/)(?!\{)[^\s"']+""")
    private val secretQuery = Regex("""(?i)([?&](?:token|key|api_?key|access_token|auth|secret|password|pass)=)(?!\{)[^&\s"']+""")
    private val userInfo = Regex("""(?i)(\b[a-z][a-z0-9+.-]*://)[^/\s:@]+:[^/\s@]+@""")

    // ---- esportazione ----

    /** [scenes] sono già quelle da includere: vedi [usedScenes]. */
    fun export(macros: List<Macro>, variables: Map<String, JsonElement> = emptyMap(), scenes: List<Scene> = emptyList()): Exported {
        val gone = ArrayList<String>()
        fun clean(m: Macro, kind: Kind, n: Node): Node {
            val d = Registry.get(kind, n.type)
            val p = n.p.mapValues { (k, v) ->
                // Il topic ntfy vale come una password; il valore dato a una variabile «token» è un segreto anche se il campo si chiama «value».
                val hidden = n.type.startsWith("ntfy") && k == "topic" || k in setOf("value", "expr") && isSecretKey(n.p["var"].orEmpty())
                val r = if (d?.field(k)?.type == FT.PLUGIN) PluginRef.forExport(v) else if (hidden && !onlyVar.matches(v)) "" else if (isSecretKey(k) && d?.field(k)?.type.let { it == null || it == FT.TEXT || it == FT.MULTI } && !onlyVar.matches(v)) "" else redact(v)
                if (r != v) gone += "${m.name}: ${d?.label ?: n.type}, ${d?.field(k)?.label ?: k}"
                r
            }
            return n.copy(p = p, constraints = n.constraints.map { clean(m, Kind.CONSTRAINT, it) }, children = n.children.map { clean(m, childKind(kind, n.type), it) }, orElse = n.orElse.map { clean(m, kind, it) })
        }
        val out = macros.map { m ->
            m.copy(
                triggers = m.triggers.map { clean(m, Kind.TRIGGER, it) }, actions = m.actions.map { clean(m, Kind.ACTION, it) }, constraints = m.constraints.map { clean(m, Kind.CONSTRAINT, it) },
                locals = m.locals.mapValues { (k, v) -> if (isSecretKey(k)) JsonPrimitive("").also { gone += "${m.name}: $k" } else v },
            )
        }
        val vars = variables.filterKeys { k -> !isSecretKey(k).also { if (it) gone += k } }
        return Exported(AppJson.encodeToString(Bundle.serializer(), Bundle(macros = out, variables = vars, scenes = scenes.map { it.redacted(gone) })).let { s ->
            // encodeDefaults è spento: formato e versione vanno scritti comunque.
            val o = Json.parseToJsonElement(s).jsonObject
            AppJson.encodeToString(JsonObject.serializer(), JsonObject(mapOf("format" to JsonPrimitive("autodroid"), "version" to JsonPrimitive(1)) + o))
        }, gone, macros.flatMap { m -> m.typed().filter { it.kind == Kind.ACTION && it.node.type in FREE_TEXT }.map { "${m.name}: ${Registry.get(Kind.ACTION, it.node.type)?.label ?: it.node.type}" } }.distinct())
    }

    fun redact(v: String) = v.replace(secretPath) { it.groupValues[1] }.replace(secretHeader) { it.groupValues[1] }.replace(secretQuery) { it.groupValues[1] }.replace(userInfo) { it.groupValues[1] }

    // ---- importazione ----

    fun parse(text: String): Bundle {
        if (text.length > MAX_CHARS) throw ImportError(tr("Il file è troppo grande", "The file is too large"))
        val t = text.trim().removePrefix("\uFEFF")
        checkDepth(t)
        val root = try { Json.parseToJsonElement(t) } catch (e: Exception) { throw ImportError(tr("Il file non contiene JSON valido", "The file does not contain valid JSON")) }
        try {
            if (root is JsonArray) return Bundle(macros = AppJson.decodeFromJsonElement(ListSerializer(Macro.serializer()), root)).also { if (it.macros.isEmpty()) none() }
            val o = root as? JsonObject ?: none()
            if ("macros" in o) {
                val (scenes, bad) = decodeScenes(o["scenes"])
                val b = AppJson.decodeFromJsonElement(Bundle.serializer(), JsonObject(o - "scenes")).copy(scenes = scenes, badScenes = bad)
                if (b.format != "autodroid") throw ImportError(tr("Formato non riconosciuto: ${b.format}", "Unknown format: ${b.format}"))
                if (b.version > 1) throw ImportError(tr("File creato da una versione più recente dell'app", "File created by a newer version of the app"))
                if (b.macros.isEmpty() && b.variables.isEmpty() && b.scenes.isEmpty()) none()
                return b
            }
            if ("actions" in o || "triggers" in o) return Bundle(macros = listOf(AppJson.decodeFromJsonElement(Macro.serializer(), o)))
        } catch (e: ImportError) { throw e } catch (e: Exception) { throw ImportError(tr("Struttura del file non valida", "Invalid file structure") + ": " + (e.message?.lineSequence()?.first()?.take(160) ?: "")) }
        none()
    }
    private fun none(): Nothing = throw ImportError(tr("Il file non contiene macro", "The file contains no macros"))

    /** Un file ostile con migliaia di livelli farebbe esaurire lo stack. */
    private fun checkDepth(s: String) {
        var d = 0; var str = false; var i = 0
        while (i < s.length) {
            val c = s[i]
            if (str) { if (c == '\\') i++ else if (c == '"') str = false }
            else when (c) { '"' -> str = true; '{', '[' -> if (++d > MAX_DEPTH) throw ImportError(tr("Il file ha troppi livelli annidati", "The file is nested too deeply")); '}', ']' -> d-- }
            i++
        }
    }

    /** Copia le macro con id nuovi e aggiorna i riferimenti reciproci, per id o per nome. [scenes]: vecchio id o nome minuscolo → nuovo id. */
    fun remap(macros: List<Macro>, taken: Set<String> = emptySet(), scenes: Map<String, String> = emptyMap()): List<Macro> {
        val names = taken.mapTo(HashSet()) { it.lowercase() }
        val ids = HashMap<String, String>(); val byName = HashMap<String, String>()
        val fresh = macros.map { m ->
            val id = newId(); if (m.id.isNotBlank()) ids.putIfAbsent(m.id, id); if (m.name.isNotBlank()) byName.putIfAbsent(m.name.lowercase(), id)
            val base = m.name.ifBlank { tr("Macro importata", "Imported macro") }; var n = base; var k = 2
            while (!names.add(n.lowercase())) n = "$base (${k++})"
            m.copy(id = id, name = n)
        }
        return fresh.map { m ->
            val nodes = HashMap<String, String>()
            m.typed().forEach { if (it.node.id.isNotBlank()) nodes.putIfAbsent(it.node.id, newId()) }
            val seen = HashSet<String>()
            fun fix(kind: Kind, n: Node): Node {
                val d = Registry.get(kind, n.type)
                val p = n.p.mapValues { (k, v) ->
                    if (d?.field(k)?.type == FT.MACRO) v.split(",").joinToString(",") { s -> s.trim().let { ids[it] ?: byName[it.lowercase()] ?: it } }
                    else if (d?.field(k)?.type == FT.SCENE) v.trim().let { scenes[it] ?: scenes[it.lowercase()] ?: v }
                    else ids[v]?.takeIf { d == null || idShape.matches(v) } ?: v.replace(idShape) { x -> ids[x.value] ?: nodes[x.value] ?: x.value }.let { r -> if (r == v && d == null) nodes[v] ?: v else r }
                }
                return n.copy(
                    id = nodes[n.id]?.takeIf { seen.add(it) } ?: newId().also { seen.add(it) }, p = p, constraints = n.constraints.map { fix(Kind.CONSTRAINT, it) },
                    children = n.children.map { fix(childKind(kind, n.type), it) }, orElse = n.orElse.map { fix(kind, it) },
                )
            }
            m.copy(triggers = m.triggers.map { fix(Kind.TRIGGER, it) }, actions = m.actions.map { fix(Kind.ACTION, it) }, constraints = m.constraints.map { fix(Kind.CONSTRAINT, it) })
        }
    }

    fun prepare(b: Bundle, existing: List<Macro>, globals: Set<String>, haveScenes: List<Scene> = emptyList()): ImportPreview {
        val (scenes, sceneIds) = remapScenes(b.scenes, haveScenes.map { it.name })
        val macros = remap(b.macros, existing.mapTo(HashSet()) { it.name }, sceneIds).map { it.copy(enabled = false) }
        val sensitive = ArrayList<SensitiveUse>(); val unknown = LinkedHashSet<String>(); val lost = LinkedHashSet<String>()
        val read = LinkedHashSet<String>(); val written = HashSet<String>()
        for (m in macros) for (x in m.typed()) {
            val d = Registry.get(x.kind, x.node.type)
            if (d == null && !(x.kind == Kind.CONSTRAINT && x.node.type in LOGIC)) unknown += x.node.type
            if (x.kind == Kind.ACTION && x.node.type in IMPORT_ACTIONS || x.kind == Kind.TRIGGER && x.node.type in REMOTE_TRIGGERS)
                sensitive += SensitiveUse(m.name, d?.label ?: x.node.type, x.node.p.filter { !it.key.startsWith("_") && it.value.isNotBlank() }.entries.joinToString("\n") { "${d?.field(it.key)?.label ?: it.key}: ${if (d?.field(it.key)?.type == FT.PLUGIN) PluginRef.describe(it.value) else it.value}" })
            for ((k, v) in x.node.p) {
                varRef.findAll(v).forEach { if (it.groupValues[1] !in m.locals) read += it.groupValues[1] }
                when (d?.field(k)?.type) {
                    FT.VAR -> written += v.substringBefore('[').substringBefore('.').trim()
                    FT.MACRO -> v.split(",").map { it.trim() }.filter { it.isNotEmpty() && '{' !in it }.forEach { r -> if ((macros + existing).none { it.id == r || it.name.equals(r, true) }) lost += r }
                    else -> {}
                }
            }
        }
        for (s in scenes) for (i in s.flat()) {
            if (i.kind == null) unknown += i.type
            // Una pagina web parte appena la scena si apre, e l'indirizzo può contenere dati del telefono.
            if (i.type == "web") sensitive += SensitiveUse(s.name, i.kind?.label ?: i.type, i.raw("url") + if (i.on("js")) "\nJavaScript" else "")
            for ((k, v) in i.p) { varRef.findAll(v).map { it.groupValues[1] }.filter { n -> macros.none { n in it.locals } }.forEach { read += it }; if (k == "var") written += v.substringBefore('[').substringBefore('.').trim() }
        }
        val (clash, new) = b.variables.entries.partition { it.key in globals }
        return ImportPreview(macros, macros.flatMapTo(LinkedHashSet()) { it.needs(false) }, sensitive, unknown.toList(), lost.toList(),
            (read - globals - b.variables.keys - written).toList(), new.associate { it.key to it.value }, clash.associate { it.key to it.value },
            scenes, missingScenes(macros, scenes + haveScenes), b.badScenes)
    }
}
