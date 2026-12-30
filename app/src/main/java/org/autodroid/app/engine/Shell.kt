package org.autodroid.app.engine

import android.content.ComponentName
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.IBinder
import java.io.File
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import org.autodroid.app.BuildConfig
import org.autodroid.app.core.*
import org.autodroid.app.svc.IShell
import org.autodroid.app.svc.ShellService
import rikka.shizuku.Shizuku

data class ShResult(val code: Int, val out: String) { val ok get() = code == 0 }

/** Comandi shell: normali (uid dell'app) oppure privilegiati tramite root o Shizuku. */
object Shell {
    @Volatile private var svc: IShell? = null
    private var binding: CompletableDeferred<IShell>? = null
    private val conn = object : ServiceConnection {
        override fun onServiceConnected(n: ComponentName?, b: IBinder?) { IShell.Stub.asInterface(b)?.let { svc = it; binding?.complete(it) } }
        override fun onServiceDisconnected(n: ComponentName?) { svc = null; binding = null }
    }

    /** Apici singoli: rende un argomento innocuo per la shell. Obbligatorio per ogni valore dell'utente. */
    fun q(s: String) = "'" + s.replace("'", "'\\''") + "'"

    fun shizukuRunning() = runCatching { Shizuku.pingBinder() }.getOrDefault(false)
    fun shizukuGranted() = shizukuRunning() && runCatching { Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED }.getOrDefault(false)
    fun requestShizuku() { if (shizukuRunning()) runCatching { Shizuku.requestPermission(1) } }
    val rootPresent by lazy { listOf("/system/bin/su", "/system/xbin/su", "/sbin/su", "/debug_ramdisk/su").any { File(it).exists() } || System.getenv("PATH").orEmpty().split(":").any { File(it, "su").exists() } }
    val useRoot get() = rootPresent && Store.setting("root") == "true"
    fun privileged() = useRoot || shizukuGranted()

    suspend fun plain(cmd: String, timeoutSec: Int = 30): ShResult = withContext(Dispatchers.IO) { runProcess(listOf("sh", "-c", cmd), timeoutSec) }

    /** Lancia ActionError se nessun accesso privilegiato è disponibile. */
    suspend fun priv(cmd: String, timeoutSec: Int = 30): ShResult = withContext(Dispatchers.IO) {
        if (useRoot) return@withContext runProcess(listOf("su", "-c", cmd), timeoutSec)
        if (!shizukuGranted()) fail(tr("Serve Shizuku (attivo e autorizzato) oppure root", "Requires Shizuku (running and authorised) or root"))
        val s = svc?.takeIf { it.asBinder().pingBinder() } ?: withTimeoutOrNull(10_000) { bind() } ?: fail(tr("Shizuku non risponde", "Shizuku is not responding"))
        val r = s.exec(cmd, timeoutSec); ShResult(r.substringBefore('\n').toIntOrNull() ?: -1, r.substringAfter('\n', ""))
    }
    /** Come [priv] ma trasforma un codice di uscita diverso da 0 in errore dell'azione. */
    suspend fun must(cmd: String): String = priv(cmd).let { if (it.ok) it.out else fail(it.out.trim().take(300).ifEmpty { "exit ${it.code}" }) }

    private suspend fun bind(): IShell {
        val d = synchronized(this) { binding ?: CompletableDeferred<IShell>().also { binding = it
            Shizuku.bindUserService(Shizuku.UserServiceArgs(ComponentName(BuildConfig.APPLICATION_ID, ShellService::class.java.name)).daemon(false).processNameSuffix("shell").version(BuildConfig.VERSION_CODE), conn) } }
        return try { d.await() } catch (e: CancellationException) { synchronized(this) { if (binding === d) binding = null }; throw e }
    }

    fun runProcess(cmd: List<String>, timeoutSec: Int, max: Int = 500_000): ShResult {
        val p = ProcessBuilder(cmd).redirectErrorStream(true).start(); p.outputStream.close()
        val sb = StringBuilder()
        val t = Thread { runCatching { p.inputStream.bufferedReader().use { r -> val buf = CharArray(8192); while (true) { val n = r.read(buf); if (n < 0) break; if (sb.length < max) sb.append(buf, 0, n) } } } }.apply { start() }
        if (!p.waitFor(timeoutSec.toLong(), TimeUnit.SECONDS)) { p.destroyForcibly(); return ShResult(124, "$sb\n[timeout]") }
        t.join(1000); return ShResult(p.exitValue(), sb.toString().trimEnd('\n'))
    }
}
