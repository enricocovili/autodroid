package org.autodroid.app.engine

import android.media.MediaActionSound
import android.media.MediaRecorder
import android.os.Build
import android.os.ParcelFileDescriptor
import android.util.Size
import android.view.OrientationEventListener
import androidx.camera.core.*
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.video.*
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.Observer
import java.util.concurrent.ExecutionException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.*
import org.autodroid.app.core.*
import org.autodroid.app.engine.Kit.ctx
import org.autodroid.app.engine.Kit.io

/** Fotocamera tramite CameraX, accesa solo per la durata di una foto o di un video. Tutto sul thread principale. */
internal class Cam private constructor(private val provider: ProcessCameraProvider, private val use: UseCase, front: Boolean) : LifecycleOwner {
    private val reg = LifecycleRegistry(this); override val lifecycle: Lifecycle get() = reg
    private val camera: Camera; private var last: Int? = null; private val opened = CompletableDeferred<Unit>()
    /** Chiamato se la fotocamera viene persa dopo l'apertura. */
    var onLost: () -> Unit = {}
    private val watch = Observer<CameraState> { s ->
        s.error?.let { e -> last = e.code; if (opened.isCompleted) onLost() else if (e.type == CameraState.ErrorType.CRITICAL) opened.completeExceptionally(ActionError(CaptureRules.cameraError(e.code))) }
        if (s.type == CameraState.Type.OPEN) opened.complete(Unit)
    }
    init {
        reg.currentState = Lifecycle.State.RESUMED
        try { camera = provider.bindToLifecycle(this, if (front) CameraSelector.DEFAULT_FRONT_CAMERA else CameraSelector.DEFAULT_BACK_CAMERA, use) }
        catch (e: IllegalArgumentException) { reg.currentState = Lifecycle.State.DESTROYED; fail(tr("La fotocamera scelta non è utilizzabile", "The chosen camera cannot be used") + ": ${e.message?.take(150)}") }
        catch (e: IllegalStateException) { reg.currentState = Lifecycle.State.DESTROYED; fail(CaptureRules.busyVideo()) }
        camera.cameraInfo.cameraState.observeForever(watch)
    }
    val hasFlash get() = camera.cameraInfo.hasFlashUnit()
    /** Se un'altra app la sta usando CameraX riprova da solo: si aspetta un po' prima di rinunciare. */
    suspend fun ready() { withTimeoutOrNull(7_000) { opened.await() } ?: fail(CaptureRules.cameraError(last)) }
    fun close() { camera.cameraInfo.cameraState.removeObserver(watch); runCatching { provider.unbind(use) }; reg.currentState = Lifecycle.State.DESTROYED }

    companion object {
        suspend fun open(use: UseCase, front: Boolean): Cam = Cam(provider(), use, front)
        private suspend fun provider(): ProcessCameraProvider = withTimeoutOrNull(10_000) {
            suspendCancellableCoroutine { k ->
                val f = ProcessCameraProvider.getInstance(ctx)
                f.addListener({ try { k.resume(f.get()) } catch (e: ExecutionException) { k.resumeWithException(ActionError(CaptureRules.cameraError(null) + ": ${e.cause?.message?.take(150)}")) } catch (e: java.util.concurrent.CancellationException) { k.resumeWithException(ActionError(CaptureRules.cameraError(null))) } }, ctx.mainExecutor)
            }
        } ?: fail(CaptureRules.cameraError(null))

        /** Come è tenuto il telefono, anche se la rotazione dello schermo è bloccata. Intanto esposizione e fuoco si assestano. */
        @Suppress("DEPRECATION") suspend fun settle(ms: Long, screen: Int, set: (Int) -> Unit) {
            set(screen); val l = object : OrientationEventListener(ctx) { override fun onOrientationChanged(d: Int) { CaptureRules.rotation(d)?.let(set) } }
            if (l.canDetectOrientation()) l.enable(); try { delay(ms) } finally { l.disable() }
        }
        fun screenRotation() = Kit.sys<android.hardware.display.DisplayManager>().getDisplay(android.view.Display.DEFAULT_DISPLAY)?.rotation ?: 0

        private fun resolution(size: String) = when (size) { "medium" -> Size(2048, 1536); "small" -> Size(1280, 960); else -> null }
            .let { s -> ResolutionSelector.Builder().setResolutionStrategy(if (s == null) ResolutionStrategy.HIGHEST_AVAILABLE_STRATEGY else ResolutionStrategy(s, ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER)).build() }

        /** Scatta e salva; ritorna l'indirizzo. Da chiamare solo mentre l'app è visibile o il servizio di accessibilità è attivo a schermo acceso. */
        suspend fun photo(s: Snap): String {
            val ic = ImageCapture.Builder().setCaptureMode(ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY).setJpegQuality(s.quality).setResolutionSelector(resolution(s.size))
                .setFlashMode(when (s.flash) { "on" -> ImageCapture.FLASH_MODE_ON; "off" -> ImageCapture.FLASH_MODE_OFF; else -> ImageCapture.FLASH_MODE_AUTO }).build()
            val cam = open(ic, s.front); val click = if (s.quiet) null else MediaActionSound().apply { load(MediaActionSound.SHUTTER_CLICK) }
            try {
                cam.ready(); if (s.flash == "on" && !cam.hasFlash) s.note = tr("la fotocamera scelta non ha il flash", "the chosen camera has no flash")
                settle(800, screenRotation()) { ic.targetRotation = it }
                val u = io { Saved.create(Medium.PHOTO) }
                try {
                    val out = io { ctx.contentResolver.openOutputStream(u) } ?: fail(tr("Impossibile salvare il file", "Cannot save the file"))
                    try { take(ic, out, click) } finally { withContext(NonCancellable) { io { out.close() } } }
                    io { Saved.publish(u) }
                } catch (e: Throwable) { withContext(NonCancellable) { io { Saved.drop(u) } }; throw e }
                return u.toString()
            } finally { cam.close(); if (click != null) Engine.bg.launch { delay(1_000); click.release() } }
        }
        private suspend fun take(ic: ImageCapture, out: java.io.OutputStream, click: MediaActionSound?) = suspendCancellableCoroutine<Unit> { k ->
            ic.takePicture(ImageCapture.OutputFileOptions.Builder(out).build(), ctx.mainExecutor, object : ImageCapture.OnImageSavedCallback {
                override fun onCaptureStarted() { click?.play(MediaActionSound.SHUTTER_CLICK) }
                override fun onImageSaved(r: ImageCapture.OutputFileResults) { if (k.isActive) k.resume(Unit) }
                override fun onError(e: ImageCaptureException) { if (k.isActive) k.resumeWithException(ActionError(when (e.imageCaptureError) {
                    ImageCapture.ERROR_FILE_IO -> if (runCatching { CaptureRules.photoFits(Saved.free()) }.getOrDefault(true)) tr("Impossibile salvare il file", "Cannot save the file") else CaptureRules.full()
                    ImageCapture.ERROR_CAMERA_CLOSED -> Why.CAMERA.label.replaceFirstChar { it.uppercase() }
                    else -> tr("Foto non riuscita", "Photo failed") + ": ${(e.cause?.message ?: e.message)?.take(150)}" })) }
            })
        }
    }
}

/** Chi registra davvero. [onEnd]: è finita da sola; [onSilent]: Android sta dando silenzio al posto del microfono. */
internal abstract class Rec(val t: Take, val onEnd: (Why) -> Unit, val onSilent: () -> Unit) {
    /** Ritorna quando la registrazione è partita. */
    abstract suspend fun start(f: ParcelFileDescriptor, bytes: Long)
    /** Chiude il file; vero se è valido. */
    abstract suspend fun stop(): Boolean
    /** Libera tutto, anche se [start] non è riuscito. */
    abstract fun free()
    /** I limiti interni sono solo una rete di sicurezza: di norma ferma il servizio. */
    protected val limit get() = t.max + 3_000
}

internal class VideoRecording(t: Take, onEnd: (Why) -> Unit, onSilent: () -> Unit) : Rec(t, onEnd, onSilent) {
    private var cam: Cam? = null; private var rec: Recording? = null; private val done = CompletableDeferred<Int>()
    @android.annotation.SuppressLint("MissingPermission")
    override suspend fun start(f: ParcelFileDescriptor, bytes: Long) {
        val q = when (t.quality) { "uhd" -> Quality.UHD; "hd" -> Quality.HD; "sd" -> Quality.SD; else -> Quality.FHD }
        val vc = VideoCapture.withOutput(Recorder.Builder().setQualitySelector(QualitySelector.from(q, FallbackStrategy.lowerQualityOrHigherThan(q))).build())
        val c = Cam.open(vc, t.front); cam = c; c.ready(); c.onLost = { onEnd(Why.CAMERA) }
        Cam.settle(500, Cam.screenRotation()) { vc.targetRotation = it }
        val begun = CompletableDeferred<Unit>()
        val o = FileDescriptorOutputOptions.Builder(f).apply { setDurationLimitMillis(limit); setFileSizeLimit(bytes) }.build()
        rec = vc.output.prepareRecording(ctx, o).let { if (t.sound) it.withAudioEnabled() else it }.start(ctx.mainExecutor) { e ->
            when (e) {
                is VideoRecordEvent.Start -> begun.complete(Unit)
                is VideoRecordEvent.Status -> if (e.recordingStats.audioStats.audioState.let { it == AudioStats.AUDIO_STATE_SOURCE_SILENCED || it == AudioStats.AUDIO_STATE_SOURCE_ERROR }) onSilent()
                is VideoRecordEvent.Finalize -> { done.complete(e.error); onEnd(CaptureRules.videoEnd(e.error)); begun.completeExceptionally(ActionError(tr("La registrazione non è partita", "The recording did not start") + ": ${e.cause?.message?.take(150) ?: e.error}")) }
            }
        }
        withTimeoutOrNull(10_000) { begun.await() } ?: fail(CaptureRules.cameraError(null))
    }
    override suspend fun stop(): Boolean { rec?.stop(); return CaptureRules.whole(done.await()) }
    override fun free() { runCatching { rec?.close() }; cam?.close() }
}

internal class AudioRecording(t: Take, onEnd: (Why) -> Unit, onSilent: () -> Unit) : Rec(t, onEnd, onSilent) {
    private var r: MediaRecorder? = null; private var watch: Job? = null
    override suspend fun start(f: ParcelFileDescriptor, bytes: Long) {
        val m = if (Build.VERSION.SDK_INT >= 31) MediaRecorder(ctx) else @Suppress("DEPRECATION") MediaRecorder(); r = m
        m.setOnInfoListener { _, what, _ -> when (what) { MediaRecorder.MEDIA_RECORDER_INFO_MAX_DURATION_REACHED -> onEnd(Why.TIME); MediaRecorder.MEDIA_RECORDER_INFO_MAX_FILESIZE_REACHED -> onEnd(Why.SIZE) } }
        m.setOnErrorListener { _, _, _ -> onEnd(Why.ERROR) }
        val high = t.quality == "high"
        try {
            io {
                m.setAudioSource(MediaRecorder.AudioSource.MIC); m.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4); m.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
                m.setAudioChannels(if (high) 2 else 1); m.setAudioSamplingRate(if (high) 48_000 else 44_100); m.setAudioEncodingBitRate(if (high) 192_000 else 64_000)
                m.setMaxDuration(limit.toInt()); m.setMaxFileSize(bytes); m.setOutputFile(f.fileDescriptor); m.prepare(); m.start()
            }
        } catch (e: java.io.IOException) { fail(tr("Impossibile salvare il file", "Cannot save the file"))
        } catch (e: CancellationException) { throw e
        } catch (e: RuntimeException) { fail(tr("Il microfono non è disponibile: forse lo usa un'altra app o una chiamata", "The microphone is not available: another app or a call may be using it")) }
        watch = CoroutineScope(currentCoroutineContext()).launch { while (true) { delay(2_000); if (runCatching { m.activeRecordingConfiguration?.isClientSilenced }.getOrNull() == true) { onSilent(); break } } }
    }
    /** stop() fallisce se non è arrivato nemmeno un campione. */
    override suspend fun stop(): Boolean { watch?.cancel(); val m = r ?: return false; return io { runCatching { m.stop() }.isSuccess } }
    override fun free() { watch?.cancel(); r?.release(); r = null }
}
