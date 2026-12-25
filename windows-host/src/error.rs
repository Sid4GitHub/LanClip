use axum::http::header::CONTENT_TYPE;
use axum::http::StatusCode;
use axum::response::{IntoResponse, Response};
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

    #[error("Update LanClip on your phone, then scan the QR code again")]
    UpdateRequired,

    #[error("Replay frame rejected (sequence number already used or too old)")]
    ReplayRejected,

    #[error("Malformed request: {0}")]
    BadRequest(String),

    #[error("Frame is larger than the host accepts")]
    TooLarge,

    #[error("Upload was too slow")]
    UploadTimeout,

    #[error("Host is busy with another upload")]
    Busy,

    #[error("Another program is using the PC clipboard")]
    ClipboardBusy,

    /// Nothing reached the clipboard, but the image is safe on the PC.
    #[error("{}. The image was saved to Documents\\LanClip.", .0.public_message())]
    SavedOnly(Box<AppError>),

    #[error("Invalid or oversized image payload: {0}")]
    InvalidImage(String),

    #[error("Audio transcription is disabled on host")]
    AudioDisabled,

    #[error("Invalid or oversized audio payload: {0}")]
    InvalidAudio(String),

    #[error("GROQ_API_KEY_LANCLIP environment variable is not configured")]
    GroqKeyMissing,

    #[error("Host could not save its session state, so audio was not processed")]
    SessionNotSaved,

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
            AppError::UpdateRequired => (StatusCode::UPGRADE_REQUIRED, "UPDATE_REQUIRED"),
            AppError::ReplayRejected => (StatusCode::CONFLICT, "REPLAY_REJECTED"),
            AppError::BadRequest(_) => (StatusCode::BAD_REQUEST, "BAD_REQUEST"),
            AppError::TooLarge => (StatusCode::PAYLOAD_TOO_LARGE, "TOO_LARGE"),
            AppError::UploadTimeout => (StatusCode::REQUEST_TIMEOUT, "UPLOAD_TIMEOUT"),
            AppError::Busy => (StatusCode::SERVICE_UNAVAILABLE, "BUSY"),
            AppError::ClipboardBusy => (StatusCode::SERVICE_UNAVAILABLE, "CLIPBOARD_BUSY"),
            AppError::SavedOnly(cause) => cause.status_and_code(),
            AppError::InvalidImage(_) => (StatusCode::BAD_REQUEST, "INVALID_IMAGE"),
            AppError::AudioDisabled => (StatusCode::FORBIDDEN, "AUDIO_DISABLED"),
            AppError::InvalidAudio(_) => (StatusCode::BAD_REQUEST, "INVALID_AUDIO"),
            AppError::GroqKeyMissing => (StatusCode::SERVICE_UNAVAILABLE, "GROQ_KEY_MISSING"),
            AppError::SessionNotSaved => (StatusCode::SERVICE_UNAVAILABLE, "SESSION_NOT_SAVED"),
            AppError::TranscriptionFailed => (StatusCode::BAD_GATEWAY, "TRANSCRIPTION_FAILED"),
            AppError::RateLimited => (StatusCode::TOO_MANY_REQUESTS, "RATE_LIMITED"),
            AppError::Internal(_) => (StatusCode::INTERNAL_SERVER_ERROR, "INTERNAL_ERROR"),
        }
    }
}

impl AppError {
    /// Status and JSON body. Used as is before authentication, and sealed after it.
    pub fn to_body(&self) -> (StatusCode, Vec<u8>) {
        let (status, code) = self.status_and_code();
        if let AppError::Internal(detail) = self.cause() {
            tracing::error!(detail = %detail, "Internal host error");
        }
        let message = match self {
            AppError::SavedOnly(_) => self.to_string(),
            other => other.public_message(),
        };
        let body = ErrorBody {
            error: code,
            message,
        };
        (status, serde_json::to_vec(&body).unwrap_or_default())
    }

    fn cause(&self) -> &AppError {
        match self {
            AppError::SavedOnly(cause) => cause.cause(),
            other => other,
        }
    }

    /// Internal details can name files or OS errors, so they stay in the log.
    fn public_message(&self) -> String {
        match self {
            AppError::Internal(_) => "Internal host error".into(),
            other => other.to_string(),
        }
    }
}

impl IntoResponse for AppError {
    fn into_response(self) -> Response {
        let (status, body) = self.to_body();
        (status, [(CONTENT_TYPE, "application/json")], body).into_response()
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use http_body_util::BodyExt;

    #[test]
    fn a_saved_image_keeps_the_error_code_and_says_where_it_is() {
        let hidden = AppError::Internal("C:\\secret".into());
        for (cause, code) in [
            (AppError::ClipboardBusy, "CLIPBOARD_BUSY"),
            (hidden, "INTERNAL_ERROR"),
        ] {
            let (_, body) = AppError::SavedOnly(Box::new(cause)).to_body();
            let text = String::from_utf8(body).unwrap();
            assert!(text.contains(code) && text.contains("saved to Documents"));
            assert!(!text.contains("secret"));
        }
    }

    #[tokio::test]
    async fn internal_error_detail_is_not_sent_to_the_peer() {
        let resp = AppError::Internal("C:\\Users\\me\\session.bin".into()).into_response();
        assert_eq!(resp.status(), StatusCode::INTERNAL_SERVER_ERROR);
        let body = resp.into_body().collect().await.unwrap().to_bytes();
        let text = String::from_utf8(body.to_vec()).unwrap();
        assert!(text.contains("INTERNAL_ERROR"));
        assert!(!text.contains("session.bin"));
    }
}
