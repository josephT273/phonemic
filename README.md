# Phonemic

Phonemic turns an Android phone into a low-latency, encrypted microphone for a desktop computer. It has two parts:

* **Phonemic for Android** (`com.t273.mic`) – a Kotlin / Jetpack Compose app that captures, processes and encodes microphone audio.
* **`phonemic` desktop receiver** – a Rust command-line application that receives the audio and exposes it as a virtual system microphone.

The two sides talk over USB, local Wi-Fi or Bluetooth Classic RFCOMM using the versioned **PHM1** protocol. Audio never leaves the local link. There are no cloud services, accounts or analytics.

> **Project status:** the Android app and the Rust workspace compile. Runtime behaviour on physical devices was not exercised while this documentation was written. See [Limitations and roadmap](#13-limitations-and-roadmap).

---

## 1. Project overview

A normal phone microphone cannot be selected as a desktop microphone. Phonemic solves that:

1. The phone captures mono PCM audio with `AudioRecord`.
2. Optional Android hardware DSP (noise suppression, echo cancellation, automatic gain control) and a software gain stage prepare the signal.
3. The audio is encoded with Opus (or sent as PCM 16-bit when Opus is unavailable).
4. A transport carries PHM1 frames to the desktop.
5. The receiver decrypts, decodes, buffers and writes the audio to a virtual microphone that other desktop applications can select.

The phone also discovers receivers, pairs with them, reconnects after a link drop, and shows live microphone and connection state.

### Main features

| Area | What exists |
| --- | --- |
| Android app | Material 3 / Compose UI with **Microphone**, **Computers** and **Settings** sections, dedicated microphone-settings and advanced/troubleshooting screens. |
| Microphone lifecycle | A foreground service owns capture. Start and stop are serialized. Activity recreation does not stop an active stream. |
| Audio | Configurable sample rate (16 / 24 / 48 kHz), Opus or PCM 16-bit, frame duration, input gain, hardware DSP toggles, dBFS meter and clipping detection. |
| Transports | USB (Android Open Accessory or RNDIS / CDC-NCM sockets), local Wi-Fi / hotspot (TCP control with optional UDP audio) and Bluetooth Classic RFCOMM SPP. |
| Discovery | mDNS (`_phonemic._tcp.`), PHM1 UDP discovery on port `47701`, bonded Bluetooth devices and manual IP entry. |
| Security | Ed25519 identity keys, ephemeral X25519 key exchange, HKDF-SHA256 directional keys, ChaCha20-Poly1305 AEAD, replay protection, 6-digit SAS pairing and Android Keystore-protected trust data. |
| Reliability | Transport disconnect reporting, serialized connection attempts, generation ids that discard stale handshakes, exponential-backoff reconnection, heartbeat acknowledgement timeouts and audio-focus-aware capture. |
| Desktop receiver | Headless Rust daemon and CLI with virtual microphone backends for Linux, Windows and macOS (platform status differs). |
| Desktop GUI | Native egui/eframe application (`phonemic-gui`) that manages the running receiver over the local control socket: overview, audio, devices, connection, settings and diagnostics. |

---

## 2. Features in detail

### Android microphone application

* `PhoneMicForegroundService` starts capture, keeps a wake lock and a Wi-Fi lock, and publishes a low-importance notification with mute and stop actions.
* `PhoneMicContainer` is the single owner of `AudioRecord`. It serializes start, stop and configuration changes with a mutex.
* `AndroidAudioCaptureEngine` reports an explicit capture state (`Idle`, `Starting`, `Active`, `Recovering`, `Failed`). A recorder failure is never hidden behind a “live” UI.
* A bounded drop-oldest ring buffer smooths output. Telemetry reports queued frames, underruns and overruns.
* Audio focus is handled separately from the user mute preference: a temporary focus loss pauses capture and does not change the user's saved mute state.

### Rust desktop receiver and CLI

`phonemic` is a workspace with protocol, security, codec, audio, transport, discovery, configuration, diagnostics and platform crates. It provides commands for service management, discovery, pairing, connection, transport selection, audio control and diagnostics. See [`cli/README.md`](cli/README.md) and [`cli/docs/installation/CLI_REFERENCE.md`](cli/docs/installation/CLI_REFERENCE.md).

### Rust desktop GUI

`phonemic-gui` is a separate desktop binary built with egui and eframe. It is a management layer, not a second audio engine:

* Runtime status comes from the running daemon through the loopback control socket (`DaemonCommand::Status`).
* Start, stop and restart run the existing `phonemic` CLI, which owns the daemon process and the audio engine.
* Mute and volume apply live over IPC. Format, jitter, name and address changes are saved to `config.toml` and need a receiver restart; the GUI says so and offers the restart button.
* Paired devices come from the trust store. The GUI can list and remove devices but never shows identity public keys, private keys or pairing secrets.
* Background threads handle IPC, file reads, config saves and diagnostics so the render loop never blocks.
* The GUI has no mandatory runtime dependency on the Android app and the CLI still works without the GUI.

### USB, Wi-Fi and Bluetooth

| Transport | How it works | Notes |
| --- | --- | --- |
| USB | Android Open Accessory bulk channel, or a TCP socket over USB tethering (RNDIS / CDC-NCM). | A charge-only cable cannot carry data. |
| Wi-Fi | mDNS and PHM1 UDP discovery; TCP control stream; optional UDP audio datagrams. | Phone and computer must share a LAN or phone hotspot. AP isolation blocks discovery. |
| Bluetooth | Bluetooth Classic RFCOMM SPP with the PhoneMic UUID, with a fallback to the standard SPP UUID. | The desktop SPP listener is not implemented yet. Ordinary HFP/A2DP cannot expose a phone as a PC microphone. |

### Audio capture, processing and encoding

* Capture source: `VOICE_COMMUNICATION`, `MIC` (“Studio Mic”) or `UNPROCESSED` where supported.
* Hardware effects: `NoiseSuppressor`, `AcousticEchoCanceler`, `AutomaticGainControl`, applied only when the platform reports them as available.
* Software processing: input gain and a soft limiter in `PcmAudioProcessor`.
* Encoding: `MediaCodec` Opus on API 29+ where the encoder exists; fall back to raw PCM 16-bit on older devices or devices without an Opus encoder.
* Reconfiguration while live restarts the recorder through the container, keeps the current connection, and re-negotiates audio parameters with the receiver.

### Secure pairing and encrypted communication

* The phone creates an Ed25519 identity once and stores it encrypted with an Android Keystore AES-256-GCM key.
* The desktop stores a trusted peer public key per Android device.
* Pairing is confirmed by matching a six-digit code on both screens.
* After `AuthResponse`, every control and audio frame is encrypted with ChaCha20-Poly1305. The 30-byte PHM1 header is the AEAD additional authenticated data.
* Pairing state is observed at the application root, so the confirmation dialog appears on any screen.

### Automatic reconnection

* Every transport session publishes `Connected` or `Closed(reason, expected)`.
* An unexpected EOF, socket error, USB removal or RFCOMM failure reaches `ConnectionManager`.
* One session generation produces one recovery chain. Reader, heartbeat and audio-pump failures cannot start competing retries.
* Backoff is `1 s, 2 s, 4 s, 8 s, 15 s` (capped). The attempt counter resets only after an authenticated session.
* A missing heartbeat acknowledgement for 6.5 seconds is treated as a dead receiver.
* An explicit user disconnect cancels reconnection and never reconnects.

---

## 3. Architecture

### System architecture

```mermaid
flowchart LR
    subgraph Phone["Android phone (com.t273.mic)"]
        UI["Compose UI\nMicrophone / Computers / Settings"]
        VM["PhoneMicViewModel"]
        SVC["PhoneMicForegroundService"]
        CTR["PhoneMicContainer\nmicrophone owner"]
        AUD["AudioCaptureEngine\nAudioRecord + DSP + Opus"]
        CM["ConnectionManager"]
        SEC["PairingTokenStore\nAndroid Keystore"]
        subgraph Transports["Transport modules"]
            USB["USB"]
            WIFI["Wi-Fi"]
            BT["Bluetooth SPP"]
        end
    end

    subgraph Desktop["Desktop (phonemic)"]
        RCV["Rust receiver daemon"]
        PROTO["PHM1 protocol + crypto"]
        DEC["Opus decode + jitter buffer"]
        VMIC["Virtual microphone\nLinux / Windows / macOS"]
    end

    UI --> VM
    VM -->|start / stop / mute commands| SVC
    SVC --> CTR
    CTR --> AUD
    VM -->|observe state| CTR
    SVC -->|observe state| CM
    CTR --> CM
    CM --> SEC
    CM --> Transports
    AUD -->|encoded frames| CM
    Transports <-->|PHM1 over USB / TCP+UDP / RFCOMM| RCV
    RCV --> PROTO --> DEC --> VMIC
```

### Android application architecture

```mermaid
flowchart TD
    Activity["MainActivity"] --> App["PhoneMicApp\nroot pairing dialog + 3-tab navigation"]
    App --> Screens["MicrophoneScreen\nComputersScreen\nSettingsScreen\nMicrophoneSettingsScreen\nAdvancedSettingsScreen\nDiagnosticsScreen"]
    Screens --> VM["PhoneMicViewModel\nPhoneMicUiState"]
    VM --> Container["PhoneMicContainer"]
    Container --> Settings["SettingsRepository\nDataStore"]
    Container --> Tokens["KeystorePairingTokenStore"]
    Container --> Focus["AudioFocusCoordinator"]
    Container --> Engine["AudioCaptureEngine"]
    Container --> Conn["ConnectionManager"]
    Conn --> Proto["PHM1 codec"]
    Conn --> Crypto["SessionCrypto"]
    Conn --> Session["TransportSession"]
    Session --> Wifi["WifiAudioTransport"]
    Session --> Usb["UsbAudioTransport"]
    Session --> Bt["BluetoothAudioTransport"]
```

Key decisions:

* **The foreground service owns microphone capture.** The Activity and ViewModel send service intents. They never touch `AudioRecord`.
* **State is centralized.** `PhoneMicViewModel` combines settings, connection state, microphone state, audio levels, trusted receivers, telemetry and logs into one state object. Screens do not keep a competing copy.
* **Hardware calls are serialized.** `PhoneMicContainer` and `AndroidAudioCaptureEngine` use coroutine mutexes. Stop unblocks reads, cancels and joins the worker, then releases native resources.
* **Connection work is serialized by generation.** A newer connection closes the previous session and invalidates all older handshake continuations.
* **Transport sessions own their resources.** `close()` is idempotent and always releases sockets, streams or file descriptors. Reader-loop failure also releases them.

### Rust application architecture

```mermaid
flowchart LR
    CLI["phonemic-cli\ncommands, daemon lifecycle"]
    GUI["phonemic-gui\negui management app"]
    CORE["phonemic-core\nsession orchestration"]
    PROTO["phonemic-protocol\nPHM1 framing + messages"]
    SEC["phonemic-security\nEd25519 / X25519 / AEAD / TrustStore"]
    DISC["phonemic-discovery\nUDP + mDNS"]
    TRANS["phonemic-transport\nTCP / UDP / USB"]
    CODEC["phonemic-codec\nOpus decode + PLC/FEC"]
    AUDIO["phonemic-audio\njitter buffer, conversion, meters"]
    DIAG["phonemic-diagnostics"]
    LINUX["phonemic-platform-linux"]
    WIN["phonemic-platform-windows"]
    MAC["phonemic-platform-macos"]

    GUI -->|loopback control IPC| CORE
    GUI -->|start / stop| CLI
    CLI --> CORE
    CORE --> PROTO
    CORE --> SEC
    CORE --> DISC
    CORE --> TRANS
    CORE --> CODEC
    CORE --> AUDIO
    CORE --> DIAG
    AUDIO --> LINUX
    AUDIO --> WIN
    AUDIO --> MAC
```

### Communication between phone and desktop

```mermaid
sequenceDiagram
    participant A as Android
    participant D as Desktop
    A->>D: UDP DiscoveryBeacon
    D-->>A: UDP DiscoveryResponse (id, name, port)
    A->>D: TCP ClientHello (identity, ephemeral X25519, nonce)
    D-->>A: ServerHello (identity, ephemeral X25519, nonce, paired)
    alt Not paired
        A->>D: PairRequest + Ed25519 signature
        D-->>A: PairChallenge (SAS code)
        Note over A,D: User compares the six-digit code
        A->>D: PairConfirm + Ed25519 signature
    end
    D-->>A: AuthChallenge
    A->>D: AuthResponse + Ed25519 signature
    A->>D: Encrypted SessionNegotiate
    D-->>A: Encrypted SessionAccept
    loop While live
        A->>D: Encrypted AudioFrame
        A->>D: Encrypted Heartbeat
        D-->>A: Encrypted HeartbeatAck
    end
```

---

## 4. Technology stack

### Languages and frameworks

| Side | Technology |
| --- | --- |
| Android | Kotlin 2.4.21, Jetpack Compose (BOM 2024.09.00), Material 3, Navigation Compose 2.8.9, Lifecycle 2.8.7, Coroutines 1.10.2, kotlinx.serialization 1.8.0 |
| Build | Android Gradle Plugin 9.1.1, Gradle 9.3.1, JDK 11 bytecode target, `compileSdk`/`targetSdk` 36, `minSdk` 26 |
| Android storage | Preferences DataStore 1.1.7, Android Keystore |
| Android audio | `AudioRecord`, `MediaCodec` (Opus), `AudioEffect` family |
| Desktop | Rust 2021 edition, Tokio, Clap 4, Serde, `chacha20poly1305`, `ed25519-dalek`, `x25519-dalek`, `hkdf`, `sha2`, `opus1`, `socket2`, `tracing`, `thiserror` |
| Desktop GUI | `eframe` 0.31 / `egui` 0.31 (glow renderer, X11 and Wayland on Linux), Tokio current-thread runtime for IPC, `serde_json`, `toml` |

### Android modules

| Module | Responsibility |
| --- | --- |
| `:app` | Application, `MainActivity`, Compose UI, foreground service, audio focus, ViewModel, container, new Stitch screens. |
| `:core` | Pure Kotlin models: audio config, connection and microphone states, endpoints, telemetry, diagnostics. |
| `:protocol` | PHM1 frame codec, message types and JSON payload models. |
| `:security` | Ed25519/X25519 session crypto, fingerprints, Android Keystore-backed pairing token store. |
| `:transport` | `AudioTransport`, `TransportSession`, `TransportSessionState`. |
| `:transport-usb` | USB AOA and USB network sockets. |
| `:transport-wifi` | mDNS + UDP discovery, TCP control, optional UDP audio. |
| `:transport-bluetooth` | RFCOMM SPP. |
| `:audio` | Capture engine, encoder, DSP, ring buffer. |
| `:connection` | Transport selection, handshake, pairing, encrypted streaming, heartbeat, reconnection. |
| `:settings` | DataStore preferences, including theme mode. |
| `:diagnostics` | In-memory logs and telemetry. |
| `:design-system` | Theme, typography, cards, buttons, status pills, audio meter, microphone orb and waveform. |

### Repository layout

```
.
├── android/                     Android Gradle project
│   ├── app/                     Application + UI + service
│   ├── audio/                   Capture, DSP, encoding
│   ├── connection/              Handshake and session manager
│   ├── core/                    Shared Kotlin models
│   ├── design-system/           Compose theme and components
│   ├── diagnostics/             Logging and telemetry
│   ├── protocol/                PHM1 codec
│   ├── security/                Crypto and trust store
│   ├── settings/                DataStore preferences
│   ├── transport*/              USB, Wi-Fi, Bluetooth transports
│   ├── ARCHITECTURE.md          Module and protocol notes
│   └── README.md                Android build notes
├── cli/                         Rust workspace
│   ├── crates/                  Receiver crates (includes `phonemic-gui`)
│   ├── docs/                    Protocol, security, installation, troubleshooting
│   ├── installers/              Platform installer assets
│   ├── services/                Service definitions
│   └── README.md                Desktop build and platform status
├── stitch_phonemic_android_app_design.zip
└── README.md
```

Important entry points:

* Android: `android/app/src/main/java/com/example/MainActivity.kt`, `com/t273/mic/ui/PhoneMicApp.kt`, `com/t273/mic/service/PhoneMicForegroundService.kt`.
* Desktop: `cli/crates/phonemic-cli/src/main.rs`, `cli/crates/phonemic-core/src/lib.rs`.
* Desktop GUI: `cli/crates/phonemic-gui/src/main.rs`, `app.rs`, `services/daemon_client.rs`.

---

## 5. Communication protocol (PHM1 v1)

PHM1 is shared by both sides. The full specification is [`cli/docs/protocol/PHM1_SPEC.md`](cli/docs/protocol/PHM1_SPEC.md).

* TCP control and encrypted stream: port **47700** (configurable).
* UDP discovery: port **47701**.
* Header: 30 bytes, big-endian — magic `PHM1`, version, flags, message type, 64-bit sequence, 64-bit timestamp, payload length.
* Opcodes include discovery, hello, pairing, authentication, session negotiation, audio, heartbeat, mute, error and disconnect messages.
* Crypto:
  * Ed25519 long-term identity.
  * Ephemeral X25519 key exchange.
  * HKDF-SHA256 with client and server nonces to derive directional keys and the SAS code.
  * ChaCha20-Poly1305 AEAD with the 30-byte header as AAD.
  * 128-packet sliding replay window.
* The six-digit SAS code is derived from the shared secret and both nonces. It is never written to logs.
* Pairing records an Ed25519 public key. Later connections prove possession with a signature over the auth challenge.

Heartbeat and reconnection are application-level. The phone sends a heartbeat every 1.5 seconds and expects an acknowledgement within 6.5 seconds. A missing acknowledgement closes the session and starts the single reconnect chain.

---

## 6. Getting started

### Prerequisites

* **Android:** Android Studio (or the Android command-line tools), Android SDK Platform 36, JDK 17 or newer, and a device or emulator with API 26+.
* **Rust:** a current stable toolchain and Cargo.
* **Network:** phone and computer on the same Wi-Fi / hotspot, a data-capable USB cable, or paired Bluetooth devices.

### Android setup

```bash
cd android
./gradlew :app:assembleDebug
```

The debug APK is written to `android/app/build/outputs/apk/debug/`.

Compile-only check:

```bash
cd android
./gradlew :app:compileDebugKotlin
```

`android/.env.example` documents optional secrets for the generated project template. Phonemic itself needs no API keys; leave them unset.

### Rust setup

```bash
cd cli
cargo check --workspace
cargo build --release --package phonemic-cli
```

The binary is `cli/target/release/phonemic`. A prebuilt `cli/phonemic` may exist in a checkout; build from source when in doubt.

### Desktop GUI setup

```bash
cd cli
cargo build --release --package phonemic-gui
./target/release/phonemic-gui            # or: cargo run -p phonemic-gui
```

On Linux the GUI needs the usual desktop libraries: OpenGL (or GLES) and `libxkbcommon` for X11/Wayland. The release build needs a C toolchain for the windowing backend.

Place `phonemic` and `phonemic-gui` in the same directory. The GUI starts and stops the receiver by running `phonemic` next to its own executable. If the CLI is missing, start and stop fail with a clear message and the rest of the GUI still works.

Use `--config-dir <PATH>` on either binary to work on the same isolated profile.

### Configuration directory

The receiver uses the platform project directories for `com.t273`, `phonemic`, with `config.toml` and trust data inside. Override the root with `--config-dir <PATH>` for an isolated profile.

---

## 7. Installation and usage

### Start the desktop receiver

```bash
phonemic start                 # start the background daemon
phonemic start --foreground    # run attached to the terminal
phonemic status
phonemic devices               # list paired phones
phonemic logs --lines 50
```

Pairing is allowed by default for `start`. Use the CLI reference for service installation on Linux, Windows and macOS.

### Open the desktop GUI

```bash
phonemic-gui                    # starts with the default profile
phonemic-gui --config-dir ./dev-profile
```

1. The GUI shows **Overview** with receiver state, the active link, the virtual microphone and a live meter.
2. Use **Start receiver** / **Stop receiver** in the sidebar or on the overview. Confirmation is required before stopping.
3. **Audio** edits the virtual device name, sample rate, channels, frame duration, jitter buffer, volume, mute and default-source options. Volume and mute apply live; the rest needs a restart.
4. **Devices** lists trusted Android devices and can remove one after confirmation.
5. **Connection** sets the preferred transport, priority order, fallback rules and listening addresses, and shows real platform availability.
6. **Settings** holds the receiver name, auto-connect, log level, theme and file locations.
7. **Diagnostics** shows daemon state, audio metrics, platform probes, recent logs, and can copy or export a JSON report.

Keyboard: `Ctrl+1` … `Ctrl+6` switch pages, `Ctrl+S` saves the current form, `Tab` moves focus and `Enter`/`Space` activate the focused control.

### Install and open the Android app

1. Build and install the debug APK on the phone.
2. Grant microphone permission. Android 13+ also asks for notification permission for the foreground-service notification.
3. Open **Phonemic**.

### Connect the devices

1. Open **Computers** and tap **Scan**.
2. Choose a discovered computer, a previously connected computer, or expand **Manual IP connection** and enter the computer's local IP and port (default `47700`).
3. USB: enable USB tethering or connect the AOA-capable desktop. Wi-Fi: use the same LAN or phone hotspot.
4. Watch the connection progress screen.

### Pair

1. When the receiver asks for pairing, a dialog appears on top of the current screen.
2. Compare the six-digit code with the code shown by `phonemic` on the computer.
3. Tap **Confirm and Connect** only when the codes match.
4. A success screen confirms that the computer is saved under **Previously connected**.
5. Tap **Cancel** or close the dialog to reject the pairing.

Pairing material is stored in the Android Keystore-backed trust store. The receiver stores the phone's public key.

### Start microphone streaming

1. Return to **Microphone**.
2. Tap **Start Microphone**.
3. The orb and waveform show live input; the status text shows the connected computer.
4. Use **Mute** / **Unmute** or **Stop** as needed.
5. Select the Phonemic virtual microphone in Discord, Zoom, OBS, a browser or another desktop application.

---

## 8. Configuration

### Android settings

| Location | Setting |
| --- | --- |
| Microphone → Audio preset | Quality presets: Clear voice, Studio, Battery & data saver. |
| Settings → Microphone & sound | Input volume, noise reduction, echo cancellation, quality preset. |
| Settings → Connection | Automatic reconnection, preferred transport. |
| Settings → Appearance | Light, dark or system theme. |
| Settings → Advanced | Sample rate, frame duration (“buffer size”), codec, Opus bitrate, capture source, local-network-only, UDP preference, Bluetooth transport, connection test, diagnostics, forget paired computers. |

Settings are persisted with Preferences DataStore (`phonemic_settings`). Audio changes made while live restart capture through the service-owned container and re-negotiate audio parameters with the receiver.

### Desktop configuration

The receiver reads `config.toml` from its platform configuration directory. See [`cli/docs/installation/CLI_REFERENCE.md`](cli/docs/installation/CLI_REFERENCE.md) for commands and [`cli/README.md`](cli/README.md) for platform support.

The GUI writes the same file through one service:

* Values are validated first (name length, IP address, ports, sample rate, channels, frame duration, jitter range, volume, log level, transport order). An invalid form never reaches the disk.
* Saves are atomic: a temporary file is written and renamed, so a reader never sees half a file.
* A lock file serializes concurrent writes, and each save re-reads the file before writing.
* The GUI keeps its own preferences (theme, last page) in `gui-preferences.toml` next to `config.toml`.
* Runtime state (`runtime_state.json`), the trust store and the daemon log stay daemon-owned. The GUI reads them and asks the daemon to act; it never edits them by hand.

### Environment variables

The Android project template reads `.env` through the Secrets Gradle plugin. Phonemic does not require an API key. Do not commit signing keys, `my-upload-key.jks`, `debug.keystore`, or filled `.env` files.

---

## 9. Security and privacy

* **Identity:** each phone has an Ed25519 identity key. The public key is sent during the handshake; the private seed is stored encrypted with an Android Keystore AES-256-GCM key.
* **Key exchange:** ephemeral X25519 keys produce per-session secrets. Forward secrecy depends on these ephemeral keys being discarded after the session.
* **Session encryption:** ChaCha20-Poly1305 with directional keys, monotonic sequence numbers and a 128-packet replay window.
* **Authentication:** pairing uses a user-verified SAS code and Ed25519 signatures. A changed receiver identity key is rejected.
* **Trust storage:** receiver tokens and metadata are encrypted in a Keystore-protected file. No plaintext pairing token is written to disk.
* **Network scope:** Wi-Fi has a local-network-only guard by default. It blocks public IP addresses, but local-network security still depends on the network.
* **Local control plane:** the daemon binds its control socket to `127.0.0.1` only and writes a random per-run token to `control.token` with owner-only permissions. Every control request must present that token, so another local user cannot mute, stop or spy on the receiver. Requests and replies are size-limited and time out after a few seconds.
* **Logs:** the six-digit SAS code is not logged. Diagnostic logs can contain receiver names, local IP addresses and error messages. Review a report before sharing it.
* **Privacy:** audio is processed locally and sent only to the selected receiver. No analytics or cloud upload is implemented.

Security assessment notes: [`cli/docs/security/SECURITY_ASSESSMENT.md`](cli/docs/security/SECURITY_ASSESSMENT.md).

---

## 10. Troubleshooting

### The computer is not discovered

* Confirm `phonemic` is running (`phonemic status`).
* Put both devices on the same Wi-Fi network or phone hotspot.
* Disable router AP/client isolation for guest networks.
* Allow the local network permission on Android if the OS asks.
* Use **Manual IP connection** with the computer's local IPv4 address and port `47700`.
* For USB, use a data cable and enable USB tethering; charge-only cables cannot work.

### Pairing fails or the code does not match

* Make sure both screens show the same six-digit code. Do not confirm otherwise.
* Pairing requests time out after 60 seconds; start the connection again.
* If the receiver was re-installed and its identity changed, remove the phone entry with `phonemic forget <DEVICE_UUID>` and pair again.
* If the phone's app data was cleared, remove the old pairing on the desktop and pair again.
* In **Settings → Advanced → Forget all paired computers**, clear stale phone-side trust records.

### No audio or a silent meter

* Check that the app has microphone permission.
* Tap **Start Microphone**; the status must say the microphone is live.
* Check that the phone is not muted in the app or by another app.
* If audio focus is held by a call or another recorder, Phonemic pauses and resumes when focus returns.
* Open **Settings → Advanced → Open diagnostics** and inspect capture and stream errors.
* Check the desktop side with `phonemic audio status` and `phonemic logs`.

### USB connection problems

* Use a data-capable cable.
* For AOA, accept the USB accessory permission prompt.
* For tethering, enable USB tethering and allow the phone's USB network.
* The app may show a permission-required state; grant access and retry.

### Bluetooth connection problems

* Turn on Bluetooth on both devices and pair them in the system settings first.
* The Android app lists bonded devices; the desktop RFCOMM SPP listener is not implemented yet. Use USB or Wi-Fi for now.
* Bluetooth has higher jitter than USB or Wi-Fi. Use a lower Opus bitrate for long calls.

### Reconnection does not stop or loops

* Turn off **Automatic reconnection** in Settings to stop automatic retries.
* Tap **Stop** and **Disconnect**, then connect again.
* Backoff is capped at 15 seconds. Review diagnostics for the failure reason.

---

## 11. Development guidelines

* Keep one owner per resource. The foreground service owns microphone start/stop; the container owns hardware; a transport session owns its socket or file descriptor.
* Serialize start, stop and reconfiguration. Do not call `AudioRecord` from the UI layer.
* Use structured concurrency: cancel and join jobs; do not leave orphan collectors.
* Treat unexpected transport closure as a real disconnect. Publish `TransportSessionState.Closed(reason, expected = false)` and release resources.
* Keep handshake work generation-aware. A stale connection must not change UI state or close a newer session.
* Reconnect attempts belong in `ConnectionManager`; do not start extra retry timers from the UI.
* Prefer the existing models and state flows over new global mutable state.
* Keep PHM1 compatibility. Do not change framing, crypto or message semantics without updating both sides and the spec.
* Add new transports by implementing `AudioTransport` and `TransportSession`, including explicit session-state reporting and idempotent cleanup.
* Modify audio processing in `:audio`; keep native resource cleanup exception-safe and testable.
* Keep the GUI a management layer. Never start a second audio engine in `phonemic-gui`; use IPC and the existing CLI for lifecycle actions.
* Do not block the egui render loop with filesystem, socket or process work. Use the service worker threads and report results as events.
* Run the smallest relevant check: `./gradlew :app:compileDebugKotlin` and `cargo check --workspace`. Do not run the receiver or install the app unless the task explicitly requires runtime verification.

Further reading:

* [`android/ARCHITECTURE.md`](android/ARCHITECTURE.md)
* [`android/README.md`](android/README.md)
* [`cli/docs/architecture/OVERVIEW.md`](cli/docs/architecture/OVERVIEW.md)
* [`cli/docs/troubleshooting/TROUBLESHOOTING.md`](cli/docs/troubleshooting/TROUBLESHOOTING.md)

---

## 12. Tests

Unit and integration tests exist for protocol framing, crypto, audio processing, connection flow, settings and diagnostics. Compose and Robolectric tests exist in the app module.

List or compile the tests without running app code where possible:

```bash
cd android
./gradlew :app:compileDebugKotlin
cd ../cli
cargo check --workspace
cargo check -p phonemic-gui
```

GUI and IPC tests added with the desktop management layer (not executed during the change): config validation and locked-update tests in `cli/crates/phonemic-config`, control-token tests in `cli/crates/phonemic-core`.

Test suites execute application code, so the project rules for a given task decide whether they may run. Do not report a runtime result unless the tests were actually executed.

---

## 13. Limitations and roadmap

### Confirmed limitations

* **Bluetooth desktop SPP listener is not implemented.** Android HFP/A2DP does not expose a phone microphone as a native PC microphone. Bluetooth pairing works at the Android level, but end-to-end Bluetooth audio is not available yet.
* **Windows and macOS virtual microphone backends are incomplete.** The Linux PipeWire path is described as implemented and live-verified in `cli/README.md`. Windows requires a signed WDK WaveRT/KS driver; macOS requires a built and notarized CoreAudio HAL plug-in.
* **Physical-device verification of the new Compose UI was not performed.** Layout, typography, permissions and notification behaviour compile, but were not exercised on a device during this change.
* **The desktop GUI was compiled, not launched.** `phonemic-gui` passes `cargo check` and formatting, but its window, IPC flow and controls were not exercised in this environment. The GUI also needs the `phonemic` CLI binary beside it to start or stop the receiver.
* **Opus availability depends on the device.** API 26–28 or devices without an Opus encoder use PCM 16-bit, which uses more bandwidth.
* **Discovery depends on the network.** mDNS and broadcast can be blocked by AP isolation, VPNs, firewalls or guest Wi-Fi.
* **Audio quality depends on the device.** Hardware effects vary by vendor and may be unavailable or produce different results.

### Planned or possible work

* A desktop RFCOMM SPP listener for Bluetooth audio.
* Signed Windows and notarized macOS virtual microphone packages.
* More automated lifecycle, transport-failure and UI tests that can run on a device farm.
* Optional transport failover in the middle of a live stream.

---

## 14. License and acknowledgements

The Rust workspace declares **Apache-2.0** (`cli/Cargo.toml`). No separate root `LICENSE` file is present in this checkout; keep the license declaration in the Cargo manifests and add a root license file if the project adopts one.

Acknowledgements:

* **Opus** (RFC 6716) and the `opus1` Rust decoder.
* **Jetpack Compose**, Material 3, AndroidX Lifecycle, Navigation and DataStore.
* Rust crates used by the receiver: Tokio, Clap, Serde, `chacha20poly1305`, `ed25519-dalek`, `x25519-dalek`, `hkdf`, `sha2`, `socket2`, `thiserror`, `tracing`.
* Bundled Android fonts: Space Grotesk, Inter and JetBrains Mono (SIL Open Font License).
* Mermaid for the diagrams in this document.
