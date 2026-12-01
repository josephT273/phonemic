//! Linux virtual microphone integration targeting Arch Linux (PipeWire,
//! WirePlumber, PipeWire-Pulse, and PulseAudio fallback) plus systemd user
//! service management.
//!
//! Creates a real virtual microphone source (`module-pipe-source` on
//! PipeWire-Pulse / PulseAudio or PipeWire virtual source) without overwriting
//! the user's existing default microphone unless explicitly configured.

use serde::{Deserialize, Serialize};
use std::fs::{self, OpenOptions};
use std::io::Write;
use std::path::PathBuf;
use std::process::Command;
use thiserror::Error;

#[derive(Debug, Error)]
pub enum LinuxAudioError {
    #[error("PipeWire / PulseAudio backend is not running or not installed: {0}")]
    AudioBackendUnavailable(String),

    #[error("failed to create virtual microphone source: {0}")]
    VirtualSourceFailed(String),

    #[error("I/O error: {0}")]
    Io(#[from] std::io::Error),

    #[error("service management error: {0}")]
    Service(String),
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct LinuxAudioEnvironment {
    pub pipewire_running: bool,
    pub wireplumber_running: bool,
    pub pulse_compat_available: bool,
    pub pactl_path: Option<String>,
    pub pw_cli_path: Option<String>,
    pub wpctl_path: Option<String>,
    pub default_source: Option<String>,
    pub virtual_mic_supported: bool,
    pub notes: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct AudioInputDevice {
    pub id: String,
    pub name: String,
    pub description: String,
    pub is_default: bool,
    pub is_phonemic: bool,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct ServiceStatus {
    pub installed: bool,
    pub active: bool,
    pub enabled: bool,
    pub unit_path: String,
    pub detail: String,
}

fn find_bin(name: &str) -> Option<String> {
    Command::new("which")
        .arg(name)
        .output()
        .ok()
        .filter(|o| o.status.success())
        .map(|o| String::from_utf8_lossy(&o.stdout).trim().to_string())
        .filter(|s| !s.is_empty())
}

fn process_or_server_active(cmd: &str, args: &[&str]) -> bool {
    Command::new(cmd)
        .args(args)
        .output()
        .map(|o| o.status.success())
        .unwrap_or(false)
}

/// Inspect the live Linux audio stack (PipeWire, WirePlumber, PipeWire-Pulse/PulseAudio).
pub fn probe_linux_audio() -> LinuxAudioEnvironment {
    let pactl_path = find_bin("pactl");
    let pw_cli_path = find_bin("pw-cli");
    let wpctl_path = find_bin("wpctl");

    let pipewire_running =
        pw_cli_path.is_some() && process_or_server_active("pw-cli", &["info", "0"]);
    let wireplumber_running =
        wpctl_path.is_some() && process_or_server_active("wpctl", &["status"]);
    let pulse_compat_available =
        pactl_path.is_some() && process_or_server_active("pactl", &["info"]);

    let default_source = if pulse_compat_available {
        Command::new("pactl")
            .arg("get-default-source")
            .output()
            .ok()
            .filter(|o| o.status.success())
            .map(|o| String::from_utf8_lossy(&o.stdout).trim().to_string())
            .filter(|s| !s.is_empty())
    } else {
        None
    };

    let virtual_mic_supported = pulse_compat_available;
    let notes = if pipewire_running && pulse_compat_available {
        "PipeWire + PipeWire-Pulse active (Arch Linux recommended stack)".to_string()
    } else if pulse_compat_available {
        "PulseAudio compatibility layer active".to_string()
    } else {
        "No live PipeWire-Pulse or PulseAudio daemon detected in current session".to_string()
    };

    LinuxAudioEnvironment {
        pipewire_running,
        wireplumber_running,
        pulse_compat_available,
        pactl_path,
        pw_cli_path,
        wpctl_path,
        default_source,
        virtual_mic_supported,
        notes,
    }
}

/// Enumerate real system audio input sources via `pactl list short sources`.
pub fn list_input_devices() -> Result<Vec<AudioInputDevice>, LinuxAudioError> {
    let env = probe_linux_audio();
    if !env.pulse_compat_available {
        return Err(LinuxAudioError::AudioBackendUnavailable(env.notes));
    }

    let out = Command::new("pactl")
        .args(["list", "short", "sources"])
        .output()?;
    if !out.status.success() {
        return Err(LinuxAudioError::AudioBackendUnavailable(
            String::from_utf8_lossy(&out.stderr).to_string(),
        ));
    }

    let text = String::from_utf8_lossy(&out.stdout);
    let mut devices = Vec::new();
    for line in text.lines() {
        let cols: Vec<&str> = line.split('\t').collect();
        if cols.len() >= 2 {
            let id = cols[0].trim().to_string();
            let name = cols[1].trim().to_string();
            let is_default = env.default_source.as_deref() == Some(name.as_str());
            let is_phonemic = name.contains("phonemic_virtual_mic");
            devices.push(AudioInputDevice {
                id,
                description: name.clone(),
                name,
                is_default,
                is_phonemic,
            });
        }
    }
    Ok(devices)
}

/// Set the active default source (used only on explicit user request).
pub fn set_default_source(source_name: &str) -> Result<(), LinuxAudioError> {
    let out = Command::new("pactl")
        .args(["set-default-source", source_name])
        .output()?;
    if !out.status.success() {
        return Err(LinuxAudioError::VirtualSourceFailed(
            String::from_utf8_lossy(&out.stderr).to_string(),
        ));
    }
    Ok(())
}

/// Unload any leftover `phonemic_virtual_mic` `module-pipe-source` modules from prior crashed runs.
pub fn cleanup_stale_virtual_mic_modules() {
    let Ok(out) = Command::new("pactl")
        .args(["list", "modules", "short"])
        .output()
    else {
        return;
    };
    if !out.status.success() {
        return;
    }
    let text = String::from_utf8_lossy(&out.stdout);
    for line in text.lines() {
        let mut parts = line.split('\t');
        let Some(id) = parts.next() else { continue };
        let Some(module) = parts.next() else { continue };
        let args = parts.next().unwrap_or("");
        if module == "module-pipe-source" && args.contains("source_name=phonemic_virtual_mic") {
            let _ = Command::new("pactl").args(["unload-module", id]).output();
            for token in args.split_whitespace() {
                if let Some(fifo) = token.strip_prefix("file=") {
                    if fifo.contains("phonemic-virtual-mic-") && fifo.ends_with(".fifo") {
                        let _ = fs::remove_file(fifo);
                    }
                }
            }
        }
    }
}

/// Live virtual microphone sink backed by PipeWire-Pulse / PulseAudio `module-pipe-source`.
pub struct LinuxVirtualMic {
    pub device_name: String,
    pub source_name: String,
    pub sample_rate_hz: u32,
    pub channels: u8,
    fifo_path: PathBuf,
    fifo_tx: Option<std::sync::mpsc::SyncSender<Vec<u8>>>,
    writer_thread: Option<std::thread::JoinHandle<()>>,
    module_id: Option<String>,
    previous_default_source: Option<String>,
    restore_default_on_drop: bool,
}

impl LinuxVirtualMic {
    /// Create a real PipeWire-Pulse / PulseAudio virtual microphone source.
    /// Does NOT overwrite the user's existing default microphone unless `set_as_default` is true.
    pub fn create(
        device_description: &str,
        sample_rate_hz: u32,
        channels: u8,
        set_as_default: bool,
        restore_default_on_drop: bool,
    ) -> Result<Self, LinuxAudioError> {
        let env = probe_linux_audio();
        if !env.pulse_compat_available {
            return Err(LinuxAudioError::AudioBackendUnavailable(env.notes));
        }

        let previous_default_source = env
            .default_source
            .clone()
            .filter(|s| s != "phonemic_virtual_mic");
        cleanup_stale_virtual_mic_modules();

        let runtime_dir = std::env::var("XDG_RUNTIME_DIR")
            .map(PathBuf::from)
            .unwrap_or_else(|_| std::env::temp_dir());
        let fifo_path =
            runtime_dir.join(format!("phonemic-virtual-mic-{}.fifo", std::process::id()));
        if fifo_path.exists() {
            let _ = fs::remove_file(&fifo_path);
        }

        let mkfifo_out = Command::new("mkfifo").arg(&fifo_path).output()?;
        if !mkfifo_out.status.success() {
            return Err(LinuxAudioError::VirtualSourceFailed(
                String::from_utf8_lossy(&mkfifo_out.stderr).to_string(),
            ));
        }

        let source_name = "phonemic_virtual_mic".to_string();
        let sanitized_desc = device_description.replace('"', "");
        let load_out = Command::new("pactl")
            .args([
                "load-module",
                "module-pipe-source",
                &format!("source_name={source_name}"),
                &format!("file={}", fifo_path.display()),
                "format=s16le",
                &format!("rate={sample_rate_hz}"),
                &format!("channels={channels}"),
                &format!(
                    "source_properties=device.description=\"{sanitized_desc}\" device.icon_name=\"audio-input-microphone\" node.description=\"{sanitized_desc}\""
                ),
            ])
            .output()?;

        if !load_out.status.success() {
            let _ = fs::remove_file(&fifo_path);
            return Err(LinuxAudioError::VirtualSourceFailed(
                String::from_utf8_lossy(&load_out.stderr).to_string(),
            ));
        }

        let module_id = String::from_utf8_lossy(&load_out.stdout).trim().to_string();

        if set_as_default {
            set_default_source(&source_name)?;
        }

        // Open FIFO on a dedicated writer thread so async audio loops never block on PipeWire backpressure.
        let mut fifo_writer = OpenOptions::new().write(true).open(&fifo_path)?;
        let (tx, rx) = std::sync::mpsc::sync_channel::<Vec<u8>>(8);
        let writer_thread = std::thread::Builder::new()
            .name("phonemic-fifo-writer".into())
            .spawn(move || {
                while let Ok(bytes) = rx.recv() {
                    if fifo_writer.write_all(&bytes).is_err() {
                        break;
                    }
                }
            })?;

        Ok(Self {
            device_name: device_description.to_string(),
            source_name,
            sample_rate_hz,
            channels,
            fifo_path,
            fifo_tx: Some(tx),
            writer_thread: Some(writer_thread),
            module_id: Some(module_id),
            previous_default_source,
            restore_default_on_drop,
        })
    }

    /// Write interleaved `f32` PCM samples in `[-1.0, 1.0]` as `s16le` into the virtual mic FIFO.
    pub fn write_pcm_f32(&mut self, samples: &[f32]) -> Result<(), LinuxAudioError> {
        let tx = self.fifo_tx.as_ref().ok_or_else(|| {
            LinuxAudioError::VirtualSourceFailed("virtual mic FIFO writer is closed".into())
        })?;
        let mut bytes = Vec::with_capacity(samples.len() * 2);
        for &s in samples {
            let v = (s.clamp(-1.0, 1.0) * 32767.0) as i16;
            bytes.extend_from_slice(&v.to_le_bytes());
        }
        match tx.try_send(bytes) {
            Ok(()) | Err(std::sync::mpsc::TrySendError::Full(_)) => Ok(()),
            Err(std::sync::mpsc::TrySendError::Disconnected(_)) => {
                Err(LinuxAudioError::VirtualSourceFailed(
                    "virtual mic FIFO writer thread exited".into(),
                ))
            }
        }
    }

    pub fn set_system_mute(&self, muted: bool) -> Result<(), LinuxAudioError> {
        let val = if muted { "1" } else { "0" };
        let out = Command::new("pactl")
            .args(["set-source-mute", &self.source_name, val])
            .output()?;
        if !out.status.success() {
            return Err(LinuxAudioError::VirtualSourceFailed(
                String::from_utf8_lossy(&out.stderr).to_string(),
            ));
        }
        Ok(())
    }

    pub fn set_system_volume(&self, volume: f32) -> Result<(), LinuxAudioError> {
        let pct = ((volume.clamp(0.0, 2.0)) * 100.0).round() as u32;
        let out = Command::new("pactl")
            .args(["set-source-volume", &self.source_name, &format!("{pct}%")])
            .output()?;
        if !out.status.success() {
            return Err(LinuxAudioError::VirtualSourceFailed(
                String::from_utf8_lossy(&out.stderr).to_string(),
            ));
        }
        Ok(())
    }

    pub fn shutdown(&mut self) {
        self.fifo_tx = None;
        if self.restore_default_on_drop {
            if let Some(prev) = &self.previous_default_source {
                if prev != &self.source_name {
                    let _ = set_default_source(prev);
                }
            }
        }
        if let Some(id) = self.module_id.take() {
            let _ = Command::new("pactl").args(["unload-module", &id]).output();
        }
        if let Some(handle) = self.writer_thread.take() {
            let _ = handle.join();
        }
        if self.fifo_path.exists() {
            let _ = fs::remove_file(&self.fifo_path);
        }
    }
}

impl Drop for LinuxVirtualMic {
    fn drop(&mut self) {
        self.shutdown();
    }
}

pub fn systemd_unit_path() -> PathBuf {
    let home = std::env::var("HOME").unwrap_or_else(|_| ".".into());
    PathBuf::from(home).join(".config/systemd/user/phonemic.service")
}

pub fn render_systemd_user_unit(binary_path: &str) -> String {
    format!(
        "[Unit]\n\
Description=PhoneMic Desktop Virtual Microphone Receiver\n\
After=network-online.target pipewire.service pipewire-pulse.service wireplumber.service\n\
Wants=network-online.target\n\
\n\
[Service]\n\
Type=simple\n\
ExecStart={binary_path} run-daemon\n\
Restart=on-failure\n\
RestartSec=3\n\
NoNewPrivileges=yes\n\
PrivateTmp=yes\n\
\n\
[Install]\n\
WantedBy=default.target\n"
    )
}

pub fn install_systemd_service(binary_path: &str) -> Result<ServiceStatus, LinuxAudioError> {
    let path = systemd_unit_path();
    if let Some(parent) = path.parent() {
        fs::create_dir_all(parent)?;
    }
    fs::write(&path, render_systemd_user_unit(binary_path))?;

    let reload = Command::new("systemctl")
        .args(["--user", "daemon-reload"])
        .output();
    let enable = Command::new("systemctl")
        .args(["--user", "enable", "phonemic.service"])
        .output();

    let detail = match (reload, enable) {
        (Ok(r), Ok(e)) if r.status.success() && e.status.success() => {
            "Installed and enabled user systemd unit phonemic.service".to_string()
        }
        _ => "Unit file written; systemctl --user unavailable in this environment".to_string(),
    };

    Ok(ServiceStatus {
        installed: true,
        active: false,
        enabled: true,
        unit_path: path.display().to_string(),
        detail,
    })
}

pub fn uninstall_systemd_service() -> Result<ServiceStatus, LinuxAudioError> {
    let path = systemd_unit_path();
    let _ = Command::new("systemctl")
        .args(["--user", "disable", "--now", "phonemic.service"])
        .output();
    if path.exists() {
        fs::remove_file(&path)?;
    }
    let _ = Command::new("systemctl")
        .args(["--user", "daemon-reload"])
        .output();
    Ok(ServiceStatus {
        installed: false,
        active: false,
        enabled: false,
        unit_path: path.display().to_string(),
        detail: "Removed phonemic.service user unit".to_string(),
    })
}

pub fn systemd_service_status() -> ServiceStatus {
    let path = systemd_unit_path();
    let installed = path.exists();
    let active = Command::new("systemctl")
        .args(["--user", "is-active", "--quiet", "phonemic.service"])
        .status()
        .map(|s| s.success())
        .unwrap_or(false);
    let enabled = Command::new("systemctl")
        .args(["--user", "is-enabled", "--quiet", "phonemic.service"])
        .status()
        .map(|s| s.success())
        .unwrap_or(false);

    ServiceStatus {
        installed,
        active,
        enabled,
        unit_path: path.display().to_string(),
        detail: if !installed {
            "Service not installed".to_string()
        } else if active {
            "Service active".to_string()
        } else {
            "Service installed (inactive)".to_string()
        },
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn systemd_unit_contains_pipewire_ordering() {
        let unit = render_systemd_user_unit("/usr/local/bin/phonemic");
        assert!(unit.contains("pipewire.service"));
        assert!(unit.contains("wireplumber.service"));
        assert!(unit.contains("ExecStart=/usr/local/bin/phonemic run-daemon"));
    }

    #[test]
    fn probe_reports_honest_availability_without_faking() {
        let env = probe_linux_audio();
        // Inside headless containers without PipeWire-Pulse, virtual_mic_supported is false.
        if !env.pulse_compat_available {
            assert!(!env.virtual_mic_supported);
        }
    }
}
