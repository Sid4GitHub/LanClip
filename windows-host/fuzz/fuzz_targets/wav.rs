#![no_main]

libfuzzer_sys::fuzz_target!(|data: &[u8]| {
    let _ = lanclip_core::audio::SanitizedWavAudio::from_raw_wav(data.to_vec().into());
});
