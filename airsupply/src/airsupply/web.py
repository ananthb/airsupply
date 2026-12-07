"""HTTP: the page, its assets, and the actions behind it.

Served through Home Assistant's ingress, which proxies a per-session path down
to `/` here. Everything the page asks for is a relative path for that reason;
an absolute `/api/state` would escape the ingress prefix and 404.

An action answers with the same state a poll returns, so the page shows the
outcome at once instead of waiting for the next one. A refused action answers
with it too, carrying the reason and a 4xx status.
"""

import asyncio
import json
import logging
import pathlib

from aiohttp import web

from . import api
from .controller import Busy

log = logging.getLogger("airsupply.web")

STATIC = pathlib.Path(__file__).with_name("static")
INDEX = STATIC / "index.html"
ASSETS = STATIC / "assets"
NO_STORE = {"Cache-Control": "no-store"}
SSE_KEEPALIVE_SECONDS = 15

# Everything the page can ask the machine to do. The page sends JSON and the
# rest of the body is that action's arguments.
ACTIONS = {
    "scan": lambda ctl, body: ctl.scan(),
    "select": lambda ctl, body: ctl.select(body.get("address")),
    "bond": lambda ctl, body: ctl.bond(),
    "connect": lambda ctl, body: ctl.connect(body.get("address")),
    "disconnect": lambda ctl, body: ctl.disconnect(body.get("address")),
    "answer": lambda ctl, body: ctl.answer(body.get("value"), bool(body.get("accept", True))),
    "assign": lambda ctl, body: ctl.assign(body.get("address"), body.get("person_id")),
    "pair": lambda ctl, body: ctl.pair(body.get("pin")),
    "read": lambda ctl, body: ctl.read(body.get("address")),
    "history": lambda ctl, body: ctl.sync_history(
        body.get("address"), body.get("from_iso"), body.get("signals")
    ),
    "start_stream": lambda ctl, body: ctl.start_stream(
        body.get("address"),
        body.get("stream_types"),
        body.get("sample_interval_ms"),
        body.get("report_interval_ms"),
    ),
    "stop_stream": lambda ctl, body: ctl.stop_stream(body.get("address")),
    "forget": lambda ctl, body: ctl.forget(),
}


async def index(request):
    """The page, with the add-on's version stamped into the script it loads."""
    body = INDEX.read_text(encoding="utf-8")
    version = request.app["ctl"].version or "dev"
    return web.Response(
        text=body.replace("__AIRSUPPLY_VERSION__", version),
        content_type="text/html",
        headers=NO_STORE,
    )


async def state(request, status=200):
    ctl = request.app["ctl"]
    return web.json_response(api.page(await ctl.state()), status=status, headers=NO_STORE)


async def history(request):
    """Stored GetHistory and GetLoggedData nightly summary for a machine."""
    ctl = request.app["ctl"]
    address = (request.query.get("address") or ctl.selected or "").upper()
    return web.json_response(
        {
            "address": address or None,
            "history": ctl.history.get(address),
            "logged_data": ctl.logged_data.get(address),
        },
        headers=NO_STORE,
    )


async def stream(request):
    """Server-Sent Events stream of live StreamData samples for a machine."""
    ctl = request.app["ctl"]
    address, queue = ctl.subscribe_stream(request.query.get("address"))

    response = web.StreamResponse(
        status=200,
        headers={
            "Content-Type": "text/event-stream",
            "Cache-Control": "no-store",
            "Connection": "keep-alive",
            "X-Accel-Buffering": "no",
        },
    )
    await response.prepare(request)
    try:
        current = ctl.streams.get(address)
        if current and current.get("latest"):
            data = json.dumps(current["latest"], sort_keys=True)
            await response.write(f"event: sample\ndata: {data}\n\n".encode("utf-8"))

        while True:
            try:
                sample = await asyncio.wait_for(queue.get(), SSE_KEEPALIVE_SECONDS)
            except asyncio.TimeoutError:
                await response.write(b": keepalive\n\n")
                continue
            if sample is None:
                await response.write(b"event: stopped\ndata: {}\n\n")
                break
            payload = {k: v for k, v in sample.items() if k != "raw"}
            data = json.dumps(payload, sort_keys=True)
            await response.write(f"event: sample\ndata: {data}\n\n".encode("utf-8"))
    except (asyncio.CancelledError, ConnectionResetError):
        pass
    finally:
        ctl.unsubscribe_stream(address, queue)
    return response


async def act(request):
    ctl = request.app["ctl"]
    action = ACTIONS.get(request.match_info["action"])
    if action is None:
        raise web.HTTPNotFound()
    try:
        body = await request.json() if request.can_read_body else {}
    except ValueError:
        body = {}
    if not isinstance(body, dict):
        body = {}
    try:
        action(ctl, body)
    except Busy as err:
        ctl.error = str(err)
        return await state(request, 409)
    except (ValueError, RuntimeError) as err:
        ctl.error = str(err) or type(err).__name__
        return await state(request, 400)
    return await state(request)


@web.middleware
async def no_cache(request, handler):
    response = await handler(request)
    response.headers["Cache-Control"] = "no-store"
    return response


def make_app(controller):
    app = web.Application(middlewares=[no_cache])
    app["ctl"] = controller
    app.add_routes([
        web.get("/", index),
        web.get("/api/state", state),
        web.get("/api/history", history),
        web.get("/api/stream", stream),
        web.post("/api/{action}", act),
        web.static("/assets", ASSETS),
    ])
    return app


async def serve(app, port):
    runner = web.AppRunner(app, access_log=None)
    await runner.setup()
    site = web.TCPSite(runner, "0.0.0.0", port)
    await site.start()
    log.info("Page served on port %d.", port)
    return runner
