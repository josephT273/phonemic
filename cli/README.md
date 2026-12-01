# PhoneMic Desktop (`phonemic`)

Cross-platform command-line virtual microphone receiver written in Rust for **PhoneMic Android (`com.t273.mic`)**.

## Features

- **No Mandatory GUI**: Runs headlessly as a background service (`systemd --user`, Windows Service, `launchd`) with a complete CLI (`phonemic`) supporting human-readable and `--json` output.
- **Shared Versioned Protocol (`PHM1` v1.0)**: OS-independent framing, discovery, authenticated pairing, session/audio negotiation, Opus packet framing, heartbeats, mute sync, and graceful disconnects.
- **Security**: Ed25519 identity keys, ephemeral X25519 Diffie-Hellman, HKDF-SHA256 directional keys, ChaCha20-Poly1305 AEAD encryption, and 128-packet sliding-window replay protection.
- **Audio Engine**: Pure-Rust RFC 6716 Opus decoding (`opus1`) with PLC & in-band FEC, jitter buffering, sample-rate/channel conversion, volume ramping, mute, clipping detection, and dBFS metering.
- **Transports**: Priority order `USB (RNDIS/CDC-NCM or adb reverse) -> Wi-Fi (TCP/UDP)`, with manual selection and automatic fallback. Bluetooth RFCOMM SPP is currently unsupported (desktop SPP listener not implemented; HFP/A2DP cannot expose a virtual mic).

## Build & Test

```bash
cd cli
cargo test --workspace
cargo build --release --package phonemic-cli
```

## Platform Support Status

| Platform | Virtual Microphone Mechanism | Status |
|---|---|---|
| Linux (Arch primary) | PipeWire / PipeWire-Pulse (`module-pipe-source`) + WirePlumber | Implemented and live-verified end-to-end on Arch Linux PipeWire (`phonemic_virtual_mic`) over Wi-Fi and USB (`adb reverse`) |
| Windows 10 / 11 | WaveRT/KS Virtual Audio Driver (`PhoneMicVirtualAudio.inf`) + SCM Service | Driver INF, shared-memory ring contract, and service scripts provided; requires WDK driver signing & Windows testing |
| macOS | CoreAudio `AudioServerPlugIn` (`/Library/Audio/Plug-Ins/HAL/PhoneMic.driver`) + `launchd` | HAL C plugin skeleton, POSIX SHM contract, and installer provided; requires Xcode build, notarization, & macOS testing |
