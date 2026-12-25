use std::fs;
use std::io::Write;
use std::path::PathBuf;

use anyhow::{anyhow, Context, Result};
use base64::engine::general_purpose::URL_SAFE_NO_PAD;
use base64::Engine;
use serde::{Deserialize, Serialize};
use windows::core::PCWSTR;
use windows::Win32::Foundation::{LocalFree, HLOCAL};
use windows::Win32::Security::Cryptography::{
    CryptProtectData, CryptUnprotectData, CRYPTPROTECT_UI_FORBIDDEN, CRYPT_INTEGER_BLOB,
};
use zeroize::Zeroizing;

use crate::session_keys::{EpochKeys, Ratchet, ReplayWindow, VERSION_2};
use crate::state::{clamp_image_kb, SessionState};

const APP_DIR_NAME: &str = "LanClip";
const SESSION_FILE_NAME: &str = "session.bin";
const PREFS_FILE_NAME: &str = "prefs.json";

/// Everything at or below `last_seq_num` is refused after a restart, so the previous epoch's
/// keys are not needed and are not written.
#[derive(Serialize, Deserialize)]
struct SessionDiskRecord {
    v: u8,
    sid_b64: String,
    epoch: u64,
    k_c2s_b64: String,
    k_s2c_b64: String,
    next_chain_b64: String,
    discovery_b64: String,
    last_seq_num: u64,
    client_name: String,
    port: u16,
    paired_mac_b64: Option<String>,
    confirmed: bool,
}

#[derive(Deserialize)]
struct RecordVersion {
    /// Version 1 files have no such field.
    #[serde(default)]
    v: u8,
}

/// The saved pairing was made by a LanClip version that used another protocol.
#[derive(Debug, thiserror::Error)]
#[error("saved session uses an older LanClip protocol")]
pub struct OutdatedSession;
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct HostPrefs {
    pub notifications_enabled: bool,
    #[serde(default)]
    pub max_image_kb: Option<u32>,
    #[serde(default)]
    pub save_to_documents: bool,
    #[serde(default)]
    pub audio_enabled: bool,
    #[serde(default)]
    pub audio_write_enabled: bool,
    #[serde(default)]
    pub allow_clipboard_history: bool,
    /// Windows' ID for the chosen network adapter. Its IP address may change.
    #[serde(default)]
    pub preferred_adapter: Option<String>,
}

impl Default for HostPrefs {
    fn default() -> Self {
        Self {
            notifications_enabled: true,
            max_image_kb: None,
            save_to_documents: false,
            audio_enabled: false,
            audio_write_enabled: false,
            allow_clipboard_history: false,
            preferred_adapter: None,
        }
    }
}

pub fn app_data_dir() -> Result<PathBuf> {
    let base = std::env::var_os("LOCALAPPDATA")
        .map(PathBuf::from)
        .ok_or_else(|| anyhow!("LOCALAPPDATA environment variable is not set"))?;
    let dir = base.join(APP_DIR_NAME);
    if !dir.exists() {
        fs::create_dir_all(&dir).context("Failed to create %LOCALAPPDATA%\\LanClip")?;
    }
    Ok(dir)
}

fn session_file_path() -> Result<PathBuf> {
    Ok(app_data_dir()?.join(SESSION_FILE_NAME))
}

fn prefs_file_path() -> Result<PathBuf> {
    Ok(app_data_dir()?.join(PREFS_FILE_NAME))
}

pub fn dpapi_protect(plaintext: &[u8]) -> Result<Vec<u8>> {
    let in_blob = CRYPT_INTEGER_BLOB {
        cbData: plaintext.len() as u32,
        pbData: plaintext.as_ptr() as *mut u8,
    };
    let mut out_blob = CRYPT_INTEGER_BLOB::default();
    unsafe {
        CryptProtectData(
            &in_blob,
            PCWSTR::null(),
            None,
            None,
            None,
            CRYPTPROTECT_UI_FORBIDDEN,
            &mut out_blob,
        )
        .map_err(|e| anyhow!("CryptProtectData failed: {e}"))?;

        let slice = std::slice::from_raw_parts(out_blob.pbData, out_blob.cbData as usize);
        let protected = slice.to_vec();
        let _ = LocalFree(HLOCAL(out_blob.pbData as *mut _));
        Ok(protected)
    }
}

pub fn dpapi_unprotect(ciphertext: &[u8]) -> Result<Zeroizing<Vec<u8>>> {
    let in_blob = CRYPT_INTEGER_BLOB {
        cbData: ciphertext.len() as u32,
        pbData: ciphertext.as_ptr() as *mut u8,
    };
    let mut out_blob = CRYPT_INTEGER_BLOB::default();
    unsafe {
        CryptUnprotectData(
            &in_blob,
            None,
            None,
            None,
            None,
            CRYPTPROTECT_UI_FORBIDDEN,
            &mut out_blob,
        )
        .map_err(|e| anyhow!("CryptUnprotectData failed: {e}"))?;

        let slice = std::slice::from_raw_parts(out_blob.pbData, out_blob.cbData as usize);
        let mut plain = Zeroizing::new(slice.to_vec());
        // Zero Windows-allocated plaintext buffer before LocalFree.
        std::ptr::write_bytes(out_blob.pbData, 0, out_blob.cbData as usize);
        let _ = LocalFree(HLOCAL(out_blob.pbData as *mut _));
        plain.shrink_to_fit();
        Ok(plain)
    }
}

fn write_atomic(target: &PathBuf, bytes: &[u8]) -> Result<()> {
    let tmp = target.with_extension("tmp");
    let mut file = fs::File::create(&tmp).context("Failed to create temporary persistence file")?;
    file.write_all(bytes)
        .context("Failed to write temporary persistence file")?;
    // Without this a power cut can leave the renamed file empty.
    file.sync_all()
        .context("Failed to flush temporary persistence file")?;
    drop(file);
    fs::rename(&tmp, target).context("Failed to atomically replace persistence file")?;
    Ok(())
}

fn encode_session(session: &SessionState) -> Result<Zeroizing<Vec<u8>>> {
    let record = SessionDiskRecord {
        v: VERSION_2,
        sid_b64: URL_SAFE_NO_PAD.encode(session.sid),
        epoch: session.ratchet.epoch,
        k_c2s_b64: URL_SAFE_NO_PAD.encode(*session.ratchet.current.c2s),
        k_s2c_b64: URL_SAFE_NO_PAD.encode(*session.ratchet.current.s2c),
        next_chain_b64: URL_SAFE_NO_PAD.encode(*session.ratchet.next_chain),
        discovery_b64: URL_SAFE_NO_PAD.encode(*session.discovery_key),
        last_seq_num: session.window.highest(),
        client_name: session.client_name.clone(),
        port: session.port,
        paired_mac_b64: session.paired_mac.map(|m| URL_SAFE_NO_PAD.encode(m)),
        confirmed: session.confirmed,
    };
    Ok(Zeroizing::new(serde_json::to_vec(&record)?))
}

fn decode_session(plain: &[u8]) -> Result<SessionState> {
    let version: RecordVersion =
        serde_json::from_slice(plain).context("Failed to parse unsealed session.bin")?;
    if version.v != VERSION_2 {
        return Err(OutdatedSession.into());
    }
    let record: SessionDiskRecord =
        serde_json::from_slice(plain).context("Failed to parse unsealed session.bin")?;

    fn bytes<const N: usize>(b64: &str, name: &str) -> Result<[u8; N]> {
        URL_SAFE_NO_PAD
            .decode(b64)?
            .try_into()
            .map_err(|_| anyhow!("Invalid persisted {name} length"))
    }
    let key = |b64: &str, name: &str| bytes::<32>(b64, name).map(Zeroizing::new);

    Ok(SessionState {
        sid: bytes(&record.sid_b64, "sid")?,
        ratchet: Ratchet {
            epoch: record.epoch,
            current: EpochKeys {
                c2s: key(&record.k_c2s_b64, "k_c2s")?,
                s2c: key(&record.k_s2c_b64, "k_s2c")?,
            },
            next_chain: key(&record.next_chain_b64, "chain")?,
            previous: None,
        },
        discovery_key: key(&record.discovery_b64, "discovery key")?,
        window: ReplayWindow::starting_after(record.last_seq_num),
        client_name: record.client_name,
        port: record.port,
        paired_mac: record
            .paired_mac_b64
            .map(|b64| bytes(&b64, "MAC"))
            .transpose()?,
        confirmed: record.confirmed,
    })
}

fn save_session(session: &SessionState) -> Result<()> {
    let sealed = dpapi_protect(&encode_session(session)?)?;
    write_atomic(&session_file_path()?, &sealed)
}

fn load_session() -> Result<Option<SessionState>> {
    let path = session_file_path()?;
    if !path.exists() {
        return Ok(None);
    }
    let sealed = fs::read(&path).context("Failed to read session.bin")?;
    decode_session(&dpapi_unprotect(&sealed)?).map(Some)
}

fn delete_session() -> Result<()> {
    let path = session_file_path()?;
    if path.exists() {
        fs::remove_file(path).context("Failed to delete session.bin")?;
    }
    Ok(())
}

/// Storage for the single paired session. Injected so tests never touch the real app-data file.
pub trait SessionBackend: Send + Sync {
    fn save(&self, session: &SessionState) -> Result<()>;
    fn load(&self) -> Result<Option<SessionState>>;
    fn delete(&self) -> Result<()>;
}

/// Production backend: `%LOCALAPPDATA%\LanClip\session.bin`, sealed with DPAPI.
pub struct DpapiSessionBackend;

impl SessionBackend for DpapiSessionBackend {
    fn save(&self, session: &SessionState) -> Result<()> {
        save_session(session)
    }

    fn load(&self) -> Result<Option<SessionState>> {
        load_session()
    }

    fn delete(&self) -> Result<()> {
        delete_session()
    }
}

#[cfg(test)]
#[derive(Default)]
pub struct MemorySessionBackend(std::sync::Mutex<Option<SessionState>>);

#[cfg(test)]
impl SessionBackend for MemorySessionBackend {
    fn save(&self, session: &SessionState) -> Result<()> {
        *self.0.lock().unwrap() = Some(session.clone());
        Ok(())
    }

    fn load(&self) -> Result<Option<SessionState>> {
        Ok(self.0.lock().unwrap().clone())
    }

    fn delete(&self) -> Result<()> {
        *self.0.lock().unwrap() = None;
        Ok(())
    }
}

#[cfg(test)]
pub struct FailingSessionBackend;

#[cfg(test)]
impl SessionBackend for FailingSessionBackend {
    fn save(&self, _session: &SessionState) -> Result<()> {
        Err(anyhow!("simulated save failure"))
    }

    fn load(&self) -> Result<Option<SessionState>> {
        Err(anyhow!("simulated load failure"))
    }

    fn delete(&self) -> Result<()> {
        Err(anyhow!("simulated delete failure"))
    }
}

pub fn load_prefs() -> HostPrefs {
    let Ok(path) = prefs_file_path() else {
        return HostPrefs::default();
    };
    if !path.exists() {
        return HostPrefs::default();
    }
    let mut prefs = fs::read(&path)
        .ok()
        .and_then(|bytes| serde_json::from_slice::<HostPrefs>(&bytes).ok())
        .unwrap_or_default();
    prefs.max_image_kb = clamp_image_kb(prefs.max_image_kb);
    prefs
}

pub fn save_prefs(prefs: &HostPrefs) -> Result<()> {
    let json = serde_json::to_vec_pretty(prefs)?;
    write_atomic(&prefs_file_path()?, &json)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn sample_session(seq: u64) -> SessionState {
        let mut session = SessionState::for_test([1; 16], [2; 32], Some([1, 2, 3, 4, 5, 6]));
        assert!(session.window.accept(seq));
        session.ratchet.commit(seq);
        session
    }

    #[test]
    fn session_record_roundtrips_and_restart_refuses_used_numbers() {
        let session = sample_session(300);
        let loaded = decode_session(&encode_session(&session).unwrap()).unwrap();
        assert_eq!(loaded.sid, session.sid);
        assert_eq!(loaded.ratchet.epoch, 1);
        assert_eq!(*loaded.ratchet.current.c2s, *session.ratchet.current.c2s);
        assert_eq!(*loaded.ratchet.next_chain, *session.ratchet.next_chain);
        assert_eq!(loaded.paired_mac, session.paired_mac);
        // 299 was never seen, but after a restart that can no longer be known.
        assert!(session.window.is_fresh(299));
        assert!(!loaded.window.is_fresh(299));
        assert!(loaded.window.is_fresh(301));
    }

    #[test]
    fn version_1_session_is_reported_as_outdated() {
        let v1 = br#"{"sid_b64":"x","k_c2s_b64":"x","k_s2c_b64":"x","last_seq_num":4,"client_name":"Pixel","port":54821,"paired_mac_b64":null}"#;
        let err = decode_session(v1).err().unwrap();
        assert!(err.is::<OutdatedSession>());
    }

    #[test]
    fn memory_backend_roundtrips_and_failing_backend_reports_errors() {
        let mem = MemorySessionBackend::default();
        assert!(mem.load().unwrap().is_none());
        mem.save(&sample_session(7)).unwrap();
        assert_eq!(mem.load().unwrap().unwrap().window.highest(), 7);
        mem.delete().unwrap();
        assert!(mem.load().unwrap().is_none());

        let failing = FailingSessionBackend;
        assert!(failing.save(&sample_session(1)).is_err());
        assert!(failing.load().is_err());
        assert!(failing.delete().is_err());
    }

    #[test]
    fn dpapi_roundtrip() {
        let secret = b"lanclip-dpapi-test-secret-key-material";
        let sealed = dpapi_protect(secret).unwrap();
        assert_ne!(sealed.as_slice(), secret);
        let unsealed = dpapi_unprotect(&sealed).unwrap();
        assert_eq!(unsealed.as_slice(), secret);
    }

    #[test]
    fn prefs_backward_compatible_and_clamped() {
        let legacy: HostPrefs = serde_json::from_str(r#"{"notifications_enabled":false}"#).unwrap();
        assert!(!legacy.notifications_enabled);
        assert_eq!(legacy.max_image_kb, None);
        assert!(!legacy.save_to_documents);
        assert!(!legacy.audio_enabled);
        assert!(!legacy.audio_write_enabled);
        assert!(!legacy.allow_clipboard_history);
        assert_eq!(legacy.preferred_adapter, None);

        let low: HostPrefs = serde_json::from_str(
            r#"{"notifications_enabled":true,"max_image_kb":10,"save_to_documents":true,"audio_enabled":true,"audio_write_enabled":true}"#,
        )
        .unwrap();
        assert_eq!(clamp_image_kb(low.max_image_kb), Some(50));
        assert!(low.save_to_documents);
        assert!(low.audio_enabled);
        assert!(low.audio_write_enabled);

        let defaults = HostPrefs::default();
        assert!(!defaults.save_to_documents);
        assert!(!defaults.audio_enabled);
        assert!(!defaults.audio_write_enabled);
    }
}
