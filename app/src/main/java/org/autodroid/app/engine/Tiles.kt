package org.autodroid.app.engine

import java.io.File
import java.io.IOException
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import org.autodroid.app.core.Tile

// Riquadri della mappa di OpenStreetMap, conservati come chiede https://operations.osmfoundation.org/policies/tiles/ :
// app riconoscibile, scadenze del server rispettate, richieste condizionali, nessuno scaricamento anticipato. Nessun import Android.

class TileError(val code: Int) : IOException("HTTP $code")

class TileStore(private val dir: File, private val agent: String, private val server: String = SERVER, private val clock: () -> Long = System::currentTimeMillis, private val send: (HttpCall) -> HttpReply = HttpClient::send) {
    class Saved(val png: ByteArray, val until: Long, val tag: String, val modified: String)
    private val locks = Array(16) { Any() }
    private fun file(t: Tile) = File(dir, "${t.z}_${t.x}_${t.y}")
    fun fresh(s: Saved) = clock() < s.until

    /** Copia sul telefono, anche scaduta. Prima riga: scadenza, ETag e Last-Modified; poi l'immagine. */
    fun cached(t: Tile): Saved? = runCatching {
        val f = file(t); val b = f.readBytes(); val i = b.indexOf('\n'.code.toByte()); val h = String(b, 0, i).split('\t'); f.setLastModified(clock())
        Saved(b.copyOfRange(i + 1, b.size).also { check(isPng(it)) }, h[0].toLong(), h[1], h[2])
    }.getOrNull()

    /** Riquadro valido: dal telefono se non è scaduto, altrimenti dal server. */
    fun get(t: Tile): ByteArray = synchronized(locks[t.hashCode().mod(locks.size)]) {
        val old = cached(t); if (old != null && fresh(old)) return old.png
        dir.mkdirs(); val tmp = File.createTempFile(TMP, null, dir)
        try {
            val ask = buildList { add("User-Agent" to agent); add("Accept" to "image/png"); old?.tag?.takeIf { it.isNotEmpty() }?.let { add("If-None-Match" to it) }; old?.modified?.takeIf { it.isNotEmpty() }?.let { add("If-Modified-Since" to it) } }
            val r = send(HttpCall("$server/${t.z}/${t.x}/${t.y}.png", headers = ask, timeoutMs = 15_000, follow = false, file = tmp, maxBytes = 1_000_000, caches = true))
            val png = if (r.code == 304 && old != null) old.png else if (r.code == 200) tmp.readBytes() else throw TileError(r.code)
            // Le reti con pagina di accesso rispondono 200 con una pagina web.
            if (!isPng(png)) throw IOException("PNG?")
            fun head(k: String, was: String?) = (r.headers[k] ?: was.orEmpty()).replace(Regex("\\s+"), " ")
            if ("no-store" !in r.headers["cache-control"].orEmpty()) {
                tmp.writeBytes("${until(r.headers, clock())}\t${head("etag", old?.tag)}\t${head("last-modified", old?.modified)}\n".toByteArray() + png); tmp.setLastModified(clock()); tmp.renameTo(file(t))
            }
            return png
        } finally { tmp.delete() }
    }

    /** Elimina i riquadri usati meno di recente quando superano [max] byte. */
    fun trim(max: Long = 40_000_000) {
        val l = dir.listFiles().orEmpty().sortedByDescending { it.lastModified() }; var sum = 0L
        for (f in l) if (f.name.startsWith(TMP)) { if (clock() - f.lastModified() > 3_600_000) f.delete() } else { sum += f.length(); if (sum > max) f.delete() }
    }

    companion object {
        const val SERVER = "https://tile.openstreetmap.org"; private const val TMP = "tmp"
        private val sign = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47)
        private fun isPng(b: ByteArray) = b.size > 8 && sign.indices.all { b[it] == sign[it] }
        /** Scadenza indicata dal server; senza indicazioni una settimana. */
        fun until(h: Map<String, String>, now: Long): Long {
            val cc = h["cache-control"].orEmpty().lowercase(); if ("no-cache" in cc) return now
            Regex("""max-age=(\d{1,9})""").find(cc)?.let { return now + (it.groupValues[1].toLong() - (h["age"]?.trim()?.toLongOrNull() ?: 0)).coerceAtLeast(0) * 1000 }
            return h["expires"]?.let { runCatching { ZonedDateTime.parse(it, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli() }.getOrDefault(now) } ?: (now + 7 * 86_400_000L)
        }
    }
}
