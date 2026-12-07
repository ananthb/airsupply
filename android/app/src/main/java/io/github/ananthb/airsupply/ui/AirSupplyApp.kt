package io.github.ananthb.airsupply.ui

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Bluetooth
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import io.github.ananthb.airsupply.bt.AirMiniTransport
import io.github.ananthb.airsupply.data.AirSupplyDb
import io.github.ananthb.airsupply.data.AppSettings
import io.github.ananthb.airsupply.data.HaMqttConfig
import io.github.ananthb.airsupply.data.MachineEntity
import io.github.ananthb.airsupply.data.NightlySyncEntity
import io.github.ananthb.airsupply.data.ReadingEntity
import io.github.ananthb.airsupply.data.SettingsStore
import io.github.ananthb.airsupply.data.SyncMode
import io.github.ananthb.airsupply.ha.HaMqttBridge
import io.github.ananthb.airsupply.sync.AirMiniParser
import io.github.ananthb.airsupply.sync.AllNightService
import io.github.ananthb.airsupply.sync.SmartSyncWorker
import kotlinx.coroutines.launch
import org.json.JSONArray
import java.text.DateFormat
import java.util.Date

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AirSupplyApp() {
    val context = LocalContext.current
    val db = remember { AirSupplyDb.get(context) }
    val settingsStore = remember { SettingsStore(context) }
    val scope = rememberCoroutineScope()

    val machines by db.machines().observeAll().collectAsState(initial = emptyList())
    val readings by db.readings().observeRecent().collectAsState(initial = emptyList())
    val syncs by db.nightlySyncs().observeRecent().collectAsState(initial = emptyList())
    val settings by settingsStore.settings.collectAsState(initial = AppSettings())
    val liveState by AllNightService.liveState.collectAsState()

    var tab by remember { mutableIntStateOf(0) }
    var statusBanner by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }

    val activeMachine = machines.firstOrNull()
    val latestReading = activeMachine?.let { m -> readings.firstOrNull { it.address == m.address } }

    Scaffold(
        topBar = {
            TopAppBar(title = { Text("AirSupply") })
        },
        bottomBar = {
            NavigationBar {
                NavigationBarItem(
                    selected = tab == 0,
                    onClick = { tab = 0 },
                    icon = { Icon(Icons.Default.Home, contentDescription = null) },
                    label = { Text("Dashboard") },
                )
                NavigationBarItem(
                    selected = tab == 1,
                    onClick = { tab = 1 },
                    icon = { Icon(Icons.Default.History, contentDescription = null) },
                    label = { Text("History") },
                )
                NavigationBarItem(
                    selected = tab == 2,
                    onClick = { tab = 2 },
                    icon = { Icon(Icons.Default.Bluetooth, contentDescription = null) },
                    label = { Text("Devices") },
                )
                NavigationBarItem(
                    selected = tab == 3,
                    onClick = { tab = 3 },
                    icon = { Icon(Icons.Default.Settings, contentDescription = null) },
                    label = { Text("Settings") },
                )
            }
        },
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(horizontal = 16.dp),
        ) {
            statusBanner?.let { msg ->
                Card(modifier = Modifier.fillMaxWidth().padding(bottom = 12.dp)) {
                    Text(msg, modifier = Modifier.padding(12.dp))
                }
            }

            when (tab) {
                0 -> DashboardTab(
                    machine = activeMachine,
                    reading = latestReading,
                    liveState = liveState,
                    busy = busy,
                    onSyncNow = { machine ->
                        scope.launch {
                            busy = true
                            statusBanner = "Syncing ${machine.name}..."
                            runCatching {
                                syncMachineNow(context, db, settings, machine)
                            }.onSuccess {
                                statusBanner = "Synced ${machine.name} successfully."
                            }.onFailure { err ->
                                statusBanner = "Sync failed: ${err.message}"
                            }
                            busy = false
                        }
                    },
                    onToggleAllNight = { machine ->
                        if (liveState.running) {
                            AllNightService.stop(context)
                        } else {
                            AllNightService.start(context, machine.address)
                        }
                    },
                )
                1 -> HistoryTab(syncs = syncs)
                2 -> DevicesTab(
                    pairedMachines = machines,
                    busy = busy,
                    onPair = { device, pin ->
                        scope.launch {
                            busy = true
                            statusBanner = "Pairing with ${device.address}..."
                            runCatching {
                                val res = AirMiniTransport.pair(device, pin)
                                db.machines().upsert(
                                    MachineEntity(
                                        address = device.address,
                                        name = device.name ?: "Travel CPAP",
                                        masterPairKeyHex = res.masterPairKeyHex,
                                    ),
                                )
                                SmartSyncWorker.schedule(context, settings.smartSyncIntervalHours)
                            }.onSuccess {
                                statusBanner = "Paired with ${device.address}."
                            }.onFailure { err ->
                                statusBanner = "Pairing failed: ${err.message}"
                            }
                            busy = false
                        }
                    },
                )
                3 -> SettingsTab(
                    settings = settings,
                    onSyncModeChange = { mode ->
                        scope.launch {
                            settingsStore.setSyncMode(mode)
                            if (mode == SyncMode.SMART_SYNC) {
                                SmartSyncWorker.schedule(context, settings.smartSyncIntervalHours)
                            } else {
                                SmartSyncWorker.cancel(context)
                            }
                        }
                    },
                    onInclude25HzChange = { enabled ->
                        scope.launch { settingsStore.setInclude25Hz(enabled) }
                    },
                    onSaveHaConfig = { cfg ->
                        scope.launch {
                            settingsStore.updateHaMqtt(cfg)
                            statusBanner = if (cfg.enabled) "Home Assistant MQTT bridge enabled." else "Home Assistant MQTT bridge disabled."
                        }
                    },
                )
            }
        }
    }
}

@Composable
private fun DashboardTab(
    machine: MachineEntity?,
    reading: ReadingEntity?,
    liveState: AllNightService.LiveState,
    busy: Boolean,
    onSyncNow: (MachineEntity) -> Unit,
    onToggleAllNight: (MachineEntity) -> Unit,
) {
    if (machine == null) {
        Text("No CPAP paired yet. Open the Devices tab to pair your machine.")
        return
    }

    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(machine.name, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
            Text(machine.address, style = MaterialTheme.typography.bodySmall)
            if (reading != null) {
                Text("Therapy hours: ${reading.therapyHours?.let { "$it h" } ?: "—"}")
                Text("Mode: ${reading.therapyMode ?: "—"} · Status: ${reading.fgState ?: "—"}")
                Text("Last used: ${reading.lastUsedIso ?: "—"}")
            } else {
                Text("No reading recorded yet.")
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = { onSyncNow(machine) }, enabled = !busy) {
                    Text(if (busy) "Syncing..." else "Sync now")
                }
                OutlinedButton(onClick = { onToggleAllNight(machine) }) {
                    Text(if (liveState.running) "Stop all-night" else "All-night stream")
                }
            }
        }
    }

    if (liveState.running || liveState.sampleCount > 0) {
        Spacer(Modifier.height(12.dp))
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    if (liveState.running) "Live stream (${liveState.sampleCount} samples)" else "Last live stream",
                    style = MaterialTheme.typography.titleMedium,
                )
                Text("Inspiratory pressure: ${liveState.pressure?.let { "$it cmH2O" } ?: "—"}")
                Text("Mask pressure: ${liveState.maskPressure?.let { "$it cmH2O" } ?: "—"}")
                Text("Leak: ${liveState.leak?.let { "$it L/min" } ?: "—"}")
                Text("Remaining ramp: ${liveState.remainingRamp?.let { "$it min" } ?: "—"}")
            }
        }
    }
}

@Composable
private fun HistoryTab(syncs: List<NightlySyncEntity>) {
    if (syncs.isEmpty()) {
        Text("No nightly data synced yet. Tap Sync now on the Dashboard.")
        return
    }
    val fmt = remember { DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT) }
    LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        items(syncs) { item ->
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(fmt.format(Date(item.syncedAtMillis)), fontWeight = FontWeight.SemiBold)
                    Text("Respiratory events: ${item.respiratoryEvents} · Chunks: ${item.chunkCount}")
                    Text(
                        "Avg leak: ${item.averageLeak?.let { "%.2f L/min".format(it) } ?: "—"} · " +
                            "Avg pressure: ${item.averagePressure?.let { "%.2f cmH2O".format(it) } ?: "—"}",
                    )
                    if (item.included25Hz) {
                        Text("Includes 25 Hz diagnostic waveforms", style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        }
    }
}

@SuppressLint("MissingPermission")
@Composable
private fun DevicesTab(
    pairedMachines: List<MachineEntity>,
    busy: Boolean,
    onPair: (BluetoothDevice, String) -> Unit,
) {
    val context = LocalContext.current
    val btManager = remember { context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager }
    val bonded = remember(pairedMachines) {
        runCatching { btManager?.adapter?.bondedDevices?.toList().orEmpty() }.getOrDefault(emptyList())
    }
    var pairingTarget by remember { mutableStateOf<BluetoothDevice?>(null) }
    var pinInput by remember { mutableStateOf("") }

    pairingTarget?.let { target ->
        AlertDialog(
            onDismissRequest = { pairingTarget = null },
            title = { Text("Enter device PIN") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Enter the 4-digit PIN printed on the back of ${target.name ?: target.address}.")
                    OutlinedTextField(
                        value = pinInput,
                        onValueChange = { pinInput = it },
                        label = { Text("4-digit PIN") },
                        singleLine = true,
                    )
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        val pin = pinInput
                        pairingTarget = null
                        pinInput = ""
                        onPair(target, pin)
                    },
                    enabled = pinInput.isNotBlank(),
                ) { Text("Pair") }
            },
            dismissButton = {
                TextButton(onClick = { pairingTarget = null }) { Text("Cancel") }
            },
        )
    }

    LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        item {
            Text(
                "Bonded Bluetooth Classic devices (bond your CPAP in Android Bluetooth settings first, then tap Pair here for SRP-6a).",
                style = MaterialTheme.typography.bodySmall,
            )
        }
        items(bonded) { dev ->
            val already = pairedMachines.any { it.address.equals(dev.address, ignoreCase = true) }
            Card(modifier = Modifier.fillMaxWidth()) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(14.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(dev.name ?: dev.address, fontWeight = FontWeight.SemiBold)
                        Text(dev.address, style = MaterialTheme.typography.bodySmall)
                    }
                    Button(
                        onClick = { pairingTarget = dev },
                        enabled = !busy,
                    ) {
                        Text(if (already) "Re-pair" else "Pair")
                    }
                }
            }
        }
    }
}

@Composable
private fun SettingsTab(
    settings: AppSettings,
    onSyncModeChange: (SyncMode) -> Unit,
    onInclude25HzChange: (Boolean) -> Unit,
    onSaveHaConfig: (HaMqttConfig) -> Unit,
) {
    var haEnabled by remember(settings.haMqtt.enabled) { mutableStateOf(settings.haMqtt.enabled) }
    var host by remember(settings.haMqtt.host) { mutableStateOf(settings.haMqtt.host) }
    var port by remember(settings.haMqtt.port) { mutableStateOf(settings.haMqtt.port.toString()) }
    var user by remember(settings.haMqtt.username) { mutableStateOf(settings.haMqtt.username) }
    var pass by remember(settings.haMqtt.password) { mutableStateOf(settings.haMqtt.password) }
    var person by remember(settings.haMqtt.personName) { mutableStateOf(settings.haMqtt.personName) }

    LazyColumn(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Sync mode", style = MaterialTheme.typography.titleMedium)
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        RadioButton(
                            selected = settings.syncMode == SyncMode.SMART_SYNC,
                            onClick = { onSyncModeChange(SyncMode.SMART_SYNC) },
                        )
                        Column {
                            Text("Smart Sync (recommended)", fontWeight = FontWeight.Medium)
                            Text(
                                "Connects periodically to pull on-device history & 25 Hz data, then disconnects. " +
                                    "Lossless for ~30-day summaries/events (sync every 1–2 days for 25 Hz); " +
                                    "live 50/100 Hz stream is not recorded.",
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        RadioButton(
                            selected = settings.syncMode == SyncMode.ALL_NIGHT_CONNECTED,
                            onClick = { onSyncModeChange(SyncMode.ALL_NIGHT_CONNECTED) },
                        )
                        Column {
                            Text("All-Night Connected Mode", fontWeight = FontWeight.Medium)
                            Text(
                                "Foreground service holding Bluetooth Classic open overnight for live 50/100 Hz streaming. Higher battery usage.",
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text("Pull 25 Hz diagnostic waveforms")
                        Switch(checked = settings.include25HzWaveforms, onCheckedChange = onInclude25HzChange)
                    }
                }
            }
        }

        item {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("Home Assistant MQTT Bridge (opt-in)", style = MaterialTheme.typography.titleMedium)
                            Text(
                                "Off by default. When enabled, publishes the same HA Discovery entities as the AirSupply add-on.",
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                        Switch(checked = haEnabled, onCheckedChange = { haEnabled = it })
                    }
                    if (haEnabled) {
                        OutlinedTextField(value = host, onValueChange = { host = it }, label = { Text("MQTT Broker Host (LAN or Tailscale)") }, modifier = Modifier.fillMaxWidth())
                        OutlinedTextField(value = port, onValueChange = { port = it }, label = { Text("Port") }, modifier = Modifier.fillMaxWidth())
                        OutlinedTextField(value = user, onValueChange = { user = it }, label = { Text("Username") }, modifier = Modifier.fillMaxWidth())
                        OutlinedTextField(value = pass, onValueChange = { pass = it }, label = { Text("Password") }, modifier = Modifier.fillMaxWidth())
                        OutlinedTextField(value = person, onValueChange = { person = it }, label = { Text("Person name (optional)") }, modifier = Modifier.fillMaxWidth())
                    }
                    Button(
                        onClick = {
                            onSaveHaConfig(
                                HaMqttConfig(
                                    enabled = haEnabled,
                                    host = host,
                                    port = port.toIntOrNull() ?: 1883,
                                    username = user,
                                    password = pass,
                                    personName = person,
                                ),
                            )
                        },
                    ) {
                        Text("Save Home Assistant settings")
                    }
                }
            }
        }

        item {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text("About & disclaimer", style = MaterialTheme.typography.titleMedium)
                    Text(
                        "AirSupply is an independent, unofficial, read-only open-source companion app for personal CPAP therapy data viewing and local export. " +
                            "It is not a medical device and is not intended to diagnose, treat, cure, or prevent any medical condition. " +
                            "All data stays locally on your phone unless you enable the optional Home Assistant MQTT bridge.",
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
        }
    }
}

@SuppressLint("MissingPermission")
private suspend fun syncMachineNow(
    context: Context,
    db: AirSupplyDb,
    settings: AppSettings,
    machine: MachineEntity,
) {
    val btManager = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        ?: error("Bluetooth unavailable")
    val device = btManager.adapter?.getRemoteDevice(machine.address)
        ?: error("Bluetooth adapter unavailable")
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
    db.machines().upsert(machine.copy(lastSyncedIso = nowIso, lastReadAtMillis = nowMs))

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
}
