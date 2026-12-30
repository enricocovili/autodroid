package org.autodroid.app.engine

import android.os.PowerManager
import android.os.SystemClock
import java.time.ZoneId
import java.time.ZonedDateTime
import javax.net.ssl.HttpsURLConnection
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import org.autodroid.app.core.*

internal fun mailTriggers() {
    trig("email_received", Cat.COMM, "Email ricevuta", "Email received", text("from", "Mittente (vuoto = tutti)", "Sender (empty = any)", hint = "mario@example.com"), matchMode("from_mode"),
        text("subject", "Oggetto (vuoto = qualsiasi)", "Subject (empty = any)"), matchMode("subject_mode"), text("text", "Testo (vuoto = qualsiasi)", "Text (empty = any)"), matchMode(),
        choice("attach", "Allegati", "Attachments", "any|Indifferente|Any", "yes|Con allegati|With attachments", "no|Senza allegati|Without attachments"), text("folder", "Cartella (vuoto = posta in arrivo)", "Folder (empty = inbox)", hint = "INBOX"),
        needs = setOf(Need.IMAP), gives = "mail_from mail_from_name mail_to mail_cc mail_subject mail_text mail_date mail_attachments mail_folder", match = ::mailMatch)
}
private fun mailMatch(a: Args, e: Event) = FolderName.norm(a["folder"]) == e["mail_folder"] && senderMatch(a.raw("from_mode"), a["from"], e["mail_from"], e["mail_from_name"]) &&
    textMatch(a.raw("subject_mode"), e["mail_subject"], a["subject"]) && textMatch(a.raw("mode"), e["mail_text"], a["text"]) && a.raw("attach").let { it != "yes" && it != "no" || (it == "yes") == e["mail_attachments"].isNotEmpty() }

/** Testo magico di un messaggio. Gli allegati sono solo nomi, uno per riga: «Per ogni elemento» li scorre così come sono. */
internal fun mailVars(m: ImapMail, folder: String, zone: ZoneId = ZoneId.systemDefault()): Map<String, String> = mapOf("mail_from" to m.from, "mail_from_name" to m.fromName, "mail_to" to m.to, "mail_cc" to m.cc, "mail_subject" to m.subject, "mail_text" to m.text,
    "mail_date" to (m.date?.atZoneSameInstant(zone) ?: ZonedDateTime.now(zone)).toLocalDateTime().withNano(0).withSecond(0).toString().replace('T', ' '), "mail_attachments" to m.attachments.joinToString("\n"), "mail_folder" to folder)

// ---- account ----

const val IMAP_EVERY = "15"
/** null se l'account non è configurato. [s] legge le impostazioni, salvate o ancora in modifica. */
fun imapCfg(s: (String) -> String): ImapCfg? {
    val h = s("imap_host").trim(); if (h.isEmpty()) return null; val sec = if (s("imap_security") == "starttls") "starttls" else "tls"
    return ImapCfg(h, s("imap_port").trim().toIntOrNull()?.takeIf { it in 1..65535 } ?: if (sec == "tls") 993 else 143, sec, s("imap_user").trim(), s("imap_pass"))
}
private fun imapConnect(c: ImapCfg) = ImapConnection(c, verifier = HttpsURLConnection.getDefaultHostnameVerifier())

/** Prova l'accesso senza cambiare nulla nella casella. Ritorna i messaggi in arrivo e le cartelle. */
suspend fun imapTry(c: ImapCfg): Pair<Int, List<String>> = withContext(Dispatchers.IO) {
    try { imapConnect(c).use { k -> k.open(); val l = k.folders(); val n = k.examine("INBOX").exists; k.logout(); n to l } }
    catch (e: CancellationException) { throw e } catch (e: Exception) { fail(imapReason(e, c.host)) }
}

// ---- sorgente ----

private const val MAX_FOLDERS = 5
private data class MailWatch(val cfg: ImapCfg, val folders: Set<String>, val idle: Boolean, val minutes: Long)
private fun markKey(c: ImapCfg, folder: String) = "imap_${c.user}@${c.host}/$folder"

private fun watch(l: List<Act>): Any? {
    val cfg = imapCfg { Store.setting(it) }; val dirs = l.map { FolderName.norm(it.a["folder"]) }.toSet()
    // Una cartella non più sorvegliata va dimenticata: riattivando la macro non deve scattare per i messaggi arrivati nel frattempo.
    val keep = if (cfg == null) emptySet() else dirs.map { markKey(cfg, it) }.toSet()
    statePrefs(Kit.ctx).let { p -> p.all.keys.filter { it.startsWith("imap_") && it !in keep }.takeIf { it.isNotEmpty() }?.let { old -> p.edit().apply { old.forEach(::remove) }.apply() } }
    if (l.isEmpty()) return null
    return if (cfg == null) "" else MailWatch(cfg, dirs, Store.setting("imap_idle", "true") == "true", Store.setting("imap_every", IMAP_EVERY).trim().toLongOrNull()?.coerceIn(5, 1440) ?: 15)
}

/**
 * Compromesso tra batteria e ritardo. Con IDLE la connessione resta aperta e il server avvisa subito, ma su rete mobile può cadere senza che il telefono lo sappia:
 * per questo ogni 15 minuti al massimo una sveglia la rinnova e controlla, anche a telefono addormentato. Senza IDLE ci si collega solo a ogni intervallo.
 */
internal fun mailSources(): List<Source> = listOf(Source("Email", "email_received", key = ::watch) {
    val w = watch(acts) as? MailWatch ?: return@Source; val p = statePrefs(c)
    val dirs = w.folders.sorted().sortedBy { it != "INBOX" }
    if (dirs.size > MAX_FOLDERS) Store.log("E", "", "Email: ${tr("al massimo $MAX_FOLDERS cartelle insieme, ignorate", "at most $MAX_FOLDERS folders at once, ignored")}: ${dirs.drop(MAX_FOLDERS).joinToString()}")
    val all = dirs.take(MAX_FOLDERS).map { dir ->
        val key = markKey(w.cfg, dir); val lock = c.getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "autodroid:mail").apply { setReferenceCounted(false) }
        ImapWatcher({ imapConnect(w.cfg) }, w.cfg.host, dir, w.idle, { ImapMark.parse(p.getString(key, null)) }, { p.edit().putString(key, it.toString()).commit() }, SystemClock::elapsedRealtime,
            { on -> if (on) lock.acquire(60_000) else if (lock.isHeld) lock.release() }, log = { Store.log("I", "", "Email ($dir): $it") }, problem = { Store.log("E", acts.filter { x -> FolderName.norm(x.a["folder"]) == dir }.mapNotNull { x -> x.macro?.name }.distinct().joinToString(), "Email ($dir): $it") }) { m -> Sources.briefWake(c); emitIf("email_received", mailVars(m, dir)) }.also { k -> onStop { k.close(); if (lock.isHeld) lock.release() } }
    }
    all.forEach { scope.launch { it.run() } }
    suspend fun tick() = coroutineScope { all.forEach { launch { it.tick() } } }
    onNewNetwork { scope.launch { tick() } }
    val period = (if (w.idle) minOf(w.minutes, 15) else w.minutes) * 60_000; var first = true
    scope.launch { rounds("mail", 70_000, Channel()) { if (first) first = false else tick(); period } }
})
