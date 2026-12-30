package org.autodroid.app.engine

import android.content.Intent
import java.lang.ref.WeakReference
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.*
import org.autodroid.app.core.*
import org.autodroid.app.engine.Kit.ctx
import org.autodroid.app.ui.dialog.DialogActivity

/** Collega le azioni con [DialogActivity]: l'activity non è esportata e completa la richiesta in attesa. */
internal object Dialogs {
    /** [kind]: message, input, choice, voice, clip. */
    class Spec(val kind: String, val title: String = "", val text: String = "", val buttons: List<String> = emptyList(), val options: List<String> = emptyList(), val multi: Boolean = false, val input: String = "text", val initial: String = "")
    class Result(val index: Int = -1, val text: String = "", val picked: List<Int> = emptyList(), val error: String? = null)
    class Request(val spec: Spec) { val started = CompletableDeferred<Unit>(); val result = CompletableDeferred<Result?>(); @Volatile var activity: WeakReference<DialogActivity>? = null }

    private val pending = ConcurrentHashMap<String, Request>()
    fun get(id: String?): Request? = id?.let { pending[it] }

    /** null = annullato o tempo scaduto. */
    suspend fun ask(a: Args, s: Spec): Result? = ask(s, (a.num("timeout") * 1000).toLong())
    suspend fun ask(s: Spec, timeoutMs: Long): Result? {
        val id = UUID.randomUUID().toString(); val r = Request(s); pending[id] = r
        try {
            Kit.ui { Kit.launch(Intent(ctx, DialogActivity::class.java).putExtra("id", id).addFlags(Intent.FLAG_ACTIVITY_MULTIPLE_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)) }
            withTimeoutOrNull(10_000) { r.started.await() } ?: fail(tr("Android ha impedito di mostrare la finestra: controlla il permesso «Mostra sopra altre app»", "Android blocked the dialog: check “Display over other apps”"))
            val out = if (timeoutMs > 0) withTimeoutOrNull(timeoutMs) { r.result.await() } else r.result.await()
            out?.error?.let { fail(it) }
            return out
        } finally { pending.remove(id); withContext(NonCancellable + Dispatchers.Main) { r.activity?.get()?.close() } }
    }
}
