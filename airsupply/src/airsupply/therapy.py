"""AirMini logged-data, history, and live-stream signal helpers.

Pure data: protocol signal names, defensive summarizers for `LoggedData`
notification chunks, and sample extractors for `StreamData` notifications.
"""

import time

# Earliest timestamp accepted by AirMini firmware for full history.
TIME_EPOCH = "2008-01-01T00:00:00.000Z"

# Firmware cap per GetLoggedData RPC call (exceeding it returns -11002).
MAX_SIGNALS_PER_REQUEST = 6

# Default nightly summary signals (5 <= MAX_SIGNALS_PER_REQUEST, fits in one batch).
NIGHTLY_SIGNALS = (
    "TherapyOneMinutePeriodic-Leak",
    "TherapyOneMinutePeriodic-InspiratoryPressure",
    "UsageEvents-TherapyStatusEvent",
    "TherapyEvents-RespiratoryEvent",
    "SystemActivityEvents-FrequentActivityEvent",
)

# Default live-stream signals for StartStream.
STREAM_SIGNALS = (
    "InspiratoryPressure-50hz",
    "MaskPressure-100hz",
    "Leak-TwoSecond",
    "RemainingRampTime",
)

DEFAULT_SAMPLE_INTERVAL_MS = 40
DEFAULT_REPORT_INTERVAL_MS = 200

RESPIRATORY_EVENTS = (
    "Hypopnea",
    "ObstructiveApnea",
    "CentralApnea",
    "Apnea",
    "Rera",
)


def batches(signals, size=MAX_SIGNALS_PER_REQUEST):
    """Split a sequence of signal IDs into device-sized batches."""
    seq = list(signals)
    return [seq[i : i + size] for i in range(0, len(seq), size)]


def is_stream_end(payload):
    """True if a LoggedData notification explicitly signals end-of-stream."""
    if not isinstance(payload, dict):
        return False
    params = payload.get("params") if isinstance(payload.get("params"), dict) else payload
    for key in ("eof", "complete", "isLast", "done", "endOfData"):
        if params.get(key) is True:
            return True
    return False


def _numbers(values):
    out = []
    if isinstance(values, (int, float)) and not isinstance(values, bool):
        out.append(float(values))
    elif isinstance(values, list):
        for item in values:
            if isinstance(item, (int, float)) and not isinstance(item, bool):
                out.append(float(item))
            elif isinstance(item, dict):
                for k in ("value", "val", "v", "reading"):
                    v = item.get(k)
                    if isinstance(v, (int, float)) and not isinstance(v, bool):
                        out.append(float(v))
                        break
    return out


def summarize_logged_data(chunks):
    """Aggregate LoggedData notification payloads into a nightly summary.

    Firmware notification shapes can nest entries under `params.data`,
    `params.samples`, `params.events`, or directly under `params`. This parser
    walks defensively so unknown or partial shapes degrade gracefully.
    """
    event_counts = {}
    leaks = []
    pressures_1m = []
    pressures_25hz = []
    sample_count = 0
    has_25hz = False

    for chunk in chunks or ():
        if not isinstance(chunk, dict):
            continue
        params = chunk.get("params") if isinstance(chunk.get("params"), dict) else chunk
        data_id = str(params.get("dataId") or params.get("signal") or "")

        if "Diagnostic25HzPeriodic" in data_id:
            has_25hz = True

        # Collect nested items if present, otherwise inspect params itself.
        items = None
        for key in ("samples", "data", "events", "values", "records"):
            if key in params:
                items = params[key]
                break

        if "RespiratoryEvent" in data_id:
            entries = items if isinstance(items, list) else ([params] if "event" in params else [])
            for ev in entries:
                if isinstance(ev, dict):
                    kind = ev.get("event") or ev.get("type") or ev.get("name")
                    if isinstance(kind, str) and kind:
                        event_counts[kind] = event_counts.get(kind, 0) + 1
                elif isinstance(ev, str) and ev:
                    event_counts[ev] = event_counts.get(ev, 0) + 1
            continue

        if "Leak" in data_id:
            nums = _numbers(items if items is not None else params.get("value"))
            leaks.extend(nums)
            sample_count += len(nums)
            continue

        if "BlowerPressure" in data_id:
            nums = _numbers(items if items is not None else params.get("value"))
            pressures_25hz.extend(nums)
            sample_count += len(nums)
            continue

        if "Pressure" in data_id:
            nums = _numbers(items if items is not None else params.get("value"))
            pressures_1m.extend(nums)
            sample_count += len(nums)
            continue

        if isinstance(items, list):
            sample_count += len(items)

    out = {
        "chunk_count": len(chunks or ()),
        "sample_count": sample_count,
        "has_25hz": has_25hz,
        "respiratory_events": sum(event_counts.values()),
        "event_counts": event_counts,
    }
    if leaks:
        out["leak_average"] = round(sum(leaks) / len(leaks), 2)
        out["leak_max"] = round(max(leaks), 2)
    pressures = pressures_1m or pressures_25hz
    if pressures:
        out["pressure_average"] = round(sum(pressures) / len(pressures), 2)
        out["pressure_max"] = round(max(pressures), 2)
    return out


def extract_stream_sample(payload):
    """Extract normalized live metrics from a StreamData notification."""
    params = payload.get("params") if isinstance(payload, dict) and isinstance(payload.get("params"), dict) else (payload if isinstance(payload, dict) else {})
    sample = {"at": time.time(), "raw": payload}

    def _apply(signal_name, raw_val):
        nums = _numbers(raw_val)
        if not nums:
            return
        latest = round(nums[-1], 2)
        if "InspiratoryPressure" in signal_name:
            sample["live_pressure"] = latest
        elif "MaskPressure" in signal_name:
            sample["live_mask_pressure"] = latest
        elif "Leak" in signal_name:
            sample["live_leak"] = latest
        elif "RemainingRampTime" in signal_name:
            sample["remaining_ramp_time"] = latest

    # Shape 1: {"dataId": "...", "values": [...]}
    if isinstance(params.get("dataId"), str):
        val = params.get("values") if "values" in params else params.get("value")
        _apply(params["dataId"], val)

    # Shape 2: {"data": [{"dataId": "...", "values": [...]}, ...]}
    if isinstance(params.get("data"), list):
        for entry in params["data"]:
            if isinstance(entry, dict) and isinstance(entry.get("dataId"), str):
                val = entry.get("values") if "values" in entry else entry.get("value")
                _apply(entry["dataId"], val)

    # Shape 3: direct keyed fields like {"InspiratoryPressure-50hz": 8.4, ...}
    for sig in STREAM_SIGNALS:
        if sig in params:
            _apply(sig, params[sig])

    return sample
