use image::ImageFormat;
use zeroize::Zeroizing;

use crate::crypto::{FLAG_AUDIO_WAV, FLAG_BUNDLE_MEDIA, FLAG_JPEG, FLAG_WEBP};
use crate::error::AppError;
use crate::state::OperatingMode;

pub const BUNDLE_ENVELOPE_VERSION: u8 = 0x01;
pub const MAX_BUNDLE_IMAGE_BYTES: usize = 10 * 1024 * 1024;
pub const MAX_WAV_BYTES: usize = 4_000_000;

pub const WAV_SAMPLE_RATE_HZ: u32 = 16_000;
pub const WAV_CHANNELS: u16 = 1;
pub const WAV_BITS_PER_SAMPLE: u16 = 16;
pub const WAV_BLOCK_ALIGN: u16 = WAV_CHANNELS * (WAV_BITS_PER_SAMPLE / 8); // 2 bytes
pub const WAV_BYTE_RATE: u32 = WAV_SAMPLE_RATE_HZ * (WAV_BLOCK_ALIGN as u32); // 32_000 B/s

pub const MIN_PCM_BYTES: usize = (WAV_BYTE_RATE as usize) * 15 / 100; // 0.15s = 4,800 bytes
pub const MAX_PCM_BYTES: usize = (WAV_BYTE_RATE as usize) * 120; // 120s = 3,840,000 bytes
const VAD_WINDOW_SAMPLES: usize = (WAV_SAMPLE_RATE_HZ as usize) / 50; // 20ms = 320 samples
const VAD_MIN_ACTIVE_WINDOWS: usize = 3; // >= 60ms of non-silence
const VAD_EDGE_PADDING_WINDOWS: usize = 12; // ~240ms natural speech padding
const VAD_RMS_THRESHOLD: f64 = 65.0;
const VAD_PEAK_THRESHOLD: i32 = 350;

pub const MAX_TRANSCRIPT_CHARS: usize = 16_384;

/// Unforgeable compile-time witness proving host mode, audio toggle, and writing policy
/// were checked and explicitly allow outbound transcription of sanitized audio.
pub struct TranscriptionPermit {
    _private: (),
}

pub enum AudioPolicyDecision {
    IgnoreAudio,
    RejectAudioOnly,
    Transcribe(TranscriptionPermit),
}

pub struct AudioPolicyGate;

impl AudioPolicyGate {
    /// Central fail-closed policy gate governing whether any audio payload may reach Groq.
    pub fn evaluate(
        mode: OperatingMode,
        audio_enabled: bool,
        audio_write_enabled: bool,
        has_image: bool,
    ) -> AudioPolicyDecision {
        if mode == OperatingMode::Disabled || !audio_enabled {
            return if has_image {
                AudioPolicyDecision::IgnoreAudio
            } else {
                AudioPolicyDecision::RejectAudioOnly
            };
        }
        if has_image && !audio_write_enabled {
            return AudioPolicyDecision::IgnoreAudio;
        }
        AudioPolicyDecision::Transcribe(TranscriptionPermit { _private: () })
    }
}

pub struct ParsedImagePart {
    pub format: ImageFormat,
    pub bytes: Zeroizing<Vec<u8>>,
}

pub struct ParsedMedia {
    pub image: Option<ParsedImagePart>,
    pub wav_bytes: Option<Zeroizing<Vec<u8>>>,
}

/// Strictly parses decrypted LCLP media plaintext into image and/or audio parts.
/// When `keep_audio` is `false`, any audio slice inside a bundle is never copied out
/// and the source `Zeroizing<Vec<u8>>` plaintext is zeroed on return.
pub fn parse_media_envelope(
    flags: u8,
    plaintext: Zeroizing<Vec<u8>>,
    keep_audio: bool,
) -> Result<ParsedMedia, AppError> {
    match flags {
        FLAG_JPEG => Ok(ParsedMedia {
            image: Some(ParsedImagePart {
                format: ImageFormat::Jpeg,
                bytes: plaintext,
            }),
            wav_bytes: None,
        }),
        FLAG_WEBP => Ok(ParsedMedia {
            image: Some(ParsedImagePart {
                format: ImageFormat::WebP,
                bytes: plaintext,
            }),
            wav_bytes: None,
        }),
        FLAG_AUDIO_WAV => {
            if plaintext.len() > MAX_WAV_BYTES {
                return Err(AppError::InvalidAudio(
                    "Audio payload exceeds 4 MB cap".into(),
                ));
            }
            let wav_bytes = if keep_audio { Some(plaintext) } else { None };
            Ok(ParsedMedia {
                image: None,
                wav_bytes,
            })
        }
        FLAG_BUNDLE_MEDIA => {
            if plaintext.len() < 10 {
                return Err(AppError::BadRequest("Bundle envelope too short".into()));
            }
            if plaintext[0] != BUNDLE_ENVELOPE_VERSION {
                return Err(AppError::BadRequest(
                    "Unsupported bundle envelope version".into(),
                ));
            }
            let img_format = match plaintext[1] {
                FLAG_JPEG => ImageFormat::Jpeg,
                FLAG_WEBP => ImageFormat::WebP,
                _ => {
                    return Err(AppError::BadRequest(
                        "Invalid bundle image format flag".into(),
                    ))
                }
            };
            let img_len = u32::from_be_bytes(plaintext[2..6].try_into().unwrap()) as usize;
            if img_len == 0 || img_len > MAX_BUNDLE_IMAGE_BYTES {
                return Err(AppError::BadRequest(
                    "Bundle image length out of bounds".into(),
                ));
            }
            let wav_len_offset = 6usize
                .checked_add(img_len)
                .ok_or_else(|| AppError::BadRequest("Bundle length overflow".into()))?;
            let wav_start = wav_len_offset
                .checked_add(4)
                .ok_or_else(|| AppError::BadRequest("Bundle length overflow".into()))?;
            if wav_start > plaintext.len() {
                return Err(AppError::BadRequest(
                    "Bundle truncated before audio header".into(),
                ));
            }
            let wav_len =
                u32::from_be_bytes(plaintext[wav_len_offset..wav_start].try_into().unwrap())
                    as usize;
            if wav_len == 0 || wav_len > MAX_WAV_BYTES {
                return Err(AppError::InvalidAudio(
                    "Bundle audio length out of bounds".into(),
                ));
            }
            let total = wav_start
                .checked_add(wav_len)
                .ok_or_else(|| AppError::BadRequest("Bundle length overflow".into()))?;
            if total != plaintext.len() {
                return Err(AppError::BadRequest(
                    "Bundle length mismatch or unexpected trailing bytes".into(),
                ));
            }

            let image_bytes = Zeroizing::new(plaintext[6..wav_len_offset].to_vec());
            let wav_bytes = if keep_audio {
                Some(Zeroizing::new(plaintext[wav_start..total].to_vec()))
            } else {
                None
            };
            // `plaintext` drops and zeroizes here.
            Ok(ParsedMedia {
                image: Some(ParsedImagePart {
                    format: img_format,
                    bytes: image_bytes,
                }),
                wav_bytes,
            })
        }
        _ => Err(AppError::BadRequest("Unsupported media flag".into())),
    }
}

/// Strictly canonicalized 16 kHz mono 16-bit PCM RIFF/WAVE payload (44-byte header only,
/// all metadata chunks stripped, trailing/leading silence trimmed).
/// Can only be constructed via [`SanitizedWavAudio::from_raw_wav`].
pub struct SanitizedWavAudio {
    canonical_wav: Zeroizing<Vec<u8>>,
}

pub enum WavValidationOutcome {
    SilenceOnly,
    Speech(SanitizedWavAudio),
}

impl SanitizedWavAudio {
    #[cfg(test)]
    pub fn as_bytes(&self) -> &[u8] {
        &self.canonical_wav
    }

    pub fn byte_len(&self) -> usize {
        self.canonical_wav.len()
    }

    /// Consumes this sanitized wrapper, returning the canonical WAV bytes wrapped in `Zeroizing`.
    pub fn into_zeroizing_bytes(self) -> Zeroizing<Vec<u8>> {
        self.canonical_wav
    }

    /// Validates raw WAV bytes, rejects non-audio magic or invalid PCM parameters,
    /// strips all non-`fmt `/non-`data` chunks, trims silence with two-factor RMS+peak VAD,
    /// and rebuilds a fresh canonical 44-byte RIFF/WAVE header in RAM.
    pub fn from_raw_wav(raw: Zeroizing<Vec<u8>>) -> Result<WavValidationOutcome, AppError> {
        if raw.len() < 44 || raw.len() > MAX_WAV_BYTES {
            return Err(AppError::InvalidAudio(
                "WAV payload size out of bounds".into(),
            ));
        }
        if &raw[0..4] != b"RIFF" || &raw[8..12] != b"WAVE" {
            return Err(AppError::InvalidAudio(
                "Payload is not a RIFF/WAVE audio file".into(),
            ));
        }
        let riff_size = u32::from_le_bytes(raw[4..8].try_into().unwrap()) as usize;
        let expected_len = riff_size
            .checked_add(8)
            .ok_or_else(|| AppError::InvalidAudio("RIFF chunk size overflow".into()))?;
        if riff_size < 4 || expected_len != raw.len() {
            return Err(AppError::InvalidAudio(
                "RIFF container length mismatch or trailing bytes".into(),
            ));
        }

        let mut offset = 12usize;
        let mut saw_fmt = false;
        let mut pcm_range: Option<(usize, usize)> = None;

        while offset < raw.len() {
            let hdr_end = offset
                .checked_add(8)
                .ok_or_else(|| AppError::InvalidAudio("RIFF subchunk header overflow".into()))?;
            if hdr_end > raw.len() {
                return Err(AppError::InvalidAudio(
                    "Truncated RIFF subchunk header".into(),
                ));
            }
            let chunk_id = &raw[offset..offset + 4];
            let chunk_size =
                u32::from_le_bytes(raw[offset + 4..hdr_end].try_into().unwrap()) as usize;
            let payload_end = hdr_end
                .checked_add(chunk_size)
                .ok_or_else(|| AppError::InvalidAudio("RIFF subchunk size overflow".into()))?;
            if payload_end > raw.len() {
                return Err(AppError::InvalidAudio(
                    "Truncated RIFF subchunk body".into(),
                ));
            }
            let next_offset = payload_end
                .checked_add(chunk_size & 1)
                .ok_or_else(|| AppError::InvalidAudio("RIFF pad byte overflow".into()))?;
            if next_offset > raw.len() {
                return Err(AppError::InvalidAudio(
                    "Missing RIFF word-alignment pad byte".into(),
                ));
            }

            if chunk_id == b"fmt " {
                if saw_fmt {
                    return Err(AppError::InvalidAudio("Duplicate WAV fmt chunk".into()));
                }
                if chunk_size != 16 && chunk_size != 18 {
                    return Err(AppError::InvalidAudio(
                        "Unsupported WAV fmt chunk size".into(),
                    ));
                }
                let fmt = &raw[hdr_end..payload_end];
                let audio_format = u16::from_le_bytes(fmt[0..2].try_into().unwrap());
                let channels = u16::from_le_bytes(fmt[2..4].try_into().unwrap());
                let sample_rate = u32::from_le_bytes(fmt[4..8].try_into().unwrap());
                let byte_rate = u32::from_le_bytes(fmt[8..12].try_into().unwrap());
                let block_align = u16::from_le_bytes(fmt[12..14].try_into().unwrap());
                let bits_per_sample = u16::from_le_bytes(fmt[14..16].try_into().unwrap());
                if chunk_size == 18 {
                    let cb_size = u16::from_le_bytes(fmt[16..18].try_into().unwrap());
                    if cb_size != 0 {
                        return Err(AppError::InvalidAudio(
                            "Unexpected PCM extension bytes".into(),
                        ));
                    }
                }
                if audio_format != 1
                    || channels != WAV_CHANNELS
                    || sample_rate != WAV_SAMPLE_RATE_HZ
                    || byte_rate != WAV_BYTE_RATE
                    || block_align != WAV_BLOCK_ALIGN
                    || bits_per_sample != WAV_BITS_PER_SAMPLE
                {
                    return Err(AppError::InvalidAudio(
                        "WAV must be 16 kHz mono 16-bit PCM".into(),
                    ));
                }
                saw_fmt = true;
            } else if chunk_id == b"data" {
                if pcm_range.is_some() {
                    return Err(AppError::InvalidAudio("Duplicate WAV data chunk".into()));
                }
                if (chunk_size & 1) != 0 {
                    return Err(AppError::InvalidAudio(
                        "PCM data length must be even".into(),
                    ));
                }
                pcm_range = Some((hdr_end, payload_end));
            }
            // All other chunks (LIST, INFO, JUNK, id3, unknown) are dropped.
            offset = next_offset;
        }

        if !saw_fmt {
            return Err(AppError::InvalidAudio("Missing WAV fmt chunk".into()));
        }
        let (pcm_start, pcm_end) =
            pcm_range.ok_or_else(|| AppError::InvalidAudio("Missing WAV data chunk".into()))?;
        let pcm = &raw[pcm_start..pcm_end];
        if pcm.len() < MIN_PCM_BYTES || pcm.len() > MAX_PCM_BYTES {
            return Err(AppError::InvalidAudio(
                "Audio duration must be between 0.15s and 120s".into(),
            ));
        }
        if starts_with_non_audio_magic(pcm) {
            return Err(AppError::InvalidAudio(
                "Disguised non-audio payload rejected".into(),
            ));
        }

        let trimmed = trim_silence_pcm16(pcm);
        let Some((trim_start_byte, trim_end_byte)) = trimmed else {
            return Ok(WavValidationOutcome::SilenceOnly);
        };
        let speech_pcm = &pcm[trim_start_byte..trim_end_byte];
        if speech_pcm.len() < MIN_PCM_BYTES {
            return Ok(WavValidationOutcome::SilenceOnly);
        }

        let canonical = build_canonical_wav(speech_pcm);
        // `raw` drops and zeroizes here.
        Ok(WavValidationOutcome::Speech(SanitizedWavAudio {
            canonical_wav: canonical,
        }))
    }
}

fn starts_with_non_audio_magic(bytes: &[u8]) -> bool {
    const SIGNATURES: &[&[u8]] = &[
        b"\xFF\xD8\xFF",      // JPEG
        b"\x89PNG\r\n\x1A\n", // PNG
        b"GIF87a",            // GIF
        b"GIF89a",            // GIF
        b"%PDF-",             // PDF
        b"PK\x03\x04",        // ZIP
        b"RIFF",              // nested RIFF/WebP/WAV
    ];
    SIGNATURES.iter().any(|sig| bytes.starts_with(sig))
}

/// Evaluates 20ms PCM16 windows using RMS + peak thresholds to reject silence-only clips
/// (preventing Whisper hallucinations) and trim dead air while preserving ~240ms padding.
fn trim_silence_pcm16(pcm: &[u8]) -> Option<(usize, usize)> {
    let total_samples = pcm.len() / 2;
    let window_count = total_samples.div_ceil(VAD_WINDOW_SAMPLES);
    if window_count == 0 {
        return None;
    }

    let mut first_active: Option<usize> = None;
    let mut last_active: usize = 0;
    let mut active_windows: usize = 0;

    for win_idx in 0..window_count {
        let s_start = win_idx * VAD_WINDOW_SAMPLES;
        let s_end = (s_start + VAD_WINDOW_SAMPLES).min(total_samples);
        let count = s_end - s_start;
        if count == 0 {
            continue;
        }
        let mut sum_sq: f64 = 0.0;
        let mut peak: i32 = 0;
        for s in s_start..s_end {
            let b = s * 2;
            let sample = i16::from_le_bytes([pcm[b], pcm[b + 1]]) as i32;
            let abs = sample.unsigned_abs() as i32;
            if abs > peak {
                peak = abs;
            }
            let f = sample as f64;
            sum_sq += f * f;
        }
        let rms = (sum_sq / (count as f64)).sqrt();
        if rms >= VAD_RMS_THRESHOLD || peak >= VAD_PEAK_THRESHOLD {
            if first_active.is_none() {
                first_active = Some(win_idx);
            }
            last_active = win_idx;
            active_windows += 1;
        }
    }

    if active_windows < VAD_MIN_ACTIVE_WINDOWS {
        return None;
    }
    let first = first_active?;
    let pad_start_win = first.saturating_sub(VAD_EDGE_PADDING_WINDOWS);
    let pad_end_win = (last_active + 1 + VAD_EDGE_PADDING_WINDOWS).min(window_count);

    let start_sample = pad_start_win * VAD_WINDOW_SAMPLES;
    let end_sample = (pad_end_win * VAD_WINDOW_SAMPLES).min(total_samples);
    Some((start_sample * 2, end_sample * 2))
}

fn build_canonical_wav(pcm: &[u8]) -> Zeroizing<Vec<u8>> {
    let data_len = pcm.len() as u32;
    let riff_len = 36u32 + data_len;
    let mut out = Zeroizing::new(Vec::with_capacity(44 + pcm.len()));
    out.extend_from_slice(b"RIFF");
    out.extend_from_slice(&riff_len.to_le_bytes());
    out.extend_from_slice(b"WAVE");
    out.extend_from_slice(b"fmt ");
    out.extend_from_slice(&16u32.to_le_bytes());
    out.extend_from_slice(&1u16.to_le_bytes()); // PCM
    out.extend_from_slice(&WAV_CHANNELS.to_le_bytes());
    out.extend_from_slice(&WAV_SAMPLE_RATE_HZ.to_le_bytes());
    out.extend_from_slice(&WAV_BYTE_RATE.to_le_bytes());
    out.extend_from_slice(&WAV_BLOCK_ALIGN.to_le_bytes());
    out.extend_from_slice(&WAV_BITS_PER_SAMPLE.to_le_bytes());
    out.extend_from_slice(b"data");
    out.extend_from_slice(&data_len.to_le_bytes());
    out.extend_from_slice(pcm);
    out
}

/// Strips NUL, unsafe control chars, zero-width chars, and Unicode BiDi override/isolate
/// (Trojan Source) characters before writing transcribed text to the Windows clipboard.
pub fn sanitize_transcript(raw: &str) -> Result<String, AppError> {
    let normalized = raw.replace("\r\n", "\n").replace('\r', "\n");
    let mut cleaned = String::with_capacity(normalized.len().min(MAX_TRANSCRIPT_CHARS * 4));
    let mut char_count = 0usize;

    for ch in normalized.chars() {
        if ch == '\0' {
            continue;
        }
        let is_allowed_ws = ch == '\n' || ch == '\t';
        if ch.is_control() && !is_allowed_ws {
            continue;
        }
        if matches!(
            ch,
            '\u{200B}'..='\u{200F}'
                | '\u{202A}'..='\u{202E}'
                | '\u{2066}'..='\u{2069}'
                | '\u{FEFF}'
        ) {
            continue;
        }
        if char_count >= MAX_TRANSCRIPT_CHARS {
            break;
        }
        cleaned.push(ch);
        char_count += 1;
    }

    let trimmed = cleaned.trim().to_string();
    if trimmed.is_empty() {
        return Err(AppError::InvalidAudio(
            "Transcription returned empty text".into(),
        ));
    }
    Ok(trimmed)
}

#[cfg(test)]
pub fn build_test_wav(
    pcm: &[u8],
    sample_rate: u32,
    channels: u16,
    extra_chunk: Option<(&[u8; 4], &[u8])>,
) -> Vec<u8> {
    let block_align = channels * 2;
    let byte_rate = sample_rate * (block_align as u32);
    let mut body = Vec::new();
    body.extend_from_slice(b"WAVE");
    body.extend_from_slice(b"fmt ");
    body.extend_from_slice(&16u32.to_le_bytes());
    body.extend_from_slice(&1u16.to_le_bytes());
    body.extend_from_slice(&channels.to_le_bytes());
    body.extend_from_slice(&sample_rate.to_le_bytes());
    body.extend_from_slice(&byte_rate.to_le_bytes());
    body.extend_from_slice(&block_align.to_le_bytes());
    body.extend_from_slice(&16u16.to_le_bytes());

    if let Some((id, payload)) = extra_chunk {
        body.extend_from_slice(id);
        body.extend_from_slice(&(payload.len() as u32).to_le_bytes());
        body.extend_from_slice(payload);
        if (payload.len() & 1) == 1 {
            body.push(0);
        }
    }

    body.extend_from_slice(b"data");
    body.extend_from_slice(&(pcm.len() as u32).to_le_bytes());
    body.extend_from_slice(pcm);

    let mut out = Vec::with_capacity(8 + body.len());
    out.extend_from_slice(b"RIFF");
    out.extend_from_slice(&(body.len() as u32).to_le_bytes());
    out.extend_from_slice(&body);
    out
}

#[cfg(test)]
pub fn build_test_speech_pcm(duration_ms: usize, amplitude: i16) -> Vec<u8> {
    let samples = (WAV_SAMPLE_RATE_HZ as usize) * duration_ms / 1000;
    let mut pcm = Vec::with_capacity(samples * 2);
    for i in 0..samples {
        // Simple alternating square-like wave so RMS stays well above threshold.
        let s = if (i / 16) % 2 == 0 {
            amplitude
        } else {
            -amplitude
        };
        pcm.extend_from_slice(&s.to_le_bytes());
    }
    pcm
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn policy_gate_enforces_all_modes_fail_closed() {
        assert!(matches!(
            AudioPolicyGate::evaluate(OperatingMode::Disabled, true, true, false),
            AudioPolicyDecision::RejectAudioOnly
        ));
        assert!(matches!(
            AudioPolicyGate::evaluate(OperatingMode::Disabled, true, true, true),
            AudioPolicyDecision::IgnoreAudio
        ));
        assert!(matches!(
            AudioPolicyGate::evaluate(OperatingMode::CopyOnly, false, true, false),
            AudioPolicyDecision::RejectAudioOnly
        ));
        assert!(matches!(
            AudioPolicyGate::evaluate(OperatingMode::CopyOnly, false, true, true),
            AudioPolicyDecision::IgnoreAudio
        ));
        assert!(matches!(
            AudioPolicyGate::evaluate(OperatingMode::CopyOnly, true, false, true),
            AudioPolicyDecision::IgnoreAudio
        ));
        assert!(matches!(
            AudioPolicyGate::evaluate(OperatingMode::CopyOnly, true, false, false),
            AudioPolicyDecision::Transcribe(_)
        ));
        assert!(matches!(
            AudioPolicyGate::evaluate(OperatingMode::CopyAndAutoPaste, true, true, true),
            AudioPolicyDecision::Transcribe(_)
        ));
    }

    #[test]
    fn sanitizes_wav_strips_odd_metadata_chunk_and_trims_silence() {
        let mut pcm = vec![0u8; (WAV_BYTE_RATE as usize) * 2]; // 2s leading silence
        pcm.extend_from_slice(&build_test_speech_pcm(500, 2000)); // 0.5s speech
        pcm.extend_from_slice(&vec![0u8; (WAV_BYTE_RATE as usize) * 2]); // 2s trailing silence

        // Odd-length INFO/LIST chunk tests RIFF word-alignment padding byte handling.
        let wav = build_test_wav(&pcm, 16_000, 1, Some((b"LIST", b"secret-meta-odd")));
        assert!(wav.windows(15).any(|w| w == b"secret-meta-odd"));

        match SanitizedWavAudio::from_raw_wav(Zeroizing::new(wav)).unwrap() {
            WavValidationOutcome::Speech(clean) => {
                let bytes = clean.as_bytes();
                assert_eq!(&bytes[0..4], b"RIFF");
                assert_eq!(&bytes[8..12], b"WAVE");
                assert_eq!(&bytes[12..16], b"fmt ");
                assert_eq!(&bytes[36..40], b"data");
                assert!(!bytes.windows(15).any(|w| w == b"secret-meta-odd"));
                // Trimmed clip should be ~0.5s speech + ~0.48s padding (~31 KB), far smaller than 4.5s (~144 KB).
                assert!(
                    bytes.len() < 60_000,
                    "expected trimmed wav, got {} bytes",
                    bytes.len()
                );
                assert!(bytes.len() > 20_000);
            }
            WavValidationOutcome::SilenceOnly => panic!("expected speech"),
        }
    }

    #[test]
    fn detects_silence_only_and_rejects_bad_formats_and_magic() {
        let silence = vec![0u8; WAV_BYTE_RATE as usize];
        let silence_wav = build_test_wav(&silence, 16_000, 1, None);
        assert!(matches!(
            SanitizedWavAudio::from_raw_wav(Zeroizing::new(silence_wav)).unwrap(),
            WavValidationOutcome::SilenceOnly
        ));

        let stereo = build_test_wav(&build_test_speech_pcm(400, 2000), 16_000, 2, None);
        assert!(SanitizedWavAudio::from_raw_wav(Zeroizing::new(stereo)).is_err());

        let rate_44k = build_test_wav(&build_test_speech_pcm(400, 2000), 44_100, 1, None);
        assert!(SanitizedWavAudio::from_raw_wav(Zeroizing::new(rate_44k)).is_err());

        let mut jpeg_disguised = vec![0u8; 6_000];
        jpeg_disguised[0..3].copy_from_slice(b"\xFF\xD8\xFF");
        let disguised_wav = build_test_wav(&jpeg_disguised, 16_000, 1, None);
        assert!(SanitizedWavAudio::from_raw_wav(Zeroizing::new(disguised_wav)).is_err());

        let mut trailing = build_test_wav(&build_test_speech_pcm(400, 2000), 16_000, 1, None);
        trailing.extend_from_slice(b"EXTRA");
        assert!(SanitizedWavAudio::from_raw_wav(Zeroizing::new(trailing)).is_err());
    }

    #[test]
    fn parses_bundle_envelope_strictly_and_drops_audio_when_disabled() {
        let img = b"\xFF\xD8\xFF\xE0IMG";
        let wav = b"RIFFDATA";
        let mut bundle = Vec::new();
        bundle.push(BUNDLE_ENVELOPE_VERSION);
        bundle.push(FLAG_JPEG);
        bundle.extend_from_slice(&(img.len() as u32).to_be_bytes());
        bundle.extend_from_slice(img);
        bundle.extend_from_slice(&(wav.len() as u32).to_be_bytes());
        bundle.extend_from_slice(wav);

        let parsed_keep =
            parse_media_envelope(FLAG_BUNDLE_MEDIA, Zeroizing::new(bundle.clone()), true).unwrap();
        assert_eq!(parsed_keep.image.as_ref().unwrap().bytes.as_slice(), img);
        assert_eq!(parsed_keep.wav_bytes.as_ref().unwrap().as_slice(), wav);

        let parsed_drop =
            parse_media_envelope(FLAG_BUNDLE_MEDIA, Zeroizing::new(bundle.clone()), false).unwrap();
        assert_eq!(parsed_drop.image.as_ref().unwrap().bytes.as_slice(), img);
        assert!(parsed_drop.wav_bytes.is_none());

        let mut with_trailing = bundle.clone();
        with_trailing.push(0x00);
        assert!(
            parse_media_envelope(FLAG_BUNDLE_MEDIA, Zeroizing::new(with_trailing), true).is_err()
        );
    }

    #[test]
    fn sanitizes_transcript_strips_nul_control_zw_and_bidi() {
        let raw = "  Hello\0\u{202E}world\u{200B}\r\nline\t2\x07!  ";
        let clean = sanitize_transcript(raw).unwrap();
        assert_eq!(clean, "Helloworld\nline\t2!");
        assert!(sanitize_transcript("\0\u{200B}  \n ").is_err());
    }
}
