package io.github.ananthb.airsupply.data

import android.content.Context
import android.content.Intent
import androidx.core.content.FileProvider
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.charset.StandardCharsets
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

data class RespiratoryEventRecord(
    val type: String,
    val offsetSec: Double,
    val durationSec: Double,
)

data class ExtractedSignals(
    val flow25Hz: List<Float> = emptyList(),
    val pressure25Hz: List<Float> = emptyList(),
    val pressure1m: List<Float> = emptyList(),
    val leak1m: List<Float> = emptyList(),
    val events: List<RespiratoryEventRecord> = emptyList(),
) {
    val has25Hz: Boolean
        get() = flow25Hz.isNotEmpty() || pressure25Hz.isNotEmpty()

    val hasAnyWaveforms: Boolean
        get() = flow25Hz.isNotEmpty() ||
            pressure25Hz.isNotEmpty() ||
            pressure1m.isNotEmpty() ||
            leak1m.isNotEmpty()
}

/**
 * Extracts therapy waveforms and respiratory events from persisted logged-data
 * payloads and exports them as EDF+ (for OSCAR / SleepHQ), CSV, or JSON.
 */
object TherapyExporter {
    private const val DIGITAL_MIN = -32768
    private const val DIGITAL_MAX = 32767
    private const val MIN_ANNOTATION_BYTES = 60

    private val EDF_RECORDING_DATE_FMT: DateTimeFormatter =
        DateTimeFormatter.ofPattern("dd-MMM-yyyy", Locale.US)
    private val EDF_START_DATE_FMT: DateTimeFormatter =
        DateTimeFormatter.ofPattern("dd.MM.yy", Locale.US)
    private val EDF_START_TIME_FMT: DateTimeFormatter =
        DateTimeFormatter.ofPattern("HH.mm.ss", Locale.US)
    private val FILENAME_TS_FMT: DateTimeFormatter =
        DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss", Locale.US)

    /**
     * Parses a JSONArray of raw LoggedData notification JSON strings (or objects)
     * into typed waveform series and respiratory event records.
     */
    fun extractSignals(loggedDataJson: String?): ExtractedSignals {
        if (loggedDataJson.isNullOrBlank()) return ExtractedSignals()
        val chunks = runCatching { JSONArray(loggedDataJson) }.getOrNull()
            ?: return ExtractedSignals()

        val flow25Hz = mutableListOf<Float>()
        val pressure25Hz = mutableListOf<Float>()
        val pressure1m = mutableListOf<Float>()
        val leak1m = mutableListOf<Float>()
        val events = mutableListOf<RespiratoryEventRecord>()

        for (i in 0 until chunks.length()) {
            val rawItem = chunks.opt(i) ?: continue
            val obj = when (rawItem) {
                is JSONObject -> rawItem
                is String -> runCatching { JSONObject(rawItem) }.getOrNull()
                else -> null
            } ?: continue

            val params = obj.optJSONObject("params") ?: obj
            val dataId = resolveDataId(params, obj)

            if (dataId.isNotBlank()) {
                routeContainer(dataId, params, flow25Hz, pressure25Hz, pressure1m, leak1m, events)
            } else {
                // Tolerate nested arrays of signal entries inside params.data
                val nested = params.optJSONArray("data") ?: params.optJSONArray("records")
                if (nested != null) {
                    for (j in 0 until nested.length()) {
                        val entry = nested.optJSONObject(j) ?: continue
                        val nestedId = resolveDataId(entry, params)
                        if (nestedId.isNotBlank()) {
                            routeContainer(
                                nestedId,
                                entry,
                                flow25Hz,
                                pressure25Hz,
                                pressure1m,
                                leak1m,
                                events,
                            )
                        }
                    }
                }
            }
        }

        return ExtractedSignals(
            flow25Hz = flow25Hz,
            pressure25Hz = pressure25Hz,
            pressure1m = pressure1m,
            leak1m = leak1m,
            events = events,
        )
    }

    private fun resolveDataId(primary: JSONObject, fallback: JSONObject): String {
        val candidates = listOf(
            primary.optString("dataId", ""),
            primary.optString("signal", ""),
            fallback.optString("dataId", ""),
            fallback.optString("signal", ""),
        )
        return candidates.firstOrNull { it.isNotBlank() && it != "null" } ?: ""
    }

    private fun routeContainer(
        dataId: String,
        container: JSONObject,
        flow25Hz: MutableList<Float>,
        pressure25Hz: MutableList<Float>,
        pressure1m: MutableList<Float>,
        leak1m: MutableList<Float>,
        events: MutableList<RespiratoryEventRecord>,
    ) {
        when {
            dataId == "Diagnostic25HzPeriodic-BlowerFlow" ||
                (dataId.contains("25Hz", ignoreCase = true) && dataId.contains("Flow", ignoreCase = true)) -> {
                extractNumericSamples(container, flow25Hz)
            }
            dataId == "Diagnostic25HzPeriodic-BlowerPressure" ||
                (dataId.contains("25Hz", ignoreCase = true) && dataId.contains("Pressure", ignoreCase = true)) -> {
                extractNumericSamples(container, pressure25Hz)
            }
            dataId == "TherapyOneMinutePeriodic-InspiratoryPressure" ||
                (!dataId.contains("25Hz", ignoreCase = true) && dataId.contains("Pressure", ignoreCase = true)) -> {
                extractNumericSamples(container, pressure1m)
            }
            dataId == "TherapyOneMinutePeriodic-Leak" ||
                dataId.contains("Leak", ignoreCase = true) -> {
                extractNumericSamples(container, leak1m)
            }
            dataId.contains("RespiratoryEvent", ignoreCase = true) -> {
                extractEventRecords(container, events)
            }
        }
    }

    private fun findSampleArray(container: JSONObject): JSONArray? =
        container.optJSONArray("samples")
            ?: container.optJSONArray("data")
            ?: container.optJSONArray("values")
            ?: container.optJSONArray("records")
            ?: container.optJSONArray("events")

    private fun extractNumericSamples(container: JSONObject, out: MutableList<Float>) {
        val arr = findSampleArray(container) ?: return
        for (i in 0 until arr.length()) {
            val elem = arr.opt(i) ?: continue
            val value = parseNumericElement(elem)
            if (value != null && !value.isNaN() && !value.isInfinite()) {
                out.add(value)
            }
        }
    }

    private fun parseNumericElement(elem: Any): Float? = when (elem) {
        is Number -> elem.toFloat()
        is String -> elem.toFloatOrNull()
        is JSONObject -> {
            val keys = arrayOf("value", "val", "v", "reading")
            var found: Float? = null
            for (k in keys) {
                if (elem.has(k) && !elem.isNull(k)) {
                    val d = elem.optDouble(k, Double.NaN)
                    if (!d.isNaN()) {
                        found = d.toFloat()
                        break
                    }
                }
            }
            found
        }
        else -> null
    }

    private fun extractEventRecords(
        container: JSONObject,
        out: MutableList<RespiratoryEventRecord>,
    ) {
        val arr = container.optJSONArray("events")
            ?: container.optJSONArray("records")
            ?: container.optJSONArray("samples")
            ?: container.optJSONArray("data")
            ?: container.optJSONArray("values")
            ?: return

        for (i in 0 until arr.length()) {
            when (val elem = arr.opt(i)) {
                is JSONObject -> {
                    val type = sequenceOf("type", "eventType", "kind", "name", "label")
                        .map { elem.optString(it, "") }
                        .firstOrNull { it.isNotBlank() && it != "null" }
                        ?: "RespiratoryEvent"

                    val offsetSec = firstFiniteDouble(
                        elem,
                        "offsetSec",
                        "offset",
                        "timestampSec",
                        "timeSec",
                        "t",
                    ) ?: firstFiniteDouble(elem, "offsetMs", "timeMs")?.div(1000.0)
                        ?: 0.0

                    val durationSec = firstFiniteDouble(
                        elem,
                        "durationSec",
                        "duration",
                        "dur",
                    ) ?: firstFiniteDouble(elem, "durationMs")?.div(1000.0)
                        ?: 0.0

                    out.add(
                        RespiratoryEventRecord(
                            type = type,
                            offsetSec = max(0.0, offsetSec),
                            durationSec = max(0.0, durationSec),
                        ),
                    )
                }
                is String -> {
                    if (elem.isNotBlank()) {
                        out.add(RespiratoryEventRecord(type = elem, offsetSec = 0.0, durationSec = 0.0))
                    }
                }
            }
        }
    }

    private fun firstFiniteDouble(obj: JSONObject, vararg keys: String): Double? {
        for (k in keys) {
            if (obj.has(k) && !obj.isNull(k)) {
                val v = obj.optDouble(k, Double.NaN)
                if (!v.isNaN() && !v.isInfinite()) return v
            }
        }
        return null
    }

    private data class EdfSignalSpec(
        val label: String,
        val transducer: String,
        val unit: String,
        val physMin: Double,
        val physMax: Double,
        val samplesPerRecord: Int,
        val samples: List<Float>,
    )

    /**
     * Builds a standards-compliant EDF+ binary file containing available therapy
     * waveforms and an EDF Annotations TAL channel for respiratory events.
     */
    fun buildEdfPlus(
        deviceName: String,
        syncedAtMillis: Long,
        signals: ExtractedSignals,
    ): ByteArray {
        val has25Hz = signals.has25Hz
        val has1m = signals.pressure1m.isNotEmpty() || signals.leak1m.isNotEmpty()

        val recordDurationSec = when {
            has25Hz -> 1
            has1m -> 60
            else -> 1
        }

        val waveSpecs = mutableListOf<EdfSignalSpec>()
        if (signals.flow25Hz.isNotEmpty()) {
            val (pMin, pMax) = computePhysicalRange(signals.flow25Hz, -200.0, 200.0)
            waveSpecs.add(
                EdfSignalSpec(
                    label = "Flow",
                    transducer = "CPAP flow sensor",
                    unit = "L/min",
                    physMin = pMin,
                    physMax = pMax,
                    samplesPerRecord = 25 * recordDurationSec,
                    samples = signals.flow25Hz,
                ),
            )
        }
        if (signals.pressure25Hz.isNotEmpty()) {
            val (pMin, pMax) = computePhysicalRange(signals.pressure25Hz, 0.0, 40.0)
            waveSpecs.add(
                EdfSignalSpec(
                    label = "Pressure",
                    transducer = "CPAP pressure sensor",
                    unit = "cmH2O",
                    physMin = pMin,
                    physMax = pMax,
                    samplesPerRecord = 25 * recordDurationSec,
                    samples = signals.pressure25Hz,
                ),
            )
        }
        if (signals.pressure1m.isNotEmpty()) {
            val expanded = if (recordDurationSec == 1) {
                repeatEach(signals.pressure1m, 60)
            } else {
                signals.pressure1m
            }
            val (pMin, pMax) = computePhysicalRange(expanded, 0.0, 40.0)
            waveSpecs.add(
                EdfSignalSpec(
                    label = "InspPressure",
                    transducer = "CPAP pressure sensor",
                    unit = "cmH2O",
                    physMin = pMin,
                    physMax = pMax,
                    samplesPerRecord = 1,
                    samples = expanded,
                ),
            )
        }
        if (signals.leak1m.isNotEmpty()) {
            val expanded = if (recordDurationSec == 1) {
                repeatEach(signals.leak1m, 60)
            } else {
                signals.leak1m
            }
            val (pMin, pMax) = computePhysicalRange(expanded, 0.0, 200.0)
            waveSpecs.add(
                EdfSignalSpec(
                    label = "Leak",
                    transducer = "CPAP leak estimate",
                    unit = "L/min",
                    physMin = pMin,
                    physMax = pMax,
                    samplesPerRecord = 1,
                    samples = expanded,
                ),
            )
        }

        val numRecords = max(
            1,
            waveSpecs.maxOfOrNull { spec ->
                ceil(spec.samples.size.toDouble() / spec.samplesPerRecord.toDouble()).toInt()
            } ?: 1,
        )

        // Group respiratory events into data records by onset time.
        val eventsByRecord = Array(numRecords) { mutableListOf<RespiratoryEventRecord>() }
        for (ev in signals.events) {
            val recIdx = (ev.offsetSec / recordDurationSec.toDouble()).toInt()
                .coerceIn(0, numRecords - 1)
            eventsByRecord[recIdx].add(ev)
        }

        // Build per-record TAL byte payloads so we know the fixed annotation channel width.
        val talPayloads = Array(numRecords) { recIdx ->
            buildRecordTalBytes(recIdx * recordDurationSec, eventsByRecord[recIdx])
        }
        val maxTalBytes = talPayloads.maxOfOrNull { it.size } ?: MIN_ANNOTATION_BYTES
        val rawAnnoBytes = max(MIN_ANNOTATION_BYTES, maxTalBytes)
        val annotationBytesPerRecord = if (rawAnnoBytes % 2 == 0) rawAnnoBytes else rawAnnoBytes + 1
        val annotationSamplesPerRecord = annotationBytesPerRecord / 2

        val ns = waveSpecs.size + 1 // +1 for mandatory EDF Annotations channel
        val headerBytes = 256 + ns * 256

        val startInstant = Instant.ofEpochMilli(syncedAtMillis).atZone(ZoneOffset.UTC)
        val recDateStr = EDF_RECORDING_DATE_FMT.format(startInstant).uppercase(Locale.US)
        val startDateStr = EDF_START_DATE_FMT.format(startInstant)
        val startTimeStr = EDF_START_TIME_FMT.format(startInstant)
        val equipCode = sanitizeEquipment(deviceName)

        val out = ByteArrayOutputStream(headerBytes + numRecords * annotationBytesPerRecord)

        // --- 256-byte fixed EDF+ header ---
        writeAscii(out, "0", 8)
        writeAscii(out, "X X X X", 80)
        writeAscii(out, "Startdate $recDateStr X X $equipCode", 80)
        writeAscii(out, startDateStr, 8)
        writeAscii(out, startTimeStr, 8)
        writeAscii(out, headerBytes.toString(), 8)
        writeAscii(out, "EDF+C", 44)
        writeAscii(out, numRecords.toString(), 8)
        writeAscii(out, recordDurationSec.toString(), 8)
        writeAscii(out, ns.toString(), 4)

        // --- ns * 256-byte interleaved signal headers ---
        // 1. Labels (16 bytes each)
        for (spec in waveSpecs) writeAscii(out, spec.label, 16)
        writeAscii(out, "EDF Annotations", 16)

        // 2. Transducer type (80 bytes each)
        for (spec in waveSpecs) writeAscii(out, spec.transducer, 80)
        writeAscii(out, "", 80)

        // 3. Physical dimension (8 bytes each)
        for (spec in waveSpecs) writeAscii(out, spec.unit, 8)
        writeAscii(out, "", 8)

        // 4. Physical minimum (8 bytes each)
        for (spec in waveSpecs) writeAscii(out, formatEdfNumber(spec.physMin, 8), 8)
        writeAscii(out, "-1", 8)

        // 5. Physical maximum (8 bytes each)
        for (spec in waveSpecs) writeAscii(out, formatEdfNumber(spec.physMax, 8), 8)
        writeAscii(out, "1", 8)

        // 6. Digital minimum (8 bytes each)
        for (i in 0 until ns) writeAscii(out, DIGITAL_MIN.toString(), 8)

        // 7. Digital maximum (8 bytes each)
        for (i in 0 until ns) writeAscii(out, DIGITAL_MAX.toString(), 8)

        // 8. Prefiltering (80 bytes each)
        for (i in 0 until ns) writeAscii(out, "", 80)

        // 9. Number of samples in each data record (8 bytes each)
        for (spec in waveSpecs) writeAscii(out, spec.samplesPerRecord.toString(), 8)
        writeAscii(out, annotationSamplesPerRecord.toString(), 8)

        // 10. Reserved (32 bytes each)
        for (i in 0 until ns) writeAscii(out, "", 32)

        // --- Data records ---
        for (recIdx in 0 until numRecords) {
            for (spec in waveSpecs) {
                val baseIdx = recIdx * spec.samplesPerRecord
                val span = spec.physMax - spec.physMin
                val digSpan = (DIGITAL_MAX - DIGITAL_MIN).toDouble()
                for (s in 0 until spec.samplesPerRecord) {
                    val idx = baseIdx + s
                    val sample = if (idx < spec.samples.size) spec.samples[idx].toDouble() else 0.0
                    val clamped = sample.coerceIn(spec.physMin, spec.physMax)
                    val ratio = if (span > 0.0) (clamped - spec.physMin) / span else 0.0
                    val digital = (DIGITAL_MIN + ratio * digSpan)
                        .roundToInt()
                        .coerceIn(DIGITAL_MIN, DIGITAL_MAX)
                    out.write(digital and 0xFF)
                    out.write((digital ushr 8) and 0xFF)
                }
            }
            val tal = talPayloads[recIdx]
            out.write(tal)
            val pad = annotationBytesPerRecord - tal.size
            for (p in 0 until pad) {
                out.write(0)
            }
        }

        return out.toByteArray()
    }

    /**
     * Builds a CSV export with columns `kind,signal,index,value,detail`.
     */
    fun buildCsv(signals: ExtractedSignals): String {
        val sb = StringBuilder()
        sb.append("kind,signal,index,value,detail\n")

        signals.flow25Hz.forEachIndexed { idx, v ->
            sb.append("sample,Diagnostic25HzPeriodic-BlowerFlow,")
                .append(idx).append(',')
                .append(formatDecimal(v.toDouble())).append(",25Hz\n")
        }
        signals.pressure25Hz.forEachIndexed { idx, v ->
            sb.append("sample,Diagnostic25HzPeriodic-BlowerPressure,")
                .append(idx).append(',')
                .append(formatDecimal(v.toDouble())).append(",25Hz\n")
        }
        signals.pressure1m.forEachIndexed { idx, v ->
            sb.append("sample,TherapyOneMinutePeriodic-InspiratoryPressure,")
                .append(idx).append(',')
                .append(formatDecimal(v.toDouble())).append(",1m\n")
        }
        signals.leak1m.forEachIndexed { idx, v ->
            sb.append("sample,TherapyOneMinutePeriodic-Leak,")
                .append(idx).append(',')
                .append(formatDecimal(v.toDouble())).append(",1m\n")
        }
        signals.events.forEachIndexed { idx, ev ->
            val detail = "${ev.type} (${formatDecimal(ev.durationSec)}s)"
            sb.append("event,RespiratoryEvent,")
                .append(idx).append(',')
                .append(formatDecimal(ev.offsetSec)).append(',')
                .append(escapeCsv(detail)).append('\n')
        }
        return sb.toString()
    }

    /**
     * Builds a structured JSON export combining nightly sync metadata, optional
     * device reading summary, and extracted signals/events.
     */
    fun buildJson(sync: NightlySyncEntity, reading: ReadingEntity?): String {
        val signals = extractSignals(sync.loggedDataJson)
        val root = JSONObject()
        root.put("format", "airsupply-therapy-export-v1")
        root.put("address", sync.address)
        root.put("syncedAtMillis", sync.syncedAtMillis)
        root.put("fromIso", sync.fromIso)

        val summary = JSONObject()
        summary.put("chunkCount", sync.chunkCount)
        summary.put("respiratoryEvents", sync.respiratoryEvents)
        summary.put("averageLeak", sync.averageLeak ?: JSONObject.NULL)
        summary.put("averagePressure", sync.averagePressure ?: JSONObject.NULL)
        summary.put("included25Hz", sync.included25Hz)
        root.put("summary", summary)

        if (reading != null) {
            val readingObj = JSONObject()
            readingObj.put("recordedAtMillis", reading.recordedAtMillis)
            readingObj.put("therapyHours", reading.therapyHours ?: JSONObject.NULL)
            readingObj.put("machineHours", reading.machineHours ?: JSONObject.NULL)
            readingObj.put("therapyMode", reading.therapyMode ?: JSONObject.NULL)
            readingObj.put("fgState", reading.fgState ?: JSONObject.NULL)
            readingObj.put("lastUsedIso", reading.lastUsedIso ?: JSONObject.NULL)
            root.put("reading", readingObj)
        }

        val sigObj = JSONObject()
        sigObj.put("flow25Hz", floatListToJsonArray(signals.flow25Hz))
        sigObj.put("pressure25Hz", floatListToJsonArray(signals.pressure25Hz))
        sigObj.put("pressure1m", floatListToJsonArray(signals.pressure1m))
        sigObj.put("leak1m", floatListToJsonArray(signals.leak1m))

        val eventsArr = JSONArray()
        for (ev in signals.events) {
            val evObj = JSONObject()
            evObj.put("type", ev.type)
            evObj.put("offsetSec", ev.offsetSec)
            evObj.put("durationSec", ev.durationSec)
            eventsArr.put(evObj)
        }
        sigObj.put("events", eventsArr)
        root.put("signals", sigObj)

        return root.toString(2)
    }

    /**
     * Generates a filesystem-safe export filename with UTC timestamp.
     */
    fun exportFilename(syncedAtMillis: Long, extension: String): String {
        val ts = FILENAME_TS_FMT.format(Instant.ofEpochMilli(syncedAtMillis).atZone(ZoneOffset.UTC))
        return "cpap_therapy_${ts}.${extension.trimStart('.')}"
    }

    /**
     * Writes export bytes to `cacheDir/exports/<filename>` and launches the Android
     * share sheet via [FileProvider].
     */
    fun shareExport(
        context: Context,
        filename: String,
        mimeType: String,
        bytes: ByteArray,
    ) {
        val exportsDir = File(context.cacheDir, "exports").apply { mkdirs() }
        val file = File(exportsDir, filename)
        file.writeBytes(bytes)
        val uri = FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            file,
        )
        val sendIntent = Intent(Intent.ACTION_SEND).apply {
            type = mimeType
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, filename)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        val chooser = Intent.createChooser(sendIntent, "Export therapy data").apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(chooser)
    }

    fun shareExportText(
        context: Context,
        filename: String,
        mimeType: String,
        content: String,
    ) {
        shareExport(context, filename, mimeType, content.toByteArray(StandardCharsets.UTF_8))
    }

    private fun computePhysicalRange(
        samples: List<Float>,
        defaultMin: Double,
        defaultMax: Double,
    ): Pair<Double, Double> {
        var minVal = defaultMin
        var maxVal = defaultMax
        for (s in samples) {
            val d = s.toDouble()
            if (d < minVal) minVal = floor(d)
            if (d > maxVal) maxVal = ceil(d)
        }
        if (maxVal <= minVal) {
            maxVal = minVal + 1.0
        }
        return minVal to maxVal
    }

    private fun repeatEach(values: List<Float>, factor: Int): List<Float> {
        val out = ArrayList<Float>(values.size * factor)
        for (v in values) {
            repeat(factor) { out.add(v) }
        }
        return out
    }

    private fun buildRecordTalBytes(
        recordStartSec: Int,
        events: List<RespiratoryEventRecord>,
    ): ByteArray {
        val sb = StringBuilder()
        // Time-keeping TAL required at the beginning of each EDF+ data record.
        sb.append('+').append(recordStartSec).append('\u0014').append('\u0014').append('\u0000')
        for (ev in events) {
            sb.append('+').append(formatDecimal(ev.offsetSec))
            if (ev.durationSec > 0.0) {
                sb.append('\u0015').append(formatDecimal(ev.durationSec))
            }
            sb.append('\u0014').append(sanitizeTalText(ev.type)).append('\u0014').append('\u0000')
        }
        return sb.toString().toByteArray(StandardCharsets.UTF_8)
    }

    private fun sanitizeTalText(text: String): String =
        text.replace('\u0014', ' ')
            .replace('\u0015', ' ')
            .replace('\u0000', ' ')
            .trim()
            .ifEmpty { "Event" }

    private fun sanitizeEquipment(deviceName: String): String {
        val cleaned = deviceName.trim()
            .replace(Regex("[^A-Za-z0-9._-]"), "_")
            .take(32)
        return cleaned.ifEmpty { "CPAP_Device" }
    }

    private fun writeAscii(out: ByteArrayOutputStream, text: String, width: Int) {
        val sb = StringBuilder(width)
        val limit = min(text.length, width)
        for (i in 0 until limit) {
            val ch = text[i]
            sb.append(if (ch.code in 0x20..0x7E) ch else ' ')
        }
        while (sb.length < width) {
            sb.append(' ')
        }
        out.write(sb.toString().toByteArray(StandardCharsets.US_ASCII))
    }

    private fun formatEdfNumber(value: Double, width: Int): String {
        val asLong = value.toLong()
        val raw = if (value == asLong.toDouble()) {
            asLong.toString()
        } else {
            String.format(Locale.US, "%.2f", value).trimEnd('0').trimEnd('.')
        }
        return raw.take(width)
    }

    private fun formatDecimal(value: Double): String {
        val asLong = value.toLong()
        return if (value == asLong.toDouble()) {
            asLong.toString()
        } else {
            String.format(Locale.US, "%.3f", value).trimEnd('0').trimEnd('.')
        }
    }

    private fun escapeCsv(text: String): String {
        return if (text.contains(',') || text.contains('"') || text.contains('\n')) {
            "\"${text.replace("\"", "\"\"")}\""
        } else {
            text
        }
    }

    private fun floatListToJsonArray(values: List<Float>): JSONArray {
        val arr = JSONArray()
        for (v in values) {
            arr.put(v.toDouble())
        }
        return arr
    }
}
