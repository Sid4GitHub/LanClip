//! Announces the PC's current address over mDNS, so a paired phone can find it after an IP change.
//! The record holds a random name, a nonce, a tag and the port. Only the paired phone can check
//! the tag. Windows publishes no address record for a random host name, so the phone uses the
//! address the reply came from, which the tag covers too.

use std::ffi::c_void;
use std::net::Ipv4Addr;
use std::sync::mpsc;
use std::time::Duration;

use anyhow::{anyhow, Result};
use hmac::{Hmac, KeyInit, Mac};
use rand::rngs::OsRng;
use rand::RngCore;
use sha2::Sha256;
use windows::core::{HSTRING, PCWSTR};
use windows::Win32::NetworkManagement::Dns::{
    DnsServiceConstructInstance, DnsServiceDeRegister, DnsServiceFreeInstance, DnsServiceRegister,
    DNS_QUERY_REQUEST_VERSION1, DNS_SERVICE_INSTANCE, DNS_SERVICE_REGISTER_REQUEST,
};

use crate::crypto::SessionKey;

const SERVICE_TYPE: &str = "_lanclip._tcp.local";
const NONCE_LEN: usize = 16;
const TAG_LEN: usize = 16;
const TAG_CONTEXT: &[u8] = b"lanclip-v2-announce";
const DNS_REQUEST_PENDING: u32 = 9506;
const REGISTER_TIMEOUT: Duration = Duration::from_secs(5);

/// Proves that the holder of `key` was reachable at `ip` and `port`.
/// Mirrored in Kotlin by `HostAnnouncement`.
pub fn tag(key: &SessionKey, nonce: &[u8], ip: Ipv4Addr, port: u16) -> [u8; TAG_LEN] {
    let mut mac = Hmac::<Sha256>::new_from_slice(&**key).expect("HMAC takes any key size");
    mac.update(TAG_CONTEXT);
    mac.update(nonce);
    mac.update(&ip.octets());
    mac.update(&port.to_be_bytes());
    let mut out = [0u8; TAG_LEN];
    out.copy_from_slice(&mac.finalize().into_bytes()[..TAG_LEN]);
    out
}

fn hex(bytes: &[u8]) -> String {
    bytes.iter().map(|b| format!("{b:02x}")).collect()
}

/// What to announce. Two equal values never need a new registration.
#[derive(Clone, PartialEq)]
pub struct Target {
    pub key: SessionKey,
    pub ip: Ipv4Addr,
    pub port: u16,
    pub interface_index: u32,
}

/// A live mDNS registration. Call [`Registration::withdraw`] to remove it.
pub struct Registration {
    instance: *mut DNS_SERVICE_INSTANCE,
    done_tx: *mut mpsc::Sender<u32>,
    done_rx: mpsc::Receiver<u32>,
    interface_index: u32,
}

// The pointers are owned by this value and only used by one thread at a time.
unsafe impl Send for Registration {}

unsafe extern "system" fn on_complete(
    status: u32,
    context: *const c_void,
    instance: *const DNS_SERVICE_INSTANCE,
) {
    if !instance.is_null() {
        DnsServiceFreeInstance(instance);
    }
    let _ = (*(context as *const mpsc::Sender<u32>)).send(status);
}

impl Registration {
    /// Blocks until Windows confirms the registration.
    pub fn publish(target: &Target) -> Result<Self> {
        let mut nonce = [0u8; NONCE_LEN];
        OsRng.fill_bytes(&mut nonce);
        let mut label = [0u8; 6];
        OsRng.fill_bytes(&mut label);
        // A random name instead of the computer name, which others on the LAN could read.
        let name = format!("lc-{}", hex(&label));

        let service = HSTRING::from(format!("{name}.{SERVICE_TYPE}"));
        let host = HSTRING::from(format!("{name}.local"));
        let values = [
            HSTRING::from(hex(&nonce)),
            HSTRING::from(hex(&tag(&target.key, &nonce, target.ip, target.port))),
            HSTRING::from(target.port.to_string()),
        ];
        let keys = ["n", "t", "p"].map(HSTRING::from);
        let key_ptrs = keys.each_ref().map(|k| PCWSTR(k.as_ptr()));
        let value_ptrs = values.each_ref().map(|v| PCWSTR(v.as_ptr()));
        let ip4 = u32::from_ne_bytes(target.ip.octets());

        let instance = unsafe {
            DnsServiceConstructInstance(
                PCWSTR(service.as_ptr()),
                PCWSTR(host.as_ptr()),
                Some(&ip4),
                None,
                target.port,
                0,
                0,
                key_ptrs.len() as u32,
                key_ptrs.as_ptr(),
                value_ptrs.as_ptr(),
            )
        };
        if instance.is_null() {
            return Err(anyhow!("DnsServiceConstructInstance failed"));
        }
        let (done_tx, done_rx) = mpsc::channel();
        let registration = Self {
            instance,
            done_tx: Box::into_raw(Box::new(done_tx)),
            done_rx,
            interface_index: target.interface_index,
        };
        let request = registration.request();
        let status = unsafe { DnsServiceRegister(&request, None) };
        if status != DNS_REQUEST_PENDING {
            registration.free();
            return Err(anyhow!("DnsServiceRegister failed with code {status}"));
        }
        match registration.done_rx.recv_timeout(REGISTER_TIMEOUT) {
            Ok(0) => Ok(registration),
            Ok(code) => {
                registration.free();
                Err(anyhow!("mDNS registration failed with code {code}"))
            }
            // Windows may still call back, so the memory has to stay valid.
            Err(_) => Err(anyhow!("mDNS registration timed out")),
        }
    }

    fn request(&self) -> DNS_SERVICE_REGISTER_REQUEST {
        DNS_SERVICE_REGISTER_REQUEST {
            Version: DNS_QUERY_REQUEST_VERSION1.0,
            InterfaceIndex: self.interface_index,
            pServiceInstance: self.instance,
            pRegisterCompletionCallback: Some(on_complete),
            pQueryContext: self.done_tx as *mut c_void,
            ..Default::default()
        }
    }

    /// Blocks until Windows has removed the record.
    pub fn withdraw(self) {
        let request = self.request();
        let status = unsafe { DnsServiceDeRegister(&request, None) };
        if status == DNS_REQUEST_PENDING && self.done_rx.recv_timeout(REGISTER_TIMEOUT).is_err() {
            tracing::warn!("mDNS removal timed out");
            return;
        }
        self.free();
    }

    /// Only call when no completion callback can still arrive.
    fn free(self) {
        unsafe {
            DnsServiceFreeInstance(self.instance);
            drop(Box::from_raw(self.done_tx));
        }
    }
}

/// Keeps the published record equal to the wanted one.
#[derive(Default)]
pub struct Announcer {
    current: Option<(Target, Option<Registration>)>,
}

impl Announcer {
    pub async fn update(&mut self, wanted: Option<Target>) {
        if self.current.as_ref().map(|(target, _)| target) == wanted.as_ref() {
            return;
        }
        let old = self
            .current
            .take()
            .and_then(|(_, registration)| registration);
        let target = wanted.clone();
        let published = tokio::task::spawn_blocking(move || {
            if let Some(old) = old {
                old.withdraw();
            }
            target.map(|target| Registration::publish(&target))
        })
        .await;
        let registration = match published {
            Ok(Some(Ok(registration))) => {
                tracing::info!("Announcing this PC to the paired phone");
                Some(registration)
            }
            Ok(Some(Err(err))) => {
                // The phone still works at a known address, so this is not fatal.
                tracing::warn!(error = %err, "Could not announce this PC over mDNS");
                None
            }
            Ok(None) | Err(_) => None,
        };
        self.current = wanted.map(|target| (target, registration));
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    /// The same value is asserted in Kotlin by `HostAnnouncementTest`.
    #[test]
    fn shared_tag_vector_covers_address_and_port() {
        let key = SessionKey::new([0x0D; 32]);
        let nonce = [0xA5; NONCE_LEN];
        let ip = Ipv4Addr::new(192, 168, 1, 42);
        assert_eq!(hex(&tag(&key, &nonce, ip, 54821)), TAG_VECTOR);
        assert_ne!(tag(&key, &nonce, ip, 54822), tag(&key, &nonce, ip, 54821));
        let other = Ipv4Addr::new(192, 168, 1, 43);
        assert_ne!(tag(&key, &nonce, other, 1), tag(&key, &nonce, ip, 1));
    }

    const TAG_VECTOR: &str = "975d49dda789cac225f270dd450f6d9b";

    /// Publishes on the real network, so it only runs on request:
    /// `cargo test live_mdns -- --ignored --nocapture`
    #[test]
    #[ignore = "publishes an mDNS record on the LAN"]
    fn live_mdns_registration() {
        let adapter = crate::network::choose_adapter(
            crate::network::list_lan_adapters().unwrap(),
            None,
            None,
        )
        .unwrap();
        let registration = Registration::publish(&Target {
            key: SessionKey::new([0x0D; 32]),
            ip: adapter.ip,
            port: 54821,
            interface_index: adapter.interface_index,
        })
        .unwrap();
        std::thread::sleep(Duration::from_secs(12));
        registration.withdraw();
    }
}
