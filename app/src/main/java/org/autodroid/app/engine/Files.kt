package org.autodroid.app.engine

import android.content.Intent
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.OpenableColumns
import android.webkit.MimeTypeMap
import androidx.core.content.FileProvider
import java.io.File
import java.io.IOException
import java.io.InputStream
import org.autodroid.app.core.*
import org.autodroid.app.engine.Kit.action
import org.autodroid.app.engine.Kit.ctx
import org.autodroid.app.engine.Kit.io
import org.autodroid.app.engine.Kit.required
import org.autodroid.app.engine.Kit.save

/** File delle macro: i percorsi relativi stanno in Android/data/org.autodroid.app/files. */
internal object Files {
    val base: File get() = ctx.getExternalFilesDir(null) ?: ctx.filesDir.resolve("files").apply { mkdirs() }

    val shared: File get() = ctx.cacheDir.resolve("shared")

    fun path(p: String, write: Boolean = false): File {
        val b = base; val f = Paths.resolve(b, p)
        fun inside(d: File) = f.path == d.canonicalPath || f.path.startsWith(d.canonicalPath + "/")
        if (inside(b)) { if (write) f.parentFile?.mkdirs(); return f }
        // File ricevuti da «Condividi»: l'unica parte privata leggibile dalle macro.
        if (inside(shared)) return f
        // La cartella privata contiene macro, variabili e credenziali.
        if (inside(ctx.dataDir)) fail(tr("La cartella privata dell'app non è accessibile dalle macro", "The app's private folder is not accessible to macros"))
        if (Build.VERSION.SDK_INT >= 30 && !Environment.isExternalStorageManager()) fail(tr("Per i file fuori dalla cartella dell'app serve «Accesso a tutti i file»", "Files outside the app folder require “All files access”"))
        return f
    }
    fun content(p: String) = p.trim().startsWith("content://")
    /** Foto, registrazioni e immagini create dai blocchi: un solo elemento della galleria, mai una raccolta intera né i dati di altre app. */
    fun mediaItem(p: String) = Regex("content://media/[^/?#]+/((images|video|audio)/media|downloads|file)/\\d+").matches(p.trim())
    /** Nome e dimensione dichiarati da chi fornisce il file, null se non esiste o non è accessibile. */
    fun about(p: String): Pair<String, Long>? = try { ctx.contentResolver.query(Uri.parse(p.trim()), arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { if (it.moveToFirst()) File(it.getString(0) ?: "file").name.ifBlank { "file" } to it.getLong(1) else null } } catch (e: RuntimeException) { null }
    fun open(p: String): InputStream = if (content(p)) try { ctx.contentResolver.openInputStream(Uri.parse(p.trim())) } catch (e: SecurityException) { null } ?: fail(tr("File non accessibile", "File not accessible")) else existing(path(p)).inputStream()
    fun existing(f: File) = if (f.isFile) f else fail(tr("File inesistente", "File not found") + ": ${f.path}")
    fun mime(name: String) = MimeTypeMap.getSingleton().getMimeTypeFromExtension(name.substringAfterLast('.', "").lowercase()) ?: "application/octet-stream"
    /** Nome, tipo e contenuto, con un limite di dimensione. */
    fun read(p: String, max: Int): Triple<String, String, ByteArray> {
        val d = open(p).use { i -> val o = java.io.ByteArrayOutputStream(); val b = ByteArray(16384); while (true) { val n = i.read(b); if (n < 0) break; o.write(b, 0, n); if (o.size() > max) fail(tr("File troppo grande: massimo", "File too large: maximum") + " ${max / 1_000_000.0} MB") }; o.toByteArray() }
        if (!content(p)) return File(p.trim()).name.let { Triple(it, mime(it), d) }
        val u = Uri.parse(p.trim()); val name = ctx.contentResolver.query(u, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { if (it.moveToFirst()) it.getString(0) else null } ?: "file"
        return Triple(name, ctx.contentResolver.getType(u) ?: mime(name), d)
    }
    fun shareUri(p: String): Uri = if (content(p)) Uri.parse(p.trim()) else FileProvider.getUriForFile(ctx, "${ctx.packageName}.files", existing(path(p)))
    /** Rende visibile il file a galleria e gestori di file. */
    fun scan(f: File) { if (!f.path.startsWith(base.canonicalPath)) MediaScannerConnection.scanFile(ctx, arrayOf(f.path), null, null) }
}

private suspend fun <T> disk(f: suspend () -> T): T = try { io(f) } catch (e: IOException) { fail(tr("Errore sul file", "File error") + ": ${e.message?.take(200)}") } catch (e: SecurityException) { fail(tr("Accesso al file negato", "File access denied")) }

/** Le stesse operazioni sugli indirizzi content://, come quelli restituiti da foto, registrazioni e codici QR. */
private fun contentOp(a: Args, op: String) {
    val p = a["path"].trim(); val x = Files.about(p)
    if (op == "exists") return a.save(x != null)
    if (op == "mkdir") fail(tr("Qui serve il percorso di una cartella", "A folder path is needed here"))
    if (x == null) fail(tr("File inesistente", "File not found") + ": $p")
    if (op == "info") return a.save(mapOf("name" to x.first, "path" to p, "size" to x.second.toDouble(), "folder" to false))
    if (op != "copy" && !Files.mediaItem(p)) fail(tr("Si possono spostare o eliminare solo foto, video, audio e download", "Only photos, videos, audio and downloads can be moved or deleted"))
    fun remove() = ctx.contentResolver.delete(Uri.parse(p), null, null) > 0
    if (op == "delete") { if (!remove()) fail(tr("Eliminazione non riuscita", "Delete failed")); return a.save(true) }
    var d = Files.path(a["dest"], true); if (d.isDirectory || a["dest"].trim().endsWith("/")) { d.mkdirs(); d = File(d, x.first) }
    if (d.isDirectory) fail(tr("La destinazione è una cartella", "Destination is a folder")); if (d.exists() && !a.bool("overwrite")) fail(tr("La destinazione esiste già", "Destination already exists"))
    @Suppress("DEPRECATION") val real = runCatching { ctx.contentResolver.query(Uri.parse(p), arrayOf(android.provider.MediaStore.MediaColumns.DATA), null, null, null)?.use { if (it.moveToFirst()) it.getString(0) else null } }.getOrNull()
    if (real != null && File(real).canonicalPath == d.canonicalPath) fail(tr("Origine e destinazione coincidono", "Source and destination are the same"))
    d.parentFile?.mkdirs()
    // Si scrive accanto e si rinomina: l'originale si elimina solo quando la copia è completa e al suo posto.
    val t = File(d.parentFile, ".${d.name}.${java.util.UUID.randomUUID()}.part")
    try { Files.open(p).use { i -> t.outputStream().use { i.copyTo(it) } }; if (!t.renameTo(d)) fail(tr("Errore sul file", "File error")) } finally { t.delete() }
    a.save(d.path); Files.scan(d)
    if (op == "move" && !remove()) fail(tr("Copiato, ma l'originale non si può eliminare", "Copied, but the original could not be deleted"))
}

internal fun fileActions() {
    val c = Cat.FILES; val hint = "note/diario.txt"
    action("file_write", c, "Scrivi file", "Write file", text("path", "File", "File", hint = hint), multi("text", "Testo", "Text"), choice("mode", "Modo", "Mode", "append|Aggiungi in fondo|Append", "overwrite|Sostituisci il contenuto|Overwrite"), flag("newline", "Vai a capo dopo il testo", "Add a new line", true)) { a ->
        disk { val f = Files.path(a["path"], true); val t = a["text"].let { if (a.bool("newline") && !it.endsWith("\n")) it + "\n" else it }; if (a["mode"] == "append") f.appendText(t) else f.writeText(t); Files.scan(f) }
    }
    action("file_read", c, "Leggi file", "Read file", text("path", "File", "File", hint = hint), variable()) { a -> a.save(disk { Files.read(a["path"], 4_000_000).third.decodeToString() }) }
    val two = setOf("copy", "move")
    action("file_op", c, "Copia, sposta o elimina file", "Copy, move or delete files", choice("op", "Operazione", "Operation", "copy|Copia|Copy", "move|Sposta o rinomina|Move or rename", "delete|Elimina|Delete", "mkdir|Crea cartella|Create folder", "exists|Verifica se esiste|Check if it exists", "info|Leggi dimensione e data|Read size and date"),
        text("path", "File o cartella", "File or folder", hint = hint), text("dest", "Destinazione", "Destination", showIf = "op" to two), flag("overwrite", "Sostituisci se esiste già", "Overwrite existing"), flag("recursive", "Elimina anche le cartelle piene", "Delete non-empty folders"), variable("var", "Esito nella variabile", "Result to variable")) { a ->
        disk {
            val op = a["op"]; if (Files.content(a["path"])) return@disk contentOp(a, op)
            val f = Files.path(a["path"], op == "mkdir")
            fun missing(): Nothing = fail(tr("File inesistente", "File not found") + ": ${f.path}")
            when (op) {
                "exists" -> a.save(f.exists())
                "info" -> { if (!f.exists()) missing(); a.save(mapOf("name" to f.name, "path" to f.path, "size" to f.length().toDouble(), "modified" to (f.lastModified() / 1000).toDouble(), "folder" to f.isDirectory)) }
                "mkdir" -> { if (!f.isDirectory && !f.mkdirs()) fail(tr("Impossibile creare la cartella", "Cannot create folder")); a.save(f.path) }
                "delete" -> {
                    if (!f.exists()) missing()
                    val roots = listOf(Files.base, Environment.getExternalStorageDirectory(), File("/"), File("/storage"), File("/storage/emulated"), File("/data"), File("/sdcard")).map { it.canonicalPath }
                    if (f.canonicalPath in roots) fail(tr("Questa cartella non si può eliminare", "This folder cannot be deleted"))
                    if (f.isDirectory && f.list().orEmpty().isNotEmpty() && !a.bool("recursive")) fail(tr("La cartella non è vuota", "The folder is not empty"))
                    if (!(if (f.isDirectory) f.deleteRecursively() else f.delete())) fail(tr("Eliminazione non riuscita", "Delete failed")); a.save(true); Files.scan(f)
                }
                else -> {
                    if (!f.exists()) missing()
                    var d = Files.path(a["dest"], true); if (d.isDirectory || a["dest"].trim().endsWith("/")) { d.mkdirs(); d = File(d, f.name) }
                    if (d.canonicalPath == f.canonicalPath) fail(tr("Origine e destinazione coincidono", "Source and destination are the same"))
                    if (d.path.startsWith(f.path + "/")) fail(tr("La destinazione è dentro la cartella di origine", "Destination is inside the source folder"))
                    if (d.exists()) { if (!a.bool("overwrite")) fail(tr("La destinazione esiste già", "Destination already exists")); if (d.isDirectory) fail(tr("La destinazione è una cartella", "Destination is a folder")) }
                    d.parentFile?.mkdirs()
                    if (op == "copy" || !f.renameTo(d)) {
                        if (f.isDirectory) f.copyRecursively(d, a.bool("overwrite")) else f.copyTo(d, a.bool("overwrite"))
                        if (op == "move" && !f.deleteRecursively()) fail(tr("Copiato, ma l'originale non si può eliminare", "Copied, but the original could not be deleted"))
                    }
                    a.save(d.path); Files.scan(d); if (op == "move") Files.scan(f)
                }
            }
        }
    }
    action("file_list", c, "Elenca file", "List files", text("path", "Cartella (vuoto = cartella dell'app)", "Folder (empty = app folder)"), text("filter", "Filtro nome", "Name filter", "*", hint = "*.jpg"), choice("what", "Risultato", "Result", "path|Percorsi completi|Full paths", "name|Solo nomi|Names only"),
        choice("sort", "Ordine", "Order", "name|Per nome|By name", "new|Dal più recente|Newest first", "old|Dal più vecchio|Oldest first", "size|Dal più grande|Largest first"), flag("recursive", "Anche nelle sottocartelle", "Include subfolders"), variable()) { a ->
        disk {
            val d = if (a["path"].isBlank()) Files.base else Files.path(a["path"]); if (!d.isDirectory) fail(tr("Cartella inesistente", "Folder not found") + ": ${d.name}")
            val g = Paths.glob(a["filter"].ifBlank { "*" })
            val l = (if (a.bool("recursive")) d.walkTopDown().drop(1) else d.listFiles()?.asSequence() ?: fail(tr("Cartella non leggibile", "Folder not readable"))).filter { g.matches(it.name) }.take(10_000).toList()
            val s = when (a["sort"]) { "new" -> l.sortedByDescending { it.lastModified() }; "old" -> l.sortedBy { it.lastModified() }; "size" -> l.sortedByDescending { it.length() }; else -> l.sortedBy { it.path.lowercase() } }
            a.save(s.map { if (a["what"] == "name") it.relativeTo(d).path else it.path })
        }
    }
}
