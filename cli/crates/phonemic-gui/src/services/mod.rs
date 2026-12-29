//! Background services. Nothing in this module may block the egui render loop.

pub mod config_service;
pub mod daemon_client;
pub mod device_service;

use crate::models::GuiPreferences;
use eframe::egui;
use phonemic_core::RuntimeState;
use phonemic_diagnostics::DiagnosticsReport;
use phonemic_security::PairedDevice;
use std::path::PathBuf;

/// Events produced by background work and consumed once per frame by the app.
#[derive(Debug)]
pub enum AppEvent {
    /// `Ok(Some(_))` = daemon answered, `Ok(None)` = daemon is not running,
    /// `Err(_)` = the daemon could not be reached or answered with an error.
    Status(Result<Option<RuntimeState>, String>),
    Action {
        name: &'static str,
        result: Result<String, String>,
    },
    Logs(Result<Vec<String>, String>),
    ConfigSaved(Result<(), String>),
    PrefsSaved(Result<(), String>),
    Devices(Result<Vec<PairedDevice>, String>),
    Diagnostics(Result<Box<DiagnosticsReport>, String>),
    ReportExported(Result<PathBuf, String>),
}

/// Cloneable handle used by workers to post an event and wake the UI.
#[derive(Clone)]
pub struct EventSink {
    tx: std::sync::mpsc::Sender<AppEvent>,
    ctx: egui::Context,
}

impl EventSink {
    pub fn new(tx: std::sync::mpsc::Sender<AppEvent>, ctx: egui::Context) -> Self {
        Self { tx, ctx }
    }

    pub fn emit(&self, event: AppEvent) {
        // A closed channel only means the window is gone; dropping the event is correct.
        let _ = self.tx.send(event);
        self.ctx.request_repaint();
    }
}

/// Preferences live next to the receiver config so one directory holds all state.
pub fn prefs_path(config_file: &std::path::Path) -> PathBuf {
    config_file
        .parent()
        .map(|dir| dir.join("gui-preferences.toml"))
        .unwrap_or_else(|| PathBuf::from("gui-preferences.toml"))
}

pub fn load_preferences(config_file: &std::path::Path) -> GuiPreferences {
    let path = prefs_path(config_file);
    std::fs::read_to_string(path)
        .ok()
        .and_then(|raw| toml::from_str(&raw).ok())
        .unwrap_or_default()
}
