package io.github.ananthb.airsupply

import io.github.ananthb.airsupply.ha.HaMqttBridge
import io.github.ananthb.airsupply.sync.AirMiniParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class HaMqttBridgeTest {
    @Test
    fun parsesIsoDurationHoursMatchingAddon() {
        assertEquals(719.35, AirMiniParser.parseIsoDurationHours("PT2589645S")!!, 0.001)
        assertEquals(719.83, AirMiniParser.parseIsoDurationHours("PT2591392S")!!, 0.001)
    }

    @Test
    fun discoveryTopicsMatchAddonSchema() {
        val addr = "28:68:47:18:C2:78"
        val payload = HaMqttBridge.PublishPayload(
            address = addr,
            machineName = "Travel CPAP",
            personName = "Ananth",
            firmware = "SW03900.01.4.0.3.50927",
            therapyHours = 719.35,
            machineHours = 719.83,
            lastUsedIso = "2026-09-25T06:26:51.000Z",
            status = "Standby",
            mode = "AutoSet",
            respiratoryEvents = 3,
            averageLeak = 2.4,
            livePressure = null,
            liveLeak = null,
            connected = false,
            readAtIso = "2026-09-25T20:12:10+00:00",
        )
        val state = HaMqttBridge.buildStateJson(payload)
        assertEquals("off", state.getString("in_therapy"))
        assertEquals("off", state.getString("connected"))
        assertEquals("2026-09-25T06:26:51.000+00:00", state.getString("last_used"))

        val msgs = HaMqttBridge.buildDiscoveryMessages(payload, state).toMap()
        assertTrue(msgs.containsKey("homeassistant/sensor/airsupply_28_68_47_18_c2_78/therapy_hours/config"))
        assertTrue(msgs.containsKey("homeassistant/sensor/airsupply_28_68_47_18_c2_78/respiratory_events/config"))
        assertTrue(msgs.containsKey("homeassistant/binary_sensor/airsupply_28_68_47_18_c2_78/in_therapy/config"))
    }
}
