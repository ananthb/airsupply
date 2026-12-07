//! Pure-Rust protocol library for ResMed AirMini CPAP devices over Bluetooth
//! Classic RFCOMM/SPP.
//!
//! # Architecture
//!
//! - **Sans-I/O core ([`Session`])**: handles NCP framing, IEEE 802.3 CRC-32,
//!   SRP-6a pairing, HMAC reconnect, AES-256-CBC session encryption, and
//!   JSON-RPC 2.0 read & write commands with zero OS Bluetooth dependencies.
//! - **Sync I/O helper ([`SyncClient`], default `std` feature)**: wraps any
//!   `std::io::Read + Write` byte stream.
//! - **Async I/O helper ([`AsyncClient`], optional `tokio` feature)**: wraps
//!   any `tokio::io::AsyncRead + AsyncWrite + Unpin` stream.
//!
//! # Safety note on writes
//!
//! The AirMini is a medical device. Typed write helpers such as
//! [`SettingsPatch`] validate clinical pressure/EPR/ramp bounds before
//! serializing, and raw `Set` / control commands are exposed explicitly. Verify
//! changes on the device before relying on them for therapy.

pub mod crypto;
pub mod error;
pub mod framing;
#[cfg(feature = "std")]
pub mod io;
pub mod protocol;
pub mod session;
pub mod srp;

pub use crypto::{CryptoBackend, MasterPairKey, RustCrypto, SessionKey};
pub use error::{Error, Result, RpcError, RpcErrorCode};
pub use framing::{encode_frame, Frame, Framer};
#[cfg(feature = "tokio")]
pub use io::AsyncClient;
#[cfg(feature = "std")]
pub use io::{Notification, SyncClient};
pub use protocol::{
    AutoSetProfilePatch, CpapProfilePatch, EprType, FeatureProfilesPatch, SettingKey,
    SettingsPatch, TherapyMode, TherapyProfileName, Toggle,
};
pub use session::{Event, RequestId, Session, SessionState};
