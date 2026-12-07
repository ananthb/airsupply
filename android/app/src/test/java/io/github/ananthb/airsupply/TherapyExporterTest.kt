package io.github.ananthb.airsupply

import io.github.ananthb.airsupply.data.ExtractedSignals
import io.github.ananthb.airsupply.data.NightlySyncEntity
import io.github.ananthb.airsupply.data.ReadingEntity
import io.github.ananthb.airsupply.data.RespiratoryEventRecord
import io.github.ananthb.airsupply.data.TherapyExporter
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.charset.StandardCharsets

class TherapyExporterTest {

    @Test
    fun extractSignals_parsesWaveformsAndEventsAcrossFormats() {
        val chunks = JSONArray().apply {
            // params wrapper with numeric array
            put(
                JSONObject().put(
                    "params",
                    JSONObject()
                        .put("dataId", "Diagnostic25HzPeriodic-BlowerFlow")
                        .put("samples", JSONArray(listOf(12.5, -8.25, 0.0))),
                ).toString(),
            )
            // top-level signal with object elements using value/val/v/reading
            put(
                JSONObject()
                    .put("signal", "Diagnostic25HzPeriodic-BlowerPressure")
                    .put(
                        "values",
                        JSONArray()
                            .put(JSONObject().put("value", 8.5))
                            .put(JSONObject().put("val", 9.0))
                            .put(JSONObject().put("v", 9.5))
                            .put(JSONObject().put("reading", 10.0)),
                    ).toString(),
            )
            // 1-minute leak in records array
            put(
                JSONObject().put(
                    "params",
                    JSONObject()
                        .put("dataId", "TherapyOneMinutePeriodic-Leak")
                        .put("records", JSONArray(listOf(2.4, 3.1))),
                ).toString(),
            )
            // Respiratory events
            put(
                JSONObject().put(
                    "params",
                    JSONObject()
                        .put("dataId", "TherapyEvent-RespiratoryEvent")
                        .put(
                            "events",
                            JSONArray().put(
                                JSONObject()
                                    .put("type", "Hypopnea")
                                    .put("offsetSec", 42.5)
                                    .put("durationSec", 14.0),
                            ),
                        ),
                ).toString(),
            )
        }

        val extracted = TherapyExporter.extractSignals(chunks.toString())

        assertEquals(listOf(12.5f, -8.25f, 0.0f), extracted.flow25Hz)
        assertEquals(listOf(8.5f, 9.0f, 9.5f, 10.0f), extracted.pressure25Hz)
        assertEquals(listOf(2.4f, 3.1f), extracted.leak1m)
        assertEquals(1, extracted.events.size)
        assertEquals("Hypopnea", extracted.events[0].type)
        assertEquals(42.5, extracted.events[0].offsetSec, 1e-6)
        assertEquals(14.0, extracted.events[0].durationSec, 1e-6)
    }

    @Test
    fun buildEdfPlus_producesValidHeaderSamplesAndTalAnnotations() {
        val flowSamples = List(50) { idx -> (idx - 25) * 2.0f } // 2 seconds @ 25 Hz: -50..+48 L/min
        val pressureSamples = List(50) { 10.0f } // 2 seconds @ 25 Hz: 10 cmH2O
        val signals = ExtractedSignals(
            flow25Hz = flowSamples,
            pressure25Hz = pressureSamples,
            events = listOf(
                RespiratoryEventRecord(
                    type = "ObstructiveApnea",
                    offsetSec = 0.5,
                    durationSec = 10.0,
                ),
            ),
        )

        val syncedAt = 1_733_597_350_000L // 2024-12-07T18:49:10Z
        val edf = TherapyExporter.buildEdfPlus("Travel CPAP", syncedAt, signals)

        // 2 waveform channels + 1 EDF Annotations channel = 3 signals
        val ns = asciiSlice(edf, 252, 4).trim().toInt()
        assertEquals(3, ns)

        val headerBytes = asciiSlice(edf, 184, 8).trim().toInt()
        assertEquals(256 + ns * 256, headerBytes)

        val reserved = asciiSlice(edf, 192, 44).trim()
        assertEquals("EDF+C", reserved)

        val numRecords = asciiSlice(edf, 236, 8).trim().toInt()
        assertEquals(2, numRecords)

        val recordDuration = asciiSlice(edf, 244, 8).trim().toInt()
        assertEquals(1, recordDuration)

        // Signal labels
        assertEquals("Flow", asciiSlice(edf, 256, 16).trim())
        assertEquals("Pressure", asciiSlice(edf, 256 + 16, 16).trim())
        assertEquals("EDF Annotations", asciiSlice(edf, 256 + 32, 16).trim())

        // Read samples-per-record from signal header
        val sprOffset = 256 + ns * (16 + 80 + 8 + 8 + 8 + 8 + 8 + 80)
        val flowSpr = asciiSlice(edf, sprOffset, 8).trim().toInt()
        val pressSpr = asciiSlice(edf, sprOffset + 8, 8).trim().toInt()
        val annoSpr = asciiSlice(edf, sprOffset + 16, 8).trim().toInt()
        assertEquals(25, flowSpr)
        assertEquals(25, pressSpr)
        assertTrue(annoSpr >= 30)

        val recordBytes = (flowSpr + pressSpr + annoSpr) * 2
        assertEquals(headerBytes + numRecords * recordBytes, edf.size)

        // Decode 16-bit LE Flow samples from record 0 and verify physical values (-200..200)
        for (i in 0 until 25) {
            val pos = headerBytes + i * 2
            val lo = edf[pos].toInt() and 0xFF
            val hi = edf[pos + 1].toInt()
            val digital = (hi shl 8) or lo
            val physical = ((digital - (-32768)) / 65535.0) * (200.0 - (-200.0)) + (-200.0)
            assertEquals(flowSamples[i].toDouble(), physical, 0.02)
        }

        // Verify TAL annotation channel in record 0 contains timekeeping + event
        val talOffset = headerBytes + (flowSpr + pressSpr) * 2
        val talStr = String(edf, talOffset, annoSpr * 2, StandardCharsets.UTF_8)
        assertTrue(talStr.startsWith("+0\u0014\u0014\u0000"))
        assertTrue(talStr.contains("+0.5\u001510\u0014ObstructiveApnea\u0014"))
    }

    @Test
    fun buildEdfPlus_handlesEmptySignalsGracefully() {
        val edf = TherapyExporter.buildEdfPlus("CPAP", 1_733_597_350_000L, ExtractedSignals())

        val ns = asciiSlice(edf, 252, 4).trim().toInt()
        assertEquals(1, ns)
        assertEquals(512, asciiSlice(edf, 184, 8).trim().toInt())
        assertEquals("EDF+C", asciiSlice(edf, 192, 44).trim())
        assertEquals(1, asciiSlice(edf, 236, 8).trim().toInt())
        assertEquals("EDF Annotations", asciiSlice(edf, 256, 16).trim())

        val talStr = String(edf, 512, edf.size - 512, StandardCharsets.UTF_8)
        assertTrue(talStr.startsWith("+0\u0014\u0014\u0000"))
    }

    @Test
    fun buildCsv_outputsExpectedHeaderAndRows() {
        val signals = ExtractedSignals(
            flow25Hz = listOf(15.5f),
            leak1m = listOf(1.25f),
            events = listOf(RespiratoryEventRecord("CentralApnea", 30.0, 12.0)),
        )

        val csv = TherapyExporter.buildCsv(signals)
        val lines = csv.trim().lines()

        assertEquals("kind,signal,index,value,detail", lines[0])
        assertEquals("sample,Diagnostic25HzPeriodic-BlowerFlow,0,15.5,25Hz", lines[1])
        assertEquals("sample,TherapyOneMinutePeriodic-Leak,0,1.25,1m", lines[2])
        assertEquals("event,RespiratoryEvent,0,30,CentralApnea (12s)", lines[3])
    }

    @Test
    fun buildJson_serializesSyncReadingAndSignals() {
        val loggedJson = JSONArray().put(
            JSONObject().put(
                "params",
                JSONObject()
                    .put("dataId", "TherapyOneMinutePeriodic-Leak")
                    .put("samples", JSONArray(listOf(1.5, 2.0))),
            ).toString(),
        ).toString()

        val sync = NightlySyncEntity(
            id = 7L,
            address = "AA:BB:CC:DD:EE:FF",
            syncedAtMillis = 1_733_597_350_000L,
            fromIso = "2024-12-06T00:00:00Z",
            loggedDataJson = loggedJson,
            chunkCount = 1,
            respiratoryEvents = 2,
            averageLeak = 1.75,
            averagePressure = 9.5,
            included25Hz = false,
        )
        val reading = ReadingEntity(
            id = 3L,
            address = "AA:BB:CC:DD:EE:FF",
            recordedAtMillis = 1_733_597_350_000L,
            therapyHours = 7.25,
            machineHours = 120.5,
            therapyMode = "APAP",
            fgState = "Standby",
            lastUsedIso = "2024-12-07T07:00:00Z",
        )

        val root = JSONObject(TherapyExporter.buildJson(sync, reading))
        assertEquals("airsupply-therapy-export-v1", root.getString("format"))
        assertEquals("AA:BB:CC:DD:EE:FF", root.getString("address"))
        assertEquals(2, root.getJSONObject("summary").getInt("respiratoryEvents"))
        assertEquals(7.25, root.getJSONObject("reading").getDouble("therapyHours"), 1e-6)

        val leakArr = root.getJSONObject("signals").getJSONArray("leak1m")
        assertEquals(2, leakArr.length())
        assertEquals(1.5, leakArr.getDouble(0), 1e-6)
        assertEquals(2.0, leakArr.getDouble(1), 1e-6)
    }

    private fun asciiSlice(bytes: ByteArray, offset: Int, length: Int): String =
        String(bytes, offset, length, StandardCharsets.US_ASCII)
}
