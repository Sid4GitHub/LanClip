#![windows_subsystem = "windows"]

mod clipboard;
mod crypto;
mod error;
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

use crate::network::{select_lan_adapter, WindowsMacResolver};
use crate::persistence::{app_data_dir, load_prefs, load_session};
use crate::security::RateLimiter;
use crate::server::build_router;
use crate::state::{AppState, OperatingMode, PairingState, UiCommand, DEFAULT_PORT};
use crate::tray::{create_wake_window, post_wake, run_tray_loop};

const MAX_LOG_FILE_BYTES: u64 = 2 * 1024 * 1024;

struct SizeBoundedLogWriter {
    path: PathBuf,
    backup_path: PathBuf,
    file: Mutex<File>,
}

impl SizeBoundedLogWriter {
    fn new(path: PathBuf) -> Result<Self> {
        let backup_path = path.with_extension("log.1");
        let file = OpenOptions::new()
            .create(true)
            .append(true)
            .open(&path)
            .context("Failed to open log file")?;
        Ok(Self {
            path,
            backup_path,
            file: Mutex::new(file),
        })
    }

    fn write_bytes(&self, buf: &[u8]) -> std::io::Result<usize> {
        let mut guard = self.file.lock().unwrap();
        if let Ok(meta) = guard.metadata() {
            if meta.len() >= MAX_LOG_FILE_BYTES {
                drop(guard);
                let _ = fs::rename(&self.path, &self.backup_path);
                let new_file = OpenOptions::new()
                    .create(true)
                    .write(true)
                    .truncate(true)
                    .open(&self.path)?;
                let mut g = self.file.lock().unwrap();
                *g = new_file;
                return g.write(buf);
            }
        }
        guard.write(buf)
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

fn main() -> Result<()> {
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
    let (ui_tx, ui_rx) = mpsc::unbounded_channel::<UiCommand>();
    let (proxy_tx, mut proxy_rx) = mpsc::unbounded_channel::<UiCommand>();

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
        host_name: computer_name(),
        bound_ip: adapter.ip,
        netmask: adapter.netmask,
        bound_port: bound_addr.port(),
        ui_tx: Some(proxy_tx),
        mac_resolver: Arc::new(WindowsMacResolver),
    }));

    // Forward UI commands and wake the Win32 GetMessageW loop immediately.
    rt.spawn(async move {
        while let Some(cmd) = proxy_rx.recv().await {
            let _ = ui_tx.send(cmd);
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
