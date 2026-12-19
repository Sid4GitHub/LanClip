use axum::http::StatusCode;
use axum::response::{IntoResponse, Response};
use axum::Json;
use serde::Serialize;
use thiserror::Error;

#[derive(Debug, Serialize)]
pub struct ErrorBody<'a> {
    pub error: &'a str,
    pub message: String,
}

#[derive(Debug, Error)]
pub enum AppError {
    #[error("Host is currently in Disabled mode")]
    Disabled,

    #[error("Host is already paired to another device")]
    AlreadyPaired,

    #[error("Pairing window is closed or expired")]
    PairingClosed,

    #[error("Unauthorized or unknown session")]
    Unauthorized,

    #[error("Browser-originated or unauthenticated client header rejected")]
    ForbiddenOrigin,

    #[error("Peer IP address is outside local adapter subnet")]
    SubnetMismatch,

    #[error("Peer MAC address does not match paired device")]
    MacMismatch,

    #[error("Replay frame rejected (sequence number not monotonic)")]
    ReplayRejected,

    #[error("Malformed request: {0}")]
    BadRequest(String),

    #[error("Invalid or oversized image payload: {0}")]
    InvalidImage(String),

    #[error("Audio transcription is disabled on host")]
    AudioDisabled,

    #[error("Invalid or oversized audio payload: {0}")]
    InvalidAudio(String),

    #[error("GROQ_API_KEY_LANCLIP environment variable is not configured")]
    GroqKeyMissing,

    #[error("Audio transcription failed")]
    TranscriptionFailed,

    #[error("Too many failed authentication attempts")]
    RateLimited,

    #[error("Internal host error: {0}")]
    Internal(String),
}

impl AppError {
    pub fn status_and_code(&self) -> (StatusCode, &'static str) {
        match self {
            AppError::Disabled => (StatusCode::FORBIDDEN, "DISABLED"),
            AppError::AlreadyPaired => (StatusCode::FORBIDDEN, "ALREADY_PAIRED"),
            AppError::PairingClosed => (StatusCode::FORBIDDEN, "PAIRING_CLOSED"),
            AppError::Unauthorized => (StatusCode::UNAUTHORIZED, "UNAUTHORIZED"),
            AppError::ForbiddenOrigin => (StatusCode::FORBIDDEN, "FORBIDDEN_ORIGIN"),
            AppError::SubnetMismatch => (StatusCode::FORBIDDEN, "SUBNET_MISMATCH"),
            AppError::MacMismatch => (StatusCode::FORBIDDEN, "MAC_MISMATCH"),
            AppError::ReplayRejected => (StatusCode::CONFLICT, "REPLAY_REJECTED"),
            AppError::BadRequest(_) => (StatusCode::BAD_REQUEST, "BAD_REQUEST"),
            AppError::InvalidImage(_) => (StatusCode::BAD_REQUEST, "INVALID_IMAGE"),
            AppError::AudioDisabled => (StatusCode::FORBIDDEN, "AUDIO_DISABLED"),
            AppError::InvalidAudio(_) => (StatusCode::BAD_REQUEST, "INVALID_AUDIO"),
            AppError::GroqKeyMissing => (StatusCode::SERVICE_UNAVAILABLE, "GROQ_KEY_MISSING"),
            AppError::TranscriptionFailed => (StatusCode::BAD_GATEWAY, "TRANSCRIPTION_FAILED"),
            AppError::RateLimited => (StatusCode::TOO_MANY_REQUESTS, "RATE_LIMITED"),
            AppError::Internal(_) => (StatusCode::INTERNAL_SERVER_ERROR, "INTERNAL_ERROR"),
        }
    }
}

impl IntoResponse for AppError {
    fn into_response(self) -> Response {
        let (status, code) = self.status_and_code();
        let body = Json(ErrorBody {
            error: code,
            message: self.to_string(),
        });
        (status, body).into_response()
    }
}
