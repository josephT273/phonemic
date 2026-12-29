//! Phonemic Desktop — native management GUI for the PhoneMic receiver.
//!
//! The GUI is a management layer only: the receiver daemon keeps ownership of the audio
//! engine, the protocol and the trust store. This process talks to it over the loopback
//! control socket and starts/stops it through the existing `phonemic` CLI.

mod app;
mod components;
mod models;
mod screens;
mod services;
mod theme;

use eframe::egui;
use phonemic_config::AppPaths;

fn main() -> eframe::Result<()> {
    let args: Vec<String> = std::env::args().skip(1).collect();
    if args.iter().any(|arg| arg == "--help" || arg == "-h") {
        print_help();
        return Ok(());
    }

    let (paths, cli_args) = match parse_args(&args) {
        Ok(value) => value,
        Err(message) => {
            eprintln!("phonemic-gui: {message}");
            eprintln!("Run `phonemic-gui --help` for usage.");
            std::process::exit(2);
        }
    };

    let native_options = eframe::NativeOptions {
        viewport: egui::ViewportBuilder::default()
            .with_inner_size([1180.0, 720.0])
            // Keep the window usable on small laptop screens; the layout switches
            // to a compact navigation strip below 880 points wide.
            .with_min_inner_size([420.0, 400.0])
            .with_title("Phonemic Desktop")
            .with_icon(app_icon()),
        ..Default::default()
    };

    eframe::run_native(
        "Phonemic Desktop",
        native_options,
        Box::new(move |cc| {
            Ok(Box::new(app::PhonemicApp::new(
                cc,
                paths.clone(),
                cli_args.clone(),
            )))
        }),
    )
}

fn parse_args(args: &[String]) -> Result<(AppPaths, Vec<String>), String> {
    let mut config_dir: Option<String> = None;
    let mut index = 0;
    while index < args.len() {
        let arg = &args[index];
        match arg.as_str() {
            "--config-dir" => {
                let value = args
                    .get(index + 1)
                    .ok_or_else(|| "--config-dir needs a path".to_string())?;
                config_dir = Some(value.clone());
                index += 2;
            }
            other if other.starts_with("--config-dir=") => {
                config_dir = Some(other.trim_start_matches("--config-dir=").to_string());
                index += 1;
            }
            other => return Err(format!("unknown argument '{other}'")),
        }
    }

    match config_dir {
        Some(dir) => Ok((AppPaths::from_root(&dir), vec!["--config-dir".into(), dir])),
        None => {
            let paths = AppPaths::discover().map_err(|err| err.to_string())?;
            Ok((paths, Vec::new()))
        }
    }
}

fn print_help() {
    println!("Phonemic Desktop {}", env!("CARGO_PKG_VERSION"));
    println!("Native management GUI for the PhoneMic receiver.");
    println!();
    println!("USAGE:");
    println!("    phonemic-gui [--config-dir <PATH>]");
    println!();
    println!("OPTIONS:");
    println!("    --config-dir <PATH>   Use this directory for the receiver configuration");
    println!("                          and state instead of the platform default");
    println!("    -h, --help            Print this help");
}

/// Simple procedurally drawn window icon: a mint ring on a deep charcoal tile.
fn app_icon() -> egui::IconData {
    let size = 64u32;
    let mut rgba = vec![0u8; (size * size * 4) as usize];
    let center = size as f32 / 2.0;
    for y in 0..size {
        for x in 0..size {
            let dx = x as f32 + 0.5 - center;
            let dy = y as f32 + 0.5 - center;
            let distance = (dx * dx + dy * dy).sqrt();
            let index = ((y * size + x) * 4) as usize;
            let (r, g, b, a) = if distance <= 30.0 && distance >= 20.0 {
                (0x74, 0xd1, 0xa4, 255)
            } else if distance < 20.0 && distance >= 15.0 {
                (0x1c, 0x35, 0x2c, 255)
            } else if distance < 30.0 {
                (0x17, 0x1b, 0x19, 255)
            } else {
                (0x17, 0x1b, 0x19, 0)
            };
            rgba[index] = r;
            rgba[index + 1] = g;
            rgba[index + 2] = b;
            rgba[index + 3] = a;
        }
    }
    egui::IconData {
        rgba,
        width: size,
        height: size,
    }
}
