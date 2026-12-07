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
     * Opt-in Foreground Service holding RFCOMM open overnight.
     * Records live 50/100 Hz StartStream data and real-time in_therapy state,
     * at higher battery cost.
     */
    ALL_NIGHT_CONNECTED,
}

/**
 * Opt-in direct HTTP upload to an AirSupply Home Assistant add-on instance
 * over LAN or Tailscale (e.g. `http://homeassistant.local:8099`).
 */
data class AddonSyncConfig(
    val enabled: Boolean = false,
    val baseUrl: String = "",
    val bearerToken: String = "",
    val clientId: String = "",
)

data class AppSettings(
    val syncMode: SyncMode = SyncMode.SMART_SYNC,
    val include25HzWaveforms: Boolean = true,
    val smartSyncIntervalHours: Int = 6,
    val addonSync: AddonSyncConfig = AddonSyncConfig(),
)

class SettingsStore(private val context: Context) {
    private object Keys {
        val SYNC_MODE = stringPreferencesKey("sync_mode")
        val INCLUDE_25HZ = booleanPreferencesKey("include_25hz")
        val SYNC_INTERVAL_HOURS = intPreferencesKey("sync_interval_hours")
        val ADDON_ENABLED = booleanPreferencesKey("addon_enabled")
        val ADDON_URL = stringPreferencesKey("addon_url")
        val ADDON_TOKEN = stringPreferencesKey("addon_token")
        val ADDON_CLIENT_ID = stringPreferencesKey("addon_client_id")
    }

    val settings: Flow<AppSettings> = context.dataStore.data.map { prefs ->
        val mode = prefs[Keys.SYNC_MODE]?.let {
            runCatching { SyncMode.valueOf(it) }.getOrNull()
        } ?: SyncMode.SMART_SYNC
        AppSettings(
            syncMode = mode,
            include25HzWaveforms = prefs[Keys.INCLUDE_25HZ] ?: true,
            smartSyncIntervalHours = prefs[Keys.SYNC_INTERVAL_HOURS] ?: 6,
            addonSync = AddonSyncConfig(
                enabled = prefs[Keys.ADDON_ENABLED] ?: false,
                baseUrl = prefs[Keys.ADDON_URL] ?: "",
                bearerToken = prefs[Keys.ADDON_TOKEN] ?: "",
                clientId = prefs[Keys.ADDON_CLIENT_ID] ?: "",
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

    suspend fun updateAddonSync(config: AddonSyncConfig) {
        context.dataStore.edit {
            it[Keys.ADDON_ENABLED] = config.enabled
            it[Keys.ADDON_URL] = config.baseUrl.trim().trimEnd('/')
            it[Keys.ADDON_TOKEN] = config.bearerToken.trim()
            it[Keys.ADDON_CLIENT_ID] = config.clientId.trim()
        }
    }
}
