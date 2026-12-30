package org.autodroid.app.core

import java.text.Normalizer
import java.time.LocalDate
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlinx.serialization.json.*

// Strumenti dell'assistente vocale: traducono una richiesta del modello in un blocco già esistente. Nessun import Android: provato in JVM.

/** Quanto è delicata un'azione: [READ] legge, [LOCAL] cambia qualcosa sul telefono, [ASK] raggiunge altre persone o non si può annullare, e chiede sempre conferma. */
enum class Risk { READ, LOCAL, ASK }

/** Un valore non valido scelto dal modello: torna a lui come errore, così può correggersi. */
class BadInput(m: String) : Exception(m)

/** Valori scelti dal modello. Quelli mancanti o vuoti sono null. */
class AssistInput(private val o: JsonObject) {
    fun text(k: String): String? = (o[k] as? JsonPrimitive)?.contentOrNull?.trim()?.ifEmpty { null }
    fun need(k: String): String = text(k) ?: throw BadInput("Missing input: $k")
    fun num(k: String, r: ClosedFloatingPointRange<Double>): Double? = text(k)?.let { s -> s.toDoubleOrNull()?.takeIf { it in r } ?: throw BadInput("$k must be a number from ${r.start} to ${r.endInclusive}") }
    fun flag(k: String): Boolean? = text(k)?.let { it.toBooleanStrictOrNull() ?: throw BadInput("$k must be true or false") }
    fun oneOf(k: String, vararg l: String): String = need(k).also { if (it !in l) throw BadInput("$k must be one of: ${l.joinToString()}") }
    fun days(k: String): Set<Int> = (o[k] as? JsonArray).orEmpty().map { (it as? JsonPrimitive)?.intOrNull?.takeIf { d -> d in 1..7 } ?: throw BadInput("$k must contain numbers from 1 (Monday) to 7 (Sunday)") }.toSortedSet()
    /** Data, oppure data e ora. */
    fun date(k: String): Pair<LocalDate, LocalTime?> = need(k).replace('T', ' ').let { s ->
        val m = Regex("""(\d{4}-\d{2}-\d{2})(?: (\d{2}:\d{2})(?::\d{2})?)?""").matchEntire(s)
        runCatching { LocalDate.parse(m!!.groupValues[1]) to m.groupValues[2].ifEmpty { null }?.let(LocalTime::parse) }.getOrNull() ?: throw BadInput("$k must be YYYY-MM-DD HH:MM or YYYY-MM-DD")
    }
    fun time(k: String): LocalTime = runCatching { LocalTime.parse(need(k).padStart(5, '0')) }.getOrNull() ?: throw BadInput("$k must be HH:MM")
}

/** Risposta a voce a una conferma. Nel dubbio non è un sì: un no in qualunque punto annulla, e ogni parola fuori elenco fa ripetere la domanda. */
object SpokenAnswer {
    private val yes = "si yes yeah yep ok okay okey confermo conferma confermato confirm confirmed certo certamente sicuro sure esatto correct giusto procedi proceed vai go fallo do invia invialo inviala send manda mandalo mandala chiama call elimina eliminalo delete apri open accordo confermiamo confirming approvo approva approvato approve approved accetto accept accepted agree agreed absolutely definitely course assolutamente affermativo affirmative".split(" ").toSet()
    private val no = "no nope non not dont cant cannot wont never negativo negative rifiuto refuse reject never mai annulla annullare annullalo cancel stop ferma fermati aspetta wait niente nothing lascia neanche".split(" ").toSet()
    private val filler = "va bene grazie please thanks thank you per favore d it that lo la pure ahead allora the message event messaggio evento i we do am yes of lo ti te la li sono io tutto all and e ed".split(" ").toSet()
    fun of(s: String): Boolean? {
        val w = s.lowercase().replace(Regex("n['’]t\\b"), "nt").split(Regex("""[^\p{L}]+""")).map(AssistTools::norm).filter { it.isNotEmpty() }
        return when { w.any { it in no } -> false; w.all { it in yes || it in filler } && (w.any { it in yes } || w.take(2) == listOf("va", "bene")) -> true; else -> null }
    }
}

/**
 * Ciò che lo strumento farà: il blocco da eseguire, una frase per l'utente e, se serve, i dettagli da controllare.
 * [vals] contiene i testi scelti dal modello che hanno parentesi graffe: passano come valori, così non possono leggere variabili dell'utente.
 */
class AssistPlan(val node: Node, val label: String, val detail: String = "", val needs: List<Need> = emptyList(), val note: String = "", val leaves: Boolean = false, val vals: Map<String, Any?> = emptyMap())

class AssistParam(val name: String, val type: String, val desc: String, val required: Boolean = false, val choices: List<String> = emptyList())

/** Ciò che gli strumenti devono sapere del telefono. */
interface AssistPhone {
    /** Nome e pacchetto delle app che si possono aprire. */
    fun apps(): List<Pair<String, String>>
    fun macros(): List<Pair<String, String>>
    /** Vero se AutoDroid può cambiare da solo questa impostazione; altrimenti si apre la schermata di sistema. */
    fun direct(what: String): Boolean
    /** Vero se il messaggio WhatsApp può essere inviato senza che l'utente prema Invia. */
    fun canPress(): Boolean
    /** L'evento con questo id e questo inizio, come lo riporta «Leggi eventi»; null se non esiste. */
    fun event(id: String, start: String): Map<String, Any?>?
}

class AssistTool(val name: String, val desc: String, val risk: Risk, val params: List<AssistParam>, val plan: AssistPhone.(AssistInput, Bind) -> AssistPlan) {
    val spec = AiTool(name, desc, buildJsonObject {
        put("type", "object")
        putJsonObject("properties") { for (p in params) putJsonObject(p.name) {
            put("type", p.type); if (p.type == "array") putJsonObject("items") { put("type", "integer") }
            if (p.desc.isNotEmpty()) put("description", p.desc); if (p.choices.isNotEmpty()) putJsonArray("enum") { p.choices.forEach { add(it) } }
        } }
        putJsonArray("required") { params.filter { it.required }.forEach { add(it.name) } }
    }, strict = false)
    /** Testo libero scelto dal modello, reso innocuo per il testo magico. */
    class Bind { val vals = LinkedHashMap<String, Any?>(); fun free(s: String?): String { if (s == null || '{' !in s) return s.orEmpty(); val k = "x${vals.size}"; vals["ai:$k"] = s; return "{ai=$k}" } }
    fun make(phone: AssistPhone, i: JsonObject): AssistPlan { val b = Bind(); val p = phone.plan(AssistInput(i), b); return if (b.vals.isEmpty()) p else AssistPlan(p.node, p.label, p.detail, p.needs, p.note, p.leaves, b.vals) }
}

object AssistTools {
    /** Variabile interna in cui un blocco lascia ciò che ha letto. */
    const val OUT = "assist_out"
    private fun s(n: String, d: String = "", req: Boolean = false) = AssistParam(n, "string", d, req)
    private fun n(n: String, d: String = "", req: Boolean = false) = AssistParam(n, "number", d, req)
    private fun b(n: String, d: String = "", req: Boolean = false) = AssistParam(n, "boolean", d, req)
    private fun e(n: String, vararg c: String, d: String = "") = AssistParam(n, "string", d, true, c.toList())
    private fun node(t: String, vararg p: Pair<String, String?>) = Node(t, p.filter { it.second != null }.associate { it.first to it.second!! })
    private fun num(d: Double?) = d?.let { it.show() }

    private fun loc() = if (Lang.italian) Locale.ITALIAN else Locale.ENGLISH
    fun day(d: LocalDate): String = d.format(DateTimeFormatter.ofPattern(if (d.year == LocalDate.now().year) "EEE d MMM" else "EEE d MMM yyyy", loc()))
    private fun hm(t: LocalTime) = t.format(DateTimeFormatter.ofPattern("HH:mm"))
    private fun span(sec: Int): String = listOf(sec / 3600 to "h", sec / 60 % 60 to "min", sec % 60 to "s").filter { it.first > 0 }.joinToString(" ") { "${it.first} ${it.second}" }
    private fun onOff(on: Boolean) = if (on) tr("attiva", "on") else tr("disattiva", "off")

    fun norm(s: String) = Normalizer.normalize(s.lowercase(), Normalizer.Form.NFD).filter { it.isLetterOrDigit() }
    /** L'app il cui nome somiglia di più a ciò che è stato detto; null se nessuna o se sono troppo diverse. */
    fun bestApp(q: String, apps: List<Pair<String, String>>): Pair<String, String>? {
        val w = norm(q); if (w.isEmpty()) return null; val l = apps.map { norm(it.first) to it }
        return (l.firstOrNull { it.first == w } ?: l.filter { it.first.startsWith(w) }.minByOrNull { it.first.length } ?: l.filter { w.length > 2 && w in it.first }.minByOrNull { it.first.length }
            ?: l.filter { it.first.length > 3 && it.first in w }.maxByOrNull { it.first.length })?.second
    }
    private fun AssistPhone.app(q: String) = bestApp(q, apps()) ?: throw BadInput("No installed app matches '$q'")

    /** L'evento vero, letto dal telefono: la conferma mostra quello e non ciò che il modello dice di voler cambiare. */
    private fun AssistPhone.found(i: AssistInput): Map<String, Any?> { i.date("start"); return event(i.need("id"), i.need("start").replace('T', ' ')) ?: throw BadInput("No event has this id and start: read the calendar again and copy both exactly") }
    private fun when_(e: Map<String, Any?>): String { val s = e["start"].toString(); return day(LocalDate.parse(s.take(10))) + if (e["all_day"] == true) tr(", tutto il giorno", ", all day") else ", ${s.takeLast(5)}" }
    private val evt = arrayOf(s("id", "id from calendar_read", true), s("start", "start from calendar_read, unchanged", true))
    private val macroActs = arrayOf("stop", "enable", "disable")

    private val pages = linkedMapOf("wifi" to "WIFI_SETTINGS", "bluetooth" to "BLUETOOTH_SETTINGS", "network" to "WIRELESS_SETTINGS", "hotspot" to "TETHER_SETTINGS", "airplane" to "AIRPLANE_MODE_SETTINGS", "display" to "DISPLAY_SETTINGS", "sound" to "SOUND_SETTINGS", "battery" to "BATTERY_SAVER_SETTINGS",
        "location" to "LOCATION_SOURCE_SETTINGS", "nfc" to "NFC_SETTINGS", "storage" to "INTERNAL_STORAGE_SETTINGS", "apps" to "APPLICATION_SETTINGS", "date" to "DATE_SETTINGS", "language" to "LOCALE_SETTINGS", "security" to "SECURITY_SETTINGS", "accessibility" to "ACCESSIBILITY_SETTINGS", "all" to "SETTINGS")
    private const val PANEL = "Android does not let apps change this directly. The system screen was opened instead and the user has to flip the switch: tell them."

    val all: List<AssistTool> = listOf(
        AssistTool("torch", "Turn the flashlight on or off.", Risk.LOCAL, listOf(b("on", req = true), n("level", "Brightness 1-100, only if asked"))) { i, _ ->
            val on = i.flag("on") ?: throw BadInput("Missing input: on")
            AssistPlan(node("torch", "state" to if (on) "on" else "off", "level" to num(i.num("level", 1.0..100.0))), if (on) tr("Torcia accesa", "Torch on") else tr("Torcia spenta", "Torch off")) },
        AssistTool("calendar_add", "Add an event to the calendar. Also for reminders at a given date and time: duration 15, reminder 0.", Risk.LOCAL,
            listOf(s("title", "Short title, without date or time", true), s("start", "YYYY-MM-DD HH:MM, or YYYY-MM-DD for an all-day event", true), n("duration_minutes", "Default 60"), s("location"), s("description"), n("reminder_minutes", "Minutes before the start. Omit for none"))) { i, f ->
            val t = i.need("title"); val (d, h) = i.date("start"); val min = i.num("duration_minutes", 1.0..100_000.0) ?: 60.0; val where = i.text("location"); val rem = i.num("reminder_minutes", 0.0..40_320.0)
            AssistPlan(node("calendar_add", "title" to f.free(t), "start" to "$d ${h?.let(::hm) ?: "00:00"}", "duration" to num(min), "all_day" to (h == null).toString(), "location" to f.free(where), "description" to f.free(i.text("description")), "reminder" to num(rem)),
                tr("Aggiunto al calendario", "Added to the calendar"), listOfNotNull(t, day(d) + (h?.let { ", ${hm(it)}–${hm(it.plusMinutes(min.toLong()))}" } ?: tr(", tutto il giorno", ", all day")), where).joinToString("\n"), listOf(Need.CALENDAR)) },
        AssistTool("calendar_read", "Read the user's calendar events in a period.", Risk.READ, listOf(s("from", "YYYY-MM-DD HH:MM", true), n("hours", "Length of the period, default 24"), s("title_contains"))) { i, f ->
            val (d, h) = i.date("from")
            AssistPlan(node("calendar_read", "start" to "$d ${hm(h ?: LocalTime.MIDNIGHT)}", "hours" to num(i.num("hours", 0.1..9600.0) ?: 24.0), "filter" to f.free(i.text("title_contains")), "give" to "list", "var" to OUT), tr("Letto il calendario", "Read the calendar"), needs = listOf(Need.CALENDAR)) },
        AssistTool("calendar_edit", "Change an existing event: move it, rename it, change its length or place. If it repeats, only that occurrence changes. The app asks the user to confirm.", Risk.ASK,
            listOf(*evt, s("new_title"), s("new_start", "YYYY-MM-DD HH:MM, or YYYY-MM-DD for an all-day event"), n("duration_minutes"), s("location"), s("description"))) { i, f ->
            val e = found(i); val whole = e["all_day"] == true; val to = i.text("new_start")?.let { i.date("new_start") }; val min = i.num("duration_minutes", 1.0..100_000.0); val t = i.text("new_title"); val where = i.text("location"); val d = i.text("description")
            if (to != null && whole != (to.second == null)) throw BadInput(if (whole) "This is an all-day event: new_start must be only a date" else "This event has a time: new_start must include it")
            if (whole && min != null) throw BadInput("The duration of an all-day event cannot be changed"); if (listOf(to, min, t, where, d).all { it == null }) throw BadInput("Nothing to change")
            AssistPlan(node("calendar_edit", "id" to e["id"].toString(), "start" to e["start"].toString(), "title" to t?.let(f::free), "to" to to?.let { "${it.first} ${hm(it.second ?: LocalTime.MIDNIGHT)}" }, "duration" to num(min), "location" to where?.let(f::free), "description" to d?.let(f::free)), tr("Modifica evento", "Change event"),
                listOfNotNull("${e["title"]}\n${when_(e)}", "→ " + listOfNotNull(t, to?.let { day(it.first) + (it.second?.let { h -> ", ${hm(h)}" } ?: "") }, min?.let { "${num(it)} min" }, where, d).joinToString("\n→ "), if (e["repeats"] == true) tr("Solo questa volta", "Only this time") else null).joinToString("\n"), listOf(Need.CALENDAR)) },
        AssistTool("calendar_delete", "Delete an existing event. The app asks the user to confirm.", Risk.ASK, listOf(*evt, b("every_time", "For a repeating event: true deletes every occurrence. Default false, only this one"))) { i, _ ->
            val e = found(i); val rep = e["repeats"] == true; val all = rep && i.flag("every_time") == true
            AssistPlan(node("calendar_delete", "id" to e["id"].toString(), "start" to e["start"].toString(), "scope" to if (all) "all" else "one"), tr("Elimina evento", "Delete event"), "${e["title"]}\n${when_(e)}" + if (!rep) "" else if (all) tr("\nTutte le volte, anche quelle passate", "\nEvery time, past ones included") else tr("\nSolo questa volta", "\nOnly this time"), listOf(Need.CALENDAR), note = if (all && rep) "Done, the user confirmed it. Every date of the series is gone, moved or changed ones included." else "") },
        AssistTool("alarm_set", "Set an alarm in the clock app.", Risk.LOCAL, listOf(s("time", "HH:MM, 24 hours", true), AssistParam("days", "array", "Repeat on these days, 1 = Monday to 7 = Sunday. Omit for once"), s("label"))) { i, f ->
            val t = i.time("time"); val d = i.days("days")
            AssistPlan(node("alarm_set", "time" to hm(t), "days" to d.joinToString(","), "label" to f.free(i.text("label"))), tr("Sveglia alle", "Alarm at") + " ${hm(t)}", if (d.isEmpty()) i.text("label").orEmpty() else d.joinToString(", ") { java.time.DayOfWeek.of(it).getDisplayName(java.time.format.TextStyle.SHORT, loc()) }) },
        AssistTool("alarm_off", "Turn off an alarm due in the next 24 hours. The clock allows nothing further away. Prefer time over label: names match only if spelled exactly.", Risk.LOCAL, listOf(e("which", "next", "time", "label", "all"), s("time", "HH:MM, 24 hours, with which=time"), s("label", "Its whole name, with which=label"))) { i, f ->
            val w = i.oneOf("which", "next", "time", "label", "all"); val t = if (w == "time") hm(i.time("time")) else null; val n = if (w == "label") i.need("label") else null
            AssistPlan(node("alarm_dismiss", "which" to w, "time" to t, "label" to n?.let(f::free)), if (w == "all") tr("Sveglie disattivate", "Alarms turned off") else tr("Sveglia disattivata", "Alarm turned off"), t ?: n.orEmpty(), note = "Done. If the alarm repeats, only its next ring is skipped: say so if it matters.") },
        AssistTool("timer_set", "Start a countdown timer.", Risk.LOCAL, listOf(n("seconds", req = true), s("label"))) { i, f ->
            val t = (i.num("seconds", 1.0..86_400.0) ?: throw BadInput("Missing input: seconds")).toInt()
            AssistPlan(node("timer_set", "seconds" to "$t", "label" to f.free(i.text("label"))), tr("Timer di", "Timer for") + " ${span(t)}", i.text("label").orEmpty()) },
        AssistTool("timer_control", "Stop, pause or resume timers that are already running. If the user did not say which one, call timer_read first: with several running, ask which.", Risk.LOCAL, listOf(e("action", "cancel", "pause", "resume"), s("label", "Title from timer_read, to act on that one only. Omit for the only one or for all"))) { i, f ->
            val m = i.oneOf("action", "cancel", "pause", "resume"); AssistPlan(node("timer_control", "op" to m, "label" to f.free(i.text("label"))), when (m) { "cancel" -> tr("Timer annullato", "Timer cancelled"); "pause" -> tr("Timer in pausa", "Timer paused"); else -> tr("Timer ripreso", "Timer resumed") }, i.text("label").orEmpty(), listOf(Need.LISTENER)) },
        AssistTool("timer_read", "List the running and paused timers, with the time left. The clock hides the title of paused ones.", Risk.READ, emptyList()) { _, _ -> AssistPlan(node("timer_read", "var" to OUT), tr("Letti i timer", "Read the timers"), needs = listOf(Need.LISTENER)) },
        AssistTool("contact_find", "Look up a person in the contacts to get phone numbers.", Risk.READ, listOf(s("name", req = true))) { i, f ->
            AssistPlan(node("contact_find", "query" to f.free(i.need("name")), "by" to "name", "give" to "list", "var" to OUT), tr("Cercato nei contatti", "Searched the contacts"), i.need("name"), listOf(Need.CONTACTS)) },
        AssistTool("call", "Start a phone call. The app asks the user to confirm.", Risk.ASK, listOf(s("number", req = true), s("name", "Who it is"), b("speaker"))) { i, _ ->
            val t = i.need("number"); if (!t.matches(Regex("""[+*#\d][\d\s().*#/-]{1,30}"""))) throw BadInput("number must be a phone number"); AssistPlan(node("call", "number" to t, "speaker" to (i.flag("speaker") ?: false).toString()), tr("Chiama", "Call") + " ${i.text("name") ?: t}", if (i.text("name") != null) t else "", listOf(Need.CALL), leaves = true) },
        AssistTool("call_end", "Hang up the current call, or reject one that is ringing.", Risk.LOCAL, emptyList()) { _, _ -> AssistPlan(node("call_reject"), tr("Chiamata chiusa", "Call ended"), needs = listOf(Need.PHONE)) },
        AssistTool("send_message", "Send a text message. The app asks the user to confirm. Use the channel the user names, otherwise whatsapp.", Risk.ASK, listOf(e("channel", "whatsapp", "sms"), s("number", "Phone number, with country code if known", true), s("name", "Who it is"), s("text", req = true))) { i, f ->
            val t = i.need("text"); val to = i.need("number"); if (!to.matches(Regex("""\+?[\d\s().-]{3,30}"""))) throw BadInput("number must be a single phone number"); val who = i.text("name")?.let { "$it ($to)" } ?: to
            if (i.oneOf("channel", "whatsapp", "sms") == "sms") AssistPlan(node("sms_send", "number" to to, "text" to f.free(t)), tr("SMS a", "SMS to") + " $who", t, listOf(Need.SMS_TX))
            else AssistPlan(node("whatsapp", "number" to to, "text" to f.free(t), "auto" to canPress().toString(), "back" to "false"), tr("WhatsApp a", "WhatsApp to") + " $who", t, note = if (canPress()) "" else "The chat is open with the text ready: the user has to press Send.", leaves = true) },
        AssistTool("email_compose", "Open the mail app with a draft. The user sends it.", Risk.LOCAL, listOf(s("to", "Email address, if known"), s("subject"), s("body"))) { i, f ->
            AssistPlan(node("email_compose", "to" to f.free(i.text("to")), "subject" to f.free(i.text("subject")), "body" to f.free(i.text("body"))), tr("Email preparata", "Email draft ready"), i.text("subject").orEmpty(), note = "The draft is open: the user has to press Send.", leaves = true) },
        AssistTool("open_app", "Open an installed app by name.", Risk.LOCAL, listOf(s("name", req = true))) { i, _ ->
            val (l, p) = app(i.need("name")); AssistPlan(node("app_launch", "app" to p), tr("Aperta", "Opened") + " $l", leaves = true) },
        AssistTool("volume", "Change a volume.", Risk.LOCAL, listOf(e("action", "set", "up", "down", "mute", "unmute"), AssistParam("stream", "string", "Default music", false, listOf("music", "ring", "notif", "alarm", "call")), n("level", "0-100, only with set"))) { i, _ ->
            val m = i.oneOf("action", "set", "up", "down", "mute", "unmute"); val v = i.num("level", 0.0..100.0); if (m == "set" && v == null) throw BadInput("Missing input: level")
            val st = i.text("stream")?.let { i.oneOf("stream", "music", "ring", "notif", "alarm", "call") } ?: "music"
            AssistPlan(node("volume", "stream" to st, "mode" to m, "level" to num(v), "ui" to "true"), when (m) { "set" -> tr("Volume al", "Volume at") + " ${num(v)}%"; "up" -> tr("Volume alzato", "Volume up"); "down" -> tr("Volume abbassato", "Volume down"); "mute" -> tr("Audio silenziato", "Muted"); else -> tr("Audio riattivato", "Unmuted") }) },
        AssistTool("ringer", "Set the ringer to sound, vibrate or silent.", Risk.LOCAL, listOf(e("mode", "normal", "vibrate", "silent"))) { i, _ ->
            val m = i.oneOf("mode", "normal", "vibrate", "silent"); AssistPlan(node("ringer_mode", "mode" to m), when (m) { "normal" -> tr("Suoneria attiva", "Ringer on"); "vibrate" -> tr("Solo vibrazione", "Vibrate only"); else -> tr("Silenzioso", "Silent") }, needs = listOf(Need.DND)) },
        AssistTool("do_not_disturb", "Turn Do Not Disturb on or off.", Risk.LOCAL, listOf(b("on", req = true))) { i, _ ->
            val on = i.flag("on") ?: throw BadInput("Missing input: on"); AssistPlan(node("dnd", "mode" to if (on) "priority" else "off"), tr("Non disturbare", "Do Not Disturb") + ": ${onOff(on)}", needs = listOf(Need.DND)) },
        AssistTool("brightness", "Set the screen brightness, or make it automatic.", Risk.LOCAL, listOf(n("level", "1-100. Omit for automatic"))) { i, _ ->
            val v = i.num("level", 0.0..100.0); AssistPlan(node("brightness", "mode" to if (v == null) "auto" else "set", "level" to num(v)), if (v == null) tr("Luminosità automatica", "Automatic brightness") else tr("Luminosità al", "Brightness at") + " ${num(v)}%", needs = listOf(Need.WRITE_SETTINGS)) },
        AssistTool("media", "Control the music or video that is playing.", Risk.LOCAL, listOf(e("command", "play", "pause", "next", "prev", "stop"))) { i, _ ->
            val m = i.oneOf("command", "play", "pause", "next", "prev", "stop"); AssistPlan(node("media_control", "command" to m), when (m) { "play" -> tr("Riproduzione", "Playing"); "pause" -> tr("In pausa", "Paused"); "next" -> tr("Traccia successiva", "Next track"); "prev" -> tr("Traccia precedente", "Previous track"); else -> tr("Fermato", "Stopped") }) },
        AssistTool("sounds_stop", "Stop sounds and speech started by AutoDroid macros. For music use media.", Risk.LOCAL, emptyList()) { _, _ -> AssistPlan(node("sound_stop"), tr("Suoni fermati", "Sounds stopped")) },
        AssistTool("phone_switch", "Turn a phone setting on or off.", Risk.LOCAL, listOf(e("what", "wifi", "bluetooth", "mobile_data", "airplane", "battery_saver", "location", "dark_theme", "auto_rotate"), b("on", req = true))) { i, _ ->
            val w = i.oneOf("what", "wifi", "bluetooth", "mobile_data", "airplane", "battery_saver", "location", "dark_theme", "auto_rotate"); val on = i.flag("on") ?: throw BadInput("Missing input: on")
            val (type, l) = when (w) { "wifi" -> "wifi" to "Wi-Fi"; "bluetooth" -> "bluetooth_toggle" to "Bluetooth"; "mobile_data" -> "mobile_data" to tr("Dati mobili", "Mobile data"); "airplane" -> "airplane_set" to tr("Modalità aereo", "Airplane mode")
                "battery_saver" -> "battery_saver_set" to tr("Risparmio energetico", "Battery saver"); "location" -> "location_mode" to tr("Posizione", "Location"); "dark_theme" -> "dark_theme_set" to tr("Tema scuro", "Dark theme"); else -> "auto_rotate" to tr("Rotazione automatica", "Auto-rotate") }
            val ok = direct(w); AssistPlan(node(type, "state" to if (on) "on" else "off"), if (ok) "$l: ${onOff(on)}" else tr("Aperta la schermata", "Opened the screen") + ": $l", if (ok) "" else tr("Android fa premere questo interruttore solo a te", "Android only lets you flip this switch"), if (w == "auto_rotate") listOf(Need.WRITE_SETTINGS) else emptyList(), if (ok) "" else PANEL, leaves = !ok) },
        AssistTool("open_settings", "Open a page of the Android settings.", Risk.LOCAL, listOf(AssistParam("page", "string", "", true, pages.keys.toList()))) { i, _ ->
            val p = i.oneOf("page", *pages.keys.toTypedArray()); AssistPlan(node("intent_send", "target" to "activity", "action" to "android.settings.${pages[p]}"), tr("Aperte le impostazioni", "Opened settings"), leaves = true) },
        AssistTool("lock_screen", "Turn the screen off and lock the phone.", Risk.LOCAL, emptyList()) { _, _ -> AssistPlan(node("screen_power", "state" to "off"), tr("Schermo spento", "Screen off"), needs = listOf(Need.A11Y)) },
        AssistTool("web_search", "Open a web search in the browser. Only when the user wants to see web results.", Risk.LOCAL, listOf(s("query", req = true))) { i, f ->
            AssistPlan(node("open_url", "url" to f.free("https://www.google.com/search?q=" + java.net.URLEncoder.encode(i.need("query"), "UTF-8"))), tr("Cercato sul web", "Searched the web"), i.need("query"), leaves = true) },
        AssistTool("navigate", "Open the maps app with directions to a place.", Risk.LOCAL, listOf(s("destination", req = true), AssistParam("mode", "string", "Default driving", false, listOf("driving", "walking", "bicycling", "transit")))) { i, f ->
            val m = i.text("mode")?.let { i.oneOf("mode", "driving", "walking", "bicycling", "transit") } ?: "driving"
            AssistPlan(node("open_url", "url" to f.free("https://www.google.com/maps/dir/?api=1&destination=" + java.net.URLEncoder.encode(i.need("destination"), "UTF-8") + "&travelmode=$m")), tr("Indicazioni per", "Directions to") + " ${i.need("destination")}", leaves = true) },
        AssistTool("weather", "Weather where the user is.", Risk.READ, listOf(e("day", "now", "today", "tomorrow"))) { i, _ ->
            AssistPlan(node("weather_get", "day" to i.oneOf("day", "now", "today", "tomorrow"), "give" to "text", "var" to OUT), tr("Letto il meteo", "Checked the weather"), needs = listOf(Need.LOCATION)) },
        AssistTool("notifications_read", "Read the notifications currently on the phone, including unread messages.", Risk.READ, listOf(s("app", "Only this app"), s("contains", "Only if the title or text contains this"))) { i, f ->
            AssistPlan(node("notif_list", "app" to i.text("app")?.let { app(it).second }, "mode" to "contains", "filter" to f.free(i.text("contains")), "var" to OUT), tr("Lette le notifiche", "Read the notifications"), needs = listOf(Need.LISTENER)) },
        AssistTool("notification_reply", "Reply to a message through its notification. The app asks the user to confirm.", Risk.ASK, listOf(s("app", req = true), s("sender", "Name in the notification title", true), s("text", req = true))) { i, f ->
            val (l, p) = app(i.need("app")); val w = i.need("sender"); AssistPlan(node("notif_reply", "text" to f.free(i.need("text")), "which" to "last", "app" to p, "mode" to "contains", "filter" to f.free(w)), tr("Rispondi a", "Reply to") + " $w ($l)", i.need("text"), listOf(Need.LISTENER)) },
        AssistTool("notifications_clear", "Dismiss notifications. Without app and contains, all of them.", Risk.LOCAL, listOf(s("app", "Only this app"), s("contains", "Only if the title or text contains this"))) { i, f ->
            val a = i.text("app")?.let { app(it) }; AssistPlan(node("notif_dismiss", "which" to "all", "app" to a?.second, "mode" to "contains", "filter" to f.free(i.text("contains"))), tr("Notifiche eliminate", "Notifications dismissed"), listOfNotNull(a?.first, i.text("contains")).joinToString(", "), listOf(Need.LISTENER)) },
        AssistTool("take_photo", "Take a photo and save it.", Risk.LOCAL, listOf(e("camera", "back", "front"))) { i, _ ->
            AssistPlan(node("photo_take", "camera" to i.oneOf("camera", "back", "front")), tr("Foto scattata", "Photo taken"), needs = listOf(Need.CAMERA, Need.OVERLAY)) },
        AssistTool("copy_text", "Copy a text to the clipboard.", Risk.LOCAL, listOf(s("text", req = true))) { i, f -> AssistPlan(node("clipboard_set", "text" to f.free(i.need("text"))), tr("Copiato negli appunti", "Copied to the clipboard"), i.need("text")) },
        AssistTool("phone_status", "Battery, charging, connection and sound state of the phone.", Risk.READ, emptyList()) { _, _ ->
            AssistPlan(node("var_set", "var" to OUT, "type" to "text", "value" to "battery {battery}%, charging: {power}, ringer: {ringer_mode}, wifi: {ssid}, airplane mode: {airplane}, battery saver: {battery_saver}"), tr("Letto lo stato del telefono", "Read the phone's status")) },
        AssistTool("run_macro", "Run one of the user's own AutoDroid macros, by name.", Risk.LOCAL, listOf(s("name", req = true))) { i, _ ->
            val (l, id) = bestApp(i.need("name"), macros()) ?: throw BadInput("No macro has this name. Macros: " + macros().joinToString { it.first }.take(1500)); AssistPlan(node("macro_run", "macro" to id, "wait" to "false", "constraints" to "false"), tr("Avviata la macro", "Started the macro") + " «$l»") },
        AssistTool("macro_control", "Stop a running AutoDroid macro, or enable or disable one.", Risk.LOCAL, listOf(e("action", *macroActs), s("name", "Omit only with stop, to stop every running macro"))) { i, _ ->
            val m = i.oneOf("action", *macroActs); val x = if (m == "stop" && i.text("name") == null) null else bestApp(i.need("name"), macros()) ?: throw BadInput("No macro has this name. Macros: " + macros().joinToString { it.first }.take(1500))
            AssistPlan(if (m == "stop") node("macro_cancel", "which" to if (x == null) "all" else "one", "macro" to x?.second) else node("macro_enable", "macro" to x!!.second, "state" to if (m == "enable") "on" else "off"),
                when (m) { "stop" -> if (x == null) tr("Macro interrotte", "Macros stopped") else tr("Macro interrotta", "Macro stopped"); "enable" -> tr("Macro attivata", "Macro enabled"); else -> tr("Macro disattivata", "Macro disabled") }, x?.first.orEmpty()) },
    )
}
