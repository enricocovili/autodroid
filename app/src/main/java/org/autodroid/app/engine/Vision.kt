package org.autodroid.app.engine

import android.content.ContentValues
import android.graphics.*
import android.media.ExifInterface
import android.provider.MediaStore
import com.googlecode.tesseract.android.TessBaseAPI
import java.io.File
import java.io.IOException
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.autodroid.app.core.*
import org.autodroid.app.engine.Kit.action
import org.autodroid.app.engine.Kit.ctx
import org.autodroid.app.engine.Kit.io
import org.autodroid.app.engine.Kit.required
import org.autodroid.app.engine.Kit.save

/** Una sola immagine grande in memoria alla volta, anche con più macro in esecuzione. */
private val gate = Mutex()

private suspend fun <T> picture(p: String, f: suspend () -> T): T = gate.withLock {
    try { io(f) }
    catch (e: OutOfMemoryError) { fail(tr("Memoria insufficiente per questa immagine", "Not enough memory for this picture")) }
    catch (e: IOException) { fail(tr("Immagine non leggibile", "Cannot read the picture") + ": ${e.message?.take(200)}") }
    catch (e: SecurityException) { fail(tr("Accesso all'immagine negato", "Picture access denied")) }
}

/** Immagini da percorso o indirizzo content://, raddrizzate secondo l'EXIF e ridotte alla memoria disponibile. */
internal object Pics {
    private fun <T> open(p: String, f: (java.io.InputStream) -> T): T = try { Files.open(p).use(f) } catch (e: ActionError) {
        // Senza il permesso Android dice solo che il file non è accessibile.
        if (p.trim().startsWith("content://") && !Needs.ok(ctx, Need.IMAGES)) fail("${e.message}. " + tr("Forse manca il permesso", "The permission may be missing") + ": ${Needs.title(Need.IMAGES)}") else throw e
    }

    class Info(val w: Int, val h: Int, val exif: Int) { val width get() = if (ImageMath.swaps(exif)) h else w; val height get() = if (ImageMath.swaps(exif)) w else h }
    fun info(p: String): Info {
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }; open(p) { BitmapFactory.decodeStream(it, null, o) }
        if (o.outWidth <= 0 || o.outHeight <= 0) fail(tr("Il file non è un'immagine supportata", "The file is not a supported picture"))
        val e = runCatching { open(p) { ExifInterface(it).getAttributeInt(ExifInterface.TAG_ORIENTATION, 1) } }.getOrDefault(1)
        return Info(o.outWidth, o.outHeight, e)
    }
    /** [area] è riferita all'immagine raddrizzata a grandezza originale. Il fondo trasparente diventa bianco. */
    fun load(p: String, i: Info, max: Long, area: Area? = null): Bitmap {
        val o = BitmapFactory.Options().apply { inSampleSize = ImageMath.sample(i.w, i.h, max); inPreferredConfig = Bitmap.Config.ARGB_8888 }
        val src = open(p) { BitmapFactory.decodeStream(it, null, o) } ?: fail(tr("Immagine danneggiata o non supportata", "Damaged or unsupported picture"))
        val turned = ImageMath.swaps(i.exif); val w = if (turned) src.height else src.width; val h = if (turned) src.width else src.height
        val a = area?.let { ImageMath.scale(it, i.width, i.height, w, h) } ?: Area(0, 0, w, h)
        if (i.exif !in 2..8 && a.w == w && a.h == h && !src.hasAlpha() && src.config == Bitmap.Config.ARGB_8888) return src
        try {
            return Bitmap.createBitmap(a.w, a.h, Bitmap.Config.ARGB_8888).also { out ->
                val m = Matrix().apply { setValues(ImageMath.orient(i.exif, src.width, src.height)); postTranslate(-a.x.toFloat(), -a.y.toFloat()) }
                Canvas(out).apply { drawColor(Color.WHITE); drawBitmap(src, m, null) }
            }
        } finally { src.recycle() }
    }
    /** Luminosità dei pixel, una riga alla volta: la copia intera a colori occuperebbe il quadruplo. */
    fun luma(b: Bitmap): ByteArray {
        val w = b.width; val row = IntArray(w); val out = ByteArray(w * b.height)
        for (y in 0 until b.height) { b.getPixels(row, 0, w, 0, y, w, 1); for (x in 0 until w) { val c = row[x]; out[y * w + x] = (((c shr 16 and 255) * 306 + (c shr 8 and 255) * 601 + (c and 255) * 117) shr 10).toByte() } }
        return out
    }

    /** Salva nella galleria, in Pictures/AutoDroid, e ritorna l'indirizzo. */
    fun savePng(b: Bitmap, name: String): String {
        val r = ctx.contentResolver; val m = MediaStore.Images.Media.EXTERNAL_CONTENT_URI; fun bad(): Nothing = fail(tr("Impossibile salvare l'immagine", "Cannot save the picture"))
        val u = r.insert(m, ContentValues().apply { put(MediaStore.Images.Media.DISPLAY_NAME, "${name}_${LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss_SSS"))}.png"); put(MediaStore.Images.Media.MIME_TYPE, "image/png"); put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/AutoDroid"); put(MediaStore.Images.Media.IS_PENDING, 1) }) ?: bad()
        try { (r.openOutputStream(u) ?: bad()).use { if (!b.compress(Bitmap.CompressFormat.PNG, 100, it)) bad() }; r.update(u, ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }, null, null) } catch (e: Throwable) { r.delete(u, null, null); throw e }
        return u.toString()
    }
}

/** Lettura del testo sul telefono, con Tesseract. */
internal object Ocr {
    private const val MAX = 10_000_000L; private const val LIMIT_MS = 180_000L
    fun modes() = arrayOf("auto|Pagina normale|Normal page", "block|Un solo blocco di testo|A single block of text", "line|Una sola riga|A single line", "sparse|Scritte sparse|Scattered text")
    private fun mode(s: String) = when (s) { "block" -> TessBaseAPI.PageSegMode.PSM_SINGLE_BLOCK; "line" -> TessBaseAPI.PageSegMode.PSM_SINGLE_LINE; "sparse" -> TessBaseAPI.PageSegMode.PSM_SPARSE_TEXT; else -> TessBaseAPI.PageSegMode.PSM_AUTO }

    /** Testo e affidabilità media, da 0 a 100. */
    suspend fun read(p: String, langs: List<String>, layout: String, area: ((Int, Int) -> Area)?): Pair<String, Int> = picture(p) {
        val i = Pics.info(p); val bmp = Pics.load(p, i, MAX, area?.invoke(i.width, i.height))
        val api = try { TessBaseAPI() } catch (e: LinkageError) { bmp.recycle(); fail(tr("Tesseract non funziona su questo dispositivo", "Tesseract does not work on this device")) }
        try {
            val ok = try { api.init(OcrData.root.path, langs.joinToString("+"), TessBaseAPI.OEM_LSTM_ONLY) } catch (e: IllegalArgumentException) { false }
            if (!ok) fail(tr("I dati della lingua non si aprono: eliminali e scaricali di nuovo. ", "The language data cannot be opened: delete and download it again. ") + LanguageApi.PAGE)
            api.setPageSegMode(mode(layout)); api.setImage(bmp)
            withTimeoutOrNull(LIMIT_MS) { recognise(api) } ?: fail(tr("Lettura troppo lunga: riduci l'area o usa meno lingue", "Reading takes too long: use a smaller area or fewer languages"))
        } finally { api.recycle(); bmp.recycle() }
    }
    /** Solo la variante hOCR si può interrompere; dopo, il testo semplice riusa lo stesso risultato. Non si esce mai prima che il codice nativo abbia finito. */
    private suspend fun recognise(api: TessBaseAPI): Pair<String, Int> = coroutineScope {
        val t = async(Dispatchers.IO) { val h = api.getHOCRText(0); ensureActive(); if (h == null) fail(tr("Lettura non riuscita", "Reading failed")); (api.utF8Text ?: "") to api.meanConfidence().coerceIn(0, 100) }
        try { t.await() } catch (e: CancellationException) { api.stop(); throw e }
    }
}

/** Lingue scaricate per l'OCR. Stanno nella cartella privata: le macro non possono sostituirle. */
object OcrData {
    internal val root: File get() = ctx.filesDir.resolve("ocr")
    private val dir: File get() = root.resolve("tessdata")
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    val installed = MutableStateFlow<Set<String>>(emptySet())
    /** Il download continua anche se si lascia la pagina. */
    val busy = MutableStateFlow<Set<String>>(emptySet())
    val error = MutableStateFlow<String?>(null)
    fun have(): Set<String> = OcrLangs.installed(dir).also { installed.value = it }
    fun load() { scope.launch { have() } }

    fun download(l: OcrLang) {
        while (true) { val b = busy.value; if (l.code in b) return; if (busy.compareAndSet(b, b + l.code)) break }
        error.value = null
        scope.launch {
            try { net { OcrLangs.fetch(l, dir) }; have() } catch (e: Exception) { error.value = "${l.label}: ${e.message}" } finally { busy.update { it - l.code } }
        }
    }
    fun delete(l: OcrLang) { scope.launch { if (!OcrLangs.file(dir, l.code).delete()) error.value = tr("Eliminazione non riuscita", "Delete failed") + ": ${l.label}"; have() } }
}

internal fun visionActions() {
    val crop = setOf("crop"); val hint = "content://… / foto/scontrino.jpg"
    val some = listOf("ita", "eng", "fra", "deu", "spa", "por", "nld", "pol", "ron", "ell", "rus", "ukr", "ara", "chi_sim", "jpn", "kor").map { c -> OcrLangs.get(c)!!.let { "${it.code}|${it.it}|${it.en}" } }
    action("ocr", Cat.DATA, "Leggi il testo di un'immagine", "Read text from a picture", text("path", "Immagine", "Picture", hint = hint),
        choice("lang", "Lingua del testo", "Text language", "all|Tutte quelle scaricate|All downloaded ones", *some.toTypedArray(), "other|Altre o più di una|Others or several"), text("lang_other", "Codici delle lingue, come nelle impostazioni", "Language codes, as in the settings", hint = "ita+eng", showIf = "lang" to setOf("other")),
        choice("layout", "Disposizione del testo", "Text layout", *Ocr.modes()), choice("area", "Parte da leggere", "Part to read", "all|Tutta l'immagine|Whole picture", "crop|Solo un riquadro|Only an area"),
        text("x", "Da sinistra (pixel o %)", "From the left (pixels or %)", "0%", showIf = "area" to crop), text("y", "Dall'alto (pixel o %)", "From the top (pixels or %)", "0%", showIf = "area" to crop), text("w", "Larghezza (pixel o %)", "Width (pixels or %)", "100%", showIf = "area" to crop), text("h", "Altezza (pixel o %)", "Height (pixels or %)", "50%", showIf = "area" to crop),
        variable("var", "Testo nella variabile", "Text to variable"), variable("var_conf", "Affidabilità (0-100) nella variabile", "Confidence (0-100) to variable")) { a ->
        val p = a.required("path"); val want = when (val l = a["lang"]) { "all" -> emptyList(); "other" -> OcrLangs.parse(a.required("lang_other")); else -> OcrLangs.parse(l) }
        val langs = OcrLangs.choose(want, io { OcrData.have() }, runCatching { (if (Lang.italian) Locale.ITALIAN else Locale.getDefault()).isO3Language }.getOrDefault("eng"))
        val box: ((Int, Int) -> Area)? = if (a["area"] == "crop") { val x = a["x"]; val y = a["y"]; val w = a["w"]; val h = a["h"]; { iw, ih -> ImageMath.area(x, y, w, h, iw, ih) } } else null
        val (t, conf) = Ocr.read(p, langs, a["layout"], box); a.save(t); a.save(conf.toDouble(), "var_conf")
    }
    action("qr_read", Cat.DATA, "Leggi codice QR o a barre", "Read QR code or barcode", text("path", "Immagine", "Picture", hint = hint), choice("kinds", "Codici da cercare", "Codes to look for", "all|QR e codici a barre|QR and barcodes", "qr|Solo QR|QR only", "bar|Solo codici a barre|Barcodes only"),
        choice("missing", "Se non ne trova", "If none is found", "fail|Segnala un errore|Report an error", "empty|Lascia vuote le variabili|Leave the variables empty"),
        variable("var", "Testo del primo codice nella variabile", "First code's text to variable"), variable("var_format", "Formato del primo codice nella variabile", "First code's format to variable"), variable("var_all", "Elenco di tutti i codici nella variabile", "List of all codes to variable")) { a ->
        val p = a.required("path"); val kinds = a["kinds"]
        val l = picture(p) {
            val i = Pics.info(p); val full = i.w.toLong() * i.h
            fun pass(max: Long): List<Code> { val b = Pics.load(p, i, max); val w = b.width; val h = b.height; val y = try { Pics.luma(b) } finally { b.recycle() }; return Codes.read(y, w, h, kinds) }
            // Ridotta si leggono meglio i codici grandi e sfocati, quasi intera quelli piccoli.
            val first = pass(SMALL); currentCoroutineContext().ensureActive(); if (full > SMALL) Codes.merge(first + pass(LARGE)) else first
        }
        if (l.isEmpty() && a["missing"] != "empty") fail(tr("Nessun codice trovato nell'immagine", "No code found in the picture"))
        a.save(l.firstOrNull()?.text ?: ""); a.save(l.firstOrNull()?.format ?: "", "var_format"); a.save(l.map { mapOf("text" to it.text, "format" to it.format) }, "var_all")
    }
    action("qr_create", Cat.DATA, "Crea codice QR", "Create QR code", multi("text", "Testo o indirizzo", "Text or address"), numb("size", "Lato dell'immagine (pixel)", "Picture side (pixels)", "512"),
        choice("level", "Resistenza a sporco e graffi", "Resistance to dirt and scratches", "M|Normale|Normal", "L|Bassa, più testo|Low, more text", "Q|Alta|High", "H|Massima|Maximum"), variable("var", "Indirizzo dell'immagine nella variabile", "Picture address to variable")) { a ->
        val t = a.required("text"); val size = a.int("size", 512); if (size !in 64..Codes.MAX_QR) fail(tr("Il lato deve essere tra 64 e ${Codes.MAX_QR} pixel", "The side must be between 64 and ${Codes.MAX_QR} pixels"))
        val level = a["level"]
        a.save(picture("") {
            val m = Codes.qr(t, size, level); val w = m.width; val h = m.height; val px = IntArray(w * h) { if (m.get(it % w, it / w)) Color.BLACK else Color.WHITE }
            val b = Bitmap.createBitmap(px, w, h, Bitmap.Config.ARGB_8888); try { Pics.savePng(b, "QR") } finally { b.recycle() }
        })
    }
}
private const val SMALL = 2_000_000L; private const val LARGE = 12_000_000L
