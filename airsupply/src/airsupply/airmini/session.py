"""An asyncio session over an open RFCOMM file descriptor.

The division of labour:

    BlueZ           gives us a file descriptor for the serial channel
    this module     moves bytes between that descriptor and the library
    libairsupply    pure-Rust protocol implementation (crates/airsupply)

So there is no protocol logic here. There is a read callback that hands bytes
to airsupply_feed(), a send callback that writes whatever the library produces,
and the bookkeeping to turn synchronous native response callbacks back into
awaitable futures.
"""

import asyncio
import ctypes
import json
import logging
import os

from . import _lib
from ._lib import AirminiError

log = logging.getLogger("airsupply.airmini")


class Session:
    def __init__(self, fd, notify=None, on_lost=None):
        self._fd = fd
        self._am = None
        self._loop = None
        self._closed = False
        self._notify_hook = notify

        # Called once if the channel goes away on its own. A session that is
        # held open for hours has to be able to say it is gone; one that was
        # opened for a single read could be let fail at the next request.
        self._on_lost = on_lost
        self.lost = None

        # Response futures, keyed by the token handed to native code as the
        # `user` pointer. Tokens start at 1: ctypes turns a zero c_void_p back
        # into None, which would be indistinguishable from "no user pointer".
        self._pending = {}
        self._next_token = 1

        # Callbacks native code holds pointers to. These must outlive every call
        # into the library; dropping one is a use-after-free, not a Python error.
        self._send_cb = _lib.SEND_FN(self._on_send)
        self._log_cb = _lib.LOG_FN(self._on_log)
        self._response_cb = _lib.RESPONSE_FN(self._on_response)
        self._notify_cb = _lib.NOTIFY_FN(self._on_notify)
        self._config = None

    # --- lifecycle ---------------------------------------------------------

    def open(self):
        lib = _lib.lib()
        self._loop = asyncio.get_running_loop()

        self._config = _lib.AirsupplyConfig(
            send=self._send_cb,
            send_user=None,
            log=self._log_cb,
            log_user=None,
        )
        self._am = lib.airsupply_create(ctypes.byref(self._config))
        if not self._am:
            raise AirminiError(_lib.ERR_NOMEM, "airsupply_create")

        lib.airsupply_set_notify(self._am, self._notify_cb, None)
        self._loop.add_reader(self._fd, self._on_readable)
        log.debug("Session open on fd %d, state %s.", self._fd, self.state)

    def close(self):
        if self._closed:
            return
        self._closed = True
        if self._loop is not None:
            try:
                self._loop.remove_reader(self._fd)
            except (ValueError, OSError):
                pass
        self._fail_pending(ConnectionResetError("session closed"))
        if self._am:
            _lib.lib().airsupply_destroy(self._am)
            self._am = None

    def __enter__(self):
        self.open()
        return self

    def __exit__(self, *exc):
        self.close()
        return False

    @property
    def state(self):
        if not self._am:
            return "closed"
        return _lib.STATE_NAMES.get(
            _lib.lib().airsupply_get_state(self._am), "unknown"
        )

    # --- transport ---------------------------------------------------------

    def _on_send(self, _user, data, length):
        """libairsupply has bytes for the device."""
        try:
            payload = ctypes.string_at(data, length)
            written = 0
            while written < len(payload):
                written += os.write(self._fd, payload[written:])
            log.debug("-> %d bytes", len(payload))
            return 0
        except OSError as err:
            log.error("Write to the serial channel failed: %s", err)
            return -1

    def _on_readable(self):
        """The device has bytes for libairsupply."""
        try:
            chunk = os.read(self._fd, 4096)
        except BlockingIOError:
            return
        except OSError as err:
            self._lose(err)
            return

        if not chunk:
            self._lose(ConnectionResetError("the machine closed the connection"))
            return

        log.debug("<- %d bytes", len(chunk))
        buf = (ctypes.c_uint8 * len(chunk)).from_buffer_copy(chunk)
        # Response and notification callbacks fire from inside this call.
        status = _lib.lib().airsupply_feed(self._am, buf, len(chunk))
        if status != _lib.OK:
            log.warning("airsupply_feed: %s", _lib.strerror(status))

    def _lose(self, err):
        """The channel has gone. Stop watching it, and say so once.

        Stopping watching is the part that matters: at end of file the
        descriptor stays readable for ever, so a reader left registered spins
        the event loop at full tilt rather than idling.
        """
        if self._closed:
            return
        self.lost = err
        log.info("Lost the connection: %s", err)
        self.close()
        if self._on_lost is not None:
            self._on_lost(err)

    @property
    def alive(self):
        return not self._closed

    # --- callbacks from native ---------------------------------------------

    def _on_log(self, _user, line):
        if line:
            log.debug("libairsupply: %s", line.decode("utf-8", "replace"))

    def _on_response(self, user, status, result_json, error_json):
        try:
            future = self._pending.pop(user, None)
            if future is None or future.done():
                return
            if status == _lib.OK:
                future.set_result(_decode(result_json))
            else:
                detail = error_json.decode("utf-8", "replace") if error_json else None
                future.set_exception(AirminiError(status, "device", detail))
        except Exception:
            # Never let an exception unwind across FFI.
            log.exception("response callback failed")

    def _on_notify(self, _user, method, payload):
        try:
            name = method.decode("utf-8", "replace") if method else ""
            body = _decode(payload)
            log.debug("notification %s", name)
            if self._notify_hook:
                self._notify_hook(name, body)
        except Exception:
            log.exception("notification callback failed")

    def _fail_pending(self, err):
        for future in list(self._pending.values()):
            if not future.done():
                future.set_exception(err)
        self._pending.clear()

    # --- requests ----------------------------------------------------------

    def _request(self, what, invoke):
        """Issue a request and return a future for its response.

        `invoke` receives (response_callback, user_pointer) and makes the actual
        libairsupply call. The token is registered before the call because the
        library may answer synchronously.
        """
        if self._am is None:
            raise AirminiError(_lib.ERR_STATE, what, "session is closed")

        token = self._next_token
        self._next_token += 1
        future = self._loop.create_future()
        self._pending[token] = future

        status = invoke(self._response_cb, ctypes.c_void_p(token))
        if status != _lib.OK:
            self._pending.pop(token, None)
            raise AirminiError(status, what)
        return future

    async def pair(self, passkey):
        """SRP-6a pairing with the PIN on the machine.

        The result carries a masterPairKey. Persist it: it is what makes every
        later connection PIN-free.
        """
        lib = _lib.lib()
        key = passkey.encode("utf-8")
        return await self._request(
            "airsupply_pair",
            lambda cb, user: lib.airsupply_pair(self._am, key, cb, user),
        )

    async def open_session(self, master_pair_key_hex):
        """Reconnect with a stored masterPairKey -- no PIN, no button press."""
        lib = _lib.lib()
        mpk = master_pair_key_hex.encode("utf-8")
        return await self._request(
            "airsupply_open_session",
            lambda cb, user: lib.airsupply_open_session(self._am, mpk, cb, user),
        )

    async def get_version(self):
        lib = _lib.lib()
        return await self._request(
            "airsupply_get_version",
            lambda cb, user: lib.airsupply_get_version(self._am, cb, user),
        )

    async def get_datetime(self):
        lib = _lib.lib()
        return await self._request(
            "airsupply_get_datetime",
            lambda cb, user: lib.airsupply_get_datetime(self._am, cb, user),
        )

    async def get_settings(self):
        lib = _lib.lib()
        return await self._request(
            "airsupply_get_settings",
            lambda cb, user: lib.airsupply_get_settings(self._am, cb, user),
        )

    async def get_metrics(self):
        lib = _lib.lib()
        return await self._request(
            "airsupply_get_metrics",
            lambda cb, user: lib.airsupply_get_metrics(self._am, cb, user),
        )

    async def get(self, keys):
        lib = _lib.lib()
        array, keepalive = _lib.string_array(keys)
        return await self._request(
            "airsupply_get",
            lambda cb, user: lib.airsupply_get(
                self._am, array, len(keepalive), cb, user
            ),
        )

    async def get_logged_data(self, signals, from_iso):
        """Ask for logged signals. Results stream in as notifications."""
        lib = _lib.lib()
        array, keepalive = _lib.string_array(signals)
        since = from_iso.encode("utf-8")
        return await self._request(
            "airsupply_get_logged_data",
            lambda cb, user: lib.airsupply_get_logged_data(
                self._am, array, len(keepalive), since, cb, user
            ),
        )

    async def get_history(self, from_iso):
        lib = _lib.lib()
        since = from_iso.encode("utf-8")
        return await self._request(
            "airsupply_get_history",
            lambda cb, user: lib.airsupply_get_history(self._am, since, cb, user),
        )

    async def start_stream(self, stream_types, sample_interval_ms, report_interval_ms):
        lib = _lib.lib()
        array, keepalive = _lib.string_array(stream_types)
        return await self._request(
            "airsupply_start_stream",
            lambda cb, user: lib.airsupply_start_stream(
                self._am,
                array,
                len(keepalive),
                sample_interval_ms,
                report_interval_ms,
                cb,
                user,
            ),
        )

    # --- writes & control --------------------------------------------------

    async def set_setting(self, key, value):
        """Write a single setting using the flat {"setting", "value"} shape."""
        lib = _lib.lib()
        k = key.encode("utf-8")
        v = json.dumps(value).encode("utf-8")
        return await self._request(
            "airsupply_set_setting",
            lambda cb, user: lib.airsupply_set_setting(self._am, k, v, cb, user),
        )

    async def set_raw(self, params):
        """Send a raw Set request (e.g. a nested TherapyProfiles/FeatureProfiles dict)."""
        lib = _lib.lib()
        p = (params if isinstance(params, str) else json.dumps(params)).encode("utf-8")
        return await self._request(
            "airsupply_set_raw",
            lambda cb, user: lib.airsupply_set_raw(self._am, p, cb, user),
        )

    async def enter_therapy(self):
        lib = _lib.lib()
        return await self._request(
            "airsupply_enter_therapy",
            lambda cb, user: lib.airsupply_enter_therapy(self._am, cb, user),
        )

    async def enter_standby(self):
        lib = _lib.lib()
        return await self._request(
            "airsupply_enter_standby",
            lambda cb, user: lib.airsupply_enter_standby(self._am, cb, user),
        )

    async def enter_mask_fit(self):
        lib = _lib.lib()
        return await self._request(
            "airsupply_enter_mask_fit",
            lambda cb, user: lib.airsupply_enter_mask_fit(self._am, cb, user),
        )

    async def call(self, method, params_json=None):
        """Send an arbitrary JSON-RPC request."""
        lib = _lib.lib()
        name = method.encode("utf-8")
        if params_json is None:
            params = None
        elif isinstance(params_json, str):
            params = params_json.encode("utf-8")
        else:
            params = json.dumps(params_json).encode("utf-8")
        return await self._request(
            "airsupply_call",
            lambda cb, user: lib.airsupply_call(self._am, name, params, cb, user),
        )


def _decode(raw):
    """A JSON fragment from native code into Python, tolerating empty/non-JSON."""
    if not raw:
        return None
    text = raw.decode("utf-8", "replace")
    try:
        return json.loads(text)
    except json.JSONDecodeError:
        return text
