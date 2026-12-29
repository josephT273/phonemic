//! Core session state machine, authenticated handshake, encrypted streaming
//! loop, and background daemon orchestration for PhoneMic Desktop.

use chrono::{DateTime, Utc};
use phonemic_audio::{AudioEngine, AudioEngineConfig, AudioMetricsSnapshot};
use phonemic_config::{AppPaths, PhoneMicConfig};
use phonemic_discovery::run_discovery_responder;
use phonemic_platform_linux::LinuxVirtualMic;
use phonemic_protocol::{
    AudioPacket, AuthChallenge, AuthResponse, ClientHello, ControlMessage, DisconnectNotice,
    DiscoveryResponse, ErrorReport, FrameHeader, HeartbeatAck, MessageType, MuteState,
    PairChallenge, PairConfirm, PairReject, PairRequest, ProtocolError, ProtocolVersion,
    ServerHello, SessionAccept, SessionNegotiate, TransportAck, TransportKind, WireFrame,
    ANDROID_APP_ID, FLAG_AUDIO, FLAG_CONTROL, FLAG_ENCRYPTED,
};
use phonemic_security::{
    key_fingerprint, random_bytes_32, random_hex_32, verify_signature_hex, EphemeralExchange,
    IdentityKeyPair, PairedDevice, SecurityError, SessionCipher, TrustStore,
};
use phonemic_transport::{
    default_wifi_bind_addr, ReceiverListener, TcpFrameTransport, TransportConnection,
    TransportError,
};
use serde::{Deserialize, Serialize};
use std::fs;
use std::net::SocketAddr;
use std::path::Path;
use std::sync::Arc;
use std::time::{Duration, SystemTime, UNIX_EPOCH};
use thiserror::Error;
use tokio::io::{AsyncBufReadExt, AsyncReadExt, AsyncWriteExt, BufReader};
use tokio::net::{TcpListener, TcpStream};
use tokio::sync::{watch, Mutex, RwLock};

/// Maximum size of one control request line. Guards the daemon against oversized input.
const CONTROL_MAX_LINE_BYTES: u64 = 8 * 1024;
/// Timeout for one local control round trip.
const CONTROL_TIMEOUT: Duration = Duration::from_secs(3);
use uuid::Uuid;

#[derive(Debug, Error)]
pub enum CoreError {
    #[error("transport error: {0}")]
    Transport(#[from] TransportError),

    #[error("protocol error: {0}")]
    Protocol(#[from] ProtocolError),

    #[error("security error: {0}")]
    Security(#[from] SecurityError),

    #[error("audio error: {0}")]
    Audio(#[from] phonemic_audio::AudioEngineError),

    #[error("linux virtual microphone error: {0}")]
    LinuxAudio(#[from] phonemic_platform_linux::LinuxAudioError),

    #[error("handshake rejected: {0}")]
    HandshakeRejected(String),

    #[error("I/O error: {0}")]
    Io(#[from] std::io::Error),

    #[error("daemon control error: {0}")]
    Control(String),
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct RuntimeState {
    pub pid: u32,
    pub running: bool,
    pub started_at: DateTime<Utc>,
    pub listen_addr: String,
    pub control_addr: String,
    pub active_transport: Option<TransportKind>,
    pub connected_device_id: Option<Uuid>,
    pub connected_device_name: Option<String>,
    pub virtual_mic_active: bool,
    pub virtual_mic_name: String,
    pub virtual_mic_note: String,
    pub audio_metrics: Option<AudioMetricsSnapshot>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(tag = "cmd", rename_all = "snake_case")]
pub enum DaemonCommand {
    Status,
    Stop,
    Mute { muted: bool },
    SetVolume { volume: f32 },
    Disconnect,
}

/// Envelope for one control request. The token proves the caller can read the daemon's
/// private token file, which only the local user account can do.
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct ControlRequest {
    pub token: String,
    pub command: DaemonCommand,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct DaemonReply {
    pub ok: bool,
    pub message: String,
    #[serde(default)]
    pub code: String,
    pub state: Option<RuntimeState>,
}

pub fn now_us() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .unwrap_or_default()
        .as_micros() as u64
}

pub fn build_control_frame(
    msg: &ControlMessage,
    seq: u64,
    cipher: Option<&SessionCipher>,
) -> Result<WireFrame, CoreError> {
    let plaintext = msg.to_json_bytes()?;
    if let Some(c) = cipher {
        let mut header = FrameHeader {
            version: ProtocolVersion::default(),
            flags: FLAG_CONTROL | FLAG_ENCRYPTED,
            msg_type: msg.message_type(),
            sequence: seq,
            timestamp_us: now_us(),
            payload_len: (plaintext.len() + 16) as u32,
        };
        let aad = header.to_aad();
        let ct = c.encrypt(seq, &aad, &plaintext)?;
        header.payload_len = ct.len() as u32;
        Ok(WireFrame {
            header,
            payload: bytes::Bytes::from(ct),
        })
    } else {
        Ok(WireFrame {
            header: FrameHeader {
                version: ProtocolVersion::default(),
                flags: FLAG_CONTROL,
                msg_type: msg.message_type(),
                sequence: seq,
                timestamp_us: now_us(),
                payload_len: plaintext.len() as u32,
            },
            payload: plaintext,
        })
    }
}

pub fn decode_control_frame(
    frame: &WireFrame,
    cipher: Option<&mut SessionCipher>,
) -> Result<ControlMessage, CoreError> {
    let is_enc = (frame.header.flags & FLAG_ENCRYPTED) != 0;
    if is_enc {
        let c = cipher.ok_or_else(|| {
            CoreError::HandshakeRejected(
                "received encrypted frame before session established".into(),
            )
        })?;
        let aad = frame.header.to_aad();
        let pt = c.decrypt(frame.header.sequence, &aad, &frame.payload)?;
        Ok(ControlMessage::from_json_bytes(&pt)?)
    } else {
        if cipher.is_some() {
            return Err(CoreError::HandshakeRejected(
                "plaintext frame rejected after session encryption activated".into(),
            ));
        }
        Ok(ControlMessage::from_json_bytes(&frame.payload)?)
    }
}

pub struct AuthenticatedSession {
    pub peer_device_id: Uuid,
    pub peer_device_name: String,
    pub transport: TransportKind,
    pub cipher: SessionCipher,
    pub negotiated: SessionAccept,
}

/// Server-side (desktop receiver) authenticated handshake + pairing + session negotiation.
pub async fn perform_receiver_handshake<T: TransportConnection>(
    conn: &mut T,
    cfg: &PhoneMicConfig,
    trust_store: Arc<Mutex<TrustStore>>,
    allow_pairing: bool,
) -> Result<AuthenticatedSession, CoreError> {
    perform_receiver_handshake_with_confirm(conn, cfg, trust_store, allow_pairing, |_| true).await
}

/// Server-side handshake with explicit desktop-side SAS confirmation callback.
pub async fn perform_receiver_handshake_with_confirm<T, F>(
    conn: &mut T,
    cfg: &PhoneMicConfig,
    trust_store: Arc<Mutex<TrustStore>>,
    allow_pairing: bool,
    confirm_sas: F,
) -> Result<AuthenticatedSession, CoreError>
where
    T: TransportConnection,
    F: FnOnce(&str) -> bool,
{
    let mut seq = 1u64;
    let first = conn.recv_frame().await?;
    let ControlMessage::ClientHello(hello) = decode_control_frame(&first, None)? else {
        return Err(CoreError::HandshakeRejected("expected ClientHello".into()));
    };

    if hello.app_id != ANDROID_APP_ID {
        return Err(CoreError::HandshakeRejected(format!(
            "unexpected application id: {}",
            hello.app_id
        )));
    }
    if !hello
        .version
        .is_compatible_with(&ProtocolVersion::default())
    {
        return Err(CoreError::Protocol(ProtocolError::UnsupportedVersion {
            major: hello.version.major,
            minor: hello.version.minor,
        }));
    }

    let (receiver_id, receiver_identity, already_paired) = {
        let store = trust_store.lock().await;
        (
            store.receiver_id(),
            store.receiver_identity()?,
            store.is_trusted(&hello.device_id),
        )
    };

    let server_nonce = random_bytes_32();
    let server_nonce_hex = hex::encode(server_nonce);
    let client_nonce = hex::decode(&hello.client_nonce_hex)
        .map_err(|e| CoreError::Security(SecurityError::InvalidHex(e)))?;

    let eph = EphemeralExchange::new();
    let eph_pub_hex = eph.public_hex();

    let server_hello = ControlMessage::ServerHello(ServerHello {
        version: ProtocolVersion::default(),
        receiver_id,
        receiver_name: cfg.general.receiver_name.clone(),
        os_family: std::env::consts::OS.to_string(),
        transport: hello.transport,
        identity_pubkey_hex: receiver_identity.public_key_hex(),
        ephemeral_x25519_hex: eph_pub_hex,
        server_nonce_hex: server_nonce_hex.clone(),
        paired: already_paired,
    });
    conn.send_frame(&build_control_frame(&server_hello, seq, None)?)
        .await?;
    seq += 1;

    let session_keys = eph.complete(
        &hello.ephemeral_x25519_hex,
        &client_nonce,
        &server_nonce,
        true,
    )?;
    let sas_code = session_keys.sas_code.clone();

    // Pairing if not yet trusted
    let peer_pubkey_hex = if already_paired {
        let store = trust_store.lock().await;
        let trusted = store
            .get(&hello.device_id)
            .ok_or(SecurityError::UntrustedDevice(hello.device_id))?
            .identity_pubkey_hex
            .clone();
        if hello.identity_pubkey_hex != trusted {
            return Err(CoreError::HandshakeRejected(
                "identity_pubkey_hex mismatch for paired device".into(),
            ));
        }
        trusted
    } else {
        if !allow_pairing {
            let reject = ControlMessage::PairReject(PairReject {
                reason: "receiver is not in pairing mode; run `phonemic pair`".into(),
            });
            let _ = conn
                .send_frame(&build_control_frame(&reject, seq, None)?)
                .await;
            return Err(CoreError::Security(SecurityError::UntrustedDevice(
                hello.device_id,
            )));
        }
        let req_frame = conn.recv_frame().await?;
        let ControlMessage::PairRequest(req) = decode_control_frame(&req_frame, None)? else {
            return Err(CoreError::HandshakeRejected("expected PairRequest".into()));
        };
        if req.device_id != hello.device_id || req.identity_pubkey_hex != hello.identity_pubkey_hex
        {
            let reject = ControlMessage::PairReject(PairReject {
                reason: "pairing identity does not match ClientHello".into(),
            });
            let _ = conn
                .send_frame(&build_control_frame(&reject, seq, None)?)
                .await;
            return Err(CoreError::HandshakeRejected(
                "PairRequest identity mismatch with ClientHello".into(),
            ));
        }
        let sign_payload = format!("{}:{}:{}", req.device_id, req.device_name, server_nonce_hex);
        verify_signature_hex(
            &req.identity_pubkey_hex,
            sign_payload.as_bytes(),
            &req.signature_hex,
        )?;

        let challenge_nonce = random_hex_32();
        let challenge = ControlMessage::PairChallenge(PairChallenge {
            challenge_nonce_hex: challenge_nonce.clone(),
            sas_code: sas_code.clone(),
            expires_in_secs: 60,
        });
        conn.send_frame(&build_control_frame(&challenge, seq, None)?)
            .await?;
        seq += 1;

        let confirm_frame = conn.recv_frame().await?;
        let ControlMessage::PairConfirm(confirm) = decode_control_frame(&confirm_frame, None)?
        else {
            return Err(CoreError::HandshakeRejected("expected PairConfirm".into()));
        };
        if confirm.device_id != hello.device_id {
            let reject = ControlMessage::PairReject(PairReject {
                reason: "device_id mismatch in PairConfirm".into(),
            });
            let _ = conn
                .send_frame(&build_control_frame(&reject, seq, None)?)
                .await;
            return Err(CoreError::HandshakeRejected(
                "PairConfirm device_id mismatch".into(),
            ));
        }
        if !confirm.user_confirmed
            || confirm.challenge_nonce_hex != challenge_nonce
            || !confirm_sas(&sas_code)
        {
            let reject = ControlMessage::PairReject(PairReject {
                reason: "pairing confirmation declined or nonce mismatch".into(),
            });
            let _ = conn
                .send_frame(&build_control_frame(&reject, seq, None)?)
                .await;
            return Err(CoreError::HandshakeRejected("pairing rejected".into()));
        }
        verify_signature_hex(
            &req.identity_pubkey_hex,
            challenge_nonce.as_bytes(),
            &confirm.signature_hex,
        )?;

        let paired = PairedDevice {
            device_id: req.device_id,
            device_name: req.device_name.clone(),
            identity_pubkey_hex: req.identity_pubkey_hex.clone(),
            fingerprint: key_fingerprint(&req.identity_pubkey_hex),
            paired_at: Utc::now(),
            last_seen_at: Some(Utc::now()),
            last_transport: Some(hello.transport),
            last_address: Some(conn.peer_label()),
        };
        trust_store.lock().await.upsert_paired(paired)?;
        req.identity_pubkey_hex
    };

    // Mutual authentication challenge-response
    let auth_nonce = random_hex_32();
    let auth_chal = ControlMessage::AuthChallenge(AuthChallenge {
        challenge_nonce_hex: auth_nonce.clone(),
    });
    conn.send_frame(&build_control_frame(&auth_chal, seq, None)?)
        .await?;
    seq += 1;

    let auth_resp_frame = conn.recv_frame().await?;
    let ControlMessage::AuthResponse(auth_resp) = decode_control_frame(&auth_resp_frame, None)?
    else {
        return Err(CoreError::HandshakeRejected("expected AuthResponse".into()));
    };
    if auth_resp.device_id != hello.device_id {
        return Err(CoreError::HandshakeRejected(
            "device_id mismatch in AuthResponse".into(),
        ));
    }
    let auth_signed_msg = format!("{auth_nonce}:{server_nonce_hex}");
    verify_signature_hex(
        &peer_pubkey_hex,
        auth_signed_msg.as_bytes(),
        &auth_resp.signature_hex,
    )?;

    // Switch to encrypted AEAD channel
    let mut cipher = SessionCipher::new(&session_keys, true);

    let neg_frame = conn.recv_frame().await?;
    let ControlMessage::SessionNegotiate(neg) =
        decode_control_frame(&neg_frame, Some(&mut cipher))?
    else {
        return Err(CoreError::HandshakeRejected(
            "expected encrypted SessionNegotiate".into(),
        ));
    };

    let accept = SessionAccept {
        negotiated_audio: neg.desired_audio,
        target_jitter_ms: neg.target_jitter_ms.clamp(10, 120),
        active_transport: conn.kind(),
        session_id: Uuid::new_v4(),
    };
    let accept_msg = ControlMessage::SessionAccept(accept.clone());
    conn.send_frame(&build_control_frame(&accept_msg, seq, Some(&cipher))?)
        .await?;

    Ok(AuthenticatedSession {
        peer_device_id: hello.device_id,
        peer_device_name: hello.device_name,
        transport: conn.kind(),
        cipher,
        negotiated: accept,
    })
}

/// Client-side (Android sender emulator / test harness) handshake used in automated
/// protocol & transport verification tests.
pub async fn perform_sender_handshake<T: TransportConnection>(
    conn: &mut T,
    device_id: Uuid,
    device_name: &str,
    identity: &IdentityKeyPair,
    session_negotiate: SessionNegotiate,
) -> Result<SessionCipher, CoreError> {
    let mut seq = 1u64;
    let client_nonce = random_bytes_32();
    let eph = EphemeralExchange::new();
    let hello = ControlMessage::ClientHello(ClientHello {
        version: ProtocolVersion::default(),
        device_id,
        device_name: device_name.to_string(),
        app_id: ANDROID_APP_ID.to_string(),
        transport: conn.kind(),
        identity_pubkey_hex: identity.public_key_hex(),
        ephemeral_x25519_hex: eph.public_hex(),
        client_nonce_hex: hex::encode(client_nonce),
    });
    conn.send_frame(&build_control_frame(&hello, seq, None)?)
        .await?;
    seq += 1;

    let sh_frame = conn.recv_frame().await?;
    let ControlMessage::ServerHello(sh) = decode_control_frame(&sh_frame, None)? else {
        return Err(CoreError::HandshakeRejected("expected ServerHello".into()));
    };
    let server_nonce = hex::decode(&sh.server_nonce_hex)
        .map_err(|e| CoreError::Security(SecurityError::InvalidHex(e)))?;
    let keys = eph.complete(
        &sh.ephemeral_x25519_hex,
        &client_nonce,
        &server_nonce,
        false,
    )?;

    if !sh.paired {
        let sign_payload = format!("{}:{}:{}", device_id, device_name, sh.server_nonce_hex);
        let req = ControlMessage::PairRequest(PairRequest {
            device_id,
            device_name: device_name.to_string(),
            identity_pubkey_hex: identity.public_key_hex(),
            signature_hex: identity.sign_hex(sign_payload.as_bytes()),
        });
        conn.send_frame(&build_control_frame(&req, seq, None)?)
            .await?;
        seq += 1;

        let pc_frame = conn.recv_frame().await?;
        let ControlMessage::PairChallenge(pc) = decode_control_frame(&pc_frame, None)? else {
            return Err(CoreError::HandshakeRejected(
                "expected PairChallenge".into(),
            ));
        };
        let confirm = ControlMessage::PairConfirm(PairConfirm {
            device_id,
            challenge_nonce_hex: pc.challenge_nonce_hex.clone(),
            signature_hex: identity.sign_hex(pc.challenge_nonce_hex.as_bytes()),
            user_confirmed: true,
        });
        conn.send_frame(&build_control_frame(&confirm, seq, None)?)
            .await?;
        seq += 1;
    }

    let ac_frame = conn.recv_frame().await?;
    let ControlMessage::AuthChallenge(ac) = decode_control_frame(&ac_frame, None)? else {
        return Err(CoreError::HandshakeRejected(
            "expected AuthChallenge".into(),
        ));
    };
    let auth_msg = format!("{}:{}", ac.challenge_nonce_hex, sh.server_nonce_hex);
    let auth_resp = ControlMessage::AuthResponse(AuthResponse {
        device_id,
        signature_hex: identity.sign_hex(auth_msg.as_bytes()),
    });
    conn.send_frame(&build_control_frame(&auth_resp, seq, None)?)
        .await?;
    seq += 1;

    let mut cipher = SessionCipher::new(&keys, false);
    let neg_msg = ControlMessage::SessionNegotiate(session_negotiate);
    conn.send_frame(&build_control_frame(&neg_msg, seq, Some(&cipher))?)
        .await?;

    let sa_frame = conn.recv_frame().await?;
    let ControlMessage::SessionAccept(_) = decode_control_frame(&sa_frame, Some(&mut cipher))?
    else {
        return Err(CoreError::HandshakeRejected(
            "expected SessionAccept".into(),
        ));
    };

    Ok(cipher)
}

pub fn build_encrypted_audio_frame(
    packet: &AudioPacket,
    cipher: &SessionCipher,
) -> Result<WireFrame, CoreError> {
    let payload_pt = packet.encode_payload();
    let mut header = FrameHeader {
        version: ProtocolVersion::default(),
        flags: FLAG_AUDIO | FLAG_ENCRYPTED,
        msg_type: MessageType::AudioFrame,
        sequence: packet.sequence,
        timestamp_us: packet.timestamp_us,
        payload_len: (payload_pt.len() + 16) as u32,
    };
    let aad = header.to_aad();
    let ct = cipher.encrypt(packet.sequence, &aad, &payload_pt)?;
    header.payload_len = ct.len() as u32;
    Ok(WireFrame {
        header,
        payload: bytes::Bytes::from(ct),
    })
}

pub fn decode_encrypted_audio_frame(
    frame: &WireFrame,
    cipher: &mut SessionCipher,
) -> Result<AudioPacket, CoreError> {
    if (frame.header.flags & FLAG_ENCRYPTED) == 0 {
        return Err(CoreError::HandshakeRejected(
            "unencrypted audio frames are strictly prohibited".into(),
        ));
    }
    let aad = frame.header.to_aad();
    let pt = cipher.decrypt(frame.header.sequence, &aad, &frame.payload)?;
    Ok(AudioPacket::decode_payload(
        frame.header.sequence,
        frame.header.timestamp_us,
        &pt,
    )?)
}

/// Active virtual microphone sink wrapper across platforms.
enum PlatformVirtualMicSink {
    Linux(LinuxVirtualMic),
    Unavailable { reason: String },
}

impl PlatformVirtualMicSink {
    fn open(cfg: &PhoneMicConfig) -> Self {
        #[cfg(target_os = "linux")]
        {
            match LinuxVirtualMic::create(
                &cfg.audio.virtual_device_name,
                cfg.audio.sample_rate_hz,
                cfg.audio.channels,
                cfg.audio.set_as_default_source,
                cfg.audio.restore_previous_default_source,
            ) {
                Ok(mic) => PlatformVirtualMicSink::Linux(mic),
                Err(e) => PlatformVirtualMicSink::Unavailable {
                    reason: e.to_string(),
                },
            }
        }
        #[cfg(not(target_os = "linux"))]
        {
            let _ = cfg;
            PlatformVirtualMicSink::Unavailable {
                reason: format!(
                    "OS '{}' virtual microphone driver integration requires native driver installation (see docs/installation)",
                    std::env::consts::OS
                ),
            }
        }
    }

    fn is_active(&self) -> bool {
        matches!(self, PlatformVirtualMicSink::Linux(_))
    }

    fn note(&self) -> String {
        match self {
            PlatformVirtualMicSink::Linux(m) => {
                format!(
                    "Active PipeWire-Pulse/PulseAudio source '{}'",
                    m.source_name
                )
            }
            PlatformVirtualMicSink::Unavailable { reason } => reason.clone(),
        }
    }

    fn write_pcm(&mut self, samples: &[f32]) {
        if let PlatformVirtualMicSink::Linux(mic) = self {
            let _ = mic.write_pcm_f32(samples);
        }
    }

    fn set_muted(&self, muted: bool) {
        if let PlatformVirtualMicSink::Linux(mic) = self {
            let _ = mic.set_system_mute(muted);
        }
    }

    fn set_volume(&self, volume: f32) {
        if let PlatformVirtualMicSink::Linux(mic) = self {
            let _ = mic.set_system_volume(volume);
        }
    }

    fn shutdown(&mut self) {
        if let PlatformVirtualMicSink::Linux(mic) = self {
            mic.shutdown();
        }
    }
}

/// Run the background PhoneMic receiver daemon until stopped.
pub async fn run_receiver_daemon(
    cfg: PhoneMicConfig,
    paths: AppPaths,
    allow_pairing: bool,
) -> Result<(), CoreError> {
    let trust_store = Arc::new(Mutex::new(TrustStore::load_or_init(
        &paths.trust_store_file,
    )?));
    let listen_addr: SocketAddr =
        format!("{}:{}", cfg.network.listen_host, cfg.network.listen_port)
            .parse()
            .unwrap_or_else(|_| default_wifi_bind_addr(cfg.network.listen_port));
    let listener = ReceiverListener::bind(listen_addr).await?;
    let actual_listen = listener.local_addr()?;

    let ctrl_listener = TcpListener::bind("127.0.0.1:0").await?;
    let ctrl_addr = ctrl_listener.local_addr()?;

    // Loopback binding plus a user-only token file keeps the control plane local and
    // readable only by the account that runs the receiver.
    let control_token = Arc::new(random_hex_32());
    if let Err(err) = write_control_token(&paths.control_token_file, &control_token) {
        tracing::warn!(error = %err, "unable to write control token file");
        return Err(CoreError::Control(format!(
            "unable to write control token file: {err}"
        )));
    }

    let engine = Arc::new(Mutex::new(AudioEngine::new(AudioEngineConfig {
        output_sample_rate_hz: cfg.audio.sample_rate_hz,
        output_channels: cfg.audio.channels,
        frame_duration_ms: cfg.audio.frame_duration_ms,
        min_jitter_ms: 10,
        target_jitter_ms: cfg.audio.target_jitter_ms,
        max_jitter_ms: cfg.audio.max_jitter_ms,
        initial_volume: cfg.audio.volume,
        initial_muted: cfg.audio.muted,
    })?));

    let sink = Arc::new(Mutex::new(PlatformVirtualMicSink::open(&cfg)));
    let (vmic_active, vmic_note) = {
        let s = sink.lock().await;
        (s.is_active(), s.note())
    };

    let state = Arc::new(RwLock::new(RuntimeState {
        pid: std::process::id(),
        running: true,
        started_at: Utc::now(),
        listen_addr: actual_listen.to_string(),
        control_addr: ctrl_addr.to_string(),
        active_transport: None,
        connected_device_id: None,
        connected_device_name: None,
        virtual_mic_active: vmic_active,
        virtual_mic_name: cfg.audio.virtual_device_name.clone(),
        virtual_mic_note: vmic_note,
        audio_metrics: None,
    }));

    if let Some(parent) = paths.pid_file.parent() {
        let _ = fs::create_dir_all(parent);
    }
    let _ = fs::write(&paths.pid_file, std::process::id().to_string());
    persist_state(&paths, &*state.read().await);

    let (shutdown_tx, mut shutdown_rx) = watch::channel(false);
    let (disconnect_tx, _) = watch::channel(false);

    // Discovery responder task
    let discovery_resp = {
        let store = trust_store.lock().await;
        let id = store.receiver_identity()?;
        DiscoveryResponse {
            version: ProtocolVersion::default(),
            receiver_id: store.receiver_id(),
            receiver_name: cfg.general.receiver_name.clone(),
            os_family: std::env::consts::OS.to_string(),
            listen_port: actual_listen.port(),
            supported_transports: cfg.network.transport_priority.clone(),
            identity_pubkey_hex: id.public_key_hex(),
            requires_pairing: true,
        }
    };
    let disc_rx = shutdown_rx.clone();
    let disc_port = cfg.network.discovery_port;
    tokio::spawn(async move {
        let _ = run_discovery_responder(disc_port, discovery_resp, disc_rx).await;
    });

    // Local control IPC loop
    let ctrl_state = state.clone();
    let ctrl_engine = engine.clone();
    let ctrl_sink = sink.clone();
    let ctrl_shutdown_tx = shutdown_tx.clone();
    let ctrl_disconnect_tx = disconnect_tx.clone();
    let ctrl_token = control_token.clone();
    let mut ctrl_shutdown_rx = shutdown_rx.clone();
    tokio::spawn(async move {
        loop {
            tokio::select! {
                _ = ctrl_shutdown_rx.changed() => {
                    if *ctrl_shutdown_rx.borrow() {
                        break;
                    }
                }
                res = ctrl_listener.accept() => {
                    if let Ok((stream, _)) = res {
                        let st = ctrl_state.clone();
                        let eng = ctrl_engine.clone();
                        let sk = ctrl_sink.clone();
                        let sd = ctrl_shutdown_tx.clone();
                        let dc = ctrl_disconnect_tx.clone();
                        let token = ctrl_token.clone();
                        tokio::spawn(async move {
                            handle_control_client(stream, st, eng, sk, sd, dc, token).await;
                        });
                    }
                }
            }
        }
    });

    // Main accept loop
    loop {
        tokio::select! {
            _ = shutdown_rx.changed() => {
                if *shutdown_rx.borrow() {
                    break;
                }
            }
            _ = tokio::signal::ctrl_c() => {
                let _ = shutdown_tx.send(true);
                break;
            }
            accepted = listener.accept() => {
                match accepted {
                    Ok((mut conn, _peer)) => {
                        let _ = disconnect_tx.send(false);
                        let ctx = SessionContext {
                            cfg: &cfg,
                            trust_store: trust_store.clone(),
                            engine: engine.clone(),
                            sink: sink.clone(),
                            state: state.clone(),
                            paths: &paths,
                            allow_pairing,
                            shutdown_rx: shutdown_rx.clone(),
                            disconnect_rx: disconnect_tx.subscribe(),
                        };
                        let res = run_connection_session(&mut conn, ctx).await;
                        if let Err(err) = res {
                            tracing::warn!(error = %err, "session ended");
                        }
                        {
                            let mut s = state.write().await;
                            s.active_transport = None;
                            s.connected_device_id = None;
                            s.connected_device_name = None;
                            persist_state(&paths, &s);
                        }
                        engine.lock().await.reset();
                    }
                    Err(err) => {
                        tracing::error!(error = %err, "listener accept error");
                        tokio::time::sleep(Duration::from_millis(200)).await;
                    }
                }
            }
        }
    }

    sink.lock().await.shutdown();
    {
        let mut s = state.write().await;
        s.running = false;
        persist_state(&paths, &s);
    }
    let _ = fs::remove_file(&paths.pid_file);
    let _ = fs::remove_file(&paths.control_token_file);
    Ok(())
}

struct SessionContext<'a> {
    cfg: &'a PhoneMicConfig,
    trust_store: Arc<Mutex<TrustStore>>,
    engine: Arc<Mutex<AudioEngine>>,
    sink: Arc<Mutex<PlatformVirtualMicSink>>,
    state: Arc<RwLock<RuntimeState>>,
    paths: &'a AppPaths,
    allow_pairing: bool,
    shutdown_rx: watch::Receiver<bool>,
    disconnect_rx: watch::Receiver<bool>,
}

async fn run_connection_session(
    conn: &mut TcpFrameTransport,
    mut ctx: SessionContext<'_>,
) -> Result<(), CoreError> {
    let mut session = tokio::time::timeout(
        Duration::from_secs(60),
        perform_receiver_handshake(conn, ctx.cfg, ctx.trust_store, ctx.allow_pairing),
    )
    .await
    .map_err(|_| {
        CoreError::Transport(phonemic_transport::TransportError::Io(std::io::Error::new(
            std::io::ErrorKind::TimedOut,
            "handshake timed out",
        )))
    })??;
    {
        let mut s = ctx.state.write().await;
        s.active_transport = Some(session.transport);
        s.connected_device_id = Some(session.peer_device_id);
        s.connected_device_name = Some(session.peer_device_name.clone());
        persist_state(ctx.paths, &s);
    }

    let frame_ms = ctx.cfg.audio.frame_duration_ms.max(5) as u64;
    let mut tick = tokio::time::interval(Duration::from_millis(frame_ms));
    let mut tx_seq = 100u64;

    loop {
        tokio::select! {
            _ = ctx.shutdown_rx.changed() => {
                if *ctx.shutdown_rx.borrow() {
                    let disc = ControlMessage::Disconnect(DisconnectNotice {
                        reason: "receiver shutting down".into(),
                    });
                    let _ = conn.send_frame(&build_control_frame(&disc, tx_seq, Some(&session.cipher))?).await;
                    break;
                }
            }
            _ = ctx.disconnect_rx.changed() => {
                if *ctx.disconnect_rx.borrow() {
                    let disc = ControlMessage::Disconnect(DisconnectNotice {
                        reason: "disconnected by desktop CLI".into(),
                    });
                    let _ = conn.send_frame(&build_control_frame(&disc, tx_seq, Some(&session.cipher))?).await;
                    break;
                }
            }
            _ = tick.tick() => {
                let pcm = ctx.engine.lock().await.pull_output_frame()?;
                ctx.sink.lock().await.write_pcm(&pcm);
                let snap = ctx.engine.lock().await.metrics_snapshot();
                ctx.state.write().await.audio_metrics = Some(snap);
            }
            frame_res = conn.recv_frame() => {
                let frame = frame_res?;
                match frame.header.msg_type {
                    MessageType::AudioFrame => {
                        let pkt = decode_encrypted_audio_frame(&frame, &mut session.cipher)?;
                        ctx.engine.lock().await.push_packet(pkt);
                    }
                    MessageType::Heartbeat => {
                        if let ControlMessage::Heartbeat(hb) = decode_control_frame(&frame, Some(&mut session.cipher))? {
                            let snap = ctx.engine.lock().await.metrics_snapshot();
                            let ack = ControlMessage::HeartbeatAck(HeartbeatAck {
                                echoed_sent_at_us: hb.sent_at_us,
                                receiver_time_us: now_us(),
                                jitter_ms: snap.jitter_ms.round() as u16,
                                underruns: snap.underruns,
                            });
                            conn.send_frame(&build_control_frame(&ack, tx_seq, Some(&session.cipher))?).await?;
                            tx_seq += 1;
                        }
                    }
                    MessageType::MuteState => {
                        if let ControlMessage::MuteState(MuteState { muted, .. }) =
                            decode_control_frame(&frame, Some(&mut session.cipher))?
                        {
                            ctx.engine.lock().await.set_muted(muted);
                            ctx.sink.lock().await.set_muted(muted);
                        }
                    }
                    MessageType::TransportSwitch => {
                        if let ControlMessage::TransportSwitch(sw) =
                            decode_control_frame(&frame, Some(&mut session.cipher))?
                        {
                            let ack = ControlMessage::TransportAck(TransportAck {
                                active_transport: sw.target_transport,
                                accepted: true,
                                detail: Some("transport switch acknowledged".into()),
                            });
                            conn.send_frame(&build_control_frame(&ack, tx_seq, Some(&session.cipher))?).await?;
                            tx_seq += 1;
                            ctx.state.write().await.active_transport = Some(sw.target_transport);
                        }
                    }
                    MessageType::Disconnect => {
                        break;
                    }
                    MessageType::ErrorReport => {
                        if let ControlMessage::ErrorReport(ErrorReport { message, fatal, .. }) =
                            decode_control_frame(&frame, Some(&mut session.cipher))?
                        {
                            tracing::warn!(fatal, "sender reported error: {message}");
                            if fatal {
                                break;
                            }
                        }
                    }
                    _ => {}
                }
            }
        }
    }

    Ok(())
}

async fn handle_control_client(
    stream: TcpStream,
    state: Arc<RwLock<RuntimeState>>,
    engine: Arc<Mutex<AudioEngine>>,
    sink: Arc<Mutex<PlatformVirtualMicSink>>,
    shutdown_tx: watch::Sender<bool>,
    disconnect_tx: watch::Sender<bool>,
    control_token: Arc<String>,
) {
    let (reader, mut writer) = stream.into_split();
    let mut lines = BufReader::new(reader.take(CONTROL_MAX_LINE_BYTES)).lines();
    let reply = match lines.next_line().await {
        Ok(Some(line)) => match serde_json::from_str::<ControlRequest>(&line) {
            Ok(req) if tokens_match(&control_token, &req.token) => {
                apply_control_command(
                    req.command,
                    &state,
                    &engine,
                    &sink,
                    &shutdown_tx,
                    &disconnect_tx,
                )
                .await
            }
            Ok(_) => control_error("unauthorized", "control token rejected"),
            Err(e) => control_error("invalid_request", &format!("invalid command: {e}")),
        },
        Ok(None) => control_error("invalid_request", "empty control request"),
        Err(e) => control_error(
            "invalid_request",
            &format!("unreadable control request: {e}"),
        ),
    };

    let mut payload = match serde_json::to_string(&reply) {
        Ok(json) => json,
        Err(_) => return,
    };
    payload.push('\n');
    let _ = writer.write_all(payload.as_bytes()).await;
    let _ = writer.flush().await;
}

async fn apply_control_command(
    command: DaemonCommand,
    state: &Arc<RwLock<RuntimeState>>,
    engine: &Arc<Mutex<AudioEngine>>,
    sink: &Arc<Mutex<PlatformVirtualMicSink>>,
    shutdown_tx: &watch::Sender<bool>,
    disconnect_tx: &watch::Sender<bool>,
) -> DaemonReply {
    match command {
        DaemonCommand::Status => {
            let mut st = state.read().await.clone();
            st.audio_metrics = Some(engine.lock().await.metrics_snapshot());
            DaemonReply {
                ok: true,
                message: "ok".into(),
                code: "ok".into(),
                state: Some(st),
            }
        }
        DaemonCommand::Stop => {
            let _ = shutdown_tx.send(true);
            DaemonReply {
                ok: true,
                message: "stopping daemon".into(),
                code: "ok".into(),
                state: None,
            }
        }
        DaemonCommand::Mute { muted } => {
            engine.lock().await.set_muted(muted);
            sink.lock().await.set_muted(muted);
            DaemonReply {
                ok: true,
                message: if muted { "muted" } else { "unmuted" }.into(),
                code: "ok".into(),
                state: None,
            }
        }
        DaemonCommand::SetVolume { volume } => {
            if !volume.is_finite() || !(0.0..=2.0).contains(&volume) {
                return control_error(
                    "invalid_argument",
                    "volume must be a number between 0.0 and 2.0",
                );
            }
            engine.lock().await.set_volume(volume);
            sink.lock().await.set_volume(volume);
            DaemonReply {
                ok: true,
                message: format!("volume set to {:.0}%", volume * 100.0),
                code: "ok".into(),
                state: None,
            }
        }
        DaemonCommand::Disconnect => {
            let _ = disconnect_tx.send(true);
            engine.lock().await.reset();
            DaemonReply {
                ok: true,
                message: "active session disconnected".into(),
                code: "ok".into(),
                state: None,
            }
        }
    }
}

fn control_error(code: &str, message: &str) -> DaemonReply {
    DaemonReply {
        ok: false,
        message: message.to_string(),
        code: code.to_string(),
        state: None,
    }
}

/// Compare secrets without an early exit, so timing does not leak a prefix match.
fn tokens_match(expected: &str, provided: &str) -> bool {
    let a = expected.as_bytes();
    let b = provided.as_bytes();
    if a.len() != b.len() {
        return false;
    }
    let mut diff = 0u8;
    for (x, y) in a.iter().zip(b.iter()) {
        diff |= x ^ y;
    }
    diff == 0
}

fn write_control_token(path: &Path, token: &str) -> std::io::Result<()> {
    use std::io::Write;
    if let Some(parent) = path.parent() {
        fs::create_dir_all(parent)?;
    }
    let mut options = fs::OpenOptions::new();
    options.write(true).create(true).truncate(true);
    #[cfg(unix)]
    {
        use std::os::unix::fs::OpenOptionsExt;
        options.mode(0o600);
    }
    let mut file = options.open(path)?;
    file.write_all(token.as_bytes())?;
    file.write_all(b"\n")?;
    file.sync_all()?;
    #[cfg(unix)]
    {
        use std::os::unix::fs::PermissionsExt;
        let _ = fs::set_permissions(path, fs::Permissions::from_mode(0o600));
    }
    Ok(())
}

fn persist_state(paths: &AppPaths, state: &RuntimeState) {
    if let Some(parent) = paths.state_file.parent() {
        let _ = fs::create_dir_all(parent);
    }
    if let Ok(json) = serde_json::to_string_pretty(state) {
        let _ = fs::write(&paths.state_file, json);
    }
}

pub fn read_runtime_state(paths: &AppPaths) -> Option<RuntimeState> {
    let raw = fs::read_to_string(&paths.state_file).ok()?;
    serde_json::from_str(&raw).ok()
}

/// Read the local control token written by the running daemon.
pub fn read_control_token(paths: &AppPaths) -> Result<String, CoreError> {
    let raw = fs::read_to_string(&paths.control_token_file).map_err(|e| {
        CoreError::Control(format!(
            "control token unavailable ({}): {e}",
            paths.control_token_file.display()
        ))
    })?;
    let token = raw.trim().to_string();
    if token.is_empty() {
        return Err(CoreError::Control("control token file is empty".into()));
    }
    Ok(token)
}

/// Send one command to the local daemon. Every step is bounded by a timeout, so a
/// wedged daemon can never block the caller (GUI or CLI) forever.
pub async fn send_daemon_command(
    paths: &AppPaths,
    cmd: DaemonCommand,
) -> Result<DaemonReply, CoreError> {
    let st = read_runtime_state(paths)
        .filter(|s| s.running)
        .ok_or_else(|| CoreError::Control("phonemic daemon is not running".into()))?;

    // Current daemons write a control token. Older daemons (before the token) do
    // not, and expect the bare command. Fall back to that so a receiver started
    // from a terminal with an older CLI can still be managed and stopped here.
    let mut payload = if paths.control_token_file.exists() {
        let token = read_control_token(paths)?;
        let request = ControlRequest {
            token,
            command: cmd,
        };
        serde_json::to_string(&request).map_err(|e| CoreError::Control(e.to_string()))?
    } else {
        serde_json::to_string(&cmd).map_err(|e| CoreError::Control(e.to_string()))?
    };
    payload.push('\n');

    let mut stream = tokio::time::timeout(CONTROL_TIMEOUT, TcpStream::connect(&st.control_addr))
        .await
        .map_err(|_| CoreError::Control("timed out connecting to the daemon".into()))??;

    let line = tokio::time::timeout(CONTROL_TIMEOUT, async {
        stream.write_all(payload.as_bytes()).await?;
        stream.flush().await?;
        let mut line = String::new();
        let mut reader = BufReader::new(stream.take(CONTROL_MAX_LINE_BYTES));
        reader.read_line(&mut line).await?;
        Ok::<String, std::io::Error>(line)
    })
    .await
    .map_err(|_| CoreError::Control("timed out waiting for the daemon reply".into()))??;

    if line.trim().is_empty() {
        return Err(CoreError::Control("daemon closed the connection".into()));
    }
    serde_json::from_str::<DaemonReply>(&line)
        .map_err(|e| CoreError::Control(format!("malformed daemon reply: {e}")))
}

#[cfg(test)]
mod tests {
    use super::*;
    use phonemic_codec::AudioEncoder;
    use phonemic_protocol::{AudioCodec, AudioFormatSpec};
    use phonemic_transport::ReceiverListener;

    #[test]
    fn control_tokens_must_match_exactly() {
        assert!(tokens_match("abc123", "abc123"));
        assert!(!tokens_match("abc123", "abc124"));
        assert!(!tokens_match("abc123", "abc12"));
        assert!(!tokens_match("abc123", ""));
    }

    #[test]
    fn control_token_file_is_owner_only() {
        let dir = std::env::temp_dir().join(format!("phonemic_token_{}", Uuid::new_v4()));
        let paths = AppPaths::from_root(&dir);
        write_control_token(&paths.control_token_file, "secret-token").unwrap();
        assert_eq!(read_control_token(&paths).unwrap(), "secret-token");
        #[cfg(unix)]
        {
            use std::os::unix::fs::PermissionsExt;
            let mode = fs::metadata(&paths.control_token_file)
                .unwrap()
                .permissions()
                .mode();
            assert_eq!(mode & 0o077, 0);
        }
        let _ = fs::remove_dir_all(&dir);
    }

    #[tokio::test]
    async fn end_to_end_authenticated_encrypted_audio_session() {
        let tmp = std::env::temp_dir().join(format!("phonemic_e2e_{}", Uuid::new_v4()));
        let paths = AppPaths::from_root(&tmp);
        let cfg = PhoneMicConfig::default();
        let store = Arc::new(Mutex::new(
            TrustStore::load_or_init(&paths.trust_store_file).unwrap(),
        ));

        let listener = ReceiverListener::bind("127.0.0.1:0".parse().unwrap())
            .await
            .unwrap();
        let addr = listener.local_addr().unwrap();

        let store_srv = store.clone();
        let cfg_srv = cfg.clone();
        let srv_handle = tokio::spawn(async move {
            let (mut conn, _) = listener.accept().await.unwrap();
            let mut session = perform_receiver_handshake(&mut conn, &cfg_srv, store_srv, true)
                .await
                .unwrap();

            let mut engine = AudioEngine::new(AudioEngineConfig::default()).unwrap();
            for _ in 0..3 {
                let frame = conn.recv_frame().await.unwrap();
                let pkt = decode_encrypted_audio_frame(&frame, &mut session.cipher).unwrap();
                engine.push_packet(pkt);
            }
            for _ in 0..3 {
                let pcm = engine.pull_output_frame().unwrap();
                assert_eq!(pcm.len(), 960);
            }
            engine.metrics_snapshot()
        });

        let android_id = Uuid::new_v4();
        let android_kp = IdentityKeyPair::generate();
        let mut client = TcpFrameTransport::connect(TransportKind::Usb, addr)
            .await
            .unwrap();
        let client_cipher = perform_sender_handshake(
            &mut client,
            android_id,
            "Pixel-8-Pro",
            &android_kp,
            SessionNegotiate {
                desired_audio: AudioFormatSpec::default(),
                target_jitter_ms: 20,
                preferred_transport: TransportKind::Usb,
            },
        )
        .await
        .unwrap();

        let mut enc = AudioEncoder::new(AudioCodec::Opus, 48_000, 1, 48_000, true).unwrap();
        let tone: Vec<f32> = (0..960).map(|i| (i as f32 * 0.04).sin() * 0.4).collect();
        for seq in 1..=3u64 {
            let encoded = enc.encode(&tone, 960).unwrap();
            let pkt = AudioPacket {
                sequence: seq,
                timestamp_us: seq * 20_000,
                dtx_silence: false,
                has_fec: true,
                sender_muted: false,
                codec: AudioCodec::Opus,
                sample_rate_hz: 48_000,
                channels: 1,
                frame_samples_per_channel: 960,
                data: bytes::Bytes::from(encoded),
            };
            let wf = build_encrypted_audio_frame(&pkt, &client_cipher).unwrap();
            client.send_frame(&wf).await.unwrap();
        }

        let snap = srv_handle.await.unwrap();
        assert_eq!(snap.packets_decoded, 3);
        assert!(store.lock().await.is_trusted(&android_id));
        let _ = fs::remove_dir_all(&tmp);
    }
}
