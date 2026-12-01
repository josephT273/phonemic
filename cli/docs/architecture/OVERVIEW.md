# PhoneMic Desktop Architecture

## Design Boundaries

PhoneMic Desktop is organized into strictly decoupled Rust crates so that protocol framing, transport mechanics, audio decoding/DSP, and operating-system virtual microphone exposure never leak into one another:

1. **`phonemic-protocol`**: OS-independent binary envelope (`PHM1`), versioned control messages, and compact audio packet framing shared with PhoneMic Android (`com.t273.mic`).
2. **`phonemic-security`**: Ed25519 long-term identities, X25519 ephemeral Diffie-Hellman, HKDF-SHA256 key derivation, ChaCha20-Poly1305 AEAD encryption, 128-packet sliding-window replay protection, and owner-only `trust_store.json`.
3. **`phonemic-transport`**: Transport abstraction (`TransportConnection`) supporting USB networking (RNDIS / CDC-NCM / USB gadget without requiring ADB), Wi-Fi & mobile hotspots (TCP + UDP), and Bluetooth RFCOMM SPP capability probing (explicitly separated from OS telephony HFP/HSP profiles).
4. **`phonemic-codec`**: Pure-Rust RFC 6716 Opus decoder/encoder (`opus1`) with PLC and in-band FEC plus PCM16 support.
5. **`phonemic-audio`**: Jitter buffer, out-of-order reassembly, clock-drift resampling, mono/stereo channel conversion, volume gain ramping, mute, clipping detection, and dBFS metering.
6. **`phonemic-platform-{linux,windows,macos}`**: Native virtual microphone integration per OS family.
7. **`phonemic-core` & `phonemic-cli`**: Authenticated session state machine, daemon IPC, discovery responder, diagnostics, and the `phonemic` CLI.

## Why CPAL Alone Cannot Create a Virtual Microphone

Audio I/O libraries such as `cpal` open **existing** host audio endpoints—they cannot register a new system-wide input device on Linux, Windows, or macOS:

- **Linux (Arch primary target)**: Uses PipeWire / `pipewire-pulse` (`module-pipe-source` backed by a named FIFO) + WirePlumber awareness, preserving the user's existing default source unless explicitly changed.
- **Windows 10/11**: Requires a kernel-mode WaveRT/KS Virtual Audio Driver (`phonemicva.sys` / `PhoneMicVirtualAudio.inf`) paired with a shared-memory ring buffer (`PMW1`).
- **macOS**: Requires a CoreAudio `AudioServerPlugIn` bundle installed under `/Library/Audio/Plug-Ins/HAL/PhoneMic.driver` reading from POSIX shared memory (`/phonemic_audio_shm`).
