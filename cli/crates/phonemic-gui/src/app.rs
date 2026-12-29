//! Application shell: window chrome, navigation, dialogs and event plumbing.

use crate::components as ui_kit;
use crate::models::{
    extract_pid, format_duration, DaemonHealth, LevelHistory, NavPage, StatusSnapshot, Toast, Tone,
};
use crate::screens;
use crate::services::config_service::ConfigService;
use crate::services::daemon_client::{DaemonClient, DaemonRequest};
use crate::services::device_service;
use crate::services::{AppEvent, EventSink};
use crate::theme::{self, Palette};
use chrono::Utc;
use eframe::egui::{
    self, Align, Align2, Color32, FontId, Layout, Margin, RichText, Sense, Stroke, Vec2,
};
use phonemic_config::AppPaths;
use phonemic_diagnostics::DiagnosticsReport;
use phonemic_security::PairedDevice;
use std::sync::mpsc::Receiver;
use std::time::{Duration, Instant};
use uuid::Uuid;

pub struct PhonemicApp {
    ctx: egui::Context,
    pub paths: AppPaths,
    pub config: ConfigService,
    daemon: DaemonClient,
    events: EventSink,
    event_rx: Receiver<AppEvent>,
    pub page: NavPage,
    palette: Palette,
    pub status: StatusSnapshot,
    pub levels: LevelHistory,
    pub busy: Option<String>,
    pub devices: Vec<PairedDevice>,
    pub devices_error: Option<String>,
    pub diagnostics: Option<Box<DiagnosticsReport>>,
    pub diagnostics_error: Option<String>,
    pub diagnostics_busy: bool,
    pub logs: Vec<String>,
    pub logs_loaded: bool,
    toasts: Vec<Toast>,
    confirm: Option<ConfirmAction>,
    show_about: bool,
    last_frame: Instant,
    pub live_volume_sent: Option<Instant>,
    startup_error: Option<String>,
    last_metric_marker: Option<(u64, u64)>,
}

pub enum PendingAction {
    ResetConfig,
    ForgetDevice(Uuid, String),
    StopReceiver,
    /// Stop a receiver process that this app cannot reach over the control socket.
    StopOtherReceiver(u32),
}

pub struct ConfirmAction {
    pub title: &'static str,
    pub body: String,
    pub confirm_label: &'static str,
    pub destructive: bool,
    pub action: PendingAction,
}

impl PhonemicApp {
    pub fn new(cc: &eframe::CreationContext<'_>, paths: AppPaths, cli_args: Vec<String>) -> Self {
        let prefs = crate::services::load_preferences(&paths.config_file);
        theme::apply(&cc.egui_ctx, prefs.dark_theme);

        let (tx, rx) = std::sync::mpsc::channel();
        let events = EventSink::new(tx, cc.egui_ctx.clone());
        let config = ConfigService::load(paths.clone(), events.clone());
        let daemon =
            DaemonClient::spawn(paths.clone(), cli_args, events.clone(), cc.egui_ctx.clone());

        let startup_error = config.load_error.clone();
        let page = prefs.page();
        let palette = theme::palette(prefs.dark_theme);

        device_service::load_devices(paths.clone(), events.clone());

        Self {
            ctx: cc.egui_ctx.clone(),
            paths,
            config,
            daemon,
            events,
            event_rx: rx,
            page,
            palette,
            status: StatusSnapshot::default(),
            levels: LevelHistory::default(),
            busy: None,
            devices: Vec::new(),
            devices_error: None,
            diagnostics: None,
            diagnostics_error: None,
            diagnostics_busy: false,
            logs: Vec::new(),
            logs_loaded: false,
            toasts: Vec::new(),
            confirm: None,
            show_about: false,
            last_frame: Instant::now(),
            live_volume_sent: None,
            startup_error,
            last_metric_marker: None,
        }
    }

    // ---- helpers used by screens -------------------------------------------------

    pub fn palette(&self) -> Palette {
        self.palette.clone()
    }

    pub fn dark(&self) -> bool {
        self.palette.dark
    }

    pub fn toast(&mut self, tone: Tone, text: impl Into<String>) {
        self.toasts.push(Toast {
            text: text.into(),
            tone,
            born: Instant::now(),
        });
        if self.toasts.len() > 4 {
            self.toasts.remove(0);
        }
    }

    pub fn request_confirm(&mut self, action: ConfirmAction) {
        self.confirm = Some(action);
    }

    pub fn set_page(&mut self, page: NavPage) {
        if self.page != page {
            self.page = page;
            self.config.prefs.last_page = page.title().to_string();
            self.config.save_prefs();
        }
    }

    pub fn set_busy(&mut self, label: impl Into<String>) {
        self.busy = Some(label.into());
    }

    pub fn refresh_daemon(&mut self) {
        self.daemon.send(DaemonRequest::Refresh);
    }

    pub fn start_receiver(&mut self) {
        self.set_busy("Starting receiver");
        self.daemon.send(DaemonRequest::StartReceiver);
    }

    pub fn stop_receiver(&mut self) {
        self.set_busy("Stopping receiver");
        self.daemon.send(DaemonRequest::StopReceiver);
    }

    pub fn restart_receiver(&mut self) {
        self.set_busy("Restarting receiver");
        self.daemon.send(DaemonRequest::RestartReceiver);
    }

    pub fn disconnect_device(&mut self) {
        self.set_busy("Disconnecting");
        self.daemon.send(DaemonRequest::Disconnect);
    }

    /// Mute is persisted and pushed to the running daemon.
    pub fn set_muted(&mut self, muted: bool) {
        self.config.draft.audio.muted = muted;
        self.config.save();
        self.daemon.send(DaemonRequest::SetMuted(muted));
    }

    /// Volume changes are live; sends are rate limited so a slider drag stays smooth.
    pub fn set_volume_live(&mut self, volume: f32) {
        self.config.draft.audio.volume = volume.clamp(0.0, 2.0);
        let now = Instant::now();
        let due = self
            .live_volume_sent
            .map(|last| now.duration_since(last) > Duration::from_millis(120))
            .unwrap_or(true);
        if due {
            self.live_volume_sent = Some(now);
            self.daemon.send(DaemonRequest::SetVolume(volume));
        }
    }

    pub fn commit_volume(&mut self) {
        self.config.save();
        self.daemon
            .send(DaemonRequest::SetVolume(self.config.draft.audio.volume));
    }

    pub fn toggle_theme(&mut self) {
        self.set_theme_pref(!self.config.prefs.dark_theme);
    }

    pub fn set_theme_pref(&mut self, dark: bool) {
        self.config.prefs.dark_theme = dark;
        self.palette = theme::palette(dark);
        theme::apply(&self.ctx, dark);
        self.config.save_prefs();
    }

    pub fn load_logs(&mut self) {
        self.daemon.send(DaemonRequest::ReadLogs(200));
    }

    pub fn collect_diagnostics(&mut self) {
        self.diagnostics_busy = true;
        self.diagnostics_error = None;
        device_service::collect_report(
            self.paths.clone(),
            self.config.draft.clone(),
            self.events.clone(),
        );
        self.load_logs();
    }

    pub fn refresh_devices(&mut self) {
        self.devices_error = None;
        device_service::load_devices(self.paths.clone(), self.events.clone());
    }

    pub fn export_report(&mut self, body: String) {
        device_service::export_report(self.paths.clone(), body, self.events.clone());
        self.set_busy("Exporting report");
    }

    pub fn clear_logs(&mut self) {
        let path = self.paths.log_file.clone();
        match std::fs::write(&path, "") {
            Ok(_) => {
                self.logs = vec!["Log file cleared.".to_string()];
                self.logs_loaded = true;
                self.toast(Tone::Success, "Log file cleared");
            }
            Err(err) => self.toast(Tone::Error, format!("Cannot clear log: {err}")),
        }
    }

    pub fn open_about(&mut self) {
        self.show_about = true;
    }

    pub fn dismiss_startup_error(&mut self) {
        self.startup_error = None;
    }

    // ---- event handling ----------------------------------------------------------

    fn drain_events(&mut self) {
        while let Ok(event) = self.event_rx.try_recv() {
            match event {
                AppEvent::Status(Ok(Some(state))) => {
                    let online_again = self.status.health != DaemonHealth::Online;
                    self.status.health = DaemonHealth::Online;
                    self.status.last_error = None;
                    self.status.other_pid = None;
                    self.status.checked_at = Some(Instant::now());
                    if let Some(metrics) = &state.audio_metrics {
                        let marker = (metrics.packets_decoded, metrics.underruns);
                        if self.last_metric_marker != Some(marker) {
                            self.last_metric_marker = Some(marker);
                            self.levels.push_db(metrics.peak_dbfs);
                        }
                    }
                    self.status.state = Some(state);
                    if online_again {
                        self.busy = None;
                    }
                }
                AppEvent::Status(Ok(None)) => {
                    self.status.health = DaemonHealth::Offline;
                    self.status.state = None;
                    self.status.last_error = None;
                    // Keep a blocking PID until it is gone, so the stop button stays.
                    self.status.other_pid =
                        self.status.other_pid.filter(|pid| process_exists(*pid));
                    self.status.checked_at = Some(Instant::now());
                    self.busy = None;
                }
                AppEvent::Status(Err(err)) => {
                    self.status.other_pid = extract_pid(&err);
                    self.status.health = DaemonHealth::Error(err.clone());
                    self.status.last_error = Some(err);
                    self.status.checked_at = Some(Instant::now());
                    self.busy = None;
                }
                AppEvent::Action { name, result } => {
                    self.busy = None;
                    match result {
                        Ok(message) => {
                            if name == "Stop receiver" {
                                self.status.other_pid = None;
                                self.status.last_error = None;
                            }
                            self.toast(Tone::Success, format!("{name}: {message}"));
                        }
                        Err(message) => {
                            if let Some(pid) = extract_pid(&message) {
                                self.status.other_pid = Some(pid);
                                self.status.health = DaemonHealth::Error(message.clone());
                                self.status.last_error = Some(message.clone());
                            }
                            self.toast(Tone::Error, format!("{name} failed: {message}"))
                        }
                    }
                }
                AppEvent::Logs(Ok(lines)) => {
                    self.logs = lines;
                    self.logs_loaded = true;
                }
                AppEvent::Logs(Err(err)) => {
                    self.logs_loaded = true;
                    self.logs = vec![format!("Cannot read logs: {err}")];
                }
                AppEvent::ConfigSaved(result) => match result {
                    Ok(()) => {
                        self.config.mark_saved(true);
                        self.toast(Tone::Success, "Settings saved");
                    }
                    Err(err) => {
                        self.config.mark_saved(false);
                        self.toast(Tone::Error, format!("Settings not saved: {err}"));
                    }
                },
                AppEvent::PrefsSaved(Err(err)) => {
                    self.toast(Tone::Warning, format!("Preferences not saved: {err}"));
                }
                AppEvent::PrefsSaved(Ok(())) => {}
                AppEvent::Devices(Ok(list)) => {
                    self.devices = list;
                    self.devices_error = None;
                }
                AppEvent::Devices(Err(err)) => self.devices_error = Some(err),
                AppEvent::Diagnostics(Ok(report)) => {
                    self.diagnostics = Some(report);
                    self.diagnostics_busy = false;
                    self.diagnostics_error = None;
                }
                AppEvent::Diagnostics(Err(err)) => {
                    self.diagnostics_error = Some(err);
                    self.diagnostics_busy = false;
                }
                AppEvent::ReportExported(result) => {
                    self.busy = None;
                    match result {
                        Ok(path) => self.toast(
                            Tone::Success,
                            format!("Report written to {}", path.display()),
                        ),
                        Err(err) => self.toast(Tone::Error, format!("Export failed: {err}")),
                    }
                }
            }
        }
    }

    fn run_shortcuts(&mut self, ctx: &egui::Context) {
        let save = ctx.input_mut(|i| i.consume_key(egui::Modifiers::COMMAND, egui::Key::S));
        if save
            && matches!(
                self.page,
                NavPage::Audio | NavPage::Connection | NavPage::Settings
            )
        {
            self.config.save();
        }
        for (index, page) in NavPage::ALL.iter().enumerate() {
            let key = match index {
                0 => egui::Key::Num1,
                1 => egui::Key::Num2,
                2 => egui::Key::Num3,
                3 => egui::Key::Num4,
                4 => egui::Key::Num5,
                _ => egui::Key::Num6,
            };
            if ctx.input_mut(|i| i.consume_key(egui::Modifiers::COMMAND, key)) {
                self.set_page(*page);
            }
        }
    }

    // ---- chrome ------------------------------------------------------------------

    fn sidebar(&mut self, ctx: &egui::Context) {
        let p = self.palette.clone();
        egui::SidePanel::left("phonemic-sidebar")
            .exact_width(236.0)
            .resizable(false)
            .frame(
                egui::Frame::default()
                    .fill(p.panel)
                    .inner_margin(Margin::symmetric(14, 16)),
            )
            .show(ctx, |ui| {
                // The navigation scrolls on short windows; the status card stays at
                // the bottom when there is room for it.
                let footer_height = 96.0;
                let nav_height = (ui.available_height() - footer_height).max(110.0);
                egui::ScrollArea::vertical()
                    .max_height(nav_height)
                    .auto_shrink([false, true])
                    .show(ui, |ui| {
                        ui.set_width(ui.available_width());
                        ui.horizontal(|ui| {
                            let (rect, _) =
                                ui.allocate_exact_size(Vec2::splat(28.0), Sense::hover());
                            ui.painter()
                                .circle_filled(rect.center(), 13.0, p.accent_soft);
                            ui.painter().circle_stroke(
                                rect.center(),
                                8.5,
                                Stroke::new(1.6_f32, p.accent),
                            );
                            ui.painter().line_segment(
                                [
                                    egui::pos2(rect.center().x, rect.center().y - 5.0),
                                    egui::pos2(rect.center().x, rect.center().y + 5.0),
                                ],
                                Stroke::new(1.6_f32, p.accent),
                            );
                            ui.vertical(|ui| {
                                ui.label(
                                    RichText::new("Phonemic").size(15.0).strong().color(p.text),
                                );
                                ui.label(RichText::new("Desktop").size(11.0).color(p.text_faint));
                            });
                        });
                        ui.add_space(18.0);
                        ui_kit::section_label(ui, &p, "Workspace");
                        ui.add_space(4.0);
                        for page in NavPage::ALL {
                            if nav_item(ui, &p, page, self.page == page).clicked() {
                                self.set_page(page);
                            }
                            ui.add_space(2.0);
                        }
                        ui.add_space(8.0);
                    });

                ui.with_layout(Layout::bottom_up(Align::LEFT), |ui| {
                    ui.add_space(6.0);
                    self.sidebar_status(ui, &p);
                });
            });
    }

    /// Compact navigation for narrow windows: the sidebar would take too much room.
    fn nav_strip(&mut self, ctx: &egui::Context) {
        let p = self.palette.clone();
        egui::TopBottomPanel::top("phonemic-navstrip")
            .frame(
                egui::Frame::default()
                    .fill(p.panel)
                    .inner_margin(Margin::symmetric(14, 8)),
            )
            .show(ctx, |ui| {
                ui.horizontal_wrapped(|ui| {
                    ui.spacing_mut().item_spacing = Vec2::new(6.0, 4.0);
                    for page in NavPage::ALL {
                        let selected = self.page == page;
                        let text = RichText::new(page.title()).size(12.5).color(if selected {
                            p.on_accent
                        } else {
                            p.text_muted
                        });
                        let button = egui::Button::new(text)
                            .fill(if selected {
                                p.accent
                            } else {
                                Color32::TRANSPARENT
                            })
                            .corner_radius(7)
                            .min_size(Vec2::new(0.0, 26.0));
                        if ui.add(button).clicked() {
                            self.set_page(page);
                        }
                    }
                });
            });
    }

    fn sidebar_status(&mut self, ui: &mut egui::Ui, p: &Palette) {
        egui::Frame::default()
            .fill(p.panel_alt)
            .stroke(Stroke::new(1.0_f32, p.border))
            .corner_radius(10)
            .inner_margin(Margin::same(12))
            .show(ui, |ui| {
                ui.set_width(ui.available_width());
                let (color, label) = health_style(p, &self.status.health);
                ui.horizontal(|ui| {
                    let (rect, _) = ui.allocate_exact_size(Vec2::splat(9.0), Sense::hover());
                    ui.painter().circle_filled(rect.center(), 4.0, color);
                    ui.label(RichText::new("Receiver").size(12.0).color(p.text_muted));
                    ui.with_layout(Layout::right_to_left(Align::Center), |ui| {
                        ui.label(RichText::new(label).size(12.0).color(color).strong());
                    });
                });
                ui.add_space(4.0);
                if self.status.health.is_online() {
                    let uptime = self
                        .status
                        .uptime()
                        .map(format_duration)
                        .unwrap_or_else(|| "—".into());
                    ui.label(
                        RichText::new(format!("Uptime {uptime}"))
                            .size(11.5)
                            .color(p.text_faint),
                    );
                } else {
                    ui.label(
                        RichText::new("The receiver is not managing audio now.")
                            .size(11.5)
                            .color(p.text_faint),
                    );
                }
            });
    }

    fn header(&mut self, ctx: &egui::Context) {
        let p = self.palette.clone();
        egui::TopBottomPanel::top("phonemic-header")
            .frame(
                egui::Frame::default()
                    .fill(p.bg)
                    .inner_margin(Margin::symmetric(20, 14)),
            )
            .show(ctx, |ui| {
                if ui.available_width() >= 620.0 {
                    ui.horizontal(|ui| {
                        self.header_title(ui, &p);
                        ui.with_layout(Layout::right_to_left(Align::Center), |ui| {
                            self.header_actions(ui, &p);
                        });
                    });
                } else {
                    ui.vertical(|ui| {
                        self.header_title(ui, &p);
                        ui.add_space(4.0);
                        self.header_actions(ui, &p);
                    });
                }
            });
    }

    fn header_title(&self, ui: &mut egui::Ui, p: &Palette) {
        ui.vertical(|ui| {
            ui.label(
                RichText::new(self.page.title())
                    .size(19.0)
                    .strong()
                    .color(p.text),
            );
            ui.label(
                RichText::new(self.page.subtitle())
                    .size(12.0)
                    .color(p.text_muted),
            );
        });
    }

    /// Header buttons wrap instead of running off the right edge.
    fn header_actions(&mut self, ui: &mut egui::Ui, p: &Palette) {
        ui.horizontal_wrapped(|ui| {
            ui.spacing_mut().item_spacing.x = 8.0;
            if ui_kit::ghost_button(ui, p, "Refresh").clicked() {
                self.refresh_daemon();
                self.refresh_devices();
            }
            let theme_label = if self.dark() {
                "Light theme"
            } else {
                "Dark theme"
            };
            if ui_kit::ghost_button(ui, p, theme_label).clicked() {
                self.toggle_theme();
            }
            if let Some(busy) = &self.busy {
                ui.add(egui::Spinner::new().size(16.0));
                ui.label(RichText::new(busy).size(12.0).color(p.text_muted));
            }
        });
    }

    fn draw_toasts(&mut self, ctx: &egui::Context) {
        self.toasts.retain(|toast| !toast.is_expired());
        if self.toasts.is_empty() {
            return;
        }
        let p = self.palette.clone();
        egui::Area::new(egui::Id::new("phonemic-toasts"))
            .anchor(Align2::RIGHT_TOP, [-12.0, 66.0])
            .order(egui::Order::Foreground)
            .show(ctx, |ui| {
                let max_width = (ctx.screen_rect().width() - 36.0).clamp(160.0, 380.0);
                ui.set_max_width(max_width);
                for toast in &self.toasts {
                    let (color, _) = tone_style(&p, toast.tone);
                    egui::Frame::default()
                        .fill(p.panel)
                        .stroke(Stroke::new(1.0_f32, color.gamma_multiply(0.6)))
                        .corner_radius(9)
                        .inner_margin(Margin::symmetric(12, 9))
                        .show(ui, |ui| {
                            ui.horizontal(|ui| {
                                let (rect, _) =
                                    ui.allocate_exact_size(Vec2::splat(8.0), Sense::hover());
                                ui.painter().circle_filled(rect.center(), 3.5, color);
                                ui.label(RichText::new(&toast.text).size(12.5).color(p.text));
                            });
                        });
                    ui.add_space(6.0);
                }
            });
    }

    fn draw_confirm(&mut self, ctx: &egui::Context) {
        let Some(dialog) = self.confirm.take() else {
            return;
        };
        let p = self.palette.clone();
        let mut keep_open = true;
        let mut confirmed = false;
        egui::Window::new(dialog.title)
            .id(egui::Id::new("phonemic-confirm"))
            .collapsible(false)
            .resizable(false)
            .anchor(Align2::CENTER_CENTER, [0.0, 0.0])
            .default_width((ctx.screen_rect().width() - 48.0).clamp(260.0, 420.0))
            .frame(
                egui::Frame::default()
                    .fill(p.panel)
                    .stroke(Stroke::new(1.0_f32, p.border))
                    .corner_radius(12)
                    .inner_margin(Margin::same(18)),
            )
            .show(ctx, |ui| {
                ui.label(RichText::new(&dialog.body).size(12.5).color(p.text_muted));
                ui.add_space(14.0);
                ui.horizontal(|ui| {
                    if ui_kit::ghost_button(ui, &p, "Cancel").clicked() {
                        keep_open = false;
                    }
                    ui.with_layout(Layout::right_to_left(Align::Center), |ui| {
                        let response = if dialog.destructive {
                            ui_kit::danger_button(ui, &p, dialog.confirm_label)
                        } else {
                            ui_kit::primary_button(ui, &p, dialog.confirm_label)
                        };
                        if response.clicked() {
                            confirmed = true;
                            keep_open = false;
                        }
                    });
                });
            });
        if confirmed {
            self.apply_confirmed(dialog.action);
        } else if keep_open {
            self.confirm = Some(dialog);
        }
    }

    fn apply_confirmed(&mut self, action: PendingAction) {
        match action {
            PendingAction::ResetConfig => {
                self.config.reset_draft_to_defaults();
                self.toast(
                    Tone::Info,
                    "Defaults loaded into the form. Save to persist them.",
                );
            }
            PendingAction::ForgetDevice(id, name) => {
                device_service::forget_device(self.paths.clone(), id, self.events.clone());
                self.toast(Tone::Info, format!("Removing {name} from trusted devices"));
            }
            PendingAction::StopReceiver => self.stop_receiver(),
            PendingAction::StopOtherReceiver(pid) => {
                self.set_busy(format!("Stopping receiver PID {pid}"));
                let events = self.events.clone();
                std::thread::Builder::new()
                    .name("phonemic-stop-other".into())
                    .spawn(move || {
                        let result = stop_process(pid);
                        events.emit(AppEvent::Action {
                            name: "Stop receiver",
                            result,
                        });
                    })
                    .ok();
            }
        }
    }

    fn draw_about(&mut self, ctx: &egui::Context) {
        if !self.show_about {
            return;
        }
        let p = self.palette.clone();
        let mut open = true;
        egui::Window::new("About Phonemic Desktop")
            .open(&mut open)
            .collapsible(false)
            .resizable(false)
            .anchor(Align2::CENTER_CENTER, [0.0, 0.0])
            .default_width((ctx.screen_rect().width() - 48.0).clamp(260.0, 430.0))
            .show(ctx, |ui| {
                ui.label(
                    RichText::new(format!("Version {}", env!("CARGO_PKG_VERSION")))
                        .size(14.0)
                        .strong()
                        .color(p.text),
                );
                ui.add_space(6.0);
                ui.label(
                    RichText::new(
                        "A native management layer for the PhoneMic receiver. \
                         Audio, protocol and pairing behaviour stays in the existing daemon.",
                    )
                    .size(12.5)
                    .color(p.text_muted),
                );
                ui.add_space(10.0);
                ui_kit::kv(
                    ui,
                    &p,
                    "Configuration",
                    &self.paths.config_file.display().to_string(),
                );
                ui_kit::kv(
                    ui,
                    &p,
                    "Log file",
                    &self.paths.log_file.display().to_string(),
                );
                ui_kit::kv(
                    ui,
                    &p,
                    "Trust store",
                    &self.paths.trust_store_file.display().to_string(),
                );
                ui.add_space(10.0);
                ui.label(
                    RichText::new("Licensed under Apache-2.0")
                        .size(11.5)
                        .color(p.text_faint),
                );
            });
        self.show_about = open;
    }

    fn draw_startup_warning(&mut self, ctx: &egui::Context) {
        let Some(message) = self.startup_error.clone() else {
            return;
        };
        let p = self.palette.clone();
        egui::TopBottomPanel::top("phonemic-startup-warning")
            .frame(
                egui::Frame::default()
                    .fill(p.danger.gamma_multiply(0.12))
                    .inner_margin(Margin::symmetric(18, 8)),
            )
            .show(ctx, |ui| {
                ui.horizontal_wrapped(|ui| {
                    if ui_kit::ghost_button(ui, &p, "Dismiss").clicked() {
                        self.dismiss_startup_error();
                    }
                    ui.label(RichText::new(message).size(12.0).color(p.danger));
                });
            });
    }
}

impl eframe::App for PhonemicApp {
    fn update(&mut self, ctx: &egui::Context, _frame: &mut eframe::Frame) {
        let now = Instant::now();
        let dt = now.duration_since(self.last_frame).as_secs_f32();
        self.last_frame = now;

        self.drain_events();
        self.levels.decay(dt);
        self.run_shortcuts(ctx);
        // The status poll is 2 s; repaint a little faster so the meter stays smooth.
        ctx.request_repaint_after(Duration::from_millis(250));

        // Below this width the fixed sidebar leaves too little room for the pages.
        let compact = ctx.screen_rect().width() < 880.0;

        self.draw_startup_warning(ctx);
        self.header(ctx);
        if compact {
            self.nav_strip(ctx);
        } else {
            self.sidebar(ctx);
        }

        let p = self.palette.clone();
        egui::CentralPanel::default()
            .frame(
                egui::Frame::default()
                    .fill(p.bg)
                    .inner_margin(Margin::symmetric(22, 18)),
            )
            .show(ctx, |ui| {
                egui::ScrollArea::vertical()
                    .id_salt(("page-scroll", self.page))
                    .auto_shrink([false, false])
                    .show(ui, |ui| {
                        // Cap the reading width on large screens without ever making
                        // the content wider than the window.
                        let width = ui.available_width().min(980.0);
                        ui.set_max_width(width);
                        match self.page {
                            NavPage::Overview => screens::overview(self, ui),
                            NavPage::Audio => screens::audio::audio(self, ui),
                            NavPage::Devices => screens::devices::devices(self, ui),
                            NavPage::Connection => screens::connection::connection(self, ui),
                            NavPage::Settings => screens::settings::settings(self, ui),
                            NavPage::Diagnostics => screens::diagnostics::diagnostics(self, ui),
                        }
                    });
            });

        self.draw_toasts(ctx);
        self.draw_confirm(ctx);
        self.draw_about(ctx);
    }
}

fn nav_item(ui: &mut egui::Ui, p: &Palette, page: NavPage, selected: bool) -> egui::Response {
    let width = ui.available_width();
    let (rect, _) = ui.allocate_exact_size(Vec2::new(width, 36.0), Sense::hover());
    let background = if selected {
        p.accent_soft
    } else {
        Color32::TRANSPARENT
    };
    ui.painter().rect_filled(rect, 9.0, background);

    let icon_color = if selected { p.accent } else { p.text_muted };
    let icon_rect = egui::Rect::from_center_size(
        egui::pos2(rect.left() + 20.0, rect.center().y),
        Vec2::splat(16.0),
    );
    ui_kit::paint_nav_icon(ui.painter(), icon_rect, page, icon_color);

    let text_color = if selected { p.text } else { p.text_muted };
    ui.painter().text(
        egui::pos2(rect.left() + 40.0, rect.center().y),
        Align2::LEFT_CENTER,
        page.title(),
        FontId::proportional(13.5),
        text_color,
    );

    let button = egui::Button::new(
        RichText::new(format!("       {}", page.title()))
            .size(13.5)
            .color(Color32::TRANSPARENT),
    )
    .frame(false);
    let response = ui.put(rect, button);
    if response.has_focus() || response.hovered() {
        ui.painter().rect_stroke(
            rect,
            9.0,
            Stroke::new(1.0_f32, p.accent.gamma_multiply(0.6)),
            egui::StrokeKind::Inside,
        );
    }
    if selected {
        let bar = egui::Rect::from_min_size(
            egui::pos2(rect.left() - 6.0, rect.top() + 10.0),
            Vec2::new(3.0, rect.height() - 20.0),
        );
        ui.painter().rect_filled(bar, 2.0, p.accent);
    }
    response.on_hover_cursor(egui::CursorIcon::PointingHand)
}

fn health_style(p: &Palette, health: &DaemonHealth) -> (Color32, &'static str) {
    match health {
        DaemonHealth::Online => (p.ok, "Running"),
        DaemonHealth::Offline => (p.text_faint, "Stopped"),
        DaemonHealth::Unknown => (p.warn, "Checking"),
        DaemonHealth::Error(_) => (p.danger, "Unreachable"),
    }
}

fn tone_style(p: &Palette, tone: Tone) -> (Color32, &'static str) {
    match tone {
        Tone::Info => (p.accent, "Info"),
        Tone::Success => (p.ok, "Success"),
        Tone::Warning => (p.warn, "Warning"),
        Tone::Error => (p.danger, "Error"),
    }
}

fn process_exists(pid: u32) -> bool {
    #[cfg(unix)]
    {
        std::path::Path::new(&format!("/proc/{pid}")).exists()
    }
    #[cfg(not(unix))]
    {
        let _ = pid;
        true
    }
}

/// Stop a receiver process by PID. This is a separate process that the control
/// socket cannot reach, so a normal process signal is the only option.
fn stop_process(pid: u32) -> Result<String, String> {
    #[cfg(unix)]
    let status = std::process::Command::new("kill")
        .arg(pid.to_string())
        .status();
    #[cfg(windows)]
    let status = std::process::Command::new("taskkill")
        .args(["/PID".to_string(), pid.to_string(), "/F".to_string()])
        .status();

    match status {
        Ok(status) if status.success() => Ok(format!("Receiver PID {pid} stopped")),
        Ok(_) => Err(format!(
            "could not stop PID {pid}; it may have stopped already"
        )),
        Err(err) => Err(format!("cannot stop PID {pid}: {err}")),
    }
}

/// Used by diagnostics to stamp the export.
pub fn now_stamp() -> String {
    Utc::now().to_rfc3339()
}
