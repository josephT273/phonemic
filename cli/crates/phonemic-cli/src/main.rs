//! `phonemic` — Cross-platform PhoneMic Desktop CLI receiver.

use anyhow::{Context, Result};
use clap::{CommandFactory, Parser, Subcommand, ValueEnum};
use clap_complete::{generate, Shell};
use phonemic_config::{AppPaths, PhoneMicConfig};
use phonemic_core::{
    perform_sender_handshake, read_runtime_state, run_receiver_daemon, send_daemon_command,
    DaemonCommand,
};
use phonemic_diagnostics::{collect_diagnostics, run_audio_pipeline_self_test};
use phonemic_discovery::discover_devices;
use phonemic_platform_linux::{
    install_systemd_service, list_input_devices, probe_linux_audio, set_default_source,
    systemd_service_status, uninstall_systemd_service,
};
use phonemic_platform_macos::probe_macos_audio;
use phonemic_platform_windows::probe_windows_audio;
use phonemic_protocol::{
    AudioFormatSpec, DiscoveryResponse, ProtocolVersion, SessionNegotiate, TransportKind,
};
use phonemic_security::{IdentityKeyPair, TrustStore};
use phonemic_transport::{TcpFrameTransport, TransportManager};
use serde::Serialize;
use std::fs::{self, OpenOptions};
use std::net::SocketAddr;
use std::process::{Command, Stdio};
use std::time::Duration;
use uuid::Uuid;

#[derive(Parser)]
#[command(
    name = "phonemic",
    version,
    about = "PhoneMic Desktop — cross-platform virtual microphone receiver CLI"
)]
struct Cli {
    /// Emit machine-readable JSON output
    #[arg(long, global = true)]
    json: bool,

    /// Override configuration root directory
    #[arg(long, global = true)]
    config_dir: Option<String>,

    #[command(subcommand)]
    command: Commands,
}

#[derive(Subcommand)]
enum Commands {
    /// Start the PhoneMic background receiver daemon
    Start {
        /// Run in foreground instead of detaching
        #[arg(long)]
        foreground: bool,
        /// Accept pairing requests from new Android devices
        #[arg(long, default_value_t = false)]
        allow_pairing: bool,
    },
    /// Stop the running PhoneMic background receiver daemon
    Stop,
    /// Restart the PhoneMic background receiver daemon
    Restart,
    /// Manage native OS background service (systemd / Windows Service / launchd)
    Service {
        #[command(subcommand)]
        action: ServiceAction,
    },
    /// Discover nearby PhoneMic Android devices over local network / USB
    Discover {
        #[arg(long, default_value_t = 3)]
        timeout_secs: u64,
    },
    /// List paired Android devices
    Devices,
    /// Pair with an Android device (or enable pairing mode / pair by IP:port)
    Pair {
        /// Optional target IP:port of sender/test peer
        #[arg(long)]
        address: Option<String>,
    },
    /// Connect to a paired Android device at IP:port
    Connect { address: String },
    /// Disconnect active audio stream
    Disconnect,
    /// Remove a paired device from the trust store
    Forget { device_id: Uuid },
    /// Manage transport priority and selection
    Transport {
        #[command(subcommand)]
        action: TransportAction,
    },
    /// Manage virtual microphone audio settings and devices
    Audio {
        #[command(subcommand)]
        action: AudioAction,
    },
    /// Show live daemon and connection status
    Status,
    /// Show recent daemon logs
    Logs {
        #[arg(long, default_value_t = 50)]
        lines: usize,
    },
    /// Run full platform, transport, crypto, and audio diagnostics
    Diagnostics,
    /// Run Opus + JitterBuffer + Crypto end-to-end self-test
    TestAudio,
    /// Generate shell completions (bash, zsh, fish, powershell)
    Completions {
        #[arg(value_enum)]
        shell: ShellArg,
    },
    /// Internal entry point for background daemon execution
    #[command(hide = true)]
    RunDaemon {
        #[arg(long, default_value_t = false)]
        allow_pairing: bool,
    },
}

#[derive(Subcommand)]
enum ServiceAction {
    Install,
    Uninstall,
    Status,
}

#[derive(Subcommand)]
enum TransportAction {
    List,
    Usb,
    Wifi,
    Bluetooth,
    Auto,
}

#[derive(Subcommand)]
enum AudioAction {
    Status,
    Devices,
    Source { name: String },
    Mute,
    Unmute,
    Volume { percent: u16 },
}

#[derive(Clone, ValueEnum)]
enum ShellArg {
    Bash,
    Zsh,
    Fish,
    Powershell,
}

#[derive(Serialize)]
struct SimpleResult {
    ok: bool,
    message: String,
}

fn print_output<T: Serialize>(json: bool, value: &T, human: impl FnOnce()) -> Result<()> {
    if json {
        println!("{}", serde_json::to_string_pretty(value)?);
    } else {
        human();
    }
    Ok(())
}

fn finish_with_ok(ok: bool) -> Result<()> {
    if !ok {
        std::process::exit(1);
    }
    Ok(())
}

async fn spawn_and_wait_for_daemon(
    config_dir: Option<&str>,
    paths: &AppPaths,
    allow_pairing: bool,
) -> Result<u32> {
    if let Some(parent) = paths.log_file.parent() {
        fs::create_dir_all(parent)?;
    }
    let log_out = OpenOptions::new()
        .create(true)
        .append(true)
        .open(&paths.log_file)?;
    let log_err = log_out.try_clone()?;
    let exe = std::env::current_exe()?;
    let mut cmd = Command::new(exe);
    if let Some(dir) = config_dir {
        cmd.args(["--config-dir", dir]);
    }
    cmd.arg("run-daemon");
    if allow_pairing {
        cmd.arg("--allow-pairing");
    }
    let mut child = cmd
        .stdin(Stdio::null())
        .stdout(Stdio::from(log_out))
        .stderr(Stdio::from(log_err))
        .spawn()
        .context("failed to spawn background phonemic daemon")?;

    let pid = child.id();
    let deadline = tokio::time::Instant::now() + Duration::from_secs(5);
    loop {
        if let Some(status) = child.try_wait()? {
            anyhow::bail!(
                "phonemic daemon exited prematurely with status {status}; check logs at {}",
                paths.log_file.display()
            );
        }
        if send_daemon_command(paths, DaemonCommand::Status)
            .await
            .is_ok()
        {
            return Ok(pid);
        }
        if tokio::time::Instant::now() >= deadline {
            anyhow::bail!("timed out waiting for phonemic daemon (PID {pid}) to become ready");
        }
        tokio::time::sleep(Duration::from_millis(50)).await;
    }
}

fn resolve_paths(config_dir: Option<&str>) -> Result<AppPaths> {
    match config_dir {
        Some(dir) => Ok(AppPaths::from_root(dir)),
        None => Ok(AppPaths::discover()?),
    }
}

#[tokio::main]
async fn main() -> Result<()> {
    let cli = Cli::parse();
    let paths = resolve_paths(cli.config_dir.as_deref())?;
    let mut cfg = PhoneMicConfig::load_or_create(&paths.config_file)?;

    if matches!(cli.command, Commands::RunDaemon { .. }) {
        tracing_subscriber::fmt()
            .with_env_filter(cfg.general.log_level.clone())
            .with_ansi(false)
            .init();
    }

    match cli.command {
        Commands::RunDaemon { allow_pairing } => {
            run_receiver_daemon(cfg, paths, allow_pairing).await?;
        }
        Commands::Start {
            foreground,
            allow_pairing,
        } => {
            if foreground {
                run_receiver_daemon(cfg, paths, allow_pairing).await?;
            } else {
                if let Some(st) = read_runtime_state(&paths).filter(|s| s.running) {
                    if send_daemon_command(&paths, DaemonCommand::Status)
                        .await
                        .is_ok()
                    {
                        let res = SimpleResult {
                            ok: true,
                            message: format!("PhoneMic already running (PID {})", st.pid),
                        };
                        return print_output(cli.json, &res, || println!("{}", res.message));
                    }
                }
                let pid =
                    spawn_and_wait_for_daemon(cli.config_dir.as_deref(), &paths, allow_pairing)
                        .await?;
                let res = SimpleResult {
                    ok: true,
                    message: format!("PhoneMic daemon started (PID {pid})"),
                };
                print_output(cli.json, &res, || println!("{}", res.message))?;
            }
        }
        Commands::Stop => {
            let reply = send_daemon_command(&paths, DaemonCommand::Stop).await?;
            print_output(cli.json, &reply, || println!("{}", reply.message))?;
            finish_with_ok(reply.ok)?;
        }
        Commands::Restart => {
            let _ = send_daemon_command(&paths, DaemonCommand::Stop).await;
            tokio::time::sleep(Duration::from_millis(300)).await;
            let pid = spawn_and_wait_for_daemon(cli.config_dir.as_deref(), &paths, false).await?;
            let res = SimpleResult {
                ok: true,
                message: format!("PhoneMic daemon restarted (PID {pid})"),
            };
            print_output(cli.json, &res, || println!("{}", res.message))?;
        }
        Commands::Service { action } => match std::env::consts::OS {
            "linux" => match action {
                ServiceAction::Install => {
                    let exe = std::env::current_exe()?.display().to_string();
                    let st = install_systemd_service(&exe)?;
                    print_output(cli.json, &st, || {
                        println!("{} ({})", st.detail, st.unit_path)
                    })?;
                }
                ServiceAction::Uninstall => {
                    let st = uninstall_systemd_service()?;
                    print_output(cli.json, &st, || println!("{}", st.detail))?;
                }
                ServiceAction::Status => {
                    let st = systemd_service_status();
                    print_output(cli.json, &st, || {
                        println!(
                            "{} [installed={}, active={}, enabled={}]",
                            st.detail, st.installed, st.active, st.enabled
                        )
                    })?;
                }
            },
            other => {
                let res = SimpleResult {
                    ok: false,
                    message: format!(
                        "Service management for '{other}' uses installers/{other}/ scripts (see docs/installation)"
                    ),
                };
                print_output(cli.json, &res, || println!("{}", res.message))?;
                finish_with_ok(res.ok)?;
            }
        },
        Commands::Discover { timeout_secs } => {
            let store = TrustStore::load_or_init(&paths.trust_store_file)?;
            let id = store.receiver_identity()?;
            let resp = DiscoveryResponse {
                version: ProtocolVersion::default(),
                receiver_id: store.receiver_id(),
                receiver_name: cfg.general.receiver_name.clone(),
                os_family: std::env::consts::OS.to_string(),
                listen_port: cfg.network.listen_port,
                supported_transports: cfg.network.transport_priority.clone(),
                identity_pubkey_hex: id.public_key_hex(),
                requires_pairing: true,
            };
            let found = discover_devices(
                cfg.network.discovery_port,
                Duration::from_secs(timeout_secs),
                &resp,
            )
            .await?;
            print_output(cli.json, &found, || {
                if found.is_empty() {
                    println!("No PhoneMic Android devices discovered within {timeout_secs}s.");
                } else {
                    for d in &found {
                        println!(
                            "{} ({}) @ {} {:?}",
                            d.device_name, d.device_id, d.address, d.transports
                        );
                    }
                }
            })?;
        }
        Commands::Devices => {
            let store = TrustStore::load_or_init(&paths.trust_store_file)?;
            let list = store.list();
            print_output(cli.json, &list, || {
                if list.is_empty() {
                    println!("No paired Android devices.");
                } else {
                    for d in &list {
                        println!(
                            "{}  id={}  fingerprint={}  paired_at={}",
                            d.device_name, d.device_id, d.fingerprint, d.paired_at
                        );
                    }
                }
            })?;
        }
        Commands::Pair { address } => {
            if let Some(addr_str) = address {
                let addr: SocketAddr = addr_str.parse().context("expected IP:PORT")?;
                let mut conn = TcpFrameTransport::connect(TransportKind::Wifi, addr).await?;
                let kp = IdentityKeyPair::generate();
                let _cipher = perform_sender_handshake(
                    &mut conn,
                    Uuid::new_v4(),
                    "phonemic-cli-probe",
                    &kp,
                    SessionNegotiate {
                        desired_audio: AudioFormatSpec::default(),
                        target_jitter_ms: cfg.audio.target_jitter_ms,
                        preferred_transport: TransportKind::Wifi,
                    },
                )
                .await?;
                let res = SimpleResult {
                    ok: true,
                    message: format!("Authenticated handshake verified with {addr}"),
                };
                print_output(cli.json, &res, || println!("{}", res.message))?;
            } else {
                let store = TrustStore::load_or_init(&paths.trust_store_file)?;
                let id = store.receiver_identity()?;
                let res = SimpleResult {
                    ok: true,
                    message: format!(
                        "Receiver ready for pairing on port {} (pubkey prefix: {}...)",
                        cfg.network.listen_port,
                        &id.public_key_hex()[..16]
                    ),
                };
                print_output(cli.json, &res, || println!("{}", res.message))?;
            }
        }
        Commands::Connect { address } => {
            let addr: SocketAddr = address.parse().context("expected IP:PORT")?;
            let conn = TcpFrameTransport::connect(TransportKind::Wifi, addr).await?;
            let res = SimpleResult {
                ok: true,
                message: format!("TCP reachability verified to {}", conn.peer_label()),
            };
            print_output(cli.json, &res, || println!("{}", res.message))?;
        }
        Commands::Disconnect => {
            let reply = send_daemon_command(&paths, DaemonCommand::Disconnect).await?;
            print_output(cli.json, &reply, || println!("{}", reply.message))?;
        }
        Commands::Forget { device_id } => {
            let mut store = TrustStore::load_or_init(&paths.trust_store_file)?;
            let removed = store.forget(&device_id)?;
            let res = SimpleResult {
                ok: removed,
                message: if removed {
                    format!("Removed paired device {device_id}")
                } else {
                    format!("Device {device_id} not found in trust store")
                },
            };
            print_output(cli.json, &res, || println!("{}", res.message))?;
            finish_with_ok(res.ok)?;
        }
        Commands::Transport { action } => match action {
            TransportAction::List => {
                let tm = TransportManager::new(
                    cfg.network.transport_priority.clone(),
                    cfg.network.preferred_transport,
                    cfg.network.auto_fallback,
                    cfg.network.bluetooth_enabled,
                );
                let caps = tm.probe_capabilities();
                print_output(cli.json, &caps, || {
                    for c in &caps {
                        println!(
                            "#{:<2} {:<10} available={:<5} ifaces={:?} — {}",
                            c.priority_rank, c.kind, c.available, c.active_interfaces, c.notes
                        );
                    }
                })?;
            }
            TransportAction::Usb => {
                cfg.network.preferred_transport = Some(TransportKind::Usb);
                cfg.save(&paths.config_file)?;
                let res = SimpleResult {
                    ok: true,
                    message: "Preferred transport set to usb".into(),
                };
                print_output(cli.json, &res, || println!("{}", res.message))?;
            }
            TransportAction::Wifi => {
                cfg.network.preferred_transport = Some(TransportKind::Wifi);
                cfg.save(&paths.config_file)?;
                let res = SimpleResult {
                    ok: true,
                    message: "Preferred transport set to wifi".into(),
                };
                print_output(cli.json, &res, || println!("{}", res.message))?;
            }
            TransportAction::Bluetooth => {
                cfg.network.preferred_transport = Some(TransportKind::Bluetooth);
                cfg.save(&paths.config_file)?;
                let res = SimpleResult {
                    ok: true,
                    message: "Preferred transport set to bluetooth (custom RFCOMM SPP only)".into(),
                };
                print_output(cli.json, &res, || println!("{}", res.message))?;
            }
            TransportAction::Auto => {
                cfg.network.preferred_transport = None;
                cfg.save(&paths.config_file)?;
                let res = SimpleResult {
                    ok: true,
                    message:
                        "Transport selection set to automatic priority (usb -> wifi -> bluetooth)"
                            .into(),
                };
                print_output(cli.json, &res, || println!("{}", res.message))?;
            }
        },
        Commands::Audio { action } => match action {
            AudioAction::Status => {
                if let Ok(reply) = send_daemon_command(&paths, DaemonCommand::Status).await {
                    print_output(cli.json, &reply, || {
                        if let Some(st) = &reply.state {
                            println!(
                                "Virtual mic: {} (active={}) — {}",
                                st.virtual_mic_name, st.virtual_mic_active, st.virtual_mic_note
                            );
                            if let Some(m) = &st.audio_metrics {
                                println!(
                                    "State={:?} Decoded={} Lost={} Underruns={} Peak={:.1}dBFS RMS={:.1}dBFS Vol={:.0}% Muted={}",
                                    m.state, m.packets_decoded, m.packets_lost, m.underruns, m.peak_dbfs, m.rms_dbfs, m.volume * 100.0, m.muted
                                );
                            }
                        }
                    })?;
                } else {
                    let linux = probe_linux_audio();
                    print_output(cli.json, &linux, || {
                        println!("Daemon offline. Audio probe: {}", linux.notes);
                    })?;
                }
            }
            AudioAction::Devices => match std::env::consts::OS {
                "linux" => {
                    let devices = list_input_devices()?;
                    print_output(cli.json, &devices, || {
                        for d in &devices {
                            println!(
                                "[{}] {} {}{}",
                                d.id,
                                d.name,
                                if d.is_default { "(default) " } else { "" },
                                if d.is_phonemic { "[PhoneMic]" } else { "" }
                            );
                        }
                    })?;
                }
                "windows" => {
                    let w = probe_windows_audio();
                    print_output(cli.json, &w, || println!("{}", w.notes))?;
                }
                "macos" => {
                    let m = probe_macos_audio();
                    print_output(cli.json, &m, || println!("{}", m.notes))?;
                }
                other => {
                    let res = SimpleResult {
                        ok: false,
                        message: format!("Unsupported OS '{other}'"),
                    };
                    print_output(cli.json, &res, || println!("{}", res.message))?;
                }
            },
            AudioAction::Source { name } => {
                set_default_source(&name)?;
                let res = SimpleResult {
                    ok: true,
                    message: format!("Default audio input source set to {name}"),
                };
                print_output(cli.json, &res, || println!("{}", res.message))?;
            }
            AudioAction::Mute => {
                cfg.audio.muted = true;
                cfg.save(&paths.config_file)?;
                if let Ok(reply) =
                    send_daemon_command(&paths, DaemonCommand::Mute { muted: true }).await
                {
                    return print_output(cli.json, &reply, || println!("{}", reply.message));
                }
                let res = SimpleResult {
                    ok: true,
                    message: "Muted in configuration (daemon not running)".into(),
                };
                print_output(cli.json, &res, || println!("{}", res.message))?;
            }
            AudioAction::Unmute => {
                cfg.audio.muted = false;
                cfg.save(&paths.config_file)?;
                if let Ok(reply) =
                    send_daemon_command(&paths, DaemonCommand::Mute { muted: false }).await
                {
                    return print_output(cli.json, &reply, || println!("{}", reply.message));
                }
                let res = SimpleResult {
                    ok: true,
                    message: "Unmuted in configuration (daemon not running)".into(),
                };
                print_output(cli.json, &res, || println!("{}", res.message))?;
            }
            AudioAction::Volume { percent } => {
                let vol = (percent.min(200) as f32) / 100.0;
                cfg.audio.volume = vol;
                cfg.save(&paths.config_file)?;
                if let Ok(reply) =
                    send_daemon_command(&paths, DaemonCommand::SetVolume { volume: vol }).await
                {
                    return print_output(cli.json, &reply, || println!("{}", reply.message));
                }
                let res = SimpleResult {
                    ok: true,
                    message: format!("Volume set to {}% in configuration", percent.min(200)),
                };
                print_output(cli.json, &res, || println!("{}", res.message))?;
            }
        },
        Commands::Status => {
            if let Ok(reply) = send_daemon_command(&paths, DaemonCommand::Status).await {
                print_output(cli.json, &reply, || {
                    if let Some(st) = &reply.state {
                        println!(
                            "PhoneMic running (PID {}) listening on {}",
                            st.pid, st.listen_addr
                        );
                        println!(
                            "Connected: {:?} ({:?}) via {:?}",
                            st.connected_device_name, st.connected_device_id, st.active_transport
                        );
                        println!(
                            "Virtual Mic: {} [active={}] — {}",
                            st.virtual_mic_name, st.virtual_mic_active, st.virtual_mic_note
                        );
                    }
                })?;
            } else {
                let res = SimpleResult {
                    ok: false,
                    message: "PhoneMic daemon is stopped".into(),
                };
                print_output(cli.json, &res, || println!("{}", res.message))?;
                finish_with_ok(res.ok)?;
            }
        }
        Commands::Logs { lines } => {
            if paths.log_file.exists() {
                let content = fs::read_to_string(&paths.log_file)?;
                let all: Vec<&str> = content.lines().collect();
                let start = all.len().saturating_sub(lines);
                let slice = &all[start..];
                print_output(cli.json, &slice, || {
                    for line in slice {
                        println!("{line}");
                    }
                })?;
            } else {
                let res = SimpleResult {
                    ok: true,
                    message: format!("No log file yet at {}", paths.log_file.display()),
                };
                print_output(cli.json, &res, || println!("{}", res.message))?;
            }
        }
        Commands::Diagnostics => {
            let report = collect_diagnostics(&cfg, &paths);
            print_output(cli.json, &report, || {
                println!("PhoneMic Diagnostics ({}/{})", report.os, report.arch);
                println!("Config: {}", report.config_path);
                println!(
                    "Trust Store: {} ({} paired)",
                    report.trust_store_path, report.paired_device_count
                );
                println!(
                    "Crypto self-test: {}",
                    if report.crypto_self_test_passed {
                        "PASS"
                    } else {
                        "FAIL"
                    }
                );
                println!(
                    "Opus audio pipeline self-test: {}",
                    if report.opus_pipeline_self_test_passed {
                        "PASS"
                    } else {
                        "FAIL"
                    }
                );
                println!(
                    "Virtual mic ready on current host: {}",
                    report.virtual_mic_ready_on_current_host
                );
                for rec in &report.recommendations {
                    println!("  -> {rec}");
                }
            })?;
        }
        Commands::TestAudio => {
            let result = run_audio_pipeline_self_test();
            print_output(cli.json, &result, || {
                println!(
                    "TestAudio: {} (decoded {}/{} Opus frames, peak={:.1} dBFS, rms={:.1} dBFS) — {}",
                    if result.passed { "PASS" } else { "FAIL" },
                    result.frames_decoded,
                    result.frames_encoded,
                    result.peak_dbfs,
                    result.rms_dbfs,
                    result.note
                );
            })?;
        }
        Commands::Completions { shell } => {
            let sh = match shell {
                ShellArg::Bash => Shell::Bash,
                ShellArg::Zsh => Shell::Zsh,
                ShellArg::Fish => Shell::Fish,
                ShellArg::Powershell => Shell::PowerShell,
            };
            let mut cmd = Cli::command();
            generate(sh, &mut cmd, "phonemic", &mut std::io::stdout());
        }
    }

    Ok(())
}

trait TransportLabelExt {
    fn peer_label(&self) -> String;
}

impl TransportLabelExt for TcpFrameTransport {
    fn peer_label(&self) -> String {
        phonemic_transport::TransportConnection::peer_label(self)
    }
}
