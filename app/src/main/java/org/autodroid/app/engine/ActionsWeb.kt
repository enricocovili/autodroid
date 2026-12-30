package org.autodroid.app.engine

import android.content.Intent
import android.net.Uri
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import javax.net.ssl.HttpsURLConnection
import kotlinx.serialization.json.*
import org.autodroid.app.core.*
import org.autodroid.app.engine.Kit.action
import org.autodroid.app.engine.Kit.ctx
import org.autodroid.app.engine.Kit.io
import org.autodroid.app.engine.Kit.launch
import org.autodroid.app.engine.Kit.required
import org.autodroid.app.engine.Kit.save

/** Righe di un campo, risolte una alla volta: un a capo dentro un valore esterno non crea nuove righe. */
internal fun Args.rows(k: String) = raw(k).lines().filter { it.isNotBlank() }.map { Magic.resolve(it, scope) }

/** Errori di rete in parole comprensibili, senza riportare l'URL (può contenere token). */
internal suspend fun <T> net(f: suspend () -> T): T = try { io(f) }
    catch (e: java.net.UnknownHostException) { fail(tr("Server non trovato: controlla l'indirizzo e la connessione", "Server not found: check address and connection")) }
    catch (e: java.net.SocketTimeoutException) { fail(tr("Il server non risponde (tempo scaduto)", "The server is not responding (timeout)")) }
    catch (e: javax.net.ssl.SSLException) { fail(tr("Connessione sicura non riuscita", "Secure connection failed") + ": ${e.message?.take(150)}") }
    catch (e: java.net.MalformedURLException) { fail(tr("Indirizzo non valido", "Invalid address")) }
    catch (e: IOException) { fail(tr("Errore di rete", "Network error") + ": ${e.message?.take(200) ?: e.javaClass.simpleName}") }

/** POST di un JSON; ritorna lo stato e il corpo. */
internal suspend fun postJson(url: String, body: JsonObject, headers: List<Pair<String, String>> = emptyList()): HttpReply =
    net { HttpClient.send(HttpCall(url, "POST", headers + ("Content-Type" to "application/json; charset=utf-8"), body.toString().toByteArray(), 20_000)) }

internal fun webActions() {
    val c = Cat.WEB
    val body = setOf("POST", "PUT", "PATCH", "DELETE")
    action("http", c, "Richiesta HTTP", "HTTP request", text("url", "Indirizzo", "URL", hint = "https://…"), choice("method", "Metodo", "Method", "GET", "POST", "PUT", "PATCH", "DELETE", "HEAD"),
        multi("body", "Corpo", "Body", showIf = "method" to body), text("type", "Tipo di contenuto", "Content type", "application/json", showIf = "method" to body),
        multi("headers", "Intestazioni (Nome: valore, una per riga)", "Headers (Name: value, one per line)"), text("user", "Utente (accesso basic)", "User (basic auth)"), text("pass", "Password", "Password"),
        numb("timeout", "Tempo massimo (secondi)", "Timeout (seconds)", "30"), flag("follow", "Segui i reindirizzamenti", "Follow redirects", true), flag("strict", "Segnala errore se la risposta è 4xx o 5xx", "Report 4xx and 5xx as errors", true),
        variable("var", "Risposta nella variabile", "Response to variable"), variable("var_code", "Codice di stato nella variabile", "Status code to variable"), variable("var_headers", "Intestazioni di risposta nella variabile", "Response headers to variable"),
        text("file", "Scarica nel file", "Download to file"), numb("max_mb", "Dimensione massima (MB)", "Maximum size (MB)", "50")) { a ->
        val m = a["method"].uppercase(); val h = try { HttpClient.headers(a.rows("headers")).toMutableList() } catch (e: IOException) { fail(e.message!!) }
        if (a["user"].isNotEmpty() || a["pass"].isNotEmpty()) h += HttpClient.basic(a["user"], a["pass"])
        val b = a["body"].takeIf { m in body && it.isNotEmpty() }?.toByteArray() ?: if (m in setOf("POST", "PUT", "PATCH")) ByteArray(0) else null
        if (b != null && b.isNotEmpty() && h.none { it.first.equals("Content-Type", true) }) h += "Content-Type" to a["type"].ifBlank { "text/plain" }.replace(Regex("[\\r\\n]"), " ").let { if ("charset" in it || it.startsWith("multipart")) it else "$it; charset=utf-8" }
        val f = a["file"].takeIf { it.isNotBlank() }?.let { Files.path(it, write = true) }
        val mb = a.num("max_mb", 50.0).coerceIn(0.001, 2000.0)
        val r = net { HttpClient.send(HttpCall(a.required("url").trim(), m, h, b, (a.num("timeout", 30.0) * 1000).toInt().coerceIn(500, 600_000), a.bool("follow"), f, if (f != null) (mb * 1e6).toLong() else minOf(mb * 1e6, 4e6).toLong())) }
        a.save(r.code.toDouble(), "var_code"); a.save(r.headers, "var_headers"); a.save(f?.takeIf { r.code < 400 }?.path ?: r.body)
        if (r.code >= 400 && a.bool("strict")) fail("HTTP ${r.code}: ${r.body.replace(Regex("\\s+"), " ").take(200)}")
        if (f != null && r.code < 400) Files.scan(f)
    }
    action("webhook_reply", c, "Rispondi al webhook", "Reply to webhook", multi("body", "Risposta", "Response"), numb("code", "Codice di stato", "Status code", "200"), choice("type", "Tipo di contenuto", "Content type", "text/plain|Testo|Text", "application/json|JSON|JSON", "text/html|HTML|HTML"), needs = setOf(Need.HTTP)) { a ->
        val id = a.scope.event?.get("http_request_id").orEmpty().ifEmpty { fail(tr("Questa macro non è partita da un webhook che attende risposta", "This macro was not started by a webhook awaiting a response")) }
        if (!Bridge.httpRespond(id, a.int("code", 200).coerceIn(200, 599), a["type"], a["body"])) fail(tr("La richiesta non è più in attesa", "The request is no longer waiting"))
    }
    action("ntfy_send", c, "Invia con ntfy", "Send with ntfy", text("topic", "Argomento", "Topic"), text("title", "Titolo", "Title"), multi("text", "Messaggio", "Message"), choice("priority", "Priorità", "Priority", "3|Normale|Default", "5|Urgente|Urgent", "4|Alta|High", "2|Bassa|Low", "1|Minima|Min"),
        text("tags", "Etichette (separate da virgola)", "Tags (comma separated)"), text("click", "Indirizzo da aprire al tocco", "URL opened on tap"), text("server", "Server (vuoto = ntfy.sh o quello impostato)", "Server (empty = configured or ntfy.sh)"), text("token", "Token di accesso", "Access token")) { a ->
        val o = buildJsonObject {
            put("topic", a.required("topic").trim()); put("message", a["text"]); put("priority", a.int("priority", 3))
            if (a["title"].isNotBlank()) put("title", a["title"]); if (a["click"].isNotBlank()) put("click", a["click"].trim())
            a["tags"].split(",").map { it.trim() }.filter { it.isNotEmpty() }.let { l -> if (l.isNotEmpty()) putJsonArray("tags") { l.forEach { add(it) } } }
        }
        val own = a["server"].isBlank(); val tok = a["token"].trim().ifEmpty { if (own) Store.setting("ntfy_token") else "" }
        val r = postJson(a["server"].trim().ifEmpty { Store.setting("ntfy_server").ifBlank { "https://ntfy.sh" } }.trimEnd('/') + "/", o, if (tok.isEmpty()) emptyList() else listOf("Authorization" to "Bearer $tok"))
        if (r.code >= 300) fail("ntfy: HTTP ${r.code} ${r.body.take(200)}")
    }
    action("mqtt_send", c, "Pubblica su MQTT", "Publish to MQTT", text("topic", "Argomento", "Topic"), multi("payload", "Messaggio", "Message"), choice("qos", "Conferma di consegna (QoS)", "Delivery (QoS)", "0|Nessuna (0)|None (0)", "1|Almeno una volta (1)|At least once (1)"), flag("retain", "Conserva sul broker", "Retain"), needs = setOf(Need.MQTT)) { a ->
        val t = a.required("topic"); if (t.any { it == '#' || it == '+' || it == '\u0000' }) fail(tr("L'argomento non può contenere # o +", "Topic cannot contain # or +"))
        Bridge.mqttPublish(t, a["payload"], a.int("qos").coerceIn(0, 1), a.bool("retain"))
    }
    action("udp", c, "Invia pacchetto UDP", "Send UDP packet", text("host", "Indirizzo", "Host"), numb("port", "Porta", "Port"), multi("text", "Contenuto", "Content"), flag("hex", "Il contenuto è esadecimale", "Content is hexadecimal")) { a ->
        val d = if (a.bool("hex")) a["text"].filterNot { it.isWhitespace() || it == ':' }.let { h -> if (h.length % 2 != 0 || h.any { Character.digit(it, 16) < 0 }) fail(tr("Contenuto esadecimale non valido", "Invalid hexadecimal content")); h.chunked(2).map { it.toInt(16).toByte() }.toByteArray() } else a["text"].toByteArray()
        val p = a.int("port"); if (p !in 1..65535) fail(tr("Porta non valida", "Invalid port"))
        net { DatagramSocket().use { it.broadcast = true; it.send(DatagramPacket(d, d.size, InetAddress.getByName(a.required("host").trim()), p)) } }
    }
    action("open_url", c, "Apri pagina web", "Open web page", text("url", "Indirizzo", "URL", hint = "https://…"), needs = setOf(Need.OVERLAY)) { a ->
        val u = a.required("url").trim().let { if (Regex("^[A-Za-z][A-Za-z0-9+.-]*:.*").matches(it)) it else "https://$it" }
        launch(Intent(Intent.ACTION_VIEW, Uri.parse(u)))
    }
    action("ping", c, "Verifica se un server risponde", "Check if a server responds", text("host", "Indirizzo", "Host"), numb("port", "Porta TCP (vuoto = ping)", "TCP port (empty = ping)"), numb("timeout", "Tempo massimo (secondi)", "Timeout (seconds)", "5"),
        variable("var", "Esito nella variabile (vero/falso)", "Result to variable (true/false)"), variable("var_ms", "Tempo in millisecondi nella variabile", "Milliseconds to variable")) { a ->
        val h = a.required("host").trim(); if (!Regex("[A-Za-z0-9_][A-Za-z0-9._:%-]*").matches(h)) fail(tr("Indirizzo non valido", "Invalid host"))
        val t = a.num("timeout", 5.0).coerceIn(1.0, 60.0); val port = a.int("port")
        val ms: Double? = if (port > 0) io { try { val s = System.nanoTime(); Socket().use { it.connect(InetSocketAddress(h, port), (t * 1000).toInt()) }; (System.nanoTime() - s) / 1e6 } catch (e: IOException) { null } }
            else Shell.plain("ping -c 1 -W ${t.toInt()} ${Shell.q(h)}", t.toInt() + 5).let { r -> if (r.ok) Regex("time[=<]([0-9.]+)").find(r.out)?.groupValues?.get(1)?.toDoubleOrNull() ?: 0.0 else null }
        a.save(ms != null); a.save(ms?.let { Math.round(it * 10) / 10.0 } ?: -1.0, "var_ms")
    }
}

internal fun messageActions() {
    val c = Cat.COMM
    action("sms_send", c, "Invia SMS", "Send SMS", text("number", "Numero (più numeri separati da virgola)", "Number (comma separated)"), multi("text", "Messaggio", "Message"), choice("sim", "SIM", "SIM", "|Predefinita|Default", "0|SIM 1|SIM 1", "1|SIM 2|SIM 2"), needs = setOf(Need.SMS_TX)) { a -> Sms.send(a) }
    action("email_smtp", c, "Invia email", "Send email", text("to", "A (più indirizzi separati da virgola)", "To (comma separated)"), text("subject", "Oggetto", "Subject"), multi("body", "Messaggio", "Message"), flag("html", "Il messaggio è HTML", "Message is HTML"),
        text("cc", "Cc", "Cc"), text("bcc", "Ccn", "Bcc"), text("file", "File da allegare", "Attachment"), needs = setOf(Need.SMTP)) { a ->
        fun s(k: String) = Store.setting(k)
        val host = s("smtp_host").trim(); if (host.isEmpty()) fail(tr("Configura prima l'account email nelle impostazioni", "Set up the email account in settings first"))
        val sec = s("smtp_security").let { if (it == "starttls") it else "tls" }
        val att = a["file"].takeIf { it.isNotBlank() }?.let { p -> io { Files.read(p, 20_000_000).let { (n, m, d) -> Attachment(n, m, d) } } }
        val m = Mail(Address.list(a.required("to")), a["subject"], a["body"], Address.list(a["cc"]), Address.list(a["bcc"]), a.bool("html"), att)
        try { io { SmtpClient(SmtpConfig(host, s("smtp_port").trim().toIntOrNull() ?: if (sec == "tls") 465 else 587, sec, s("smtp_user").trim(), s("smtp_pass"), s("smtp_from").trim()), verifier = HttpsURLConnection.getDefaultHostnameVerifier()).send(m) } } catch (e: SmtpError) { fail(e.message!!) }
    }
    action("email_compose", c, "Prepara email nell'app di posta", "Compose email in mail app", text("to", "A", "To"), text("subject", "Oggetto", "Subject"), multi("body", "Messaggio", "Message"), text("file", "File da allegare", "Attachment"), Field("app", "App di posta (vuoto = quella predefinita)", "Mail app (empty = default)", FT.APPS), needs = setOf(Need.OVERLAY)) { a ->
        val to = Address.list(a["to"]).toTypedArray(); val f = a["file"]
        val i = if (f.isBlank()) Intent(Intent.ACTION_SENDTO, Uri.parse("mailto:")) else Intent(Intent.ACTION_SEND).setType("message/rfc822").putExtra(Intent.EXTRA_STREAM, Files.shareUri(f)).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION).also { it.selector = Intent(Intent.ACTION_SENDTO, Uri.parse("mailto:")) }
        a.list("app").firstOrNull()?.let { i.setPackage(it) }
        launch(i.putExtra(Intent.EXTRA_EMAIL, to).putExtra(Intent.EXTRA_SUBJECT, a["subject"]).putExtra(Intent.EXTRA_TEXT, a["body"]))
    }
    action("whatsapp", c, "Messaggio WhatsApp", "WhatsApp message", text("number", "Numero con prefisso (es. +39…)", "Number with country code"), multi("text", "Messaggio", "Message"), choice("app", "App", "App", "com.whatsapp|WhatsApp|WhatsApp", "com.whatsapp.w4b|WhatsApp Business|WhatsApp Business"),
        flag("auto", "Premi Invia automaticamente (schermo sbloccato, serve accessibilità)", "Press Send automatically (unlocked screen, needs accessibility)"), flag("back", "Dopo l'invio torna all'app precedente", "Return to previous app after sending"), text("prefix", "Prefisso se il numero non lo contiene", "Country code if missing", "39"), needs = setOf(Need.OVERLAY)) { a -> WhatsApp.run(a) }
    action("telegram_bot", c, "Messaggio Telegram (bot)", "Telegram message (bot)", text("chat", "ID della chat", "Chat ID"), multi("text", "Messaggio", "Message"), text("token", "Token del bot (vuoto = quello impostato)", "Bot token (empty = from settings)"), flag("silent", "Senza suono", "Silent")) { a ->
        val tok = a["token"].trim().ifEmpty { Store.setting("telegram_token").trim() }
        if (!Regex("[0-9]+:[A-Za-z0-9_-]+").matches(tok)) fail(tr("Token del bot mancante o non valido", "Missing or invalid bot token"))
        for (part in a.required("text").chunked(4000)) {
            val r = postJson("https://api.telegram.org/bot$tok/sendMessage", buildJsonObject { put("chat_id", a.required("chat").trim()); put("text", part); put("disable_notification", a.bool("silent")) })
            if (r.code >= 300) fail("Telegram: " + (runCatching { Json.parseToJsonElement(r.body).jsonObject["description"]?.jsonPrimitive?.content }.getOrNull() ?: "HTTP ${r.code}"))
        }
    }
    action("share_text", c, "Condividi testo o file", "Share text or file", multi("text", "Testo", "Text"), text("subject", "Oggetto", "Subject"), text("file", "File", "File"), Field("app", "App (vuoto = scegli ogni volta)", "App (empty = choose each time)", FT.APPS), needs = setOf(Need.OVERLAY)) { a ->
        val i = Intent(Intent.ACTION_SEND).setType("text/plain"); if (a["text"].isNotEmpty()) i.putExtra(Intent.EXTRA_TEXT, a["text"]); if (a["subject"].isNotEmpty()) i.putExtra(Intent.EXTRA_SUBJECT, a["subject"])
        if (a["file"].isNotBlank()) Files.shareUri(a["file"]).let { u -> i.setType(ctx.contentResolver.getType(u) ?: "*/*").putExtra(Intent.EXTRA_STREAM, u).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION); i.clipData = android.content.ClipData.newRawUri("", u) }
        else if (a["text"].isEmpty()) fail(tr("Niente da condividere", "Nothing to share"))
        val pkg = a.list("app").firstOrNull(); launch(if (pkg != null) i.setPackage(pkg) else Intent.createChooser(i, null).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
    }
}
