use std::sync::Once;

use anyhow::Result;
use windows::core::{w, PCWSTR};
use windows::Win32::Foundation::{COLORREF, HWND, LPARAM, LRESULT, RECT, WPARAM};
use windows::Win32::Graphics::Gdi::{
    BeginPaint, CreateFontW, CreateSolidBrush, DeleteObject, DrawTextW, EndPaint, FillRect,
    InvalidateRect, SelectObject, SetBkMode, SetTextColor, CLEARTYPE_QUALITY, CLIP_DEFAULT_PRECIS,
    DEFAULT_CHARSET, DEFAULT_PITCH, DT_LEFT, DT_RIGHT, DT_SINGLELINE, DT_VCENTER, FF_DONTCARE,
    FW_NORMAL, FW_SEMIBOLD, HFONT, OUT_DEFAULT_PRECIS, PAINTSTRUCT, TRANSPARENT,
};
use windows::Win32::System::LibraryLoader::GetModuleHandleW;
use windows::Win32::UI::Controls::{
    InitCommonControlsEx, ICC_BAR_CLASSES, INITCOMMONCONTROLSEX, TBM_SETPOS, TBM_SETRANGE,
    TBM_SETTICFREQ, TBS_AUTOTICKS, TBS_HORZ, TRACKBAR_CLASSW,
};
use windows::Win32::UI::Input::KeyboardAndMouse::SetFocus;
use windows::Win32::UI::WindowsAndMessaging::{
    AdjustWindowRectEx, CreateWindowExW, DefWindowProcW, DestroyWindow, GetClientRect,
    GetWindowLongPtrW, LoadCursorW, RegisterClassW, SendMessageW, SetForegroundWindow,
    SetWindowLongPtrW, ShowWindow, SystemParametersInfoW, BS_DEFPUSHBUTTON, CREATESTRUCTW,
    GWLP_USERDATA, HMENU, IDC_ARROW, SPI_GETWORKAREA, SW_SHOW, SYSTEM_PARAMETERS_INFO_UPDATE_FLAGS,
    WINDOW_EX_STYLE, WINDOW_STYLE, WM_CLOSE, WM_COMMAND, WM_CREATE, WM_CTLCOLORSTATIC, WM_DESTROY,
    WM_HSCROLL, WM_NCDESTROY, WM_PAINT, WM_SETFONT, WNDCLASSW, WS_CAPTION, WS_CHILD,
    WS_EX_TOOLWINDOW, WS_EX_TOPMOST, WS_POPUP, WS_SYSMENU, WS_VISIBLE,
};

use crate::state::{format_image_kb, kb_to_slider_tick, slider_tick_to_kb, SLIDER_MAX_TICK};

const CLIENT_WIDTH_PX: i32 = 328;
const CLIENT_HEIGHT_PX: i32 = 148;
const IDC_TRACKBAR: isize = 101;
const IDC_DONE_BTN: isize = 1;
const TBM_GETPOS: u32 = 1024;
const TB_THUMBTRACK: u32 = 5;

static REGISTER_CLASS: Once = Once::new();
static INIT_CONTROLS: Once = Once::new();

struct SliderWindowState {
    trackbar_hwnd: HWND,
    current_kb: Option<u32>,
    bg_brush: windows::Win32::Graphics::Gdi::HBRUSH,
    title_font: HFONT,
    body_font: HFONT,
    on_change: Box<dyn Fn(Option<u32>, bool)>,
    on_closed: Box<dyn Fn()>,
}

fn ensure_common_controls() {
    INIT_CONTROLS.call_once(|| unsafe {
        let icc = INITCOMMONCONTROLSEX {
            dwSize: std::mem::size_of::<INITCOMMONCONTROLSEX>() as u32,
            dwICC: ICC_BAR_CLASSES,
        };
        let _ = InitCommonControlsEx(&icc);
    });
}

fn create_ui_font(height: i32, weight: u32) -> HFONT {
    unsafe {
        CreateFontW(
            height,
            0,
            0,
            0,
            weight as i32,
            0,
            0,
            0,
            DEFAULT_CHARSET.0 as u32,
            OUT_DEFAULT_PRECIS.0 as u32,
            CLIP_DEFAULT_PRECIS.0 as u32,
            CLEARTYPE_QUALITY.0 as u32,
            (DEFAULT_PITCH.0 | FF_DONTCARE.0) as u32,
            w!("Segoe UI"),
        )
    }
}

pub fn show_size_slider_popup(
    initial_kb: Option<u32>,
    on_change: Box<dyn Fn(Option<u32>, bool)>,
    on_closed: Box<dyn Fn()>,
) -> Result<HWND> {
    ensure_common_controls();

    let hinstance = unsafe { GetModuleHandleW(None)? };
    let class_name = w!("LanClipSizeSliderClass");

    REGISTER_CLASS.call_once(|| unsafe {
        let wc = WNDCLASSW {
            lpfnWndProc: Some(slider_wnd_proc),
            hInstance: hinstance.into(),
            hCursor: LoadCursorW(None, IDC_ARROW).unwrap_or_default(),
            lpszClassName: class_name,
            ..Default::default()
        };
        RegisterClassW(&wc);
    });

    let style = WS_POPUP | WS_CAPTION | WS_SYSMENU;
    let ex_style = WS_EX_TOPMOST | WS_EX_TOOLWINDOW;
    let mut frame_rc = RECT {
        left: 0,
        top: 0,
        right: CLIENT_WIDTH_PX,
        bottom: CLIENT_HEIGHT_PX,
    };
    unsafe {
        let _ = AdjustWindowRectEx(&mut frame_rc, style, false, ex_style);
    }
    let win_w = frame_rc.right - frame_rc.left;
    let win_h = frame_rc.bottom - frame_rc.top;

    let mut work_rc = RECT {
        left: 0,
        top: 0,
        right: 1920,
        bottom: 1032,
    };
    unsafe {
        let _ = SystemParametersInfoW(
            SPI_GETWORKAREA,
            0,
            Some(&mut work_rc as *mut RECT as *mut _),
            SYSTEM_PARAMETERS_INFO_UPDATE_FLAGS(0),
        );
    }

    let pos_x = (work_rc.right - win_w - 12).max(work_rc.left + 8);
    let pos_y = (work_rc.bottom - win_h - 12).max(work_rc.top + 8);

    let bg_brush = unsafe { CreateSolidBrush(COLORREF(0x00FFFFFF)) };
    let title_font = create_ui_font(-16, FW_SEMIBOLD.0);
    let body_font = create_ui_font(-13, FW_NORMAL.0);

    let state = Box::new(SliderWindowState {
        trackbar_hwnd: HWND::default(),
        current_kb: initial_kb,
        bg_brush,
        title_font,
        body_font,
        on_change,
        on_closed,
    });
    let state_ptr = Box::into_raw(state);

    let hwnd = match unsafe {
        CreateWindowExW(
            ex_style,
            class_name,
            w!("LanClip — Max Image Size"),
            style,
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
                let boxed = Box::from_raw(state_ptr);
                let _ = DeleteObject(boxed.bg_brush);
                let _ = DeleteObject(boxed.title_font);
                let _ = DeleteObject(boxed.body_font);
            }
            return Err(err.into());
        }
    };

    unsafe {
        let _ = ShowWindow(hwnd, SW_SHOW);
        let _ = SetForegroundWindow(hwnd);
        let ptr = GetWindowLongPtrW(hwnd, GWLP_USERDATA) as *const SliderWindowState;
        if !ptr.is_null() && !(*ptr).trackbar_hwnd.is_invalid() {
            let _ = SetFocus((*ptr).trackbar_hwnd);
        }
    }
    Ok(hwnd)
}

pub fn bring_size_slider_to_front(hwnd: HWND) {
    unsafe {
        let _ = ShowWindow(hwnd, SW_SHOW);
        let _ = SetForegroundWindow(hwnd);
        let ptr = GetWindowLongPtrW(hwnd, GWLP_USERDATA) as *const SliderWindowState;
        if !ptr.is_null() && !(*ptr).trackbar_hwnd.is_invalid() {
            let _ = SetFocus((*ptr).trackbar_hwnd);
        }
    }
}

pub fn close_size_slider_popup(hwnd: HWND) {
    unsafe {
        let _ = DestroyWindow(hwnd);
    }
}

fn readout_rect(client_rc: &RECT) -> RECT {
    RECT {
        left: 16,
        top: 10,
        right: client_rc.right - 16,
        bottom: 36,
    }
}

unsafe extern "system" fn slider_wnd_proc(
    hwnd: HWND,
    msg: u32,
    wparam: WPARAM,
    lparam: LPARAM,
) -> LRESULT {
    match msg {
        WM_CREATE => {
            let cs = &*(lparam.0 as *const CREATESTRUCTW);
            let ptr = cs.lpCreateParams as *mut SliderWindowState;
            SetWindowLongPtrW(hwnd, GWLP_USERDATA, ptr as isize);

            if !ptr.is_null() {
                let st = &mut *ptr;
                let hinst = GetModuleHandleW(None).unwrap_or_default();
                if let Ok(tb) = CreateWindowExW(
                    WINDOW_EX_STYLE::default(),
                    TRACKBAR_CLASSW,
                    PCWSTR::null(),
                    WS_CHILD | WS_VISIBLE | WINDOW_STYLE(TBS_HORZ | TBS_AUTOTICKS),
                    14,
                    40,
                    CLIENT_WIDTH_PX - 28,
                    38,
                    hwnd,
                    HMENU(IDC_TRACKBAR as *mut _),
                    hinst,
                    None,
                ) {
                    st.trackbar_hwnd = tb;
                    let range = ((SLIDER_MAX_TICK as usize) << 16) as isize;
                    SendMessageW(tb, TBM_SETRANGE, WPARAM(1), LPARAM(range));
                    SendMessageW(tb, TBM_SETTICFREQ, WPARAM(10), LPARAM(0));
                    let tick = kb_to_slider_tick(st.current_kb) as isize;
                    SendMessageW(tb, TBM_SETPOS, WPARAM(1), LPARAM(tick));
                }

                if let Ok(btn) = CreateWindowExW(
                    WINDOW_EX_STYLE::default(),
                    w!("BUTTON"),
                    w!("Done"),
                    WS_CHILD | WS_VISIBLE | WINDOW_STYLE(BS_DEFPUSHBUTTON as u32),
                    CLIENT_WIDTH_PX - 16 - 84,
                    108,
                    84,
                    28,
                    hwnd,
                    HMENU(IDC_DONE_BTN as *mut _),
                    hinst,
                    None,
                ) {
                    SendMessageW(btn, WM_SETFONT, WPARAM(st.body_font.0 as usize), LPARAM(1));
                }
            }
            LRESULT(0)
        }
        WM_CTLCOLORSTATIC => {
            let ptr = GetWindowLongPtrW(hwnd, GWLP_USERDATA) as *const SliderWindowState;
            if !ptr.is_null() {
                return LRESULT((*ptr).bg_brush.0 as isize);
            }
            DefWindowProcW(hwnd, msg, wparam, lparam)
        }
        WM_HSCROLL => {
            let ptr = GetWindowLongPtrW(hwnd, GWLP_USERDATA) as *mut SliderWindowState;
            if !ptr.is_null() {
                let st = &mut *ptr;
                if !st.trackbar_hwnd.is_invalid() {
                    let tick = SendMessageW(st.trackbar_hwnd, TBM_GETPOS, WPARAM(0), LPARAM(0))
                        .0
                        .clamp(0, SLIDER_MAX_TICK as isize) as u32;
                    let new_kb = slider_tick_to_kb(tick);
                    let scroll_code = (wparam.0 & 0xFFFF) as u32;
                    let should_save = scroll_code != TB_THUMBTRACK;
                    if new_kb != st.current_kb || should_save {
                        st.current_kb = new_kb;
                        let mut rc = RECT::default();
                        let _ = GetClientRect(hwnd, &mut rc);
                        let rd_rc = readout_rect(&rc);
                        let _ = InvalidateRect(hwnd, Some(&rd_rc), false);
                        (st.on_change)(new_kb, should_save);
                    }
                }
            }
            LRESULT(0)
        }
        WM_COMMAND => {
            if (wparam.0 & 0xFFFF) as isize == IDC_DONE_BTN {
                let _ = DestroyWindow(hwnd);
                return LRESULT(0);
            }
            DefWindowProcW(hwnd, msg, wparam, lparam)
        }
        WM_PAINT => {
            let mut ps = PAINTSTRUCT::default();
            let hdc = BeginPaint(hwnd, &mut ps);
            let mut rc = RECT::default();
            let _ = GetClientRect(hwnd, &mut rc);

            let ptr = GetWindowLongPtrW(hwnd, GWLP_USERDATA) as *const SliderWindowState;
            if !ptr.is_null() {
                let st = &*ptr;
                FillRect(hdc, &ps.rcPaint, st.bg_brush);
                SetBkMode(hdc, TRANSPARENT);

                let old_font = SelectObject(hdc, st.title_font);
                let mut hdr_rc = readout_rect(&rc);
                SetTextColor(hdc, COLORREF(0x001B1818));
                let mut title_w: Vec<u16> = "Max Image Size".encode_utf16().collect();
                DrawTextW(
                    hdc,
                    &mut title_w,
                    &mut hdr_rc,
                    DT_LEFT | DT_VCENTER | DT_SINGLELINE,
                );

                SetTextColor(hdc, COLORREF(0x0088940D)); // Teal #0D9488 in BGR
                let value_label = format_image_kb(st.current_kb);
                let mut value_w: Vec<u16> = value_label.encode_utf16().collect();
                DrawTextW(
                    hdc,
                    &mut value_w,
                    &mut hdr_rc,
                    DT_RIGHT | DT_VCENTER | DT_SINGLELINE,
                );

                SelectObject(hdc, st.body_font);
                SetTextColor(hdc, COLORREF(0x008B7464)); // Slate #64748B in BGR
                let mut axis_rc = RECT {
                    left: 16,
                    top: 80,
                    right: rc.right - 16,
                    bottom: 102,
                };
                let mut min_w: Vec<u16> = "50 KB".encode_utf16().collect();
                DrawTextW(
                    hdc,
                    &mut min_w,
                    &mut axis_rc,
                    DT_LEFT | DT_VCENTER | DT_SINGLELINE,
                );

                let mut max_w: Vec<u16> = "Original".encode_utf16().collect();
                DrawTextW(
                    hdc,
                    &mut max_w,
                    &mut axis_rc,
                    DT_RIGHT | DT_VCENTER | DT_SINGLELINE,
                );

                SelectObject(hdc, old_font);
            }

            let _ = EndPaint(hwnd, &ps);
            LRESULT(0)
        }
        WM_CLOSE => {
            let _ = DestroyWindow(hwnd);
            LRESULT(0)
        }
        WM_DESTROY => {
            let ptr = GetWindowLongPtrW(hwnd, GWLP_USERDATA) as *const SliderWindowState;
            if !ptr.is_null() {
                ((*ptr).on_change)((*ptr).current_kb, true);
                ((*ptr).on_closed)();
            }
            LRESULT(0)
        }
        WM_NCDESTROY => {
            let ptr = GetWindowLongPtrW(hwnd, GWLP_USERDATA) as *mut SliderWindowState;
            if !ptr.is_null() {
                SetWindowLongPtrW(hwnd, GWLP_USERDATA, 0);
                let boxed = Box::from_raw(ptr);
                let _ = DeleteObject(boxed.bg_brush);
                let _ = DeleteObject(boxed.title_font);
                let _ = DeleteObject(boxed.body_font);
            }
            LRESULT(0)
        }
        _ => DefWindowProcW(hwnd, msg, wparam, lparam),
    }
}
