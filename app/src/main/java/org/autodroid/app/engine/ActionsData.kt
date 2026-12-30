package org.autodroid.app.engine

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.os.PersistableBundle
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import org.autodroid.app.core.*
import org.autodroid.app.engine.Kit.action
import org.autodroid.app.engine.Kit.ctx
import org.autodroid.app.engine.Kit.required
import org.autodroid.app.engine.Kit.save
import org.autodroid.app.engine.Kit.sys

/** Leggi-modifica-scrivi senza perdite quando più macro toccano la stessa variabile. */
private val varLock = Mutex()
private val MATH1 = setOf("abs")

internal fun dataActions() {
    val c = Cat.DATA; val target = Field("var", "Variabile", "Variable", FT.VAR)
    action("var_set", c, "Imposta variabile", "Set variable", target, choice("type", "Tipo", "Type", "auto|Automatico|Automatic", "text|Testo|Text", "number|Numero|Number", "expr|Risultato di un'espressione|Expression result", "bool|Vero o falso|True or false", "invert|Inverti vero/falso|Invert true/false"),
        multi("value", "Valore", "Value", showIf = "type" to setOf("auto", "text", "number", "bool")), Field("expr", "Espressione", "Expression", FT.EXPR, hint = "{battery} * 2 + x", showIf = "type" to setOf("expr"))) { a ->
        if (a.raw("var").isBlank()) fail(tr("Scegli la variabile", "Choose the variable"))
        a.save(when (a["type"]) {
            "text" -> a["value"]; "number" -> { val s = a["value"].trim(); if (s.isEmpty()) fail(tr("Manca il valore", "Missing value")); s.replace(',', '.').toDoubleOrNull() ?: a.num("value") }
            "expr" -> Magic.eval(a.raw("expr").ifBlank { fail(tr("Manca l'espressione", "Missing expression")) }, a.scope); "bool" -> a["value"].trim().lowercase() in setOf("true", "1", "vero", "sì", "si", "yes", "on"); "invert" -> !Magic.variable(a.raw("var"), a.scope).truthy()
            else -> parseValue(a["value"])
        } ?: "")
    }
    action("var_math", c, "Calcola su una variabile", "Change a number", target, choice("op", "Operazione", "Operation", "add|Aggiungi|Add", "sub|Sottrai|Subtract", "mul|Moltiplica|Multiply", "div|Dividi|Divide", "mod|Resto della divisione|Remainder", "pow|Potenza|Power", "min|Limita al massimo a|At most", "max|Almeno|At least", "round|Arrotonda a N decimali|Round to N decimals", "abs|Togli il segno|Absolute value"),
        numb("value", "Valore", "Value", "1", showIf = "op" to setOf("add", "sub", "mul", "div", "mod", "pow", "min", "max", "round"))) { a ->
        if (a.raw("var").isBlank()) fail(tr("Scegli la variabile", "Choose the variable")); val op = a["op"]; val v = if (op in MATH1) 0.0 else a.num("value")
        varLock.withLock { a.save(mathOp(op, Magic.variable(a.raw("var"), a.scope).let { if (it == null || it == "") 0.0 else it.num() }, v)) }
    }
    action("var_delete", c, "Elimina variabile", "Delete variable", target) { a -> if (a.raw("var").isBlank()) fail(tr("Scegli la variabile", "Choose the variable")); a.save(null) }
    action("array", c, "Elenchi e dizionari", "Lists and dictionaries", target, choice("op", "Operazione", "Operation", *Arrays.ops), text("key", "Posizione (da 0) o chiave", "Position (from 0) or key", showIf = "op" to Arrays.keyOps), multi("value", "Valore o separatore", "Value or separator", showIf = "op" to Arrays.valueOps), Field("out", "Risultato nella variabile", "Result to variable", FT.VAR, showIf = "op" to Arrays.outOps)) { a ->
        if (a.raw("var").isBlank()) fail(tr("Scegli la variabile", "Choose the variable")); val op = a["op"]; val v: Any? = if (op == "join") a["value"] else parseValue(a["value"])
        varLock.withLock { val (n, out) = Arrays.run(Magic.variable(a.raw("var"), a.scope), op, a["key"], v); if (n != null) a.save(n); if (op in Arrays.outOps) a.save(out ?: "", "out") }
    }
    action("json_parse", c, "Leggi JSON", "Parse JSON", multi("text", "Testo JSON", "JSON text", hint = "{v=risposta}"), text("path", "Percorso (vuoto = tutto)", "Path (empty = everything)", hint = "data.items[0].name"), variable()) { a ->
        val t = a["text"]; val v = try { Json.parseToJsonElement(t).toValue() } catch (e: Exception) { fail(tr("Il testo non è JSON valido", "The text is not valid JSON") + ": ${t.take(60)}") }
        val p = a["path"].trim(); val r = if (p.isEmpty()) v else v.path(p.removePrefix("$")) ?: fail(tr("Percorso non trovato", "Path not found") + ": $p"); a.save(r ?: "")
    }
    action("text_op", c, "Modifica testo", "Text manipulation", multi("text", "Testo", "Text"), choice("op", "Operazione", "Operation", *TextOps.ops), text("p1", "Cerca, separatore, posizione o lunghezza", "Find, separator, position or length", showIf = "op" to TextOps.p1Ops), text("p2", "Sostituisci con, gruppo o quanti caratteri", "Replace with, group or character count", showIf = "op" to TextOps.p2Ops), variable()) { a -> a.save(TextOps.run(a["op"], a["text"], a["p1"], a["p2"])) }
    action("clipboard_set", c, "Copia negli appunti", "Copy to clipboard", multi("text", "Testo", "Text"), flag("secret", "Contenuto riservato (non mostrare l'anteprima)", "Sensitive content (hide preview)")) { a ->
        val d = ClipData.newPlainText("AutoDroid", a["text"]); if (a.bool("secret")) d.description.extras = PersistableBundle().apply { putBoolean(if (android.os.Build.VERSION.SDK_INT >= 33) ClipDescription.EXTRA_IS_SENSITIVE else "android.content.extra.IS_SENSITIVE", true) }
        sys<ClipboardManager>().setPrimaryClip(d)
    }
    action("clipboard_get", c, "Leggi gli appunti", "Read clipboard", variable(), needs = setOf(Need.OVERLAY)) { a ->
        // In background Android nega la lettura: si apre per un attimo una finestra invisibile che riceve il focus.
        a.save((sys<ClipboardManager>().primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(ctx)?.toString()) ?: run { Kit.requireUnlocked(); Dialogs.ask(Dialogs.Spec("clip"), 5000)?.text ?: fail(tr("Appunti non leggibili", "Clipboard not readable")) })
    }
    action("encrypt", c, "Cifra o decifra testo", "Encrypt or decrypt text", choice("op", "Operazione", "Operation", "encrypt|Cifra|Encrypt", "decrypt|Decifra|Decrypt"), multi("text", "Testo", "Text"), text("pass", "Password", "Password"), variable()) { a -> val p = a.required("pass"); val t = a["text"]; a.save(withContext(Dispatchers.Default) { if (a["op"] == "encrypt") Crypto.encrypt(t, p) else Crypto.decrypt(t, p) }) }
    action("javascript", c, "Esegui JavaScript", "Run JavaScript", Field("code", "Codice", "Code", FT.MULTI, "var x = getVar('x');\nx + 1", hint = "getVar(nome), setVar(nome, valore), log(testo)"), numb("timeout", "Tempo massimo (secondi)", "Timeout (seconds)", "10"), variable("var", "Risultato nella variabile", "Result to variable")) { a ->
        // Il codice non passa dal testo magico: un testo esterno non può diventare codice. I valori si leggono con getVar.
        val job = currentCoroutineContext()[Job]; val s = a.scope
        val get = { n: String -> Magic.variable(n, s) ?: Magic.token(n, s).let { if (it === Magic.Unknown) null else it } }
        a.save(try { Kit.io { JsRunner.run(a.raw("code"), (a.num("timeout", 10.0).coerceIn(0.1, 120.0) * 1000).toLong(), get, { n, v -> Store.setVar(n, v, s) }, { Store.log("I", s.macro?.name ?: "", "JS: $it") }, { job?.isActive == false }) } } catch (e: JsRunner.JsError) { currentCoroutineContext().ensureActive(); fail(e.message!!) } ?: "")
    }
}
