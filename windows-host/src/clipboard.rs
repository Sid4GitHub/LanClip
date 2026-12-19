use std::fs::OpenOptions;
use std::io::{Cursor, Write};
use std::path::{Path, PathBuf};
use std::time::Duration;

use anyhow::{anyhow, Context, Result};
use image::codecs::jpeg::JpegEncoder;
use image::imageops::FilterType;
use image::{DynamicImage, GenericImageView, ImageFormat, ImageReader, Limits};
use windows::Win32::Foundation::{GlobalFree, HANDLE, HGLOBAL};
use windows::Win32::Graphics::Gdi::{BITMAPINFOHEADER, BI_RGB};
use windows::Win32::System::Com::CoTaskMemFree;
use windows::Win32::System::DataExchange::{
    CloseClipboard, EmptyClipboard, OpenClipboard, SetClipboardData,
};
use windows::Win32::System::Memory::{GlobalAlloc, GlobalLock, GlobalUnlock, GMEM_MOVEABLE};
use windows::Win32::System::Ole::{CF_DIB, CF_UNICODETEXT};
use windows::Win32::System::SystemInformation::GetLocalTime;
use windows::Win32::UI::Input::KeyboardAndMouse::{
    GetAsyncKeyState, SendInput, INPUT, INPUT_0, INPUT_KEYBOARD, KEYBDINPUT, KEYBD_EVENT_FLAGS,
    KEYEVENTF_KEYUP, VIRTUAL_KEY, VK_CONTROL, VK_LWIN, VK_MENU, VK_RWIN, VK_SHIFT,
};
use windows::Win32::UI::Shell::{FOLDERID_Documents, SHGetKnownFolderPath, KF_FLAG_CREATE};

use crate::error::AppError;

use crate::state::clamp_image_kb;

const MAX_IMAGE_DIM: u32 = 4096;
const MIN_RESIZE_EDGE: u32 = 320;
// 4096x4096 RGBA alone is 64 MiB; 128 MiB leaves clean headroom for decoder scratch buffers.
const MAX_DECODE_ALLOC_BYTES: u64 = 128 * 1024 * 1024;
const CLIPBOARD_OPEN_ATTEMPTS: usize = 5;
const CLIPBOARD_RETRY_DELAY: Duration = Duration::from_millis(10);
const PASTE_SETTLE_DELAY: Duration = Duration::from_millis(60);
const DUAL_PASTE_SETTLE_DELAY: Duration = Duration::from_millis(100);
const INTER_PASTE_DELAY: Duration = Duration::from_millis(350);

pub fn target_max_edge_for_kb(max_kb: u32) -> u32 {
    let clamped = max_kb.clamp(50, 2900);
    720 + ((clamped - 50) * (2048 - 720)) / (2900 - 50)
}

fn encode_jpeg_len(img: &DynamicImage, quality: u8) -> usize {
    let rgb = img.to_rgb8();
    let mut out = Vec::with_capacity(64 * 1024);
    let mut enc = JpegEncoder::new_with_quality(&mut out, quality);
    if enc.encode_image(&rgb).is_ok() {
        out.len()
    } else {
        usize::MAX
    }
}

fn apply_image_size_budget(
    mut dyn_img: DynamicImage,
    encoded_bytes_len: usize,
    max_image_kb: Option<u32>,
) -> (DynamicImage, bool) {
    let Some(target_kb) = clamp_image_kb(max_image_kb) else {
        return (dyn_img, false);
    };
    let max_bytes = (target_kb as usize) * 1024;
    let target_edge = target_max_edge_for_kb(target_kb);
    let (w, h) = dyn_img.dimensions();

    if encoded_bytes_len <= max_bytes && w.max(h) <= target_edge {
        return (dyn_img, false);
    }

    let mut was_resized = false;
    if w.max(h) > target_edge {
        dyn_img = dyn_img.resize(target_edge, target_edge, FilterType::Triangle);
        was_resized = true;
    }

    // If re-encoding still exceeds target_kb (e.g. slider was lowered on PC after capture),
    // proportionally shrink dimensions down toward the 320px floor until JPEG fits.
    let mut edge = dyn_img.dimensions().0.max(dyn_img.dimensions().1);
    while edge > MIN_RESIZE_EDGE && encode_jpeg_len(&dyn_img, 65) > max_bytes {
        let next_edge = ((edge as f32) * 0.8).round() as u32;
        let bounded_next = next_edge.clamp(MIN_RESIZE_EDGE, edge - 1);
        dyn_img = dyn_img.resize(bounded_next, bounded_next, FilterType::Triangle);
        edge = dyn_img.dimensions().0.max(dyn_img.dimensions().1);
        was_resized = true;
    }

    (dyn_img, was_resized)
}

pub fn documents_lanclip_dir() -> Result<PathBuf> {
    unsafe {
        if let Ok(pwstr) = SHGetKnownFolderPath(&FOLDERID_Documents, KF_FLAG_CREATE, None) {
            let resolved = pwstr.to_string().ok();
            CoTaskMemFree(Some(pwstr.0 as *const _));
            if let Some(docs_path) = resolved {
                if !docs_path.is_empty() {
                    return Ok(PathBuf::from(docs_path).join("LanClip"));
                }
            }
        }
    }
    let profile = std::env::var_os("USERPROFILE")
        .map(PathBuf::from)
        .ok_or_else(|| anyhow!("USERPROFILE environment variable is not set"))?;
    Ok(profile.join("Documents").join("LanClip"))
}

fn local_timestamp_stem() -> String {
    let st = unsafe { GetLocalTime() };
    format!(
        "LanClip_{:04}{:02}{:02}_{:02}{:02}{:02}_{:03}",
        st.wYear, st.wMonth, st.wDay, st.wHour, st.wMinute, st.wSecond, st.wMilliseconds
    )
}

pub fn save_validated_image_to_dir(
    dir: &Path,
    encoded: &[u8],
    format: ImageFormat,
    sized: &DynamicImage,
    was_resized: bool,
) -> Result<PathBuf> {
    std::fs::create_dir_all(dir)
        .with_context(|| format!("Failed to create directory {}", dir.display()))?;

    let (ext, bytes_to_write): (&str, Vec<u8>) = if !was_resized {
        let ext = match format {
            ImageFormat::WebP => "webp",
            _ => "jpg",
        };
        (ext, encoded.to_vec())
    } else {
        let rgb = sized.to_rgb8();
        let mut out = Vec::with_capacity(64 * 1024);
        let mut enc = JpegEncoder::new_with_quality(&mut out, 88);
        enc.encode_image(&rgb)
            .map_err(|e| anyhow!("JPEG encode for file save failed: {e}"))?;
        ("jpg", out)
    };

    let stem = local_timestamp_stem();
    for suffix in 0u32..1000u32 {
        let filename = if suffix == 0 {
            format!("{stem}.{ext}")
        } else {
            format!("{stem}_{suffix}.{ext}")
        };
        let path = dir.join(filename);
        match OpenOptions::new().write(true).create_new(true).open(&path) {
            Ok(mut file) => {
                file.write_all(&bytes_to_write)
                    .with_context(|| format!("Failed to write {}", path.display()))?;
                return Ok(path);
            }
            Err(err) if err.kind() == std::io::ErrorKind::AlreadyExists => continue,
            Err(err) => {
                return Err(err).with_context(|| format!("Failed to create {}", path.display()));
            }
        }
    }

    Err(anyhow!("Could not allocate unique filename in {}", dir.display()))
}

struct ClipboardGuard;

impl Drop for ClipboardGuard {
    fn drop(&mut self) {
        unsafe {
            let _ = CloseClipboard();
        }
    }
}

/// Decodes JPEG or WebP bytes under strict memory/dimension limits, optionally enforces the
/// configured max image size budget, optionally saves to Documents\LanClip, composites alpha onto
/// opaque white (#FFFFFF), and builds a bottom-up Win32 CF_DIB buffer.
pub fn decode_and_process_image(
    encoded: &[u8],
    format: ImageFormat,
    max_image_kb: Option<u32>,
    save_to_documents: bool,
) -> Result<(Vec<u8>, Option<PathBuf>), AppError> {
    let mut limits = Limits::default();
    limits.max_image_width = Some(MAX_IMAGE_DIM);
    limits.max_image_height = Some(MAX_IMAGE_DIM);
    limits.max_alloc = Some(MAX_DECODE_ALLOC_BYTES);

    let mut reader = ImageReader::with_format(Cursor::new(encoded), format);
    reader.limits(limits);
    let dyn_img = reader
        .decode()
        .map_err(|e| AppError::InvalidImage(format!("Image decode failed: {e}")))?;

    let (sized, was_resized) = apply_image_size_budget(dyn_img, encoded.len(), max_image_kb);
    let saved_path = if save_to_documents {
        match documents_lanclip_dir()
            .and_then(|dir| save_validated_image_to_dir(&dir, encoded, format, &sized, was_resized))
        {
            Ok(path) => Some(path),
            Err(err) => {
                tracing::warn!(error = %err, "Failed to save image to Documents\\LanClip");
                None
            }
        }
    } else {
        None
    };

    let rgba = sized.to_rgba8();
    let (width, height) = rgba.dimensions();
    if width == 0 || height == 0 || width > MAX_IMAGE_DIM || height > MAX_IMAGE_DIM {
        return Err(AppError::InvalidImage("Image dimensions out of allowed bounds".into()));
    }

    let stride = ((width as usize) * 3 + 3) & !3;
    let pixel_bytes_len = stride
        .checked_mul(height as usize)
        .ok_or_else(|| AppError::InvalidImage("DIB pixel size overflow".into()))?;
    let header_size = std::mem::size_of::<BITMAPINFOHEADER>();
    debug_assert_eq!(header_size, 40);

    let header = BITMAPINFOHEADER {
        biSize: header_size as u32,
        biWidth: width as i32,
        biHeight: height as i32, // Positive height = bottom-up DIB scanline order
        biPlanes: 1,
        biBitCount: 24,
        biCompression: BI_RGB.0,
        biSizeImage: pixel_bytes_len as u32,
        biXPelsPerMeter: 0,
        biYPelsPerMeter: 0,
        biClrUsed: 0,
        biClrImportant: 0,
    };

    let mut dib = vec![0u8; header_size + pixel_bytes_len];
    unsafe {
        std::ptr::copy_nonoverlapping(
            &header as *const BITMAPINFOHEADER as *const u8,
            dib.as_mut_ptr(),
            header_size,
        );
    }

    let src = rgba.as_raw();
    let dst_pixels = &mut dib[header_size..];

    // Write rows bottom-up (y = height - 1 down to 0) in BGR order with 4-byte row padding.
    for row_idx in 0..height as usize {
        let src_y = (height as usize) - 1 - row_idx;
        let src_row_start = src_y * (width as usize) * 4;
        let dst_row_start = row_idx * stride;

        for x in 0..width as usize {
            let sp = src_row_start + x * 4;
            let r = src[sp] as u16;
            let g = src[sp + 1] as u16;
            let b = src[sp + 2] as u16;
            let a = src[sp + 3] as u16;

            let (out_r, out_g, out_b) = if a == 255 {
                (r as u8, g as u8, b as u8)
            } else if a == 0 {
                (255u8, 255u8, 255u8)
            } else {
                let inv = 255 - a;
                (
                    ((r * a + 255 * inv) / 255) as u8,
                    ((g * a + 255 * inv) / 255) as u8,
                    ((b * a + 255 * inv) / 255) as u8,
                )
            };

            let dp = dst_row_start + x * 3;
            dst_pixels[dp] = out_b;
            dst_pixels[dp + 1] = out_g;
            dst_pixels[dp + 2] = out_r;
        }
    }

    Ok((dib, saved_path))
}

#[allow(dead_code)]
pub fn decode_to_dib_bytes(
    encoded: &[u8],
    format: ImageFormat,
    max_image_kb: Option<u32>,
) -> Result<Vec<u8>, AppError> {
    decode_and_process_image(encoded, format, max_image_kb, false).map(|(dib, _)| dib)
}

pub fn encode_utf16_nul(text: &str) -> Vec<u8> {
    let mut out = Vec::with_capacity((text.len() + 1) * 2);
    for unit in text.chars().filter(|&c| c != '\0').flat_map(|c| {
        let mut buf = [0u16; 2];
        c.encode_utf16(&mut buf).to_vec()
    }) {
        out.extend_from_slice(&unit.to_le_bytes());
    }
    out.extend_from_slice(&0u16.to_le_bytes());
    out
}

unsafe fn alloc_global_bytes(bytes: &[u8]) -> Result<HGLOBAL> {
    let h_mem = GlobalAlloc(GMEM_MOVEABLE, bytes.len())
        .map_err(|e| anyhow!("GlobalAlloc failed: {e}"))?;
    let locked = GlobalLock(h_mem);
    if locked.is_null() {
        let _ = GlobalFree(HGLOBAL(h_mem.0));
        return Err(anyhow!("GlobalLock returned null"));
    }
    std::ptr::copy_nonoverlapping(bytes.as_ptr(), locked as *mut u8, bytes.len());
    let _ = GlobalUnlock(h_mem);
    Ok(h_mem)
}

unsafe fn open_clipboard_with_retry() -> Result<ClipboardGuard> {
    for attempt in 0..CLIPBOARD_OPEN_ATTEMPTS {
        if OpenClipboard(None).is_ok() {
            return Ok(ClipboardGuard);
        }
        if attempt + 1 < CLIPBOARD_OPEN_ATTEMPTS {
            std::thread::sleep(CLIPBOARD_RETRY_DELAY);
        }
    }
    Err(anyhow!("OpenClipboard failed after retries"))
}

pub fn write_dib_to_clipboard(dib_bytes: &[u8]) -> Result<()> {
    unsafe {
        let h_mem = alloc_global_bytes(dib_bytes)?;
        let _guard = match open_clipboard_with_retry() {
            Ok(g) => g,
            Err(e) => {
                let _ = GlobalFree(h_mem);
                return Err(e);
            }
        };
        if let Err(e) = EmptyClipboard() {
            let _ = GlobalFree(h_mem);
            return Err(anyhow!("EmptyClipboard failed: {e}"));
        }
        match SetClipboardData(CF_DIB.0 as u32, HANDLE(h_mem.0)) {
            Ok(_) => Ok(()),
            Err(e) => {
                let _ = GlobalFree(h_mem);
                Err(anyhow!("SetClipboardData(CF_DIB) failed: {e}"))
            }
        }
    }
}

pub fn write_text_to_clipboard(text: &str) -> Result<()> {
    let utf16_bytes = encode_utf16_nul(text);
    unsafe {
        let h_mem = alloc_global_bytes(&utf16_bytes)?;
        let _guard = match open_clipboard_with_retry() {
            Ok(g) => g,
            Err(e) => {
                let _ = GlobalFree(h_mem);
                return Err(e);
            }
        };
        if let Err(e) = EmptyClipboard() {
            let _ = GlobalFree(h_mem);
            return Err(anyhow!("EmptyClipboard failed: {e}"));
        }
        match SetClipboardData(CF_UNICODETEXT.0 as u32, HANDLE(h_mem.0)) {
            Ok(_) => Ok(()),
            Err(e) => {
                let _ = GlobalFree(h_mem);
                Err(anyhow!("SetClipboardData(CF_UNICODETEXT) failed: {e}"))
            }
        }
    }
}

/// Atomically writes both `CF_DIB` and `CF_UNICODETEXT` in one clipboard transaction.
/// Pre-allocates both buffers before opening the clipboard and tracks OS ownership independently.
pub fn write_dib_and_text_to_clipboard(dib_bytes: &[u8], text: &str) -> Result<()> {
    let utf16_bytes = encode_utf16_nul(text);
    unsafe {
        let h_dib = alloc_global_bytes(dib_bytes)?;
        let h_text = match alloc_global_bytes(&utf16_bytes) {
            Ok(h) => h,
            Err(e) => {
                let _ = GlobalFree(h_dib);
                return Err(e);
            }
        };

        let _guard = match open_clipboard_with_retry() {
            Ok(g) => g,
            Err(e) => {
                let _ = GlobalFree(h_dib);
                let _ = GlobalFree(h_text);
                return Err(e);
            }
        };

        if let Err(e) = EmptyClipboard() {
            let _ = GlobalFree(h_dib);
            let _ = GlobalFree(h_text);
            return Err(anyhow!("EmptyClipboard failed: {e}"));
        }

        let dib_owned = SetClipboardData(CF_DIB.0 as u32, HANDLE(h_dib.0)).is_ok();
        if !dib_owned {
            let _ = GlobalFree(h_dib);
            let _ = GlobalFree(h_text);
            return Err(anyhow!("SetClipboardData(CF_DIB) failed"));
        }

        let text_owned = SetClipboardData(CF_UNICODETEXT.0 as u32, HANDLE(h_text.0)).is_ok();
        if !text_owned {
            let _ = GlobalFree(h_text);
            return Err(anyhow!("SetClipboardData(CF_UNICODETEXT) failed"));
        }
        Ok(())
    }
}

/// Delivers both image and transcribed text:
/// - Copy Only: atomic dual-format (`CF_DIB` + `CF_UNICODETEXT`) clipboard transaction.
/// - Copy & Auto-Paste: pastes image first (`CF_DIB` + `Ctrl+V`), waits 350ms for Chromium/Electron
///   attachment, then pastes text (`CF_UNICODETEXT` + `Ctrl+V`). Falls back cleanly on UIPI block.
pub fn deliver_image_and_text(
    dib_bytes: &[u8],
    text: &str,
    auto_paste: bool,
) -> Result<(bool, Option<&'static str>)> {
    if !auto_paste {
        write_dib_and_text_to_clipboard(dib_bytes, text)?;
        return Ok((false, None));
    }

    write_dib_to_clipboard(dib_bytes)?;
    if let Err(err) = inject_ctrl_v_with_delay(DUAL_PASTE_SETTLE_DELAY) {
        tracing::warn!(error = %err, "Pass-1 image Ctrl+V failed; falling back to dual clipboard copy");
        let _ = write_dib_and_text_to_clipboard(dib_bytes, text);
        return Ok((false, Some("Auto-paste blocked — image & text copied")));
    }

    std::thread::sleep(INTER_PASTE_DELAY);
    write_text_to_clipboard(text)?;
    if let Err(err) = inject_ctrl_v_with_delay(DUAL_PASTE_SETTLE_DELAY) {
        tracing::warn!(error = %err, "Pass-2 text Ctrl+V failed; leaving text on clipboard");
        return Ok((true, Some("Image pasted — press Ctrl+V for text")));
    }

    Ok((true, None))
}

fn keyboard_input(vk: VIRTUAL_KEY, flags: KEYBD_EVENT_FLAGS) -> INPUT {
    INPUT {
        r#type: INPUT_KEYBOARD,
        Anonymous: INPUT_0 {
            ki: KEYBDINPUT {
                wVk: vk,
                wScan: 0,
                dwFlags: flags,
                time: 0,
                dwExtraInfo: 0,
            },
        },
    }
}

/// Waits for browser/Electron clipboard consumers to settle, releases stuck modifiers,
/// and dispatches an atomic 4-event Ctrl+V sequence via Win32 SendInput.
pub fn inject_ctrl_v() -> Result<()> {
    inject_ctrl_v_with_delay(PASTE_SETTLE_DELAY)
}

pub fn inject_ctrl_v_with_delay(settle_delay: Duration) -> Result<()> {
    std::thread::sleep(settle_delay);

    let mut events: Vec<INPUT> = Vec::with_capacity(8);
    unsafe {
        for vk in [VK_SHIFT, VK_MENU, VK_LWIN, VK_RWIN] {
            if (GetAsyncKeyState(vk.0 as i32) as u16 & 0x8000) != 0 {
                events.push(keyboard_input(vk, KEYEVENTF_KEYUP));
            }
        }
        const VK_V: VIRTUAL_KEY = VIRTUAL_KEY(0x56);
        events.push(keyboard_input(VK_CONTROL, KEYBD_EVENT_FLAGS(0)));
        events.push(keyboard_input(VK_V, KEYBD_EVENT_FLAGS(0)));
        events.push(keyboard_input(VK_V, KEYEVENTF_KEYUP));
        events.push(keyboard_input(VK_CONTROL, KEYEVENTF_KEYUP));

        let sent = SendInput(&events, std::mem::size_of::<INPUT>() as i32);
        if sent as usize != events.len() {
            return Err(anyhow!(
                "SendInput sent {sent} of {} events (possible UIPI block)",
                events.len()
            ));
        }
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;
    use image::{ImageBuffer, Rgba};

    #[test]
    fn dib_header_and_alpha_compositing_and_stride() {
        // 3x2 RGBA image -> stride for 3px 24bpp = (9 + 3) & !3 = 12 bytes
        let mut img: ImageBuffer<Rgba<u8>, Vec<u8>> = ImageBuffer::new(3, 2);
        // Top row (y=0): pure transparent pixel -> should become white (255,255,255)
        img.put_pixel(0, 0, Rgba([0, 0, 0, 0]));
        img.put_pixel(1, 0, Rgba([255, 0, 0, 255]));
        img.put_pixel(2, 0, Rgba([0, 255, 0, 255]));
        // Bottom row (y=1): blue opaque
        img.put_pixel(0, 1, Rgba([0, 0, 255, 255]));
        img.put_pixel(1, 1, Rgba([0, 0, 255, 255]));
        img.put_pixel(2, 1, Rgba([0, 0, 255, 255]));

        let mut webp_buf = Vec::new();
        img.write_to(&mut Cursor::new(&mut webp_buf), ImageFormat::WebP)
            .unwrap();

        let dib = decode_to_dib_bytes(&webp_buf, ImageFormat::WebP, None).unwrap();
        // Starts directly with 40-byte BITMAPINFOHEADER (no 14-byte BITMAPFILEHEADER)
        assert_eq!(u32::from_le_bytes(dib[0..4].try_into().unwrap()), 40);
        assert_eq!(i32::from_le_bytes(dib[4..8].try_into().unwrap()), 3);
        assert_eq!(i32::from_le_bytes(dib[8..12].try_into().unwrap()), 2);
        assert_eq!(u16::from_le_bytes(dib[14..16].try_into().unwrap()), 24);
        assert_eq!(u32::from_le_bytes(dib[20..24].try_into().unwrap()), 24); // 2 rows * 12B stride
        assert_eq!(dib.len(), 40 + 24);

        // Row 0 in bottom-up DIB is src y=1 (blue -> BGR [255, 0, 0])
        assert_eq!(&dib[40..43], &[255, 0, 0]);
        // Row 1 in bottom-up DIB is src y=0; x=0 was transparent -> BGR white [255, 255, 255]
        assert_eq!(&dib[52..55], &[255, 255, 255]);
    }

    #[test]
    fn downscales_oversized_image_when_max_kb_budget_is_set() {
        let mut img: ImageBuffer<Rgba<u8>, Vec<u8>> = ImageBuffer::new(1600, 1200);
        for (x, y, px) in img.enumerate_pixels_mut() {
            *px = Rgba([((x * 7) % 256) as u8, ((y * 13) % 256) as u8, ((x ^ y) % 256) as u8, 255]);
        }
        let mut jpg_buf = Vec::new();
        DynamicImage::ImageRgba8(img)
            .to_rgb8()
            .write_to(&mut Cursor::new(&mut jpg_buf), ImageFormat::Jpeg)
            .unwrap();

        let dib_orig = decode_to_dib_bytes(&jpg_buf, ImageFormat::Jpeg, None).unwrap();
        assert_eq!(i32::from_le_bytes(dib_orig[4..8].try_into().unwrap()), 1600);

        let dib_50kb = decode_to_dib_bytes(&jpg_buf, ImageFormat::Jpeg, Some(50)).unwrap();
        let w = i32::from_le_bytes(dib_50kb[4..8].try_into().unwrap());
        let h = i32::from_le_bytes(dib_50kb[8..12].try_into().unwrap());
        assert!(w <= 720 && h <= 720);
        assert!(dib_50kb.len() < dib_orig.len() / 4);
    }

    #[test]
    fn saves_unique_image_files_into_target_directory() {
        let dir = std::env::temp_dir().join(format!(
            "lanclip_save_test_{}",
            std::process::id()
        ));
        let _ = std::fs::remove_dir_all(&dir);

        let img: ImageBuffer<Rgba<u8>, Vec<u8>> = ImageBuffer::from_pixel(16, 16, Rgba([10, 20, 30, 255]));
        let dyn_img = DynamicImage::ImageRgba8(img);
        let mut jpg_buf = Vec::new();
        dyn_img
            .to_rgb8()
            .write_to(&mut Cursor::new(&mut jpg_buf), ImageFormat::Jpeg)
            .unwrap();

        let p1 = save_validated_image_to_dir(&dir, &jpg_buf, ImageFormat::Jpeg, &dyn_img, false).unwrap();
        let p2 = save_validated_image_to_dir(&dir, &jpg_buf, ImageFormat::Jpeg, &dyn_img, true).unwrap();
        assert_ne!(p1, p2);
        assert!(p1.exists() && p2.exists());
        assert_eq!(p1.extension().and_then(|e| e.to_str()), Some("jpg"));
        assert_eq!(p2.extension().and_then(|e| e.to_str()), Some("jpg"));

        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn encodes_utf16_nul_strips_embedded_nul_and_preserves_emoji() {
        let bytes = encode_utf16_nul("Hi\0😀");
        let units: Vec<u16> = bytes
            .chunks_exact(2)
            .map(|c| u16::from_le_bytes([c[0], c[1]]))
            .collect();
        // 'H', 'i', surrogate pair for U+1F600, terminating 0
        assert_eq!(units, vec![0x0048, 0x0069, 0xD83D, 0xDE00, 0x0000]);

        assert_eq!(encode_utf16_nul(""), vec![0u8, 0u8]);
    }
}
