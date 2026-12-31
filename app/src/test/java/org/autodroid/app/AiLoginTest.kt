package org.autodroid.app

import java.io.IOException
import java.math.BigInteger
import java.net.*
import java.security.*
import java.security.interfaces.RSAPublicKey
import java.util.Base64
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import org.autodroid.app.core.*
import org.autodroid.app.engine.*
import org.junit.*
import org.junit.Assert.*

/** Accesso con il browser, contro un servizio finto. */
class AiLoginTest {
    private val now = 1_800_000_000_000L; private val rsa = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair(); private val other = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
    private fun b64(b: ByteArray) = Base64.getUrlEncoder().withoutPadding().encodeToString(b)
    private fun jwks() = (rsa.public as RSAPublicKey).let { k -> """{"keys":[{"kty":"RSA","kid":"k1","alg":"RS256","n":"${b64(k.modulus.toByteArray())}","e":"${b64(k.publicExponent.toByteArray())}"}]}""" }
    private fun jwt(p: LoginPending, iss: String = AiLogin.ISSUER, aud: String = "oaiapp_1", nonce: String = p.nonce, exp: Long = now / 1000 + 3600, sub: String = "u1", alg: String = "RS256", key: PrivateKey = rsa.private): String {
        val h = b64("""{"alg":"$alg","kid":"k1"}""".toByteArray()) + "." + b64("""{"iss":"$iss","aud":"$aud","nonce":"$nonce","exp":$exp,"sub":"$sub","email":"a@b.c"}""".toByteArray())
        return h + "." + b64(Signature.getInstance("SHA256withRSA").run { initSign(key); update(h.toByteArray()); sign() })
    }
    private val calls = ArrayList<HttpCall>(); private var answer: (HttpCall) -> HttpReply = { error("inattesa") }
    private val login = AiLogin { calls += it; answer(it) }
    private fun re(body: String, code: Int = 200) = HttpReply(code, emptyMap(), body, 0, "")
    private fun HttpCall.form() = Http.form(body!!.decodeToString()).toMap(); private fun query(u: String) = Http.form(u.substringAfter('?')).toMap()
    private fun fails(f: suspend () -> Unit): String = runBlocking { try { f() } catch (e: AiError) { return@runBlocking e.message!! }; throw AssertionError("nessun errore") }
    private fun tokens(id: String, scope: String = "openid ${AiLogin.PLAN}") = """{"access_token":"at","refresh_token":"rt","id_token":"$id","scope":"$scope","expires_in":3600}"""
    private fun service(p: LoginPending, id: String = jwt(p), scope: String = "openid ${AiLogin.PLAN}") { answer = { if (it.url.endsWith("jwks.json")) re(jwks()) else re(tokens(id, scope)) } }
    private val session = ChatGptSession("oaiapp_1", "u1", "a@b.c", "at", "rt", "openid ${AiLogin.PLAN}", now + 3600_000)

    @Test fun pkceMatchesTheStandard() = assertEquals("E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM", AiLogin.challenge("dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk"))
    @Test fun everyLoginIsDifferentAndExpires() {
        val a = AiLogin.start("openrouter", 1, now); val b = AiLogin.start("openrouter", 1, now); assertEquals(6, setOf(a.state, a.verifier, a.nonce, b.state, b.verifier, b.nonce).size); assertTrue(a.verifier.length in 43..128)
        assertTrue(a.live(now + 60_000)); assertFalse(a.live(now + LoginPending.MAX)); assertFalse("orologio spostato indietro", a.live(now - 1))
        assertEquals("sopravvive alla chiusura dell'app", a, AppJson.decodeFromString(LoginPending.serializer(), AppJson.encodeToString(LoginPending.serializer(), a)))
    }

    @Test fun openRouterPageAndExchange() = runBlocking {
        val p = AiLogin.start("openrouter", 4567, now); val u = login.url(p, "urn:uuid:x"); val q = query(u); assertTrue(u.startsWith("https://openrouter.ai/auth?"))
        assertEquals(mapOf("callback_url" to "http://localhost:4567/auth/callback", "key_label" to "AutoDroid", "code_challenge" to AiLogin.challenge(p.verifier), "code_challenge_method" to "S256", "state" to p.state), q); assertFalse(p.verifier in u)
        answer = { re("""{"key":"sk-or-1","user_id":"u"}""") }; val r = login.finish(p, mapOf("code" to "c", "state" to p.state), now); assertEquals("sk-or-1", r.key)
        val c = calls.single(); assertEquals("https://openrouter.ai/api/v1/auth/keys", c.url); assertFalse(c.follow); assertEquals(mapOf("code" to "c", "code_verifier" to p.verifier, "code_challenge_method" to "S256"), Json.parseToJsonElement(c.body!!.decodeToString()).jsonObject.mapValues { it.value.jsonPrimitive.content })
        assertEquals(mapOf("ai_api_key_openrouter" to "sk-or-1", "ai_provider" to "openrouter"), AiLogin.settings(p, r, "")); assertEquals("il servizio già scelto resta", setOf("ai_api_key_openrouter"), AiLogin.settings(p, r, "claude").keys)
    }
    @Test fun foreignOrDeniedRepliesNeverReachTheService() {
        for (s in listOf("openrouter", "chatgpt")) { val p = AiLogin.start(s, 1, now)
            for (q in listOf(emptyMap(), mapOf("code" to "c"), mapOf("code" to "c", "state" to "altro"), mapOf("code" to "c", "state" to ""))) { assertFalse(login.mine(p, q)); fails { login.finish(p, q, now) } }
            assertEquals(tr("Accesso annullato", "Sign-in cancelled"), fails { login.finish(p, mapOf("error" to "access_denied", "state" to p.state), now) }); fails { login.finish(p, mapOf("state" to p.state), now) } }
        assertTrue(calls.isEmpty())
    }
    @Test fun refusedExchangeIsExplained() { val p = AiLogin.start("openrouter", 1, now); for (r in listOf(re("""{"error":{"message":"Invalid code"}}""", 403), re("{}"), re("<html>", 500))) { answer = { r }; assertTrue(fails { login.finish(p, mapOf("code" to "c", "state" to p.state), now) }.startsWith(tr("Accesso non riuscito", "Sign-in failed"))) } }

    @Test fun chatGptFirstSignInRegistersTheApp() = runBlocking {
        val p = AiLogin.start("chatgpt", 4567, now); val u = login.url(p, "urn:uuid:x"); val q = query(u); assertTrue(u.startsWith("https://auth.openai.com/api/accounts/authorize?"))
        assertEquals("dynamic_agent_client", q["client_id"]); assertEquals("AutoDroid", q["agent_name_hint"]); assertEquals("urn:uuid:x", q["ext_agent_host_id"]); assertEquals("http://127.0.0.1:4567/auth/callback", q["redirect_uri"]); assertEquals("S256", q["code_challenge_method"]); assertEquals(p.nonce, q["nonce"]); assertTrue(AiLogin.PLAN in q["scope"]!!); assertFalse(p.verifier in u)
        service(p); var reg = ""; val r = login.finish(p, mapOf("code" to "c", "state" to p.state, "client_id" to "oaiapp_1"), now) { reg = it }; assertEquals("oaiapp_1", reg); assertEquals(session, r.session); assertTrue(r.session!!.usable)
        val f = calls[0].form(); assertEquals("https://auth.openai.com/api/accounts/oauth/token", calls[0].url); assertEquals(listOf("authorization_code", "oaiapp_1", "c", p.verifier, "http://127.0.0.1:4567/auth/callback"), listOf("grant_type", "client_id", "code", "code_verifier", "redirect_uri").map { f[it] }); assertTrue(calls.none { it.follow })
        assertEquals(session, ChatGptSession.read(session.json())); assertEquals(setOf(AiProviders.CHATGPT, "ai_provider"), AiLogin.settings(p, r, "").keys)
    }
    @Test fun chatGptSecondSignInReusesTheRegistration() {
        val p = AiLogin.start("chatgpt", 1, now, session.out()); val q = query(login.url(p, "h", true)); assertEquals("oaiapp_1", q["client_id"]); assertNull(q["agent_name_hint"]); assertEquals("consent", q["prompt"])
        fails { login.finish(p, mapOf("code" to "c", "state" to p.state, "client_id" to "oaiapp_2"), now) }; assertTrue(calls.isEmpty())
        service(p, jwt(p, sub = "u2")); fails { login.finish(p, mapOf("code" to "c", "state" to p.state), now) }; service(p); runBlocking { login.finish(p, mapOf("code" to "c", "state" to p.state), now) { throw AssertionError("già registrata") } }
        val n = AiLogin.start("chatgpt", 1, now); for (id in listOf("", "dynamic_agent_client")) fails { login.finish(n, mapOf("code" to "c", "state" to n.state, "client_id" to id), now) }; fails { login.finish(n, mapOf("code" to "c", "state" to n.state, "client_id" to "x", "iss" to "https://evil"), now) }
    }
    @Test fun identityIsVerified() {
        val p = AiLogin.start("chatgpt", 1, now); val q = mapOf("code" to "c", "state" to p.state, "client_id" to "oaiapp_1")
        for (id in listOf(jwt(p, iss = "https://evil"), jwt(p, aud = "altra"), jwt(p, nonce = "n"), jwt(p, exp = now / 1000 - 3600), jwt(p, sub = ""), jwt(p, alg = "none"), jwt(p, key = other.private), jwt(p).substringBeforeLast('.') + ".", "x", "")) { service(p, id); fails { login.finish(p, q, now) } }
    }
    /** Chi non riesce ad accedere deve ritrovare tutto com'era: di un tentativo fallito resta al massimo la registrazione dell'app. */
    @Test fun failedChatGptSignInWritesNothingElse() {
        val before = mapOf("ai_provider" to "claude", "ai_api_key" to "sk", "ai_api_key_openai" to "k2", "ai_model" to "m"); val s = HashMap(before); val p = AiLogin.start("chatgpt", 1, now); val q = mapOf("code" to "c", "state" to p.state, "client_id" to "oaiapp_1")
        suspend fun go(q: Map<String, String>) { val r = login.finish(p, q, now) { s[AiProviders.CHATGPT] = ChatGptSession(it).json() }; s += AiLogin.settings(p, r, s["ai_provider"].orEmpty()) }
        answer = { re("""{"error":"invalid_grant"}""", 400) }; assertTrue("invalid_grant" in fails { go(q) }); service(p, "x"); fails { go(q) }; fails { go(q + ("error" to "server_error")) }; answer = { throw IOException("rete") }; runBlocking { try { go(q); fail() } catch (e: IOException) { } }
        assertEquals(before, s - AiProviders.CHATGPT); assertFalse(ChatGptSession.read(s[AiProviders.CHATGPT]!!).signed)
        // Senza il permesso di usare il piano l'accesso non serve: il servizio non si cambia nemmeno se non ce n'era uno.
        service(p, scope = "openid"); s.remove("ai_provider"); runBlocking { go(q) }; assertNull(s["ai_provider"]); assertFalse(ChatGptSession.read(s[AiProviders.CHATGPT]!!).usable)
    }

    private class Box(var s: ChatGptSession) { var saves = 0 }
    private suspend fun Box.get(l: AiLogin, t: Long) = l.access({ s }, { s = it; saves++ }, { t })
    @Test fun accessIsRenewedOnceAndSaved() = runBlocking {
        val b = Box(session); assertEquals("at", b.get(login, now)); assertTrue(calls.isEmpty())
        var n = 0; val slow = AiLogin { calls += it; delay(50); n++; re("""{"access_token":"at$n","refresh_token":"rt$n","expires_in":3600}""") }; val late = now + 3600_000
        assertEquals(List(5) { "at1" }, List(5) { async { b.get(slow, late) } }.awaitAll()); assertEquals(1, n); assertEquals(1, b.saves); assertEquals("rt1", b.s.refresh); assertTrue("il permesso resta", b.s.usable); assertEquals("rt", calls.single().form()["refresh_token"]); assertNull(calls.single().form()["scope"])
        val j = launch(start = CoroutineStart.UNDISPATCHED) { b.get(slow, late * 2) }; delay(10); j.cancel(); j.join(); assertEquals("una macro interrotta non perde il rinnovo", "rt2", b.s.refresh)
    }
    @Test fun onlyDefinitiveRefusalsEndTheSession() = runBlocking {
        val b = Box(session); val late = now + 7200_000; answer = { re("{}", 503) }; fails { b.get(login, late) }; answer = { throw IOException("rete") }; try { b.get(login, late); fail() } catch (e: IOException) { }; assertEquals(session, b.s)
        assertEquals("l'accesso vale ancora qualche minuto", "at", b.get(login, now + 3500_000)); answer = { re("""{"error":{"code":"refresh_token_reused"}}""", 401) }; fails { b.get(login, late) }; assertFalse(b.s.signed); assertEquals("la registrazione resta", "oaiapp_1", b.s.client)
        val k = calls.size; fails { b.get(login, late) }; assertEquals(k, calls.size)
    }
    @Test fun signOutRevokesAndForgets() = runBlocking {
        val b = Box(session); answer = { re("") }; assertTrue(login.signOut({ b.s }, { b.s = it })); val c = calls.single(); assertEquals("https://auth.openai.com/api/accounts/oauth/revoke", c.url); assertEquals("rt", c.form()["token"]); assertEquals(session.out(), b.s); assertFalse("rt" in b.s.json().substringAfter("refresh", ""))
        b.s = session; answer = { throw IOException() }; assertFalse(login.signOut({ b.s }, { b.s = it })); assertFalse(b.s.signed)
    }

    @Test fun pastedAddressIsRead() { assertEquals(mapOf("code" to "a b", "state" to "s"), AiLogin.pasted(" http://localhost:1/auth/callback?code=a%20b&state=s#x ")); for (s in listOf("", "ciao", "http://x/?code=1")) assertNull(s, AiLogin.pasted(s)) }
    /** Il ritorno del browser: solo dal telefono e senza token, perché lo sostituisce lo stato. */
    @Test fun callbackServerAnswersOnlyLocally() {
        fun get(host: String, port: Int) = (URL("http://$host:$port/auth/callback?code=c&state=s").openConnection() as HttpURLConnection).apply { connectTimeout = 1500 }.let { it.responseCode to it.inputStream.reader().readText() }
        org.autodroid.app.engine.HttpServer(0, { "" }, local = true) { r -> HttpRes(200, r.path + r.query.toMap()["state"]) }.use { s ->
            assertEquals(200 to "auth/callbacks", get("127.0.0.1", s.port))
            NetworkInterface.getNetworkInterfaces().toList().filter { it.isUp && !it.isLoopback }.flatMap { it.inetAddresses.toList() }.filterIsInstance<Inet4Address>().firstOrNull()?.let { a -> assertThrows(IOException::class.java) { get(a.hostAddress!!, s.port) } }
        }
    }
}
