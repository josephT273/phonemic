//! Async bridge to the receiver daemon.
//!
//! The GUI never links the audio engine. It talks to the running receiver through the
//! loopback control socket and spawns the existing `phonemic` CLI for lifecycle actions.

use super::{AppEvent, EventSink};
use eframe::egui;
use phonemic_config::AppPaths;
use phonemic_core::{send_daemon_command, DaemonCommand};
use std::path::PathBuf;
use std::time::Duration;
use tokio::sync::mpsc::UnboundedSender;

/// Interval between automatic status polls.
const STATUS_POLL: Duration = Duration::from_secs(2);
/// Upper bound for one daemon round trip, on top of the core-level timeout.
const IPC_TIMEOUT: Duration = Duration::from_secs(5);
/// Upper bound for starting or stopping the CLI-managed daemon process.
const PROCESS_TIMEOUT: Duration = Duration::from_secs(30);

#[derive(Debug, Clone)]
pub enum DaemonRequest {
    Refresh,
    StartReceiver,
    StopReceiver,
    RestartReceiver,
    SetMuted(bool),
    SetVolume(f32),
    Disconnect,
    ReadLogs(usize),
}

pub struct DaemonClient {
    tx: UnboundedSender<DaemonRequest>,
}

impl DaemonClient {
    pub fn spawn(
        paths: AppPaths,
        cli_extra_args: Vec<String>,
        events: EventSink,
        ctx: egui::Context,
    ) -> Self {
        let (tx, rx) = tokio::sync::mpsc::unbounded_channel();
        std::thread::Builder::new()
            .name("phonemic-daemon-io".into())
            .spawn(move || {
                let runtime = match tokio::runtime::Builder::new_current_thread()
                    .enable_all()
                    .build()
                {
                    Ok(rt) => rt,
                    Err(err) => {
                        events.emit(AppEvent::Status(Err(format!(
                            "unable to start IPC runtime: {err}"
                        ))));
                        return;
                    }
                };
                runtime.block_on(worker(paths, cli_extra_args, events, ctx, rx));
            })
            .ok();
        Self { tx }
    }

    pub fn send(&self, request: DaemonRequest) {
        // The worker only stops when the app exits, so a send failure is not actionable.
        let _ = self.tx.send(request);
    }
}

async fn worker(
    paths: AppPaths,
    cli_extra_args: Vec<String>,
    events: EventSink,
    ctx: egui::Context,
    mut rx: tokio::sync::mpsc::UnboundedReceiver<DaemonRequest>,
) {
    refresh(&paths, &events).await;
    let mut ticker = tokio::time::interval(STATUS_POLL);
    ticker.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Skip);

    loop {
        tokio::select! {
            _ = ticker.tick() => refresh(&paths, &events).await,
            request = rx.recv() => {
                let Some(request) = request else { break };
                handle(request, &paths, &cli_extra_args, &events, &ctx).await;
            }
        }
    }
}

async fn handle(
    request: DaemonRequest,
    paths: &AppPaths,
    cli_extra_args: &[String],
    events: &EventSink,
    _ctx: &egui::Context,
) {
    let restart_requested = matches!(request, DaemonRequest::RestartReceiver);
    match request {
        DaemonRequest::Refresh => refresh(paths, events).await,
        DaemonRequest::SetMuted(muted) => {
            let result = with_timeout(send_daemon_command(paths, DaemonCommand::Mute { muted }))
                .await
                .map(|reply| reply.message);
            events.emit(AppEvent::Action {
                name: if muted { "Mute" } else { "Unmute" },
                result,
            });
            refresh(paths, events).await;
        }
        DaemonRequest::SetVolume(volume) => {
            let result = with_timeout(send_daemon_command(
                paths,
                DaemonCommand::SetVolume { volume },
            ))
            .await
            .map(|reply| reply.message);
            events.emit(AppEvent::Action {
                name: "Volume",
                result,
            });
            refresh(paths, events).await;
        }
        DaemonRequest::Disconnect => {
            let result = with_timeout(send_daemon_command(paths, DaemonCommand::Disconnect))
                .await
                .map(|reply| reply.message);
            events.emit(AppEvent::Action {
                name: "Disconnect",
                result,
            });
            refresh(paths, events).await;
        }
        DaemonRequest::StopReceiver => {
            let ipc = with_timeout(send_daemon_command(paths, DaemonCommand::Stop)).await;
            match ipc {
                Ok(reply) if reply.ok => {
                    events.emit(AppEvent::Action {
                        name: "Stop receiver",
                        result: Ok(reply.message),
                    });
                }
                _ => match run_cli(paths, cli_extra_args, &["stop"]).await {
                    Ok(output) => events.emit(AppEvent::Action {
                        name: "Stop receiver",
                        result: Ok(first_line_or(&output, "Receiver stopped")),
                    }),
                    Err(err) => events.emit(AppEvent::Action {
                        name: "Stop receiver",
                        result: Err(err),
                    }),
                },
            }
            refresh(paths, events).await;
        }
        DaemonRequest::StartReceiver | DaemonRequest::RestartReceiver => {
            let name = if restart_requested {
                "Restart receiver"
            } else {
                "Start receiver"
            };
            // A receiver can run without answering this app (older build, or started
            // with another config). Say so instead of failing later on the port.
            if !restart_requested {
                if let Some(state) = live_receiver(paths) {
                    events.emit(AppEvent::Action {
                        name,
                        result: Err(format!(
                            "receiver PID {} is already running; stop it first, then start it from here",
                            state.pid
                        )),
                    });
                    refresh(paths, events).await;
                    return;
                }
            }
            if restart_requested {
                let _ = with_timeout(send_daemon_command(paths, DaemonCommand::Stop)).await;
                tokio::time::sleep(Duration::from_millis(400)).await;
            }
            let result = run_cli(paths, cli_extra_args, &["start"]).await;
            events.emit(AppEvent::Action {
                name,
                result: result.map(|out| first_line_or(&out, "Receiver started")),
            });
            refresh(paths, events).await;
        }
        DaemonRequest::ReadLogs(lines) => {
            let path = paths.log_file.clone();
            let result = tokio::task::spawn_blocking(move || read_tail(&path, lines))
                .await
                .unwrap_or_else(|err| Err(format!("log reader failed: {err}")));
            events.emit(AppEvent::Logs(result));
        }
    }
}

async fn refresh(paths: &AppPaths, events: &EventSink) {
    // Read the state file first: a live process that cannot answer the control
    // socket must be reported, not hidden behind a "stopped" label.
    let live = live_receiver(paths);
    let result = with_timeout(send_daemon_command(paths, DaemonCommand::Status)).await;
    match result {
        Ok(reply) if reply.ok => match reply.state {
            Some(state) if state.running => events.emit(AppEvent::Status(Ok(Some(state)))),
            _ => events.emit(AppEvent::Status(Ok(None))),
        },
        Ok(reply) => events.emit(AppEvent::Status(Err(reply.message))),
        Err(err) => {
            if let Some(state) = live {
                events.emit(AppEvent::Status(Err(format!(
                    "a receiver is already running (PID {}) but it did not answer this app; stop it with the phonemic CLI, then start it from here",
                    state.pid
                ))));
            } else if err.contains("not running") || err.contains("control token unavailable") {
                events.emit(AppEvent::Status(Ok(None)));
            } else {
                events.emit(AppEvent::Status(Err(err)));
            }
        }
    }
}

/// A receiver process that the state file says is running and that is still alive.
fn live_receiver(paths: &AppPaths) -> Option<phonemic_core::RuntimeState> {
    phonemic_core::read_runtime_state(paths)
        .filter(|state| state.running && process_alive(state.pid))
}

/// Also look at the default configuration: a receiver started from another
/// config directory still holds the same ports.
fn live_receiver_anywhere(paths: &AppPaths) -> Option<phonemic_core::RuntimeState> {
    if let Some(state) = live_receiver(paths) {
        return Some(state);
    }
    let default_paths = AppPaths::discover().ok()?;
    if default_paths.state_file == paths.state_file {
        return None;
    }
    live_receiver(&default_paths)
}

fn process_alive(pid: u32) -> bool {
    #[cfg(unix)]
    {
        std::path::Path::new(&format!("/proc/{pid}")).exists()
    }
    #[cfg(not(unix))]
    {
        let _ = pid;
        // No portable check without extra dependencies; rely on the socket error instead.
        true
    }
}

async fn with_timeout(
    future: impl std::future::Future<
        Output = Result<phonemic_core::DaemonReply, phonemic_core::CoreError>,
    >,
) -> Result<phonemic_core::DaemonReply, String> {
    match tokio::time::timeout(IPC_TIMEOUT, future).await {
        Ok(Ok(reply)) if reply.ok => Ok(reply),
        Ok(Ok(reply)) => Err(reply.message),
        Ok(Err(err)) => Err(err.to_string()),
        Err(_) => Err("the receiver did not answer in time".to_string()),
    }
}

/// Locate the `phonemic` CLI that ships next to this GUI binary.
pub fn cli_binary() -> Result<PathBuf, String> {
    let exe =
        std::env::current_exe().map_err(|err| format!("cannot locate this executable: {err}"))?;
    let dir = exe
        .parent()
        .ok_or_else(|| "cannot resolve the install directory".to_string())?;
    let name = if cfg!(windows) {
        "phonemic.exe"
    } else {
        "phonemic"
    };
    let candidate = dir.join(name);
    if candidate.is_file() {
        Ok(candidate)
    } else {
        Err(format!(
            "the phonemic CLI was not found next to the GUI (expected {})",
            candidate.display()
        ))
    }
}

async fn run_cli(
    paths: &AppPaths,
    cli_extra_args: &[String],
    args: &[&str],
) -> Result<String, String> {
    let binary = cli_binary()?;
    let mut command = tokio::process::Command::new(binary);
    command.args(cli_extra_args).args(args);
    let log_mark = log_length(paths);
    let output = tokio::time::timeout(PROCESS_TIMEOUT, command.output())
        .await
        .map_err(|_| "the phonemic CLI did not finish in time".to_string())?
        .map_err(|err| format!("cannot run the phonemic CLI: {err}"))?;

    let stdout = String::from_utf8_lossy(&output.stdout).trim().to_string();
    let stderr = String::from_utf8_lossy(&output.stderr).trim().to_string();
    if output.status.success() {
        Ok(if stdout.is_empty() { stderr } else { stdout })
    } else {
        Err(failure_reason(
            paths,
            args,
            &output.status,
            &stderr,
            log_mark,
        ))
    }
}

/// Turn a failed CLI run into one short, actionable sentence.
///
/// The CLI only wraps the daemon: the real reason is the line the daemon appended
/// to its log. Raw stderr (often a multi-line backtrace) never reaches the UI.
fn failure_reason(
    paths: &AppPaths,
    args: &[&str],
    status: &std::process::ExitStatus,
    stderr: &str,
    log_mark: u64,
) -> String {
    let mut reason = first_line(stderr).unwrap_or_default();

    if reason.is_empty() || reason.contains("exited prematurely") || reason.contains("check logs") {
        let appended = read_log_after(&paths.log_file, log_mark);
        if let Some(detail) = log_error_line(&appended) {
            reason = detail;
        }
    }

    if reason.is_empty() {
        return format!("phonemic {} failed ({status})", args.join(" "));
    }

    if reason.contains("Address already in use") {
        if let Some(state) = live_receiver_anywhere(paths) {
            return format!(
                "another receiver (PID {}) already uses the configured port; stop it, then start again",
                state.pid
            );
        }
        return "another receiver already uses the configured port; stop it, or change the ports on the Connection page".to_string();
    }
    if reason.contains("daemon exited prematurely") {
        return format!(
            "the receiver daemon stopped during start-up; see the log at {}",
            paths.log_file.display()
        );
    }
    reason
}

fn first_line(text: &str) -> Option<String> {
    text.lines()
        .map(str::trim)
        .find(|line| {
            !line.is_empty()
                && !line.starts_with("Stack backtrace")
                && !line.starts_with("Caused by")
                && !line.starts_with("note: run with")
        })
        .map(|line| {
            line.trim_start_matches("Error: ")
                .trim()
                .trim_end_matches('.')
                .to_string()
        })
}

/// The last error line in a log chunk, without the `Error: ` prefix.
fn log_error_line(text: &str) -> Option<String> {
    text.lines()
        .map(str::trim)
        .filter(|line| line.starts_with("Error:"))
        .next_back()
        .map(|line| {
            line.trim_start_matches("Error: ")
                .trim()
                .trim_end_matches('.')
                .to_string()
        })
}

fn log_length(paths: &AppPaths) -> u64 {
    std::fs::metadata(&paths.log_file)
        .map(|meta| meta.len())
        .unwrap_or(0)
}

/// Read only what this start/stop attempt appended, so an old error is not reported.
fn read_log_after(path: &std::path::Path, mark: u64) -> String {
    use std::io::{Read, Seek, SeekFrom};

    let Ok(mut file) = std::fs::File::open(path) else {
        return String::new();
    };
    let length = file.metadata().map(|meta| meta.len()).unwrap_or(0);
    let tail_start = length.saturating_sub(16 * 1024);
    let start = mark.clamp(tail_start, length);
    if file.seek(SeekFrom::Start(start)).is_err() {
        return String::new();
    }
    let mut chunk = String::new();
    let _ = file.read_to_string(&mut chunk);
    chunk
}

fn first_line_or(output: &str, fallback: &str) -> String {
    output
        .lines()
        .find(|line| !line.trim().is_empty())
        .map(|line| line.trim().to_string())
        .unwrap_or_else(|| fallback.to_string())
}

fn read_tail(path: &PathBuf, lines: usize) -> Result<Vec<String>, String> {
    let raw = match std::fs::read_to_string(path) {
        Ok(raw) => raw,
        Err(err) if err.kind() == std::io::ErrorKind::NotFound => {
            return Ok(vec![
                "No daemon log yet. Start the receiver to create one.".to_string()
            ]);
        }
        Err(err) => return Err(format!("cannot read {}: {err}", path.display())),
    };
    let all: Vec<&str> = raw.lines().collect();
    let start = all.len().saturating_sub(lines.max(1));
    Ok(all[start..].iter().map(|l| l.to_string()).collect())
}
