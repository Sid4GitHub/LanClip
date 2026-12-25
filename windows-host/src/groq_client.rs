use std::collections::VecDeque;
use std::error::Error as StdError;
use std::future::Future;
use std::net::{IpAddr, Ipv4Addr, Ipv6Addr, SocketAddr};
use std::pin::Pin;
use std::sync::{Arc, Mutex, OnceLock};
use std::time::{Duration, Instant};

use reqwest::dns::{Addrs, Name, Resolve, Resolving};
use reqwest::header::{HeaderValue, AUTHORIZATION};
use reqwest::multipart::{Form, Part};
use reqwest::redirect::Policy;
use reqwest::tls::Version;
use reqwest::{Client, StatusCode};
use serde::Deserialize;
use tokio::sync::Semaphore;
use windows::core::{w, PCWSTR};
use windows::Win32::System::Registry::{
    RegCloseKey, RegOpenKeyExW, RegQueryValueExW, HKEY, HKEY_CURRENT_USER, KEY_READ, REG_EXPAND_SZ,
    REG_SZ, REG_VALUE_TYPE,
};
use zeroize::Zeroizing;

use crate::audio::{sanitize_transcript, SanitizedWavAudio, TranscriptionPermit};
use crate::error::AppError;

const GROQ_HOST: &str = "api.groq.com";
const GROQ_PORT: u16 = 443;
const GROQ_TRANSCRIPTION_URL: &str = "https://api.groq.com/openai/v1/audio/transcriptions";
const GROQ_MODEL: &str = "whisper-large-v3";
const GROQ_LANGUAGE: &str = "en";
const GROQ_KEY_ENV_NAME: &str = "GROQ_API_KEY_LANCLIP";

const CONNECT_TIMEOUT: Duration = Duration::from_secs(4);
const ATTEMPT_TIMEOUT: Duration = Duration::from_secs(18);
const RETRY_ELAPSED_BUDGET: Duration = Duration::from_secs(12);
const RETRY_DELAY: Duration = Duration::from_millis(500);
const MAX_RESPONSE_BYTES: usize = 256 * 1024;
const MAX_API_KEY_LEN: usize = 512;

const EGRESS_WINDOW: Duration = Duration::from_secs(60);
const MAX_CALLS_PER_WINDOW: usize = 10;

#[derive(Deserialize)]
struct GroqTranscriptionResponse {
    text: String,
}

/// Strictly rejects any DNS resolution outside `api.groq.com` and filters out all
/// non-public IPv4/IPv6 addresses to eliminate hosts-file spoofing, DNS rebinding, and SSRF.
struct PublicOnlyGroqResolver;

impl Resolve for PublicOnlyGroqResolver {
    fn resolve(&self, name: Name) -> Resolving {
        let host = name.as_str().to_string();
        Box::pin(async move {
            if !host.eq_ignore_ascii_case(GROQ_HOST) {
                return Err(Box::new(std::io::Error::new(
                    std::io::ErrorKind::PermissionDenied,
                    "Blocked outbound DNS lookup for non-allowlisted host",
                )) as Box<dyn StdError + Send + Sync>);
            }

            let resolved = tokio::net::lookup_host((GROQ_HOST, GROQ_PORT))
                .await
                .map_err(|e| Box::new(e) as Box<dyn StdError + Send + Sync>)?;

            let public_addrs: Vec<SocketAddr> = resolved
                .filter(|addr| is_public_global_ip(addr.ip()))
                .collect();

            if public_addrs.is_empty() {
                return Err(Box::new(std::io::Error::new(
                    std::io::ErrorKind::PermissionDenied,
                    "No public global IP addresses resolved for api.groq.com",
                )) as Box<dyn StdError + Send + Sync>);
            }

            let iter: Addrs = Box::new(public_addrs.into_iter());
            Ok(iter)
        })
            as Pin<Box<dyn Future<Output = Result<Addrs, Box<dyn StdError + Send + Sync>>> + Send>>
    }
}

pub fn is_public_global_ip(ip: IpAddr) -> bool {
    match ip {
        IpAddr::V4(v4) => is_public_ipv4(v4),
        IpAddr::V6(v6) => is_public_ipv6(v6),
    }
}

fn is_public_ipv4(ip: Ipv4Addr) -> bool {
    let oct = ip.octets();
    if ip.is_private()
        || ip.is_loopback()
        || ip.is_link_local()
        || ip.is_broadcast()
        || ip.is_documentation()
        || ip.is_multicast()
        || ip.is_unspecified()
    {
        return false;
    }
    // 100.64.0.0/10 (CGNAT / Tailscale)
    if oct[0] == 100 && (oct[1] & 0xC0) == 64 {
        return false;
    }
    // 198.18.0.0/15 (Benchmarking)
    if oct[0] == 198 && (oct[1] & 0xFE) == 18 {
        return false;
    }
    // 240.0.0.0/4 (Reserved) and 0.0.0.0/8 ("This network")
    if oct[0] == 0 || oct[0] >= 240 {
        return false;
    }
    true
}

fn is_public_ipv6(ip: Ipv6Addr) -> bool {
    if let Some(mapped) = ip.to_ipv4_mapped() {
        return is_public_ipv4(mapped);
    }
    if ip.is_loopback() || ip.is_unspecified() || ip.is_multicast() {
        return false;
    }
    let seg = ip.segments();
    // Unique local fc00::/7
    if (seg[0] & 0xFE00) == 0xFC00 {
        return false;
    }
    // Link-local unicast fe80::/10
    if (seg[0] & 0xFFC0) == 0xFE80 {
        return false;
    }
    // Documentation 2001:db8::/32
    if seg[0] == 0x2001 && seg[1] == 0x0DB8 {
        return false;
    }
    // NAT64 well-known prefix 64:ff9b::/96
    if seg[0] == 0x0064
        && seg[1] == 0xFF9B
        && seg[2] == 0
        && seg[3] == 0
        && seg[4] == 0
        && seg[5] == 0
    {
        return false;
    }
    true
}

pub fn validate_api_key(raw: &str) -> Result<Zeroizing<String>, AppError> {
    let trimmed = raw.trim();
    if trimmed.is_empty() || trimmed.len() > MAX_API_KEY_LEN {
        return Err(AppError::GroqKeyMissing);
    }
    if !trimmed.bytes().all(|b| (0x21..=0x7E).contains(&b)) {
        return Err(AppError::GroqKeyMissing);
    }
    Ok(Zeroizing::new(trimmed.to_string()))
}

fn read_user_env_from_registry() -> Option<Zeroizing<String>> {
    unsafe {
        let mut hkey = HKEY::default();
        if RegOpenKeyExW(HKEY_CURRENT_USER, w!("Environment"), 0, KEY_READ, &mut hkey).is_err() {
            return None;
        }

        let result = (|| -> Option<Zeroizing<String>> {
            let value_name: PCWSTR = w!("GROQ_API_KEY_LANCLIP");
            let mut val_type = REG_VALUE_TYPE::default();
            let mut byte_len: u32 = 0;

            if RegQueryValueExW(
                hkey,
                value_name,
                None,
                Some(&mut val_type),
                None,
                Some(&mut byte_len),
            )
            .is_err()
            {
                return None;
            }
            if val_type != REG_SZ && val_type != REG_EXPAND_SZ {
                return None;
            }
            // Reject empty or absurdly large values cleanly.
            if byte_len == 0 || byte_len > ((MAX_API_KEY_LEN + 16) * 2) as u32 {
                return None;
            }

            let u16_len = (byte_len as usize).div_ceil(2);
            let mut buf = Zeroizing::new(vec![0u16; u16_len]);
            let mut actual_bytes = (u16_len * 2) as u32;
            if RegQueryValueExW(
                hkey,
                value_name,
                None,
                Some(&mut val_type),
                Some(buf.as_mut_ptr() as *mut u8),
                Some(&mut actual_bytes),
            )
            .is_err()
            {
                return None;
            }

            let valid_u16 = (actual_bytes as usize) / 2;
            let slice = &buf[..valid_u16.min(buf.len())];
            let end = slice.iter().position(|&c| c == 0).unwrap_or(slice.len());
            let decoded = Zeroizing::new(String::from_utf16(&slice[..end]).ok()?);
            // Refuse unexpanded REG_EXPAND_SZ values to avoid unexpected env substitution.
            if val_type == REG_EXPAND_SZ && decoded.contains('%') {
                return None;
            }
            validate_api_key(&decoded).ok()
        })();

        let _ = RegCloseKey(hkey);
        result
    }
}

pub fn load_groq_api_key() -> Result<Zeroizing<String>, AppError> {
    if let Ok(val) = std::env::var(GROQ_KEY_ENV_NAME) {
        let z = Zeroizing::new(val);
        if let Ok(valid) = validate_api_key(&z) {
            return Ok(valid);
        }
    }
    read_user_env_from_registry().ok_or(AppError::GroqKeyMissing)
}

pub fn is_groq_key_configured() -> bool {
    load_groq_api_key().is_ok()
}

struct EgressRateLimiter {
    calls: Mutex<VecDeque<Instant>>,
}

impl Default for EgressRateLimiter {
    fn default() -> Self {
        Self {
            calls: Mutex::new(VecDeque::new()),
        }
    }
}

impl EgressRateLimiter {
    fn try_acquire(&self) -> bool {
        let now = Instant::now();
        let mut q = self.calls.lock().unwrap_or_else(|e| e.into_inner());
        while let Some(&front) = q.front() {
            if now.duration_since(front) > EGRESS_WINDOW {
                q.pop_front();
            } else {
                break;
            }
        }
        if q.len() >= MAX_CALLS_PER_WINDOW {
            return false;
        }
        q.push_back(now);
        true
    }
}

/// Hardened, lazy-initialized outbound HTTPS client restricted exclusively to Groq Whisper.
/// No TLS client state or network socket is created until a permitted audio call arrives.
pub struct GroqClient {
    http_client: OnceLock<Client>,
    concurrency: Semaphore,
    rate_limiter: EgressRateLimiter,
}

impl Default for GroqClient {
    fn default() -> Self {
        Self {
            http_client: OnceLock::new(),
            concurrency: Semaphore::new(1),
            rate_limiter: EgressRateLimiter::default(),
        }
    }
}

impl GroqClient {
    fn client(&self) -> Result<&Client, AppError> {
        if let Some(c) = self.http_client.get() {
            return Ok(c);
        }
        let built = Client::builder()
            .no_proxy()
            .https_only(true)
            .min_tls_version(Version::TLS_1_2)
            .redirect(Policy::none())
            .dns_resolver(Arc::new(PublicOnlyGroqResolver))
            .connect_timeout(CONNECT_TIMEOUT)
            .timeout(ATTEMPT_TIMEOUT)
            .pool_max_idle_per_host(1)
            .tcp_nodelay(true)
            .build()
            .map_err(|_| AppError::Internal("Failed to build Groq TLS client".into()))?;
        let _ = self.http_client.set(built);
        Ok(self.http_client.get().expect("client initialized"))
    }

    /// Transcribes canonicalized 16 kHz mono PCM WAV bytes via Groq `whisper-large-v3`.
    /// Callers must prove policy authorization via `&_permit` and audio safety via `SanitizedWavAudio`.
    pub async fn transcribe(
        &self,
        _permit: &TranscriptionPermit,
        audio: SanitizedWavAudio,
    ) -> Result<String, AppError> {
        let api_key = load_groq_api_key()?;
        if !self.rate_limiter.try_acquire() {
            tracing::warn!("Blocked outbound Groq call due to host egress rate limit");
            return Err(AppError::TranscriptionFailed);
        }

        let _slot = self
            .concurrency
            .acquire()
            .await
            .map_err(|_| AppError::TranscriptionFailed)?;

        let client = self.client()?;
        let wav_len = audio.byte_len();
        let wav_bytes = audio.into_zeroizing_bytes();
        let auth_str = Zeroizing::new(format!("Bearer {}", api_key.as_str()));
        drop(api_key);

        let mut auth_header =
            HeaderValue::from_str(&auth_str).map_err(|_| AppError::GroqKeyMissing)?;
        auth_header.set_sensitive(true);
        drop(auth_str);

        let start = Instant::now();
        let mut attempt = 0u8;

        let result = loop {
            attempt += 1;
            // `Part::bytes` requires Vec<u8> (crate limitation); original buffer stays Zeroizing
            // and is dropped immediately after the loop completes.
            let part = Part::bytes(wav_bytes.as_slice().to_vec())
                .file_name("audio.wav")
                .mime_str("audio/wav")
                .map_err(|_| AppError::Internal("Invalid audio MIME".into()))?;

            let form = Form::new()
                .part("file", part)
                .text("model", GROQ_MODEL)
                .text("language", GROQ_LANGUAGE)
                .text("response_format", "json")
                .text("temperature", "0");

            let resp_res = client
                .post(GROQ_TRANSCRIPTION_URL)
                .header(AUTHORIZATION, auth_header.clone())
                .multipart(form)
                .send()
                .await;

            match resp_res {
                Ok(resp) => {
                    let status = resp.status();
                    if status == StatusCode::OK {
                        let body = read_bounded_body(resp, MAX_RESPONSE_BYTES).await?;
                        let parsed: GroqTranscriptionResponse = serde_json::from_slice(&body)
                            .map_err(|_| AppError::TranscriptionFailed)?;
                        let sanitized = sanitize_transcript(&parsed.text)?;
                        let latency_ms = start.elapsed().as_millis() as u64;
                        tracing::info!(
                            wav_bytes = wav_len,
                            latency_ms,
                            http_status = status.as_u16(),
                            transcript_chars = sanitized.chars().count(),
                            "Groq Whisper transcription completed"
                        );
                        break Ok(sanitized);
                    }

                    let is_transient = matches!(
                        status,
                        StatusCode::INTERNAL_SERVER_ERROR
                            | StatusCode::BAD_GATEWAY
                            | StatusCode::SERVICE_UNAVAILABLE
                            | StatusCode::GATEWAY_TIMEOUT
                    );
                    if is_transient && attempt == 1 && start.elapsed() < RETRY_ELAPSED_BUDGET {
                        tracing::warn!(
                            http_status = status.as_u16(),
                            "Transient Groq error; retrying once"
                        );
                        tokio::time::sleep(RETRY_DELAY).await;
                        continue;
                    }

                    tracing::warn!(
                        wav_bytes = wav_len,
                        http_status = status.as_u16(),
                        latency_ms = start.elapsed().as_millis() as u64,
                        "Groq Whisper transcription rejected"
                    );
                    break Err(AppError::TranscriptionFailed);
                }
                Err(err) => {
                    let retryable = err.is_connect() || err.is_timeout();
                    if retryable && attempt == 1 && start.elapsed() < RETRY_ELAPSED_BUDGET {
                        tracing::warn!("Transient Groq transport failure; retrying once");
                        tokio::time::sleep(RETRY_DELAY).await;
                        continue;
                    }
                    tracing::warn!(
                        wav_bytes = wav_len,
                        latency_ms = start.elapsed().as_millis() as u64,
                        is_timeout = err.is_timeout(),
                        is_connect = err.is_connect(),
                        "Groq Whisper transport error"
                    );
                    break Err(AppError::TranscriptionFailed);
                }
            }
        };

        drop(wav_bytes);
        result
    }
}

async fn read_bounded_body(
    mut resp: reqwest::Response,
    max_bytes: usize,
) -> Result<Vec<u8>, AppError> {
    if let Some(len) = resp.content_length() {
        if len > max_bytes as u64 {
            return Err(AppError::TranscriptionFailed);
        }
    }
    let mut out = Vec::new();
    while let Some(chunk) = resp
        .chunk()
        .await
        .map_err(|_| AppError::TranscriptionFailed)?
    {
        if out.len().saturating_add(chunk.len()) > max_bytes {
            return Err(AppError::TranscriptionFailed);
        }
        out.extend_from_slice(&chunk);
    }
    Ok(out)
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::str::FromStr;

    #[test]
    fn public_global_ip_blocks_private_loopback_cgnat_link_local_and_mapped() {
        let blocked = [
            "127.0.0.1",
            "0.0.0.0",
            "10.0.0.1",
            "172.16.0.5",
            "192.168.1.1",
            "169.254.169.254",
            "100.64.0.1",
            "198.18.0.1",
            "224.0.0.1",
            "240.0.0.1",
            "255.255.255.255",
            "::1",
            "::",
            "fc00::1",
            "fd12:3456::1",
            "fe80::1",
            "2001:db8::1",
            "64:ff9b::192.168.1.1",
            "::ffff:127.0.0.1",
            "::ffff:192.168.1.10",
            "::ffff:169.254.169.254",
            "ff02::1",
        ];
        for s in blocked {
            let ip = IpAddr::from_str(s).unwrap();
            assert!(!is_public_global_ip(ip), "expected {s} to be blocked");
        }

        let allowed = ["104.18.10.20", "172.64.150.1", "8.8.8.8", "2606:4700::1111"];
        for s in allowed {
            let ip = IpAddr::from_str(s).unwrap();
            assert!(is_public_global_ip(ip), "expected {s} to be allowed");
        }
    }

    #[test]
    fn api_key_validation_rejects_crlf_empty_whitespace_and_oversized() {
        assert!(validate_api_key("gsk_validKey123").is_ok());
        assert!(validate_api_key("  gsk_validKey123  ").is_ok());
        assert!(validate_api_key("").is_err());
        assert!(validate_api_key("   ").is_err());
        assert!(validate_api_key("gsk_bad\r\nX-Evil: 1").is_err());
        assert!(validate_api_key("gsk_bad key").is_err());
        assert!(validate_api_key(&"a".repeat(MAX_API_KEY_LEN + 1)).is_err());
    }

    #[test]
    fn egress_rate_limiter_caps_calls_per_window() {
        let limiter = EgressRateLimiter::default();
        for _ in 0..MAX_CALLS_PER_WINDOW {
            assert!(limiter.try_acquire());
        }
        assert!(!limiter.try_acquire());
    }

    #[test]
    fn groq_language_is_pinned_to_valid_iso639_1_english() {
        assert_eq!(GROQ_LANGUAGE, "en");
        assert_eq!(GROQ_LANGUAGE.len(), 2);
        assert!(GROQ_LANGUAGE.bytes().all(|b| b.is_ascii_lowercase()));
    }
}
