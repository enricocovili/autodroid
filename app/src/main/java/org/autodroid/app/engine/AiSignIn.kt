package org.autodroid.app.engine

import android.content.Context
import android.content.Intent
import android.net.Uri
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import org.autodroid.app.core.*
import org.autodroid.app.svc.MainService

/** [step]: wait = si aspetta il browser, busy = si completa l'accesso, ok, error. */
class SignIn(val provider: String, val step: String, val msg: String = "")

/**
 * Accesso con il browser di sistema. Il ritorno arriva a un piccolo server raggiungibile solo dal telefono.
 * Nel frattempo [MainService] tiene vivo il processo; se viene chiuso lo stesso, [resume] riapre lo stesso indirizzo.
 */
object AiSignIn {
    val state = MutableStateFlow<SignIn?>(null)
    private const val PENDING = "ai_login_secret"; private const val HOST = "ai_chatgpt_host"
    private val login = AiLogin { Kit.io { HttpClient.send(it) } }
    private var server: HttpServer? = null; private var timer: Job? = null
    @Volatile var waiting = false; private set
    /** Cambia a ogni accesso iniziato o chiuso. */
    @Volatile private var turn = 0

    fun session() = ChatGptSession.read(Store.setting(AiProviders.CHATGPT))
    private fun save(s: ChatGptSession) { Store.setSetting(AiProviders.CHATGPT, s.json()); Store.synced() }
    suspend fun token(): String = login.access(::session, ::save, System::currentTimeMillis)
    suspend fun signOut(): Boolean { cancel(); return login.signOut(::session, ::save) }

    private fun pending(): LoginPending? = Store.setting(PENDING).takeIf { it.isNotEmpty() }?.let { s -> runCatching { AppJson.decodeFromString(LoginPending.serializer(), s) }.getOrNull() }?.takeIf { it.live(System.currentTimeMillis()) }

    /** [other]: nuova registrazione per un altro account. [ask]: richiede il permesso negato la volta prima. */
    @Synchronized fun start(c: Context, provider: String, other: Boolean = false, ask: Boolean = false) {
        close(); val s = if (other) ChatGptSession() else session()
        try {
            listen(0); val p = AiLogin.start(provider, server!!.port, System.currentTimeMillis(), s)
            Store.setSetting(PENDING, AppJson.encodeToString(LoginPending.serializer(), p)); Store.synced()
            if (Store.setting(HOST).isEmpty()) Store.setSetting(HOST, "urn:uuid:${UUID.randomUUID()}")
            begin(p); MainService.ensure(c)
            c.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(login.url(p, Store.setting(HOST), ask))).addCategory(Intent.CATEGORY_BROWSABLE).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (e: IOException) { end(SignIn(provider, "error", tr("Accesso non riuscito", "Sign-in failed") + ": ${e.message}"))
        } catch (e: android.content.ActivityNotFoundException) { end(SignIn(provider, "error", tr("Nessun browser installato", "No browser installed"))) }
    }
    /** All'avvio dell'app: se un accesso era in corso si torna ad aspettarlo. */
    @Synchronized fun resume() {
        val p = pending() ?: return clear()
        try { listen(p.port) } catch (e: IOException) { /* Porta occupata: resta la possibilità di incollare l'indirizzo. */ }
        begin(p); MainService.ensure(Kit.ctx)
    }
    fun cancel() { if (waiting) end(null) }

    private fun begin(p: LoginPending) {
        waiting = true; state.value = SignIn(p.provider, "wait")
        timer = Engine.bg.launch { delay(p.at + LoginPending.MAX + 1000 - System.currentTimeMillis()); if (pending() == null) end(SignIn(p.provider, "error", tr("Tempo scaduto: ripeti l'accesso", "Time expired: sign in again"))) }
    }
    private fun listen(port: Int) {
        server = HttpServer(port, { "" }, maxConn = 8, readMs = 5_000, local = true) { r ->
            if (r.path != AiLogin.PATH || r.method != "GET") HttpRes(404, "Not found\n")
            else if (receive(r.query.toMap())) page(tr("Risposta ricevuta", "Reply received"), tr("Torna ad AutoDroid per vedere se l'accesso è riuscito. Puoi chiudere questa pagina.", "Go back to AutoDroid to see whether the sign-in worked. You can close this page."))
            else page(tr("Accesso non completato", "Sign-in not completed"), tr("Torna ad AutoDroid e ripeti l'accesso.", "Go back to AutoDroid and sign in again."), 400)
        }
    }
    private fun page(t: String, s: String, code: Int = 200) = HttpRes(code, "<!doctype html><meta charset=utf-8><meta name=viewport content='width=device-width'><meta name=referrer content=no-referrer><title>AutoDroid</title><body style='font:1.1em sans-serif;margin:3em 1.5em;color-scheme:light dark'><h1>$t</h1><p>$s", "text/html; charset=utf-8")

    /** Indirizzo copiato a mano. Falso se non è quello giusto. */
    fun paste(s: String): Boolean = AiLogin.pasted(s)?.let(::receive) == true

    /** Una risposta estranea si ignora: un'altra app non deve poter interrompere l'accesso. Quella giusta vale una volta sola. */
    @Synchronized private fun receive(q: Map<String, String>): Boolean {
        val p = pending() ?: return false; if (!login.mine(p, q)) return false
        clear(); timer?.cancel(); val mine = turn; state.value = SignIn(p.provider, "busy")
        Engine.bg.launch {
            // Finché non c'è un accesso completo si tocca solo la registrazione di ChatGPT: le altre chiavi e il servizio scelto restano come sono.
            val res = try {
                val r = net { login.finish(p, q, System.currentTimeMillis()) { client -> if (!session().signed) save(ChatGptSession(client)) } }
                Store.setSettings(AiLogin.settings(p, r, Store.setting("ai_provider"))); Store.synced()
                if (r.session?.usable == false) SignIn(p.provider, "error", tr("Non hai permesso ad AutoDroid di usare il piano ChatGPT", "You did not allow AutoDroid to use your ChatGPT plan"))
                else SignIn(p.provider, "ok")
            } catch (e: CancellationException) { throw e } catch (e: Exception) { SignIn(p.provider, "error", e.message ?: e.toString()) }
            // Nel frattempo l'utente può averne iniziato un altro, che non va chiuso.
            if (turn == mine) end(res)
        }
        return true
    }
    private fun clear() { if (Store.setting(PENDING).isNotEmpty()) Store.setSetting(PENDING, "") }
    @Synchronized private fun close() { turn++; timer?.cancel(); waiting = false; clear(); server?.let { s -> server = null; Engine.bg.launch { delay(1500); s.close() } } }
    private fun end(s: SignIn?) { close(); state.value = s; MainService.ensure(Kit.ctx) }
}
