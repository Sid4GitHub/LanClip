use std::cell::RefCell;
use std::rc::Rc;
use std::sync::Arc;

use anyhow::{anyhow, Result};
use tokio::sync::mpsc;
use tray_icon::menu::{
    CheckMenuItem, Menu, MenuEvent, MenuId, MenuItem, PredefinedMenuItem, Submenu,
};
use tray_icon::{Icon, MouseButton, MouseButtonState, TrayIconBuilder, TrayIconEvent};
use windows::core::w;
use windows::Win32::Foundation::{HWND, LPARAM, LRESULT, WPARAM};
use windows::Win32::System::Com::{CoInitializeEx, CoUninitialize, COINIT_APARTMENTTHREADED};
use windows::Win32::System::LibraryLoader::GetModuleHandleW;
use windows::Win32::UI::WindowsAndMessaging::{
    CreateWindowExW, DefWindowProcW, DispatchMessageW, FindWindowExW, GetMessageW, PostMessageW,
    PostQuitMessage, RegisterClassW, TranslateMessage, HWND_MESSAGE, MSG, WINDOW_EX_STYLE,
    WINDOW_STYLE, WM_APP, WM_KEYDOWN, WNDCLASSW,
};

use crate::autostart;
use crate::clipboard::{write_clipboard, Patience};
use crate::crypto::{build_qr_payload, generate_ephemeral_pairing, PAIRING_TTL_SECS};
use crate::groq_client::is_groq_key_configured;
use crate::net_service;
use crate::network::AdapterOption;
use crate::notify::{init_notifications, show_toast};
use crate::persistence::{app_data_dir, save_prefs};
use crate::qr_window::{close_qr_popup, show_qr_popup};
use crate::security::RateLimiter;
use crate::server::{trust_new_address, unpair_device, unpair_from_tray};
use crate::session_store::SessionStore;
use crate::size_slider_window::{
    bring_size_slider_to_front, close_size_slider_popup, show_size_slider_popup,
};
use crate::state::{
    format_image_kb, OperatingMode, PairingState, ServerStatus, SharedState, UiCommand,
};

const WM_APP_UI_WAKE: u32 = WM_APP + 1;
const WM_APP_MENU_WAKE: u32 = WM_APP + 2;
const WM_APP_TRAY_WAKE: u32 = WM_APP + 3;
const WM_APP_ALREADY_RUNNING: u32 = WM_APP + 4;

const EMBEDDED_TRAY_PNG: &[u8] = include_bytes!("../assets/lanclip_tray.png");

fn build_embedded_icon() -> Result<Icon> {
    let img = image::load_from_memory_with_format(EMBEDDED_TRAY_PNG, image::ImageFormat::Png)
        .map_err(|e| anyhow!("Failed to decode embedded tray PNG: {e}"))?;
    let rgba = img.to_rgba8();
    let (w, h) = rgba.dimensions();
    Icon::from_rgba(rgba.into_raw(), w, h)
        .map_err(|e| anyhow!("Failed to create tray icon from RGBA: {e}"))
}

pub fn create_wake_window() -> Result<HWND> {
    unsafe {
        let hinst = GetModuleHandleW(None)?;
        let cls = w!("LanClipWakeWindow");
        let wc = WNDCLASSW {
            lpfnWndProc: Some(wake_wnd_proc),
            hInstance: hinst.into(),
            lpszClassName: cls,
            ..Default::default()
        };
        RegisterClassW(&wc);
        let hwnd = CreateWindowExW(
            WINDOW_EX_STYLE(0),
            cls,
            w!("LanClipWake"),
            WINDOW_STYLE(0),
            0,
            0,
            0,
            0,
            HWND_MESSAGE,
            None,
            hinst,
            None,
        )?;
        Ok(hwnd)
    }
}

unsafe extern "system" fn wake_wnd_proc(
    hwnd: HWND,
    msg: u32,
    wparam: WPARAM,
    lparam: LPARAM,
) -> LRESULT {
    DefWindowProcW(hwnd, msg, wparam, lparam)
}

pub fn post_wake(hwnd: HWND) {
    unsafe {
        let _ = PostMessageW(hwnd, WM_APP_UI_WAKE, WPARAM(0), LPARAM(0));
    }
}

/// Asks the copy that is already running to tell the user where it is.
pub fn notify_running_instance() {
    unsafe {
        if let Ok(hwnd) = FindWindowExW(HWND_MESSAGE, None, w!("LanClipWakeWindow"), None) {
            let _ = PostMessageW(hwnd, WM_APP_ALREADY_RUNNING, WPARAM(0), LPARAM(0));
        }
    }
}

#[derive(Debug, PartialEq, Eq)]
enum SliderAction {
    Open,
    Close,
    BringToFront(HWND),
}

/// A left click on the icon toggles the slider; the menu entry only ever shows it.
fn slider_action(existing: Option<HWND>, toggle_if_open: bool) -> SliderAction {
    match existing {
        None => SliderAction::Open,
        Some(_) if toggle_if_open => SliderAction::Close,
        Some(hwnd) => SliderAction::BringToFront(hwnd),
    }
}

/// One entry of the Network submenu.
#[derive(Debug, Clone, PartialEq, Eq)]
struct NetworkEntry {
    label: String,
    checked: bool,
    /// Adapter to prefer when clicked. `None` is automatic.
    adapter: Option<String>,
    enabled: bool,
}

fn network_entries(adapters: &[AdapterOption], preferred: Option<&str>) -> Vec<NetworkEntry> {
    let mut entries = vec![NetworkEntry {
        label: "Automatic".into(),
        checked: preferred.is_none(),
        adapter: None,
        enabled: true,
    }];
    for adapter in adapters {
        if entries
            .iter()
            .any(|e| e.adapter.as_ref() == Some(&adapter.id))
        {
            continue;
        }
        entries.push(NetworkEntry {
            // A single & would underline the next letter instead of being shown.
            label: format!("{} ({})", adapter.name.replace('&', "&&"), adapter.ip),
            checked: preferred == Some(adapter.id.as_str()),
            adapter: Some(adapter.id.clone()),
            enabled: true,
        });
    }
    if preferred.is_some() && !entries.iter().any(|e| e.checked) {
        entries.push(NetworkEntry {
            label: "Chosen network is not connected".into(),
            checked: true,
            adapter: preferred.map(Into::into),
            enabled: false,
        });
    }
    entries
}

/// The Network submenu. Rebuilt only when its content changes.
struct NetworkMenu {
    submenu: Submenu,
    shown: RefCell<Vec<(NetworkEntry, CheckMenuItem)>>,
}

impl NetworkMenu {
    fn new() -> Self {
        Self {
            submenu: Submenu::new("Network", true),
            shown: RefCell::default(),
        }
    }

    fn refresh(&self, adapters: &[AdapterOption], preferred: Option<&str>) {
        let entries = network_entries(adapters, preferred);
        let mut shown = self.shown.borrow_mut();
        if shown.iter().map(|(entry, _)| entry).eq(&entries) {
            // Windows ticks a clicked entry by itself, so put the marks back in order.
            for (entry, item) in shown.iter() {
                item.set_checked(entry.checked);
            }
            return;
        }
        for (_, item) in shown.drain(..) {
            let _ = self.submenu.remove(&item);
        }
        for entry in entries {
            let item = CheckMenuItem::new(&entry.label, entry.enabled, entry.checked, None);
            if let Err(err) = self.submenu.append(&item) {
                tracing::warn!(error = %err, "Failed to add a network to the menu");
                continue;
            }
            shown.push((entry, item));
        }
    }

    /// The adapter choice behind a menu click, if it was one of ours.
    fn choice(&self, id: &MenuId) -> Option<Option<String>> {
        self.shown
            .borrow()
            .iter()
            .find(|(_, item)| item.id() == id)
            .map(|(entry, _)| entry.adapter.clone())
    }
}

pub fn run_tray_loop(
    state: SharedState,
    mut ui_rx: mpsc::Receiver<UiCommand>,
    wake_hwnd: HWND,
    rate_limiter: Arc<RateLimiter>,
    sessions: Arc<SessionStore>,
) -> Result<()> {
    unsafe {
        let _ = CoInitializeEx(None, COINIT_APARTMENTTHREADED);
    }
    if let Err(err) = init_notifications() {
        tracing::warn!(error = %err, "Failed to initialize Windows Toast AUMID");
    }

    let (
        initial_notif_enabled,
        initial_max_kb,
        initial_save_docs,
        initial_audio_enabled,
        initial_audio_write_enabled,
    ) = {
        let st = state.blocking_read();
        (
            st.notifications_enabled,
            st.max_image_kb,
            st.save_to_documents,
            st.audio_enabled,
            st.audio_write_enabled,
        )
    };

    let menu = Menu::new();
    let mode_copy = CheckMenuItem::new("Copy Only (Default)", true, true, None);
    let mode_paste = CheckMenuItem::new("Copy & Auto-Paste", true, false, None);
    let mode_disabled = CheckMenuItem::new("Disabled", true, false, None);
    let size_item = MenuItem::new(
        format!("Image Size: {}...", format_image_kb(initial_max_kb)),
        true,
        None,
    );
    let toggle_save_docs = CheckMenuItem::new(
        "Save Images to Documents\\LanClip",
        true,
        initial_save_docs,
        None,
    );
    let toggle_history = CheckMenuItem::new(
        "Allow Clipboard History",
        true,
        state.blocking_read().allow_clipboard_history,
        None,
    );
    let toggle_audio = CheckMenuItem::new(
        "Enable Audio Transcription (Groq)",
        true,
        initial_audio_enabled,
        None,
    );
    let toggle_audio_write = CheckMenuItem::new(
        "Write Audio Text with Image",
        initial_audio_enabled,
        initial_audio_write_enabled,
        None,
    );
    let toggle_notif =
        CheckMenuItem::new("Enable Notifications", true, initial_notif_enabled, None);
    let toggle_autostart =
        CheckMenuItem::new("Start with Windows", true, autostart::is_enabled(), None);
    let network_menu = NetworkMenu::new();
    let show_qr = MenuItem::new("Show Pairing QR", true, None);
    let trust_address = MenuItem::new("Trust Phone's New Address", false, None);
    let unpair = MenuItem::new("Unpair Device", true, None);
    let open_logs = MenuItem::new("Open Log Folder", true, None);
    let copy_diagnostics = MenuItem::new("Copy Diagnostics", true, None);
    let exit_item = MenuItem::new("Exit", true, None);

    menu.append(&mode_copy)?;
    menu.append(&mode_paste)?;
    menu.append(&mode_disabled)?;
    menu.append(&PredefinedMenuItem::separator())?;
    menu.append(&size_item)?;
    menu.append(&toggle_save_docs)?;
    menu.append(&toggle_history)?;
    menu.append(&PredefinedMenuItem::separator())?;
    menu.append(&toggle_audio)?;
    menu.append(&toggle_audio_write)?;
    menu.append(&PredefinedMenuItem::separator())?;
    menu.append(&toggle_notif)?;
    menu.append(&toggle_autostart)?;
    menu.append(&network_menu.submenu)?;
    menu.append(&PredefinedMenuItem::separator())?;
    menu.append(&show_qr)?;
    menu.append(&trust_address)?;
    menu.append(&unpair)?;
    menu.append(&PredefinedMenuItem::separator())?;
    menu.append(&open_logs)?;
    menu.append(&copy_diagnostics)?;
    menu.append(&PredefinedMenuItem::separator())?;
    menu.append(&exit_item)?;

    let id_copy: MenuId = mode_copy.id().clone();
    let id_paste: MenuId = mode_paste.id().clone();
    let id_disabled: MenuId = mode_disabled.id().clone();
    let id_size: MenuId = size_item.id().clone();
    let id_save_docs: MenuId = toggle_save_docs.id().clone();
    let id_history: MenuId = toggle_history.id().clone();
    let id_audio: MenuId = toggle_audio.id().clone();
    let id_audio_write: MenuId = toggle_audio_write.id().clone();
    let id_notif: MenuId = toggle_notif.id().clone();
    let id_autostart: MenuId = toggle_autostart.id().clone();
    let id_qr: MenuId = show_qr.id().clone();
    let id_trust: MenuId = trust_address.id().clone();
    let id_unpair: MenuId = unpair.id().clone();
    let id_logs: MenuId = open_logs.id().clone();
    let id_diagnostics: MenuId = copy_diagnostics.id().clone();
    let id_exit: MenuId = exit_item.id().clone();

    let icon = build_embedded_icon()?;
    let tray_icon = Rc::new(
        TrayIconBuilder::new()
            .with_menu(Box::new(menu))
            .with_menu_on_left_click(false)
            .with_tooltip("LanClip — Copy Only")
            .with_icon(icon)
            .build()
            .map_err(|e| anyhow!("Failed to build tray icon: {e}"))?,
    );

    // Route muda MenuEvent and TrayIconEvent callbacks through dedicated channels.
    let (menu_tx, mut menu_rx) = mpsc::unbounded_channel::<MenuEvent>();
    let (tray_tx, mut tray_rx) = mpsc::unbounded_channel::<TrayIconEvent>();
    let wake_raw = wake_hwnd.0 as isize;
    MenuEvent::set_event_handler(Some(Arc::new(move |event: MenuEvent| {
        let _ = menu_tx.send(event);
        unsafe {
            let _ = PostMessageW(
                HWND(wake_raw as *mut _),
                WM_APP_MENU_WAKE,
                WPARAM(0),
                LPARAM(0),
            );
        }
    })));
    TrayIconEvent::set_event_handler(Some(move |event| {
        let _ = tray_tx.send(event);
        unsafe {
            let _ = PostMessageW(
                HWND(wake_raw as *mut _),
                WM_APP_TRAY_WAKE,
                WPARAM(0),
                LPARAM(0),
            );
        }
    }));

    let qr_hwnd: Rc<RefCell<Option<HWND>>> = Rc::new(RefCell::new(None));
    let slider_hwnd: Rc<RefCell<Option<HWND>>> = Rc::new(RefCell::new(None));
    let close_active_qr = |qr_ref: &Rc<RefCell<Option<HWND>>>| {
        // Drop RefMut before DestroyWindow triggers WM_DESTROY -> on_closed -> borrow_mut().
        let existing = qr_ref.borrow_mut().take();
        if let Some(hwnd) = existing {
            close_qr_popup(hwnd);
        }
    };
    let close_active_slider = |slider_ref: &Rc<RefCell<Option<HWND>>>| {
        let existing = slider_ref.borrow_mut().take();
        if let Some(hwnd) = existing {
            close_size_slider_popup(hwnd);
        }
    };

    let update_tooltip = |st: &crate::state::AppState| {
        let _ = tray_icon.set_tooltip(Some(st.tooltip()));
        trust_address.set_enabled(st.unrecognized_mac.is_some());
        network_menu.refresh(&st.adapters, st.preferred_adapter.as_deref());
    };
    {
        let st = state.blocking_read();
        update_tooltip(&st);
    }

    let size_item_for_slider = size_item.clone();
    let toggle_slider_popup = |toggle_if_open: bool| {
        // Copy the handle out first: closing the window borrows the cell again.
        let existing = *slider_hwnd.borrow();
        match slider_action(existing, toggle_if_open) {
            SliderAction::Open => {}
            SliderAction::Close => {
                close_active_slider(&slider_hwnd);
                return;
            }
            SliderAction::BringToFront(hwnd) => {
                bring_size_slider_to_front(hwnd);
                return;
            }
        }
        let initial_kb = state.blocking_read().max_image_kb;
        let state_for_change = state.clone();
        let size_item_ref = size_item_for_slider.clone();
        let tray_for_change = tray_icon.clone();
        let on_change = Box::new(move |new_kb: Option<u32>, should_save: bool| {
            let (prefs, menu_label) = {
                let mut st = state_for_change.blocking_write();
                st.max_image_kb = new_kb;
                let _ = tray_for_change.set_tooltip(Some(st.tooltip()));
                let size_str = format_image_kb(new_kb);
                (st.prefs(), format!("Image Size: {size_str}..."))
            };
            size_item_ref.set_text(menu_label);
            if should_save {
                let _ = save_prefs(&prefs);
            }
        });

        let slider_ref = slider_hwnd.clone();
        let on_closed = Box::new(move || {
            *slider_ref.borrow_mut() = None;
        });

        match show_size_slider_popup(initial_kb, on_change, on_closed) {
            Ok(hwnd) => {
                *slider_hwnd.borrow_mut() = Some(hwnd);
                tracing::info!(initial_kb = ?initial_kb, "Opened image size slider panel");
            }
            Err(err) => {
                tracing::error!(error = %err, "Failed to open image size slider flyout");
            }
        }
    };

    let mut msg = MSG::default();
    unsafe {
        while GetMessageW(&mut msg, None, 0, 0).into() {
            if msg.message == WM_KEYDOWN && msg.wParam.0 == 27 {
                close_active_slider(&slider_hwnd);
            }
            let _ = TranslateMessage(&msg);
            DispatchMessageW(&msg);
            if msg.message == WM_APP_ALREADY_RUNNING {
                show_toast(
                    "LanClip Is Already Running",
                    "Use the LanClip icon in the notification area.",
                    false,
                );
            }

            // Drain async UI commands from tokio server/security handlers
            while let Ok(cmd) = ui_rx.try_recv() {
                match cmd {
                    UiCommand::CloseQrWindow => {
                        close_active_qr(&qr_hwnd);
                    }
                    UiCommand::NotifyInfo { title, body } => {
                        show_toast(&title, &body, false);
                    }
                    UiCommand::NotifySecurityWarning { title, body } => {
                        show_toast(&title, &body, true);
                    }
                    UiCommand::RefreshTrayStatus => {
                        let st = state.blocking_read();
                        update_tooltip(&st);
                        toggle_autostart.set_checked(autostart::is_enabled());
                    }
                }
            }

            // Drain tray menu events
            let mut should_exit = false;
            while let Ok(event) = menu_rx.try_recv() {
                if event.id == id_copy {
                    mode_copy.set_checked(true);
                    mode_paste.set_checked(false);
                    mode_disabled.set_checked(false);
                    let mut st = state.blocking_write();
                    st.mode = OperatingMode::CopyOnly;
                    update_tooltip(&st);
                } else if event.id == id_paste {
                    mode_copy.set_checked(false);
                    mode_paste.set_checked(true);
                    mode_disabled.set_checked(false);
                    let mut st = state.blocking_write();
                    st.mode = OperatingMode::CopyAndAutoPaste;
                    update_tooltip(&st);
                } else if event.id == id_disabled {
                    mode_copy.set_checked(false);
                    mode_paste.set_checked(false);
                    mode_disabled.set_checked(true);
                    let mut st = state.blocking_write();
                    st.mode = OperatingMode::Disabled;
                    update_tooltip(&st);
                } else if event.id == id_size {
                    toggle_slider_popup(false);
                } else if event.id == id_save_docs {
                    let enabled = toggle_save_docs.is_checked();
                    let prefs = {
                        let mut st = state.blocking_write();
                        st.save_to_documents = enabled;
                        st.prefs()
                    };
                    let _ = save_prefs(&prefs);
                } else if event.id == id_history {
                    let enabled = toggle_history.is_checked();
                    let prefs = {
                        let mut st = state.blocking_write();
                        st.allow_clipboard_history = enabled;
                        st.prefs()
                    };
                    let _ = save_prefs(&prefs);
                } else if event.id == id_audio {
                    let enabled = toggle_audio.is_checked();
                    toggle_audio_write.set_enabled(enabled);
                    let prefs = {
                        let mut st = state.blocking_write();
                        st.audio_enabled = enabled;
                        update_tooltip(&st);
                        st.prefs()
                    };
                    let _ = save_prefs(&prefs);
                    if enabled && !is_groq_key_configured() {
                        show_toast(
                            "Groq API Key Missing",
                            "Set User env var GROQ_API_KEY_LANCLIP to enable audio transcription.",
                            true,
                        );
                    }
                } else if event.id == id_audio_write {
                    let enabled = toggle_audio_write.is_checked();
                    let prefs = {
                        let mut st = state.blocking_write();
                        st.audio_write_enabled = enabled;
                        update_tooltip(&st);
                        st.prefs()
                    };
                    let _ = save_prefs(&prefs);
                } else if event.id == id_notif {
                    let enabled = toggle_notif.is_checked();
                    let prefs = {
                        let mut st = state.blocking_write();
                        st.notifications_enabled = enabled;
                        st.prefs()
                    };
                    let _ = save_prefs(&prefs);
                } else if event.id == id_autostart {
                    let changed = autostart::set_enabled(toggle_autostart.is_checked());
                    toggle_autostart.set_checked(autostart::is_enabled());
                    if let Err(err) = changed {
                        tracing::error!(error = %err, "Failed to change the startup entry");
                        show_toast(
                            "LanClip Startup Not Changed",
                            "Windows did not accept the change to Start with Windows.",
                            false,
                        );
                    }
                } else if let Some(adapter) = network_menu.choice(&event.id) {
                    let prefs = {
                        let mut st = state.blocking_write();
                        st.preferred_adapter = adapter;
                        update_tooltip(&st);
                        st.prefs()
                    };
                    let _ = save_prefs(&prefs);
                    // Moves the server if needed, which also closes a QR code with the old address.
                    net_service::wake();
                } else if event.id == id_qr {
                    let is_pending =
                        matches!(state.blocking_read().pairing, PairingState::Pending(_));
                    if is_pending {
                        if let Err(err) = unpair_device(&state, &sessions) {
                            tracing::error!(error = %err, "Failed to remove unconfirmed pairing");
                        }
                    }
                    let mut st = state.blocking_write();
                    if st.server != ServerStatus::Running {
                        show_toast(
                            "LanClip Is Not Connected",
                            "Connect this PC to your private Wi-Fi or LAN, then open the QR code again.",
                            false,
                        );
                        continue;
                    }
                    match &st.pairing {
                        PairingState::Paired(existing) => {
                            let name = existing.client_name.clone();
                            show_toast(
                                "Already Paired",
                                &format!("Paired with {name}. Click 'Unpair Device' before pairing a new device."),
                                false,
                            );
                        }
                        PairingState::PairingOpen(_) | PairingState::Pending(_) => {
                            // Keep existing popup if already open
                            show_toast(
                                "Pairing Already Open",
                                "Scan the displayed QR code with LanClip.",
                                false,
                            );
                        }
                        PairingState::Unpaired => {
                            // Clear prior pre-auth rate limit entries when user explicitly opens QR pairing.
                            rate_limiter.clear_all();
                            let ip_str = st.bound_ip.to_string();
                            let port = st.bound_port;
                            let host_name = st.host_name.clone();
                            match generate_ephemeral_pairing(ip_str.clone(), port) {
                                Ok(pairing) => match build_qr_payload(&host_name, &pairing) {
                                    Ok(json) => {
                                        st.pairing = PairingState::PairingOpen(pairing);
                                        update_tooltip(&st);
                                        drop(st);

                                        close_active_qr(&qr_hwnd);
                                        let state_for_close = state.clone();
                                        let qr_ref = qr_hwnd.clone();
                                        let on_closed = Box::new(move || {
                                            *qr_ref.borrow_mut() = None;
                                            let mut st = state_for_close.blocking_write();
                                            if matches!(st.pairing, PairingState::PairingOpen(_)) {
                                                st.pairing = PairingState::Unpaired;
                                            }
                                            st.send_ui(UiCommand::RefreshTrayStatus);
                                        });

                                        match show_qr_popup(
                                            &json,
                                            &host_name,
                                            &format!("{ip_str}:{port}"),
                                            PAIRING_TTL_SECS,
                                            on_closed,
                                        ) {
                                            Ok(hwnd) => {
                                                *qr_hwnd.borrow_mut() = Some(hwnd);
                                                tracing::info!(port, "Opened pairing QR window");
                                            }
                                            Err(err) => {
                                                tracing::error!(error = %err, "Failed to open QR popup window");
                                                let mut st = state.blocking_write();
                                                st.pairing = PairingState::Unpaired;
                                                update_tooltip(&st);
                                            }
                                        }
                                    }
                                    Err(e) => {
                                        tracing::error!(error = %e, "Failed to serialize QR JSON")
                                    }
                                },
                                Err(e) => {
                                    tracing::error!(error = %e, "Failed to generate pairing keys")
                                }
                            }
                        }
                    }
                } else if event.id == id_trust {
                    trust_new_address(&state, &sessions);
                    update_tooltip(&state.blocking_read());
                } else if event.id == id_unpair {
                    close_active_qr(&qr_hwnd);
                    unpair_from_tray(&state, &sessions);
                    update_tooltip(&state.blocking_read());
                } else if event.id == id_logs {
                    let opened = app_data_dir().and_then(|dir| {
                        std::process::Command::new("explorer.exe")
                            .arg(dir)
                            .spawn()?;
                        Ok(())
                    });
                    if let Err(err) = opened {
                        tracing::error!(error = %err, "Failed to open the log folder");
                    }
                } else if event.id == id_diagnostics {
                    let text = state.blocking_read().diagnostics();
                    match write_clipboard(None, Some(&text), true, Patience::Quick) {
                        Ok(()) => show_toast(
                            "Diagnostics Copied",
                            "Paste them into a bug report. They hold no names, keys or content.",
                            false,
                        ),
                        Err(err) => tracing::error!(error = %err, "Failed to copy diagnostics"),
                    }
                } else if event.id == id_exit {
                    close_active_slider(&slider_hwnd);
                    close_active_qr(&qr_hwnd);
                    PostQuitMessage(0);
                    should_exit = true;
                    break;
                }
            }
            if should_exit {
                break;
            }

            while let Ok(tray_event) = tray_rx.try_recv() {
                if let TrayIconEvent::Click {
                    button: MouseButton::Left,
                    button_state: MouseButtonState::Up,
                    ..
                } = tray_event
                {
                    toggle_slider_popup(true);
                }
            }
        }

        CoUninitialize();
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn slider_opens_closes_or_comes_to_the_front() {
        let open = HWND(std::ptr::dangling_mut());
        assert_eq!(slider_action(None, true), SliderAction::Open);
        assert_eq!(slider_action(None, false), SliderAction::Open);
        assert_eq!(slider_action(Some(open), true), SliderAction::Close);
        assert_eq!(
            slider_action(Some(open), false),
            SliderAction::BringToFront(open)
        );
    }

    #[test]
    fn network_menu_marks_exactly_one_choice() {
        let adapter = |id: &str, last| AdapterOption {
            id: id.into(),
            name: format!("{id} & co"),
            ip: std::net::Ipv4Addr::new(192, 168, 1, last),
        };
        let adapters = [adapter("a", 1), adapter("b", 2), adapter("b", 3)];
        let checked = |preferred| -> Vec<String> {
            network_entries(&adapters, preferred)
                .into_iter()
                .filter(|e| e.checked)
                .map(|e| e.label)
                .collect()
        };
        assert_eq!(network_entries(&adapters, None).len(), 3);
        assert_eq!(checked(None), ["Automatic"]);
        assert_eq!(checked(Some("b")), ["b && co (192.168.1.2)"]);
        assert_eq!(checked(Some("gone")), ["Chosen network is not connected"]);
    }

    #[test]
    fn decodes_embedded_tray_png() {
        let _icon = build_embedded_icon().expect("embedded tray PNG should decode cleanly");
    }
}
