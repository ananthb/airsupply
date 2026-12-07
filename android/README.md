# AirSupply for Android

Independent, open-source Android companion app for local CPAP therapy data
viewing and export over Bluetooth Classic RFCOMM/SPP, built with Kotlin,
Jetpack Compose, Room, WorkManager, and the pure-Rust
[`airsupply`](../crates/airsupply) crate via UniFFI (zero OpenSSL).

Licensed under **GPL-3.0-only** (see root [`LICENSE`](../LICENSE)).
See [`PRIVACY.md`](PRIVACY.md) for the privacy policy.

> **Informational use only:** AirSupply is strictly read-only, is not a medical
> device, and is not intended to diagnose, treat, cure, or prevent any medical
> condition.

## Features

- **Bluetooth Classic RFCOMM/SPP** directly to your compatible travel CPAP
  (SRP-6a pairing with the device's 4-digit PIN, then PIN-free reconnect).
- **Local recording (Room SQLite):** stores readings, setting history, and
  incremental logged nightly summaries & 25 Hz diagnostic waveforms locally.
- **Two sync modes:**
  - **Smart Sync (default):** periodic WorkManager sync that connects, pulls
    incremental on-device data, and disconnects. Lossless for ~30-day summaries
    and events (sync every 1–2 days for 25 Hz waveforms); live 50/100 Hz stream
    is not recorded.
  - **All-Night Connected Mode (opt-in):** Foreground Service holding RFCOMM
    open overnight for live 50/100 Hz streaming (higher battery use).
- **Opt-in Home Assistant add-on sync:** disabled by default so the app works
  100% standalone. When enabled (your AirSupply add-on URL over LAN or
  Tailscale, plus optional `AIRSUPPLY_UPLOAD_TOKEN` bearer token), uploads
  readings, history, logged data, and live stream samples directly to
  `POST /api/upload` on the add-on — which handles Home Assistant entity
  discovery, person assignment, and dashboard updates.

## Building locally

Requires Android SDK + NDK (`ANDROID_NDK_HOME`), `cargo-ndk`, and Gradle 8.11+:

```sh
rustup target add aarch64-linux-android armv7-linux-androideabi
RUSTFLAGS="-C link-arg=-Wl,-z,max-page-size=16384" \
  cargo ndk -t arm64-v8a -t armeabi-v7a -o android/app/src/main/jniLibs \
  build --release -p airsupply-uniffi
cargo build -p airsupply-uniffi
cargo run -p airsupply-uniffi --bin uniffi-bindgen -- generate \
  --library target/debug/libairsupply_uniffi.so \
  --language kotlin \
  --out-dir android/app/src/main/java
gradle -p android testDebugUnitTest assembleDebug bundleRelease
```

For signed Play Store `.aab` and direct-install `.apk` builds, generate a
release keystore once and store it safely:

```sh
keytool -genkeypair -v -keystore airsupply-release.jks -alias airsupply \
  -keyalg RSA -keysize 4096 -validity 10000
base64 -w0 airsupply-release.jks
```

Set `AIRSUPPLY_KEYSTORE_PATH`, `AIRSUPPLY_KEYSTORE_PASSWORD`,
`AIRSUPPLY_KEY_ALIAS`, and `AIRSUPPLY_KEY_PASSWORD` locally, or add
`AIRSUPPLY_KEYSTORE_B64`, `AIRSUPPLY_KEYSTORE_PASSWORD`, `AIRSUPPLY_KEY_ALIAS`,
and `AIRSUPPLY_KEY_PASSWORD` as GitHub repository secrets so `release.yml`
signs and publishes `.apk` and `.aab` assets on every `v*` tag.

## Verifying public builds (Sigstore)

Every released `.apk` and `.aab` includes a GitHub Artifact Attestation signed
via Sigstore (Fulcio + Rekor):

```sh
gh attestation verify airsupply-vX.Y.Z.apk --repo ananthb/airsupply
```
