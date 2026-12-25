use std::net::{IpAddr, Ipv4Addr, SocketAddr};
use std::sync::Arc;
use std::time::{Duration, Instant};

use axum::body::{Body, Bytes};
use axum::extract::{ConnectInfo, DefaultBodyLimit, State};
use axum::http::header::{CONTENT_LENGTH, CONTENT_TYPE};
use axum::http::{HeaderMap, StatusCode};
use axum::middleware;
use axum::response::{IntoResponse, Response};
use axum::routing::{any, post};
use axum::Json;
use axum::Router;
use http_body_util::BodyExt;
use rand::rngs::OsRng;
use rand::RngCore;
use serde::Serialize;
use subtle::ConstantTimeEq;
use tracing::Instrument;
use zeroize::Zeroizing;

use crate::audio::{
    parse_media_envelope, AudioPolicyDecision, AudioPolicyGate, ParsedImagePart, SanitizedWavAudio,
    TranscriptionPermit, WavValidationOutcome,
};
use crate::crypto::{
    complete_server_handshake, decrypt_lclp_payload, parse_lclp_header, parse_lclp_prefix,
    HandshakeRequest, HandshakeResponse, LclpHeader, SessionKey, FLAG_AUDIO_WAV, FLAG_BUNDLE_MEDIA,
    FLAG_JPEG, FLAG_PING, FLAG_UNPAIR, FLAG_WEBP, LCLP_HEADER_LEN, NONCE_LEN,
};
use crate::deliveries::{outcome, Begin, Deliveries, DeliveryId, Outcome, DELIVERY_ID_LEN};
use crate::delivery::{Delivered, Delivery, Desktop, Live, Part, WindowsDesktop};
use crate::error::AppError;
use crate::groq_client::GroqClient;
use crate::limits::UploadGate;
use crate::net_service;
use crate::network::{redact_ip, redact_mac};
use crate::security::{security_middleware, RateLimiter, SecurityState};
use crate::session_keys::{seal_response, Ratchet, ReplayWindow};
use crate::session_store::{SaveError, SessionStore};
use crate::state::{
    AppState, OperatingMode, PairingState, PendingPairing, SessionState, SharedState, UiCommand,
    PENDING_TTL,
};

const MAX_HANDSHAKE_BYTES: usize = 4 * 1024;
const MAX_IMAGE_BYTES: usize = 15 * 1024 * 1024;
const MAX_PING_BYTES: usize = 64;

pub const ROUTE_HANDSHAKE: &str = "/v2/handshake";
pub const ROUTE_IMAGE: &str = "/v2/image";
pub const ROUTE_PING: &str = "/v2/ping";
pub const ROUTE_UNPAIR: &str = "/v2/unpair";

const MAC_LOOKUP_ATTEMPTS: usize = 3;
const MAC_LOOKUP_RETRY: Duration = Duration::from_millis(200);

#[derive(Clone)]
pub struct ServerState {
    pub app: SharedState,
    pub rate_limiter: Arc<RateLimiter>,
    pub groq: Arc<GroqClient>,
    pub delivery_lock: Arc<tokio::sync::Mutex<()>>,
    pub handshake_lock: Arc<tokio::sync::Mutex<()>>,
    pub uploads: Arc<UploadGate>,
    pub deliveries: Arc<Deliveries>,
    pub sessions: Arc<SessionStore>,
    pub desktop: Arc<dyn Desktop>,
}

#[derive(Debug, Serialize)]
pub struct PingResponse {
    pub status: &'static str,
    pub mode: &'static str,
    /// Lets the phone confirm a discovered address before storing it.
    pub ip: Ipv4Addr,
    pub port: u16,
    pub max_image_kb: Option<u32>,
    pub audio_enabled: bool,
    pub audio_write_enabled: bool,
}

/// `status`, `max_image_kb` and `audio_status` are all that a 2.0.0 phone reads.
#[derive(Debug, Serialize)]
pub struct ImageResponse {
    pub status: &'static str,
    pub max_image_kb: Option<u32>,
    pub audio_status: Option<&'static str>,
    /// Settings when the delivery ended, which may differ from when it began.
    pub mode: &'static str,
    pub audio_enabled: bool,
    pub audio_write_enabled: bool,
    /// `pasted`, `copied` or `failed`, or null if there was no such part.
    pub image_status: Option<&'static str>,
    pub text_status: Option<&'static str>,
    /// Why auto-paste only copied: `window_changed`, `elevated` or `paste_blocked`.
    pub copy_reason: Option<&'static str>,
    pub saved: bool,
}

#[derive(Debug, Serialize)]
struct UnpairResponse {
    status: &'static str,
}

pub fn build_router(
    app: SharedState,
    rate_limiter: Arc<RateLimiter>,
    sessions: Arc<SessionStore>,
) -> Router {
    router_for(ServerState {
        app,
        rate_limiter,
        groq: Arc::new(GroqClient::default()),
        delivery_lock: Arc::default(),
        handshake_lock: Arc::default(),
        uploads: Arc::default(),
        deliveries: Arc::default(),
        sessions,
        desktop: Arc::new(WindowsDesktop),
    })
}

fn router_for(srv: ServerState) -> Router {
    let sec_state = SecurityState {
        app: srv.app.clone(),
        rate_limiter: srv.rate_limiter.clone(),
    };
    let handshake_route = post(handle_handshake).layer(DefaultBodyLimit::max(MAX_HANDSHAKE_BYTES));
    let image_route = post(handle_image).layer(DefaultBodyLimit::max(MAX_IMAGE_BYTES));
    let ping_route = post(handle_ping).layer(DefaultBodyLimit::max(MAX_PING_BYTES));
    let unpair_route = post(handle_unpair).layer(DefaultBodyLimit::max(MAX_PING_BYTES));

    Router::new()
        .route(ROUTE_HANDSHAKE, handshake_route)
        .route(ROUTE_IMAGE, image_route)
        .route(ROUTE_PING, ping_route)
        .route(ROUTE_UNPAIR, unpair_route)
        // An older phone app gets told what to do instead of a bare 404.
        .route("/v1/{*rest}", any(|| async { AppError::UpdateRequired }))
        .with_state(srv)
        .layer(middleware::from_fn_with_state(
            sec_state,
            security_middleware,
        ))
}

const UNPAIR_TIMEOUT: Duration = Duration::from_secs(5);

/// Forgets the pairing in memory. The new generation makes saves that are still running stale; the
/// caller deletes the file with it.
fn clear_pairing(app: &mut AppState, sessions: &SessionStore) -> u64 {
    app.pairing = PairingState::Unpaired;
    app.unrecognized_mac = None;
    net_service::wake();
    sessions.next_generation()
}

/// Reports the end of a pairing, whichever side asked for it.
fn notify_unpaired(app: &AppState, removed: &anyhow::Result<()>) {
    match removed {
        Ok(()) => app.notify_info(
            "LanClip Unpaired",
            "Paired device session wiped. Ready for a new QR pairing.",
        ),
        Err(err) => {
            tracing::error!(error = %err, "Failed to remove session.bin");
            app.notify_security_warning(
                "LanClip Unpair Incomplete",
                "The saved session could not be deleted and may return after a restart. Click Unpair Device again.",
            );
        }
    }
}

/// Drops the pairing and removes the saved session. Blocking; call from the UI thread.
pub fn unpair_device(state: &SharedState, sessions: &SessionStore) -> anyhow::Result<()> {
    let generation = clear_pairing(&mut state.blocking_write(), sessions);
    sessions.delete_blocking(generation, UNPAIR_TIMEOUT)
}

/// The tray's Unpair Device: like [`unpair_device`], and tells the user how it went.
pub fn unpair_from_tray(state: &SharedState, sessions: &SessionStore) {
    let removed = unpair_device(state, sessions);
    notify_unpaired(&state.blocking_read(), &removed);
}

/// Accepts the address the paired phone now uses. Blocking; call from the UI thread.
pub fn trust_new_address(state: &SharedState, sessions: &SessionStore) {
    let mut st = state.blocking_write();
    let Some(mac) = st.unrecognized_mac.take() else {
        return;
    };
    if let Some(session) = st.pairing.session_mut() {
        session.paired_mac = Some(mac);
        sessions.save_soon(sessions.generation(), session.clone());
    }
}

fn peer_ipv4(peer: SocketAddr) -> Result<Ipv4Addr, AppError> {
    match peer.ip() {
        IpAddr::V4(v4) => Ok(v4),
        IpAddr::V6(_) => Err(AppError::SubnetMismatch),
    }
}

async fn resolve_mac(app: &SharedState, peer: Ipv4Addr) -> Option<[u8; 6]> {
    let (resolver, bound_ip) = {
        let st = app.read().await;
        (st.mac_resolver.clone(), st.bound_ip)
    };
    tokio::task::spawn_blocking(move || resolver.resolve_peer_mac(peer, bound_ip))
        .await
        .ok()
        .flatten()
}

/// Compares the phone's hardware address after a frame has been authenticated. The key already
/// proves who it is, so this runs in the background and only ever warns.
async fn check_peer_address(srv: ServerState, peer: Ipv4Addr, sid: [u8; 16]) {
    let mut found = None;
    for attempt in 0..MAC_LOOKUP_ATTEMPTS {
        if attempt > 0 {
            tokio::time::sleep(MAC_LOOKUP_RETRY).await;
        }
        found = resolve_mac(&srv.app, peer).await;
        if found.is_some() {
            break;
        }
    }
    // Unknown is not the same as different: a failed lookup says nothing.
    let Some(mac) = found else {
        tracing::debug!(peer = %redact_ip(peer), "Could not look up the phone's address");
        return;
    };

    let mut app = srv.app.write().await;
    let already_reported = app.unrecognized_mac == Some(mac);
    let Some(session) = app.pairing.session_mut().filter(|s| s.sid == sid) else {
        return;
    };
    match session.paired_mac {
        None => {
            session.paired_mac = Some(mac);
            let updated = session.clone();
            srv.sessions.save_soon(srv.sessions.generation(), updated);
        }
        Some(expected) if expected == mac => {
            if app.unrecognized_mac.take().is_some() {
                app.send_ui(UiCommand::RefreshTrayStatus);
            }
        }
        Some(expected) => {
            if already_reported {
                return;
            }
            tracing::warn!(
                peer = %redact_ip(peer),
                actual_mac = %redact_mac(Some(mac)),
                expected_mac = %redact_mac(Some(expected)),
                "Paired phone uses a new hardware address"
            );
            app.unrecognized_mac = Some(mac);
            app.send_ui(UiCommand::RefreshTrayStatus);
            app.notify_security_warning(
                "LanClip: New Phone Address",
                "Your paired phone is using a new network address. If you switched Wi-Fi, choose \"Trust Phone's New Address\" in the tray menu.",
            );
        }
    }
}

async fn handle_handshake(
    State(srv): State<ServerState>,
    ConnectInfo(peer): ConnectInfo<SocketAddr>,
    Json(req): Json<HandshakeRequest>,
) -> Result<Json<HandshakeResponse>, AppError> {
    let peer_v4 = peer_ipv4(peer)?;

    // One handshake at a time, so a retry waits for the first attempt's outcome.
    let _handshake_guard = srv.handshake_lock.lock().await;
    let fingerprint = req.fingerprint();

    let (session, generation, resp) = {
        let mut app = srv.app.write().await;

        let should_expire = match &app.pairing {
            PairingState::PairingOpen(ephemeral) => Instant::now() > ephemeral.expires_at,
            _ => false,
        };
        if should_expire {
            app.pairing = PairingState::Unpaired;
            app.send_ui(UiCommand::CloseQrWindow);
            app.send_ui(UiCommand::RefreshTrayStatus);
            app.notify_info(
                "LanClip Pairing Expired",
                "Pairing QR expired before handshake completed.",
            );
            srv.rate_limiter.record_failure(peer.ip());
            return Err(AppError::PairingClosed);
        }

        if let PairingState::Pending(PendingPairing {
            answered: Some((accepted, resp)),
            ..
        }) = &app.pairing
        {
            if *accepted == fingerprint {
                tracing::info!(peer = %redact_ip(peer_v4), "Repeated handshake answered again");
                return Ok(Json(resp.clone()));
            }
        }

        if app.pairing.session().is_some() {
            if srv.rate_limiter.allow_security_toast() {
                app.notify_security_warning(
                    "LanClip Security Warning",
                    format!("Rejected a pairing attempt from {peer_v4} while already paired"),
                );
            }
            srv.rate_limiter.record_failure(peer.ip());
            return Err(AppError::AlreadyPaired);
        }

        let PairingState::PairingOpen(ephemeral) = &app.pairing else {
            app.notify_info(
                "LanClip Pairing Closed",
                format!("Rejected handshake from {peer_v4} (QR popup not open)"),
            );
            srv.rate_limiter.record_failure(peer.ip());
            return Err(AppError::PairingClosed);
        };
        let (keys, phone, resp) = match complete_server_handshake(ephemeral, &req, &app.hello()) {
            Ok(ok) => ok,
            Err(err) => {
                srv.rate_limiter.record_failure(peer.ip());
                app.notify_info(
                    "LanClip Handshake Failed",
                    format!("Handshake verification failed from {peer_v4}"),
                );
                return Err(err);
            }
        };
        tracing::info!(phone_app = %phone.app_version, "Handshake verified");

        let session = SessionState {
            sid: ephemeral.sid,
            ratchet: Ratchet::new(&keys.chain),
            discovery_key: keys.discovery.clone(),
            window: ReplayWindow::starting_after(0),
            client_name: phone.client_name,
            port: app.bound_port,
            // Pinned on the first authenticated frame.
            paired_mac: None,
            confirmed: false,
        };
        (session, srv.sessions.next_generation(), resp)
    };

    srv.rate_limiter.clear(peer.ip());

    // Save first. If this fails the QR stays open and the phone can simply try again.
    srv.sessions
        .save(generation, session.clone())
        .await
        .map_err(|e| AppError::Internal(e.to_string()))?;

    let sid = session.sid;
    let still_open = {
        let mut app = srv.app.write().await;
        let still_open = srv.sessions.generation() == generation
            && matches!(&app.pairing, PairingState::PairingOpen(e) if e.sid == sid);
        if still_open {
            tracing::info!(client = %session.client_name, peer = %redact_ip(peer_v4), "Pairing saved; waiting for confirmation");
            app.pairing = PairingState::Pending(PendingPairing {
                session,
                answered: Some((fingerprint, resp.clone())),
            });
            app.unrecognized_mac = None;
            app.send_ui(UiCommand::CloseQrWindow);
            app.send_ui(UiCommand::RefreshTrayStatus);
        }
        still_open
    };
    if !still_open {
        // The user closed the QR or unpaired while the file was being written.
        let sessions = srv.sessions.clone();
        let removed = tokio::task::spawn_blocking(move || {
            sessions.delete_blocking(generation, UNPAIR_TIMEOUT)
        })
        .await;
        if !matches!(removed, Ok(Ok(()))) {
            tracing::error!("Failed to remove the session of a cancelled pairing");
        }
        return Err(AppError::PairingClosed);
    }
    tokio::spawn(expire_pending(
        srv.app.clone(),
        srv.sessions.clone(),
        sid,
        PENDING_TTL,
    ));

    Ok(Json(resp))
}

/// Returns an unconfirmed pairing to Unpaired after `ttl`. Does nothing once it is confirmed.
pub async fn expire_pending(
    app: SharedState,
    sessions: Arc<SessionStore>,
    sid: [u8; 16],
    ttl: Duration,
) {
    tokio::time::sleep(ttl).await;
    let generation = {
        let mut st = app.write().await;
        if !matches!(&st.pairing, PairingState::Pending(p) if p.session.sid == sid) {
            return;
        }
        st.pairing = PairingState::Unpaired;
        st.send_ui(UiCommand::RefreshTrayStatus);
        st.notify_info(
            "LanClip Pairing Not Completed",
            "The phone did not confirm the pairing. Show the QR code and scan again.",
        );
        sessions.next_generation()
    };
    net_service::wake();
    let removed =
        tokio::task::spawn_blocking(move || sessions.delete_blocking(generation, UNPAIR_TIMEOUT))
            .await;
    if !matches!(removed, Ok(Ok(()))) {
        tracing::error!("Failed to remove an expired pairing from disk");
    }
}

/// Host settings reported to the phone.
#[derive(Clone, Copy)]
struct Settings {
    mode: OperatingMode,
    ip: Ipv4Addr,
    port: u16,
    max_image_kb: Option<u32>,
    audio_enabled: bool,
    audio_write_enabled: bool,
}

impl Settings {
    fn of(app: &AppState) -> Self {
        Self {
            mode: app.mode,
            ip: app.bound_ip,
            port: app.bound_port,
            max_image_kb: app.max_image_kb,
            audio_enabled: app.audio_enabled,
            audio_write_enabled: app.audio_write_enabled,
        }
    }
}

/// Seals the answer to one accepted frame. Only [`authenticate`] creates it, so an unauthenticated
/// or replayed request can never obtain a sealed answer.
struct Sealer {
    k_s2c: SessionKey,
    sid: [u8; 16],
    seq_num: u64,
    route: &'static str,
}

impl Sealer {
    fn respond(self, (status, body): Outcome) -> Response {
        let mut nonce = [0u8; NONCE_LEN];
        OsRng.fill_bytes(&mut nonce);
        match seal_response(
            &self.k_s2c,
            status.as_u16(),
            &self.sid,
            self.seq_num,
            nonce,
            self.route,
            &body,
        ) {
            Ok(frame) => {
                (status, [(CONTENT_TYPE, "application/octet-stream")], frame).into_response()
            }
            Err(err) => AppError::Internal(err.to_string()).into_response(),
        }
    }
}

fn to_outcome<T: Serialize>(result: Result<T, AppError>) -> Outcome {
    let encoded = result.and_then(|value| {
        serde_json::to_vec(&value).map_err(|e| AppError::Internal(e.to_string()))
    });
    match encoded {
        Ok(body) => (StatusCode::OK, body),
        Err(err) => err.to_body(),
    }
}

struct Accepted {
    sealer: Sealer,
    settings: Settings,
    session: SessionState,
    generation: u64,
    epoch_changed: bool,
}

/// Cheap checks on the visible header. The session id is not secret, so passing proves nothing.
fn precheck<'a>(app: &'a AppState, header: &LclpHeader) -> Result<&'a SessionState, AppError> {
    let session = app
        .pairing
        .session()
        .filter(|s| bool::from(header.sid.ct_eq(&s.sid)))
        .ok_or(AppError::Unauthorized)?;
    if !session.window.is_fresh(header.seq_num) {
        return Err(AppError::ReplayRejected);
    }
    Ok(session)
}

/// Decrypts a frame and, only if it is genuine and new, records it and advances the key chain.
async fn authenticate(
    srv: &ServerState,
    peer: SocketAddr,
    peer_v4: Ipv4Addr,
    header: LclpHeader,
    frame: Bytes,
    route: &'static str,
) -> Result<(Accepted, Zeroizing<Vec<u8>>), AppError> {
    let result = authenticate_frame(srv, peer_v4, header, frame, route).await;
    match &result {
        Ok((accepted, _)) => {
            srv.rate_limiter.clear(peer.ip());
            srv.uploads.trust(peer.ip());
            tokio::spawn(check_peer_address(
                srv.clone(),
                peer_v4,
                accepted.session.sid,
            ));
        }
        Err(AppError::Internal(_)) => {}
        Err(_) => srv.rate_limiter.record_failure(peer.ip()),
    }
    result
}

async fn authenticate_frame(
    srv: &ServerState,
    peer_v4: Ipv4Addr,
    header: LclpHeader,
    frame: Bytes,
    route: &'static str,
) -> Result<(Accepted, Zeroizing<Vec<u8>>), AppError> {
    let keys = {
        let app = srv.app.read().await;
        precheck(&app, &header)?
            .ratchet
            .keys_for(header.seq_num)
            .ok_or_else(|| AppError::BadRequest("Sequence number is out of range".into()))?
    };

    // Up to 15 MB, so decrypt off the async threads and without holding the state lock.
    let sealed_header = header.clone();
    let k_c2s = keys.c2s.clone();
    let plaintext =
        tokio::task::spawn_blocking(move || decrypt_lclp_payload(&sealed_header, &frame, &k_c2s))
            .await
            .map_err(|e| AppError::Internal(e.to_string()))??;

    let mut app = srv.app.write().await;
    // The pairing may have changed, or a twin of this frame may have won, while decrypting.
    let previous_epoch = precheck(&app, &header)?.ratchet.epoch;
    let (session, newly_confirmed) = app
        .pairing
        .accept_frame(header.seq_num)
        .ok_or(AppError::ReplayRejected)?;
    if newly_confirmed {
        net_service::wake();
        tracing::info!(client = %session.client_name, "Device paired");
        app.send_ui(UiCommand::RefreshTrayStatus);
        app.notify_info(
            "LanClip Paired",
            format!("Paired with {} ({peer_v4})", session.client_name),
        );
    }
    let accepted = Accepted {
        sealer: Sealer {
            k_s2c: keys.s2c,
            sid: header.sid,
            seq_num: header.seq_num,
            route,
        },
        settings: Settings::of(&app),
        epoch_changed: session.ratchet.epoch != previous_epoch,
        session,
        generation: srv.sessions.generation(),
    };
    Ok((accepted, plaintext))
}

/// Saves the used sequence number and key chain. Returns false if they are not on disk.
async fn save_progress(srv: &ServerState, generation: u64, session: SessionState) -> bool {
    match srv.sessions.save(generation, session).await {
        Ok(()) => true,
        Err(SaveError::Stale) => false,
        Err(err @ SaveError::Failed(_)) => {
            tracing::error!(error = %err, "Failed to save sequence number");
            srv.app.read().await.notify_security_warning(
                "LanClip Could Not Save",
                "Session state was not saved to disk. Voice notes are refused until this is fixed.",
            );
            false
        }
    }
}

async fn handle_ping(
    State(srv): State<ServerState>,
    ConnectInfo(peer): ConnectInfo<SocketAddr>,
    body: Bytes,
) -> Result<Response, AppError> {
    let peer_v4 = peer_ipv4(peer)?;
    let header = parse_lclp_header(&body, FLAG_PING)
        .inspect_err(|_| srv.rate_limiter.record_failure(peer.ip()))?;
    let (accepted, _) = authenticate(&srv, peer, peer_v4, header, body, ROUTE_PING).await?;
    if accepted.epoch_changed {
        // New keys must be on disk before they are used.
        save_progress(&srv, accepted.generation, accepted.session).await;
    } else {
        srv.sessions
            .save_soon(accepted.generation, accepted.session);
    }
    let settings = accepted.settings;
    Ok(accepted.sealer.respond(to_outcome(Ok(PingResponse {
        status: "ok",
        mode: settings.mode.as_wire_str(),
        ip: settings.ip,
        port: settings.port,
        max_image_kb: settings.max_image_kb,
        audio_enabled: settings.audio_enabled,
        audio_write_enabled: settings.audio_write_enabled,
    }))))
}

/// The phone ends the pairing. Its session id decides which one, so a late request cannot remove a
/// newer pairing.
async fn handle_unpair(
    State(srv): State<ServerState>,
    ConnectInfo(peer): ConnectInfo<SocketAddr>,
    body: Bytes,
) -> Result<Response, AppError> {
    let peer_v4 = peer_ipv4(peer)?;
    let header = parse_lclp_header(&body, FLAG_UNPAIR)
        .inspect_err(|_| srv.rate_limiter.record_failure(peer.ip()))?;
    let sid = header.sid;
    let (accepted, _) = authenticate(&srv, peer, peer_v4, header, body, ROUTE_UNPAIR).await?;

    let generation = {
        let mut app = srv.app.write().await;
        let current = app.pairing.session().is_some_and(|s| s.sid == sid);
        current.then(|| clear_pairing(&mut app, &srv.sessions))
    };
    let mut result = Ok(UnpairResponse { status: "ok" });
    if let Some(generation) = generation {
        tracing::info!(peer = %redact_ip(peer_v4), "Unpaired by the phone");
        let sessions = srv.sessions.clone();
        let removed = tokio::task::spawn_blocking(move || {
            sessions.delete_blocking(generation, UNPAIR_TIMEOUT)
        })
        .await
        .unwrap_or_else(|err| Err(err.into()));
        let app = srv.app.read().await;
        app.send_ui(UiCommand::RefreshTrayStatus);
        notify_unpaired(&app, &removed);
        if let Err(err) = removed {
            result = Err(AppError::Internal(err.to_string()));
        }
    }
    Ok(accepted.sealer.respond(to_outcome(result)))
}

const HEADER_READ_TIMEOUT: Duration = Duration::from_secs(5);
const BODY_IDLE_TIMEOUT: Duration = Duration::from_secs(5);
const BODY_TOTAL_TIMEOUT: Duration = Duration::from_secs(30);

/// Reads a media frame in two steps, so nothing large is buffered for an unknown sender.
struct FrameUpload {
    body: Body,
    buf: Vec<u8>,
}

impl FrameUpload {
    fn new(body: Body) -> Self {
        Self {
            body,
            buf: Vec::new(),
        }
    }

    /// Appends the next chunk. Returns false at the end of the body.
    async fn read_chunk(&mut self, limit: usize) -> Result<bool, AppError> {
        while let Some(frame) = self.body.frame().await {
            let frame =
                frame.map_err(|_| AppError::BadRequest("Request body was interrupted".into()))?;
            if let Ok(data) = frame.into_data() {
                if self.buf.len() + data.len() > limit {
                    return Err(AppError::TooLarge);
                }
                self.buf.extend_from_slice(&data);
                return Ok(true);
            }
        }
        Ok(false)
    }

    async fn read_header(&mut self, headers: &HeaderMap) -> Result<LclpHeader, AppError> {
        tokio::time::timeout(HEADER_READ_TIMEOUT, async {
            while self.buf.len() < LCLP_HEADER_LEN && self.read_chunk(MAX_IMAGE_BYTES).await? {}
            Ok::<_, AppError>(())
        })
        .await
        .map_err(|_| AppError::UploadTimeout)??;

        let header = parse_lclp_prefix(
            &self.buf,
            FLAG_JPEG | FLAG_WEBP | FLAG_AUDIO_WAV | FLAG_BUNDLE_MEDIA,
        )?;
        let total = LCLP_HEADER_LEN + header.ciphertext_len as usize;
        if total > MAX_IMAGE_BYTES {
            return Err(AppError::TooLarge);
        }
        if let Some(declared) = headers.get(CONTENT_LENGTH) {
            let declared = declared.to_str().ok().and_then(|v| v.parse::<usize>().ok());
            if declared != Some(total) {
                return Err(AppError::BadRequest(
                    "Content-Length does not match the frame".into(),
                ));
            }
        }
        Ok(header)
    }

    async fn read_rest(mut self, header: &LclpHeader) -> Result<Vec<u8>, AppError> {
        let total = LCLP_HEADER_LEN + header.ciphertext_len as usize;
        tokio::time::timeout(BODY_TOTAL_TIMEOUT, async {
            loop {
                match tokio::time::timeout(BODY_IDLE_TIMEOUT, self.read_chunk(total)).await {
                    Ok(Ok(true)) => {}
                    Ok(Ok(false)) => return Ok(()),
                    Ok(Err(err)) => return Err(err),
                    Err(_) => return Err(AppError::UploadTimeout),
                }
            }
        })
        .await
        .map_err(|_| AppError::UploadTimeout)??;
        if self.buf.len() != total {
            return Err(AppError::BadRequest(
                "Frame length mismatch with CiphertextLen".into(),
            ));
        }
        Ok(self.buf)
    }
}

async fn handle_image(
    State(srv): State<ServerState>,
    ConnectInfo(peer): ConnectInfo<SocketAddr>,
    headers: HeaderMap,
    body: Body,
) -> Result<Response, AppError> {
    let peer_v4 = peer_ipv4(peer)?;
    let started = Instant::now();
    let request_id = OsRng.next_u32();

    // Read and check only the 46-byte header before accepting the rest of the body.
    let mut upload = FrameUpload::new(body);
    let header = upload
        .read_header(&headers)
        .await
        .inspect_err(|_| srv.rate_limiter.record_failure(peer.ip()))?;
    precheck(&*srv.app.read().await, &header)
        .map(|_| ())
        .inspect_err(|_| srv.rate_limiter.record_failure(peer.ip()))?;
    let permit = srv.uploads.acquire(peer.ip()).await.ok_or(AppError::Busy)?;
    let frame = Bytes::from(upload.read_rest(&header).await?);
    let receive_ms = started.elapsed().as_millis() as u64;

    let flags = header.flags;
    let (accepted, mut plaintext) =
        authenticate(&srv, peer, peer_v4, header, frame, ROUTE_IMAGE).await?;
    drop(permit);

    let verify_ms = started.elapsed().as_millis() as u64 - receive_ms;

    // The used number is committed before any slow work, and on disk before any Groq call, so a
    // crash mid-transcription cannot let an attacker replay an audio frame.
    let client_name = accepted.session.client_name.clone();
    let sid = accepted.session.sid;
    let seq_saved = save_progress(&srv, accepted.generation, accepted.session).await;

    if plaintext.len() < DELIVERY_ID_LEN {
        let err = AppError::BadRequest("Media frame has no delivery ID".into());
        return Ok(accepted.sealer.respond(err.to_body()));
    }
    let mut id: DeliveryId = [0; DELIVERY_ID_LEN];
    id.copy_from_slice(&plaintext[..DELIVERY_ID_LEN]);
    plaintext.drain(..DELIVERY_ID_LEN);

    let slot = match srv.deliveries.begin(id) {
        Begin::Repeat(slot) => {
            tracing::info!("Repeated delivery answered with the first result");
            slot
        }
        Begin::New(publish, slot) => {
            let job = MediaJob {
                srv: srv.clone(),
                peer: peer_v4,
                client_name,
                sid,
                window: srv.desktop.foreground_window(),
                seq_saved,
                flags,
                started,
                receive_ms,
                verify_ms,
            };
            let span = tracing::info_span!("media", request = format_args!("{request_id:08x}"));
            // A separate task, so losing the connection does not lose the result.
            tokio::spawn(
                async move {
                    publish.send_replace(Some(to_outcome(job.run(plaintext).await)));
                }
                .instrument(span),
            );
            slot
        }
    };
    let result = outcome(slot)
        .await
        .unwrap_or_else(|| AppError::Internal("Delivery task failed".into()).to_body());
    Ok(accepted.sealer.respond(result))
}

/// One authenticated media frame on its way to the clipboard.
struct MediaJob {
    srv: ServerState,
    peer: Ipv4Addr,
    client_name: String,
    /// The pairing that sent this frame.
    sid: [u8; 16],
    /// The window in front when the frame arrived.
    window: isize,
    seq_saved: bool,
    flags: u8,
    started: Instant,
    receive_ms: u64,
    verify_ms: u64,
}

/// What happened to the audio part, as reported to the phone.
struct AudioResult {
    transcript: Option<Zeroizing<String>>,
    status: Option<&'static str>,
    /// True if Groq was asked, which can take long enough for the user to change windows.
    attempted: bool,
}

impl MediaJob {
    async fn run(&self, plaintext: Zeroizing<Vec<u8>>) -> Result<ImageResponse, AppError> {
        let result = self.process(plaintext).await;
        // By code, because the error may be wrapped to mention a saved image.
        if matches!(&result, Err(err) if err.status_and_code().1 == "DISABLED") {
            self.srv.app.read().await.notify_info(
                "LanClip Transfer Rejected",
                format!(
                    "Blocked incoming media from {} (Host is Disabled)",
                    self.peer
                ),
            );
        }
        result
    }

    async fn process(&self, plaintext: Zeroizing<Vec<u8>>) -> Result<ImageResponse, AppError> {
        let Settings {
            mode,
            audio_enabled,
            audio_write_enabled,
            ..
        } = {
            let app = self.srv.app.read().await;
            if !is_current(&app, &self.sid) {
                return Err(AppError::Unauthorized);
            }
            Settings::of(&app)
        };
        if mode == OperatingMode::Disabled {
            return Err(AppError::Disabled);
        }

        let has_image = self.flags != FLAG_AUDIO_WAV;
        let decision =
            AudioPolicyGate::evaluate(mode, audio_enabled, audio_write_enabled, has_image);
        if !has_image && matches!(decision, AudioPolicyDecision::RejectAudioOnly) {
            self.srv.app.read().await.notify_info(
                "LanClip Audio Rejected",
                format!(
                    "Ignored voice note from {} ({}) — Audio is disabled on PC",
                    self.client_name, self.peer
                ),
            );
            return Err(AppError::AudioDisabled);
        }

        let wants_audio = matches!(decision, AudioPolicyDecision::Transcribe(_));
        if wants_audio && !self.seq_saved && !has_image {
            return Err(AppError::SessionNotSaved);
        }
        let keep_audio = wants_audio && self.seq_saved;
        let incoming_bytes = plaintext.len();
        let parsed = parse_media_envelope(self.flags, plaintext, keep_audio)?;

        let stage = Instant::now();
        let audio = match (decision, parsed.wav_bytes) {
            (AudioPolicyDecision::Transcribe(permit), Some(wav)) => {
                self.transcribe(permit, wav, has_image).await?
            }
            _ => AudioResult {
                transcript: None,
                status: (self.flags == FLAG_BUNDLE_MEDIA).then_some(if wants_audio {
                    "failed"
                } else {
                    "ignored"
                }),
                attempted: false,
            },
        };
        let transcribe_ms = stage.elapsed().as_millis() as u64;
        let has_transcript = audio.transcript.is_some();
        let stage = Instant::now();
        let expected_window = audio.attempted.then_some(self.window);
        let delivered = self
            .deliver(parsed.image, audio.transcript, expected_window)
            .await?;
        let deliver_ms = stage.elapsed().as_millis() as u64;
        let now = Settings::of(&*self.srv.app.read().await);

        tracing::info!(
            client = %self.client_name,
            peer = %redact_ip(self.peer),
            incoming_bytes,
            dib_bytes = delivered.dib_bytes,
            max_image_kb = ?now.max_image_kb,
            saved_to_documents = delivered.saved,
            audio_status = ?audio.status,
            status = delivered.status(),
            copy_reason = ?delivered.reason,
            receive_ms = self.receive_ms,
            verify_ms = self.verify_ms,
            transcribe_ms,
            decode_ms = delivered.decode_ms,
            deliver_ms,
            total_ms = self.started.elapsed().as_millis() as u64,
            "Media frame processed"
        );
        self.notify(&delivered, audio.status, has_image, has_transcript)
            .await;
        Ok(ImageResponse {
            status: delivered.status(),
            max_image_kb: now.max_image_kb,
            audio_status: audio.status,
            mode: now.mode.as_wire_str(),
            audio_enabled: now.audio_enabled,
            audio_write_enabled: now.audio_write_enabled,
            image_status: delivered.image.map(Part::as_wire_str),
            text_status: delivered.text.map(Part::as_wire_str),
            copy_reason: delivered.reason.map(|reason| reason.as_wire_str()),
            saved: delivered.saved,
        })
    }

    /// Needs a permit from the audio policy gate. With an image present, audio problems are
    /// reported but do not stop the image.
    async fn transcribe(
        &self,
        permit: TranscriptionPermit,
        wav: Zeroizing<Vec<u8>>,
        has_image: bool,
    ) -> Result<AudioResult, AppError> {
        let only_status = |status| AudioResult {
            transcript: None,
            status: Some(status),
            attempted: false,
        };
        let validation = tokio::task::spawn_blocking(move || SanitizedWavAudio::from_raw_wav(wav))
            .await
            .map_err(|e| AppError::Internal(e.to_string()))?;
        let speech = match validation {
            Ok(WavValidationOutcome::Speech(speech)) => speech,
            Ok(WavValidationOutcome::SilenceOnly) => {
                tracing::info!("Skipped Groq transcription for silence-only audio");
                return Ok(only_status("silence"));
            }
            Err(err) if has_image => {
                tracing::warn!(error = %err, "Ignored invalid bundled audio; continuing with image");
                return Ok(only_status("failed"));
            }
            Err(err) => return Err(err),
        };
        match self.srv.groq.transcribe(&permit, speech).await {
            Ok(text) => Ok(AudioResult {
                transcript: Some(Zeroizing::new(text)),
                status: Some("transcribed"),
                attempted: true,
            }),
            Err(err) => {
                let key_missing = matches!(err, AppError::GroqKeyMissing);
                let app = self.srv.app.read().await;
                if key_missing {
                    app.notify_security_warning(
                        "Groq API Key Missing",
                        "Set User env var GROQ_API_KEY_LANCLIP to transcribe voice notes.",
                    );
                } else {
                    app.notify_info(
                        "LanClip Audio Failed",
                        "Voice note transcription failed. Check internet connection or Groq quota.",
                    );
                }
                if !has_image {
                    return Err(err);
                }
                Ok(AudioResult {
                    attempted: true,
                    ..only_status(if key_missing { "key_missing" } else { "failed" })
                })
            }
        }
    }

    /// Writes to the clipboard, one delivery at a time so concurrent pastes cannot interleave.
    async fn deliver(
        &self,
        image: Option<ParsedImagePart>,
        text: Option<Zeroizing<String>>,
        expected_window: Option<isize>,
    ) -> Result<Delivered, AppError> {
        let desktop = self.srv.desktop.clone();
        let app = self.srv.app.clone();
        let sid = self.sid;
        let _delivery_guard = self.srv.delivery_lock.lock().await;
        tokio::task::spawn_blocking(move || {
            // Locked only for each read. The tray thread needs the lock while this sleeps.
            let live = || {
                let app = app.blocking_read();
                Live {
                    mode: app.mode,
                    same_session: is_current(&app, &sid),
                    max_image_kb: app.max_image_kb,
                    save_to_documents: app.save_to_documents,
                    allow_history: app.allow_clipboard_history,
                }
            };
            Delivery {
                desktop: &*desktop,
                live: &live,
                expected_window,
            }
            .run(image, text)
        })
        .await
        .map_err(|e| AppError::Internal(e.to_string()))?
    }

    async fn notify(
        &self,
        delivered: &Delivered,
        audio_status: Option<&str>,
        has_image: bool,
        has_transcript: bool,
    ) {
        let from = format!("{} ({})", self.client_name, self.peer);
        let pasted = delivered.status() == "pasted";
        let verb = if pasted { "Paste sent for" } else { "Copied" };
        let app = self.srv.app.read().await;
        let only_image_pasted =
            delivered.image == Some(Part::Pasted) && delivered.text == Some(Part::Copied);
        if delivered.text == Some(Part::Failed) {
            app.notify_info(
                "LanClip Delivery Notice",
                format!("{verb} the image, but the text could not be delivered."),
            );
        } else if let Some(reason) = delivered.reason {
            let notice = reason.notice();
            app.notify_info(
                "LanClip Delivery Notice",
                if only_image_pasted {
                    format!("Image paste sent. For the text: {notice}")
                } else {
                    notice.into()
                },
            );
        } else if only_image_pasted {
            app.notify_info(
                "LanClip Delivery Notice",
                "Image paste sent. The text was only copied.",
            );
        } else if has_image && has_transcript {
            app.notify_info(
                "LanClip Image + Voice Received",
                format!("{verb} image and transcribed note from {from}"),
            );
        } else if has_image {
            let suffix = match audio_status {
                Some("ignored") => " (audio ignored)",
                Some("key_missing") => " (Groq key missing)",
                Some("failed") => " (audio failed)",
                Some("silence") => " (audio silent)",
                _ => "",
            };
            let saved = if delivered.saved {
                " & saved to Documents\\LanClip"
            } else {
                ""
            };
            app.notify_info(
                "LanClip Image Received",
                format!("{verb} photo from {from}{saved}{suffix}"),
            );
        } else if has_transcript {
            app.notify_info(
                "LanClip Voice Note Received",
                format!("{verb} transcribed text from {from}"),
            );
        } else {
            app.notify_info(
                "LanClip Voice Note Skipped",
                format!("No speech detected in audio from {from}"),
            );
        }
    }
}

fn is_current(app: &AppState, sid: &[u8; 16]) -> bool {
    app.pairing.session().is_some_and(|s| s.sid == *sid)
}

#[cfg(test)]
mod tests {
    use super::*;
    use axum::http::Request;
    use std::collections::HashMap;
    use std::sync::Mutex;
    use tower::ServiceExt;

    use crate::crypto::{
        build_handshake_request_for_test, build_lclp_frame_for_test, generate_ephemeral_pairing,
    };
    use crate::delivery::testing::FakeDesktop;
    use crate::persistence::{FailingSessionBackend, MemorySessionBackend, SessionBackend};
    use crate::session_keys::open_response_for_test;
    use crate::state::{MacResolver, ServerStatus};

    fn memory_store() -> Arc<SessionStore> {
        Arc::new(SessionStore::new(Arc::new(MemorySessionBackend::default())))
    }

    /// Media plaintext as the phone builds it: a delivery ID, then the payload.
    fn media(id: u8, payload: &[u8]) -> Vec<u8> {
        [&[id; DELIVERY_ID_LEN], payload].concat()
    }

    /// Reads a plain JSON body, or opens a sealed one with the test session's key.
    fn body_json(bytes: &[u8]) -> serde_json::Value {
        if !bytes.starts_with(b"LCLP") {
            return serde_json::from_slice(bytes).unwrap_or_default();
        }
        let sid: [u8; 16] = bytes[8..24].try_into().unwrap();
        let seq = u64::from_be_bytes(bytes[24..32].try_into().unwrap());
        let key = Zeroizing::new(SessionState::TEST_S2C);
        let (_, body) = [ROUTE_PING, ROUTE_IMAGE, ROUTE_UNPAIR]
            .iter()
            .find_map(|route| open_response_for_test(&key, &sid, seq, route, bytes))
            .expect("sealed answer should open with the session key");
        serde_json::from_slice(&body).unwrap()
    }

    struct MockMacResolver(Mutex<HashMap<Ipv4Addr, [u8; 6]>>);

    impl MacResolver for MockMacResolver {
        fn resolve_peer_mac(&self, peer_ip: Ipv4Addr, _host_ip: Ipv4Addr) -> Option<[u8; 6]> {
            self.0.lock().unwrap().get(&peer_ip).copied()
        }
    }

    fn test_app_and_rx(
        mode: OperatingMode,
        pairing: PairingState,
        notifications_enabled: bool,
        mac_map: Vec<(Ipv4Addr, [u8; 6])>,
    ) -> (Router, mpsc_rx_alias::Receiver<UiCommand>) {
        let (tx, rx) = tokio::sync::mpsc::channel(64);
        let mut map = HashMap::new();
        for (ip, mac) in mac_map {
            map.insert(ip, mac);
        }
        let state = Arc::new(tokio::sync::RwLock::new(AppState {
            mode,
            pairing,
            notifications_enabled,
            max_image_kb: None,
            save_to_documents: false,
            allow_clipboard_history: false,
            audio_enabled: false,
            audio_write_enabled: false,
            host_name: "TEST-HOST".into(),
            bound_ip: Ipv4Addr::new(192, 168, 1, 10),
            netmask: Ipv4Addr::new(255, 255, 255, 0),
            bound_port: 54821,
            server: ServerStatus::Running,
            ui_tx: Some(tx),
            mac_resolver: Arc::new(MockMacResolver(Mutex::new(map))),
            unrecognized_mac: None,
            preferred_adapter: None,
            adapters: Vec::new(),
        }));
        let router = build_router(state, Arc::new(RateLimiter::default()), memory_store());
        (router, rx)
    }

    use tokio::sync::mpsc as mpsc_rx_alias;

    fn with_connect_info(mut req: Request<Body>, ip: Ipv4Addr) -> Request<Body> {
        req.extensions_mut()
            .insert(ConnectInfo(SocketAddr::new(IpAddr::V4(ip), 44444)));
        req
    }

    #[tokio::test]
    async fn rejects_browser_origin_and_missing_client_header() {
        let (app, _) = test_app_and_rx(
            OperatingMode::CopyOnly,
            PairingState::Unpaired,
            true,
            vec![],
        );
        let req = with_connect_info(
            Request::builder()
                .method("POST")
                .uri(ROUTE_PING)
                .header("Origin", "https://evil.example")
                .header("X-LanClip-Client", "android-v1")
                .body(Body::empty())
                .unwrap(),
            Ipv4Addr::new(192, 168, 1, 50),
        );
        let resp = app.clone().oneshot(req).await.unwrap();
        assert_eq!(resp.status(), StatusCode::FORBIDDEN);

        let req2 = with_connect_info(
            Request::builder()
                .method("POST")
                .uri(ROUTE_PING)
                .body(Body::empty())
                .unwrap(),
            Ipv4Addr::new(192, 168, 1, 50),
        );
        let resp2 = app.oneshot(req2).await.unwrap();
        assert_eq!(resp2.status(), StatusCode::FORBIDDEN);
    }

    #[tokio::test]
    async fn rejects_off_subnet_peer() {
        let (app, mut rx) = test_app_and_rx(
            OperatingMode::CopyOnly,
            PairingState::Unpaired,
            false,
            vec![],
        );
        let req = with_connect_info(
            Request::builder()
                .method("POST")
                .uri(ROUTE_PING)
                .header("X-LanClip-Client", "android-v1")
                .body(Body::empty())
                .unwrap(),
            Ipv4Addr::new(10, 0, 0, 5),
        );
        let resp = app.oneshot(req).await.unwrap();
        assert_eq!(resp.status(), StatusCode::FORBIDDEN);
        // Security warning fires even when notifications are disabled
        assert!(matches!(
            rx.try_recv(),
            Ok(UiCommand::NotifySecurityWarning { .. })
        ));
    }

    #[tokio::test]
    async fn replay_and_mac_mismatch_and_disabled_checks() {
        let sid = [0xAA; 16];
        let k_c2s = [0x42; 32];
        let paired_mac = [0xDE, 0xAD, 0xBE, 0xEF, 0x00, 0x01];
        let rogue_mac = [0xCA, 0xFE, 0xBA, 0xBE, 0x00, 0x02];
        let phone_ip = Ipv4Addr::new(192, 168, 1, 50);
        let rogue_ip = Ipv4Addr::new(192, 168, 1, 77);

        let session = SessionState::for_test(sid, k_c2s, Some(paired_mac));

        let (app, mut rx) = test_app_and_rx(
            OperatingMode::CopyOnly,
            PairingState::Paired(session),
            false, // notifications disabled!
            vec![(phone_ip, paired_mac), (rogue_ip, rogue_mac)],
        );

        // 1. Valid ping seq=1
        let ping1 = build_lclp_frame_for_test(FLAG_PING, &sid, 1, [1, 2, 3, 4], &k_c2s, &[]);
        let req1 = with_connect_info(
            Request::builder()
                .method("POST")
                .uri(ROUTE_PING)
                .header("X-LanClip-Client", "android-v1")
                .body(Body::from(ping1.clone()))
                .unwrap(),
            phone_ip,
        );
        let resp1 = app.clone().oneshot(req1).await.unwrap();
        assert_eq!(resp1.status(), StatusCode::OK);
        // Normal notifications disabled -> no NotifyInfo queued
        assert!(rx.try_recv().is_err());

        // 2. Replay ping seq=1 -> 409 Conflict
        let req2 = with_connect_info(
            Request::builder()
                .method("POST")
                .uri(ROUTE_PING)
                .header("X-LanClip-Client", "android-v1")
                .body(Body::from(ping1))
                .unwrap(),
            phone_ip,
        );
        let resp2 = app.clone().oneshot(req2).await.unwrap();
        assert_eq!(resp2.status(), StatusCode::CONFLICT);

        // 3. The right key from a new hardware address is accepted, with a forced warning.
        let ping2 = build_lclp_frame_for_test(FLAG_PING, &sid, 2, [5, 6, 7, 8], &k_c2s, &[]);
        let req3 = with_connect_info(
            Request::builder()
                .method("POST")
                .uri(ROUTE_PING)
                .header("X-LanClip-Client", "android-v1")
                .body(Body::from(ping2))
                .unwrap(),
            rogue_ip,
        );
        let resp3 = app.clone().oneshot(req3).await.unwrap();
        assert_eq!(resp3.status(), StatusCode::OK);
        let warned = tokio::time::timeout(Duration::from_secs(2), async {
            while let Some(cmd) = rx.recv().await {
                if matches!(cmd, UiCommand::NotifySecurityWarning { .. }) {
                    return true;
                }
            }
            false
        });
        assert!(warned.await.unwrap());
    }

    #[tokio::test]
    async fn rate_limiter_blocks_after_five_failures() {
        let (app, _) = test_app_and_rx(
            OperatingMode::CopyOnly,
            PairingState::Unpaired,
            false,
            vec![],
        );
        let peer_ip = Ipv4Addr::new(192, 168, 1, 88);

        for attempt in 0..6 {
            let req = with_connect_info(
                Request::builder()
                    .method("POST")
                    .uri(ROUTE_PING)
                    .header("X-LanClip-Client", "android-v1")
                    .body(Body::from(vec![0u8; 10]))
                    .unwrap(),
                peer_ip,
            );
            let resp = app.clone().oneshot(req).await.unwrap();
            if attempt < 5 {
                assert_eq!(resp.status(), StatusCode::BAD_REQUEST);
            } else {
                assert_eq!(resp.status(), StatusCode::TOO_MANY_REQUESTS);
            }
        }
    }

    #[tokio::test]
    async fn ping_returns_configured_max_image_kb() {
        let sid = [0xBB; 16];
        let k_c2s = [0x33; 32];
        let phone_mac = [0x12, 0x34, 0x56, 0x78, 0x9A, 0xBC];
        let phone_ip = Ipv4Addr::new(192, 168, 1, 51);
        let session = SessionState::for_test(sid, k_c2s, Some(phone_mac));
        let (tx, mut rx) = tokio::sync::mpsc::channel(64);
        let mut map = HashMap::new();
        map.insert(phone_ip, phone_mac);
        let state = Arc::new(tokio::sync::RwLock::new(AppState {
            mode: OperatingMode::CopyOnly,
            pairing: PairingState::Paired(session),
            notifications_enabled: true,
            max_image_kb: Some(150),
            save_to_documents: false,
            allow_clipboard_history: false,
            audio_enabled: false,
            audio_write_enabled: false,
            host_name: "TEST-HOST".into(),
            bound_ip: Ipv4Addr::new(192, 168, 1, 10),
            netmask: Ipv4Addr::new(255, 255, 255, 0),
            bound_port: 54821,
            server: ServerStatus::Running,
            ui_tx: Some(tx),
            mac_resolver: Arc::new(MockMacResolver(Mutex::new(map))),
            unrecognized_mac: None,
            preferred_adapter: None,
            adapters: Vec::new(),
        }));
        let app = build_router(state, Arc::new(RateLimiter::default()), memory_store());

        let ping = build_lclp_frame_for_test(FLAG_PING, &sid, 1, [9, 8, 7, 6], &k_c2s, &[]);
        let req = with_connect_info(
            Request::builder()
                .method("POST")
                .uri(ROUTE_PING)
                .header("X-LanClip-Client", "android-v1")
                .body(Body::from(ping))
                .unwrap(),
            phone_ip,
        );
        let resp = app.oneshot(req).await.unwrap();
        assert_eq!(resp.status(), StatusCode::OK);
        let bytes = resp.into_body().collect().await.unwrap().to_bytes();
        let json: serde_json::Value = body_json(&bytes);
        assert_eq!(json["max_image_kb"], 150);
        assert_eq!(json["ip"], "192.168.1.10");
        assert_eq!(json["port"], 54821);
        assert!(
            rx.try_recv().is_err(),
            "Heartbeat ping should not emit a toast notification"
        );
    }

    #[tokio::test]
    async fn disabled_mode_rejects_image_without_clipboard_or_save() {
        let sid = [0xCC; 16];
        let k_c2s = [0x55; 32];
        let phone_mac = [0xAA, 0xBB, 0xCC, 0x11, 0x22, 0x33];
        let phone_ip = Ipv4Addr::new(192, 168, 1, 52);
        let session = SessionState::for_test(sid, k_c2s, Some(phone_mac));
        let (tx, _rx) = tokio::sync::mpsc::channel(64);
        let mut map = HashMap::new();
        map.insert(phone_ip, phone_mac);
        let state = Arc::new(tokio::sync::RwLock::new(AppState {
            mode: OperatingMode::Disabled,
            pairing: PairingState::Paired(session),
            notifications_enabled: false,
            max_image_kb: None,
            save_to_documents: true,
            allow_clipboard_history: false,
            audio_enabled: false,
            audio_write_enabled: false,
            host_name: "TEST-HOST".into(),
            bound_ip: Ipv4Addr::new(192, 168, 1, 10),
            netmask: Ipv4Addr::new(255, 255, 255, 0),
            bound_port: 54821,
            server: ServerStatus::Running,
            ui_tx: Some(tx),
            mac_resolver: Arc::new(MockMacResolver(Mutex::new(map))),
            unrecognized_mac: None,
            preferred_adapter: None,
            adapters: Vec::new(),
        }));
        let app = build_router(state, Arc::new(RateLimiter::default()), memory_store());

        let img_frame =
            build_lclp_frame_for_test(FLAG_JPEG, &sid, 1, [1, 2, 3, 4], &k_c2s, &media(1, b"fake"));
        let req = with_connect_info(
            Request::builder()
                .method("POST")
                .uri(ROUTE_IMAGE)
                .header("X-LanClip-Client", "android-v1")
                .body(Body::from(img_frame))
                .unwrap(),
            phone_ip,
        );
        let resp = app.oneshot(req).await.unwrap();
        assert_eq!(resp.status(), StatusCode::FORBIDDEN);
        let bytes = resp.into_body().collect().await.unwrap().to_bytes();
        let json: serde_json::Value = body_json(&bytes);
        assert_eq!(json["error"], "DISABLED");
    }

    #[tokio::test]
    async fn forged_high_seq_image_does_not_advance_replay_window() {
        let sid = [0xDD; 16];
        let k_c2s = [0x77; 32];
        let phone_mac = [0x11, 0x22, 0x33, 0x44, 0x55, 0x66];
        let phone_ip = Ipv4Addr::new(192, 168, 1, 53);
        let session = SessionState::for_test(sid, k_c2s, Some(phone_mac));
        let (app, _rx) = test_app_and_rx(
            OperatingMode::CopyOnly,
            PairingState::Paired(session),
            false,
            vec![(phone_ip, phone_mac)],
        );

        let mut forged = build_lclp_frame_for_test(
            FLAG_JPEG,
            &sid,
            999,
            [1, 2, 3, 4],
            &k_c2s,
            &media(1, b"fake"),
        );
        let last = forged.len() - 1;
        forged[last] ^= 0xFF;

        let req_bad = with_connect_info(
            Request::builder()
                .method("POST")
                .uri(ROUTE_IMAGE)
                .header("X-LanClip-Client", "android-v1")
                .body(Body::from(forged))
                .unwrap(),
            phone_ip,
        );
        let resp_bad = app.clone().oneshot(req_bad).await.unwrap();
        assert_eq!(resp_bad.status(), StatusCode::BAD_REQUEST);

        // Legitimate frame with seq_num=1 must still succeed because AEAD failure didn't bump window.
        let valid_ping = build_lclp_frame_for_test(FLAG_PING, &sid, 1, [2, 3, 4, 5], &k_c2s, &[]);
        let req_ok = with_connect_info(
            Request::builder()
                .method("POST")
                .uri(ROUTE_PING)
                .header("X-LanClip-Client", "android-v1")
                .body(Body::from(valid_ping))
                .unwrap(),
            phone_ip,
        );
        let resp_ok = app.oneshot(req_ok).await.unwrap();
        assert_eq!(resp_ok.status(), StatusCode::OK);
    }

    fn build_test_router_skip_clipboard(
        mode: OperatingMode,
        pairing: PairingState,
        audio_enabled: bool,
        audio_write_enabled: bool,
        mac_map: Vec<(Ipv4Addr, [u8; 6])>,
    ) -> Router {
        let (tx, _rx) = tokio::sync::mpsc::channel(64);
        let mut map = HashMap::new();
        for (ip, mac) in mac_map {
            map.insert(ip, mac);
        }
        let app = Arc::new(tokio::sync::RwLock::new(AppState {
            mode,
            pairing,
            notifications_enabled: false,
            max_image_kb: None,
            save_to_documents: false,
            allow_clipboard_history: false,
            audio_enabled,
            audio_write_enabled,
            host_name: "TEST-HOST".into(),
            bound_ip: Ipv4Addr::new(192, 168, 1, 10),
            netmask: Ipv4Addr::new(255, 255, 255, 0),
            bound_port: 54821,
            server: ServerStatus::Running,
            ui_tx: Some(tx),
            mac_resolver: Arc::new(MockMacResolver(Mutex::new(map))),
            unrecognized_mac: None,
            preferred_adapter: None,
            adapters: Vec::new(),
        }));
        let rate_limiter = Arc::new(RateLimiter::default());
        router_for(ServerState {
            app,
            rate_limiter,
            groq: Arc::new(GroqClient::default()),
            delivery_lock: Arc::default(),
            handshake_lock: Arc::default(),
            uploads: Arc::default(),
            deliveries: Arc::default(),
            sessions: memory_store(),
            desktop: Arc::<FakeDesktop>::default(),
        })
    }

    #[tokio::test]
    async fn audio_only_rejected_post_auth_without_unauth_oracle() {
        let sid = [0x12; 16];
        let k_c2s = [0x34; 32];
        let phone_mac = [0x01, 0x02, 0x03, 0x04, 0x05, 0x06];
        let phone_ip = Ipv4Addr::new(192, 168, 1, 60);
        let session = SessionState::for_test(sid, k_c2s, Some(phone_mac));
        let app = build_test_router_skip_clipboard(
            OperatingMode::CopyOnly,
            PairingState::Paired(session),
            false,
            false,
            vec![(phone_ip, phone_mac)],
        );

        // Wrong SID must return 401 UNAUTHORIZED (must NOT leak AUDIO_DISABLED oracle).
        let unauth_wav = build_lclp_frame_for_test(
            FLAG_AUDIO_WAV,
            &[0xFF; 16],
            1,
            [1, 2, 3, 4],
            &k_c2s,
            &media(1, b"fake"),
        );
        let resp_unauth = app
            .clone()
            .oneshot(with_connect_info(
                Request::builder()
                    .method("POST")
                    .uri(ROUTE_IMAGE)
                    .header("X-LanClip-Client", "android-v1")
                    .body(Body::from(unauth_wav))
                    .unwrap(),
                phone_ip,
            ))
            .await
            .unwrap();
        assert_eq!(resp_unauth.status(), StatusCode::UNAUTHORIZED);

        // Valid authenticated audio-only with audio_enabled=false returns 403 AUDIO_DISABLED.
        let valid_wav = build_lclp_frame_for_test(
            FLAG_AUDIO_WAV,
            &sid,
            1,
            [1, 2, 3, 4],
            &k_c2s,
            &media(1, b"fake"),
        );
        let resp = app
            .oneshot(with_connect_info(
                Request::builder()
                    .method("POST")
                    .uri(ROUTE_IMAGE)
                    .header("X-LanClip-Client", "android-v1")
                    .body(Body::from(valid_wav))
                    .unwrap(),
                phone_ip,
            ))
            .await
            .unwrap();
        assert_eq!(resp.status(), StatusCode::FORBIDDEN);
        let bytes = resp.into_body().collect().await.unwrap().to_bytes();
        let json: serde_json::Value = body_json(&bytes);
        assert_eq!(json["error"], "AUDIO_DISABLED");
    }

    #[tokio::test]
    async fn bundle_with_writing_off_ignores_audio_and_skips_groq_completely() {
        use image::{ImageBuffer, ImageFormat, Rgba};
        use std::io::Cursor;

        let sid = [0x21; 16];
        let k_c2s = [0x43; 32];
        let phone_mac = [0xAA, 0x00, 0xBB, 0x00, 0xCC, 0x01];
        let phone_ip = Ipv4Addr::new(192, 168, 1, 61);
        let session = SessionState::for_test(sid, k_c2s, Some(phone_mac));
        let app = build_test_router_skip_clipboard(
            OperatingMode::CopyOnly,
            PairingState::Paired(session),
            true,  // audio enabled
            false, // write-with-image DISABLED -> must ignore audio & never call Groq
            vec![(phone_ip, phone_mac)],
        );

        let img: ImageBuffer<Rgba<u8>, Vec<u8>> =
            ImageBuffer::from_pixel(4, 4, Rgba([20, 180, 160, 255]));
        let mut jpg = Vec::new();
        image::DynamicImage::ImageRgba8(img)
            .to_rgb8()
            .write_to(&mut Cursor::new(&mut jpg), ImageFormat::Jpeg)
            .unwrap();

        let fake_audio = b"NOT_EVEN_PARSED_WHEN_IGNORED";
        let mut bundle = Vec::new();
        bundle.push(crate::audio::BUNDLE_ENVELOPE_VERSION);
        bundle.push(FLAG_JPEG);
        bundle.extend_from_slice(&(jpg.len() as u32).to_be_bytes());
        bundle.extend_from_slice(&jpg);
        bundle.extend_from_slice(&(fake_audio.len() as u32).to_be_bytes());
        bundle.extend_from_slice(fake_audio);

        let frame = build_lclp_frame_for_test(
            FLAG_BUNDLE_MEDIA,
            &sid,
            1,
            [9, 8, 7, 6],
            &k_c2s,
            &media(1, &bundle),
        );
        let resp = app
            .clone()
            .oneshot(with_connect_info(
                Request::builder()
                    .method("POST")
                    .uri(ROUTE_IMAGE)
                    .header("X-LanClip-Client", "android-v1")
                    .body(Body::from(frame))
                    .unwrap(),
                phone_ip,
            ))
            .await
            .unwrap();
        assert_eq!(resp.status(), StatusCode::OK);
        let bytes = resp.into_body().collect().await.unwrap().to_bytes();
        let json: serde_json::Value = body_json(&bytes);
        assert_eq!(json["status"], "copied");
        assert_eq!(json["audio_status"], "ignored");

        // Malformed trailing byte must return 400 BAD_REQUEST.
        let mut bad_bundle = bundle;
        bad_bundle.push(0xFF);
        let bad_frame = build_lclp_frame_for_test(
            FLAG_BUNDLE_MEDIA,
            &sid,
            2,
            [1, 1, 1, 1],
            &k_c2s,
            &media(2, &bad_bundle),
        );
        let resp_bad = app
            .oneshot(with_connect_info(
                Request::builder()
                    .method("POST")
                    .uri(ROUTE_IMAGE)
                    .header("X-LanClip-Client", "android-v1")
                    .body(Body::from(bad_frame))
                    .unwrap(),
                phone_ip,
            ))
            .await
            .unwrap();
        assert_eq!(resp_bad.status(), StatusCode::BAD_REQUEST);
    }

    #[tokio::test]
    async fn disabled_mode_rejects_audio_only_and_forged_high_seq_audio_does_not_bump_window() {
        let sid = [0x33; 16];
        let k_c2s = [0x44; 32];
        let phone_mac = [0x11, 0x33, 0x55, 0x77, 0x99, 0xBB];
        let phone_ip = Ipv4Addr::new(192, 168, 1, 62);
        let session = SessionState::for_test(sid, k_c2s, Some(phone_mac));
        let app_disabled = build_test_router_skip_clipboard(
            OperatingMode::Disabled,
            PairingState::Paired(session.clone()),
            true,
            true,
            vec![(phone_ip, phone_mac)],
        );
        let frame = build_lclp_frame_for_test(
            FLAG_AUDIO_WAV,
            &sid,
            1,
            [1, 2, 3, 4],
            &k_c2s,
            &media(1, b"wav"),
        );
        let resp = app_disabled
            .oneshot(with_connect_info(
                Request::builder()
                    .method("POST")
                    .uri(ROUTE_IMAGE)
                    .header("X-LanClip-Client", "android-v1")
                    .body(Body::from(frame))
                    .unwrap(),
                phone_ip,
            ))
            .await
            .unwrap();
        assert_eq!(resp.status(), StatusCode::FORBIDDEN);

        let (app_active, _rx) = test_app_and_rx(
            OperatingMode::CopyOnly,
            PairingState::Paired(session),
            false,
            vec![(phone_ip, phone_mac)],
        );
        let mut forged = build_lclp_frame_for_test(
            FLAG_AUDIO_WAV,
            &sid,
            500,
            [1, 2, 3, 4],
            &k_c2s,
            &media(1, b"wav"),
        );
        let last = forged.len() - 1;
        forged[last] ^= 0xFF;
        let resp_bad = app_active
            .clone()
            .oneshot(with_connect_info(
                Request::builder()
                    .method("POST")
                    .uri(ROUTE_IMAGE)
                    .header("X-LanClip-Client", "android-v1")
                    .body(Body::from(forged))
                    .unwrap(),
                phone_ip,
            ))
            .await
            .unwrap();
        assert_eq!(resp_bad.status(), StatusCode::BAD_REQUEST);

        let valid_ping = build_lclp_frame_for_test(FLAG_PING, &sid, 1, [2, 3, 4, 5], &k_c2s, &[]);
        let resp_ok = app_active
            .oneshot(with_connect_info(
                Request::builder()
                    .method("POST")
                    .uri(ROUTE_PING)
                    .header("X-LanClip-Client", "android-v1")
                    .body(Body::from(valid_ping))
                    .unwrap(),
                phone_ip,
            ))
            .await
            .unwrap();
        assert_eq!(resp_ok.status(), StatusCode::OK);
    }

    const PHONE_IP: Ipv4Addr = Ipv4Addr::new(192, 168, 1, 70);
    const PHONE_MAC: [u8; 6] = [2, 0, 0, 0, 0, 1];
    const TEST_SID: [u8; 16] = [0x5A; 16];
    const TEST_K_C2S: [u8; 32] = [0x6B; 32];

    fn paired() -> PairingState {
        PairingState::Paired(SessionState::for_test(
            TEST_SID,
            TEST_K_C2S,
            Some(PHONE_MAC),
        ))
    }

    /// Full router with audio on, plus handles for checking state and UI commands.
    fn fixture(
        pairing: PairingState,
        sessions: Arc<dyn SessionBackend>,
    ) -> (
        Router,
        SharedState,
        mpsc_rx_alias::Receiver<UiCommand>,
        Arc<SessionStore>,
    ) {
        let (tx, rx) = tokio::sync::mpsc::channel(64);
        let state = Arc::new(tokio::sync::RwLock::new(AppState {
            mode: OperatingMode::CopyOnly,
            pairing,
            notifications_enabled: false,
            max_image_kb: None,
            save_to_documents: false,
            allow_clipboard_history: false,
            audio_enabled: true,
            audio_write_enabled: true,
            host_name: "TEST-HOST".into(),
            bound_ip: Ipv4Addr::new(192, 168, 1, 10),
            netmask: Ipv4Addr::new(255, 255, 255, 0),
            bound_port: 54821,
            server: ServerStatus::Running,
            ui_tx: Some(tx),
            mac_resolver: Arc::new(MockMacResolver(Mutex::new(HashMap::from([(
                PHONE_IP, PHONE_MAC,
            )])))),
            unrecognized_mac: None,
            preferred_adapter: None,
            adapters: Vec::new(),
        }));
        let store = Arc::new(SessionStore::new(sessions));
        let router = build_router(
            state.clone(),
            Arc::new(RateLimiter::default()),
            store.clone(),
        );
        (router, state, rx, store)
    }

    async fn send(app: &Router, uri: &str, body: Vec<u8>) -> (StatusCode, serde_json::Value) {
        let req = Request::builder()
            .method("POST")
            .uri(uri)
            .header("X-LanClip-Client", "android-v1")
            .header("Content-Type", "application/json")
            .body(Body::from(body))
            .unwrap();
        let resp = app
            .clone()
            .oneshot(with_connect_info(req, PHONE_IP))
            .await
            .unwrap();
        let status = resp.status();
        let bytes = resp.into_body().collect().await.unwrap().to_bytes();
        (status, body_json(&bytes))
    }

    /// The audio is not a valid WAV, so this can never reach Groq even with a real key set.
    #[tokio::test]
    async fn unsaved_sequence_number_warns_and_refuses_audio() {
        let (app, _state, mut rx, _store) = fixture(paired(), Arc::new(FailingSessionBackend));
        let frame = build_lclp_frame_for_test(
            FLAG_AUDIO_WAV,
            &TEST_SID,
            1,
            [1, 2, 3, 4],
            &TEST_K_C2S,
            &media(1, b"not a wav"),
        );
        let (status, body) = send(&app, ROUTE_IMAGE, frame).await;
        assert_eq!(status, StatusCode::SERVICE_UNAVAILABLE);
        assert_eq!(body["error"], "SESSION_NOT_SAVED");
        assert!(matches!(
            rx.try_recv(),
            Ok(UiCommand::NotifySecurityWarning { .. })
        ));
    }

    /// Holds the first save until released, to put an unpair in the middle of it.
    struct GatedBackend {
        inner: MemorySessionBackend,
        entered: Mutex<std::sync::mpsc::Sender<()>>,
        release: Mutex<std::sync::mpsc::Receiver<()>>,
    }

    impl SessionBackend for GatedBackend {
        fn save(&self, session: &SessionState) -> anyhow::Result<()> {
            let _ = self.entered.lock().unwrap().send(());
            let _ = self
                .release
                .lock()
                .unwrap()
                .recv_timeout(std::time::Duration::from_secs(5));
            self.inner.save(session)
        }
        fn load(&self) -> anyhow::Result<Option<SessionState>> {
            self.inner.load()
        }
        fn delete(&self) -> anyhow::Result<()> {
            self.inner.delete()
        }
    }

    #[tokio::test(flavor = "multi_thread")]
    async fn unpair_during_a_save_leaves_no_session_behind() {
        let (entered_tx, entered_rx) = std::sync::mpsc::channel();
        let (release_tx, release_rx) = std::sync::mpsc::channel();
        let backend = Arc::new(GatedBackend {
            inner: MemorySessionBackend::default(),
            entered: Mutex::new(entered_tx),
            release: Mutex::new(release_rx),
        });
        let (app, state, _rx, store) = fixture(paired(), backend.clone());
        // Invalid audio still commits and saves its sequence number, then fails to parse.
        let frame = build_lclp_frame_for_test(
            FLAG_AUDIO_WAV,
            &TEST_SID,
            1,
            [1, 2, 3, 4],
            &TEST_K_C2S,
            &media(1, b"not a wav"),
        );
        let request = tokio::spawn(async move { send(&app, ROUTE_IMAGE, frame).await });
        tokio::task::spawn_blocking(move || {
            entered_rx.recv_timeout(std::time::Duration::from_secs(5))
        })
        .await
        .unwrap()
        .expect("save should start");

        let unpairing = tokio::task::spawn_blocking(move || unpair_device(&state, &store));
        tokio::time::sleep(std::time::Duration::from_millis(200)).await;
        release_tx.send(()).unwrap();
        unpairing.await.unwrap().unwrap();
        request.await.unwrap();
        assert!(backend.load().unwrap().is_none());
    }

    #[tokio::test]
    async fn failed_save_does_not_leave_the_host_paired() {
        let pairing = generate_ephemeral_pairing("192.168.1.10".into(), 54821).unwrap();
        let req = build_handshake_request_for_test(&pairing)
            .request
            .to_string();
        let (app, state, _rx, _store) = fixture(
            PairingState::PairingOpen(pairing),
            Arc::new(FailingSessionBackend),
        );
        let (status, _) = send(&app, ROUTE_HANDSHAKE, req.into_bytes()).await;
        assert_eq!(status, StatusCode::INTERNAL_SERVER_ERROR);
        assert!(!matches!(
            state.read().await.pairing,
            PairingState::Paired(_)
        ));
    }

    #[tokio::test]
    async fn identical_handshake_retry_gets_the_same_answer() {
        let pairing = generate_ephemeral_pairing("192.168.1.10".into(), 54821).unwrap();
        let req = build_handshake_request_for_test(&pairing)
            .request
            .to_string();
        let (app, _state, _rx, _store) = fixture(
            PairingState::PairingOpen(pairing),
            Arc::new(MemorySessionBackend::default()),
        );
        let first = send(&app, ROUTE_HANDSHAKE, req.clone().into_bytes()).await;
        assert_eq!(first.0, StatusCode::OK);
        // The phone never saw the first answer and sends the same request again.
        let second = send(&app, ROUTE_HANDSHAKE, req.into_bytes()).await;
        assert_eq!(second, first);
    }

    #[tokio::test]
    async fn first_ping_confirms_a_pending_pairing_and_expiry_removes_an_unconfirmed_one() {
        let pending = |sid: [u8; 16]| {
            let mut session = SessionState::for_test(sid, TEST_K_C2S, Some(PHONE_MAC));
            session.confirmed = false;
            PairingState::from_saved(Some(session))
        };

        let backend = Arc::new(MemorySessionBackend::default());
        let (app, state, _rx, store) = fixture(pending(TEST_SID), backend.clone());
        assert!(matches!(
            state.read().await.pairing,
            PairingState::Pending(_)
        ));
        let ping = build_lclp_frame_for_test(FLAG_PING, &TEST_SID, 1, [1; 4], &TEST_K_C2S, &[]);
        let (status, _) = send(&app, ROUTE_PING, ping).await;
        assert_eq!(status, StatusCode::OK);
        expire_pending(state.clone(), store.clone(), TEST_SID, Duration::ZERO).await;
        assert!(matches!(
            state.read().await.pairing,
            PairingState::Paired(_)
        ));
        store.flush_blocking(Duration::from_secs(5));
        assert!(backend.load().unwrap().unwrap().confirmed);

        let backend = Arc::new(MemorySessionBackend::default());
        let (_app, state, _rx, store) = fixture(pending(TEST_SID), backend.clone());
        let saved = state.read().await.pairing.session().unwrap().clone();
        store.save(store.generation(), saved).await.unwrap();
        expire_pending(state.clone(), store, TEST_SID, Duration::ZERO).await;
        assert!(matches!(state.read().await.pairing, PairingState::Unpaired));
        assert!(backend.load().unwrap().is_none());
    }

    /// Sends headers and the 46-byte frame header over a real socket, but never the body.
    async fn stalled_upload(addr: SocketAddr, sid: [u8; 16]) -> String {
        use tokio::io::{AsyncReadExt, AsyncWriteExt};
        let mut frame = build_lclp_frame_for_test(FLAG_JPEG, &sid, 1, [1; 4], &TEST_K_C2S, b"x");
        let ct_len = 14 * 1024 * 1024u32;
        frame[42..46].copy_from_slice(&ct_len.to_be_bytes());
        let head = format!(
            "POST /v2/image HTTP/1.1\r\nHost: x\r\nX-LanClip-Client: android-v1\r\nContent-Length: {}\r\n\r\n",
            ct_len as usize + LCLP_HEADER_LEN
        );
        let mut stream = tokio::net::TcpStream::connect(addr).await.unwrap();
        stream.write_all(head.as_bytes()).await.unwrap();
        stream.write_all(&frame[..LCLP_HEADER_LEN]).await.unwrap();
        let mut answer = vec![0u8; 512];
        let n = stream.read(&mut answer).await.unwrap();
        String::from_utf8_lossy(&answer[..n]).into_owned()
    }

    #[tokio::test]
    async fn unknown_sender_is_refused_before_its_body_arrives() {
        let (app, state, _rx, _store) =
            fixture(paired(), Arc::new(MemorySessionBackend::default()));
        {
            let mut st = state.write().await;
            st.bound_ip = Ipv4Addr::LOCALHOST;
            st.netmask = Ipv4Addr::new(255, 0, 0, 0);
        }
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let addr = listener.local_addr().unwrap();
        tokio::spawn(crate::limits::serve(listener, app));

        let started = Instant::now();
        let answer = stalled_upload(addr, [0xEE; 16]).await;
        assert!(answer.starts_with("HTTP/1.1 401"), "{answer}");
        assert!(started.elapsed() < Duration::from_secs(2));

        // A sender that knows the session id is cut off once it goes quiet.
        let answer = stalled_upload(addr, TEST_SID).await;
        assert!(answer.starts_with("HTTP/1.1 408"), "{answer}");
    }

    #[tokio::test]
    async fn oversized_and_mismatched_lengths_are_refused() {
        let (app, _state, _rx, _store) =
            fixture(paired(), Arc::new(MemorySessionBackend::default()));
        let mut frame =
            build_lclp_frame_for_test(FLAG_JPEG, &TEST_SID, 1, [1; 4], &TEST_K_C2S, b"x");
        let honest = frame.clone();
        frame[42..46].copy_from_slice(&(MAX_IMAGE_BYTES as u32).to_be_bytes());
        assert_eq!(
            send(&app, ROUTE_IMAGE, frame).await.0,
            StatusCode::PAYLOAD_TOO_LARGE
        );
        let mut trailing = honest;
        trailing.push(0);
        assert_eq!(
            send(&app, ROUTE_IMAGE, trailing).await.0,
            StatusCode::BAD_REQUEST
        );
    }

    /// Sends one frame and returns the raw answer.
    async fn send_raw(app: &Router, uri: &str, frame: Vec<u8>) -> (StatusCode, Vec<u8>) {
        let req = Request::builder()
            .method("POST")
            .uri(uri)
            .header("X-LanClip-Client", "android-v1")
            .body(Body::from(frame))
            .unwrap();
        let resp = app
            .clone()
            .oneshot(with_connect_info(req, PHONE_IP))
            .await
            .unwrap();
        let status = resp.status();
        let body = resp.into_body().collect().await.unwrap().to_bytes();
        (status, body.to_vec())
    }

    #[tokio::test]
    async fn only_the_first_genuine_frame_gets_a_sealed_answer() {
        let (app, _state, _rx, _store) =
            fixture(paired(), Arc::new(MemorySessionBackend::default()));
        let key = Zeroizing::new(SessionState::TEST_S2C);
        let ping =
            |seq| build_lclp_frame_for_test(FLAG_PING, &TEST_SID, seq, [1; 4], &TEST_K_C2S, &[]);

        let (status, first) = send_raw(&app, ROUTE_PING, ping(1)).await;
        assert_eq!(status, StatusCode::OK);
        assert!(open_response_for_test(&key, &TEST_SID, 1, ROUTE_PING, &first).is_some());
        // The answer cannot be passed off as one for another request or route.
        assert!(open_response_for_test(&key, &TEST_SID, 2, ROUTE_PING, &first).is_none());
        assert!(open_response_for_test(&key, &TEST_SID, 1, ROUTE_IMAGE, &first).is_none());

        let mut forged = ping(2);
        *forged.last_mut().unwrap() ^= 1;
        let stranger = build_lclp_frame_for_test(FLAG_PING, &[9; 16], 3, [1; 4], &TEST_K_C2S, &[]);
        for (frame, expected) in [
            (ping(1), StatusCode::CONFLICT),
            (forged, StatusCode::BAD_REQUEST),
            (stranger, StatusCode::UNAUTHORIZED),
        ] {
            let (status, body) = send_raw(&app, ROUTE_PING, frame).await;
            assert_eq!(status, expected);
            assert!(!body.starts_with(b"LCLP"), "{expected} must not be sealed");
        }
    }

    #[tokio::test]
    async fn frames_may_cross_an_epoch_boundary_out_of_order() {
        let backend = Arc::new(MemorySessionBackend::default());
        let (app, state, _rx, _store) = fixture(paired(), backend.clone());
        let ratchet = state
            .read()
            .await
            .pairing
            .session()
            .unwrap()
            .ratchet
            .clone();
        let ping = |seq| {
            let keys = ratchet.keys_for(seq).unwrap();
            build_lclp_frame_for_test(FLAG_PING, &TEST_SID, seq, [1; 4], &keys.c2s, &[])
        };
        let opens = |seq, body: &[u8]| {
            let keys = ratchet.keys_for(seq).unwrap();
            open_response_for_test(&keys.s2c, &TEST_SID, seq, ROUTE_PING, body).is_some()
        };

        let (_, body) = send_raw(&app, ROUTE_PING, ping(258)).await;
        assert!(opens(258, &body));
        // The new epoch was saved before its keys were used to answer.
        assert_eq!(backend.load().unwrap().unwrap().ratchet.epoch, 1);
        for late in [255, 257, 256] {
            let (status, body) = send_raw(&app, ROUTE_PING, ping(late)).await;
            assert_eq!(status, StatusCode::OK, "frame {late}");
            assert!(opens(late, &body));
        }
        let (status, _) = send_raw(&app, ROUTE_PING, ping(256)).await;
        assert_eq!(status, StatusCode::CONFLICT);
    }

    #[tokio::test]
    async fn a_retry_with_the_same_delivery_id_is_delivered_once() {
        use std::io::Cursor;
        let mut jpg = Vec::new();
        image::DynamicImage::new_rgb8(4, 4)
            .write_to(&mut Cursor::new(&mut jpg), image::ImageFormat::Jpeg)
            .unwrap();
        let app = build_test_router_skip_clipboard(
            OperatingMode::CopyOnly,
            paired(),
            false,
            false,
            vec![(PHONE_IP, PHONE_MAC)],
        );
        let frame = |seq, payload: &[u8]| {
            let body = media(7, payload);
            build_lclp_frame_for_test(FLAG_JPEG, &TEST_SID, seq, [1; 4], &TEST_K_C2S, &body)
        };
        let first = send(&app, ROUTE_IMAGE, frame(1, &jpg)).await;
        assert_eq!(first.0, StatusCode::OK);
        assert_eq!(first.1["status"], "copied");
        // This payload would fail to decode, so the same answer proves nothing ran again.
        let second = send(&app, ROUTE_IMAGE, frame(2, b"not an image")).await;
        assert_eq!(second, first);
    }

    fn jpeg() -> Vec<u8> {
        let mut jpg = std::io::Cursor::new(Vec::new());
        image::DynamicImage::new_rgb8(4, 4)
            .write_to(&mut jpg, image::ImageFormat::Jpeg)
            .unwrap();
        jpg.into_inner()
    }

    /// Changes the host while a photo waits for its turn, and returns the answer and the steps.
    async fn deliver_with_change(
        change: impl FnOnce(&mut AppState),
    ) -> (StatusCode, bool, serde_json::Value, Vec<String>) {
        let mut st = AppState::for_test(paired());
        st.mode = OperatingMode::CopyAndAutoPaste;
        let state = Arc::new(tokio::sync::RwLock::new(st));
        let desktop = Arc::<FakeDesktop>::default();
        let delivery_lock = Arc::<tokio::sync::Mutex<()>>::default();
        let app = router_for(ServerState {
            app: state.clone(),
            rate_limiter: Arc::default(),
            groq: Arc::new(GroqClient::default()),
            delivery_lock: delivery_lock.clone(),
            handshake_lock: Arc::default(),
            uploads: Arc::default(),
            deliveries: Arc::default(),
            sessions: memory_store(),
            desktop: desktop.clone(),
        });
        let turn = delivery_lock.lock().await;
        let frame = build_lclp_frame_for_test(
            FLAG_JPEG,
            &TEST_SID,
            1,
            [1; 4],
            &TEST_K_C2S,
            &media(1, &jpeg()),
        );
        let request = tokio::spawn(async move { send_raw(&app, ROUTE_IMAGE, frame).await });
        let accepted = async {
            while state
                .read()
                .await
                .pairing
                .session()
                .unwrap()
                .window
                .highest()
                == 0
            {
                tokio::time::sleep(Duration::from_millis(5)).await;
            }
        };
        tokio::time::timeout(Duration::from_secs(5), accepted)
            .await
            .unwrap();
        change(&mut *state.write().await);
        drop(turn);
        let (status, body) = request.await.unwrap();
        let sealed = body.starts_with(b"LCLP");
        (status, sealed, body_json(&body), desktop.steps())
    }

    #[tokio::test]
    async fn the_latest_settings_decide_what_happens_to_a_waiting_photo() {
        let (status, _, body, steps) = deliver_with_change(|_| {}).await;
        assert_eq!(status, StatusCode::OK);
        assert_eq!(body["status"], "pasted");
        assert_eq!(body["image_status"], "pasted");
        assert_eq!(body["mode"], "auto_paste");
        assert_eq!(body["saved"], false);
        assert_eq!(steps, ["copy image", "paste"]);

        let (_, _, body, steps) = deliver_with_change(|st| st.mode = OperatingMode::CopyOnly).await;
        assert_eq!(body["status"], "copied");
        assert_eq!(body["mode"], "copy_only");
        assert_eq!(steps, ["copy image"]);

        let (status, sealed, body, steps) =
            deliver_with_change(|st| st.mode = OperatingMode::Disabled).await;
        assert_eq!((status, sealed), (StatusCode::FORBIDDEN, true));
        assert_eq!(body["error"], "DISABLED");
        assert!(steps.is_empty());

        let other = SessionState::for_test([0x77; 16], [0x78; 32], None);
        for pairing in [PairingState::Unpaired, PairingState::Paired(other)] {
            let (status, sealed, body, steps) =
                deliver_with_change(|st| st.pairing = pairing).await;
            assert_eq!((status, sealed), (StatusCode::UNAUTHORIZED, true));
            assert_eq!(body["error"], "UNAUTHORIZED");
            assert!(steps.is_empty());
        }
    }

    #[tokio::test]
    async fn the_phone_can_unpair_but_a_ping_cannot_be_reused_for_it() {
        let backend = Arc::new(MemorySessionBackend::default());
        let (app, state, _rx, store) = fixture(paired(), backend.clone());
        let saved = state.read().await.pairing.session().unwrap().clone();
        store.save(store.generation(), saved).await.unwrap();
        let frame = |flag, sid: &[u8; 16], seq| {
            build_lclp_frame_for_test(flag, sid, seq, [1; 4], &TEST_K_C2S, &[])
        };

        let ping = frame(FLAG_PING, &TEST_SID, 1);
        assert_eq!(
            send(&app, ROUTE_UNPAIR, ping.clone()).await.0,
            StatusCode::BAD_REQUEST
        );
        // Changing the flag breaks the seal.
        let mut altered = ping.clone();
        altered[5] = FLAG_UNPAIR;
        assert_eq!(
            send(&app, ROUTE_UNPAIR, altered).await.0,
            StatusCode::BAD_REQUEST
        );
        assert_eq!(
            send(&app, ROUTE_UNPAIR, frame(FLAG_UNPAIR, &[9; 16], 1))
                .await
                .0,
            StatusCode::UNAUTHORIZED
        );
        // An unpair frame is no ping either.
        assert_eq!(
            send(&app, ROUTE_PING, frame(FLAG_UNPAIR, &TEST_SID, 1))
                .await
                .0,
            StatusCode::BAD_REQUEST
        );
        assert_eq!(send(&app, ROUTE_PING, ping).await.0, StatusCode::OK);
        assert_eq!(
            send(&app, ROUTE_UNPAIR, frame(FLAG_UNPAIR, &TEST_SID, 1))
                .await
                .0,
            StatusCode::CONFLICT
        );
        assert!(state.read().await.pairing.session().is_some());

        let (status, body) = send(&app, ROUTE_UNPAIR, frame(FLAG_UNPAIR, &TEST_SID, 2)).await;
        assert_eq!(status, StatusCode::OK);
        assert_eq!(body["status"], "ok");
        assert!(matches!(state.read().await.pairing, PairingState::Unpaired));
        store.flush_blocking(Duration::from_secs(5));
        assert!(backend.load().unwrap().is_none());
    }

    #[tokio::test]
    async fn first_frame_pins_the_address_and_a_failed_lookup_changes_nothing() {
        let mut session = SessionState::for_test(TEST_SID, TEST_K_C2S, None);
        session.confirmed = true;
        let (_app, state, mut rx, store) = fixture(
            PairingState::Paired(session),
            Arc::new(MemorySessionBackend::default()),
        );
        let srv = ServerState {
            app: state.clone(),
            rate_limiter: Arc::default(),
            groq: Arc::new(GroqClient::default()),
            delivery_lock: Arc::default(),
            handshake_lock: Arc::default(),
            uploads: Arc::default(),
            deliveries: Arc::default(),
            sessions: store.clone(),
            desktop: Arc::<FakeDesktop>::default(),
        };
        let pinned = || async { state.read().await.pairing.session().unwrap().paired_mac };

        check_peer_address(srv.clone(), PHONE_IP, TEST_SID).await;
        assert_eq!(pinned().await, Some(PHONE_MAC));
        // No entry for this IP, so the lookup fails. That is not a mismatch.
        check_peer_address(srv.clone(), Ipv4Addr::new(192, 168, 1, 99), TEST_SID).await;
        assert!(rx.try_recv().is_err());

        // A different address waits for the user, who can accept it.
        const NEW_MAC: [u8; 6] = [2, 0, 0, 0, 0, 9];
        state.write().await.mac_resolver =
            Arc::new(MockMacResolver(Mutex::new(HashMap::from([(
                PHONE_IP, NEW_MAC,
            )]))));
        check_peer_address(srv.clone(), PHONE_IP, TEST_SID).await;
        assert_eq!(pinned().await, Some(PHONE_MAC));
        assert_eq!(state.read().await.unrecognized_mac, Some(NEW_MAC));
        let trusting = state.clone();
        tokio::task::spawn_blocking(move || trust_new_address(&trusting, &store))
            .await
            .unwrap();
        assert_eq!(pinned().await, Some(NEW_MAC));
        assert_eq!(state.read().await.unrecognized_mac, None);
    }

    #[tokio::test]
    async fn an_old_phone_app_is_told_to_update() {
        let (app, _state, _rx, _store) = fixture(
            PairingState::Unpaired,
            Arc::new(MemorySessionBackend::default()),
        );
        let (status, body) = send(&app, "/v1/handshake", b"{}".to_vec()).await;
        assert_eq!(status, StatusCode::UPGRADE_REQUIRED);
        assert_eq!(body["error"], "UPDATE_REQUIRED");
    }

    /// Host half of `scripts/interop-test.ps1`, which runs the real Kotlin client against it.
    #[tokio::test(flavor = "multi_thread")]
    #[ignore = "needs the Kotlin client; run scripts/interop-test.ps1"]
    async fn interop_with_the_kotlin_client() {
        let dir = std::path::PathBuf::from(std::env::var("LANCLIP_INTEROP_DIR").unwrap());
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let port = listener.local_addr().unwrap().port();
        // The phone only accepts private addresses. The test client redirects this one to loopback.
        let pairing = generate_ephemeral_pairing("192.168.1.10".into(), port).unwrap();
        let qr = crate::crypto::build_qr_payload("INTEROP-PC", &pairing).unwrap();

        let mut st = AppState::for_test(PairingState::PairingOpen(pairing));
        st.bound_ip = Ipv4Addr::LOCALHOST;
        st.netmask = Ipv4Addr::new(255, 0, 0, 0);
        st.bound_port = port;
        st.max_image_kb = Some(300);
        let state = Arc::new(tokio::sync::RwLock::new(st));
        let app = router_for(ServerState {
            app: state.clone(),
            rate_limiter: Arc::default(),
            groq: Arc::new(GroqClient::default()),
            delivery_lock: Arc::default(),
            handshake_lock: Arc::default(),
            uploads: Arc::default(),
            deliveries: Arc::default(),
            sessions: memory_store(),
            desktop: Arc::<FakeDesktop>::default(),
        });
        tokio::spawn(crate::limits::serve(listener, app));

        image::DynamicImage::new_rgb8(64, 48)
            .save(dir.join("photo.jpg"))
            .unwrap();
        std::fs::write(dir.join("qr.tmp"), qr).unwrap();
        std::fs::rename(dir.join("qr.tmp"), dir.join("qr.json")).unwrap();

        let deadline = Instant::now() + Duration::from_secs(300);
        while !dir.join("done").exists() {
            assert!(
                Instant::now() < deadline,
                "the Kotlin client did not finish"
            );
            tokio::time::sleep(Duration::from_millis(100)).await;
        }
        {
            let st = state.read().await;
            let PairingState::Paired(session) = &st.pairing else {
                panic!("the first ping should confirm the pairing");
            };
            assert_eq!(session.client_name, "Interop Phone");
            assert_eq!(session.window.highest(), 300);
            assert_eq!(session.ratchet.epoch, 1);
        }
        std::fs::write(dir.join("checked"), "ok").unwrap();
        while !matches!(state.read().await.pairing, PairingState::Unpaired) {
            assert!(Instant::now() < deadline, "the phone should unpair");
            tokio::time::sleep(Duration::from_millis(50)).await;
        }
        // Keep serving until the client has seen both answers.
        tokio::time::sleep(Duration::from_secs(2)).await;
    }
}
