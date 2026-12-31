//! LCLP v2 key schedule, replay window and sealed responses.
//! Mirrored in Kotlin by `SessionKeys.kt`; both sides share the vectors in the tests below.

use aes_gcm::aead::{Aead, KeyInit, Payload};
use aes_gcm::Aes256Gcm;
use anyhow::{anyhow, Result};
use hkdf::Hkdf;
use sha2::Sha256;
use zeroize::Zeroizing;

use crate::crypto::{SessionKey, LCLP_MAGIC, NONCE_LEN, SHARED_SECRET_LEN, SID_LEN};

pub const VERSION_2: u8 = 0x02;
/// Sequence numbers covered by one set of keys.
pub const EPOCH_LEN: u64 = 256;
/// Frames further ahead than this are refused before any key is derived. The phone may waste up to
/// 32 numbers per app start, so this allows about 500 starts while the PC is off.
pub const MAX_EPOCH_SKIP: u64 = 64;
pub const WINDOW_LEN: u64 = 64;

pub const RESPONSE_HEADER_LEN: usize = 48;
const RESPONSE_FLAG: u8 = 0x80;

const INFO_PROOF_C2S: &[u8] = b"lanclip-v2-proof-c2s";
const INFO_PROOF_S2C: &[u8] = b"lanclip-v2-proof-s2c";
const INFO_DISCOVERY: &[u8] = b"lanclip-v2-discovery";
const INFO_CHAIN: &[u8] = b"lanclip-v2-chain";
const INFO_EPOCH_C2S: &[u8] = b"lanclip-v2-epoch-c2s";
const INFO_EPOCH_S2C: &[u8] = b"lanclip-v2-epoch-s2c";
const INFO_EPOCH_NEXT: &[u8] = b"lanclip-v2-epoch-next";

fn expand(hk: &Hkdf<Sha256>, info: &[u8]) -> SessionKey {
    let mut key = Zeroizing::new([0u8; 32]);
    hk.expand(info, &mut *key)
        .expect("32 bytes is a valid HKDF output length");
    key
}

/// Separate keys for each purpose, so a handshake proof never shares a key with traffic.
pub struct HandshakeKeys {
    pub proof_c2s: SessionKey,
    pub proof_s2c: SessionKey,
    pub discovery: SessionKey,
    pub chain: SessionKey,
}

impl HandshakeKeys {
    pub fn derive(
        sid: &[u8; SID_LEN],
        transcript_hash: &[u8; 32],
        ss_kem: &[u8; SHARED_SECRET_LEN],
        ss_x25519: &[u8; SHARED_SECRET_LEN],
    ) -> Self {
        let mut salt = [0u8; SID_LEN + 32];
        salt[..SID_LEN].copy_from_slice(sid);
        salt[SID_LEN..].copy_from_slice(transcript_hash);
        let mut ikm = Zeroizing::new([0u8; SHARED_SECRET_LEN * 2]);
        ikm[..SHARED_SECRET_LEN].copy_from_slice(ss_kem);
        ikm[SHARED_SECRET_LEN..].copy_from_slice(ss_x25519);

        let hk = Hkdf::<Sha256>::new(Some(&salt), &*ikm);
        Self {
            proof_c2s: expand(&hk, INFO_PROOF_C2S),
            proof_s2c: expand(&hk, INFO_PROOF_S2C),
            discovery: expand(&hk, INFO_DISCOVERY),
            chain: expand(&hk, INFO_CHAIN),
        }
    }
}

#[derive(Clone)]
pub struct EpochKeys {
    pub c2s: SessionKey,
    pub s2c: SessionKey,
}

/// Splits a chain key into this epoch's keys and the next chain key.
fn step(chain: &SessionKey) -> (EpochKeys, SessionKey) {
    let hk = Hkdf::<Sha256>::from_prk(&**chain).expect("32 bytes is a valid HKDF PRK length");
    let keys = EpochKeys {
        c2s: expand(&hk, INFO_EPOCH_C2S),
        s2c: expand(&hk, INFO_EPOCH_S2C),
    };
    (keys, expand(&hk, INFO_EPOCH_NEXT))
}

pub fn epoch_of(seq_num: u64) -> u64 {
    seq_num.saturating_sub(1) / EPOCH_LEN
}

/// One-way chain. Old chain keys are wiped, so stealing today's state cannot open past traffic.
#[derive(Clone)]
pub struct Ratchet {
    pub epoch: u64,
    pub current: EpochKeys,
    pub next_chain: SessionKey,
    /// Kept while frames from the previous epoch can still be inside the replay window.
    pub previous: Option<EpochKeys>,
}

impl Ratchet {
    pub fn new(chain: &SessionKey) -> Self {
        let (current, next_chain) = step(chain);
        Self {
            epoch: 0,
            current,
            next_chain,
            previous: None,
        }
    }

    /// Keys for `seq_num`, without changing the chain. The frame is not trusted yet.
    pub fn keys_for(&self, seq_num: u64) -> Option<EpochKeys> {
        let epoch = epoch_of(seq_num);
        if epoch == self.epoch {
            Some(self.current.clone())
        } else if epoch + 1 == self.epoch {
            self.previous.clone()
        } else if epoch > self.epoch && epoch - self.epoch <= MAX_EPOCH_SKIP {
            let mut ahead = self.clone();
            ahead.advance_to(epoch);
            Some(ahead.current)
        } else {
            None
        }
    }

    /// Records an authenticated frame. `highest` is the highest accepted sequence number.
    pub fn commit(&mut self, highest: u64) {
        self.advance_to(epoch_of(highest));
        if highest >= self.epoch * EPOCH_LEN + WINDOW_LEN {
            self.previous = None;
        }
    }

    fn advance_to(&mut self, epoch: u64) {
        while self.epoch < epoch {
            let (keys, next_chain) = step(&self.next_chain);
            self.previous = Some(std::mem::replace(&mut self.current, keys));
            self.next_chain = next_chain;
            self.epoch += 1;
        }
    }
}

/// Accepts each sequence number once, in any order within the last 64.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct ReplayWindow {
    highest: u64,
    /// Bit `n` is set when `highest - n` was accepted.
    seen: u64,
}

impl ReplayWindow {
    /// After a restart the individual bits are unknown, so everything up to `highest` is refused.
    pub fn starting_after(highest: u64) -> Self {
        Self {
            highest,
            seen: u64::MAX,
        }
    }

    pub fn highest(&self) -> u64 {
        self.highest
    }

    pub fn is_fresh(&self, seq_num: u64) -> bool {
        if seq_num > self.highest {
            return true;
        }
        let age = self.highest - seq_num;
        age < WINDOW_LEN && self.seen & (1 << age) == 0
    }

    /// Returns false if `seq_num` was already used or is too old.
    pub fn accept(&mut self, seq_num: u64) -> bool {
        if !self.is_fresh(seq_num) {
            return false;
        }
        if seq_num > self.highest {
            let shift = seq_num - self.highest;
            self.seen = if shift >= WINDOW_LEN {
                0
            } else {
                self.seen << shift
            };
            self.highest = seq_num;
        }
        self.seen |= 1 << (self.highest - seq_num);
        true
    }
}

/// Seals a response so the phone can tell it came from this PC, for this request and route.
pub fn seal_response(
    k_s2c: &SessionKey,
    status: u16,
    sid: &[u8; SID_LEN],
    seq_num: u64,
    nonce: [u8; NONCE_LEN],
    route: &str,
    body: &[u8],
) -> Result<Vec<u8>> {
    let mut frame = Vec::with_capacity(RESPONSE_HEADER_LEN + body.len() + 16);
    frame.extend_from_slice(&LCLP_MAGIC);
    frame.push(VERSION_2);
    frame.push(RESPONSE_FLAG);
    frame.extend_from_slice(&status.to_be_bytes());
    frame.extend_from_slice(sid);
    frame.extend_from_slice(&seq_num.to_be_bytes());
    frame.extend_from_slice(&nonce);
    frame.extend_from_slice(&(body.len() as u32 + 16).to_be_bytes());

    let mut aad = frame.clone();
    aad.extend_from_slice(route.as_bytes());
    let sealed = Aes256Gcm::new_from_slice(&**k_s2c)
        .map_err(|_| anyhow!("Invalid response key"))?
        .encrypt(
            &nonce.into(),
            Payload {
                msg: body,
                aad: &aad,
            },
        )
        .map_err(|_| anyhow!("Failed to seal response"))?;
    frame.extend_from_slice(&sealed);
    Ok(frame)
}

/// Opens a sealed response the way the phone does.
#[cfg(test)]
pub fn open_response_for_test(
    k_s2c: &SessionKey,
    sid: &[u8; SID_LEN],
    seq_num: u64,
    route: &str,
    frame: &[u8],
) -> Option<(u16, Vec<u8>)> {
    if frame.len() < RESPONSE_HEADER_LEN + 16
        || frame[..4] != LCLP_MAGIC
        || frame[4] != VERSION_2
        || frame[5] != RESPONSE_FLAG
        || frame[8..24] != sid[..]
        || frame[24..32] != seq_num.to_be_bytes()
    {
        return None;
    }
    let mut aad = frame[..RESPONSE_HEADER_LEN].to_vec();
    aad.extend_from_slice(route.as_bytes());
    let body = Aes256Gcm::new_from_slice(&**k_s2c)
        .ok()?
        .decrypt(
            &<[u8; NONCE_LEN]>::try_from(&frame[32..44]).ok()?.into(),
            Payload {
                msg: &frame[RESPONSE_HEADER_LEN..],
                aad: &aad,
            },
        )
        .ok()?;
    Some((u16::from_be_bytes([frame[6], frame[7]]), body))
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::crypto::compute_transcript_hash;

    fn hex(bytes: &[u8]) -> String {
        bytes.iter().map(|b| format!("{b:02x}")).collect()
    }

    fn vector_keys() -> HandshakeKeys {
        let th = compute_transcript_hash(
            VERSION_2,
            &[0x11; 16],
            "192.168.1.42",
            54821,
            &[0x22; 32],
            &[0x33; 1184],
            &[0x44; 32],
            &[0x55; 1088],
        );
        HandshakeKeys::derive(&[0x11; 16], &th, &[0x66; 32], &[0x77; 32])
    }

    /// The same values are asserted in Kotlin by `SessionKeysTest`.
    #[test]
    fn shared_v2_vectors() {
        let keys = vector_keys();
        let mut lines = vec![
            hex(&*keys.proof_c2s),
            hex(&*keys.proof_s2c),
            hex(&*keys.discovery),
            hex(&*keys.chain),
        ];
        let mut ratchet = Ratchet::new(&keys.chain);
        for epoch in 0..3 {
            ratchet.advance_to(epoch);
            lines.push(hex(&*ratchet.current.c2s));
            lines.push(hex(&*ratchet.current.s2c));
        }
        let sealed = seal_response(
            &Ratchet::new(&keys.chain).current.s2c,
            200,
            &[0x11; 16],
            1,
            [0xA5; 12],
            "/v2/ping",
            br#"{"status":"ok"}"#,
        )
        .unwrap();
        lines.push(hex(&sealed));
        assert_eq!(lines, VECTORS);
    }

    const VECTORS: [&str; 11] = [
        "4bedf03189526c8535cb722cd558f6491f0ef4882144e6ad2e6f71e53a94e7cd",
        "59947c4e3f1f3d6f8c18bee09f8ef112ad88df037078aa6625eebb2bd8c1f2f1",
        "3929c3df910ff54f1dc3c4e40050815bd9ef0f0bc61a597e6455cf2b2b071da7",
        "0d20799adb6b599fa8b0d20a855e4e089348480a602e4f6bc8db2a7ebdd98e8e",
        "488b6c06431ae6e020ece993c1388d3c1f0097a92fe764914d762d3de5f5fcfd",
        "b1b27b18f579a5e83509bc5671f42132966d22134c1f997c48b3529cd6c3eb74",
        "7713e035e8587a36950876c246d8230897cba365f0865e689999dc3edcc0fd0b",
        "2830ff3977af5ab03ea84a5439b9692d15a939f0cdc5681b9034ed06857f6a59",
        "2416850785755eda3c003b8404a2ace426bbd0c3b89ebeb7e68f777fd3455889",
        "531e64d154158c506587eb529d9a71608b09a7dc35a208e07af59cefe77eb1c2",
        "4c434c50028000c8111111111111111111111111111111110000000000000001a5a5a5a5a5a5a5a5a5a5a5a50000001f723c0c527e080bb0264b7bc0578deccc467a4794fbda2627c6f9cf9a6a5608",
    ];

    #[test]
    fn ratchet_serves_nearby_epochs_and_forgets_old_ones() {
        let mut ratchet = Ratchet::new(&vector_keys().chain);
        let epoch0 = ratchet.keys_for(1).unwrap().c2s;
        assert_eq!(ratchet.keys_for(256).unwrap().c2s, epoch0);
        let epoch1 = ratchet.keys_for(257).unwrap().c2s;
        assert_ne!(epoch0, epoch1);
        // Looking ahead changes nothing until a frame is authenticated.
        assert_eq!(ratchet.epoch, 0);

        assert!(ratchet.keys_for(MAX_EPOCH_SKIP * EPOCH_LEN + 1).is_some());
        assert!(ratchet
            .keys_for((MAX_EPOCH_SKIP + 1) * EPOCH_LEN + 1)
            .is_none());
        assert!(ratchet.keys_for(u64::MAX).is_none());

        ratchet.commit(257);
        assert_eq!(ratchet.keys_for(257).unwrap().c2s, epoch1);
        // A late frame from the previous epoch still works while it fits the window.
        assert_eq!(ratchet.keys_for(256).unwrap().c2s, epoch0);
        ratchet.commit(256 + WINDOW_LEN - 1);
        assert!(ratchet.keys_for(256).is_some());
        ratchet.commit(256 + WINDOW_LEN);
        assert!(ratchet.keys_for(256).is_none());
    }

    #[test]
    fn window_accepts_reordering_once_and_refuses_everything_before_a_restart() {
        let mut window = ReplayWindow::starting_after(0);
        assert!(!window.accept(0));
        assert!(window.accept(3));
        assert!(window.accept(1));
        assert!(window.accept(2));
        assert!(!window.accept(1) && !window.accept(3));

        assert!(window.accept(100));
        assert!(window.accept(37));
        assert!(!window.accept(36));
        assert!(window.accept(500));
        assert!(!window.accept(100));

        let mut restored = ReplayWindow::starting_after(500);
        assert!(!restored.is_fresh(499) && !restored.is_fresh(500));
        assert!(restored.accept(502));
        assert!(restored.accept(501));
        assert!(!restored.accept(500));
    }

    #[test]
    fn altered_or_misdirected_responses_do_not_open() {
        let key = Ratchet::new(&vector_keys().chain).current.s2c;
        let sid = [0x11; 16];
        let body = br#"{"status":"copied"}"#;
        let frame = seal_response(&key, 200, &sid, 9, [1; 12], "/v2/image", body).unwrap();
        let open = |seq, route, frame: &[u8]| open_response_for_test(&key, &sid, seq, route, frame);
        assert_eq!(open(9, "/v2/image", &frame), Some((200, body.to_vec())));
        assert!(open(8, "/v2/image", &frame).is_none());
        assert!(open(9, "/v2/ping", &frame).is_none());
        for index in 0..frame.len() {
            let mut altered = frame.clone();
            altered[index] ^= 1;
            assert!(open(9, "/v2/image", &altered).is_none(), "byte {index}");
        }
    }
}
