package org.autodroid.app.engine

import com.google.zxing.*
import com.google.zxing.common.BitMatrix
import com.google.zxing.common.GlobalHistogramBinarizer
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.multi.GenericMultipleBarcodeReader
import com.google.zxing.multi.qrcode.QRCodeMultiReader
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel
import org.autodroid.app.core.*

// Nessun import Android: provato in JVM.

/** Un codice trovato; [x] e [y] vanno da 0 a 1 e servono solo a ordinarli come si leggono. */
class Code(val text: String, val format: String, val x: Float, val y: Float)

object Codes {
    private val square = listOf(BarcodeFormat.QR_CODE, BarcodeFormat.DATA_MATRIX, BarcodeFormat.AZTEC, BarcodeFormat.PDF_417)
    private val bars = listOf(BarcodeFormat.EAN_13, BarcodeFormat.EAN_8, BarcodeFormat.UPC_A, BarcodeFormat.UPC_E, BarcodeFormat.CODE_128, BarcodeFormat.CODE_39, BarcodeFormat.CODE_93, BarcodeFormat.ITF, BarcodeFormat.CODABAR)
    const val MAX_QR = 2048

    /** [luma]: un byte di luminosità per pixel. [kinds]: «all», «qr» o «bar». */
    fun read(luma: ByteArray, w: Int, h: Int, kinds: String): List<Code> {
        val src = PlanarYUVLuminanceSource(luma, w, h, 0, 0, w, h, false); val out = ArrayList<Code>()
        val formats = when (kinds) { "qr" -> listOf(BarcodeFormat.QR_CODE); "bar" -> bars; else -> square + bars }
        val hints = mapOf(DecodeHintType.TRY_HARDER to true, DecodeHintType.ALSO_INVERTED to true, DecodeHintType.POSSIBLE_FORMATS to formats)
        fun add(f: () -> Array<Result>) {
            // Oltre a «non trovato», ZXing può inciampare su immagini insolite: vale come nessun risultato.
            val l = try { f() } catch (e: ReaderException) { return } catch (e: IndexOutOfBoundsException) { return } catch (e: IllegalArgumentException) { return }
            for (r in l) { val p = r.resultPoints.orEmpty().filterNotNull(); out += Code(r.text.orEmpty(), r.barcodeFormat.name, (p.map { it.x }.average().toFloat() / w).orZero(), (p.map { it.y }.average().toFloat() / h).orZero()) }
        }
        for (bin in listOf<(LuminanceSource) -> Binarizer>(::HybridBinarizer, ::GlobalHistogramBinarizer)) {
            if (kinds != "bar") add { QRCodeMultiReader().decodeMultiple(BinaryBitmap(bin(src)), hints) }
            add { GenericMultipleBarcodeReader(MultiFormatReader()).decodeMultiple(BinaryBitmap(bin(src)), hints) }
            if (out.isNotEmpty()) break
        }
        return merge(out)
    }
    private fun Float.orZero() = if (isFinite()) this else 0f
    /** Lo stesso contenuto trovato più volte conta una volta. Ordine: per fasce dall'alto, poi da sinistra. */
    fun merge(l: List<Code>) = l.distinctBy { it.format to it.text }.sortedWith(compareBy({ (it.y * 8).toInt() }, { it.x }))

    fun qr(text: String, size: Int, level: String): BitMatrix {
        if (text.isEmpty()) fail(tr("Manca il testo del codice QR", "The QR code text is missing"))
        val hints = HashMap<EncodeHintType, Any>(); hints[EncodeHintType.ERROR_CORRECTION] = runCatching { ErrorCorrectionLevel.valueOf(level) }.getOrDefault(ErrorCorrectionLevel.M)
        // Dichiarare la codifica disturba alcuni lettori vecchi: si fa solo quando serve.
        if (text.any { it.code > 126 }) hints[EncodeHintType.CHARACTER_SET] = "UTF-8"
        return try { QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, size.coerceIn(64, MAX_QR), size.coerceIn(64, MAX_QR), hints) }
        catch (e: WriterException) { fail(tr("Testo troppo lungo per un codice QR", "Text too long for a QR code")) }
    }
}
