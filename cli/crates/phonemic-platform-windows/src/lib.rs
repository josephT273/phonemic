//! Windows 10 / Windows 11 virtual microphone architecture & service integration.
//!
//! IMPORTANT ARCHITECTURAL FACT:
//! Standard Rust audio I/O libraries (such as CPAL or WASAPI client APIs) only
//! open existing audio endpoints—they CANNOT register a system-wide virtual
//! microphone visible to Discord, OBS, Zoom, or browsers.
//!
//! On Windows 10/11, exposing `"PhoneMic Virtual Microphone"` requires a kernel-mode
//! WaveRT / Kernel Streaming (KS) Virtual Audio Driver (or an installed signed
//! virtual audio device bridge) paired with a shared-memory ring buffer
//! (`Global\PhoneMicAudioRing_v1` / `Local\PhoneMicAudioRing_v1`).

use serde::{Deserialize, Serialize};
use thiserror::Error;

pub const WINDOWS_RING_HEADER_MAGIC: [u8; 4] = *b"PMW1";
pub const WINDOWS_DRIVER_HW_ID: &str = r"ROOT\PhoneMicVirtualAudio";
pub const WINDOWS_SERVICE_NAME: &str = "PhoneMicDesktop";

#[derive(Debug, Error)]
pub enum WindowsAudioError {
    #[error("Windows virtual audio driver is not installed or not running on this host: {0}")]
    DriverUnavailable(String),

    #[error("Windows operation requires Windows 10/11 host")]
    UnsupportedHost,

    #[error("I/O error: {0}")]
    Io(#[from] std::io::Error),
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct WindowsAudioEnvironment {
    pub is_windows_host: bool,
    pub virtual_driver_installed: bool,
    pub driver_signed_required: bool,
    pub wasapi_endpoint_present: bool,
    pub service_installed: bool,
    pub notes: String,
}

/// Fixed-layout shared-memory ring-buffer header exchanged with the Windows WaveRT driver.
#[repr(C)]
#[derive(Debug, Clone, Copy)]
pub struct WindowsSharedRingHeader {
    pub magic: [u8; 4],
    pub version: u32,
    pub sample_rate_hz: u32,
    pub channels: u32,
    pub frame_capacity: u32,
    pub write_index: u64,
    pub read_index: u64,
    pub muted: u32,
    pub volume_q16: u32,
}

impl WindowsSharedRingHeader {
    pub fn new(sample_rate_hz: u32, channels: u32, frame_capacity: u32) -> Self {
        Self {
            magic: WINDOWS_RING_HEADER_MAGIC,
            version: 1,
            sample_rate_hz,
            channels,
            frame_capacity,
            write_index: 0,
            read_index: 0,
            muted: 0,
            volume_q16: 65536,
        }
    }
}

pub fn probe_windows_audio() -> WindowsAudioEnvironment {
    #[cfg(target_os = "windows")]
    {
        use std::process::Command;
        let driver_ok = Command::new("powershell")
            .args([
                "-NoProfile",
                "-Command",
                "Get-PnpDevice -FriendlyName '*PhoneMic*' -Status OK -ErrorAction SilentlyContinue | Measure-Object | Select-Object -ExpandProperty Count",
            ])
            .output()
            .ok()
            .and_then(|o| String::from_utf8_lossy(&o.stdout).trim().parse::<u32>().ok())
            .map(|c| c > 0)
            .unwrap_or(false);

        let service_ok = Command::new("sc")
            .args(["query", WINDOWS_SERVICE_NAME])
            .output()
            .map(|o| o.status.success())
            .unwrap_or(false);

        WindowsAudioEnvironment {
            is_windows_host: true,
            virtual_driver_installed: driver_ok,
            driver_signed_required: true,
            wasapi_endpoint_present: driver_ok,
            service_installed: service_ok,
            notes: if driver_ok {
                "PhoneMic Windows WaveRT virtual audio driver detected".to_string()
            } else {
                "PhoneMic Windows virtual audio driver is not installed; run installers/windows/install.ps1 as Administrator".to_string()
            },
        }
    }

    #[cfg(not(target_os = "windows"))]
    {
        WindowsAudioEnvironment {
            is_windows_host: false,
            virtual_driver_installed: false,
            driver_signed_required: true,
            wasapi_endpoint_present: false,
            service_installed: false,
            notes:
                "Not running on Windows 10/11; WaveRT driver & SCM service require a Windows host"
                    .to_string(),
        }
    }
}

pub fn render_windows_service_install_script(exe_path: &str) -> String {
    format!(
        "sc.exe create {WINDOWS_SERVICE_NAME} binPath= \"\\\"{exe_path}\\\" run-daemon\" start= auto DisplayName= \"PhoneMic Desktop Receiver\"\n\
sc.exe description {WINDOWS_SERVICE_NAME} \"Receives encrypted PhoneMic Android audio and feeds PhoneMic Virtual Microphone.\"\n\
sc.exe start {WINDOWS_SERVICE_NAME}\n"
    )
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn windows_ring_header_layout_is_stable() {
        let hdr = WindowsSharedRingHeader::new(48_000, 1, 4096);
        assert_eq!(hdr.magic, *b"PMW1");
        assert_eq!(hdr.sample_rate_hz, 48_000);
        assert_eq!(std::mem::size_of::<WindowsSharedRingHeader>(), 48);
    }

    #[test]
    fn probe_never_claims_driver_installed_on_non_windows() {
        let env = probe_windows_audio();
        #[cfg(not(target_os = "windows"))]
        {
            assert!(!env.is_windows_host);
            assert!(!env.virtual_driver_installed);
        }
    }
}
