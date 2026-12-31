package org.autodroid.app.engine

import java.io.IOException
import java.math.BigInteger
import java.net.URLEncoder
import java.security.*
import java.security.spec.RSAPublicKeySpec
import java.util.Base64
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.*
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*
import org.autodroid.app.core.*

// Nessun import Android: provato in JVM contro un server finto.

/** Accesso iniziato: si salva su disco, così un'app chiusa mentre il browser è aperto può riprenderlo. */
@Serializable data class LoginPending(val provider: String, val state: String, val verifier: String, val nonce: String, val port: Int, val at: Long, /** ChatGPT: registrazione già ottenuta, vuota la prima volta. */ val client: String = "", val sub: String = "") {
    fun live(now: Long) = now - at in 0 until MAX
    companion object { /** OpenRouter dà al codice 10 minuti; il resto è il tempo per accedere. */ const val MAX = 15 * 60_000L }
}

/** Accesso a ChatGPT. Dopo l'uscita restano [client] e l'account: OpenAI chiede di riusare la stessa registrazione. */
@Serializable data class ChatGptSession(val client: String = "", val sub: String = "", val email: String = "", val access: String = "", val refresh: String = "", val scope: String = "", val until: Long = 0) {
    val signed get() = refresh.isNotEmpty()
    /** Si può accedere senza permettere l'uso del piano: allora non serve a nulla. */
    val usable get() = signed && AiLogin.PLAN in scope.split(" ")
    fun json() = AppJson.encodeToString(serializer(), this)
    fun out() = copy(access = "", refresh = "", scope = "", until = 0)
    companion object { fun read(s: String) = runCatching { AppJson.decodeFromString(serializer(), s) }.getOrDefault(ChatGptSession()) }
}

/** Risultato di un accesso: una chiave (OpenRouter) oppure una sessione (ChatGPT). */
class LoginResult(val key: String = "", val session: ChatGptSession? = null)

/**
 * Accesso con il browser al posto di una chiave incollata: OAuth con PKCE S256, solo dove il servizio lo offre alle app come questa.
 * - OpenRouter: openrouter.ai/docs/guides/overview/auth/oauth
 * - ChatGPT, app open source: developers.openai.com/siwc/token-sharing-open-source
 * Anthropic non permette alle altre app di offrire l'accesso con l'account Claude.
 */
class AiLogin(private val openrouter: String = "https://openrouter.ai", private val openai: String = ISSUER, private val io: suspend (HttpCall) -> HttpReply) {

    /** Pagina da aprire nel browser. [host] identifica questa installazione, senza dati personali; [ask] fa ripetere la richiesta di permesso. */
    fun url(p: LoginPending, host: String, ask: Boolean = false): String {
        val pkce = listOf("code_challenge" to challenge(p.verifier), "code_challenge_method" to "S256", "state" to p.state)
        if (p.provider == "openrouter") return "$openrouter/auth?" + form(listOf("callback_url" to redirect(p), "key_label" to "AutoDroid") + pkce)
        return "$openai/api/accounts/authorize?" + form((if (p.client.isEmpty()) listOf("client_id" to NEW_CLIENT, "agent_name_hint" to "AutoDroid") else listOf("client_id" to p.client)) +
            listOf("ext_agent_host_id" to host, "response_type" to "code", "redirect_uri" to redirect(p), "scope" to SCOPES, "resource" to RESOURCE, "nonce" to p.nonce) + pkce + if (ask) listOf("prompt" to "consent") else emptyList())
    }

    /** Vero se la risposta appartiene a questo accesso: chiunque sul telefono può chiamare il nostro indirizzo. */
    fun mine(p: LoginPending, q: Map<String, String>) = secretEquals(p.state, q["state"].orEmpty())
    /** Il codice, e per ChatGPT la registrazione da usare. */
    private fun check(p: LoginPending, q: Map<String, String>): Pair<String, String> {
        if (!mine(p, q)) throw AiError(tr("Questa risposta non appartiene all'accesso in corso", "This reply does not belong to the current sign-in"))
        q["error"]?.let { throw AiError(if (it == "access_denied") tr("Accesso annullato", "Sign-in cancelled") else tr("Accesso non riuscito", "Sign-in failed") + ": ${it.take(60)}") }
        val code = q["code"].orEmpty().ifEmpty { throw AiError(tr("Accesso non riuscito: manca il codice", "Sign-in failed: the code is missing")) }
        if (p.provider == "openrouter") return code to ""
        if (q["iss"].let { it != null && it != ISSUER }) throw AiError(tr("La risposta non arriva da OpenAI", "The reply does not come from OpenAI"))
        val given = q["client_id"].orEmpty()
        if (given == NEW_CLIENT || p.client.isEmpty() && given.isEmpty() || p.client.isNotEmpty() && given.isNotEmpty() && given != p.client) throw AiError(tr("Registrazione non completata da OpenAI: riprova", "OpenAI did not complete the registration: try again"))
        return code to given.ifEmpty { p.client }
    }

    /** [registered] riceve subito la nuova registrazione: se il resto fallisce si riusa invece di crearne un'altra. */
    suspend fun finish(p: LoginPending, q: Map<String, String>, now: Long, registered: (String) -> Unit = {}): LoginResult {
        val (code, client) = check(p, q)
        if (p.provider == "openrouter") {
            val r = io(HttpCall("$openrouter/api/v1/auth/keys", "POST", JSON, buildJsonObject { put("code", code); put("code_verifier", p.verifier); put("code_challenge_method", "S256") }.toString().toByteArray(), follow = false))
            return LoginResult(key = jsonObject(r.body).str("key").takeIf { r.code in 200..299 && it.isNotEmpty() } ?: throw refused(r))
        }
        if (p.client.isEmpty()) registered(client)
        val r = token(listOf("grant_type" to "authorization_code", "client_id" to client, "code" to code, "code_verifier" to p.verifier, "redirect_uri" to redirect(p), "resource" to RESOURCE))
        val o = jsonObject(r.body)?.takeIf { r.code in 200..299 } ?: throw refused(r)
        val id = verify(o.str("id_token"), client, p.nonce, now)
        if (p.sub.isNotEmpty() && p.sub != id.str("sub")) throw AiError(tr("Hai scelto un altro account ChatGPT. Per cambiarlo usa «Usa un altro account».", "You chose a different ChatGPT account. To change it, use “Use another account”."))
        return LoginResult(session = session(ChatGptSession(client, id.str("sub"), id.str("email")), o, now) ?: throw refused(r))
    }

    private fun session(s: ChatGptSession, o: JsonObject, now: Long): ChatGptSession? {
        val a = o.str("access_token"); val r = o.str("refresh_token").ifEmpty { s.refresh }; if (a.isEmpty()) return null
        return s.copy(access = a, refresh = r, scope = if ("scope" in o) o.str("scope") else s.scope, until = now + (o.int("expires_in").takeIf { it > 0 } ?: 3600) * 1000L)
    }

    private val lock = Mutex()
    /** Accesso valido per la prossima richiesta. Il rinnovo cambia anche [ChatGptSession.refresh]: uno alla volta, e salvato anche se la macro viene interrotta. */
    suspend fun access(load: () -> ChatGptSession, save: (ChatGptSession) -> Unit, now: () -> Long): String = lock.withLock {
        val s = load(); if (!s.usable) throw AiError(tr("Accedi con ChatGPT in Impostazioni → Intelligenza artificiale", "Sign in with ChatGPT in Settings → Artificial intelligence"))
        val left = s.until - now(); if (left in 5 * 60_000..24 * 3600_000L) return s.access
        withContext(NonCancellable) {
            val r = try { token(listOf("grant_type" to "refresh_token", "client_id" to s.client, "refresh_token" to s.refresh, "resource" to RESOURCE)) } catch (e: IOException) { if (left > 0) return@withContext s.access; throw e }
            val n = if (r.code in 200..299) jsonObject(r.body)?.let { session(s, it, now()) } else null
            if (n != null) { save(n); return@withContext n.access }
            val o = jsonObject(r.body); val why = o.obj("error").str("code").ifEmpty { o.str("error") }
            if (why in ENDED) { save(s.out()); throw AiError(tr("L'accesso a ChatGPT è scaduto: accedi di nuovo in Impostazioni → Intelligenza artificiale", "The ChatGPT sign-in has expired: sign in again in Settings → Artificial intelligence")) }
            // Un guasto passeggero non deve far perdere l'accesso.
            if (left > 0) s.access else throw refused(r)
        }
    }
    /** Falso se OpenAI non ha confermato la chiusura. L'accesso sul telefono si cancella comunque. */
    suspend fun signOut(load: () -> ChatGptSession, save: (ChatGptSession) -> Unit): Boolean = lock.withLock {
        val s = load(); if (!s.signed) return true
        val ok = try { io(post("/api/accounts/oauth/revoke", listOf("token" to s.refresh, "token_type_hint" to "refresh_token", "client_id" to s.client))).code == 200 } catch (e: IOException) { false }
        save(s.out()); ok
    }

    private fun post(path: String, f: List<Pair<String, String>>) = HttpCall(openai + path, "POST", listOf("content-type" to "application/x-www-form-urlencoded", "accept" to "application/json"), form(f).toByteArray(), follow = false)
    private suspend fun token(f: List<Pair<String, String>>) = io(post("/api/accounts/oauth/token", f))
    /** Il corpo della risposta non si riporta per intero: potrebbe contenere credenziali. */
    private fun refused(r: HttpReply): AiError {
        val o = jsonObject(r.body); val why = o.obj("error").let { it.str("message").ifEmpty { it.str("code") } }.ifEmpty { o.str("error_description") }.ifEmpty { o.str("error") }
        return AiError(tr("Accesso non riuscito", "Sign-in failed") + " (${why.ifEmpty { "HTTP ${r.code}" }.take(200)})")
    }

    /** Controlla firma, provenienza, destinatario, scadenza e nonce del documento d'identità. */
    private suspend fun verify(jwt: String, client: String, nonce: String, now: Long): JsonObject {
        val bad = AiError(tr("Accesso non riuscito: l'identità ricevuta da OpenAI non è valida", "Sign-in failed: the identity received from OpenAI is not valid"))
        val p = jwt.split("."); if (p.size != 3) throw bad
        fun part(i: Int) = runCatching { jsonObject(String(Base64.getUrlDecoder().decode(p[i]))) }.getOrNull() ?: throw bad
        val head = part(0); val c = part(1); if (head.str("alg") != "RS256") throw bad
        // Le chiavi si prendono solo dall'indirizzo noto, mai da uno indicato nel documento.
        val r = io(HttpCall("$openai/.well-known/jwks.json", follow = false)); if (r.code !in 200..299) throw refused(r)
        val k = jsonObject(r.body).arr("keys").filterIsInstance<JsonObject>().singleOrNull { it.str("kid") == head.str("kid") && it.str("kty") == "RSA" } ?: throw bad
        val ok = runCatching {
            fun n(s: String) = BigInteger(1, Base64.getUrlDecoder().decode(k.str(s)))
            Signature.getInstance("SHA256withRSA").run { initVerify(KeyFactory.getInstance("RSA").generatePublic(RSAPublicKeySpec(n("n"), n("e")))); update("${p[0]}.${p[1]}".toByteArray()); verify(Base64.getUrlDecoder().decode(p[2])) }
        }.getOrDefault(false)
        val aud = c["aud"].let { a -> (a as? JsonArray ?: listOfNotNull(a)).mapNotNull { (it as? JsonPrimitive)?.contentOrNull } }
        val exp = (c["exp"] as? JsonPrimitive)?.longOrNull ?: 0
        // Cinque minuti di tolleranza per gli orologi non precisi.
        if (!ok || c.str("iss") != ISSUER || client !in aud || exp * 1000 < now - 300_000 || !secretEquals(nonce, c.str("nonce")) || c.str("sub").isEmpty()) throw bad
        return c
    }

    companion object {
        const val ISSUER = "https://auth.openai.com"; const val PLAN = "chatgpt.tokens.use.direct"; const val PATH = "auth/callback"
        private const val RESOURCE = "https://api.openai.com/v1"; private const val NEW_CLIENT = "dynamic_agent_client"
        private const val SCOPES = "openid profile email offline_access resource.invoke $PLAN"
        private val ENDED = setOf("invalid_grant", "invalid_refresh_token", "token_expired", "refresh_token_expired", "refresh_token_invalidated", "refresh_token_reused")
        private val JSON = listOf("content-type" to "application/json")
        private fun random() = ByteArray(32).also { SecureRandom().nextBytes(it) }.let(::b64)
        private fun b64(b: ByteArray): String = Base64.getUrlEncoder().withoutPadding().encodeToString(b)
        fun challenge(verifier: String) = b64(MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray()))
        private fun form(l: List<Pair<String, String>>) = l.joinToString("&") { (k, v) -> "$k=" + URLEncoder.encode(v, "UTF-8") }

        fun start(provider: String, port: Int, now: Long, s: ChatGptSession = ChatGptSession()) = LoginPending(provider, random(), random(), random(), port, now, if (provider == "chatgpt") s.client else "", if (provider == "chatgpt") s.sub else "")
        /** Impostazioni da scrivere dopo un accesso riuscito. Il servizio già scelto resta: si passa al nuovo solo salvando dalle impostazioni. */
        fun settings(p: LoginPending, r: LoginResult, current: String): Map<String, String> =
            (r.session?.let { mapOf(AiProviders.CHATGPT to it.json()) } ?: mapOf(AiProviders.of(p.provider)!!.keyName to r.key)) + if (current.isEmpty() && r.session?.usable != false) mapOf("ai_provider" to p.provider) else emptyMap()
        /** OpenRouter documenta «localhost», OpenAI solo «127.0.0.1». */
        fun redirect(p: LoginPending) = "http://${if (p.provider == "openrouter") "localhost" else "127.0.0.1"}:${p.port}/$PATH"
        /** Dall'indirizzo copiato nel browser, se la pagina non si è aperta. */
        fun pasted(s: String): Map<String, String>? = s.trim().takeIf { '?' in it }?.let { runCatching { Http.form(it.substringAfter('?').substringBefore('#')).toMap() }.getOrNull() }?.takeIf { "state" in it }
    }
}
