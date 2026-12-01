# PhoneMic Wire Protocol (`PHM1` v1.0)

Shared between **PhoneMic Android (`com.t273.mic`)** and **PhoneMic Desktop (`phonemic`)**.

---

## 1. Ports & Discovery

- **Control & Encrypted Stream (TCP):** `47700` (configurable)
- **Discovery (UDP):** `47701`
  - Android sends `DiscoveryBeacon` (`0x01`) as a `PHM1` `WireFrame` (`FLAG_CONTROL = 0x02`) to `255.255.255.255:47701` (with `WifiManager.MulticastLock` held on Android).
  - Desktop replies to the source address with `DiscoveryResponse` (`0x02`) as a `PHM1` `WireFrame` (`FLAG_CONTROL = 0x02`).
  - Desktop `phonemic discover` may also broadcast a `DiscoveryResponse` probe to `255.255.255.255:47701` and `127.0.0.1:47701` to solicit `DiscoveryBeacon` replies.

---

## 2. Frame Envelope (30-Byte Header + Payload)

All multi-byte integer fields in the header are **big-endian**.

| Offset | Size | Field | Description |
| --- | --- | --- | --- |
| 0 | 4 | Magic | ASCII `PHM1` (`0x50 0x48 0x4D 0x31`) |
| 4 | 2 | Version Major | `u16` BE (`1`) |
| 6 | 2 | Version Minor | `u16` BE (`0`) |
| 8 | 1 | Flags | `0x01` = `FLAG_ENCRYPTED`, `0x02` = `FLAG_CONTROL`, `0x04` = `FLAG_AUDIO` |
| 9 | 1 | Message Type | `u8` opcode (`0x01`–`0x60`) |
| 10 | 8 | Sequence | `u64` BE monotonic per direction |
| 18 | 8 | Timestamp | `u64` BE microseconds (sender monotonic clock) |
| 26 | 4 | Payload Length | `u32` BE (`0..=65536` bytes) |
| 30 | N | Payload | Plaintext JSON (pre-session), AEAD ciphertext + 16B Poly1305 tag (encrypted) |

The raw **30-byte header** is passed as **Additional Authenticated Data (AAD)** to ChaCha20-Poly1305 AEAD on every encrypted control and audio packet.

### Opcodes (`MessageType`)

| Opcode | Name | Direction | Flags |
| --- | --- | --- | --- |
| `0x01` | `DiscoveryBeacon` | Android → Desktop | `FLAG_CONTROL` |
| `0x02` | `DiscoveryResponse` | Desktop → Android | `FLAG_CONTROL` |
| `0x10` | `ClientHello` | Android → Desktop | `FLAG_CONTROL` |
| `0x11` | `ServerHello` | Desktop → Android | `FLAG_CONTROL` |
| `0x12` | `PairRequest` | Android → Desktop | `FLAG_CONTROL` |
| `0x13` | `PairChallenge` | Desktop → Android | `FLAG_CONTROL` |
| `0x14` | `PairConfirm` | Android → Desktop | `FLAG_CONTROL` |
| `0x15` | `PairReject` | Desktop → Android | `FLAG_CONTROL` |
| `0x16` | `AuthChallenge` | Desktop → Android | `FLAG_CONTROL` |
| `0x17` | `AuthResponse` | Android → Desktop | `FLAG_CONTROL` |
| `0x20` | `SessionNegotiate` | Android → Desktop | `FLAG_CONTROL \| FLAG_ENCRYPTED` |
| `0x21` | `SessionAccept` | Desktop → Android | `FLAG_CONTROL \| FLAG_ENCRYPTED` |
| `0x22` | `TransportSwitch` | Either | `FLAG_CONTROL \| FLAG_ENCRYPTED` |
| `0x23` | `TransportAck` | Either | `FLAG_CONTROL \| FLAG_ENCRYPTED` |
| `0x30` | `AudioFrame` | Android → Desktop | `FLAG_AUDIO \| FLAG_ENCRYPTED` |
| `0x40` | `Heartbeat` | Android → Desktop | `FLAG_CONTROL \| FLAG_ENCRYPTED` |
| `0x41` | `HeartbeatAck` | Desktop → Android | `FLAG_CONTROL \| FLAG_ENCRYPTED` |
| `0x42` | `MuteState` | Either | `FLAG_CONTROL \| FLAG_ENCRYPTED` |
| `0x50` | `ErrorReport` | Either | `FLAG_CONTROL \| FLAG_ENCRYPTED` |
| `0x60` | `Disconnect` | Either | `FLAG_CONTROL \| FLAG_ENCRYPTED` |

---

## 3. Cryptographic Design & Handshake

### Primitives
- **Long-term Identity:** Ed25519 (32-byte raw public key, 64-byte signature, lowercase hex encoded in JSON).
- **Ephemeral Key Exchange:** X25519 (32-byte raw public key, lowercase hex encoded in JSON).
- **Key Derivation:** HKDF-SHA256 (`IKM = X25519(eph_c, eph_s)`, `salt = client_nonce (32B) || server_nonce (32B)`):
  - `info = "phonemic-v1-c2s-key"` → 32-byte `c2s_key`
  - `info = "phonemic-v1-s2c-key"` → 32-byte `s2c_key`
  - `info = "phonemic-v1-sas"` → 4 bytes → `u32::from_be_bytes % 1_000_000` formatted as 6 zero-padded digits (`sas_code`).
- **Session AEAD:** ChaCha20-Poly1305 (RFC 8439, 16-byte tag):
  - **Nonce (12 bytes):** `direction_tag (4B) || sequence (8B big-endian)`
    - Client → Server (`c2s_key`): `direction_tag = b"C2S1"` (`0x43 0x32 0x53 0x31`)
    - Server → Client (`s2c_key`): `direction_tag = b"S2C1"` (`0x53 0x32 0x43 0x31`)
  - **AAD:** Raw 30-byte `PHM1` frame header.
- **Replay Protection:** 128-packet sliding-window bitmask per direction over monotonic `u64` sequence numbers. **Replay state MUST NOT be mutated until AEAD tag verification succeeds.**

### Handshake & Authentication Flow
1. **Hello:** Android sends `ClientHello` (`app_id = "com.t273.mic"`, `device_id`, `device_name`, `identity_pubkey_hex`, `ephemeral_x25519_hex`, 32-byte `client_nonce_hex`). Desktop replies `ServerHello` (`receiver_id`, `receiver_name`, `os_family`, `identity_pubkey_hex`, `ephemeral_x25519_hex`, 32-byte `server_nonce_hex`, `paired`).
2. **Pairing (if unpaired and pairing enabled):**
   - Android sends `PairRequest` with Ed25519 signature over UTF-8 `"{device_id}:{device_name}:{server_nonce_hex}"`.
   - Desktop verifies `PairRequest.device_id == ClientHello.device_id` and `PairRequest.identity_pubkey_hex == ClientHello.identity_pubkey_hex`, replies `PairChallenge` (`challenge_nonce_hex`, `sas_code`, `expires_in_secs`).
   - Both users confirm the 6-digit `sas_code`; Android sends `PairConfirm` with Ed25519 signature over UTF-8 `"{challenge_nonce_hex}"`.
   - Desktop persists `(device_id, device_name, identity_pubkey_hex)` in `trust_store.json` (`0600`).
3. **Mutual Authentication:**
   - Desktop sends `AuthChallenge` (`challenge_nonce_hex`).
   - Android sends `AuthResponse` with Ed25519 signature over UTF-8 `"{auth_nonce_hex}:{server_nonce_hex}"`, verified against `trust_store.json`.
   - *(Phase 2 hardening)*: Desktop identity binding is verified by checking `ServerHello.identity_pubkey_hex` against pinned receiver identity on Android, and signing the server challenge/transcript.
4. **Encrypted Session:** All frames after `AuthResponse` MUST set `FLAG_ENCRYPTED` and use `SessionCipher`:
   - Android sends `SessionNegotiate` → Desktop replies `SessionAccept`.
   - Streaming: `AudioFrame`, `Heartbeat` / `HeartbeatAck`, `MuteState`, `TransportSwitch` / `TransportAck`, `ErrorReport`, `Disconnect`.

---

## 4. Control Payload JSON Schema

Control payloads are UTF-8 JSON objects tagged with `{"type": "<snake_case_name>", "body": { ... }}`:
- `discovery_beacon`, `discovery_response`, `client_hello`, `server_hello`, `pair_request`, `pair_challenge`, `pair_confirm`, `pair_reject`, `auth_challenge`, `auth_response`, `session_negotiate`, `session_accept`, `transport_switch`, `transport_ack`, `heartbeat`, `heartbeat_ack`, `mute_state`, `error_report`, `disconnect`.

---

## 5. Audio Payload Layout (`AudioFrame`)

Inside decrypted `AudioFrame` payload (`SUBHEADER_LEN = 6`):

| Offset | Size | Field | Description |
| --- | --- | --- | --- |
| 0 | 1 | `audio_flags` | `bit 0` = DTX/silence, `bit 1` = FEC present, `bit 2` = sender muted |
| 1 | 1 | `codec` | `0` = Opus, `1` = PCM16 (little-endian `i16`) |
| 2 | 1 | `sample_rate_khz` | `48`, `44` (decoded as `44100` Hz), `24`, `16`, `12`, `8` |
| 3 | 1 | `channels` | `1` (mono) or `2` (stereo) |
| 4 | 2 | `frame_samples_per_channel` | `u16` big-endian |
| 6 | N | `encoded_audio` | Opus packet or PCM16 little-endian samples |

---

## 6. Golden Test Vectors

Language-independent test vectors covering `FrameHeader`, `AudioPacket`, `Ed25519` signatures, `X25519` + `HKDF-SHA256`, bidirectional `ChaCha20-Poly1305` AEAD, and negative/malformed cases are stored in [phm1_golden_vectors.json](file:///home/dash/Hunter/Learn/phonemic/cli/docs/protocol/phm1_golden_vectors.json).
