package org.autodroid.app.engine

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.RemoteInput
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Bundle
import android.service.notification.StatusBarNotification
import android.widget.Toast
import org.autodroid.app.R
import org.autodroid.app.core.*
import org.autodroid.app.engine.Kit.action
import org.autodroid.app.engine.Kit.ctx
import org.autodroid.app.engine.Kit.need
import org.autodroid.app.engine.Kit.required
import org.autodroid.app.engine.Kit.save
import org.autodroid.app.engine.Kit.sys
import org.autodroid.app.svc.NotifService

/** Tocco su una notifica creata da «Mostra notifica». Non esportato: lo raggiungono solo i nostri PendingIntent. */
class NotifyReceiver : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) {
        val tag = i.getStringExtra("tag").orEmpty(); val label = i.getStringExtra("button").orEmpty(); val m = i.getStringExtra("macro").orEmpty()
        if (i.getBooleanExtra("close", false)) c.getSystemService(NotificationManager::class.java).cancel(tag, 1)
        if (label.isNotEmpty()) Engine.emit("notif_button", "button_text" to label, "notif_id" to tag, "button_macro" to i.getStringExtra("from"))
        if (m.isEmpty()) return
        val target = Store.findMacro(m) ?: return Store.log("E", "", tr("Pulsante della notifica: macro inesistente", "Notification button: macro not found") + ": $m")
        if (Engine.active) Engine.start(target, Scope(target, Event("notif_button", mapOf("button_text" to label, "notif_id" to tag))), tr("Pulsante notifica", "Notification button") + " $label")
    }
}

/** Notifiche di altre app, tramite NotifService. */
internal object Notifs {
    fun service() = NotifService.instance ?: fail(tr("Accesso alle notifiche non attivo", "Notification access is not enabled"))
    fun active(): List<StatusBarNotification> = try { service().activeNotifications.orEmpty().toList() } catch (e: SecurityException) { fail(tr("Accesso alle notifiche non attivo", "Notification access is not enabled")) }
    fun title(s: StatusBarNotification) = s.notification.extras.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty()
    fun text(s: StatusBarNotification) = s.notification.extras.run { (getCharSequence(Notification.EXTRA_BIG_TEXT) ?: getCharSequence(Notification.EXTRA_TEXT))?.toString().orEmpty() }
    private fun summary(s: StatusBarNotification) = s.notification.flags and Notification.FLAG_GROUP_SUMMARY != 0

    val fields = arrayOf(choice("which", "Quale notifica", "Which notification", "event|Quella che ha avviato la macro|The one that started the macro", "last|La più recente che corrisponde|Most recent match", "all|Tutte quelle che corrispondono|All matches"),
        Field("app", "App (vuoto = tutte)", "Apps (empty = any)", FT.APPS, showIf = "which" to setOf("last", "all")), choice("mode", "Confronto", "Match", "contains|Contiene|Contains", "equals|Uguale|Equals", "starts|Inizia con|Starts with", "regex|Regex|Regex", showIf = "which" to setOf("last", "all")),
        text("filter", "Titolo o testo (vuoto = qualsiasi)", "Title or text (empty = any)", showIf = "which" to setOf("last", "all")))
    fun matches(a: Args): List<StatusBarNotification> = active().filter { s -> a.appMatches("app", s.packageName) && a["filter"].let { f -> textMatch(a["mode"], title(s), f) || textMatch(a["mode"], text(s), f) } }.sortedByDescending { it.postTime }
    fun pick(a: Args): List<StatusBarNotification> {
        val l = if (a["which"] == "event") {
            val k = a.scope.event?.get("not_key").orEmpty().ifEmpty { fail(tr("La macro non è partita da una notifica: scegli «La più recente che corrisponde»", "The macro was not started by a notification: choose “Most recent match”")) }
            active().filter { it.key == k }
        } else matches(a).sortedBy { summary(it) }.let { if (a["which"] == "last") it.take(1) else it }
        return l.ifEmpty { fail(tr("Notifica non più presente", "Notification no longer present")) }
    }
    /** Comprende le azioni per smartwatch: alcune app mettono la risposta solo lì. */
    fun actions(s: StatusBarNotification): List<Notification.Action> = s.notification.actions.orEmpty().toList() + Notification.WearableExtender(s.notification).actions
    fun reply(s: StatusBarNotification, text: String): Boolean {
        val act = actions(s).firstOrNull { x -> x.actionIntent != null && x.remoteInputs.orEmpty().any { it.allowFreeFormInput } } ?: return false
        val i = Intent().addFlags(Intent.FLAG_RECEIVER_FOREGROUND); val b = Bundle(); act.remoteInputs.filter { it.allowFreeFormInput }.forEach { b.putCharSequence(it.resultKey, text) }
        RemoteInput.addResultsToIntent(act.remoteInputs, i, b); RemoteInput.setResultsSource(i, RemoteInput.SOURCE_FREE_FORM_INPUT)
        Kit.send(act.actionIntent, i); return true
    }
}

internal fun notificationActions() {
    val c = Cat.NOTIF
    action("notify", c, "Mostra notifica", "Show notification", text("title", "Titolo", "Title"), multi("text", "Testo", "Text"),
        choice("importance", "Importanza", "Importance", "default|Con suono|Sound", "high|Con suono e avviso a comparsa|Sound and pop-up", "low|Silenziosa|Silent", "min|Silenziosa e ridotta|Silent and minimised"),
        text("tag", "Identificatore (riusalo per aggiornare o togliere la notifica)", "ID (reuse it to update or remove)"), flag("ongoing", "Non si può scorrere via", "Cannot be swiped away"), numb("timeout", "Togli dopo (secondi, vuoto = mai)", "Remove after (seconds, empty = never)"),
        text("url", "Al tocco apri questo indirizzo", "URL opened on tap"), Field("macro", "Oppure al tocco esegui la macro", "Or macro to run on tap", FT.MACRO),
        multi("buttons", "Pulsanti, uno per riga, massimo 3 (Testo oppure Testo=Nome macro)", "Buttons, one per line, max 3 (Label or Label=Macro name)"), text("image", "Immagine (file)", "Picture (file)"), needs = setOf(Need.NOTIF)) { a ->
        need(Need.NOTIF); val nm = sys<NotificationManager>(); val imp = a["importance"]
        if (!nm.areNotificationsEnabled()) fail(tr("Le notifiche di AutoDroid sono disattivate", "AutoDroid notifications are turned off"))
        val ch = "macro_$imp"
        nm.createNotificationChannel(NotificationChannel(ch, when (imp) { "high" -> tr("Macro: avvisi a comparsa", "Macros: pop-ups"); "low" -> tr("Macro: silenziose", "Macros: silent"); "min" -> tr("Macro: ridotte", "Macros: minimised"); else -> tr("Macro: con suono", "Macros: sound") },
            when (imp) { "high" -> NotificationManager.IMPORTANCE_HIGH; "low" -> NotificationManager.IMPORTANCE_LOW; "min" -> NotificationManager.IMPORTANCE_MIN; else -> NotificationManager.IMPORTANCE_DEFAULT }))
        if (nm.getNotificationChannel(ch)?.importance == NotificationManager.IMPORTANCE_NONE) fail(tr("Il canale di notifica è disattivato nelle impostazioni", "The notification channel is turned off in settings"))
        val tag = a["tag"].ifBlank { "n" + newId() }; val text = a["text"]; val from = a.scope.macro?.id
        // Uri univoco: due PendingIntent con soli extra diversi sarebbero lo stesso oggetto.
        fun broadcast(k: Int, label: String, macro: String) = PendingIntent.getBroadcast(ctx, 0, Intent(ctx, NotifyReceiver::class.java).setData(Uri.fromParts("autodroid", "$tag/$k", null)).putExtra("tag", tag).putExtra("button", label).putExtra("macro", macro).putExtra("from", from).putExtra("close", !a.bool("ongoing")), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        fun open(i: Intent) = PendingIntent.getActivity(ctx, tag.hashCode(), i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val b = Notification.Builder(ctx, ch).setSmallIcon(R.drawable.ic_act_notify).setContentTitle(a["title"].ifBlank { a.scope.macro?.name ?: "AutoDroid" }).setContentText(text).setStyle(Notification.BigTextStyle().bigText(text)).setOngoing(a.bool("ongoing")).setAutoCancel(!a.bool("ongoing")).setShowWhen(true)
        a.num("timeout").let { if (it > 0) b.setTimeoutAfter((it * 1000).toLong()) }
        if (a["url"].isNotBlank()) b.setContentIntent(open(Intent(Intent.ACTION_VIEW, Uri.parse(a["url"].trim()))))
        else if (a["macro"].isNotBlank()) b.setContentIntent(broadcast(0, "", (Store.findMacro(a["macro"]) ?: fail(tr("Macro inesistente", "Macro not found"))).id))
        a.rows("buttons").take(3).forEachIndexed { k, r -> val label = r.substringBefore('=').trim(); val m = r.substringAfter('=', "").trim()
            if (m.isNotEmpty() && Store.findMacro(m) == null) fail(tr("Macro inesistente", "Macro not found") + ": $m")
            b.addAction(Notification.Action.Builder(null, label, broadcast(k + 1, label, m)).build()) }
        if (a["image"].isNotBlank()) { val d = Files.read(a["image"], 15_000_000).third; val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }; BitmapFactory.decodeByteArray(d, 0, d.size, o); var s = 1; while (o.outWidth / s > 1200) s *= 2
            val bmp = BitmapFactory.decodeByteArray(d, 0, d.size, BitmapFactory.Options().apply { inSampleSize = s }) ?: fail(tr("Immagine non leggibile", "Unreadable picture")); b.setLargeIcon(bmp).setStyle(Notification.BigPictureStyle().bigPicture(bmp).setSummaryText(text)) }
        nm.notify(tag, 1, b.build())
    }
    action("notify_clear", c, "Togli notifica di AutoDroid", "Remove AutoDroid notification", text("tag", "Identificatore (vuoto = tutte quelle delle macro)", "ID (empty = all macro notifications)")) { a ->
        val nm = sys<NotificationManager>(); val t = a["tag"]
        nm.activeNotifications.filter { it.tag != null && it.id == 1 && it.notification.channelId.startsWith("macro_") && (t.isBlank() || it.tag == t) }.forEach { nm.cancel(it.tag, it.id) }
    }
    val l = setOf(Need.LISTENER)
    action("notif_reply", c, "Rispondi a una notifica", "Reply to notification", multi("text", "Risposta", "Reply"), *Notifs.fields, needs = l) { a ->
        val t = a.required("text"); val n = Notifs.pick(a)
        if (n.count { Notifs.reply(it, t) } == 0) fail(tr("Questa notifica non permette di rispondere", "This notification does not support replies"))
    }
    action("notif_action", c, "Premi pulsante di una notifica", "Press notification button", text("button", "Testo del pulsante (vuoto = apri la notifica)", "Button label (empty = open notification)"), *Notifs.fields, needs = l) { a ->
        val want = a["button"].trim(); var done = 0
        for (s in Notifs.pick(a)) { val pi = if (want.isEmpty()) s.notification.contentIntent else Notifs.actions(s).run { firstOrNull { it.title?.toString().equals(want, true) } ?: firstOrNull { it.title?.contains(want, true) == true } }?.actionIntent; if (pi != null) { Kit.send(pi); done++ } }
        if (done == 0) fail(tr("Pulsante non trovato", "Button not found") + ": $want")
    }
    action("notif_dismiss", c, "Elimina notifiche", "Dismiss notifications", *Notifs.fields, needs = l) { a ->
        val s = Notifs.service(); val n = Notifs.pick(a).filter { it.isClearable }
        if (n.isEmpty()) fail(tr("Notifica permanente: Android non permette di eliminarla", "Ongoing notification: Android does not allow dismissing it")); n.forEach { s.cancelNotification(it.key) }
    }
    action("notif_list", c, "Elenca notifiche presenti", "List notifications", apps(), matchMode(), text("filter", "Titolo o testo (vuoto = qualsiasi)", "Title or text (empty = any)"), variable(), needs = l) { a ->
        a.save(Notifs.matches(a).map { mapOf("app" to Kit.appName(it.packageName), "package" to it.packageName, "title" to Notifs.title(it), "text" to Notifs.text(it), "time" to (it.postTime / 1000).toDouble()) })
    }
    action("toast", c, "Messaggio breve sullo schermo", "Toast message", text("text", "Testo", "Text"), flag("long", "Mostra più a lungo", "Show longer")) { a -> val t = a["text"]; Kit.ui { Toast.makeText(ctx, t, if (a.bool("long")) Toast.LENGTH_LONG else Toast.LENGTH_SHORT).show() } }
}
