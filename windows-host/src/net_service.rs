//! Keeps the HTTP server on the current LAN address: waits for a network, rebinds after changes.

use std::ffi::c_void;
use std::net::{Ipv4Addr, SocketAddr};
use std::time::Duration;

use axum::Router;
use tokio::net::TcpListener;
use tokio::sync::Notify;
use windows::Win32::Foundation::{BOOLEAN, HANDLE};
use windows::Win32::NetworkManagement::IpHelper::{
    NotifyIpInterfaceChange, NotifyUnicastIpAddressChange, MIB_IPINTERFACE_ROW,
    MIB_NOTIFICATION_TYPE, MIB_UNICASTIPADDRESS_ROW,
};
use windows::Win32::Networking::WinSock::AF_INET;
use windows::Win32::System::Power::PowerRegisterSuspendResumeNotification;
use windows::Win32::UI::WindowsAndMessaging::{DEVICE_NOTIFY_CALLBACK, PBT_APMRESUMEAUTOMATIC};

use crate::announce::{Announcer, Target};
use crate::limits;
use crate::network::{choose_adapter, redact_ip, AdapterOption, SelectedAdapter};
use crate::state::{AppState, PairingState, ServerStatus, SharedState, UiCommand, DEFAULT_PORT};

/// Windows reports one change several times, and the new address needs a moment to settle.
const SETTLE: Duration = Duration::from_millis(1500);
/// Safety net in case a notification is missed.
const RECHECK: Duration = Duration::from_secs(30);

static CHANGED: Notify = Notify::const_new();

/// Asks the service to look at the network and the pairing again.
pub fn wake() {
    CHANGED.notify_one();
}

unsafe extern "system" fn on_interface_change(
    _: *const c_void,
    _: *const MIB_IPINTERFACE_ROW,
    _: MIB_NOTIFICATION_TYPE,
) {
    wake();
}

unsafe extern "system" fn on_address_change(
    _: *const c_void,
    _: *const MIB_UNICASTIPADDRESS_ROW,
    _: MIB_NOTIFICATION_TYPE,
) {
    wake();
}

unsafe extern "system" fn on_power(_: *const c_void, event: u32, _: *const c_void) -> u32 {
    if event == PBT_APMRESUMEAUTOMATIC {
        wake();
    }
    0
}

/// Subscribes for the life of the process. Without it, the periodic check still works.
pub fn watch_for_changes() {
    #[repr(C)]
    struct PowerCallback {
        callback: unsafe extern "system" fn(*const c_void, u32, *const c_void) -> u32,
        context: *const c_void,
    }
    unsafe {
        let mut handle = HANDLE::default();
        let interfaces = NotifyIpInterfaceChange(
            AF_INET,
            Some(on_interface_change),
            None,
            BOOLEAN(0),
            &mut handle,
        );
        let addresses = NotifyUnicastIpAddressChange(
            AF_INET,
            Some(on_address_change),
            None,
            BOOLEAN(0),
            &mut handle,
        );
        // Leaked on purpose: Windows may use it for as long as the process lives.
        let params: &'static PowerCallback = Box::leak(Box::new(PowerCallback {
            callback: on_power,
            context: std::ptr::null(),
        }));
        let mut registration: *mut c_void = std::ptr::null_mut();
        let power = PowerRegisterSuspendResumeNotification(
            DEVICE_NOTIFY_CALLBACK,
            HANDLE(params as *const PowerCallback as *mut c_void),
            &mut registration,
        );
        if interfaces.is_err() || addresses.is_err() || power.is_err() {
            tracing::warn!("Some network change notifications are unavailable");
        }
    }
}

async fn next_check() {
    tokio::select! {
        () = CHANGED.notified() => tokio::time::sleep(SETTLE).await,
        () = tokio::time::sleep(RECHECK) => {}
    }
}

/// Runs until serving fails while the network is fine, so the supervisor can restart it.
/// `list` returns the usable LAN adapters.
pub async fn run<L>(app: SharedState, router: Router, list: L) -> std::io::Result<()>
where
    L: Fn() -> anyhow::Result<Vec<SelectedAdapter>> + Send + Sync,
{
    let mut port_warning_shown = false;
    loop {
        let adapter = match select(&app, &list, None).await {
            Ok(adapter) => adapter,
            Err(err) => {
                set_waiting(&app, &err.to_string()).await;
                next_check().await;
                continue;
            }
        };
        let listener = match bind(&app, adapter.ip).await {
            Ok(listener) => listener,
            Err(err) => {
                set_waiting(&app, &err.to_string()).await;
                if !port_warning_shown && err.kind() == std::io::ErrorKind::AddrInUse {
                    port_warning_shown = true;
                    app.read().await.notify_security_warning(
                        "LanClip Port Is in Use",
                        "Another program uses LanClip's port. LanClip keeps trying.",
                    );
                }
                next_check().await;
                continue;
            }
        };
        port_warning_shown = false;
        go_online(&app, &adapter, listener.local_addr()?.port()).await;

        let mut announcer = Announcer::default();
        // Dropping this closes the listener. Requests already running are separate tasks and finish.
        let mut serving = std::pin::pin!(limits::serve(listener, router.clone()));
        let result = loop {
            announcer
                .update(wanted_announcement(
                    &*app.read().await,
                    adapter.interface_index,
                ))
                .await;
            tokio::select! {
                result = &mut serving => break result,
                () = next_check() => match select(&app, &list, Some(adapter.ip)).await {
                    Ok(now) if now.ip == adapter.ip => {
                        app.write().await.netmask = now.netmask;
                    }
                    _ => break Ok(()),
                },
            }
        };
        announcer.update(None).await;
        if let Err(err) = result {
            let now = select(&app, &list, Some(adapter.ip)).await;
            if now.is_ok_and(|now| now.ip == adapter.ip) {
                return Err(err);
            }
        }
        tracing::info!("LAN address changed; rebinding");
    }
}

/// Chooses the adapter to serve on and keeps the tray's list of adapters up to date.
async fn select<L>(
    app: &SharedState,
    list: &L,
    current: Option<Ipv4Addr>,
) -> anyhow::Result<SelectedAdapter>
where
    L: Fn() -> anyhow::Result<Vec<SelectedAdapter>>,
{
    let candidates = list()?;
    let options: Vec<AdapterOption> = candidates
        .iter()
        .map(|a| AdapterOption {
            id: a.id.clone(),
            name: a.friendly_name.clone(),
            ip: a.ip,
        })
        .collect();
    let mut st = app.write().await;
    if st.adapters != options {
        st.adapters = options;
        st.send_ui(UiCommand::RefreshTrayStatus);
    }
    choose_adapter(candidates, st.preferred_adapter.as_deref(), current)
        .ok_or_else(|| anyhow::anyhow!("No active private RFC 1918 IPv4 LAN adapter found"))
}

/// A paired phone only knows one port, so only an unpaired PC may pick another.
async fn bind(app: &SharedState, ip: Ipv4Addr) -> std::io::Result<TcpListener> {
    let paired_port = app.read().await.pairing.session().map(|s| s.port);
    let port = paired_port.unwrap_or(DEFAULT_PORT);
    match TcpListener::bind(SocketAddr::new(ip.into(), port)).await {
        Err(err) if paired_port.is_none() && err.kind() == std::io::ErrorKind::AddrInUse => {
            tracing::warn!(port, "Default port occupied; using an OS-assigned port");
            TcpListener::bind(SocketAddr::new(ip.into(), 0)).await
        }
        other => other,
    }
}

async fn set_waiting(app: &SharedState, reason: &str) {
    let mut st = app.write().await;
    if st.server != ServerStatus::WaitingForNetwork {
        tracing::warn!(reason, "Waiting for a usable LAN connection");
        st.server = ServerStatus::WaitingForNetwork;
        st.send_ui(UiCommand::RefreshTrayStatus);
    }
}

async fn go_online(app: &SharedState, adapter: &SelectedAdapter, port: u16) {
    tracing::info!(
        adapter = %adapter.friendly_name,
        description = %adapter.description,
        ip = %redact_ip(adapter.ip),
        prefix_len = adapter.prefix_len,
        metric = adapter.metric,
        port,
        "HTTP server bound strictly to LAN IPv4"
    );
    let mut st = app.write().await;
    let moved = st.bound_ip != adapter.ip || st.bound_port != port;
    st.bound_ip = adapter.ip;
    st.netmask = adapter.netmask;
    st.bound_port = port;
    st.server = ServerStatus::Running;
    if moved && matches!(st.pairing, PairingState::PairingOpen(_)) {
        st.pairing = PairingState::Unpaired;
        st.send_ui(UiCommand::CloseQrWindow);
        st.notify_info(
            "LanClip Pairing Closed",
            "Your network changed, so the QR code is out of date. Open it again to pair.",
        );
    }
    st.send_ui(UiCommand::RefreshTrayStatus);
}

/// Nothing is announced unless a phone is paired and could check it.
fn wanted_announcement(st: &AppState, interface_index: u32) -> Option<Target> {
    st.pairing.session().map(|session| Target {
        key: session.discovery_key.clone(),
        ip: st.bound_ip,
        port: st.bound_port,
        interface_index,
    })
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::crypto::generate_ephemeral_pairing;
    use std::sync::{Arc, Mutex};

    fn adapter(ip: Ipv4Addr) -> SelectedAdapter {
        SelectedAdapter {
            id: ip.to_string(),
            friendly_name: "Test".into(),
            description: "Test".into(),
            ip,
            netmask: Ipv4Addr::new(255, 0, 0, 0),
            prefix_len: 8,
            has_gateway: true,
            metric: 1,
            interface_index: 1,
        }
    }

    async fn wait_until(app: &SharedState, check: impl Fn(&AppState) -> bool) {
        tokio::time::timeout(Duration::from_secs(10), async {
            while !check(&*app.read().await) {
                tokio::time::sleep(Duration::from_millis(20)).await;
            }
        })
        .await
        .expect("state should change");
    }

    #[tokio::test]
    async fn waits_for_a_network_then_follows_the_address_and_closes_a_stale_qr() {
        let first = Ipv4Addr::new(127, 0, 0, 1);
        let second = Ipv4Addr::new(127, 0, 0, 2);
        let network = Arc::new(Mutex::new(Vec::new()));
        let app = Arc::new(tokio::sync::RwLock::new(AppState::for_test(
            PairingState::Unpaired,
        )));
        let source = network.clone();
        let service = tokio::spawn(run(app.clone(), Router::new(), move || {
            Ok(source
                .lock()
                .unwrap()
                .iter()
                .copied()
                .map(adapter)
                .collect())
        }));
        wait_until(&app, |st| st.server == ServerStatus::WaitingForNetwork).await;

        *network.lock().unwrap() = vec![first];
        wake();
        wait_until(&app, |st| st.server == ServerStatus::Running).await;
        let port = app.read().await.bound_port;
        assert_eq!(app.read().await.bound_ip, first);
        assert!(tokio::net::TcpStream::connect((first, port)).await.is_ok());

        app.write().await.pairing =
            PairingState::PairingOpen(generate_ephemeral_pairing(first.to_string(), port).unwrap());
        *network.lock().unwrap() = vec![second];
        wake();
        wait_until(&app, |st| st.bound_ip == second).await;
        let st = app.read().await;
        assert!(matches!(st.pairing, PairingState::Unpaired));
        assert!(tokio::net::TcpStream::connect((second, st.bound_port))
            .await
            .is_ok());
        assert!(tokio::net::TcpStream::connect((first, port)).await.is_err());
        drop(st);

        // Both are usable now: stay put until the user prefers the other one, and fall back
        // without forgetting the choice when it disappears.
        *network.lock().unwrap() = vec![first, second];
        app.write().await.preferred_adapter = Some(first.to_string());
        wake();
        wait_until(&app, |st| st.bound_ip == first).await;
        assert_eq!(app.read().await.adapters.len(), 2);
        *network.lock().unwrap() = vec![second];
        wake();
        wait_until(&app, |st| st.bound_ip == second).await;
        assert_eq!(app.read().await.preferred_adapter, Some(first.to_string()));
        service.abort();
    }

    #[test]
    fn announces_only_while_paired() {
        let mut st = AppState::for_test(PairingState::Unpaired);
        assert!(wanted_announcement(&st, 3).is_none());
        st.pairing =
            PairingState::Paired(crate::state::SessionState::for_test([1; 16], [2; 32], None));
        let target = wanted_announcement(&st, 3).unwrap();
        assert_eq!((target.ip, target.port), (st.bound_ip, st.bound_port));
    }
}
