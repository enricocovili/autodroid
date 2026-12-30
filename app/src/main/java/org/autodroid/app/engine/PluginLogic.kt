package org.autodroid.app.engine

import kotlinx.serialization.json.JsonPrimitive
import org.autodroid.app.core.*

// Protocollo dei plugin Tasker/Locale, senza import Android: tutto coperto da test.
// Nomi e valori da android-plugin-api-for-locale (Intent.java) e da TaskerPlugin.java.

object Tasker {
    private const val L = "com.twofortyfouram.locale.intent"; private const val T = "net.dinglisch.android.tasker"
    const val EDIT_SETTING = "$L.action.EDIT_SETTING"; const val FIRE_SETTING = "$L.action.FIRE_SETTING"
    const val EDIT_CONDITION = "$L.action.EDIT_CONDITION"; const val QUERY_CONDITION = "$L.action.QUERY_CONDITION"; const val REQUEST_QUERY = "$L.action.REQUEST_QUERY"
    const val EDIT_EVENT = "$T.ACTION_EDIT_EVENT"
    const val BUNDLE = "$L.extra.BUNDLE"; const val BLURB = "$L.extra.BLURB"; const val ACTIVITY = "$L.extra.ACTIVITY"; const val BREADCRUMB = "$L.extra.BREADCRUMB"
    const val VARIABLES = "$T.extras.VARIABLES"; const val HOST_CAPABILITIES = "$T.extras.HOST_CAPABILITIES"; const val REPLACE_KEYS = "$T.extras.VARIABLE_REPLACE_KEYS"
    const val JSON_KEYS = "$T.JSON_ENCODED_KEYS"; const val RELEVANT_VARIABLES = "$T.RELEVANT_VARIABLES"; const val REQUESTED_TIMEOUT = "$T.extras.REQUESTED_TIMEOUT"
    const val COMPLETION_INTENT = "$T.extras.COMPLETION_INTENT"; const val RESULT_CODE = "$T.extras.RESULT_CODE"; const val PASS_THROUGH = "$T.extras.PASS_THROUGH_DATA"
    const val HINTS = "$T.extras.HINTS"; const val HINT_TIMEOUT = ".hints.TIMEOUT"
    /** Metadato di un servizio che accetta di essere collegato, e avviso al plugin che lo è: così non deve andare in primo piano. */
    const val META_CAN_BIND = "canBind"; const val CAN_BIND = "$T.EXTRA_CAN_BIND_FIRE_SETTING"
    /** Tutte le estensioni: valori restituiti (2, 4), sostituzione all'avvio (8), nomi delle variabili (16), attesa (32), dati degli eventi (64), JSON (128). */
    const val CAPABILITIES = 254

    // Esiti di FIRE_SETTING. OK è anche il valore iniziale: i plugin Locale non impostano nulla.
    const val OK = -1; const val MINOR = 1; const val FAILED = 2; const val PENDING = 3; const val UNKNOWN = 4; const val PLUGIN_FIRST = 10
    // Esiti di QUERY_CONDITION.
    const val SATISFIED = 16; const val UNSATISFIED = 17; const val COND_UNKNOWN = 18
}

/** Risposta di un plugin; i nomi in [vars] sono senza «%». */
class PluginReply(val code: Int, val vars: Map<String, Any?> = emptyMap()) {
    /** Null se l'azione è riuscita, altrimenti il motivo dato dal plugin. */
    val error: String? get() = when (code) { Tasker.OK, Tasker.MINOR -> null
        else -> vars["errmsg"].show().ifBlank { if (code == Tasker.UNKNOWN) tr("Il plugin non ha indicato l'esito", "The plugin did not report a result") else tr("Il plugin ha segnalato un errore", "The plugin reported an error") + " (${vars["err"].show().ifBlank { "$code" }})" }.take(500) }
    /** Vero o falso; null se il plugin non lo sa, non risponde o dà un codice sconosciuto. */
    val satisfied: Boolean? get() = when (code) { Tasker.SATISFIED -> true; Tasker.UNSATISFIED -> false; else -> null }
}

/** Valori restituiti: solo testo, numeri ed elenchi, con limiti perché arrivano da un'altra app. */
fun pluginVars(raw: Map<String, Any?>): Map<String, Any?> {
    fun cut(v: Any?): Any? = when (v) { is String -> v.take(100_000); is Boolean -> v; is Long -> if (v in -(1L shl 53)..(1L shl 53)) v.toDouble() else v.toString(); is Float -> v.toString().toDouble(); is Number -> v.toDouble(); else -> null }
    val out = LinkedHashMap<String, Any?>()
    for ((k, v) in raw) {
        if (out.size >= 200) break
        val name = k.trimStart('%').take(100); if (name.isEmpty()) continue
        out[name] = when (v) { is Array<*> -> v.take(1000).map(::cut); is List<*> -> v.take(1000).map(::cut); else -> cut(v) ?: continue }
    }
    return out
}

/** Nomi dichiarati con RELEVANT_VARIABLES: «%nome\netichetta\ndescrizione». */
fun relevantNames(l: List<String?>): List<String> = l.mapNotNull { s -> s?.substringBefore('\n')?.trim()?.trimStart('%')?.takeIf { it.matches(Regex("""[\w()#]{1,60}""")) } }.distinct().take(60)

private val percent = Regex("""%([\p{L}\p{N}_]+)""")

/**
 * Sostituisce testo magico `{…}` e variabili `%nome` nei soli campi indicati dal plugin.
 * Una passata sola: il testo di una notifica che contiene «%password» non deve diventare il valore di quella variabile.
 * Una variabile inesistente resta scritta com'è, come in Tasker.
 */
fun pluginReplace(bundle: Map<String, Any?>, scope: Scope): Map<String, Any?> {
    val keys = (bundle[Tasker.REPLACE_KEYS] as? String).orEmpty().split(" ").filter { it.isNotEmpty() }.toSet(); if (keys.isEmpty()) return bundle - Tasker.REPLACE_KEYS
    val json = (bundle[Tasker.JSON_KEYS] as? String).orEmpty().split(" ").toSet()
    fun text(s: String, inJson: Boolean): String {
        val out = StringBuilder(); var i = 0
        fun put(v: Any?) { out.append(v.show().let { if (inJson) JsonPrimitive(it).toString().drop(1).dropLast(1) else it }) }
        while (i < s.length) {
            if (s[i] == '{') { val end = matchBrace(s, i); if (end > 0) { val v = Magic.token(s.substring(i + 1, end), scope); if (v !== Magic.Unknown) { put(v); i = end + 1; continue } } }
            else if (s[i] == '%') { val m = percent.matchAt(s, i); if (m != null) { val v = Magic.variable(m.groupValues[1], scope); if (v == null) out.append(m.value) else put(v); i = m.range.last + 1; continue } }
            out.append(s[i++])
        }
        return out.toString()
    }
    return (bundle - Tasker.REPLACE_KEYS).mapValues { (k, v) -> if (k !in keys) v else when (v) {
        is String -> text(v, k in json)
        is Array<*> -> if (v.javaClass.componentType == String::class.java) v.map { (it as String?)?.let { s -> text(s, k in json) } }.toTypedArray() else v
        is List<*> -> v.map { if (it is String) text(it, k in json) else it }
        else -> v
    } }
}

/** Attesa in millisecondi: quella scritta dall'utente, altrimenti quella chiesta dal plugin; 0 = non attendere. */
fun pluginWait(seconds: Double?, requested: Int): Long = if (seconds != null) (seconds.coerceIn(0.0, 3600.0) * 1000).toLong() else if (requested > 0) requested.toLong().coerceIn(1000, 3_600_000) else 30_000

/** Stato di una condizione sorvegliata. «Sconosciuto» lascia l'ultimo valore noto; senza un valore noto vale non soddisfatta, come chiede il protocollo. */
class PluginState {
    private var last: Boolean? = null
    /** Ritorna on/off se lo stato è cambiato; il primo controllo fa solo da riferimento. */
    @Synchronized fun push(now: Boolean?): String? { val old = last; last = now ?: old ?: false; return if (old == null || old == last) null else if (last == true) "on" else "off" }
}

/** REQUEST_QUERY può arrivare da qualsiasi app: ogni plugin ha [burst] richieste subito e poi una ogni [everyMs]. */
class PluginGate(private val burst: Int = 10, private val everyMs: Long = 2000) {
    private class Bucket(var tokens: Double, var at: Long, var later: Boolean = false)
    private val buckets = HashMap<String, Bucket>()
    /** 0 = subito; maggiore di 0 = una volta sola fra tanti millisecondi, poi chiamare [ran]; null = scarta. Solo per gli stati ([state]) si può rimandare: conta il valore più recente. */
    @Synchronized fun ask(key: String, state: Boolean, now: Long): Long? {
        val b = buckets.getOrPut(key) { Bucket(burst.toDouble(), now) }
        b.tokens = (b.tokens + (now - b.at).coerceAtLeast(0).toDouble() / everyMs).coerceAtMost(burst.toDouble()); b.at = now
        if (b.tokens >= 1) { b.tokens -= 1; return 0 }
        if (!state || b.later) return null
        b.later = true; return ((1 - b.tokens) * everyMs).toLong() + 1
    }
    @Synchronized fun ran(key: String, now: Long) { buckets[key]?.let { it.later = false; it.tokens = 0.0; it.at = now } }
}
