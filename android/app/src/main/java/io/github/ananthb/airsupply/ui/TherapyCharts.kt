package io.github.ananthb.airsupply.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import io.github.ananthb.airsupply.data.NightlySyncEntity
import io.github.ananthb.airsupply.data.ReadingEntity
import io.github.ananthb.airsupply.data.RespiratoryEventRecord
import io.github.ananthb.airsupply.data.TherapyExporter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

private enum class TrendMetric(val label: String, val unit: String) {
    HOURS("Hours", "h"),
    EVENTS("Events", ""),
    LEAK("Avg Leak", "L/min"),
    PRESSURE("Avg Pressure", "cmH₂O"),
}

private enum class WaveformWindow(val label: String, val seconds: Float?) {
    SEC_30("30s", 30f),
    MIN_2("2m", 120f),
    MIN_10("10m", 600f),
    ALL("All", null),
}

private data class TrendPoint(
    val dateLabel: String,
    val value: Float,
)

@Composable
fun NightlyTrendChart(
    readings: List<ReadingEntity>,
    syncs: List<NightlySyncEntity>,
    modifier: Modifier = Modifier,
) {
    var selectedMetric by remember { mutableStateOf(TrendMetric.HOURS) }
    val dateFmt = remember { SimpleDateFormat("MMM d", Locale.getDefault()) }

    val points = remember(selectedMetric, readings, syncs) {
        when (selectedMetric) {
            TrendMetric.HOURS -> readings
                .filter { it.therapyHours != null }
                .take(14)
                .reversed()
                .map { TrendPoint(dateFmt.format(Date(it.recordedAtMillis)), it.therapyHours!!.toFloat()) }

            TrendMetric.EVENTS -> syncs
                .take(14)
                .reversed()
                .map { TrendPoint(dateFmt.format(Date(it.syncedAtMillis)), it.respiratoryEvents.toFloat()) }

            TrendMetric.LEAK -> syncs
                .filter { it.averageLeak != null }
                .take(14)
                .reversed()
                .map { TrendPoint(dateFmt.format(Date(it.syncedAtMillis)), it.averageLeak!!.toFloat()) }

            TrendMetric.PRESSURE -> syncs
                .filter { it.averagePressure != null }
                .take(14)
                .reversed()
                .map { TrendPoint(dateFmt.format(Date(it.syncedAtMillis)), it.averagePressure!!.toFloat()) }
        }
    }

    val barColor = MaterialTheme.colorScheme.primary
    val lowComplianceColor = MaterialTheme.colorScheme.tertiary
    val goalLineColor = MaterialTheme.colorScheme.secondary
    val gridColor = MaterialTheme.colorScheme.outlineVariant

    Card(modifier = modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                "Therapy trends (last 14 sessions)",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
            )

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                TrendMetric.entries.forEach { metric ->
                    FilterChip(
                        selected = selectedMetric == metric,
                        onClick = { selectedMetric = metric },
                        label = { Text(metric.label) },
                    )
                }
            }

            if (points.isEmpty()) {
                Text(
                    "No data recorded for ${selectedMetric.label.lowercase(Locale.getDefault())} yet.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                val rawMax = points.maxOf { it.value }
                val chartMax = when (selectedMetric) {
                    TrendMetric.HOURS -> max(8f, ceil(rawMax))
                    TrendMetric.EVENTS -> max(5f, ceil(rawMax * 1.15f))
                    TrendMetric.LEAK -> max(24f, ceil(rawMax * 1.15f))
                    TrendMetric.PRESSURE -> max(20f, ceil(rawMax * 1.15f))
                }
                val chartMin = 0f

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(140.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    // Y-axis min / mid / max labels
                    Column(
                        modifier = Modifier
                            .width(44.dp)
                            .fillMaxHeight(),
                        verticalArrangement = Arrangement.SpaceBetween,
                        horizontalAlignment = Alignment.End,
                    ) {
                        Text(
                            formatAxisValue(chartMax),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Text(
                            formatAxisValue((chartMax + chartMin) / 2f),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Text(
                            formatAxisValue(chartMin),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }

                    Spacer(Modifier.width(8.dp))

                    Canvas(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxHeight(),
                    ) {
                        val w = size.width
                        val h = size.height
                        if (w <= 0f || h <= 0f) return@Canvas

                        // Horizontal guide lines (top, middle, bottom)
                        val strokePx = 1.dp.toPx()
                        listOf(0f, 0.5f, 1f).forEach { frac ->
                            val y = h * frac
                            drawLine(
                                color = gridColor,
                                start = Offset(0f, y),
                                end = Offset(w, y),
                                strokeWidth = strokePx,
                            )
                        }

                        // Bars
                        val count = points.size
                        val slotWidth = w / count.toFloat()
                        val gap = (slotWidth * 0.24f).coerceIn(2.dp.toPx(), 10.dp.toPx())
                        val barWidth = (slotWidth - gap).coerceAtLeast(3.dp.toPx())
                        val corner = CornerRadius(3.dp.toPx(), 3.dp.toPx())

                        points.forEachIndexed { idx, pt ->
                            val norm = ((pt.value - chartMin) / (chartMax - chartMin)).coerceIn(0f, 1f)
                            val barHeight = (norm * h).coerceAtLeast(if (pt.value > 0f) 2.dp.toPx() else 0f)
                            val left = idx * slotWidth + (slotWidth - barWidth) / 2f
                            val top = h - barHeight
                            val color = if (selectedMetric == TrendMetric.HOURS && pt.value < 4f) {
                                lowComplianceColor
                            } else {
                                barColor
                            }
                            drawRoundRect(
                                color = color,
                                topLeft = Offset(left, top),
                                size = Size(barWidth, barHeight),
                                cornerRadius = corner,
                            )
                        }

                        // Dashed 4-hour compliance goal line for Hours metric
                        if (selectedMetric == TrendMetric.HOURS && chartMax >= 4f) {
                            val goalY = h - (4f / chartMax) * h
                            drawLine(
                                color = goalLineColor,
                                start = Offset(0f, goalY),
                                end = Offset(w, goalY),
                                strokeWidth = 1.5.dp.toPx(),
                                pathEffect = PathEffect.dashPathEffect(floatArrayOf(10f, 8f), 0f),
                            )
                        }
                    }
                }

                // X-axis date ticks (first, middle, last)
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 52.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        points.first().dateLabel,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    if (points.size >= 3) {
                        Text(
                            points[points.size / 2].dateLabel,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    if (points.size >= 2) {
                        Text(
                            points.last().dateLabel,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }

                val latest = points.last().value
                val avg = points.map { it.value }.average().toFloat()
                val unitSuffix = if (selectedMetric.unit.isNotEmpty()) " ${selectedMetric.unit}" else ""
                val goalNote = if (selectedMetric == TrendMetric.HOURS) " · Dashed line: 4h goal" else ""
                Text(
                    "Latest: ${formatMetricValue(latest)}$unitSuffix · Avg: ${formatMetricValue(avg)}$unitSuffix$goalNote",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
fun WaveformViewerCard(
    sync: NightlySyncEntity,
    modifier: Modifier = Modifier,
) {
    val signals = remember(sync.id) { TherapyExporter.extractSignals(sync.loggedDataJson) }

    var selectedWindow by remember(sync.id) { mutableStateOf(WaveformWindow.ALL) }
    var windowStartSec by remember(sync.id) { mutableFloatStateOf(0f) }

    val totalDurationSec = remember(signals) {
        val flowDur = signals.flow25Hz.size / 25f
        val press25Dur = signals.pressure25Hz.size / 25f
        val press1mDur = signals.pressure1m.size * 60f
        val leak1mDur = signals.leak1m.size * 60f
        val eventDur = signals.events.maxOfOrNull { (it.offsetSec + it.durationSec).toFloat() } ?: 0f
        maxOf(flowDur, press25Dur, press1mDur, leak1mDur, eventDur)
    }

    val effectiveWindowSec = when (val w = selectedWindow.seconds) {
        null -> totalDurationSec.coerceAtLeast(1f)
        else -> min(w, totalDurationSec.coerceAtLeast(1f))
    }
    val maxStartSec = (totalDurationSec - effectiveWindowSec).coerceAtLeast(0f)
    val clampedStartSec = windowStartSec.coerceIn(0f, maxStartSec)
    val windowEndSec = clampedStartSec + effectiveWindowSec

    Card(
        modifier = modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f),
        ),
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                "Waveforms & events",
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
            )

            if (!signals.has25Hz) {
                Text(
                    "No 25 Hz waveforms in this sync — enable 25 Hz waveforms in Settings",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            if (!signals.hasAnyWaveforms && signals.events.isEmpty()) {
                Text(
                    "No waveform or event samples stored for this sync.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                return@Column
            }

            // Window-length selector chips
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                WaveformWindow.entries.forEach { win ->
                    FilterChip(
                        selected = selectedWindow == win,
                        onClick = {
                            selectedWindow = win
                            if (win == WaveformWindow.ALL) {
                                windowStartSec = 0f
                            }
                        },
                        label = { Text(win.label) },
                    )
                }
            }

            // Horizontal scrubber when zoomed in
            if (selectedWindow.seconds != null && maxStartSec > 0f) {
                Column {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(
                            "Window: ${formatDurationSec(clampedStartSec)} – ${formatDurationSec(windowEndSec)}",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Text(
                            "Total: ${formatDurationSec(totalDurationSec)}",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Slider(
                        value = clampedStartSec,
                        onValueChange = { windowStartSec = it },
                        valueRange = 0f..maxStartSec,
                    )
                }
            }

            if (signals.flow25Hz.isNotEmpty()) {
                WaveformTraceCanvas(
                    title = "Blower Flow (25 Hz, L/min)",
                    samples = signals.flow25Hz,
                    sampleRateHz = 25f,
                    windowStartSec = clampedStartSec,
                    windowEndSec = windowEndSec,
                    events = signals.events,
                    traceColor = MaterialTheme.colorScheme.primary,
                    eventColor = MaterialTheme.colorScheme.error,
                )
            }

            if (signals.pressure25Hz.isNotEmpty()) {
                WaveformTraceCanvas(
                    title = "Pressure (25 Hz, cmH₂O)",
                    samples = signals.pressure25Hz,
                    sampleRateHz = 25f,
                    windowStartSec = clampedStartSec,
                    windowEndSec = windowEndSec,
                    events = signals.events,
                    traceColor = MaterialTheme.colorScheme.secondary,
                    eventColor = MaterialTheme.colorScheme.error,
                )
            } else if (signals.pressure1m.isNotEmpty()) {
                WaveformTraceCanvas(
                    title = "Pressure (1 min, cmH₂O)",
                    samples = signals.pressure1m,
                    sampleRateHz = 1f / 60f,
                    windowStartSec = clampedStartSec,
                    windowEndSec = windowEndSec,
                    events = signals.events,
                    traceColor = MaterialTheme.colorScheme.secondary,
                    eventColor = MaterialTheme.colorScheme.error,
                )
            }

            if (signals.leak1m.isNotEmpty()) {
                WaveformTraceCanvas(
                    title = "Leak (1 min, L/min)",
                    samples = signals.leak1m,
                    sampleRateHz = 1f / 60f,
                    windowStartSec = clampedStartSec,
                    windowEndSec = windowEndSec,
                    events = signals.events,
                    traceColor = MaterialTheme.colorScheme.tertiary,
                    eventColor = MaterialTheme.colorScheme.error,
                )
            }

            if (signals.events.isNotEmpty()) {
                val eventTypes = signals.events
                    .groupingBy { it.type }
                    .eachCount()
                    .entries
                    .joinToString(", ") { "${it.key}: ${it.value}" }
                Text(
                    "Events (${signals.events.size}): $eventTypes",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
        }
    }
}

@Composable
private fun WaveformTraceCanvas(
    title: String,
    samples: List<Float>,
    sampleRateHz: Float,
    windowStartSec: Float,
    windowEndSec: Float,
    events: List<RespiratoryEventRecord>,
    traceColor: Color,
    eventColor: Color,
) {
    val gridColor = MaterialTheme.colorScheme.outlineVariant
    val windowSpanSec = (windowEndSec - windowStartSec).coerceAtLeast(1e-3f)

    val startIdx = floor(windowStartSec * sampleRateHz).toInt().coerceIn(0, max(0, samples.size - 1))
    val endIdx = ceil(windowEndSec * sampleRateHz).toInt().coerceIn(startIdx + 1, samples.size)
    val visibleCount = (endIdx - startIdx).coerceAtLeast(1)

    // Compute visible min/max for scaling and display
    var minVal = Float.POSITIVE_INFINITY
    var maxVal = Float.NEGATIVE_INFINITY
    for (i in startIdx until endIdx) {
        val v = samples[i]
        if (v < minVal) minVal = v
        if (v > maxVal) maxVal = v
    }
    if (!minVal.isFinite() || !maxVal.isFinite()) {
        minVal = 0f
        maxVal = 1f
    }
    val paddedMin = if (maxVal - minVal < 1e-3f) minVal - 1f else minVal
    val paddedMax = if (maxVal - minVal < 1e-3f) maxVal + 1f else maxVal
    val range = paddedMax - paddedMin

    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(title, style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Medium)
            Text(
                "${formatMetricValue(minVal)} – ${formatMetricValue(maxVal)}",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        Canvas(
            modifier = Modifier
                .fillMaxWidth()
                .height(84.dp),
        ) {
            val w = size.width
            val h = size.height
            if (w <= 0f || h <= 0f) return@Canvas

            // Subtle horizontal grid lines
            val gridStroke = 1.dp.toPx()
            listOf(0f, 0.5f, 1f).forEach { frac ->
                val y = h * frac
                drawLine(
                    color = gridColor,
                    start = Offset(0f, y),
                    end = Offset(w, y),
                    strokeWidth = gridStroke,
                )
            }

            // Vertical tick markers for respiratory events in this window
            val tickStroke = 1.5.dp.toPx()
            for (ev in events) {
                val evSec = ev.offsetSec.toFloat()
                if (evSec in windowStartSec..windowEndSec) {
                    val x = ((evSec - windowStartSec) / windowSpanSec) * w
                    drawLine(
                        color = eventColor.copy(alpha = 0.75f),
                        start = Offset(x, 0f),
                        end = Offset(x, h),
                        strokeWidth = tickStroke,
                    )
                }
            }

            // Downsample stride to keep Canvas drawing fast on multi-hour 25 Hz recordings
            val maxPoints = 400
            val step = max(1, visibleCount / maxPoints)
            val path = Path()
            var started = false
            var idx = startIdx
            while (idx < endIdx) {
                val tSec = idx / sampleRateHz
                val x = (((tSec - windowStartSec) / windowSpanSec) * w).coerceIn(0f, w)
                val yNorm = ((samples[idx] - paddedMin) / range).coerceIn(0f, 1f)
                val y = h - yNorm * h
                if (!started) {
                    path.moveTo(x, y)
                    started = true
                } else {
                    path.lineTo(x, y)
                }
                idx += step
            }

            if (started) {
                drawPath(
                    path = path,
                    color = traceColor,
                    style = Stroke(width = 1.75.dp.toPx()),
                )
            }
        }
    }
}

private fun formatAxisValue(value: Float): String {
    val rounded = value.toInt()
    return if (value == rounded.toFloat()) {
        rounded.toString()
    } else {
        String.format(Locale.getDefault(), "%.1f", value)
    }
}

private fun formatMetricValue(value: Float): String =
    String.format(Locale.getDefault(), "%.1f", value)

private fun formatDurationSec(totalSeconds: Float): String {
    val secs = totalSeconds.toInt().coerceAtLeast(0)
    val h = secs / 3600
    val m = (secs % 3600) / 60
    val s = secs % 60
    return if (h > 0) {
        String.format(Locale.US, "%d:%02d:%02d", h, m, s)
    } else {
        String.format(Locale.US, "%02d:%02d", m, s)
    }
}
