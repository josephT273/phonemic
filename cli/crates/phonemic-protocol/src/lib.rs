//! Shared OS-independent communication protocol between PhoneMic Android
//! (`com.t273.mic`) and PhoneMic Desktop (`phonemic`).
//!
//! Wire envelope format (`PHM1`):
//! - Magic: 4 bytes `b"PHM1"`
//! - Protocol Version: `u16` major, `u16` minor (big-endian)
//! - Flags: `u8` (bit 0 = encrypted payload, bit 1 = control frame, bit 2 = audio frame)
//! - Message Type: `u8`
//! - Sequence Number: `u64` (big-endian, monotonic per direction)
//! - Timestamp (microseconds): `u64` (big-endian, sender monotonic clock)
//! - Payload Length: `u32` (big-endian, bounded by [`MAX_PAYLOAD_BYTES`])
//! - Payload: `[u8; Payload Length]` (plaintext for handshake/discovery, or ChaCha20-Poly1305 AEAD ciphertext + 16-byte tag when encrypted)

use bytes::{Buf, BufMut, Bytes, BytesMut};
use serde::{Deserialize, Serialize};
use thiserror::Error;
use uuid::Uuid;

pub const PROTOCOL_MAGIC: [u8; 4] = *b"PHM1";
pub const PROTOCOL_MAJOR: u16 = 1;
pub const PROTOCOL_MINOR: u16 = 0;
pub const HEADER_LEN: usize = 30;
pub const MAX_PAYLOAD_BYTES: usize = 64 * 1024;
pub const ANDROID_APP_ID: &str = "com.t273.mic";
pub const DEFAULT_PORT: u16 = 47700;
pub const DISCOVERY_PORT: u16 = 47701;

pub const FLAG_ENCRYPTED: u8 = 0b0000_0001;
pub const FLAG_CONTROL: u8 = 0b0000_0010;
pub const FLAG_AUDIO: u8 = 0b0000_0100;

#[derive(Debug, Error)]
pub enum ProtocolError {
    #[error("frame truncated: expected at least {expected} bytes, got {actual}")]
    Truncated { expected: usize, actual: usize },

    #[error("invalid protocol magic: {0:?}")]
    InvalidMagic([u8; 4]),

    #[error("unsupported protocol version {major}.{minor}")]
    UnsupportedVersion { major: u16, minor: u16 },

    #[error("unknown message type: 0x{0:02x}")]
    UnknownMessageType(u8),

    #[error("payload exceeds maximum size ({size} > {MAX_PAYLOAD_BYTES})")]
    PayloadTooLarge { size: usize },

    #[error("serialization error: {0}")]
    Serialization(#[from] serde_json::Error),

    #[error("invalid audio frame header")]
    InvalidAudioFrame,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum TransportKind {
    Usb,
    Wifi,
    Bluetooth,
}

impl std::fmt::Display for TransportKind {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            TransportKind::Usb => write!(f, "usb"),
            TransportKind::Wifi => write!(f, "wifi"),
            TransportKind::Bluetooth => write!(f, "bluetooth"),
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum AudioCodec {
    Opus,
    Pcm16,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
pub struct ProtocolVersion {
    pub major: u16,
    pub minor: u16,
}

impl Default for ProtocolVersion {
    fn default() -> Self {
        Self {
            major: PROTOCOL_MAJOR,
            minor: PROTOCOL_MINOR,
        }
    }
}

impl ProtocolVersion {
    pub fn is_compatible_with(&self, other: &Self) -> bool {
        self.major == other.major
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
#[repr(u8)]
pub enum MessageType {
    DiscoveryBeacon = 0x01,
    DiscoveryResponse = 0x02,
    ClientHello = 0x10,
    ServerHello = 0x11,
    PairRequest = 0x12,
    PairChallenge = 0x13,
    PairConfirm = 0x14,
    PairReject = 0x15,
    AuthChallenge = 0x16,
    AuthResponse = 0x17,
    SessionNegotiate = 0x20,
    SessionAccept = 0x21,
    TransportSwitch = 0x22,
    TransportAck = 0x23,
    AudioFrame = 0x30,
    Heartbeat = 0x40,
    HeartbeatAck = 0x41,
    MuteState = 0x42,
    ErrorReport = 0x50,
    Disconnect = 0x60,
}

impl TryFrom<u8> for MessageType {
    type Error = ProtocolError;

    fn try_from(value: u8) -> Result<Self, Self::Error> {
        match value {
            0x01 => Ok(Self::DiscoveryBeacon),
            0x02 => Ok(Self::DiscoveryResponse),
            0x10 => Ok(Self::ClientHello),
            0x11 => Ok(Self::ServerHello),
            0x12 => Ok(Self::PairRequest),
            0x13 => Ok(Self::PairChallenge),
            0x14 => Ok(Self::PairConfirm),
            0x15 => Ok(Self::PairReject),
            0x16 => Ok(Self::AuthChallenge),
            0x17 => Ok(Self::AuthResponse),
            0x20 => Ok(Self::SessionNegotiate),
            0x21 => Ok(Self::SessionAccept),
            0x22 => Ok(Self::TransportSwitch),
            0x23 => Ok(Self::TransportAck),
            0x30 => Ok(Self::AudioFrame),
            0x40 => Ok(Self::Heartbeat),
            0x41 => Ok(Self::HeartbeatAck),
            0x42 => Ok(Self::MuteState),
            0x50 => Ok(Self::ErrorReport),
            0x60 => Ok(Self::Disconnect),
            other => Err(ProtocolError::UnknownMessageType(other)),
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct FrameHeader {
    pub version: ProtocolVersion,
    pub flags: u8,
    pub msg_type: MessageType,
    pub sequence: u64,
    pub timestamp_us: u64,
    pub payload_len: u32,
}

impl FrameHeader {
    pub fn encode(&self, dst: &mut BytesMut) -> Result<(), ProtocolError> {
        if (self.payload_len as usize) > MAX_PAYLOAD_BYTES {
            return Err(ProtocolError::PayloadTooLarge {
                size: self.payload_len as usize,
            });
        }
        dst.reserve(HEADER_LEN);
        dst.put_slice(&PROTOCOL_MAGIC);
        dst.put_u16(self.version.major);
        dst.put_u16(self.version.minor);
        dst.put_u8(self.flags);
        dst.put_u8(self.msg_type as u8);
        dst.put_u64(self.sequence);
        dst.put_u64(self.timestamp_us);
        dst.put_u32(self.payload_len);
        Ok(())
    }

    pub fn decode(src: &[u8]) -> Result<Self, ProtocolError> {
        if src.len() < HEADER_LEN {
            return Err(ProtocolError::Truncated {
                expected: HEADER_LEN,
                actual: src.len(),
            });
        }
        let mut magic = [0u8; 4];
        magic.copy_from_slice(&src[0..4]);
        if magic != PROTOCOL_MAGIC {
            return Err(ProtocolError::InvalidMagic(magic));
        }
        let mut slice = &src[4..HEADER_LEN];
        let major = slice.get_u16();
        let minor = slice.get_u16();
        let version = ProtocolVersion { major, minor };
        if !version.is_compatible_with(&ProtocolVersion::default()) {
            return Err(ProtocolError::UnsupportedVersion { major, minor });
        }
        let flags = slice.get_u8();
        let msg_type = MessageType::try_from(slice.get_u8())?;
        let sequence = slice.get_u64();
        let timestamp_us = slice.get_u64();
        let payload_len = slice.get_u32();
        if (payload_len as usize) > MAX_PAYLOAD_BYTES {
            return Err(ProtocolError::PayloadTooLarge {
                size: payload_len as usize,
            });
        }
        Ok(Self {
            version,
            flags,
            msg_type,
            sequence,
            timestamp_us,
            payload_len,
        })
    }

    /// Raw 28-byte header slice used as AEAD Additional Authenticated Data (AAD).
    pub fn to_aad(&self) -> [u8; HEADER_LEN] {
        let mut buf = BytesMut::with_capacity(HEADER_LEN);
        let _ = self.encode(&mut buf);
        let mut out = [0u8; HEADER_LEN];
        out.copy_from_slice(&buf[..HEADER_LEN]);
        out
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct WireFrame {
    pub header: FrameHeader,
    pub payload: Bytes,
}

impl WireFrame {
    pub fn encode(&self) -> Result<Bytes, ProtocolError> {
        let mut buf = BytesMut::with_capacity(HEADER_LEN + self.payload.len());
        self.header.encode(&mut buf)?;
        buf.put_slice(&self.payload);
        Ok(buf.freeze())
    }

    pub fn decode(src: &[u8]) -> Result<(Self, usize), ProtocolError> {
        let header = FrameHeader::decode(src)?;
        let total = HEADER_LEN + header.payload_len as usize;
        if src.len() < total {
            return Err(ProtocolError::Truncated {
                expected: total,
                actual: src.len(),
            });
        }
        let payload = Bytes::copy_from_slice(&src[HEADER_LEN..total]);
        Ok((Self { header, payload }, total))
    }
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct DiscoveryBeacon {
    pub version: ProtocolVersion,
    pub device_id: Uuid,
    pub device_name: String,
    pub app_id: String,
    pub listen_port: u16,
    pub supported_transports: Vec<TransportKind>,
    pub identity_pubkey_hex: String,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct DiscoveryResponse {
    pub version: ProtocolVersion,
    pub receiver_id: Uuid,
    pub receiver_name: String,
    pub os_family: String,
    pub listen_port: u16,
    pub supported_transports: Vec<TransportKind>,
    pub identity_pubkey_hex: String,
    pub requires_pairing: bool,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct ClientHello {
    pub version: ProtocolVersion,
    pub device_id: Uuid,
    pub device_name: String,
    pub app_id: String,
    pub transport: TransportKind,
    pub identity_pubkey_hex: String,
    pub ephemeral_x25519_hex: String,
    pub client_nonce_hex: String,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct ServerHello {
    pub version: ProtocolVersion,
    pub receiver_id: Uuid,
    pub receiver_name: String,
    pub os_family: String,
    pub transport: TransportKind,
    pub identity_pubkey_hex: String,
    pub ephemeral_x25519_hex: String,
    pub server_nonce_hex: String,
    pub paired: bool,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct PairRequest {
    pub device_id: Uuid,
    pub device_name: String,
    pub identity_pubkey_hex: String,
    pub signature_hex: String,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct PairChallenge {
    pub challenge_nonce_hex: String,
    pub sas_code: String,
    pub expires_in_secs: u64,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct PairConfirm {
    pub device_id: Uuid,
    pub challenge_nonce_hex: String,
    pub signature_hex: String,
    pub user_confirmed: bool,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct PairReject {
    pub reason: String,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct AuthChallenge {
    pub challenge_nonce_hex: String,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct AuthResponse {
    pub device_id: Uuid,
    pub signature_hex: String,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct AudioFormatSpec {
    pub codec: AudioCodec,
    pub sample_rate_hz: u32,
    pub channels: u8,
    pub frame_duration_ms: u16,
    pub bitrate_bps: u32,
    pub inband_fec: bool,
    pub dtx: bool,
}

impl Default for AudioFormatSpec {
    fn default() -> Self {
        Self {
            codec: AudioCodec::Opus,
            sample_rate_hz: 48_000,
            channels: 1,
            frame_duration_ms: 20,
            bitrate_bps: 48_000,
            inband_fec: true,
            dtx: false,
        }
    }
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct SessionNegotiate {
    pub desired_audio: AudioFormatSpec,
    pub target_jitter_ms: u16,
    pub preferred_transport: TransportKind,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct SessionAccept {
    pub negotiated_audio: AudioFormatSpec,
    pub target_jitter_ms: u16,
    pub active_transport: TransportKind,
    pub session_id: Uuid,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct TransportSwitch {
    pub target_transport: TransportKind,
    pub target_address: Option<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct TransportAck {
    pub active_transport: TransportKind,
    pub accepted: bool,
    pub detail: Option<String>,
}

/// Compact binary audio frame payload carried inside an encrypted `AudioFrame`.
/// Layout:
/// - `audio_flags: u8` (bit 0 = DTX/silence, bit 1 = FEC present, bit 2 = sender muted)
/// - `codec: u8` (0 = Opus, 1 = PCM16)
/// - `sample_rate_khz: u8` (48, 44, 24, 16, 12, 8)
/// - `channels: u8` (1 or 2)
/// - `frame_samples_per_channel: u16` (big-endian)
/// - `encoded_audio: [u8]`
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct AudioPacket {
    pub sequence: u64,
    pub timestamp_us: u64,
    pub dtx_silence: bool,
    pub has_fec: bool,
    pub sender_muted: bool,
    pub codec: AudioCodec,
    pub sample_rate_hz: u32,
    pub channels: u8,
    pub frame_samples_per_channel: u16,
    pub data: Bytes,
}

impl AudioPacket {
    pub const SUBHEADER_LEN: usize = 6;

    pub fn encode_payload(&self) -> Bytes {
        let mut buf = BytesMut::with_capacity(Self::SUBHEADER_LEN + self.data.len());
        let mut flags = 0u8;
        if self.dtx_silence {
            flags |= 0b0000_0001;
        }
        if self.has_fec {
            flags |= 0b0000_0010;
        }
        if self.sender_muted {
            flags |= 0b0000_0100;
        }
        buf.put_u8(flags);
        buf.put_u8(match self.codec {
            AudioCodec::Opus => 0,
            AudioCodec::Pcm16 => 1,
        });
        buf.put_u8((self.sample_rate_hz / 1000).min(255) as u8);
        buf.put_u8(self.channels);
        buf.put_u16(self.frame_samples_per_channel);
        buf.put_slice(&self.data);
        buf.freeze()
    }

    pub fn decode_payload(
        sequence: u64,
        timestamp_us: u64,
        payload: &[u8],
    ) -> Result<Self, ProtocolError> {
        if payload.len() < Self::SUBHEADER_LEN {
            return Err(ProtocolError::InvalidAudioFrame);
        }
        let flags = payload[0];
        let codec = match payload[1] {
            0 => AudioCodec::Opus,
            1 => AudioCodec::Pcm16,
            _ => return Err(ProtocolError::InvalidAudioFrame),
        };
        let sr_khz = payload[2] as u32;
        let sample_rate_hz = if sr_khz == 44 { 44_100 } else { sr_khz * 1000 };
        let channels = payload[3];
        if channels == 0 || channels > 2 || sample_rate_hz == 0 {
            return Err(ProtocolError::InvalidAudioFrame);
        }
        let frame_samples_per_channel = u16::from_be_bytes([payload[4], payload[5]]);
        let data = Bytes::copy_from_slice(&payload[Self::SUBHEADER_LEN..]);
        Ok(Self {
            sequence,
            timestamp_us,
            dtx_silence: (flags & 0b0000_0001) != 0,
            has_fec: (flags & 0b0000_0010) != 0,
            sender_muted: (flags & 0b0000_0100) != 0,
            codec,
            sample_rate_hz,
            channels,
            frame_samples_per_channel,
            data,
        })
    }
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct Heartbeat {
    pub sent_at_us: u64,
    pub buffer_fill_ms: u16,
    pub packets_received: u64,
    pub packets_lost: u64,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct HeartbeatAck {
    pub echoed_sent_at_us: u64,
    pub receiver_time_us: u64,
    pub jitter_ms: u16,
    pub underruns: u64,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct MuteState {
    pub muted: bool,
    pub initiator: String,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct ErrorReport {
    pub code: u32,
    pub message: String,
    pub fatal: bool,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct DisconnectNotice {
    pub reason: String,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
#[serde(tag = "type", content = "body", rename_all = "snake_case")]
pub enum ControlMessage {
    DiscoveryBeacon(DiscoveryBeacon),
    DiscoveryResponse(DiscoveryResponse),
    ClientHello(ClientHello),
    ServerHello(ServerHello),
    PairRequest(PairRequest),
    PairChallenge(PairChallenge),
    PairConfirm(PairConfirm),
    PairReject(PairReject),
    AuthChallenge(AuthChallenge),
    AuthResponse(AuthResponse),
    SessionNegotiate(SessionNegotiate),
    SessionAccept(SessionAccept),
    TransportSwitch(TransportSwitch),
    TransportAck(TransportAck),
    Heartbeat(Heartbeat),
    HeartbeatAck(HeartbeatAck),
    MuteState(MuteState),
    ErrorReport(ErrorReport),
    Disconnect(DisconnectNotice),
}

impl ControlMessage {
    pub fn message_type(&self) -> MessageType {
        match self {
            ControlMessage::DiscoveryBeacon(_) => MessageType::DiscoveryBeacon,
            ControlMessage::DiscoveryResponse(_) => MessageType::DiscoveryResponse,
            ControlMessage::ClientHello(_) => MessageType::ClientHello,
            ControlMessage::ServerHello(_) => MessageType::ServerHello,
            ControlMessage::PairRequest(_) => MessageType::PairRequest,
            ControlMessage::PairChallenge(_) => MessageType::PairChallenge,
            ControlMessage::PairConfirm(_) => MessageType::PairConfirm,
            ControlMessage::PairReject(_) => MessageType::PairReject,
            ControlMessage::AuthChallenge(_) => MessageType::AuthChallenge,
            ControlMessage::AuthResponse(_) => MessageType::AuthResponse,
            ControlMessage::SessionNegotiate(_) => MessageType::SessionNegotiate,
            ControlMessage::SessionAccept(_) => MessageType::SessionAccept,
            ControlMessage::TransportSwitch(_) => MessageType::TransportSwitch,
            ControlMessage::TransportAck(_) => MessageType::TransportAck,
            ControlMessage::Heartbeat(_) => MessageType::Heartbeat,
            ControlMessage::HeartbeatAck(_) => MessageType::HeartbeatAck,
            ControlMessage::MuteState(_) => MessageType::MuteState,
            ControlMessage::ErrorReport(_) => MessageType::ErrorReport,
            ControlMessage::Disconnect(_) => MessageType::Disconnect,
        }
    }

    pub fn to_json_bytes(&self) -> Result<Bytes, ProtocolError> {
        let vec = serde_json::to_vec(self)?;
        if vec.len() > MAX_PAYLOAD_BYTES {
            return Err(ProtocolError::PayloadTooLarge { size: vec.len() });
        }
        Ok(Bytes::from(vec))
    }

    pub fn from_json_bytes(bytes: &[u8]) -> Result<Self, ProtocolError> {
        Ok(serde_json::from_slice(bytes)?)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn wire_frame_roundtrip_and_bounds() {
        let msg = ControlMessage::Heartbeat(Heartbeat {
            sent_at_us: 123_456,
            buffer_fill_ms: 20,
            packets_received: 500,
            packets_lost: 1,
        });
        let payload = msg.to_json_bytes().unwrap();
        let frame = WireFrame {
            header: FrameHeader {
                version: ProtocolVersion::default(),
                flags: FLAG_CONTROL,
                msg_type: msg.message_type(),
                sequence: 42,
                timestamp_us: 999_001,
                payload_len: payload.len() as u32,
            },
            payload,
        };

        let encoded = frame.encode().unwrap();
        let (decoded, consumed) = WireFrame::decode(&encoded).unwrap();
        assert_eq!(consumed, encoded.len());
        assert_eq!(decoded.header, frame.header);
        assert_eq!(
            ControlMessage::from_json_bytes(&decoded.payload).unwrap(),
            msg
        );
    }

    #[test]
    fn rejects_bad_magic_and_incompatible_version() {
        let mut bad = vec![0u8; HEADER_LEN];
        bad[0..4].copy_from_slice(b"NOPE");
        assert!(matches!(
            FrameHeader::decode(&bad),
            Err(ProtocolError::InvalidMagic(_))
        ));

        let mut bad_ver = WireFrame {
            header: FrameHeader {
                version: ProtocolVersion { major: 9, minor: 0 },
                flags: FLAG_CONTROL,
                msg_type: MessageType::Heartbeat,
                sequence: 1,
                timestamp_us: 1,
                payload_len: 0,
            },
            payload: Bytes::new(),
        }
        .encode()
        .unwrap()
        .to_vec();
        bad_ver[4..6].copy_from_slice(&9u16.to_be_bytes());
        assert!(matches!(
            FrameHeader::decode(&bad_ver),
            Err(ProtocolError::UnsupportedVersion { major: 9, minor: 0 })
        ));
    }

    #[test]
    fn audio_packet_roundtrip() {
        let pkt = AudioPacket {
            sequence: 77,
            timestamp_us: 40_000,
            dtx_silence: false,
            has_fec: true,
            sender_muted: false,
            codec: AudioCodec::Opus,
            sample_rate_hz: 48_000,
            channels: 1,
            frame_samples_per_channel: 960,
            data: Bytes::from_static(&[0xf8, 0xff, 0xfe]),
        };
        let encoded = pkt.encode_payload();
        let decoded = AudioPacket::decode_payload(77, 40_000, &encoded).unwrap();
        assert_eq!(decoded, pkt);
    }
}
