//! Design tokens and the egui style setup for the desktop application.

use eframe::egui::{self, Color32, FontFamily, FontId, Stroke, TextStyle};

#[derive(Debug, Clone)]
pub struct Palette {
    pub dark: bool,
    pub bg: Color32,
    pub panel: Color32,
    pub panel_alt: Color32,
    pub border: Color32,
    pub text: Color32,
    pub text_muted: Color32,
    pub text_faint: Color32,
    pub accent: Color32,
    pub accent_soft: Color32,
    pub on_accent: Color32,
    pub ok: Color32,
    pub warn: Color32,
    pub danger: Color32,
    pub meter_track: Color32,
}

pub fn dark_palette() -> Palette {
    Palette {
        dark: true,
        bg: Color32::from_rgb(0x11, 0x14, 0x12),
        panel: Color32::from_rgb(0x17, 0x1b, 0x19),
        panel_alt: Color32::from_rgb(0x1d, 0x22, 0x20),
        border: Color32::from_rgb(0x2a, 0x31, 0x2d),
        text: Color32::from_rgb(0xec, 0xf1, 0xed),
        text_muted: Color32::from_rgb(0x9d, 0xaa, 0xa3),
        text_faint: Color32::from_rgb(0x6e, 0x7c, 0x75),
        accent: Color32::from_rgb(0x74, 0xd1, 0xa4),
        accent_soft: Color32::from_rgb(0x1c, 0x35, 0x2c),
        on_accent: Color32::from_rgb(0x06, 0x1c, 0x14),
        ok: Color32::from_rgb(0x74, 0xd1, 0xa4),
        warn: Color32::from_rgb(0xe0, 0xb4, 0x64),
        danger: Color32::from_rgb(0xe8, 0x86, 0x76),
        meter_track: Color32::from_rgb(0x23, 0x29, 0x26),
    }
}

pub fn light_palette() -> Palette {
    Palette {
        dark: false,
        bg: Color32::from_rgb(0xf7, 0xf5, 0xef),
        panel: Color32::from_rgb(0xff, 0xff, 0xff),
        panel_alt: Color32::from_rgb(0xf0, 0xee, 0xe6),
        border: Color32::from_rgb(0xe0, 0xdd, 0xd3),
        text: Color32::from_rgb(0x1b, 0x1f, 0x1d),
        text_muted: Color32::from_rgb(0x5c, 0x66, 0x5f),
        text_faint: Color32::from_rgb(0x8a, 0x94, 0x8d),
        accent: Color32::from_rgb(0x1f, 0x6b, 0x4e),
        accent_soft: Color32::from_rgb(0xdc, 0xeb, 0xe2),
        on_accent: Color32::from_rgb(0xff, 0xff, 0xff),
        ok: Color32::from_rgb(0x2e, 0x7d, 0x5b),
        warn: Color32::from_rgb(0xa6, 0x6a, 0x1f),
        danger: Color32::from_rgb(0xb4, 0x42, 0x34),
        meter_track: Color32::from_rgb(0xe4, 0xe2, 0xd8),
    }
}

pub fn palette(dark: bool) -> Palette {
    if dark {
        dark_palette()
    } else {
        light_palette()
    }
}

/// Install fonts, spacing and widget colors. Called on startup and on theme change.
pub fn apply(ctx: &egui::Context, dark: bool) {
    let p = palette(dark);
    let mut visuals = if dark {
        egui::Visuals::dark()
    } else {
        egui::Visuals::light()
    };

    visuals.override_text_color = Some(p.text);
    visuals.panel_fill = p.bg;
    visuals.window_fill = p.panel;
    visuals.faint_bg_color = p.panel_alt;
    visuals.extreme_bg_color = p.panel_alt;
    visuals.hyperlink_color = p.accent;
    visuals.selection.bg_fill = p.accent.gamma_multiply(0.35);
    visuals.selection.stroke = Stroke::new(1.0_f32, p.accent);
    visuals.window_stroke = Stroke::new(1.0_f32, p.border);
    visuals.window_corner_radius = egui::CornerRadius::same(12);
    visuals.menu_corner_radius = egui::CornerRadius::same(10);

    visuals.widgets.noninteractive.bg_fill = p.panel;
    visuals.widgets.noninteractive.bg_stroke = Stroke::new(1.0_f32, p.border);
    visuals.widgets.noninteractive.fg_stroke = Stroke::new(1.0_f32, p.text);

    visuals.widgets.inactive.bg_fill = p.panel_alt;
    visuals.widgets.inactive.weak_bg_fill = p.panel_alt;
    visuals.widgets.inactive.bg_stroke = Stroke::new(1.0_f32, p.border);
    visuals.widgets.inactive.fg_stroke = Stroke::new(1.0_f32, p.text_muted);

    visuals.widgets.hovered.bg_fill = p.panel_alt;
    visuals.widgets.hovered.weak_bg_fill = p.panel_alt;
    visuals.widgets.hovered.bg_stroke = Stroke::new(1.0_f32, p.accent.gamma_multiply(0.8));
    visuals.widgets.hovered.fg_stroke = Stroke::new(1.0_f32, p.text);

    visuals.widgets.active.bg_fill = p.accent_soft;
    visuals.widgets.active.weak_bg_fill = p.accent_soft;
    visuals.widgets.active.bg_stroke = Stroke::new(1.0_f32, p.accent);
    visuals.widgets.active.fg_stroke = Stroke::new(1.0_f32, p.text);
    visuals.widgets.open.bg_fill = p.panel_alt;
    visuals.widgets.open.bg_stroke = Stroke::new(1.0_f32, p.border);

    ctx.set_visuals(visuals);
    ctx.all_styles_mut(|style| {
        style.spacing.item_spacing = egui::vec2(10.0, 10.0);
        style.spacing.button_padding = egui::vec2(14.0, 7.0);
        style.spacing.interact_size = egui::vec2(28.0, 30.0);
        style.spacing.slider_width = 220.0;
        style.animation_time = 0.12;
        style.text_styles = [
            (
                TextStyle::Heading,
                FontId::new(26.0, FontFamily::Proportional),
            ),
            (TextStyle::Body, FontId::new(14.0, FontFamily::Proportional)),
            (
                TextStyle::Button,
                FontId::new(14.0, FontFamily::Proportional),
            ),
            (
                TextStyle::Small,
                FontId::new(12.0, FontFamily::Proportional),
            ),
            (
                TextStyle::Monospace,
                FontId::new(12.0, FontFamily::Monospace),
            ),
        ]
        .into();
    });
}
