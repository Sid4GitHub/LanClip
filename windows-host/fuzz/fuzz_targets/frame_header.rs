#![no_main]

libfuzzer_sys::fuzz_target!(|data: &[u8]| {
    let _ = lanclip_core::crypto::parse_lclp_header(data, 0xFF);
});
