"""Tests for nightly therapy data, live streaming, and MQTT action buttons."""

import unittest

from airsupply import entities, mqtt, therapy
from test_readings import METRICS, SETTINGS

ADDRESS = "28:68:47:18:C2:78"
RESULTS = {
    "Settings": {"ok": True, "value": SETTINGS},
    "MachineMetrics": {"ok": True, "value": METRICS},
}
READ_AT = "2026-09-25T20:12:10+00:00"


class TestTherapyHelpers(unittest.TestCase):
    def test_batches_respect_firmware_cap(self):
        sigs = [f"sig-{i}" for i in range(14)]
        chunks = therapy.batches(sigs)
        self.assertEqual([6, 6, 2], [len(c) for c in chunks])

    def test_summarize_logged_data_aggregates_events_leak_and_pressure(self):
        chunks = [
            {
                "method": "LoggedData",
                "params": {
                    "dataId": "TherapyEvents-RespiratoryEvent",
                    "events": [
                        {"event": "Hypopnea"},
                        {"event": "ObstructiveApnea"},
                        {"event": "Hypopnea"},
                    ],
                },
            },
            {
                "method": "LoggedData",
                "params": {
                    "dataId": "TherapyOneMinutePeriodic-Leak",
                    "samples": [2.0, 4.0, 6.0],
                },
            },
            {
                "method": "LoggedData",
                "params": {
                    "dataId": "TherapyOneMinutePeriodic-InspiratoryPressure",
                    "samples": [{"value": 8.0}, {"value": 10.0}],
                },
            },
        ]
        summary = therapy.summarize_logged_data(chunks)
        self.assertEqual(3, summary["chunk_count"])
        self.assertFalse(summary["has_25hz"])
        self.assertEqual(3, summary["respiratory_events"])
        self.assertEqual({"Hypopnea": 2, "ObstructiveApnea": 1}, summary["event_counts"])
        self.assertEqual(4.0, summary["leak_average"])
        self.assertEqual(6.0, summary["leak_max"])
        self.assertEqual(9.0, summary["pressure_average"])
        self.assertEqual(10.0, summary["pressure_max"])

    def test_summarize_logged_data_detects_25hz_and_keeps_pressures_distinct(self):
        chunks = [
            {
                "params": {
                    "dataId": "TherapyOneMinutePeriodic-InspiratoryPressure",
                    "samples": [8.0, 10.0],
                }
            },
            {
                "params": {
                    "dataId": "Diagnostic25HzPeriodic-BlowerPressure",
                    "samples": [15.0, 17.0, 19.0],
                }
            },
            {
                "params": {
                    "dataId": "Diagnostic25HzPeriodic-BlowerFlow",
                    "samples": [0.1, 0.2, 0.3],
                }
            },
        ]
        summary = therapy.summarize_logged_data(chunks)
        self.assertTrue(summary["has_25hz"])
        self.assertEqual(8, summary["sample_count"])
        # 1-minute InspiratoryPressure stays distinct from 25 Hz BlowerPressure.
        self.assertEqual(9.0, summary["pressure_average"])
        self.assertEqual(10.0, summary["pressure_max"])

    def test_extract_stream_sample_handles_multiple_wire_shapes(self):
        s1 = therapy.extract_stream_sample({
            "method": "StreamData",
            "params": {
                "data": [
                    {"dataId": "InspiratoryPressure-50hz", "values": [7.5, 8.2]},
                    {"dataId": "Leak-TwoSecond", "value": 3.4},
                    {"dataId": "RemainingRampTime", "value": 12},
                ]
            },
        })
        self.assertEqual(8.2, s1["live_pressure"])
        self.assertEqual(3.4, s1["live_leak"])
        self.assertEqual(12.0, s1["remaining_ramp_time"])

        s2 = therapy.extract_stream_sample({
            "method": "StreamData",
            "params": {"MaskPressure-100hz": 9.1},
        })
        self.assertEqual(9.1, s2["live_mask_pressure"])

    def test_is_stream_end(self):
        self.assertTrue(therapy.is_stream_end({"params": {"eof": True}}))
        self.assertTrue(therapy.is_stream_end({"params": {"isLast": True}}))
        self.assertFalse(therapy.is_stream_end({"params": {"logStreamId": 1}}))


class TestMqttButtonsAndSensors(unittest.TestCase):
    def test_state_includes_logged_data_and_stream_sensors_when_present(self):
        st = entities.state(
            RESULTS,
            READ_AT,
            connected=True,
            logged_summary={
                "respiratory_events": 4,
                "leak_average": 3.2,
                "leak_max": 7.8,
                "pressure_average": 9.1,
                "pressure_max": 12.4,
            },
            live_sample={"live_pressure": 9.4, "live_leak": 2.1},
            streaming=True,
        )
        self.assertEqual(4, st["respiratory_events"])
        self.assertEqual(3.2, st["leak_average"])
        self.assertEqual(7.8, st["leak_max"])
        self.assertEqual(9.1, st["pressure_average"])
        self.assertEqual(12.4, st["pressure_peak"])
        # Settings MaxPressure stays intact and is not overwritten by LoggedData.
        self.assertEqual(20.0, st["pressure_max"])
        self.assertEqual(9.4, st["live_pressure"])
        self.assertEqual(2.1, st["live_leak"])
        self.assertEqual("on", st["streaming"])

        msgs = dict(entities.discovery(ADDRESS, "AirMini", None, None, "0.7.0", set(st)))
        self.assertIn(entities.discovery_topic("sensor", ADDRESS, "respiratory_events"), msgs)
        self.assertIn(entities.discovery_topic("sensor", ADDRESS, "leak_max"), msgs)
        self.assertIn(entities.discovery_topic("sensor", ADDRESS, "pressure_average"), msgs)
        self.assertIn(entities.discovery_topic("sensor", ADDRESS, "pressure_peak"), msgs)
        self.assertIn(entities.discovery_topic("sensor", ADDRESS, "live_pressure"), msgs)
        self.assertIn(entities.discovery_topic("binary_sensor", ADDRESS, "streaming"), msgs)

    def test_parse_command_topic(self):
        topic = entities.command_topic(ADDRESS, "sync_history")
        self.assertEqual((entities.node(ADDRESS), "sync_history"), entities.parse_command_topic(topic))
        self.assertIsNone(entities.parse_command_topic("airsupply/status"))
        self.assertIsNone(entities.parse_command_topic("other/node/command/read_now"))

    def test_publisher_dispatches_button_commands_by_machine(self):
        seen = []
        pub = mqtt.Publisher("0.7.0", on_command=lambda addr, act: seen.append((addr, act)))
        pub.register_machine(ADDRESS)

        ok = pub.dispatch_command(entities.command_topic(ADDRESS, "read_now"))
        self.assertTrue(ok)
        self.assertEqual([(ADDRESS, "read_now")], seen)

        # Unknown machine is ignored cleanly.
        self.assertFalse(pub.dispatch_command("airsupply/00_00_00_00_00_00/command/read_now"))


if __name__ == "__main__":
    unittest.main()
