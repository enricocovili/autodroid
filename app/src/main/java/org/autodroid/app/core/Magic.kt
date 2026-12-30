package org.autodroid.app.core

import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import kotlinx.serialization.json.JsonElement

/** Contesto di una esecuzione: evento scatenante, variabili locali, iteratori dei cicli. */
class Scope(
    val macro: Macro? = null,
    val event: Event? = null,
    val locals: MutableMap<String, JsonElement> = java.util.concurrent.ConcurrentHashMap(macro?.locals ?: emptyMap()),
    val iter: Map<String, Any?> = emptyMap(),
    val trace: RunTrace? = null,
    /** Blocco in esecuzione: raccoglie i dati per lo storico. */ val step: Step? = null,
) {
    fun with(extra: Map<String, Any?>) = Scope(macro, event, locals, iter + extra, trace, step)
    fun withEvent(e: Event) = Scope(macro, e, locals, iter, trace, step)
    fun at(s: Step) = Scope(macro, event, locals, iter, trace, s)
}

/** Testo magico: {battery}, {v=nome[chiave]}, {eval=1+{v=x}}, {date=HH:mm}. */
object Magic {
    /** Valori di sistema; impostato dall'app, sostituito nei test. */
    @Volatile var system: (String) -> Any? = { null }
    @Volatile var global: (String) -> JsonElement? = { null }

    fun resolve(s: String, scope: Scope): String {
        if ('{' !in s) return s
        val out = StringBuilder(); var i = 0
        while (i < s.length) {
            if (s[i] == '{') {
                val end = matchBrace(s, i)
                if (end > 0) {
                    val v = token(s.substring(i + 1, end), scope)
                    if (v !== Unknown) { out.append(v.show()); i = end + 1; continue }
                }
            }
            out.append(s[i++])
        }
        return out.toString()
    }

    /** Segnaposto non riconosciuto: resta nel testo com'è (così il JSON scritto a mano funziona). */
    object Unknown

    fun variable(ref: String, scope: Scope): Any? {
        val name = ref.substringBefore('[').substringBefore('.').trim()
        val rest = ref.trim().drop(name.length)
        val root = (scope.locals[name] ?: global(name))?.toValue()
        return if (rest.isEmpty()) root else root.path(resolve(rest, scope))
    }

    fun token(t: String, scope: Scope): Any? {
        val eq = t.indexOf('=')
        if (eq > 0) {
            val k = t.substring(0, eq).trim(); val arg = t.substring(eq + 1)
            when (k) {
                "v", "lv" -> return variable(arg, scope)
                "ai" -> return scope.iter["ai:" + arg.substringBefore(':').trim()] ?: ""
                "eval" -> return runCatching { eval(arg, scope) }.getOrElse { "[${it.message}]" }
                "size", "strlen" -> return when (val v = variable(arg, scope)) { is Map<*, *> -> v.size; is List<*> -> v.size; else -> v.show().length }.toDouble()
                "date", "time" -> return runCatching { ZonedDateTime.now().format(DateTimeFormatter.ofPattern(arg)) }.getOrElse { "[formato data]" }
                "setting_system", "setting_secure", "setting_global" -> return system(t) ?: ""
                "vjson", "lvjson" -> return variable(arg, scope).toJson().toString()
                "duration", "duration_no_secs", "duration_min_secs", "stopwatch", "stopwatch_time" -> return system("$k=${resolve(arg, scope)}") ?: Unknown
            }
            return Unknown
        }
        if (!t.matches(Regex("[A-Za-z_][A-Za-z0-9_]*"))) return Unknown
        if (scope.iter.containsKey(t)) return scope.iter[t]
        scope.event?.vars?.get(t)?.let { return it }
        when (t) { "macro_name" -> return scope.macro?.name; "macro_id" -> return scope.macro?.id; "macro_category" -> return scope.macro?.category }
        return system(t) ?: Unknown
    }

    fun eval(e: String, scope: Scope): Any? = Expr(e, { t -> token(t, scope).let { if (it === Unknown) throw ExprError("{$t} sconosciuto") else it } }, { n ->
        if (n in scope.locals || global(n) != null) variable(n, scope)
        else token(n, scope).let { if (it === Unknown) throw ExprError("Variabile '$n' inesistente") else it }
    }).eval()
}
