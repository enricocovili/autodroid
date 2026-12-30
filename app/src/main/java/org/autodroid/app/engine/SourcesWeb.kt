package org.autodroid.app.engine

import android.net.ConnectivityManager
import android.net.Network
import java.net.BindException
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.*
import org.autodroid.app.core.*

private val pending = HttpPending()

fun newHttpToken(): String = ByteArray(18).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }
fun httpPort() = Store.setting("http_port").trim().toIntOrNull()?.takeIf { it in 1024..65535 } ?: 8765

fun httpSource() = Source("Server HTTP", "webhook", "webhook_response", key = { l -> if (l.isEmpty() || Store.setting("http_on") != "true") null else httpPort() }) {
    if (Store.setting("http_token").isBlank()) Store.setSetting("http_token", newHttpToken())
    Bridge.httpRespond = { id, code, type, body -> pending.respond(id, HttpRes(code, body, type)) }
    val server = try { HttpServer(httpPort(), { Store.setting("http_token") }, onError = ::error) { r -> webhook(this, r) } }
        catch (e: BindException) { fail(tr("porta ${httpPort()} già in uso", "port ${httpPort()} already in use")) }
    onStop { server.close() }
}

private fun webhook(l: Live, r: HttpReq): HttpRes {
    Sources.briefWake(l.c)
    val here = l.acts.filter { it.a["path"].trim('/', ' ') == r.path }
    if (here.isEmpty()) return HttpRes(404, "Nessun trigger per questo percorso\n")
    val ok = here.filter { it.a.raw("method").let { m -> m == "any" || m == r.method } }
    if (ok.isEmpty()) return HttpRes(405, "Metodo non previsto dal trigger\n")
    val vars = Http.vars(r); val (reply, plain) = ok.partition { it.n.type == "webhook_response" }
    plain.forEach { l.fire(it, vars) }
    val first = reply.firstOrNull() ?: return HttpRes(200, "ok\n")
    val id = newHttpToken().take(16)
    return pending.await(id, 30_000) { l.fire(first, vars + ("http_request_id" to id)) }
}

internal fun Live.onNetwork(f: () -> Unit) {
    val cm = c.getSystemService(ConnectivityManager::class.java)
    val cb = object : ConnectivityManager.NetworkCallback() { override fun onAvailable(n: Network) = f() }
    cm.registerDefaultNetworkCallback(cb); onStop { cm.unregisterNetworkCallback(cb) }
}

// ---- MQTT ----

private val lastPayload = ConcurrentHashMap<String, String>()
@Volatile private var mqtt: MqttClient? = null

private fun mqttCfg(): MqttCfg? {
    val h = Store.setting("mqtt_host").trim(); if (h.isEmpty()) return null; val tls = Store.setting("mqtt_tls") == "true"
    return MqttCfg(h, Store.setting("mqtt_port").trim().toIntOrNull()?.takeIf { it in 1..65535 } ?: if (tls) 8883 else 1883, tls, Store.setting("mqtt_user"), Store.setting("mqtt_pass"))
}
/** Topic richiesti dai trigger e dai vincoli "ultimo valore MQTT" delle macro attive. */
private fun mqttTopics(l: List<Act>): Set<String> {
    val values = if (!Engine.active) emptyList() else Store.macros.value.filter { it.enabled }.flatMap { m -> m.allNodes().filter { it.enabled && it.type == "mqtt_value" }.map { Magic.resolve(it.p["topic"].orEmpty(), Scope(m)).trim() } }
    return (l.map { it.a["topic"].trim() } + values).filter { it.isNotEmpty() }.toSet()
}

fun bridgeMqtt() {
    Bridge.mqttPublish = { topic, payload, qos, retain ->
        val cfg = mqttCfg() ?: fail(tr("Broker MQTT non configurato", "MQTT broker not configured")); val c = mqtt
        try { if (c?.connected == true) c.publish(topic, payload, qos, retain) else MqttClient.publishOnce(cfg, topic, payload, qos, retain) }
        catch (e: java.io.IOException) { fail("MQTT: ${e.message ?: e.javaClass.simpleName}") }
    }
    Bridge.mqttLast = { t -> lastPayload[t] ?: lastPayload.entries.firstOrNull { MqttCodec.matches(t, it.key) }?.value }
}

fun mqttSource() = Source("MQTT", "mqtt", key = { l -> mqttTopics(l).let { t -> if (t.isEmpty()) null else mqttCfg()?.let { it to t } } }) {
    val cfg = mqttCfg()!!; val (good, bad) = mqttTopics(acts).partition(MqttCodec::validFilter)
    bad.forEach { Store.log("E", "", "MQTT: ${tr("topic non valido", "invalid topic")}: $it") }
    if (good.isEmpty()) return@Source
    val client = MqttClient(cfg, good, log = { Store.log("I", "", "MQTT: $it") }) { m ->
        Sources.briefWake(c); if (lastPayload.size > 2000) lastPayload.clear()
        lastPayload[m.topic] = m.text.take(100_000)
        emitIf("mqtt", "mqtt_topic" to m.topic, "mqtt_payload" to m.text, "mqtt_retained" to m.retain)
    }
    mqtt = client; onStop { if (mqtt === client) mqtt = null; client.close() }
    onNetwork { client.kick() }; scope.launch { client.run() }
}

// ---- ntfy ----

private fun topicOf(x: Act) = NtfyTopic(x.a["server"].trim().trimEnd('/').ifEmpty { "https://ntfy.sh" }, x.a["topic"].trim(), x.a["token"].trim())

fun ntfySource() = Source("ntfy", "ntfy", key = { l -> if (l.isEmpty()) null else l.map(::topicOf).toSet() }) {
    val clients = acts.map(::topicOf).distinct().mapNotNull { t ->
        if (!t.valid) { Store.log("E", "", "ntfy: ${tr("topic o server non valido", "invalid topic or server")}: $t"); null }
        else NtfyClient(t, { Store.log("I", "", "ntfy: $it") }) { m -> Sources.briefWake(c); acts.filter { topicOf(it) == t }.forEach { fire(it, m) } }
    }
    clients.forEach { k -> onStop { k.close() }; scope.launch { k.run() } }
    onNetwork { clients.forEach { it.kick() } }
}
