# PhoneMic Architecture & Protocol Specification

## 1. Overview
PhoneMic (`com.t273.mic`) turns an Android smartphone (`minSdk = 26`, `targetSdk = 36`) into a low-latency, encrypted wired or wireless microphone for the cross-platform `phonemic` Rust CLI receiver.

The application operates strictly offline-first on local links (USB, LAN/Hotspot Wi-Fi, or Bluetooth Classic SPP) with zero cloud dependencies, zero analytics, and hardware-backed pairing secret storage.

## 2. Module Breakdown

| Module | Responsibility |
| --- | --- |
| `:core` | Pure Kotlin domain models (`AudioConfig`, `AudioLevelMetrics`, `ReceiverEndpoint`, `ConnectionState`, `StreamTelemetry`, `TransportCapability`). |
| `:protocol` | Binary `PMIC` v1 wire protocol header/payload codecs and stream framing. |
| `:security` | Ephemeral ECDH P-256 key agreement, HKDF-SHA256 key derivation, AES-256-GCM frame encryption, HMAC-SHA256 auth proofs, and `AndroidKeyStore`-encrypted `KeystorePairingTokenStore`. |
| `:transport` | `AudioTransport` and `TransportSession` interfaces decoupling audio and connection logic from physical transports. |
| `:transport-usb` | USB data transport supporting USB Tethering / RNDIS / CDC-NCM local sockets and Android Open Accessory (AOA) bulk streams without ADB. |
| `:transport-wifi` | Local Wi-Fi / Hotspot transport with `NsdManager` (`_phonemic._tcp.`) mDNS discovery, RFC1918 local-only guard, TCP control channel, and optional UDP audio datagrams. |
| `:transport-bluetooth` | Bluetooth Classic RFCOMM SPP transport with explicit platform limitation reporting. |
| `:audio` | `AndroidAudioCaptureEngine` (`AudioRecord` `PERFORMANCE_MODE_LOW_LATENCY`), single-stage hardware DSP (`NoiseSuppressor`, `AcousticEchoCanceler`, `AutomaticGainControl`), gain + soft-limiter, dBFS/clipping metering, `MediaCodecOpusEncoder` (API 29+) with `PCM_16` fallback, and bounded drop-oldest ring buffer. |
| `:connection` | `ConnectionManager` orchestrating priority transport selection (`USB > Wi-Fi > Bluetooth`), handshake/pairing, encrypted streaming, `PING`/`PONG` RTT measurement, and exponential-backoff reconnection. |
| `:settings` | Jetpack DataStore preferences for audio studio parameters, transport priority, and security toggles. |
| `:diagnostics` | Thread-safe in-memory ring-buffer event logger and real-time `StreamTelemetry` aggregator with snapshot export. |
| `:design-system` | Material 3 studio palette (dark & light themes), custom typography, `SegmentedAudioMeter`, `StatusPill`, `StudioCard`, and `MonoReadoutTile`. |
| `:app` | `PhoneMicForegroundService` (`foregroundServiceType="microphone"`), `AudioFocusCoordinator`, `PhoneMicViewModel`, adaptive `NavigationBar`/`NavigationRail` shell, and 5 screens. |

## 3. Minimum SDK Decision (`minSdk = 26`)
- `minSdk = 26` (Android 8.0) provides native `AudioRecord.Builder.setPerformanceMode(PERFORMANCE_MODE_LOW_LATENCY)`, `NotificationChannel`, `AudioFocusRequest`, and `AndroidKeyStore` AES-GCM.
- `MediaCodec` Opus encoding (`MIMETYPE_AUDIO_OPUS`) is enabled natively on Android 10+ (API 29+) and negotiates `PCM_16` on API 26–28 or devices lacking an Opus encoder.

## 4. Shared `PMIC` v1 Wire Protocol (`phonemic` CLI Compatible)
Every packet starts with a 16-byte big-endian header:

```
Offset  Size  Field
0       4     Magic ("PMIC" = 0x50 0x4D 0x49 0x43)
4       1     Protocol Version (1)
5       1     Packet Type (0x01 HELLO, 0x02 HELLO_ACK, 0x03 PAIR_REQUEST,
              0x04 PAIR_RESPONSE, 0x05 AUTH_PROOF, 0x06 AUTH_RESULT,
              0x10 AUDIO_FRAME, 0x11 PING, 0x12 PONG, 0x13 CONTROL, 0x14 BYE)
6       2     Flags (bit0=ENCRYPTED, bit1=MUTED, bit2=OPUS, bit3=PCM16)
8       4     Sequence Number (uint32)
12      4     Payload Length in bytes (uint32, max 65536)
16      N     Payload Bytes
```

### Security Handshake
1. Client sends `HELLO` with ephemeral P-256 public key + 16-byte `clientNonce`.
2. Receiver replies `HELLO_ACK` with ephemeral P-256 public key + 16-byte `receiverNonce` + `pairingRequired` flag + optional `udpAudioPort`.
3. Both sides compute ECDH shared secret and derive a 256-bit AES-GCM key + 4-byte nonce prefix via HKDF-SHA256 (`info = "PhoneMic-PMIC-v1"`).
4. Both sides compute the 6-digit SAS verification code from `HMAC-SHA256(sharedSecret, clientNonce || receiverNonce)`.
5. If unpaired: user confirms the 6-digit code; client sends `PAIR_REQUEST`, receiver returns an AES-GCM-encrypted 32-byte `pairingToken`.
6. On subsequent connections: client proves possession via `AUTH_PROOF = HMAC-SHA256(pairingToken, clientId || clientNonce || receiverNonce)`.
7. Every `AUDIO_FRAME` is encrypted with AES-256-GCM using nonce `noncePrefix[4] || sequence[8]`.

## 5. Transport Notes & Platform Limitations
- **USB**: Supports USB Tethering (`rndis0` / `usb0` / `ncm0`) and Android Open Accessory (AOA) without requiring ADB. Charge-only USB cables cannot transfer audio.
- **Wi-Fi**: Discovers `_phonemic._tcp.` receivers via `NsdManager` and supports manual local IP/port entry. Works on local Wi-Fi or mobile hotspot without internet access.
- **Bluetooth**: Uses Bluetooth Classic RFCOMM SPP (`70686f6e-656d-6963-0001-100080000080` / `00001101-...`). Ordinary Android HFP/A2DP profiles do not expose an Android phone as a native OS PC microphone; Bluetooth transport requires the `phonemic` receiver SPP listener and exhibits higher jitter than USB or Wi-Fi.
