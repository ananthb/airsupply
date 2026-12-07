package io.github.ananthb.airsupply.sync

import org.json.JSONObject
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import kotlin.math.round

object AirMiniParser {
    private val DURATION = Regex("""P(?:(\d+)D)?T(?:(\d+)H)?(?:(\d+)M)?(?:(\d+(?:\.\d+)?)S)?""")

    fun parseIsoDurationHours(raw: String?): Double? {
        if (raw.isNullOrBlank()) return null
        val m = DURATION.matchEntire(raw) ?: return null
        val d = m.groupValues[1].toDoubleOrNull() ?: 0.0
        val h = m.groupValues[2].toDoubleOrNull() ?: 0.0
        val min = m.groupValues[3].toDoubleOrNull() ?: 0.0
        val s = m.groupValues[4].toDoubleOrNull() ?: 0.0
        if (d == 0.0 && h == 0.0 && min == 0.0 && s == 0.0 && m.groupValues.drop(1).all { it.isEmpty() }) {
            return null
        }
        val totalHours = (d * 86400.0 + h * 3600.0 + min * 60.0 + s) / 3600.0
        return round(totalHours * 100.0) / 100.0
    }

    fun nowIsoUtc(): String = DateTimeFormatter.ISO_OFFSET_DATE_TIME.format(
        OffsetDateTime.ofInstant(Instant.now(), ZoneOffset.UTC),
    )

    data class ParsedSnapshot(
        val firmware: String?,
        val therapyHours: Double?,
        val machineHours: Double?,
        val lastUsedIso: String?,
        val fgState: String?,
        val therapyMode: String?,
    )

    fun parseSnapshot(
        versionJson: String?,
        settingsJson: String?,
        metricsJson: String?,
    ): ParsedSnapshot {
        val fw = versionJson?.let { runCatching { JSONObject(it) }.getOrNull() }
            ?.optJSONObject("FlowGenerator")
            ?.optJSONObject("IdentificationProfiles")
            ?.optJSONObject("Software")
            ?.optString("ApplicationIdentifier")
            ?.takeIf { it.isNotBlank() }

        val metricsObj = metricsJson?.let { runCatching { JSONObject(it) }.getOrNull() }
            ?.let { it.optJSONObject("MachineMetrics") ?: it }
        val therapyHours = parseIsoDurationHours(metricsObj?.optString("TherapyRunMeter"))
        val machineHours = parseIsoDurationHours(metricsObj?.optString("MachineRunMeter"))
        val lastUsedIso = metricsObj?.optString("LastTherapyUseDateTime")?.takeIf { it.isNotBlank() && it != "null" }

        val settingsObj = settingsJson?.let { runCatching { JSONObject(it) }.getOrNull() }
        val fgState = settingsObj?.optString("FGState")?.takeIf { it.isNotBlank() }
        val activeProfileName = settingsObj?.optString("ActiveTherapyProfile")
        val activeProfile = if (!activeProfileName.isNullOrBlank()) {
            settingsObj.optJSONObject("TherapyProfiles")?.optJSONObject(activeProfileName)
        } else {
            null
        }
        val therapyMode = activeProfile?.optString("TherapyMode")?.takeIf { it.isNotBlank() }

        return ParsedSnapshot(
            firmware = fw,
            therapyHours = therapyHours,
            machineHours = machineHours,
            lastUsedIso = lastUsedIso,
            fgState = fgState,
            therapyMode = therapyMode,
        )
    }
}
