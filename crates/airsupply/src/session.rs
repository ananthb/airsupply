//! Sans-I/O AirMini protocol state machine.
//!
//! [`Session`] owns no sockets, file descriptors, or threads. Outbound wire
//! bytes accumulate in an internal buffer drained via [`Session::take_tx`],
//! and inbound bytes are fed via [`Session::feed`], which returns decoded
//! [`Event`]s.

use serde_json::{json, Value};

use crate::crypto::{CryptoBackend, MasterPairKey, RustCrypto, SessionKey};
use crate::error::{Error, Result, RpcError};
use crate::framing::{
    encode_frame, Frame, Framer, VCID_PLAIN_TX, VCID_SECURE_RX, VCID_SECURE_TX,
};
use crate::protocol::{
    params_get, params_history, params_logged_data, params_set_setting, params_start_stream,
    SettingsPatch, ALL_SETTING_GROUPS, GROUP_MACHINE_METRICS, METHOD_BT_DISCONNECT,
    METHOD_CHECK_SESSION_INTEGRITY, METHOD_CONFIRM_KEY_EXCHANGE, METHOD_DISCARD_PAIR_KEY,
    METHOD_ENTER_MASK_FIT, METHOD_ENTER_STANDBY, METHOD_ENTER_THERAPY, METHOD_ERASE_DATA,
    METHOD_GET, METHOD_GET_DATETIME, METHOD_GET_HISTORY, METHOD_GET_LOGGED_DATA,
    METHOD_GET_VERSION, METHOD_REQUEST_SESSION, METHOD_SET, METHOD_START_KEY_EXCHANGE,
    METHOD_START_STREAM, METHOD_SUBSCRIBE_EVENT, NOTIFY_HEARTBEAT,
};
use crate::srp::{self, GROUP_BYTES};

/// Lifecycle state of an AirMini session.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
pub enum SessionState {
    Disconnected,
    Unpaired,
    Handshaking,
    SessionOpen,
}

impl std::fmt::Display for SessionState {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        let s = match self {
            Self::Disconnected => "disconnected",
            Self::Unpaired => "unpaired",
            Self::Handshaking => "handshaking",
            Self::SessionOpen => "session-open",
        };
        f.write_str(s)
    }
}

/// JSON-RPC request identifier returned when queuing an RPC call.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
pub struct RequestId(pub u32);

/// Events emitted by [`Session::feed`].
#[derive(Debug)]
pub enum Event {
    /// SRP-6a pairing succeeded and the encrypted session is now open.
    Paired {
        master_pair_key: MasterPairKey,
        session_key: SessionKey,
    },
    /// Reconnect (`RequestSession` + `CheckSessionIntegrity`) succeeded and
    /// the encrypted session is now open.
    SessionOpened { session_key: SessionKey },
    /// Response to an earlier RPC request with the given [`RequestId`].
    Response {
        id: RequestId,
        result: Result<Value>,
    },
    /// Unsolicited device notification (e.g. `LoggedData`, `StreamData`).
    Notification { method: String, raw: Value },
}

enum Handshake {
    PairingWaitServerPk {
        passkey: String,
        client_secret_a: [u8; 32],
    },
    PairingWaitConfirm {
        master_pair_key: MasterPairKey,
        expected_m2: [u8; 32],
    },
    ReconnectWaitChallenge {
        master_pair_key: MasterPairKey,
    },
    ReconnectWaitConfirm {
        master_pair_key: MasterPairKey,
        nonce: Vec<u8>,
    },
}

/// Sans-I/O protocol session for a ResMed AirMini.
pub struct Session<C: CryptoBackend = RustCrypto> {
    crypto: C,
    state: SessionState,
    framer: Framer,
    tx_buf: Vec<u8>,
    next_id: u32,
    handshake: Option<Handshake>,
    session_key: Option<SessionKey>,
    filter_heartbeats: bool,
}

impl Default for Session<RustCrypto> {
    fn default() -> Self {
        Self::new()
    }
}

impl Session<RustCrypto> {
    /// Create a new session using the pure-Rust [`RustCrypto`] backend.
    pub fn new() -> Self {
        Self::with_crypto(RustCrypto)
    }
}

impl<C: CryptoBackend> Session<C> {
    /// Create a new session with a custom [`CryptoBackend`].
    pub fn with_crypto(crypto: C) -> Self {
        Self {
            crypto,
            state: SessionState::Unpaired,
            framer: Framer::new(),
            tx_buf: Vec::new(),
            next_id: 1,
            handshake: None,
            session_key: None,
            filter_heartbeats: true,
        }
    }

    /// Current session state.
    pub fn state(&self) -> SessionState {
        self.state
    }

    /// Whether `HeartBeat` notifications are suppressed (default: `true`).
    pub fn set_filter_heartbeats(&mut self, filter: bool) {
        self.filter_heartbeats = filter;
    }

    /// Borrow queued outbound bytes without draining them.
    pub fn pending_tx(&self) -> &[u8] {
        &self.tx_buf
    }

    /// Drain all queued outbound wire bytes to send over the RFCOMM transport.
    pub fn take_tx(&mut self) -> Vec<u8> {
        std::mem::take(&mut self.tx_buf)
    }

    // ---- Handshake initiation ---------------------------------------------

    /// Start an SRP-6a pairing handshake using the PIN shown on the AirMini.
    ///
    /// Queues the `StartKeyExchange` frame into the outbound buffer; call
    /// [`Session::take_tx`] and write those bytes to the transport.
    pub fn start_pairing(&mut self, passkey: &str) -> Result<()> {
        if passkey.is_empty() {
            return Err(Error::InvalidArgument("passkey must not be empty".into()));
        }
        if self.state != SessionState::Unpaired {
            return Err(Error::InvalidState {
                expected: "unpaired",
                actual: self.state,
            });
        }

        let mut client_secret_a = [0u8; 32];
        self.crypto.random_bytes(&mut client_secret_a)?;
        let pub_a = srp::public_key(&client_secret_a);

        let params = json!({ "clientPk": hex::encode_upper(pub_a) });
        self.queue_plain_rpc(1, METHOD_START_KEY_EXCHANGE, Some(params))?;

        self.handshake = Some(Handshake::PairingWaitServerPk {
            passkey: passkey.to_owned(),
            client_secret_a,
        });
        self.state = SessionState::Handshaking;
        Ok(())
    }

    /// Start a hands-free reconnect handshake using a previously stored
    /// [`MasterPairKey`].
    ///
    /// Queues `RequestSession` into the outbound buffer.
    pub fn start_reconnect(&mut self, master_pair_key: &MasterPairKey) -> Result<()> {
        if self.state != SessionState::Unpaired {
            return Err(Error::InvalidState {
                expected: "unpaired",
                actual: self.state,
            });
        }

        self.queue_plain_rpc(2, METHOD_REQUEST_SESSION, None)?;
        self.handshake = Some(Handshake::ReconnectWaitChallenge {
            master_pair_key: master_pair_key.clone(),
        });
        self.state = SessionState::Handshaking;
        Ok(())
    }

    // ---- Inbound byte processing ------------------------------------------

    /// Feed raw bytes received from the RFCOMM transport into the session.
    ///
    /// May queue follow-up handshake frames into the outbound buffer (check
    /// [`Session::take_tx`] after calling `feed`).
    pub fn feed(&mut self, data: &[u8]) -> Result<Vec<Event>> {
        let frames = self.framer.push(data);
        let mut events = Vec::new();

        for frame in frames {
            if self.session_key.is_some() {
                if let Some(ev) = self.handle_session_frame(frame)? {
                    events.push(ev);
                }
            } else if self.handshake.is_some() {
                if let Some(ev) = self.handle_handshake_frame(frame)? {
                    events.push(ev);
                }
            }
            // Stray frames before any handshake is started are ignored.
        }

        Ok(events)
    }

    // ---- Encrypted RPC requests (read & write) ----------------------------

    /// Send an arbitrary encrypted JSON-RPC 2.0 request on the secure channel.
    pub fn call(&mut self, method: &str, params: Option<Value>) -> Result<RequestId> {
        if method.is_empty() {
            return Err(Error::InvalidArgument("method must not be empty".into()));
        }
        if self.session_key.is_none() {
            return Err(Error::InvalidState {
                expected: "session-open",
                actual: self.state,
            });
        }

        let id = self.next_id;
        self.next_id = self.next_id.wrapping_add(1).max(1);
        self.queue_encrypted_rpc(id, method, params)?;
        Ok(RequestId(id))
    }

    /// `GetVersion` — firmware versions and supported RPC method list.
    pub fn get_version(&mut self) -> Result<RequestId> {
        self.call(METHOD_GET_VERSION, None)
    }

    /// `GetDateTime` — device UTC clock.
    pub fn get_datetime(&mut self) -> Result<RequestId> {
        self.call(METHOD_GET_DATETIME, None)
    }

    /// `Get` — read one or more setting groups or keys.
    pub fn get(&mut self, keys: &[&str]) -> Result<RequestId> {
        self.call(METHOD_GET, Some(params_get(keys)))
    }

    /// `Get` for all four therapy/feature setting groups (`FGState`,
    /// `ActiveTherapyProfile`, `FeatureProfiles`, `TherapyProfiles`).
    pub fn get_settings(&mut self) -> Result<RequestId> {
        self.get(ALL_SETTING_GROUPS)
    }

    /// `Get` for `MachineMetrics` (run meters, last therapy timestamp).
    pub fn get_metrics(&mut self) -> Result<RequestId> {
        self.get(&[GROUP_MACHINE_METRICS])
    }

    /// `GetLoggedData` — request stored therapy/diagnostic signals since `from_iso`.
    pub fn get_logged_data(&mut self, signals: &[&str], from_iso: &str) -> Result<RequestId> {
        let params = params_logged_data(signals, from_iso)?;
        self.call(METHOD_GET_LOGGED_DATA, Some(params))
    }

    /// `GetHistory` — request setting change history since `from_iso`.
    pub fn get_history(&mut self, from_iso: &str) -> Result<RequestId> {
        self.call(METHOD_GET_HISTORY, Some(params_history(from_iso)))
    }

    /// `StartStream` — start live streaming of selected signals.
    pub fn start_stream(
        &mut self,
        stream_types: &[&str],
        sample_interval_ms: u32,
        report_interval_ms: u32,
    ) -> Result<RequestId> {
        self.call(
            METHOD_START_STREAM,
            Some(params_start_stream(
                stream_types,
                sample_interval_ms,
                report_interval_ms,
            )),
        )
    }

    /// `SubscribeEvent` — subscribe to device events.
    pub fn subscribe_event(&mut self, params: Value) -> Result<RequestId> {
        self.call(METHOD_SUBSCRIBE_EVENT, Some(params))
    }

    // ---- Write & control methods ------------------------------------------

    /// `Set` using the flat `{"setting": key, "value": value}` shape.
    pub fn set_setting(&mut self, key: &str, value: impl Into<Value>) -> Result<RequestId> {
        if key.is_empty() {
            return Err(Error::InvalidArgument("setting key must not be empty".into()));
        }
        self.call(METHOD_SET, Some(params_set_setting(key, value.into())))
    }

    /// `Set` using a validated, nested [`SettingsPatch`] matching the `Get`
    /// profile structure (`ActiveTherapyProfile`, `FeatureProfiles`,
    /// `TherapyProfiles`).
    pub fn set_patch(&mut self, patch: &SettingsPatch) -> Result<RequestId> {
        let params = patch.to_params()?;
        self.call(METHOD_SET, Some(params))
    }

    /// `Set` with an arbitrary raw JSON `params` payload.
    pub fn set_raw(&mut self, params: Value) -> Result<RequestId> {
        self.call(METHOD_SET, Some(params))
    }

    /// `EnterTherapy` — start therapy blower operation.
    pub fn enter_therapy(&mut self) -> Result<RequestId> {
        self.call(METHOD_ENTER_THERAPY, None)
    }

    /// `EnterStandby` — return the device to standby.
    pub fn enter_standby(&mut self) -> Result<RequestId> {
        self.call(METHOD_ENTER_STANDBY, None)
    }

    /// `EnterMaskFit` — start the mask-fit check mode.
    pub fn enter_mask_fit(&mut self) -> Result<RequestId> {
        self.call(METHOD_ENTER_MASK_FIT, None)
    }

    /// `DiscardPairKey` — clear the pairing key on the device.
    pub fn discard_pair_key(&mut self) -> Result<RequestId> {
        self.call(METHOD_DISCARD_PAIR_KEY, None)
    }

    /// `BtDisconnect` — ask the device to close the Bluetooth link.
    pub fn bt_disconnect(&mut self) -> Result<RequestId> {
        self.call(METHOD_BT_DISCONNECT, None)
    }

    /// `EraseData` — erase stored therapy data on the device.
    pub fn erase_data(&mut self) -> Result<RequestId> {
        self.call(METHOD_ERASE_DATA, None)
    }

    // ---- Internal framing & crypto helpers --------------------------------

    fn format_rpc(id: u32, method: &str, params: Option<Value>) -> Result<String> {
        // Key order matches libfiglib's Json::FastWriter (alphabetical).
        let msg = match params {
            Some(p) => format!(
                "{{\"id\":{id},\"jsonrpc\":\"2.0\",\"method\":{},\"params\":{}}}",
                serde_json::to_string(method)?,
                serde_json::to_string(&p)?,
            ),
            None => format!(
                "{{\"id\":{id},\"jsonrpc\":\"2.0\",\"method\":{}}}",
                serde_json::to_string(method)?,
            ),
        };
        Ok(msg)
    }

    fn queue_plain_rpc(&mut self, id: u32, method: &str, params: Option<Value>) -> Result<()> {
        let json = Self::format_rpc(id, method, params)?;
        let frame = encode_frame(VCID_PLAIN_TX, json.as_bytes())?;
        self.tx_buf.extend_from_slice(&frame);
        Ok(())
    }

    fn queue_encrypted_rpc(&mut self, id: u32, method: &str, params: Option<Value>) -> Result<()> {
        let sk = self.session_key.as_ref().ok_or(Error::InvalidState {
            expected: "session-open",
            actual: self.state,
        })?;
        let json = Self::format_rpc(id, method, params)?;
        let jbytes = json.as_bytes();
        if jbytes.len() > u16::MAX as usize {
            return Err(Error::Framing("JSON-RPC message exceeds u16 length".into()));
        }

        // Encrypted datagram = [u16 LE json_len][JSON][zero-pad to 16].
        let datagram_len = 2 + jbytes.len();
        let padded_len = (datagram_len + 15) & !15;
        let mut pt = vec![0u8; padded_len];
        pt[0..2].copy_from_slice(&(jbytes.len() as u16).to_le_bytes());
        pt[2..2 + jbytes.len()].copy_from_slice(jbytes);

        let mut iv = [0u8; 16];
        self.crypto.random_bytes(&mut iv)?;
        let ct = self.crypto.aes256_cbc_encrypt(sk.as_bytes(), &iv, &pt)?;

        let mut payload = Vec::with_capacity(16 + ct.len());
        payload.extend_from_slice(&iv);
        payload.extend_from_slice(&ct);

        let frame = encode_frame(VCID_SECURE_TX, &payload)?;
        self.tx_buf.extend_from_slice(&frame);
        Ok(())
    }

    fn handle_handshake_frame(&mut self, frame: Frame) -> Result<Option<Event>> {
        let text = match std::str::from_utf8(&frame.payload) {
            Ok(s) => s,
            Err(_) => return Ok(None),
        };
        let Some(json_slice) = extract_json_object(text) else {
            return Ok(None);
        };
        let val: Value = match serde_json::from_str(json_slice) {
            Ok(v) => v,
            Err(_) => return Ok(None),
        };

        // Ignore async HeartBeat notifications during handshake.
        if val.get("method").and_then(Value::as_str) == Some(NOTIFY_HEARTBEAT) {
            return Ok(None);
        }

        if let Some(err_val) = val.get("error") {
            self.handshake = None;
            self.state = SessionState::Unpaired;
            let rpc_err = parse_rpc_error(err_val);
            return Err(Error::Device(rpc_err));
        }

        // Device replies may place handshake fields either at top level or under "result".
        let body = val.get("result").unwrap_or(&val);

        let hs = self.handshake.take().expect("checked is_some");
        match hs {
            Handshake::PairingWaitServerPk {
                passkey,
                client_secret_a,
            } => {
                let Some(server_pk_hex) = body.get("serverPk").and_then(Value::as_str) else {
                    self.state = SessionState::Unpaired;
                    return Err(Error::Protocol("missing serverPk in handshake".into()));
                };
                let Some(salt_hex) = body.get("salt").and_then(Value::as_str) else {
                    self.state = SessionState::Unpaired;
                    return Err(Error::Protocol("missing salt in handshake".into()));
                };

                let server_b_vec = hex::decode(server_pk_hex)?;
                let server_b: [u8; GROUP_BYTES] = server_b_vec.try_into().map_err(|_| {
                    self.state = SessionState::Unpaired;
                    Error::Protocol("serverPk must be 128 bytes".into())
                })?;
                let salt = hex::decode(salt_hex)?;

                let out = srp::client_compute(
                    &self.crypto,
                    &passkey,
                    &salt,
                    &server_b,
                    &client_secret_a,
                )?;

                let params = json!({
                    "clientConfirmation": hex::encode_upper(out.client_m1),
                });
                self.queue_plain_rpc(2, METHOD_CONFIRM_KEY_EXCHANGE, Some(params))?;
                self.handshake = Some(Handshake::PairingWaitConfirm {
                    master_pair_key: out.master_pair_key,
                    expected_m2: out.expected_m2,
                });
                Ok(None)
            }
            Handshake::PairingWaitConfirm {
                master_pair_key,
                expected_m2,
            } => {
                let Some(sconf_hex) = body.get("serverConfirmation").and_then(Value::as_str)
                else {
                    self.state = SessionState::Unpaired;
                    return Err(Error::Protocol(
                        "missing serverConfirmation in handshake".into(),
                    ));
                };
                let Some(nonce_hex) = body.get("nonce").and_then(Value::as_str) else {
                    self.state = SessionState::Unpaired;
                    return Err(Error::Protocol("missing nonce in handshake".into()));
                };

                let sconf = hex::decode(sconf_hex)?;
                if sconf.len() != 32 || !ct_eq(&sconf, &expected_m2) {
                    self.state = SessionState::Unpaired;
                    return Err(Error::Protocol("SRP server proof M2 mismatch".into()));
                }
                let nonce = hex::decode(nonce_hex)?;
                let session_key = srp::derive_session_key(&self.crypto, &master_pair_key, &nonce);

                self.session_key = Some(session_key.clone());
                self.state = SessionState::SessionOpen;
                Ok(Some(Event::Paired {
                    master_pair_key,
                    session_key,
                }))
            }
            Handshake::ReconnectWaitChallenge { master_pair_key } => {
                let Some(chal_hex) = body.get("challenge").and_then(Value::as_str) else {
                    self.state = SessionState::Unpaired;
                    return Err(Error::Protocol("missing challenge in reconnect".into()));
                };
                let Some(nonce_hex) = body.get("nonce").and_then(Value::as_str) else {
                    self.state = SessionState::Unpaired;
                    return Err(Error::Protocol("missing nonce in reconnect".into()));
                };

                let chal = hex::decode(chal_hex)?;
                let nonce = hex::decode(nonce_hex)?;
                let resp = self.crypto.hmac_sha256(master_pair_key.as_bytes(), &chal);

                let params = json!({ "response": hex::encode_upper(resp) });
                self.queue_plain_rpc(3, METHOD_CHECK_SESSION_INTEGRITY, Some(params))?;
                self.handshake = Some(Handshake::ReconnectWaitConfirm {
                    master_pair_key,
                    nonce,
                });
                Ok(None)
            }
            Handshake::ReconnectWaitConfirm {
                master_pair_key,
                nonce,
            } => {
                let confirmed = body
                    .get("confirmation")
                    .and_then(Value::as_bool)
                    .unwrap_or(false);
                if !confirmed {
                    self.state = SessionState::Unpaired;
                    return Err(Error::Protocol("reconnect not confirmed by device".into()));
                }

                let session_key = srp::derive_session_key(&self.crypto, &master_pair_key, &nonce);
                self.session_key = Some(session_key.clone());
                self.state = SessionState::SessionOpen;
                Ok(Some(Event::SessionOpened { session_key }))
            }
        }
    }

    fn handle_session_frame(&mut self, frame: Frame) -> Result<Option<Event>> {
        let json_bytes: Vec<u8> = if frame.vcid == VCID_SECURE_RX {
            let sk = self.session_key.as_ref().expect("checked is_some");
            if frame.payload.len() < 32 || (frame.payload.len() - 16) % 16 != 0 {
                return Ok(None);
            }
            let iv: [u8; 16] = frame.payload[..16].try_into().unwrap();
            let pt = self
                .crypto
                .aes256_cbc_decrypt(sk.as_bytes(), &iv, &frame.payload[16..])?;

            // Strip [u16 LE json_len] prefix if valid; otherwise fall back to scanning `{...}`.
            let declared_len = u16::from_le_bytes([pt[0], pt[1]]) as usize;
            if declared_len > 0 && 2 + declared_len <= pt.len() && pt[2] == b'{' {
                pt[2..2 + declared_len].to_vec()
            } else {
                pt
            }
        } else {
            // Plaintext frame on 0x0392 (errors/heartbeats).
            frame.payload
        };

        let text = match std::str::from_utf8(&json_bytes) {
            Ok(s) => s,
            Err(_) => return Ok(None),
        };
        let Some(json_slice) = extract_json_object(text) else {
            return Ok(None);
        };
        let val: Value = serde_json::from_str(json_slice)?;

        if let Some(id_u64) = val.get("id").and_then(Value::as_u64) {
            let id = RequestId(id_u64 as u32);
            if let Some(res) = val.get("result") {
                return Ok(Some(Event::Response {
                    id,
                    result: Ok(res.clone()),
                }));
            }
            if let Some(err) = val.get("error") {
                return Ok(Some(Event::Response {
                    id,
                    result: Err(Error::Device(parse_rpc_error(err))),
                }));
            }
            return Ok(Some(Event::Response {
                id,
                result: Err(Error::Protocol(
                    "JSON-RPC response missing both result and error".into(),
                )),
            }));
        }

        if let Some(method) = val.get("method").and_then(Value::as_str) {
            if self.filter_heartbeats && method == NOTIFY_HEARTBEAT {
                return Ok(None);
            }
            return Ok(Some(Event::Notification {
                method: method.to_owned(),
                raw: val,
            }));
        }

        Ok(None)
    }
}

fn parse_rpc_error(v: &Value) -> RpcError {
    if let Ok(err) = serde_json::from_value::<RpcError>(v.clone()) {
        return err;
    }
    RpcError {
        code: v.get("code").and_then(Value::as_i64).unwrap_or(-1),
        message: v
            .get("message")
            .and_then(Value::as_str)
            .map(str::to_owned)
            .unwrap_or_else(|| v.to_string()),
        data: v.get("data").cloned(),
    }
}

fn ct_eq(a: &[u8], b: &[u8]) -> bool {
    if a.len() != b.len() {
        return false;
    }
    let mut diff = 0u8;
    for (&x, &y) in a.iter().zip(b.iter()) {
        diff |= x ^ y;
    }
    diff == 0
}

/// Find the first complete top-level JSON object `{...}` in `s`.
fn extract_json_object(s: &str) -> Option<&str> {
    let bytes = s.as_bytes();
    let start = bytes.iter().position(|&b| b == b'{')?;
    let mut depth = 0usize;
    let mut in_str = false;
    let mut esc = false;

    for (i, &b) in bytes[start..].iter().enumerate() {
        if in_str {
            if esc {
                esc = false;
            } else if b == b'\\' {
                esc = true;
            } else if b == b'"' {
                in_str = false;
            }
        } else {
            match b {
                b'"' => in_str = true,
                b'{' => depth += 1,
                b'}' => {
                    depth -= 1;
                    if depth == 0 {
                        return Some(&s[start..=start + i]);
                    }
                }
                _ => {}
            }
        }
    }
    None
}
