//! Reusable widgets. Every screen builds on these so spacing and color stay consistent.

use crate::models::NavPage;
use crate::theme::Palette;
use eframe::egui::{
    self, Align, Align2, Color32, CursorIcon, Layout, Rect, Response, RichText, Sense, Stroke, Ui,
    Vec2,
};
use std::collections::VecDeque;

/// Two columns on wide windows, stacked rows on narrow ones.
///
/// The bodies are blocks, not closures, so both halves can borrow the app sequentially.
#[macro_export]
macro_rules! two_columns {
    ($ui:ident, $left:block, $right:block) => {{
        if $ui.available_width() > 700.0 {
            $ui.columns(2, |columns| {
                {
                    let $ui = &mut columns[0];
                    $left
                }
                {
                    let $ui = &mut columns[1];
                    $right
                }
            });
        } else {
            $left
            $ui.add_space(10.0);
            $right
        }
    }};
}

pub fn card(palette: &Palette, ui: &mut Ui, add: impl FnOnce(&mut Ui)) {
    egui::Frame::default()
        .fill(palette.panel)
        .stroke(Stroke::new(1.0_f32, palette.border))
        .corner_radius(12)
        .inner_margin(egui::Margin::same(16))
        .show(ui, |ui| {
            ui.set_width(ui.available_width());
            add(ui);
        });
}

pub fn section_label(ui: &mut Ui, palette: &Palette, text: &str) {
    ui.label(
        RichText::new(text.to_uppercase())
            .size(11.0)
            .color(palette.text_faint)
            .strong(),
    );
}

pub fn page_heading(ui: &mut Ui, palette: &Palette, title: &str, subtitle: &str) {
    ui.label(RichText::new(title).size(26.0).strong().color(palette.text));
    ui.add_space(2.0);
    ui.label(RichText::new(subtitle).size(13.0).color(palette.text_muted));
    ui.add_space(6.0);
}

pub fn badge(ui: &mut Ui, _palette: &Palette, text: &str, color: Color32) {
    let galley =
        ui.painter()
            .layout_no_wrap(text.to_string(), egui::FontId::proportional(11.0), color);
    let padding = Vec2::new(10.0, 4.0);
    let (rect, _) = ui.allocate_exact_size(galley.size() + padding * 2.0, Sense::hover());
    let painter = ui.painter();
    painter.rect_filled(rect, 999.0, color.gamma_multiply(0.16));
    painter.text(
        rect.center(),
        Align2::CENTER_CENTER,
        text,
        egui::FontId::proportional(11.0),
        color,
    );
    ui.ctx().set_cursor_icon(CursorIcon::Default);
    ui.allocate_space(Vec2::ZERO);
}

pub fn kv(ui: &mut Ui, palette: &Palette, key: &str, value: &str) {
    ui.horizontal(|ui| {
        ui.label(RichText::new(key).size(12.5).color(palette.text_muted));
        ui.with_layout(Layout::right_to_left(Align::Center), |ui| {
            ui.label(
                RichText::new(value)
                    .size(12.5)
                    .monospace()
                    .color(palette.text),
            );
        });
    });
}

/// Segmented level meter with a peak-hold marker.
pub fn meter(ui: &mut Ui, palette: &Palette, levels: &VecDeque<f32>, peak_hold: f32) {
    let width = ui.available_width();
    let (rect, _) = ui.allocate_exact_size(Vec2::new(width, 46.0), Sense::hover());
    let painter = ui.painter();
    painter.rect_filled(rect, 8.0, palette.meter_track);

    let segments = 56;
    let gap = 2.0;
    let seg_w = ((rect.width() - gap * (segments - 1) as f32) / segments as f32).max(1.0);
    let values: Vec<f32> = levels.iter().copied().collect();

    for i in 0..segments {
        let x = rect.left() + i as f32 * (seg_w + gap);
        let value = if values.is_empty() {
            0.0
        } else {
            let idx = i * values.len() / segments;
            values[idx.min(values.len() - 1)]
        };
        let height = (rect.height() - 12.0) * value;
        let bar = Rect::from_min_size(
            egui::pos2(x, rect.bottom() - 6.0 - height),
            Vec2::new(seg_w, height.max(2.0)),
        );
        let color = level_color(palette, value);
        let color = if value <= 0.001 {
            palette.border
        } else {
            color
        };
        painter.rect_filled(bar, 2.0, color);
    }

    if peak_hold > 0.001 {
        let x = rect.left() + rect.width() * 0.0;
        let y = rect.bottom() - 6.0 - (rect.height() - 12.0) * peak_hold;
        painter.line_segment(
            [egui::pos2(x, y), egui::pos2(rect.right(), y)],
            Stroke::new(1.0_f32, level_color(palette, peak_hold).gamma_multiply(0.7)),
        );
    }
}

fn level_color(palette: &Palette, level: f32) -> Color32 {
    if level > 0.92 {
        palette.danger
    } else if level > 0.75 {
        palette.warn
    } else {
        palette.accent
    }
}

pub fn empty_state(ui: &mut Ui, palette: &Palette, title: &str, body: &str) {
    ui.add_space(10.0);
    ui.vertical_centered(|ui| {
        ui.label(RichText::new(title).size(15.0).strong().color(palette.text));
        ui.add_space(4.0);
        ui.label(RichText::new(body).size(12.5).color(palette.text_muted));
    });
    ui.add_space(10.0);
}

pub fn primary_button(ui: &mut Ui, palette: &Palette, text: &str) -> Response {
    ui.add(
        egui::Button::new(RichText::new(text).size(13.5).color(palette.on_accent))
            .fill(palette.accent)
            .corner_radius(8)
            .min_size(Vec2::new(0.0, 32.0)),
    )
}

pub fn ghost_button(ui: &mut Ui, palette: &Palette, text: &str) -> Response {
    ui.add(
        egui::Button::new(RichText::new(text).size(13.5).color(palette.text))
            .fill(Color32::TRANSPARENT)
            .stroke(Stroke::new(1.0_f32, palette.border))
            .corner_radius(8)
            .min_size(Vec2::new(0.0, 32.0)),
    )
}

pub fn danger_button(ui: &mut Ui, palette: &Palette, text: &str) -> Response {
    ui.add(
        egui::Button::new(RichText::new(text).size(13.0).color(palette.danger))
            .fill(Color32::TRANSPARENT)
            .stroke(Stroke::new(1.0_f32, palette.danger.gamma_multiply(0.6)))
            .corner_radius(8),
    )
}

/// Label + help text on the left, control on the right.
pub fn field_row(
    ui: &mut Ui,
    palette: &Palette,
    label: &str,
    help: &str,
    add: impl FnOnce(&mut Ui),
) {
    ui.horizontal(|ui| {
        ui.vertical(|ui| {
            ui.label(RichText::new(label).size(13.0).color(palette.text));
            if !help.is_empty() {
                ui.label(RichText::new(help).size(11.5).color(palette.text_faint));
            }
        });
        ui.with_layout(Layout::right_to_left(Align::Center), |ui| {
            add(ui);
        });
    });
}

pub fn toggle_row(
    ui: &mut Ui,
    palette: &Palette,
    label: &str,
    help: &str,
    value: &mut bool,
) -> bool {
    let mut changed = false;
    ui.horizontal(|ui| {
        ui.vertical(|ui| {
            ui.label(RichText::new(label).size(13.0).color(palette.text));
            if !help.is_empty() {
                ui.label(RichText::new(help).size(11.5).color(palette.text_faint));
            }
        });
        ui.with_layout(Layout::right_to_left(Align::Center), |ui| {
            changed = ui
                .add(egui::Checkbox::new(value, ""))
                .on_hover_text(if *value { "On" } else { "Off" })
                .changed();
        });
    });
    changed
}

pub fn paint_nav_icon(painter: &egui::Painter, rect: Rect, page: NavPage, color: Color32) {
    let stroke = Stroke::new(1.4_f32, color);
    let c = rect.center();
    let r = rect.width() * 0.5;
    match page {
        NavPage::Overview => {
            painter.circle_stroke(c, r * 0.72, stroke);
            painter.circle_filled(c, r * 0.24, color);
        }
        NavPage::Audio => {
            for (i, scale) in [0.35_f32, 0.75, 0.5, 0.9].iter().enumerate() {
                let x = rect.left() + rect.width() * (0.18 + i as f32 * 0.22);
                let half = r * 0.7 * scale;
                painter.line_segment(
                    [egui::pos2(x, c.y - half), egui::pos2(x, c.y + half)],
                    stroke,
                );
            }
        }
        NavPage::Devices => {
            let body = Rect::from_center_size(c, Vec2::new(r * 1.1, r * 1.7));
            painter.rect_stroke(body, 3.0, stroke, egui::StrokeKind::Inside);
            painter.line_segment(
                [
                    egui::pos2(body.center().x - 3.0, body.bottom() - 4.0),
                    egui::pos2(body.center().x + 3.0, body.bottom() - 4.0),
                ],
                stroke,
            );
        }
        NavPage::Connection => {
            painter.circle_stroke(egui::pos2(c.x - r * 0.35, c.y), r * 0.42, stroke);
            painter.circle_stroke(egui::pos2(c.x + r * 0.35, c.y), r * 0.42, stroke);
        }
        NavPage::Settings => {
            for (i, w) in [0.8_f32, 0.5, 0.7].iter().enumerate() {
                let y = rect.top() + rect.height() * (0.25 + i as f32 * 0.25);
                painter.line_segment(
                    [
                        egui::pos2(rect.left() + 2.0, y),
                        egui::pos2(rect.right() - 2.0, y),
                    ],
                    stroke,
                );
                let knob_x = rect.left() + 2.0 + (rect.width() - 4.0) * w;
                painter.circle_filled(egui::pos2(knob_x, y), 2.2, color);
            }
        }
        NavPage::Diagnostics => {
            let mut points = Vec::new();
            let steps = 14;
            for i in 0..=steps {
                let t = i as f32 / steps as f32;
                let x = rect.left() + rect.width() * t;
                let y = c.y + (t * std::f32::consts::TAU * 1.6).sin() * r * 0.45;
                points.push(egui::pos2(x, y));
            }
            painter.add(egui::Shape::line(points, stroke));
        }
    }
    let _ = &stroke;
}
