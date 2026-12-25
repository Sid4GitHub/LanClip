//! Bounds what an unauthenticated peer can make the host hold open or buffer.

use std::collections::HashMap;
use std::net::{IpAddr, SocketAddr};
use std::sync::{Arc, Mutex};
use std::time::Duration;

use axum::extract::ConnectInfo;
use axum::{Extension, Router};
use hyper_util::rt::{TokioIo, TokioTimer};
use hyper_util::service::TowerToHyperService;
use tokio::net::TcpListener;

const MAX_CONNECTIONS: usize = 32;
const MAX_CONNECTIONS_PER_IP: usize = 8;
const HEADER_TIMEOUT: Duration = Duration::from_secs(10);
const MAX_ACCEPT_FAILURES: u32 = 10;

const UPLOAD_WAIT: Duration = Duration::from_secs(5);
const UPLOAD_POLL: Duration = Duration::from_millis(25);

/// Counts holders per IP. Each guard gives its place back when dropped.
#[derive(Default)]
struct Slots(Mutex<HashMap<IpAddr, usize>>);

struct SlotGuard {
    slots: Arc<Slots>,
    ip: IpAddr,
}

impl Drop for SlotGuard {
    fn drop(&mut self) {
        let mut held = self.slots.0.lock().unwrap_or_else(|e| e.into_inner());
        if let Some(count) = held.get_mut(&self.ip) {
            *count -= 1;
            if *count == 0 {
                held.remove(&self.ip);
            }
        }
    }
}

impl Slots {
    fn acquire(
        self: &Arc<Self>,
        ip: IpAddr,
        allowed: impl FnOnce(&HashMap<IpAddr, usize>) -> bool,
    ) -> Option<SlotGuard> {
        let mut held = self.0.lock().unwrap_or_else(|e| e.into_inner());
        if !allowed(&held) {
            return None;
        }
        *held.entry(ip).or_default() += 1;
        Some(SlotGuard {
            slots: self.clone(),
            ip,
        })
    }
}

/// Allows two uploads at a time: one for the last authenticated IP and one for everyone else.
/// The session id is visible on the LAN, so knowing it must not be enough to crowd out the phone.
#[derive(Default)]
pub struct UploadGate {
    slots: Arc<Slots>,
    trusted: Mutex<Option<IpAddr>>,
}

pub struct UploadPermit {
    _slot: SlotGuard,
}

impl UploadGate {
    pub fn trust(&self, ip: IpAddr) {
        *self.trusted.lock().unwrap_or_else(|e| e.into_inner()) = Some(ip);
    }

    fn try_acquire(&self, ip: IpAddr) -> Option<UploadPermit> {
        let trusted = *self.trusted.lock().unwrap_or_else(|e| e.into_inner());
        self.slots
            .acquire(ip, |held| {
                if trusted == Some(ip) {
                    !held.contains_key(&ip)
                } else {
                    held.keys().all(|other| trusted == Some(*other))
                }
            })
            .map(|slot| UploadPermit { _slot: slot })
    }

    /// Waits briefly, so two quick sends from the phone queue up instead of failing.
    pub async fn acquire(&self, ip: IpAddr) -> Option<UploadPermit> {
        tokio::time::timeout(UPLOAD_WAIT, async {
            loop {
                if let Some(permit) = self.try_acquire(ip) {
                    return permit;
                }
                tokio::time::sleep(UPLOAD_POLL).await;
            }
        })
        .await
        .ok()
    }
}

/// Serves `router` with a header timeout and connection caps, which `axum::serve` lacks.
/// Returns only when accepting keeps failing, so the supervisor can rebind.
pub async fn serve(listener: TcpListener, router: Router) -> std::io::Result<()> {
    let connections = Arc::new(Slots::default());
    let mut failures = 0;
    loop {
        let (stream, peer) = match listener.accept().await {
            Ok(accepted) => accepted,
            Err(err) => {
                failures += 1;
                if failures >= MAX_ACCEPT_FAILURES {
                    return Err(err);
                }
                tokio::time::sleep(Duration::from_millis(200)).await;
                continue;
            }
        };
        failures = 0;
        let slot = connections.acquire(peer.ip(), |held| {
            held.values().sum::<usize>() < MAX_CONNECTIONS
                && held.get(&peer.ip()).copied().unwrap_or(0) < MAX_CONNECTIONS_PER_IP
        });
        let Some(slot) = slot else {
            // Dropping the stream closes it before any request is read.
            continue;
        };
        let service = TowerToHyperService::new(
            router
                .clone()
                .layer(Extension(ConnectInfo::<SocketAddr>(peer))),
        );
        tokio::spawn(async move {
            let _slot = slot;
            let result = hyper::server::conn::http1::Builder::new()
                .timer(TokioTimer::new())
                .header_read_timeout(HEADER_TIMEOUT)
                .serve_connection(TokioIo::new(stream), service)
                .await;
            if let Err(err) = result {
                tracing::debug!(error = %err, "Connection closed early");
            }
        });
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn strangers_share_one_slot_and_cannot_take_the_phones() {
        let ip = |last| IpAddr::from([192, 168, 1, last]);
        let gate = UploadGate::default();
        gate.trust(ip(50));

        let stranger = gate.try_acquire(ip(66));
        assert!(stranger.is_some());
        assert!(gate.try_acquire(ip(66)).is_none());
        assert!(gate.try_acquire(ip(67)).is_none());

        let phone = gate.try_acquire(ip(50));
        assert!(phone.is_some());
        assert!(gate.try_acquire(ip(50)).is_none());

        drop(stranger);
        assert!(gate.try_acquire(ip(67)).is_some());
        drop(phone);
        assert!(gate.try_acquire(ip(50)).is_some());
    }
}
