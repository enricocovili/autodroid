package org.autodroid.app.engine

import android.Manifest
import android.app.Activity
import android.app.PendingIntent
import android.content.*
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.telephony.SmsManager
import android.telephony.SubscriptionManager
import android.view.accessibility.AccessibilityNodeInfo
import androidx.core.content.ContextCompat
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*
import org.autodroid.app.core.*
import org.autodroid.app.engine.Kit.ctx
import org.autodroid.app.engine.Kit.launch
import org.autodroid.app.engine.Kit.need
import org.autodroid.app.engine.Kit.poll
import org.autodroid.app.engine.Kit.required
import org.autodroid.app.engine.Kit.sys
import org.autodroid.app.svc.A11yService

internal object Sms {
    @Suppress("DEPRECATION", "MissingPermission") private fun manager(slot: String): SmsManager {
        val base = if (Build.VERSION.SDK_INT >= 31) ctx.getSystemService(SmsManager::class.java) else SmsManager.getDefault()
        if (slot.isEmpty()) return base ?: fail(tr("Questo dispositivo non invia SMS", "This device cannot send SMS"))
        if (ctx.checkSelfPermission(Manifest.permission.READ_PHONE_STATE) != PackageManager.PERMISSION_GRANTED) fail(tr("Per scegliere la SIM serve il permesso Telefono", "Choosing a SIM requires the Phone permission"))
        val id = sys<SubscriptionManager>().getActiveSubscriptionInfoForSimSlotIndex(slot.toInt())?.subscriptionId ?: fail(tr("SIM non presente", "SIM not present"))
        return if (Build.VERSION.SDK_INT >= 31) base!!.createForSubscriptionId(id) else SmsManager.getSmsManagerForSubscriptionId(id)
    }

    /** L'azione riesce solo quando la rete ha accettato tutte le parti del messaggio. */
    suspend fun send(a: Args) {
        need(Need.SMS_TX); val m = manager(a["sim"]); val text = a["text"]; if (text.isEmpty()) fail(tr("Messaggio vuoto", "Empty message"))
        val nums = a.required("number").split(',', ';').map { n -> n.filter { it.isDigit() || it in "+*#" } }.filter { it.isNotEmpty() }
        if (nums.isEmpty()) fail(tr("Numero non valido", "Invalid number"))
        for (n in nums) {
            val parts = m.divideMessage(text); val left = AtomicInteger(parts.size); val done = CompletableDeferred<Int>()
            val act = "org.autodroid.app.SMS." + UUID.randomUUID()
            val r = object : BroadcastReceiver() { override fun onReceive(c: Context, i: Intent) { if (resultCode != Activity.RESULT_OK) done.complete(resultCode) else if (left.decrementAndGet() == 0) done.complete(Activity.RESULT_OK) } }
            ContextCompat.registerReceiver(ctx, r, IntentFilter(act), ContextCompat.RECEIVER_NOT_EXPORTED)
            try {
                val pis = ArrayList(parts.indices.map { PendingIntent.getBroadcast(ctx, it, Intent(act).setPackage(ctx.packageName), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_ONE_SHOT) })
                if (parts.size == 1) m.sendTextMessage(n, null, text, pis[0], null) else m.sendMultipartTextMessage(n, null, parts, pis, null)
                when (val code = withTimeoutOrNull(60_000) { done.await() }) {
                    Activity.RESULT_OK -> {}
                    null -> fail(tr("Nessuna conferma di invio entro 60 secondi", "No send confirmation within 60 seconds"))
                    SmsManager.RESULT_ERROR_NO_SERVICE, SmsManager.RESULT_ERROR_RADIO_OFF -> fail(tr("SMS non inviato: nessun segnale o modalità aereo", "SMS not sent: no service or airplane mode"))
                    else -> fail(tr("SMS non inviato (codice", "SMS not sent (code") + " $code)")
                }
            } finally { ctx.unregisterReceiver(r) }
        }
    }
}

/** WhatsApp non ha un'API per account personali: si apre la chat col testo pronto e, se richiesto, si preme Invia. */
internal object WhatsApp {
    private fun letters(s: CharSequence?) = s?.filter { it.isLetterOrDigit() }?.toString().orEmpty()
    private fun find(root: AccessibilityNodeInfo, id: String) = root.findAccessibilityNodeInfosByViewId(id).orEmpty().firstOrNull { it.isVisibleToUser }

    suspend fun run(a: Args) {
        val pkg = a["app"]; val text = a["text"]; val auto = a.bool("auto")
        try { ctx.packageManager.getPackageInfo(pkg, 0) } catch (e: PackageManager.NameNotFoundException) { fail(tr("App non installata", "App not installed") + ": ${a.def.field("app")!!.optLabel(pkg)}") }
        if (a["number"].isBlank()) {
            if (auto) fail(tr("Per l'invio automatico serve il numero", "Automatic sending needs a number"))
            return launch(Intent(Intent.ACTION_SEND).setType("text/plain").setPackage(pkg).putExtra(Intent.EXTRA_TEXT, text))
        }
        val n = waNumber(a["number"], a["prefix"])
        if (auto) { Kit.requireUnlocked(); Kit.a11y(); if (letters(text).isEmpty()) fail(tr("Messaggio vuoto", "Empty message")) }
        launch(Intent(Intent.ACTION_VIEW, Uri.parse("https://api.whatsapp.com/send?phone=$n&text=${Uri.encode(text)}")).setPackage(pkg).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP))
        if (!auto) return
        // Si preme solo se WhatsApp è davanti e nella casella c'è esattamente il messaggio richiesto.
        var why = tr("WhatsApp non è arrivato in primo piano", "WhatsApp did not come to the foreground"); var sent = false
        val ok = poll(20_000, 300) {
            Kit.requireUnlocked(); val root = (A11yService.instance ?: Kit.a11y()).activeRoot()
            if (root == null || root.packageName?.toString() != pkg) return@poll false
            val entry = find(root, "$pkg:id/entry"); val btn = find(root, "$pkg:id/send")
            when {
                entry == null || btn == null || !btn.isEnabled -> { why = tr("pulsante Invia non trovato: il numero potrebbe non avere WhatsApp, oppure l'app è cambiata", "Send button not found: the number may not have WhatsApp, or the app has changed"); false }
                letters(entry.text) != letters(text) -> { why = tr("la casella contiene un testo diverso dal messaggio (forse una bozza)", "the text box does not match the message (maybe a draft)"); false }
                else -> { sent = btn.performAction(AccessibilityNodeInfo.ACTION_CLICK); if (!sent) why = tr("il pulsante Invia non risponde", "the Send button does not respond"); sent }
            }
        }
        if (!ok) fail(tr("Messaggio non inviato", "Message not sent") + ": $why")
        val cleared = poll(5_000) { A11yService.instance?.activeRoot()?.let { r -> r.packageName?.toString() == pkg && letters(find(r, "$pkg:id/entry")?.text) != letters(text) } == true }
        if (!cleared) fail(tr("Invio premuto, ma WhatsApp non ha confermato", "Send pressed, but WhatsApp did not confirm"))
        if (a.bool("back")) { delay(700); repeat(2) { if (A11yService.instance?.activeRoot()?.packageName?.toString() == pkg) { Kit.a11y().performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_BACK); delay(500) } } }
    }
}
