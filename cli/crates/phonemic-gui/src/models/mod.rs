//! Typed view models shared by the GUI screens. No rendering here.

use chrono::{DateTime, Utc};
use phonemic_core::RuntimeState;
use phonemic_protocol::TransportKind;
use serde::{Deserialize, Serialize};
use std::collections::VecDeque;
use std::time::Instant;

#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
pub enum NavPage {
    Overview,
    Audio,
    Devices,
    Connection,
    Settings,
    Diagnostics,
}

impl NavPage {
    pub const ALL: [NavPage; 6] = [
        NavPage::Overview,
        NavPage::Audio,
        NavPage::Devices,
        NavPage::Connection,
        NavPage::Settings,
        NavPage::Diagnostics,
    ];

    pub fn title(self) -> &'static str {
        match self {
            NavPage::Overview => "Overview",
            NavPage::Audio => "Audio",
            NavPage::Devices => "Devices",
            NavPage::Connection => "Connection",
            NavPage::Settings => "Settings",
            NavPage::Diagnostics => "Diagnostics",
        }
    }

    pub fn subtitle(self) -> &'static str {
        match self {
            NavPage::Overview => "Receiver health, live link and audio activity",
            NavPage::Audio => "Virtual microphone format, jitter buffer and output level",
            NavPage::Devices => "Android devices trusted by this receiver",
            NavPage::Connection => "Transports, listening address and fallback order",
            NavPage::Settings => "Receiver identity, logging and appearance",
            NavPage::Diagnostics => "Platform capability, logs and troubleshooting data",
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum DaemonHealth {
    Unknown,
    Online,
    Offline,
    Error(String),
}

impl DaemonHealth {
    pub fn is_online(&self) -> bool {
        matches!(self, DaemonHealth::Online)
    }

    pub fn label(&self) -> &'static str {
        match self {
            DaemonHealth::Unknown => "Checking…",
            DaemonHealth::Online => "Running",
            DaemonHealth::Offline => "Stopped",
            DaemonHealth::Error(_) => "Unreachable",
        }
    }
}

#[derive(Debug, Clone)]
pub struct StatusSnapshot {
    pub health: DaemonHealth,
    pub state: Option<RuntimeState>,
    pub checked_at: Option<Instant>,
    pub last_error: Option<String>,
    /// PID of another receiver that blocks this one, when the app can name it.
    pub other_pid: Option<u32>,
}

impl Default for StatusSnapshot {
    fn default() -> Self {
        Self {
            health: DaemonHealth::Unknown,
            state: None,
            checked_at: None,
            last_error: None,
            other_pid: None,
        }
    }
}

impl StatusSnapshot {
    pub fn uptime(&self) -> Option<chrono::Duration> {
        let state = self.state.as_ref()?;
        Some(Utc::now().signed_duration_since(state.started_at))
    }
}

/// Smoothed meter history for the overview and audio screens.
#[derive(Debug, Default)]
pub struct LevelHistory {
    levels: VecDeque<f32>,
    peak_hold: f32,
}

impl LevelHistory {
    pub const LEN: usize = 64;

    pub fn push_db(&mut self, peak_dbfs: f32) {
        let level = dbfs_to_level(peak_dbfs);
        if self.levels.len() >= Self::LEN {
            self.levels.pop_front();
        }
        self.levels.push_back(level);
        self.peak_hold = self.peak_hold.max(level);
    }

    pub fn decay(&mut self, dt_secs: f32) {
        let decay = (dt_secs * 0.9).clamp(0.0, 1.0);
        self.peak_hold = (self.peak_hold - decay).max(0.0);
    }

    pub fn levels(&self) -> &VecDeque<f32> {
        &self.levels
    }

    pub fn peak_hold(&self) -> f32 {
        self.peak_hold
    }
}

pub fn dbfs_to_level(dbfs: f32) -> f32 {
    if !dbfs.is_finite() {
        return 0.0;
    }
    ((dbfs + 60.0) / 60.0).clamp(0.0, 1.0)
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Tone {
    Info,
    Success,
    Warning,
    Error,
}

#[derive(Debug, Clone)]
pub struct Toast {
    pub text: String,
    pub tone: Tone,
    pub born: Instant,
}

impl Toast {
    pub fn is_expired(&self) -> bool {
        self.born.elapsed().as_secs_f32() > 6.0
    }
}

/// Persisted GUI preferences (separate from the receiver configuration).
#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct GuiPreferences {
    pub dark_theme: bool,
    pub last_page: String,
    pub show_sidebar_labels: bool,
}

impl Default for GuiPreferences {
    fn default() -> Self {
        Self {
            dark_theme: true,
            last_page: "Overview".to_string(),
            show_sidebar_labels: true,
        }
    }
}

impl GuiPreferences {
    pub fn page(&self) -> NavPage {
        NavPage::ALL
            .iter()
            .copied()
            .find(|p| p.title() == self.last_page)
            .unwrap_or(NavPage::Overview)
    }
}

pub fn transport_label(kind: TransportKind) -> &'static str {
    match kind {
        TransportKind::Usb => "USB",
        TransportKind::Wifi => "Wi-Fi",
        TransportKind::Bluetooth => "Bluetooth",
    }
}

pub fn format_duration(duration: chrono::Duration) -> String {
    let secs = duration.num_seconds().max(0);
    let hours = secs / 3600;
    let minutes = (secs % 3600) / 60;
    let seconds = secs % 60;
    if hours > 0 {
        format!("{hours}h {minutes:02}m")
    } else if minutes > 0 {
        format!("{minutes}m {seconds:02}s")
    } else {
        format!("{seconds}s")
    }
}

pub fn format_db(value: f32) -> String {
    if !value.is_finite() || value <= -119.0 {
        "silent".to_string()
    } else {
        format!("{value:.1} dBFS")
    }
}

/// Pull `PID 1234` out of a status message so the UI can offer to stop it.
pub fn extract_pid(message: &str) -> Option<u32> {
    let start = message.find("PID ")? + 4;
    let digits: String = message[start..]
        .chars()
        .take_while(|ch| ch.is_ascii_digit())
        .collect();
    digits.parse().ok()
}

pub fn format_ago(then: Option<DateTime<Utc>>) -> String {
    let Some(then) = then else {
        return "never".to_string();
    };
    let secs = Utc::now().signed_duration_since(then).num_seconds().max(0);
    if secs < 60 {
        format!("{secs}s ago")
    } else if secs < 3600 {
        format!("{}m ago", secs / 60)
    } else if secs < 86_400 {
        format!("{}h ago", secs / 3600)
    } else {
        format!("{}d ago", secs / 86_400)
    }
}
