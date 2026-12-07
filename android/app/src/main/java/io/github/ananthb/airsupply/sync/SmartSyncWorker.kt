package io.github.ananthb.airsupply.sync

import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import io.github.ananthb.airsupply.bt.AirMiniTransport
import io.github.ananthb.airsupply.data.AirSupplyDb
import io.github.ananthb.airsupply.data.NightlySyncEntity
import io.github.ananthb.airsupply.data.ReadingEntity
import io.github.ananthb.airsupply.data.SettingsStore
import io.github.ananthb.airsupply.ha.HaMqttBridge
import org.json.JSONArray
import java.util.concurrent.TimeUnit

/**
 * Battery-friendly Smart Sync worker.
 *
 * Connects to paired AirMini devices on a periodic schedule, pulls incremental
 * `GetLoggedData` + `GetHistory` + `Settings`/`MachineMetrics`, persists them
 * locally in Room, optionally publishes to Home Assistant over MQTT, and
 * immediately disconnects so the machine's single RFCOMM slot stays free.
 */
class SmartSyncWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {

    @SuppressLint("MissingPermission")
    override suspend fun doWork(): Result {
        val db = AirSupplyDb.get(applicationContext)
        val settings = SettingsStore(applicationContext).current()
        val btManager = applicationContext.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        val adapter = btManager?.adapter ?: return Result.retry()
        if (!adapter.isEnabled) return Result.retry()

        val machines = db.machines().listAll()
        if (machines.isEmpty()) return Result.success()

        var anyError = false
        for (machine in machines) {
            val device = runCatching { adapter.getRemoteDevice(machine.address) }.getOrNull() ?: continue
            runCatching {
                val synced = AirMiniTransport.syncNightly(
                    device = device,
                    masterPairKeyHex = machine.masterPairKeyHex,
                    fromIso = machine.lastSyncedIso,
                    include25Hz = settings.include25HzWaveforms,
                )
                val nowMs = System.currentTimeMillis()
                val nowIso = AirMiniParser.nowIsoUtc()
                val parsed = AirMiniParser.parseSnapshot(
                    synced.snapshot.versionJson,
                    synced.snapshot.settingsJson,
                    synced.snapshot.metricsJson,
                )

                db.readings().insert(
                    ReadingEntity(
                        address = machine.address,
                        recordedAtMillis = nowMs,
                        versionJson = synced.snapshot.versionJson,
                        dateTimeJson = synced.snapshot.dateTimeJson,
                        settingsJson = synced.snapshot.settingsJson,
                        metricsJson = synced.snapshot.metricsJson,
                        therapyHours = parsed.therapyHours,
                        machineHours = parsed.machineHours,
                        therapyMode = parsed.therapyMode,
                        fgState = parsed.fgState,
                        lastUsedIso = parsed.lastUsedIso,
                    ),
                )

                db.nightlySyncs().insert(
                    NightlySyncEntity(
                        address = machine.address,
                        syncedAtMillis = nowMs,
                        fromIso = machine.lastSyncedIso ?: uniffi.airsupply_uniffi.timeEpoch(),
                        historyJson = synced.historyJson,
                        loggedDataJson = JSONArray(synced.loggedChunks).toString(),
                        chunkCount = synced.loggedChunks.size,
                        respiratoryEvents = synced.respiratoryEvents,
                        averageLeak = synced.averageLeak,
                        averagePressure = synced.averagePressure,
                        included25Hz = settings.include25HzWaveforms,
                    ),
                )

                db.machines().upsert(
                    machine.copy(
                        lastSyncedIso = nowIso,
                        lastReadAtMillis = nowMs,
                    ),
                )

                if (settings.haMqtt.enabled) {
                    HaMqttBridge.publish(
                        settings.haMqtt,
                        HaMqttBridge.PublishPayload(
                            address = machine.address,
                            machineName = machine.name,
                            personName = settings.haMqtt.personName.ifBlank { null },
                            firmware = parsed.firmware,
                            therapyHours = parsed.therapyHours,
                            machineHours = parsed.machineHours,
                            lastUsedIso = parsed.lastUsedIso,
                            status = parsed.fgState,
                            mode = parsed.therapyMode,
                            respiratoryEvents = synced.respiratoryEvents,
                            averageLeak = synced.averageLeak,
                            livePressure = null,
                            liveLeak = null,
                            connected = false,
                            readAtIso = nowIso,
                        ),
                    )
                }
            }.onFailure {
                anyError = true
            }
        }
        return if (anyError) Result.retry() else Result.success()
    }

    companion object {
        private const val WORK_NAME = "airsupply_smart_sync"

        fun schedule(context: Context, intervalHours: Int = 6) {
            val req = PeriodicWorkRequestBuilder<SmartSyncWorker>(
                intervalHours.toLong().coerceAtLeast(1L),
                TimeUnit.HOURS,
            )
                .setConstraints(Constraints.Builder().build())
                .build()
            WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                WORK_NAME,
                ExistingPeriodicWorkPolicy.UPDATE,
                req,
            )
        }

        fun cancel(context: Context) {
            WorkManager.getInstance(context).cancelUniqueWork(WORK_NAME)
        }
    }
}
