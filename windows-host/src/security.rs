use std::collections::{HashMap, VecDeque};
use std::net::{IpAddr, SocketAddr};
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};

use axum::body::Body;
use axum::extract::{ConnectInfo, State};
use axum::http::{HeaderMap, Request};
use axum::middleware::Next;
use axum::response::{IntoResponse, Response};

use crate::error::AppError;
use crate::network::{redact_ip, same_subnet};
use crate::state::SharedState;

pub const CLIENT_HEADER_NAME: &str = "x-lanclip-client";
pub const CLIENT_HEADER_VALUE: &str = "android-v1";

const RATE_WINDOW: Duration = Duration::from_secs(60);
const MAX_FAILURES_PER_WINDOW: usize = 5;
const MAX_TRACKED_IPS: usize = 512;
const SECURITY_TOAST_COOLDOWN: Duration = Duration::from_secs(5);

#[derive(Clone)]
pub struct SecurityState {
    pub app: SharedState,
    pub rate_limiter: Arc<RateLimiter>,
}

pub struct RateLimiter {
    failures: Mutex<HashMap<IpAddr, VecDeque<Instant>>>,
    last_toast_at: Mutex<Option<Instant>>,
}

impl Default for RateLimiter {
    fn default() -> Self {
        Self {
            failures: Mutex::new(HashMap::new()),
            last_toast_at: Mutex::new(None),
        }
    }
}

impl RateLimiter {
    fn sweep_expired(map: &mut HashMap<IpAddr, VecDeque<Instant>>, now: Instant) {
        map.retain(|_, entries| {
            while let Some(&front) = entries.front() {
                if now.duration_since(front) > RATE_WINDOW {
                    entries.pop_front();
                } else {
                    break;
                }
            }
            !entries.is_empty()
        });
    }

    pub fn is_limited(&self, ip: IpAddr) -> bool {
        let now = Instant::now();
        let mut map = self.failures.lock().unwrap_or_else(|e| e.into_inner());
        let Some(entries) = map.get_mut(&ip) else {
            return false;
        };
        while let Some(&front) = entries.front() {
            if now.duration_since(front) > RATE_WINDOW {
                entries.pop_front();
            } else {
                break;
            }
        }
        if entries.is_empty() {
            map.remove(&ip);
            return false;
        }
        entries.len() >= MAX_FAILURES_PER_WINDOW
    }

    pub fn record_failure(&self, ip: IpAddr) {
        let now = Instant::now();
        let mut map = self.failures.lock().unwrap_or_else(|e| e.into_inner());
        if map.len() >= 64 {
            Self::sweep_expired(&mut map, now);
        }
        if !map.contains_key(&ip) && map.len() >= MAX_TRACKED_IPS {
            // Bound tracking table size under adversarial IP scanning.
            return;
        }
        let entries = map.entry(ip).or_default();
        while let Some(&front) = entries.front() {
            if now.duration_since(front) > RATE_WINDOW {
                entries.pop_front();
            } else {
                break;
            }
        }
        entries.push_back(now);
    }

    pub fn clear(&self, ip: IpAddr) {
        self.failures
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .remove(&ip);
    }

    pub fn clear_all(&self) {
        self.failures
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .clear();
    }

    pub fn allow_security_toast(&self) -> bool {
        let now = Instant::now();
        let mut last = self.last_toast_at.lock().unwrap_or_else(|e| e.into_inner());
        if let Some(prev) = *last {
            if now.duration_since(prev) < SECURITY_TOAST_COOLDOWN {
                return false;
            }
        }
        *last = Some(now);
        true
    }
}

pub fn has_forbidden_browser_headers(headers: &HeaderMap) -> bool {
    const FORBIDDEN: &[&str] = &[
        "origin",
        "referer",
        "sec-fetch-site",
        "sec-fetch-mode",
        "sec-fetch-dest",
    ];
    FORBIDDEN.iter().any(|name| headers.contains_key(*name))
}

pub fn has_valid_client_header(headers: &HeaderMap) -> bool {
    headers
        .get(CLIENT_HEADER_NAME)
        .and_then(|v| v.to_str().ok())
        .is_some_and(|v| v == CLIENT_HEADER_VALUE)
}

pub async fn security_middleware(
    State(sec): State<SecurityState>,
    ConnectInfo(peer): ConnectInfo<SocketAddr>,
    req: Request<Body>,
    next: Next,
) -> Response {
    // 1. Block browser-originated requests & missing custom app header (anti-CSRF / DNS rebinding).
    if has_forbidden_browser_headers(req.headers()) || !has_valid_client_header(req.headers()) {
        tracing::warn!(peer = %redact_ip(peer.ip()), "Rejected request with forbidden browser header or missing X-LanClip-Client");
        if sec.rate_limiter.allow_security_toast() {
            let app = sec.app.read().await;
            app.notify_info(
                "LanClip Blocked Request",
                format!("Rejected browser/untrusted request from {}", peer.ip()),
            );
        }
        return AppError::ForbiddenOrigin.into_response();
    }

    // 2. Enforce strict IPv4 same-subnet isolation.
    let (bound_ip, netmask) = {
        let app = sec.app.read().await;
        (app.bound_ip, app.netmask)
    };
    match peer.ip() {
        IpAddr::V4(peer_v4) if same_subnet(peer_v4, bound_ip, netmask) => {}
        _ => {
            tracing::warn!(peer = %redact_ip(peer.ip()), "Rejected off-subnet peer IP");
            if sec.rate_limiter.allow_security_toast() {
                let app = sec.app.read().await;
                app.notify_security_warning(
                    "LanClip Security Warning",
                    format!("Blocked off-subnet connection attempt from {}", peer.ip()),
                );
            }
            return AppError::SubnetMismatch.into_response();
        }
    }

    // 3. Pre-auth rate limit check.
    if sec.rate_limiter.is_limited(peer.ip()) {
        tracing::warn!(peer = %redact_ip(peer.ip()), "Rate limited peer IP");
        if sec.rate_limiter.allow_security_toast() {
            let app = sec.app.read().await;
            app.notify_info(
                "LanClip Rate Limit",
                format!("Rate limited repeated auth failures from {}", peer.ip()),
            );
        }
        return AppError::RateLimited.into_response();
    }

    next.run(req).await
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::net::Ipv4Addr;

    #[test]
    fn rate_limiter_caps_tracked_ips_and_throttles_security_toasts() {
        let limiter = RateLimiter::default();
        assert!(limiter.allow_security_toast());
        assert!(!limiter.allow_security_toast());

        for i in 0..(MAX_TRACKED_IPS + 50) {
            let oct3 = ((i >> 8) & 0xFF) as u8;
            let oct4 = (i & 0xFF) as u8;
            limiter.record_failure(IpAddr::V4(Ipv4Addr::new(192, 168, oct3, oct4)));
        }
        assert!(limiter.failures.lock().unwrap().len() <= MAX_TRACKED_IPS);
    }
}
