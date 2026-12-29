//! Environment-independent TOML configuration management for PhoneMic Desktop.

use directories::ProjectDirs;
use phonemic_protocol::{TransportKind, DEFAULT_PORT, DISCOVERY_PORT};
use serde::{Deserialize, Serialize};
use std::fs;
use std::path::{Path, PathBuf};
use thiserror::Error;

#[derive(Debug, Error)]
pub enum ConfigError {
    #[error("unable to resolve platform config directory")]
    NoConfigDir,

    #[error("config I/O error: {0}")]
    Io(#[from] std::io::Error),

    #[error("TOML parse error: {0}")]
    TomlRead(#[from] toml::de::Error),

    #[error("TOML serialize error: {0}")]
    TomlWrite(#[from] toml::ser::Error),

    #[error("invalid configuration: {0}")]
    Validation(String),

    #[error("configuration is locked by another process")]
    Locked,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct GeneralConfig {
    pub receiver_name: String,
    pub auto_connect_paired: bool,
    pub log_level: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct NetworkConfig {
    pub listen_host: String,
    pub listen_port: u16,
    pub discovery_port: u16,
    pub transport_priority: Vec<TransportKind>,
    pub preferred_transport: Option<TransportKind>,
    pub auto_fallback: bool,
    pub allow_adb_usb_fallback: bool,
    pub bluetooth_enabled: bool,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct AudioConfig {
    pub virtual_device_name: String,
    pub sample_rate_hz: u32,
    pub channels: u8,
    pub frame_duration_ms: u16,
    pub target_jitter_ms: u16,
    pub max_jitter_ms: u16,
    pub volume: f32,
    pub muted: bool,
    pub set_as_default_source: bool,
    pub restore_previous_default_source: bool,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct PhoneMicConfig {
    pub general: GeneralConfig,
    pub network: NetworkConfig,
    pub audio: AudioConfig,
}

impl Default for PhoneMicConfig {
    fn default() -> Self {
        Self {
            general: GeneralConfig {
                receiver_name: default_hostname(),
                auto_connect_paired: true,
                log_level: "info".to_string(),
            },
            network: NetworkConfig {
                listen_host: "0.0.0.0".to_string(),
                listen_port: DEFAULT_PORT,
                discovery_port: DISCOVERY_PORT,
                transport_priority: vec![
                    TransportKind::Usb,
                    TransportKind::Wifi,
                    TransportKind::Bluetooth,
                ],
                preferred_transport: None,
                auto_fallback: true,
                allow_adb_usb_fallback: false,
                bluetooth_enabled: true,
            },
            audio: AudioConfig {
                virtual_device_name: "PhoneMic Virtual Microphone".to_string(),
                sample_rate_hz: 48_000,
                channels: 1,
                frame_duration_ms: 20,
                target_jitter_ms: 20,
                max_jitter_ms: 120,
                volume: 1.0,
                muted: false,
                set_as_default_source: false,
                restore_previous_default_source: true,
            },
        }
    }
}

fn default_hostname() -> String {
    std::env::var("HOSTNAME")
        .or_else(|_| std::env::var("COMPUTERNAME"))
        .unwrap_or_else(|_| "phonemic-desktop".to_string())
}

#[derive(Debug, Clone)]
pub struct AppPaths {
    pub config_file: PathBuf,
    pub trust_store_file: PathBuf,
    pub state_file: PathBuf,
    pub pid_file: PathBuf,
    pub log_file: PathBuf,
    /// Secret shared between the daemon and local management clients (GUI/CLI).
    pub control_token_file: PathBuf,
}

impl AppPaths {
    pub fn discover() -> Result<Self, ConfigError> {
        let proj = ProjectDirs::from("com", "t273", "phonemic").ok_or(ConfigError::NoConfigDir)?;
        let config_dir = proj.config_dir().to_path_buf();
        let data_dir = proj.data_local_dir().to_path_buf();
        let state_dir = proj
            .state_dir()
            .map(|p| p.to_path_buf())
            .unwrap_or_else(|| data_dir.clone());
        let runtime_dir = proj
            .runtime_dir()
            .map(|p| p.to_path_buf())
            .unwrap_or_else(|| state_dir.clone());

        Ok(Self {
            config_file: config_dir.join("config.toml"),
            trust_store_file: data_dir.join("trust_store.json"),
            state_file: state_dir.join("runtime_state.json"),
            pid_file: runtime_dir.join("phonemic.pid"),
            log_file: state_dir.join("phonemic.log"),
            control_token_file: runtime_dir.join("control.token"),
        })
    }

    pub fn from_root(root: impl AsRef<Path>) -> Self {
        let root = root.as_ref();
        Self {
            config_file: root.join("config.toml"),
            trust_store_file: root.join("trust_store.json"),
            state_file: root.join("runtime_state.json"),
            pid_file: root.join("phonemic.pid"),
            log_file: root.join("phonemic.log"),
            control_token_file: root.join("control.token"),
        }
    }
}

/// Supported output sample rates for the virtual microphone.
pub const SUPPORTED_SAMPLE_RATES: [u32; 5] = [16_000, 24_000, 32_000, 44_100, 48_000];
/// Supported Opus frame durations in milliseconds.
pub const SUPPORTED_FRAME_DURATIONS_MS: [u16; 4] = [10, 20, 40, 60];
/// Accepted log levels (tracing filter directives).
pub const SUPPORTED_LOG_LEVELS: [&str; 5] = ["trace", "debug", "info", "warn", "error"];

impl PhoneMicConfig {
    pub fn load_or_create(path: impl AsRef<Path>) -> Result<Self, ConfigError> {
        let path = path.as_ref();
        if path.exists() {
            let content = fs::read_to_string(path)?;
            let cfg: Self = toml::from_str(&content)?;
            Ok(cfg)
        } else {
            let cfg = Self::default();
            cfg.save(path)?;
            Ok(cfg)
        }
    }

    /// Validate every field that the GUI or CLI can change.
    pub fn validate(&self) -> Result<(), ConfigError> {
        let general = &self.general;
        let name = general.receiver_name.trim();
        if name.is_empty() {
            return Err(ConfigError::Validation(
                "receiver name must not be empty".into(),
            ));
        }
        if name.chars().count() > 64 {
            return Err(ConfigError::Validation(
                "receiver name must be 64 characters or fewer".into(),
            ));
        }
        if !SUPPORTED_LOG_LEVELS.contains(&general.log_level.as_str()) {
            return Err(ConfigError::Validation(format!(
                "log level must be one of {}",
                SUPPORTED_LOG_LEVELS.join(", ")
            )));
        }

        let net = &self.network;
        if net.listen_host.trim().parse::<std::net::IpAddr>().is_err() {
            return Err(ConfigError::Validation(format!(
                "listen host '{}' is not an IP address",
                net.listen_host
            )));
        }
        if net.listen_port == 0 {
            return Err(ConfigError::Validation(
                "listen port must be between 1 and 65535".into(),
            ));
        }
        if net.discovery_port == 0 {
            return Err(ConfigError::Validation(
                "discovery port must be between 1 and 65535".into(),
            ));
        }
        if net.discovery_port == net.listen_port {
            return Err(ConfigError::Validation(
                "discovery port must differ from the listen port".into(),
            ));
        }
        if net.transport_priority.is_empty() {
            return Err(ConfigError::Validation(
                "transport priority must list at least one transport".into(),
            ));
        }
        let mut seen = Vec::new();
        for kind in &net.transport_priority {
            let label = kind.to_string();
            if seen.contains(&label) {
                return Err(ConfigError::Validation(format!(
                    "transport '{label}' appears twice in the priority list"
                )));
            }
            seen.push(label);
        }

        let audio = &self.audio;
        if audio.virtual_device_name.trim().is_empty() {
            return Err(ConfigError::Validation(
                "virtual microphone name must not be empty".into(),
            ));
        }
        if audio.virtual_device_name.chars().count() > 64 {
            return Err(ConfigError::Validation(
                "virtual microphone name must be 64 characters or fewer".into(),
            ));
        }
        if !SUPPORTED_SAMPLE_RATES.contains(&audio.sample_rate_hz) {
            return Err(ConfigError::Validation(format!(
                "sample rate {} Hz is not supported",
                audio.sample_rate_hz
            )));
        }
        if !(1..=2).contains(&audio.channels) {
            return Err(ConfigError::Validation(
                "channel count must be 1 or 2".into(),
            ));
        }
        if !SUPPORTED_FRAME_DURATIONS_MS.contains(&audio.frame_duration_ms) {
            return Err(ConfigError::Validation(format!(
                "frame duration {} ms is not supported",
                audio.frame_duration_ms
            )));
        }
        if !(10..=120).contains(&audio.target_jitter_ms) {
            return Err(ConfigError::Validation(
                "target jitter buffer must be between 10 and 120 ms".into(),
            ));
        }
        if audio.max_jitter_ms < audio.target_jitter_ms || audio.max_jitter_ms > 500 {
            return Err(ConfigError::Validation(format!(
                "maximum jitter buffer must be between the target ({}) and 500 ms",
                audio.target_jitter_ms
            )));
        }
        if !audio.volume.is_finite() || !(0.0..=2.0).contains(&audio.volume) {
            return Err(ConfigError::Validation(
                "volume must be between 0 and 200 percent".into(),
            ));
        }
        Ok(())
    }

    /// Validate, then write through a temporary file so readers never see a partial file.
    pub fn save(&self, path: impl AsRef<Path>) -> Result<(), ConfigError> {
        self.validate()?;
        let path = path.as_ref();
        if let Some(parent) = path.parent() {
            fs::create_dir_all(parent)?;
        }
        let body = toml::to_string_pretty(self)?;
        let tmp = path.with_extension(format!("toml.tmp{}", std::process::id()));
        {
            use std::io::Write;
            let mut file = fs::File::create(&tmp)?;
            file.write_all(body.as_bytes())?;
            file.sync_all()?;
        }
        fs::rename(&tmp, path)?;
        Ok(())
    }

    /// Read-modify-write with an advisory lock file, so two management clients cannot
    /// overwrite each other silently. The mutation is applied to the freshest file on disk.
    pub fn update<F>(path: impl AsRef<Path>, mutate: F) -> Result<Self, ConfigError>
    where
        F: FnOnce(&mut Self),
    {
        let path = path.as_ref();
        let _lock = ConfigLock::acquire(path)?;
        let mut cfg = Self::load_or_create(path)?;
        mutate(&mut cfg);
        cfg.save(path)?;
        Ok(cfg)
    }
}

/// Advisory lock guard for configuration writes. Remove-on-drop; stale locks expire.
struct ConfigLock {
    path: PathBuf,
}

impl ConfigLock {
    fn acquire(config_path: &Path) -> Result<Self, ConfigError> {
        let lock_path = config_path.with_extension("toml.lock");
        if let Some(parent) = lock_path.parent() {
            fs::create_dir_all(parent)?;
        }
        for _ in 0..60 {
            match fs::OpenOptions::new()
                .write(true)
                .create_new(true)
                .open(&lock_path)
            {
                Ok(mut file) => {
                    use std::io::Write;
                    let _ = writeln!(file, "{}", std::process::id());
                    return Ok(Self { path: lock_path });
                }
                Err(err) if err.kind() == std::io::ErrorKind::AlreadyExists => {
                    let stale = fs::metadata(&lock_path)
                        .and_then(|m| m.modified())
                        .ok()
                        .and_then(|t| t.elapsed().ok())
                        .map(|age| age > std::time::Duration::from_secs(10))
                        .unwrap_or(false);
                    if stale {
                        let _ = fs::remove_file(&lock_path);
                        continue;
                    }
                    std::thread::sleep(std::time::Duration::from_millis(25));
                }
                Err(err) => return Err(ConfigError::Io(err)),
            }
        }
        Err(ConfigError::Locked)
    }
}

impl Drop for ConfigLock {
    fn drop(&mut self) {
        let _ = fs::remove_file(&self.path);
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn default_config_roundtrip() {
        let dir = std::env::temp_dir().join(format!("phonemic_cfg_{}", std::process::id()));
        let paths = AppPaths::from_root(&dir);
        let cfg = PhoneMicConfig::load_or_create(&paths.config_file).unwrap();
        assert_eq!(cfg.audio.virtual_device_name, "PhoneMic Virtual Microphone");
        assert!(!cfg.audio.set_as_default_source);
        assert_eq!(
            cfg.network.transport_priority,
            vec![
                TransportKind::Usb,
                TransportKind::Wifi,
                TransportKind::Bluetooth
            ]
        );
        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn validation_rejects_out_of_range_values() {
        let mut cfg = PhoneMicConfig::default();
        cfg.audio.volume = 3.5;
        assert!(cfg.validate().is_err());

        let mut cfg = PhoneMicConfig::default();
        cfg.audio.target_jitter_ms = 200;
        assert!(cfg.validate().is_err());

        let mut cfg = PhoneMicConfig::default();
        cfg.network.discovery_port = cfg.network.listen_port;
        assert!(cfg.validate().is_err());

        let mut cfg = PhoneMicConfig::default();
        cfg.network.transport_priority.push(TransportKind::Usb);
        assert!(cfg.validate().is_err());

        let mut cfg = PhoneMicConfig::default();
        cfg.general.receiver_name = "  ".into();
        assert!(cfg.validate().is_err());
    }

    #[test]
    fn update_applies_to_freshest_file() {
        let dir = std::env::temp_dir().join(format!("phonemic_cfg_update_{}", std::process::id()));
        let paths = AppPaths::from_root(&dir);
        let cfg = PhoneMicConfig::default();
        cfg.save(&paths.config_file).unwrap();

        let mut external = PhoneMicConfig::load_or_create(&paths.config_file).unwrap();
        external.general.receiver_name = "written-elsewhere".into();
        external.save(&paths.config_file).unwrap();

        let merged = PhoneMicConfig::update(&paths.config_file, |c| {
            c.audio.muted = true;
        })
        .unwrap();
        assert_eq!(merged.general.receiver_name, "written-elsewhere");
        assert!(merged.audio.muted);

        let reloaded = PhoneMicConfig::load_or_create(&paths.config_file).unwrap();
        assert!(reloaded.audio.muted);
        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn invalid_save_keeps_previous_file() {
        let dir = std::env::temp_dir().join(format!("phonemic_cfg_guard_{}", std::process::id()));
        let paths = AppPaths::from_root(&dir);
        let cfg = PhoneMicConfig::default();
        cfg.save(&paths.config_file).unwrap();

        let mut bad = cfg.clone();
        bad.audio.frame_duration_ms = 7;
        assert!(bad.save(&paths.config_file).is_err());

        let reloaded = PhoneMicConfig::load_or_create(&paths.config_file).unwrap();
        assert_eq!(reloaded.audio.frame_duration_ms, 20);
        let _ = fs::remove_dir_all(&dir);
    }
}
