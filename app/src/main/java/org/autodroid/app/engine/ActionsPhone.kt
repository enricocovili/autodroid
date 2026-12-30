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
    val q = ctx.contentResolver.query(u, arrayOf(Cal.Instances.TITLE, Cal.Instances.DESCRIPTION, Cal.Instances.EVENT_LOCATION, Cal.Instances.BEGIN, Cal.Instances.END, Cal.Instances.ALL_DAY, Cal.Instances.AVAILABILITY, Cal.Instances.CALENDAR_DISPLAY_NAME), "${Cal.Instances.VISIBLE} = 1", null, Cal.Instances.BEGIN) ?: fail(tr("Calendario non leggibile", "Calendar not readable"))
    return q.use { c -> buildList { while (c.moveToNext()) {
        val day = c.getInt(5) == 1
        // Gli eventi di un giorno intero sono salvati in UTC: si riportano alla mezzanotte locale.
        fun ms(i: Int) = c.getLong(i).let { if (day) Instant.ofEpochMilli(it).atZone(ZoneOffset.UTC).toLocalDateTime().atZone(ZoneId.systemDefault()).toInstant().toEpochMilli() else it }
        val b = ms(3); val e = ms(4); if (e <= from || b >= to) continue
        fun s(t: Long) = Instant.ofEpochMilli(t).atZone(ZoneId.systemDefault()).format(f)
        add(mapOf("title" to c.getString(0).orEmpty(), "description" to c.getString(1).orEmpty(), "location" to c.getString(2).orEmpty(), "start" to s(b), "end" to s(e), "start_time" to b / 1000.0, "end_time" to e / 1000.0, "all_day" to day, "busy" to (c.getInt(6) != Cal.Events.AVAILABILITY_FREE), "calendar" to c.getString(7).orEmpty()))
    } } }
}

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
    action("calendar_read", c, "Leggi eventi del calendario", "Read calendar events", text("start", "Da (now, 18:30, 2026-12-31 00:00)", "From (now, 18:30, 2026-12-31 00:00)", "now"), numb("hours", "Per quante ore", "For how many hours", "24"), text("filter", "Titolo contiene (vuoto = tutti)", "Title contains (empty = all)"), choice("give", "Risultato", "Result", "list|Elenco di eventi|List of events", "next|Solo il primo|First only", "text|Testo leggibile|Readable text"), variable(), needs = setOf(Need.CALENDAR)) { a ->
        need(Need.CALENDAR); val s = parseWhen(a["start"]).toInstant().toEpochMilli(); val h = a.num("hours", 24.0).coerceIn(0.1, 24.0 * 400)
        val l = io { calendarEvents(s, s + (h * 3_600_000).toLong()) }.filter { textMatch("contains", it["title"].show(), a["filter"]) }
        a.save(when (a["give"]) { "next" -> l.firstOrNull() ?: emptyMap<String, Any?>(); "text" -> l.joinToString("\n") { "${it["start"]} ${it["title"]}" }; else -> l })
    }
}
