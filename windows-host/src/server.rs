use std::net::{IpAddr, Ipv4Addr, SocketAddr};
use std::sync::Arc;
use std::time::Instant;

use axum::body::Bytes;
use axum::extract::{ConnectInfo, DefaultBodyLimit, State};
use axum::middleware;
use axum::routing::post;
use axum::Json;
use axum::Router;
use serde::Serialize;

use crate::audio::{
    parse_media_envelope, AudioPolicyDecision, AudioPolicyGate, SanitizedWavAudio,
    WavValidationOutcome,
};
use crate::clipboard::{
    decode_and_process_image, deliver_image_and_text, inject_ctrl_v, write_dib_to_clipboard,
    write_text_to_clipboard,
};
use crate::crypto::{
    complete_server_handshake, decrypt_lclp_payload, parse_lclp_header, HandshakeRequest,
    HandshakeResponse, FLAG_AUDIO_WAV, FLAG_BUNDLE_MEDIA, FLAG_JPEG, FLAG_PING, FLAG_WEBP,
};
use crate::error::AppError;
use crate::groq_client::GroqClient;
use crate::persistence::save_session;
use crate::security::{security_middleware, RateLimiter, SecurityState};
use crate::state::{
    format_mac, OperatingMode, PairingState, SessionState, SharedState, UiCommand,
};

const MAX_HANDSHAKE_BYTES: usize = 4 * 1024;
const MAX_IMAGE_BYTES: usize = 15 * 1024 * 1024;
const MAX_PING_BYTES: usize = 64;

#[derive(Clone)]
pub struct ServerState {
    pub app: SharedState,
    pub rate_limiter: Arc<RateLimiter>,
    pub groq: Arc<GroqClient>,
    pub delivery_lock: Arc<tokio::sync::Mutex<()>>,
    #[cfg(test)]
    pub skip_clipboard: bool,
}

#[derive(Debug, Serialize)]
pub struct PingResponse {
    pub status: &'static str,
    pub mode: &'static str,
    pub max_image_kb: Option<u32>,
    pub audio_enabled: bool,
    pub audio_write_enabled: bool,
}

#[derive(Debug, Serialize)]
pub struct ImageResponse {
    pub status: &'static str,
    pub max_image_kb: Option<u32>,
    pub audio_status: Option<&'static str>,
}

pub fn build_router(app: SharedState, rate_limiter: Arc<RateLimiter>) -> Router {
    let sec_state = SecurityState {
        app: app.clone(),
        rate_limiter: rate_limiter.clone(),
    };
    let srv_state = ServerState {
        app,
        rate_limiter,
        groq: Arc::new(GroqClient::default()),
        delivery_lock: Arc::new(tokio::sync::Mutex::new(())),
        #[cfg(test)]
        skip_clipboard: false,
    };

    let handshake_route = post(handle_handshake).layer(DefaultBodyLimit::max(MAX_HANDSHAKE_BYTES));
    let image_route = post(handle_image).layer(DefaultBodyLimit::max(MAX_IMAGE_BYTES));
    let ping_route = post(handle_ping).layer(DefaultBodyLimit::max(MAX_PING_BYTES));

    Router::new()
        .route("/v1/handshake", handshake_route)
        .route("/v1/image", image_route)
        .route("/v1/ping", ping_route)
        .with_state(srv_state)
        .layer(middleware::from_fn_with_state(sec_state, security_middleware))
}

fn peer_ipv4(peer: SocketAddr) -> Result<Ipv4Addr, AppError> {
    match peer.ip() {
        IpAddr::V4(v4) => Ok(v4),
        IpAddr::V6(_) => Err(AppError::SubnetMismatch),
    }
}

async fn resolve_mac_async(
    resolver: Arc<dyn crate::state::MacResolver>,
    peer_ip: Ipv4Addr,
    host_ip: Ipv4Addr,
) -> Option<[u8; 6]> {
    tokio::task::spawn_blocking(move || resolver.resolve_peer_mac(peer_ip, host_ip))
        .await
        .ok()
        .flatten()
}

fn enforce_paired_mac(
    state: &crate::state::AppState,
    session: &SessionState,
    incoming_mac: Option<[u8; 6]>,
    peer_ip: Ipv4Addr,
    rate_limiter: &RateLimiter,
    peer_addr: SocketAddr,
) -> Result<(), AppError> {
    if let Some(expected_mac) = session.paired_mac {
        if incoming_mac != Some(expected_mac) {
            let actual_str = incoming_mac
                .map(|m| format_mac(&m))
                .unwrap_or_else(|| "UNKNOWN".to_string());
            let expected_str = format_mac(&expected_mac);
            tracing::warn!(
                peer_ip = %peer_ip,
                actual_mac = %actual_str,
                expected_mac = %expected_str,
                "Blocked request from non-paired MAC address"
            );
            if rate_limiter.allow_security_toast() {
                state.notify_security_warning(
                    "LanClip Security Warning",
                    format!("Unrecognized MAC {actual_str} ({peer_ip}) attempted request while paired to {expected_str}"),
                );
            }
            rate_limiter.record_failure(peer_addr.ip());
            return Err(AppError::MacMismatch);
        }
    }
    Ok(())
}

async fn handle_handshake(
    State(srv): State<ServerState>,
    ConnectInfo(peer): ConnectInfo<SocketAddr>,
    Json(req): Json<HandshakeRequest>,
) -> Result<Json<HandshakeResponse>, AppError> {
    let peer_v4 = peer_ipv4(peer)?;

    // Resolve MAC address & bound host IP before acquiring write lock.
    let (mac_resolver, bound_ip) = {
        let app = srv.app.read().await;
        (app.mac_resolver.clone(), app.bound_ip)
    };
    let incoming_mac = resolve_mac_async(mac_resolver, peer_v4, bound_ip).await;

    let (session_to_save, resp) = {
        let mut app = srv.app.write().await;

        let should_expire = match &app.pairing {
            PairingState::PairingOpen(ephemeral) => Instant::now() > ephemeral.expires_at,
            _ => false,
        };
        if should_expire {
            app.pairing = PairingState::Unpaired;
            app.send_ui(UiCommand::CloseQrWindow);
            app.send_ui(UiCommand::RefreshTrayStatus);
            app.notify_info("LanClip Pairing Expired", "Pairing QR expired before handshake completed.");
            srv.rate_limiter.record_failure(peer.ip());
            return Err(AppError::PairingClosed);
        }

        match &app.pairing {
            PairingState::Paired(existing) => {
                if let Some(expected_mac) = existing.paired_mac {
                    if incoming_mac != Some(expected_mac) {
                        if srv.rate_limiter.allow_security_toast() {
                            let actual = incoming_mac
                                .map(|m| format_mac(&m))
                                .unwrap_or_else(|| "UNKNOWN".into());
                            app.notify_security_warning(
                                "LanClip Security Warning",
                                format!("Rejected unauthorized pairing attempt from MAC {actual} ({peer_v4})"),
                            );
                        }
                    } else {
                        app.notify_info(
                            "LanClip Handshake Rejected",
                            format!("Ignored duplicate handshake from paired device ({peer_v4})"),
                        );
                    }
                } else {
                    app.notify_info(
                        "LanClip Handshake Rejected",
                        format!("Rejected handshake from {peer_v4} (host already paired)"),
                    );
                }
                srv.rate_limiter.record_failure(peer.ip());
                return Err(AppError::AlreadyPaired);
            }
            PairingState::Unpaired => {
                app.notify_info(
                    "LanClip Pairing Closed",
                    format!("Rejected handshake from {peer_v4} (QR popup not open)"),
                );
                srv.rate_limiter.record_failure(peer.ip());
                return Err(AppError::PairingClosed);
            }
            PairingState::PairingOpen(ephemeral) => {
                let (k_c2s, k_s2c, client_name, resp) = match complete_server_handshake(ephemeral, &req) {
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

                let new_session = SessionState {
                    sid: ephemeral.sid,
                    k_c2s,
                    k_s2c,
                    last_seq_num: 0,
                    client_name: client_name.clone(),
                    port: app.bound_port,
                    paired_mac: incoming_mac,
                };

                app.pairing = PairingState::Paired(new_session.clone());
                app.send_ui(UiCommand::CloseQrWindow);
                app.send_ui(UiCommand::RefreshTrayStatus);

                let mac_label = incoming_mac
                    .map(|m| format_mac(&m))
                    .unwrap_or_else(|| "unresolved".into());
                tracing::info!(client = %client_name, peer = %peer_v4, mac = %mac_label, "Device paired");
                app.notify_info(
                    "LanClip Paired",
                    format!("Paired with {client_name} ({peer_v4}, MAC {mac_label})"),
                );

                let mut resp = resp;
                resp.max_image_kb = app.max_image_kb;
                resp.audio_enabled = app.audio_enabled;
                resp.audio_write_enabled = app.audio_write_enabled;
                (new_session, resp)
            }
        }
    };

    srv.rate_limiter.clear(peer.ip());
    tokio::task::spawn_blocking(move || save_session(&session_to_save))
        .await
        .map_err(|e| AppError::Internal(e.to_string()))?
        .map_err(|e| AppError::Internal(e.to_string()))?;

    Ok(Json(resp))
}

async fn handle_ping(
    State(srv): State<ServerState>,
    ConnectInfo(peer): ConnectInfo<SocketAddr>,
    body: Bytes,
) -> Result<Json<PingResponse>, AppError> {
    let header = parse_lclp_header(&body, FLAG_PING).inspect_err(|_| {
        srv.rate_limiter.record_failure(peer.ip());
    })?;

    let peer_v4 = peer_ipv4(peer)?;
    let (mac_resolver, bound_ip) = {
        let app = srv.app.read().await;
        (app.mac_resolver.clone(), app.bound_ip)
    };
    let incoming_mac = resolve_mac_async(mac_resolver, peer_v4, bound_ip).await;

    let mut app = srv.app.write().await;
    let mode = app.mode;
    let max_image_kb = app.max_image_kb;
    let audio_enabled = app.audio_enabled;
    let audio_write_enabled = app.audio_write_enabled;

    let (k_c2s, client_name) = match &app.pairing {
        PairingState::Paired(session) => {
            use subtle::ConstantTimeEq;
            if !bool::from(header.sid.ct_eq(&session.sid)) {
                app.notify_info(
                    "LanClip Unauthorized Ping",
                    format!("Rejected ping with unknown session ID from {peer_v4}"),
                );
                srv.rate_limiter.record_failure(peer.ip());
                return Err(AppError::Unauthorized);
            }
            enforce_paired_mac(&app, session, incoming_mac, peer_v4, &srv.rate_limiter, peer)?;
            if header.seq_num <= session.last_seq_num {
                srv.rate_limiter.record_failure(peer.ip());
                return Err(AppError::ReplayRejected);
            }
            (session.k_c2s.clone(), session.client_name.clone())
        }
        _ => {
            srv.rate_limiter.record_failure(peer.ip());
            return Err(AppError::Unauthorized);
        }
    };

    // Decrypt 0-byte ping payload to verify AEAD tag + full 46B header AAD.
    if let Err(err) = decrypt_lclp_payload(&header, &body, &k_c2s) {
        srv.rate_limiter.record_failure(peer.ip());
        return Err(err);
    }

    if let PairingState::Paired(session) = &mut app.pairing {
        session.last_seq_num = header.seq_num;
    }
    srv.rate_limiter.clear(peer.ip());
    tracing::debug!(client = %client_name, peer = %peer_v4, "Heartbeat ping");

    Ok(Json(PingResponse {
        status: "ok",
        mode: mode.as_wire_str(),
        max_image_kb,
        audio_enabled,
        audio_write_enabled,
    }))
}

async fn handle_image(
    State(srv): State<ServerState>,
    ConnectInfo(peer): ConnectInfo<SocketAddr>,
    body: Bytes,
) -> Result<Json<ImageResponse>, AppError> {
    let peer_v4 = peer_ipv4(peer)?;

    // 1. Fail-fast Disabled mode check before reading/decoding frame payloads.
    {
        let app = srv.app.read().await;
        if app.mode == OperatingMode::Disabled {
            app.notify_info(
                "LanClip Transfer Rejected",
                format!("Blocked incoming image from {peer_v4} (Host is Disabled)"),
            );
            return Err(AppError::Disabled);
        }
    }

    // 2. Validate 46-byte LCLP header before checking session or decrypting.
    let header = parse_lclp_header(
        &body,
        FLAG_JPEG | FLAG_WEBP | FLAG_AUDIO_WAV | FLAG_BUNDLE_MEDIA,
    )
    .inspect_err(|_| {
        srv.rate_limiter.record_failure(peer.ip());
    })?;

    let (mac_resolver, bound_ip) = {
        let app = srv.app.read().await;
        (app.mac_resolver.clone(), app.bound_ip)
    };
    let incoming_mac = resolve_mac_async(mac_resolver, peer_v4, bound_ip).await;

    // 3. Optimistic read-only validation so 15MB AEAD decryption never holds AppState write lock.
    let candidate_key = {
        let app = srv.app.read().await;
        if app.mode == OperatingMode::Disabled {
            return Err(AppError::Disabled);
        }
        match &app.pairing {
            PairingState::Paired(session) => {
                use subtle::ConstantTimeEq;
                if !bool::from(header.sid.ct_eq(&session.sid)) {
                    srv.rate_limiter.record_failure(peer.ip());
                    return Err(AppError::Unauthorized);
                }
                enforce_paired_mac(&app, session, incoming_mac, peer_v4, &srv.rate_limiter, peer)?;
                if header.seq_num <= session.last_seq_num {
                    srv.rate_limiter.record_failure(peer.ip());
                    return Err(AppError::ReplayRejected);
                }
                session.k_c2s.clone()
            }
            _ => {
                srv.rate_limiter.record_failure(peer.ip());
                return Err(AppError::Unauthorized);
            }
        }
    };

    // 4. Authenticate header AAD and decrypt off-lock in a blocking worker into Zeroizing buffer.
    let decrypt_header = header.clone();
    let decrypt_body = body;
    let plaintext = match tokio::task::spawn_blocking(move || {
        decrypt_lclp_payload(&decrypt_header, &decrypt_body, &candidate_key)
    })
    .await
    .map_err(|e| AppError::Internal(e.to_string()))?
    {
        Ok(pt) => pt,
        Err(err) => {
            srv.rate_limiter.record_failure(peer.ip());
            return Err(err);
        }
    };

    // 5. Commit replay window atomically in microseconds now that AEAD tag verified.
    let (
        mode,
        max_image_kb,
        save_to_documents,
        audio_enabled,
        audio_write_enabled,
        client_name,
        updated_session,
    ) = {
        let mut app = srv.app.write().await;
        if app.mode == OperatingMode::Disabled {
            return Err(AppError::Disabled);
        }
        let mode = app.mode;
        let max_image_kb = app.max_image_kb;
        let save_to_documents = app.save_to_documents;
        let audio_enabled = app.audio_enabled;
        let audio_write_enabled = app.audio_write_enabled;
        let updated_session = match &mut app.pairing {
            PairingState::Paired(session) => {
                use subtle::ConstantTimeEq;
                if !bool::from(header.sid.ct_eq(&session.sid)) {
                    return Err(AppError::Unauthorized);
                }
                if header.seq_num <= session.last_seq_num {
                    srv.rate_limiter.record_failure(peer.ip());
                    return Err(AppError::ReplayRejected);
                }
                session.last_seq_num = header.seq_num;
                session.clone()
            }
            _ => return Err(AppError::Unauthorized),
        };
        (
            mode,
            max_image_kb,
            save_to_documents,
            audio_enabled,
            audio_write_enabled,
            updated_session.client_name.clone(),
            updated_session,
        )
    };

    srv.rate_limiter.clear(peer.ip());

    // Persist updated last_seq_num via DPAPI BEFORE any audio processing or outbound Groq call
    // so a host crash mid-transcription cannot let an attacker replay an audio frame.
    if let Err(err) = tokio::task::spawn_blocking(move || save_session(&updated_session)).await {
        tracing::warn!(error = %err, "Failed to persist updated sequence number");
    }

    // 6. Post-auth audio policy gate (prevents unauthenticated audio_enabled oracle).
    let has_image = matches!(header.flags, FLAG_JPEG | FLAG_WEBP | FLAG_BUNDLE_MEDIA);
    let decision = AudioPolicyGate::evaluate(mode, audio_enabled, audio_write_enabled, has_image);
    if !has_image && matches!(decision, AudioPolicyDecision::RejectAudioOnly) {
        let app = srv.app.read().await;
        app.notify_info(
            "LanClip Audio Rejected",
            format!("Ignored voice note from {client_name} ({peer_v4}) — Audio is disabled on PC"),
        );
        return Err(AppError::AudioDisabled);
    }

    let keep_audio = matches!(decision, AudioPolicyDecision::Transcribe(_));
    let incoming_bytes = plaintext.len();
    let parsed = parse_media_envelope(header.flags, plaintext, keep_audio)?;

    // 7. Sanitize & transcribe audio only when compile-time permit authorizes it.
    let mut transcript: Option<String> = None;
    let mut audio_status: Option<&'static str> = if has_image && header.flags == FLAG_BUNDLE_MEDIA && !keep_audio {
        Some("ignored")
    } else {
        None
    };

    if let AudioPolicyDecision::Transcribe(permit) = decision {
        if let Some(raw_wav) = parsed.wav_bytes {
            let validation = tokio::task::spawn_blocking(move || SanitizedWavAudio::from_raw_wav(raw_wav))
                .await
                .map_err(|e| AppError::Internal(e.to_string()))?;

            match validation {
                Ok(WavValidationOutcome::SilenceOnly) => {
                    audio_status = Some("silence");
                    tracing::info!(
                        client = %client_name,
                        peer = %peer_v4,
                        "Skipped Groq transcription for silence-only audio"
                    );
                }
                Ok(WavValidationOutcome::Speech(clean_wav)) => {
                    match srv.groq.transcribe(&permit, clean_wav).await {
                        Ok(text) => {
                            transcript = Some(text);
                            audio_status = Some("transcribed");
                        }
                        Err(AppError::GroqKeyMissing) => {
                            {
                                let app = srv.app.read().await;
                                app.notify_security_warning(
                                    "Groq API Key Missing",
                                    "Set User env var GROQ_API_KEY_LANCLIP to transcribe voice notes.",
                                );
                            }
                            if !has_image {
                                return Err(AppError::GroqKeyMissing);
                            }
                            audio_status = Some("key_missing");
                        }
                        Err(err) => {
                            {
                                let app = srv.app.read().await;
                                app.notify_info(
                                    "LanClip Audio Failed",
                                    "Voice note transcription failed. Check internet connection or Groq quota.",
                                );
                            }
                            if !has_image {
                                return Err(err);
                            }
                            audio_status = Some("failed");
                        }
                    }
                }
                Err(err) => {
                    if !has_image {
                        return Err(err);
                    }
                    tracing::warn!(
                        client = %client_name,
                        peer = %peer_v4,
                        "Ignored invalid bundled audio payload; continuing with image"
                    );
                    audio_status = Some("failed");
                }
            }
        }
    }

    // 8. Serialize clipboard & Ctrl+V delivery so concurrent arrivals cannot interleave pastes.
    let auto_paste = mode == OperatingMode::CopyAndAutoPaste;
    let should_save = save_to_documents && mode != OperatingMode::Disabled;
    #[cfg(test)]
    let skip_clipboard = srv.skip_clipboard;
    #[cfg(not(test))]
    let skip_clipboard = false;

    let _delivery_guard = srv.delivery_lock.lock().await;
    let image_part = parsed.image;
    let transcript_for_delivery = transcript;
    let has_transcript = transcript_for_delivery.is_some();

    let (status_str, dib_bytes, saved_path, delivery_note) =
        tokio::task::spawn_blocking(move || -> Result<(&'static str, usize, Option<std::path::PathBuf>, Option<&'static str>), AppError> {
            match (image_part, transcript_for_delivery) {
                (Some(img), Some(text)) => {
                    let (dib, saved_path) =
                        decode_and_process_image(&img.bytes, img.format, max_image_kb, should_save)?;
                    let dib_len = dib.len();
                    if skip_clipboard {
                        return Ok(("copied", dib_len, saved_path, None));
                    }
                    let (pasted, note) = deliver_image_and_text(&dib, &text, auto_paste)
                        .map_err(|e| AppError::Internal(e.to_string()))?;
                    Ok((if pasted { "pasted" } else { "copied" }, dib_len, saved_path, note))
                }
                (Some(img), None) => {
                    let (dib, saved_path) =
                        decode_and_process_image(&img.bytes, img.format, max_image_kb, should_save)?;
                    let dib_len = dib.len();
                    if skip_clipboard {
                        return Ok(("copied", dib_len, saved_path, None));
                    }
                    write_dib_to_clipboard(&dib).map_err(|e| AppError::Internal(e.to_string()))?;
                    let mut pasted = false;
                    if auto_paste {
                        if let Err(err) = inject_ctrl_v() {
                            tracing::warn!(error = %err, "Clipboard written but Ctrl+V SendInput failed");
                        } else {
                            pasted = true;
                        }
                    }
                    Ok((if pasted { "pasted" } else { "copied" }, dib_len, saved_path, None))
                }
                (None, Some(text)) => {
                    if skip_clipboard {
                        return Ok(("copied", 0, None, None));
                    }
                    write_text_to_clipboard(&text).map_err(|e| AppError::Internal(e.to_string()))?;
                    let mut pasted = false;
                    if auto_paste {
                        if let Err(err) = inject_ctrl_v() {
                            tracing::warn!(error = %err, "Text clipboard written but Ctrl+V SendInput failed");
                        } else {
                            pasted = true;
                        }
                    }
                    Ok((if pasted { "pasted" } else { "copied" }, 0, None, None))
                }
                (None, None) => Ok(("skipped", 0, None, None)),
            }
        })
        .await
        .map_err(|e| AppError::Internal(e.to_string()))??;

    tracing::info!(
        client = %client_name,
        peer = %peer_v4,
        incoming_bytes,
        dib_bytes,
        max_image_kb = ?max_image_kb,
        saved_path = ?saved_path,
        audio_status = ?audio_status,
        status = status_str,
        "Media frame processed"
    );

    {
        let app = srv.app.read().await;
        if let Some(note) = delivery_note {
            app.notify_info("LanClip Delivery Notice", note);
        } else if has_image && has_transcript {
            let verb = if status_str == "pasted" { "Pasted" } else { "Copied" };
            app.notify_info(
                "LanClip Image + Voice Received",
                format!("{verb} image and transcribed note from {client_name} ({peer_v4})"),
            );
        } else if has_image {
            let verb = if status_str == "pasted" { "Copied & pasted" } else { "Copied" };
            let suffix = match audio_status {
                Some("ignored") => " (audio ignored)",
                Some("key_missing") => " (Groq key missing)",
                Some("failed") => " (audio failed)",
                Some("silence") => " (audio silent)",
                _ => "",
            };
            let body = if saved_path.is_some() {
                format!("{verb} photo from {client_name} ({peer_v4}) & saved to Documents\\LanClip{suffix}")
            } else {
                format!("{verb} photo from {client_name} ({peer_v4}){suffix}")
            };
            app.notify_info("LanClip Image Received", body);
        } else if has_transcript {
            let verb = if status_str == "pasted" { "Copied & pasted" } else { "Copied" };
            app.notify_info(
                "LanClip Voice Note Received",
                format!("{verb} transcribed text from {client_name} ({peer_v4})"),
            );
        } else {
            app.notify_info(
                "LanClip Voice Note Skipped",
                format!("No speech detected in audio from {client_name} ({peer_v4})"),
            );
        }
    }

    Ok(Json(ImageResponse {
        status: status_str,
        max_image_kb,
        audio_status,
    }))
}

#[cfg(test)]
mod tests {
    use super::*;
    use axum::body::Body;
    use axum::http::{Request, StatusCode};
    use std::collections::HashMap;
    use std::sync::Mutex;
    use tower::ServiceExt;
    use zeroize::Zeroizing;

    use crate::crypto::build_lclp_frame_for_test;
    use crate::state::{AppState, MacResolver};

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
            audio_enabled: false,
            audio_write_enabled: false,
            host_name: "TEST-HOST".into(),
            bound_ip: Ipv4Addr::new(192, 168, 1, 10),
            netmask: Ipv4Addr::new(255, 255, 255, 0),
            bound_port: 54821,
            ui_tx: Some(tx),
            mac_resolver: Arc::new(MockMacResolver(Mutex::new(map))),
        }));
        let router = build_router(state, Arc::new(RateLimiter::default()));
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
        let (app, _) = test_app_and_rx(OperatingMode::CopyOnly, PairingState::Unpaired, true, vec![]);
        let req = with_connect_info(
            Request::builder()
                .method("POST")
                .uri("/v1/ping")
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
                .uri("/v1/ping")
                .body(Body::empty())
                .unwrap(),
            Ipv4Addr::new(192, 168, 1, 50),
        );
        let resp2 = app.oneshot(req2).await.unwrap();
        assert_eq!(resp2.status(), StatusCode::FORBIDDEN);
    }

    #[tokio::test]
    async fn rejects_off_subnet_peer() {
        let (app, mut rx) = test_app_and_rx(OperatingMode::CopyOnly, PairingState::Unpaired, false, vec![]);
        let req = with_connect_info(
            Request::builder()
                .method("POST")
                .uri("/v1/ping")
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

        let session = SessionState {
            sid,
            k_c2s: Zeroizing::new(k_c2s),
            k_s2c: Zeroizing::new([0x55; 32]),
            last_seq_num: 0,
            client_name: "Pixel".into(),
            port: 54821,
            paired_mac: Some(paired_mac),
        };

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
                .uri("/v1/ping")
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
                .uri("/v1/ping")
                .header("X-LanClip-Client", "android-v1")
                .body(Body::from(ping1))
                .unwrap(),
            phone_ip,
        );
        let resp2 = app.clone().oneshot(req2).await.unwrap();
        assert_eq!(resp2.status(), StatusCode::CONFLICT);

        // 3. Request from rogue MAC -> 403 MAC_MISMATCH + forced warning even with notifications disabled
        let ping2 = build_lclp_frame_for_test(FLAG_PING, &sid, 2, [5, 6, 7, 8], &k_c2s, &[]);
        let req3 = with_connect_info(
            Request::builder()
                .method("POST")
                .uri("/v1/ping")
                .header("X-LanClip-Client", "android-v1")
                .body(Body::from(ping2))
                .unwrap(),
            rogue_ip,
        );
        let resp3 = app.clone().oneshot(req3).await.unwrap();
        assert_eq!(resp3.status(), StatusCode::FORBIDDEN);
        assert!(matches!(
            rx.try_recv(),
            Ok(UiCommand::NotifySecurityWarning { .. })
        ));
    }

    #[tokio::test]
    async fn rate_limiter_blocks_after_five_failures() {
        let (app, _) = test_app_and_rx(OperatingMode::CopyOnly, PairingState::Unpaired, false, vec![]);
        let peer_ip = Ipv4Addr::new(192, 168, 1, 88);

        for attempt in 0..6 {
            let req = with_connect_info(
                Request::builder()
                    .method("POST")
                    .uri("/v1/ping")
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
        use http_body_util::BodyExt;

        let sid = [0xBB; 16];
        let k_c2s = [0x33; 32];
        let phone_mac = [0x12, 0x34, 0x56, 0x78, 0x9A, 0xBC];
        let phone_ip = Ipv4Addr::new(192, 168, 1, 51);
        let session = SessionState {
            sid,
            k_c2s: Zeroizing::new(k_c2s),
            k_s2c: Zeroizing::new([0x44; 32]),
            last_seq_num: 0,
            client_name: "Pixel".into(),
            port: 54821,
            paired_mac: Some(phone_mac),
        };
        let (tx, mut rx) = tokio::sync::mpsc::channel(64);
        let mut map = HashMap::new();
        map.insert(phone_ip, phone_mac);
        let state = Arc::new(tokio::sync::RwLock::new(AppState {
            mode: OperatingMode::CopyOnly,
            pairing: PairingState::Paired(session),
            notifications_enabled: true,
            max_image_kb: Some(150),
            save_to_documents: false,
            audio_enabled: false,
            audio_write_enabled: false,
            host_name: "TEST-HOST".into(),
            bound_ip: Ipv4Addr::new(192, 168, 1, 10),
            netmask: Ipv4Addr::new(255, 255, 255, 0),
            bound_port: 54821,
            ui_tx: Some(tx),
            mac_resolver: Arc::new(MockMacResolver(Mutex::new(map))),
        }));
        let app = build_router(state, Arc::new(RateLimiter::default()));

        let ping = build_lclp_frame_for_test(FLAG_PING, &sid, 1, [9, 8, 7, 6], &k_c2s, &[]);
        let req = with_connect_info(
            Request::builder()
                .method("POST")
                .uri("/v1/ping")
                .header("X-LanClip-Client", "android-v1")
                .body(Body::from(ping))
                .unwrap(),
            phone_ip,
        );
        let resp = app.oneshot(req).await.unwrap();
        assert_eq!(resp.status(), StatusCode::OK);
        let bytes = resp.into_body().collect().await.unwrap().to_bytes();
        let json: serde_json::Value = serde_json::from_slice(&bytes).unwrap();
        assert_eq!(json["max_image_kb"], 150);
        assert!(rx.try_recv().is_err(), "Heartbeat ping should not emit a toast notification");
    }

    #[tokio::test]
    async fn disabled_mode_rejects_image_without_clipboard_or_save() {
        use http_body_util::BodyExt;

        let sid = [0xCC; 16];
        let k_c2s = [0x55; 32];
        let phone_mac = [0xAA, 0xBB, 0xCC, 0x11, 0x22, 0x33];
        let phone_ip = Ipv4Addr::new(192, 168, 1, 52);
        let session = SessionState {
            sid,
            k_c2s: Zeroizing::new(k_c2s),
            k_s2c: Zeroizing::new([0x66; 32]),
            last_seq_num: 0,
            client_name: "Pixel".into(),
            port: 54821,
            paired_mac: Some(phone_mac),
        };
        let (tx, _rx) = tokio::sync::mpsc::channel(64);
        let mut map = HashMap::new();
        map.insert(phone_ip, phone_mac);
        let state = Arc::new(tokio::sync::RwLock::new(AppState {
            mode: OperatingMode::Disabled,
            pairing: PairingState::Paired(session),
            notifications_enabled: false,
            max_image_kb: None,
            save_to_documents: true,
            audio_enabled: false,
            audio_write_enabled: false,
            host_name: "TEST-HOST".into(),
            bound_ip: Ipv4Addr::new(192, 168, 1, 10),
            netmask: Ipv4Addr::new(255, 255, 255, 0),
            bound_port: 54821,
            ui_tx: Some(tx),
            mac_resolver: Arc::new(MockMacResolver(Mutex::new(map))),
        }));
        let app = build_router(state, Arc::new(RateLimiter::default()));

        let img_frame = build_lclp_frame_for_test(FLAG_JPEG, &sid, 1, [1, 2, 3, 4], &k_c2s, b"fake");
        let req = with_connect_info(
            Request::builder()
                .method("POST")
                .uri("/v1/image")
                .header("X-LanClip-Client", "android-v1")
                .body(Body::from(img_frame))
                .unwrap(),
            phone_ip,
        );
        let resp = app.oneshot(req).await.unwrap();
        assert_eq!(resp.status(), StatusCode::FORBIDDEN);
        let bytes = resp.into_body().collect().await.unwrap().to_bytes();
        let json: serde_json::Value = serde_json::from_slice(&bytes).unwrap();
        assert_eq!(json["error"], "DISABLED");
    }

    #[tokio::test]
    async fn forged_high_seq_image_does_not_advance_replay_window() {
        let sid = [0xDD; 16];
        let k_c2s = [0x77; 32];
        let phone_mac = [0x11, 0x22, 0x33, 0x44, 0x55, 0x66];
        let phone_ip = Ipv4Addr::new(192, 168, 1, 53);
        let session = SessionState {
            sid,
            k_c2s: Zeroizing::new(k_c2s),
            k_s2c: Zeroizing::new([0x88; 32]),
            last_seq_num: 0,
            client_name: "Pixel".into(),
            port: 54821,
            paired_mac: Some(phone_mac),
        };
        let (app, _rx) = test_app_and_rx(
            OperatingMode::CopyOnly,
            PairingState::Paired(session),
            false,
            vec![(phone_ip, phone_mac)],
        );

        let mut forged = build_lclp_frame_for_test(FLAG_JPEG, &sid, 999, [1, 2, 3, 4], &k_c2s, b"fake");
        let last = forged.len() - 1;
        forged[last] ^= 0xFF;

        let req_bad = with_connect_info(
            Request::builder()
                .method("POST")
                .uri("/v1/image")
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
                .uri("/v1/ping")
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
            audio_enabled,
            audio_write_enabled,
            host_name: "TEST-HOST".into(),
            bound_ip: Ipv4Addr::new(192, 168, 1, 10),
            netmask: Ipv4Addr::new(255, 255, 255, 0),
            bound_port: 54821,
            ui_tx: Some(tx),
            mac_resolver: Arc::new(MockMacResolver(Mutex::new(map))),
        }));
        let rate_limiter = Arc::new(RateLimiter::default());
        let sec_state = SecurityState {
            app: app.clone(),
            rate_limiter: rate_limiter.clone(),
        };
        let srv_state = ServerState {
            app,
            rate_limiter,
            groq: Arc::new(GroqClient::default()),
            delivery_lock: Arc::new(tokio::sync::Mutex::new(())),
            skip_clipboard: true,
        };
        Router::new()
            .route(
                "/v1/image",
                post(handle_image).layer(DefaultBodyLimit::max(MAX_IMAGE_BYTES)),
            )
            .with_state(srv_state)
            .layer(middleware::from_fn_with_state(sec_state, security_middleware))
    }

    #[tokio::test]
    async fn audio_only_rejected_post_auth_without_unauth_oracle() {
        use http_body_util::BodyExt;

        let sid = [0x12; 16];
        let k_c2s = [0x34; 32];
        let phone_mac = [0x01, 0x02, 0x03, 0x04, 0x05, 0x06];
        let phone_ip = Ipv4Addr::new(192, 168, 1, 60);
        let session = SessionState {
            sid,
            k_c2s: Zeroizing::new(k_c2s),
            k_s2c: Zeroizing::new([0x56; 32]),
            last_seq_num: 0,
            client_name: "Pixel".into(),
            port: 54821,
            paired_mac: Some(phone_mac),
        };
        let app = build_test_router_skip_clipboard(
            OperatingMode::CopyOnly,
            PairingState::Paired(session),
            false,
            false,
            vec![(phone_ip, phone_mac)],
        );

        // Wrong SID must return 401 UNAUTHORIZED (must NOT leak AUDIO_DISABLED oracle).
        let unauth_wav = build_lclp_frame_for_test(FLAG_AUDIO_WAV, &[0xFF; 16], 1, [1, 2, 3, 4], &k_c2s, b"fake");
        let resp_unauth = app
            .clone()
            .oneshot(with_connect_info(
                Request::builder()
                    .method("POST")
                    .uri("/v1/image")
                    .header("X-LanClip-Client", "android-v1")
                    .body(Body::from(unauth_wav))
                    .unwrap(),
                phone_ip,
            ))
            .await
            .unwrap();
        assert_eq!(resp_unauth.status(), StatusCode::UNAUTHORIZED);

        // Valid authenticated audio-only with audio_enabled=false returns 403 AUDIO_DISABLED.
        let valid_wav = build_lclp_frame_for_test(FLAG_AUDIO_WAV, &sid, 1, [1, 2, 3, 4], &k_c2s, b"fake");
        let resp = app
            .oneshot(with_connect_info(
                Request::builder()
                    .method("POST")
                    .uri("/v1/image")
                    .header("X-LanClip-Client", "android-v1")
                    .body(Body::from(valid_wav))
                    .unwrap(),
                phone_ip,
            ))
            .await
            .unwrap();
        assert_eq!(resp.status(), StatusCode::FORBIDDEN);
        let bytes = resp.into_body().collect().await.unwrap().to_bytes();
        let json: serde_json::Value = serde_json::from_slice(&bytes).unwrap();
        assert_eq!(json["error"], "AUDIO_DISABLED");
    }

    #[tokio::test]
    async fn bundle_with_writing_off_ignores_audio_and_skips_groq_completely() {
        use http_body_util::BodyExt;
        use image::{ImageBuffer, ImageFormat, Rgba};
        use std::io::Cursor;

        let sid = [0x21; 16];
        let k_c2s = [0x43; 32];
        let phone_mac = [0xAA, 0x00, 0xBB, 0x00, 0xCC, 0x01];
        let phone_ip = Ipv4Addr::new(192, 168, 1, 61);
        let session = SessionState {
            sid,
            k_c2s: Zeroizing::new(k_c2s),
            k_s2c: Zeroizing::new([0x65; 32]),
            last_seq_num: 0,
            client_name: "Pixel".into(),
            port: 54821,
            paired_mac: Some(phone_mac),
        };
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

        let frame =
            build_lclp_frame_for_test(FLAG_BUNDLE_MEDIA, &sid, 1, [9, 8, 7, 6], &k_c2s, &bundle);
        let resp = app
            .clone()
            .oneshot(with_connect_info(
                Request::builder()
                    .method("POST")
                    .uri("/v1/image")
                    .header("X-LanClip-Client", "android-v1")
                    .body(Body::from(frame))
                    .unwrap(),
                phone_ip,
            ))
            .await
            .unwrap();
        assert_eq!(resp.status(), StatusCode::OK);
        let bytes = resp.into_body().collect().await.unwrap().to_bytes();
        let json: serde_json::Value = serde_json::from_slice(&bytes).unwrap();
        assert_eq!(json["status"], "copied");
        assert_eq!(json["audio_status"], "ignored");

        // Malformed trailing byte must return 400 BAD_REQUEST.
        let mut bad_bundle = bundle;
        bad_bundle.push(0xFF);
        let bad_frame =
            build_lclp_frame_for_test(FLAG_BUNDLE_MEDIA, &sid, 2, [1, 1, 1, 1], &k_c2s, &bad_bundle);
        let resp_bad = app
            .oneshot(with_connect_info(
                Request::builder()
                    .method("POST")
                    .uri("/v1/image")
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
        let session = SessionState {
            sid,
            k_c2s: Zeroizing::new(k_c2s),
            k_s2c: Zeroizing::new([0x55; 32]),
            last_seq_num: 0,
            client_name: "Pixel".into(),
            port: 54821,
            paired_mac: Some(phone_mac),
        };
        let app_disabled = build_test_router_skip_clipboard(
            OperatingMode::Disabled,
            PairingState::Paired(session.clone()),
            true,
            true,
            vec![(phone_ip, phone_mac)],
        );
        let frame = build_lclp_frame_for_test(FLAG_AUDIO_WAV, &sid, 1, [1, 2, 3, 4], &k_c2s, b"wav");
        let resp = app_disabled
            .oneshot(with_connect_info(
                Request::builder()
                    .method("POST")
                    .uri("/v1/image")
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
        let mut forged = build_lclp_frame_for_test(FLAG_AUDIO_WAV, &sid, 500, [1, 2, 3, 4], &k_c2s, b"wav");
        let last = forged.len() - 1;
        forged[last] ^= 0xFF;
        let resp_bad = app_active
            .clone()
            .oneshot(with_connect_info(
                Request::builder()
                    .method("POST")
                    .uri("/v1/image")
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
                    .uri("/v1/ping")
                    .header("X-LanClip-Client", "android-v1")
                    .body(Body::from(valid_ping))
                    .unwrap(),
                phone_ip,
            ))
            .await
            .unwrap();
        assert_eq!(resp_ok.status(), StatusCode::OK);
    }
}
