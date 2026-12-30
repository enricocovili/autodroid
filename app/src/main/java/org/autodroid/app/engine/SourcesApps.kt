package org.autodroid.app.engine

import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.*
import android.content.pm.PackageManager
import android.os.PowerManager
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import org.autodroid.app.core.*
import org.autodroid.app.svc.A11yService

/** App in primo piano: eventi di accessibilità se disponibili, altrimenti dati di utilizzo. */
object Foreground {
    @Volatile private var cur = "" to ""
    /** Vero mentre una sorgente tiene aggiornato [cur]. */
    @Volatile var tracked = false

    /** Il primo campione dopo l'avvio non è un evento. */
    fun update(pkg: String, activity: String, c: Context) {
        val old: Pair<String, String>
        synchronized(this) { old = cur; if (pkg.isEmpty() || old == pkg to activity) return; cur = pkg to activity }
        if (old.first.isEmpty() || old.first == pkg) return
        Engine.emit("app_foreground", "fg_app_package" to pkg, "fg_app_name" to appLabel(c, pkg), "fg_activity" to activity, "fg_prev_package" to old.first, "fg_prev_name" to appLabel(c, old.first))
    }
    fun reset() { synchronized(this) { cur = "" to "" }; tracked = false }

    fun now(c: Context): Pair<String, String> {
        if (tracked && cur.first.isNotEmpty()) return cur
        A11yService.instance?.let { s -> runCatching { s.activeRoot()?.packageName?.toString() }.getOrNull()?.let { return it to "" } }
        val t = System.currentTimeMillis(); return resumed(c, t - 6 * 3_600_000, t) ?: ("" to "")
    }
    /** Ultima activity portata in primo piano nell'intervallo, null se nessuna o se manca il permesso. */
    fun resumed(c: Context, from: Long, to: Long): Pair<String, String>? {
        val q = runCatching { c.getSystemService(UsageStatsManager::class.java).queryEvents(from, to) }.getOrNull() ?: return null; val e = UsageEvents.Event(); var r: Pair<String, String>? = null
        while (q.hasNextEvent()) { q.getNextEvent(e); if (e.eventType == UsageEvents.Event.ACTIVITY_RESUMED) r = e.packageName to e.className.orEmpty() }
        return r
    }
}

fun appSources(): List<Source> = listOf(
    // Con l'accessibilità attiva ci pensa A11yService; la chiave cambia da sola quando il servizio si accende o si spegne.
    Source("App in primo piano", "app_foreground", key = { l -> if (l.isEmpty()) null else A11yService.instance != null }) {
        Foreground.tracked = true; onStop { Foreground.reset() }
        if (A11yService.instance != null) A11yService.instance?.activeRoot()?.packageName?.let { Foreground.update(it.toString(), "", c) }
        else {
            val on = MutableStateFlow(c.getSystemService(PowerManager::class.java).isInteractive)
            receiver(Intent.ACTION_SCREEN_ON, Intent.ACTION_SCREEN_OFF) { on.value = it.action == Intent.ACTION_SCREEN_ON }
            val t0 = System.currentTimeMillis(); Foreground.resumed(c, t0 - 6 * 3_600_000, t0)?.let { Foreground.update(it.first, it.second, c) }
            scope.launch { var from = t0; poll(1000) { on.first { it }; val to = System.currentTimeMillis(); Foreground.resumed(c, from - 500, to)?.let { Foreground.update(it.first, it.second, c) }; from = to } }
        }
    },
    Source("Accessibilità", "app_foreground", "ui_click", "screen_text", "keyboard", "volume_key", "media_button", "fingerprint_gesture", "clipboard", key = { l -> l.map { it.n.type }.toSet().ifEmpty { null } }) {
        A11yService.live = this; main.post { A11yService.instance?.configure() }
        onStop { if (A11yService.live === this) A11yService.live = null; main.post { A11yService.instance?.configure() } }
    },
    Source("Notifiche", "notification") { org.autodroid.app.svc.NotifService.live = this; onStop { org.autodroid.app.svc.NotifService.live = null } },
    Source("App installate", "app_installed") {
        receiver(Intent.ACTION_PACKAGE_ADDED, Intent.ACTION_PACKAGE_REMOVED, Intent.ACTION_PACKAGE_REPLACED, scheme = "package") { i ->
            val pkg = i.data?.schemeSpecificPart ?: return@receiver; val again = i.getBooleanExtra(Intent.EXTRA_REPLACING, false)
            val st = when (i.action) { Intent.ACTION_PACKAGE_REPLACED -> "updated"; Intent.ACTION_PACKAGE_ADDED -> if (again) return@receiver else "added"; else -> if (again) return@receiver else "removed" }
            Engine.emit("app_installed", "state" to st, "app_package" to pkg, "app_name" to appLabel(c, pkg))
        }
    },
    Source("App abilitate", "app_enabled") {
        fun enabled(p: String) = try { c.packageManager.getApplicationInfo(p, 0).enabled } catch (e: PackageManager.NameNotFoundException) { null }
        val state = c.packageManager.getInstalledApplications(0).associateTo(java.util.concurrent.ConcurrentHashMap()) { it.packageName to it.enabled }
        receiver(Intent.ACTION_PACKAGE_CHANGED, scheme = "package") { i ->
            val pkg = i.data?.schemeSpecificPart ?: return@receiver; val now = enabled(pkg) ?: return@receiver
            if (state.put(pkg, now)?.let { it != now } == true) Engine.emit("app_enabled", "state" to if (now) "on" else "off", "app_package" to pkg, "app_name" to appLabel(c, pkg))
        }
    },
)
