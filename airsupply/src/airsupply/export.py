"""OSCAR / SleepHQ export builders (EDF+, CSV, JSON) for AirMini logged data."""

import csv
import datetime
import io
import json
import math
import struct

from . import entities

_EDF_DIG_MIN = -32768
_EDF_DIG_MAX = 32767
_MONTHS = (
    "JAN", "FEB", "MAR", "APR", "MAY", "JUN",
    "JUL", "AUG", "SEP", "OCT", "NOV", "DEC",
)


def _extract_floats(items, fallback=None):
    out = []
    source = items if items is not None else fallback
    if isinstance(source, (int, float)) and not isinstance(source, bool):
        out.append(float(source))
    elif isinstance(source, list):
        for item in source:
            if isinstance(item, (int, float)) and not isinstance(item, bool):
                out.append(float(item))
            elif isinstance(item, dict):
                for key in ("value", "val", "v", "reading"):
                    val = item.get(key)
                    if isinstance(val, (int, float)) and not isinstance(val, bool):
                        out.append(float(val))
                        break
    return out


def _first_number(mapping, keys):
    for key in keys:
        val = mapping.get(key)
        if isinstance(val, (int, float)) and not isinstance(val, bool):
            return float(val)
    return None


def extract_signals(chunks: list[dict]) -> dict:
    """Parse raw LoggedData notification chunks into structured signal arrays."""
    flow_25hz: list[float] = []
    pressure_25hz: list[float] = []
    pressure_1m: list[float] = []
    leak_1m: list[float] = []
    events: list[dict] = []
    other: dict[str, list[float]] = {}

    for chunk in chunks or ():
        if not isinstance(chunk, dict):
            continue
        params = chunk.get("params") if isinstance(chunk.get("params"), dict) else chunk
        data_id = str(params.get("dataId") or params.get("signal") or "")

        items = None
        for key in ("samples", "data", "values", "records", "events"):
            if key in params:
                items = params[key]
                break

        if "RespiratoryEvent" in data_id:
            if isinstance(items, list):
                entries = items
            elif any(k in params for k in ("event", "type", "name")):
                entries = [params]
            else:
                entries = []

            for entry in entries:
                if isinstance(entry, dict):
                    ev_type = entry.get("event") or entry.get("type") or entry.get("name")
                    if not isinstance(ev_type, str) or not ev_type:
                        continue
                    offset = _first_number(
                        entry,
                        ("offset_sec", "offset", "offsetSec", "time", "timestamp_sec", "t"),
                    )
                    duration = _first_number(
                        entry,
                        ("duration_sec", "duration", "durationSec", "dur"),
                    )
                    events.append({
                        "type": ev_type,
                        "offset_sec": offset,
                        "duration_sec": duration if duration is not None else 10.0,
                    })
                elif isinstance(entry, str) and entry:
                    events.append({
                        "type": entry,
                        "offset_sec": None,
                        "duration_sec": 10.0,
                    })
            continue

        nums = _extract_floats(items, params.get("value"))
        if not nums:
            continue

        if data_id == "Diagnostic25HzPeriodic-BlowerFlow" or "BlowerFlow" in data_id:
            flow_25hz.extend(nums)
        elif data_id == "Diagnostic25HzPeriodic-BlowerPressure" or "BlowerPressure" in data_id:
            pressure_25hz.extend(nums)
        elif data_id == "TherapyOneMinutePeriodic-InspiratoryPressure" or "InspiratoryPressure" in data_id:
            pressure_1m.extend(nums)
        elif data_id == "TherapyOneMinutePeriodic-Leak" or "Leak" in data_id:
            leak_1m.extend(nums)
        elif data_id:
            other.setdefault(data_id, []).extend(nums)

    # Space any events that did not carry an explicit offset cleanly.
    for idx, ev in enumerate(events):
        if ev["offset_sec"] is None:
            ev["offset_sec"] = float(idx * 60)

    return {
        "flow_25hz": flow_25hz,
        "pressure_25hz": pressure_25hz,
        "pressure_1m": pressure_1m,
        "leak_1m": leak_1m,
        "events": events,
        "other": other,
    }


def _ascii(text: str, width: int) -> bytes:
    cleaned = "".join(ch if 32 <= ord(ch) <= 126 else " " for ch in str(text or ""))
    return cleaned[:width].ljust(width, " ").encode("ascii")


def _fmt_edf_number(value: float, width: int = 8) -> str:
    """Format a float into an EDF header field (at most `width` ASCII chars)."""
    for fmt in (f"{value:.4f}", f"{value:.3f}", f"{value:.2f}", f"{value:.1f}", f"{value:.0f}"):
        trimmed = fmt.rstrip("0").rstrip(".") if "." in fmt else fmt
        if trimmed in ("", "-0"):
            trimmed = "0"
        if len(trimmed) <= width:
            return trimmed
    text = f"{value:.2g}"
    return text[:width]


def _parse_start_datetime(logged_data: dict | None, reading: dict | None) -> datetime.datetime:
    candidates = []
    if isinstance(logged_data, dict):
        candidates.extend([logged_data.get("from_iso"), logged_data.get("at_iso")])
    if isinstance(reading, dict):
        candidates.append(reading.get("at_iso"))
    for raw in candidates:
        if isinstance(raw, str) and raw:
            try:
                dt = datetime.datetime.fromisoformat(raw.replace("Z", "+00:00"))
                if dt.tzinfo is not None:
                    dt = dt.astimezone(datetime.timezone.utc)
                return dt
            except ValueError:
                continue
    return datetime.datetime.now(datetime.timezone.utc)


def _quantize(value: float, phys_min: float, phys_max: float) -> int:
    span = phys_max - phys_min
    if span == 0:
        return 0
    scaled = (value - phys_min) / span * (_EDF_DIG_MAX - _EDF_DIG_MIN) + _EDF_DIG_MIN
    q = int(round(scaled))
    if q < _EDF_DIG_MIN:
        return _EDF_DIG_MIN
    if q > _EDF_DIG_MAX:
        return _EDF_DIG_MAX
    return q


def build_edf_export(
    machine_name: str,
    logged_data: dict | None,
    reading: dict | None = None,
) -> bytes:
    """Build a valid EDF+ (continuous) binary export from logged data."""
    chunks = (logged_data or {}).get("chunks") or []
    signals = extract_signals(chunks)
    start_dt = _parse_start_datetime(logged_data, reading)

    channels = []
    if signals["flow_25hz"]:
        channels.append({
            "label": "Flow",
            "transducer": "AirMini",
            "unit": "L/min",
            "spr": 25,
            "samples": signals["flow_25hz"],
        })
    if signals["pressure_25hz"]:
        channels.append({
            "label": "Press25Hz",
            "transducer": "AirMini",
            "unit": "cmH2O",
            "spr": 25,
            "samples": signals["pressure_25hz"],
        })
    if signals["pressure_1m"]:
        channels.append({
            "label": "Press1m",
            "transducer": "AirMini",
            "unit": "cmH2O",
            "spr": 1,
            "samples": signals["pressure_1m"],
        })
    if signals["leak_1m"]:
        channels.append({
            "label": "Leak",
            "transducer": "AirMini",
            "unit": "L/min",
            "spr": 1,
            "samples": signals["leak_1m"],
        })

    if channels:
        num_records = max(
            max(1, math.ceil(len(ch["samples"]) / ch["spr"]))
            for ch in channels
        )
    else:
        num_records = 1

    # Compute physical min/max for each numeric channel.
    for ch in channels:
        pmin = min(ch["samples"])
        pmax = max(ch["samples"])
        if pmin == pmax:
            pmin -= 1.0
            pmax += 1.0
        pmin_str = _fmt_edf_number(pmin)
        pmax_str = _fmt_edf_number(pmax)
        pmin_f = float(pmin_str)
        pmax_f = float(pmax_str)
        if pmin_f == pmax_f:
            pmax_f = pmin_f + 1.0
            pmax_str = _fmt_edf_number(pmax_f)
            pmax_f = float(pmax_str)
        ch["pmin_str"] = pmin_str
        ch["pmax_str"] = pmax_str
        ch["pmin"] = pmin_f
        ch["pmax"] = pmax_f

    # Bucket respiratory events into data records for EDF+ TAL annotations.
    events_by_record: list[list[dict]] = [[] for _ in range(num_records)]
    for ev in signals["events"]:
        offset = max(0.0, float(ev.get("offset_sec") or 0.0))
        rec_idx = min(int(offset), num_records - 1)
        events_by_record[rec_idx].append(ev)

    record_tals: list[bytes] = []
    for r in range(num_records):
        tal = bytearray(f"+{r}\x14\x14\x00".encode("ascii"))
        for ev in events_by_record[r]:
            onset = max(0.0, float(ev.get("offset_sec") or 0.0))
            dur = float(ev.get("duration_sec") or 0.0)
            ev_name = "".join(
                ch if 32 <= ord(ch) <= 126 else "_" for ch in str(ev.get("type") or "Event")
            )
            if dur > 0:
                entry = f"+{onset:g}\x15{dur:g}\x14{ev_name}\x14\x00"
            else:
                entry = f"+{onset:g}\x14{ev_name}\x14\x00"
            tal.extend(entry.encode("ascii"))
        record_tals.append(bytes(tal))

    annot_bytes_per_record = max(32, max(len(t) for t in record_tals))
    if annot_bytes_per_record % 2 != 0:
        annot_bytes_per_record += 1
    annot_spr = annot_bytes_per_record // 2

    # Append the mandatory EDF+ Annotations signal.
    all_signals = list(channels) + [{
        "label": "EDF Annotations",
        "transducer": "",
        "unit": "",
        "pmin_str": "-1",
        "pmax_str": "1",
        "spr": annot_spr,
        "is_annotation": True,
    }]
    ns = len(all_signals)
    header_bytes = 256 + ns * 256

    safe_machine = "".join(
        ch if 33 <= ord(ch) <= 126 else "_" for ch in str(machine_name or "AirMini")
    ) or "AirMini"
    rec_date = f"{start_dt.day:02d}-{_MONTHS[start_dt.month - 1]}-{start_dt.year:04d}"
    recording_id = f"Startdate {rec_date} X X {safe_machine}"
    startdate = start_dt.strftime("%d.%m.%y")
    starttime = start_dt.strftime("%H.%M.%S")

    out = bytearray()
    # 256-byte fixed EDF+ header
    out.extend(_ascii("0", 8))
    out.extend(_ascii("X X X X", 80))
    out.extend(_ascii(recording_id, 80))
    out.extend(_ascii(startdate, 8))
    out.extend(_ascii(starttime, 8))
    out.extend(_ascii(str(header_bytes), 8))
    out.extend(_ascii("EDF+C", 44))
    out.extend(_ascii(str(num_records), 8))
    out.extend(_ascii("1", 8))
    out.extend(_ascii(str(ns), 4))

    # ns * 256-byte signal headers (interleaved field-by-field per EDF spec)
    for sig in all_signals:
        out.extend(_ascii(sig["label"], 16))
    for sig in all_signals:
        out.extend(_ascii(sig["transducer"], 80))
    for sig in all_signals:
        out.extend(_ascii(sig["unit"], 8))
    for sig in all_signals:
        out.extend(_ascii(sig["pmin_str"], 8))
    for sig in all_signals:
        out.extend(_ascii(sig["pmax_str"], 8))
    for _ in all_signals:
        out.extend(_ascii(str(_EDF_DIG_MIN), 8))
    for _ in all_signals:
        out.extend(_ascii(str(_EDF_DIG_MAX), 8))
    for _ in all_signals:
        out.extend(_ascii("", 80))
    for sig in all_signals:
        out.extend(_ascii(str(sig["spr"]), 8))
    for _ in all_signals:
        out.extend(_ascii("", 32))

    # Data records
    for r in range(num_records):
        for ch in channels:
            spr = ch["spr"]
            samples = ch["samples"]
            pmin = ch["pmin"]
            pmax = ch["pmax"]
            start_i = r * spr
            for i in range(spr):
                idx = start_i + i
                val = samples[idx] if idx < len(samples) else samples[-1]
                out.extend(struct.pack("<h", _quantize(val, pmin, pmax)))
        tal = record_tals[r]
        out.extend(tal)
        if len(tal) < annot_bytes_per_record:
            out.extend(b"\x00" * (annot_bytes_per_record - len(tal)))

    return bytes(out)


def build_csv_export(logged_data: dict | None) -> str:
    """Build a CSV export covering all extracted numeric samples and events."""
    chunks = (logged_data or {}).get("chunks") or []
    signals = extract_signals(chunks)

    buf = io.StringIO()
    writer = csv.writer(buf, lineterminator="\n")
    writer.writerow(["kind", "signal", "index", "value", "detail"])

    for sig_name in ("flow_25hz", "pressure_25hz", "pressure_1m", "leak_1m"):
        for idx, val in enumerate(signals[sig_name]):
            writer.writerow(["sample", sig_name, idx, val, ""])

    for sig_name, values in sorted(signals["other"].items()):
        for idx, val in enumerate(values):
            writer.writerow(["sample", sig_name, idx, val, ""])

    for idx, ev in enumerate(signals["events"]):
        dur = ev.get("duration_sec")
        detail = f"duration_sec={dur:g}" if dur is not None else ""
        writer.writerow(["event", ev["type"], idx, ev["offset_sec"], detail])

    return buf.getvalue()


def build_json_export(
    machine: dict | None,
    reading: dict | None,
    history: dict | None,
    logged_data: dict | None,
) -> str:
    """Build an indented JSON export of machine, reading, history, and logged data."""
    payload = {
        "exported_at": datetime.datetime.now(datetime.timezone.utc).isoformat(timespec="seconds"),
        "machine": machine,
        "reading": reading,
        "history": history,
        "logged_data": logged_data,
    }
    return json.dumps(payload, indent=2, sort_keys=True)


def export_filename(machine_name: str | None, address: str | None, ext: str) -> str:
    name_slug = entities.slug(machine_name or address or "airmini") or "airmini"
    date_str = datetime.datetime.now(datetime.timezone.utc).strftime("%Y%m%d")
    return f"airsupply-{name_slug}-{date_str}.{ext}"
