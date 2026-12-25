use std::borrow::Cow;
use std::fs::OpenOptions;
use std::io::{Cursor, Write};
use std::path::{Path, PathBuf};
use std::time::Duration;

use anyhow::{anyhow, Context, Result};
use image::codecs::jpeg::JpegEncoder;
use image::imageops::FilterType;
use image::{
    DynamicImage, GenericImageView, ImageFormat, ImageReader, Limits, RgbImage, RgbaImage,
};
use windows::core::{w, PCWSTR};
use windows::Win32::Foundation::{
    CloseHandle, GlobalFree, ERROR_ACCESS_DENIED, HANDLE, HGLOBAL, HWND,
};
use windows::Win32::Graphics::Gdi::{BITMAPINFOHEADER, BI_RGB};
use windows::Win32::Security::{
    GetSidSubAuthority, GetSidSubAuthorityCount, GetTokenInformation, TokenIntegrityLevel,
    TOKEN_MANDATORY_LABEL, TOKEN_QUERY,
};
use windows::Win32::System::Com::CoTaskMemFree;
use windows::Win32::System::DataExchange::{
    CloseClipboard, EmptyClipboard, OpenClipboard, RegisterClipboardFormatW, SetClipboardData,
};
use windows::Win32::System::Memory::{
    GlobalAlloc, GlobalLock, GlobalUnlock, GMEM_MOVEABLE, GMEM_ZEROINIT,
};
use windows::Win32::System::Ole::{CF_DIB, CF_UNICODETEXT};
use windows::Win32::System::SystemInformation::GetLocalTime;
use windows::Win32::System::Threading::{
    GetCurrentProcess, OpenProcess, OpenProcessToken, PROCESS_QUERY_LIMITED_INFORMATION,
};
use windows::Win32::UI::Input::KeyboardAndMouse::{
    GetAsyncKeyState, SendInput, INPUT, INPUT_0, INPUT_KEYBOARD, KEYBDINPUT, KEYBD_EVENT_FLAGS,
    KEYEVENTF_KEYUP, VIRTUAL_KEY, VK_CONTROL, VK_LWIN, VK_MENU, VK_RWIN, VK_SHIFT,
};
use windows::Win32::UI::Shell::{FOLDERID_Documents, SHGetKnownFolderPath, KF_FLAG_CREATE};
use windows::Win32::UI::WindowsAndMessaging::{
    CreateWindowExW, DestroyWindow, GetForegroundWindow, GetWindowThreadProcessId, HWND_MESSAGE,
    WINDOW_EX_STYLE, WINDOW_STYLE,
};

use zeroize::{Zeroize, Zeroizing};

use crate::error::AppError;
use crate::state::clamp_image_kb;

const MAX_IMAGE_DIM: u32 = 4096;
const MIN_RESIZE_EDGE: u32 = 320;
// 4096x4096 RGBA alone is 64 MiB; 128 MiB leaves clean headroom for decoder scratch buffers.
const MAX_DECODE_ALLOC_BYTES: u64 = 128 * 1024 * 1024;

/// How long to wait while another program holds the clipboard.
#[derive(Clone, Copy)]
pub enum Patience {
    /// For the tray thread, which must not freeze.
    Quick,
    /// For deliveries: about one second in total.
    Delivery,
}

impl Patience {
    fn waits_ms(self) -> &'static [u64] {
        match self {
            Self::Quick => &[10, 10, 10, 10],
            Self::Delivery => &[10, 20, 40, 80, 160, 320, 370],
        }
    }
}

pub fn target_max_edge_for_kb(max_kb: u32) -> u32 {
    let clamped = max_kb.clamp(50, 2900);
    720 + ((clamped - 50) * (2048 - 720)) / (2900 - 50)
}

fn encode_jpeg_len(img: &DynamicImage, quality: u8) -> usize {
    let rgb = match img.as_rgb8() {
        Some(rgb) => Cow::Borrowed(rgb),
        None => Cow::Owned(img.to_rgb8()),
    };
    let mut out = Vec::with_capacity(256 * 1024);
    let mut enc = JpegEncoder::new_with_quality(&mut out, quality);
    if enc.encode_image(&*rgb).is_ok() {
        out.len()
    } else {
        usize::MAX
    }
}

/// Shrinks the picture until it fits the size limit. Every size is made from the original, so
/// repeated steps do not blur it. Returns whether it was resized.
fn apply_image_size_budget(
    original: DynamicImage,
    encoded_bytes_len: usize,
    max_image_kb: Option<u32>,
) -> (DynamicImage, bool) {
    let Some(target_kb) = clamp_image_kb(max_image_kb) else {
        return (original, false);
    };
    let max_bytes = (target_kb as usize) * 1024;
    let target_edge = target_max_edge_for_kb(target_kb);
    let longest = |img: &DynamicImage| img.width().max(img.height());

    let mut edge = longest(&original);
    if encoded_bytes_len <= max_bytes && edge <= target_edge {
        return (original, false);
    }
    let shrink = |edge: u32| original.resize(edge, edge, FilterType::Triangle);
    let mut resized = None;
    if edge > target_edge {
        edge = target_edge;
        resized = Some(shrink(edge));
    }

    // The slider may have been lowered after the phone encoded the photo.
    while edge > MIN_RESIZE_EDGE {
        let len = encode_jpeg_len(resized.as_ref().unwrap_or(&original), 65);
        if len <= max_bytes {
            break;
        }
        // File size follows the pixel count, so its square root gives the edge. Aim slightly low.
        let scale = (max_bytes as f64 / len as f64).sqrt() * 0.97;
        let next = (f64::from(edge) * scale.clamp(0.5, 0.95)).round() as u32;
        edge = next.clamp(MIN_RESIZE_EDGE, edge - 1);
        resized = Some(shrink(edge));
    }
    match resized {
        Some(img) => (img, true),
        None => (original, false),
    }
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

    Err(anyhow!(
        "Could not allocate unique filename in {}",
        dir.display()
    ))
}

/// Owns the open clipboard. Windows wants a real owner window, and it must belong to this thread.
struct ClipboardGuard {
    owner: Option<HWND>,
}

impl ClipboardGuard {
    fn open(patience: Patience) -> Result<Self, AppError> {
        unsafe {
            let owner = CreateWindowExW(
                WINDOW_EX_STYLE(0),
                w!("STATIC"),
                PCWSTR::null(),
                WINDOW_STYLE(0),
                0,
                0,
                0,
                0,
                HWND_MESSAGE,
                None,
                None,
                None,
            )
            .inspect_err(|e| tracing::warn!(error = %e, "Opening the clipboard without an owner"))
            .ok();
            let open = || OpenClipboard(owner.unwrap_or_default()).is_ok();
            let opened = open()
                || patience.waits_ms().iter().any(|&wait| {
                    std::thread::sleep(Duration::from_millis(wait));
                    open()
                });
            if opened {
                return Ok(Self { owner });
            }
            if let Some(owner) = owner {
                let _ = DestroyWindow(owner);
            }
            Err(AppError::ClipboardBusy)
        }
    }
}

impl Drop for ClipboardGuard {
    fn drop(&mut self) {
        unsafe {
            let _ = CloseClipboard();
            if let Some(owner) = self.owner {
                let _ = DestroyWindow(owner);
            }
        }
    }
}

enum Pixels {
    Rgb(RgbImage),
    /// Drawn over white, because CF_DIB has no transparency here.
    Rgba(RgbaImage),
}

/// A decoded picture that is written as a bottom-up 24-bit CF_DIB straight into its destination.
pub struct Dib {
    pixels: Pixels,
    width: usize,
    height: usize,
}

impl Drop for Dib {
    fn drop(&mut self) {
        match &mut self.pixels {
            Pixels::Rgb(img) => std::mem::take(img).into_raw().zeroize(),
            Pixels::Rgba(img) => std::mem::take(img).into_raw().zeroize(),
        }
    }
}

impl Dib {
    const HEADER_LEN: usize = std::mem::size_of::<BITMAPINFOHEADER>();

    fn new(img: DynamicImage) -> Result<Self, AppError> {
        let (width, height) = img.dimensions();
        if width == 0 || height == 0 || width > MAX_IMAGE_DIM || height > MAX_IMAGE_DIM {
            return Err(AppError::InvalidImage(
                "Image dimensions out of allowed bounds".into(),
            ));
        }
        let pixels = if img.color().has_alpha() {
            Pixels::Rgba(img.into_rgba8())
        } else {
            Pixels::Rgb(img.into_rgb8())
        };
        Ok(Self {
            pixels,
            width: width as usize,
            height: height as usize,
        })
    }

    /// Rows are padded to a multiple of four bytes.
    fn stride(&self) -> usize {
        (self.width * 3 + 3) & !3
    }

    pub fn byte_len(&self) -> usize {
        Self::HEADER_LEN + self.stride() * self.height
    }

    /// `out` must be exactly [`Self::byte_len`] bytes.
    fn write_into(&self, out: &mut [u8]) {
        assert_eq!(out.len(), self.byte_len());
        let (header_bytes, body) = out.split_at_mut(Self::HEADER_LEN);
        let header = BITMAPINFOHEADER {
            biSize: Self::HEADER_LEN as u32,
            biWidth: self.width as i32,
            biHeight: self.height as i32, // Positive height = bottom-up DIB scanline order
            biPlanes: 1,
            biBitCount: 24,
            biCompression: BI_RGB.0,
            biSizeImage: body.len() as u32,
            ..Default::default()
        };
        // SAFETY: the header is plain data and both sides are HEADER_LEN bytes long.
        unsafe {
            std::ptr::copy_nonoverlapping(
                &header as *const BITMAPINFOHEADER as *const u8,
                header_bytes.as_mut_ptr(),
                Self::HEADER_LEN,
            );
        }

        let row_len = self.width * 3;
        let rows = body.chunks_exact_mut(self.stride()).rev();
        match &self.pixels {
            Pixels::Rgb(img) => {
                for (dst, src) in rows.zip(img.as_raw().chunks_exact(row_len)) {
                    let (dst, padding) = dst.split_at_mut(row_len);
                    for (d, s) in dst
                        .as_chunks_mut::<3>()
                        .0
                        .iter_mut()
                        .zip(src.as_chunks::<3>().0)
                    {
                        *d = [s[2], s[1], s[0]];
                    }
                    padding.fill(0);
                }
            }
            Pixels::Rgba(img) => {
                for (dst, src) in rows.zip(img.as_raw().chunks_exact(self.width * 4)) {
                    let (dst, padding) = dst.split_at_mut(row_len);
                    for (d, s) in dst
                        .as_chunks_mut::<3>()
                        .0
                        .iter_mut()
                        .zip(src.as_chunks::<4>().0)
                    {
                        let alpha = u16::from(s[3]);
                        let over_white =
                            |c: u8| ((u16::from(c) * alpha + 255 * (255 - alpha)) / 255) as u8;
                        *d = [over_white(s[2]), over_white(s[1]), over_white(s[0])];
                    }
                    padding.fill(0);
                }
            }
        }
    }
}

/// Decodes JPEG or WebP bytes under strict memory/dimension limits, optionally enforces the
/// configured max image size budget and optionally saves to Documents\LanClip.
pub fn decode_and_process_image(
    encoded: &[u8],
    format: ImageFormat,
    max_image_kb: Option<u32>,
    save_to_documents: bool,
) -> Result<(Dib, Option<PathBuf>), AppError> {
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
    Ok((Dib::new(sized)?, saved_path))
}

#[cfg(test)]
pub fn decode_to_dib_bytes(
    encoded: &[u8],
    format: ImageFormat,
    max_image_kb: Option<u32>,
) -> Result<Vec<u8>, AppError> {
    let (dib, _) = decode_and_process_image(encoded, format, max_image_kb, false)?;
    let mut out = vec![0xEE; dib.byte_len()];
    dib.write_into(&mut out);
    Ok(out)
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

/// One clipboard format's content.
enum ClipData<'a> {
    Image(&'a Dib),
    Bytes(Zeroizing<Vec<u8>>),
}

impl ClipData<'_> {
    fn byte_len(&self) -> usize {
        match self {
            Self::Image(dib) => dib.byte_len(),
            Self::Bytes(bytes) => bytes.len(),
        }
    }

    fn write_into(&self, out: &mut [u8]) {
        match self {
            Self::Image(dib) => dib.write_into(out),
            Self::Bytes(bytes) => out.copy_from_slice(bytes),
        }
    }
}

unsafe fn alloc_global(data: &ClipData) -> Result<HGLOBAL> {
    let len = data.byte_len();
    let h_mem = GlobalAlloc(GMEM_MOVEABLE | GMEM_ZEROINIT, len)
        .map_err(|e| anyhow!("GlobalAlloc failed: {e}"))?;
    let locked = GlobalLock(h_mem);
    if locked.is_null() {
        let _ = GlobalFree(HGLOBAL(h_mem.0));
        return Err(anyhow!("GlobalLock returned null"));
    }
    data.write_into(std::slice::from_raw_parts_mut(locked as *mut u8, len));
    let _ = GlobalUnlock(h_mem);
    Ok(h_mem)
}

/// Formats that keep an entry out of Win+V history, cloud sync and clipboard monitors.
/// The first two are read as a DWORD, where 0 means "no". The third only has to be present.
const PRIVACY_FORMATS: [PCWSTR; 3] = [
    w!("CanIncludeInClipboardHistory"),
    w!("CanUploadToCloudClipboard"),
    w!("ExcludeClipboardContentFromMonitorProcessing"),
];

/// Lists what to place on the clipboard. Privacy formats come first, so content is never
/// present without them.
fn clipboard_entries<'a>(
    dib: Option<&'a Dib>,
    text: Option<&str>,
    allow_history: bool,
) -> Result<Vec<(u32, ClipData<'a>)>> {
    let mut entries = Vec::with_capacity(5);
    if !allow_history {
        for name in PRIVACY_FORMATS {
            let id = unsafe { RegisterClipboardFormatW(name) };
            if id == 0 {
                return Err(anyhow!("Could not register a clipboard privacy format"));
            }
            entries.push((id, ClipData::Bytes(0u32.to_le_bytes().to_vec().into())));
        }
    }
    if let Some(dib) = dib {
        entries.push((CF_DIB.0 as u32, ClipData::Image(dib)));
    }
    if let Some(text) = text {
        entries.push((
            CF_UNICODETEXT.0 as u32,
            ClipData::Bytes(encode_utf16_nul(text).into()),
        ));
    }
    Ok(entries)
}

/// Replaces the clipboard in one transaction. If any format fails, the clipboard is left empty
/// rather than holding content without its privacy formats.
pub fn write_clipboard(
    dib: Option<&Dib>,
    text: Option<&str>,
    allow_history: bool,
    patience: Patience,
) -> Result<(), AppError> {
    let internal = |e: anyhow::Error| AppError::Internal(e.to_string());
    let entries = clipboard_entries(dib, text, allow_history).map_err(internal)?;
    let mut handles: Vec<(u32, HGLOBAL)> = Vec::with_capacity(entries.len());
    unsafe {
        let free = |handles: &[(u32, HGLOBAL)]| {
            for (_, handle) in handles {
                let _ = GlobalFree(*handle);
            }
        };
        for (format, data) in &entries {
            match alloc_global(data) {
                Ok(handle) => handles.push((*format, handle)),
                Err(e) => {
                    free(&handles);
                    return Err(internal(e));
                }
            }
        }
        let _guard = match ClipboardGuard::open(patience) {
            Ok(guard) => guard,
            Err(e) => {
                free(&handles);
                return Err(e);
            }
        };
        if let Err(e) = EmptyClipboard() {
            free(&handles);
            return Err(internal(anyhow!("EmptyClipboard failed: {e}")));
        }
        for (index, (format, handle)) in handles.iter().enumerate() {
            // On success Windows owns the memory; the rest is still ours to free.
            if let Err(e) = SetClipboardData(*format, HANDLE(handle.0)) {
                free(&handles[index..]);
                let _ = EmptyClipboard();
                return Err(internal(anyhow!("SetClipboardData({format}) failed: {e}")));
            }
        }
    }
    Ok(())
}

/// The window that would receive a paste, as a plain number so it can cross threads.
pub fn foreground_window() -> isize {
    unsafe { GetForegroundWindow().0 as isize }
}

/// Closes a process or token handle.
struct OwnedHandle(HANDLE);

impl Drop for OwnedHandle {
    fn drop(&mut self) {
        unsafe {
            let _ = CloseHandle(self.0);
        }
    }
}

unsafe fn integrity_level(process: HANDLE) -> windows::core::Result<u32> {
    let mut token = HANDLE::default();
    OpenProcessToken(process, TOKEN_QUERY, &mut token)?;
    let token = OwnedHandle(token);
    // u64 keeps the buffer aligned for the structure and the SID behind it.
    let mut buf = [0u64; 16];
    let mut len = 0;
    GetTokenInformation(
        token.0,
        TokenIntegrityLevel,
        Some(buf.as_mut_ptr().cast()),
        std::mem::size_of_val(&buf) as u32,
        &mut len,
    )?;
    let sid = (*buf.as_ptr().cast::<TOKEN_MANDATORY_LABEL>()).Label.Sid;
    let last = u32::from(*GetSidSubAuthorityCount(sid)).saturating_sub(1);
    Ok(*GetSidSubAuthority(sid, last))
}

/// True if the front window belongs to a program with more rights than LanClip. SendInput reports
/// success there although Windows drops the keys. Unknown errors count as "no".
pub fn foreground_is_elevated() -> bool {
    unsafe {
        let mut pid = 0;
        if GetWindowThreadProcessId(GetForegroundWindow(), Some(&mut pid)) == 0 {
            return false;
        }
        let theirs = OpenProcess(PROCESS_QUERY_LIMITED_INFORMATION, false, pid)
            .map(OwnedHandle)
            .and_then(|process| integrity_level(process.0));
        match theirs {
            Ok(theirs) => integrity_level(GetCurrentProcess()).is_ok_and(|own| theirs > own),
            Err(err) => err.code() == ERROR_ACCESS_DENIED.to_hresult(),
        }
    }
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

/// Releases stuck modifiers and sends one atomic Ctrl+V. The caller waits for clipboard readers to
/// settle and checks the live settings first.
pub fn send_ctrl_v() -> Result<()> {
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
            *px = Rgba([
                ((x * 7) % 256) as u8,
                ((y * 13) % 256) as u8,
                ((x ^ y) % 256) as u8,
                255,
            ]);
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
        let dir = std::env::temp_dir().join(format!("lanclip_save_test_{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&dir);

        let img: ImageBuffer<Rgba<u8>, Vec<u8>> =
            ImageBuffer::from_pixel(16, 16, Rgba([10, 20, 30, 255]));
        let dyn_img = DynamicImage::ImageRgba8(img);
        let mut jpg_buf = Vec::new();
        dyn_img
            .to_rgb8()
            .write_to(&mut Cursor::new(&mut jpg_buf), ImageFormat::Jpeg)
            .unwrap();

        let p1 = save_validated_image_to_dir(&dir, &jpg_buf, ImageFormat::Jpeg, &dyn_img, false)
            .unwrap();
        let p2 =
            save_validated_image_to_dir(&dir, &jpg_buf, ImageFormat::Jpeg, &dyn_img, true).unwrap();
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
            .as_chunks::<2>()
            .0
            .iter()
            .map(|c| u16::from_le_bytes(*c))
            .collect();
        // 'H', 'i', surrogate pair for U+1F600, terminating 0
        assert_eq!(units, vec![0x0048, 0x0069, 0xD83D, 0xDE00, 0x0000]);

        assert_eq!(encode_utf16_nul(""), vec![0u8, 0u8]);
    }

    #[test]
    #[ignore = "replaces the real clipboard; run with -- --ignored"]
    fn a_busy_clipboard_is_waited_for_and_then_reported() {
        let hold = |ms: u64| {
            let (ready_tx, ready_rx) = std::sync::mpsc::channel();
            let holder = std::thread::spawn(move || {
                let _guard = ClipboardGuard::open(Patience::Delivery).unwrap();
                ready_tx.send(()).unwrap();
                std::thread::sleep(Duration::from_millis(ms));
            });
            ready_rx.recv().unwrap();
            holder
        };
        let holder = hold(500);
        write_clipboard(None, Some("waited"), false, Patience::Delivery).unwrap();
        holder.join().unwrap();

        let holder = hold(2500);
        let result = write_clipboard(None, Some("late"), false, Patience::Delivery);
        assert!(matches!(result, Err(AppError::ClipboardBusy)));
        holder.join().unwrap();
    }

    #[test]
    fn a_process_can_read_its_own_integrity_level() {
        // Low is 0x1000 and system is 0x4000.
        let level = unsafe { integrity_level(GetCurrentProcess()) }.unwrap();
        assert!((0x1000..=0x4000).contains(&level), "{level:#x}");
    }

    #[test]
    fn privacy_formats_come_first_and_are_skipped_only_when_history_is_allowed() {
        let dib = Dib::new(DynamicImage::new_rgb8(2, 2)).unwrap();
        let private = clipboard_entries(Some(&dib), Some("note"), false).unwrap();
        assert_eq!(private.len(), 5);
        // Registered formats have ids from 0xC000 upwards.
        assert!(private[..3]
            .iter()
            .all(|(id, data)| *id >= 0xC000
                && matches!(data, ClipData::Bytes(b) if b[..] == [0u8; 4])));
        assert_eq!(private[3].0, CF_DIB.0 as u32);
        assert_eq!(private[4].0, CF_UNICODETEXT.0 as u32);

        let shared = clipboard_entries(Some(&dib), None, true).unwrap();
        assert_eq!(shared.len(), 1);
        assert_eq!(shared[0].0, CF_DIB.0 as u32);
    }

    /// The conversion used before the direct RGB path, kept to prove the output is unchanged.
    fn reference_dib(img: &DynamicImage) -> Vec<u8> {
        let rgba = img.to_rgba8();
        let (w, h) = (rgba.width() as usize, rgba.height() as usize);
        let stride = (w * 3 + 3) & !3;
        let mut out = vec![0u8; stride * h];
        for (x, y, px) in rgba.enumerate_pixels() {
            let a = px[3] as u16;
            let mix = |c: u8| ((c as u16 * a + 255 * (255 - a)) / 255) as u8;
            let at = (h - 1 - y as usize) * stride + x as usize * 3;
            out[at..at + 3].copy_from_slice(&[mix(px[2]), mix(px[1]), mix(px[0])]);
        }
        out
    }

    #[test]
    fn direct_conversion_matches_the_previous_output_byte_for_byte() {
        // Widths 5 to 8 cover every row padding.
        for width in 5..9 {
            let rgb = DynamicImage::ImageRgb8(photo(width, 7));
            let mut rgba = rgb.to_rgba8();
            for (i, px) in rgba.pixels_mut().enumerate() {
                px[3] = (i * 37 % 256) as u8;
            }
            for img in [
                rgb.clone(),
                DynamicImage::ImageLuma8(rgb.to_luma8()),
                DynamicImage::ImageRgba8(rgba),
            ] {
                let dib = Dib::new(img.clone()).unwrap();
                let mut out = vec![0xEE; dib.byte_len()];
                dib.write_into(&mut out);
                assert_eq!(out[40..], reference_dib(&img)[..], "width {width}");
            }
        }
    }

    #[test]
    fn size_limit_is_met_without_shrinking_far_below_it() {
        let mut jpg = Vec::new();
        JpegEncoder::new_with_quality(&mut jpg, 90)
            .encode_image(&photo(1600, 1200))
            .unwrap();
        let img = image::load_from_memory(&jpg).unwrap();
        for kb in [60, 100, 150] {
            let (sized, _) = apply_image_size_budget(img.clone(), jpg.len(), Some(kb));
            let len = encode_jpeg_len(&sized, 65);
            assert!(len <= kb as usize * 1024, "{kb} KB: {len}");
            let at_limit = sized.width() == target_max_edge_for_kb(kb);
            assert!(
                at_limit || len > kb as usize * 1024 * 7 / 10,
                "{kb} KB: {len}"
            );
        }
    }
    /// A photo-like picture: smooth areas with some fine detail.
    fn photo(width: u32, height: u32) -> image::RgbImage {
        let mut noise = 0x2545_F491u32;
        ImageBuffer::from_fn(width, height, |x, y| {
            noise ^= noise << 13;
            noise ^= noise >> 17;
            noise ^= noise << 5;
            let grain = (noise % 24) as f32;
            let wave = |a: f32, b: f32| {
                ((a / 190.0).sin() * (b / 140.0).cos() * 100.0 + 116.0 + grain) as u8
            };
            image::Rgb([
                wave(x as f32, y as f32),
                wave(y as f32, x as f32),
                wave((x + y) as f32, x as f32),
            ])
        })
    }

    /// `cargo test --release bench_image -- --ignored --nocapture`
    #[test]
    #[ignore = "benchmark"]
    fn bench_image_pipeline() {
        for (name, width, height) in [("12 MP", 4000, 3000), ("4096x4096", 4096, 4096)] {
            let mut jpg = Vec::new();
            JpegEncoder::new_with_quality(&mut jpg, 85)
                .encode_image(&photo(width, height))
                .unwrap();
            for budget in [None, Some(1000), Some(100)] {
                let mut runs: Vec<f64> = (0..7)
                    .map(|_| {
                        let started = std::time::Instant::now();
                        let (dib, _) =
                            decode_and_process_image(&jpg, ImageFormat::Jpeg, budget, false)
                                .unwrap();
                        // Writing into global memory is part of every delivery.
                        let handle = unsafe { alloc_global(&ClipData::Image(&dib)).unwrap() };
                        let elapsed = started.elapsed().as_secs_f64() * 1000.0;
                        unsafe {
                            let _ = GlobalFree(handle);
                        }
                        elapsed
                    })
                    .collect();
                runs.sort_by(f64::total_cmp);
                println!(
                    "BENCH {name} {} KB budget {budget:?}: median {:.0} ms, best {:.0} ms",
                    jpg.len() / 1024,
                    runs[3],
                    runs[0]
                );
            }
        }
    }
}
