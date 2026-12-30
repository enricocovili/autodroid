package org.autodroid.app.engine

import android.annotation.SuppressLint
import android.content.ContentUris
import android.content.ContentValues
import android.media.AudioManager
import android.net.Uri
import android.os.Bundle
import android.provider.CalendarContract as Cal
import android.provider.ContactsContract
import android.telecom.TelecomManager
import android.telephony.TelephonyManager
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import org.autodroid.app.core.*
import org.autodroid.app.engine.Kit.action
import org.autodroid.app.engine.Kit.ctx
import org.autodroid.app.engine.Kit.io
import org.autodroid.app.engine.Kit.need
import org.autodroid.app.engine.Kit.poll
import org.autodroid.app.engine.Kit.required
import org.autodroid.app.engine.Kit.save
import org.autodroid.app.engine.Kit.sys

/** Eventi di calendario tra due istanti (ms), comprese le ricorrenze. Il chiamante verifica il permesso. */
internal fun calendarEvents(from: Long, to: Long): List<Map<String, Any?>> {
    val u = Cal.Instances.CONTENT_URI.buildUpon().also { ContentUris.appendId(it, from); ContentUris.appendId(it, to) }.build()
    val f = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")
    val q = ctx.contentResolver.query(u, arrayOf(Cal.Instances.TITLE, Cal.Instances.DESCRIPTION, Cal.Instances.EVENT_LOCATION, Cal.Instances.BEGIN, Cal.Instances.END, Cal.Instances.ALL_DAY, Cal.Instances.AVAILABILITY, Cal.Instances.CALENDAR_DISPLAY_NAME, Cal.Instances.EVENT_ID, Cal.Instances.RRULE, Cal.Instances.RDATE, Cal.Instances.CALENDAR_ACCESS_LEVEL), "${Cal.Instances.VISIBLE} = 1", null, Cal.Instances.BEGIN) ?: fail(tr("Calendario non leggibile", "Calendar not readable"))
    return q.use { c -> buildList { while (c.moveToNext()) {
        val day = c.getInt(5) == 1
        // Gli eventi di un giorno intero sono salvati in UTC: si riportano alla mezzanotte locale.
        fun ms(i: Int) = c.getLong(i).let { if (day) Instant.ofEpochMilli(it).atZone(ZoneOffset.UTC).toLocalDateTime().atZone(ZoneId.systemDefault()).toInstant().toEpochMilli() else it }
        val b = ms(3); val e = ms(4); if (e <= from || b >= to) continue
        fun s(t: Long) = Instant.ofEpochMilli(t).atZone(ZoneId.systemDefault()).format(f)
        add(mapOf("title" to c.getString(0).orEmpty(), "description" to c.getString(1).orEmpty(), "location" to c.getString(2).orEmpty(), "start" to s(b), "end" to s(e), "start_time" to b / 1000.0, "end_time" to e / 1000.0, "all_day" to day, "busy" to (c.getInt(6) != Cal.Events.AVAILABILITY_FREE), "calendar" to c.getString(7).orEmpty(),
            "id" to c.getLong(8).toString(), "repeats" to !(c.getString(9).isNullOrEmpty() && c.getString(10).isNullOrEmpty()), "editable" to (c.getInt(11) >= Cal.Calendars.CAL_ACCESS_CONTRIBUTOR)))
    } } }
}

/** L'evento [id] che inizia in quel momento, come lo riporta «Leggi eventi»; null se non c'è più. */
internal fun calendarEvent(id: String, start: String): Map<String, Any?>? { val t = parseWhen(start).toInstant().toEpochMilli(); return calendarEvents(t - 1, t + 60_000).firstOrNull { it["id"] == id.trim() && (it["start_time"] as Double * 1000).toLong() in t until t + 60_000 } }

private fun changeable(a: Args): Map<String, Any?> {
    need(Need.CALENDAR); val e = calendarEvent(a.required("id"), a.required("start")) ?: fail(tr("Evento non trovato: usa id e inizio dati da «Leggi eventi del calendario»", "Event not found: use the id and start given by “Read calendar events”"))
    if (e["editable"] != true) fail(tr("Questo calendario è di sola lettura", "This calendar is read-only")); return e
}
/** Cambia una sola volta di un evento che si ripete, lasciando le altre. */
private fun exception(id: Long, begin: Long, v: ContentValues) {
    v.put(Cal.Events.ORIGINAL_INSTANCE_TIME, begin)
    ctx.contentResolver.insert(ContentUris.withAppendedId(Cal.Events.CONTENT_EXCEPTION_URI, id), v) ?: fail(tr("Il calendario ha rifiutato la modifica", "The calendar rejected the change"))
}
private fun changed(id: Long): List<Long> = ctx.contentResolver.query(Cal.Events.CONTENT_URI, arrayOf(Cal.Events._ID), "${Cal.Events.ORIGINAL_ID} = ?", arrayOf("$id"), null)?.use { c -> buildList { while (c.moveToNext()) add(c.getLong(0)) } }.orEmpty()
private fun single(id: Long) = ctx.contentResolver.query(ContentUris.withAppendedId(Cal.Events.CONTENT_URI, id), arrayOf(Cal.Events.ORIGINAL_ID, Cal.Events.ORIGINAL_SYNC_ID), null, null, null)?.use { it.moveToFirst() && (!it.isNull(0) || !it.isNull(1)) } == true
/** L'istante registrato dal calendario: gli eventi di un giorno intero sono in UTC. */
private fun begin(e: Map<String, Any?>): Long { val t = (e["start_time"] as Double * 1000).toLong(); return if (e["all_day"] == true) Instant.ofEpochMilli(t).atZone(ZoneId.systemDefault()).toLocalDate().atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli() else t }

@Suppress("DEPRECATION") @SuppressLint("MissingPermission")
internal fun phoneActions() {
    val c = Cat.COMM
    action("call", c, "Chiama un numero", "Call a number", text("number", "Numero", "Number"), flag("speaker", "Attiva il vivavoce", "Turn on speakerphone"), needs = setOf(Need.CALL)) { a ->
        need(Need.CALL); val n = a.required("number").filter { it.isDigit() || it in "+*#,;" }; if (n.isEmpty()) fail(tr("Numero non valido", "Invalid number"))
        sys<TelecomManager>().placeCall(Uri.fromParts("tel", n, null), Bundle().apply { putBoolean(TelecomManager.EXTRA_START_CALL_WITH_SPEAKERPHONE, a.bool("speaker")) })
    }
    action("call_answer", c, "Rispondi alla chiamata", "Answer call", needs = setOf(Need.PHONE)) {
        need(Need.PHONE); if (sys<TelephonyManager>().callState != TelephonyManager.CALL_STATE_RINGING) fail(tr("Nessuna chiamata in arrivo", "No incoming call"))
        sys<TelecomManager>().acceptRingingCall(); if (!poll(4000) { sys<TelephonyManager>().callState == TelephonyManager.CALL_STATE_OFFHOOK }) fail(tr("Risposta non riuscita", "Could not answer"))
    }
    action("call_reject", c, "Rifiuta o chiudi la chiamata", "Reject or end call", needs = setOf(Need.PHONE)) { need(Need.PHONE); if (!sys<TelecomManager>().endCall()) fail(tr("Nessuna chiamata da chiudere", "No call to end")) }
    action("speakerphone", c, "Vivavoce", "Speakerphone", onOff()) { a ->
        val m = sys<AudioManager>(); val t = with(Kit) { a.target(m.isSpeakerphoneOn) }; m.isSpeakerphoneOn = t
        if (!poll(2000) { m.isSpeakerphoneOn == t }) fail(tr("Android non ha applicato il vivavoce (funziona durante una chiamata)", "Android did not apply speakerphone (works during a call)"))
    }
    action("contact_find", c, "Cerca un contatto", "Find contact", text("query", "Nome o numero", "Name or number"), choice("by", "Cerca per", "Search by", "name|Nome|Name", "number|Numero|Number"), choice("give", "Risultato", "Result", "one|Numero (o nome) trovato|Number (or name) found", "list|Elenco di nomi e numeri|List of names and numbers"), variable(), needs = setOf(Need.CONTACTS)) { a ->
        need(Need.CONTACTS); val q = a.required("query").trim(); val byName = a["by"] == "name"
        val l = io {
            val base = if (byName) ContactsContract.CommonDataKinds.Phone.CONTENT_FILTER_URI else ContactsContract.PhoneLookup.CONTENT_FILTER_URI
            val cols = if (byName) arrayOf(ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME, ContactsContract.CommonDataKinds.Phone.NUMBER) else arrayOf(ContactsContract.PhoneLookup.DISPLAY_NAME, ContactsContract.PhoneLookup.NUMBER)
            ctx.contentResolver.query(Uri.withAppendedPath(base, Uri.encode(q)), cols, null, null, null)?.use { r -> buildList<Map<String, String>> { while (r.moveToNext() && size < 200) add(mapOf("name" to r.getString(0).orEmpty(), "number" to r.getString(1).orEmpty())) } } ?: fail(tr("Contatti non leggibili", "Contacts not readable"))
        }.distinct()
        a.save(if (a["give"] == "list") l else l.sortedByDescending { it["name"].equals(q, true) }.firstOrNull()?.get(if (byName) "number" else "name") ?: "")
    }
    action("calendar_add", c, "Aggiungi evento al calendario", "Add calendar event", text("title", "Titolo", "Title"), text("start", "Inizio (18:30, 2026-12-31 18:30, +30 minuti)", "Start (18:30, 2026-12-31 18:30, +30 minutes)", "now"), numb("duration", "Durata (minuti)", "Duration (minutes)", "60"), flag("all_day", "Tutto il giorno", "All day"),
        multi("description", "Descrizione", "Description"), text("location", "Luogo", "Location"), numb("reminder", "Promemoria (minuti prima, vuoto = nessuno)", "Reminder (minutes before, empty = none)"), text("calendar", "Calendario (vuoto = principale)", "Calendar (empty = primary)"), needs = setOf(Need.CALENDAR)) { a ->
        need(Need.CALENDAR); val s = parseWhen(a["start"]); val r = ctx.contentResolver
        io {
            val cals = r.query(Cal.Calendars.CONTENT_URI, arrayOf(Cal.Calendars._ID, Cal.Calendars.CALENDAR_DISPLAY_NAME, Cal.Calendars.IS_PRIMARY), "${Cal.Calendars.CALENDAR_ACCESS_LEVEL} >= ${Cal.Calendars.CAL_ACCESS_CONTRIBUTOR} AND ${Cal.Calendars.VISIBLE} = 1", null, null)?.use { q -> buildList { while (q.moveToNext()) add(Triple(q.getLong(0), q.getString(1).orEmpty(), q.getInt(2) == 1)) } }.orEmpty()
            val w = a["calendar"].trim(); val cal = (if (w.isEmpty()) cals.firstOrNull { it.third } ?: cals.firstOrNull() else cals.firstOrNull { it.second.equals(w, true) }) ?: fail(tr("Nessun calendario modificabile trovato", "No writable calendar found"))
            val v = ContentValues().apply {
                put(Cal.Events.CALENDAR_ID, cal.first); put(Cal.Events.TITLE, a.required("title")); put(Cal.Events.DESCRIPTION, a["description"]); put(Cal.Events.EVENT_LOCATION, a["location"])
                if (a.bool("all_day")) { val d = s.toLocalDate().atStartOfDay(ZoneOffset.UTC); put(Cal.Events.ALL_DAY, 1); put(Cal.Events.EVENT_TIMEZONE, "UTC"); put(Cal.Events.DTSTART, d.toInstant().toEpochMilli()); put(Cal.Events.DTEND, d.plusDays(1).toInstant().toEpochMilli()) }
                else { val st = s.toInstant().toEpochMilli(); put(Cal.Events.EVENT_TIMEZONE, ZoneId.systemDefault().id); put(Cal.Events.DTSTART, st); put(Cal.Events.DTEND, st + a.num("duration", 60.0).coerceAtLeast(0.0).toLong() * 60_000) }
            }
            val id = r.insert(Cal.Events.CONTENT_URI, v)?.lastPathSegment?.toLong() ?: fail(tr("Il calendario ha rifiutato l'evento", "The calendar rejected the event"))
            if (a["reminder"].isNotBlank()) r.insert(Cal.Reminders.CONTENT_URI, ContentValues().apply { put(Cal.Reminders.EVENT_ID, id); put(Cal.Reminders.MINUTES, a.int("reminder")); put(Cal.Reminders.METHOD, Cal.Reminders.METHOD_ALERT) })
        }
    }
    val which = arrayOf(text("id", "Evento (id da «Leggi eventi del calendario»)", "Event (id from “Read calendar events”)"), text("start", "Inizio attuale (start da «Leggi eventi del calendario»)", "Current start (start from “Read calendar events”)"))
    action("calendar_edit", c, "Modifica evento del calendario", "Change calendar event", *which, text("title", "Nuovo titolo (vuoto = non cambiare)", "New title (empty = leave as is)"), text("to", "Nuovo inizio (vuoto = non cambiare)", "New start (empty = leave as is)"), numb("duration", "Nuova durata in minuti (vuoto = non cambiare)", "New duration in minutes (empty = leave as is)"),
        text("location", "Nuovo luogo (vuoto = non cambiare)", "New location (empty = leave as is)"), multi("description", "Nuova descrizione (vuoto = non cambiare)", "New description (empty = leave as is)"), needs = setOf(Need.CALENDAR)) { a -> io {
        val e = changeable(a); val id = (e["id"] as String).toLong(); val v = ContentValues()
        for ((k, col) in listOf("title" to Cal.Events.TITLE, "location" to Cal.Events.EVENT_LOCATION, "description" to Cal.Events.DESCRIPTION)) if (a[k].isNotBlank()) v.put(col, a[k])
        if (a["to"].isNotBlank() || a["duration"].isNotBlank()) {
            val day = e["all_day"] == true; val old = ((e["end_time"] as Double - e["start_time"] as Double) / 60).toLong()
            if (day && a["duration"].isNotBlank()) fail(tr("La durata di un evento di un giorno intero non si può cambiare qui", "The duration of an all-day event cannot be changed here"))
            val st = if (a["to"].isBlank()) begin(e) else parseWhen(a["to"]).let { if (day) it.toLocalDate().atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli() else it.toInstant().toEpochMilli() }
            // In un giorno intero conta il numero di giorni: con il cambio dell'ora i minuti non tornano.
            val min = if (day) Math.round(old / 1440.0).coerceAtLeast(1) * 1440 else if (a["duration"].isBlank()) old else a.num("duration").coerceAtLeast(0.0).toLong()
            v.put(Cal.Events.DTSTART, st); v.put(Cal.Events.EVENT_TIMEZONE, if (day) "UTC" else ZoneId.systemDefault().id)
            if (e["repeats"] == true) v.put(Cal.Events.DURATION, if (day) "P${min / 1440}D" else "PT${min * 60}S") else v.put(Cal.Events.DTEND, st + min * 60_000)
        }
        if (v.size() == 0) fail(tr("Nessuna modifica indicata", "No change given"))
        if (e["repeats"] == true) exception(id, begin(e), v) else if (ctx.contentResolver.update(ContentUris.withAppendedId(Cal.Events.CONTENT_URI, id), v, null, null) == 0) fail(tr("Il calendario ha rifiutato la modifica", "The calendar rejected the change"))
    } }
    action("calendar_delete", c, "Elimina evento dal calendario", "Delete calendar event", *which, choice("scope", "Se si ripete", "If it repeats", "one|Solo questa volta|Only this time", "all|Tutte le volte|Every time"), needs = setOf(Need.CALENDAR)) { a -> io {
        val e = changeable(a); val id = (e["id"] as String).toLong()
        if (e["repeats"] == true && a["scope"] == "one") exception(id, begin(e), ContentValues().apply { put(Cal.Events.STATUS, Cal.Events.STATUS_CANCELED) })
        // Una singola volta già modificata va segnata come annullata: eliminandola tornerebbe quella originale.
        else if (single(id)) ctx.contentResolver.update(ContentUris.withAppendedId(Cal.Events.CONTENT_URI, id), ContentValues().apply { put(Cal.Events.STATUS, Cal.Events.STATUS_CANCELED) }, null, null)
        else {
            // Le volte già spostate o rinominate sono eventi a sé: senza eliminarle resterebbero nel calendario.
            val moved = if (e["repeats"] == true) changed(id) else emptyList()
            for (x in moved + id) if (ctx.contentResolver.delete(ContentUris.withAppendedId(Cal.Events.CONTENT_URI, x), null, null) == 0 && x == id) fail(tr("Il calendario non ha eliminato l'evento", "The calendar did not delete the event"))
        }
        if (calendarEvent(a["id"], a["start"]) != null) fail(tr("L'evento risulta ancora presente", "The event is still there"))
    } }
    action("calendar_read", c, "Leggi eventi del calendario", "Read calendar events", text("start", "Da (now, 18:30, 2026-12-31 00:00)", "From (now, 18:30, 2026-12-31 00:00)", "now"), numb("hours", "Per quante ore", "For how many hours", "24"), text("filter", "Titolo contiene (vuoto = tutti)", "Title contains (empty = all)"), choice("give", "Risultato", "Result", "list|Elenco di eventi|List of events", "next|Solo il primo|First only", "text|Testo leggibile|Readable text"), variable(), needs = setOf(Need.CALENDAR)) { a ->
        need(Need.CALENDAR); val s = parseWhen(a["start"]).toInstant().toEpochMilli(); val h = a.num("hours", 24.0).coerceIn(0.1, 24.0 * 400)
        val l = io { calendarEvents(s, s + (h * 3_600_000).toLong()) }.filter { textMatch("contains", it["title"].show(), a["filter"]) }
        a.save(when (a["give"]) { "next" -> l.firstOrNull() ?: emptyMap<String, Any?>(); "text" -> l.joinToString("\n") { "${it["start"]} ${it["title"]}" }; else -> l })
    }
}
