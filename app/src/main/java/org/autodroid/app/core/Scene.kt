package org.autodroid.app.core

import kotlin.math.roundToLong
import kotlinx.coroutines.flow.*
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*

/** Finestra della scena. Misure in percentuale dello schermo, margine in dp. */
@Serializable
data class SceneLayout(
    val full: Boolean = false,
    val width: Int = 85,
    /** 0 = quanto serve al contenuto. */ val height: Int = 0,
    /** left, center, right. */ val h: String = "center",
    /** top, center, bottom. */ val v: String = "center",
    val margin: Int = 16,
    /** Vuoto = colore del tema. */ val bg: String = "",
    val opacity: Int = 100,
    /** Un tocco fuori la chiude. */ val outside: Boolean = true,
    /** I tocchi fuori non raggiungono l'app sottostante. */ val block: Boolean = true,
)

/** Un elemento della scena; il significato di [p] dipende da [type]. [name] lo identifica nei trigger e nei valori salvati. */
@Serializable
data class SceneItem(val type: String, val name: String = "", val p: Map<String, String> = emptyMap(), val id: String = newId(), /** Solo per le righe. */ val children: List<SceneItem> = emptyList()) {
    val kind get() = SCENE_KINDS.firstOrNull { it.type == type }
    fun raw(k: String) = p[k] ?: kind?.fields?.firstOrNull { it.key == k }?.def ?: ""
    fun on(k: String) = raw(k) == "true"
    val control get() = type in SCENE_CONTROLS
    /** Il valore non deve comparire in eventi, storico, registro o elenchi di valori. */
    val secret get() = type == "input" && (raw("kind") == "password" || isSecretKey(raw("var")))
}

@Serializable
data class Scene(val id: String = newId(), val name: String = "", val layout: SceneLayout = SceneLayout(), val items: List<SceneItem> = emptyList()) {
    fun flat(): List<SceneItem> = items.flatMap { listOf(it) + it.children }
    fun item(id: String) = flat().firstOrNull { it.id == id }
}

class SceneKind(val type: String, val it: String, val en: String, val fields: List<Field>) { val label get() = tr(it, en); fun fresh(name: String = "") = SceneItem(type, name, fields.filter { it.def.isNotEmpty() }.associate { it.key to it.def }) }

val SCENE_CONTROLS = setOf("switch", "slider", "input")
private fun color(it: String = "Colore (vuoto = automatico)", en: String = "Colour (empty = automatic)") = text("color", it, en, hint = "#RRGGBB")
private fun linked() = variable("var", "Variabile collegata", "Linked variable")

val SCENE_KINDS: List<SceneKind> = listOf(
    SceneKind("text", "Testo", "Text", listOf(multi("text", "Testo", "Text"), numb("size", "Dimensione", "Size", "17"), choice("align", "Allineamento", "Alignment", "start|Inizio|Start", "center|Centro|Centre", "end|Fine|End"), flag("bold", "Grassetto", "Bold"), color())),
    SceneKind("button", "Pulsante", "Button", listOf(text("text", "Testo", "Text", "OK"), choice("style", "Aspetto", "Style", "filled|Pieno|Filled", "outlined|Con bordo|Outlined", "text|Solo testo|Text only"), color(), flag("close", "Chiude la scena", "Closes the scene", true))),
    SceneKind("input", "Campo di testo", "Text field", listOf(text("text", "Etichetta", "Label"), text("hint", "Suggerimento", "Placeholder"), choice("kind", "Tipo", "Type", "text|Testo|Text", "multi|Testo su più righe|Multi-line text", "number|Numero|Number", "password|Password|Password"),
        text("value", "Valore iniziale (vuoto = quello della variabile)", "Initial value (empty = the variable's)", showIf = "kind" to setOf("text", "multi", "number")), linked())),
    SceneKind("switch", "Interruttore", "Switch", listOf(text("text", "Testo", "Text"), text("value", "Stato iniziale, true o false (vuoto = quello della variabile)", "Initial state, true or false (empty = the variable's)"), linked())),
    SceneKind("slider", "Cursore", "Slider", listOf(text("text", "Testo", "Text"), numb("min", "Minimo", "Minimum", "0"), numb("max", "Massimo", "Maximum", "100"), numb("step", "Passo (0 = continuo)", "Step (0 = continuous)", "1"), numb("value", "Valore iniziale (vuoto = quello della variabile)", "Initial value (empty = the variable's)"), linked())),
    SceneKind("progress", "Barra di avanzamento", "Progress bar", listOf(text("text", "Testo", "Text"), numb("value", "Valore (vuoto = attesa senza fine)", "Value (empty = indeterminate)", "50"), numb("max", "Massimo", "Maximum", "100"), color())),
    SceneKind("image", "Immagine", "Image", listOf(text("url", "File o indirizzo content://", "File or content:// address", hint = "/sdcard/Pictures/foto.png"), numb("height", "Altezza (0 = automatica)", "Height (0 = automatic)", "0"), choice("fit", "Adattamento", "Fit", "contain|Intera|Whole", "cover|Riempie lo spazio|Fill"), text("desc", "Descrizione per chi non la vede", "Description for people who cannot see it"))),
    SceneKind("web", "Pagina web", "Web page", listOf(text("url", "Indirizzo", "Address", hint = "https://"), numb("height", "Altezza", "Height", "300"), flag("js", "Consenti JavaScript", "Allow JavaScript"))),
    SceneKind("spacer", "Spazio", "Space", listOf(numb("height", "Dimensione", "Size", "12"))),
    SceneKind("row", "Riga", "Row", listOf(flag("equal", "Elementi tutti della stessa larghezza", "All items the same width", true))),
)

// ---- modifiche ----

/** Le virgole separano più nomi nei trigger e le parentesi i percorsi: nei nomi non sono ammesse. */
fun sceneItemName(s: String) = s.filter { it.isLetterOrDigit() || it in "_- " }.trimStart().take(40)
/** Nome libero: «Nome (2)» per le scene, come per le macro; «nome2» per gli elementi. */
fun freeName(base: String, taken: Collection<String>, item: Boolean = false): String { val t = taken.mapTo(HashSet()) { it.lowercase() }; var n = base; var k = 2; while (n.lowercase() in t) { n = if (item) "$base$k" else "$base ($k)"; k++ }; return n }

fun Scene.edit(id: String, f: (SceneItem) -> SceneItem) = copy(items = items.map { i -> if (i.id == id) f(i) else i.copy(children = i.children.map { if (it.id == id) f(it) else it }) })
fun Scene.remove(id: String) = copy(items = items.filter { it.id != id }.map { i -> i.copy(children = i.children.filter { it.id != id }) })
/** [row] nullo = in fondo alla scena. */
fun Scene.add(x: SceneItem, row: String? = null) = if (row == null) copy(items = items + x) else edit(row) { it.copy(children = it.children + x) }
fun Scene.duplicate(id: String): Scene {
    val names = flat().mapTo(ArrayList()) { it.name }
    fun twin(i: SceneItem): SceneItem = i.copy(id = newId(), name = if (i.name.isEmpty()) "" else freeName(i.name, names, true).also { names += it }, children = i.children.map(::twin))
    fun List<SceneItem>.dup() = flatMap { if (it.id == id) listOf(it, twin(it)) else listOf(it) }
    return copy(items = items.dup().map { if (it.children.any { c -> c.id == id }) it.copy(children = it.children.dup()) else it })
}
/** Un passo su o giù, entrando e uscendo dalle righe. Una riga non entra in un'altra. */
fun Scene.step(id: String, down: Boolean): Scene {
    fun List<SceneItem>.put(at: Int, x: SceneItem) = take(at) + x + drop(at)
    val at = items.indexOfFirst { it.id == id }
    if (at >= 0) {
        val x = items[at]; val near = items.getOrNull(if (down) at + 1 else at - 1) ?: return this
        if (near.type == "row" && x.type != "row") return remove(id).edit(near.id) { it.copy(children = if (down) listOf(x) + it.children else it.children + x) }
        return copy(items = items.filter { it.id != id }.put(if (down) at + 1 else at - 1, x))
    }
    val r = items.indexOfFirst { i -> i.children.any { it.id == id } }; if (r < 0) return this
    val c = items[r].children; val i = c.indexOfFirst { it.id == id }; val to = if (down) i + 1 else i - 1
    return if (to in c.indices) edit(items[r].id) { it.copy(children = c.filter { x -> x.id != id }.put(to, c[i])) } else remove(id).let { it.copy(items = it.items.put(if (down) r + 1 else r, c[i])) }
}

/** La finestra riceve il tasto Indietro e la tastiera. */
val Scene.focusable get() = layout.full || layout.block || flat().any { it.type == "input" || it.type == "web" }

/** Problemi da mostrare nell'editor; con vero, quelli che impediscono di mostrare la scena. */
fun Scene.problems(): List<Pair<String, Boolean>> = buildList {
    val all = flat()
    if (all.isEmpty()) add(tr("La scena è vuota: aggiungi un elemento.", "The scene is empty: add an element.") to true)
    for (i in all.filter { it.secret }) { val v = i.raw("var").substringBefore('[').substringBefore('.').trim()
        if (v.isEmpty()) add(tr("«${i.name}» contiene una password: senza una variabile collegata il testo scritto va perso.", "“${i.name}” holds a password: without a linked variable the typed text is lost.") to false)
        else if (!isSecretKey(v)) add(tr("«${i.name}»: una password va salvata in una variabile con un nome riconosciuto come segreto, per esempio «password», così non viene mostrata né esportata.", "“${i.name}”: a password must go into a variable whose name is recognised as secret, for example “password”, so it is never shown or exported.") to true) }
    all.filter { it.name.isNotEmpty() }.groupBy { it.name.lowercase() }.values.filter { it.size > 1 }.forEach { add(tr("Più elementi si chiamano «${it[0].name}»: i trigger non li distinguono.", "Several elements are called “${it[0].name}”: triggers cannot tell them apart.") to false) }
    if (!focusable && !layout.outside && all.none { it.type == "button" && it.on("close") }) add(tr("Nessun modo per chiuderla a mano: aggiungi un pulsante che la chiude, oppure usa l'azione «Nascondi scena».", "There is no way to close it by hand: add a button that closes it, or use the “Hide scene” action.") to false)
}

// ---- uso nelle macro ----

private fun Macro.sceneRefs(): Set<String> = typed().flatMap { x -> Registry.get(x.kind, x.node.type)?.fields.orEmpty().filter { it.type == FT.SCENE }.map { x.node.p[it.key].orEmpty().trim() } }.filter { it.isNotEmpty() }.toSet()
/** Le macro possono indicare una scena per id o per nome. */
fun List<Scene>.find(ref: String): Scene? = firstOrNull { it.id == ref } ?: firstOrNull { ref.isNotBlank() && it.name.equals(ref.trim(), true) }
fun usedScenes(macros: List<Macro>, all: List<Scene>): List<Scene> { val ids = macros.flatMap { it.sceneRefs() }.mapNotNull { all.find(it)?.id }.toSet(); return all.filter { it.id in ids } }
fun missingScenes(macros: List<Macro>, all: List<Scene>): List<String> = macros.flatMap { it.sceneRefs() }.distinct().filter { all.find(it) == null }
fun sceneUsers(s: Scene, macros: List<Macro>, all: List<Scene>): List<Macro> = macros.filter { m -> m.sceneRefs().any { all.find(it)?.id == s.id } }

// ---- esportazione e importazione ----

const val MAX_SCENES = 1_000
/** Solo contro i file ostili: ben oltre ciò che si crea nell'editor, così un'esportazione si può sempre reimportare. */
private const val MAX_ITEMS = 2_000; private const val MAX_SAVED = 200_000
private const val MAX_TEXT = 20_000
private val SCENE_VAR = Regex("""\s*\{l?v=[^{}]+\}\s*""")

/** Copia senza credenziali; [gone] raccoglie i campi svuotati. */
fun Scene.redacted(gone: MutableList<String>): Scene {
    fun clean(i: SceneItem): SceneItem = i.copy(p = i.p.mapValues { (k, v) ->
        val r = if (k == "value" && (i.secret || isSecretKey(i.name) || isSecretKey(i.raw("var"))) && !SCENE_VAR.matches(v)) "" else ImportExport.redact(v)
        if (r != v) gone += "$name: ${i.name.ifEmpty { i.kind?.label ?: i.type }}, ${i.kind?.fields?.firstOrNull { it.key == k }?.label ?: k}"
        r
    }, children = i.children.map(::clean))
    return copy(items = items.map(::clean))
}

/** Una scena illeggibile non impedisce di importare il resto: si conta e si segnala. */
fun decodeScenes(e: JsonElement?): Pair<List<Scene>, Int> {
    if (e == null || e is JsonNull) return emptyList<Scene>() to 0
    val l = e as? JsonArray ?: return emptyList<Scene>() to 1
    val ok = l.take(MAX_SCENES).mapNotNull { x -> runCatching { AppJson.decodeFromJsonElement(Scene.serializer(), x) }.getOrNull()?.takeIf { it.items.sumOf { i -> i.count() } <= MAX_ITEMS } }
    return ok to l.size - ok.size
}
private fun SceneItem.count(): Int = 1 + children.sumOf { it.count() }

/** Riporta entro i limiti ciò che arriva da un file: misure, testi, nomi doppi, righe dentro righe. Gli id sono sempre nuovi. */
fun Scene.sanitized(): Scene {
    val names = ArrayList<String>()
    fun item(i: SceneItem, row: Boolean): List<SceneItem> {
        if (row && i.type == "row") return i.children.flatMap { item(it, true) }
        val n = sceneItemName(i.name).trim().ifEmpty { if (i.control) i.type else "" }
        // Un pulsante senza nome è identificato dal suo testo, e due pulsanti possono chiamarsi uguale: cambiarli romperebbe i trigger. I campi invece danno il nome ai valori.
        val name = if (n.isEmpty() || i.type == "button") n else freeName(n, names, true)
        return listOf(SceneItem(i.type.take(40), name.also { if (it.isNotEmpty()) names += it }, i.p.entries.take(30).associate { it.key.take(40) to it.value.take(MAX_SAVED) }, newId(), if (i.type == "row") i.children.flatMap { item(it, true) } else emptyList()))
    }
    val l = layout
    return Scene(newId(), name.trim().take(80), l.copy(width = l.width.coerceIn(20, 100), height = l.height.coerceIn(0, 100), h = l.h.takeIf { it in setOf("left", "right") } ?: "center", v = l.v.takeIf { it in setOf("top", "bottom") } ?: "center",
        margin = l.margin.coerceIn(0, 200), bg = if (sceneColor(l.bg) == null) "" else l.bg.trim(), opacity = l.opacity.coerceIn(0, 100)), items.flatMap { item(it, false) })
}

/** Copie con id e nomi liberi, più la corrispondenza dai vecchi id e nomi ai nuovi id. */
fun remapScenes(l: List<Scene>, taken: Collection<String>): Pair<List<Scene>, Map<String, String>> {
    val names = ArrayList(taken); val ids = HashMap<String, String>(); val byName = HashMap<String, String>()
    val out = l.map { s -> val c = s.sanitized().let { c -> c.copy(name = freeName(c.name.ifEmpty { tr("Scena importata", "Imported scene") }, names).also { names += it }) }
        if (s.id.isNotBlank()) ids.putIfAbsent(s.id, c.id); if (s.name.isNotBlank()) byName.putIfAbsent(s.name.trim().lowercase(), c.id); c }
    return out to byName + ids
}

// ---- testo magico: da cosa dipende ----

/** [vars] nomi che, cambiando, possono modificare il testo; [every] secondi dopo cui rileggere i valori di sistema (0 = mai). */
class MagicDeps(val vars: Set<String>, val every: Int) { operator fun plus(o: MagicDeps) = MagicDeps(vars + o.vars, if (every == 0) o.every else if (o.every == 0) every else minOf(every, o.every)) }
private val NO_DEPS = MagicDeps(emptySet(), 0)
private val WORD = Regex("""(?<![\p{L}\p{N}_.])[\p{L}_][\p{L}\p{N}_]*(?!\s*\(|[\p{L}\p{N}_])""")

/** [fixed] sono i nomi che non cambiano mentre la scena è aperta, come i testi del trigger. */
fun magicDeps(s: String, fixed: Set<String> = emptySet()): MagicDeps {
    var d = NO_DEPS; var i = 0
    while (i < s.length) {
        val end = if (s[i] == '{') matchBrace(s, i) else -1
        if (end < 0) { i++; continue }
        val t = s.substring(i + 1, end); val eq = t.indexOf('='); i = end + 1
        if (eq < 0) { if (Regex("[A-Za-z_][A-Za-z0-9_]*").matches(t)) { if (t !in fixed) d += MagicDeps(emptySet(), if (t == "second") 1 else 10) } else d += magicDeps(t, fixed); continue }
        val arg = t.substring(eq + 1)
        d += when (t.substring(0, eq).trim()) {
            "v", "lv", "size", "strlen", "vjson", "lvjson" -> arg.substringBefore('[').substringBefore('.').trim().let { MagicDeps(setOf(it), 0) + magicDeps(arg, fixed) }
            "eval" -> exprDeps(arg, fixed)
            "date", "time" -> MagicDeps(emptySet(), if (arg.replace(Regex("'[^']*'"), "").any { it in "sSAnN" }) 1 else 5)
            "stopwatch", "stopwatch_time" -> MagicDeps(emptySet(), 1) + magicDeps(arg, fixed)
            "setting_system", "setting_secure", "setting_global" -> MagicDeps(emptySet(), 10)
            else -> magicDeps(arg, fixed)
        }
    }
    return d
}
/** In un'espressione un nome può essere una variabile oppure un valore di sistema: si considerano entrambi. */
fun exprDeps(e: String, fixed: Set<String> = emptySet()): MagicDeps {
    val bare = StringBuilder(); var i = 0
    while (i < e.length) { val end = if (e[i] == '{') matchBrace(e, i) else -1; if (end > 0) { bare.append(' '); i = end + 1 } else bare.append(e[i++]) }
    val names = WORD.findAll(bare.replace(Regex("\"[^\"]*\"|'[^']*'"), " ")).map { it.value }.filter { it !in fixed && it.lowercase() !in setOf("true", "false", "null", "pi", "and", "or", "not") }.toSet()
    return magicDeps(e, fixed) + MagicDeps(names, if (names.isEmpty()) 0 else 10)
}

// ---- scena in funzione ----

/** Colore #RGB, #RRGGBB o #AARRGGBB; nullo se vuoto o non valido. */
fun sceneColor(s: String): Int? {
    val h = s.trim().removePrefix("#"); if (!h.all { it in '0'..'9' || it.lowercaseChar() in 'a'..'f' }) return null
    return when (h.length) { 3 -> ("ff" + h.map { "$it$it" }.joinToString("")); 6 -> "ff$h"; 8 -> h; else -> return null }.toLong(16).toInt()
}
/** Il valore più vicino ammesso dal cursore, senza code come 0.30000000000000004. */
fun snap(v: Double, min: Double, max: Double, step: Double): Double {
    if (v.isNaN()) return min
    val x = (if (step > 0) min + Math.round((v.coerceIn(min, maxOf(min, max)) - min) / step) * step else v).coerceIn(min, maxOf(min, max))
    return if (kotlin.math.abs(x) < 1e9) (x * 1e6).roundToLong() / 1e6 else x
}

/**
 * Testi e valori di una scena mostrata, in una finestra vera o nell'anteprima. Non dipende da Android.
 * [write] salva in una variabile, [emit] riceve «pressed» e «changed» con l'elemento e il valore da comunicare.
 */
class SceneRun(val scene: Scene, val scope: Scope, private val write: (String, Any?) -> Unit = { _, _ -> }, private val emit: (String, SceneItem, String) -> Unit = { _, _, _ -> }) {
    private val items = scene.flat(); private val controls = items.filter { it.control }
    /** Testi già risolti, per «id:campo». */ val texts = MutableStateFlow<Map<String, String>>(emptyMap())
    /** Valori dei comandi, per id: Boolean, Double o String. */ val values = MutableStateFlow<Map<String, Any>>(emptyMap())
    /** Ultimo valore letto da campo iniziale o variabile: solo un suo cambiamento sostituisce ciò che ha scritto l'utente. */
    private val bound = HashMap<String, Any>(); private val dirty = LinkedHashSet<String>(); private val reading = Any()

    val deps: MagicDeps = run {
        val fixed = scope.event?.vars?.keys.orEmpty() + scope.iter.keys + setOf("macro_name", "macro_id", "macro_category")
        items.flatMap { i -> i.kind?.fields.orEmpty().map { f -> val r = i.raw(f.key); when {
            r.isBlank() || i.secret && f.key in setOf("var", "value") -> NO_DEPS
            f.type == FT.VAR -> MagicDeps(setOf(r.substringBefore('[').substringBefore('.').trim()), 0) + magicDeps(r, fixed)
            f.type == FT.NUM && r.trim().toDoubleOrNull() == null -> exprDeps(r, fixed)
            else -> magicDeps(r, fixed)
        } } }.fold(NO_DEPS) { a, b -> a + b }
    }
    init { refresh() }

    fun text(i: SceneItem, k: String, all: Map<String, String> = texts.value) = all["${i.id}:$k"].orEmpty()
    fun num(i: SceneItem, k: String, d: Double, all: Map<String, String> = texts.value) = text(i, k, all).toDoubleOrNull()?.takeIf { it.isFinite() } ?: d

    private fun number(raw: String): String = raw.trim().let { r -> if (r.isEmpty()) "" else Magic.resolve(r, scope).trim().let { s -> if (s.toDoubleOrNull() != null) s else runCatching { Magic.eval(r, scope).numOrNull()?.show() }.getOrNull().orEmpty() } }
    private fun convert(i: SceneItem, v: Any?): Any = when (i.type) {
        "switch" -> v.show().trim().lowercase() in setOf("true", "1", "on", "yes", "sì", "si")
        "slider" -> snap(v.numOrNull() ?: num(i, "min", 0.0), num(i, "min", 0.0), num(i, "max", 100.0), num(i, "step", 0.0))
        else -> v.show().take(MAX_TEXT)
    }
    private fun source(i: SceneItem): Any {
        if (i.secret) return ""
        val raw = i.raw("value"); val v = i.raw("var")
        return convert(i, if (raw.isNotBlank()) (if (i.type == "slider") number(raw) else Magic.resolve(raw, scope)) else if (v.isNotBlank()) Magic.variable(v, scope) else null)
    }

    /** Rilegge testi e valori. Può interrogare il sistema: da non chiamare sul thread principale, che non deve nemmeno attenderla. */
    fun refresh() = synchronized(reading) {
        val t = buildMap { for (i in items) for (f in i.kind?.fields.orEmpty()) if (!(i.control && f.key == "value")) { val r = i.raw(f.key); when (f.type) {
            FT.TEXT, FT.MULTI -> put("${i.id}:${f.key}", Magic.resolve(r, scope).take(MAX_TEXT)); FT.NUM -> put("${i.id}:${f.key}", number(r)); else -> {}
        } } }
        synchronized(this) {
            texts.value = t
            for (i in controls) { val s = source(i); if (bound[i.id] != s) { bound[i.id] = s; if (i.id !in dirty) values.update { it + (i.id to s) } } }
        }
    }
    /** All'apertura le variabili collegate prendono il valore mostrato: chi preme subito «OK» trova ciò che vede. */
    @Synchronized fun start() { for (i in controls) { val v = i.raw("var"); if (v.isNotBlank() && !i.secret && (i.raw("value").isNotBlank() || i.type != "input" && Magic.variable(v, scope) == null)) { write(v, out(i)); bound[i.id] = source(i) } } }

    /** Valore da salvare: nei campi numerici un numero, oppure vuoto se il testo non lo è. */
    fun out(i: SceneItem): Any { val v = values.value[i.id] ?: ""; return if (i.type == "input" && i.raw("kind") == "number") v.show().trim().replace(',', '.').toDoubleOrNull()?.takeIf { it.isFinite() } ?: "" else v }
    /** Durante la digitazione o il trascinamento; variabile ed evento aspettano [commit]. */
    @Synchronized fun change(i: SceneItem, v: Any) { val n = if (i.type == "slider") convert(i, v) else if (v is String) v.take(MAX_TEXT) else v; if (values.value[i.id] != n) { dirty += i.id; values.update { it + (i.id to n) } } }
    @Synchronized fun commit(i: SceneItem) {
        if (!dirty.remove(i.id)) return
        val v = i.raw("var"); if (v.isNotBlank()) { write(v, out(i)); bound[i.id] = source(i) }
        emit("changed", i, if (i.secret) HIDDEN else out(i).show())
    }
    fun flush() = controls.forEach(::commit)
    fun press(i: SceneItem) { flush(); emit("pressed", i, text(i, "text")) }
    /** Valori inseriti, per nome. Le password non ci sono: arrivano solo nella loro variabile. */
    fun results(): Map<String, Any> = controls.filter { !it.secret }.associate { it.name.ifEmpty { it.id } to out(it) }
    companion object { const val HIDDEN = "••••" }
}
