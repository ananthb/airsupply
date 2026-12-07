//! ResMed "fig" NCP-over-serial wire framing.
//!
//! Frame layout (little-endian throughout, no byte-stuffing):
//!
//! ```text
//! +--------------+---------+-----------+-------------+--------------+------------------+
//! | sync         | vcid    | length    | dataCrc     | headerCrc    | payload          |
//! | 4 bytes      | 2 bytes | 2 bytes   | 4 bytes     | 4 bytes      | `length` bytes   |
//! | BE BA FE CA  | u16 LE  | u16 LE    | u32 LE      | u32 LE       | raw bytes        |
//! +--------------+---------+-----------+-------------+--------------+------------------+
//! ```

use crate::error::{Error, Result};

/// Little-endian sync word (`0xCAFEBABE`).
pub const SYNC_WORD: [u8; 4] = [0xBE, 0xBA, 0xFE, 0xCA];

/// Length of the NCP header excluding the 4-byte sync word.
pub const HEADER_LEN: usize = 12;

/// Total per-frame overhead (`sync` + `header`).
pub const FRAME_OVERHEAD: usize = SYNC_WORD.len() + HEADER_LEN;

/// Maximum payload length accepted by the device (`0x0c70 - 12`).
pub const MAX_PAYLOAD: usize = 3172;

/// Plaintext virtual channel: host -> device (used for handshake).
pub const VCID_PLAIN_TX: u16 = 0x0393;

/// Plaintext virtual channel: device -> host (used for handshake & plaintext errors).
pub const VCID_PLAIN_RX: u16 = 0x0392;

/// Secure (encrypted) virtual channel: host -> device.
pub const VCID_SECURE_TX: u16 = 0x0397;

/// Secure (encrypted) virtual channel: device -> host.
pub const VCID_SECURE_RX: u16 = 0x0396;

/// Precomputed IEEE 802.3 CRC-32 lookup table (reflected polynomial `0xEDB88320`).
const CRC32_TABLE: [u32; 256] = {
    let mut table = [0u32; 256];
    let mut n = 0usize;
    while n < 256 {
        let mut c = n as u32;
        let mut k = 0;
        while k < 8 {
            c = if c & 1 != 0 {
                0xEDB8_8320 ^ (c >> 1)
            } else {
                c >> 1
            };
            k += 1;
        }
        table[n] = c;
        n += 1;
    }
    table
};

/// Compute the NCP CRC-32 checksum (standard IEEE 802.3 CRC-32: reflected
/// polynomial `0xEDB88320`, init `0xFFFFFFFF`, final XOR `0xFFFFFFFF`).
///
/// Known answer: `crc32(b"123456789") == 0xCBF43926`.
pub fn crc32(data: &[u8]) -> u32 {
    let mut crc = 0xFFFF_FFFFu32;
    for &b in data {
        crc = (crc >> 8) ^ CRC32_TABLE[((crc ^ u32::from(b)) & 0xFF) as usize];
    }
    crc ^ 0xFFFF_FFFF
}

/// A decoded, CRC-validated NCP frame.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Frame {
    pub vcid: u16,
    pub payload: Vec<u8>,
}

/// Encode a single payload into a complete NCP wire frame.
pub fn encode_frame(vcid: u16, payload: &[u8]) -> Result<Vec<u8>> {
    if payload.len() > MAX_PAYLOAD {
        return Err(Error::Framing(format!(
            "payload length {} exceeds maximum {}",
            payload.len(),
            MAX_PAYLOAD
        )));
    }

    let mut out = Vec::with_capacity(FRAME_OVERHEAD + payload.len());
    out.extend_from_slice(&SYNC_WORD);

    let mut hdr = [0u8; 8];
    hdr[0..2].copy_from_slice(&vcid.to_le_bytes());
    hdr[2..4].copy_from_slice(&(payload.len() as u16).to_le_bytes());
    hdr[4..8].copy_from_slice(&crc32(payload).to_le_bytes());

    let hdr_crc = crc32(&hdr);
    out.extend_from_slice(&hdr);
    out.extend_from_slice(&hdr_crc.to_le_bytes());
    out.extend_from_slice(payload);

    Ok(out)
}

/// Streaming NCP deframer.
///
/// Buffers partial frames across `push` calls and resynchronises on corrupt
/// headers or payload CRC mismatches.
#[derive(Debug, Default, Clone)]
pub struct Framer {
    buf: Vec<u8>,
}

impl Framer {
    /// Create a new empty deframer.
    pub fn new() -> Self {
        Self { buf: Vec::new() }
    }

    /// Clear any buffered partial bytes.
    pub fn clear(&mut self) {
        self.buf.clear();
    }

    /// Feed received bytes into the deframer and return all complete,
    /// CRC-valid frames extracted so far.
    pub fn push(&mut self, data: &[u8]) -> Vec<Frame> {
        self.buf.extend_from_slice(data);
        let mut frames = Vec::new();
        let mut off = 0usize;

        loop {
            while off + 4 <= self.buf.len() && self.buf[off..off + 4] != SYNC_WORD {
                off += 1;
            }
            if off + FRAME_OVERHEAD > self.buf.len() {
                break;
            }

            let hdr = &self.buf[off + 4..off + FRAME_OVERHEAD];
            let vcid = u16::from_le_bytes([hdr[0], hdr[1]]);
            let plen = u16::from_le_bytes([hdr[2], hdr[3]]) as usize;
            let data_crc = u32::from_le_bytes([hdr[4], hdr[5], hdr[6], hdr[7]]);
            let hdr_crc = u32::from_le_bytes([hdr[8], hdr[9], hdr[10], hdr[11]]);

            if crc32(&hdr[0..8]) != hdr_crc || plen > MAX_PAYLOAD {
                off += 1;
                continue;
            }

            let total = FRAME_OVERHEAD + plen;
            if off + total > self.buf.len() {
                break;
            }

            let payload = &self.buf[off + FRAME_OVERHEAD..off + total];
            if crc32(payload) == data_crc {
                frames.push(Frame {
                    vcid,
                    payload: payload.to_vec(),
                });
            }
            off += total;
        }

        if off > 0 {
            self.buf.drain(0..off);
        }

        frames
    }
}
