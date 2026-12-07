# AirSupply for Android

Open-source Android replacement for the ResMed AirMini app, built with Kotlin,
Jetpack Compose, Room, WorkManager, and the pure-Rust [`airsupply`](../crates/airsupply)
crate via UniFFI (zero OpenSSL).

Licensed under **GPL-3.0-only** (see root [`LICENSE`](../LICENSE)).

## Features

- **Bluetooth Classic RFCOMM/SPP** directly to your AirMini (SRP-6a pairing with
  the 4-digit PIN, then PIN-free reconnect).
- **Local recording (Room SQLite):** stores readings, `GetHistory`, and
  incremental `GetLoggedData` nightly summaries & 25 Hz diagnostic waveforms on
  the phone.
- **Two sync modes:**
  - **Smart Sync (default):** periodic WorkManager sync that connects, pulls
    incremental on-device data, and disconnects. Lossless for ~30-day summaries
    and events (sync every 1–2 days for 25 Hz waveforms); live 50/100 Hz stream
    is not recorded.
  - **All-Night Connected Mode (opt-in):** Foreground Service holding RFCOMM
    open overnight for live 50/100 Hz `StartStream` metrics (higher battery use).
- **Opt-in Home Assistant MQTT Bridge:** disabled by default so the app works
  100% standalone. When enabled (LAN or Tailscale MQTT broker), publishes the
  exact same `airsupply_<mac>_*` Home Assistant MQTT Discovery entities as the
  HA add-on.

## Building locally

Requires Android SDK + NDK (`ANDROID_NDK_HOME`), `cargo-ndk`, and Gradle 8.11+:

```sh
rustup target add aarch64-linux-android armv7-linux-androideabi
cargo ndk -t arm64-v8a -t armeabi-v7a -o android/app/src/main/jniLibs \
  build --release -p airsupply-uniffi
cargo build -p airsupply-uniffi
cargo run -p airsupply-uniffi --bin uniffi-bindgen -- generate \
  --library target/debug/libairsupply_uniffi.so \
  --language kotlin \
  --out-dir android/app/src/main/java
gradle -p android testDebugUnitTest assembleDebug
```
