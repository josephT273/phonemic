//! Audio settings for the virtual microphone and jitter buffer.

use crate::app::PhonemicApp;
use crate::components as ui_kit;
use crate::models::{format_db, Tone};
use eframe::egui::{self, RichText, Ui};
use phonemic_config::{SUPPORTED_FRAME_DURATIONS_MS, SUPPORTED_SAMPLE_RATES};

pub fn audio(app: &mut PhonemicApp, ui: &mut Ui) {
    let p = app.palette();
    let restart = app.config.restart_required();
    let validation = app.config.validation_error();

    ui_kit::page_heading(
        ui,
        &p,
        "Audio",
        "Output format, latency budget and monitoring level for the virtual microphone.",
    );

    if !restart.is_empty() {
        ui_kit::card(&p, ui, |ui| {
            ui.horizontal_wrapped(|ui| {
                ui.label(
                    RichText::new(format!("Restart needed for: {}.", restart.join(", ")))
                        .size(12.0)
                        .color(p.warn),
                );
                if ui_kit::ghost_button(ui, &p, "Restart receiver").clicked() {
                    app.restart_receiver();
                }
            });
        });
        ui.add_space(10.0);
    }

    if let Some(err) = &validation {
        ui_kit::card(&p, ui, |ui| {
            ui.label(RichText::new(err).size(12.0).color(p.danger));
        });
        ui.add_space(10.0);
    }

    crate::two_columns!(
        ui,
        {
            ui_kit::card(&p, ui, |ui| {
                ui_kit::section_label(ui, &p, "Virtual microphone");
                ui.add_space(6.0);
                let draft = &mut app.config.draft;

                ui_kit::field_row(
                    ui,
                    &p,
                    "Device name",
                    "Name shown by the operating system",
                    |ui| {
                        ui.add(
                            egui::TextEdit::singleline(&mut draft.audio.virtual_device_name)
                                .desired_width(190.0),
                        );
                    },
                );
                ui.add_space(6.0);

                ui_kit::field_row(ui, &p, "Sample rate", "Driver output rate", |ui| {
                    egui::ComboBox::from_id_salt("audio_sample_rate")
                        .selected_text(format!("{} Hz", draft.audio.sample_rate_hz))
                        .width(130.0)
                        .show_ui(ui, |ui| {
                            for rate in SUPPORTED_SAMPLE_RATES {
                                ui.selectable_value(
                                    &mut draft.audio.sample_rate_hz,
                                    rate,
                                    format!("{rate} Hz"),
                                );
                            }
                        });
                });

                ui_kit::field_row(ui, &p, "Channels", "Mono is the protocol default", |ui| {
                    egui::ComboBox::from_id_salt("audio_channels")
                        .selected_text(match draft.audio.channels {
                            1 => "Mono",
                            _ => "Stereo",
                        })
                        .width(130.0)
                        .show_ui(ui, |ui| {
                            ui.selectable_value(&mut draft.audio.channels, 1, "Mono");
                            ui.selectable_value(&mut draft.audio.channels, 2, "Stereo");
                        });
                });

                ui_kit::field_row(ui, &p, "Frame duration", "Opus packet length", |ui| {
                    egui::ComboBox::from_id_salt("audio_frame_ms")
                        .selected_text(format!("{} ms", draft.audio.frame_duration_ms))
                        .width(130.0)
                        .show_ui(ui, |ui| {
                            for ms in SUPPORTED_FRAME_DURATIONS_MS {
                                ui.selectable_value(
                                    &mut draft.audio.frame_duration_ms,
                                    ms,
                                    format!("{ms} ms"),
                                );
                            }
                        });
                });

                ui.add_space(8.0);
                ui_kit::section_label(ui, &p, "Jitter buffer");
                ui.add_space(4.0);
                ui.label(
                    RichText::new(
                        "A larger target absorbs more network variation but adds latency.",
                    )
                    .size(11.5)
                    .color(p.text_faint),
                );
                ui.add_space(4.0);
                ui.spacing_mut().slider_width = (ui.available_width() - 110.0).clamp(90.0, 220.0);
                ui.add(
                    egui::Slider::new(&mut draft.audio.target_jitter_ms, 10..=120)
                        .text("Target")
                        .suffix(" ms"),
                );
                let max_floor = draft.audio.target_jitter_ms;
                if draft.audio.max_jitter_ms < max_floor {
                    draft.audio.max_jitter_ms = max_floor;
                }
                ui.add(
                    egui::Slider::new(&mut draft.audio.max_jitter_ms, max_floor..=500)
                        .text("Maximum")
                        .suffix(" ms"),
                );

                ui.add_space(8.0);
                ui_kit::section_label(ui, &p, "Output");
                ui.add_space(4.0);
                let mut percent = (draft.audio.volume * 100.0).round();
                let response = ui.add(
                    egui::Slider::new(&mut percent, 0.0..=200.0)
                        .text("Volume")
                        .suffix(" %")
                        .fixed_decimals(0),
                );
                if response.changed() {
                    app.set_volume_live(percent / 100.0);
                }
                if response.drag_stopped() {
                    app.commit_volume();
                }

                let muted = app.config.draft.audio.muted;
                if ui_kit::toggle_row(
                    ui,
                    &p,
                    "Mute output",
                    "Keep the stream running but silence the virtual microphone",
                    &mut app.config.draft.audio.muted,
                ) {
                    app.set_muted(!muted);
                }

                ui.add_space(8.0);
                ui_kit::section_label(ui, &p, "System integration");
                ui.add_space(4.0);
                ui_kit::toggle_row(
                    ui,
                    &p,
                    "Set as default input",
                    "Ask the OS to use this device as the default recording source",
                    &mut app.config.draft.audio.set_as_default_source,
                );
                ui_kit::toggle_row(
                    ui,
                    &p,
                    "Restore previous input",
                    "Put the old default back when the receiver stops",
                    &mut app.config.draft.audio.restore_previous_default_source,
                );
                if cfg!(not(target_os = "linux")) {
                    ui.label(
                        RichText::new(
                            "Default input switching is only wired up on Linux (PipeWire/PulseAudio) today.",
                        )
                        .size(11.0)
                        .color(p.text_faint),
                    );
                }
            });

            ui.add_space(12.0);
            save_bar(app, ui, &p);
        },
        {
            live_monitor(app, ui, &p);
        }
    );
}

fn save_bar(app: &mut PhonemicApp, ui: &mut Ui, p: &crate::theme::Palette) {
    let dirty = app.config.is_dirty();
    let invalid = app.config.validation_error().is_some();
    ui.horizontal_wrapped(|ui| {
        ui.spacing_mut().item_spacing.x = 8.0;
        let save = ui_kit::primary_button(ui, p, "Save settings");
        if save.clicked() {
            if invalid {
                app.toast(Tone::Error, "Fix the highlighted values before saving.");
            } else {
                app.config.save();
            }
        }
        if ui_kit::ghost_button(ui, p, "Discard changes").clicked() {
            app.config.discard();
            app.toast(Tone::Info, "Changes discarded");
        }
        if ui_kit::ghost_button(ui, p, "Restore defaults").clicked() {
            app.request_confirm(crate::app::ConfirmAction {
                title: "Restore default audio settings?",
                body:
                    "The form returns to the built-in defaults. Nothing is written until you save."
                        .into(),
                confirm_label: "Restore defaults",
                destructive: false,
                action: crate::app::PendingAction::ResetConfig,
            });
        }
        if dirty {
            ui.label(RichText::new("Unsaved changes").size(11.5).color(p.warn));
        }
    });
}

fn live_monitor(app: &mut PhonemicApp, ui: &mut Ui, p: &crate::theme::Palette) {
    ui_kit::card(p, ui, |ui| {
        ui_kit::section_label(ui, p, "Live monitor");
        ui.add_space(6.0);
        if !app.status.health.is_online() {
            ui_kit::empty_state(
                ui,
                p,
                "Receiver not running",
                "Levels and jitter appear here when the receiver is started.",
            );
            return;
        }
        let metrics = app
            .status
            .state
            .as_ref()
            .and_then(|s| s.audio_metrics.clone());
        let levels = app.levels.levels().clone();
        ui_kit::meter(ui, p, &levels, app.levels.peak_hold());
        ui.add_space(8.0);
        match metrics {
            Some(m) => {
                ui_kit::kv(ui, p, "Peak", &format_db(m.peak_dbfs));
                ui_kit::kv(ui, p, "RMS", &format_db(m.rms_dbfs));
                ui_kit::kv(ui, p, "Jitter", &format!("{:.1} ms", m.jitter_ms));
                ui_kit::kv(ui, p, "Buffered frames", &m.buffered_frames.to_string());
                ui_kit::kv(ui, p, "Underruns", &m.underruns.to_string());
                ui_kit::kv(ui, p, "Clipping events", &m.clipping_events.to_string());
            }
            None => {
                ui.label(
                    RichText::new("Waiting for audio metrics…")
                        .size(12.0)
                        .color(p.text_muted),
                );
            }
        }
    });

    ui.add_space(12.0);
    ui_kit::card(p, ui, |ui| {
        ui_kit::section_label(ui, p, "Applied by the receiver");
        ui.add_space(6.0);
        let state_mic = app
            .status
            .state
            .as_ref()
            .map(|s| s.virtual_mic_name.clone())
            .unwrap_or_else(|| "—".to_string());
        ui_kit::kv(ui, p, "Virtual device", &state_mic);
        ui_kit::kv(
            ui,
            p,
            "Configured rate",
            &format!("{} Hz", app.config.saved.audio.sample_rate_hz),
        );
        ui_kit::kv(
            ui,
            p,
            "Configured channels",
            match app.config.saved.audio.channels {
                1 => "Mono",
                _ => "Stereo",
            },
        );
        ui.add_space(6.0);
        ui.label(
            RichText::new(
                "Mute and volume apply immediately. Format and buffer changes need a restart.",
            )
            .size(11.5)
            .color(p.text_faint),
        );
    });
}
