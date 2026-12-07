package io.github.ananthb.airsupply.bt

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothSocket
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import uniffi.airsupply_uniffi.AirsupplyEvent
import uniffi.airsupply_uniffi.AirsupplySession
import uniffi.airsupply_uniffi.QueuedRequest
import uniffi.airsupply_uniffi.diagnostic25hzSignals
import uniffi.airsupply_uniffi.nightlySignals
import uniffi.airsupply_uniffi.streamSignals
import uniffi.airsupply_uniffi.timeEpoch
import java.io.IOException
import java.util.UUID

/**
 * Bluetooth Classic RFCOMM/SPP transport driving the pure-Rust [AirsupplySession]
 * via UniFFI.
 */
object AirMiniTransport {
    val SPP_UUID: UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")
    private const val MAX_SIGNALS_PER_BATCH = 6
    private const val RPC_TIMEOUT_MS = 30_000L
    private const val LOGGED_DATA_IDLE_MS = 2_500L

    data class PairResult(
        val masterPairKeyHex: String,
        val sessionKeyHex: String,
    )

    data class MachineSnapshot(
        val versionJson: String?,
        val dateTimeJson: String?,
        val settingsJson: String?,
        val metricsJson: String?,
    )

    data class NightlySyncResult(
        val snapshot: MachineSnapshot,
        val historyJson: String?,
        val loggedChunks: List<String>,
        val respiratoryEvents: Int,
        val averageLeak: Double?,
        val averagePressure: Double?,
    )

    data class LiveSample(
        val pressure: Double?,
        val maskPressure: Double?,
        val leak: Double?,
        val remainingRamp: Double?,
        val rawJson: String,
    )

    @SuppressLint("MissingPermission")
    private fun openSocket(device: BluetoothDevice): BluetoothSocket {
        val socket = device.createRfcommSocketToServiceRecord(SPP_UUID)
        socket.connect()
        return socket
    }

    suspend fun pair(device: BluetoothDevice, pin: String): PairResult = withContext(Dispatchers.IO) {
        val socket = openSocket(device)
        socket.use { sock ->
            val session = AirsupplySession()
            val tx = session.startPairing(pin.trim())
            sock.outputStream.write(tx)
            sock.outputStream.flush()

            val buf = ByteArray(4096)
            withTimeout(60_000L) {
                while (true) {
                    val n = sock.inputStream.read(buf)
                    if (n <= 0) throw IOException("AirMini closed connection during pairing")
                    val res = session.feed(buf.copyOf(n))
                    if (res.txBytes.isNotEmpty()) {
                        sock.outputStream.write(res.txBytes)
                        sock.outputStream.flush()
                    }
                    for (ev in res.events) {
                        if (ev is AirsupplyEvent.Paired) {
                            return@withTimeout PairResult(ev.masterPairKeyHex, ev.sessionKeyHex)
                        }
                    }
                }
            }
            error("unreachable")
        }
    }

    suspend fun syncNightly(
        device: BluetoothDevice,
        masterPairKeyHex: String,
        fromIso: String? = null,
        include25Hz: Boolean = true,
    ): NightlySyncResult = withContext(Dispatchers.IO) {
        val socket = openSocket(device)
        socket.use { sock ->
            val session = openSession(sock, masterPairKeyHex)
            val snapshot = readSnapshot(sock, session)
            val since = fromIso ?: timeEpoch()
            val historyJson = runCatching {
                request(sock, session, session.getHistory(since))
            }.getOrNull()

            val signals = buildList {
                addAll(nightlySignals())
                if (include25Hz) addAll(diagnostic25hzSignals())
            }

            val allChunks = mutableListOf<String>()
            for (batch in signals.chunked(MAX_SIGNALS_PER_BATCH)) {
                val req = session.getLoggedData(batch, since)
                val (_, notifs) = requestWithNotifications(sock, session, req)
                allChunks.addAll(notifs.filter { it.first == "LoggedData" }.map { it.second })
            }

            val (events, avgLeak, avgPress) = summarizeChunks(allChunks)
            NightlySyncResult(
                snapshot = snapshot,
                historyJson = historyJson,
                loggedChunks = allChunks,
                respiratoryEvents = events,
                averageLeak = avgLeak,
                averagePressure = avgPress,
            )
        }
    }

    suspend fun streamLive(
        device: BluetoothDevice,
        masterPairKeyHex: String,
        onSnapshot: suspend (MachineSnapshot) -> Unit = {},
        onSample: suspend (LiveSample) -> Unit,
    ) = withContext(Dispatchers.IO) {
        val socket = openSocket(device)
        socket.use { sock ->
            val session = openSession(sock, masterPairKeyHex)
            onSnapshot(readSnapshot(sock, session))
            request(sock, session, session.startStream(streamSignals(), 40u, 200u))

            val buf = ByteArray(4096)
            while (true) {
                val n = sock.inputStream.read(buf)
                if (n <= 0) break
                val res = session.feed(buf.copyOf(n))
                if (res.txBytes.isNotEmpty()) {
                    sock.outputStream.write(res.txBytes)
                    sock.outputStream.flush()
                }
                for (ev in res.events) {
                    if (ev is AirsupplyEvent.Notification && ev.method == "StreamData") {
                        onSample(parseStreamSample(ev.rawJson))
                    }
                }
            }
        }
    }

    private suspend fun openSession(
        sock: BluetoothSocket,
        masterPairKeyHex: String,
    ): AirsupplySession {
        val session = AirsupplySession()
        val tx = session.startReconnect(masterPairKeyHex)
        sock.outputStream.write(tx)
        sock.outputStream.flush()

        val buf = ByteArray(4096)
        withTimeout(60_000L) {
            while (true) {
                val n = sock.inputStream.read(buf)
                if (n <= 0) throw IOException("AirMini closed connection during reconnect")
                val res = session.feed(buf.copyOf(n))
                if (res.txBytes.isNotEmpty()) {
                    sock.outputStream.write(res.txBytes)
                    sock.outputStream.flush()
                }
                if (res.events.any { it is AirsupplyEvent.SessionOpened }) {
                    return@withTimeout
                }
            }
        }
        return session
    }

    private suspend fun readSnapshot(
        sock: BluetoothSocket,
        session: AirsupplySession,
    ): MachineSnapshot {
        val version = runCatching { request(sock, session, session.getVersion()) }.getOrNull()
        val dateTime = runCatching { request(sock, session, session.getDatetime()) }.getOrNull()
        val settings = runCatching { request(sock, session, session.getSettings()) }.getOrNull()
        val metrics = runCatching { request(sock, session, session.getMetrics()) }.getOrNull()
        return MachineSnapshot(version, dateTime, settings, metrics)
    }

    private suspend fun request(
        sock: BluetoothSocket,
        session: AirsupplySession,
        queued: QueuedRequest,
    ): String {
        sock.outputStream.write(queued.txBytes)
        sock.outputStream.flush()

        val buf = ByteArray(4096)
        return withTimeout(RPC_TIMEOUT_MS) {
            while (true) {
                val n = sock.inputStream.read(buf)
                if (n <= 0) throw IOException("Connection closed while waiting for response")
                val res = session.feed(buf.copyOf(n))
                for (ev in res.events) {
                    if (ev is AirsupplyEvent.Response && ev.id == queued.id) {
                        if (ev.ok) return@withTimeout ev.resultJson ?: "{}"
                        throw IOException(ev.errorMessage ?: "Device RPC error")
                    }
                }
            }
            @Suppress("UNREACHABLE_CODE")
            error("unreachable")
        }
    }

    private suspend fun requestWithNotifications(
        sock: BluetoothSocket,
        session: AirsupplySession,
        queued: QueuedRequest,
    ): Pair<String, List<Pair<String, String>>> {
        val reply = request(sock, session, queued)
        val notifs = mutableListOf<Pair<String, String>>()
        val buf = ByteArray(4096)
        val deadline = System.currentTimeMillis() + RPC_TIMEOUT_MS
        var lastActivity = System.currentTimeMillis()

        while (System.currentTimeMillis() < deadline &&
            System.currentTimeMillis() - lastActivity < LOGGED_DATA_IDLE_MS
        ) {
            if (sock.inputStream.available() <= 0) {
                Thread.sleep(50)
                continue
            }
            val n = sock.inputStream.read(buf)
            if (n <= 0) break
            lastActivity = System.currentTimeMillis()
            val res = session.feed(buf.copyOf(n))
            for (ev in res.events) {
                if (ev is AirsupplyEvent.Notification) {
                    notifs.add(ev.method to ev.rawJson)
                    if (ev.rawJson.contains("\"eof\":true") || ev.rawJson.contains("\"isLast\":true")) {
                        return reply to notifs
                    }
                }
            }
        }
        return reply to notifs
    }

    private fun summarizeChunks(chunks: List<String>): Triple<Int, Double?, Double?> {
        var events = 0
        val leaks = mutableListOf<Double>()
        val pressures = mutableListOf<Double>()

        for (raw in chunks) {
            val obj = runCatching { JSONObject(raw) }.getOrNull() ?: continue
            val params = obj.optJSONObject("params") ?: obj
            val dataId = params.optString("dataId", "")
            when {
                dataId.contains("RespiratoryEvent") -> {
                    val arr = params.optJSONArray("events") ?: params.optJSONArray("samples")
                    if (arr != null) events += arr.length()
                }
                dataId.contains("Leak") -> extractNumbers(params, leaks)
                dataId.contains("Pressure") -> extractNumbers(params, pressures)
            }
        }
        val avgLeak = if (leaks.isNotEmpty()) leaks.average() else null
        val avgPress = if (pressures.isNotEmpty()) pressures.average() else null
        return Triple(events, avgLeak, avgPress)
    }

    private fun extractNumbers(params: JSONObject, out: MutableList<Double>) {
        val arr: JSONArray? = params.optJSONArray("samples")
            ?: params.optJSONArray("values")
            ?: params.optJSONArray("data")
        if (arr != null) {
            for (i in 0 until arr.length()) {
                val item = arr.opt(i)
                when (item) {
                    is Number -> out.add(item.toDouble())
                    is JSONObject -> {
                        val v = item.optDouble("value", Double.NaN)
                        if (!v.isNaN()) out.add(v)
                    }
                }
            }
        }
    }

    private fun parseStreamSample(rawJson: String): LiveSample {
        var pressure: Double? = null
        var maskPressure: Double? = null
        var leak: Double? = null
        var ramp: Double? = null

        val obj = runCatching { JSONObject(rawJson) }.getOrNull()
        val params = obj?.optJSONObject("params") ?: obj
        if (params != null) {
            val dataArr = params.optJSONArray("data")
            if (dataArr != null) {
                for (i in 0 until dataArr.length()) {
                    val entry = dataArr.optJSONObject(i) ?: continue
                    val id = entry.optString("dataId", "")
                    val vals = mutableListOf<Double>()
                    extractNumbers(entry, vals)
                    val v = vals.lastOrNull() ?: entry.optDouble("value", Double.NaN).takeIf { !it.isNaN() }
                    if (v != null) {
                        when {
                            id.contains("InspiratoryPressure") -> pressure = v
                            id.contains("MaskPressure") -> maskPressure = v
                            id.contains("Leak") -> leak = v
                            id.contains("RemainingRampTime") -> ramp = v
                        }
                    }
                }
            }
        }
        return LiveSample(pressure, maskPressure, leak, ramp, rawJson)
    }
}
