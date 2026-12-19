use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};

use aes_gcm::aead::{Aead, KeyInit, Payload};
use aes_gcm::{Aes256Gcm, Nonce};
use anyhow::{anyhow, Context, Result};
use base64::engine::general_purpose::URL_SAFE_NO_PAD;
use base64::Engine;
use hkdf::Hkdf;
use ml_kem::kem::Decapsulate;
use ml_kem::{Ciphertext, EncodedSizeUser, KemCore, MlKem768};
use rand::rngs::OsRng;
use rand::RngCore;
use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};
use subtle::ConstantTimeEq;
use x25519_dalek::{PublicKey, StaticSecret};
use zeroize::Zeroizing;

use crate::error::AppError;
use crate::state::EphemeralPairing;

pub const PROTOCOL_VERSION: u8 = 0x01;
pub const LCLP_MAGIC: [u8; 4] = *b"LCLP";
pub const LCLP_HEADER_LEN: usize = 46;
pub const GCM_TAG_LEN: usize = 16;

pub const FLAG_JPEG: u8 = 0x01;
pub const FLAG_WEBP: u8 = 0x02;
pub const FLAG_PING: u8 = 0x04;
pub const FLAG_AUDIO_WAV: u8 = 0x08;
pub const FLAG_BUNDLE_MEDIA: u8 = 0x10;

pub const SID_LEN: usize = 16;
pub const X25519_KEY_LEN: usize = 32;
pub const MLKEM768_EK_LEN: usize = 1184;
pub const MLKEM768_CT_LEN: usize = 1088;
pub const SHARED_SECRET_LEN: usize = 32;
pub const NONCE_LEN: usize = 12;

pub const PAIRING_TTL_SECS: u64 = 120;
const HKDF_INFO_C2S: &[u8] = b"lanclip-v1-c2s";
const HKDF_INFO_S2C: &[u8] = b"lanclip-v1-s2c";
const CLIENT_PROOF_PLAINTEXT: &[u8] = b"HANDSHAKE_OK";
const SERVER_PROOF_PLAINTEXT: &[u8] = b"HANDSHAKE_ACK";

#[derive(Debug, Serialize, Deserialize)]
pub struct QrPairingPayload {
    pub v: u8,
    pub host: String,
    pub ip: String,
    pub port: u16,
    pub sid: String,
    pub x25519: String,
    pub kem: String,
    pub exp: u64,
}

#[derive(Debug, Deserialize)]
pub struct HandshakeRequest {
    pub sid: String,
    pub pk_x25519_c: String,
    pub ct_kem: String,
    pub client_name: String,
    pub client_nonce: String,
    pub client_proof: String,
}

#[derive(Debug, Serialize, Deserialize)]
pub struct HandshakeResponse {
    pub server_nonce: String,
    pub server_proof: String,
    #[serde(default)]
    pub max_image_kb: Option<u32>,
    #[serde(default)]
    pub audio_enabled: bool,
    #[serde(default)]
    pub audio_write_enabled: bool,
}

#[derive(Debug, Clone)]
pub struct LclpHeader {
    pub flags: u8,
    pub sid: [u8; SID_LEN],
    pub seq_num: u64,
    pub nonce: [u8; NONCE_LEN],
    pub ciphertext_len: u32,
}

pub fn generate_ephemeral_pairing(host_ip: String, port: u16) -> Result<EphemeralPairing> {
    let mut sid = [0u8; SID_LEN];
    OsRng.fill_bytes(&mut sid);

    let sk_x25519_s = StaticSecret::random_from_rng(OsRng);
    let pk_x25519_s = PublicKey::from(&sk_x25519_s).to_bytes();

    let (dk_kem_s, ek_kem_s) = MlKem768::generate(&mut OsRng);
    let ek_bytes = ek_kem_s.as_bytes().to_vec();
    if ek_bytes.len() != MLKEM768_EK_LEN {
        return Err(anyhow!("Unexpected ML-KEM-768 EK size: {}", ek_bytes.len()));
    }

    let now_unix = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .unwrap_or_default()
        .as_secs();

    Ok(EphemeralPairing {
        sid,
        host_ip,
        port,
        pk_x25519_s,
        sk_x25519_s,
        ek_kem_s: ek_bytes,
        dk_kem_s: Box::new(dk_kem_s),
        expires_at: Instant::now() + Duration::from_secs(PAIRING_TTL_SECS),
        expires_unix: now_unix + PAIRING_TTL_SECS,
    })
}

pub fn build_qr_payload(host_name: &str, pairing: &EphemeralPairing) -> Result<String> {
    // Keep hostname concise so the QR payload stays safely within ECC Level L Version 32–33.
    let truncated_host: String = host_name.chars().take(32).collect();
    let payload = QrPairingPayload {
        v: PROTOCOL_VERSION,
        host: truncated_host,
        ip: pairing.host_ip.clone(),
        port: pairing.port,
        sid: URL_SAFE_NO_PAD.encode(pairing.sid),
        x25519: URL_SAFE_NO_PAD.encode(pairing.pk_x25519_s),
        kem: URL_SAFE_NO_PAD.encode(&pairing.ek_kem_s),
        exp: pairing.expires_unix,
    };
    serde_json::to_string(&payload).context("Failed to serialize pairing QR JSON")
}

#[allow(clippy::too_many_arguments)]
pub fn compute_transcript_hash(
    version: u8,
    sid: &[u8; SID_LEN],
    ip: &str,
    port: u16,
    pk_x25519_s: &[u8; X25519_KEY_LEN],
    ek_kem_s: &[u8],
    pk_x25519_c: &[u8; X25519_KEY_LEN],
    ct_kem: &[u8],
) -> [u8; 32] {
    let mut hasher = Sha256::new();
    hasher.update([version]);
    hasher.update(sid);
    hasher.update(ip.as_bytes());
    hasher.update(port.to_be_bytes());
    hasher.update(pk_x25519_s);
    hasher.update(ek_kem_s);
    hasher.update(pk_x25519_c);
    hasher.update(ct_kem);
    hasher.finalize().into()
}

pub fn derive_session_keys(
    sid: &[u8; SID_LEN],
    transcript_hash: &[u8; 32],
    ss_kem: &[u8; SHARED_SECRET_LEN],
    ss_x25519: &[u8; SHARED_SECRET_LEN],
) -> Result<(Zeroizing<[u8; 32]>, Zeroizing<[u8; 32]>)> {
    let mut salt = Zeroizing::new([0u8; SID_LEN + 32]);
    salt[..SID_LEN].copy_from_slice(sid);
    salt[SID_LEN..].copy_from_slice(transcript_hash);

    let mut ikm = Zeroizing::new([0u8; SHARED_SECRET_LEN * 2]);
    ikm[..SHARED_SECRET_LEN].copy_from_slice(ss_kem);
    ikm[SHARED_SECRET_LEN..].copy_from_slice(ss_x25519);

    let hk = Hkdf::<Sha256>::new(Some(&*salt), &*ikm);
    let mut k_c2s = Zeroizing::new([0u8; 32]);
    let mut k_s2c = Zeroizing::new([0u8; 32]);
    hk.expand(HKDF_INFO_C2S, &mut *k_c2s)
        .map_err(|_| anyhow!("HKDF expand failed for k_c2s"))?;
    hk.expand(HKDF_INFO_S2C, &mut *k_s2c)
        .map_err(|_| anyhow!("HKDF expand failed for k_s2c"))?;

    Ok((k_c2s, k_s2c))
}

pub fn complete_server_handshake(
    pairing: &EphemeralPairing,
    req: &HandshakeRequest,
) -> Result<(Zeroizing<[u8; 32]>, Zeroizing<[u8; 32]>, String, HandshakeResponse), AppError> {
    let req_sid = decode_exact::<SID_LEN>(&req.sid, "sid")?;
    if !bool::from(req_sid.ct_eq(&pairing.sid)) {
        return Err(AppError::Unauthorized);
    }

    let pk_c_bytes = decode_exact::<X25519_KEY_LEN>(&req.pk_x25519_c, "pk_x25519_c")?;
    let ct_kem_bytes = URL_SAFE_NO_PAD
        .decode(&req.ct_kem)
        .map_err(|_| AppError::BadRequest("Invalid base64url ct_kem".into()))?;
    if ct_kem_bytes.len() != MLKEM768_CT_LEN {
        return Err(AppError::BadRequest("Invalid ML-KEM-768 ciphertext length".into()));
    }

    let client_nonce = decode_exact::<NONCE_LEN>(&req.client_nonce, "client_nonce")?;
    let client_proof = URL_SAFE_NO_PAD
        .decode(&req.client_proof)
        .map_err(|_| AppError::BadRequest("Invalid base64url client_proof".into()))?;
    if client_proof.len() != CLIENT_PROOF_PLAINTEXT.len() + GCM_TAG_LEN {
        return Err(AppError::BadRequest("Invalid client_proof length".into()));
    }

    let sanitized_name: String = req
        .client_name
        .chars()
        .filter(|c| !c.is_control())
        .take(48)
        .collect();
    if sanitized_name.trim().is_empty() {
        return Err(AppError::BadRequest("client_name must not be empty".into()));
    }

    let ct = Ciphertext::<MlKem768>::try_from(ct_kem_bytes.as_slice())
        .map_err(|_| AppError::BadRequest("Malformed ML-KEM-768 ciphertext".into()))?;
    let ss_kem_shared = pairing
        .dk_kem_s
        .decapsulate(&ct)
        .map_err(|_| AppError::Internal("ML-KEM decapsulation error".into()))?;
    let ss_kem = Zeroizing::new(ss_kem_shared.into());

    let pk_c = PublicKey::from(pk_c_bytes);
    let ss_x25519_shared = pairing.sk_x25519_s.diffie_hellman(&pk_c);
    let ss_x25519 = Zeroizing::new(ss_x25519_shared.to_bytes());

    let transcript_hash = compute_transcript_hash(
        PROTOCOL_VERSION,
        &pairing.sid,
        &pairing.host_ip,
        pairing.port,
        &pairing.pk_x25519_s,
        &pairing.ek_kem_s,
        &pk_c_bytes,
        &ct_kem_bytes,
    );

    let (k_c2s, k_s2c) = derive_session_keys(&pairing.sid, &transcript_hash, &ss_kem, &ss_x25519)
        .map_err(|e| AppError::Internal(e.to_string()))?;

    let c2s_cipher = Aes256Gcm::new_from_slice(&*k_c2s)
        .map_err(|_| AppError::Internal("Invalid AES-GCM key".into()))?;
    let decrypted_proof = c2s_cipher
        .decrypt(
            Nonce::from_slice(&client_nonce),
            Payload {
                msg: &client_proof,
                aad: &transcript_hash,
            },
        )
        .map_err(|_| AppError::BadRequest("Invalid client handshake proof".into()))?;

    if !bool::from(decrypted_proof.as_slice().ct_eq(CLIENT_PROOF_PLAINTEXT)) {
        return Err(AppError::BadRequest("Unexpected client handshake proof content".into()));
    }

    let mut server_nonce = [0u8; NONCE_LEN];
    OsRng.fill_bytes(&mut server_nonce);

    let s2c_cipher = Aes256Gcm::new_from_slice(&*k_s2c)
        .map_err(|_| AppError::Internal("Invalid AES-GCM key".into()))?;
    let server_proof = s2c_cipher
        .encrypt(
            Nonce::from_slice(&server_nonce),
            Payload {
                msg: SERVER_PROOF_PLAINTEXT,
                aad: &transcript_hash,
            },
        )
        .map_err(|_| AppError::Internal("Failed to encrypt server handshake proof".into()))?;

    let resp = HandshakeResponse {
        server_nonce: URL_SAFE_NO_PAD.encode(server_nonce),
        server_proof: URL_SAFE_NO_PAD.encode(server_proof),
        max_image_kb: None,
        audio_enabled: false,
        audio_write_enabled: false,
    };

    Ok((k_c2s, k_s2c, sanitized_name, resp))
}

pub fn parse_lclp_header(body: &[u8], allowed_flags_mask: u8) -> Result<LclpHeader, AppError> {
    if body.len() < LCLP_HEADER_LEN {
        return Err(AppError::BadRequest("LCLP frame shorter than 46-byte header".into()));
    }
    if body[0..4] != LCLP_MAGIC {
        return Err(AppError::BadRequest("Invalid LCLP magic".into()));
    }
    if body[4] != PROTOCOL_VERSION {
        return Err(AppError::BadRequest("Unsupported LCLP version".into()));
    }

    let flags = body[5];
    if flags == 0 || (flags & !allowed_flags_mask) != 0 || flags.count_ones() != 1 {
        return Err(AppError::BadRequest("Invalid LCLP flags for endpoint".into()));
    }

    let mut sid = [0u8; SID_LEN];
    sid.copy_from_slice(&body[6..22]);

    let seq_num = u64::from_be_bytes(body[22..30].try_into().unwrap());
    if seq_num == 0 {
        return Err(AppError::BadRequest("SeqNum must start at 1".into()));
    }

    let mut nonce = [0u8; NONCE_LEN];
    nonce.copy_from_slice(&body[30..42]);
    // Verify the trailing 8 bytes of the 12-byte nonce match SeqNum.
    if nonce[4..12] != body[22..30] {
        return Err(AppError::BadRequest("Nonce suffix mismatch with SeqNum".into()));
    }

    let ciphertext_len = u32::from_be_bytes(body[42..46].try_into().unwrap());
    if (ciphertext_len as usize) < GCM_TAG_LEN {
        return Err(AppError::BadRequest("CiphertextLen smaller than GCM tag".into()));
    }
    if flags == FLAG_PING && ciphertext_len as usize != GCM_TAG_LEN {
        return Err(AppError::BadRequest("PING frame must contain zero plaintext bytes".into()));
    }
    if body.len() != LCLP_HEADER_LEN + ciphertext_len as usize {
        return Err(AppError::BadRequest("Frame length mismatch with CiphertextLen".into()));
    }

    Ok(LclpHeader {
        flags,
        sid,
        seq_num,
        nonce,
        ciphertext_len,
    })
}

pub fn decrypt_lclp_payload(
    header: &LclpHeader,
    body: &[u8],
    k_c2s: &[u8; 32],
) -> Result<Zeroizing<Vec<u8>>, AppError> {
    let cipher = Aes256Gcm::new_from_slice(k_c2s)
        .map_err(|_| AppError::Internal("Invalid AES-GCM session key".into()))?;
    let aad = &body[0..LCLP_HEADER_LEN];
    let ct = &body[LCLP_HEADER_LEN..LCLP_HEADER_LEN + header.ciphertext_len as usize];

    let plaintext = cipher
        .decrypt(Nonce::from_slice(&header.nonce), Payload { msg: ct, aad })
        .map_err(|_| AppError::BadRequest("AEAD tag verification failed".into()))?;

    Ok(Zeroizing::new(plaintext))
}

#[cfg(test)]
pub fn build_lclp_frame_for_test(
    flags: u8,
    sid: &[u8; SID_LEN],
    seq_num: u64,
    nonce_prefix: [u8; 4],
    k_c2s: &[u8; 32],
    plaintext: &[u8],
) -> Vec<u8> {
    let mut nonce = [0u8; NONCE_LEN];
    nonce[0..4].copy_from_slice(&nonce_prefix);
    nonce[4..12].copy_from_slice(&seq_num.to_be_bytes());

    let ct_len = (plaintext.len() + GCM_TAG_LEN) as u32;
    let mut frame = Vec::with_capacity(LCLP_HEADER_LEN + ct_len as usize);
    frame.extend_from_slice(&LCLP_MAGIC);
    frame.push(PROTOCOL_VERSION);
    frame.push(flags);
    frame.extend_from_slice(sid);
    frame.extend_from_slice(&seq_num.to_be_bytes());
    frame.extend_from_slice(&nonce);
    frame.extend_from_slice(&ct_len.to_be_bytes());

    let cipher = Aes256Gcm::new_from_slice(k_c2s).unwrap();
    let ct = cipher
        .encrypt(
            Nonce::from_slice(&nonce),
            Payload {
                msg: plaintext,
                aad: &frame[0..LCLP_HEADER_LEN],
            },
        )
        .unwrap();
    frame.extend_from_slice(&ct);
    frame
}

fn decode_exact<const N: usize>(b64: &str, name: &str) -> Result<[u8; N], AppError> {
    let bytes = URL_SAFE_NO_PAD
        .decode(b64)
        .map_err(|_| AppError::BadRequest(format!("Invalid base64url {name}")))?;
    bytes
        .try_into()
        .map_err(|_| AppError::BadRequest(format!("Invalid byte length for {name}")))
}

#[cfg(test)]
mod tests {
    use super::*;
    use ml_kem::kem::Encapsulate;
    use ml_kem::Encoded;

    #[test]
    fn ml_kem_and_x25519_handshake_roundtrip() {
        let pairing = generate_ephemeral_pairing("192.168.1.42".into(), 54821).unwrap();
        assert_eq!(pairing.ek_kem_s.len(), MLKEM768_EK_LEN);

        // Client side simulation
        let ek_arr: Encoded<ml_kem::kem::EncapsulationKey<ml_kem::MlKem768Params>> =
            pairing.ek_kem_s.as_slice().try_into().unwrap();
        let ek_c = ml_kem::kem::EncapsulationKey::<ml_kem::MlKem768Params>::from_bytes(&ek_arr);
        let (ct_kem, ss_kem_c) = ek_c.encapsulate(&mut OsRng).unwrap();
        let ct_bytes: &[u8] = ct_kem.as_ref();
        assert_eq!(ct_bytes.len(), MLKEM768_CT_LEN);

        let sk_c = StaticSecret::random_from_rng(OsRng);
        let pk_c = PublicKey::from(&sk_c).to_bytes();
        let ss_x_c = sk_c
            .diffie_hellman(&PublicKey::from(pairing.pk_x25519_s))
            .to_bytes();

        let th = compute_transcript_hash(
            PROTOCOL_VERSION,
            &pairing.sid,
            &pairing.host_ip,
            pairing.port,
            &pairing.pk_x25519_s,
            &pairing.ek_kem_s,
            &pk_c,
            ct_bytes,
        );
        let ss_kem_c_arr: [u8; 32] = ss_kem_c.into();
        let (k_c2s_c, k_s2c_c) = derive_session_keys(&pairing.sid, &th, &ss_kem_c_arr, &ss_x_c).unwrap();

        let client_nonce = [7u8; NONCE_LEN];
        let c2s_cipher = Aes256Gcm::new_from_slice(&*k_c2s_c).unwrap();
        let client_proof = c2s_cipher
            .encrypt(
                Nonce::from_slice(&client_nonce),
                Payload {
                    msg: CLIENT_PROOF_PLAINTEXT,
                    aad: &th,
                },
            )
            .unwrap();

        let req = HandshakeRequest {
            sid: URL_SAFE_NO_PAD.encode(pairing.sid),
            pk_x25519_c: URL_SAFE_NO_PAD.encode(pk_c),
            ct_kem: URL_SAFE_NO_PAD.encode(ct_bytes),
            client_name: "Pixel 9".into(),
            client_nonce: URL_SAFE_NO_PAD.encode(client_nonce),
            client_proof: URL_SAFE_NO_PAD.encode(client_proof),
        };

        let (k_c2s_s, k_s2c_s, name, resp) = complete_server_handshake(&pairing, &req).unwrap();
        assert_eq!(name, "Pixel 9");
        assert_eq!(&*k_c2s_c, &*k_c2s_s);
        assert_eq!(&*k_s2c_c, &*k_s2c_s);

        let srv_nonce = URL_SAFE_NO_PAD.decode(&resp.server_nonce).unwrap();
        let srv_proof = URL_SAFE_NO_PAD.decode(&resp.server_proof).unwrap();
        let s2c_cipher = Aes256Gcm::new_from_slice(&*k_s2c_c).unwrap();
        let ack = s2c_cipher
            .decrypt(
                Nonce::from_slice(&srv_nonce),
                Payload {
                    msg: &srv_proof,
                    aad: &th,
                },
            )
            .unwrap();
        assert_eq!(ack, SERVER_PROOF_PLAINTEXT);
    }

    #[test]
    fn deterministic_cross_platform_vector() {
        let sid = [0x11u8; SID_LEN];
        let ip = "192.168.1.42";
        let port = 54821u16;
        let pk_s = [0x22u8; X25519_KEY_LEN];
        let ek_kem = vec![0x33u8; MLKEM768_EK_LEN];
        let pk_c = [0x44u8; X25519_KEY_LEN];
        let ct_kem = vec![0x55u8; MLKEM768_CT_LEN];
        let ss_kem = [0x66u8; SHARED_SECRET_LEN];
        let ss_x = [0x77u8; SHARED_SECRET_LEN];

        let th = compute_transcript_hash(
            PROTOCOL_VERSION,
            &sid,
            ip,
            port,
            &pk_s,
            &ek_kem,
            &pk_c,
            &ct_kem,
        );
        let (k_c2s, k_s2c) = derive_session_keys(&sid, &th, &ss_kem, &ss_x).unwrap();

        // Check determinism and distinct directional keys
        assert_ne!(&*k_c2s, &*k_s2c);
        let th_again = compute_transcript_hash(
            PROTOCOL_VERSION,
            &sid,
            ip,
            port,
            &pk_s,
            &ek_kem,
            &pk_c,
            &ct_kem,
        );
        assert_eq!(th, th_again);

        let frame = build_lclp_frame_for_test(FLAG_JPEG, &sid, 1, [0xAA, 0xBB, 0xCC, 0xDD], &k_c2s, b"IMG");
        let to_hex = |b: &[u8]| b.iter().map(|x| format!("{x:02x}")).collect::<String>();
        assert_eq!(
            to_hex(&th),
            "81c37c4ccf16fc64b0c29be3f77ae318218d88d1fbc84ea2e83e8e1597869dd2"
        );
        assert_eq!(
            to_hex(&*k_c2s),
            "e274d702c689ba01e005d75aa992a927cd58260596da357867f540c2c0002436"
        );
        assert_eq!(
            to_hex(&*k_s2c),
            "95782f7f9a9fc31deae63eef385257ecd85543083ea1f16cc0f2f30b247de328"
        );
        assert_eq!(
            to_hex(&frame),
            "4c434c500101111111111111111111111111111111110000000000000001aabbccdd000000000000000100000013e687a79c709d2158e6d87dbb81a26fbdf48962"
        );
        let parsed = parse_lclp_header(&frame, FLAG_JPEG | FLAG_WEBP).unwrap();
        let plain = decrypt_lclp_payload(&parsed, &frame, &k_c2s).unwrap();
        assert_eq!(&*plain, b"IMG");
    }

    #[test]
    fn lclp_aad_tamper_fails() {
        let sid = [0x01u8; SID_LEN];
        let k_c2s = [0x99u8; 32];
        let mut frame = build_lclp_frame_for_test(FLAG_JPEG, &sid, 1, [1, 2, 3, 4], &k_c2s, b"hello");
        // Tamper flags in header (authenticated via AAD)
        frame[5] = FLAG_WEBP;
        let hdr = parse_lclp_header(&frame, FLAG_JPEG | FLAG_WEBP).unwrap();
        let res = decrypt_lclp_payload(&hdr, &frame, &k_c2s);
        assert!(matches!(res, Err(AppError::BadRequest(_))));
    }

    #[test]
    fn audio_and_bundle_flags_use_identical_pq_lclp_aead_and_prevent_flag_downgrade() {
        let sid = [0x11u8; SID_LEN];
        let k_c2s: [u8; 32] = [
            0xe2, 0x74, 0xd7, 0x02, 0xc6, 0x89, 0xba, 0x01, 0xe0, 0x05, 0xd7, 0x5a, 0xa9, 0x92,
            0xa9, 0x27, 0xcd, 0x58, 0x26, 0x05, 0x96, 0xda, 0x35, 0x78, 0x67, 0xf5, 0x40, 0xc2,
            0xc0, 0x00, 0x24, 0x36,
        ];
        let mask = FLAG_JPEG | FLAG_WEBP | FLAG_AUDIO_WAV | FLAG_BUNDLE_MEDIA;
        let to_hex = |b: &[u8]| b.iter().map(|x| format!("{x:02x}")).collect::<String>();

        let audio_frame = build_lclp_frame_for_test(
            FLAG_AUDIO_WAV,
            &sid,
            2,
            [0x10, 0x20, 0x30, 0x40],
            &k_c2s,
            b"WAV",
        );
        let parsed_audio = parse_lclp_header(&audio_frame, mask).unwrap();
        assert_eq!(parsed_audio.flags, FLAG_AUDIO_WAV);
        assert_eq!(
            &*decrypt_lclp_payload(&parsed_audio, &audio_frame, &k_c2s).unwrap(),
            b"WAV"
        );
        // Save deterministic vector assertion string (verified bit-for-bit in Kotlin CryptoProtocolTest).
        assert_eq!(to_hex(&audio_frame[0..6]), "4c434c500108");

        let bundle_frame = build_lclp_frame_for_test(
            FLAG_BUNDLE_MEDIA,
            &sid,
            3,
            [0x50, 0x60, 0x70, 0x80],
            &k_c2s,
            b"BND",
        );
        let parsed_bundle = parse_lclp_header(&bundle_frame, mask).unwrap();
        assert_eq!(parsed_bundle.flags, FLAG_BUNDLE_MEDIA);
        assert_eq!(
            &*decrypt_lclp_payload(&parsed_bundle, &bundle_frame, &k_c2s).unwrap(),
            b"BND"
        );
        assert_eq!(to_hex(&bundle_frame[0..6]), "4c434c500110");

        // Attempting to flip FLAG_BUNDLE_MEDIA -> FLAG_JPEG must fail AEAD authentication.
        let mut flipped = bundle_frame.clone();
        flipped[5] = FLAG_JPEG;
        let hdr_flipped = parse_lclp_header(&flipped, mask).unwrap();
        assert!(decrypt_lclp_payload(&hdr_flipped, &flipped, &k_c2s).is_err());

        // Combined flag bits must be rejected by single-bit flag invariant.
        let mut multi = bundle_frame;
        multi[5] = FLAG_JPEG | FLAG_AUDIO_WAV;
        assert!(parse_lclp_header(&multi, mask).is_err());
    }
}
