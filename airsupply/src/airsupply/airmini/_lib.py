"""ctypes bindings for libairsupply.so (the pure-Rust airsupply crate FFI).

A thin, mechanical translation of crates/airsupply-ffi/src/lib.rs -- no policy,
no convenience, nothing clever. Everything that decides what to do lives one
layer up in session.py.

Two things about this file are worth knowing before changing it.

First, libairsupply is pure and non-blocking: it owns no socket and no thread.
Bytes leave through a `send` callback we supply and arrive through
airsupply_feed(). Every response and notification callback fires *synchronously*
from inside the airsupply_* call that provoked it -- there is no dispatch loop
hiding in the library.

Second, ctypes callbacks are only alive as long as something Python holds a
reference to the CFUNCTYPE object. Let one be garbage collected and the native
side keeps the pointer and calls into freed memory. Every callback constructed
here is stored on the object that owns it, deliberately.
"""

import ctypes
import os

LIB_NAME = "libairsupply.so"

# --- status codes -----------------------------------------------------------

OK = 0
ERR_INVALID = 1
ERR_STATE = 2
ERR_NOMEM = 3
ERR_TRANSPORT = 4
ERR_CRYPTO = 5
ERR_FRAMING = 6
ERR_PROTOCOL = 7
ERR_DEVICE = 8

# --- session states ---------------------------------------------------------

STATE_DISCONNECTED = 0
STATE_UNPAIRED = 1
STATE_HANDSHAKING = 2
STATE_SESSION_OPEN = 3

STATE_NAMES = {
    STATE_DISCONNECTED: "disconnected",
    STATE_UNPAIRED: "unpaired",
    STATE_HANDSHAKING: "handshaking",
    STATE_SESSION_OPEN: "session-open",
}

# --- callback prototypes ----------------------------------------------------

SEND_FN = ctypes.CFUNCTYPE(
    ctypes.c_int, ctypes.c_void_p, ctypes.POINTER(ctypes.c_uint8), ctypes.c_size_t
)
LOG_FN = ctypes.CFUNCTYPE(None, ctypes.c_void_p, ctypes.c_char_p)
RESPONSE_FN = ctypes.CFUNCTYPE(
    None, ctypes.c_void_p, ctypes.c_int, ctypes.c_char_p, ctypes.c_char_p
)
NOTIFY_FN = ctypes.CFUNCTYPE(None, ctypes.c_void_p, ctypes.c_char_p, ctypes.c_char_p)


class AirsupplyConfig(ctypes.Structure):
    _fields_ = [
        ("send", SEND_FN),
        ("send_user", ctypes.c_void_p),
        ("log", LOG_FN),
        ("log_user", ctypes.c_void_p),
    ]


class AirminiError(Exception):
    """A libairsupply call returned non-zero."""

    def __init__(self, status, what, detail=None):
        self.status = status
        self.detail = detail
        message = f"{what}: {strerror(status)}"
        if detail:
            message = f"{message} ({detail})"
        super().__init__(message)


def _load():
    lib_path = os.environ.get("AIRSUPPLY_LIB_PATH", LIB_NAME)
    lib = ctypes.CDLL(lib_path)

    lib.airsupply_strerror.argtypes = [ctypes.c_int]
    lib.airsupply_strerror.restype = ctypes.c_char_p

    lib.airsupply_create.argtypes = [ctypes.POINTER(AirsupplyConfig)]
    lib.airsupply_create.restype = ctypes.c_void_p

    lib.airsupply_destroy.argtypes = [ctypes.c_void_p]
    lib.airsupply_destroy.restype = None

    lib.airsupply_get_state.argtypes = [ctypes.c_void_p]
    lib.airsupply_get_state.restype = ctypes.c_int

    lib.airsupply_set_notify.argtypes = [ctypes.c_void_p, NOTIFY_FN, ctypes.c_void_p]
    lib.airsupply_set_notify.restype = None

    lib.airsupply_feed.argtypes = [
        ctypes.c_void_p,
        ctypes.POINTER(ctypes.c_uint8),
        ctypes.c_size_t,
    ]
    lib.airsupply_feed.restype = ctypes.c_int

    lib.airsupply_pair.argtypes = [
        ctypes.c_void_p,
        ctypes.c_char_p,
        RESPONSE_FN,
        ctypes.c_void_p,
    ]
    lib.airsupply_pair.restype = ctypes.c_int

    lib.airsupply_open_session.argtypes = [
        ctypes.c_void_p,
        ctypes.c_char_p,
        RESPONSE_FN,
        ctypes.c_void_p,
    ]
    lib.airsupply_open_session.restype = ctypes.c_int

    for name in (
        "airsupply_get_version",
        "airsupply_get_datetime",
        "airsupply_get_settings",
        "airsupply_get_metrics",
        "airsupply_enter_therapy",
        "airsupply_enter_standby",
        "airsupply_enter_mask_fit",
    ):
        fn = getattr(lib, name)
        fn.argtypes = [ctypes.c_void_p, RESPONSE_FN, ctypes.c_void_p]
        fn.restype = ctypes.c_int

    lib.airsupply_get.argtypes = [
        ctypes.c_void_p,
        ctypes.POINTER(ctypes.c_char_p),
        ctypes.c_size_t,
        RESPONSE_FN,
        ctypes.c_void_p,
    ]
    lib.airsupply_get.restype = ctypes.c_int

    lib.airsupply_get_logged_data.argtypes = [
        ctypes.c_void_p,
        ctypes.POINTER(ctypes.c_char_p),
        ctypes.c_size_t,
        ctypes.c_char_p,
        RESPONSE_FN,
        ctypes.c_void_p,
    ]
    lib.airsupply_get_logged_data.restype = ctypes.c_int

    lib.airsupply_get_history.argtypes = [
        ctypes.c_void_p,
        ctypes.c_char_p,
        RESPONSE_FN,
        ctypes.c_void_p,
    ]
    lib.airsupply_get_history.restype = ctypes.c_int

    lib.airsupply_start_stream.argtypes = [
        ctypes.c_void_p,
        ctypes.POINTER(ctypes.c_char_p),
        ctypes.c_size_t,
        ctypes.c_uint32,
        ctypes.c_uint32,
        RESPONSE_FN,
        ctypes.c_void_p,
    ]
    lib.airsupply_start_stream.restype = ctypes.c_int

    lib.airsupply_set_setting.argtypes = [
        ctypes.c_void_p,
        ctypes.c_char_p,
        ctypes.c_char_p,
        RESPONSE_FN,
        ctypes.c_void_p,
    ]
    lib.airsupply_set_setting.restype = ctypes.c_int

    lib.airsupply_set_raw.argtypes = [
        ctypes.c_void_p,
        ctypes.c_char_p,
        RESPONSE_FN,
        ctypes.c_void_p,
    ]
    lib.airsupply_set_raw.restype = ctypes.c_int

    lib.airsupply_call.argtypes = [
        ctypes.c_void_p,
        ctypes.c_char_p,
        ctypes.c_char_p,
        RESPONSE_FN,
        ctypes.c_void_p,
    ]
    lib.airsupply_call.restype = ctypes.c_int

    return lib


# Loaded lazily so importing the package without libairsupply.so installed
# (e.g. for BlueZ surveys and pure-Python tests) still works.
_handle = None


def lib():
    global _handle
    if _handle is None:
        _handle = _load()
    return _handle


def strerror(status):
    raw = lib().airsupply_strerror(status)
    return raw.decode("utf-8", "replace") if raw else f"status {status}"


def string_array(items):
    """Build a (const char *[]) array and keep the encoded bytes alive."""
    encoded = [s.encode("utf-8") for s in items]
    array = (ctypes.c_char_p * len(encoded))(*encoded)
    return array, encoded
