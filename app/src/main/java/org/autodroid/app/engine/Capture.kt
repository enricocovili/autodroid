package org.autodroid.app.engine

import android.app.NotificationManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.StatFs
import android.provider.MediaStore
import java.time.LocalDateTime
import kotlinx.coroutines.*
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.withLock
import org.autodroid.app.core.*
import org.autodroid.app.engine.Kit.action
import org.autodroid.app.engine.Kit.ctx
import org.autodroid.app.engine.Kit.need
import org.autodroid.app.engine.Kit.save
import org.autodroid.app.engine.Kit.sys
import org.autodroid.app.engine.Kit.warn
import org.autodroid.app.svc.A11yService
import org.autodroid.app.svc.CaptureService
import org.autodroid.app.ui.CaptureActivity

/** File in MediaStore, invisibili alle altre app (IS_PENDING) finché non sono completi. */
internal object Saved {
    /** File cominciati e non finiti: se il processo muore, al riavvio si pubblicano o si eliminano. */
    private val prefs get() = ctx.getSharedPreferences("capture", Context.MODE_PRIVATE)
    private fun cannot() = tr("Impossibile salvare il file", "Cannot save the file")

    fun free(): Long = runCatching { StatFs(Environment.getExternalStorageDirectory().path).availableBytes }.getOrElse { fail(tr("Memoria non accessibile", "Storage not accessible")) }

    fun create(m: Medium): Uri {
        val name = m.file(LocalDateTime.now())
        val base = when (m) { Medium.PHOTO -> MediaStore.Images.Media.EXTERNAL_CONTENT_URI; Medium.VIDEO -> MediaStore.Video.Media.EXTERNAL_CONTENT_URI; Medium.AUDIO -> MediaStore.Audio.Media.EXTERNAL_CONTENT_URI }
        // Il tipo secondo Android: se non corrisponde all'estensione, MediaStore ne aggiunge un'altra.
        val mime = Files.mime(name).takeIf { it.substringBefore('/') == m.mime.substringBefore('/') } ?: m.mime
        val v = ContentValues().apply { put(MediaStore.MediaColumns.DISPLAY_NAME, name); put(MediaStore.MediaColumns.MIME_TYPE, mime); put(MediaStore.MediaColumns.RELATIVE_PATH, m.folder(Build.VERSION.SDK_INT)); put(MediaStore.MediaColumns.IS_PENDING, 1) }
        val u = try { ctx.contentResolver.insert(base, v) } catch (e: RuntimeException) { fail(cannot() + ": ${e.message?.take(150)}") } ?: fail(cannot())
        prefs.edit().putString(u.toString(), m.name).commit(); return u
    }
    /** Se non riesce il file resta in elenco: [recover] ci riprova al prossimo avvio. */
    fun publish(u: Uri) {
        var why = ""
        repeat(2) { i ->
            // -1 = il servizio multimediale di Android si è chiuso a metà.
            val n = try { ctx.contentResolver.update(u, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null) } catch (e: RuntimeException) { why = ": ${e.message?.take(150)}"; 0 }
            if (n > 0) return forget(u); if (i == 0) android.os.SystemClock.sleep(500)
        }
        fail(cannot() + why)
    }
    fun drop(u: Uri) { runCatching { ctx.contentResolver.delete(u, null, null) }; forget(u) }
    private fun forget(u: Uri) { prefs.edit().remove(u.toString()).commit() }

    /** Un MP4 interrotto a metà non ha l'indice e non si apre: la durata dice se il file è davvero utilizzabile. */
    fun playable(u: Uri): Boolean = runCatching { ctx.contentResolver.openFileDescriptor(u, "r")!!.use { f -> val r = MediaMetadataRetriever(); try { r.setDataSource(f.fileDescriptor); (r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0) > 0 } finally { r.release() } } }.getOrDefault(false)

    /** All'avvio del processo: l'elenco si legge subito, così un file cominciato adesso non viene toccato. */
    fun recover() {
        val old = prefs.all.mapValues { it.value.toString() }; if (old.isEmpty()) return
        Engine.bg.launch(Dispatchers.IO) {
            for ((s, m) in old) { val u = Uri.parse(s)
                val whole = m != Medium.PHOTO.name && playable(u); val ok = whole && runCatching { publish(u) }.isSuccess
                if (whole && !ok) { Store.log("E", "", tr("Una registrazione completa non è ancora visibile nella galleria: AutoDroid ci riproverà al prossimo avvio", "A complete recording is not visible in the gallery yet: AutoDroid will try again at the next start") + ": $s"); continue }
                if (!ok) drop(u)
                Store.log(if (ok) "I" else "W", "", if (ok) tr("Recuperata una registrazione interrotta dalla chiusura di AutoDroid", "Recovered a recording interrupted when AutoDroid was closed") + ": $s" else tr("AutoDroid è stato chiuso durante una foto o una registrazione: il file era incompleto ed è stato eliminato", "AutoDroid was closed during a photo or recording: the file was incomplete and has been deleted"))
            }
        }
    }
}

private fun requireCamera(front: Boolean) {
    val m = sys<CameraManager>(); val want = if (front) CameraCharacteristics.LENS_FACING_FRONT else CameraCharacteristics.LENS_FACING_BACK
    val all = runCatching { m.cameraIdList.mapNotNull { id -> runCatching { m.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING) }.getOrNull() } }.getOrElse { fail(CaptureRules.cameraError(null)) }
    if (all.isEmpty()) fail(tr("Nessuna fotocamera disponibile", "No camera available"))
    if (want !in all) fail(if (front) tr("Questo dispositivo non ha una fotocamera anteriore", "This device has no front camera") else tr("Questo dispositivo non ha una fotocamera posteriore", "This device has no back camera"))
}

/** Una registrazione deve sempre potersi vedere e fermare dalla notifica. */
private fun requireVisibleNotice() {
    need(Need.NOTIF); val nm = sys<NotificationManager>()
    if (!nm.areNotificationsEnabled() || nm.getNotificationChannel(CaptureService.CHANNEL)?.importance == NotificationManager.IMPORTANCE_NONE) fail(tr("Per registrare servono le notifiche di AutoDroid attive, compreso il canale «Registrazioni»: mostrano che la registrazione è in corso e permettono di fermarla", "Recording needs AutoDroid notifications turned on, including the “Recordings” channel: they show that recording is in progress and let you stop it"))
}

/** Apre [CaptureActivity] e attende che sia davvero visibile. */
private suspend fun show(r: CaptureRequest) {
    Kit.ui { Kit.launch(Intent(ctx, CaptureActivity::class.java).putExtra("id", r.id).addFlags(Intent.FLAG_ACTIVITY_MULTIPLE_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)) }
    withTimeoutOrNull(12_000) { r.shown.await() } ?: fail(tr("Android ha impedito di aprire la fotocamera o il microfono dallo sfondo: controlla il permesso «Mostra sopra altre app»", "Android blocked opening the camera or microphone from the background: check “Display over other apps”"))
}
private suspend fun closeScreen(r: CaptureRequest) = withContext(NonCancellable + Dispatchers.Main) { r.close() }

/**
 * Il servizio di accessibilità è collegato dal sistema, che a schermo acceso gli concede la fotocamera anche dallo sfondo.
 * Così sopra la schermata di blocco non si apre nulla: una finestra farebbe chiudere l'inserimento del PIN.
 */
private fun windowless() = A11yService.instance != null && Kit.interactive()

private suspend fun photo(a: Args): String {
    need(Need.CAMERA); val s = Snap(a["camera"] == "front", a["flash"], a["size"], a.int("quality", 90).coerceIn(1, 100), a.bool("quiet")); requireCamera(s.front)
    if (!CaptureRules.photoFits(Saved.free())) fail(CaptureRules.full())
    return Captures.camera.withLock {
        if (Captures.current?.kind == Medium.VIDEO) Captures.settled()
        if (Captures.current?.kind == Medium.VIDEO) fail(CaptureRules.busyVideo())
        if (s.quiet) {
            if (windowless()) return@withLock Kit.ui { withTimeoutOrNull(40_000) { Cam.photo(s) } ?: fail(CaptureRules.cameraError(null)) }.also { s.note?.let { a.warn(it) } }
            a.warn(tr("scattata aprendo una finestra: senza finestra servono lo schermo acceso e il servizio di accessibilità", "taken by opening a window: going without one needs the screen on and the accessibility service"))
        }
        Captures.showing(s) { try { show(s); (withTimeoutOrNull(40_000) { s.result.await() } ?: fail(CaptureRules.cameraError(null))).also { s.note?.let { a.warn(it) } } } finally { s.result.cancel(); closeScreen(s) } }
    }
}

private suspend fun startRecording(a: Args, m: Medium) {
    val run = currentCoroutineContext()[Job]; val video = m == Medium.VIDEO; val front = video && a["camera"] == "front"; val sound = !video || a.bool("audio")
    if (video) { need(Need.CAMERA); requireCamera(front) }
    if (sound) { need(Need.MIC); if (!ctx.packageManager.hasSystemFeature(PackageManager.FEATURE_MICROPHONE)) fail(tr("Questo dispositivo non ha un microfono", "This device has no microphone")) }
    requireVisibleNotice()
    val sec = a.num("max", m.normal.toDouble()); val max = m.millis(sec) ?: fail(tr("La durata massima deve essere maggiore di zero", "The maximum duration must be greater than zero"))
    if (sec > m.cap) a.warn(tr("durata massima ridotta a", "maximum duration reduced to") + " ${CaptureRules.clock(max)}")
    CaptureRules.room(Saved.free()) ?: fail(CaptureRules.full())
    val t = Take(m, a.scope.macro?.name.orEmpty(), a.scope.macro?.id, max, a.bool("wait"), front, a["quality"], sound)
    if (video) Captures.camera.withLock { Captures.settled(); Captures.open(t) } else { Captures.settled(); Captures.open(t) }
    try {
        val uri = Captures.showing(t) {
            try { show(t)
                withTimeoutOrNull(30_000) { select<String?> { t.started.onAwait { it }; t.ended.onAwait { null } } } ?: fail(if (t.ended.isCompleted) t.ended.await().run { error ?: why.label } else tr("La registrazione non è partita", "The recording did not start"))
            } finally { closeScreen(t) }
        }
        if (!t.wait) { run?.let { Captures.follow(t, it) }; return a.save(uri) }
        // La CPU la tiene sveglia il servizio, solo finché registra.
        finished(a, Engine.idle { t.ended.await() })
    } catch (e: CancellationException) { t.drop(Why.MACRO); throw e } catch (e: Throwable) { t.drop(Why.ERROR); throw e }
}
private fun finished(a: Args, e: End) {
    a.save(e.uri ?: fail(e.error ?: tr("Nessuna registrazione salvata", "No recording saved") + ": ${e.why.label}"))
    if (!e.why.expected) a.warn(tr("registrazione terminata prima del previsto", "recording ended early") + ": ${e.why.label}")
}

private suspend fun stopRecording(a: Args, m: Medium) {
    val t = Captures.find(m) ?: fail(tr("Nessuna registrazione da fermare", "No recording to stop"))
    if (!t.ask(Why.ACTION)) a.warn(tr("la registrazione era già terminata", "the recording had already ended") + ": ${t.stop.await().label}")
    val e = withTimeoutOrNull(40_000) { t.ended.await() } ?: fail(tr("La registrazione non si è chiusa in tempo", "The recording did not close in time"))
    Captures.collected(t); finished(a, e)
}

internal fun captureActions() {
    val c = Cat.AUDIO; val start = "op" to setOf("start")
    val op = choice("op", "Operazione", "Operation", "start|Avvia|Start", "stop|Ferma quella in corso|Stop the current one")
    fun camera(show: Pair<String, Set<String>>? = null) = choice("camera", "Fotocamera", "Camera", "back|Posteriore|Back", "front|Anteriore|Front", showIf = show)
    fun max(m: Medium) = numb("max", "Durata massima in secondi (al più ${m.cap})", "Maximum duration in seconds (up to ${m.cap})", "${m.normal}", showIf = start)
    val wait = Field("wait", "Aspetta la fine prima di continuare", "Wait until it ends before continuing", FT.BOOL, "false", showIf = start)
    val file = variable("var", "Indirizzo del file nella variabile (leggibile a registrazione finita)", "File address to variable (readable once the recording has ended)")
    action("photo_take", c, "Scatta foto", "Take photo", camera(), choice("flash", "Flash", "Flash", "auto|Automatico|Automatic", "on|Sempre|Always on", "off|Mai|Off"),
        choice("size", "Dimensione", "Size", "max|Massima|Largest", "medium|Media (circa 3 megapixel)|Medium (about 3 megapixels)", "small|Piccola (circa 1 megapixel)|Small (about 1 megapixel)"), numb("quality", "Qualità JPEG (%)", "JPEG quality (%)", "90"),
        flag("quiet", "Senza finestra né suono (serve l'accessibilità)", "No window or sound (needs accessibility)"), variable("var", "Indirizzo dell'immagine nella variabile", "Picture address to variable"), needs = setOf(Need.CAMERA, Need.OVERLAY)) { a -> a.save(photo(a)) }
    action("video_record", c, "Registra video", "Record video", op, camera(start), choice("quality", "Qualità", "Quality", "fhd|Full HD (1080p)|Full HD (1080p)", "hd|HD (720p)|HD (720p)", "sd|Ridotta (480p)|Low (480p)", "uhd|4K, se disponibile|4K, if available", showIf = start),
        Field("audio", "Registra anche l'audio", "Record sound too", FT.BOOL, "true", showIf = start), max(Medium.VIDEO), wait, file, needs = setOf(Need.CAMERA, Need.MIC, Need.OVERLAY, Need.NOTIF)) { a -> if (a["op"] == "stop") stopRecording(a, Medium.VIDEO) else startRecording(a, Medium.VIDEO) }
    action("audio_record", c, "Registra audio", "Record audio", op, choice("quality", "Qualità", "Quality", "voice|Voce (file piccolo)|Voice (small file)", "high|Alta, stereo|High, stereo", showIf = start), max(Medium.AUDIO), wait, file,
        needs = setOf(Need.MIC, Need.OVERLAY, Need.NOTIF)) { a -> if (a["op"] == "stop") stopRecording(a, Medium.AUDIO) else startRecording(a, Medium.AUDIO) }
}
