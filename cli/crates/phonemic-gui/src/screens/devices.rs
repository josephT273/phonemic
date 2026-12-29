//! Trusted Android devices stored in the receiver trust store.

use crate::app::{ConfirmAction, PendingAction, PhonemicApp};
use crate::components as ui_kit;
use crate::models::{format_ago, transport_label, Tone};
use eframe::egui::{self, RichText, Ui};
use phonemic_security::PairedDevice;

pub fn devices(app: &mut PhonemicApp, ui: &mut Ui) {
    let p = app.palette();
    ui_kit::page_heading(
        ui,
        &p,
        "Devices",
        "Android devices this receiver trusts. Pairing secrets never leave the trust store.",
    );

    ui.horizontal(|ui| {
        if ui_kit::ghost_button(ui, &p, "Refresh list").clicked() {
            app.refresh_devices();
        }
        if app.status.health.is_online() {
            ui.label(
                RichText::new("Pairing is open while the receiver runs.")
                    .size(11.5)
                    .color(p.text_faint),
            );
        } else {
            ui.label(
                RichText::new("Start the receiver to accept new pairings.")
                    .size(11.5)
                    .color(p.text_faint),
            );
        }
    });
    ui.add_space(12.0);

    if let Some(err) = app.devices_error.clone() {
        ui_kit::card(&p, ui, |ui| {
            ui.label(RichText::new(&err).size(12.0).color(p.danger));
        });
        ui.add_space(12.0);
    }

    let devices = app.devices.clone();
    let connected_id = app
        .status
        .state
        .as_ref()
        .and_then(|s| s.connected_device_id);

    if devices.is_empty() {
        ui_kit::card(&p, ui, |ui| {
            ui_kit::empty_state(
                ui,
                &p,
                "No paired devices",
                "Open the PhoneMic app on Android, start streaming, then confirm the six-digit code on both screens.",
            );
        });
        return;
    }

    for device in devices {
        device_card(app, ui, &p, &device, connected_id == Some(device.device_id));
        ui.add_space(10.0);
    }

    ui.add_space(4.0);
    ui_kit::card(&p, ui, |ui| {
        ui_kit::section_label(ui, &p, "How pairing works");
        ui.add_space(4.0);
        ui.label(
            RichText::new(
                "Both screens show the same short authentication string. Confirming it binds the \
                 Android identity key to this receiver. Remove a device to force a new pairing.",
            )
            .size(11.5)
            .color(p.text_faint),
        );
    });
}

fn device_card(
    app: &mut PhonemicApp,
    ui: &mut Ui,
    p: &crate::theme::Palette,
    device: &PairedDevice,
    connected: bool,
) {
    ui_kit::card(p, ui, |ui| {
        ui.horizontal(|ui| {
            ui.label(
                RichText::new(&device.device_name)
                    .size(15.0)
                    .strong()
                    .color(p.text),
            );
            if connected {
                ui_kit::badge(ui, p, "Connected", p.ok);
            }
            ui.with_layout(egui::Layout::right_to_left(egui::Align::Center), |ui| {
                if ui_kit::danger_button(ui, p, "Remove").clicked() {
                    app.request_confirm(ConfirmAction {
                        title: "Remove trusted device?",
                        body: format!(
                            "{} must pair again before it can stream to this receiver.",
                            device.device_name
                        ),
                        confirm_label: "Remove device",
                        destructive: true,
                        action: PendingAction::ForgetDevice(
                            device.device_id,
                            device.device_name.clone(),
                        ),
                    });
                }
            });
        });
        ui.add_space(6.0);
        ui_kit::kv(ui, p, "Device ID", &device.device_id.to_string());
        ui_kit::kv(ui, p, "Fingerprint", &device.fingerprint);
        ui_kit::kv(ui, p, "Paired", &device.paired_at.to_rfc3339());
        ui_kit::kv(ui, p, "Last seen", &format_ago(device.last_seen_at));
        if let Some(transport) = device.last_transport {
            ui_kit::kv(ui, p, "Last transport", transport_label(transport));
        }
        if let Some(address) = &device.last_address {
            ui_kit::kv(ui, p, "Last address", address);
        }
        ui.add_space(4.0);
        ui.label(
            RichText::new("The identity public key stays hidden. Only its fingerprint is shown.")
                .size(11.0)
                .color(p.text_faint),
        );
    });
    let _ = Tone::Info;
}
