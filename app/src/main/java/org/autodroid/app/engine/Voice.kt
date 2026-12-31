package org.autodroid.app.engine

import android.media.AudioAttributes
import android.media.AudioManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import java.io.File
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import org.autodroid.app.core.*
import org.autodroid.app.engine.Kit.ctx
import org.autodroid.app.engine.Kit.io
import org.autodroid.app.engine.Kit.required

/** Lettura ad alta voce, con la voce e la velocità scelte nelle impostazioni. */
internal object Voice {
    private var tts: TextToSpeech? = null; private var made = ""
    private val waiting = ConcurrentHashMap<String, CompletableDeferred<Boolean>>()
    /** Frase in lettura adesso, e frasi in coda di chi ha smesso di aspettarle. */
    @Volatile private var now: String? = null; private val dropped: MutableSet<String> = ConcurrentHashMap.newKeySet()
    fun stop() { tts?.stop(); waiting.values.forEach { it.complete(true) } }
    /** Chi aspettava è stato interrotto: le sue frasi tacciono, senza zittire quella di un'altra macro. */
    private fun drop(ids: List<String>) { val mine = ids.filter { waiting.remove(it) != null }; if (mine.isEmpty()) return; dropped += mine; if (now in mine || waiting.isEmpty()) tts?.stop() }

    private suspend fun open(l: UtteranceProgressListener): TextToSpeech {
        val ok = CompletableDeferred<Int>(); val t = TextToSpeech(ctx) { ok.complete(it) }
        val r = try { withTimeoutOrNull(10_000) { ok.await() } } catch (e: CancellationException) { t.shutdown(); throw e }
        if (r != TextToSpeech.SUCCESS) { t.shutdown(); fail(tr("Sintesi vocale non disponibile", "Text-to-speech is not available")) }
        t.setOnUtteranceProgressListener(l); return t
    }
    private suspend fun engine(): TextToSpeech = Kit.ui {
        // L'utente può aver cambiato motore nelle impostazioni di Android.
        tts?.let { if (it.defaultEngine.orEmpty() == made) return@ui it; tts = null; stop(); it.shutdown() }
        open(object : UtteranceProgressListener() {
            private fun over(id: String?) { if (now == id) now = null; if (id != null) dropped -= id }
            override fun onStart(id: String?) { now = id; if (id in dropped) tts?.stop() }
            override fun onDone(id: String?) { over(id); waiting.remove(id)?.complete(true) }
            @Deprecated("API") override fun onError(id: String?) { over(id); waiting.remove(id)?.complete(false) }
            override fun onStop(id: String?, i: Boolean) { over(id); waiting.remove(id)?.complete(true) }
        }).also { tts = it; made = it.defaultEngine.orEmpty() }
    }

    suspend fun speak(a: Args) {
        val tag = a["lang"].trim(); val lang = if (tag.isEmpty()) Locale.getDefault() else Locale.forLanguageTag(tag)
        read(a.required("text"), lang, a["voice"], tag.isNotEmpty() && lang.country.isNotEmpty(), null, a.num("speed", 1.0), a.num("pitch", 1.0), a.attrs(true), a.bool("flush"), a.bool("wait"))
    }
    /** Prova dalle impostazioni; [name] vuoto = voce predefinita del motore. */
    suspend fun preview(lang: Locale, name: String) = read(when (lang.language) { "it" -> "Ciao, sono la voce di AutoDroid. La batteria è al 74 per cento."; "en" -> "Hi, I'm the voice of AutoDroid. The battery is at 74 percent."; else -> "1, 2, 3, 4, 5." },
        lang, "", false, name, 1.0, 1.0, AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build(), true, false)
    fun muted() = ctx.getSystemService(AudioManager::class.java).getStreamVolume(AudioManager.STREAM_MUSIC) == 0

    private suspend fun read(text: String, asked: Locale, want: String, strict: Boolean, forced: String?, speed: Double, pitch: Double, attrs: AudioAttributes, flush: Boolean, wait: Boolean) {
        Kit.requireAudible(); val t = engine(); val short = Voices.lang(asked)
        // Una lingua senza paese prende la variante del telefono, se è la stessa lingua.
        val lang = if (asked.country.isEmpty() && Voices.lang(Locale.getDefault()) == short) Locale.getDefault() else asked
        fun language() { if (t.setLanguage(lang) < TextToSpeech.LANG_AVAILABLE) fail(tr("Voce non installata per la lingua", "No voice installed for language") + " ${lang.displayLanguage}") }
        val chosen = forced ?: Store.setting(Voices.key(short)); var voice: String? = null
        if (chosen.isNotEmpty() || want.isNotEmpty()) io {
            val base = synchronized(this) { language(); runCatching { t.voice?.locale?.country }.getOrNull() }.orEmpty(); val all = voices(t)
            val country = lang.country.takeIf { c -> all.any { it.lang == short && it.country == c } } ?: base
            voice = Voices.pick(Voices.ranked(all, short, country, online()), chosen, { known(it) }, want, lang.country, strict) { measure(listOf(it)); known(it.name) }?.name
        }
        val rate = speed * (Store.setting("tts_speed").toDoubleOrNull() ?: 1.0); val ids = ArrayList<String>(); var last: CompletableDeferred<Boolean>? = null
        // Lingua, voce e velocità valgono per la frase accodata subito dopo: due macro insieme non devono scambiarsele.
        synchronized(this) {
            language(); voice?.let { v -> t.voices?.firstOrNull { it.name == v }?.let { t.voice = it } }
            t.setSpeechRate(rate.coerceIn(0.1, 4.0).toFloat()); t.setPitch(pitch.coerceIn(0.1, 2.0).toFloat()); t.setAudioAttributes(attrs)
            text.chunked(TextToSpeech.getMaxSpeechInputLength() - 100).forEachIndexed { i, s -> val id = UUID.randomUUID().toString(); ids += id; last = CompletableDeferred<Boolean>().also { waiting[id] = it }
                if (t.speak(s, if (i == 0 && flush) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD, Bundle.EMPTY, id) != TextToSpeech.SUCCESS) { waiting.remove(id); tts = null; t.shutdown(); fail(tr("La sintesi vocale non ha accettato il testo", "Text-to-speech rejected the text")) } }
        }
        // Annullare l'attesa (macro interrotta, finestra chiusa) non ferma da solo la voce.
        if (wait && !try { last!!.await() } catch (e: CancellationException) { drop(ids); throw e }) fail(tr("Lettura non riuscita", "Speech failed"))
    }

    // ---- voci disponibili ----

    private fun voices(t: TextToSpeech) = runCatching { t.voices }.getOrNull().orEmpty().filter { !Voices.alias(it.name) }.map { v -> SpeechVoice(v.name, Voices.lang(v.locale), v.locale.country, v.quality, v.isNetworkConnectionRequired, TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED !in v.features.orEmpty()) }
    suspend fun list(): List<SpeechVoice> { val t = engine(); return io { voices(t) } }
    fun online(): Boolean { val m = ctx.getSystemService(ConnectivityManager::class.java); return m.getNetworkCapabilities(m.activeNetwork)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true }

    private val measuring = Mutex(); private val map = MapSerializer(String.serializer(), String.serializer())
    private fun sexes(): Map<String, String> = runCatching { Json.decodeFromString(map, Store.setting("tts_sex")) }.getOrDefault(emptyMap())
    /** «f», «m» o null se la voce non è ancora stata misurata. */
    fun known(name: String, all: Map<String, String> = sexes()): String? = Voices.listed(name) ?: all[name] ?: all[Voices.twin(name)]
    /** Una data scritta per esteso: è una frase vera in ogni lingua. */
    private fun sample(l: Locale) = java.text.DateFormat.getDateInstance(java.text.DateFormat.FULL, l).let { f -> listOf(1_767_182_400_000, 1_780_488_000_000, 1_790_164_800_000).joinToString(". ", postfix = ".") { f.format(java.util.Date(it)) } }
    /** Fa dire una frase alle voci di genere ignoto, in un file e senza suono, e ricorda il risultato. */
    suspend fun measure(l: List<SpeechVoice>, step: (Int, Int) -> Unit = { _, _ -> }) = measuring.withLock {
        // Prima quelle sul telefono: spesso bastano anche per le versioni online.
        val todo = l.filter { known(it.name) == null && it.ready }.sortedBy { it.online }; if (todo.isEmpty()) return@withLock
        val file = File(ctx.cacheDir, "voice.wav"); var done = CompletableDeferred<Boolean>()
        val t = Kit.ui { open(object : UtteranceProgressListener() {
            override fun onStart(id: String?) {}; override fun onDone(id: String?) { done.complete(true) }
            @Deprecated("API") override fun onError(id: String?) { done.complete(false) }
        }) }
        try { io {
            val all = t.voices.orEmpty().associateBy { it.name }; val net = online()
            todo.forEachIndexed { i, v ->
                step(i, todo.size); if (known(v.name) != null || v.online && !net) return@forEachIndexed
                done = CompletableDeferred()
                val voice = all[v.name] ?: return@forEachIndexed
                if (t.setVoice(voice) != TextToSpeech.SUCCESS || t.synthesizeToFile(sample(voice.locale), Bundle.EMPTY, file, v.name) != TextToSpeech.SUCCESS) return@forEachIndexed
                if (withTimeoutOrNull(8000) { done.await() } != true) { t.stop(); return@forEachIndexed }
                val hz = Pitch.wav(file.readBytes())?.let { (x, r) -> Pitch.hz(x, r) } ?: return@forEachIndexed
                Store.setSetting("tts_sex", Json.encodeToString(map, sexes() + (v.name to Pitch.sex(hz))))
            }
        } } finally { t.shutdown(); file.delete() }
    }
}
