#![no_main]

// The first byte picks the frame flag, the rest is the decrypted payload.
libfuzzer_sys::fuzz_target!(|data: &[u8]| {
    if let Some((flag, payload)) = data.split_first() {
        let _ = lanclip_core::audio::parse_media_envelope(*flag, payload.to_vec().into(), true);
    }
});
