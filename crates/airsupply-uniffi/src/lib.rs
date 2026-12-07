//! UniFFI bindings exposing the pure-Rust `airsupply` crate to Kotlin (Android)
//! and Swift (iOS) with zero OpenSSL or C callback boilerplate.

use std::sync::Mutex;

use airsupply::protocol::{
    ALL_SIGNALS, SIG_ACTIVITY_FREQUENT, SIG_BLOWER_FLOW, SIG_BLOWER_PRESSURE, SIG_INSP_PRESSURE,
    SIG_LEAK, SIG_RESPIRATORY_EVENT, SIG_THERAPY_STATUS, STREAM_LEAK_2S,
    STREAM_MASK_PRESSURE_100HZ, STREAM_PRESSURE_50HZ, STREAM_REMAINING_RAMP, TIME_EPOCH,
};
use airsupply::{Error, Event, MasterPairKey, RequestId, Session, SessionState};
use serde_json::Value;

uniffi::setup_scaffolding!();

#[derive(Debug, thiserror::Error, uniffi::Error)]
pub enum AirsupplyError {
    #[error("invalid argument: {msg}")]
    InvalidArgument { msg: String },
    #[error("invalid state: {msg}")]
    InvalidState { msg: String },
    #[error("crypto error: {msg}")]
    Crypto { msg: String },
    #[error("framing error: {msg}")]
    Framing { msg: String },
    #[error("protocol error: {msg}")]
    Protocol { msg: String },
    #[error("device error: {msg}")]
    Device { msg: String },
}

impl From<Error> for AirsupplyError {
    fn from(err: Error) -> Self {
        match err {
            Error::InvalidArgument(msg) => Self::InvalidArgument { msg },
            Error::Hex(e) => Self::InvalidArgument { msg: e.to_string() },
            Error::InvalidState { expected, actual } => Self::InvalidState {
                msg: format!("expected {expected}, got {actual}"),
            },
            Error::Crypto(msg) => Self::Crypto { msg },
            Error::Framing(msg) => Self::Framing { msg },
            Error::Protocol(msg) => Self::Protocol { msg },
            Error::Json(e) => Self::Protocol { msg: e.to_string() },
            Error::Device(e) => Self::Device { msg: e.to_string() },
            Error::Io(e) => Self::Protocol { msg: e.to_string() },
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
pub enum AirsupplyState {
    Disconnected,
    Unpaired,
    Handshaking,
    SessionOpen,
}

impl From<SessionState> for AirsupplyState {
    fn from(s: SessionState) -> Self {
        match s {
            SessionState::Disconnected => Self::Disconnected,
            SessionState::Unpaired => Self::Unpaired,
            SessionState::Handshaking => Self::Handshaking,
            SessionState::SessionOpen => Self::SessionOpen,
        }
    }
}

#[derive(Debug, Clone, uniffi::Enum)]
pub enum AirsupplyEvent {
    Paired {
        master_pair_key_hex: String,
        session_key_hex: String,
    },
    SessionOpened {
        session_key_hex: String,
    },
    Response {
        id: u32,
        ok: bool,
        result_json: Option<String>,
        error_message: Option<String>,
    },
    Notification {
        method: String,
        raw_json: String,
    },
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct QueuedRequest {
    pub id: u32,
    pub tx_bytes: Vec<u8>,
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct FeedResult {
    pub events: Vec<AirsupplyEvent>,
    pub tx_bytes: Vec<u8>,
}

#[derive(uniffi::Object)]
pub struct AirsupplySession {
    inner: Mutex<Session>,
}

impl Default for AirsupplySession {
    fn default() -> Self {
        Self::new()
    }
}

#[uniffi::export]
impl AirsupplySession {
    #[uniffi::constructor]
    pub fn new() -> Self {
        Self {
            inner: Mutex::new(Session::new()),
        }
    }

    pub fn state(&self) -> AirsupplyState {
        self.inner
            .lock()
            .expect("session mutex poisoned")
            .state()
            .into()
    }

    /// Start SRP-6a pairing with the 4-digit PIN on the AirMini.
    /// Returns the outbound wire bytes to send over RFCOMM.
    pub fn start_pairing(&self, passkey: String) -> Result<Vec<u8>, AirsupplyError> {
        let mut s = self.inner.lock().expect("session mutex poisoned");
        s.start_pairing(&passkey)?;
        Ok(s.take_tx())
    }

    /// Start PIN-free reconnect with a stored 64-hex `masterPairKey`.
    /// Returns the outbound wire bytes to send over RFCOMM.
    pub fn start_reconnect(&self, master_pair_key_hex: String) -> Result<Vec<u8>, AirsupplyError> {
        let mpk = MasterPairKey::from_hex(&master_pair_key_hex)?;
        let mut s = self.inner.lock().expect("session mutex poisoned");
        s.start_reconnect(&mpk)?;
        Ok(s.take_tx())
    }

    /// Feed raw bytes read from the RFCOMM socket and return decoded events
    /// plus any follow-up handshake bytes to write back to the socket.
    pub fn feed(&self, data: Vec<u8>) -> Result<FeedResult, AirsupplyError> {
        let mut s = self.inner.lock().expect("session mutex poisoned");
        let raw_events = s.feed(&data)?;
        let tx_bytes = s.take_tx();
        let events = raw_events
            .into_iter()
            .map(|ev| match ev {
                Event::Paired {
                    master_pair_key,
                    session_key,
                } => AirsupplyEvent::Paired {
                    master_pair_key_hex: master_pair_key.to_hex_upper(),
                    session_key_hex: session_key.to_hex_upper(),
                },
                Event::SessionOpened { session_key } => AirsupplyEvent::SessionOpened {
                    session_key_hex: session_key.to_hex_upper(),
                },
                Event::Response { id, result } => match result {
                    Ok(v) => AirsupplyEvent::Response {
                        id: id.0,
                        ok: true,
                        result_json: Some(v.to_string()),
                        error_message: None,
                    },
                    Err(e) => AirsupplyEvent::Response {
                        id: id.0,
                        ok: false,
                        result_json: None,
                        error_message: Some(e.to_string()),
                    },
                },
                Event::Notification { method, raw } => AirsupplyEvent::Notification {
                    method,
                    raw_json: raw.to_string(),
                },
            })
            .collect();
        Ok(FeedResult { events, tx_bytes })
    }

    pub fn get_version(&self) -> Result<QueuedRequest, AirsupplyError> {
        self.queue(|s| s.get_version())
    }

    pub fn get_datetime(&self) -> Result<QueuedRequest, AirsupplyError> {
        self.queue(|s| s.get_datetime())
    }

    pub fn get_settings(&self) -> Result<QueuedRequest, AirsupplyError> {
        self.queue(|s| s.get_settings())
    }

    pub fn get_metrics(&self) -> Result<QueuedRequest, AirsupplyError> {
        self.queue(|s| s.get_metrics())
    }

    pub fn get_logged_data(
        &self,
        signals: Vec<String>,
        from_iso: String,
    ) -> Result<QueuedRequest, AirsupplyError> {
        let refs: Vec<&str> = signals.iter().map(String::as_str).collect();
        self.queue(|s| s.get_logged_data(&refs, &from_iso))
    }

    pub fn get_history(&self, from_iso: String) -> Result<QueuedRequest, AirsupplyError> {
        self.queue(|s| s.get_history(&from_iso))
    }

    pub fn start_stream(
        &self,
        stream_types: Vec<String>,
        sample_interval_ms: u32,
        report_interval_ms: u32,
    ) -> Result<QueuedRequest, AirsupplyError> {
        let refs: Vec<&str> = stream_types.iter().map(String::as_str).collect();
        self.queue(|s| s.start_stream(&refs, sample_interval_ms, report_interval_ms))
    }

    pub fn call(
        &self,
        method: String,
        params_json: Option<String>,
    ) -> Result<QueuedRequest, AirsupplyError> {
        let params: Option<Value> = match params_json {
            Some(ref p) => Some(serde_json::from_str(p).map_err(Error::from)?),
            None => None,
        };
        self.queue(|s| s.call(&method, params))
    }
}

impl AirsupplySession {
    fn queue(
        &self,
        f: impl FnOnce(&mut Session) -> airsupply::Result<RequestId>,
    ) -> Result<QueuedRequest, AirsupplyError> {
        let mut s = self.inner.lock().expect("session mutex poisoned");
        let id = f(&mut s)?;
        let tx_bytes = s.take_tx();
        Ok(QueuedRequest { id: id.0, tx_bytes })
    }
}

/// Default 5 nightly summary/event signals (fits in a single GetLoggedData batch).
#[uniffi::export]
pub fn nightly_signals() -> Vec<String> {
    vec![
        SIG_LEAK.into(),
        SIG_INSP_PRESSURE.into(),
        SIG_THERAPY_STATUS.into(),
        SIG_RESPIRATORY_EVENT.into(),
        SIG_ACTIVITY_FREQUENT.into(),
    ]
}

/// High-resolution 25 Hz diagnostic waveform signals (smaller on-device ring buffer).
#[uniffi::export]
pub fn diagnostic_25hz_signals() -> Vec<String> {
    vec![SIG_BLOWER_FLOW.into(), SIG_BLOWER_PRESSURE.into()]
}

/// All 14 known GetLoggedData signals.
#[uniffi::export]
pub fn all_logged_signals() -> Vec<String> {
    ALL_SIGNALS.iter().map(|s| (*s).into()).collect()
}

/// Default live-stream signals for StartStream.
#[uniffi::export]
pub fn stream_signals() -> Vec<String> {
    vec![
        STREAM_PRESSURE_50HZ.into(),
        STREAM_MASK_PRESSURE_100HZ.into(),
        STREAM_LEAK_2S.into(),
        STREAM_REMAINING_RAMP.into(),
    ]
}

/// Earliest ISO timestamp accepted by AirMini firmware for full history.
#[uniffi::export]
pub fn time_epoch() -> String {
    TIME_EPOCH.into()
}
