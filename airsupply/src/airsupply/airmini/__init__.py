"""libairsupply (pure-Rust airsupply crate FFI), reached from Python.

Provides the framing, SRP-6a pairing, AES-256-CBC encrypted session, and
read/write JSON-RPC protocol via libairsupply.so built from crates/airsupply-ffi.
"""

from ._lib import AirminiError
from .session import Session

__all__ = ["AirminiError", "Session"]
