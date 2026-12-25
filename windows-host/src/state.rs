use std::net::Ipv4Addr;
use std::sync::Arc;
use std::time::{Duration, Instant};

use ml_kem::kem::DecapsulationKey;
use ml_kem::MlKem768Params;
use serde::{Deserialize, Serialize};
use tokio::sync::{mpsc, RwLock};
use x25519_dalek::StaticSecret;
use zeroize::{Zeroize, ZeroizeOnDrop};

/// Default port for LanClip host listener on the selected private LAN adapter.
pub const DEFAULT_PORT: u16 = 54821;
pub const MIN_IMAGE_SIZE_KB: u32 = 50;
pub const MAX_BOUNDED_IMAGE_SIZE_KB: u32 = 2900;
pub const SLIDER_MAX_TICK: u32 = 100;

pub fn clamp_image_kb(kb: Option<u32>) -> Option<u32> {
    kb.map(|v| v.clamp(MIN_IMAGE_SIZE_KB, MAX_BOUNDED_IMAGE_SIZE_KB))
}

/// Maps slider tick [0..=100] to an optional KB cap (`None` = Original).
pub fn slider_tick_to_kb(tick: u32) -> Option<u32> {
    match tick {
        0..=50 => Some(50 + tick * 4),
        51..=80 => Some(250 + (tick - 50) * 25),
        81..=99 => Some(1000 + (tick - 80) * 100),
        _ => None,
    }
}

/// Maps an optional KB cap back to the closest slider tick [0..=100].
pub fn kb_to_slider_tick(kb: Option<u32>) -> u32 {
    let Some(v) = clamp_image_kb(kb) else {
        return SLIDER_MAX_TICK;
    };
    if v <= 250 {
        (v - 50 + 2) / 4
    } else if v <= 1000 {
        50 + (v - 250 + 12) / 25
    } else {
        (80 + (v - 1000 + 50) / 100).min(99)
    }
}

pub fn format_image_kb(kb: Option<u32>) -> String {
    match clamp_image_kb(kb) {
        Some(v) => format!("{v} KB"),
        None => "Original".to_string(),
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum OperatingMode {
    CopyOnly,
    CopyAndAutoPaste,
    Disabled,
}

impl OperatingMode {
    pub fn as_wire_str(self) -> &'static str {
        match self {
            OperatingMode::CopyOnly => "copy_only",
            OperatingMode::CopyAndAutoPaste => "auto_paste",
            OperatingMode::Disabled => "disabled",
        }
    }
}

/// Active paired session state stored in memory and sealed to disk via DPAPI.
#[derive(Clone)]
pub struct SessionState {
    pub sid: [u8; 16],
    pub ratchet: Ratchet,
    /// Lets the phone recognise this PC's network announcements.
    pub discovery_key: SessionKey,
    pub window: ReplayWindow,
    pub client_name: String,
    pub port: u16,
    /// Hardware address of the phone. A supporting signal only: the session key is the identity.
    pub paired_mac: Option<[u8; 6]>,
    /// False until the phone proves it received the handshake answer.
    pub confirmed: bool,
}

impl Drop for SessionState {
    fn drop(&mut self) {
        self.sid.zeroize();
        if let Some(mac) = &mut self.paired_mac {
            mac.zeroize();
        }
    }
}

#[cfg(test)]
impl SessionState {
    pub const TEST_S2C: [u8; 32] = [0x55; 32];

    /// A confirmed session whose first epoch uses `k_c2s` and [`Self::TEST_S2C`].
    pub fn for_test(sid: [u8; 16], k_c2s: [u8; 32], paired_mac: Option<[u8; 6]>) -> Self {
        let mut ratchet = Ratchet::new(&SessionKey::new([0x0C; 32]));
        ratchet.current.c2s = SessionKey::new(k_c2s);
        ratchet.current.s2c = SessionKey::new(Self::TEST_S2C);
        Self {
            sid,
            ratchet,
            discovery_key: SessionKey::new([0x0D; 32]),
            window: ReplayWindow::starting_after(0),
            client_name: "Pixel".into(),
            port: DEFAULT_PORT,
            paired_mac,
            confirmed: true,
        }
    }
}

/// Ephemeral pairing ceremony secrets kept strictly in RAM until first valid handshake or TTL expiry.
#[derive(ZeroizeOnDrop)]
pub struct EphemeralPairing {
    pub sid: [u8; 16],
    pub host_ip: String,
    pub port: u16,
    pub pk_x25519_s: [u8; 32],
    #[zeroize(skip)]
    pub sk_x25519_s: StaticSecret,
    pub ek_kem_s: Vec<u8>,
    #[zeroize(skip)]
    pub dk_kem_s: Box<DecapsulationKey<MlKem768Params>>,
    #[zeroize(skip)]
    pub expires_at: Instant,
    pub expires_unix: u64,
}

/// How long the phone has to send its first authenticated frame after pairing.
pub const PENDING_TTL: Duration = Duration::from_secs(60);

/// A saved pairing that the phone has not confirmed yet.
pub struct PendingPairing {
    pub session: SessionState,
    /// Hash of the accepted request and its answer, so an identical retry gets the same answer.
    /// `None` after a restart.
    pub answered: Option<([u8; 32], HandshakeResponse)>,
}

pub enum PairingState {
    Unpaired,
    PairingOpen(EphemeralPairing),
    Pending(PendingPairing),
    Paired(SessionState),
}

impl PairingState {
    /// Restores a saved session, which may not have been confirmed before the restart.
    pub fn from_saved(session: Option<SessionState>) -> Self {
        match session {
            None => Self::Unpaired,
            Some(session) if session.confirmed => Self::Paired(session),
            Some(session) => Self::Pending(PendingPairing {
                session,
                answered: None,
            }),
        }
    }

    /// The session that may authenticate frames, confirmed or not.
    pub fn session(&self) -> Option<&SessionState> {
        match self {
            Self::Paired(session) => Some(session),
            Self::Pending(pending) => Some(&pending.session),
            Self::Unpaired | Self::PairingOpen(_) => None,
        }
    }

    pub fn session_mut(&mut self) -> Option<&mut SessionState> {
        match self {
            Self::Paired(session) => Some(session),
            Self::Pending(pending) => Some(&mut pending.session),
            Self::Unpaired | Self::PairingOpen(_) => None,
        }
    }

    /// Records an authenticated frame and confirms a pending pairing.
    /// Returns the updated session and whether this frame confirmed it, or `None` for a replay.
    pub fn accept_frame(&mut self, seq_num: u64) -> Option<(SessionState, bool)> {
        let mut session = self.session()?.clone();
        if !session.window.accept(seq_num) {
            return None;
        }
        session.ratchet.commit(session.window.highest());
        let newly_confirmed = !session.confirmed;
        session.confirmed = true;
        *self = Self::Paired(session.clone());
        Some((session, newly_confirmed))
    }
}

/// Commands dispatched from the async server/security layer to the Win32 UI thread.
#[derive(Debug, Clone)]
pub enum UiCommand {
    CloseQrWindow,
    NotifyInfo { title: String, body: String },
    NotifySecurityWarning { title: String, body: String },
    RefreshTrayStatus,
}

pub trait MacResolver: Send + Sync {
    fn resolve_peer_mac(&self, peer_ip: Ipv4Addr, host_ip: Ipv4Addr) -> Option<[u8; 6]>;
}

use crate::crypto::{HandshakeResponse, HostHello, SessionKey, APP_VERSION};
use crate::network::{redact_ip, AdapterOption};
use crate::persistence::HostPrefs;
use crate::session_keys::{Ratchet, ReplayWindow, VERSION_2};

pub struct AppState {
    pub mode: OperatingMode,
    pub pairing: PairingState,
    pub notifications_enabled: bool,
    pub max_image_kb: Option<u32>,
    pub save_to_documents: bool,
    pub audio_enabled: bool,
    pub audio_write_enabled: bool,
    pub allow_clipboard_history: bool,
    pub host_name: String,
    pub bound_ip: Ipv4Addr,
    pub netmask: Ipv4Addr,
    pub bound_port: u16,
    pub server: ServerStatus,
    pub ui_tx: Option<mpsc::Sender<UiCommand>>,
    pub mac_resolver: Arc<dyn MacResolver>,
    /// Address the paired phone now uses, waiting for the user to trust it.
    pub unrecognized_mac: Option<[u8; 6]>,
    /// ID of the network adapter the user chose. `None` picks one automatically.
    pub preferred_adapter: Option<String>,
    /// Usable adapters at the last network check, for the tray menu.
    pub adapters: Vec<AdapterOption>,
}

impl AppState {
    pub fn prefs(&self) -> HostPrefs {
        HostPrefs {
            notifications_enabled: self.notifications_enabled,
            max_image_kb: self.max_image_kb,
            save_to_documents: self.save_to_documents,
            audio_enabled: self.audio_enabled,
            audio_write_enabled: self.audio_write_enabled,
            allow_clipboard_history: self.allow_clipboard_history,
            preferred_adapter: self.preferred_adapter.clone(),
        }
    }

    pub fn hello(&self) -> HostHello {
        HostHello {
            app_version: APP_VERSION.into(),
            mode: self.mode.as_wire_str().into(),
            max_image_kb: self.max_image_kb,
            audio_enabled: self.audio_enabled,
            audio_write_enabled: self.audio_write_enabled,
        }
    }

    /// Text for bug reports. Holds no names, full addresses, keys or content.
    pub fn diagnostics(&self) -> String {
        let pairing = match &self.pairing {
            PairingState::Paired(_) => "paired",
            PairingState::Pending(_) => "waiting for confirmation",
            PairingState::PairingOpen(_) => "QR open",
            PairingState::Unpaired => "unpaired",
        };
        let sequence = self.pairing.session().map_or(0, |s| s.window.highest());
        [
            format!("LanClip host {APP_VERSION} (protocol {VERSION_2})"),
            format!("Server: {:?}", self.server),
            format!(
                "Address: {}/{} port {}",
                redact_ip(self.bound_ip),
                u32::from(self.netmask).count_ones(),
                self.bound_port
            ),
            format!("Pairing: {pairing}, last number {sequence}"),
            format!("New phone address: {}", self.unrecognized_mac.is_some()),
            format!("Mode: {}", self.mode.as_wire_str()),
            format!("Max image: {}", format_image_kb(self.max_image_kb)),
            format!("Save to Documents: {}", self.save_to_documents),
            format!("Clipboard history: {}", self.allow_clipboard_history),
            format!(
                "Audio: {}, with image: {}",
                self.audio_enabled, self.audio_write_enabled
            ),
            format!("Notifications: {}", self.notifications_enabled),
        ]
        .join("\r\n")
    }

    /// Single source for the tray tooltip.
    pub fn tooltip(&self) -> String {
        match self.server {
            ServerStatus::Running => {}
            ServerStatus::WaitingForNetwork => {
                return "LanClip — Waiting for network".into();
            }
            ServerStatus::Stopped => return "LanClip — Server stopped. Restart LanClip.".into(),
        }
        let mode = match self.mode {
            OperatingMode::CopyOnly => "Copy Only",
            OperatingMode::CopyAndAutoPaste => "Copy & Auto-Paste",
            OperatingMode::Disabled => "Disabled",
        };
        let pairing = match &self.pairing {
            PairingState::Paired(s) => format!("Paired: {}", s.client_name),
            PairingState::Pending(p) => format!("Confirming: {}", p.session.client_name),
            PairingState::PairingOpen(_) => "Pairing Open".into(),
            PairingState::Unpaired => "Unpaired".into(),
        };
        let audio = match (self.audio_enabled, self.audio_write_enabled) {
            (false, _) => "Off",
            (true, true) => "On+Write",
            (true, false) => "On",
        };
        let size = format_image_kb(self.max_image_kb);
        format!("LanClip — {mode} ({pairing}, Size: {size}, Audio: {audio})")
    }

    pub fn send_ui(&self, cmd: UiCommand) {
        if let Some(tx) = &self.ui_tx {
            let _ = tx.try_send(cmd);
        }
    }

    /// Pushes a regular informational toast notification only if enabled by the user.
    pub fn notify_info(&self, title: impl Into<String>, body: impl Into<String>) {
        if self.notifications_enabled {
            self.send_ui(UiCommand::NotifyInfo {
                title: title.into(),
                body: body.into(),
            });
        }
    }

    /// Pushes a high-priority security warning toast notification even when notifications are disabled.
    pub fn notify_security_warning(&self, title: impl Into<String>, body: impl Into<String>) {
        self.send_ui(UiCommand::NotifySecurityWarning {
            title: title.into(),
            body: body.into(),
        });
    }
}

pub type SharedState = Arc<RwLock<AppState>>;

/// Whether the PC can currently receive.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum ServerStatus {
    WaitingForNetwork,
    Running,
    /// The server used up its restarts.
    Stopped,
}

#[cfg(test)]
struct NoMac;

#[cfg(test)]
impl MacResolver for NoMac {
    fn resolve_peer_mac(&self, _peer: Ipv4Addr, _host: Ipv4Addr) -> Option<[u8; 6]> {
        None
    }
}

#[cfg(test)]
impl AppState {
    pub fn for_test(pairing: PairingState) -> Self {
        AppState {
            mode: OperatingMode::CopyOnly,
            pairing,
            notifications_enabled: true,
            max_image_kb: None,
            save_to_documents: false,
            allow_clipboard_history: false,
            audio_enabled: true,
            audio_write_enabled: true,
            host_name: "TEST-HOST".into(),
            bound_ip: Ipv4Addr::new(192, 168, 1, 10),
            netmask: Ipv4Addr::new(255, 255, 255, 0),
            bound_port: DEFAULT_PORT,
            server: ServerStatus::Running,
            ui_tx: None,
            mac_resolver: Arc::new(NoMac),
            unrecognized_mac: None,
            preferred_adapter: None,
            adapters: Vec::new(),
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn diagnostics_leave_out_names_and_addresses() {
        let mut session = SessionState::for_test([1; 16], [2; 32], Some([0xAB; 6]));
        session.client_name = "Private Phone".into();
        let text = AppState::for_test(PairingState::Paired(session)).diagnostics();
        assert!(text.contains("paired") && text.contains("*.*.*.10/24"));
        for secret in ["Private Phone", "TEST-HOST", "192.168", "AB:AB", "abab"] {
            assert!(!text.contains(secret), "{secret}");
        }
    }

    #[test]
    fn tooltip_reports_a_stopped_server_over_everything_else() {
        let mut st = AppState::for_test(PairingState::Unpaired);
        assert_eq!(
            st.tooltip(),
            "LanClip — Copy Only (Unpaired, Size: Original, Audio: On+Write)"
        );
        st.server = ServerStatus::WaitingForNetwork;
        assert!(st.tooltip().contains("Waiting for network"));
        st.server = ServerStatus::Stopped;
        assert!(st.tooltip().contains("Server stopped"));
    }

    #[test]
    fn image_slider_tick_roundtrips_cleanly() {
        assert_eq!(slider_tick_to_kb(0), Some(50));
        assert_eq!(slider_tick_to_kb(50), Some(250));
        assert_eq!(slider_tick_to_kb(60), Some(500));
        assert_eq!(slider_tick_to_kb(80), Some(1000));
        assert_eq!(slider_tick_to_kb(90), Some(2000));
        assert_eq!(slider_tick_to_kb(100), None);

        for tick in 0..=SLIDER_MAX_TICK {
            let kb = slider_tick_to_kb(tick);
            assert_eq!(kb_to_slider_tick(kb), tick);
        }
        assert_eq!(format_image_kb(Some(50)), "50 KB");
        assert_eq!(format_image_kb(None), "Original");
    }
}
