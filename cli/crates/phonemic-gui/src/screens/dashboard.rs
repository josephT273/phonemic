//! Overview: a short dashboard. Details live on their own pages.

use crate::app::{ConfirmAction, PendingAction, PhonemicApp};
use crate::components as ui_kit;
use crate::models::{format_db, format_duration, transport_label, DaemonHealth};
use crate::theme::Palette;
use eframe::egui::{self, Align, Color32, Layout, RichText, Sense, Ui, Vec2};
use phonemic_core::RuntimeState;

pub fn overview(app: &mut PhonemicApp, ui: &mut Ui) {
    let p = app.palette();
    let health = app.status.health.clone();
    let state = app.status.state.clone();

    attention(app, ui, &p, &health);
    hero(app, ui, &p, &health, &state);

    ui.add_space(12.0);
    tiles(app, ui, &p, &health, &state);

    if health.is_online() {
        ui.add_space(12.0);
        live_audio(app, ui, &p, &state);
    }
}

/// Only shown when something is wrong: a receiver that cannot be reached or a
/// process that blocks the configured ports.
fn attention(app: &mut PhonemicApp, ui: &mut Ui, p: &Palette, health: &DaemonHealth) {
    let other_pid = app.status.other_pid;
    let error_message = match health {
        DaemonHealth::Error(message) => Some(message.clone()),
        _ => app
            .status
            .last_error
            .clone()
            .filter(|_| other_pid.is_some()),
    };
    if error_message.is_none() && other_pid.is_none() {
        return;
    }

    let message =
        error_message.unwrap_or_else(|| "another receiver is running on this machine".to_string());
    ui_kit::card(p, ui, |ui| {
        ui.label(
            RichText::new("Needs attention")
                .size(12.5)
                .strong()
                .color(p.danger),
        );
        ui.add_space(2.0);
        ui.add(egui::Label::new(RichText::new(&message).size(12.0).color(p.text)).wrap());
        if let Some(pid) = other_pid {
            ui.add_space(8.0);
            if ui_kit::danger_button(ui, p, &format!("Stop receiver PID {pid}")).clicked() {
                app.request_confirm(ConfirmAction {
                    title: "Stop the other receiver?",
                    body: format!(
                        "This stops the receiver process with PID {pid}. A phone that streams to it will disconnect. Start the receiver from this app after that."
                    ),
                    confirm_label: "Stop it",
                    destructive: true,
                    action: PendingAction::StopOtherReceiver(pid),
                });
            }
        }
    });
    ui.add_space(12.0);
}

fn hero(
    app: &mut PhonemicApp,
    ui: &mut Ui,
    p: &Palette,
    health: &DaemonHealth,
    state: &Option<RuntimeState>,
) {
    ui_kit::card(p, ui, |ui| {
        if ui.available_width() >= 560.0 {
            ui.horizontal(|ui| {
                identity(app, ui, p, health, state);
                ui.with_layout(Layout::right_to_left(Align::Center), |ui| {
                    actions(app, ui, p, health, state);
                });
            });
        } else {
            ui.vertical(|ui| {
                identity(app, ui, p, health, state);
                ui.add_space(10.0);
                actions(app, ui, p, health, state);
            });
        }
    });
}

fn identity(
    app: &PhonemicApp,
    ui: &mut Ui,
    p: &Palette,
    health: &DaemonHealth,
    state: &Option<RuntimeState>,
) {
    ui_kit::section_label(ui, p, "Receiver");
    ui.add_space(2.0);
    ui.add(
        egui::Label::new(
            RichText::new(&app.config.draft.general.receiver_name)
                .size(24.0)
                .strong()
                .color(p.text),
        )
        .wrap(),
    );
    ui.add_space(4.0);

    let (color, label) = health_style(p, health);
    ui.horizontal_wrapped(|ui| {
        let (rect, _) = ui.allocate_exact_size(Vec2::splat(9.0), Sense::hover());
        ui.painter().circle_filled(rect.center(), 4.0, color);
        let mut parts = vec![label.to_string()];
        if let Some(st) = state {
            parts.push(format!("PID {}", st.pid));
            parts.push(st.listen_addr.clone());
            if let Some(uptime) = app.status.uptime().map(format_duration) {
                parts.push(format!("up {uptime}"));
            }
        }
        ui.add(
            egui::Label::new(
                RichText::new(parts.join("   ·   "))
                    .size(12.5)
                    .color(p.text_muted),
            )
            .wrap(),
        );
    });
}

fn actions(
    app: &mut PhonemicApp,
    ui: &mut Ui,
    p: &Palette,
    health: &DaemonHealth,
    state: &Option<RuntimeState>,
) {
    ui.horizontal_wrapped(|ui| {
        ui.spacing_mut().item_spacing.x = 8.0;
        if health.is_online() {
            if state
                .as_ref()
                .is_some_and(|st| st.connected_device_id.is_some())
                && ui_kit::ghost_button(ui, p, "Disconnect").clicked()
            {
                app.disconnect_device();
            }
            if ui_kit::ghost_button(ui, p, "Restart").clicked() {
                app.restart_receiver();
            }
            if ui_kit::danger_button(ui, p, "Stop receiver").clicked() {
                app.request_confirm(stop_confirm());
            }
        } else if ui_kit::primary_button(ui, p, "Start receiver").clicked() {
            app.start_receiver();
        }
    });
}

fn stop_confirm() -> ConfirmAction {
    ConfirmAction {
        title: "Stop receiver?",
        body: "The virtual microphone and the active stream stop. Paired devices are kept.".into(),
        confirm_label: "Stop receiver",
        destructive: true,
        action: PendingAction::StopReceiver,
    }
}

fn tiles(
    app: &PhonemicApp,
    ui: &mut Ui,
    p: &Palette,
    health: &DaemonHealth,
    state: &Option<RuntimeState>,
) {
    let connected = state.as_ref().filter(|s| s.connected_device_id.is_some());
    let (link_value, link_caption) = match connected {
        Some(st) => (
            st.connected_device_name
                .clone()
                .unwrap_or_else(|| "Unknown device".to_string()),
            match st.active_transport.map(transport_label) {
                Some(transport) => format!("{transport} · streaming"),
                None => "Negotiating".to_string(),
            },
        ),
        None => (
            if health.is_online() {
                "Waiting for a phone".to_string()
            } else {
                "No device".to_string()
            },
            if health.is_online() {
                "Pair from the Android app".to_string()
            } else {
                "Start the receiver first".to_string()
            },
        ),
    };

    let (mic_value, mic_caption) = match state {
        Some(st) => (
            st.virtual_mic_name.clone(),
            if st.virtual_mic_active {
                "Active".to_string()
            } else {
                "Not active".to_string()
            },
        ),
        None => (
            app.config.draft.audio.virtual_device_name.clone(),
            if health.is_online() {
                "Not active".to_string()
            } else {
                "Receiver stopped".to_string()
            },
        ),
    };

    let metrics = state.as_ref().and_then(|s| s.audio_metrics.as_ref());
    let (audio_value, audio_caption) = match metrics {
        Some(m) => (
            format_db(m.peak_dbfs),
            format!(
                "Jitter {:.0} ms · {}% volume",
                m.jitter_ms,
                (m.volume * 100.0).round() as i32
            ),
        ),
        None => (
            "—".to_string(),
            if health.is_online() {
                "No audio yet".to_string()
            } else {
                "Receiver stopped".to_string()
            },
        ),
    };

    let items = [
        ("Link", link_value, link_caption),
        ("Microphone", mic_value, mic_caption),
        ("Audio", audio_value, audio_caption),
    ];

    let width = ui.available_width();
    if width >= 640.0 {
        ui.columns(3, |columns| {
            for (index, (title, value, caption)) in items.iter().enumerate() {
                tile(&mut columns[index], p, title, value, caption);
            }
        });
    } else if width >= 430.0 {
        ui.columns(2, |columns| {
            let (title, value, caption) = &items[0];
            tile(&mut columns[0], p, title, value, caption);
            let (title, value, caption) = &items[1];
            tile(&mut columns[1], p, title, value, caption);
        });
        ui.add_space(8.0);
        let (title, value, caption) = &items[2];
        tile(ui, p, title, value, caption);
    } else {
        for (title, value, caption) in &items {
            tile(ui, p, title, value, caption);
            ui.add_space(8.0);
        }
    }
}

fn tile(ui: &mut Ui, p: &Palette, title: &str, value: &str, caption: &str) {
    ui_kit::card(p, ui, |ui| {
        // Columns justify text by default; the tile values wrap left-aligned.
        ui.with_layout(Layout::top_down(Align::LEFT), |ui| {
            ui.set_width(ui.available_width());
            ui_kit::section_label(ui, p, title);
            ui.add_space(4.0);
            ui.add(egui::Label::new(RichText::new(value).size(16.0).strong().color(p.text)).wrap());
            ui.add_space(2.0);
            ui.add(egui::Label::new(RichText::new(caption).size(11.5).color(p.text_muted)).wrap());
        });
    });
}

fn live_audio(app: &PhonemicApp, ui: &mut Ui, p: &Palette, state: &Option<RuntimeState>) {
    ui_kit::card(p, ui, |ui| {
        ui_kit::section_label(ui, p, "Live audio");
        ui.add_space(8.0);
        let levels = app.levels.levels().clone();
        ui_kit::meter(ui, p, &levels, app.levels.peak_hold());
        ui.add_space(10.0);
        match state.as_ref().and_then(|s| s.audio_metrics.as_ref()) {
            Some(m) => {
                ui.horizontal_wrapped(|ui| {
                    ui.spacing_mut().item_spacing.x = 24.0;
                    metric(ui, p, "Peak", &format_db(m.peak_dbfs));
                    metric(ui, p, "RMS", &format_db(m.rms_dbfs));
                    metric(ui, p, "Jitter", &format!("{:.1} ms", m.jitter_ms));
                    metric(ui, p, "Underruns", &m.underruns.to_string());
                });
            }
            None => {
                ui.label(
                    RichText::new("No audio metrics yet. They appear when a phone streams.")
                        .size(12.0)
                        .color(p.text_muted),
                );
            }
        }
    });
}

fn metric(ui: &mut Ui, p: &Palette, label: &str, value: &str) {
    ui.vertical(|ui| {
        ui.label(RichText::new(label).size(11.0).color(p.text_faint));
        ui.label(RichText::new(value).size(13.5).monospace().color(p.text));
    });
}

fn health_style(p: &Palette, health: &DaemonHealth) -> (Color32, &'static str) {
    match health {
        DaemonHealth::Online => (p.ok, "Running"),
        DaemonHealth::Offline => (p.text_faint, "Stopped"),
        DaemonHealth::Unknown => (p.warn, "Checking"),
        DaemonHealth::Error(_) => (p.danger, "Unreachable"),
    }
}
