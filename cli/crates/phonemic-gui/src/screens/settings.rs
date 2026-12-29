//! General application and receiver settings.

use crate::app::{ConfirmAction, PendingAction, PhonemicApp};
use crate::components as ui_kit;
use crate::models::Tone;
use eframe::egui::{self, RichText, Ui};
use phonemic_config::SUPPORTED_LOG_LEVELS;

pub fn settings(app: &mut PhonemicApp, ui: &mut Ui) {
    let p = app.palette();
    ui_kit::page_heading(
        ui,
        &p,
        "Settings",
        "Receiver identity, logging and desktop appearance.",
    );

    crate::two_columns!(
        ui,
        {
            ui_kit::card(&p, ui, |ui| {
                ui_kit::section_label(ui, &p, "Receiver");
                ui.add_space(6.0);
                ui_kit::field_row(
                    ui,
                    &p,
                    "Display name",
                    "Shown to Android devices during discovery and pairing",
                    |ui| {
                        ui.add(
                            egui::TextEdit::singleline(&mut app.config.draft.general.receiver_name)
                                .desired_width(190.0),
                        );
                    },
                );
                ui.add_space(6.0);
                ui_kit::toggle_row(
                    ui,
                    &p,
                    "Auto-connect paired devices",
                    "Reconnect to a trusted device without asking again",
                    &mut app.config.draft.general.auto_connect_paired,
                );
                ui.add_space(4.0);
                ui_kit::field_row(
                    ui,
                    &p,
                    "Log level",
                    "Detail kept in the daemon log file",
                    |ui| {
                        egui::ComboBox::from_id_salt("log_level")
                            .selected_text(app.config.draft.general.log_level.to_uppercase())
                            .width(130.0)
                            .show_ui(ui, |ui| {
                                for level in SUPPORTED_LOG_LEVELS {
                                    ui.selectable_value(
                                        &mut app.config.draft.general.log_level,
                                        level.to_string(),
                                        level.to_uppercase(),
                                    );
                                }
                            });
                    },
                );
                if let Some(err) = app.config.validation_error() {
                    ui.add_space(4.0);
                    ui.label(RichText::new(err).size(11.5).color(p.danger));
                }
            });

            ui.add_space(12.0);
            ui.horizontal_wrapped(|ui| {
                ui.spacing_mut().item_spacing.x = 8.0;
                if ui_kit::primary_button(ui, &p, "Save").clicked() {
                    if app.config.validation_error().is_some() {
                        app.toast(Tone::Error, "Fix the highlighted values before saving.");
                    } else {
                        app.config.save();
                    }
                }
                if ui_kit::ghost_button(ui, &p, "Apply").clicked() {
                    if app.config.validation_error().is_some() {
                        app.toast(Tone::Error, "Fix the highlighted values before saving.");
                    } else {
                        app.commit_volume();
                        app.config.save();
                    }
                }
                if ui_kit::ghost_button(ui, &p, "Discard").clicked() {
                    app.config.discard();
                }
                if ui_kit::ghost_button(ui, &p, "Reset to defaults").clicked() {
                    app.request_confirm(ConfirmAction {
                        title: "Reset receiver settings?",
                        body: "All form values return to their defaults. Nothing is written until you save."
                            .into(),
                        confirm_label: "Reset to defaults",
                        destructive: false,
                        action: PendingAction::ResetConfig,
                    });
                }
            });
            ui.add_space(6.0);
            ui.label(
                RichText::new("Ctrl+S saves. Escape closes dialogs. Ctrl+1…6 switch pages.")
                    .size(11.0)
                    .color(p.text_faint),
            );
        },
        {
            ui_kit::card(&p, ui, |ui| {
                ui_kit::section_label(ui, &p, "Appearance");
                ui.add_space(6.0);
                ui_kit::toggle_row(
                    ui,
                    &p,
                    "Dark theme",
                    "Off uses the light palette",
                    &mut app.config.prefs.dark_theme,
                );
                if ui_kit::ghost_button(ui, &p, "Apply theme").clicked() {
                    app.set_theme_pref(app.config.prefs.dark_theme);
                }
                ui.add_space(4.0);
                ui.label(
                    RichText::new(
                        "The theme is stored in gui-preferences.toml, not in the receiver config.",
                    )
                    .size(11.0)
                    .color(p.text_faint),
                );
            });

            ui.add_space(12.0);
            ui_kit::card(&p, ui, |ui| {
                ui_kit::section_label(ui, &p, "Locations");
                ui.add_space(6.0);
                ui_kit::kv(
                    ui,
                    &p,
                    "Configuration",
                    &app.paths.config_file.display().to_string(),
                );
                ui_kit::kv(
                    ui,
                    &p,
                    "Trust store",
                    &app.paths.trust_store_file.display().to_string(),
                );
                ui_kit::kv(
                    ui,
                    &p,
                    "Runtime state",
                    &app.paths.state_file.display().to_string(),
                );
                ui_kit::kv(
                    ui,
                    &p,
                    "Log file",
                    &app.paths.log_file.display().to_string(),
                );
                ui.add_space(4.0);
                ui.label(
                    RichText::new("The GUI never edits the trust store or runtime state directly.")
                        .size(11.0)
                        .color(p.text_faint),
                );
            });

            ui.add_space(12.0);
            ui_kit::card(&p, ui, |ui| {
                ui_kit::section_label(ui, &p, "Application");
                ui.add_space(6.0);
                ui_kit::kv(ui, &p, "Phonemic Desktop", env!("CARGO_PKG_VERSION"));
                ui_kit::kv(
                    ui,
                    &p,
                    "Host",
                    &format!("{} {}", std::env::consts::OS, std::env::consts::ARCH),
                );
                ui_kit::kv(ui, &p, "Interface", "egui / eframe");
                ui_kit::kv(ui, &p, "License", "Apache-2.0");
                ui.add_space(6.0);
                if ui_kit::ghost_button(ui, &p, "About Phonemic Desktop").clicked() {
                    app.open_about();
                }
            });
        }
    );
}
