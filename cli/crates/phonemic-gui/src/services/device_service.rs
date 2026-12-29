//! Trust-store reads and writes, diagnostics collection, and report export.
//! Everything runs on worker threads; the UI thread only receives events.

use super::{AppEvent, EventSink};
use phonemic_config::{AppPaths, PhoneMicConfig};
use phonemic_diagnostics::collect_diagnostics;
use phonemic_security::TrustStore;
use std::path::PathBuf;
use uuid::Uuid;

pub fn load_devices(paths: AppPaths, events: EventSink) {
    std::thread::Builder::new()
        .name("phonemic-devices-load".into())
        .spawn(move || {
            let result = TrustStore::load_or_init(&paths.trust_store_file)
                .map(|store| store.list())
                .map_err(|err| err.to_string());
            events.emit(AppEvent::Devices(result));
        })
        .ok();
}

pub fn forget_device(paths: AppPaths, device_id: Uuid, events: EventSink) {
    std::thread::Builder::new()
        .name("phonemic-devices-forget".into())
        .spawn(move || {
            let result = TrustStore::load_or_init(&paths.trust_store_file)
                .and_then(|mut store| store.forget(&device_id).map(|_| store))
                .and_then(|store| {
                    store.save()?;
                    Ok(store.list())
                })
                .map_err(|err| err.to_string());
            match result {
                Ok(list) => {
                    events.emit(AppEvent::Devices(Ok(list)));
                    events.emit(AppEvent::Action {
                        name: "Remove device",
                        result: Ok("Trusted device removed".to_string()),
                    });
                }
                Err(err) => events.emit(AppEvent::Devices(Err(err))),
            }
        })
        .ok();
}

pub fn collect_report(paths: AppPaths, config: PhoneMicConfig, events: EventSink) {
    std::thread::Builder::new()
        .name("phonemic-diagnostics".into())
        .spawn(move || {
            let report = collect_diagnostics(&config, &paths);
            events.emit(AppEvent::Diagnostics(Ok(Box::new(report))));
        })
        .ok();
}

/// Write a JSON diagnostic report next to the receiver state files.
pub fn export_report(paths: AppPaths, body: String, events: EventSink) {
    std::thread::Builder::new()
        .name("phonemic-report-export".into())
        .spawn(move || {
            let dir = paths
                .state_file
                .parent()
                .map(|dir| dir.to_path_buf())
                .unwrap_or_else(|| PathBuf::from("."));
            let stamp = chrono::Local::now().format("%Y%m%d-%H%M%S");
            let path = dir.join(format!("phonemic-diagnostics-{stamp}.json"));
            let result = std::fs::create_dir_all(&dir)
                .map_err(|err| err.to_string())
                .and_then(|_| std::fs::write(&path, body).map_err(|err| err.to_string()))
                .map(|_| path);
            events.emit(AppEvent::ReportExported(result));
        })
        .ok();
}
