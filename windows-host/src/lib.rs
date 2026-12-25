//! LanClip host. A library so that fuzz targets and tests can reach the parsers; main.rs is the app.

pub mod announce;
pub mod audio;
pub mod autostart;
pub mod clipboard;
pub mod crypto;
pub mod deliveries;
pub mod delivery;
pub mod error;
pub mod groq_client;
pub mod limits;
pub mod net_service;
pub mod network;
pub mod notify;
pub mod persistence;
pub mod qr_window;
pub mod security;
pub mod server;
pub mod session_keys;
pub mod session_store;
pub mod single_instance;
pub mod size_slider_window;
pub mod state;
pub mod supervisor;
pub mod tray;
