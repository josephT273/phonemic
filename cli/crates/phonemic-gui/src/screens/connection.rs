//! Transport order, fallback rules and listening addresses.

use crate::app::PhonemicApp;
use crate::components as ui_kit;
use crate::models::{transport_label, Tone};
use eframe::egui::{self, RichText, Ui};
use phonemic_protocol::TransportKind;

pub fn connection(app: &mut PhonemicApp, ui: &mut Ui) {
    let p = app.palette();
    ui_kit::page_heading(
        ui,
        &p,
        "Connection",
        "Where the receiver listens and which transport it prefers.",
    );

    let restart = app
        .config
        .restart_required()
        .iter()
        .any(|f| matches!(*f, "Listening address" | "Discovery port"));
    if restart {
        ui_kit::card(&p, ui, |ui| {
            ui.horizontal_wrapped(|ui| {
                ui.label(
                    RichText::new("Address changes need a receiver restart.")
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

    crate::two_columns!(
        ui,
        {
            transports_card(app, ui, &p);
            ui.add_space(12.0);
            addresses_card(app, ui, &p);
            ui.add_space(12.0);
            save_bar(app, ui, &p);
        },
        {
            availability_card(app, ui, &p);
        }
    );
}

fn transports_card(app: &mut PhonemicApp, ui: &mut Ui, p: &crate::theme::Palette) {
    ui_kit::card(p, ui, |ui| {
        ui_kit::section_label(ui, p, "Transport selection");
        ui.add_space(6.0);
        ui_kit::field_row(
            ui,
            p,
            "Preferred transport",
            "Automatic follows the priority order",
            |ui| {
                let label = app
                    .config
                    .draft
                    .network
                    .preferred_transport
                    .map(transport_label)
                    .unwrap_or("Automatic");
                egui::ComboBox::from_id_salt("preferred_transport")
                    .selected_text(label)
                    .width(140.0)
                    .show_ui(ui, |ui| {
                        ui.selectable_value(
                            &mut app.config.draft.network.preferred_transport,
                            None,
                            "Automatic",
                        );
                        for kind in [
                            TransportKind::Usb,
                            TransportKind::Wifi,
                            TransportKind::Bluetooth,
                        ] {
                            ui.selectable_value(
                                &mut app.config.draft.network.preferred_transport,
                                Some(kind),
                                transport_label(kind),
                            );
                        }
                    });
            },
        );

        ui.add_space(10.0);
        ui_kit::section_label(ui, p, "Priority");
        ui.add_space(2.0);
        ui.label(
            RichText::new("The receiver tries the first available transport in this list.")
                .size(11.5)
                .color(p.text_faint),
        );
        ui.add_space(4.0);

        let priority = app.config.draft.network.transport_priority.clone();
        for (index, kind) in priority.iter().copied().enumerate() {
            ui.horizontal(|ui| {
                ui.label(
                    RichText::new(format!("{}", index + 1))
                        .size(11.0)
                        .monospace()
                        .color(p.text_faint),
                );
                ui.label(
                    RichText::new(transport_label(kind))
                        .size(13.0)
                        .color(p.text),
                );
                ui.with_layout(egui::Layout::right_to_left(egui::Align::Center), |ui| {
                    let can_down = index + 1 < priority.len();
                    let can_up = index > 0;
                    if ui
                        .add_enabled(can_down, egui::Button::new("Down").small())
                        .clicked()
                    {
                        app.config
                            .draft
                            .network
                            .transport_priority
                            .swap(index, index + 1);
                    }
                    if ui
                        .add_enabled(can_up, egui::Button::new("Up").small())
                        .clicked()
                    {
                        app.config
                            .draft
                            .network
                            .transport_priority
                            .swap(index, index - 1);
                    }
                });
            });
        }

        ui.add_space(8.0);
        ui_kit::toggle_row(
            ui,
            p,
            "Automatic fallback",
            "Move to the next transport when the current link fails",
            &mut app.config.draft.network.auto_fallback,
        );
        ui_kit::toggle_row(
            ui,
            p,
            "ADB USB fallback",
            "Allow an USB session carried over the ADB bridge",
            &mut app.config.draft.network.allow_adb_usb_fallback,
        );
        ui_kit::toggle_row(
            ui,
            p,
            "Bluetooth enabled",
            "The desktop receiver has no RFCOMM listener yet; see the note on the right",
            &mut app.config.draft.network.bluetooth_enabled,
        );
    });
}

fn addresses_card(app: &mut PhonemicApp, ui: &mut Ui, p: &crate::theme::Palette) {
    ui_kit::card(p, ui, |ui| {
        ui_kit::section_label(ui, p, "Listening");
        ui.add_space(6.0);
        ui_kit::field_row(
            ui,
            p,
            "Wi-Fi listen address",
            "0.0.0.0 accepts all interfaces",
            |ui| {
                ui.add(
                    egui::TextEdit::singleline(&mut app.config.draft.network.listen_host)
                        .desired_width(150.0),
                );
            },
        );
        ui_kit::field_row(ui, p, "Wi-Fi listen port", "Default 47700", |ui| {
            ui.add(
                egui::DragValue::new(&mut app.config.draft.network.listen_port).range(1..=65535),
            );
        });
        ui_kit::field_row(
            ui,
            p,
            "Discovery port",
            "UDP responder port, default 47701",
            |ui| {
                ui.add(
                    egui::DragValue::new(&mut app.config.draft.network.discovery_port)
                        .range(1..=65535),
                );
            },
        );
        ui.add_space(6.0);
        if let Some(state) = &app.status.state {
            ui_kit::kv(ui, p, "Active listen address", &state.listen_addr);
        }
    });
}

fn availability_card(app: &mut PhonemicApp, ui: &mut Ui, p: &crate::theme::Palette) {
    ui_kit::card(p, ui, |ui| {
        ui_kit::section_label(ui, p, "Platform availability");
        ui.add_space(6.0);
        match app.diagnostics.clone() {
            Some(report) => {
                for capability in &report.transports {
                    ui.horizontal(|ui| {
                        let (rect, _) =
                            ui.allocate_exact_size(egui::Vec2::splat(9.0), egui::Sense::hover());
                        let color = if capability.available {
                            p.ok
                        } else {
                            p.text_faint
                        };
                        ui.painter().circle_filled(rect.center(), 4.0, color);
                        ui.label(
                            RichText::new(transport_label(capability.kind))
                                .size(12.5)
                                .color(p.text),
                        );
                        ui.with_layout(egui::Layout::right_to_left(egui::Align::Center), |ui| {
                            ui_kit::badge(
                                ui,
                                p,
                                if capability.available {
                                    "Available"
                                } else {
                                    "Unavailable"
                                },
                                color,
                            );
                        });
                    });
                    ui.label(
                        RichText::new(&capability.notes)
                            .size(11.0)
                            .color(p.text_faint),
                    );
                    ui.add_space(6.0);
                }
                ui.add_space(4.0);
                if !report.virtual_mic_ready_on_current_host {
                    ui.label(
                        RichText::new(
                            "The virtual microphone backend is not ready on this machine. Check Diagnostics.",
                        )
                        .size(11.5)
                        .color(p.warn),
                    );
                    ui.add_space(4.0);
                }
            }
            None => {
                ui.label(
                    RichText::new("Transport capability has not been probed yet.")
                        .size(12.0)
                        .color(p.text_muted),
                );
            }
        }

        if ui_kit::ghost_button(ui, p, "Check availability").clicked() {
            app.collect_diagnostics();
            app.toast(Tone::Info, "Checking platform transports…");
        }

        ui.add_space(10.0);
        ui_kit::section_label(ui, p, "Known limitations");
        ui.add_space(4.0);
        for note in [
            "Bluetooth: the desktop RFCOMM SPP listener is not implemented, so Bluetooth audio cannot run end to end.",
            "USB: Android Open Accessory needs a Linux host with the adb/USB stack available.",
            "Windows and macOS virtual audio drivers require their native installers.",
        ] {
            ui.label(RichText::new(format!("• {note}")).size(11.0).color(p.text_faint));
            ui.add_space(2.0);
        }
    });
}

fn save_bar(app: &mut PhonemicApp, ui: &mut Ui, p: &crate::theme::Palette) {
    let invalid = app.config.validation_error();
    ui.horizontal_wrapped(|ui| {
        ui.spacing_mut().item_spacing.x = 8.0;
        if ui_kit::primary_button(ui, p, "Save settings").clicked() {
            if invalid.is_some() {
                app.toast(Tone::Error, "Fix the highlighted values before saving.");
            } else {
                app.config.save();
            }
        }
        if ui_kit::ghost_button(ui, p, "Discard changes").clicked() {
            app.config.discard();
        }
        if app.config.is_dirty() {
            ui.label(RichText::new("Unsaved changes").size(11.5).color(p.warn));
        }
    });
    if let Some(err) = invalid {
        ui.label(RichText::new(err).size(11.5).color(p.danger));
    }
}
