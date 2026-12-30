package org.autodroid.app.engine

import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import org.autodroid.app.core.*

/** Decisioni su foto e registrazioni, senza Android: si provano sul PC. */

/** Cosa si cattura. [normal] è la durata proposta, [cap] quella che nessuna registrazione può superare (secondi). */
internal enum class Medium(val mime: String, val ext: String, val normal: Int, val cap: Int) {
    PHOTO("image/jpeg", "jpg", 0, 0), VIDEO("video/mp4", "mp4", 60, 1800), AUDIO("audio/mp4", "m4a", 300, 10_800);

    val label get() = when (this) { PHOTO -> tr("Foto", "Photo"); VIDEO -> tr("Registrazione video", "Video recording"); AUDIO -> tr("Registrazione audio", "Audio recording") }
    /** La cartella Recordings esiste da Android 12. */
    fun folder(sdk: Int) = when (this) { PHOTO -> "Pictures"; VIDEO -> "Movies"; AUDIO -> if (sdk >= 31) "Recordings" else "Music" } + "/AutoDroid"
    fun file(t: LocalDateTime) = "AutoDroid_${t.format(DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss_SSS"))}.$ext"
    /** Durata in millisecondi, mai oltre il limite; null se non ha senso. */
    fun millis(seconds: Double): Long? = if (seconds.isNaN() || seconds <= 0) null else (seconds.coerceIn(1.0, cap.toDouble()) * 1000).toLong()
}

/** Perché una registrazione è finita. */
internal enum class Why {
    TIME, ACTION, USER, MACRO, SIZE, STORAGE, CAMERA, SYSTEM, ERROR;
    /** Fine prevista: non merita un avviso. */
    val expected get() = this == TIME || this == ACTION || this == USER
    val label get() = when (this) {
        TIME -> tr("durata massima raggiunta", "maximum duration reached"); ACTION -> tr("fermata da un'azione", "stopped by an action"); USER -> tr("fermata dalla notifica", "stopped from the notification")
        MACRO -> tr("macro interrotta", "macro cancelled"); SIZE -> tr("dimensione massima raggiunta", "maximum size reached"); STORAGE -> tr("memoria piena", "storage full")
        CAMERA -> tr("la fotocamera è stata chiusa o presa da un'altra app", "the camera was closed or taken by another app"); SYSTEM -> tr("fermata da Android", "stopped by Android"); ERROR -> tr("errore durante la registrazione", "error while recording")
    }
}

internal object CaptureRules {
    /** Spazio da lasciare libero, e minimo utile per cominciare. */
    const val KEEP = 100_000_000L; const val LEAST = 20_000_000L
    /** Il formato MP4 oltre i 4 GB non è leggibile ovunque. */
    const val BIGGEST = 3_900_000_000L
    /** Quanto può occupare un file con [free] byte liberi; null = memoria piena. */
    fun room(free: Long): Long? = (free - KEEP).takeIf { it >= LEAST }?.coerceAtMost(BIGGEST)
    fun photoFits(free: Long) = free >= 50_000_000L

    /** Rotazione (costanti di Surface) da come è tenuto il telefono in gradi; null se è in piano. */
    fun rotation(degrees: Int): Int? = when (degrees) { in 45..134 -> 3; in 135..224 -> 2; in 225..314 -> 1; in 0..359 -> 0; else -> null }

    /** Durata leggibile: 1:05, 1:02:03. */
    fun clock(ms: Long): String { val s = ms / 1000; return if (s >= 3600) "%d:%02d:%02d".format(s / 3600, s / 60 % 60, s % 60) else "%d:%02d".format(s / 60, s % 60) }

    fun full() = tr("Memoria piena: libera spazio e riprova", "Storage is full: free some space and try again")
    fun busyVideo() = tr("La fotocamera è occupata dalla registrazione video di AutoDroid", "The camera is busy with AutoDroid's video recording")
    /** Codici di CameraState. */
    fun cameraError(code: Int?): String = when (code) {
        1, 2 -> tr("La fotocamera è in uso da un'altra app", "The camera is in use by another app")
        5 -> tr("La fotocamera è disattivata da un criterio di sicurezza o da Android", "The camera is disabled by a security policy or by Android")
        7 -> tr("Non disturbare impedisce di aprire la fotocamera su questo telefono", "Do Not Disturb prevents opening the camera on this phone")
        8 -> tr("La fotocamera è stata scollegata", "The camera was disconnected")
        null -> tr("La fotocamera non risponde", "The camera is not responding")
        else -> tr("La fotocamera non si apre: prova a riavviare il telefono", "The camera cannot be opened: try restarting the phone") + " ($code)"
    }
    /** Codici di VideoRecordEvent.Finalize. */
    fun videoEnd(error: Int): Why = when (error) { 0, 9 -> Why.TIME; 2 -> Why.SIZE; 3 -> Why.STORAGE; 4 -> Why.CAMERA; else -> Why.ERROR }
    /** Fine regolare: il file è completo. Negli altri casi si controlla se è leggibile prima di tenerlo. */
    fun whole(error: Int) = error == 0 || error == 2 || error == 9
}

/** Richiesta affidata a CaptureActivity, che deve essere visibile: solo così Android concede fotocamera e microfono. */
internal sealed class CaptureRequest { val id = newId(); val shown = CompletableDeferred<Unit>(); @Volatile var close: () -> Unit = {} }

internal class Snap(val front: Boolean, val flash: String, val size: String, val quality: Int, /** Senza finestra né suono. */ val quiet: Boolean = false) : CaptureRequest() {
    val result = CompletableDeferred<String>(); /** Avviso da mostrare anche se la foto è riuscita. */ @Volatile var note: String? = null
}

/** Esito: [uri] null se non è rimasto nulla di leggibile. */
internal class End(val uri: String?, val why: Why, val error: String? = null, val ms: Long = 0)

/** Una registrazione, dalla richiesta alla fine. Vale sempre la prima richiesta di fermarsi e il primo esito. */
internal class Take(val kind: Medium, val macro: String, val macroId: String?, val max: Long, val wait: Boolean, val front: Boolean = false, val quality: String = "", val sound: Boolean = true) : CaptureRequest() {
    private enum class Hand { FREE, SERVICE, DROPPED }
    private val hand = AtomicReference(Hand.FREE)
    /** Indirizzo del file, appena la registrazione è davvero in corso. */
    val started = CompletableDeferred<String>()
    val stop = CompletableDeferred<Why>(); val ended = CompletableDeferred<End>()

    fun ask(w: Why) = stop.complete(w)
    /** Il servizio la prende in carico: da qui in poi è lui a chiuderla. Falso se nel frattempo è stata abbandonata. */
    fun accept() = hand.compareAndSet(Hand.FREE, Hand.SERVICE)
    /** Chi l'ha chiesta rinuncia: se il servizio non l'ha ancora presa finisce subito, altrimenti si ferma appena può. */
    fun drop(w: Why) { ask(w); if (hand.compareAndSet(Hand.FREE, Hand.DROPPED)) finish(End(null, w)) }
    fun finish(e: End) = ended.complete(e)
}

/** Una sola registrazione alla volta. */
internal object Captures {
    /** Foto e avvio dei video si aspettano a vicenda. */
    val camera = Mutex()
    private val pending = ConcurrentHashMap<String, CaptureRequest>()
    private var now: Take? = null; private var last: Take? = null
    val current: Take? @Synchronized get() = now

    fun get(id: String?): CaptureRequest? = id?.let { pending[it] }
    suspend fun <T> showing(r: CaptureRequest, f: suspend () -> T): T { pending[r.id] = r; try { return f() } finally { pending.remove(r.id) } }

    /** Una registrazione già fermata sta ancora chiudendo il file: chi viene subito dopo (per esempio la stessa macro riavviata) la aspetta. */
    suspend fun settled() { current?.takeIf { it.stop.isCompleted }?.let { withTimeoutOrNull(20_000) { it.ended.await() } } }

    @Synchronized fun open(t: Take) {
        now?.let { fail(tr("C'è già una registrazione in corso", "A recording is already in progress") + ": ${it.kind.label}") }
        now = t; last = null; t.ended.invokeOnCompletion { closed(t) }
    }
    @Synchronized private fun closed(t: Take) { if (now === t) { now = null; if (!t.wait && t.started.isCompleted) last = t } }

    /** Quella da fermare: in corso, oppure già finita da sola e non ancora ritirata da «Ferma». */
    @Synchronized fun find(k: Medium): Take? = now?.takeIf { it.kind == k } ?: last?.takeIf { it.kind == k }
    @Synchronized fun collected(t: Take) { if (last === t) last = null }

    /** Ferma la registrazione avviata dalla macro [macroId]; null = qualsiasi. La usa il motore quando una macro viene interrotta. */
    fun macroStopped(macroId: String?) { current?.let { if (macroId == null || it.macroId == macroId) it.ask(Why.MACRO) } }
    /** Se l'esecuzione [run] viene interrotta mentre la registrazione è in corso, si ferma anche lei. Una fine normale la lascia proseguire fino alla durata massima. */
    fun follow(t: Take, run: Job) { val h = run.invokeOnCompletion { e -> if (e is CancellationException) t.ask(Why.MACRO) }; t.ended.invokeOnCompletion { h.dispose() } }
}
