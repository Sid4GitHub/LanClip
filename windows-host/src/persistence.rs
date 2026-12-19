use std::fs;
use std::path::PathBuf;

use anyhow::{anyhow, Context, Result};
use base64::engine::general_purpose::URL_SAFE_NO_PAD;
use base64::Engine;
use serde::{Deserialize, Serialize};
use windows::core::PCWSTR;
use windows::Win32::Foundation::{HLOCAL, LocalFree};
use windows::Win32::Security::Cryptography::{
    CryptProtectData, CryptUnprotectData, CRYPTPROTECT_UI_FORBIDDEN, CRYPT_INTEGER_BLOB,
};
use zeroize::Zeroizing;

use crate::state::{clamp_image_kb, SessionState};

const APP_DIR_NAME: &str = "LanClip";
const SESSION_FILE_NAME: &str = "session.bin";
const PREFS_FILE_NAME: &str = "prefs.json";

#[derive(Serialize, Deserialize)]
struct SessionDiskRecord {
    sid_b64: String,
    k_c2s_b64: String,
    k_s2c_b64: String,
    last_seq_num: u64,
    client_name: String,
    port: u16,
    paired_mac_b64: Option<String>,
}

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
}

impl Default for HostPrefs {
    fn default() -> Self {
        Self {
            notifications_enabled: true,
            max_image_kb: None,
            save_to_documents: false,
            audio_enabled: false,
            audio_write_enabled: false,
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
    fs::write(&tmp, bytes).context("Failed to write temporary persistence file")?;
    fs::rename(&tmp, target).context("Failed to atomically replace persistence file")?;
    Ok(())
}

pub fn save_session(session: &SessionState) -> Result<()> {
    let record = SessionDiskRecord {
        sid_b64: URL_SAFE_NO_PAD.encode(session.sid),
        k_c2s_b64: URL_SAFE_NO_PAD.encode(&*session.k_c2s),
        k_s2c_b64: URL_SAFE_NO_PAD.encode(&*session.k_s2c),
        last_seq_num: session.last_seq_num,
        client_name: session.client_name.clone(),
        port: session.port,
        paired_mac_b64: session.paired_mac.map(|m| URL_SAFE_NO_PAD.encode(m)),
    };
    let json = Zeroizing::new(serde_json::to_vec(&record)?);
    let sealed = dpapi_protect(&json)?;
    write_atomic(&session_file_path()?, &sealed)
}

pub fn load_session() -> Result<Option<SessionState>> {
    let path = session_file_path()?;
    if !path.exists() {
        return Ok(None);
    }
    let sealed = fs::read(&path).context("Failed to read session.bin")?;
    let plain = dpapi_unprotect(&sealed)?;
    let record: SessionDiskRecord =
        serde_json::from_slice(&plain).context("Failed to parse unsealed session.bin")?;

    let sid: [u8; 16] = URL_SAFE_NO_PAD
        .decode(&record.sid_b64)?
        .try_into()
        .map_err(|_| anyhow!("Invalid persisted sid length"))?;
    let k_c2s: [u8; 32] = URL_SAFE_NO_PAD
        .decode(&record.k_c2s_b64)?
        .try_into()
        .map_err(|_| anyhow!("Invalid persisted k_c2s length"))?;
    let k_s2c: [u8; 32] = URL_SAFE_NO_PAD
        .decode(&record.k_s2c_b64)?
        .try_into()
        .map_err(|_| anyhow!("Invalid persisted k_s2c length"))?;

    let paired_mac = match record.paired_mac_b64 {
        Some(b64) => {
            let mac: [u8; 6] = URL_SAFE_NO_PAD
                .decode(&b64)?
                .try_into()
                .map_err(|_| anyhow!("Invalid persisted MAC length"))?;
            Some(mac)
        }
        None => None,
    };

    Ok(Some(SessionState {
        sid,
        k_c2s: Zeroizing::new(k_c2s),
        k_s2c: Zeroizing::new(k_s2c),
        last_seq_num: record.last_seq_num,
        client_name: record.client_name,
        port: record.port,
        paired_mac,
    }))
}

pub fn delete_session() -> Result<()> {
    let path = session_file_path()?;
    if path.exists() {
        fs::remove_file(path).context("Failed to delete session.bin")?;
    }
    Ok(())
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
