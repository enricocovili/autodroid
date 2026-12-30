package org.autodroid.app.core

/** Macro pronta all'uso: si apre nell'editor e nasce solo quando l'utente la salva. */
class Template(val cat: Cat, val it: String, val en: String, val itDesc: String, val enDesc: String, private val make: () -> Macro) {
    val title get() = tr(it, en)
    val desc get() = tr(itDesc, enDesc)
    fun build() = make().copy(name = title, description = desc)
}

object Templates {
    private fun n(type: String, vararg p: Pair<String, String>, c: List<Node> = emptyList(), then: List<Node> = emptyList(), otherwise: List<Node> = emptyList()) =
        Node(type, mapOf(*p), constraints = c, children = then, orElse = otherwise)
    private fun m(triggers: List<Node>, vararg actions: Node, cond: List<Node> = emptyList(), mode: RunMode = RunMode.PARALLEL, locals: List<String> = emptyList()) =
        Macro(locals = locals.associateWith { "".toJson() }, triggers = triggers, actions = actions.toList(), constraints = cond, mode = mode)
    private fun secretTopic() = "autodroid-" + newId().replace("-", "") + newId().take(4)

    /** Filtro sul telefono: i messaggi senza alcun riferimento di tempo non arrivano mai al servizio AI. */
    const val WHEN = """(?i)(\d[:.]\d\d|\d ?[/-] ?\d|\balle? |\bore \d|\d ?(am|pm)\b|oggi|doman|dopodoman|staser|stamat|stanott|pomerig|mattin|\bsera\b|luned|marted|mercoled|gioved|venerd|sabato|domenic|weekend|fine settimana|prossim|gennaio|febbraio|marzo|aprile|maggio|giugno|luglio|agosto|settembre|ottobre|novembre|dicembre|today|tomorrow|tonight|morning|afternoon|evening|monday|tuesday|wednesday|thursday|friday|saturday|sunday|\bnext )"""

    val all: List<Template> = listOf(
        Template(Cat.AI, "Impegni da WhatsApp al calendario", "WhatsApp appointments to calendar", "L'AI legge i messaggi che parlano di date o orari, riconosce gli impegni e, se approvi, li aggiunge al calendario. Nel trigger puoi limitarla alle chat che scegli.", "The AI reads messages that mention dates or times, spots appointments and, if you approve, adds them to the calendar. In the trigger you can limit it to the chats you choose.") {
            m(listOf(n("notification", "state" to "posted", "app" to "com.whatsapp")),
                n("ai_ask",
                    "prompt" to tr("Il messaggio contiene un impegno a cui dovrei partecipare io, con un giorno preciso? Una proposta ancora da confermare vale come impegno. Pubblicità, notizie e racconti di fatti passati no.", "Does the message contain an appointment I should attend, on a specific day? A proposal still to be confirmed counts as an appointment. Adverts, news and stories about the past do not."),
                    "input" to tr("Chat: {not_title}\nMessaggio: {notification}", "Chat: {not_title}\nMessage: {notification}"),
                    "out" to AiSpec.format(listOf(AiField("impegno", "bool", tr("Vero solo se c'è un impegno con un giorno preciso", "True only if there is an appointment on a specific day")), AiField("titolo", "text", tr("Titolo breve, con il nome di chi scrive se utile", "Short title, with the sender's name if useful")), AiField("inizio", "datetime", tr("Quando inizia", "When it starts")),
                        AiField("tutto_il_giorno", "bool", tr("Vero se il messaggio non indica un orario", "True if the message gives no time")), AiField("durata", "number", tr("Durata in minuti, solo se indicata", "Duration in minutes, only if stated")), AiField("luogo", "text", tr("Dove, solo se indicato", "Where, only if stated")))),
                    "var" to "evento"),
                n("if", c = listOf(n("compare", "a" to "{v=evento[impegno]}", "op" to "==", "b" to "true"), n("compare", "a" to "{v=evento[inizio]}", "op" to "!=", "b" to "")), then = listOf(
                    n("approve", "title" to tr("Aggiungere al calendario?", "Add to calendar?"), "text" to tr("{v=evento[titolo]}\n{v=evento[inizio]} {v=evento[luogo]}\n\nDa {not_title}: {notification}", "{v=evento[titolo]}\n{v=evento[inizio]} {v=evento[luogo]}\n\nFrom {not_title}: {notification}"), "yes" to tr("Aggiungi", "Add"), "no" to tr("Ignora", "Ignore")),
                    n("calendar_add", "title" to "{v=evento[titolo]}", "start" to "{v=evento[inizio]}", "duration" to "{v=evento[durata]}", "all_day" to "{v=evento[tutto_il_giorno]}", "location" to "{v=evento[luogo]}", "description" to tr("Da WhatsApp, {not_title}: {notification}", "From WhatsApp, {not_title}: {notification}"), "reminder" to "60"),
                )),
                cond = listOf(n("compare", "a" to "{notification}", "op" to "=~", "b" to WHEN)), locals = listOf("evento"))
        },
        Template(Cat.AI, "Condividi con l'agente", "Share with the agent", "Condividi un testo da qualsiasi app con AutoDroid: l'agente decide se creare un evento, copiare un dato utile o mostrarti un riassunto. Ti chiede conferma prima di agire.", "Share text from any app with AutoDroid: the agent decides whether to create an event, copy a useful detail or show you a summary. It asks before acting.") {
            m(listOf(n("share", "kind" to "text")), n("ai_agent",
                "prompt" to tr("Aiutami con il testo che ho condiviso. Se contiene un appuntamento, crea l'evento. Se contiene un codice o un indirizzo che potrei dover incollare, copialo. Altrimenti mostrami un riassunto di due frasi.", "Help me with the text I shared. If it contains an appointment, create the event. If it contains a code or an address I may need to paste, copy it. Otherwise show me a two-sentence summary."), "input" to "{shared_text}",
                then = listOf(
                    n("calendar_add", "_tool" to tr("Crea un evento nel calendario", "Creates a calendar event"), "title" to tr("{ai=titolo: titolo breve}", "{ai=title: short title}"), "start" to tr("{ai=inizio: nel formato yyyy-MM-dd HH:mm}", "{ai=start: in the format yyyy-MM-dd HH:mm}"), "location" to tr("{ai=luogo: dove, vuoto se non indicato}", "{ai=place: where, empty if not stated}")),
                    n("clipboard_set", "_tool" to tr("Copia un testo negli appunti", "Copies text to the clipboard"), "text" to tr("{ai=testo: solo il dato da copiare}", "{ai=text: only the detail to copy}")),
                    n("notify", "_tool" to tr("Mostra un riassunto all'utente", "Shows the user a summary"), "title" to tr("Riassunto", "Summary"), "text" to tr("{ai=riassunto: il riassunto}", "{ai=summary: the summary}")),
                )))
        },
        Template(Cat.SENSOR, "Scuoti per la torcia", "Shake for torch", "Scuoti il telefono per accendere o spegnere la torcia.", "Shake the phone to turn the torch on or off.") {
            m(listOf(n("shake")), n("vibrate", "ms" to "80"), n("torch", "state" to "toggle"))
        },
        Template(Cat.AUDIO, "Silenzioso di notte", "Silent at night", "Silenzia la suoneria alle 23 e la riattiva alle 7. Cambia gli orari a piacere.", "Mutes the ringer at 23:00 and restores it at 7:00. Adjust the times to taste.") {
            m(listOf(n("time", "time" to "23:00"), n("time", "time" to "07:00")),
                n("if", c = listOf(n("time_range", "from" to "23:00", "to" to "07:00")), then = listOf(n("ringer_mode", "mode" to "silent")), otherwise = listOf(n("ringer_mode", "mode" to "normal"))))
        },
        Template(Cat.DEVICE, "Avviso batteria scarica", "Low battery alert", "Sotto il 20%, se non è in carica, avvisa con una notifica e a voce.", "Below 20%, when not charging, alerts you with a notification and out loud.") {
            m(listOf(n("battery_level", "op" to "below", "value" to "20")),
                n("notify", "title" to tr("Batteria al {battery}%", "Battery at {battery}%"), "text" to tr("Collega il caricatore", "Plug in the charger")),
                n("speak", "text" to tr("Batteria al {battery} per cento", "Battery at {battery} percent")),
                cond = listOf(n("not", then = listOf(n("power", "state" to "on")))))
        },
        Template(Cat.DEVICE, "Stacca il caricatore all'80%", "Unplug at 80%", "Quando la carica raggiunge l'80% ti ricorda di scollegare il telefono.", "Reminds you to unplug the phone when it reaches 80%.") {
            m(listOf(n("battery_level", "op" to "above", "value" to "80")),
                n("notify", "title" to tr("Carica all'{battery}%", "Charged to {battery}%"), "text" to tr("Puoi scollegare il caricatore", "You can unplug the charger")),
                cond = listOf(n("power", "state" to "on")))
        },
        Template(Cat.CONN, "Vibrazione in ufficio", "Vibrate at the office", "Collegandoti al Wi-Fi dell'ufficio passa a vibrazione, uscendo riattiva la suoneria. Imposta il nome della rete.", "Switches to vibrate on the office Wi-Fi and back to ringing when you leave. Set the network name.") {
            m(listOf(n("wifi_ssid", "state" to "connected"), n("wifi_ssid", "state" to "disconnected")),
                n("if", c = listOf(n("wifi", "state" to "connected")), then = listOf(n("ringer_mode", "mode" to "vibrate")), otherwise = listOf(n("ringer_mode", "mode" to "normal"))))
        },
        Template(Cat.LOCATION, "Dove ho parcheggiato", "Where I parked", "Quando il telefono si scollega dal Bluetooth dell'auto salva la posizione e la mostra in una notifica. Scegli il dispositivo dell'auto.", "Saves the location and shows it in a notification when the phone disconnects from the car's Bluetooth. Choose the car device.") {
            m(listOf(n("bluetooth", "state" to "disconnected")), n("location_get", "var" to "parcheggio"),
                n("notify", "title" to tr("Auto parcheggiata", "Car parked"), "text" to "{v=parcheggio}", "url" to "geo:{v=parcheggio}?q={v=parcheggio}"))
        },
        Template(Cat.NOTIF, "Leggi le notifiche ad alta voce", "Read notifications aloud", "Con le cuffie collegate legge mittente e testo delle notifiche. Scegli le app da ascoltare.", "Reads the sender and text of notifications while headphones are connected. Choose the apps to listen to.") {
            m(listOf(n("notification", "state" to "posted")), n("speak", "text" to "{not_app_name}. {not_title}. {notification}"),
                cond = listOf(n("headset", "state" to "on")), mode = RunMode.QUEUE)
        },
        Template(Cat.NOTIF, "Risposta automatica", "Automatic reply", "Risponde ai messaggi di WhatsApp mentre Non disturbare è attivo, al massimo una volta ogni 5 minuti.", "Replies to WhatsApp messages while Do Not Disturb is on, at most once every 5 minutes.") {
            m(listOf(n("notification", "state" to "posted", "app" to "com.whatsapp")),
                n("notif_reply", "text" to tr("Ora non posso rispondere, ti scrivo appena possibile.", "I can't reply right now, I'll write back as soon as I can.")), n("wait", "seconds" to "300"),
                cond = listOf(n("dnd", "state" to "on")), mode = RunMode.SKIP)
        },
        Template(Cat.WEB, "Inoltra le notifiche a un webhook", "Forward notifications to a webhook", "Invia app, titolo e testo di ogni notifica al tuo indirizzo web. Inserisci l'URL e scegli le app.", "Sends the app, title and text of each notification to your web address. Enter the URL and choose the apps.") {
            m(listOf(n("notification", "state" to "posted")), n("http", "method" to "POST", "url" to "https://", "type" to "text/plain", "body" to "{not_app_name}\n{not_title}\n{notification}"), mode = RunMode.QUEUE)
        },
        Template(Cat.WEB, "Torcia da webhook", "Torch from a webhook", "Una richiesta al server HTTP del telefono accende o spegne la torcia. Attiva prima il server nelle impostazioni.", "A request to the phone's HTTP server toggles the torch. Enable the server in settings first.") {
            m(listOf(n("webhook", "path" to "torch")), n("torch", "state" to "toggle"))
        },
        Template(Cat.WEB, "Messaggi da Internet con ntfy", "Messages from the Internet via ntfy", "Mostra come notifica ciò che invii al tuo argomento ntfy, da qualsiasi luogo. Il nome dell'argomento è casuale: tienilo riservato.", "Shows whatever you send to your ntfy topic as a notification, from anywhere. The topic name is random: keep it private.") {
            m(listOf(n("ntfy", "topic" to secretTopic())), n("notify", "title" to "{ntfy_title}", "text" to "{ntfy_message}"), mode = RunMode.QUEUE)
        },
        Template(Cat.COMM, "Inoltra gli SMS per email", "Forward SMS by email", "Ogni SMS ricevuto arriva anche nella tua casella. Imposta il destinatario e l'account SMTP.", "Every SMS you receive also reaches your inbox. Set the recipient and the SMTP account.") {
            m(listOf(n("sms")), n("email_smtp", "to" to "", "subject" to tr("SMS da {sms_name} {sms_number}", "SMS from {sms_name} {sms_number}"), "body" to "{sms_message}"), mode = RunMode.QUEUE)
        },
        Template(Cat.COMM, "Promemoria chiamate perse", "Missed call reminder", "Dieci minuti dopo una chiamata persa ti ricorda di richiamare.", "Reminds you to call back ten minutes after a missed call.") {
            m(listOf(n("call_missed")), n("wait", "seconds" to "600"), n("notify", "title" to tr("Richiama {call_name}", "Call back {call_name}"), "text" to "{call_number}"))
        },
        Template(Cat.AUDIO, "Musica con le cuffie", "Music with headphones", "Collegando le cuffie riprende la riproduzione, scollegandole la mette in pausa.", "Resumes playback when headphones are connected and pauses it when they are removed.") {
            m(listOf(n("headset", "state" to "on"), n("headset", "state" to "off")),
                n("if", c = listOf(n("headset", "state" to "on")), then = listOf(n("media_control", "command" to "play")), otherwise = listOf(n("media_control", "command" to "pause"))))
        },
        Template(Cat.TIME, "Buongiorno parlato", "Spoken good morning", "Alle 7:30 dei giorni feriali dice la data e il livello della batteria.", "Says the date and battery level at 7:30 on weekdays.") {
            m(listOf(n("time", "time" to "07:30", "days" to "1,2,3,4,5")), n("speak", "text" to tr("Buongiorno. Oggi è {date=EEEE d MMMM}. Batteria al {battery} per cento.", "Good morning. Today is {date=EEEE d MMMM}. Battery at {battery} percent.")))
        },
        Template(Cat.FILES, "Diario della batteria", "Battery diary", "Ogni ora aggiunge data e livello della batteria a un file.", "Adds the date and battery level to a file every hour.") {
            m(listOf(n("interval", "every" to "60", "unit" to "min")), n("file_write", "path" to "batteria.csv", "text" to "{date=yyyy-MM-dd HH:mm};{battery}", "mode" to "append"))
        },
    )
}
