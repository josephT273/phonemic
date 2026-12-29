//! Central configuration service: validate, persist, and compare drafts.

use super::{prefs_path, AppEvent, EventSink};
use crate::models::GuiPreferences;
use phonemic_config::{AppPaths, PhoneMicConfig};

pub struct ConfigService {
    pub paths: AppPaths,
    /// Working copy edited by the screens.
    pub draft: PhoneMicConfig,
    /// Last successfully persisted copy, used for dirty and restart detection.
    pub saved: PhoneMicConfig,
    pub prefs: GuiPreferences,
    pub save_in_flight: bool,
    pub load_error: Option<String>,
    events: EventSink,
}

impl ConfigService {
    pub fn load(paths: AppPaths, events: EventSink) -> Self {
        let prefs = super::load_preferences(&paths.config_file);
        let config_path = paths.config_file.display().to_string();
        let (draft, load_error) = match PhoneMicConfig::load_or_create(&paths.config_file) {
            Ok(cfg) => {
                let validation_error = cfg.validate().err().map(|err| err.to_string());
                (cfg, validation_error)
            }
            Err(err) => (
                PhoneMicConfig::default(),
                Some(format!(
                    "cannot read {config_path}: {err}. Defaults are shown; saving will replace the file."
                )),
            ),
        };

        Self {
            paths,
            saved: draft.clone(),
            draft,
            prefs,
            save_in_flight: false,
            load_error,
            events,
        }
    }

    pub fn is_dirty(&self) -> bool {
        !configs_equal(&self.draft, &self.saved)
    }

    pub fn validation_error(&self) -> Option<String> {
        self.draft.validate().err().map(|err| err.to_string())
    }

    /// Fields that only take effect after the receiver restarts.
    pub fn restart_required(&self) -> Vec<&'static str> {
        let mut fields = Vec::new();
        if self.draft.general.receiver_name != self.saved.general.receiver_name {
            fields.push("Receiver name");
        }
        if self.draft.network.listen_host != self.saved.network.listen_host
            || self.draft.network.listen_port != self.saved.network.listen_port
        {
            fields.push("Listening address");
        }
        if self.draft.network.discovery_port != self.saved.network.discovery_port {
            fields.push("Discovery port");
        }
        if self.draft.audio.virtual_device_name != self.saved.audio.virtual_device_name {
            fields.push("Virtual microphone name");
        }
        if self.draft.audio.sample_rate_hz != self.saved.audio.sample_rate_hz {
            fields.push("Sample rate");
        }
        if self.draft.audio.channels != self.saved.audio.channels {
            fields.push("Channel count");
        }
        if self.draft.audio.frame_duration_ms != self.saved.audio.frame_duration_ms {
            fields.push("Frame duration");
        }
        if self.draft.audio.target_jitter_ms != self.saved.audio.target_jitter_ms
            || self.draft.audio.max_jitter_ms != self.saved.audio.max_jitter_ms
        {
            fields.push("Jitter buffer");
        }
        fields
    }

    pub fn discard(&mut self) {
        self.draft = self.saved.clone();
    }

    pub fn reset_draft_to_defaults(&mut self) {
        self.draft = PhoneMicConfig::default();
    }

    /// Persist the draft on a worker thread. The service never writes on the UI thread.
    pub fn save(&mut self) {
        if self.save_in_flight {
            return;
        }
        if let Some(err) = self.validation_error() {
            self.events.emit(AppEvent::ConfigSaved(Err(err)));
            return;
        }
        let path = self.paths.config_file.clone();
        let draft = self.draft.clone();
        let events = self.events.clone();
        self.save_in_flight = true;
        std::thread::Builder::new()
            .name("phonemic-config-save".into())
            .spawn(move || {
                let result = PhoneMicConfig::update(&path, |current| *current = draft.clone())
                    .map(|_| ())
                    .map_err(|err| err.to_string());
                events.emit(AppEvent::ConfigSaved(result));
            })
            .ok();
    }

    pub fn mark_saved(&mut self, ok: bool) {
        self.save_in_flight = false;
        if ok {
            self.saved = self.draft.clone();
        }
    }

    pub fn save_prefs(&self) {
        let path = prefs_path(&self.paths.config_file);
        let prefs = self.prefs.clone();
        let events = self.events.clone();
        std::thread::Builder::new()
            .name("phonemic-prefs-save".into())
            .spawn(move || {
                let result = write_prefs(&path, &prefs);
                events.emit(AppEvent::PrefsSaved(result));
            })
            .ok();
    }
}

fn write_prefs(path: &std::path::Path, prefs: &GuiPreferences) -> Result<(), String> {
    if let Some(parent) = path.parent() {
        std::fs::create_dir_all(parent).map_err(|err| err.to_string())?;
    }
    let body = toml::to_string_pretty(prefs).map_err(|err| err.to_string())?;
    let tmp = path.with_extension(format!("toml.tmp{}", std::process::id()));
    std::fs::write(&tmp, body).map_err(|err| err.to_string())?;
    std::fs::rename(&tmp, path).map_err(|err| err.to_string())
}

fn configs_equal(a: &PhoneMicConfig, b: &PhoneMicConfig) -> bool {
    a.general.receiver_name == b.general.receiver_name
        && a.general.auto_connect_paired == b.general.auto_connect_paired
        && a.general.log_level == b.general.log_level
        && a.network.listen_host == b.network.listen_host
        && a.network.listen_port == b.network.listen_port
        && a.network.discovery_port == b.network.discovery_port
        && a.network.transport_priority == b.network.transport_priority
        && a.network.preferred_transport == b.network.preferred_transport
        && a.network.auto_fallback == b.network.auto_fallback
        && a.network.allow_adb_usb_fallback == b.network.allow_adb_usb_fallback
        && a.network.bluetooth_enabled == b.network.bluetooth_enabled
        && a.audio.virtual_device_name == b.audio.virtual_device_name
        && a.audio.sample_rate_hz == b.audio.sample_rate_hz
        && a.audio.channels == b.audio.channels
        && a.audio.frame_duration_ms == b.audio.frame_duration_ms
        && a.audio.target_jitter_ms == b.audio.target_jitter_ms
        && a.audio.max_jitter_ms == b.audio.max_jitter_ms
        && (a.audio.volume - b.audio.volume).abs() < f32::EPSILON
        && a.audio.muted == b.audio.muted
        && a.audio.set_as_default_source == b.audio.set_as_default_source
        && a.audio.restore_previous_default_source == b.audio.restore_previous_default_source
}
