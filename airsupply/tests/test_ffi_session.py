"""End-to-end tests of airsupply.airmini.Session against libairsupply.so.

Skipped automatically if libairsupply.so is not built/available (e.g. in a
pure-Python test run without Rust), and exercised whenever AIRSUPPLY_LIB_PATH
points to the compiled cdylib or libairsupply.so is installed on the system.
"""

import asyncio
import hashlib
import hmac
import json
import os
import socket
import struct
import unittest
import zlib

from airsupply.airmini import Session, _lib

SYNC = b"\xbe\xba\xfe\xca"
VCID_PLAIN_RX = 0x0392


def _encode_frame(vcid: int, payload: bytes) -> bytes:
    hdr = struct.pack("<HHI", vcid, len(payload), zlib.crc32(payload) & 0xFFFFFFFF)
    hdr_crc = zlib.crc32(hdr) & 0xFFFFFFFF
    return SYNC + hdr + struct.pack("<I", hdr_crc) + payload


def _decode_frame(raw: bytes):
    assert raw[:4] == SYNC, f"bad sync: {raw[:4]!r}"
    vcid, plen, _dcrc, _hcrc = struct.unpack("<HHII", raw[4:16])
    return vcid, raw[16 : 16 + plen]


def _have_lib():
    try:
        _lib.lib()
        return True
    except OSError:
        return False


@unittest.skipUnless(_have_lib(), "libairsupply.so not available")
class TestFfiSession(unittest.IsolatedAsyncioTestCase):
    async def test_reconnect_handshake_over_socketpair(self):
        client_sock, device_sock = socket.socketpair()
        client_sock.setblocking(False)
        device_sock.setblocking(False)
        loop = asyncio.get_running_loop()

        mpk_hex = "00112233445566778899AABBCCDDEEFF00112233445566778899AABBCCDDEEFF"
        mpk = bytes.fromhex(mpk_hex)
        chal = bytes.fromhex("AABBCCDD")
        nonce = bytes.fromhex("11223344")

        async def mock_device():
            # 1. RequestSession
            data = await loop.sock_recv(device_sock, 4096)
            vcid, payload = _decode_frame(data)
            self.assertEqual(vcid, 0x0393)
            self.assertEqual(json.loads(payload)["method"], "RequestSession")

            # Reply challenge + nonce
            reply1 = json.dumps({"challenge": "AABBCCDD", "nonce": "11223344"}).encode()
            await loop.sock_sendall(device_sock, _encode_frame(VCID_PLAIN_RX, reply1))

            # 2. CheckSessionIntegrity
            data = await loop.sock_recv(device_sock, 4096)
            _, payload = _decode_frame(data)
            req2 = json.loads(payload)
            self.assertEqual(req2["method"], "CheckSessionIntegrity")
            expected = hmac.new(mpk, chal, hashlib.sha256).hexdigest().upper()
            self.assertEqual(req2["params"]["response"], expected)

            # Confirm session
            reply2 = json.dumps({"confirmation": True}).encode()
            await loop.sock_sendall(device_sock, _encode_frame(VCID_PLAIN_RX, reply2))

        session = Session(client_sock.fileno())
        session.open()
        try:
            self.assertEqual(session.state, "unpaired")
            dev_task = asyncio.create_task(mock_device())
            res = await session.open_session(mpk_hex)
            await dev_task

            expected_sk = hashlib.sha256(mpk + nonce).hexdigest().upper()
            self.assertEqual(res["sessionKey"], expected_sk)
            self.assertEqual(session.state, "session-open")
        finally:
            session.close()
            client_sock.close()
            device_sock.close()


if __name__ == "__main__":
    unittest.main()
