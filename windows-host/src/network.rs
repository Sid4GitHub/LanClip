use std::ffi::c_void;
use std::net::{IpAddr, Ipv4Addr};

use anyhow::{anyhow, Result};
use windows::Win32::Foundation::{ERROR_BUFFER_OVERFLOW, ERROR_SUCCESS, NO_ERROR};
use windows::Win32::NetworkManagement::IpHelper::{
    GetAdaptersAddresses, SendARP, GAA_FLAG_INCLUDE_GATEWAYS, IP_ADAPTER_ADDRESSES_LH,
};
use windows::Win32::NetworkManagement::Ndis::IF_OPER_STATUS;
use windows::Win32::Networking::WinSock::{AF_INET, SOCKADDR_IN};

use crate::state::MacResolver;

const IF_OPER_STATUS_UP: IF_OPER_STATUS = IF_OPER_STATUS(1);
const IF_TYPE_SOFTWARE_LOOPBACK: u32 = 24;

/// An adapter as shown in the tray menu.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct AdapterOption {
    pub id: String,
    pub name: String,
    pub ip: Ipv4Addr,
}

#[derive(Debug, Clone)]
pub struct SelectedAdapter {
    /// Windows' permanent ID (a GUID) for this adapter.
    pub id: String,
    pub friendly_name: String,
    pub description: String,
    pub ip: Ipv4Addr,
    pub netmask: Ipv4Addr,
    pub prefix_len: u8,
    pub has_gateway: bool,
    pub metric: u32,
    pub interface_index: u32,
}

pub fn is_rfc1918(ip: Ipv4Addr) -> bool {
    let o = ip.octets();
    o[0] == 10 || (o[0] == 172 && (16..=31).contains(&o[1])) || (o[0] == 192 && o[1] == 168)
}

pub fn prefix_to_netmask(prefix_len: u8) -> Ipv4Addr {
    if prefix_len == 0 {
        Ipv4Addr::new(0, 0, 0, 0)
    } else if prefix_len >= 32 {
        Ipv4Addr::new(255, 255, 255, 255)
    } else {
        let mask = !0u32 << (32 - prefix_len);
        Ipv4Addr::from(mask)
    }
}

pub fn same_subnet(peer_ip: Ipv4Addr, host_ip: Ipv4Addr, netmask: Ipv4Addr) -> bool {
    let mask = u32::from(netmask);
    (u32::from(peer_ip) & mask) == (u32::from(host_ip) & mask)
}

/// Log form of an address: enough to tell devices apart, not enough to map the network.
pub fn redact_ip(ip: impl Into<IpAddr>) -> String {
    match ip.into() {
        IpAddr::V4(v4) => format!("*.*.*.{}", v4.octets()[3]),
        IpAddr::V6(_) => "ipv6".into(),
    }
}

pub fn redact_mac(mac: Option<[u8; 6]>) -> String {
    mac.map_or_else(
        || "unknown".into(),
        |m| format!("**:**:**:**:**:{:02X}", m[5]),
    )
}

/// PPP, proprietary virtual (Wintun, TAP) and tunnel interfaces are never the home LAN.
fn is_virtual_interface_type(if_type: u32) -> bool {
    const PPP: u32 = 23;
    const PROP_VIRTUAL: u32 = 53;
    const TUNNEL: u32 = 131;
    matches!(if_type, PPP | PROP_VIRTUAL | TUNNEL)
}

pub fn is_virtual_or_vpn_name(name: &str) -> bool {
    let lower = name.to_ascii_lowercase();
    const BLOCKED: &[&str] = &[
        "vethernet",
        "wsl",
        "hyper-v",
        "docker",
        "tailscale",
        "wireguard",
        "wintun",
        "tap-windows",
        "openvpn",
        "zerotier",
        "hamachi",
        "virtualbox",
        "vmware",
        "nordlynx",
        "anyconnect",
        "cisco secure client",
        "fortinet",
        "globalprotect",
        "pangp",
        "npcap loopback",
        "loopback",
    ];
    BLOCKED.iter().any(|kw| lower.contains(kw))
}

unsafe fn pwstr_to_string(ptr: windows::core::PWSTR) -> String {
    if ptr.is_null() {
        return String::new();
    }
    ptr.to_string().unwrap_or_default()
}

/// The user's choice wins, then the address already in use, then the best looking one.
pub fn choose_adapter(
    candidates: Vec<SelectedAdapter>,
    preferred: Option<&str>,
    current: Option<Ipv4Addr>,
) -> Option<SelectedAdapter> {
    candidates.into_iter().min_by_key(|a| {
        (
            Some(a.id.as_str()) != preferred,
            Some(a.ip) != current,
            !a.has_gateway,
            a.metric,
        )
    })
}

/// Every adapter with a usable private LAN address.
pub fn list_lan_adapters() -> Result<Vec<SelectedAdapter>> {
    let mut out_len: u32 = 32 * 1024;
    let mut buf: Vec<u8>;

    loop {
        buf = vec![0u8; out_len as usize];
        let ptr = buf.as_mut_ptr() as *mut IP_ADAPTER_ADDRESSES_LH;
        let ret = unsafe {
            GetAdaptersAddresses(
                AF_INET.0 as u32,
                GAA_FLAG_INCLUDE_GATEWAYS,
                None,
                Some(ptr),
                &mut out_len,
            )
        };
        if ret == ERROR_SUCCESS.0 {
            break;
        } else if ret == ERROR_BUFFER_OVERFLOW.0 {
            continue;
        } else {
            return Err(anyhow!("GetAdaptersAddresses failed with Win32 code {ret}"));
        }
    }

    let mut candidates: Vec<SelectedAdapter> = Vec::new();
    let mut adapter_ptr = buf.as_ptr() as *const IP_ADAPTER_ADDRESSES_LH;

    while !adapter_ptr.is_null() {
        let adapter = unsafe { &*adapter_ptr };
        adapter_ptr = adapter.Next;

        if adapter.OperStatus != IF_OPER_STATUS_UP
            || adapter.IfType == IF_TYPE_SOFTWARE_LOOPBACK
            || is_virtual_interface_type(adapter.IfType)
        {
            continue;
        }

        let id = unsafe { adapter.AdapterName.to_string() }.unwrap_or_default();
        let friendly = unsafe { pwstr_to_string(adapter.FriendlyName) };
        let desc = unsafe { pwstr_to_string(adapter.Description) };
        if is_virtual_or_vpn_name(&friendly) || is_virtual_or_vpn_name(&desc) {
            continue;
        }

        // Check whether at least one non-zero IPv4 default gateway exists.
        let mut has_gateway = false;
        let mut gw_ptr = adapter.FirstGatewayAddress;
        while !gw_ptr.is_null() {
            let gw = unsafe { &*gw_ptr };
            gw_ptr = gw.Next;
            let sa = gw.Address.lpSockaddr;
            if !sa.is_null() && unsafe { (*sa).sa_family } == AF_INET {
                let sin = unsafe { &*(sa as *const SOCKADDR_IN) };
                let gw_ip = Ipv4Addr::from(u32::from_be(unsafe { sin.sin_addr.S_un.S_addr }));
                if !gw_ip.is_unspecified() {
                    has_gateway = true;
                    break;
                }
            }
        }

        let mut unicast_ptr = adapter.FirstUnicastAddress;
        while !unicast_ptr.is_null() {
            let unicast = unsafe { &*unicast_ptr };
            unicast_ptr = unicast.Next;
            let sa = unicast.Address.lpSockaddr;
            if sa.is_null() || unsafe { (*sa).sa_family } != AF_INET {
                continue;
            }
            let sin = unsafe { &*(sa as *const SOCKADDR_IN) };
            let ip = Ipv4Addr::from(u32::from_be(unsafe { sin.sin_addr.S_un.S_addr }));
            if ip.is_loopback() || ip.is_link_local() || !is_rfc1918(ip) {
                continue;
            }
            let prefix_len = unicast.OnLinkPrefixLength;
            candidates.push(SelectedAdapter {
                id: id.clone(),
                friendly_name: friendly.clone(),
                description: desc.clone(),
                ip,
                netmask: prefix_to_netmask(prefix_len),
                prefix_len,
                has_gateway,
                metric: adapter.Ipv4Metric,
                interface_index: unsafe { adapter.Anonymous1.Anonymous.IfIndex },
            });
        }
    }

    Ok(candidates)
}

pub struct WindowsMacResolver;

impl MacResolver for WindowsMacResolver {
    fn resolve_peer_mac(&self, peer_ip: Ipv4Addr, host_ip: Ipv4Addr) -> Option<[u8; 6]> {
        let dest = u32::from_ne_bytes(peer_ip.octets());
        let src = u32::from_ne_bytes(host_ip.octets());
        let mut mac_buf = [0u8; 8];
        let mut mac_len: u32 = 6;
        let ret = unsafe { SendARP(dest, src, mac_buf.as_mut_ptr() as *mut c_void, &mut mac_len) };
        if ret == NO_ERROR.0 && mac_len == 6 {
            let mut out = [0u8; 6];
            out.copy_from_slice(&mac_buf[..6]);
            Some(out)
        } else {
            None
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn rfc1918_and_subnet_checks() {
        assert!(is_rfc1918(Ipv4Addr::new(192, 168, 1, 42)));
        assert!(is_rfc1918(Ipv4Addr::new(10, 0, 5, 9)));
        assert!(is_rfc1918(Ipv4Addr::new(172, 16, 0, 1)));
        assert!(is_rfc1918(Ipv4Addr::new(172, 31, 255, 254)));

        assert!(!is_rfc1918(Ipv4Addr::new(127, 0, 0, 1)));
        assert!(!is_rfc1918(Ipv4Addr::new(169, 254, 1, 10)));
        assert!(!is_rfc1918(Ipv4Addr::new(172, 32, 0, 1)));
        assert!(!is_rfc1918(Ipv4Addr::new(8, 8, 8, 8)));

        let mask24 = prefix_to_netmask(24);
        assert_eq!(mask24, Ipv4Addr::new(255, 255, 255, 0));
        assert!(same_subnet(
            Ipv4Addr::new(192, 168, 1, 99),
            Ipv4Addr::new(192, 168, 1, 42),
            mask24
        ));
        assert!(!same_subnet(
            Ipv4Addr::new(192, 168, 2, 99),
            Ipv4Addr::new(192, 168, 1, 42),
            mask24
        ));
    }

    #[test]
    fn adapter_choice_prefers_the_user_then_the_current_address() {
        let adapter = |id: &str, last: u8, has_gateway, metric| SelectedAdapter {
            id: id.into(),
            friendly_name: id.into(),
            description: id.into(),
            ip: Ipv4Addr::new(192, 168, 1, last),
            netmask: prefix_to_netmask(24),
            prefix_len: 24,
            has_gateway,
            metric,
            interface_index: 1,
        };
        let all = || {
            vec![
                adapter("usb", 1, false, 5),
                adapter("wifi", 2, true, 50),
                adapter("lan", 3, true, 25),
            ]
        };
        let pick = |preferred: Option<&str>, current: Option<u8>| {
            let current = current.map(|last| Ipv4Addr::new(192, 168, 1, last));
            choose_adapter(all(), preferred, current).unwrap().id
        };
        assert_eq!(pick(None, None), "lan");
        assert_eq!(pick(None, Some(2)), "wifi");
        assert_eq!(pick(Some("usb"), Some(2)), "usb");
        // A missing choice falls back to automatic selection.
        assert_eq!(pick(Some("gone"), None), "lan");
        assert_eq!(pick(Some("gone"), Some(2)), "wifi");
        assert!(choose_adapter(vec![], Some("usb"), None).is_none());
    }

    #[test]
    fn logged_addresses_are_redacted() {
        assert_eq!(redact_ip(Ipv4Addr::new(192, 168, 1, 50)), "*.*.*.50");
        assert_eq!(redact_mac(Some([1, 2, 3, 4, 5, 0xAB])), "**:**:**:**:**:AB");
        assert_eq!(redact_mac(None), "unknown");
    }

    #[test]
    fn virtual_adapter_filtering() {
        assert!(is_virtual_or_vpn_name("vEthernet (WSL (Hyper-V firewall))"));
        assert!(is_virtual_or_vpn_name("Tailscale Tunnel"));
        assert!(is_virtual_or_vpn_name("WireGuard Tunnel"));
        assert!(is_virtual_or_vpn_name("NordLynx Tunnel"));
        assert!(is_virtual_or_vpn_name("Cisco AnyConnect Virtual Miniport"));
        assert!(is_virtual_or_vpn_name(
            "Fortinet SSL VPN Virtual Ethernet Adapter"
        ));
        assert!(is_virtual_or_vpn_name("PANGP Virtual Ethernet Adapter"));
        assert!(is_virtual_interface_type(53) && is_virtual_interface_type(131));
        // Ethernet and Wi-Fi.
        assert!(!is_virtual_interface_type(6) && !is_virtual_interface_type(71));
        assert!(!is_virtual_or_vpn_name("Wi-Fi"));
        assert!(!is_virtual_or_vpn_name("Intel(R) Wi-Fi 6E AX211 160MHz"));
    }
}
