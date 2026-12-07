# AirSupply Privacy Policy

AirSupply is an independent, open-source companion app for viewing and locally
exporting personal CPAP therapy data over Bluetooth Classic.

## Data collected

**None.** AirSupply does not collect, sell, or transmit any personal or health
data to the developer or any third party. There are no analytics, crash
reporters, advertising SDKs, or cloud accounts.

## Local storage

- Pairing keys, therapy summaries, and synced logs are stored locally on your
  device in app-private storage (`airsupply.db` and app preferences).
- You can delete all stored data at any time by clearing app storage or
  uninstalling the app.

## Optional Home Assistant add-on sync

- Disabled by default.
- If you explicitly enable it and enter your own AirSupply add-on URL, AirSupply
  uploads therapy data directly over HTTP/HTTPS to **your** add-on instance only.

## Permissions

- **Bluetooth (`BLUETOOTH_CONNECT`, `BLUETOOTH_SCAN`)**: used solely to connect
  locally to your paired CPAP machine over Bluetooth Classic RFCOMM.
- **Notifications & Connected Device Foreground Service**: used only when you
  explicitly enable All-Night Connected Mode.
- **Internet**: used only if you enable optional sync to your own AirSupply add-on.

## Contact

Source code and issue tracker: https://github.com/ananthb/airsupply
