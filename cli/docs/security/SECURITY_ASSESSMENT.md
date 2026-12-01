# Security Assessment — PhoneMic Desktop

## Verified Cryptographic & Protocol Safeguards

1. **No Hardcoded Secrets**: Receiver Ed25519 identity keys are generated per installation via OS CSPRNG (`OsRng`) and persisted in `trust_store.json` with `0600` file permissions on Unix.
2. **Authenticated Pairing & Mutual Auth**: First-time pairing verifies Ed25519 signatures over session nonces plus a 6-digit HKDF-derived Short Authentication String (SAS). Subsequent connections enforce mutual Ed25519 challenge-response before any audio session is negotiated.
3. **No Unauthenticated Audio**: `decode_encrypted_audio_frame` rejects any frame without `FLAG_ENCRYPTED`, and `perform_receiver_handshake` rejects untrusted devices when pairing is disabled.
4. **Forward Secrecy & AEAD**: Every session performs a fresh ephemeral X25519 Diffie-Hellman exchange expanded via HKDF-SHA256 into separate directional ChaCha20-Poly1305 keys (`C2S` and `S2C`). The 28-byte `PHM1` header is bound as AEAD AAD to prevent header tampering.
5. **Replay Protection**: `ReplayWindow` maintains a 128-packet sliding bitmask over monotonic 64-bit sequence numbers, rejecting duplicate and stale packets.
6. **Resource Bounds**: Frame payloads are strictly capped at `MAX_PAYLOAD_BYTES` (64 KiB) before allocation.
