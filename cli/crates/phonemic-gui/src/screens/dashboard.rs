//! Overview: receiver health, active link, virtual microphone and audio activity.

use crate::app::{ConfirmAction, PendingAction, PhonemicApp};
use crate::components as ui_kit;
use crate::models::{format_db, format_duration, transport_label, DaemonHealth, NavPage, Tone};
use eframe::egui::{self, RichText, Ui};

pub fn overview(app: &mut PhonemicApp, ui: &mut Ui) {
    let p = app.palette();

    // Quick actions stay visible even when the daemon is offline.
    ui_kit::card(&p, ui, |ui| {
        ui_kit::section_label(ui, &p, "Quick actions");
        ui.add_space(6.0);
        ui.horizontal_wrapped(|ui| {
            ui.spacing_mut().item_spacing.x = 8.0;
            if app.status.health.is_online() {
                if ui_kit::ghost_button(ui, &p, "Stop receiver").clicked() {
                    app.request_confirm(ConfirmAction {
                        title: "Stop receiver?",
                        body: "The virtual microphone and the active stream stop. Paired devices are kept."
                            .into(),
                        confirm_label: "Stop receiver",
                        destructive: true,
                        action: PendingAction::StopReceiver,
                    });
                }
                if ui_kit::ghost_button(ui, &p, "Restart receiver").clicked() {
                    app.restart_receiver();
                }
            } else if ui_kit::primary_button(ui, &p, "Start receiver").clicked() {
                app.start_receiver();
            }

            let muted = app.status.state.as_ref().and_then(|s| s.audio_metrics.as_ref())
                .map(|m| m.muted)
                .unwrap_or(app.config.draft.audio.muted);
            let mute_label = if muted { "Unmute microphone" } else { "Mute microphone" };
            if ui_kit::ghost_button(ui, &p, mute_label).clicked() {
                app.set_muted(!muted);
            }
            if ui_kit::ghost_button(ui, &p, "Audio settings").clicked() {
                app.set_page(NavPage::Audio);
            }
            if ui_kit::ghost_button(ui, &p, "View devices").clicked() {
                app.set_page(NavPage::Devices);
            }
        });
    });

    ui.add_space(12.0);

    if let DaemonHealth::Error(message) = app.status.health.clone() {
        ui_kit::card(&p, ui, |ui| {
            ui.label(
                RichText::new(format!("The receiver did not answer: {message}"))
                    .size(12.5)
                    .color(p.danger),
            );
            ui.add_space(4.0);
            ui.label(
                RichText::new("It may still be starting. Refresh in a moment, or check the log in Diagnostics.")
                    .size(11.5)
                    .color(p.text_muted),
            );
        });
        ui.add_space(12.0);
    }

    let state = app.status.state.clone();
    let health = app.status.health.clone();
    let levels = app.levels.levels().clone();
    let peak_hold = app.levels.peak_hold();

    crate::two_columns!(
        ui,
        {
            receiver_card(app, ui, &p, &state, &health);
            ui.add_space(12.0);
            microphone_card(app, ui, &p, &state);
        },
        {
            connection_card(app, ui, &p, &state);
            ui.add_space(12.0);
            audio_card(app, ui, &p, &state, &levels, peak_hold);
        }
    );
}

fn receiver_card(
    app: &mut PhonemicApp,
    ui: &mut Ui,
    p: &crate::theme::Palette,
    state: &Option<phonemic_core::RuntimeState>,
    health: &DaemonHealth,
) {
    ui_kit::card(p, ui, |ui| {
        ui.horizontal(|ui| {
            ui_kit::section_label(ui, p, "Receiver");
            ui.with_layout(egui::Layout::right_to_left(egui::Align::Center), |ui| {
                let (color, label) = match health {
                    DaemonHealth::Online => (p.ok, "Running"),
                    DaemonHealth::Offline => (p.text_faint, "Stopped"),
                    DaemonHealth::Unknown => (p.warn, "Checking"),
                    DaemonHealth::Error(_) => (p.danger, "Unreachable"),
                };
                ui_kit::badge(ui, p, label, color);
            });
        });
        ui.add_space(8.0);
        match state {
            Some(st) => {
                ui_kit::kv(ui, p, "Name", &app.config.draft.general.receiver_name);
                ui_kit::kv(ui, p, "Process", &format!("PID {}", st.pid));
                ui_kit::kv(ui, p, "Listening", &st.listen_addr);
                let uptime = app
                    .status
                    .uptime()
                    .map(format_duration)
                    .unwrap_or_else(|| "—".into());
                ui_kit::kv(ui, p, "Uptime", &uptime);
            }
            None => {
                ui.add_space(4.0);
                ui_kit::empty_state(
                    ui,
                    p,
                    "The receiver is stopped",
                    "Start it to expose the virtual microphone and accept a paired Android device.",
                );
                if ui_kit::primary_button(ui, p, "Start receiver").clicked() {
                    app.start_receiver();
                }
                ui.add_space(4.0);
            }
        }
    });
}

fn connection_card(
    app: &mut PhonemicApp,
    ui: &mut Ui,
    p: &crate::theme::Palette,
    state: &Option<phonemic_core::RuntimeState>,
) {
    ui_kit::card(p, ui, |ui| {
        ui_kit::section_label(ui, p, "Connection");
        ui.add_space(8.0);
        let connected = state
            .as_ref()
            .and_then(|s| s.connected_device_id.map(|id| (id, s.clone())));
        match connected {
            Some((_, st)) => {
                ui_kit::kv(
                    ui,
                    p,
                    "Device",
                    st.connected_device_name
                        .as_deref()
                        .unwrap_or("Unknown device"),
                );
                ui_kit::kv(
                    ui,
                    p,
                    "Transport",
                    st.active_transport
                        .map(transport_label)
                        .unwrap_or("Negotiating"),
                );
                ui.horizontal(|ui| {
                    let (rect, _) =
                        ui.allocate_exact_size(egui::Vec2::splat(9.0), egui::Sense::hover());
                    ui.painter().circle_filled(rect.center(), 4.0, p.ok);
                    ui.label(RichText::new("Streaming").size(12.5).color(p.text_muted));
                });
                ui.add_space(6.0);
                if ui_kit::ghost_button(ui, p, "Disconnect").clicked() {
                    app.disconnect_device();
                }
            }
            None => {
                ui.label(
                    RichText::new("No Android device is connected.")
                        .size(12.5)
                        .color(p.text_muted),
                );
                ui.add_space(2.0);
                ui.label(
                    RichText::new(
                        "Pair a phone from the Android app. Any screen shows the pairing dialog.",
                    )
                    .size(11.5)
                    .color(p.text_faint),
                );
                ui.add_space(6.0);
                if ui_kit::ghost_button(ui, p, "Open devices").clicked() {
                    app.set_page(NavPage::Devices);
                }
            }
        }
    });
}

fn microphone_card(
    app: &mut PhonemicApp,
    ui: &mut Ui,
    p: &crate::theme::Palette,
    state: &Option<phonemic_core::RuntimeState>,
) {
    ui_kit::card(p, ui, |ui| {
        ui_kit::section_label(ui, p, "Virtual microphone");
        ui.add_space(8.0);
        match state {
            Some(st) => {
                ui_kit::kv(ui, p, "Device", &st.virtual_mic_name);
                ui_kit::kv(
                    ui,
                    p,
                    "Active",
                    if st.virtual_mic_active { "Yes" } else { "No" },
                );
                let is_default = app
                    .diagnostics
                    .as_ref()
                    .and_then(|d| d.linux_audio.default_source.clone())
                    .filter(|_| cfg!(target_os = "linux"));
                ui_kit::kv(
                    ui,
                    p,
                    "Default input",
                    is_default.as_deref().unwrap_or("Not detected"),
                );
                ui.add_space(4.0);
                ui.label(
                    RichText::new(&st.virtual_mic_note)
                        .size(11.5)
                        .color(p.text_faint),
                );
                ui.add_space(6.0);
                if ui_kit::ghost_button(ui, p, "Open audio settings").clicked() {
                    app.set_page(NavPage::Audio);
                }
            }
            None => {
                ui.label(
                    RichText::new(app.config.draft.audio.virtual_device_name.as_str())
                        .size(13.0)
                        .color(p.text),
                );
                ui.add_space(2.0);
                ui.label(
                    RichText::new("Status is available when the receiver runs.")
                        .size(11.5)
                        .color(p.text_faint),
                );
            }
        }
    });
}

fn audio_card(
    app: &mut PhonemicApp,
    ui: &mut Ui,
    p: &crate::theme::Palette,
    state: &Option<phonemic_core::RuntimeState>,
    levels: &std::collections::VecDeque<f32>,
    peak_hold: f32,
) {
    ui_kit::card(p, ui, |ui| {
        ui_kit::section_label(ui, p, "Audio activity");
        ui.add_space(8.0);
        ui_kit::meter(ui, p, levels, peak_hold);
        ui.add_space(8.0);

        let metrics = state.as_ref().and_then(|s| s.audio_metrics.as_ref());
        match metrics {
            Some(m) => {
                ui_kit::kv(ui, p, "Peak", &format_db(m.peak_dbfs));
                ui_kit::kv(ui, p, "RMS", &format_db(m.rms_dbfs));
                ui_kit::kv(ui, p, "Jitter buffer", &format!("{:.1} ms", m.jitter_ms));
                ui_kit::kv(
                    ui,
                    p,
                    "Packets decoded / lost",
                    &format!("{} / {}", m.packets_decoded, m.packets_lost),
                );
                ui_kit::kv(ui, p, "Underruns", &m.underruns.to_string());
                let quality = match m.state {
                    phonemic_audio::StreamRecoveryState::Active => ("Active", p.ok),
                    phonemic_audio::StreamRecoveryState::Buffering => ("Buffering", p.warn),
                    phonemic_audio::StreamRecoveryState::Concealing => ("Concealing loss", p.warn),
                    phonemic_audio::StreamRecoveryState::Recovering => ("Recovering", p.warn),
                    phonemic_audio::StreamRecoveryState::Idle => ("Idle", p.text_faint),
                };
                ui_kit::kv(ui, p, "Quality", quality.0);
            }
            None => {
                ui.label(
                    RichText::new("No audio metrics yet. They appear when a device streams.")
                        .size(12.0)
                        .color(p.text_muted),
                );
            }
        }
    });
    // Touch the helper to keep the import useful for future screens.
    let _ = Tone::Info;
    let _ = app;
}
