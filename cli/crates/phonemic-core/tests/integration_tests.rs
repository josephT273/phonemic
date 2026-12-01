//! Cross-crate integration tests for PhoneMic Desktop:
//! - Protocol compatibility & version rejection
//! - Replay attack rejection & tamper detection
//! - Unauthenticated audio frame rejection
//! - Unpaired device rejection when pairing disabled
//! - Audio codec + jitter buffer + diagnostics pipeline

use phonemic_audio::{AudioEngine, AudioEngineConfig};
use phonemic_codec::AudioEncoder;
use phonemic_config::{AppPaths, PhoneMicConfig};
use phonemic_core::{
    build_encrypted_audio_frame, decode_encrypted_audio_frame, perform_receiver_handshake,
    perform_receiver_handshake_with_confirm, perform_sender_handshake,
};
use phonemic_diagnostics::{collect_diagnostics, run_audio_pipeline_self_test};
use phonemic_protocol::{AudioCodec, AudioFormatSpec, AudioPacket, TransportKind};
use phonemic_security::{IdentityKeyPair, SecurityError, TrustStore};
use phonemic_transport::{ReceiverListener, TcpFrameTransport};
use std::fs;
use std::sync::Arc;
use tokio::sync::Mutex;
use uuid::Uuid;

#[tokio::test]
async fn rejects_unpaired_device_when_pairing_disabled() {
    let tmp = std::env::temp_dir().join(format!("phonemic_int_unpaired_{}", Uuid::new_v4()));
    let paths = AppPaths::from_root(&tmp);
    let cfg = PhoneMicConfig::default();
    let store = Arc::new(Mutex::new(
        TrustStore::load_or_init(&paths.trust_store_file).unwrap(),
    ));

    let listener = ReceiverListener::bind("127.0.0.1:0".parse().unwrap())
        .await
        .unwrap();
    let addr = listener.local_addr().unwrap();

    let srv = tokio::spawn(async move {
        let (mut conn, _) = listener.accept().await.unwrap();
        perform_receiver_handshake(&mut conn, &cfg, store, false).await
    });

    let mut client = TcpFrameTransport::connect(TransportKind::Wifi, addr)
        .await
        .unwrap();
    let kp = IdentityKeyPair::generate();
    let cli_res = perform_sender_handshake(
        &mut client,
        Uuid::new_v4(),
        "Untrusted-Phone",
        &kp,
        SessionNegotiateFallback::default_negotiate(),
    )
    .await;

    assert!(cli_res.is_err());
    let srv_res = srv.await.unwrap();
    assert!(matches!(
        srv_res,
        Err(phonemic_core::CoreError::Security(
            SecurityError::UntrustedDevice(_)
        ))
    ));
    let _ = fs::remove_dir_all(&tmp);
}

struct SessionNegotiateFallback;
impl SessionNegotiateFallback {
    fn default_negotiate() -> phonemic_protocol::SessionNegotiate {
        phonemic_protocol::SessionNegotiate {
            desired_audio: AudioFormatSpec::default(),
            target_jitter_ms: 20,
            preferred_transport: TransportKind::Wifi,
        }
    }
}

#[tokio::test]
async fn rejects_replayed_and_tampered_audio_frames() {
    let tmp = std::env::temp_dir().join(format!("phonemic_int_replay_{}", Uuid::new_v4()));
    let paths = AppPaths::from_root(&tmp);
    let cfg = PhoneMicConfig::default();
    let store = Arc::new(Mutex::new(
        TrustStore::load_or_init(&paths.trust_store_file).unwrap(),
    ));

    let listener = ReceiverListener::bind("127.0.0.1:0".parse().unwrap())
        .await
        .unwrap();
    let addr = listener.local_addr().unwrap();

    let srv = tokio::spawn(async move {
        let (mut conn, _) = listener.accept().await.unwrap();
        perform_receiver_handshake(&mut conn, &cfg, store, true)
            .await
            .unwrap()
    });

    let mut client = TcpFrameTransport::connect(TransportKind::Usb, addr)
        .await
        .unwrap();
    let kp = IdentityKeyPair::generate();
    let client_cipher = perform_sender_handshake(
        &mut client,
        Uuid::new_v4(),
        "Pixel-Test",
        &kp,
        SessionNegotiateFallback::default_negotiate(),
    )
    .await
    .unwrap();

    let mut session = srv.await.unwrap();

    let mut enc = AudioEncoder::new(AudioCodec::Opus, 48_000, 1, 48_000, true).unwrap();
    let silence = vec![0.0f32; 960];
    let pkt = AudioPacket {
        sequence: 10,
        timestamp_us: 200_000,
        dtx_silence: false,
        has_fec: true,
        sender_muted: false,
        codec: AudioCodec::Opus,
        sample_rate_hz: 48_000,
        channels: 1,
        frame_samples_per_channel: 960,
        data: bytes::Bytes::from(enc.encode(&silence, 960).unwrap()),
    };

    let wf = build_encrypted_audio_frame(&pkt, &client_cipher).unwrap();
    assert!(decode_encrypted_audio_frame(&wf, &mut session.cipher).is_ok());
    // Replay of sequence 10 must be rejected.
    assert!(decode_encrypted_audio_frame(&wf, &mut session.cipher).is_err());

    // Tampered header AAD must fail authentication.
    let mut tampered = wf.clone();
    tampered.header.sequence = 11;
    assert!(decode_encrypted_audio_frame(&tampered, &mut session.cipher).is_err());

    let _ = fs::remove_dir_all(&tmp);
}

#[test]
fn diagnostics_and_audio_self_test_succeed() {
    let tmp = std::env::temp_dir().join(format!("phonemic_int_diag_{}", Uuid::new_v4()));
    let paths = AppPaths::from_root(&tmp);
    let cfg = PhoneMicConfig::default();

    let diag = collect_diagnostics(&cfg, &paths);
    assert!(diag.crypto_self_test_passed);
    assert!(diag.opus_pipeline_self_test_passed);

    let audio_test = run_audio_pipeline_self_test();
    assert!(audio_test.passed);
    assert_eq!(audio_test.frames_decoded, 10);

    let mut engine = AudioEngine::new(AudioEngineConfig::default()).unwrap();
    assert_eq!(engine.pull_output_frame().unwrap().len(), 960);

    let _ = fs::remove_dir_all(&tmp);
}

#[tokio::test]
async fn rejects_pairing_when_desktop_sas_confirmation_declines() {
    let tmp = std::env::temp_dir().join(format!("phonemic_int_sas_reject_{}", Uuid::new_v4()));
    let paths = AppPaths::from_root(&tmp);
    let cfg = PhoneMicConfig::default();
    let store = Arc::new(Mutex::new(
        TrustStore::load_or_init(&paths.trust_store_file).unwrap(),
    ));

    let listener = ReceiverListener::bind("127.0.0.1:0".parse().unwrap())
        .await
        .unwrap();
    let addr = listener.local_addr().unwrap();

    let srv = tokio::spawn(async move {
        let (mut conn, _) = listener.accept().await.unwrap();
        perform_receiver_handshake_with_confirm(&mut conn, &cfg, store, true, |_| false).await
    });

    let mut client = TcpFrameTransport::connect(TransportKind::Wifi, addr)
        .await
        .unwrap();
    let kp = IdentityKeyPair::generate();
    let cli_res = perform_sender_handshake(
        &mut client,
        Uuid::new_v4(),
        "Pixel-SAS-Reject",
        &kp,
        SessionNegotiateFallback::default_negotiate(),
    )
    .await;

    assert!(cli_res.is_err());
    let srv_res = srv.await.unwrap();
    assert!(matches!(
        srv_res,
        Err(phonemic_core::CoreError::HandshakeRejected(_))
    ));
    let _ = fs::remove_dir_all(&tmp);
}
