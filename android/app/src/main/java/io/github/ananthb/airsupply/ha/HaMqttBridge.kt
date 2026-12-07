package io.github.ananthb.airsupply.ha

import io.github.ananthb.airsupply.data.HaMqttConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.eclipse.paho.client.mqttv3.MqttClient
import org.eclipse.paho.client.mqttv3.MqttConnectOptions
import org.eclipse.paho.client.mqttv3.MqttMessage
import org.eclipse.paho.client.mqttv3.persist.MemoryPersistence
import org.json.JSONArray
import org.json.JSONObject

/**
 * Opt-in Home Assistant MQTT Discovery & state publisher.
 *
 * Uses the exact same topic layout and entity keys (`airsupply_<mac>_*`) as
 * the Home Assistant add-on so readings from the Android app merge seamlessly
 * into the same Home Assistant device.
 */
object HaMqttBridge {
    const val STATUS_TOPIC = "airsupply/status"
    private val NOT_SLUG = Regex("[^a-z0-9]+")

    fun nodeId(address: String): String =
        NOT_SLUG.replace(address.trim().lowercase(), "_").trim('_')

    fun stateTopic(address: String): String = "airsupply/${nodeId(address)}/state"
    fun attributesTopic(address: String): String = "airsupply/${nodeId(address)}/attributes"
    fun discoveryTopic(component: String, address: String, key: String): String =
        "homeassistant/$component/airsupply_${nodeId(address)}/$key/config"

    data class PublishPayload(
        val address: String,
        val machineName: String,
        val personName: String?,
        val firmware: String?,
        val therapyHours: Double?,
        val machineHours: Double?,
        val lastUsedIso: String?,
        val status: String?,
        val mode: String?,
        val respiratoryEvents: Int?,
        val averageLeak: Double?,
        val livePressure: Double?,
        val liveLeak: Double?,
        val connected: Boolean,
        val readAtIso: String,
    )

    fun buildStateJson(p: PublishPayload): JSONObject {
        val state = JSONObject()
        p.therapyHours?.let { state.put("therapy_hours", it) }
        p.machineHours?.let { state.put("machine_hours", it) }
        p.lastUsedIso?.let { state.put("last_used", it.replace("Z", "+00:00")) }
        p.status?.let {
            state.put("status", it)
            state.put("in_therapy", if (it.equals("therapy", ignoreCase = true)) "on" else "off")
        }
        p.mode?.let { state.put("mode", it) }
        p.respiratoryEvents?.let { state.put("respiratory_events", it) }
        p.averageLeak?.let { state.put("leak_average", it) }
        p.livePressure?.let { state.put("live_pressure", it) }
        p.liveLeak?.let { state.put("live_leak", it) }
        state.put("connected", if (p.connected) "on" else "off")
        state.put("last_read", p.readAtIso)
        return state
    }

    fun buildDiscoveryMessages(p: PublishPayload, state: JSONObject): List<Pair<String, String>> {
        val node = nodeId(p.address)
        val devName = if (!p.personName.isNullOrBlank()) {
            "${p.machineName.ifBlank { "Travel CPAP" }} (${p.personName})"
        } else {
            p.machineName.ifBlank { "Travel CPAP" }
        }
        val device = JSONObject()
            .put("identifiers", JSONArray().put("airsupply_$node"))
            .put("name", devName)
            .put("manufacturer", "AirSupply")
            .put("model", "Travel CPAP")
            .put("connections", JSONArray().put(JSONArray().put("mac").put(p.address.lowercase())))
        if (!p.firmware.isNullOrBlank()) device.put("sw_version", p.firmware)

        val origin = JSONObject()
            .put("name", "airsupply-android")
            .put("support_url", "https://github.com/ananthb/airsupply")

        val sensors = listOf(
            Triple("therapy_hours", "Therapy hours", mapOf("device_class" to "duration", "unit_of_measurement" to "h", "state_class" to "total_increasing")),
            Triple("machine_hours", "Machine hours", mapOf("device_class" to "duration", "unit_of_measurement" to "h", "state_class" to "total_increasing", "entity_category" to "diagnostic")),
            Triple("last_used", "Last used", mapOf("device_class" to "timestamp")),
            Triple("status", "Status", emptyMap()),
            Triple("mode", "Therapy mode", emptyMap()),
            Triple("respiratory_events", "Respiratory events", mapOf("state_class" to "measurement")),
            Triple("leak_average", "Average leak", mapOf("unit_of_measurement" to "L/min", "state_class" to "measurement")),
            Triple("live_pressure", "Live pressure", mapOf("unit_of_measurement" to "cmH₂O", "state_class" to "measurement")),
            Triple("live_leak", "Live leak", mapOf("unit_of_measurement" to "L/min", "state_class" to "measurement")),
            Triple("last_read", "Last read", mapOf("device_class" to "timestamp", "entity_category" to "diagnostic")),
        )

        val out = mutableListOf<Pair<String, String>>()
        for ((key, name, extras) in sensors) {
            if (!state.has(key)) continue
            val payload = JSONObject()
                .put("name", name)
                .put("unique_id", "airsupply_${node}_$key")
                .put("object_id", "airsupply_${node}_$key")
                .put("state_topic", stateTopic(p.address))
                .put("value_template", "{{ value_json.$key }}")
                .put("json_attributes_topic", attributesTopic(p.address))
                .put("availability_topic", STATUS_TOPIC)
                .put("payload_available", "online")
                .put("payload_not_available", "offline")
                .put("device", device)
                .put("origin", origin)
            for ((ek, ev) in extras) payload.put(ek, ev)
            out.add(discoveryTopic("sensor", p.address, key) to payload.toString())
        }

        val binaries = listOf(
            Triple("in_therapy", "In therapy", "running"),
            Triple("connected", "Connected", "connectivity"),
        )
        for ((key, name, devClass) in binaries) {
            if (!state.has(key)) continue
            val payload = JSONObject()
                .put("name", name)
                .put("unique_id", "airsupply_${node}_$key")
                .put("object_id", "airsupply_${node}_$key")
                .put("state_topic", stateTopic(p.address))
                .put("value_template", "{{ value_json.$key }}")
                .put("payload_on", "on")
                .put("payload_off", "off")
                .put("device_class", devClass)
                .put("json_attributes_topic", attributesTopic(p.address))
                .put("availability_topic", STATUS_TOPIC)
                .put("payload_available", "online")
                .put("payload_not_available", "offline")
                .put("device", device)
                .put("origin", origin)
            out.add(discoveryTopic("binary_sensor", p.address, key) to payload.toString())
        }
        return out
    }

    suspend fun publish(config: HaMqttConfig, payload: PublishPayload) = withContext(Dispatchers.IO) {
        if (!config.enabled || config.host.isBlank()) return@withContext
        val uri = "tcp://${config.host}:${config.port}"
        val client = MqttClient(uri, "airsupply-android-${nodeId(payload.address)}", MemoryPersistence())
        val opts = MqttConnectOptions().apply {
            isCleanSession = true
            connectionTimeout = 10
            if (config.username.isNotBlank()) {
                userName = config.username
                password = config.password.toCharArray()
            }
        }
        client.connect(opts)
        try {
            fun send(topic: String, body: String) {
                val msg = MqttMessage(body.toByteArray(Charsets.UTF_8)).apply {
                    qos = 1
                    isRetained = true
                }
                client.publish(topic, msg)
            }
            send(STATUS_TOPIC, "online")
            val state = buildStateJson(payload)
            for ((topic, body) in buildDiscoveryMessages(payload, state)) {
                send(topic, body)
            }
            val attrs = JSONObject().put("address", payload.address)
            if (!payload.firmware.isNullOrBlank()) attrs.put("firmware", payload.firmware)
            if (!payload.personName.isNullOrBlank()) attrs.put("person", payload.personName)
            send(attributesTopic(payload.address), attrs.toString())
            send(stateTopic(payload.address), state.toString())
        } finally {
            runCatching { client.disconnect() }
            runCatching { client.close() }
        }
    }
}
