package org.autodroid.app.core

import kotlin.math.*

class ExprError(m: String) : Exception(m)

/**
 * Valutatore di espressioni. `{token}` e gli identificatori sono risolti come VALORI
 * e mai incollati nel testo, quindi il contenuto di una notifica non può alterare la formula.
 */
class Expr(private val src: String, private val magic: (String) -> Any?, private val variable: (String) -> Any?) {
    private var i = 0
    /** Maggiore di zero nella parte destra di && e || già decisa: si controlla la sintassi senza calcolare. */
    private var skip = 0
    private inline fun <T> skipping(on: Boolean, f: () -> T): T { if (on) skip++; try { return f() } finally { if (on) skip-- } }

    fun eval(): Any? {
        val v = or()
        ws(); if (i < src.length) throw ExprError("Carattere inatteso '${src[i]}' alla posizione ${i + 1}")
        return v
    }

    private fun ws() { while (i < src.length && src[i].isWhitespace()) i++ }
    private fun op(vararg ops: String): String? {
        ws(); for (o in ops) if (src.startsWith(o, i)) { i += o.length; return o }
        return null
    }
    private fun or(): Any? { var l = and(); while (op("||") != null) { val a = l.truthy(); val r = skipping(a) { and() }; l = a || r.truthy() }; return l }
    private fun and(): Any? { var l = cmp(); while (op("&&") != null) { val a = l.truthy(); val r = skipping(!a) { cmp() }; l = a && r.truthy() }; return l }
    private fun cmp(): Any? {
        var l = add()
        while (true) { val o = op("==", "!=", "<=", ">=", "<", ">", "=~") ?: return l; l = compare(l, o, add()) }
    }
    private fun add(): Any? {
        var l = mul()
        while (true) l = when (op("+", "-")) {
            "+" -> { val r = mul(); val a = l.numOrNull(); val b = r.numOrNull(); if (a != null && b != null) a + b else l.show() + r.show() }
            "-" -> l.num() - mul().num()
            else -> return l
        }
    }
    private fun mul(): Any? {
        var l = unary()
        while (true) l = when (op("*", "/", "%")) {
            "*" -> l.num() * unary().num(); "/" -> l.num() / unary().num(); "%" -> l.num() % unary().num()
            else -> return l
        }
    }
    private fun unary(): Any? {
        ws()
        if (i < src.length && src[i] == '!' && src.getOrNull(i + 1) != '=') { i++; return !unary().truthy() }
        if (op("-") != null) return -unary().num()
        return pow()
    }
    private fun pow(): Any? { val b = atom(); return if (op("^") != null) b.num().pow(unary().num()) else b }
    private fun atom(): Any? {
        ws(); if (i >= src.length) throw ExprError("Espressione incompleta")
        val c = src[i]
        if (c == '(') { i++; val v = or(); if (op(")") == null) throw ExprError("Manca ')'"); return v }
        if (c == '"' || c == '\'') {
            val sb = StringBuilder(); i++
            while (i < src.length && src[i] != c) { if (src[i] == '\\' && i + 1 < src.length) i++; sb.append(src[i++]) }
            if (i >= src.length) throw ExprError("Virgolette non chiuse"); i++
            return if (skip > 0) 1.0 else sb.toString()
        }
        if (c == '{') {
            val end = matchBrace(src, i); if (end < 0) throw ExprError("Manca '}'")
            val t = src.substring(i + 1, end); i = end + 1
            if (skip > 0) return 1.0
            return magic(t).let { v -> if (v is String) v.toDoubleOrNull() ?: v else v }
        }
        if (c.isDigit() || c == '.') {
            val s = i; while (i < src.length && (src[i].isDigit() || src[i] == '.')) i++
            return src.substring(s, i).toDoubleOrNull() ?: throw ExprError("Numero non valido")
        }
        if (c.isLetter() || c == '_') {
            val s = i; while (i < src.length && (src[i].isLetterOrDigit() || src[i] == '_')) i++
            val name = src.substring(s, i)
            if (op("(") != null) {
                val args = ArrayList<Any?>()
                if (op(")") == null) { do args.add(or()) while (op(",") != null); if (op(")") == null) throw ExprError("Manca ')'") }
                return if (skip > 0) 1.0 else call(name.lowercase(), args)
            }
            if (skip > 0) return 1.0
            return when (name.lowercase()) { "true" -> true; "false" -> false; "pi" -> PI; "null" -> null; else -> variable(name) }
        }
        throw ExprError("Carattere inatteso '$c' alla posizione ${i + 1}")
    }

    private fun call(f: String, a: List<Any?>): Any? {
        fun n(k: Int) = a.getOrNull(k).num()
        fun s(k: Int) = a.getOrNull(k).show()
        return when (f) {
            "abs" -> abs(n(0))
            "round" -> { val m = 10.0.pow(if (a.size > 1) n(1) else 0.0); floor(n(0) * m + .5) / m }
            "floor" -> floor(n(0)); "ceil" -> ceil(n(0)); "sqrt" -> sqrt(n(0)); "ln" -> ln(n(0)); "log" -> log10(n(0))
            "sin" -> sin(n(0)); "cos" -> cos(n(0)); "tan" -> tan(n(0)); "exp" -> exp(n(0))
            "min" -> a.minOf { it.num() }; "max" -> a.maxOf { it.num() }
            "random" -> if (a.size < 2) Math.random() else floor(n(0) + Math.random() * (n(1) - n(0) + 1))
            "if" -> if (a.getOrNull(0).truthy()) a.getOrNull(1) else a.getOrNull(2)
            "len", "size" -> when (val v = a.getOrNull(0)) { is Map<*, *> -> v.size; is List<*> -> v.size; else -> v.show().length }.toDouble()
            "upper" -> s(0).uppercase(); "lower" -> s(0).lowercase(); "trim" -> s(0).trim()
            "contains" -> when (val v = a.getOrNull(0)) { is List<*> -> v.any { looseEq(it, a.getOrNull(1)) }; is Map<*, *> -> s(1) in v.keys; else -> v.show().contains(s(1), true) }
            "startswith" -> s(0).startsWith(s(1)); "endswith" -> s(0).endsWith(s(1))
            "indexof" -> s(0).indexOf(s(1)).toDouble()
            "replace" -> s(0).replace(s(1), s(2))
            "substr" -> s(0).drop(n(1).toInt().coerceAtLeast(0)).let { if (a.size > 2) it.take(n(2).toInt().coerceAtLeast(0)) else it }
            "regex" -> Regex(s(1)).find(s(0))?.let { m -> m.groupValues.getOrNull(if (a.size > 2) n(2).toInt() else 0) } ?: ""
            "split" -> s(0).split(s(1)); "join" -> (a.getOrNull(0) as? List<*>).orEmpty().joinToString(s(1)) { it.show() }
            "get" -> a.getOrNull(0).path(s(1)); "json" -> parseValue(s(0))
            "num" -> a.getOrNull(0).num(); "str" -> s(0); "int" -> truncate(n(0))
            "now" -> System.currentTimeMillis() / 1000.0
            else -> throw ExprError("Funzione sconosciuta: $f")
        }
    }
}

fun matchBrace(s: String, open: Int): Int {
    var d = 0
    for (k in open until s.length) { if (s[k] == '{') d++ else if (s[k] == '}' && --d == 0) return k }
    return -1
}

fun Any?.numOrNull(): Double? = when (this) { is Number -> toDouble(); is Boolean -> if (this) 1.0 else 0.0; is String -> trim().toDoubleOrNull(); else -> null }
fun Any?.num(): Double = numOrNull() ?: throw ExprError("'${show()}' non è un numero")
fun Any?.truthy(): Boolean = when (this) { null -> false; is Boolean -> this; is Number -> toDouble() != 0.0; is String -> isNotEmpty() && this != "false" && this != "0"; else -> true }
fun looseEq(a: Any?, b: Any?): Boolean {
    if (a is Boolean || b is Boolean) return a.show().equals(b.show(), true) || (a.numOrNull() != null && a.numOrNull() == b.numOrNull())
    val x = a.numOrNull(); val y = b.numOrNull()
    return if (x != null && y != null) x == y else a.show() == b.show()
}
fun compare(l: Any?, o: String, r: Any?): Boolean {
    val a = l.numOrNull(); val b = r.numOrNull()
    val c = if (a != null && b != null) a.compareTo(b) else l.show().compareTo(r.show())
    return when (o) {
        "==" -> looseEq(l, r); "!=" -> !looseEq(l, r)
        "<" -> c < 0; ">" -> c > 0; "<=" -> c <= 0; ">=" -> c >= 0
        "contains" -> l.show().contains(r.show(), true)
        "=~" -> Regex(r.show()).containsMatchIn(l.show())
        else -> false
    }
}

/** Confronto testuale usato da trigger e vincoli. Filtro vuoto = qualsiasi testo. */
fun textMatch(mode: String, text: String, filter: String): Boolean = filter.isEmpty() || when (mode) {
    "equals" -> text.equals(filter, true)
    "starts" -> text.startsWith(filter, true)
    "ends" -> text.endsWith(filter, true)
    "excludes" -> !text.contains(filter, true)
    "regex" -> runCatching { Regex(filter, RegexOption.IGNORE_CASE).containsMatchIn(text) }.getOrDefault(false)
    else -> text.contains(filter, true)
}
