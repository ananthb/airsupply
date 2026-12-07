"""Tests for the server-rendered htmx 4 UI in airsupply.views."""

import re
import unittest

from airsupply import api, views
from test_api import raw


class TestViews(unittest.TestCase):
    def test_shell_loads_vendored_htmx4_with_relative_urls(self):
        page = api.page(raw())
        html = views.render_shell(page, version="0.7.0")
        self.assertIn('src="assets/htmx.min.js?v=0.7.0"', html)
        self.assertIn('hx-swap="innerMorph"', html)
        self.assertIn('hx-get="ui/page"', html)
        # Ingress invariant: no absolute /api/ or /ui/ or /assets/ URLs.
        self.assertIsNone(re.search(r'(?:href|src|hx-get|hx-post)="/', html))

    def test_polling_cadence_speeds_up_when_busy(self):
        idle = views.render_body(api.page(raw(busy=None, scanning=False)))
        self.assertIn('hx-trigger="every 4s"', idle)

        busy = views.render_body(api.page(raw(busy="read")))
        self.assertIn('hx-trigger="every 1s"', busy)

    def test_ready_stage_exposes_history_and_live_stream_actions(self):
        page = api.page(raw())
        html = views.render_body(page)
        self.assertIn("Read now", html)
        self.assertIn("Sync history", html)
        self.assertIn("Live stream", html)
        self.assertIn('hx-post="ui/action/history?tab=History"', html)
        self.assertIn('hx-post="ui/action/start_stream"', html)

    def test_history_tab_renders_logged_data_and_setting_history(self):
        page = api.page(raw())
        logged = {
            "at": "2026-12-07 07:00:00",
            "at_iso": "2026-12-07T07:00:00+00:00",
            "from_iso": "2026-12-07T01:00:00Z",
            "summary": {
                "chunk_count": 4,
                "sample_count": 250,
                "has_25hz": True,
                "respiratory_events": 3,
                "event_counts": {"Hypopnea": 2, "ObstructiveApnea": 1},
                "leak_average": 3.5,
                "pressure_max": 12.0,
            },
        }
        hist = {
            "ok": True,
            "value": {"changes": [{"setting": "MinPressure", "value": 6.0}]},
        }
        html = views.render_body(page, history=hist, logged_data=logged, tab="History")
        self.assertIn("Nightly logged data", html)
        self.assertIn("2026-12-07T07:00:00+00:00", html)
        self.assertIn("2026-12-07T01:00:00Z", html)
        self.assertIn("250", html)
        self.assertIn("25 Hz waveforms", html)
        self.assertIn("Respiratory events", html)
        self.assertIn("3.5 L/min", html)
        self.assertIn("12.0 cmH2O", html)
        self.assertIn("Settings history", html)
        self.assertIn("Export EDF+ (OSCAR)", html)
        self.assertIn("Export CSV", html)
        self.assertIn("Export JSON", html)
        self.assertIn('href="api/export?format=edf', html)
        self.assertIsNone(re.search(r'(?:href|src|hx-get|hx-post)="/', html))

    def test_phone_bridged_stage_renders_banner_without_bt_warnings(self):
        from test_api import MACHINE_ROW
        bridged = raw(
            adapter=None,
            machines=[{
                **MACHINE_ROW,
                "bonded": False,
                "paired": False,
                "connected": False,
                "phone_uploaded_at": "2026-12-07T07:00:00+00:00",
            }],
        )
        page = api.page(bridged)
        self.assertEqual("phone_bridged", page["stage"])
        html = views.render_body(page)
        self.assertIn("Synced via Phone Bridge", html)
        self.assertIn("Last upload:", html)
        self.assertNotIn("No Bluetooth adapter", html)
        self.assertNotIn("Put the AirMini in Bluetooth pairing mode", html)

    def test_live_stream_card_renders_metrics_and_sse_hook(self):
        page = api.page(raw())
        strm = {
            "active": True,
            "count": 12,
            "latest": {"live_pressure": 8.4, "live_leak": 2.1},
        }
        html = views.render_body(page, stream=strm)
        self.assertIn('id="live-stream-card"', html)
        self.assertIn('data-active="true"', html)
        self.assertIn("8.4 cmH2O", html)
        self.assertIn("2.1 L/min", html)
        self.assertIn("Stop live stream", html)

    def test_escapes_untrusted_device_names_and_errors(self):
        page = api.page(raw(error='<script>alert(1)</script>'))
        html = views.render_body(page)
        self.assertNotIn("<script>alert(1)</script>", html)
        self.assertIn("&lt;script&gt;alert(1)&lt;/script&gt;", html)


if __name__ == "__main__":
    unittest.main()
