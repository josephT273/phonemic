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
                        result: Ok(first_line(&output, "Receiver stopped")),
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
            if restart_requested {
                let _ = with_timeout(send_daemon_command(paths, DaemonCommand::Stop)).await;
                tokio::time::sleep(Duration::from_millis(400)).await;
            }
            let result = run_cli(paths, cli_extra_args, &["start"]).await;
            events.emit(AppEvent::Action {
                name,
                result: result.map(|out| first_line(&out, "Receiver started")),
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
    let result = with_timeout(send_daemon_command(paths, DaemonCommand::Status)).await;
    match result {
        Ok(reply) if reply.ok => match reply.state {
            Some(state) if state.running => events.emit(AppEvent::Status(Ok(Some(state)))),
            _ => events.emit(AppEvent::Status(Ok(None))),
        },
        Ok(reply) => events.emit(AppEvent::Status(Err(reply.message))),
        Err(err) => {
            if err.contains("not running")
                || err.contains("control token unavailable")
                || stale_runtime_state(paths)
            {
                events.emit(AppEvent::Status(Ok(None)));
            } else {
                events.emit(AppEvent::Status(Err(err)));
            }
        }
    }
}

/// True when the state file claims a running daemon whose process is already gone,
/// so the UI reports "stopped" instead of a connectivity error.
fn stale_runtime_state(paths: &AppPaths) -> bool {
    match phonemic_core::read_runtime_state(paths) {
        Some(state) if state.running => !process_alive(state.pid),
        _ => false,
    }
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
    let output = tokio::time::timeout(PROCESS_TIMEOUT, command.output())
        .await
        .map_err(|_| "the phonemic CLI did not finish in time".to_string())?
        .map_err(|err| format!("cannot run the phonemic CLI: {err}"))?;

    let stdout = String::from_utf8_lossy(&output.stdout).trim().to_string();
    let stderr = String::from_utf8_lossy(&output.stderr).trim().to_string();
    if output.status.success() {
        Ok(if stdout.is_empty() { stderr } else { stdout })
    } else if stderr.is_empty() {
        Err(format!(
            "phonemic {} failed ({}); see {}",
            args.join(" "),
            output.status,
            paths.log_file.display()
        ))
    } else {
        Err(stderr)
    }
}

fn first_line(output: &str, fallback: &str) -> String {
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
