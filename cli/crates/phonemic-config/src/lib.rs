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
        }
    }
}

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

    pub fn save(&self, path: impl AsRef<Path>) -> Result<(), ConfigError> {
        let path = path.as_ref();
        if let Some(parent) = path.parent() {
            fs::create_dir_all(parent)?;
        }
        let body = toml::to_string_pretty(self)?;
        fs::write(path, body)?;
        Ok(())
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
}
