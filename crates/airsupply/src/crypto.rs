//! Cryptographic primitives and key wrappers.

use aes::cipher::{block_padding::NoPadding, BlockModeDecrypt, BlockModeEncrypt, KeyIvInit};
use hmac::{Hmac, KeyInit, Mac};
use rand::TryRng;
use sha2::{Digest, Sha256};
use zeroize::{Zeroize, ZeroizeOnDrop};

use crate::error::{Error, Result};

type Aes256CbcEnc = cbc::Encryptor<aes::Aes256>;
type Aes256CbcDec = cbc::Decryptor<aes::Aes256>;
type HmacSha256 = Hmac<Sha256>;

/// A 32-byte persistent master pairing key obtained from SRP-6a pairing.
///
/// Zeroized on drop and redacted in [`std::fmt::Debug`] output.
#[derive(Clone, PartialEq, Eq, Zeroize, ZeroizeOnDrop)]
pub struct MasterPairKey([u8; 32]);

impl MasterPairKey {
    /// Construct from raw 32 bytes.
    pub const fn from_bytes(bytes: [u8; 32]) -> Self {
        Self(bytes)
    }

    /// Borrow the raw 32-byte key.
    pub const fn as_bytes(&self) -> &[u8; 32] {
        &self.0
    }

    /// Parse from a 64-character hex string (case-insensitive).
    pub fn from_hex(s: &str) -> Result<Self> {
        let bytes = hex::decode(s.trim())?;
        let arr: [u8; 32] = bytes.try_into().map_err(|v: Vec<u8>| {
            Error::InvalidArgument(format!(
                "masterPairKey must be 32 bytes (64 hex chars), got {} bytes",
                v.len()
            ))
        })?;
        Ok(Self(arr))
    }

    /// Encode as an uppercase 64-character hex string.
    pub fn to_hex_upper(&self) -> String {
        hex::encode_upper(self.0)
    }
}

impl std::fmt::Debug for MasterPairKey {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.write_str("MasterPairKey([REDACTED])")
    }
}

/// A 32-byte ephemeral AES-256 session key derived during pairing or reconnect.
///
/// Zeroized on drop and redacted in [`std::fmt::Debug`] output.
#[derive(Clone, PartialEq, Eq, Zeroize, ZeroizeOnDrop)]
pub struct SessionKey([u8; 32]);

impl SessionKey {
    /// Construct from raw 32 bytes.
    pub const fn from_bytes(bytes: [u8; 32]) -> Self {
        Self(bytes)
    }

    /// Borrow the raw 32-byte key.
    pub const fn as_bytes(&self) -> &[u8; 32] {
        &self.0
    }

    /// Encode as an uppercase 64-character hex string.
    pub fn to_hex_upper(&self) -> String {
        hex::encode_upper(self.0)
    }
}

impl std::fmt::Debug for SessionKey {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.write_str("SessionKey([REDACTED])")
    }
}

/// Pluggable cryptographic backend for the AirMini protocol.
///
/// [`RustCrypto`] is the default pure-Rust implementation; custom
/// implementations are useful for deterministic testing or platform crypto.
pub trait CryptoBackend {
    fn random_bytes(&mut self, out: &mut [u8]) -> Result<()>;
    fn sha256(&self, data: &[u8]) -> [u8; 32];
    fn hmac_sha256(&self, key: &[u8], data: &[u8]) -> [u8; 32];
    fn aes256_cbc_encrypt(
        &self,
        key: &[u8; 32],
        iv: &[u8; 16],
        plaintext: &[u8],
    ) -> Result<Vec<u8>>;
    fn aes256_cbc_decrypt(
        &self,
        key: &[u8; 32],
        iv: &[u8; 16],
        ciphertext: &[u8],
    ) -> Result<Vec<u8>>;
}

/// Pure-Rust cryptographic backend using RustCrypto (`aes`, `cbc`, `sha2`, `hmac`)
/// and OS randomness (`rand::rngs::SysRng`).
#[derive(Debug, Default, Clone, Copy)]
pub struct RustCrypto;

impl CryptoBackend for RustCrypto {
    fn random_bytes(&mut self, out: &mut [u8]) -> Result<()> {
        rand::rngs::SysRng
            .try_fill_bytes(out)
            .map_err(|e| Error::Crypto(format!("OS RNG failed: {e}")))
    }

    fn sha256(&self, data: &[u8]) -> [u8; 32] {
        let mut hasher = Sha256::new();
        hasher.update(data);
        hasher.finalize().into()
    }

    fn hmac_sha256(&self, key: &[u8], data: &[u8]) -> [u8; 32] {
        let mut mac =
            HmacSha256::new_from_slice(key).expect("HMAC-SHA256 accepts keys of any length");
        mac.update(data);
        mac.finalize().into_bytes().into()
    }

    fn aes256_cbc_encrypt(
        &self,
        key: &[u8; 32],
        iv: &[u8; 16],
        plaintext: &[u8],
    ) -> Result<Vec<u8>> {
        if plaintext.is_empty() || plaintext.len() % 16 != 0 {
            return Err(Error::Crypto(format!(
                "AES-256-CBC plaintext length {} must be a non-zero multiple of 16",
                plaintext.len()
            )));
        }
        let mut buf = plaintext.to_vec();
        let len = buf.len();
        Aes256CbcEnc::new(key.into(), iv.into())
            .encrypt_padded::<NoPadding>(&mut buf, len)
            .map_err(|e| Error::Crypto(format!("AES-256-CBC encrypt failed: {e}")))?;
        Ok(buf)
    }

    fn aes256_cbc_decrypt(
        &self,
        key: &[u8; 32],
        iv: &[u8; 16],
        ciphertext: &[u8],
    ) -> Result<Vec<u8>> {
        if ciphertext.is_empty() || ciphertext.len() % 16 != 0 {
            return Err(Error::Crypto(format!(
                "AES-256-CBC ciphertext length {} must be a non-zero multiple of 16",
                ciphertext.len()
            )));
        }
        let mut buf = ciphertext.to_vec();
        Aes256CbcDec::new(key.into(), iv.into())
            .decrypt_padded::<NoPadding>(&mut buf)
            .map_err(|e| Error::Crypto(format!("AES-256-CBC decrypt failed: {e}")))?;
        Ok(buf)
    }
}
