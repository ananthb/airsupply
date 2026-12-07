"""Tests for OSCAR/SleepHQ exports (EDF+, CSV, JSON) and GET /api/export."""

import asyncio
import csv
import io
import json
import struct
import sys
import types
import unittest

from airsupply import export

SAMPLE_CHUNKS = [
    {
        "method": "LoggedData",
        "params": {
            "dataId": "Diagnostic25HzPeriodic-BlowerFlow",
            "samples": [float(i) - 12.0 for i in range(50)],  # 2 seconds @ 25Hz
        },
    },
    {
        "method": "LoggedData",
        "params": {
            "dataId": "Diagnostic25HzPeriodic-BlowerPressure",
            "samples": [8.0 + (i % 5) * 0.5 for i in range(50)],
        },
    },
    {
        "method": "LoggedData",
        "params": {
            "dataId": "TherapyOneMinutePeriodic-InspiratoryPressure",
            "samples": [{"value": 8.5}, {"value": 10.5}],
        },
    },
    {
        "method": "LoggedData",
        "params": {
            "dataId": "TherapyOneMinutePeriodic-Leak",
            "samples": [2.0, 4.0],
        },
    },
    {
        "method": "LoggedData",
        "params": {
            "dataId": "TherapyEvents-RespiratoryEvent",
            "events": [
                {"event": "ObstructiveApnea", "offset": 0.5, "duration": 14.0},
                {"type": "Hypopnea"},
            ],
        },
    },
    {
        "method": "LoggedData",
        "params": {
            "dataId": "CustomDiag-ExtraMetric",
            "values": [1.25, 2.5],
        },
    },
]


def _parse_edf_header(blob: bytes) -> dict:
    assert len(blob) >= 256
    fixed = blob[:256].decode("ascii")
    version = fixed[0:8]
    patient_id = fixed[8:88]
    recording_id = fixed[88:168]
    startdate = fixed[168:176]
    starttime = fixed[176:184]
    header_bytes = int(fixed[184:192].strip())
    reserved = fixed[192:236]
    num_records = int(fixed[236:244].strip())
    record_duration = fixed[244:252]
    ns = int(fixed[252:256].strip())

    assert header_bytes == 256 + ns * 256
    sig_hdr = blob[256:header_bytes].decode("ascii")
    pos = 0

    def take(width):
        nonlocal pos
        vals = [sig_hdr[pos + i * width : pos + (i + 1) * width] for i in range(ns)]
        pos += ns * width
        return vals

    labels = [s.strip() for s in take(16)]
    transducers = [s.strip() for s in take(80)]
    units = [s.strip() for s in take(8)]
    pmins = [float(s.strip()) for s in take(8)]
    pmaxs = [float(s.strip()) for s in take(8)]
    dmins = [int(s.strip()) for s in take(8)]
    dmaxs = [int(s.strip()) for s in take(8)]
    prefilters = [s.strip() for s in take(80)]
    sprs = [int(s.strip()) for s in take(8)]
    sig_reserved = [s.strip() for s in take(32)]
    assert pos == ns * 256

    return {
        "version": version,
        "patient_id": patient_id,
        "recording_id": recording_id,
        "startdate": startdate,
        "starttime": starttime,
        "header_bytes": header_bytes,
        "reserved": reserved,
        "num_records": num_records,
        "record_duration": record_duration,
        "ns": ns,
        "labels": labels,
        "transducers": transducers,
        "units": units,
        "pmins": pmins,
        "pmaxs": pmaxs,
        "dmins": dmins,
        "dmaxs": dmaxs,
        "prefilters": prefilters,
        "sprs": sprs,
        "sig_reserved": sig_reserved,
    }


class TestExtractSignals(unittest.TestCase):
    def test_extracts_all_channels_and_events(self):
        sigs = export.extract_signals(SAMPLE_CHUNKS)
        self.assertEqual(50, len(sigs["flow_25hz"]))
        self.assertEqual(50, len(sigs["pressure_25hz"]))
        self.assertEqual([8.5, 10.5], sigs["pressure_1m"])
        self.assertEqual([2.0, 4.0], sigs["leak_1m"])
        self.assertEqual({"CustomDiag-ExtraMetric": [1.25, 2.5]}, sigs["other"])

        self.assertEqual(2, len(sigs["events"]))
        self.assertEqual("ObstructiveApnea", sigs["events"][0]["type"])
        self.assertEqual(0.5, sigs["events"][0]["offset_sec"])
        self.assertEqual(14.0, sigs["events"][0]["duration_sec"])
        self.assertEqual("Hypopnea", sigs["events"][1]["type"])
        self.assertIsNotNone(sigs["events"][1]["offset_sec"])
        self.assertGreater(sigs["events"][1]["duration_sec"], 0)


class TestEdfExport(unittest.TestCase):
    def test_edf_binary_structure_roundtrip_and_tal(self):
        logged = {
            "from_iso": "2026-12-07T01:30:00Z",
            "at_iso": "2026-12-07T07:00:00Z",
            "chunks": SAMPLE_CHUNKS,
        }
        blob = export.build_edf_export("AirMini", logged)
        hdr = _parse_edf_header(blob)

        self.assertEqual("0       ", hdr["version"])
        self.assertTrue(hdr["reserved"].startswith("EDF+C"))
        self.assertEqual("07.12.26", hdr["startdate"])
        self.assertEqual("01.30.00", hdr["starttime"])
        self.assertEqual("1       ", hdr["record_duration"])
        self.assertEqual(5, hdr["ns"])
        self.assertEqual(2, hdr["num_records"])
        self.assertEqual(["Flow", "Press25Hz", "Press1m", "Leak", "EDF Annotations"], hdr["labels"])
        self.assertEqual(["L/min", "cmH2O", "cmH2O", "L/min", ""], hdr["units"])
        self.assertEqual([25, 25, 1, 1], hdr["sprs"][:4])
        self.assertEqual([-32768] * 5, hdr["dmins"])
        self.assertEqual([32767] * 5, hdr["dmaxs"])

        record_bytes = sum(s * 2 for s in hdr["sprs"])
        self.assertEqual(hdr["header_bytes"] + hdr["num_records"] * record_bytes, len(blob))

        # Roundtrip check on Flow (channel 0) and Press1m (channel 2)
        offset = hdr["header_bytes"]
        flow_recovered = []
        press1m_recovered = []
        tals = []
        for _ in range(hdr["num_records"]):
            for ch_idx, spr in enumerate(hdr["sprs"]):
                raw_ch = blob[offset : offset + spr * 2]
                offset += spr * 2
                if ch_idx == 4:
                    tals.append(raw_ch)
                    continue
                digs = struct.unpack(f"<{spr}h", raw_ch)
                pmin, pmax = hdr["pmins"][ch_idx], hdr["pmaxs"][ch_idx]
                vals = [
                    pmin + (d - (-32768)) / (32767 - (-32768)) * (pmax - pmin)
                    for d in digs
                ]
                if ch_idx == 0:
                    flow_recovered.extend(vals)
                elif ch_idx == 2:
                    press1m_recovered.extend(vals)

        orig_flow = [float(i) - 12.0 for i in range(50)]
        for expected, actual in zip(orig_flow, flow_recovered):
            self.assertAlmostEqual(expected, actual, delta=0.01)
        for expected, actual in zip([8.5, 10.5], press1m_recovered):
            self.assertAlmostEqual(expected, actual, delta=0.01)

        # TAL checks: record onsets + respiratory events
        self.assertIn(b"+0\x14\x14\x00", tals[0])
        self.assertIn(b"+0.5\x1514\x14ObstructiveApnea\x14\x00", tals[0])
        self.assertIn(b"+1\x14\x14\x00", tals[1])
        self.assertIn(b"Hypopnea\x14\x00", b"".join(tals))

    def test_edf_constant_signal_avoids_div_by_zero(self):
        logged = {
            "chunks": [
                {
                    "params": {
                        "dataId": "TherapyOneMinutePeriodic-Leak",
                        "samples": [5.0, 5.0, 5.0],
                    }
                }
            ]
        }
        blob = export.build_edf_export("AirMini", logged)
        hdr = _parse_edf_header(blob)
        self.assertEqual(["Leak", "EDF Annotations"], hdr["labels"])
        self.assertLess(hdr["pmins"][0], hdr["pmaxs"][0])

    def test_edf_empty_fallback_is_valid_one_record_annotations_only(self):
        blob = export.build_edf_export("AirMini", None)
        hdr = _parse_edf_header(blob)
        self.assertEqual(1, hdr["ns"])
        self.assertEqual(1, hdr["num_records"])
        self.assertEqual(["EDF Annotations"], hdr["labels"])
        self.assertEqual(hdr["header_bytes"] + hdr["sprs"][0] * 2, len(blob))
        tal = blob[hdr["header_bytes"] :]
        self.assertIn(b"+0\x14\x14\x00", tal)


class TestCsvAndJsonExport(unittest.TestCase):
    def test_csv_export_contains_header_samples_and_events(self):
        text = export.build_csv_export({"chunks": SAMPLE_CHUNKS})
        rows = list(csv.reader(io.StringIO(text)))
        self.assertEqual(["kind", "signal", "index", "value", "detail"], rows[0])
        kinds = {r[0] for r in rows[1:]}
        self.assertEqual({"sample", "event"}, kinds)
        signals = {r[1] for r in rows[1:] if r[0] == "sample"}
        self.assertIn("flow_25hz", signals)
        self.assertIn("pressure_25hz", signals)
        self.assertIn("pressure_1m", signals)
        self.assertIn("leak_1m", signals)
        self.assertIn("CustomDiag-ExtraMetric", signals)
        event_rows = [r for r in rows[1:] if r[0] == "event"]
        self.assertEqual("ObstructiveApnea", event_rows[0][1])
        self.assertEqual("0.5", event_rows[0][3])
        self.assertIn("14", event_rows[0][4])

    def test_json_export_contains_expected_keys(self):
        text = export.build_json_export(
            {"address": "AA:BB", "name": "AirMini"},
            {"at": "2026-12-07 07:00:00"},
            {"ok": True, "value": {}},
            {"chunks": SAMPLE_CHUNKS},
        )
        data = json.loads(text)
        self.assertIn("exported_at", data)
        self.assertEqual("AA:BB", data["machine"]["address"])
        self.assertEqual("2026-12-07 07:00:00", data["reading"]["at"])
        self.assertTrue(data["history"]["ok"])
        self.assertEqual(len(SAMPLE_CHUNKS), len(data["logged_data"]["chunks"]))


class _FakeCtl:
    def __init__(self, selected="28:68:47:18:C2:78"):
        self.selected = selected
        self.readings = {selected: {"at": "2026-12-07 07:00:00", "at_iso": "2026-12-07T07:00:00Z"}} if selected else {}
        self.history = {selected: {"ok": True, "value": {"a": 1}}} if selected else {}
        self.logged_data = {
            selected: {
                "from_iso": "2026-12-07T01:00:00Z",
                "at_iso": "2026-12-07T07:00:00Z",
                "chunks": SAMPLE_CHUNKS,
            }
        } if selected else {}

    def machines(self):
        if not self.selected:
            return []
        return [{"address": self.selected, "name": "AirMini Travel"}]


class _FakeRequest:
    def __init__(self, ctl, query=None):
        self.app = {"ctl": ctl}
        self.query = query or {}


def _ensure_dbus_next():
    if "dbus_next" in sys.modules:
        return
    try:
        import dbus_next  # noqa: F401
        return
    except ModuleNotFoundError:
        pass
    stub = types.ModuleType("dbus_next")
    stub.DBusError = Exception
    stub.Variant = object
    sys.modules["dbus_next"] = stub
    for sub in ("aio", "service"):
        mod = types.ModuleType(f"dbus_next.{sub}")
        mod.ServiceInterface = object
        mod.method = lambda *a, **kw: (lambda fn: fn)
        sys.modules[f"dbus_next.{sub}"] = mod


class TestExportEndpoint(unittest.TestCase):
    def _import_web(self):
        _ensure_dbus_next()
        try:
            from airsupply import web
            return web
        except ModuleNotFoundError as err:
            self.skipTest(f"{err.name} not available")

    def test_get_api_export_formats_and_errors(self):
        web = self._import_web()
        ctl = _FakeCtl()

        # Default (EDF+)
        resp = asyncio.run(web.export_data(_FakeRequest(ctl, {})))
        self.assertEqual(200, resp.status)
        self.assertEqual("application/octet-stream", resp.content_type)
        self.assertIn('attachment; filename="airsupply-airmini_travel-', resp.headers["Content-Disposition"])
        self.assertTrue(resp.headers["Content-Disposition"].endswith('.edf"'))
        hdr = _parse_edf_header(resp.body)
        self.assertEqual(5, hdr["ns"])

        # CSV
        resp_csv = asyncio.run(web.export_data(_FakeRequest(ctl, {"format": "csv"})))
        self.assertEqual(200, resp_csv.status)
        self.assertEqual("text/csv", resp_csv.content_type)
        self.assertTrue(resp_csv.headers["Content-Disposition"].endswith('.csv"'))
        self.assertTrue(resp_csv.text.startswith("kind,signal,index,value,detail\n"))

        # JSON
        resp_json = asyncio.run(web.export_data(_FakeRequest(ctl, {"format": "json"})))
        self.assertEqual(200, resp_json.status)
        self.assertEqual("application/json", resp_json.content_type)
        self.assertTrue(resp_json.headers["Content-Disposition"].endswith('.json"'))
        parsed = json.loads(resp_json.text)
        self.assertEqual("28:68:47:18:C2:78", parsed["machine"]["address"])

        # Unknown format -> 400
        resp_bad = asyncio.run(web.export_data(_FakeRequest(ctl, {"format": "xml"})))
        self.assertEqual(400, resp_bad.status)

        # No machine -> 404
        resp_404 = asyncio.run(web.export_data(_FakeRequest(_FakeCtl(selected=None), {"format": "edf"})))
        self.assertEqual(404, resp_404.status)

        # Unknown address -> 404
        resp_unknown = asyncio.run(web.export_data(_FakeRequest(ctl, {"format": "edf", "address": "00:11:22:33:44:55"})))
        self.assertEqual(404, resp_unknown.status)


class TestPhoneUploadAndStream(unittest.TestCase):
    def _import_controller(self):
        _ensure_dbus_next()
        from airsupply import controller, store
        return controller, store

    def test_ingest_upload_preserves_logged_data_and_notifies_sse_stop(self):
        import os
        import tempfile

        controller, store = self._import_controller()
        with tempfile.TemporaryDirectory() as tmp:
            old_path = store.PATH
            store.PATH = os.path.join(tmp, "store.json")
            try:
                ctl = controller.Controller(bus=None, version="0.8.0")
                addr = "28:68:47:18:C2:78"

                # First upload with real chunks and active streaming.
                ctl.ingest_upload({
                    "address": addr,
                    "name": "AirMini",
                    "read_at": "2026-12-07T07:00:00+00:00",
                    "logged_chunks": SAMPLE_CHUNKS,
                    "streaming": True,
                    "live_sample": {"live_pressure": 9.2, "raw": {"big": 1}},
                })
                self.assertEqual("2026-12-07T07:00:00+00:00", ctl.phone_uploads[addr])
                self.assertEqual(len(SAMPLE_CHUNKS), len(ctl.logged_data[addr]["chunks"]))
                self.assertNotIn("raw", ctl.streams[addr]["latest"])
                machines = {m["address"]: m for m in ctl.machines()}
                self.assertEqual("2026-12-07T07:00:00+00:00", machines[addr]["phone_uploaded_at"])

                # Subscribe an SSE listener queue.
                _, q = ctl.subscribe_stream(addr)

                # Second upload with empty logged_chunks=[] and streaming=False.
                ctl.ingest_upload({
                    "address": addr,
                    "read_at": "2026-12-07T07:05:00+00:00",
                    "logged_chunks": [],
                    "streaming": False,
                })

                # Existing logged_data must NOT be overwritten by [].
                self.assertEqual(len(SAMPLE_CHUNKS), len(ctl.logged_data[addr]["chunks"]))
                self.assertEqual("2026-12-07T07:05:00+00:00", ctl.phone_uploads[addr])
                self.assertFalse(ctl.streams[addr]["active"])
                # SSE listener must receive None stop sentinel.
                self.assertIsNone(q.get_nowait())
            finally:
                store.PATH = old_path


if __name__ == "__main__":
    unittest.main()
