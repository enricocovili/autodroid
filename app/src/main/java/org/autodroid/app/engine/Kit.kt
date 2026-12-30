package org.autodroid.app.engine

import android.app.ActivityManager
import android.app.ActivityOptions
import android.app.KeyguardManager
import android.app.PendingIntent
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import kotlinx.coroutines.*
import org.autodroid.app.App
import org.autodroid.app.core.*
import org.autodroid.app.svc.A11yService

/** Attrezzi comuni ad azioni e vincoli. In un object per non sporcare il package. */
internal object Kit {
    val ctx: Context get() = App.app
    inline fun <reified T : Any> sys(): T = ctx.getSystemService(T::class.java) ?: fail(tr("Funzione non disponibile su questo dispositivo", "Not available on this device"))

    fun action(type: String, cat: Cat, it: String, en: String, vararg f: Field, needs: Set<Need> = emptySet(), container: Boolean = false, run: suspend (Args) -> Unit) =
        Registry.add(Def(Kind.ACTION, type, cat, it, en, f.toList(), needs, container = container, run = run))
    fun constraint(type: String, cat: Cat, it: String, en: String, vararg f: Field, needs: Set<Need> = emptySet(), container: Boolean = false, check: suspend (Args) -> Boolean) =
        Registry.add(Def(Kind.CONSTRAINT, type, cat, it, en, f.toList(), needs, container = container, check = check))

    fun Args.save(v: Any?, k: String = "var") = Store.setVar(raw(k), v, scope)
    fun Args.warn(m: String) = Store.log("W", scope.macro?.name ?: "", "${def.label}: $m")
    /** Per i vincoli attivo/disattivo. */
    fun Args.want(actual: Boolean) = (this["state"] != "off") == actual
    /** Nuovo stato per i blocchi attiva/disattiva/inverti. */
    fun Args.target(current: Boolean?): Boolean = when (this["state"]) {
        "on" -> true; "off" -> false
        else -> !(current ?: fail(tr("Stato attuale non leggibile: scegli Attiva o Disattiva", "Current state unreadable: choose Turn on or Turn off")))
    }
    fun Args.required(k: String): String = this[k].ifBlank { fail(tr("Manca il campo", "Missing field") + ": ${def.field(k)?.label ?: k}") }

    fun need(vararg n: Need) = n.forEach { if (!Needs.ok(ctx, it)) fail(tr("Permesso mancante", "Missing permission") + ": ${Needs.title(it)}") }

    suspend fun <T> ui(f: suspend () -> T): T = withContext(Dispatchers.Main.immediate) { f() }
    suspend fun <T> io(f: suspend () -> T): T = withContext(Dispatchers.IO) { f() }
    suspend fun poll(ms: Long, every: Long = 200, f: () -> Boolean): Boolean {
        val end = System.nanoTime() + ms * 1_000_000
        while (true) { if (f()) return true; if (System.nanoTime() > end) return false; delay(every) }
    }

    private fun importance() = ActivityManager.RunningAppProcessInfo().also { ActivityManager.getMyMemoryState(it) }.importance
    /** Da Android 17 audio e volume dal background falliscono in silenzio se non c'è un servizio in primo piano. */
    fun requireAudible() { if (Build.VERSION.SDK_INT >= 37 && importance() > ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND_SERVICE) fail(tr("Android 17 blocca l'audio dal background: il servizio di AutoDroid non è attivo", "Android 17 blocks background audio: the AutoDroid service is not running")) }

    /** Android blocca in silenzio le activity avviate dal background: meglio dirlo prima. */
    fun launch(i: Intent) {
        val fg = importance() <= ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND
        if (!fg && !Settings.canDrawOverlays(ctx) && A11yService.instance == null) fail(tr("Per aprire schermate in background serve il permesso «Mostra sopra altre app»", "Opening screens from the background requires “Display over other apps”"))
        try { ctx.startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } catch (e: ActivityNotFoundException) { fail(tr("Nessuna app può eseguire questa azione", "No app can handle this action"))
        } catch (e: SecurityException) { fail(tr("Android ha rifiutato l'avvio", "Android refused the launch") + ": ${e.message?.take(150)}") }
    }

    /** Invia un PendingIntent altrui permettendogli di aprire un'activity. */
    fun send(pi: PendingIntent, fill: Intent? = null) {
        val o = if (Build.VERSION.SDK_INT >= 34) ActivityOptions.makeBasic().setPendingIntentBackgroundActivityStartMode(
            if (Build.VERSION.SDK_INT >= 36) ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOW_ALWAYS else @Suppress("DEPRECATION") ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED).toBundle() else null
        try { pi.send(ctx, 0, fill, null, null, null, o) } catch (e: PendingIntent.CanceledException) { fail(tr("La notifica non è più valida", "The notification is no longer valid")) }
    }

    fun locked() = sys<KeyguardManager>().isKeyguardLocked
    fun interactive() = sys<PowerManager>().isInteractive
    /** I gesti e gli invii automatici non aggirano mai il blocco schermo. */
    fun requireUnlocked() { if (!interactive() || locked()) fail(tr("Lo schermo è spento o bloccato", "The screen is off or locked")) }
    fun a11y(): A11yService = A11yService.instance ?: fail(tr("Servizio di accessibilità non attivo", "Accessibility service is not enabled"))

    /** Pacchetti scelti; obbligatorio almeno uno. */
    fun Args.pkgs(k: String = "app") = list(k).ifEmpty { fail(tr("Nessuna app scelta", "No app selected")) }
    fun appName(pkg: String) = runCatching { ctx.packageManager.let { it.getApplicationLabel(it.getApplicationInfo(pkg, 0)).toString() } }.getOrDefault(pkg)
}
