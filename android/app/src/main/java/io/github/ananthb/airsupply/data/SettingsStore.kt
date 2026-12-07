package io.github.ananthb.airsupply.data

import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

private val Context.dataStore by preferencesDataStore(name = "airsupply_settings")

enum class SyncMode {
    /**
     * Battery-friendly incremental sync via WorkManager / manual tap.
     * Lossless for ~30-day on-device summaries & events (and 25 Hz waveforms
     * when synced every 1–2 days); live 50/100 Hz stream is not recorded.
     */
    SMART_SYNC,

    /**
     * Opt-in Foreground Service holding RFCOMM open overnight like ResMed's app.
     * Records live 50/100 Hz StartStream data and real-time in_therapy state,
     * at higher battery cost.
     */
    ALL_NIGHT_CONNECTED,
}

data class HaMqttConfig(
    val enabled: Boolean = false,
    val host: String = "",
    val port: Int = 1883,
    val username: String = "",
    val password: String = "",
    val personName: String = "",
)

data class AppSettings(
    val syncMode: SyncMode = SyncMode.SMART_SYNC,
    val include25HzWaveforms: Boolean = true,
    val smartSyncIntervalHours: Int = 6,
    val haMqtt: HaMqttConfig = HaMqttConfig(),
)

class SettingsStore(private val context: Context) {
    private object Keys {
        val SYNC_MODE = stringPreferencesKey("sync_mode")
        val INCLUDE_25HZ = booleanPreferencesKey("include_25hz")
        val SYNC_INTERVAL_HOURS = intPreferencesKey("sync_interval_hours")
        val HA_ENABLED = booleanPreferencesKey("ha_enabled")
        val HA_HOST = stringPreferencesKey("ha_host")
        val HA_PORT = intPreferencesKey("ha_port")
        val HA_USER = stringPreferencesKey("ha_user")
        val HA_PASS = stringPreferencesKey("ha_pass")
        val HA_PERSON = stringPreferencesKey("ha_person")
    }

    val settings: Flow<AppSettings> = context.dataStore.data.map { prefs ->
        val mode = prefs[Keys.SYNC_MODE]?.let {
            runCatching { SyncMode.valueOf(it) }.getOrNull()
        } ?: SyncMode.SMART_SYNC
        AppSettings(
            syncMode = mode,
            include25HzWaveforms = prefs[Keys.INCLUDE_25HZ] ?: true,
            smartSyncIntervalHours = prefs[Keys.SYNC_INTERVAL_HOURS] ?: 6,
            haMqtt = HaMqttConfig(
                enabled = prefs[Keys.HA_ENABLED] ?: false,
                host = prefs[Keys.HA_HOST] ?: "",
                port = prefs[Keys.HA_PORT] ?: 1883,
                username = prefs[Keys.HA_USER] ?: "",
                password = prefs[Keys.HA_PASS] ?: "",
                personName = prefs[Keys.HA_PERSON] ?: "",
            ),
        )
    }

    suspend fun current(): AppSettings = settings.first()

    suspend fun setSyncMode(mode: SyncMode) {
        context.dataStore.edit { it[Keys.SYNC_MODE] = mode.name }
    }

    suspend fun setInclude25Hz(enabled: Boolean) {
        context.dataStore.edit { it[Keys.INCLUDE_25HZ] = enabled }
    }

    suspend fun updateHaMqtt(config: HaMqttConfig) {
        context.dataStore.edit {
            it[Keys.HA_ENABLED] = config.enabled
            it[Keys.HA_HOST] = config.host.trim()
            it[Keys.HA_PORT] = config.port
            it[Keys.HA_USER] = config.username
            it[Keys.HA_PASS] = config.password
            it[Keys.HA_PERSON] = config.personName.trim()
        }
    }
}
