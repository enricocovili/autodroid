package org.autodroid.app.engine

import android.app.NotificationManager
import android.content.ComponentName
import android.media.*
import android.media.session.*
import android.provider.Settings
import kotlinx.coroutines.*
import org.autodroid.app.core.*
import org.autodroid.app.svc.NotifService

private fun audio(l: Live) = l.c.getSystemService(AudioManager::class.java)

fun audioSources(): List<Source> = listOf(
    Source("Cuffie", "headset") {
        fun kind(t: Int) = when (t) { AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_WIRED_HEADPHONES -> "wired"; AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, 26, 27 -> "bluetooth"; AudioDeviceInfo.TYPE_USB_HEADSET, AudioDeviceInfo.TYPE_USB_DEVICE -> "usb"; else -> null } // 26/27 = Bluetooth LE Audio
        val on = audio(this).getDevices(AudioManager.GET_DEVICES_OUTPUTS).filter { kind(it.type) != null }.map { it.id }.toHashSet()
        fun emit(d: AudioDeviceInfo, up: Boolean) = Engine.emit("headset", "state" to if (up) "on" else "off", "headset_type" to kind(d.type), "headset_name" to d.productName)
        val cb = object : AudioDeviceCallback() {
            override fun onAudioDevicesAdded(l: Array<out AudioDeviceInfo>) = l.forEach { if (it.isSink && kind(it.type) != null && on.add(it.id)) emit(it, true) }
            override fun onAudioDevicesRemoved(l: Array<out AudioDeviceInfo>) = l.forEach { if (on.remove(it.id)) emit(it, false) }
        }
        audio(this).registerAudioDeviceCallback(cb, main); onStop { audio(this).unregisterAudioDeviceCallback(cb) }
    },
    Source("Brano in riproduzione", "media_track") { tracks() },
    Source("Riproduzione audio", "playback") {
        val am = audio(this); val ch = onOff("playback", am.isMusicActive); var j: Job? = null
        // Tra un brano e l'altro l'audio si ferma per un istante: si aspetta che lo stato si stabilizzi.
        val cb = object : AudioManager.AudioPlaybackCallback() { override fun onPlaybackConfigChanged(l: MutableList<AudioPlaybackConfiguration>?) { j?.cancel(); j = scope.launch { delay(if (am.isMusicActive) 400 else 1500); ch.push(am.isMusicActive) } } }
        am.registerAudioPlaybackCallback(cb, main); onStop { am.unregisterAudioPlaybackCallback(cb) }
    },
    Source("Microfono", "mic_used") {
        val am = audio(this); val ch = onOff("mic_used", am.activeRecordingConfigurations.isNotEmpty())
        val cb = object : AudioManager.AudioRecordingCallback() { override fun onRecordingConfigChanged(l: MutableList<AudioRecordingConfiguration>) = ch.push(l.isNotEmpty()) }
        am.registerAudioRecordingCallback(cb, main); onStop { am.unregisterAudioRecordingCallback(cb) }
    },
    Source("Volume", "volume") {
        val am = audio(this)
        val streams = mapOf(AudioManager.STREAM_MUSIC to "music", AudioManager.STREAM_RING to "ring", AudioManager.STREAM_NOTIFICATION to "notification", AudioManager.STREAM_ALARM to "alarm", AudioManager.STREAM_VOICE_CALL to "call", AudioManager.STREAM_SYSTEM to "system")
        fun pct(s: Int) = am.getStreamVolume(s) * 100 / am.getStreamMaxVolume(s).coerceAtLeast(1)
        val ch = streams.map { (s, n) -> s to OnChange(pct(s)) { o, v -> Engine.emit("volume", "volume_stream" to n, "volume_level" to v, "volume_level_prev" to o) } }
        fun check() = ch.forEach { (s, x) -> x.push(pct(s)) }
        // Broadcast non documentato ma stabile; le impostazioni fanno da riserva.
        receiver("android.media.VOLUME_CHANGED_ACTION") { check() }; observe(Settings.System.CONTENT_URI, descendants = true) { check() }
    },
    Source("Suoneria", "ringer") {
        val am = audio(this); fun read() = when (am.ringerMode) { AudioManager.RINGER_MODE_SILENT -> "silent"; AudioManager.RINGER_MODE_VIBRATE -> "vibrate"; else -> "normal" }
        val ch = OnChange(read()) { _, v -> Engine.emit("ringer", "state" to v) }; receiver(AudioManager.RINGER_MODE_CHANGED_ACTION) { ch.push(read()) }
    },
    Source("Non disturbare", "dnd") {
        val nm = c.getSystemService(NotificationManager::class.java)
        fun read() = when (nm.currentInterruptionFilter) { NotificationManager.INTERRUPTION_FILTER_PRIORITY -> "priority"; NotificationManager.INTERRUPTION_FILTER_ALARMS -> "alarms"; NotificationManager.INTERRUPTION_FILTER_NONE -> "none"; else -> "off" }
        val ch = OnChange(read()) { o, v -> if ((o == "off") != (v == "off")) Engine.emit("dnd", "state" to if (v == "off") "off" else "on", "dnd_mode" to v) }
        receiver(NotificationManager.ACTION_INTERRUPTION_FILTER_CHANGED) { ch.push(read()) }; observe(Settings.Global.getUriFor("zen_mode")) { ch.push(read()) }
    },
)

private fun Live.tracks() {
    val sm = c.getSystemService(MediaSessionManager::class.java); val me = ComponentName(c, NotifService::class.java)
    val open = HashMap<MediaSession.Token, Pair<MediaController, MediaController.Callback>>(); val last = HashMap<String, String>()
    fun meta(k: MediaController, first: Boolean) {
        val m = k.metadata ?: return
        val title = (m.getText(MediaMetadata.METADATA_KEY_TITLE) ?: m.getText(MediaMetadata.METADATA_KEY_DISPLAY_TITLE))?.toString().orEmpty(); val artist = (m.getText(MediaMetadata.METADATA_KEY_ARTIST) ?: m.getText(MediaMetadata.METADATA_KEY_ALBUM_ARTIST))?.toString().orEmpty()
        if (title.isEmpty() || last.put(k.packageName, "$title\n$artist") == "$title\n$artist" || first) return
        // Alcune app aggiornano i dati a pezzi: si aspetta un attimo e si usa l'ultima versione.
        scope.launch(Dispatchers.Main) { delay(300); if (last[k.packageName] == "$title\n$artist") Engine.emit("media_track", "track_name" to title, "track_artist" to artist, "track_album" to m.getText(MediaMetadata.METADATA_KEY_ALBUM)?.toString(), "track_duration" to m.getLong(MediaMetadata.METADATA_KEY_DURATION) / 1000, "track_app_package" to k.packageName, "track_app_name" to appLabel(c, k.packageName)) }
    }
    fun update(l: List<MediaController>, first: Boolean) {
        val now = l.associateBy { it.sessionToken }
        (open.keys - now.keys).forEach { t -> open.remove(t)?.let { (k, cb) -> k.unregisterCallback(cb) } }
        for ((t, k) in now) if (t !in open) { val cb = object : MediaController.Callback() { override fun onMetadataChanged(m: MediaMetadata?) = meta(k, false) }; k.registerCallback(cb, main); open[t] = k to cb; meta(k, first) }
    }
    val listener = MediaSessionManager.OnActiveSessionsChangedListener { update(it.orEmpty(), false) }
    onStop { main.post { sm.removeOnActiveSessionsChangedListener(listener); open.values.forEach { (k, cb) -> k.unregisterCallback(cb) }; open.clear() } }
    main.post { try { sm.addOnActiveSessionsChangedListener(listener, me, main); update(sm.getActiveSessions(me), true) } catch (e: SecurityException) { error(ActionError(tr("serve l'accesso alle notifiche", "needs notification access"))) } }
}
