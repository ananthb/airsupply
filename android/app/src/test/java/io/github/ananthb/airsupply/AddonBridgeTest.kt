package io.github.ananthb.airsupply

import io.github.ananthb.airsupply.sync.AddonBridge
import io.github.ananthb.airsupply.sync.AirMiniParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AddonBridgeTest {
    @Test
    fun parsesIsoDurationHoursMatchingAddon() {
        assertEquals(719.35, AirMiniParser.parseIsoDurationHours("PT2589645S")!!, 0.001)
        assertEquals(719.83, AirMiniParser.parseIsoDurationHours("PT2591392S")!!, 0.001)
    }

    @Test
    fun buildsPairRequestJson() {
        val req = AddonBridge.buildPairRequestJson("ABCD-1234", "Pixel 9")
        assertEquals("ABCD-1234", req.getString("code"))
        assertEquals("Pixel 9", req.getString("name"))
    }

    @Test
    fun buildsUploadJsonMatchingAddonEndpoint() {
        val payload = AddonBridge.UploadPayload(
            address = "28:68:47:18:C2:78",
            name = "Travel CPAP",
            readAtIso = "2026-12-07T12:00:00+00:00",
            connected = false,
            settingsJson = """{"FGState":"Standby"}""",
            metricsJson = """{"MachineMetrics":{"TherapyRunMeter":"PT2589645S"}}""",
            historyJson = """{"changes":[]}""",
            loggedChunks = listOf("""{"method":"LoggedData","params":{"dataId":"TherapyOneMinutePeriodic-Leak","samples":[2.0,4.0]}}"""),
            fromIso = "2008-01-01T00:00:00.000Z",
            livePressure = 8.4,
            liveLeak = 2.1,
            streaming = true,
        )
        val body = AddonBridge.buildUploadJson(payload)
        assertEquals("28:68:47:18:C2:78", body.getString("address"))
        assertEquals("Travel CPAP", body.getString("name"))
        assertTrue(body.getJSONObject("results").getJSONObject("Settings").getBoolean("ok"))
        assertEquals(1, body.getJSONArray("logged_chunks").length())
        assertEquals(8.4, body.getJSONObject("live_sample").getDouble("live_pressure"), 0.001)
        assertTrue(body.getBoolean("streaming"))
    }
}
