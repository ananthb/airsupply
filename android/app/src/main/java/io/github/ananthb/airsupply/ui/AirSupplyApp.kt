package io.github.ananthb.airsupply.ui

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.Context
import android.os.Build
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Bluetooth
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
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
import io.github.ananthb.airsupply.data.AddonSyncConfig
import io.github.ananthb.airsupply.data.AirSupplyDb
import io.github.ananthb.airsupply.data.AppSettings
import io.github.ananthb.airsupply.data.MachineEntity
import io.github.ananthb.airsupply.data.NightlySyncEntity
import io.github.ananthb.airsupply.data.ReadingEntity
import io.github.ananthb.airsupply.data.SettingsStore
import io.github.ananthb.airsupply.data.SyncMode
import io.github.ananthb.airsupply.data.TherapyExporter
import io.github.ananthb.airsupply.sync.AddonBridge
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
                    readings = readings,
                    syncs = syncs,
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
                1 -> HistoryTab(
                    readings = readings,
                    syncs = syncs,
                    machines = machines,
                    onExportError = { statusBanner = it },
                )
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
                    onSaveAddonConfig = { cfg ->
                        scope.launch {
                            settingsStore.updateAddonSync(cfg)
                            statusBanner = if (cfg.enabled) "AirSupply add-on sync enabled." else "AirSupply add-on sync disabled."
                        }
                    },
                    onPairAddon = { url, code ->
                        scope.launch {
                            busy = true
                            statusBanner = "Pairing with add-on..."
                            runCatching {
                                val res = AddonBridge.pairClient(url, code, Build.MODEL ?: "Android Phone")
                                settingsStore.updateAddonSync(
                                    AddonSyncConfig(
                                        enabled = true,
                                        baseUrl = url,
                                        bearerToken = res.token,
                                        clientId = res.clientId,
                                    ),
                                )
                            }.onSuccess {
                                statusBanner = "Paired with AirSupply add-on."
                            }.onFailure { err ->
                                statusBanner = "Add-on pairing failed: ${err.message}"
                            }
                            busy = false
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
    readings: List<ReadingEntity>,
    syncs: List<NightlySyncEntity>,
    liveState: AllNightService.LiveState,
    busy: Boolean,
    onSyncNow: (MachineEntity) -> Unit,
    onToggleAllNight: (MachineEntity) -> Unit,
) {
    if (machine == null) {
        Text("No CPAP paired yet. Open the Devices tab to pair your machine.")
        return
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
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

        if (readings.isNotEmpty() || syncs.isNotEmpty()) {
            NightlyTrendChart(readings = readings, syncs = syncs)
        }

        Spacer(Modifier.height(8.dp))
    }
}

@Composable
private fun HistoryTab(
    readings: List<ReadingEntity>,
    syncs: List<NightlySyncEntity>,
    machines: List<MachineEntity>,
    onExportError: (String) -> Unit,
) {
    if (syncs.isEmpty() && readings.isEmpty()) {
        Text("No nightly data synced yet. Tap Sync now on the Dashboard.")
        return
    }
    val context = LocalContext.current
    val fmt = remember { DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT) }
    var expandedSyncId by remember { mutableStateOf<Long?>(null) }
    val machineNamesByAddress = remember(machines) { machines.associate { it.address to it.name } }
    val compactPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp)

    LazyColumn(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        item(key = "trend_chart") {
            NightlyTrendChart(readings = readings, syncs = syncs)
        }

        if (syncs.isEmpty()) {
            item(key = "no_syncs") {
                Text(
                    "No nightly sync logs yet. Tap Sync now on the Dashboard.",
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }

        items(syncs, key = { it.id }) { item ->
            val expanded = expandedSyncId == item.id
            val deviceName = machineNamesByAddress[item.address] ?: "CPAP"
            val matchingReading = readings.firstOrNull { it.address == item.address }

            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { expandedSyncId = if (expanded) null else item.id },
            ) {
                Column(
                    modifier = Modifier.padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(fmt.format(Date(item.syncedAtMillis)), fontWeight = FontWeight.SemiBold)
                        Icon(
                            imageVector = if (expanded) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                            contentDescription = if (expanded) "Collapse waveforms" else "Expand waveforms",
                        )
                    }
                    Text("Respiratory events: ${item.respiratoryEvents} · Chunks: ${item.chunkCount}")
                    Text(
                        "Avg leak: ${item.averageLeak?.let { "%.2f L/min".format(it) } ?: "—"} · " +
                            "Avg pressure: ${item.averagePressure?.let { "%.2f cmH2O".format(it) } ?: "—"}",
                    )
                    if (item.included25Hz) {
                        Text("Includes 25 Hz diagnostic waveforms", style = MaterialTheme.typography.bodySmall)
                    }

                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(
                            onClick = {
                                runCatching {
                                    val signals = TherapyExporter.extractSignals(item.loggedDataJson)
                                    val bytes = TherapyExporter.buildEdfPlus(
                                        deviceName = deviceName,
                                        syncedAtMillis = item.syncedAtMillis,
                                        signals = signals,
                                    )
                                    TherapyExporter.shareExport(
                                        context = context,
                                        filename = TherapyExporter.exportFilename(item.syncedAtMillis, "edf"),
                                        mimeType = "application/octet-stream",
                                        bytes = bytes,
                                    )
                                }.onFailure { err ->
                                    onExportError("EDF+ export failed: ${err.message}")
                                }
                            },
                            contentPadding = compactPadding,
                        ) {
                            Text("EDF+")
                        }
                        OutlinedButton(
                            onClick = {
                                runCatching {
                                    val signals = TherapyExporter.extractSignals(item.loggedDataJson)
                                    val csv = TherapyExporter.buildCsv(signals)
                                    TherapyExporter.shareExportText(
                                        context = context,
                                        filename = TherapyExporter.exportFilename(item.syncedAtMillis, "csv"),
                                        mimeType = "text/csv",
                                        content = csv,
                                    )
                                }.onFailure { err ->
                                    onExportError("CSV export failed: ${err.message}")
                                }
                            },
                            contentPadding = compactPadding,
                        ) {
                            Text("CSV")
                        }
                        OutlinedButton(
                            onClick = {
                                runCatching {
                                    val json = TherapyExporter.buildJson(item, matchingReading)
                                    TherapyExporter.shareExportText(
                                        context = context,
                                        filename = TherapyExporter.exportFilename(item.syncedAtMillis, "json"),
                                        mimeType = "application/json",
                                        content = json,
                                    )
                                }.onFailure { err ->
                                    onExportError("JSON export failed: ${err.message}")
                                }
                            },
                            contentPadding = compactPadding,
                        ) {
                            Text("JSON")
                        }
                    }

                    if (expanded) {
                        Spacer(Modifier.height(4.dp))
                        WaveformViewerCard(sync = item)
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
    onSaveAddonConfig: (AddonSyncConfig) -> Unit,
    onPairAddon: (String, String) -> Unit,
) {
    var addonEnabled by remember(settings.addonSync.enabled) { mutableStateOf(settings.addonSync.enabled) }
    var baseUrl by remember(settings.addonSync.baseUrl) { mutableStateOf(settings.addonSync.baseUrl) }
    var pairCode by remember { mutableStateOf("") }
    val isPaired = settings.addonSync.bearerToken.isNotBlank() && settings.addonSync.baseUrl.isNotBlank()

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
                            Text("Home Assistant add-on sync (opt-in)", style = MaterialTheme.typography.titleMedium)
                            Text(
                                "Off by default. When enabled, uploads readings directly over HTTP to your AirSupply add-on (LAN or Tailscale).",
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                        Switch(checked = addonEnabled, onCheckedChange = { addonEnabled = it })
                    }
                    if (isPaired) {
                        Text(
                            "Paired with ${settings.addonSync.baseUrl}",
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.Medium,
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(
                                onClick = {
                                    onSaveAddonConfig(settings.addonSync.copy(enabled = addonEnabled))
                                },
                            ) {
                                Text("Save")
                            }
                            OutlinedButton(
                                onClick = {
                                    addonEnabled = false
                                    onSaveAddonConfig(AddonSyncConfig())
                                },
                            ) {
                                Text("Unpair add-on")
                            }
                        }
                    } else if (addonEnabled) {
                        OutlinedTextField(
                            value = baseUrl,
                            onValueChange = { baseUrl = it },
                            label = { Text("Add-on URL (e.g. http://homeassistant.local:8099)") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        OutlinedTextField(
                            value = pairCode,
                            onValueChange = { pairCode = it },
                            label = { Text("One-time pairing code (from add-on Phone bridge)") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Button(
                            onClick = {
                                val code = pairCode
                                pairCode = ""
                                onPairAddon(baseUrl, code)
                            },
                            enabled = baseUrl.isNotBlank() && pairCode.isNotBlank(),
                        ) {
                            Text("Pair with add-on")
                        }
                    } else {
                        Button(
                            onClick = { onSaveAddonConfig(settings.addonSync.copy(enabled = false)) },
                        ) {
                            Text("Save")
                        }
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
                            "All data stays locally on your phone unless you enable optional sync to your own AirSupply add-on.",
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

    if (settings.addonSync.enabled) {
        AddonBridge.upload(
            settings.addonSync,
            AddonBridge.UploadPayload(
                address = machine.address,
                name = machine.name,
                readAtIso = nowIso,
                connected = false,
                versionJson = synced.snapshot.versionJson,
                dateTimeJson = synced.snapshot.dateTimeJson,
                settingsJson = synced.snapshot.settingsJson,
                metricsJson = synced.snapshot.metricsJson,
                historyJson = synced.historyJson,
                loggedChunks = synced.loggedChunks,
                fromIso = machine.lastSyncedIso ?: uniffi.airsupply_uniffi.timeEpoch(),
            ),
        )
    }
}
