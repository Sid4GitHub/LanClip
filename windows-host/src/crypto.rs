use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};

use aes_gcm::aead::{Aead, KeyInit, Payload};
use aes_gcm::{Aes256Gcm, Nonce};
use anyhow::{anyhow, Context, Result};
use base64::engine::general_purpose::URL_SAFE_NO_PAD;
use base64::Engine;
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
use crate::session_keys::{HandshakeKeys, VERSION_2};
use crate::state::EphemeralPairing;

pub const PROTOCOL_VERSION: u8 = VERSION_2;
pub const LCLP_MAGIC: [u8; 4] = *b"LCLP";
pub const LCLP_HEADER_LEN: usize = 46;
pub const GCM_TAG_LEN: usize = 16;

pub const FLAG_JPEG: u8 = 0x01;
pub const FLAG_WEBP: u8 = 0x02;
pub const FLAG_PING: u8 = 0x04;
pub const FLAG_AUDIO_WAV: u8 = 0x08;
pub const FLAG_BUNDLE_MEDIA: u8 = 0x10;
/// Separate from [`FLAG_PING`]: the URL is not authenticated, so a captured ping could otherwise be
/// sent to the unpair route.
pub const FLAG_UNPAIR: u8 = 0x20;

pub const SID_LEN: usize = 16;
pub const X25519_KEY_LEN: usize = 32;
pub const MLKEM768_EK_LEN: usize = 1184;
pub const MLKEM768_CT_LEN: usize = 1088;
pub const SHARED_SECRET_LEN: usize = 32;
pub const NONCE_LEN: usize = 12;

pub const PAIRING_TTL_SECS: u64 = 120;
/// Directional AES-256 session key, wiped on drop.
pub type SessionKey = Zeroizing<[u8; 32]>;

/// Keeps the decrypted phone greeting small.
const MAX_CLIENT_PROOF_BYTES: usize = 512;
pub const APP_VERSION: &str = env!("CARGO_PKG_VERSION");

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
    pub client_nonce: String,
    pub client_proof: String,
}

impl HandshakeRequest {
    /// Identifies a byte-identical retry. Lengths keep neighbouring fields from blending.
    pub fn fingerprint(&self) -> [u8; 32] {
        let mut hasher = Sha256::new();
        for field in [
            &self.sid,
            &self.pk_x25519_c,
            &self.ct_kem,
            &self.client_nonce,
            &self.client_proof,
        ] {
            hasher.update((field.len() as u64).to_be_bytes());
            hasher.update(field.as_bytes());
        }
        hasher.finalize().into()
    }
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct HandshakeResponse {
    pub server_nonce: String,
    pub server_proof: String,
}

/// Encrypted inside the phone's proof, so nobody on the LAN can read or change it.
#[derive(Debug, Serialize, Deserialize)]
pub struct PhoneHello {
    pub client_name: String,
    #[serde(default)]
    pub app_version: String,
}

/// Encrypted inside the PC's proof.
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct HostHello {
    pub app_version: String,
    pub mode: String,
    pub max_image_kb: Option<u32>,
    pub audio_enabled: bool,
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

pub fn complete_server_handshake(
    pairing: &EphemeralPairing,
    req: &HandshakeRequest,
    host_hello: &HostHello,
) -> Result<(HandshakeKeys, PhoneHello, HandshakeResponse), AppError> {
    let req_sid = decode_exact::<SID_LEN>(&req.sid, "sid")?;
    if !bool::from(req_sid.ct_eq(&pairing.sid)) {
        return Err(AppError::Unauthorized);
    }

    let pk_c_bytes = decode_exact::<X25519_KEY_LEN>(&req.pk_x25519_c, "pk_x25519_c")?;
    let ct_kem_bytes = decode_exact::<MLKEM768_CT_LEN>(&req.ct_kem, "ct_kem")?;
    let client_nonce = decode_exact::<NONCE_LEN>(&req.client_nonce, "client_nonce")?;
    let client_proof = URL_SAFE_NO_PAD
        .decode(&req.client_proof)
        .map_err(|_| AppError::BadRequest("Invalid base64url client_proof".into()))?;
    if client_proof.len() > MAX_CLIENT_PROOF_BYTES + GCM_TAG_LEN {
        return Err(AppError::BadRequest("Invalid client_proof length".into()));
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
    let keys = HandshakeKeys::derive(&pairing.sid, &transcript_hash, &ss_kem, &ss_x25519);

    let hello = Aes256Gcm::new_from_slice(&*keys.proof_c2s)
        .map_err(|_| AppError::Internal("Invalid AES-GCM key".into()))?
        .decrypt(
            Nonce::from_slice(&client_nonce),
            Payload {
                msg: &client_proof,
                aad: &transcript_hash,
            },
        )
        .map_err(|_| AppError::BadRequest("Invalid client handshake proof".into()))?;
    let mut hello: PhoneHello = serde_json::from_slice(&hello)
        .map_err(|_| AppError::BadRequest("Unexpected client handshake proof content".into()))?;
    let clean = |text: &str, max: usize| -> String {
        text.chars()
            .filter(|c| !c.is_control())
            .take(max)
            .collect::<String>()
            .trim()
            .to_string()
    };
    hello.client_name = clean(&hello.client_name, 48);
    hello.app_version = clean(&hello.app_version, 24);
    if hello.client_name.is_empty() {
        return Err(AppError::BadRequest("client_name must not be empty".into()));
    }

    let mut server_nonce = [0u8; NONCE_LEN];
    OsRng.fill_bytes(&mut server_nonce);
    let host_json =
        serde_json::to_vec(host_hello).map_err(|e| AppError::Internal(e.to_string()))?;
    let server_proof = Aes256Gcm::new_from_slice(&*keys.proof_s2c)
        .map_err(|_| AppError::Internal("Invalid AES-GCM key".into()))?
        .encrypt(
            Nonce::from_slice(&server_nonce),
            Payload {
                msg: &host_json,
                aad: &transcript_hash,
            },
        )
        .map_err(|_| AppError::Internal("Failed to encrypt server handshake proof".into()))?;

    let resp = HandshakeResponse {
        server_nonce: URL_SAFE_NO_PAD.encode(server_nonce),
        server_proof: URL_SAFE_NO_PAD.encode(server_proof),
    };
    Ok((keys, hello, resp))
}

/// Parses a complete frame, checking that its length matches the header.
pub fn parse_lclp_header(body: &[u8], allowed_flags_mask: u8) -> Result<LclpHeader, AppError> {
    let header = parse_lclp_prefix(body, allowed_flags_mask)?;
    if body.len() != LCLP_HEADER_LEN + header.ciphertext_len as usize {
        return Err(AppError::BadRequest(
            "Frame length mismatch with CiphertextLen".into(),
        ));
    }
    Ok(header)
}

/// Parses the first 46 bytes, before the ciphertext has arrived.
pub fn parse_lclp_prefix(body: &[u8], allowed_flags_mask: u8) -> Result<LclpHeader, AppError> {
    if body.len() < LCLP_HEADER_LEN {
        return Err(AppError::BadRequest(
            "LCLP frame shorter than 46-byte header".into(),
        ));
    }
    if body[0..4] != LCLP_MAGIC {
        return Err(AppError::BadRequest("Invalid LCLP magic".into()));
    }
    if body[4] != PROTOCOL_VERSION {
        return Err(AppError::BadRequest("Unsupported LCLP version".into()));
    }

    let flags = body[5];
    if flags == 0 || (flags & !allowed_flags_mask) != 0 || flags.count_ones() != 1 {
        return Err(AppError::BadRequest(
            "Invalid LCLP flags for endpoint".into(),
        ));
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
        return Err(AppError::BadRequest(
            "Nonce suffix mismatch with SeqNum".into(),
        ));
    }

    let ciphertext_len = u32::from_be_bytes(body[42..46].try_into().unwrap());
    if (ciphertext_len as usize) < GCM_TAG_LEN {
        return Err(AppError::BadRequest(
            "CiphertextLen smaller than GCM tag".into(),
        ));
    }
    if matches!(flags, FLAG_PING | FLAG_UNPAIR) && ciphertext_len as usize != GCM_TAG_LEN {
        return Err(AppError::BadRequest(
            "PING and UNPAIR frames must contain zero plaintext bytes".into(),
        ));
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

/// The phone's side of a handshake.
#[cfg(test)]
pub struct PhoneHandshakeForTest {
    pub request: serde_json::Value,
    pub keys: HandshakeKeys,
    pub transcript_hash: [u8; 32],
}

#[cfg(test)]
pub fn build_handshake_request_for_test(pairing: &EphemeralPairing) -> PhoneHandshakeForTest {
    use ml_kem::kem::{Encapsulate, EncapsulationKey};
    use ml_kem::{Encoded, MlKem768Params};

    let ek: Encoded<EncapsulationKey<MlKem768Params>> =
        pairing.ek_kem_s.as_slice().try_into().unwrap();
    let (ct, ss_kem) = EncapsulationKey::<MlKem768Params>::from_bytes(&ek)
        .encapsulate(&mut OsRng)
        .unwrap();
    let ct: &[u8] = ct.as_ref();
    let ss_kem: [u8; 32] = ss_kem.into();

    let sk = StaticSecret::random_from_rng(OsRng);
    let pk = PublicKey::from(&sk).to_bytes();
    let ss_x = sk
        .diffie_hellman(&PublicKey::from(pairing.pk_x25519_s))
        .to_bytes();

    let transcript_hash = compute_transcript_hash(
        PROTOCOL_VERSION,
        &pairing.sid,
        &pairing.host_ip,
        pairing.port,
        &pairing.pk_x25519_s,
        &pairing.ek_kem_s,
        &pk,
        ct,
    );
    let keys = HandshakeKeys::derive(&pairing.sid, &transcript_hash, &ss_kem, &ss_x);
    let nonce = [7u8; NONCE_LEN];
    let proof = Aes256Gcm::new_from_slice(&*keys.proof_c2s)
        .unwrap()
        .encrypt(
            Nonce::from_slice(&nonce),
            Payload {
                msg: br#"{"client_name":"Pixel 9","app_version":"1.0"}"#,
                aad: &transcript_hash,
            },
        )
        .unwrap();
    let request = serde_json::json!({
        "sid": URL_SAFE_NO_PAD.encode(pairing.sid),
        "pk_x25519_c": URL_SAFE_NO_PAD.encode(pk),
        "ct_kem": URL_SAFE_NO_PAD.encode(ct),
        "client_nonce": URL_SAFE_NO_PAD.encode(nonce),
        "client_proof": URL_SAFE_NO_PAD.encode(proof),
    });
    PhoneHandshakeForTest {
        request,
        keys,
        transcript_hash,
    }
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
    use crate::session_keys::Ratchet;

    #[test]
    fn ml_kem_and_x25519_handshake_roundtrip() {
        let pairing = generate_ephemeral_pairing("192.168.1.42".into(), 54821).unwrap();
        assert_eq!(pairing.ek_kem_s.len(), MLKEM768_EK_LEN);
        let phone = build_handshake_request_for_test(&pairing);
        let req: HandshakeRequest = serde_json::from_value(phone.request).unwrap();
        let host_hello = HostHello {
            app_version: "9.9.9".into(),
            mode: "copy_only".into(),
            max_image_kb: Some(150),
            audio_enabled: true,
            audio_write_enabled: false,
        };

        let (keys, hello, resp) = complete_server_handshake(&pairing, &req, &host_hello).unwrap();
        assert_eq!(hello.client_name, "Pixel 9");
        assert_eq!(hello.app_version, "1.0");
        assert_eq!(*phone.keys.chain, *keys.chain);
        assert_eq!(*phone.keys.discovery, *keys.discovery);

        // The PC's settings arrive inside its proof.
        let opened = Aes256Gcm::new_from_slice(&*phone.keys.proof_s2c)
            .unwrap()
            .decrypt(
                Nonce::from_slice(&URL_SAFE_NO_PAD.decode(&resp.server_nonce).unwrap()),
                Payload {
                    msg: &URL_SAFE_NO_PAD.decode(&resp.server_proof).unwrap(),
                    aad: &phone.transcript_hash,
                },
            )
            .unwrap();
        let received: HostHello = serde_json::from_slice(&opened).unwrap();
        assert_eq!(received.max_image_kb, Some(150));
        assert!(received.audio_enabled);
    }

    /// The same frames are asserted in Kotlin by `CryptoProtocolTest`.
    #[test]
    fn deterministic_cross_platform_vector() {
        let sid = [0x11u8; SID_LEN];
        let th = compute_transcript_hash(
            PROTOCOL_VERSION,
            &sid,
            "192.168.1.42",
            54821,
            &[0x22u8; X25519_KEY_LEN],
            &[0x33u8; MLKEM768_EK_LEN],
            &[0x44u8; X25519_KEY_LEN],
            &[0x55u8; MLKEM768_CT_LEN],
        );
        let keys = HandshakeKeys::derive(&sid, &th, &[0x66; 32], &[0x77; 32]);
        let ratchet = Ratchet::new(&keys.chain);
        let frame = |seq| {
            let key = ratchet.keys_for(seq).unwrap().c2s;
            let prefix = [0xAA, 0xBB, 0xCC, 0xDD];
            build_lclp_frame_for_test(FLAG_JPEG, &sid, seq, prefix, &key, b"IMG")
        };
        let to_hex = |b: &[u8]| b.iter().map(|x| format!("{x:02x}")).collect::<String>();
        let actual = [to_hex(&th), to_hex(&frame(1)), to_hex(&frame(257))];
        assert_eq!(actual, FRAME_VECTORS);

        let first = frame(1);
        let parsed = parse_lclp_header(&first, FLAG_JPEG | FLAG_WEBP).unwrap();
        let key = ratchet.keys_for(1).unwrap().c2s;
        assert_eq!(
            &*decrypt_lclp_payload(&parsed, &first, &key).unwrap(),
            b"IMG"
        );
    }

    const FRAME_VECTORS: [&str; 3] = ["00e84177ccd7c99877b37c5795ee94e1f04fb26392a344cbfc07e5fe3966147f", "4c434c500201111111111111111111111111111111110000000000000001aabbccdd0000000000000001000000132e6fe2471a688a666e26f62b512ac93136c283", "4c434c500201111111111111111111111111111111110000000000000101aabbccdd0000000000000101000000130ae38592a6d5915e69b001e6972516bd094c57"];
    #[test]
    fn lclp_aad_tamper_fails() {
        let sid = [0x01u8; SID_LEN];
        let k_c2s = [0x99u8; 32];
        let mut frame =
            build_lclp_frame_for_test(FLAG_JPEG, &sid, 1, [1, 2, 3, 4], &k_c2s, b"hello");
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
        assert_eq!(to_hex(&audio_frame[0..6]), "4c434c500208");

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
        assert_eq!(to_hex(&bundle_frame[0..6]), "4c434c500210");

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

    /// A quick stand-in for the real fuzz targets in `fuzz/`: damaged input must never panic.
    #[test]
    fn parsers_survive_damaged_input() {
        use crate::audio::{parse_media_envelope, SanitizedWavAudio};

        let mut wav = b"RIFF\x64\x00\x00\x00WAVEfmt \x10\x00\x00\x00\x01\x00\x01\x00\x80\x3e\x00\x00\x00\x7d\x00\x00\x02\x00\x10\x00data\x40\x00\x00\x00".to_vec();
        wav.resize(108, 0x11);
        let frame = build_lclp_frame_for_test(FLAG_JPEG, &[1; 16], 1, [0; 4], &[2; 32], b"IMG");
        let mut bundle = vec![1, FLAG_JPEG, 0, 0, 0, 4, 0xFF, 0xD8, 0xFF, 0xE0];
        bundle.extend_from_slice(&(wav.len() as u32).to_be_bytes());
        bundle.extend_from_slice(&wav);

        let mut random = 0x9E37_79B9u32;
        let mut next = |bound: usize| {
            random ^= random << 13;
            random ^= random >> 17;
            random ^= random << 5;
            random as usize % bound.max(1)
        };
        for seed in [&frame, &bundle, &wav] {
            for _ in 0..20_000 {
                let mut data = seed.clone();
                for _ in 0..=next(4) {
                    let at = next(data.len());
                    data[at] = [0, 1, 0x7F, 0x80, 0xFF, next(256) as u8][next(6)];
                }
                if next(3) == 0 {
                    data.truncate(next(data.len()));
                }
                let _ = parse_lclp_header(&data, 0xFF);
                for flag in [FLAG_JPEG, FLAG_AUDIO_WAV, FLAG_BUNDLE_MEDIA] {
                    let _ = parse_media_envelope(flag, data.clone().into(), true);
                }
                let _ = SanitizedWavAudio::from_raw_wav(data.into());
            }
        }
    }
}
