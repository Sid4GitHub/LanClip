//! Allows one LanClip host per Windows user, so two copies never share one session file.

use windows::core::{HSTRING, PCWSTR};
use windows::Win32::Foundation::{CloseHandle, GetLastError, ERROR_ALREADY_EXISTS, HANDLE};
use windows::Win32::System::Threading::CreateMutexW;

/// Holds the named mutex. Windows releases it if the process dies.
pub struct InstanceGuard(HANDLE);

impl Drop for InstanceGuard {
    fn drop(&mut self) {
        unsafe {
            let _ = CloseHandle(self.0);
        }
    }
}

/// The global namespace also covers the same user signed in through Remote Desktop.
pub fn mutex_name() -> String {
    let part = |key: &str| std::env::var(key).unwrap_or_default();
    let user: String = format!("{}-{}", part("USERDOMAIN"), part("USERNAME"))
        .chars()
        .map(|c| if c == '\\' { '_' } else { c })
        .collect();
    format!("Global\\LanClipHost-{user}")
}

/// Returns `None` when another copy already holds `name`.
pub fn acquire(name: &str) -> windows::core::Result<Option<InstanceGuard>> {
    let wide = HSTRING::from(name);
    unsafe {
        let handle = CreateMutexW(None, false, PCWSTR(wide.as_ptr()))?;
        let already_running = GetLastError() == ERROR_ALREADY_EXISTS;
        let guard = InstanceGuard(handle);
        Ok((!already_running).then_some(guard))
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn second_acquire_is_refused_until_the_first_is_dropped() {
        let name = format!("Local\\LanClipTest-{}", std::process::id());
        let first = acquire(&name).unwrap();
        assert!(first.is_some());
        assert!(acquire(&name).unwrap().is_none());
        drop(first);
        assert!(acquire(&name).unwrap().is_some());
    }
}
