//! C ABI shared library (`libairsupply.so`) wrapping the pure-Rust `airsupply` crate.
//!
//! Designed for `ctypes` / C callers (such as the AirSupply Home Assistant add-on)
//! with zero OpenSSL or external runtime dependencies.

#![allow(clippy::missing_safety_doc)]

use std::collections::HashMap;
use std::ffi::{c_char, c_int, c_void, CStr, CString};
use std::ptr;
use std::slice;

use airsupply::{Error, Event, MasterPairKey, RequestId, Session, SessionState};
use serde_json::{json, Value};

pub const OK: c_int = 0;
pub const ERR_INVALID: c_int = 1;
pub const ERR_STATE: c_int = 2;
pub const ERR_NOMEM: c_int = 3;
pub const ERR_TRANSPORT: c_int = 4;
pub const ERR_CRYPTO: c_int = 5;
pub const ERR_FRAMING: c_int = 6;
pub const ERR_PROTOCOL: c_int = 7;
pub const ERR_DEVICE: c_int = 8;

pub const STATE_DISCONNECTED: c_int = 0;
pub const STATE_UNPAIRED: c_int = 1;
pub const STATE_HANDSHAKING: c_int = 2;
pub const STATE_SESSION_OPEN: c_int = 3;

pub type SendFn = unsafe extern "C" fn(user: *mut c_void, data: *const u8, len: usize) -> c_int;
pub type LogFn = unsafe extern "C" fn(user: *mut c_void, line: *const c_char);
pub type ResponseFn = unsafe extern "C" fn(
    user: *mut c_void,
    status: c_int,
    result_json: *const c_char,
    error_json: *const c_char,
);
pub type NotifyFn =
    unsafe extern "C" fn(user: *mut c_void, method: *const c_char, payload_json: *const c_char);

#[repr(C)]
pub struct AirsupplyConfig {
    pub send: Option<SendFn>,
    pub send_user: *mut c_void,
    pub log: Option<LogFn>,
    pub log_user: *mut c_void,
}

#[derive(Clone, Copy)]
struct Callback {
    cb: ResponseFn,
    user: *mut c_void,
}

pub struct AirsupplyHandle {
    session: Session,
    send: SendFn,
    send_user: *mut c_void,
    log: Option<LogFn>,
    log_user: *mut c_void,
    notify: Option<NotifyFn>,
    notify_user: *mut c_void,
    hs_cb: Option<Callback>,
    pending: HashMap<u32, Callback>,
}

impl AirsupplyHandle {
    fn log_msg(&self, msg: &str) {
        if let Some(log_fn) = self.log {
            if let Ok(c) = CString::new(msg) {
                unsafe { log_fn(self.log_user, c.as_ptr()) };
            }
        }
    }

    fn flush_tx(&mut self) -> c_int {
        let tx = self.session.take_tx();
        if tx.is_empty() {
            return OK;
        }
        let rc = unsafe { (self.send)(self.send_user, tx.as_ptr(), tx.len()) };
        if rc == 0 {
            OK
        } else {
            ERR_TRANSPORT
        }
    }

    fn invoke_cb(cb: Callback, status: c_int, result: Option<&str>, error: Option<&str>) {
        let res_c = result.and_then(|s| CString::new(s).ok());
        let err_c = error.and_then(|s| CString::new(s).ok());
        let res_ptr = res_c.as_ref().map_or(ptr::null(), |c| c.as_ptr());
        let err_ptr = err_c.as_ref().map_or(ptr::null(), |c| c.as_ptr());
        unsafe { (cb.cb)(cb.user, status, res_ptr, err_ptr) };
    }
}

fn error_to_status(err: &Error) -> c_int {
    match err {
        Error::InvalidArgument(_) | Error::Hex(_) => ERR_INVALID,
        Error::InvalidState { .. } => ERR_STATE,
        Error::Crypto(_) => ERR_CRYPTO,
        Error::Framing(_) => ERR_FRAMING,
        Error::Protocol(_) | Error::Json(_) => ERR_PROTOCOL,
        Error::Device(_) => ERR_DEVICE,
        Error::Io(_) => ERR_TRANSPORT,
    }
}

unsafe fn cstr_to_str<'a>(p: *const c_char) -> Option<&'a str> {
    if p.is_null() {
        return None;
    }
    CStr::from_ptr(p).to_str().ok()
}

unsafe fn str_array(arr: *const *const c_char, count: usize) -> Option<Vec<&'static str>> {
    if count == 0 {
        return Some(Vec::new());
    }
    if arr.is_null() {
        return None;
    }
    let slice = slice::from_raw_parts(arr, count);
    let mut out = Vec::with_capacity(count);
    for &p in slice {
        let s = cstr_to_str(p)?;
        out.push(s);
    }
    Some(out)
}

#[no_mangle]
pub extern "C" fn airsupply_strerror(status: c_int) -> *const c_char {
    let msg: &'static [u8] = match status {
        OK => b"ok\0",
        ERR_INVALID => b"invalid argument\0",
        ERR_STATE => b"invalid state\0",
        ERR_NOMEM => b"out of memory\0",
        ERR_TRANSPORT => b"transport error\0",
        ERR_CRYPTO => b"crypto error\0",
        ERR_FRAMING => b"framing error\0",
        ERR_PROTOCOL => b"protocol error\0",
        ERR_DEVICE => b"device returned error\0",
        _ => b"unknown\0",
    };
    msg.as_ptr() as *const c_char
}

#[no_mangle]
pub unsafe extern "C" fn airsupply_create(cfg: *const AirsupplyConfig) -> *mut AirsupplyHandle {
    if cfg.is_null() {
        return ptr::null_mut();
    }
    let cfg = &*cfg;
    let Some(send) = cfg.send else {
        return ptr::null_mut();
    };
    let handle = Box::new(AirsupplyHandle {
        session: Session::new(),
        send,
        send_user: cfg.send_user,
        log: cfg.log,
        log_user: cfg.log_user,
        notify: None,
        notify_user: ptr::null_mut(),
        hs_cb: None,
        pending: HashMap::new(),
    });
    Box::into_raw(handle)
}

#[no_mangle]
pub unsafe extern "C" fn airsupply_destroy(handle: *mut AirsupplyHandle) {
    if !handle.is_null() {
        drop(Box::from_raw(handle));
    }
}

#[no_mangle]
pub unsafe extern "C" fn airsupply_get_state(handle: *const AirsupplyHandle) -> c_int {
    if handle.is_null() {
        return STATE_DISCONNECTED;
    }
    match (*handle).session.state() {
        SessionState::Disconnected => STATE_DISCONNECTED,
        SessionState::Unpaired => STATE_UNPAIRED,
        SessionState::Handshaking => STATE_HANDSHAKING,
        SessionState::SessionOpen => STATE_SESSION_OPEN,
    }
}

#[no_mangle]
pub unsafe extern "C" fn airsupply_set_notify(
    handle: *mut AirsupplyHandle,
    cb: Option<NotifyFn>,
    user: *mut c_void,
) {
    if !handle.is_null() {
        (*handle).notify = cb;
        (*handle).notify_user = user;
    }
}

#[no_mangle]
pub unsafe extern "C" fn airsupply_feed(
    handle: *mut AirsupplyHandle,
    data: *const u8,
    len: usize,
) -> c_int {
    if handle.is_null() || (data.is_null() && len > 0) {
        return ERR_INVALID;
    }
    let h = &mut *handle;
    let bytes = if len == 0 {
        &[]
    } else {
        slice::from_raw_parts(data, len)
    };

    match h.session.feed(bytes) {
        Ok(events) => {
            let tx_rc = h.flush_tx();
            if tx_rc != OK {
                return tx_rc;
            }
            for ev in events {
                match ev {
                    Event::Paired {
                        master_pair_key,
                        session_key,
                    } => {
                        h.log_msg("session open (paired)");
                        let body = json!({
                            "masterPairKey": master_pair_key.to_hex_upper(),
                            "sessionKey": session_key.to_hex_upper(),
                        })
                        .to_string();
                        if let Some(cb) = h.hs_cb.take() {
                            AirsupplyHandle::invoke_cb(cb, OK, Some(&body), None);
                        }
                    }
                    Event::SessionOpened { session_key } => {
                        h.log_msg("session open (reconnected)");
                        let body = json!({
                            "sessionKey": session_key.to_hex_upper(),
                        })
                        .to_string();
                        if let Some(cb) = h.hs_cb.take() {
                            AirsupplyHandle::invoke_cb(cb, OK, Some(&body), None);
                        }
                    }
                    Event::Response { id, result } => {
                        if let Some(cb) = h.pending.remove(&id.0) {
                            match result {
                                Ok(val) => {
                                    let s = val.to_string();
                                    AirsupplyHandle::invoke_cb(cb, OK, Some(&s), None);
                                }
                                Err(Error::Device(rpc_err)) => {
                                    let e = serde_json::to_string(&rpc_err)
                                        .unwrap_or_else(|_| json!({"message": rpc_err.to_string()}).to_string());
                                    AirsupplyHandle::invoke_cb(cb, ERR_DEVICE, None, Some(&e));
                                }
                                Err(err) => {
                                    let st = error_to_status(&err);
                                    let e = json!({"message": err.to_string()}).to_string();
                                    AirsupplyHandle::invoke_cb(cb, st, None, Some(&e));
                                }
                            }
                        }
                    }
                    Event::Notification { method, raw } => {
                        if let Some(notify_fn) = h.notify {
                            if let (Ok(mc), Ok(pc)) =
                                (CString::new(method), CString::new(raw.to_string()))
                            {
                                notify_fn(h.notify_user, mc.as_ptr(), pc.as_ptr());
                            }
                        }
                    }
                }
            }
            OK
        }
        Err(err) => {
            let st = error_to_status(&err);
            h.log_msg(&format!("feed error: {err}"));
            if let Some(cb) = h.hs_cb.take() {
                let e = json!({"message": err.to_string()}).to_string();
                AirsupplyHandle::invoke_cb(cb, st, None, Some(&e));
            }
            st
        }
    }
}

#[no_mangle]
pub unsafe extern "C" fn airsupply_pair(
    handle: *mut AirsupplyHandle,
    passkey: *const c_char,
    cb: Option<ResponseFn>,
    user: *mut c_void,
) -> c_int {
    if handle.is_null() {
        return ERR_INVALID;
    }
    let Some(passkey) = cstr_to_str(passkey) else {
        return ERR_INVALID;
    };
    let h = &mut *handle;
    if let Err(err) = h.session.start_pairing(passkey) {
        return error_to_status(&err);
    }
    h.hs_cb = cb.map(|f| Callback { cb: f, user });
    h.log_msg("pairing: StartKeyExchange");
    let rc = h.flush_tx();
    if rc != OK {
        h.hs_cb = None;
    }
    rc
}

#[no_mangle]
pub unsafe extern "C" fn airsupply_open_session(
    handle: *mut AirsupplyHandle,
    mpk_hex: *const c_char,
    cb: Option<ResponseFn>,
    user: *mut c_void,
) -> c_int {
    if handle.is_null() {
        return ERR_INVALID;
    }
    let Some(mpk_str) = cstr_to_str(mpk_hex) else {
        return ERR_INVALID;
    };
    let mpk = match MasterPairKey::from_hex(mpk_str) {
        Ok(k) => k,
        Err(_) => return ERR_INVALID,
    };
    let h = &mut *handle;
    if let Err(err) = h.session.start_reconnect(&mpk) {
        return error_to_status(&err);
    }
    h.hs_cb = cb.map(|f| Callback { cb: f, user });
    h.log_msg("reconnect: RequestSession");
    let rc = h.flush_tx();
    if rc != OK {
        h.hs_cb = None;
    }
    rc
}

fn finish_rpc(
    h: &mut AirsupplyHandle,
    res: airsupply::Result<RequestId>,
    cb: Option<ResponseFn>,
    user: *mut c_void,
) -> c_int {
    let id = match res {
        Ok(id) => id,
        Err(err) => return error_to_status(&err),
    };
    if let Some(f) = cb {
        h.pending.insert(id.0, Callback { cb: f, user });
    }
    let rc = h.flush_tx();
    if rc != OK {
        h.pending.remove(&id.0);
    }
    rc
}

#[no_mangle]
pub unsafe extern "C" fn airsupply_call(
    handle: *mut AirsupplyHandle,
    method: *const c_char,
    params_json: *const c_char,
    cb: Option<ResponseFn>,
    user: *mut c_void,
) -> c_int {
    if handle.is_null() {
        return ERR_INVALID;
    }
    let Some(method) = cstr_to_str(method) else {
        return ERR_INVALID;
    };
    let params = if params_json.is_null() {
        None
    } else {
        let Some(p_str) = cstr_to_str(params_json) else {
            return ERR_INVALID;
        };
        match serde_json::from_str::<Value>(p_str) {
            Ok(v) => Some(v),
            Err(_) => return ERR_INVALID,
        }
    };
    let h = &mut *handle;
    let res = h.session.call(method, params);
    finish_rpc(h, res, cb, user)
}

#[no_mangle]
pub unsafe extern "C" fn airsupply_get_version(
    handle: *mut AirsupplyHandle,
    cb: Option<ResponseFn>,
    user: *mut c_void,
) -> c_int {
    if handle.is_null() {
        return ERR_INVALID;
    }
    let h = &mut *handle;
    let res = h.session.get_version();
    finish_rpc(h, res, cb, user)
}

#[no_mangle]
pub unsafe extern "C" fn airsupply_get_datetime(
    handle: *mut AirsupplyHandle,
    cb: Option<ResponseFn>,
    user: *mut c_void,
) -> c_int {
    if handle.is_null() {
        return ERR_INVALID;
    }
    let h = &mut *handle;
    let res = h.session.get_datetime();
    finish_rpc(h, res, cb, user)
}

#[no_mangle]
pub unsafe extern "C" fn airsupply_get_settings(
    handle: *mut AirsupplyHandle,
    cb: Option<ResponseFn>,
    user: *mut c_void,
) -> c_int {
    if handle.is_null() {
        return ERR_INVALID;
    }
    let h = &mut *handle;
    let res = h.session.get_settings();
    finish_rpc(h, res, cb, user)
}

#[no_mangle]
pub unsafe extern "C" fn airsupply_get_metrics(
    handle: *mut AirsupplyHandle,
    cb: Option<ResponseFn>,
    user: *mut c_void,
) -> c_int {
    if handle.is_null() {
        return ERR_INVALID;
    }
    let h = &mut *handle;
    let res = h.session.get_metrics();
    finish_rpc(h, res, cb, user)
}

#[no_mangle]
pub unsafe extern "C" fn airsupply_get(
    handle: *mut AirsupplyHandle,
    keys: *const *const c_char,
    count: usize,
    cb: Option<ResponseFn>,
    user: *mut c_void,
) -> c_int {
    if handle.is_null() {
        return ERR_INVALID;
    }
    let Some(key_vec) = str_array(keys, count) else {
        return ERR_INVALID;
    };
    let h = &mut *handle;
    let res = h.session.get(&key_vec);
    finish_rpc(h, res, cb, user)
}

#[no_mangle]
pub unsafe extern "C" fn airsupply_get_logged_data(
    handle: *mut AirsupplyHandle,
    signals: *const *const c_char,
    count: usize,
    from_iso: *const c_char,
    cb: Option<ResponseFn>,
    user: *mut c_void,
) -> c_int {
    if handle.is_null() {
        return ERR_INVALID;
    }
    let Some(sig_vec) = str_array(signals, count) else {
        return ERR_INVALID;
    };
    let Some(from_iso) = cstr_to_str(from_iso) else {
        return ERR_INVALID;
    };
    let h = &mut *handle;
    let res = h.session.get_logged_data(&sig_vec, from_iso);
    finish_rpc(h, res, cb, user)
}

#[no_mangle]
pub unsafe extern "C" fn airsupply_get_history(
    handle: *mut AirsupplyHandle,
    from_iso: *const c_char,
    cb: Option<ResponseFn>,
    user: *mut c_void,
) -> c_int {
    if handle.is_null() {
        return ERR_INVALID;
    }
    let Some(from_iso) = cstr_to_str(from_iso) else {
        return ERR_INVALID;
    };
    let h = &mut *handle;
    let res = h.session.get_history(from_iso);
    finish_rpc(h, res, cb, user)
}

#[no_mangle]
pub unsafe extern "C" fn airsupply_start_stream(
    handle: *mut AirsupplyHandle,
    stream_types: *const *const c_char,
    count: usize,
    sample_interval_ms: u32,
    report_interval_ms: u32,
    cb: Option<ResponseFn>,
    user: *mut c_void,
) -> c_int {
    if handle.is_null() {
        return ERR_INVALID;
    }
    let Some(types_vec) = str_array(stream_types, count) else {
        return ERR_INVALID;
    };
    let h = &mut *handle;
    let res = h
        .session
        .start_stream(&types_vec, sample_interval_ms, report_interval_ms);
    finish_rpc(h, res, cb, user)
}

#[no_mangle]
pub unsafe extern "C" fn airsupply_set_setting(
    handle: *mut AirsupplyHandle,
    key: *const c_char,
    value_json: *const c_char,
    cb: Option<ResponseFn>,
    user: *mut c_void,
) -> c_int {
    if handle.is_null() {
        return ERR_INVALID;
    }
    let Some(key) = cstr_to_str(key) else {
        return ERR_INVALID;
    };
    let Some(val_str) = cstr_to_str(value_json) else {
        return ERR_INVALID;
    };
    let val = match serde_json::from_str::<Value>(val_str) {
        Ok(v) => v,
        Err(_) => return ERR_INVALID,
    };
    let h = &mut *handle;
    let res = h.session.set_setting(key, val);
    finish_rpc(h, res, cb, user)
}

#[no_mangle]
pub unsafe extern "C" fn airsupply_set_raw(
    handle: *mut AirsupplyHandle,
    params_json: *const c_char,
    cb: Option<ResponseFn>,
    user: *mut c_void,
) -> c_int {
    if handle.is_null() {
        return ERR_INVALID;
    }
    let Some(p_str) = cstr_to_str(params_json) else {
        return ERR_INVALID;
    };
    let val = match serde_json::from_str::<Value>(p_str) {
        Ok(v) => v,
        Err(_) => return ERR_INVALID,
    };
    let h = &mut *handle;
    let res = h.session.set_raw(val);
    finish_rpc(h, res, cb, user)
}

#[no_mangle]
pub unsafe extern "C" fn airsupply_enter_therapy(
    handle: *mut AirsupplyHandle,
    cb: Option<ResponseFn>,
    user: *mut c_void,
) -> c_int {
    if handle.is_null() {
        return ERR_INVALID;
    }
    let h = &mut *handle;
    let res = h.session.enter_therapy();
    finish_rpc(h, res, cb, user)
}

#[no_mangle]
pub unsafe extern "C" fn airsupply_enter_standby(
    handle: *mut AirsupplyHandle,
    cb: Option<ResponseFn>,
    user: *mut c_void,
) -> c_int {
    if handle.is_null() {
        return ERR_INVALID;
    }
    let h = &mut *handle;
    let res = h.session.enter_standby();
    finish_rpc(h, res, cb, user)
}

#[no_mangle]
pub unsafe extern "C" fn airsupply_enter_mask_fit(
    handle: *mut AirsupplyHandle,
    cb: Option<ResponseFn>,
    user: *mut c_void,
) -> c_int {
    if handle.is_null() {
        return ERR_INVALID;
    }
    let h = &mut *handle;
    let res = h.session.enter_mask_fit();
    finish_rpc(h, res, cb, user)
}
