//! macOS CoreAudio `AudioServerPlugIn` virtual microphone integration and
//! `launchd` user agent management.
//!
//! IMPORTANT ARCHITECTURAL FACT:
//! CPAL alone CANNOT create a virtual microphone device on macOS. System-wide
//! visibility in CoreAudio (`system_profiler SPAudioDataType`, Zoom, Discord,
//! OBS, Safari/Chrome) requires an `AudioServerPlugIn` bundle installed under
//! `/Library/Audio/Plug-Ins/HAL/PhoneMic.driver` (codesigned and notarized for
//! distribution), communicating with `phonemic` via POSIX shared memory.

use serde::{Deserialize, Serialize};
use std::path::Path;
use thiserror::Error;

pub const MACOS_HAL_DRIVER_PATH: &str = "/Library/Audio/Plug-Ins/HAL/PhoneMic.driver";
pub const MACOS_SHM_NAME: &str = "/phonemic_audio_shm";
pub const MACOS_LAUNCHD_LABEL: &str = "com.t273.phonemic";

#[derive(Debug, Error)]
pub enum MacOsAudioError {
    #[error("CoreAudio AudioServerPlugIn bundle not installed at {MACOS_HAL_DRIVER_PATH}")]
    HalPluginNotInstalled,

    #[error("not running on macOS")]
    UnsupportedHost,

    #[error("I/O error: {0}")]
    Io(#[from] std::io::Error),
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct MacOsAudioEnvironment {
    pub is_macos_host: bool,
    pub hal_plugin_installed: bool,
    pub coreaudio_device_visible: bool,
    pub launchd_agent_installed: bool,
    pub notes: String,
}

pub fn probe_macos_audio() -> MacOsAudioEnvironment {
    #[cfg(target_os = "macos")]
    {
        use std::process::Command;
        let hal_installed = Path::new(MACOS_HAL_DRIVER_PATH).exists();
        let coreaudio_visible = Command::new("system_profiler")
            .args(["SPAudioDataType"])
            .output()
            .map(|o| String::from_utf8_lossy(&o.stdout).contains("PhoneMic Virtual Microphone"))
            .unwrap_or(false);

        let home = std::env::var("HOME").unwrap_or_default();
        let plist = format!("{home}/Library/LaunchAgents/{MACOS_LAUNCHD_LABEL}.plist");
        let launchd_installed = Path::new(&plist).exists();

        MacOsAudioEnvironment {
            is_macos_host: true,
            hal_plugin_installed: hal_installed,
            coreaudio_device_visible: coreaudio_visible,
            launchd_agent_installed: launchd_installed,
            notes: if hal_installed && coreaudio_visible {
                "CoreAudio PhoneMic.driver HAL plugin active".to_string()
            } else if hal_installed {
                "HAL plugin bundle exists; restart coreaudiod (sudo killall -9 coreaudiod) if device is not yet listed".to_string()
            } else {
                "AudioServerPlugIn PhoneMic.driver is not installed in /Library/Audio/Plug-Ins/HAL/"
                    .to_string()
            },
        }
    }

    #[cfg(not(target_os = "macos"))]
    {
        let _ = Path::new(MACOS_HAL_DRIVER_PATH);
        MacOsAudioEnvironment {
            is_macos_host: false,
            hal_plugin_installed: false,
            coreaudio_device_visible: false,
            launchd_agent_installed: false,
            notes: "Not running on macOS; CoreAudio AudioServerPlugIn & launchd require macOS"
                .to_string(),
        }
    }
}

pub fn render_launchd_plist(binary_path: &str) -> String {
    format!(
        "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n\
<!DOCTYPE plist PUBLIC \"-//Apple//DTD PLIST 1.0//EN\" \"http://www.apple.com/DTDs/PropertyList-1.0.dtd\">\n\
<plist version=\"1.0\">\n\
<dict>\n\
  <key>Label</key>\n\
  <string>{MACOS_LAUNCHD_LABEL}</string>\n\
  <key>ProgramArguments</key>\n\
  <array>\n\
    <string>{binary_path}</string>\n\
    <string>run-daemon</string>\n\
  </array>\n\
  <key>RunAtLoad</key>\n\
  <true/>\n\
  <key>KeepAlive</key>\n\
  <true/>\n\
</dict>\n\
</plist>\n"
    )
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn launchd_plist_renders_valid_keys() {
        let plist = render_launchd_plist("/usr/local/bin/phonemic");
        assert!(plist.contains(MACOS_LAUNCHD_LABEL));
        assert!(plist.contains("<string>run-daemon</string>"));
    }

    #[test]
    fn probe_reports_honest_non_macos_status() {
        let env = probe_macos_audio();
        #[cfg(not(target_os = "macos"))]
        {
            assert!(!env.is_macos_host);
            assert!(!env.hal_plugin_installed);
        }
    }
}
