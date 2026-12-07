//! SRP-6a (RFC 5054 1024-bit group) key exchange used for AirMini pairing.

use num_bigint::BigUint;

use crate::crypto::{CryptoBackend, MasterPairKey, SessionKey};
use crate::error::{Error, Result};

/// RFC 5054 1024-bit prime `N`.
const N_HEX: &str = concat!(
    "EEAF0AB9ADB38DD69C33F80AFA8FC5E86072618775FF3C0B9EA2314C9C256576",
    "D674DF7496EA81D3383B4813D692C6E0E0D5D8E250B98BE48E495C1D6089DAD15",
    "DC7D7B46154D6B6CE8EF4AD69B15D4982559B297BCF1885C529F566660E57EC68",
    "EDBC3C05726CC02FD4CBF4976EAA9AFD5138FE8376435B9FC61D2FC0EB06E3"
);

/// Size of group elements in bytes (1024 bits = 128 bytes).
pub const GROUP_BYTES: usize = 128;

fn group_n() -> BigUint {
    let bytes = hex::decode(N_HEX).expect("valid RFC 5054 N_HEX");
    BigUint::from_bytes_be(&bytes)
}

fn to_fixed_be<const N: usize>(v: &BigUint) -> [u8; N] {
    let raw = v.to_bytes_be();
    let mut out = [0u8; N];
    if raw.len() >= N {
        out.copy_from_slice(&raw[raw.len() - N..]);
    } else {
        out[N - raw.len()..].copy_from_slice(&raw);
    }
    out
}

/// Compute the client SRP public key `A = g^a mod N` (128 bytes, big-endian).
pub fn public_key(a: &[u8; 32]) -> [u8; GROUP_BYTES] {
    let n = group_n();
    let g = BigUint::from(2u32);
    let ba = BigUint::from_bytes_be(a);
    let big_a = g.modpow(&ba, &n);
    to_fixed_be(&big_a)
}

/// Output of the client-side SRP-6a computation.
#[derive(Debug)]
pub struct SrpClientOutput {
    pub client_pub_a: [u8; GROUP_BYTES],
    pub master_pair_key: MasterPairKey,
    pub client_m1: [u8; 32],
    pub expected_m2: [u8; 32],
}

/// Compute client SRP-6a shared key `K = masterPairKey`, proof `M1`, and expected
/// server proof `M2`.
pub fn client_compute(
    crypto: &impl CryptoBackend,
    passkey: &str,
    salt: &[u8],
    server_pub_b: &[u8; GROUP_BYTES],
    client_secret_a: &[u8; 32],
) -> Result<SrpClientOutput> {
    let n = group_n();
    let g = BigUint::from(2u32);
    let big_b = BigUint::from_bytes_be(server_pub_b);
    let ba = BigUint::from_bytes_be(client_secret_a);

    if (&big_b % &n) == BigUint::from(0u32) {
        return Err(Error::Protocol("SRP server public key B mod N == 0".into()));
    }

    let n_bytes: [u8; GROUP_BYTES] = to_fixed_be(&n);
    let mut g_pad = [0u8; GROUP_BYTES];
    g_pad[GROUP_BYTES - 1] = 2;

    // A = g^a mod N
    let big_a = g.modpow(&ba, &n);
    let a_bytes: [u8; GROUP_BYTES] = to_fixed_be(&big_a);

    // x = H(salt || H(passkey))
    let h_pw = crypto.sha256(passkey.as_bytes());
    let mut tmp = Vec::with_capacity(salt.len() + 32);
    tmp.extend_from_slice(salt);
    tmp.extend_from_slice(&h_pw);
    let x_bytes = crypto.sha256(&tmp);
    let bx = BigUint::from_bytes_be(&x_bytes);

    // u = H(A || B)
    let mut ab = [0u8; GROUP_BYTES * 2];
    ab[..GROUP_BYTES].copy_from_slice(&a_bytes);
    ab[GROUP_BYTES..].copy_from_slice(server_pub_b);
    let u_bytes = crypto.sha256(&ab);
    let bu = BigUint::from_bytes_be(&u_bytes);

    // k = H(N || PAD(g))
    let mut ng = [0u8; GROUP_BYTES * 2];
    ng[..GROUP_BYTES].copy_from_slice(&n_bytes);
    ng[GROUP_BYTES..].copy_from_slice(&g_pad);
    let k_bytes = crypto.sha256(&ng);
    let bk = BigUint::from_bytes_be(&k_bytes);

    // S = (B - k * (g^x mod N))^(a + u*x) mod N
    let v = g.modpow(&bx, &n);
    let kv = (&bk * &v) % &n;
    let b_mod = &big_b % &n;
    let base = if b_mod >= kv {
        b_mod - kv
    } else {
        (b_mod + &n) - kv
    };
    let exp = &ba + (&bu * &bx);
    let s = base.modpow(&exp, &n);
    let s_bytes: [u8; GROUP_BYTES] = to_fixed_be(&s);

    // K = H(S) = masterPairKey
    let k_master = crypto.sha256(&s_bytes);

    // M1 = H((H(N) ^ H(PAD(g))) || salt || A || B || K)
    let h_n = crypto.sha256(&n_bytes);
    let h_g = crypto.sha256(&g_pad);
    let mut xored = [0u8; 32];
    for i in 0..32 {
        xored[i] = h_n[i] ^ h_g[i];
    }
    let mut m1_buf = Vec::with_capacity(32 + salt.len() + GROUP_BYTES * 2 + 32);
    m1_buf.extend_from_slice(&xored);
    m1_buf.extend_from_slice(salt);
    m1_buf.extend_from_slice(&a_bytes);
    m1_buf.extend_from_slice(server_pub_b);
    m1_buf.extend_from_slice(&k_master);
    let client_m1 = crypto.sha256(&m1_buf);

    // M2 = H(A || M1 || K)
    let mut m2_buf = [0u8; GROUP_BYTES + 32 + 32];
    m2_buf[..GROUP_BYTES].copy_from_slice(&a_bytes);
    m2_buf[GROUP_BYTES..GROUP_BYTES + 32].copy_from_slice(&client_m1);
    m2_buf[GROUP_BYTES + 32..].copy_from_slice(&k_master);
    let expected_m2 = crypto.sha256(&m2_buf);

    Ok(SrpClientOutput {
        client_pub_a: a_bytes,
        master_pair_key: MasterPairKey::from_bytes(k_master),
        client_m1,
        expected_m2,
    })
}

/// Derive the AES-256 session key: `SHA-256(masterPairKey || nonce)`.
pub fn derive_session_key(
    crypto: &impl CryptoBackend,
    master_pair_key: &MasterPairKey,
    nonce: &[u8],
) -> SessionKey {
    let mut buf = Vec::with_capacity(32 + nonce.len());
    buf.extend_from_slice(master_pair_key.as_bytes());
    buf.extend_from_slice(nonce);
    SessionKey::from_bytes(crypto.sha256(&buf))
}
