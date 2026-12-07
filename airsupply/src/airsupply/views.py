"""Server-rendered HTML views for htmx 4 (vendored 4.0.2).

Every URL emitted here is strictly relative (`assets/...`, `ui/...`, `api/...`)
so Home Assistant's per-session ingress proxy maps cleanly to `/`.

htmx 4's built-in `innerMorph` (Idiomorph) morphs `#page` on every 1s/4s poll
and action response, preserving focused inputs (`pin`, `reply`), open `<details>`
sections (`Activity`, machine switcher, other devices), and scroll positions.
"""

from html import escape
from urllib.parse import urlencode

from . import api

CSS = """
  /* Light first, then the dark half. Home Assistant's ingress renders this in
     an iframe that inherits nothing, so both halves are ours to state. */
  :root {
    --bg: #f1f4f5;
    --surface: #ffffff;
    --ink: #161c21;
    --muted: #5c686f;
    --rule: #d9e0e3;
    --rule-faint: #eceff1;
    --accent: #0d7f74;
    --warn: #8a6100;
    --bad: #ab2f26;
    --bad-bg: #fdeeec;
    --shadow: 0 1px 2px rgba(20, 32, 38, .06);
    --lift: 0 10px 28px rgba(20, 32, 38, .14);
    --pad: 16px;
  }
  @media (prefers-color-scheme: dark) {
    :root {
      --bg: #0e1317;
      --surface: #161d22;
      --ink: #e3e9ec;
      --muted: #94a2aa;
      --rule: #263139;
      --rule-faint: #1d252b;
      --accent: #3fb8a8;
      --warn: #d0a33f;
      --bad: #e27266;
      --bad-bg: #2c1a18;
      --shadow: none;
      --lift: 0 10px 28px rgba(0, 0, 0, .5);
    }
  }

  * { box-sizing: border-box; }
  body {
    margin: 0; background: var(--bg); color: var(--ink);
    font: 15px/1.45 system-ui, -apple-system, "Segoe UI", Roboto, sans-serif;
  }
  main { max-width: 580px; margin: 0 auto; padding: 22px 16px 56px; }
  p { margin: 0 0 10px; }
  .muted { color: var(--muted); }

  /* --- header & machine switcher ---------------------------------------- */

  .head { position: relative; margin-bottom: 18px; }
  .top { display: flex; align-items: baseline; justify-content: space-between; gap: 12px; }
  details.switcher { position: relative; margin: 0; }
  details.switcher > summary {
    list-style: none; display: flex; align-items: baseline; gap: 7px;
    padding: 2px 6px 2px 0; margin: 0 0 0 -2px; cursor: pointer;
    color: var(--ink); font-size: 27px; font-weight: 600; letter-spacing: -.015em;
  }
  details.switcher > summary::-webkit-details-marker { display: none; }
  details.switcher > summary:hover { color: var(--accent); }
  .caret { font-size: 13px; color: var(--muted); flex: none; }
  .whose { color: var(--muted); font-size: 13.5px; white-space: nowrap; flex: none; }

  .link { display: flex; align-items: center; gap: 7px; color: var(--muted);
          font-size: 13.5px; margin-top: 4px; }
  .dot { width: 7px; height: 7px; border-radius: 50%; background: var(--muted); flex: none; }
  .dot.live { background: var(--accent); }
  .dot.work { background: var(--warn); animation: pulse 1.4s ease-in-out infinite; }
  .dot.none { background: transparent; box-shadow: inset 0 0 0 1px var(--muted); }
  @keyframes pulse { 50% { opacity: .25; } }
  @media (prefers-reduced-motion: reduce) { .dot.work { animation: none; } }

  .menu {
    position: absolute; z-index: 21; top: calc(100% + 4px); left: -6px;
    min-width: 260px; max-width: min(360px, calc(100vw - 40px));
    display: flex; flex-direction: column; padding: 5px;
    background: var(--surface); border: 1px solid var(--rule); border-radius: 11px;
    box-shadow: var(--lift);
  }
  .menu-row, .menu-add {
    display: flex; align-items: center; gap: 9px; width: 100%;
    padding: 9px 10px; border: 0; border-radius: 7px; cursor: pointer;
    background: none; color: var(--ink); font: inherit; font-size: 14px; text-align: left;
  }
  .menu-row:hover, .menu-add:hover { background: var(--rule-faint); }
  .menu-row.on { background: color-mix(in srgb, var(--accent) 12%, transparent); }
  .menu-name { flex: 1; min-width: 0; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
  .menu-whose { color: var(--muted); font-size: 12.5px; flex: none; }
  .menu-add { color: var(--accent); border-top: 1px solid var(--rule-faint);
              border-radius: 0 0 7px 7px; margin-top: 3px; padding-left: 26px; }

  /* --- cards & figures -------------------------------------------------- */

  .card {
    background: var(--surface); border: 1px solid var(--rule); border-radius: 10px;
    padding: var(--pad); margin-bottom: 12px; box-shadow: var(--shadow);
  }
  .card > :last-child { margin-bottom: 0; }
  .card-title {
    display: flex; align-items: center; justify-content: space-between;
    font-size: 13.5px; font-weight: 600; color: var(--muted); margin-bottom: 10px;
  }

  .figures {
    display: grid; grid-template-columns: repeat(auto-fit, minmax(126px, 1fr));
    gap: 14px 20px; align-items: start;
  }
  .figure-label { color: var(--muted); font-size: 12.5px; line-height: 1.3; }
  .figure-value {
    font-size: 20px; font-weight: 600; letter-spacing: -.01em;
    font-variant-numeric: tabular-nums; margin-top: 3px;
  }

  /* --- tabs & rows ------------------------------------------------------ */

  .tabbed { padding: 0; }
  .tabs {
    display: flex; gap: 2px; padding: 4px 6px 0; overflow-x: auto;
    border-bottom: 1px solid var(--rule); scrollbar-width: none;
  }
  .tabs::-webkit-scrollbar { display: none; }
  .tab {
    flex: none; padding: 9px 11px 8px; margin-bottom: -1px;
    background: none; border: 0; border-bottom: 2px solid transparent;
    color: var(--muted); font: inherit; font-size: 13.5px; cursor: pointer; white-space: nowrap;
  }
  .tab:hover { color: var(--ink); }
  .tab.on { color: var(--ink); font-weight: 550; border-bottom-color: var(--accent); }
  .panel { padding: 4px var(--pad) var(--pad); max-height: min(420px, 55vh);
           overflow: auto; overscroll-behavior: contain; }

  dl.rows {
    display: grid; grid-template-columns: minmax(0, 1fr) minmax(0, auto);
    gap: 0 18px; margin: 0; align-items: baseline;
  }
  dl.rows dt, dl.rows dd {
    padding: 9px 0; margin: 0; border-bottom: 1px solid var(--rule-faint);
  }
  dl.rows dt { color: var(--muted); font-size: 13.5px; }
  dl.rows dd {
    text-align: right; font-size: 15px; font-weight: 550;
    font-variant-numeric: tabular-nums; overflow-wrap: anywhere;
  }
  dl.rows dt:nth-last-of-type(1), dl.rows dd:nth-last-of-type(1) { border-bottom: 0; }

  .assign {
    display: grid; grid-template-columns: minmax(0, 1fr) minmax(0, auto);
    gap: 0 18px; align-items: center; padding: 10px 0 6px;
  }
  .assign-label { color: var(--muted); font-size: 13.5px; }
  .failed { color: var(--bad); font-size: 13.5px; margin: 8px 0; }
  .subhead {
    font-size: 12px; font-weight: 600; text-transform: uppercase; letter-spacing: .04em;
    color: var(--muted); margin: 14px 0 4px;
  }

  /* --- controls --------------------------------------------------------- */

  .row-btns { display: flex; flex-wrap: wrap; gap: 8px; align-items: center; }
  .row-btns.actions { margin-bottom: 12px; }
  button, a.btn {
    font: inherit; font-size: 14px; padding: 7px 13px; border-radius: 7px; cursor: pointer;
    border: 1px solid var(--rule); background: var(--surface); color: var(--ink);
    text-decoration: none; display: inline-block;
  }
  button:hover:not(:disabled), a.btn:hover { border-color: var(--muted); }
  button.go { background: var(--accent); border-color: var(--accent); color: #fff; }
  @media (prefers-color-scheme: dark) { button.go { color: #08120f; } }
  button.plain { border-color: transparent; background: none; color: var(--muted); padding-inline: 6px; }
  button.danger { color: var(--bad); }
  button:disabled { opacity: .45; cursor: default; }
  :is(button, input, select, summary, a):focus-visible {
    outline: 2px solid var(--accent); outline-offset: 2px;
  }
  input, select.person {
    font: inherit; font-size: 14px; padding: 6px 9px; border-radius: 7px;
    border: 1px solid var(--rule); background: var(--bg); color: var(--ink);
  }
  input { width: 8em; letter-spacing: .12em; font-variant-numeric: tabular-nums; }
  select.person { max-width: 13em; }
  select.person:disabled { opacity: .5; }

  .note { color: var(--muted); font-size: 13.5px; margin: 0 0 12px; }
  .note.trouble { color: var(--warn); }
  .banner {
    background: var(--bad-bg); color: var(--bad); border: 1px solid var(--bad);
    border-radius: 8px; padding: 10px 12px; margin-bottom: 12px; font-size: 14px;
  }
  .ask { border-color: var(--warn); }
  .code { font-size: 26px; font-weight: 600; letter-spacing: .16em;
          font-variant-numeric: tabular-nums; }

  /* --- scan results ----------------------------------------------------- */

  table.found { width: 100%; border-collapse: collapse; font-size: 14px; margin-top: 10px; }
  table.found td { padding: 9px 0; border-bottom: 1px solid var(--rule-faint); vertical-align: middle; }
  table.found tr:last-child td { border-bottom: 0; }
  table.found td.sig { color: var(--muted); font-variant-numeric: tabular-nums;
                       white-space: nowrap; width: 7.5em; text-align: right; }
  table.found td.act { text-align: right; width: 4.5em; }
  .name { font-weight: 550; }
  .sub { color: var(--muted); font-size: 12px; font-variant-numeric: tabular-nums; }

  /* --- activity log ----------------------------------------------------- */

  details { margin-top: 14px; }
  summary { cursor: pointer; color: var(--muted); font-size: 13.5px; }
  pre.log {
    margin: 10px 0 0; padding: 10px 12px;
    max-height: min(340px, 45vh); overflow: auto; overscroll-behavior: contain;
    background: var(--surface); border: 1px solid var(--rule); border-radius: 8px;
    font: 12px/1.5 ui-monospace, SFMono-Regular, Menlo, Consolas, monospace;
    white-space: pre-wrap; overflow-wrap: anywhere;
  }
  .log .warning { color: var(--warn); }
  .log .error { color: var(--bad); }

  .foot { margin-top: 22px; color: var(--muted); font-size: 12px; }
  .foot a { color: inherit; }
  .foot a:hover { color: var(--ink); }
  .foot .sep { margin: 0 7px; opacity: .55; }
"""

# Tiny SSE hook for the Live Stream card: updates pressure/leak figures in
# real time when `api/stream` is open, without interfering with htmx morphs.
LIVE_SCRIPT = """
(function () {
  var es = null;
  var activeAddr = null;
  function syncStream() {
    var el = document.getElementById("live-stream-card");
    if (!el || el.dataset.active !== "true") {
      if (es) { es.close(); es = null; activeAddr = null; }
      return;
    }
    var addr = el.dataset.address || "";
    if (es && activeAddr === addr) return;
    if (es) es.close();
    activeAddr = addr;
    es = new EventSource("api/stream" + (addr ? "?address=" + encodeURIComponent(addr) : ""));
    es.addEventListener("sample", function (ev) {
      try {
        var s = JSON.parse(ev.data);
        var set = function (id, val, unit) {
          var node = document.getElementById(id);
          if (node && val !== undefined && val !== null) node.textContent = val + (unit ? " " + unit : "");
        };
        set("live-pressure", s.live_pressure, "cmH2O");
        set("live-mask-pressure", s.live_mask_pressure, "cmH2O");
        set("live-leak", s.live_leak, "L/min");
        set("live-ramp", s.remaining_ramp_time, "min");
      } catch (_) {}
    });
    es.addEventListener("stopped", function () {
      if (es) { es.close(); es = null; activeAddr = null; }
    });
  }
  document.addEventListener("DOMContentLoaded", syncStream);
  document.addEventListener("htmx:after:swap", syncStream);
  document.addEventListener("htmx:after:settle", syncStream);
})();
"""


def _e(value):
    return escape("" if value is None else str(value), quote=True)


def _qs(tab=None, adding=False):
    params = {}
    if tab:
        params["tab"] = tab
    if adding:
        params["adding"] = "1"
    return f"?{urlencode(params)}" if params else ""


def _action_url(action, tab=None, adding=False):
    return f"ui/action/{action}{_qs(tab=tab, adding=adding)}"


def _page_url(tab=None, adding=False):
    return f"ui/page{_qs(tab=tab, adding=adding)}"


def render_shell(
    page,
    history=None,
    logged_data=None,
    stream=None,
    clients=None,
    pair_code=None,
    version="dev",
    tab=None,
    adding=False,
):
    """Full HTML document shell loading vendored htmx 4.0.2."""
    body = render_body(
        page,
        history=history,
        logged_data=logged_data,
        stream=stream,
        clients=clients,
        pair_code=pair_code,
        tab=tab,
        adding=adding,
    )
    v = _e(version or "dev")
    return (
        "<!doctype html>\n"
        '<html lang="en">\n'
        "<head>\n"
        '<meta charset="utf-8">\n'
        '<meta name="viewport" content="width=device-width, initial-scale=1">\n'
        "<title>airsupply</title>\n"
        f"<style>{CSS}</style>\n"
        f'<script src="assets/htmx.min.js?v={v}"></script>\n'
        "</head>\n"
        "<body>\n"
        f'<main id="page">{body}</main>\n'
        f"<script>{LIVE_SCRIPT}</script>\n"
        "</body>\n"
        "</html>\n"
    )


def render_body(
    page,
    history=None,
    logged_data=None,
    stream=None,
    clients=None,
    pair_code=None,
    tab=None,
    adding=False,
):
    """Inner content of `#page`, morphed in place by htmx 4 (`innerMorph`)."""
    fast = bool(page.get("busy") or page.get("scanning") or page.get("question") or pair_code)
    interval = "every 1s" if fast else "every 4s"
    poll_url = _e(_page_url(tab=tab, adding=adding))

    parts = [
        f'<div id="poll-anchor" hx-get="{poll_url}" hx-trigger="{interval}" '
        f'hx-target="#page" hx-swap="innerMorph"></div>'
    ]
    parts.append(_render_header(page, tab=tab, adding=adding))
    parts.append(_render_banners(page))
    if page.get("question"):
        parts.append(_render_question(page["question"], tab=tab, adding=adding))
    if not adding and page.get("summary"):
        parts.append(_render_summary(page["summary"]))
    parts.append(_render_stage(page, stream=stream, tab=tab, adding=adding))
    if not adding and stream and (stream.get("active") or stream.get("latest")):
        parts.append(_render_live_stream(page.get("machine"), stream))
    if not adding and page.get("machine"):
        parts.append(
            _render_tabs(
                page,
                history=history,
                logged_data=logged_data,
                tab=tab,
            )
        )
    parts.append(_render_phone_bridge(clients or [], pair_code, tab=tab))
    parts.append(_render_log(page.get("log") or []))
    parts.append(_render_footer(page.get("version") or "dev"))
    return "".join(parts)


def _dot_class(machine, busy):
    if busy:
        return "dot work"
    if machine and (machine.get("connected") or machine.get("phone_uploaded_at")):
        return "dot live"
    if machine and machine.get("paired"):
        return "dot"
    return "dot none"


def _status_text(page):
    machine = page.get("machine")
    if page.get("busy"):
        return f"Working: {page['busy']}..."
    if page.get("scanning"):
        return "Scanning for Bluetooth devices..."
    if not machine:
        return "No machine selected"
    if page.get("stage") == "phone_bridged":
        return "Synced via Phone Bridge"
    if machine.get("connected"):
        return "Connected"
    if machine.get("released"):
        return "Disconnected (released for phone app)"
    if machine.get("paired"):
        return "Paired, not connected"
    if machine.get("bonded"):
        return "Bonded, enter PIN to finish pairing"
    return "Not paired"


def _render_header(page, tab=None, adding=False):
    machine = page.get("machine")
    machines = page.get("machines") or []
    title = (machine.get("name") or machine.get("address")) if machine else "airsupply"
    person = (machine.get("person") or {}).get("name") if machine else None

    rows = []
    for m in machines:
        addr = m["address"]
        is_on = bool(machine and machine["address"] == addr)
        label = m.get("name") or addr
        whose = (m.get("person") or {}).get("name") or ""
        dot = "dot live" if m.get("connected") else ("dot" if m.get("paired") else "dot none")
        cls = "menu-row on" if is_on else "menu-row"
        rows.append(
            f'<button type="button" class="{cls}" '
            f'hx-post="{_e(_action_url("select", tab=tab))}" '
            f'hx-vals=\'{{"address":"{_e(addr)}"}}\' '
            f'hx-target="#page" hx-swap="innerMorph">'
            f'<span class="{dot}"></span>'
            f'<span class="menu-name">{_e(label)}</span>'
            f'<span class="menu-whose">{_e(whose)}</span>'
            f"</button>"
        )

    rows.append(
        f'<button type="button" class="menu-add" '
        f'hx-get="{_e(_page_url(tab=tab, adding=True))}" '
        f'hx-target="#page" hx-swap="innerMorph">+ Add a machine</button>'
    )

    whose_html = f'<span class="whose">{_e(person)}</span>' if person else ""
    return (
        '<header class="head">'
        '<div class="top">'
        '<details id="machine-switcher" class="switcher">'
        f'<summary>{_e(title)}<span class="caret">&#9662;</span></summary>'
        f'<div class="menu">{"".join(rows)}</div>'
        "</details>"
        f"{whose_html}"
        "</div>"
        f'<div class="link"><span class="{_dot_class(machine, page.get("busy"))}"></span>'
        f'<span>{_e(_status_text(page))}</span></div>'
        "</header>"
    )


def _render_banners(page):
    out = []
    if page.get("problem"):
        out.append(f'<div class="banner" role="alert">{_e(page["problem"])}</div>')
    pub = page.get("publishing") or {}
    if pub.get("configured") and pub.get("problem"):
        out.append(f'<p class="note trouble">MQTT: {_e(pub["problem"])}</p>')
    elif not pub.get("configured"):
        out.append('<p class="note">MQTT is not configured; readings stay on this page.</p>')
    if page.get("people_problem"):
        out.append(f'<p class="note trouble">Home Assistant people: {_e(page["people_problem"])}</p>')
    return "".join(out)


def _render_question(q, tab=None, adding=False):
    kind = q.get("kind") or ""
    code = q.get("code")
    url = _e(_action_url("answer", tab=tab, adding=adding))
    if kind in ("confirm", "authorize"):
        code_html = f'<p class="code">{_e(code)}</p>' if code else ""
        return (
            '<section class="card ask">'
            "<p><strong>Bluetooth pairing confirmation</strong></p>"
            f"{code_html}"
            '<div class="row-btns">'
            f'<button type="button" class="go" hx-post="{url}" hx-vals=\'{{"accept":"1"}}\' '
            'hx-target="#page" hx-swap="innerMorph">Confirm</button>'
            f'<button type="button" class="danger" hx-post="{url}" hx-vals=\'{{"accept":"0"}}\' '
            'hx-target="#page" hx-swap="innerMorph">Reject</button>'
            "</div></section>"
        )
    return (
        '<section class="card ask">'
        f"<p><strong>Bluetooth requested a {_e(kind or 'code')}</strong></p>"
        f'<form class="row-btns" hx-post="{url}" hx-target="#page" hx-swap="innerMorph">'
        '<input id="agent-reply" name="value" autocomplete="off" required>'
        '<input type="hidden" name="accept" value="1">'
        '<button type="submit" class="go">Submit</button>'
        "</form></section>"
    )


def _render_summary(rows):
    items = "".join(
        f'<div><div class="figure-label">{_e(r["label"])}</div>'
        f'<div class="figure-value">{_e(r["value"])}</div></div>'
        for r in rows
    )
    return f'<section class="card"><div class="figures">{items}</div></section>'


def _render_stage(page, stream=None, tab=None, adding=False):
    stage = page.get("stage")
    busy = bool(page.get("busy"))
    disabled = " disabled" if busy else ""

    if stage == "no-adapter":
        return (
            '<section class="card">'
            "<p>No Bluetooth adapter was found on this host.</p>"
            "</section>"
        )

    if not adding and stage == "phone_bridged":
        machine = page.get("machine") or {}
        uploaded_at = machine.get("phone_uploaded_at") or machine.get("last_read")
        when = api.instant(uploaded_at) if isinstance(uploaded_at, str) else None
        when_text = when or uploaded_at or "recently"
        return (
            '<section class="card">'
            '<div class="card-title"><span>Synced via Phone Bridge</span></div>'
            f'<p class="note">Last upload: {_e(when_text)}</p>'
            "</section>"
        )

    if adding or stage == "choose":
        scanning = bool(page.get("scanning"))
        scan_disabled = " disabled" if (busy or scanning) else ""
        found = page.get("found") or []
        candidates = [d for d in found if d.get("candidate")]
        others = [d for d in found if not d.get("candidate")]

        def _table(devs):
            if not devs:
                return ""
            trs = []
            for d in devs:
                sig = f'{d["signal"]} dBm' if d.get("signal") is not None else "—"
                sub = d["address"] + (" · bonded" if d.get("bonded") else "")
                trs.append(
                    "<tr>"
                    f'<td><div class="name">{_e(d.get("name") or d["address"])}</div>'
                    f'<div class="sub">{_e(sub)}</div></td>'
                    f'<td class="sig">{_e(sig)}</td>'
                    '<td class="act">'
                    f'<button type="button" hx-post="{_e(_action_url("select", tab=tab))}" '
                    f'hx-vals=\'{{"address":"{_e(d["address"])}"}}\' '
                    'hx-target="#page" hx-swap="innerMorph">Use</button>'
                    "</td></tr>"
                )
            return f'<table class="found">{"".join(trs)}</table>'

        cancel_btn = ""
        if adding and page.get("machine"):
            cancel_btn = (
                f'<button type="button" class="plain" '
                f'hx-get="{_e(_page_url(tab=tab, adding=False))}" '
                'hx-target="#page" hx-swap="innerMorph">Cancel</button>'
            )

        others_html = ""
        if others:
            others_html = (
                '<details id="other-bt-devices">'
                f"<summary>Other Bluetooth devices ({len(others)})</summary>"
                f"{_table(others)}"
                "</details>"
            )

        empty_note = (
            '<p class="note">Put the AirMini into pairing mode, then scan.</p>'
            if not candidates
            else ""
        )
        return (
            '<section class="card">'
            f"{empty_note}"
            '<div class="row-btns">'
            f'<button type="button" class="go"{scan_disabled} '
            f'hx-post="{_e(_action_url("scan", tab=tab, adding=adding))}" '
            'hx-target="#page" hx-swap="innerMorph">'
            f'{"Scanning..." if scanning else "Look for machines"}</button>'
            f"{cancel_btn}"
            "</div>"
            f"{_table(candidates)}"
            f"{others_html}"
            "</section>"
        )

    if stage == "pairing":
        return (
            '<section class="card">'
            '<p class="note">Put the AirMini in Bluetooth pairing mode (blue light flashing), then pair.</p>'
            '<div class="row-btns">'
            f'<button type="button" class="go"{disabled} '
            f'hx-post="{_e(_action_url("bond", tab=tab))}" '
            'hx-target="#page" hx-swap="innerMorph">Pair over Bluetooth</button>'
            "</div></section>"
        )

    if stage == "pin":
        return (
            '<section class="card">'
            '<p class="note">Enter the 4-digit PIN printed on the back of the AirMini to complete SRP-6a pairing.</p>'
            f'<form class="row-btns" hx-post="{_e(_action_url("pair", tab=tab))}" '
            'hx-target="#page" hx-swap="innerMorph">'
            '<input id="pair-pin" name="pin" inputmode="numeric" placeholder="PIN" autocomplete="off" required>'
            f'<button type="submit" class="go"{disabled}>Pair</button>'
            "</form></section>"
        )

    # stage == "ready"
    machine = page.get("machine") or {}
    connected = bool(machine.get("connected"))
    streaming = bool(stream and stream.get("active"))

    conn_btn = (
        f'<button type="button"{disabled} '
        f'hx-post="{_e(_action_url("disconnect", tab=tab))}" '
        'hx-target="#page" hx-swap="innerMorph">Disconnect</button>'
        if connected
        else f'<button type="button"{disabled} '
        f'hx-post="{_e(_action_url("connect", tab=tab))}" '
        'hx-target="#page" hx-swap="innerMorph">Connect</button>'
    )
    stream_btn = (
        f'<button type="button" class="danger"{disabled} '
        f'hx-post="{_e(_action_url("stop_stream", tab=tab))}" '
        'hx-target="#page" hx-swap="innerMorph">Stop live stream</button>'
        if streaming
        else f'<button type="button"{disabled} '
        f'hx-post="{_e(_action_url("start_stream", tab=tab))}" '
        'hx-target="#page" hx-swap="innerMorph">Live stream</button>'
    )

    return (
        '<div class="row-btns actions">'
        f'<button type="button" class="go"{disabled} '
        f'hx-post="{_e(_action_url("read", tab=tab))}" '
        'hx-target="#page" hx-swap="innerMorph">Read now</button>'
        f'<button type="button"{disabled} '
        f'hx-post="{_e(_action_url("history", tab="History"))}" '
        'hx-target="#page" hx-swap="innerMorph">Sync history</button>'
        f"{stream_btn}"
        f"{conn_btn}"
        "</div>"
    )


def _render_live_stream(machine, stream):
    addr = (machine or {}).get("address") or ""
    active = bool(stream.get("active"))
    latest = stream.get("latest") or {}
    count = stream.get("count") or 0

    def _fmt(key, unit):
        v = latest.get(key)
        return f"{v} {unit}" if v is not None else "—"

    status = f"Live ({count} samples)" if active else f"Stopped ({count} samples)"
    return (
        f'<section id="live-stream-card" class="card" '
        f'data-active="{"true" if active else "false"}" data-address="{_e(addr)}">'
        f'<div class="card-title"><span>Live stream</span><span>{_e(status)}</span></div>'
        '<div class="figures">'
        f'<div><div class="figure-label">Inspiratory pressure</div>'
        f'<div id="live-pressure" class="figure-value">{_e(_fmt("live_pressure", "cmH2O"))}</div></div>'
        f'<div><div class="figure-label">Mask pressure</div>'
        f'<div id="live-mask-pressure" class="figure-value">{_e(_fmt("live_mask_pressure", "cmH2O"))}</div></div>'
        f'<div><div class="figure-label">Leak</div>'
        f'<div id="live-leak" class="figure-value">{_e(_fmt("live_leak", "L/min"))}</div></div>'
        f'<div><div class="figure-label">Remaining ramp</div>'
        f'<div id="live-ramp" class="figure-value">{_e(_fmt("remaining_ramp_time", "min"))}</div></div>'
        "</div></section>"
    )


def _render_tabs(page, history=None, logged_data=None, tab=None):
    reading = page.get("reading") or {}
    sections = reading.get("sections") or []
    tab_names = [s["title"] for s in sections] + ["History", "Device"]
    active_tab = tab if tab in tab_names else tab_names[0]

    buttons = []
    for name in tab_names:
        cls = "tab on" if name == active_tab else "tab"
        buttons.append(
            f'<button type="button" class="{cls}" '
            f'hx-get="{_e(_page_url(tab=name))}" '
            'hx-target="#page" hx-swap="innerMorph">'
            f"{_e(name)}</button>"
        )

    if active_tab == "History":
        addr = (page.get("machine") or {}).get("address")
        panel = _render_history_panel(history, logged_data, address=addr)
    elif active_tab == "Device":
        panel = _render_device_panel(page)
    else:
        sec = next((s for s in sections if s["title"] == active_tab), None)
        panel = _render_section_panel(sec)

    return (
        '<section class="card tabbed">'
        f'<div class="tabs" role="tablist">{"".join(buttons)}</div>'
        f'<div class="panel">{panel}</div>'
        "</section>"
    )


def _render_section_panel(sec):
    if not sec:
        return '<p class="note">No reading yet.</p>'
    if not sec.get("ok"):
        return f'<p class="failed">{_e(sec.get("problem") or "Read failed")}</p>'
    return _render_rows(sec.get("fields") or [])


def _render_rows(fields):
    if not fields:
        return '<p class="note">No data.</p>'
    items = "".join(f"<dt>{_e(f['label'])}</dt><dd>{_e(f['value'])}</dd>" for f in fields)
    return f'<dl class="rows">{items}</dl>'


def _export_url(fmt, address=None):
    params = {"format": fmt}
    if address:
        params["address"] = address
    return f"api/export?{urlencode(params)}"


def _render_history_panel(history, logged_data, address=None):
    if not history and not logged_data:
        return '<p class="note">No nightly history synced yet. Click <strong>Sync history</strong> above.</p>'

    parts = []
    if logged_data:
        summary = logged_data.get("summary") or {}
        synced_at = logged_data.get("at_iso") or logged_data.get("at") or "—"
        from_iso = logged_data.get("from_iso")
        rows = [
            {"label": "Synced at", "value": synced_at},
        ]
        if from_iso:
            rows.append({"label": "From", "value": from_iso})
        rows.extend([
            {"label": "Chunks received", "value": summary.get("chunk_count", 0)},
            {"label": "Samples", "value": summary.get("sample_count", 0)},
            {"label": "25 Hz waveforms", "value": "yes" if summary.get("has_25hz") else "no"},
            {"label": "Respiratory events", "value": summary.get("respiratory_events", 0)},
        ])
        for ev_name, count in sorted((summary.get("event_counts") or {}).items()):
            rows.append({"label": api.humanise(ev_name), "value": count})
        if "leak_average" in summary:
            rows.append({"label": "Average leak", "value": f'{summary["leak_average"]} L/min'})
        if "leak_max" in summary:
            rows.append({"label": "Peak leak", "value": f'{summary["leak_max"]} L/min'})
        if "pressure_average" in summary:
            rows.append({"label": "Average pressure", "value": f'{summary["pressure_average"]} cmH2O'})
        if "pressure_max" in summary:
            rows.append({"label": "Peak pressure", "value": f'{summary["pressure_max"]} cmH2O'})
        parts.append('<div class="subhead">Nightly logged data</div>')
        parts.append(_render_rows(rows))

    parts.append('<div class="subhead">Export</div>')
    parts.append(
        '<div class="row-btns" style="margin-top:8px">'
        f'<a class="btn" href="{_e(_export_url("edf", address))}" download>Export EDF+ (OSCAR)</a>'
        f'<a class="btn" href="{_e(_export_url("csv", address))}" download>Export CSV</a>'
        f'<a class="btn" href="{_e(_export_url("json", address))}" download>Export JSON</a>'
        "</div>"
    )

    if history:
        parts.append('<div class="subhead">Settings history</div>')
        if history.get("ok"):
            parts.append(_render_rows(api.fields(history.get("value"))))
        else:
            parts.append(f'<p class="failed">{_e(history.get("error") or "GetHistory failed")}</p>')

    return "".join(parts)


def _render_device_panel(page):
    machine = page.get("machine") or {}
    people = page.get("people") or []
    current_pid = machine.get("person_id") or ""
    addr = machine.get("address") or ""

    options = [f'<option value=""{" selected" if not current_pid else ""}>Unassigned</option>']
    for p in people:
        sel = " selected" if p["id"] == current_pid else ""
        options.append(f'<option value="{_e(p["id"])}"{sel}>{_e(p["name"])}</option>')

    rows = [
        {"label": "Bluetooth address", "value": addr},
        {"label": "Paired", "value": "yes" if machine.get("paired") else "no"},
        {"label": "Last read", "value": machine.get("last_read") or "never"},
    ]

    assign_html = (
        '<div class="assign">'
        '<label class="assign-label" for="person-select">Owner in Home Assistant</label>'
        f'<select id="person-select" class="person" name="person_id" '
        f'hx-post="{_e(_action_url("assign", tab="Device"))}" '
        f'hx-vals=\'{{"address":"{_e(addr)}"}}\' '
        'hx-trigger="change" hx-target="#page" hx-swap="innerMorph">'
        f'{"".join(options)}'
        "</select></div>"
    )

    forget_html = (
        '<div class="row-btns" style="margin-top:14px">'
        f'<button type="button" class="danger" '
        f'hx-post="{_e(_action_url("forget"))}" '
        'hx-confirm="Forget this machine and remove its Home Assistant entities?" '
        'hx-target="#page" hx-swap="innerMorph">Forget this machine</button>'
        "</div>"
    )

    return _render_rows(rows) + assign_html + forget_html


def _render_phone_bridge(clients, pair_code, tab=None):
    code_html = ""
    if pair_code:
        code = pair_code["code"]
        rem = pair_code["expires_in"]
        code_html = (
            '<div style="margin:10px 0">'
            f'<div class="code">{_e(code)}</div>'
            f'<p class="note">Enter this code in the AirSupply mobile app within {_e(rem)}s.</p>'
            "</div>"
        )

    client_rows = ""
    if clients:
        trs = []
        for c in clients:
            seen = c.get("last_seen") or "never uploaded"
            trs.append(
                "<tr>"
                f'<td><div class="name">{_e(c["name"])}</div>'
                f'<div class="sub">Last upload: {_e(seen)}</div></td>'
                '<td class="act">'
                f'<button type="button" class="danger" '
                f'hx-post="{_e(_action_url("revoke_client", tab=tab))}" '
                f'hx-vals=\'{{"client_id":"{_e(c["id"])}"}}\' '
                'hx-confirm="Revoke this phone\'s upload token?" '
                'hx-target="#page" hx-swap="innerMorph">Revoke</button>'
                "</td></tr>"
            )
        client_rows = f'<table class="found">{"".join(trs)}</table>'

    count_label = f" ({len(clients)} paired)" if clients else ""
    return (
        '<details id="phone-bridge">'
        f"<summary>Phone bridge{_e(count_label)}</summary>"
        '<section class="card" style="margin-top:10px">'
        '<p class="note">Pair the AirSupply mobile app to upload therapy data directly to this add-on over your network.</p>'
        f"{code_html}"
        '<div class="row-btns">'
        f'<button type="button" class="go" '
        f'hx-post="{_e(_action_url("pair_code", tab=tab))}" '
        'hx-target="#page" hx-swap="innerMorph">Generate pairing code</button>'
        "</div>"
        f"{client_rows}"
        "</section></details>"
    )


def _render_log(lines):
    # Show newest first.
    rendered = []
    for entry in reversed(lines):
        lvl = _e(entry.get("level") or "info")
        rendered.append(
            f'<span class="{lvl}">{_e(entry.get("at"))}  {_e(entry.get("text"))}</span>'
        )
    body = "\n".join(rendered) if rendered else "No activity yet."
    return (
        '<details id="activity-log">'
        f"<summary>Activity ({len(lines)})</summary>"
        f'<pre class="log">{body}</pre>'
        "</details>"
    )


def _render_footer(version):
    return (
        '<footer class="foot">'
        f'airsupply {_e(version)}'
        '<span class="sep">&middot;</span>'
        '<a href="api/state" target="_blank" rel="noopener">JSON state</a>'
        '<span class="sep">&middot;</span>'
        '<a href="api/history" target="_blank" rel="noopener">History JSON</a>'
        "</footer>"
    )
