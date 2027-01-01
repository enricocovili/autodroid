package org.autodroid.app.svc

import android.app.Notification
import android.content.ComponentName
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import kotlinx.coroutines.*
import org.autodroid.app.core.*
import org.autodroid.app.engine.*

class NotifService : NotificationListenerService() {
    /** Ultimo contenuto per notifica, per riconoscere le ripetizioni. [gone] = momento della rimozione. */
    private class Seen(val hash: Int, val group: String, val summary: Boolean, var gone: Long = 0)
    private val seen = object : LinkedHashMap<String, Seen>() { override fun removeEldestEntry(e: MutableMap.MutableEntry<String, Seen>?) = size > 300 }

    override fun onListenerConnected() { instance = this; Sources.poke() }
    override fun onListenerDisconnected() { instance = null; runCatching { requestRebind(ComponentName(this, NotifService::class.java)) } }
    override fun onDestroy() { instance = null; super.onDestroy() }

    override fun onNotificationPosted(s: StatusBarNotification) {
        val l = live ?: return; if (mine(s)) return
        val v = vars(s); val h = (v["not_title"] + "\u0000" + v["notification"] + "\u0000" + v["not_text_big"]).hashCode(); val sum = s.notification.flags and Notification.FLAG_GROUP_SUMMARY != 0
        val dup = synchronized(seen) { val o = seen.put(s.key, Seen(h, s.groupKey, sum)); o != null && o.hash == h && (o.gone == 0L || System.currentTimeMillis() - o.gone < 1500) }
        fun emit(d: Boolean) = l.emitIf("notification", v + mapOf("state" to "posted", "not_duplicate" to d.toString()))
        if (!sum || dup) return emit(dup)
        // Un riepilogo di gruppo è una ripetizione solo se esistono le singole notifiche, che possono arrivare subito dopo.
        l.scope.launch { delay(700); emit(synchronized(seen) { seen.values.any { it.group == s.groupKey && !it.summary && it.gone == 0L } }) }
    }
    override fun onNotificationRemoved(s: StatusBarNotification) {
        val l = live ?: return; if (mine(s)) return
        synchronized(seen) { seen[s.key]?.gone = System.currentTimeMillis() }
        l.emitIf("notification", vars(s) + mapOf("state" to "removed", "not_duplicate" to (s.notification.flags and Notification.FLAG_GROUP_SUMMARY != 0).toString()))
    }
    /** Solo la notifica del servizio: quelle delle macro usano lo stesso numero, ma hanno sempre un'etichetta. */
    private fun mine(s: StatusBarNotification) = s.packageName == packageName && s.id == MainService.ID && s.tag == null

    private fun vars(s: StatusBarNotification): Map<String, String> {
        val n = s.notification; val x = n.extras; fun t(k: String) = runCatching { x.getCharSequence(k)?.toString() }.getOrNull().orEmpty().take(10_000)
        val lines = runCatching { x.getCharSequenceArray(Notification.EXTRA_TEXT_LINES) }.getOrNull().orEmpty().joinToString("\n") { it?.toString().orEmpty() }
        val text = t(Notification.EXTRA_TEXT); val big = t(Notification.EXTRA_BIG_TEXT).ifEmpty { lines }.ifEmpty { text }
        return mapOf("not_title" to t(Notification.EXTRA_TITLE).ifEmpty { t(Notification.EXTRA_TITLE_BIG) }, "notification" to text.ifEmpty { big }, "not_text_big" to big, "not_sub_text" to t(Notification.EXTRA_SUB_TEXT), "not_ticker" to n.tickerText?.toString().orEmpty(),
            "not_app_name" to appLabel(this, s.packageName), "not_app_package" to s.packageName, "not_channel" to n.channelId.orEmpty(), "not_category" to n.category.orEmpty(), "not_action_names" to n.actions.orEmpty().joinToString("\n") { it.title?.toString().orEmpty() },
            "not_key" to s.key, "not_id" to s.id.toString(), "not_ongoing" to s.isOngoing.toString(), "not_own" to (s.packageName == packageName).toString())
    }
    companion object { @Volatile var instance: NotifService? = null; @Volatile var live: Live? = null }
}
