use anyhow::{anyhow, Result};
use windows::core::{HSTRING, PCWSTR};
use windows::Data::Xml::Dom::XmlDocument;
use windows::Win32::System::Registry::{
    RegCloseKey, RegCreateKeyExW, RegSetValueExW, HKEY, HKEY_CURRENT_USER, KEY_WRITE,
    REG_OPTION_NON_VOLATILE, REG_SZ,
};
use windows::Win32::UI::Shell::SetCurrentProcessExplicitAppUserModelID;
use windows::UI::Notifications::{ToastNotification, ToastNotificationManager};

use crate::persistence::app_data_dir;

const APP_AUMID: &str = "LanClip.Host";
const APP_DISPLAY_NAME: &str = "LanClip";
const AUMID_REG_SUBKEY: &str = "Software\\Classes\\AppUserModelId\\LanClip.Host";
const EMBEDDED_TOAST_ICON: &[u8] = include_bytes!("../assets/lanclip_icon_256.png");

fn to_wide_null(s: &str) -> Vec<u16> {
    s.encode_utf16().chain(std::iter::once(0)).collect()
}

fn ensure_toast_icon_file() -> Option<String> {
    let dir = app_data_dir().ok()?;
    let icon_path = dir.join("lanclip_icon.png");
    let needs_write = match std::fs::read(&icon_path) {
        Ok(existing) => existing.as_slice() != EMBEDDED_TOAST_ICON,
        Err(_) => true,
    };
    if needs_write {
        let _ = std::fs::write(&icon_path, EMBEDDED_TOAST_ICON);
    }
    Some(icon_path.to_string_lossy().into_owned())
}

/// Registers HKCU AUMID metadata (DisplayName + IconUri) and binds the process AUMID
/// so unpackaged Win32 binaries push branded Windows 10/11 Toast notifications.
pub fn init_notifications() -> Result<()> {
    let aumid_w = to_wide_null(APP_AUMID);
    let icon_path = ensure_toast_icon_file();

    unsafe {
        SetCurrentProcessExplicitAppUserModelID(PCWSTR(aumid_w.as_ptr()))
            .map_err(|e| anyhow!("SetCurrentProcessExplicitAppUserModelID failed: {e}"))?;

        let subkey_w = to_wide_null(AUMID_REG_SUBKEY);
        let mut hkey = HKEY::default();
        let status = RegCreateKeyExW(
            HKEY_CURRENT_USER,
            PCWSTR(subkey_w.as_ptr()),
            0,
            None,
            REG_OPTION_NON_VOLATILE,
            KEY_WRITE,
            None,
            &mut hkey,
            None,
        );
        if status.is_err() {
            return Err(anyhow!("RegCreateKeyExW failed: {:?}", status));
        }

        let val_name_w = to_wide_null("DisplayName");
        let val_data_w = to_wide_null(APP_DISPLAY_NAME);
        let byte_slice = std::slice::from_raw_parts(
            val_data_w.as_ptr() as *const u8,
            val_data_w.len() * std::mem::size_of::<u16>(),
        );
        let set_res = RegSetValueExW(
            hkey,
            PCWSTR(val_name_w.as_ptr()),
            0,
            REG_SZ,
            Some(byte_slice),
        );

        if let Some(icon_str) = &icon_path {
            let icon_val_w = to_wide_null("IconUri");
            let icon_data_w = to_wide_null(icon_str);
            let icon_bytes = std::slice::from_raw_parts(
                icon_data_w.as_ptr() as *const u8,
                icon_data_w.len() * std::mem::size_of::<u16>(),
            );
            let _ = RegSetValueExW(
                hkey,
                PCWSTR(icon_val_w.as_ptr()),
                0,
                REG_SZ,
                Some(icon_bytes),
            );
        }

        let _ = RegCloseKey(hkey);
        if set_res.is_err() {
            return Err(anyhow!("RegSetValueExW failed: {:?}", set_res));
        }
    }
    Ok(())
}

fn escape_xml(input: &str) -> String {
    let mut out = String::with_capacity(input.len());
    for ch in input.chars() {
        match ch {
            '&' => out.push_str("&amp;"),
            '<' => out.push_str("&lt;"),
            '>' => out.push_str("&gt;"),
            '"' => out.push_str("&quot;"),
            '\'' => out.push_str("&apos;"),
            _ => out.push(ch),
        }
    }
    out
}

pub fn show_toast(title: &str, body: &str, is_warning: bool) {
    let prefix = if is_warning { "⚠ " } else { "" };
    let scenario = if is_warning {
        " scenario=\"urgent\""
    } else {
        ""
    };
    let xml = format!(
        "<toast{scenario}><visual><binding template=\"ToastGeneric\"><text>{}{}</text><text>{}</text></binding></visual></toast>",
        prefix,
        escape_xml(title),
        escape_xml(body)
    );

    let res = (|| -> windows::core::Result<()> {
        let doc = XmlDocument::new()?;
        doc.LoadXml(&HSTRING::from(xml))?;
        let notifier =
            ToastNotificationManager::CreateToastNotifierWithId(&HSTRING::from(APP_AUMID))?;
        let toast = ToastNotification::CreateToastNotification(&doc)?;
        notifier.Show(&toast)?;
        Ok(())
    })();

    if let Err(err) = res {
        tracing::warn!(error = %err, "Failed to dispatch Windows Toast notification");
    }
}
