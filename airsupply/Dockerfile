# The image behind the Home Assistant add-on. The add-on itself -- options,
# AppArmor profile, the run script that turns options into environment -- is
# packaged in ananthb/hass-addons and layers on top of this; see release.yml
# for how it gets to ghcr.io/ananthb/airsupply.
#
# Built with repo root as context (`docker build -f airsupply/Dockerfile .`).
# Built on the Home Assistant base image rather than plain Alpine so that the
# add-on wrapper inherits s6-overlay and bashio from here, and so that the
# musl libairsupply.so built below matches the Python that loads it.
ARG BUILD_FROM=ghcr.io/home-assistant/amd64-base:3.21

# ---------------------------------------------------------------------------
# Stage 1: build libairsupply.so (pure-Rust protocol library + C ABI cdylib).
# ---------------------------------------------------------------------------
FROM rust:1-alpine AS libairsupply

RUN apk add --no-cache musl-dev

WORKDIR /src
COPY Cargo.toml Cargo.lock ./
COPY crates/ ./crates/

RUN RUSTFLAGS="-C target-feature=-crt-static" cargo test --all-features --locked \
    && RUSTFLAGS="-C target-feature=-crt-static" cargo build -p airsupply-ffi --release --locked \
    && install -D /src/target/release/libairsupply.so /out/usr/lib/libairsupply.so

# ---------------------------------------------------------------------------
# Stage 2: the page.
#
# Elm, compiled here rather than committed, so `web/src` is the only source of
# truth and a page that does not compile fails the build instead of shipping.
# On Debian rather than the Alpine base because the elm binary the npm package
# fetches is linked against glibc; only its output crosses into the image, so
# nothing of this stage ships.
# ---------------------------------------------------------------------------
FROM node:22-bookworm-slim AS web

RUN apt-get update \
    && apt-get install -y --no-install-recommends ca-certificates \
    && rm -rf /var/lib/apt/lists/*

WORKDIR /web

COPY airsupply/web/package.json airsupply/web/package-lock.json ./
RUN npm ci --no-audit --no-fund
COPY airsupply/web/elm.json ./
COPY airsupply/web/index.html ./
COPY airsupply/web/src/ ./src/
RUN npm run build

# ---------------------------------------------------------------------------
# Stage 3: the runtime.
# ---------------------------------------------------------------------------
FROM ${BUILD_FROM}

# bluez is not strictly required -- everything goes through BlueZ's D-Bus API on
# the host, not through binaries in here -- but bluetoothctl and sdptool are
# worth having for hand debugging inside the container.
RUN apk add --no-cache \
    bluez \
    dbus-libs \
    libgcc \
    python3 \
    py3-pip

COPY --from=libairsupply /out/usr/lib/libairsupply.so /usr/lib/libairsupply.so

COPY airsupply/requirements.txt /tmp/
RUN pip3 install --no-cache-dir --break-system-packages -r /tmp/requirements.txt \
    && rm /tmp/requirements.txt

COPY airsupply/src/ /usr/src/
COPY airsupply/tests/ /tmp/tests/
COPY --from=web /web/dist/ /usr/src/airsupply/static/

ENV PYTHONPATH="/usr/src" \
    PYTHONUNBUFFERED="1"

# Fail the build, not the first start: the .so has to load, the Python side has
# to import, the page has to have been compiled, and the unit + FFI tests must
# pass.
RUN python3 -m compileall -q /usr/src \
    && python3 -c 'import ctypes; ctypes.CDLL("/usr/lib/libairsupply.so").airsupply_strerror' \
    && python3 -c 'import dbus_next, aiohttp, aiomqtt, airsupply.airmini, airsupply.bluez, airsupply.api, airsupply.entities, airsupply.hass, airsupply.mqtt, airsupply.web' \
    && test -s /usr/src/airsupply/static/index.html \
    && test -s /usr/src/airsupply/static/assets/elm.js \
    && python3 -m unittest discover -s /tmp/tests -q \
    && rm -rf /tmp/tests

ARG BUILD_VERSION=dev
ENV AIRSUPPLY_VERSION="${BUILD_VERSION}"

LABEL \
    org.opencontainers.image.title="airsupply" \
    org.opencontainers.image.description="Local control and data export for a ResMed AirMini CPAP over Bluetooth Classic" \
    org.opencontainers.image.source="https://github.com/ananthb/airsupply" \
    org.opencontainers.image.licenses="GPL-3.0-only" \
    org.opencontainers.image.version="${BUILD_VERSION}"

EXPOSE 8099
CMD ["python3", "-m", "airsupply"]
