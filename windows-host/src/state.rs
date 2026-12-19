use std::net::Ipv4Addr;
use std::sync::Arc;
use std::time::Instant;

use ml_kem::kem::DecapsulationKey;
use ml_kem::MlKem768Params;
use serde::{Deserialize, Serialize};
use tokio::sync::{mpsc, RwLock};
use x25519_dalek::StaticSecret;
use zeroize::{Zeroize, ZeroizeOnDrop, Zeroizing};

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
    pub k_c2s: Zeroizing<[u8; 32]>,
    pub k_s2c: Zeroizing<[u8; 32]>,
    pub last_seq_num: u64,
    pub client_name: String,
    pub port: u16,
    /// 6-byte hardware MAC address of the paired client resolved via ARP at pairing time.
    pub paired_mac: Option<[u8; 6]>,
}

impl Drop for SessionState {
    fn drop(&mut self) {
        self.sid.zeroize();
        self.last_seq_num = 0;
        if let Some(mac) = &mut self.paired_mac {
            mac.zeroize();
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

pub enum PairingState {
    Unpaired,
    PairingOpen(EphemeralPairing),
    Paired(SessionState),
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

use crate::persistence::HostPrefs;

pub struct AppState {
    pub mode: OperatingMode,
    pub pairing: PairingState,
    pub notifications_enabled: bool,
    pub max_image_kb: Option<u32>,
    pub save_to_documents: bool,
    pub audio_enabled: bool,
    pub audio_write_enabled: bool,
    pub host_name: String,
    pub bound_ip: Ipv4Addr,
    pub netmask: Ipv4Addr,
    pub bound_port: u16,
    pub ui_tx: Option<mpsc::Sender<UiCommand>>,
    pub mac_resolver: Arc<dyn MacResolver>,
}

impl AppState {
    pub fn prefs(&self) -> HostPrefs {
        HostPrefs {
            notifications_enabled: self.notifications_enabled,
            max_image_kb: self.max_image_kb,
            save_to_documents: self.save_to_documents,
            audio_enabled: self.audio_enabled,
            audio_write_enabled: self.audio_write_enabled,
        }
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

pub fn format_mac(mac: &[u8; 6]) -> String {
    format!(
        "{:02X}:{:02X}:{:02X}:{:02X}:{:02X}:{:02X}",
        mac[0], mac[1], mac[2], mac[3], mac[4], mac[5]
    )
}

#[cfg(test)]
mod tests {
    use super::*;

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
