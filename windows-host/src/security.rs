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
use crate::network::same_subnet;
use crate::state::SharedState;

pub const CLIENT_HEADER_NAME: &str = "x-lanclip-client";
pub const CLIENT_HEADER_VALUE: &str = "android-v1";

const RATE_WINDOW: Duration = Duration::from_secs(60);
const MAX_FAILURES_PER_WINDOW: usize = 5;

#[derive(Clone)]
pub struct SecurityState {
    pub app: SharedState,
    pub rate_limiter: Arc<RateLimiter>,
}

pub struct RateLimiter {
    failures: Mutex<HashMap<IpAddr, VecDeque<Instant>>>,
}

impl Default for RateLimiter {
    fn default() -> Self {
        Self {
            failures: Mutex::new(HashMap::new()),
        }
    }
}

impl RateLimiter {
    pub fn is_limited(&self, ip: IpAddr) -> bool {
        let now = Instant::now();
        let mut map = self.failures.lock().unwrap();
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
        let mut map = self.failures.lock().unwrap();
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
        self.failures.lock().unwrap().remove(&ip);
    }

    pub fn clear_all(&self) {
        self.failures.lock().unwrap().clear();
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
        tracing::warn!(peer = %peer, "Rejected request with forbidden browser header or missing X-LanClip-Client");
        let app = sec.app.read().await;
        app.notify_info(
            "LanClip Blocked Request",
            format!("Rejected browser/untrusted request from {}", peer.ip()),
        );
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
            tracing::warn!(peer = %peer, "Rejected off-subnet peer IP");
            let app = sec.app.read().await;
            app.notify_security_warning(
                "LanClip Security Warning",
                format!("Blocked off-subnet connection attempt from {}", peer.ip()),
            );
            return AppError::SubnetMismatch.into_response();
        }
    }

    // 3. Pre-auth rate limit check.
    if sec.rate_limiter.is_limited(peer.ip()) {
        tracing::warn!(peer = %peer, "Rate limited peer IP");
        let app = sec.app.read().await;
        app.notify_info(
            "LanClip Rate Limit",
            format!("Rate limited repeated auth failures from {}", peer.ip()),
        );
        return AppError::RateLimited.into_response();
    }

    next.run(req).await
}
