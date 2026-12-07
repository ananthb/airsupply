# airsupply

Monitor and control a ResMed AirMini CPAP over Bluetooth Classic: a Home
Assistant add-on, a Lovelace card, and the pure-Rust [`airsupply`](crates/airsupply)
protocol crate.

Bluetooth Classic, not BLE, so the host must be within about ten metres of the
machine.

## Install (Home Assistant add-on)

[![Add repository to your Home Assistant instance](https://my.home-assistant.io/badges/supervisor_add_addon_repository.svg)](https://my.home-assistant.io/redirect/supervisor_add_addon_repository/?repository_url=https%3A%2F%2Fgithub.com%2Fananthb%2Fhass-addons)

Add `https://github.com/ananthb/hass-addons` as an add-on repository, install
**airsupply**, open it from the sidebar. Install the Mosquitto broker add-on
too; that is how the sensors get out. [Add-on docs][docs].

[docs]: https://github.com/ananthb/hass-addons/blob/main/airsupply/DOCS.md

## The Rust crate (`airsupply`)

[`crates/airsupply`](crates/airsupply) is a pure-Rust, zero-OpenSSL protocol
library supporting both reads and writes (`GetVersion`, `GetDateTime`, `Get`,
`Set`, `GetLoggedData`, `GetHistory`, `StartStream`, `EnterTherapy`,
`EnterStandby`, `EnterMaskFit`, etc.), with a sans-I/O `Session` core plus
optional `std::io` (`SyncClient`) and `tokio` (`AsyncClient`) wrappers.

## The card

Fourteen nights of therapy as bars against the four-hour mark. Install through
HACS as a Dashboard repository pointing here, or copy
`card/airsupply-card.js` into `config/www/` and add it as a resource.

```yaml
type: custom:airsupply-card
entity: sensor.airsupply_<machine>_therapy_hours
```

Options: `nights` (14), `goal` (4), `title`, `only_owner`. With
`only_owner: true` the card shows only to the user the machine is assigned to.

`card/preview.html` opens in any browser with invented data.

## Layout

| | |
|---|---|
| `crates/airsupply/` | pure-Rust protocol library (`airsupply` crate, **MIT**) |
| `crates/airsupply-ffi/` | C ABI `cdylib` (`libairsupply.so`, **MIT**) used by the Python add-on |
| `crates/airsupply-uniffi/` | UniFFI mobile bindings (**MIT**) used by the Android app |
| `android/` | Kotlin + Jetpack Compose Android app (**GPL-3.0-only**) |
| `airsupply/` | the Home Assistant add-on image (**GPL-3.0-only**) |
| `card/` | the Lovelace card (**GPL-3.0-only**) |
| `docs/protocol.md` | the transport, and what is known versus assumed |
| `docs/verify.md` | what is confirmed against a real machine |

## Licence

- The Home Assistant add-on, web UI, and Lovelace card are licensed under
  **GPL-3.0-only** ([`LICENSE`](LICENSE)).
- The [`airsupply`](crates/airsupply) Rust crate (and `airsupply-ffi`) are
  licensed under **MIT** ([`crates/airsupply/LICENSE`](crates/airsupply/LICENSE)),
  with BSD-2-Clause attribution to [`libairmini`](https://github.com/psychoticbeef/libairmini)
  in [`crates/airsupply/NOTICE`](crates/airsupply/NOTICE).
