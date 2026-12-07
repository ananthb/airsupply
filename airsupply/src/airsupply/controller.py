"""The one place state lives, and the operations the page can start.

Every operation runs as a background task; the page polls `state()` and
renders whatever is there. One operation at a time, because they all want
the same serial channel, and a person watching a page is not going to click
two things at once on purpose.

Read-only. Nothing here can reach the machine's Set path; see
airmini/session.py for where that line is drawn.
"""

import asyncio
import collections
import datetime
import hmac
import json
import logging
import os
import re
import secrets
import time

from dbus_next import DBusError

from . import hass, mqtt, store, therapy
from .bluez import adapter, agent, spp

log = logging.getLogger("airsupply")

SCAN_SECONDS = 20
HANDSHAKE_TIMEOUT = 60
READ_TIMEOUT = 30
LOGGED_DATA_IDLE_TIMEOUT = 2.0
LOGGED_DATA_TOTAL_TIMEOUT = 30.0
STREAM_MQTT_INTERVAL = 1.0
STREAM_HISTORY_SAMPLES = 200
LOG_LINES = 300

# The bond, and why it takes this much care. A BR/EDR page reaches a machine
# that is listening for one, using inquiry data that has not gone stale, from
# a controller that is not inquiring itself. Miss any of the three and BlueZ
# answers ConnectionAttemptFailed: Page Timeout -- which says nothing about
# which one it was, so the sequence covers all three before it gives up.
# How often every paired machine is read. The AirMini is a nightstand device
# whose numbers move once a night, so this is about keeping Home Assistant
# current rather than about resolution -- and every read is a window in which
# ResMed's own app cannot have the machine.
READ_EVERY = int(os.environ.get("AIRSUPPLY_READ_EVERY") or 900)

REFRESH_SCAN_SECONDS = 8

RADIO_SETTLE = 2.0
PAIR_ATTEMPTS = 3
PAIR_RETRY_PAUSE = 4.0

PAGE_TIMEOUT_ADVICE = "No answer. Put the machine in pairing mode and try again."


# libairmini answers a completed pairing with
#     {"masterPairKey":"<64 hex>","sessionKey":"<64 hex>"}
# built by snprintf into a `char res[160]` in airmini.c -- 5 bytes short of
# the 165 that string needs. So what arrives is truncated at 159 characters,
# with the closing quote and brace cut off, which is why it will not parse as
# JSON and turns up here as a bare string.
#
# The key itself is unhurt: it ends at character 82, well inside what
# survives. Only the tail of the session key is lost, and nothing here wants
# that -- libairmini has already opened the session with it by this point.
#
# So read the key out of the text rather than requiring the JSON to be whole.
# Reported upstream; this keeps working either way, since a fixed libairmini
# produces a string this still matches.
_PAIR_KEY = re.compile(r"[0-9a-fA-F]{32,128}")
_PAIR_KEY_FIELD = re.compile(r'"masterPairKey"\s*:\s*"([0-9a-fA-F]{32,128})"')

class Held:
    """A machine we are connected to, and staying connected to."""

    def __init__(self, address, path, fd, session):
        self.address = address
        self.path = path
        self.fd = fd
        self.session = session
        self.since = time.time()

        # One request at a time down one channel. Two reads of the same
        # machine at once would interleave on the wire.
        self.lock = asyncio.Lock()

    @property
    def alive(self):
        return self.session.alive


class Busy(Exception):

    pass


class _LoggedCollector:
    """Collects asynchronous LoggedData notifications for one RPC batch."""

    def __init__(self):
        self.chunks = []
        self._activity = asyncio.Event()
        self._done = asyncio.Event()

    def add(self, payload):
        self.chunks.append(payload)
        self._activity.set()
        if therapy.is_stream_end(payload):
            self._done.set()

    async def wait(self, idle=LOGGED_DATA_IDLE_TIMEOUT, total=LOGGED_DATA_TOTAL_TIMEOUT):
        deadline = time.monotonic() + total
        while not self._done.is_set():
            remaining = deadline - time.monotonic()
            if remaining <= 0:
                break
            self._activity.clear()
            try:
                await asyncio.wait_for(self._activity.wait(), min(idle, remaining))
            except asyncio.TimeoutError:
                break
        return list(self.chunks)


class _PageLog(logging.Handler):
    """Mirror the add-on log into a ring buffer the page can show."""

    def __init__(self, sink):
        super().__init__()
        self.sink = sink

    def emit(self, record):
        try:
            self.sink.append({
                "t": time.strftime("%H:%M:%S", time.localtime(record.created)),
                "level": record.levelname.lower(),
                "msg": self.format(record),
            })
        except Exception:  # noqa: BLE001 -- a logging handler must not raise
            pass


class Controller:
    def __init__(self, bus, version):
        self.bus = bus
        self.version = version
        self.adapter = None
        self.devices = []
        self.selected = store.selected()
        self.scanning = False
        self.busy = None
        self.error = None
        # One reading per machine, keyed by address. A reading belongs to the
        # machine it came from rather than to the add-on, which is what makes
        # a second machine possible at all.
        self.readings = {}
        self.session_state = None

        # Machines we are connected to, and machines somebody has let go of
        # on purpose. A deliberate disconnect stays disconnected: the point of
        # it is to give the machine to the phone app, and a schedule that took
        # it straight back would make the button a lie.
        self.sessions = {}
        self.released = set()

        self.publisher = mqtt.Publisher(version, on_command=self.handle_mqtt_command)
        self.logged_data = {}
        self.history = {}
        self.streams = {}
        self.phone_uploads = {}
        self._logged_collectors = {}
        self._stream_listeners = collections.defaultdict(set)
        self._client_pair_code = None
        self.people = []
        self.people_problem = None
        self.log = collections.deque(maxlen=LOG_LINES)
        self.agent = None
        self.agent_ok = False
        self.profile = None
        self._prompt = None
        self._last_refresh = 0.0
        self._task = None
        self._scan_task = None
        self._scan_stop = None
        self._schedule_task = None

    # --- lifecycle ---------------------------------------------------------

    async def start(self):
        store.upgrade()
        handler = _PageLog(self.log)
        handler.setFormatter(logging.Formatter("%(message)s"))
        logging.getLogger().addHandler(handler)

        self.agent = agent.PairingAgent(self._on_prompt)
        try:
            await agent.register(self.bus, self.agent)
            self.agent_ok = True
        except Exception as err:  # noqa: BLE001
            log.error("Could not register a pairing agent: %s", err)
            log.error("The Bluetooth bond step will not work from this page.")

        self.profile = await spp.register(self.bus)
        await self.refresh(force=True)

        for address in store.machines():
            self.publisher.register_machine(address)
        self.publisher.start()
        await self.refresh_people()
        self._schedule_task = asyncio.create_task(self._schedule())

    async def refresh_people(self):
        """Who Home Assistant knows about, so a machine can belong to one."""
        if not hass.configured():
            self.people_problem = "the add-on has not been granted homeassistant_api"
            return
        try:
            self.people = await hass.people()
            self.people_problem = None
            log.info("Home Assistant knows %d people.", len(self.people))
        except hass.Unavailable as err:
            self.people_problem = str(err)
            log.warning("Could not ask Home Assistant who lives here: %s", err)

    def _paired(self):
        """Machines there is a key for, so they can be read without anybody."""
        return [a for a, m in store.machines().items() if m["paired"]]

    async def _schedule(self):
        """Read every paired machine, in turn, for as long as we are running.

        In turn, because the machine accepts one connection at a time and
        while we hold it ResMed's own app cannot. A machine with no key yet
        is left alone rather than woken up to ask it for one.

        The first pass is immediate: after a restart the numbers in Home
        Assistant are as old as the add-on was down for.
        """
        while True:
            for address in self._paired():
                if self.busy or address in self.released:
                    continue
                try:
                    await self._spawn("read", lambda a=address: self._read(a))
                except Busy:
                    break
            await asyncio.sleep(READ_EVERY)

    # --- state -------------------------------------------------------------

    async def refresh(self, force=False):
        if not force and time.monotonic() - self._last_refresh < 1.0:
            return
        try:
            self.adapter, self.devices = await adapter.snapshot(self.bus)
        except Exception as err:  # noqa: BLE001
            log.error("Could not list Bluetooth devices: %s", err)
        self._last_refresh = time.monotonic()

    def _selected_device(self):
        for d in self.devices:
            if d["address"] == self.selected:
                return d
        return None

    async def state(self):
        await self.refresh()
        sel = self._selected_device()
        return {
            "version": self.version,
            "busy": self.busy,
            "scanning": self.scanning,
            "agent_ok": self.agent_ok,
            "adapter": self.adapter,
            "devices": self.devices,
            "selected": self.selected,
            "selected_device": sel,
            "bonded": bool(sel and sel["paired"]),
            "has_key": bool(self.selected and store.master_pair_key(self.selected)),
            "prompt": self._prompt.to_json() if self._prompt else None,
            "machines": self.machines(),
            "people": [person.to_json() for person in self.people],
            "people_problem": self.people_problem,
            "reading": self.readings.get(self.selected),
            "logged_data": self.logged_data.get(self.selected),
            "publishing": {
                "configured": mqtt.configured(),
                "connected": self.publisher.connected,
                "problem": self.publisher.problem,
            },
            "session_state": self.session_state,
            "error": self.error,
            "log": list(self.log),
        }

    def machines(self):
        """Every machine we have been told about, with whatever is known.

        The store says which machines exist and whose they are; BlueZ says
        whether one is in range and bonded right now. Neither is the whole
        picture on its own -- a machine that is paired and out of range is
        still a machine somebody owns.
        """
        people = {person.id: person for person in self.people}
        out = []
        for address, record in store.machines().items():
            device = next((d for d in self.devices if d["address"] == address), None) or {}
            reading = self.readings.get(address)
            person = people.get(record["person_id"])
            out.append({
                "address": address,
                "name": device.get("name") or record["name"] or "",
                "signal": device.get("rssi"),
                "classic": bool(device.get("classic", True)),
                "serial": bool(device.get("spp")),
                "bonded": bool(device.get("paired")),
                "paired": record["paired"],
                "connected": address in self.sessions,
                "released": address in self.released,
                "person": person.to_json() if person else None,
                "person_id": record["person_id"],
                "missing_person": bool(record["person_id"] and not person),
                "last_read": reading["at"] if reading else None,
                "phone_uploaded_at": self.phone_uploads.get(address),
            })
        return out

    def _on_prompt(self, prompt):
        self._prompt = prompt

    # --- operations --------------------------------------------------------

    def _spawn(self, name, work):
        if self.busy:
            raise Busy(f"{self.busy} is still running")
        self.busy = name
        self.error = None

        async def runner():
            try:
                await work()
            except Exception as err:  # noqa: BLE001
                self.error = str(err) or type(err).__name__
                log.error("%s failed: %s", name, self.error)
                log.debug("traceback", exc_info=True)
            finally:
                self.busy = None
                self._last_refresh = 0.0

        self._task = asyncio.create_task(runner())
        return self._task

    def scan(self, seconds=SCAN_SECONDS):
        if self.scanning:
            return
        if not self.adapter:
            raise RuntimeError("No Bluetooth adapter.")
        self.scanning = True
        self._scan_stop = asyncio.Event()
        self._scan_task = asyncio.create_task(self._scan(seconds))

    async def _scan(self, seconds):
        path = self.adapter["path"]
        stop = self._scan_stop
        try:
            await adapter.start_discovery(self.bus, path)
            log.info("Scanning %ds.", seconds)
            try:
                # Ends early if the bond step asks for the radio back.
                await asyncio.wait_for(stop.wait(), seconds)
            except asyncio.TimeoutError:
                pass
        except Exception as err:  # noqa: BLE001
            self.error = f"scan failed: {err}"
            log.error("Scan failed: %s", err)
        finally:
            try:
                await adapter.stop_discovery(self.bus, path)
            except Exception:  # noqa: BLE001 -- ours may already be over
                pass
            self.scanning = False
            self._last_refresh = 0.0
            log.info("Scan finished.")

    async def _scan_finished(self):
        """Wait for the scan task, if any, to have stopped discovery."""
        task = self._scan_task
        if task is not None:
            await task

    async def stop_scan(self):
        """Cut a running scan short and wait for the inquiry to be over."""
        if self._scan_stop is not None:
            self._scan_stop.set()
        await self._scan_finished()

    def select(self, address):
        """Add a machine, or move the page's attention to one already added.

        A machine BlueZ cannot see is still selectable once it is in the
        store: it is out of range, not gone, and its readings are still
        worth looking at.
        """
        address = (address or "").upper()
        device = next((d for d in self.devices if d["address"] == address), None)
        if device is None and address not in store.machines():
            raise ValueError(f"Unknown machine: {address}.")
        store.add(address, (device or {}).get("name", ""))
        store.select(address)
        self.selected = address
        log.info("Looking at %s.", address)

    def assign(self, address, person_id):
        """Say which of Home Assistant's people a machine belongs to."""
        address = (address or self.selected or "").upper()
        if not address:
            raise RuntimeError("No machine chosen.")
        person_id = person_id or None
        if person_id and not any(person.id == person_id for person in self.people):
            raise ValueError("No such person in Home Assistant.")
        store.assign(address, person_id)
        self._republish(address)

    def _publish(self, address, connected=None):
        record = store.machines().get(address) or {}
        person = next((p for p in self.people if p.id == record.get("person_id")), None)
        reading = self.readings.get(address) or {}
        logged = self.logged_data.get(address) or {}
        stream = self.streams.get(address) or {}
        is_connected = (address in self.sessions) if connected is None else bool(connected)
        self.publisher.publish(
            address,
            record.get("name") or "",
            person,
            reading.get("results"),
            reading.get("at_iso"),
            is_connected,
            logged_summary=logged.get("summary"),
            live_sample=stream.get("latest") if stream.get("active") else None,
            streaming=bool(stream.get("active")) if address in self.streams else None,
        )

    def ingest_upload(self, payload):
        """Ingest readings/history/logged data uploaded over HTTP by a remote bridge (e.g. Android app)."""
        if not isinstance(payload, dict):
            raise ValueError("Upload body must be a JSON object.")
        address = str(payload.get("address") or "").strip().upper()
        if not address:
            raise ValueError("Upload requires a Bluetooth address.")

        name = str(payload.get("name") or "").strip()
        store.add(address, name)
        if not self.selected:
            store.select(address)
            self.selected = address

        at_iso = str(payload.get("read_at") or _now_iso())
        at_local = time.strftime("%Y-%m-%d %H:%M:%S")
        self.phone_uploads[address] = at_iso

        results = payload.get("results")
        if isinstance(results, dict) and results:
            self.readings[address] = {
                "results": results,
                "at": at_local,
                "at_iso": at_iso,
            }

        if "history" in payload and payload["history"] is not None:
            self.history[address] = {
                "at": at_local,
                "at_iso": at_iso,
                "from_iso": str(payload.get("from_iso") or therapy.TIME_EPOCH),
                "ok": True,
                "value": payload["history"],
            }

        chunks = payload.get("logged_chunks")
        if isinstance(chunks, list) and chunks:
            summary = therapy.summarize_logged_data(chunks)
            self.logged_data[address] = {
                "at": at_local,
                "at_iso": at_iso,
                "from_iso": str(payload.get("from_iso") or therapy.TIME_EPOCH),
                "signals": list(payload.get("signals") or therapy.NIGHTLY_SIGNALS),
                "chunks": chunks,
                "summary": summary,
            }

        live_sample = payload.get("live_sample")
        streaming = payload.get("streaming")
        if isinstance(live_sample, dict) or streaming is not None:
            was_active = bool(self.streams.get(address, {}).get("active"))
            st = self.streams.setdefault(
                address,
                {
                    "active": bool(streaming),
                    "started_at": at_iso,
                    "signals": list(therapy.STREAM_SIGNALS),
                    "latest": {},
                    "samples": collections.deque(maxlen=STREAM_HISTORY_SAMPLES),
                    "count": 0,
                    "_last_mqtt": 0.0,
                },
            )
            if streaming is not None:
                st["active"] = bool(streaming)
                if was_active and not st["active"]:
                    for queue in list(self._stream_listeners.get(address, ())):
                        try:
                            queue.put_nowait(None)
                        except asyncio.QueueFull:
                            pass
            if isinstance(live_sample, dict):
                clean_sample = {k: v for k, v in live_sample.items() if k != "raw"}
                st["latest"] = {**st.get("latest", {}), **clean_sample}
                st["samples"].append(live_sample)
                st["count"] += 1
                for queue in list(self._stream_listeners.get(address, ())):
                    try:
                        queue.put_nowait(live_sample)
                    except asyncio.QueueFull:
                        pass

        connected = payload.get("connected")
        self._publish(address, connected=connected if isinstance(connected, bool) else None)
        log.info("Ingested remote upload for %s.", address)
        return {"ok": True, "address": address}

    # --- mobile client pairing (add-on <-> Android app) --------------------

    def start_client_pairing(self, ttl_seconds=300):
        """Generate a short-lived one-time pairing code for a phone app."""
        alphabet = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"
        raw = "".join(secrets.choice(alphabet) for _ in range(8))
        code = f"{raw[:4]}-{raw[4:]}"
        self._client_pair_code = {
            "code": code,
            "norm": raw,
            "expires_at": time.monotonic() + ttl_seconds,
        }
        log.info("Generated one-time phone pairing code (valid %ds).", ttl_seconds)
        return {"code": code, "expires_in": ttl_seconds}

    def active_pair_code(self):
        entry = self._client_pair_code
        if not entry:
            return None
        rem = int(entry["expires_at"] - time.monotonic())
        if rem <= 0:
            self._client_pair_code = None
            return None
        return {"code": entry["code"], "expires_in": rem}

    def complete_client_pairing(self, code, name="Phone"):
        """Exchange a one-time pairing code for a durable per-phone bearer token."""
        entry = self._client_pair_code
        if not entry or time.monotonic() >= entry["expires_at"]:
            self._client_pair_code = None
            raise PermissionError("Pairing code has expired. Generate a new code in the add-on.")
        norm = re.sub(r"[^A-Za-z0-9]", "", str(code or "")).upper()
        if not norm or not hmac.compare_digest(norm, entry["norm"]):
            raise PermissionError("Invalid pairing code.")
        # Single-use: consume immediately.
        self._client_pair_code = None
        client_id, token, label = store.add_client(name or "Phone")
        return {"client_id": client_id, "token": token, "name": label}

    def revoke_client(self, client_id):
        store.revoke_client(client_id)

    def verify_upload_token(self, token):
        """Check whether a bearer token is authorized to POST /api/upload."""
        env_token = os.environ.get("AIRSUPPLY_UPLOAD_TOKEN") or ""
        if token and env_token and hmac.compare_digest(token, env_token):
            return True
        if token and store.verify_client_token(token):
            return True
        # Require a valid token whenever at least one phone is paired or an
        # explicit AIRSUPPLY_UPLOAD_TOKEN is configured.
        if env_token or store.has_clients():
            return False
        return True

    def _republish(self, address):

        """Say a machine again, after something about it has changed."""
        if address in self.readings:
            self._publish(address)

    def bond(self):
        self._spawn("bond", self._bond)

    async def _bond(self):
        dev = self._selected_device()
        if dev is None:
            raise RuntimeError("No machine selected.")
        if dev["paired"]:
            log.info("%s is already bonded.", dev["address"])
            return
        if not self.agent_ok:
            raise RuntimeError("No pairing agent.")

        dev = await self._ready_to_page(dev)
        log.info("Bonding with %s.", dev["address"])
        for attempt in range(1, PAIR_ATTEMPTS + 1):
            try:
                await adapter.pair(self.bus, dev["path"])
                break
            except DBusError as err:
                if not adapter.is_page_timeout(err):
                    raise
                log.warning(
                    "Attempt %d/%d: no answer (%s).",
                    attempt, PAIR_ATTEMPTS, err.text or err.type,
                )
                if attempt == PAIR_ATTEMPTS:
                    raise RuntimeError(PAGE_TIMEOUT_ADVICE) from err
                await asyncio.sleep(PAIR_RETRY_PAUSE)
            finally:
                # A failed attempt leaves a stale question on the page.
                self.agent.clear()
        log.info("Bonded with %s.", dev["address"])

    async def _ready_to_page(self, dev):
        """Give the radio its best chance of reaching the machine.

        Paging a Classic device is not connecting to a BLE one. The controller
        pages using the clock offset and page-scan mode it learned from an
        inquiry, and it will not page while it is still inquiring -- so a bond
        started straight off the scan's own device list, which is the obvious
        thing to do, pages into a running inquiry and gets Page Timeout back.
        That is the failure this exists to prevent.

        Home Assistant's passive BLE scan keeps the adapter's `Discovering`
        true whatever we do, so there is nothing to wait for there: it is LE,
        it does not inquire, and it does not block a page. Ours does.
        """
        if self.scanning:
            log.info("Stopping the scan to page.")
            await self.stop_scan()
            dev = await self._reselect(dev)

        if dev["rssi"] is None:
            log.info(
                "Not seen recently; inquiring %ds first.", REFRESH_SCAN_SECONDS,
            )
            self.scan(REFRESH_SCAN_SECONDS)
            await self._scan_finished()
            dev = await self._reselect(dev)
            if dev["rssi"] is None:
                log.info("Still not seen; paging anyway.")

        # The controller finishes the inquiry window it is in before it pages.
        await asyncio.sleep(RADIO_SETTLE)
        return dev

    async def _reselect(self, dev):
        """Re-read the device after an inquiry; BlueZ may have replaced it."""
        await self.refresh(force=True)
        fresh = self._selected_device()
        if fresh is None:
            raise RuntimeError(
                "Machine gone. Scan again."
            )
        return fresh

    def answer(self, value=None, accept=True):
        if self._prompt is None:
            raise RuntimeError("nothing is waiting for an answer")
        self._prompt.answer(value, accept)

    def pair(self, pin):
        pin = (pin or "").strip()
        if not pin:
            raise ValueError("The PIN on the machine's screen is needed.")
        self._spawn("pair", lambda: self._first_pair(pin))

    async def _first_pair(self, pin):
        address = self.selected
        held = await self._held(address, pin=pin)
        async with held.lock:
            await self._reads(held.session, address)

    def read(self, address=None):
        target = (address or self.selected or "").upper()
        self._spawn("read", lambda: self._read(target))

    def connect(self, address=None):
        target = (address or self.selected or "").upper()
        self._spawn("connect", lambda: self._read(target))

    def disconnect(self, address=None):
        address = (address or self.selected or "").upper()
        if not address:
            raise RuntimeError("No machine chosen.")
        self.released.add(address)
        self._spawn("disconnect", lambda: self._release(address))

    def sync_history(self, address=None, from_iso=None, signals=None):
        """Fetch GetHistory and GetLoggedData nightly signals for a machine."""
        target = (address or self.selected or "").upper()
        if not target:
            raise RuntimeError("No machine chosen.")
        since = from_iso or therapy.TIME_EPOCH
        sigs = tuple(signals) if signals else therapy.NIGHTLY_SIGNALS
        self._spawn("history", lambda: self._sync_history(target, since, sigs))

    def start_stream(
        self,
        address=None,
        stream_types=None,
        sample_interval_ms=therapy.DEFAULT_SAMPLE_INTERVAL_MS,
        report_interval_ms=therapy.DEFAULT_REPORT_INTERVAL_MS,
    ):
        """Start live streaming (StartStream) for a machine."""
        target = (address or self.selected or "").upper()
        if not target:
            raise RuntimeError("No machine chosen.")
        sigs = tuple(stream_types) if stream_types else therapy.STREAM_SIGNALS
        s_ms = int(sample_interval_ms or therapy.DEFAULT_SAMPLE_INTERVAL_MS)
        r_ms = int(report_interval_ms or therapy.DEFAULT_REPORT_INTERVAL_MS)
        self._spawn("stream", lambda: self._start_stream(target, sigs, s_ms, r_ms))

    def stop_stream(self, address=None):
        """Stop live stream tracking and notify SSE listeners."""
        target = (address or self.selected or "").upper()
        if not target:
            raise RuntimeError("No machine chosen.")
        self._stop_stream_state(target)
        self._publish(target)
        log.info("Stopped live stream for %s.", target)

    def handle_mqtt_command(self, address, action):
        """Dispatch a Home Assistant MQTT button command for a machine."""
        actions = {
            "read_now": lambda: self.read(address),
            "connect": lambda: self.connect(address),
            "disconnect": lambda: self.disconnect(address),
            "sync_history": lambda: self.sync_history(address),
            "start_stream": lambda: self.start_stream(address),
            "stop_stream": lambda: self.stop_stream(address),
        }
        fn = actions.get(action)
        if fn is None:
            raise ValueError(f"Unknown MQTT command: {action}")
        log.info("MQTT button %s for %s.", action, address)
        fn()

    def subscribe_stream(self, address=None):
        """Register an SSE listener queue for live stream samples."""
        target = (address or self.selected or "").upper()
        queue = asyncio.Queue(maxsize=64)
        self._stream_listeners[target].add(queue)
        return target, queue

    def unsubscribe_stream(self, address, queue):
        listeners = self._stream_listeners.get(address)
        if listeners is not None:
            listeners.discard(queue)
            if not listeners:
                self._stream_listeners.pop(address, None)

    def _stop_stream_state(self, address):
        st = self.streams.get(address)
        if st is not None:
            st["active"] = False
        for queue in list(self._stream_listeners.get(address, ())):
            try:
                queue.put_nowait(None)
            except asyncio.QueueFull:
                pass

    def _on_notify(self, address, method, body):
        """Handle unsolicited device notifications (LoggedData / StreamData)."""
        if method == "LoggedData":
            collector = self._logged_collectors.get(address)
            if collector is not None:
                collector.add(body)
            return

        if method == "StreamData":
            sample = therapy.extract_stream_sample(body)
            st = self.streams.setdefault(
                address,
                {
                    "active": True,
                    "started_at": _now_iso(),
                    "signals": list(therapy.STREAM_SIGNALS),
                    "latest": {},
                    "samples": collections.deque(maxlen=STREAM_HISTORY_SAMPLES),
                    "count": 0,
                    "_last_mqtt": 0.0,
                },
            )
            st["latest"] = {**st.get("latest", {}), **{k: v for k, v in sample.items() if k != "raw"}}
            st["samples"].append(sample)
            st["count"] += 1

            for queue in list(self._stream_listeners.get(address, ())):
                if queue.full():
                    try:
                        queue.get_nowait()
                    except asyncio.QueueEmpty:
                        pass
                try:
                    queue.put_nowait(sample)
                except asyncio.QueueFull:
                    pass

            now = time.monotonic()
            if now - st["_last_mqtt"] >= STREAM_MQTT_INTERVAL:
                st["_last_mqtt"] = now
                self._publish(address)

    async def _sync_history(self, address, from_iso, signals):
        held = await self._held(address)
        try:
            async with held.lock:
                # 1. GetHistory
                try:
                    hist = await asyncio.wait_for(
                        held.session.get_history(from_iso), READ_TIMEOUT
                    )
                    self.history[address] = {
                        "at": time.strftime("%Y-%m-%d %H:%M:%S"),
                        "at_iso": _now_iso(),
                        "from_iso": from_iso,
                        "ok": True,
                        "value": hist,
                    }
                    log.info("Fetched setting history for %s.", address)
                except Exception as err:  # noqa: BLE001
                    self.history[address] = {
                        "at": time.strftime("%Y-%m-%d %H:%M:%S"),
                        "at_iso": _now_iso(),
                        "from_iso": from_iso,
                        "ok": False,
                        "error": str(err),
                    }
                    log.warning("GetHistory failed for %s: %s", address, err)

                # 2. GetLoggedData in batches of <= MAX_SIGNALS_PER_REQUEST
                all_chunks = []
                for batch in therapy.batches(signals):
                    collector = _LoggedCollector()
                    self._logged_collectors[address] = collector
                    try:
                        await asyncio.wait_for(
                            held.session.get_logged_data(batch, from_iso), READ_TIMEOUT
                        )
                        chunks = await collector.wait(
                            idle=LOGGED_DATA_IDLE_TIMEOUT,
                            total=LOGGED_DATA_TOTAL_TIMEOUT,
                        )
                        all_chunks.extend(chunks)
                    finally:
                        self._logged_collectors.pop(address, None)

                summary = therapy.summarize_logged_data(all_chunks)
                self.logged_data[address] = {
                    "at": time.strftime("%Y-%m-%d %H:%M:%S"),
                    "at_iso": _now_iso(),
                    "from_iso": from_iso,
                    "signals": list(signals),
                    "chunks": all_chunks,
                    "summary": summary,
                }
                log.info(
                    "Fetched %d logged-data chunks (%d respiratory events) for %s.",
                    summary["chunk_count"],
                    summary["respiratory_events"],
                    address,
                )
        except Exception:
            await self._release(address)
            raise
        self._publish(address)

    async def _start_stream(self, address, signals, sample_ms, report_ms):
        held = await self._held(address)
        try:
            async with held.lock:
                await asyncio.wait_for(
                    held.session.start_stream(list(signals), sample_ms, report_ms),
                    READ_TIMEOUT,
                )
        except Exception:
            await self._release(address)
            raise
        self.streams[address] = {
            "active": True,
            "started_at": _now_iso(),
            "signals": list(signals),
            "sample_interval_ms": sample_ms,
            "report_interval_ms": report_ms,
            "latest": {},
            "samples": collections.deque(maxlen=STREAM_HISTORY_SAMPLES),
            "count": 0,
            "_last_mqtt": 0.0,
        }
        self._publish(address)
        log.info("Started live stream for %s (%s).", address, ", ".join(signals))

    async def _read(self, address):
        if not address:
            raise RuntimeError("No machine selected.")
        held = await self._held(address)
        try:
            async with held.lock:
                await self._reads(held.session, address)
        except Exception:
            await self._release(address)
            raise

    def forget(self):
        self._spawn("forget", self._forget)

    async def _forget(self):
        dev = self._selected_device()
        if dev is not None and self.adapter:
            try:
                await adapter.remove(self.bus, self.adapter["path"], dev["path"])
                log.info("Unpaired %s.", dev["address"])
            except Exception as err:  # noqa: BLE001
                log.warning("Could not unpair the machine: %s", err)
        if self.selected:
            gone = self.selected
            await self._release(gone)
            self.released.discard(gone)
            self.publisher.forget(gone)
            store.forget(gone)
            self.readings.pop(gone, None)
            self.logged_data.pop(gone, None)
            self.history.pop(gone, None)
            self.streams.pop(gone, None)
            self.phone_uploads.pop(gone, None)
        self.selected = store.selected()
        self.session_state = None

    # --- connections we keep -----------------------------------------------

    async def _held(self, address, pin=None):
        """The open connection to a machine, opening one if there is not one.

        Connections are kept rather than made for each reading. The machine
        only accepts one for a while after it is powered on, so letting go
        can mean needing the button on it to get back in -- which is not
        something to ask of anybody at 3am. Holding it costs the ResMed app
        the machine, which is what Disconnect is for.
        """
        held = self.sessions.get(address)
        if pin is None and held is not None and held.alive:
            return held
        if held is not None:
            await self._release(address)
        return await self._connect(address, pin)

    async def _connect(self, address, pin=None):
        dev = next((d for d in self.devices if d["address"] == address), None)
        if dev is None:
            raise RuntimeError("Machine not in range.")
        if not dev["paired"]:
            raise RuntimeError("Not paired. Pair first.")

        fd = await spp.connect(self.bus, dev["path"], self.profile)

        # Imported here so the page still comes up on an image where
        # libairmini failed to build -- the survey is useful on its own.
        from .airmini import Session

        session = Session(
            fd,
            notify=lambda method, body, a=address: self._on_notify(a, method, body),
            on_lost=lambda err, a=address: self._lost(a, err),
        )
        try:
            session.open()
            await self._handshake(session, address, pin)
        except BaseException:
            session.close()
            spp.close(fd)
            raise

        held = Held(address, dev["path"], fd, session)
        self.sessions[address] = held
        self.profile.on_hangup(dev["path"], lambda a=address: self._lost(a, None))
        self.released.discard(address)
        log.info("Connected to %s.", address)
        return held

    async def _handshake(self, session, address, pin):
        if pin is not None:
            log.info("Pairing with the machine.")
            result = await asyncio.wait_for(session.pair(pin), HANDSHAKE_TIMEOUT)
            key = master_pair_key(result)
            if key:
                store.remember_master_pair_key(address, key)
            else:
                log.warning("No pairing key in the result (%s).", type(result).__name__)
            return

        key = store.master_pair_key(address)
        if not key:
            raise RuntimeError("No pairing key. Enter the PIN first.")
        await asyncio.wait_for(session.open_session(key), HANDSHAKE_TIMEOUT)

    def _lost(self, address, err):
        """The machine went away on its own. Tidy up in the background."""
        held = self.sessions.pop(address, None)
        if held is None:
            return
        log.info("Disconnected from %s.", address)
        asyncio.create_task(self._tidy(held))

    async def _release(self, address):
        """Let go of a machine deliberately."""
        held = self.sessions.pop(address, None)
        if held is None:
            return
        await self._tidy(held)
        log.info("Released %s.", address)

    async def _tidy(self, held):
        self._stop_stream_state(held.address)
        self.session_state = held.session.state
        held.session.close()
        spp.close(held.fd)
        self.profile.forget(held.path)
        try:
            await adapter.disconnect_profile(self.bus, held.path)
        except Exception:  # noqa: BLE001 -- the machine may have hung up first
            pass

    async def _reads(self, session, address):
        """Everything the machine will say, in one connection.

        Each read is reported on its own rather than aborting on the first
        failure: three of four is a more useful answer than the first one not.
        """
        reads = (
            ("GetVersion", session.get_version),
            ("GetDateTime", session.get_datetime),
            ("Settings", session.get_settings),
            ("MachineMetrics", session.get_metrics),
        )
        results = {}
        failures = 0
        for title, call in reads:
            try:
                value = await asyncio.wait_for(call(), READ_TIMEOUT)
                results[title] = {"ok": True, "value": value}
                _dump(title, value)
            except asyncio.TimeoutError:
                results[title] = {"ok": False, "error": f"timed out after {READ_TIMEOUT}s"}
                log.error("%s timed out after %ds.", title, READ_TIMEOUT)
                failures += 1
            except Exception as err:  # noqa: BLE001
                results[title] = {"ok": False, "error": str(err)}
                log.error("%s failed: %s", title, err)
                failures += 1
        self.readings[address] = {
            "results": results,
            "at": time.strftime("%Y-%m-%d %H:%M:%S"),
            # What Home Assistant is told, which wants an offset rather than
            # a local time with nothing to anchor it.
            "at_iso": _now_iso(),
        }
        self._publish(address)
        if failures:
            log.warning("%d of 4 reads failed.", failures)
        else:
            log.info("All four reads returned.")


def master_pair_key(result):
    """Pull the pairing key out of whatever libairmini handed back.

    Three shapes, because the one that actually arrives is a truncated
    version of the one that was meant to: the object when the JSON survives,
    the `masterPairKey` field lifted out of the text when it does not, and a
    bare key on its own.

    Checked rather than trusted, in every case. Storing something that is not
    the key is a reconnect that fails every night afterwards and looks like
    the machine's fault. Never logged: holding this is what makes a PIN
    unnecessary, so it is as good as the PIN.
    """
    if isinstance(result, dict):
        return _checked(result.get("masterPairKey"))
    if not isinstance(result, str):
        log.warning("The pairing result is a %s, which carries no key.", type(result).__name__)
        return None

    found = _PAIR_KEY_FIELD.search(result)
    if found:
        return _checked(found.group(1))
    key = _checked(result.strip())
    if key is None:
        log.warning(
            "No key in the pairing result: %d characters, no masterPairKey field, not hex.",
            len(result),
        )
    return key


def _checked(candidate):
    if not isinstance(candidate, str) or not _PAIR_KEY.fullmatch(candidate.strip()):
        return None
    key = candidate.strip()
    log.info("Pairing returned a %d-character key.", len(key))
    return key


def _now_iso():
    return datetime.datetime.now(datetime.timezone.utc).astimezone().isoformat(timespec="seconds")


def _dump(title, value):

    """Log a result in full, at debug level.

    The page lays readings out now, so this is no longer how anyone reads
    them -- but a whole machine's JSON is exactly what is worth pasting into
    an issue, and at info level ninety lines of it buried everything else in
    the activity log. AIRSUPPLY_LOG_LEVEL=debug brings it back.
    """
    log.debug("--- %s ---", title)
    if value is None:
        log.debug("(empty)")
        return
    text = value if isinstance(value, str) else json.dumps(value, indent=2, sort_keys=True)
    for line in text.splitlines():
        log.debug("%s", line)
