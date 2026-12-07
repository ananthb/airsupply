package io.github.ananthb.airsupply.sync

import io.github.ananthb.airsupply.data.AddonSyncConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/**
 * Opt-in direct HTTP uploader to an AirSupply Home Assistant add-on instance
 * (`POST <baseUrl>/api/upload`).
 *
 * The add-on handles Home Assistant entity discovery, person assignment, and
 * dashboard rendering, so the Android app needs no MQTT credentials or client.
 */
object AddonBridge {
    data class PairClientResult(
        val clientId: String,
        val token: String,
        val name: String,
    )

    fun buildPairRequestJson(code: String, deviceName: String): JSONObject =
        JSONObject()
            .put("code", code.trim())
            .put("name", deviceName.trim().ifBlank { "Android Phone" })

    /**
     * Exchange a one-time pairing code displayed by the AirSupply add-on
     * (`POST <baseUrl>/api/pair-client`) for a durable per-phone bearer token.
     */
    suspend fun pairClient(
        baseUrl: String,
        code: String,
        deviceName: String,
    ): PairClientResult = withContext(Dispatchers.IO) {
        val cleanBase = baseUrl.trim().trimEnd('/')
        if (cleanBase.isBlank()) throw IOException("Add-on URL is required")
        if (code.isBlank()) throw IOException("Pairing code is required")

        val endpoint = "$cleanBase/api/pair-client"
        val conn = (URL(endpoint).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 10_000
            readTimeout = 15_000
            doOutput = true
            setRequestProperty("Content-Type", "application/json; charset=utf-8")
        }
        try {
            val bytes = buildPairRequestJson(code, deviceName).toString().toByteArray(Charsets.UTF_8)
            conn.outputStream.use { it.write(bytes) }
            val status = conn.responseCode
            val text = runCatching {
                val stream = if (status in 200..299) conn.inputStream else conn.errorStream
                stream?.bufferedReader()?.readText()
            }.getOrNull().orEmpty()
            if (status !in 200..299) {
                val errMsg = runCatching { JSONObject(text).optString("error") }.getOrNull()
                throw IOException(errMsg?.takeIf { it.isNotBlank() } ?: "Pairing failed (HTTP $status)")
            }
            val obj = JSONObject(text)
            PairClientResult(
                clientId = obj.getString("client_id"),
                token = obj.getString("token"),
                name = obj.optString("name", deviceName),
            )
        } finally {
            conn.disconnect()
        }
    }

    data class UploadPayload(
        val address: String,
        val name: String,
        val readAtIso: String,
        val connected: Boolean = false,
        val versionJson: String? = null,
        val dateTimeJson: String? = null,
        val settingsJson: String? = null,
        val metricsJson: String? = null,
        val historyJson: String? = null,
        val loggedChunks: List<String>? = null,
        val fromIso: String? = null,
        val livePressure: Double? = null,
        val liveMaskPressure: Double? = null,
        val liveLeak: Double? = null,
        val remainingRamp: Double? = null,
        val streaming: Boolean? = null,
    )

    fun buildUploadJson(p: UploadPayload): JSONObject {
        val body = JSONObject()
            .put("address", p.address)
            .put("name", p.name)
            .put("read_at", p.readAtIso)
            .put("connected", p.connected)

        val results = JSONObject()
        fun addResult(key: String, rawJson: String?) {
            if (!rawJson.isNullOrBlank()) {
                val parsed = runCatching { JSONObject(rawJson) }.getOrNull()
                if (parsed != null) {
                    results.put(key, JSONObject().put("ok", true).put("value", parsed))
                }
            }
        }
        addResult("GetVersion", p.versionJson)
        addResult("GetDateTime", p.dateTimeJson)
        addResult("Settings", p.settingsJson)
        addResult("MachineMetrics", p.metricsJson)
        if (results.length() > 0) {
            body.put("results", results)
        }

        if (!p.historyJson.isNullOrBlank()) {
            runCatching { JSONObject(p.historyJson) }.getOrNull()?.let {
                body.put("history", it)
            }
        }

        if (p.loggedChunks != null) {
            val arr = JSONArray()
            for (raw in p.loggedChunks) {
                runCatching { JSONObject(raw) }.getOrNull()?.let { arr.put(it) }
            }
            body.put("logged_chunks", arr)
        }
        p.fromIso?.let { body.put("from_iso", it) }

        val live = JSONObject()
        p.livePressure?.let { live.put("live_pressure", it) }
        p.liveMaskPressure?.let { live.put("live_mask_pressure", it) }
        p.liveLeak?.let { live.put("live_leak", it) }
        p.remainingRamp?.let { live.put("remaining_ramp_time", it) }
        if (live.length() > 0) {
            body.put("live_sample", live)
        }
        p.streaming?.let { body.put("streaming", it) }
        return body
    }

    suspend fun upload(config: AddonSyncConfig, payload: UploadPayload) = withContext(Dispatchers.IO) {
        if (!config.enabled || config.baseUrl.isBlank()) return@withContext
        val endpoint = "${config.baseUrl.trimEnd('/')}/api/upload"
        val conn = (URL(endpoint).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 10_000
            readTimeout = 15_000
            doOutput = true
            setRequestProperty("Content-Type", "application/json; charset=utf-8")
            if (config.bearerToken.isNotBlank()) {
                setRequestProperty("Authorization", "Bearer ${config.bearerToken}")
            }
        }
        try {
            val bytes = buildUploadJson(payload).toString().toByteArray(Charsets.UTF_8)
            conn.outputStream.use { it.write(bytes) }
            val code = conn.responseCode
            if (code !in 200..299) {
                val detail = runCatching {
                    conn.errorStream?.bufferedReader()?.readText()
                }.getOrNull().orEmpty()
                throw IOException("Add-on upload failed (HTTP $code): $detail")
            }
        } finally {
            conn.disconnect()
        }
    }
}
