package org.autodroid.app.engine

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.PowerManager
import android.os.SystemClock
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.*
import org.autodroid.app.core.*
import org.autodroid.app.engine.Kit.action
import org.autodroid.app.engine.Kit.ctx
import org.autodroid.app.engine.Kit.required
import org.autodroid.app.engine.Kit.save
import org.autodroid.app.engine.Kit.sys
import org.autodroid.app.engine.Kit.warn

/** Attesa che non si allunga quando il telefono dorme: wake lock per i tempi brevi, allarme per quelli lunghi. */
internal suspend fun sleepExact(ms: Long) {
    if (ms <= 0) return
    if (ms > 30_000) {
        val w = sys<PowerManager>().newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "autodroid:wake").apply { setReferenceCounted(false) }
        // 10 s sono solo il limite di sicurezza: appena la macro riprende, un secondo basta a passare al wake lock del motore.
        try { Engine.idle { sleepAlarm(ms, w) } } finally { if (w.isHeld) w.acquire(1_000) }
        return
    }
    run {
        val w = sys<PowerManager>().newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "autodroid:wait")
        w.acquire(ms + 2_000); try { delay(ms) } finally { if (w.isHeld) w.release() }
    }
}
private suspend fun sleepAlarm(ms: Long, w: PowerManager.WakeLock) {
    val am = sys<AlarmManager>(); val act = "org.autodroid.app.WAIT." + UUID.randomUUID(); val done = CompletableDeferred<Unit>()
    val r = object : BroadcastReceiver() { override fun onReceive(c: Context, i: Intent) { w.acquire(10_000); done.complete(Unit) } }
    androidx.core.content.ContextCompat.registerReceiver(ctx, r, IntentFilter(act), androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED)
    val pi = PendingIntent.getBroadcast(ctx, 0, Intent(act).setPackage(ctx.packageName), PendingIntent.FLAG_IMMUTABLE)
    val at = SystemClock.elapsedRealtime() + ms
    try {
        if (android.os.Build.VERSION.SDK_INT < 31 || am.canScheduleExactAlarms()) am.setExactAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, at, pi) else am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, at, pi)
        // Il delay copre il caso in cui il sistema ritardi l'allarme mentre il telefono è sveglio.
        withTimeoutOrNull(ms) { done.await() }
    } finally { am.cancel(pi); ctx.unregisterReceiver(r) }
}

internal fun flowActions() {
    val c = Cat.FLOW
    action("if", c, "Se", "If", container = true) {}
    action("while", c, "Ripeti finché è vero", "While", container = true) {}
    action("do_while", c, "Esegui e ripeti finché è vero", "Do while", container = true) {}
    action("repeat", c, "Ripeti N volte", "Repeat N times", numb("count", "Quante volte", "Times", "3"), container = true) {}
    action("foreach", c, "Per ogni elemento", "For each", Field("list", "Elenco, dizionario o testo a righe", "List, dictionary or multi-line text", FT.VAR), container = true) {}
    action("break", c, "Esci dal ciclo", "Break loop") {}
    action("continue", c, "Passa al giro successivo", "Next iteration") {}
    action("stop", c, "Termina la macro", "Stop macro") {}
    action("parallel", c, "Esegui in parallelo", "Run in parallel", container = true) {}
    action("group", c, "Gruppo di azioni", "Action group", text("name", "Nome", "Name"), container = true) {}
    action("wait", c, "Attendi", "Wait", numb("seconds", "Secondi", "Seconds", "5"), numb("minutes", "Minuti", "Minutes"), numb("hours", "Ore", "Hours")) { a ->
        val v = a.num("seconds") + a.num("minutes") * 60 + a.num("hours") * 3600; if (!(v >= 0)) fail(tr("Durata non valida", "Invalid duration"))
        sleepExact((v * 1000).toLong())
    }
    action("wait_until", c, "Attendi finché", "Wait until", numb("timeout", "Tempo massimo in secondi (0 = nessuno)", "Timeout in seconds (0 = none)", "60"), variable("var", "Esito nella variabile", "Result to variable")) {}
    action("wait_trigger", c, "Attendi un trigger", "Wait for trigger", numb("timeout", "Tempo massimo in secondi (0 = nessuno)", "Timeout in seconds (0 = none)", "60"),
        choice("late", "Se scade il tempo", "On timeout", "continue|Continua|Continue", "stop|Termina la macro|Stop macro"), variable("var", "Dati del trigger nella variabile", "Trigger data to variable"), container = true) { a ->
        if (a.node.children.none { it.enabled }) fail(tr("Aggiungi almeno un trigger da attendere", "Add at least one trigger to wait for"))
        val ms = (a.num("timeout") * 1000).toLong(); val l = a.node.children
        val e = when {
            ms in 1..30_000 -> awaitTrigger(l, a.scope, ms)
            ms <= 0 -> Engine.idle { awaitTrigger(l, a.scope, 0) }
            // La scadenza usa un allarme: a telefono addormentato un semplice delay non avanza.
            else -> Engine.idle { coroutineScope {
                val w = async { awaitTrigger(l, a.scope, 0) }; val t = launch { sleepExact(ms); w.cancel() }
                try { w.await() } catch (x: CancellationException) { currentCoroutineContext().ensureActive(); null } finally { t.cancel() }
            } }
        }
        a.save(e?.vars.orEmpty())
        if (e == null && a["late"] == "stop") throw StopMacro()
    }
    action("confirm", c, "Chiedi conferma", "Ask for confirmation", text("title", "Titolo", "Title"), multi("text", "Domanda", "Question", "Continuare?"), text("ok", "Pulsante di conferma", "Confirm button", "OK"), text("no", "Pulsante per annullare", "Cancel button", tr("Annulla", "Cancel")),
        numb("timeout", "Tempo massimo in secondi (0 = nessuno)", "Timeout in seconds (0 = none)", "60"), choice("cancel", "Se non confermi", "If not confirmed", "stop|Termina la macro|Stop macro", "continue|Continua|Continue"), variable("var", "Esito nella variabile", "Result to variable"), needs = setOf(Need.OVERLAY)) { a ->
        val r = Dialogs.ask(a, Dialogs.Spec("message", a["title"], a["text"], buttons = listOf(a["ok"].ifBlank { "OK" }, a["no"].ifBlank { tr("Annulla", "Cancel") })))
        val ok = r?.index == 0; a.save(ok)
        if (!ok && a["cancel"] == "stop") throw StopMacro()
    }
}

internal fun macroActions() {
    val c = Cat.MACRO
    fun macro(k: String = "macro") = Field(k, "Macro", "Macro", FT.MACRO)
    fun find(a: Args): Macro = Store.findMacro(a.required("macro")) ?: fail(tr("Macro inesistente", "Macro not found") + ": ${a["macro"]}")
    action("macro_run", c, "Esegui un'altra macro", "Run another macro", macro(), flag("wait", "Aspetta che finisca", "Wait until it finishes"), flag("constraints", "Rispetta i suoi vincoli", "Respect its constraints"),
        multi("params", "Variabili da passare (nome=valore, una per riga)", "Variables to pass (name=value, one per line)")) { a ->
        val m = find(a); val wait = a.bool("wait"); val me = a.scope.macro?.id
        val chain = (a.scope.iter["_chain"] as? List<*>).orEmpty() + listOfNotNull(me)
        // Aspettare una macro che sta aspettando noi non finirebbe mai.
        if (wait && m.id in chain) fail(tr("Ricorsione: la macro sta già aspettando se stessa", "Recursion: the macro is already waiting for itself"))
        val locals = ConcurrentHashMap(m.locals)
        for (row in a.raw("params").lines().filter { it.isNotBlank() }) {
            val i = row.indexOf('='); if (i <= 0) fail(tr("Variabile non valida (usa nome=valore)", "Invalid variable (use name=value)") + ": ${row.take(40)}")
            locals[row.take(i).trim()] = parseValue(Magic.resolve(row.substring(i + 1), a.scope)).toJson()
        }
        val s = Scope(m, a.scope.event, locals, if (wait) mapOf("_chain" to chain) else emptyMap())
        if (a.bool("constraints") && !Engine.checkAll(m.constraints, s)) { a.warn(tr("vincoli non soddisfatti, macro non eseguita", "constraints not met, macro not run") + ": ${m.name}"); return@action }
        val job = Engine.start(m, s, tr("Avviata da", "Started by") + " ${a.scope.macro?.name.orEmpty()}") ?: fail(tr("La macro non è partita: è già in esecuzione o è stata bloccata", "The macro did not start: already running or blocked"))
        if (wait) try { job.join() } catch (e: CancellationException) { job.cancel(); throw e }
    }
    action("macro_enable", c, "Attiva o disattiva una macro", "Enable or disable a macro", macro(), onOff()) { a -> val m = find(a); Store.setEnabled(m.id, when (a["state"]) { "on" -> true; "off" -> false; else -> !m.enabled }) }
    action("macro_cancel", c, "Interrompi macro in corso", "Cancel running macros", choice("which", "Quali", "Which", "one|Una macro|One macro", "others|Tutte tranne questa|All except this", "all|Tutte|All"), Field("macro", "Macro", "Macro", FT.MACRO, showIf = "which" to setOf("one"))) { a ->
        when (a["which"]) { "one" -> Engine.cancel(find(a).id); "all" -> Engine.cancelAll(); else -> Engine.runningIds.value.filter { it != a.scope.macro?.id }.forEach { Engine.cancel(it) } }
    }
    action("category_enable", c, "Attiva o disattiva una categoria", "Enable or disable a category", text("category", "Categoria", "Category"), onOff()) { a ->
        val n = a.required("category").trim(); val l = Store.macros.value.filter { it.category.trim().equals(n, true) }
        if (l.isEmpty()) fail(tr("Nessuna macro nella categoria", "No macros in category") + ": $n")
        l.forEach { Store.setEnabled(it.id, when (a["state"]) { "on" -> true; "off" -> false; else -> !it.enabled }) }
    }
    action("log", c, "Scrivi nel log", "Write to log", multi("text", "Testo", "Text"), choice("level", "Tipo", "Level", "I|Informazione|Info", "W|Avviso|Warning", "E|Errore|Error")) { a -> Store.log(a["level"], a.scope.macro?.name ?: "", a["text"]) }
    action("log_clear", c, "Svuota il log", "Clear log") { Store.clearLog() }
}
