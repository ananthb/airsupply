# Google Play Store Listing Copy

Ready-to-paste metadata and graphics for Google Play Console.

## Graphics

- **App icon (`512×512` PNG):** [`play-icon-512.png`](play-icon-512.png)
- **Feature graphic (`1024×500` PNG):** [`play-feature-1024x500.png`](play-feature-1024x500.png)

## App Name (max 30 chars)

```text
AirSupply
```

## Short Description (max 80 chars)

```text
Local, read-only CPAP therapy data viewer, charts, and EDF+ export.
```

## Full Description

```text
AirSupply is an independent, open-source, read-only companion app for viewing and exporting your personal travel CPAP therapy data directly over Bluetooth Classic.

Key features:
• Local-first & private: connects directly to your compatible travel CPAP over Bluetooth Classic and stores readings, nightly summaries, respiratory events, and 25 Hz diagnostic waveforms in a local SQLite database on your phone. No cloud account, no analytics, no ads.
• Strictly read-only: never modifies device therapy settings or prescriptions.
• Nightly charts & 25 Hz waveform viewer: inspect multi-night therapy hours against your compliance goal, respiratory events, average leak and pressure trends, and zoom/scrub through 25 Hz flow, pressure, and leak waveforms.
• Open export (EDF+, CSV, JSON): export standard EDF+ files compatible with OSCAR and SleepHQ, or raw CSV/JSON, via Android's share sheet.
• Flexible sync modes: Smart Sync (periodic background sync) or opt-in All-Night Connected mode for live streaming.
• Optional self-hosted Home Assistant sync: disabled by default. Optionally pair with your own self-hosted AirSupply add-on over your local network or VPN using a one-time pairing code.

Informational use only: AirSupply is not a medical device and is not intended to diagnose, treat, cure, or prevent any medical condition. Always consult a qualified healthcare professional for medical advice.
```

## Play Console Declarations Reference

- **Privacy Policy URL:** `https://github.com/ananthb/airsupply/blob/main/android/PRIVACY.md`
- **Source Code (GPL-3.0-only):** `https://github.com/ananthb/airsupply`
- **Data Safety:** No data collected by the developer; no data shared with third parties. All data stays on-device unless the user explicitly configures their own self-hosted server URL.
- **Health Apps Declaration:** Informational / personal sleep-tracking companion only; strictly read-only; not a medical device.
- **Foreground Service (`connectedDevice`):** Used only when the user explicitly enables opt-in All-Night Connected mode to maintain a live Bluetooth Classic stream overnight with a persistent notification.
