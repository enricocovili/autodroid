package org.autodroid.app.ui

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.*
import org.autodroid.app.core.*
import org.autodroid.app.engine.*

@Composable fun ImapScreen() {
    val scope = rememberCoroutineScope(); var busy by remember { mutableStateOf(false) }; var ok by remember { mutableStateOf<String?>(null) }; var bad by remember { mutableStateOf<String?>(null) }
    // Il server si salva per ultimo: finché manca, nessuna connessione parte con dati incompleti.
    SettingsForm(tr("Email in arrivo (IMAP)", "Incoming email (IMAP)"), linkedMapOf("imap_port" to "993", "imap_security" to "tls", "imap_user" to "", "imap_pass" to "", "imap_idle" to "true", "imap_every" to IMAP_EVERY, "imap_host" to ""), { f ->
        val h = f["imap_host"]!!.trim()
        when {
            "/" in h || " " in h || ":" in h -> tr("Scrivi solo il nome del server, senza imap:// o porta", "Enter only the server name, without imap:// or port")
            f["imap_port"]!!.trim().toIntOrNull() !in 1..65535 -> tr("La porta deve essere tra 1 e 65535", "The port must be between 1 and 65535")
            f["imap_every"]!!.trim().toIntOrNull() !in 5..1440 -> tr("L'intervallo deve essere tra 5 e 1440 minuti", "The interval must be between 5 and 1440 minutes")
            h.isNotEmpty() && f["imap_user"]!!.isBlank() -> tr("Inserisci l'utente", "Enter the user")
            else -> null
        }
    }) { get, set ->
        fun put(k: String, v: String) { set(k, v); ok = null; bad = null }
        item { Text(tr("Serve al trigger «Email ricevuta». I messaggi si leggono senza segnarli come letti e gli allegati non vengono scaricati. Con Gmail e altri servizi occorre una password per le app; Outlook.com e Microsoft 365 non accettano più l'accesso con password.", "Used by the “Email received” trigger. Messages are read without marking them as read, and attachments are not downloaded. Gmail and other services need an app password; Outlook.com and Microsoft 365 no longer accept password sign-in."), Modifier.padding(bottom = 16.dp), color = MaterialTheme.colorScheme.onSurfaceVariant) }
        item { Plain("h", "Server", get("imap_host"), "imap.example.com", type = KeyboardType.Uri) { put("imap_host", it) } }
        item { Labeled(tr("Sicurezza", "Security")) { val ports = mapOf("tls" to "993", "starttls" to "143"); SelectBox(tr("Sicurezza", "Security"), get("imap_security"), listOf("tls" to "SSL/TLS", "starttls" to "STARTTLS")) { if (get("imap_port") == ports[get("imap_security")]) put("imap_port", ports[it]!!); put("imap_security", it) } } }
        item { Plain("p", tr("Porta", "Port"), get("imap_port"), type = KeyboardType.Number) { put("imap_port", it) } }
        item { Plain("u", tr("Utente", "User"), get("imap_user"), "nome@example.com", type = KeyboardType.Email) { put("imap_user", it) } }
        item { Plain("w", "Password", get("imap_pass"), secret = true, type = KeyboardType.Password) { put("imap_pass", it) } }
        item { Panel(Modifier.padding(bottom = 20.dp)) { SwitchLine(tr("Avviso immediato", "Instant notice"), tr("Resta collegato al server, se lo consente. Spento, si collega solo a ogni controllo e consuma meno batteria.", "Stays connected to the server, if it allows it. When off, it connects only for each check and uses less battery."), get("imap_idle") == "true") { put("imap_idle", it.toString()) } } }
        item { Plain("e", tr("Controlla ogni (minuti)", "Check every (minutes)"), get("imap_every"), type = KeyboardType.Number) { put("imap_every", it.filter { x -> x.isDigit() }.take(4)) }
            Hint(tr("Con l'avviso immediato il controllo avviene comunque almeno ogni 15 minuti, perché la connessione può cadere senza che il telefono se ne accorga. A telefono fermo Android può ritardarlo.", "With instant notice a check still happens at least every 15 minutes, because the connection can drop without the phone noticing. Android may delay it while the phone is idle.")); Spacer(Modifier.height(18.dp)) }
        item {
            OutlinedButton({
                val c = imapCfg(get) ?: return@OutlinedButton; busy = true; ok = null; bad = null
                scope.launch {
                    try { val (n, l) = imapTry(c); ok = tr("Accesso riuscito: $n messaggi in arrivo.", "Signed in: $n messages in the inbox.") + if (l.isEmpty()) "" else tr(" Cartelle: ", " Folders: ") + l.take(40).joinToString(", ") + if (l.size > 40) "…" else "" }
                    catch (e: CancellationException) { throw e } catch (e: Exception) { bad = e.message ?: e.toString() }
                    busy = false
                }
            }, enabled = !busy && get("imap_host").isNotBlank() && get("imap_user").isNotBlank()) { if (busy) { CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp); Spacer(Modifier.width(8.dp)) }; Text(tr("Prova il collegamento", "Test the connection")) }
            ok?.let { Hint(it) }; bad?.let { Hint(it, true) }
        }
        item { Spacer(Modifier.height(12.dp)); Hint(tr("Il mittente di un'email si può falsificare: per azioni delicate aggiungi una conferma alla macro.", "The sender of an email can be forged: add a confirmation to the macro before sensitive actions.")) }
    }
}
