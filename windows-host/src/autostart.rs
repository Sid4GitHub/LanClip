//! "Start with Windows". The registry is the only record of the setting, and `scripts/install.ps1`
//! uses the same value.

use anyhow::{anyhow, Result};
use windows::core::{w, PCWSTR};
use windows::Win32::Foundation::{ERROR_FILE_NOT_FOUND, ERROR_SUCCESS};
use windows::Win32::System::Registry::{
    RegCloseKey, RegCreateKeyExW, RegDeleteValueW, RegGetValueW, RegSetValueExW, HKEY,
    HKEY_CURRENT_USER, KEY_WRITE, REG_OPTION_NON_VOLATILE, REG_SZ, RRF_RT_REG_SZ,
};

const RUN_KEY: PCWSTR = w!("Software\\Microsoft\\Windows\\CurrentVersion\\Run");
const VALUE_NAME: PCWSTR = w!("LanClip");

fn command_for_this_exe() -> Result<String> {
    Ok(format!("\"{}\"", std::env::current_exe()?.display()))
}

/// Windows paths ignore case, and the quotes are optional.
fn same_command(a: &str, b: &str) -> bool {
    let path = |command: &str| command.trim().trim_matches('"').to_lowercase();
    path(a) == path(b)
}

fn read_command() -> Option<String> {
    let mut buf = [0u16; 1024];
    let mut bytes = std::mem::size_of_val(&buf) as u32;
    let status = unsafe {
        RegGetValueW(
            HKEY_CURRENT_USER,
            RUN_KEY,
            VALUE_NAME,
            RRF_RT_REG_SZ,
            None,
            Some(buf.as_mut_ptr().cast()),
            Some(&mut bytes),
        )
    };
    if status != ERROR_SUCCESS {
        return None;
    }
    let len = buf.iter().position(|&unit| unit == 0)?;
    Some(String::from_utf16_lossy(&buf[..len]))
}

/// True if Windows is set to start this executable, not another copy of it.
pub fn is_enabled() -> bool {
    match (read_command(), command_for_this_exe()) {
        (Some(saved), Ok(own)) => same_command(&saved, &own),
        _ => false,
    }
}

pub fn set_enabled(enabled: bool) -> Result<()> {
    let command = command_for_this_exe()?;
    unsafe {
        let mut key = HKEY::default();
        let opened = RegCreateKeyExW(
            HKEY_CURRENT_USER,
            RUN_KEY,
            0,
            None,
            REG_OPTION_NON_VOLATILE,
            KEY_WRITE,
            None,
            &mut key,
            None,
        );
        if opened.is_err() {
            return Err(anyhow!("Could not open the Run key: {opened:?}"));
        }
        let status = if enabled {
            let data: Vec<u8> = command
                .encode_utf16()
                .chain([0])
                .flat_map(u16::to_le_bytes)
                .collect();
            RegSetValueExW(key, VALUE_NAME, 0, REG_SZ, Some(&data))
        } else {
            match RegDeleteValueW(key, VALUE_NAME) {
                ERROR_FILE_NOT_FOUND => ERROR_SUCCESS,
                other => other,
            }
        };
        let _ = RegCloseKey(key);
        if status.is_err() {
            return Err(anyhow!("Could not change the Run value: {status:?}"));
        }
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn commands_match_without_regard_to_case_or_quotes() {
        let installed = "\"C:\\Users\\me\\LanClip\\lanclip-host.exe\"";
        assert!(same_command(
            installed,
            "c:\\users\\me\\lanclip\\LANCLIP-HOST.EXE"
        ));
        assert!(!same_command(installed, "\"D:\\other\\lanclip-host.exe\""));
    }
}
