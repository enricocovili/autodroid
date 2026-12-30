package org.autodroid.app.engine

/** Punti d'incontro tra servizi (lato trigger) e azioni. I servizi assegnano, le azioni chiamano. */
object Bridge {
    /** Risposta a una richiesta HTTP in attesa: id richiesta, stato, content-type, corpo. */
    @Volatile var httpRespond: (id: String, code: Int, type: String, body: String) -> Boolean = { _, _, _, _ -> false }
    @Volatile var mqttPublish: suspend (topic: String, payload: String, qos: Int, retain: Boolean) -> Unit = { _, _, _, _ -> fail("MQTT non configurato") }
    /** Ultimo payload ricevuto su un topic sottoscritto. */
    @Volatile var mqttLast: (topic: String) -> String? = { null }
    /** Pacchetto e activity in primo piano (da accessibilità o statistiche d'uso). */
    @Volatile var foreground: () -> Pair<String, String> = { "" to "" }
    @Volatile var torchOn: Boolean = false
}
