# PhoneMic Desktop (`phonemic`)

Cross-platform command-line virtual microphone receiver written in Rust for **PhoneMic Android (`com.t273.mic`)**, plus an optional native desktop GUI (`phonemic-gui`).

## Features

- **Headless-first**: Runs as a background service (`systemd --user`, Windows Service, `launchd`) with a complete CLI (`phonemic`) that supports human-readable and `--json` output.
- **Optional GUI**: `phonemic-gui` is an egui/eframe management app for the same receiver. It is a separate process; the CLI and daemon keep working without it.
- **Shared Versioned Protocol (`PHM1` v1.0)**: OS-independent framing, discovery, authenticated pairing, session/audio negotiation, Opus packet framing, heartbeats, mute sync, and graceful disconnects.
- **Security**: Ed25519 identity keys, ephemeral X25519 Diffie-Hellman, HKDF-SHA256 directional keys, ChaCha20-Poly1305 AEAD encryption, and 128-packet sliding-window replay protection.
- **Audio Engine**: Pure-Rust RFC 6716 Opus decoding (`opus1`) with PLC & in-band FEC, jitter buffering, sample-rate/channel conversion, volume ramping, mute, clipping detection, and dBFS metering.
- **Transports**: Priority order `USB (RNDIS/CDC-NCM or adb reverse) -> Wi-Fi (TCP/UDP)`, with manual selection and automatic fallback. Bluetooth RFCOMM SPP is currently unsupported (desktop SPP listener not implemented; HFP/A2DP cannot expose a virtual mic).

## Build & Test

```bash
cd cli
cargo test --workspace
cargo build --release --package phonemic-cli
cargo build --release --package phonemic-gui
```

Binaries land in `cli/target/release/`: `phonemic` and `phonemic-gui`. Keep both in the same directory so the GUI can start and stop the receiver.

Static checks used in this repository:

```bash
cargo fmt --all --check
cargo check --workspace
cargo check -p phonemic-gui
```

## Desktop GUI (`phonemic-gui`)

A native egui/eframe desktop app with a dark-first theme (light theme available). It manages the running receiver; it never runs a second audio engine.

```bash
phonemic-gui                          # default profile
phonemic-gui --config-dir ./profile   # isolated profile, same flag as the CLI
```

Screens:

| Screen | Contents |
| --- | --- |
| Overview | Receiver state, start/stop/restart, uptime, connected device and transport, virtual microphone state, live level meter, peak/RMS, jitter, packet and quality indicators, quick actions. |
| Audio | Virtual device name, sample rate, channels, frame duration, target/maximum jitter, output volume, mute, default-input toggles, live monitor, save/discard/restore. |
| Devices | Trusted Android devices with ID, fingerprint, pairing and last-seen data. Remove after confirmation. No keys or secrets are shown. |
| Connection | Preferred transport, priority order, automatic fallback, ADB USB fallback, Bluetooth toggle, listen host/port, discovery port, real platform availability, known limitations. |
| Settings | Receiver display name, auto-connect, log level, theme, configuration paths, save/apply/reset with confirmation. |
| Diagnostics | Daemon state, audio engine counters, platform probe, logs, clear logs, copy report, export JSON report. |

How it works:

- **IPC client** (`services/daemon_client.rs`): a background Tokio runtime polls `Status` every 2 s and sends commands through the loopback control socket. Start, stop and restart run the `phonemic` CLI next to the GUI.
- **Config service** (`services/config_service.rs`): validates the draft, then saves on a worker thread through `phonemic-config`. Live values (mute, volume) also go to the daemon over IPC.
- **Device service**: reads the trust store and removes devices. Diagnostics collection and report export also run on worker threads.
- **UI**: `theme.rs` holds design tokens, `components/` holds reusable widgets, `screens/` holds one module per page. Nothing in `screens/` touches files or sockets directly.

Main dependencies added for the GUI: `eframe` 0.31 (with `egui` 0.31, default fonts, glow renderer, X11 + Wayland), plus workspace crates `phonemic-config`, `phonemic-core`, `phonemic-audio`, `phonemic-diagnostics`, `phonemic-protocol`, `phonemic-security`, `phonemic-transport`, `chrono`, `serde`, `serde_json`, `toml`, `tokio`, `thiserror`, `uuid`.

Linux build needs `libxkbcommon` and OpenGL drivers at runtime. Windows and macOS use the same eframe backends.

## Daemon control IPC

The daemon binds a loopback-only TCP control socket on an ephemeral port and records it in `runtime_state.json`.

- Every request is `{"token": "...", "command": {...}}`. The random token is regenerated on each daemon start and written to `control.token` with owner-only permissions (0600 on Unix).
- A receiver started by an older build has no token file. The client then sends the legacy bare command (no token), so the GUI can still show its status and stop it.
- Requests are capped at 8 KiB; connect, write and read each have a 3 s timeout.
- Replies are structured: `{ok, code, message, state}`. `code` is one of `ok`, `invalid_request`, `unauthorized`, `invalid_argument`.
- Volume must be a finite number in `0.0..=2.0`; invalid values are rejected with `invalid_argument`.
- The token file is removed on clean shutdown. The CLI and GUI read it through the same helper in `phonemic-core`.
- Sensitive material (identity keys, trust store, session keys) is never sent over the control socket.

## Configuration

`config.toml` is validated by `phonemic-config` before any write: receiver name (1-64 chars), IP listen host, ports (1-65535, discovery port differs from listen port), unique, non-empty transport order, virtual device name (1-64 chars), supported sample rates (16/24/32/44.1/48 kHz), channels 1-2, frame duration 10/20/40/60 ms, target jitter 10-120 ms, maximum jitter target-500 ms, volume 0-2, and log level trace/debug/info/warn/error.

Writes are atomic (temp file + rename) and serialized with a lock file; `PhoneMicConfig::update` re-reads the file inside the lock before applying a change.

Settings that apply live: mute, volume. Settings that need a receiver restart: receiver name, listen address, discovery port, virtual device name, sample rate, channels, frame duration, jitter buffer.

## Platform Support Status

| Platform | Virtual Microphone Mechanism | Status |
|---|---|---|
| Linux (Arch primary) | PipeWire / PipeWire-Pulse (`module-pipe-source`) + WirePlumber | Implemented and live-verified end-to-end on Arch Linux PipeWire (`phonemic_virtual_mic`) over Wi-Fi and USB (`adb reverse`) |
| Windows 10 / 11 | WaveRT/KS Virtual Audio Driver (`PhoneMicVirtualAudio.inf`) + SCM Service | Driver INF, shared-memory ring contract, and service scripts provided; requires WDK driver signing & Windows testing |
| macOS | CoreAudio `AudioServerPlugIn` (`/Library/Audio/Plug-Ins/HAL/PhoneMic.driver`) + `launchd` | HAL C plugin skeleton, POSIX SHM contract, and installer provided; requires Xcode build, notarization, & macOS testing |
