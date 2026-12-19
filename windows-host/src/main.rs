#![windows_subsystem = "windows"]

mod audio;
mod clipboard;
mod crypto;
mod error;
mod groq_client;
mod network;
mod notify;
mod persistence;
mod qr_window;
mod security;
mod server;
mod size_slider_window;
mod state;
mod tray;

use std::fs::{self, File, OpenOptions};
use std::io::Write;
use std::net::SocketAddr;
use std::path::PathBuf;
use std::sync::{Arc, Mutex};
use std::time::Duration;

use anyhow::{Context, Result};
use tokio::net::TcpListener;
use tokio::sync::{mpsc, RwLock};
use tracing_subscriber::fmt::writer::MakeWriter;
use tracing_subscriber::EnvFilter;
use windows::core::PCWSTR;
use windows::Win32::UI::WindowsAndMessaging::{MessageBoxW, MB_ICONERROR, MB_OK};

use crate::network::{select_lan_adapter, WindowsMacResolver};
use crate::persistence::{app_data_dir, load_prefs, load_session};
use crate::security::RateLimiter;
use crate::server::build_router;
use crate::state::{AppState, OperatingMode, PairingState, UiCommand, DEFAULT_PORT};
use crate::tray::{create_wake_window, post_wake, run_tray_loop};

const MAX_LOG_FILE_BYTES: u64 = 2 * 1024 * 1024;
const UI_CHANNEL_CAPACITY: usize = 64;

struct SizeBoundedLogWriter {
    path: PathBuf,
    backup_path: PathBuf,
    max_bytes: u64,
    file: Mutex<Option<File>>,
}

impl SizeBoundedLogWriter {
    fn new(path: PathBuf) -> Result<Self> {
        Self::new_with_limit(path, MAX_LOG_FILE_BYTES)
    }

    fn new_with_limit(path: PathBuf, max_bytes: u64) -> Result<Self> {
        let backup_path = path.with_extension("log.1");
        let file = OpenOptions::new()
            .create(true)
            .append(true)
            .open(&path)
            .context("Failed to open log file")?;
        Ok(Self {
            path,
            backup_path,
            max_bytes: max_bytes.max(1024),
            file: Mutex::new(Some(file)),
        })
    }

    fn write_bytes(&self, buf: &[u8]) -> std::io::Result<usize> {
        let mut guard = self.file.lock().unwrap_or_else(|e| e.into_inner());
        let should_rotate = guard
            .as_ref()
            .and_then(|f| f.metadata().ok())
            .is_some_and(|meta| meta.len() >= self.max_bytes);

        if should_rotate {
            // Close the active Win32 file handle while holding the mutex before renaming.
            *guard = None;
            let _ = fs::remove_file(&self.backup_path);
            let _ = fs::rename(&self.path, &self.backup_path);
            let reopened = OpenOptions::new()
                .create(true)
                .write(true)
                .truncate(true)
                .open(&self.path)?;
            *guard = Some(reopened);
        }

        if let Some(file) = guard.as_mut() {
            file.write(buf)
        } else {
            Ok(0)
        }
    }
}

struct SharedLogWriter(Arc<SizeBoundedLogWriter>);

impl Write for SharedLogWriter {
    fn write(&mut self, buf: &[u8]) -> std::io::Result<usize> {
        self.0.write_bytes(buf)
    }

    fn flush(&mut self) -> std::io::Result<()> {
        Ok(())
    }
}

impl<'a> MakeWriter<'a> for SizeBoundedLogWriter {
    type Writer = SharedLogWriter;

    fn make_writer(&'a self) -> Self::Writer {
        panic!("Use Arc<SizeBoundedLogWriter> MakeWriter wrapper");
    }
}

#[derive(Clone)]
struct ArcLogMakeWriter(Arc<SizeBoundedLogWriter>);

impl<'a> MakeWriter<'a> for ArcLogMakeWriter {
    type Writer = SharedLogWriter;

    fn make_writer(&'a self) -> Self::Writer {
        SharedLogWriter(self.0.clone())
    }
}

fn init_logging() -> Result<()> {
    let dir = app_data_dir()?;
    let log_path = dir.join("lanclip.log");
    let writer = Arc::new(SizeBoundedLogWriter::new(log_path)?);
    let filter = EnvFilter::try_from_default_env().unwrap_or_else(|_| EnvFilter::new("info"));

    tracing_subscriber::fmt()
        .with_env_filter(filter)
        .with_writer(ArcLogMakeWriter(writer))
        .with_ansi(false)
        .init();
    Ok(())
}

fn computer_name() -> String {
    std::env::var("COMPUTERNAME")
        .ok()
        .filter(|s| !s.trim().is_empty())
        .unwrap_or_else(|| "WINDOWS-PC".to_string())
}

fn show_startup_error(message: &str) {
    let title: Vec<u16> = "LanClip — Startup Error\0".encode_utf16().collect();
    let body_text = format!("{message}\0");
    let body: Vec<u16> = body_text.encode_utf16().collect();
    unsafe {
        let _ = MessageBoxW(
            None,
            PCWSTR(body.as_ptr()),
            PCWSTR(title.as_ptr()),
            MB_OK | MB_ICONERROR,
        );
    }
}

fn main() {
    if let Err(err) = run_app() {
        tracing::error!(error = %err, "LanClip Windows host failed to start");
        show_startup_error(&format!("LanClip could not start:\n\n{err:#}"));
        std::process::exit(1);
    }
}

fn run_app() -> Result<()> {
    let _ = init_logging();
    tracing::info!("Starting LanClip Windows host");

    let adapter = select_lan_adapter().context("Failed to locate active private LAN adapter")?;
    tracing::info!(
        adapter = %adapter.friendly_name,
        description = %adapter.description,
        ip = %adapter.ip,
        prefix_len = adapter.prefix_len,
        netmask = %adapter.netmask,
        metric = adapter.metric,
        "Selected LAN adapter"
    );

    let prefs = load_prefs();
    let persisted_session = match load_session() {
        Ok(sess) => sess,
        Err(err) => {
            tracing::warn!(error = %err, "Failed to decrypt persisted session; starting unpaired");
            None
        }
    };

    let desired_port = persisted_session
        .as_ref()
        .map(|s| s.port)
        .unwrap_or(DEFAULT_PORT);

    let pairing = match persisted_session {
        Some(sess) => PairingState::Paired(sess),
        None => PairingState::Unpaired,
    };

    let wake_hwnd = create_wake_window()?;
    let wake_raw = wake_hwnd.0 as isize;
    let (ui_tx, ui_rx) = mpsc::channel::<UiCommand>(UI_CHANNEL_CAPACITY);
    let (proxy_tx, mut proxy_rx) = mpsc::channel::<UiCommand>(UI_CHANNEL_CAPACITY);

    let rt = tokio::runtime::Builder::new_multi_thread()
        .enable_all()
        .thread_name("lanclip-net")
        .build()?;

    let (bound_addr, listener) = rt.block_on(async {
        let primary = SocketAddr::new(adapter.ip.into(), desired_port);
        match TcpListener::bind(primary).await {
            Ok(l) => Ok((l.local_addr()?, l)),
            Err(err) if matches!(pairing, PairingState::Unpaired) => {
                tracing::warn!(port = desired_port, error = %err, "Default port occupied; falling back to OS-assigned port");
                let fallback = SocketAddr::new(adapter.ip.into(), 0);
                let l = TcpListener::bind(fallback).await?;
                Ok((l.local_addr()?, l))
            }
            Err(err) => Err(anyhow::anyhow!("Failed to bind persisted port {desired_port}: {err}")),
        }
    })?;

    tracing::info!(addr = %bound_addr, "HTTP server bound strictly to LAN IPv4");

    let shared_state = Arc::new(RwLock::new(AppState {
        mode: OperatingMode::CopyOnly, // Always safe default on every startup
        pairing,
        notifications_enabled: prefs.notifications_enabled,
        max_image_kb: prefs.max_image_kb,
        save_to_documents: prefs.save_to_documents,
        audio_enabled: prefs.audio_enabled,
        audio_write_enabled: prefs.audio_write_enabled,
        host_name: computer_name(),
        bound_ip: adapter.ip,
        netmask: adapter.netmask,
        bound_port: bound_addr.port(),
        ui_tx: Some(proxy_tx),
        mac_resolver: Arc::new(WindowsMacResolver),
    }));

    // Forward UI commands via bounded queue and wake the Win32 GetMessageW loop immediately.
    rt.spawn(async move {
        while let Some(cmd) = proxy_rx.recv().await {
            let _ = ui_tx.try_send(cmd);
            post_wake(windows::Win32::Foundation::HWND(wake_raw as *mut _));
        }
    });

    let server_state = shared_state.clone();
    let rate_limiter = Arc::new(RateLimiter::default());
    let server_rate_limiter = rate_limiter.clone();
    rt.spawn(async move {
        let router = build_router(server_state, server_rate_limiter);
        if let Err(err) = axum::serve(
            listener,
            router.into_make_service_with_connect_info::<SocketAddr>(),
        )
        .await
        {
            tracing::error!(error = %err, "Axum server exited with error");
        }
    });

    // Run blocking Win32 tray + GDI QR loop on main thread.
    let res = run_tray_loop(shared_state, ui_rx, wake_hwnd, rate_limiter);

    rt.shutdown_timeout(Duration::from_secs(2));
    res
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn size_bounded_log_writer_rotates_cleanly_without_handle_lock() {
        let dir = std::env::temp_dir().join(format!("lanclip_log_rotate_{}", std::process::id()));
        let _ = fs::remove_dir_all(&dir);
        fs::create_dir_all(&dir).unwrap();

        let log_path = dir.join("lanclip.log");
        let backup_path = log_path.with_extension("log.1");
        let writer = SizeBoundedLogWriter::new_with_limit(log_path.clone(), 1024).unwrap();

        let chunk = vec![b'A'; 600];
        writer.write_bytes(&chunk).unwrap();
        writer.write_bytes(&chunk).unwrap();
        assert!(!backup_path.exists());

        // Next write sees size >= 1024, closes handle, rotates to .log.1, and writes fresh file.
        writer.write_bytes(b"fresh-line\n").unwrap();
        assert!(backup_path.exists());
        assert_eq!(fs::read_to_string(&log_path).unwrap(), "fresh-line\n");
        assert_eq!(fs::metadata(&backup_path).unwrap().len(), 1200);

        drop(writer);
        let _ = fs::remove_dir_all(&dir);
    }
}
