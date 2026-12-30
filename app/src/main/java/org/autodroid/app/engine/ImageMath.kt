package org.autodroid.app.engine

import org.autodroid.app.core.*

// Nessun import Android: provato in JVM.

class Area(val x: Int, val y: Int, val w: Int, val h: Int)

/** Misure e trasformazioni delle immagini, separate da Android. */
object ImageMath {
    /** Riduzione per potenze di due, come la applica BitmapFactory, finché l'immagine sta in [max] pixel. */
    fun sample(w: Int, h: Int, max: Long): Int { var s = 1; while ((w / s).toLong() * (h / s) > max) s *= 2; return s }

    fun swaps(exif: Int) = exif in 5..8
    /** Matrice 3x3 (per righe) che porta i pixel salvati nel verso in cui la foto va guardata. */
    fun orient(exif: Int, w: Int, h: Int): FloatArray {
        val fw = w.toFloat(); val fh = h.toFloat()
        val m = when (exif) {
            2 -> floatArrayOf(-1f, 0f, fw, 0f, 1f, 0f); 3 -> floatArrayOf(-1f, 0f, fw, 0f, -1f, fh); 4 -> floatArrayOf(1f, 0f, 0f, 0f, -1f, fh)
            5 -> floatArrayOf(0f, 1f, 0f, 1f, 0f, 0f); 6 -> floatArrayOf(0f, -1f, fh, 1f, 0f, 0f); 7 -> floatArrayOf(0f, -1f, fh, -1f, 0f, fw); 8 -> floatArrayOf(0f, 1f, 0f, -1f, 0f, fw)
            else -> floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f)
        }
        return m + floatArrayOf(0f, 0f, 1f)
    }

    /** Ritaglio in pixel o percentuale sull'immagine già raddrizzata, a grandezza originale. Ciò che sporge viene tagliato. */
    fun area(x: String, y: String, w: String, h: String, iw: Int, ih: Int): Area {
        fun v(s: String, size: Int, name: String): Double {
            val t = s.trim(); val n = t.removeSuffix("%").trim().replace(',', '.').toDoubleOrNull()?.takeIf { it.isFinite() && it >= 0 } ?: fail(tr("Valore non valido per il ritaglio", "Invalid crop value") + " ($name): ${t.take(20)}")
            return if (t.endsWith("%")) n * size / 100 else n
        }
        val x0 = v(x, iw, "x"); val y0 = v(y, ih, "y"); val rw = v(w, iw, tr("larghezza", "width")); val rh = v(h, ih, tr("altezza", "height"))
        if (x0 >= iw || y0 >= ih) fail(tr("Il ritaglio è fuori dall'immagine, che misura", "The crop is outside the picture, which measures") + " ${iw}x$ih")
        if (rw < 1 || rh < 1) fail(tr("Il ritaglio è vuoto", "The crop is empty"))
        val l = x0.toInt(); val t = y0.toInt()
        return Area(l, t, Math.round(minOf(x0 + rw, iw.toDouble())).toInt().coerceIn(l + 1, iw) - l, Math.round(minOf(y0 + rh, ih.toDouble())).toInt().coerceIn(t + 1, ih) - t)
    }
    /** Lo stesso ritaglio sull'immagine ridotta da [iw]x[ih] a [w]x[h]. */
    fun scale(a: Area, iw: Int, ih: Int, w: Int, h: Int): Area {
        fun lo(v: Int, from: Int, to: Int) = (v.toLong() * to / from).toInt().coerceIn(0, to - 1)
        fun hi(v: Int, from: Int, to: Int) = ((v.toLong() * to + from - 1) / from).toInt()
        val x = lo(a.x, iw, w); val y = lo(a.y, ih, h)
        return Area(x, y, hi(a.x + a.w, iw, w).coerceIn(x + 1, w) - x, hi(a.y + a.h, ih, h).coerceIn(y + 1, h) - y)
    }
}
