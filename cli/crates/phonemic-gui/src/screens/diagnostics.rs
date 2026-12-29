//! Troubleshooting: live state, platform capability, logs and report export.

use crate::app::PhonemicApp;
use crate::components as ui_kit;
use crate::models::{format_db, transport_label, Tone};
use eframe::egui::{self, RichText, Ui};

pub fn diagnostics(app: &mut PhonemicApp, ui: &mut Ui) {
    let p = app.palette();
    ui_kit::page_heading(
        ui,
        &p,
        "Diagnostics",
        "Everything the receiver can report about this host and the current stream.",
    );

    ui.horizontal_wrapped(|ui| {
        ui.spacing_mut().item_spacing.x = 8.0;
        if ui_kit::primary_button(ui, &p, "Refresh status").clicked() {
            app.collect_diagnostics();
        }
        if ui_kit::ghost_button(ui, &p, "Clear logs").clicked() {
            app.clear_logs();
        }
        if ui_kit::ghost_button(ui, &p, "Copy report").clicked() {
            match report_json(app) {
                Ok(body) => {
                    ui.ctx().copy_text(body);
                    app.toast(Tone::Success, "Diagnostic report copied to the clipboard");
                }
                Err(err) => app.toast(Tone::Error, err),
            }
        }
        if ui_kit::ghost_button(ui, &p, "Export report").clicked() {
            match report_json(app) {
                Ok(body) => app.export_report(body),
                Err(err) => app.toast(Tone::Error, err),
            }
        }
        if app.diagnostics_busy {
            ui.add(egui::Spinner::new().size(16.0));
            ui.label(RichText::new("Collecting…").size(12.0).color(p.text_muted));
        }
    });
    ui.add_space(12.0);

    if let Some(err) = app.diagnostics_error.clone() {
        ui_kit::card(&p, ui, |ui| {
            ui.label(RichText::new(err).size(12.0).color(p.danger));
        });
        ui.add_space(12.0);
    }

    let state = app.status.state.clone();
    let health = app.status.health.clone();
    let report = app.diagnostics.clone();

    crate::two_columns!(
        ui,
        {
            ui_kit::card(&p, ui, |ui| {
                ui_kit::section_label(ui, &p, "Receiver");
                ui.add_space(6.0);
                ui_kit::kv(ui, &p, "State", health.label());
                match &state {
                    Some(st) => {
                        ui_kit::kv(ui, &p, "PID", &st.pid.to_string());
                        ui_kit::kv(ui, &p, "Listening", &st.listen_addr);
                        ui_kit::kv(ui, &p, "Control socket", &st.control_addr);
                        ui_kit::kv(
                            ui,
                            &p,
                            "Active transport",
                            st.active_transport.map(transport_label).unwrap_or("None"),
                        );
                        ui_kit::kv(
                            ui,
                            &p,
                            "Connected device",
                            st.connected_device_name.as_deref().unwrap_or("None"),
                        );
                        ui_kit::kv(
                            ui,
                            &p,
                            "Virtual microphone",
                            if st.virtual_mic_active {
                                "Active"
                            } else {
                                "Inactive"
                            },
                        );
                        ui_kit::kv(ui, &p, "Mic note", &st.virtual_mic_note);
                    }
                    None => {
                        ui.label(
                            RichText::new("No runtime state is available.")
                                .size(12.0)
                                .color(p.text_muted),
                        );
                    }
                }
            });

            ui.add_space(12.0);
            ui_kit::card(&p, ui, |ui| {
                ui_kit::section_label(ui, &p, "Audio engine");
                ui.add_space(6.0);
                match state.as_ref().and_then(|s| s.audio_metrics.as_ref()) {
                    Some(m) => {
                        ui_kit::kv(ui, &p, "Stream state", &format!("{:?}", m.state));
                        ui_kit::kv(ui, &p, "Peak", &format_db(m.peak_dbfs));
                        ui_kit::kv(ui, &p, "RMS", &format_db(m.rms_dbfs));
                        ui_kit::kv(ui, &p, "Jitter", &format!("{:.1} ms", m.jitter_ms));
                        ui_kit::kv(ui, &p, "Buffered frames", &m.buffered_frames.to_string());
                        ui_kit::kv(ui, &p, "Decoded", &m.packets_decoded.to_string());
                        ui_kit::kv(ui, &p, "Lost", &m.packets_lost.to_string());
                        ui_kit::kv(ui, &p, "Late dropped", &m.packets_late_dropped.to_string());
                        ui_kit::kv(
                            ui,
                            &p,
                            "FEC recovered",
                            &m.packets_fec_recovered.to_string(),
                        );
                        ui_kit::kv(ui, &p, "Underruns", &m.underruns.to_string());
                        ui_kit::kv(ui, &p, "Clipping", &m.clipping_events.to_string());
                        ui_kit::kv(ui, &p, "Volume", &format!("{:.0}%", m.volume * 100.0));
                        ui_kit::kv(ui, &p, "Muted", if m.muted { "Yes" } else { "No" });
                    }
                    None => {
                        ui.label(
                            RichText::new("No audio metrics. Start a stream to collect them.")
                                .size(12.0)
                                .color(p.text_muted),
                        );
                    }
                }
            });
        },
        {
            ui_kit::card(&p, ui, |ui| {
                ui_kit::section_label(ui, &p, "Platform");
                ui.add_space(6.0);
                match &report {
                    Some(report) => {
                        ui_kit::kv(
                            ui,
                            &p,
                            "OS / arch",
                            &format!("{} / {}", report.os, report.arch),
                        );
                        ui_kit::kv(ui, &p, "Config path", &report.config_path);
                        ui_kit::kv(ui, &p, "Trust store", &report.trust_store_path);
                        ui_kit::kv(
                            ui,
                            &p,
                            "Paired devices",
                            &report.paired_device_count.to_string(),
                        );
                        ui_kit::kv(
                            ui,
                            &p,
                            "Virtual mic ready",
                            if report.virtual_mic_ready_on_current_host {
                                "Yes"
                            } else {
                                "No"
                            },
                        );
                        ui_kit::kv(
                            ui,
                            &p,
                            "Crypto self-test",
                            if report.crypto_self_test_passed {
                                "Pass"
                            } else {
                                "Fail"
                            },
                        );
                        ui_kit::kv(
                            ui,
                            &p,
                            "Opus pipeline self-test",
                            if report.opus_pipeline_self_test_passed {
                                "Pass"
                            } else {
                                "Fail"
                            },
                        );
                        ui.add_space(6.0);
                        ui_kit::section_label(ui, &p, "Audio backend");
                        ui.add_space(4.0);
                        ui.label(
                            RichText::new(&report.linux_audio.notes)
                                .size(11.0)
                                .color(p.text_faint),
                        );
                        ui.label(
                            RichText::new(&report.windows_audio.notes)
                                .size(11.0)
                                .color(p.text_faint),
                        );
                        ui.label(
                            RichText::new(&report.macos_audio.notes)
                                .size(11.0)
                                .color(p.text_faint),
                        );
                        if !report.recommendations.is_empty() {
                            ui.add_space(6.0);
                            ui_kit::section_label(ui, &p, "Recommendations");
                            ui.add_space(4.0);
                            for tip in &report.recommendations {
                                ui.label(
                                    RichText::new(format!("• {tip}")).size(11.0).color(p.warn),
                                );
                            }
                        }
                    }
                    None => {
                        ui.label(
                            RichText::new("Run Refresh status to probe this host.")
                                .size(12.0)
                                .color(p.text_muted),
                        );
                    }
                }
            });
        }
    );

    ui.add_space(12.0);
    logs_card(app, ui, &p);
}

fn logs_card(app: &mut PhonemicApp, ui: &mut Ui, p: &crate::theme::Palette) {
    ui_kit::card(p, ui, |ui| {
        ui.horizontal(|ui| {
            ui_kit::section_label(ui, p, "Recent logs");
            ui.with_layout(egui::Layout::right_to_left(egui::Align::Center), |ui| {
                if ui_kit::ghost_button(ui, p, "Reload").clicked() {
                    app.load_logs();
                }
                ui.label(
                    RichText::new(format!("{} lines", app.logs.len()))
                        .size(11.0)
                        .color(p.text_faint),
                );
            });
        });
        ui.add_space(6.0);
        if !app.logs_loaded {
            ui.label(
                RichText::new("Log lines load with Refresh status.")
                    .size(11.5)
                    .color(p.text_faint),
            );
            return;
        }
        if app.logs.is_empty() {
            ui_kit::empty_state(ui, p, "No log lines", "The daemon log is empty.");
            return;
        }
        egui::ScrollArea::vertical()
            .max_height(260.0)
            .auto_shrink([false, false])
            .show(ui, |ui| {
                for line in &app.logs {
                    ui.label(
                        RichText::new(line)
                            .size(11.0)
                            .monospace()
                            .color(p.text_muted),
                    );
                }
            });
    });
}

fn report_json(app: &PhonemicApp) -> Result<String, String> {
    let mut value = serde_json::Map::new();
    value.insert(
        "generated_at".into(),
        serde_json::Value::String(crate::app::now_stamp()),
    );
    value.insert(
        "gui_version".into(),
        serde_json::Value::String(env!("CARGO_PKG_VERSION").to_string()),
    );
    value.insert(
        "daemon_health".into(),
        serde_json::Value::String(app.status.health.label().to_string()),
    );
    if let Some(state) = &app.status.state {
        value.insert(
            "runtime_state".into(),
            serde_json::to_value(state).map_err(|e| e.to_string())?,
        );
    }
    if let Some(report) = &app.diagnostics {
        value.insert(
            "diagnostics".into(),
            serde_json::to_value(report.as_ref()).map_err(|e| e.to_string())?,
        );
    }
    value.insert(
        "config".into(),
        serde_json::to_value(&app.config.saved).map_err(|e| e.to_string())?,
    );
    value.insert(
        "recent_logs".into(),
        serde_json::to_value(&app.logs).map_err(|e| e.to_string())?,
    );
    serde_json::to_string_pretty(&serde_json::Value::Object(value)).map_err(|e| e.to_string())
}
