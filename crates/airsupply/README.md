# airsupply

Pure-Rust protocol library for ResMed AirMini CPAP devices over Bluetooth Classic RFCOMM/SPP.

## Features

- **Pure Rust, zero OpenSSL:** uses RustCrypto (`aes`, `cbc`, `sha2`, `hmac`) and `num-bigint` for RFC 5054 1024-bit SRP-6a pairing and AES-256-CBC session encryption.
- **Sans-I/O core (`Session`):** owns no sockets or threads — feed received RFCOMM bytes in and drain outbound frames out.
- **Sync & async helpers:** `SyncClient` (`std` feature, enabled by default) wraps any `std::io::Read + Write`, and `AsyncClient` (optional `tokio` feature) wraps any `tokio::io::AsyncRead + AsyncWrite + Unpin`.
- **Reads and writes:** supports `GetVersion`, `GetDateTime`, `Get`, `GetLoggedData`, `GetHistory`, `StartStream`, `SubscribeEvent`, as well as `Set` (both flat key/value and validated nested `SettingsPatch`), `EnterTherapy`, `EnterStandby`, `EnterMaskFit`, `DiscardPairKey`, `BtDisconnect`, and `EraseData`.

> **Safety note:** The AirMini is a medical device. `SettingsPatch` validates clinical bounds (pressure 4.0–20.0 cmH2O, EPR 1–3, ramp 0–45 min), and raw write methods are explicit. Always confirm configuration changes on the device itself before relying on them for therapy.

## Example (sans-I/O)

```rust,no_run
use airsupply::{Event, MasterPairKey, Session, SettingsPatch, FeatureProfilesPatch, Toggle};

let mut session = Session::new();
let key = MasterPairKey::from_hex("00112233445566778899AABBCCDDEEFF00112233445566778899AABBCCDDEEFF")?;
session.start_reconnect(&key)?;

// Send `session.take_tx()` over your RFCOMM transport, then feed incoming bytes:
// let events = session.feed(&rx_bytes)?;
// Once `Event::SessionOpened` arrives:
// let req_id = session.get_settings()?;
// let patch = SettingsPatch {
//     feature_profiles: Some(FeatureProfilesPatch {
//         smart_start: Some(Toggle::On),
//         ..Default::default()
//     }),
//     ..Default::default()
// };
// let write_id = session.set_patch(&patch)?;
# Ok::<(), airsupply::Error>(())
```

## License

Licensed under the [MIT License](LICENSE).

Protocol constants, framing details, and SRP-6a parameters are derived from [`libairmini`](https://github.com/psychoticbeef/libairmini) (BSD-2-Clause); see [`NOTICE`](NOTICE).
