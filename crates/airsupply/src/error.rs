use serde::{Deserialize, Serialize};
use thiserror::Error;

use crate::session::SessionState;

/// Convenience result alias for this crate.
pub type Result<T> = std::result::Result<T, Error>;

/// Known JSON-RPC error codes returned by the AirMini firmware.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
pub enum RpcErrorCode {
    /// Wrong channel or malformed datagram (`-32700`).
    ParseError,
    /// Invalid parameters, e.g. `fromTime < 2001` (`-32602`).
    InvalidParams,
    /// More than [`crate::protocol::MAX_SIGNALS_PER_REQUEST`] signals requested (`-11002`).
    TooManySignalsRequested,
    /// Malformed request object (`-11201`).
    InvalidObject,
    /// Any other firmware-defined error code.
    Other(i64),
}

impl RpcErrorCode {
    /// Convert a numeric JSON-RPC error code to [`RpcErrorCode`].
    pub const fn from_code(code: i64) -> Self {
        match code {
            -32700 => Self::ParseError,
            -32602 => Self::InvalidParams,
            -11002 => Self::TooManySignalsRequested,
            -11201 => Self::InvalidObject,
            other => Self::Other(other),
        }
    }

    /// Return the raw numeric error code.
    pub const fn code(self) -> i64 {
        match self {
            Self::ParseError => -32700,
            Self::InvalidParams => -32602,
            Self::TooManySignalsRequested => -11002,
            Self::InvalidObject => -11201,
            Self::Other(c) => c,
        }
    }

    /// Human-readable name matching the firmware vocabulary.
    pub const fn name(self) -> &'static str {
        match self {
            Self::ParseError => "ParseError",
            Self::InvalidParams => "InvalidParams",
            Self::TooManySignalsRequested => "TooManySignalsRequested",
            Self::InvalidObject => "InvalidObject",
            Self::Other(_) => "unknown",
        }
    }
}

/// JSON-RPC error object returned by the AirMini device.
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct RpcError {
    pub code: i64,
    #[serde(default)]
    pub message: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub data: Option<serde_json::Value>,
}

impl RpcError {
    /// Classify the numeric code into [`RpcErrorCode`].
    pub fn kind(&self) -> RpcErrorCode {
        RpcErrorCode::from_code(self.code)
    }
}

impl std::fmt::Display for RpcError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        if self.message.is_empty() {
            write!(f, "RPC error {} ({})", self.code, self.kind().name())
        } else {
            write!(
                f,
                "RPC error {} ({}): {}",
                self.code,
                self.kind().name(),
                self.message
            )
        }
    }
}

/// Errors produced by the `airsupply` protocol library.
#[derive(Debug, Error)]
pub enum Error {
    #[error("invalid argument: {0}")]
    InvalidArgument(String),

    #[error("invalid session state: expected {expected}, got {actual}")]
    InvalidState {
        expected: &'static str,
        actual: SessionState,
    },

    #[error("crypto error: {0}")]
    Crypto(String),

    #[error("framing error: {0}")]
    Framing(String),

    #[error("protocol error: {0}")]
    Protocol(String),

    #[error("device returned error: {0}")]
    Device(RpcError),

    #[error("JSON error: {0}")]
    Json(#[from] serde_json::Error),

    #[error("hex decode error: {0}")]
    Hex(#[from] hex::FromHexError),

    #[cfg(feature = "std")]
    #[error("I/O error: {0}")]
    Io(#[from] std::io::Error),
}
