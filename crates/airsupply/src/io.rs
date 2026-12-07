//! Blocking (`std::io`) and optional async (`tokio::io`) transport wrappers
//! around the sans-I/O [`crate::Session`].

use std::collections::VecDeque;

use serde_json::Value;

use crate::crypto::{CryptoBackend, MasterPairKey, RustCrypto, SessionKey};
use crate::error::{Error, Result};
use crate::protocol::SettingsPatch;
use crate::session::{Event, RequestId, Session, SessionState};

/// Notification queued by a client while waiting for a specific RPC response.
#[derive(Debug, Clone)]
pub struct Notification {
    pub method: String,
    pub raw: Value,
}

// ---- Synchronous std::io client -------------------------------------------

#[cfg(feature = "std")]
mod sync_io {
    use std::io::{Read, Write};

    use super::*;

    /// Blocking client driving a [`Session`] over any `Read + Write` byte stream
    /// (such as a Bluetooth Classic RFCOMM socket).
    pub struct SyncClient<T, C: CryptoBackend = RustCrypto> {
        transport: T,
        session: Session<C>,
        notifications: VecDeque<Notification>,
    }

    impl<T: Read + Write> SyncClient<T, RustCrypto> {
        /// Wrap a transport stream with the default pure-Rust crypto backend.
        pub fn new(transport: T) -> Self {
            Self::with_crypto(transport, RustCrypto)
        }
    }

    impl<T: Read + Write, C: CryptoBackend> SyncClient<T, C> {
        /// Wrap a transport stream with a custom [`CryptoBackend`].
        pub fn with_crypto(transport: T, crypto: C) -> Self {
            Self {
                transport,
                session: Session::with_crypto(crypto),
                notifications: VecDeque::new(),
            }
        }

        /// Current session state.
        pub fn state(&self) -> SessionState {
            self.session.state()
        }

        /// Pop the next buffered notification, if any.
        pub fn pop_notification(&mut self) -> Option<Notification> {
            self.notifications.pop_front()
        }

        /// Access the underlying sans-I/O session.
        pub fn session(&self) -> &Session<C> {
            &self.session
        }

        /// Consume the client and return the underlying transport.
        pub fn into_inner(self) -> T {
            self.transport
        }

        fn flush_tx(&mut self) -> Result<()> {
            let tx = self.session.take_tx();
            if !tx.is_empty() {
                self.transport.write_all(&tx)?;
                self.transport.flush()?;
            }
            Ok(())
        }

        fn read_events(&mut self) -> Result<Vec<Event>> {
            let mut buf = [0u8; 4096];
            let n = self.transport.read(&mut buf)?;
            if n == 0 {
                return Err(Error::Io(std::io::Error::new(
                    std::io::ErrorKind::UnexpectedEof,
                    "transport closed",
                )));
            }
            let events = self.session.feed(&buf[..n])?;
            self.flush_tx()?;
            Ok(events)
        }

        /// Perform SRP-6a pairing with the device PIN.
        pub fn pair(&mut self, passkey: &str) -> Result<(MasterPairKey, SessionKey)> {
            self.session.start_pairing(passkey)?;
            self.flush_tx()?;
            loop {
                for ev in self.read_events()? {
                    match ev {
                        Event::Paired {
                            master_pair_key,
                            session_key,
                        } => return Ok((master_pair_key, session_key)),
                        Event::Notification { method, raw } => {
                            self.notifications.push_back(Notification { method, raw });
                        }
                        _ => {}
                    }
                }
            }
        }

        /// Reconnect without a PIN using a stored [`MasterPairKey`].
        pub fn open_session(&mut self, master_pair_key: &MasterPairKey) -> Result<SessionKey> {
            self.session.start_reconnect(master_pair_key)?;
            self.flush_tx()?;
            loop {
                for ev in self.read_events()? {
                    match ev {
                        Event::SessionOpened { session_key } => return Ok(session_key),
                        Event::Notification { method, raw } => {
                            self.notifications.push_back(Notification { method, raw });
                        }
                        _ => {}
                    }
                }
            }
        }

        fn wait_response(&mut self, target: RequestId) -> Result<Value> {
            self.flush_tx()?;
            loop {
                for ev in self.read_events()? {
                    match ev {
                        Event::Response { id, result } if id == target => return result,
                        Event::Notification { method, raw } => {
                            self.notifications.push_back(Notification { method, raw });
                        }
                        _ => {}
                    }
                }
            }
        }

        /// Send an arbitrary JSON-RPC request and wait for its response.
        pub fn call(&mut self, method: &str, params: Option<Value>) -> Result<Value> {
            let id = self.session.call(method, params)?;
            self.wait_response(id)
        }

        pub fn get_version(&mut self) -> Result<Value> {
            let id = self.session.get_version()?;
            self.wait_response(id)
        }

        pub fn get_datetime(&mut self) -> Result<Value> {
            let id = self.session.get_datetime()?;
            self.wait_response(id)
        }

        pub fn get(&mut self, keys: &[&str]) -> Result<Value> {
            let id = self.session.get(keys)?;
            self.wait_response(id)
        }

        pub fn get_settings(&mut self) -> Result<Value> {
            let id = self.session.get_settings()?;
            self.wait_response(id)
        }

        pub fn get_metrics(&mut self) -> Result<Value> {
            let id = self.session.get_metrics()?;
            self.wait_response(id)
        }

        pub fn get_logged_data(&mut self, signals: &[&str], from_iso: &str) -> Result<Value> {
            let id = self.session.get_logged_data(signals, from_iso)?;
            self.wait_response(id)
        }

        pub fn get_history(&mut self, from_iso: &str) -> Result<Value> {
            let id = self.session.get_history(from_iso)?;
            self.wait_response(id)
        }

        pub fn start_stream(
            &mut self,
            stream_types: &[&str],
            sample_interval_ms: u32,
            report_interval_ms: u32,
        ) -> Result<Value> {
            let id =
                self.session
                    .start_stream(stream_types, sample_interval_ms, report_interval_ms)?;
            self.wait_response(id)
        }

        pub fn set_setting(&mut self, key: &str, value: impl Into<Value>) -> Result<Value> {
            let id = self.session.set_setting(key, value)?;
            self.wait_response(id)
        }

        pub fn set_patch(&mut self, patch: &SettingsPatch) -> Result<Value> {
            let id = self.session.set_patch(patch)?;
            self.wait_response(id)
        }

        pub fn set_raw(&mut self, params: Value) -> Result<Value> {
            let id = self.session.set_raw(params)?;
            self.wait_response(id)
        }

        pub fn enter_therapy(&mut self) -> Result<Value> {
            let id = self.session.enter_therapy()?;
            self.wait_response(id)
        }

        pub fn enter_standby(&mut self) -> Result<Value> {
            let id = self.session.enter_standby()?;
            self.wait_response(id)
        }

        pub fn enter_mask_fit(&mut self) -> Result<Value> {
            let id = self.session.enter_mask_fit()?;
            self.wait_response(id)
        }

        /// Block until the next unsolicited notification arrives.
        pub fn next_notification(&mut self) -> Result<Notification> {
            if let Some(n) = self.notifications.pop_front() {
                return Ok(n);
            }
            loop {
                for ev in self.read_events()? {
                    if let Event::Notification { method, raw } = ev {
                        self.notifications.push_back(Notification { method, raw });
                    }
                }
                if let Some(n) = self.notifications.pop_front() {
                    return Ok(n);
                }
            }
        }
    }
}

#[cfg(feature = "std")]
pub use sync_io::SyncClient;

// ---- Asynchronous tokio::io client ----------------------------------------

#[cfg(feature = "tokio")]
mod async_io {
    use tokio::io::{AsyncRead, AsyncReadExt, AsyncWrite, AsyncWriteExt};

    use super::*;

    /// Async client driving a [`Session`] over any Tokio `AsyncRead + AsyncWrite + Unpin` stream.
    pub struct AsyncClient<T, C: CryptoBackend = RustCrypto> {
        transport: T,
        session: Session<C>,
        notifications: VecDeque<Notification>,
    }

    impl<T: AsyncRead + AsyncWrite + Unpin> AsyncClient<T, RustCrypto> {
        /// Wrap an async transport stream with the default pure-Rust crypto backend.
        pub fn new(transport: T) -> Self {
            Self::with_crypto(transport, RustCrypto)
        }
    }

    impl<T: AsyncRead + AsyncWrite + Unpin, C: CryptoBackend> AsyncClient<T, C> {
        /// Wrap an async transport stream with a custom [`CryptoBackend`].
        pub fn with_crypto(transport: T, crypto: C) -> Self {
            Self {
                transport,
                session: Session::with_crypto(crypto),
                notifications: VecDeque::new(),
            }
        }

        pub fn state(&self) -> SessionState {
            self.session.state()
        }

        pub fn pop_notification(&mut self) -> Option<Notification> {
            self.notifications.pop_front()
        }

        pub fn session(&self) -> &Session<C> {
            &self.session
        }

        pub fn into_inner(self) -> T {
            self.transport
        }

        async fn flush_tx(&mut self) -> Result<()> {
            let tx = self.session.take_tx();
            if !tx.is_empty() {
                self.transport.write_all(&tx).await?;
                self.transport.flush().await?;
            }
            Ok(())
        }

        async fn read_events(&mut self) -> Result<Vec<Event>> {
            let mut buf = [0u8; 4096];
            let n = self.transport.read(&mut buf).await?;
            if n == 0 {
                return Err(Error::Io(std::io::Error::new(
                    std::io::ErrorKind::UnexpectedEof,
                    "transport closed",
                )));
            }
            let events = self.session.feed(&buf[..n])?;
            self.flush_tx().await?;
            Ok(events)
        }

        pub async fn pair(&mut self, passkey: &str) -> Result<(MasterPairKey, SessionKey)> {
            self.session.start_pairing(passkey)?;
            self.flush_tx().await?;
            loop {
                for ev in self.read_events().await? {
                    match ev {
                        Event::Paired {
                            master_pair_key,
                            session_key,
                        } => return Ok((master_pair_key, session_key)),
                        Event::Notification { method, raw } => {
                            self.notifications.push_back(Notification { method, raw });
                        }
                        _ => {}
                    }
                }
            }
        }

        pub async fn open_session(&mut self, master_pair_key: &MasterPairKey) -> Result<SessionKey> {
            self.session.start_reconnect(master_pair_key)?;
            self.flush_tx().await?;
            loop {
                for ev in self.read_events().await? {
                    match ev {
                        Event::SessionOpened { session_key } => return Ok(session_key),
                        Event::Notification { method, raw } => {
                            self.notifications.push_back(Notification { method, raw });
                        }
                        _ => {}
                    }
                }
            }
        }

        async fn wait_response(&mut self, target: RequestId) -> Result<Value> {
            self.flush_tx().await?;
            loop {
                for ev in self.read_events().await? {
                    match ev {
                        Event::Response { id, result } if id == target => return result,
                        Event::Notification { method, raw } => {
                            self.notifications.push_back(Notification { method, raw });
                        }
                        _ => {}
                    }
                }
            }
        }

        pub async fn call(&mut self, method: &str, params: Option<Value>) -> Result<Value> {
            let id = self.session.call(method, params)?;
            self.wait_response(id).await
        }

        pub async fn get_version(&mut self) -> Result<Value> {
            let id = self.session.get_version()?;
            self.wait_response(id).await
        }

        pub async fn get_datetime(&mut self) -> Result<Value> {
            let id = self.session.get_datetime()?;
            self.wait_response(id).await
        }

        pub async fn get(&mut self, keys: &[&str]) -> Result<Value> {
            let id = self.session.get(keys)?;
            self.wait_response(id).await
        }

        pub async fn get_settings(&mut self) -> Result<Value> {
            let id = self.session.get_settings()?;
            self.wait_response(id).await
        }

        pub async fn get_metrics(&mut self) -> Result<Value> {
            let id = self.session.get_metrics()?;
            self.wait_response(id).await
        }

        pub async fn get_logged_data(&mut self, signals: &[&str], from_iso: &str) -> Result<Value> {
            let id = self.session.get_logged_data(signals, from_iso)?;
            self.wait_response(id).await
        }

        pub async fn get_history(&mut self, from_iso: &str) -> Result<Value> {
            let id = self.session.get_history(from_iso)?;
            self.wait_response(id).await
        }

        pub async fn start_stream(
            &mut self,
            stream_types: &[&str],
            sample_interval_ms: u32,
            report_interval_ms: u32,
        ) -> Result<Value> {
            let id =
                self.session
                    .start_stream(stream_types, sample_interval_ms, report_interval_ms)?;
            self.wait_response(id).await
        }

        pub async fn set_setting(&mut self, key: &str, value: impl Into<Value>) -> Result<Value> {
            let id = self.session.set_setting(key, value)?;
            self.wait_response(id).await
        }

        pub async fn set_patch(&mut self, patch: &SettingsPatch) -> Result<Value> {
            let id = self.session.set_patch(patch)?;
            self.wait_response(id).await
        }

        pub async fn set_raw(&mut self, params: Value) -> Result<Value> {
            let id = self.session.set_raw(params)?;
            self.wait_response(id).await
        }

        pub async fn enter_therapy(&mut self) -> Result<Value> {
            let id = self.session.enter_therapy()?;
            self.wait_response(id).await
        }

        pub async fn enter_standby(&mut self) -> Result<Value> {
            let id = self.session.enter_standby()?;
            self.wait_response(id).await
        }

        pub async fn enter_mask_fit(&mut self) -> Result<Value> {
            let id = self.session.enter_mask_fit()?;
            self.wait_response(id).await
        }

        pub async fn next_notification(&mut self) -> Result<Notification> {
            if let Some(n) = self.notifications.pop_front() {
                return Ok(n);
            }
            loop {
                for ev in self.read_events().await? {
                    if let Event::Notification { method, raw } = ev {
                        self.notifications.push_back(Notification { method, raw });
                    }
                }
                if let Some(n) = self.notifications.pop_front() {
                    return Ok(n);
                }
            }
        }
    }
}

#[cfg(feature = "tokio")]
pub use async_io::AsyncClient;
