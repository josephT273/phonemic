//! System diagnostics, cross-platform readiness checks, and end-to-end audio/crypto self-tests.

use phonemic_audio::{AudioEngine, AudioEngineConfig};
use phonemic_codec::AudioEncoder;
use phonemic_config::{AppPaths, PhoneMicConfig};
use phonemic_platform_linux::{probe_linux_audio, LinuxAudioEnvironment};
use phonemic_platform_macos::{probe_macos_audio, MacOsAudioEnvironment};
use phonemic_platform_windows::{probe_windows_audio, WindowsAudioEnvironment};
use phonemic_protocol::{AudioCodec, AudioPacket};
use phonemic_security::{random_bytes_32, EphemeralExchange, SessionCipher, TrustStore};
use phonemic_transport::{TransportCapability, TransportManager};
use serde::{Deserialize, Serialize};

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct DiagnosticsReport {
    pub os: String,
    pub arch: String,
    pub config_path: String,
    pub trust_store_path: String,
    pub paired_device_count: usize,
    pub transports: Vec<TransportCapability>,
    pub linux_audio: LinuxAudioEnvironment,
    pub windows_audio: WindowsAudioEnvironment,
    pub macos_audio: MacOsAudioEnvironment,
    pub crypto_self_test_passed: bool,
    pub opus_pipeline_self_test_passed: bool,
    pub virtual_mic_ready_on_current_host: bool,
    pub recommendations: Vec<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct AudioSelfTestResult {
    pub passed: bool,
    pub frames_encoded: usize,
    pub frames_decoded: usize,
    pub peak_dbfs: f32,
    pub rms_dbfs: f32,
    pub clipping_events: u64,
    pub note: String,
}

pub fn run_audio_pipeline_self_test() -> AudioSelfTestResult {
    let mut enc = match AudioEncoder::new(AudioCodec::Opus, 48_000, 1, 48_000, true) {
        Ok(e) => e,
        Err(err) => {
            return AudioSelfTestResult {
                passed: false,
                frames_encoded: 0,
                frames_decoded: 0,
                peak_dbfs: -120.0,
                rms_dbfs: -120.0,
                clipping_events: 0,
                note: format!("Opus encoder init failed: {err}"),
            }
        }
    };

    let mut engine = match AudioEngine::new(AudioEngineConfig {
        target_jitter_ms: 20,
        ..Default::default()
    }) {
        Ok(e) => e,
        Err(err) => {
            return AudioSelfTestResult {
                passed: false,
                frames_encoded: 0,
                frames_decoded: 0,
                peak_dbfs: -120.0,
                rms_dbfs: -120.0,
                clipping_events: 0,
                note: format!("AudioEngine init failed: {err}"),
            }
        }
    };

    let mut encoded_count = 0usize;
    let mut max_peak_dbfs = -120.0f32;
    let mut max_rms_dbfs = -120.0f32;
    for seq in 1..=10u64 {
        let pcm: Vec<f32> = (0..960)
            .map(|i| {
                let t = ((seq - 1) * 960 + i as u64) as f32 / 48_000.0;
                (2.0 * std::f32::consts::PI * 440.0 * t).sin() * 0.35
            })
            .collect();
        if let Ok(encoded) = enc.encode(&pcm, 960) {
            encoded_count += 1;
            engine.push_packet(AudioPacket {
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
            });
            let _ = engine.pull_output_frame();
            let step_snap = engine.metrics_snapshot();
            if step_snap.peak_dbfs > max_peak_dbfs {
                max_peak_dbfs = step_snap.peak_dbfs;
            }
            if step_snap.rms_dbfs > max_rms_dbfs {
                max_rms_dbfs = step_snap.rms_dbfs;
            }
        }
    }

    let snap = engine.metrics_snapshot();
    let passed = encoded_count == 10 && snap.packets_decoded == 10 && max_peak_dbfs > -30.0;

    AudioSelfTestResult {
        passed,
        frames_encoded: encoded_count,
        frames_decoded: snap.packets_decoded as usize,
        peak_dbfs: max_peak_dbfs,
        rms_dbfs: max_rms_dbfs,
        clipping_events: snap.clipping_events,
        note: if passed {
            "Opus encode -> JitterBuffer -> AudioEngine decode & metering pipeline verified".into()
        } else {
            "Audio pipeline self-test did not decode expected frames".into()
        },
    }
}

pub fn run_crypto_self_test() -> bool {
    let c = EphemeralExchange::new();
    let s = EphemeralExchange::new();
    let c_pub = c.public_hex();
    let s_pub = s.public_hex();
    let cn = random_bytes_32();
    let sn = random_bytes_32();
    let Ok(ck) = c.complete(&s_pub, &cn, &sn, false) else {
        return false;
    };
    let Ok(sk) = s.complete(&c_pub, &cn, &sn, true) else {
        return false;
    };
    if ck.sas_code != sk.sas_code {
        return false;
    }
    let c_cipher = SessionCipher::new(&ck, false);
    let mut s_cipher = SessionCipher::new(&sk, true);
    let Ok(ct) = c_cipher.encrypt(1, b"PHM1", b"probe") else {
        return false;
    };
    matches!(s_cipher.decrypt(1, b"PHM1", &ct), Ok(pt) if pt == b"probe")
}

pub fn collect_diagnostics(cfg: &PhoneMicConfig, paths: &AppPaths) -> DiagnosticsReport {
    let paired_device_count = TrustStore::load_or_init(&paths.trust_store_file)
        .map(|s| s.list().len())
        .unwrap_or(0);

    let tm = TransportManager::new(
        cfg.network.transport_priority.clone(),
        cfg.network.preferred_transport,
        cfg.network.auto_fallback,
        cfg.network.bluetooth_enabled,
    );
    let transports = tm.probe_capabilities();

    let linux_audio = probe_linux_audio();
    let windows_audio = probe_windows_audio();
    let macos_audio = probe_macos_audio();

    let virtual_mic_ready_on_current_host = match std::env::consts::OS {
        "linux" => linux_audio.virtual_mic_supported,
        "windows" => windows_audio.virtual_driver_installed,
        "macos" => macos_audio.hal_plugin_installed && macos_audio.coreaudio_device_visible,
        _ => false,
    };

    let mut recommendations = Vec::new();
    if std::env::consts::OS == "linux" && !linux_audio.virtual_mic_supported {
        recommendations.push(
            "Install and start PipeWire + pipewire-pulse + wireplumber (Arch: `pacman -S pipewire pipewire-pulse wireplumber`)".into(),
        );
    }
    if std::env::consts::OS == "windows" && !windows_audio.virtual_driver_installed {
        recommendations.push(
            "Run installers/windows/install.ps1 as Administrator to register the PhoneMic virtual audio driver".into(),
        );
    }
    if std::env::consts::OS == "macos" && !macos_audio.hal_plugin_installed {
        recommendations.push(
            "Install PhoneMic.driver into /Library/Audio/Plug-Ins/HAL/ via installers/macos/install.sh".into(),
        );
    }

    DiagnosticsReport {
        os: std::env::consts::OS.to_string(),
        arch: std::env::consts::ARCH.to_string(),
        config_path: paths.config_file.display().to_string(),
        trust_store_path: paths.trust_store_file.display().to_string(),
        paired_device_count,
        transports,
        linux_audio,
        windows_audio,
        macos_audio,
        crypto_self_test_passed: run_crypto_self_test(),
        opus_pipeline_self_test_passed: run_audio_pipeline_self_test().passed,
        virtual_mic_ready_on_current_host,
        recommendations,
    }
}
