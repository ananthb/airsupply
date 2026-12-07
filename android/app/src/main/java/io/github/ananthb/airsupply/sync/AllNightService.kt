package io.github.ananthb.airsupply.sync

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import io.github.ananthb.airsupply.bt.AirMiniTransport
import io.github.ananthb.airsupply.data.AirSupplyDb
import io.github.ananthb.airsupply.data.SettingsStore
import io.github.ananthb.airsupply.ha.HaMqttBridge
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

/**
 * Opt-in All-Night Connected Mode foreground service.
 *
 * Holds the Bluetooth Classic RFCOMM link open overnight (like ResMed's app),
 * streams 50 Hz/100 Hz live StartStream metrics into [liveState], and
 * throttle-publishes live pressure/leak to Home Assistant if MQTT is enabled.
 */
class AllNightService : Service() {
    data class LiveState(
        val running: Boolean = false,
        val address: String? = null,
        val pressure: Double? = null,
        val maskPressure: Double? = null,
        val leak: Double? = null,
        val remainingRamp: Double? = null,
        val sampleCount: Int = 0,
        val error: String? = null,
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var streamJob: Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureChannel()
    }

    @SuppressLint("MissingPermission")
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        val address = intent?.getStringExtra(EXTRA_ADDRESS)
        if (address.isNullOrBlank()) {
            stopSelf()
            return START_NOT_STICKY
        }

        startForeground(NOTIFICATION_ID, buildNotification("Connected to AirMini ($address)"))
        streamJob?.cancel()
        streamJob = scope.launch {
            val db = AirSupplyDb.get(applicationContext)
            val settings = SettingsStore(applicationContext).current()
            val machine = db.machines().get(address)
            val btManager = getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
            val device = btManager?.adapter?.getRemoteDevice(address)

            if (machine == null || device == null) {
                _liveState.value = LiveState(running = false, error = "Machine not paired or Bluetooth unavailable")
                stopSelf()
                return@launch
            }

            _liveState.value = LiveState(running = true, address = address)
            var lastPublishMs = 0L
            var parsed: AirMiniParser.ParsedSnapshot? = null

            runCatching {
                AirMiniTransport.streamLive(
                    device = device,
                    masterPairKeyHex = machine.masterPairKeyHex,
                    onSnapshot = { snap ->
                        parsed = AirMiniParser.parseSnapshot(snap.versionJson, snap.settingsJson, snap.metricsJson)
                    },
                    onSample = { sample ->
                        val prev = _liveState.value
                        val next = prev.copy(
                            running = true,
                            pressure = sample.pressure ?: prev.pressure,
                            maskPressure = sample.maskPressure ?: prev.maskPressure,
                            leak = sample.leak ?: prev.leak,
                            remainingRamp = sample.remainingRamp ?: prev.remainingRamp,
                            sampleCount = prev.sampleCount + 1,
                        )
                        _liveState.value = next

                        val now = System.currentTimeMillis()
                        if (settings.haMqtt.enabled && now - lastPublishMs >= 5_000L) {
                            lastPublishMs = now
                            runCatching {
                                HaMqttBridge.publish(
                                    settings.haMqtt,
                                    HaMqttBridge.PublishPayload(
                                        address = machine.address,
                                        machineName = machine.name,
                                        personName = settings.haMqtt.personName.ifBlank { null },
                                        firmware = parsed?.firmware,
                                        therapyHours = parsed?.therapyHours,
                                        machineHours = parsed?.machineHours,
                                        lastUsedIso = parsed?.lastUsedIso,
                                        status = parsed?.fgState ?: "Therapy",
                                        mode = parsed?.therapyMode,
                                        respiratoryEvents = null,
                                        averageLeak = null,
                                        livePressure = next.pressure,
                                        liveLeak = next.leak,
                                        connected = true,
                                        readAtIso = AirMiniParser.nowIsoUtc(),
                                    ),
                                )
                            }
                        }
                    },
                )
            }.onFailure { err ->
                _liveState.value = _liveState.value.copy(running = false, error = err.message)
            }
            stopSelf()
        }
        return START_STICKY
    }

    override fun onDestroy() {
        streamJob?.cancel()
        scope.cancel()
        _liveState.value = _liveState.value.copy(running = false)
        super.onDestroy()
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID,
                    "AirMini Live Connection",
                    NotificationManager.IMPORTANCE_LOW,
                ),
            )
        }
    }

    private fun buildNotification(text: String): Notification =
        NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("AirSupply All-Night Mode")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setOngoing(true)
            .build()

    companion object {
        private const val CHANNEL_ID = "airsupply_all_night"
        private const val NOTIFICATION_ID = 1001
        const val ACTION_STOP = "io.github.ananthb.airsupply.STOP_ALL_NIGHT"
        const val EXTRA_ADDRESS = "address"

        private val _liveState = MutableStateFlow(LiveState())
        val liveState: StateFlow<LiveState> = _liveState

        fun start(context: Context, address: String) {
            val intent = Intent(context, AllNightService::class.java).putExtra(EXTRA_ADDRESS, address)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stop(context: Context) {
            val intent = Intent(context, AllNightService::class.java).setAction(ACTION_STOP)
            context.startService(intent)
        }
    }
}
