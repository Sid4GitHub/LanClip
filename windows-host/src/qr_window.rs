use std::sync::Once;

use anyhow::{anyhow, Result};
use qrcode::{Color, EcLevel, QrCode};
use windows::core::{w, PCWSTR};
use windows::Win32::Foundation::{COLORREF, HWND, LPARAM, LRESULT, RECT, WPARAM};
use windows::Win32::Graphics::Gdi::{
    BeginPaint, BitBlt, CreateCompatibleBitmap, CreateCompatibleDC, CreateSolidBrush, DeleteDC,
    DeleteObject, DrawTextW, EndPaint, FillRect, GetCurrentObject, InvalidateRect, SelectObject,
    SetBkMode, SetTextColor, StretchDIBits, BITMAPINFO, BITMAPINFOHEADER, BI_RGB, DIB_RGB_COLORS,
    DT_CENTER, DT_SINGLELINE, DT_VCENTER, OBJ_FONT, PAINTSTRUCT, SRCCOPY, TRANSPARENT,
};
use windows::Win32::System::LibraryLoader::GetModuleHandleW;
use windows::Win32::UI::WindowsAndMessaging::{
    AdjustWindowRectEx, CreateWindowExW, DefWindowProcW, DestroyWindow, GetClientRect,
    GetSystemMetrics, GetWindowLongPtrW, KillTimer, LoadCursorW, RegisterClassW, SetTimer,
    SetWindowLongPtrW, ShowWindow, CREATESTRUCTW, CW_USEDEFAULT, GWLP_USERDATA, IDC_ARROW,
    SM_CXSCREEN, SM_CYSCREEN, SW_SHOWNOACTIVATE, WM_CLOSE, WM_CREATE, WM_DESTROY, WM_ERASEBKGND,
    WM_NCDESTROY, WM_PAINT, WM_TIMER, WNDCLASSW, WS_CAPTION, WS_EX_NOACTIVATE, WS_EX_TOPMOST,
    WS_POPUP, WS_SYSMENU,
};

const TIMER_ID_TTL: usize = 1;
const QUIET_MODULES: usize = 4;
const HEADER_HEIGHT_PX: i32 = 44;
const FOOTER_HEIGHT_PX: i32 = 38;
const OUTER_PAD_PX: i32 = 16;

struct QrWindowState {
    qr_pixels_bgra: Vec<u8>,
    qr_size_px: i32,
    header_text: String,
    remaining_secs: u64,
    on_closed: Box<dyn Fn()>,
}

static REGISTER_CLASS: Once = Once::new();

fn to_wide_null(s: &str) -> Vec<u16> {
    s.encode_utf16().chain(std::iter::once(0)).collect()
}

fn qr_rect(client_rc: &RECT, qr_size_px: i32) -> RECT {
    let qr_x = ((client_rc.right - client_rc.left) - qr_size_px).max(0) / 2;
    let qr_y = HEADER_HEIGHT_PX;
    RECT {
        left: qr_x,
        top: qr_y,
        right: qr_x + qr_size_px,
        bottom: qr_y + qr_size_px,
    }
}

fn footer_rect(client_rc: &RECT, qr_size_px: i32) -> RECT {
    RECT {
        left: 8,
        top: HEADER_HEIGHT_PX + qr_size_px + 4,
        right: client_rc.right - 8,
        bottom: client_rc.bottom - 4,
    }
}

fn rects_intersect(a: &RECT, b: &RECT) -> bool {
    a.left < b.right && a.right > b.left && a.top < b.bottom && a.bottom > b.top
}

unsafe fn paint_footer_double_buffered(
    hdc: windows::Win32::Graphics::Gdi::HDC,
    ftr_rc: &RECT,
    remaining_secs: u64,
) {
    let width = ftr_rc.right - ftr_rc.left;
    let height = ftr_rc.bottom - ftr_rc.top;
    if width <= 0 || height <= 0 {
        return;
    }

    let footer = format!(
        "Scan with LanClip Android app  •  {}s remaining",
        remaining_secs
    );
    let mut ftr_w: Vec<u16> = footer.encode_utf16().collect();
    let white_brush = CreateSolidBrush(COLORREF(0x00FFFFFF));

    let mem_dc = CreateCompatibleDC(hdc);
    if !mem_dc.is_invalid() {
        let mem_bmp = CreateCompatibleBitmap(hdc, width, height);
        if !mem_bmp.is_invalid() {
            let old_bmp = SelectObject(mem_dc, mem_bmp);
            let old_font = SelectObject(mem_dc, GetCurrentObject(hdc, OBJ_FONT));
            let mut local_rc = RECT {
                left: 0,
                top: 0,
                right: width,
                bottom: height,
            };
            FillRect(mem_dc, &local_rc, white_brush);
            SetBkMode(mem_dc, TRANSPARENT);
            SetTextColor(mem_dc, COLORREF(0x001B1818));
            DrawTextW(
                mem_dc,
                &mut ftr_w,
                &mut local_rc,
                DT_CENTER | DT_VCENTER | DT_SINGLELINE,
            );
            let _ = BitBlt(
                hdc,
                ftr_rc.left,
                ftr_rc.top,
                width,
                height,
                mem_dc,
                0,
                0,
                SRCCOPY,
            );
            SelectObject(mem_dc, old_font);
            SelectObject(mem_dc, old_bmp);
            let _ = DeleteObject(mem_bmp);
            let _ = DeleteDC(mem_dc);
            let _ = DeleteObject(white_brush);
            return;
        }
        let _ = DeleteDC(mem_dc);
    }

    let mut fallback_rc = *ftr_rc;
    FillRect(hdc, &fallback_rc, white_brush);
    SetBkMode(hdc, TRANSPARENT);
    SetTextColor(hdc, COLORREF(0x001B1818));
    DrawTextW(
        hdc,
        &mut ftr_w,
        &mut fallback_rc,
        DT_CENTER | DT_VCENTER | DT_SINGLELINE,
    );
    let _ = DeleteObject(white_brush);
}

fn build_qr_bgra(qr_json: &str, px_per_module: usize) -> Result<(Vec<u8>, i32, usize)> {
    let code = QrCode::with_error_correction_level(qr_json.as_bytes(), EcLevel::L)
        .map_err(|e| anyhow!("QR generation failed: {e}"))?;
    let modules = code.width();
    let total_modules = modules + QUIET_MODULES * 2;
    let qr_size = total_modules * px_per_module;

    // 32-bpp BGRA top-down DIB (-height) for StretchDIBits
    let mut bgra = vec![255u8; qr_size * qr_size * 4];
    for my in 0..modules {
        for mx in 0..modules {
            if code[(mx, my)] == Color::Dark {
                let start_x = (mx + QUIET_MODULES) * px_per_module;
                let start_y = (my + QUIET_MODULES) * px_per_module;
                for dy in 0..px_per_module {
                    let row = (start_y + dy) * qr_size;
                    for dx in 0..px_per_module {
                        let idx = (row + start_x + dx) * 4;
                        bgra[idx] = 0x18; // B
                        bgra[idx + 1] = 0x18; // G
                        bgra[idx + 2] = 0x1B; // R
                        bgra[idx + 3] = 0xFF; // A
                    }
                }
            }
        }
    }
    Ok((bgra, qr_size as i32, modules))
}

fn choose_module_px(qr_json: &str, screen_w: i32, screen_h: i32) -> Result<usize> {
    let code = QrCode::with_error_correction_level(qr_json.as_bytes(), EcLevel::L)
        .map_err(|e| anyhow!("QR generation failed: {e}"))?;
    let total_modules = (code.width() + QUIET_MODULES * 2) as i32;
    let max_qr_w = (screen_w - 64 - OUTER_PAD_PX * 2).max(320);
    let max_qr_h = (screen_h - 120 - HEADER_HEIGHT_PX - FOOTER_HEIGHT_PX - OUTER_PAD_PX).max(320);
    let max_qr = max_qr_w.min(max_qr_h);

    for px in [5i32, 4, 3] {
        if total_modules * px <= max_qr {
            return Ok(px as usize);
        }
    }
    Ok(3)
}

pub fn show_qr_popup(
    qr_json: &str,
    host_name: &str,
    ip_port: &str,
    ttl_secs: u64,
    on_closed: Box<dyn Fn()>,
) -> Result<HWND> {
    let screen_w = unsafe { GetSystemMetrics(SM_CXSCREEN) };
    let screen_h = unsafe { GetSystemMetrics(SM_CYSCREEN) };
    let px_per_module = choose_module_px(qr_json, screen_w, screen_h)?;
    let (bgra, qr_size, modules) = build_qr_bgra(qr_json, px_per_module)?;
    tracing::info!(
        payload_bytes = qr_json.len(),
        modules,
        px_per_module,
        qr_size_px = qr_size,
        "Prepared pairing QR popup"
    );

    let hinstance = unsafe { GetModuleHandleW(None)? };
    let class_name = w!("LanClipQrWindowClass");

    REGISTER_CLASS.call_once(|| unsafe {
        let wc = WNDCLASSW {
            lpfnWndProc: Some(qr_wnd_proc),
            hInstance: hinstance.into(),
            hCursor: LoadCursorW(None, IDC_ARROW).unwrap_or_default(),
            lpszClassName: class_name,
            ..Default::default()
        };
        RegisterClassW(&wc);
    });

    let client_w = (qr_size + OUTER_PAD_PX * 2).max(380);
    let client_h = (HEADER_HEIGHT_PX + qr_size + FOOTER_HEIGHT_PX + OUTER_PAD_PX).max(380);
    let style = WS_POPUP | WS_CAPTION | WS_SYSMENU;
    let ex_style = WS_EX_TOPMOST | WS_EX_NOACTIVATE;
    let mut frame_rc = RECT {
        left: 0,
        top: 0,
        right: client_w,
        bottom: client_h,
    };
    unsafe {
        let _ = AdjustWindowRectEx(&mut frame_rc, style, false, ex_style);
    }
    let win_w = frame_rc.right - frame_rc.left;
    let win_h = frame_rc.bottom - frame_rc.top;

    let pos_x = if screen_w > win_w {
        (screen_w - win_w) / 2
    } else {
        CW_USEDEFAULT
    };
    let pos_y = if screen_h > win_h {
        (screen_h - win_h) / 2
    } else {
        CW_USEDEFAULT
    };

    let state = Box::new(QrWindowState {
        qr_pixels_bgra: bgra,
        qr_size_px: qr_size,
        header_text: format!("{host_name}  •  {ip_port}"),
        remaining_secs: ttl_secs,
        on_closed,
    });
    let state_ptr = Box::into_raw(state);

    let title_w = to_wide_null("LanClip — Pair Android Device");
    let hwnd = match unsafe {
        CreateWindowExW(
            WS_EX_TOPMOST | WS_EX_NOACTIVATE,
            class_name,
            PCWSTR(title_w.as_ptr()),
            WS_POPUP | WS_CAPTION | WS_SYSMENU,
            pos_x,
            pos_y,
            win_w,
            win_h,
            None,
            None,
            hinstance,
            Some(state_ptr as *const _),
        )
    } {
        Ok(hwnd) => hwnd,
        Err(err) => {
            unsafe {
                drop(Box::from_raw(state_ptr));
            }
            return Err(err.into());
        }
    };

    unsafe {
        let _ = ShowWindow(hwnd, SW_SHOWNOACTIVATE);
    }
    Ok(hwnd)
}

pub fn close_qr_popup(hwnd: HWND) {
    unsafe {
        let _ = DestroyWindow(hwnd);
    }
}

unsafe extern "system" fn qr_wnd_proc(
    hwnd: HWND,
    msg: u32,
    wparam: WPARAM,
    lparam: LPARAM,
) -> LRESULT {
    match msg {
        WM_CREATE => {
            let cs = &*(lparam.0 as *const CREATESTRUCTW);
            SetWindowLongPtrW(hwnd, GWLP_USERDATA, cs.lpCreateParams as isize);
            let _ = SetTimer(hwnd, TIMER_ID_TTL, 1000, None);
            LRESULT(0)
        }
        WM_ERASEBKGND => LRESULT(1),
        WM_TIMER => {
            if wparam.0 == TIMER_ID_TTL {
                let ptr = GetWindowLongPtrW(hwnd, GWLP_USERDATA) as *mut QrWindowState;
                if !ptr.is_null() {
                    let st = &mut *ptr;
                    if st.remaining_secs <= 1 {
                        st.remaining_secs = 0;
                        let _ = DestroyWindow(hwnd);
                    } else {
                        st.remaining_secs -= 1;
                        let mut rc = RECT::default();
                        let _ = GetClientRect(hwnd, &mut rc);
                        let ftr_rc = footer_rect(&rc, st.qr_size_px);
                        let _ = InvalidateRect(hwnd, Some(&ftr_rc), false);
                    }
                }
            }
            LRESULT(0)
        }
        WM_PAINT => {
            let mut ps = PAINTSTRUCT::default();
            let hdc = BeginPaint(hwnd, &mut ps);
            let mut rc = RECT::default();
            let _ = GetClientRect(hwnd, &mut rc);

            let ptr = GetWindowLongPtrW(hwnd, GWLP_USERDATA) as *mut QrWindowState;
            if !ptr.is_null() {
                let st = &*ptr;
                let qr_rc = qr_rect(&rc, st.qr_size_px);
                let ftr_rc = footer_rect(&rc, st.qr_size_px);
                let mut hdr_rc = RECT {
                    left: 8,
                    top: 6,
                    right: rc.right - 8,
                    bottom: HEADER_HEIGHT_PX,
                };

                // Only fill non-footer paint rects directly; countdown timer ticks invalidate only
                // ftr_rc so neither the QR bitmap nor the margins are repainted every second.
                let only_footer_dirty = ps.rcPaint.left >= ftr_rc.left
                    && ps.rcPaint.top >= ftr_rc.top
                    && ps.rcPaint.right <= ftr_rc.right
                    && ps.rcPaint.bottom <= ftr_rc.bottom;
                if !only_footer_dirty {
                    let white_brush = CreateSolidBrush(COLORREF(0x00FFFFFF));
                    FillRect(hdc, &ps.rcPaint, white_brush);
                    let _ = DeleteObject(white_brush);
                }

                if rects_intersect(&ps.rcPaint, &hdr_rc) {
                    SetBkMode(hdc, TRANSPARENT);
                    SetTextColor(hdc, COLORREF(0x001B1818));
                    let mut hdr_w: Vec<u16> = st.header_text.encode_utf16().collect();
                    DrawTextW(
                        hdc,
                        &mut hdr_w,
                        &mut hdr_rc,
                        DT_CENTER | DT_VCENTER | DT_SINGLELINE,
                    );
                }

                if rects_intersect(&ps.rcPaint, &qr_rc) {
                    let bmi = BITMAPINFO {
                        bmiHeader: BITMAPINFOHEADER {
                            biSize: std::mem::size_of::<BITMAPINFOHEADER>() as u32,
                            biWidth: st.qr_size_px,
                            biHeight: -st.qr_size_px, // Top-down DIB
                            biPlanes: 1,
                            biBitCount: 32,
                            biCompression: BI_RGB.0,
                            ..Default::default()
                        },
                        ..Default::default()
                    };

                    StretchDIBits(
                        hdc,
                        qr_rc.left,
                        qr_rc.top,
                        st.qr_size_px,
                        st.qr_size_px,
                        0,
                        0,
                        st.qr_size_px,
                        st.qr_size_px,
                        Some(st.qr_pixels_bgra.as_ptr() as *const _),
                        &bmi,
                        DIB_RGB_COLORS,
                        SRCCOPY,
                    );
                }

                if rects_intersect(&ps.rcPaint, &ftr_rc) {
                    paint_footer_double_buffered(hdc, &ftr_rc, st.remaining_secs);
                }
            }

            let _ = EndPaint(hwnd, &ps);
            LRESULT(0)
        }
        WM_CLOSE => {
            let _ = DestroyWindow(hwnd);
            LRESULT(0)
        }
        WM_DESTROY => {
            let _ = KillTimer(hwnd, TIMER_ID_TTL);
            let ptr = GetWindowLongPtrW(hwnd, GWLP_USERDATA) as *mut QrWindowState;
            if !ptr.is_null() {
                ((*ptr).on_closed)();
            }
            LRESULT(0)
        }
        WM_NCDESTROY => {
            let ptr = GetWindowLongPtrW(hwnd, GWLP_USERDATA) as *mut QrWindowState;
            if !ptr.is_null() {
                SetWindowLongPtrW(hwnd, GWLP_USERDATA, 0);
                drop(Box::from_raw(ptr));
            }
            LRESULT(0)
        }
        _ => DefWindowProcW(hwnd, msg, wparam, lparam),
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::crypto::{build_qr_payload, generate_ephemeral_pairing};

    #[test]
    fn generates_pairing_qr_bgra_bitmap() {
        let pairing = generate_ephemeral_pairing("192.168.1.2".into(), 54821).unwrap();
        let json = build_qr_payload("DESKTOP-LANCLIP", &pairing).unwrap();
        let px = choose_module_px(&json, 1920, 1080).unwrap();
        assert_eq!(px, 5);
        let (bgra, size_px, modules) = build_qr_bgra(&json, px).unwrap();
        assert!(modules >= 130);
        assert!(size_px >= 380);
        assert_eq!(bgra.len(), (size_px as usize) * (size_px as usize) * 4);
        // Top-left quiet-zone corner pixel must remain white (#FFFFFF)
        assert_eq!(&bgra[0..4], &[255, 255, 255, 255]);
    }

    #[test]
    fn footer_rect_is_disjoint_from_qr_rect() {
        let client_rc = RECT {
            left: 0,
            top: 0,
            right: 777,
            bottom: 843,
        };
        let qr = qr_rect(&client_rc, 745);
        let ftr = footer_rect(&client_rc, 745);
        assert!(!rects_intersect(&qr, &ftr));
        assert!(ftr.top > qr.bottom);
    }
}
