"""Tests for mobile client pairing (one-time code -> bearer token -> revoke)."""

import os
import tempfile
import unittest

from airsupply import store


class TestClientPairingStore(unittest.TestCase):
    def setUp(self):
        self._orig_path = store.PATH
        self._tmp = tempfile.NamedTemporaryFile(delete=False, suffix=".json")
        self._tmp.close()
        os.unlink(self._tmp.name)
        store.PATH = self._tmp.name

    def tearDown(self):
        store.PATH = self._orig_path
        if os.path.exists(self._tmp.name):
            os.unlink(self._tmp.name)

    def test_mint_verify_and_revoke_client_token(self):
        self.assertFalse(store.has_clients())
        self.assertEqual([], store.clients())

        cid, token, label = store.add_client("Pixel 9")
        self.assertEqual("Pixel 9", label)
        self.assertEqual(64, len(token))
        self.assertTrue(store.has_clients())

        # Listing never leaks token or token_hash.
        listing = store.clients()
        self.assertEqual(1, len(listing))
        self.assertNotIn("token", listing[0])
        self.assertNotIn("token_hash", listing[0])

        # Valid token authenticates and records last_seen; bad token fails.
        self.assertEqual(cid, store.verify_client_token(token))
        self.assertIsNone(store.verify_client_token("0" * 64))
        self.assertIsNotNone(store.clients()[0]["last_seen"])

        # Revocation invalidates the token immediately.
        store.revoke_client(cid)
        self.assertFalse(store.has_clients())
        self.assertIsNone(store.verify_client_token(token))


if __name__ == "__main__":
    unittest.main()
