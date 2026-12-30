package org.autodroid.app.engine

import android.app.NotificationManager
import android.content.ComponentName
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaPlayer
import android.media.RingtoneManager
import android.media.session.MediaSessionManager
import android.net.Uri
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.view.KeyEvent
import java.util.Collections
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.*
import org.autodroid.app.core.*
import org.autodroid.app.engine.Kit.action
import org.autodroid.app.engine.Kit.ctx
import org.autodroid.app.engine.Kit.io
import org.autodroid.app.engine.Kit.need
import org.autodroid.app.engine.Kit.poll
import org.autodroid.app.engine.Kit.required
import org.autodroid.app.engine.Kit.sys
import org.autodroid.app.engine.Kit.target
import org.autodroid.app.svc.NotifService

private val usage = choice("stream", "Canale audio", "Audio channel", "music|Multimediale|Media", "alarm|Sveglia|Alarm", "notif|Notifiche|Notifications", "ring|Suoneria|Ringtone")
private fun Args.attrs(speech: Boolean = false): AudioAttributes = AudioAttributes.Builder().setUsage(when (this["stream"]) { "alarm" -> AudioAttributes.USAGE_ALARM; "notif" -> AudioAttributes.USAGE_NOTIFICATION; "ring" -> AudioAttributes.USAGE_NOTIFICATION_RINGTONE; else -> AudioAttributes.USAGE_MEDIA }).setContentType(if (speech) AudioAttributes.CONTENT_TYPE_SPEECH else AudioAttributes.CONTENT_TYPE_SONIFICATION).build()

internal val streams = mapOf("music" to AudioManager.STREAM_MUSIC, "ring" to AudioManager.STREAM_RING, "notif" to AudioManager.STREAM_NOTIFICATION, "alarm" to AudioManager.STREAM_ALARM, "system" to AudioManager.STREAM_SYSTEM, "call" to AudioManager.STREAM_VOICE_CALL)
internal val streamField = choice("stream", "Volume", "Volume", "music|Multimediale|Media", "ring|Suoneria|Ringer", "notif|Notifiche|Notifications", "alarm|Sveglia|Alarm", "system|Sistema|System", "call|Chiamata|Call")

internal object Sounds {
    private val players = Collections.synchronizedSet(HashSet<MediaPlayer>())
    fun stop() { players.toList().forEach { p -> players.remove(p); runCatching { p.stop() }; p.release() }; Voice.stop() }
    suspend fun play(a: Args) {
        Kit.requireAudible(); val kind = a["sound"]; val p = MediaPlayer(); val end = CompletableDeferred<Unit>()
        try {
            io {
                p.setAudioAttributes(a.attrs()); p.setWakeMode(ctx, android.os.PowerManager.PARTIAL_WAKE_LOCK)
                if (kind == "file") { val f = a.required("file").trim(); if (f.startsWith("content://")) p.setDataSource(ctx, Uri.parse(f)) else Files.existing(Files.path(f)).inputStream().use { p.setDataSource(it.fd) } }
                else p.setDataSource(ctx, RingtoneManager.getActualDefaultRingtoneUri(ctx, when (kind) { "alarm" -> RingtoneManager.TYPE_ALARM; "ringtone" -> RingtoneManager.TYPE_RINGTONE; else -> RingtoneManager.TYPE_NOTIFICATION }) ?: fail(tr("Nessun suono predefinito impostato", "No default sound set")))
                p.prepare()
            }
        } catch (e: java.io.IOException) { p.release(); fail(tr("File audio non riproducibile", "Audio file cannot be played")) } catch (e: Throwable) { p.release(); throw e }
        val loop = kind == "ringtone" || kind == "alarm"; p.isLooping = false
        fun free() { if (players.remove(p)) p.release(); end.complete(Unit) }
        p.setOnCompletionListener { free() }; p.setOnErrorListener { _, _, _ -> free(); true }
        players += p; p.start()
        // Le suonerie possono durare a lungo: si fermano comunque dopo il tempo massimo.
        val max = a.num("max", if (loop) 30.0 else 0.0)
        if (max > 0) Engine.bg.launch { withTimeoutOrNull((max * 1000).toLong()) { end.await() } ?: run { runCatching { p.stop() }; free() } }
        if (a.bool("wait")) try { while (!end.isCompleted && p in players) { withTimeoutOrNull(500) { end.await() } } } catch (e: CancellationException) { runCatching { p.stop() }; free(); throw e }
    }
}

internal object Voice {
    private var tts: TextToSpeech? = null
    private val waiting = ConcurrentHashMap<String, CompletableDeferred<Boolean>>()
    /** Frase in lettura adesso, e frasi in coda di chi ha smesso di aspettarle. */
    @Volatile private var now: String? = null; private val dropped: MutableSet<String> = ConcurrentHashMap.newKeySet()
    fun stop() { tts?.stop(); waiting.values.forEach { it.complete(true) } }
    /** Chi aspettava è stato interrotto: le sue frasi tacciono, senza zittire quella di un'altra macro. */
    private fun drop(ids: List<String>) { val mine = ids.filter { waiting.remove(it) != null }; if (mine.isEmpty()) return; dropped += mine; if (now in mine || waiting.isEmpty()) tts?.stop() }
    private suspend fun engine(): TextToSpeech = tts ?: Kit.ui {
        val ok = CompletableDeferred<Int>(); val t = TextToSpeech(ctx) { ok.complete(it) }
        val r = try { withTimeoutOrNull(10_000) { ok.await() } } catch (e: CancellationException) { t.shutdown(); throw e }
        if (r != TextToSpeech.SUCCESS) { t.shutdown(); fail(tr("Sintesi vocale non disponibile", "Text-to-speech is not available")) }
        t.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            private fun over(id: String?) { if (now == id) now = null; if (id != null) dropped -= id }
            override fun onStart(id: String?) { now = id; if (id in dropped) t.stop() }
            override fun onDone(id: String?) { over(id); waiting.remove(id)?.complete(true) }
            @Deprecated("API") override fun onError(id: String?) { over(id); waiting.remove(id)?.complete(false) }
            override fun onStop(id: String?, i: Boolean) { over(id); waiting.remove(id)?.complete(true) }
        }); tts = t; t
    }
    suspend fun speak(a: Args) {
        Kit.requireAudible(); val t = engine(); val text = a.required("text"); val lang = a["lang"].trim().let { if (it.isEmpty()) Locale.getDefault() else Locale.forLanguageTag(it) }
        if (t.setLanguage(lang) < TextToSpeech.LANG_AVAILABLE) fail(tr("Voce non installata per la lingua", "No voice installed for language") + " ${lang.displayLanguage}")
        t.setSpeechRate(a.num("speed", 1.0).coerceIn(0.1, 4.0).toFloat()); t.setPitch(a.num("pitch", 1.0).coerceIn(0.1, 2.0).toFloat()); t.setAudioAttributes(a.attrs(true))
        val parts = text.chunked(TextToSpeech.getMaxSpeechInputLength() - 100); var last: CompletableDeferred<Boolean>? = null; val ids = ArrayList<String>()
        parts.forEachIndexed { i, s -> val id = UUID.randomUUID().toString(); ids += id; last = CompletableDeferred<Boolean>().also { waiting[id] = it }
            if (t.speak(s, if (i == 0 && a.bool("flush")) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD, Bundle.EMPTY, id) != TextToSpeech.SUCCESS) { waiting.remove(id); tts = null; t.shutdown(); fail(tr("La sintesi vocale non ha accettato il testo", "Text-to-speech rejected the text")) } }
        // Annullare l'attesa (macro interrotta, finestra chiusa) non ferma da solo la voce.
        if (a.bool("wait") && !try { last!!.await() } catch (e: CancellationException) { drop(ids); throw e }) fail(tr("Lettura non riuscita", "Speech failed"))
    }
}

internal fun audioActions() {
    val c = Cat.AUDIO
    fun audio() = sys<AudioManager>()
    action("volume", c, "Volume", "Volume", streamField, choice("mode", "Modo", "Mode", "set|Imposta %|Set %", "up|Alza|Raise", "down|Abbassa|Lower", "mute|Silenzia|Mute", "unmute|Riattiva|Unmute"), numb("level", "Livello %", "Level %", "50", showIf = "mode" to setOf("set")), flag("ui", "Mostra la barra del volume", "Show volume bar")) { a ->
        Kit.requireAudible(); val m = audio(); val s = streams.getValue(a["stream"]); val f = if (a.bool("ui")) AudioManager.FLAG_SHOW_UI else 0
        if (m.isVolumeFixed) fail(tr("Il volume di questo dispositivo è fisso", "This device has a fixed volume"))
        try { when (a["mode"]) {
            "set" -> { val lo = m.getStreamMinVolume(s); val hi = m.getStreamMaxVolume(s); val v = lo + Math.round(a.num("level", 50.0).coerceIn(0.0, 100.0) * (hi - lo) / 100).toInt(); m.setStreamVolume(s, v, f)
                if (a["stream"] != "system" && !poll(700, 100) { m.getStreamVolume(s) == v }) fail(tr("Android non ha applicato il volume (modalità silenziosa o Non disturbare?)", "Android did not apply the volume (silent mode or Do Not Disturb?)")) }
            else -> m.adjustStreamVolume(s, when (a["mode"]) { "up" -> AudioManager.ADJUST_RAISE; "down" -> AudioManager.ADJUST_LOWER; "mute" -> AudioManager.ADJUST_MUTE; else -> AudioManager.ADJUST_UNMUTE }, f)
        } } catch (e: SecurityException) { fail(tr("Per questa modifica serve l'accesso a Non disturbare", "This change requires Do Not Disturb access")) }
    }
    action("ringer_mode", c, "Modalità suoneria", "Ringer mode", choice("mode", "Modalità", "Mode", "normal|Suoneria|Ring", "vibrate|Vibrazione|Vibrate", "silent|Silenzioso|Silent"), needs = setOf(Need.DND)) { a ->
        val v = when (a["mode"]) { "silent" -> AudioManager.RINGER_MODE_SILENT; "vibrate" -> AudioManager.RINGER_MODE_VIBRATE; else -> AudioManager.RINGER_MODE_NORMAL }
        try { audio().ringerMode = v } catch (e: SecurityException) { need(Need.DND); throw e }
        if (!poll(1000, 100) { audio().ringerMode == v }) fail(tr("La modalità non è cambiata", "The mode did not change"))
    }
    action("dnd", c, "Non disturbare", "Do Not Disturb", choice("mode", "Modalità", "Mode", "priority|Attiva (solo priorità)|On (priority only)", "alarms|Solo sveglie|Alarms only", "none|Silenzio totale|Total silence", "off|Disattiva|Off"), needs = setOf(Need.DND)) { a ->
        need(Need.DND); val m = sys<NotificationManager>(); val md = a["mode"]
        val f = when (md) { "priority" -> NotificationManager.INTERRUPTION_FILTER_PRIORITY; "alarms" -> NotificationManager.INTERRUPTION_FILTER_ALARMS; "none" -> NotificationManager.INTERRUPTION_FILTER_NONE; else -> NotificationManager.INTERRUPTION_FILTER_ALL }
        m.setInterruptionFilter(f)
        if (poll(1500) { m.currentInterruptionFilter == f }) return@action
        // Da Android 15 un'app può spegnere solo il Non disturbare che ha acceso lei.
        if (Shell.privileged()) { Shell.must("cmd notification set_dnd ${if (md == "off") "off" else md}"); if (poll(1500) { m.currentInterruptionFilter == f }) return@action }
        fail(tr("Non disturbare non è cambiato: è controllato da un'altra modalità o dall'utente (serve Shizuku)", "Do Not Disturb did not change: it is controlled by another mode or by the user (requires Shizuku)"))
    }
    action("media_control", c, "Controlla la musica", "Media control", choice("command", "Comando", "Command", "toggle|Riproduci o metti in pausa|Play or pause", "play|Riproduci|Play", "pause|Pausa|Pause", "next|Traccia successiva|Next track", "prev|Traccia precedente|Previous track", "stop|Ferma|Stop", "forward|Avanti veloce|Fast forward", "rewind|Indietro veloce|Rewind"),
        Field("app", "App (vuoto = quella attiva; sceglierla richiede l'accesso alle notifiche)", "App (empty = active one; choosing requires notification access)", FT.APPS)) { a ->
        val k = when (a["command"]) { "play" -> KeyEvent.KEYCODE_MEDIA_PLAY; "pause" -> KeyEvent.KEYCODE_MEDIA_PAUSE; "next" -> KeyEvent.KEYCODE_MEDIA_NEXT; "prev" -> KeyEvent.KEYCODE_MEDIA_PREVIOUS; "stop" -> KeyEvent.KEYCODE_MEDIA_STOP; "forward" -> KeyEvent.KEYCODE_MEDIA_FAST_FORWARD; "rewind" -> KeyEvent.KEYCODE_MEDIA_REWIND; else -> KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE }
        val ev = listOf(KeyEvent(KeyEvent.ACTION_DOWN, k), KeyEvent(KeyEvent.ACTION_UP, k)); val app = a.list("app")
        if (app.isEmpty()) return@action ev.forEach { audio().dispatchMediaKeyEvent(it) }
        need(Need.LISTENER); val s = sys<MediaSessionManager>().getActiveSessions(ComponentName(ctx, NotifService::class.java)).firstOrNull { it.packageName in app } ?: fail(tr("L'app scelta non ha una riproduzione attiva", "The chosen app has no active playback"))
        ev.forEach { s.dispatchMediaButtonEvent(it) }
    }
    action("play_sound", c, "Riproduci suono", "Play sound", choice("sound", "Suono", "Sound", "notification|Suono di notifica|Notification sound", "alarm|Suono della sveglia|Alarm sound", "ringtone|Suoneria|Ringtone", "file|File audio|Audio file"), text("file", "File", "File", showIf = "sound" to setOf("file")), usage, numb("max", "Ferma dopo (secondi, vuoto = automatico)", "Stop after (seconds, empty = automatic)"), flag("wait", "Aspetta la fine", "Wait until finished")) { a -> Sounds.play(a) }
    action("sound_stop", c, "Ferma suoni e voce", "Stop sounds and speech") { Sounds.stop() }
    action("speak", c, "Leggi ad alta voce", "Speak text", multi("text", "Testo", "Text"), text("lang", "Lingua (vuoto = del telefono, es. it-IT)", "Language (empty = phone, e.g. en-GB)"), numb("speed", "Velocità", "Speed", "1"), numb("pitch", "Tono", "Pitch", "1"), usage, flag("flush", "Interrompi la lettura in corso", "Interrupt current speech"), flag("wait", "Aspetta la fine", "Wait until finished", true)) { a -> Voice.speak(a) }
    action("mic_mute", c, "Microfono", "Microphone", choice("state", "Stato", "State", "off|Silenzia|Mute", "on|Riattiva|Unmute", "toggle|Inverti|Toggle")) { a ->
        val m = audio(); val on = a.target(!m.isMicrophoneMute); m.isMicrophoneMute = !on
        if (!poll(1500) { m.isMicrophoneMute == !on }) fail(tr("Android non ha applicato la modifica al microfono", "Android did not apply the microphone change"))
    }
}
