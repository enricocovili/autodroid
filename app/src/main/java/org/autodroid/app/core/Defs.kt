package org.autodroid.app.core

import java.util.Locale

object Lang { @Volatile var italian = Locale.getDefault().language == "it" }
fun tr(it: String, en: String) = if (Lang.italian) it else en

enum class Kind { TRIGGER, ACTION, CONSTRAINT }

enum class Cat(val it: String, val en: String) {
    FLOW("Controllo di flusso", "Control flow"), AI("Intelligenza artificiale", "Artificial intelligence"), TIME("Data e ora", "Date & time"), CONN("Connettività", "Connectivity"),
    WEB("Web e integrazioni", "Web & integrations"), NOTIF("Notifiche", "Notifications"), COMM("Telefono e messaggi", "Phone & messaging"),
    DEVICE("Dispositivo", "Device"), SCREEN("Schermo", "Screen"), AUDIO("Audio e media", "Audio & media"), SENSOR("Sensori", "Sensors"),
    LOCATION("Posizione", "Location"), APPS("App", "Apps"), UI("Interazione schermo", "UI interaction"), USER("Input utente", "User input"),
    DATA("Variabili e testo", "Variables & text"), FILES("File", "Files"), MACRO("Macro e log", "Macros & log");
    val label get() = tr(it, en)
}

/** Accessi necessari a un blocco; l'interfaccia li mostra e guida alla concessione. */
enum class Need { NOTIF, LISTENER, A11Y, OVERLAY, WRITE_SETTINGS, DND, LOCATION, BG_LOCATION, SMS_RX, SMS_TX, PHONE, CALL, CONTACTS, CALENDAR, BT, USAGE, FILES, IMAGES, STEPS, SHELL, SECURE, LOGS, HTTP, MQTT, SMTP, AI, FG_APP, ADMIN, CAMERA, MIC, IMAP, HUE }

enum class FT { TEXT, MULTI, NUM, BOOL, CHOICE, DAYS, TIME, APPS, VAR, MACRO, SENSOR, BT, EXPR, PLACE, FIELDS, PLUGIN, SCENE, HUE }

class Field(val key: String, val it: String, val en: String, val type: FT = FT.TEXT, val def: String = "", val options: List<Triple<String, String, String>> = emptyList(), val hint: String = "", val showIf: Pair<String, Set<String>>? = null) {
    val label get() = tr(it, en)
    fun optLabel(v: String) = options.firstOrNull { it.first == v }?.let { tr(it.second, it.third) } ?: v
}

class Def(
    val kind: Kind, val type: String, val cat: Cat, val it: String, val en: String,
    val fields: List<Field>, val needs: Set<Need>,
    /** Testo magico reso disponibile (trigger). */
    val gives: List<String> = emptyList(),
    val container: Boolean = false,
    val match: ((Args, Event) -> Boolean)? = null,
    val check: (suspend (Args) -> Boolean)? = null,
    val run: (suspend (Args) -> Unit)? = null,
) {
    val label get() = tr(it, en)
    fun field(k: String) = fields.firstOrNull { it.key == k }
    fun fresh() = Node(type, fields.filter { it.def.isNotEmpty() }.associate { it.key to it.def })
    /** Riassunto leggibile dei parametri. */
    /** [outside]: il testo esce dall'app, quindi senza il riassunto scritto dai plugin, che può contenere password. */
    fun summary(n: Node, outside: Boolean = false, name: (FT, String) -> String = { _, v -> v }): String = fields.mapNotNull { f ->
        val v = n.p[f.key] ?: f.def
        if (v.isBlank() || f.showIf?.let { (k, s) -> (n.p[k] ?: field(k)?.def) !in s } == true) null
        else when (f.type) {
            FT.CHOICE -> f.optLabel(v)
            FT.BOOL -> if (v == "true") f.label else null
            FT.DAYS -> Schedule.days(v).sorted().joinToString(" ") { dayName(it) }
            FT.TEXT, FT.MULTI -> if (isSecretKey(f.key) && '{' !in v) "••••" else name(f.type, v).replace('\n', ' ').take(80)
            FT.FIELDS -> AiSpec.parse(v).joinToString(", ") { it.name }.take(80)
            FT.NUM -> v.take(80) + unitOf(f.label)
            FT.HUE -> v.substringAfter('|').take(80)
            FT.PLUGIN -> (if (outside) PluginRef.orNull(v)?.title.orEmpty() else PluginRef.label(v)).replace('\n', ' ').take(80)
            else -> name(f.type, v).replace('\n', ' ').take(80)
        }
    }.joinToString(" · ")

    /** «0.6» da solo non dice nulla: l'unità si ricava dall'etichetta, per esempio «Secondi» o «Valore (%)». */
    private fun unitOf(label: String): String = when {
        label.lowercase() in setOf("secondi", "minuti", "ore", "seconds", "minutes", "hours") -> " " + label.lowercase()
        else -> Regex("\\(([^)=,]{1,4})\\)").find(label)?.let { " " + it.groupValues[1] } ?: ""
    }
}

fun dayName(d: Int) = tr("lun mar mer gio ven sab dom", "Mon Tue Wed Thu Fri Sat Sun").split(" ")[d - 1]

/** Parametri di un blocco con testo magico già risolto. */
class Args(val node: Node, val def: Def, val scope: Scope) {
    fun raw(k: String) = node.p[k] ?: def.field(k)?.def ?: ""
    operator fun get(k: String) = Magic.resolve(raw(k), scope).also { v -> scope.step?.let { if (it.node === node) it.input(k, v) } }
    fun num(k: String, d: Double = 0.0): Double {
        val s = get(k).trim(); if (s.isEmpty()) return d
        return s.toDoubleOrNull() ?: Magic.eval(raw(k), scope).num()
    }
    fun int(k: String, d: Int = 0) = num(k, d.toDouble()).toInt()
    fun bool(k: String) = get(k) == "true"
    fun list(k: String) = raw(k).split(",").map { it.trim() }.filter { it.isNotEmpty() }
    /** Vuoto = qualsiasi app. */
    fun appMatches(k: String, pkg: String) = list(k).let { it.isEmpty() || pkg in it }
}

object Registry {
    private val map = LinkedHashMap<Pair<Kind, String>, Def>()
    fun add(d: Def) { check(map.put(d.kind to d.type, d) == null) { "Doppione: ${d.kind} ${d.type}" } }
    fun get(k: Kind, t: String) = map[k to t]
    fun all(k: Kind) = map.values.filter { it.kind == k }
}

// ---- DSL per i cataloghi ----
fun text(k: String, it: String, en: String, def: String = "", hint: String = "", showIf: Pair<String, Set<String>>? = null) = Field(k, it, en, FT.TEXT, def, hint = hint, showIf = showIf)
fun multi(k: String, it: String, en: String, def: String = "", hint: String = "", showIf: Pair<String, Set<String>>? = null) = Field(k, it, en, FT.MULTI, def, hint = hint, showIf = showIf)
fun numb(k: String, it: String, en: String, def: String = "", showIf: Pair<String, Set<String>>? = null) = Field(k, it, en, FT.NUM, def, showIf = showIf)
fun flag(k: String, it: String, en: String, def: Boolean = false) = Field(k, it, en, FT.BOOL, def.toString())
fun time(k: String, it: String, en: String, def: String) = Field(k, it, en, FT.TIME, def)
fun apps(it: String = "App (vuoto = tutte)", en: String = "Apps (empty = any)") = Field("app", it, en, FT.APPS)
fun variable(k: String = "var", it: String = "Salva nella variabile", en: String = "Save to variable") = Field(k, it, en, FT.VAR)
/** Opzioni nel formato "valore|italiano|inglese". */
fun choice(k: String, it: String, en: String, vararg o: String, showIf: Pair<String, Set<String>>? = null): Field {
    val l = o.map { s -> s.split("|").let { Triple(it[0], it.getOrElse(1) { _ -> it[0] }, it.getOrElse(2) { _ -> it.getOrElse(1) { _ -> it[0] } }) } }
    return Field(k, it, en, FT.CHOICE, l[0].first, l, showIf = showIf)
}
fun onOff(k: String = "state", toggle: Boolean = true) = if (toggle) choice(k, "Stato", "State", "on|Attiva|Turn on", "off|Disattiva|Turn off", "toggle|Inverti|Toggle") else choice(k, "Stato", "State", "on|Attivo|On", "off|Disattivo|Off")
fun matchMode(k: String = "mode") = choice(k, "Confronto", "Match", "contains|Contiene|Contains", "equals|Uguale|Equals", "starts|Inizia con|Starts with", "ends|Finisce con|Ends with", "excludes|Non contiene|Does not contain", "regex|Espressione regolare|Regex")
val comparators = arrayOf("==|Uguale a|Equals", "!=|Diverso da|Not equal", ">|Maggiore di|Greater than", ">=|Maggiore o uguale|At least", "<|Minore di|Less than", "<=|Minore o uguale|At most", "contains|Contiene|Contains", "=~|Regex|Regex")
