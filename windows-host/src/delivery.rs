//! Puts one received item on the clipboard and pastes it, checking the live settings before every
//! step. The user can switch to Disabled, unpair or change windows while an item is on its way.

use std::time::{Duration, Instant};

use zeroize::Zeroizing;

use crate::audio::ParsedImagePart;
use crate::clipboard::{
    decode_and_process_image, foreground_is_elevated, foreground_window, send_ctrl_v,
    write_clipboard, Dib, Patience,
};
use crate::error::AppError;
use crate::state::OperatingMode;

const PASTE_SETTLE_DELAY: Duration = Duration::from_millis(60);
const DUAL_PASTE_SETTLE_DELAY: Duration = Duration::from_millis(100);
/// Chromium and Electron apps need this long to attach the image before the text arrives.
const INTER_PASTE_DELAY: Duration = Duration::from_millis(350);

/// The parts of Windows a delivery touches. Injected so tests never use the real clipboard.
pub trait Desktop: Send + Sync {
    fn write(
        &self,
        dib: Option<&Dib>,
        text: Option<&str>,
        allow_history: bool,
    ) -> Result<(), AppError>;
    fn settle(&self, delay: Duration);
    fn send_paste(&self) -> anyhow::Result<()>;
    fn foreground_window(&self) -> isize;
    /// Windows silently drops our key presses for programs that run with more rights.
    fn foreground_is_elevated(&self) -> bool;
}

pub struct WindowsDesktop;

impl Desktop for WindowsDesktop {
    fn write(
        &self,
        dib: Option<&Dib>,
        text: Option<&str>,
        allow_history: bool,
    ) -> Result<(), AppError> {
        write_clipboard(dib, text, allow_history, Patience::Delivery)
    }

    fn settle(&self, delay: Duration) {
        std::thread::sleep(delay);
    }

    fn send_paste(&self) -> anyhow::Result<()> {
        send_ctrl_v()
    }

    fn foreground_window(&self) -> isize {
        foreground_window()
    }

    fn foreground_is_elevated(&self) -> bool {
        foreground_is_elevated()
    }
}

/// Host settings right now, read again for every check.
#[derive(Clone, Copy)]
pub struct Live {
    pub mode: OperatingMode,
    /// False once the pairing that sent this item is gone.
    pub same_session: bool,
    pub max_image_kb: Option<u32>,
    pub save_to_documents: bool,
    pub allow_history: bool,
}

/// Why an item was only copied although auto-paste is on.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum CopyReason {
    WindowChanged,
    Elevated,
    PasteBlocked,
}

impl CopyReason {
    pub fn as_wire_str(self) -> &'static str {
        match self {
            Self::WindowChanged => "window_changed",
            Self::Elevated => "elevated",
            Self::PasteBlocked => "paste_blocked",
        }
    }

    pub fn notice(self) -> &'static str {
        match self {
            Self::WindowChanged => "Window changed — press Ctrl+V",
            Self::Elevated => "This window runs as administrator — press Ctrl+V",
            Self::PasteBlocked => "Auto-paste was blocked — press Ctrl+V",
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Cancel {
    Disabled,
    Unpaired,
}

impl From<Cancel> for AppError {
    fn from(cancel: Cancel) -> Self {
        match cancel {
            Cancel::Disabled => AppError::Disabled,
            Cancel::Unpaired => AppError::Unauthorized,
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Gate {
    Cancel(Cancel),
    /// The reason is `None` when the user chose Copy Only.
    CopyOnly(Option<CopyReason>),
    Paste,
}

pub fn decide(
    mode: OperatingMode,
    same_session: bool,
    window_changed: bool,
    elevated: bool,
) -> Gate {
    if !same_session {
        return Gate::Cancel(Cancel::Unpaired);
    }
    match mode {
        OperatingMode::Disabled => Gate::Cancel(Cancel::Disabled),
        OperatingMode::CopyOnly => Gate::CopyOnly(None),
        OperatingMode::CopyAndAutoPaste if window_changed => {
            Gate::CopyOnly(Some(CopyReason::WindowChanged))
        }
        OperatingMode::CopyAndAutoPaste if elevated => Gate::CopyOnly(Some(CopyReason::Elevated)),
        OperatingMode::CopyAndAutoPaste => Gate::Paste,
    }
}

/// What happened to the image or the text.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Part {
    /// Ctrl+V was sent. Whether the program accepted it cannot be known.
    Pasted,
    Copied,
    Failed,
}

impl Part {
    pub fn as_wire_str(self) -> &'static str {
        match self {
            Self::Pasted => "pasted",
            Self::Copied => "copied",
            Self::Failed => "failed",
        }
    }
}

#[derive(Debug, Default)]
pub struct Delivered {
    pub image: Option<Part>,
    pub text: Option<Part>,
    pub reason: Option<CopyReason>,
    pub dib_bytes: usize,
    pub saved: bool,
    pub decode_ms: u64,
}

impl Delivered {
    pub fn status(&self) -> &'static str {
        let parts = [self.image, self.text];
        if parts.contains(&Some(Part::Pasted)) {
            "pasted"
        } else if parts.contains(&Some(Part::Copied)) {
            "copied"
        } else {
            "skipped"
        }
    }
}

struct Placed {
    part: Part,
    reason: Option<CopyReason>,
}

pub struct Delivery<'a> {
    pub desktop: &'a dyn Desktop,
    pub live: &'a dyn Fn() -> Live,
    /// The window that must still be in front, if time may have passed since the user sent this.
    pub expected_window: Option<isize>,
}

impl Delivery<'_> {
    /// Blocking. Fails only if nothing reached the clipboard.
    pub fn run(
        &self,
        image: Option<ParsedImagePart>,
        text: Option<Zeroizing<String>>,
    ) -> Result<Delivered, AppError> {
        let (gate, live) = self.check();
        if let Gate::Cancel(cancel) = gate {
            return Err(cancel.into());
        }
        let decoding = Instant::now();
        let decoded = image
            .map(|img| {
                decode_and_process_image(
                    &img.bytes,
                    img.format,
                    live.max_image_kb,
                    live.save_to_documents,
                )
            })
            .transpose()?;
        let (dib, saved_path) = match decoded {
            Some((dib, path)) => (Some(dib), path),
            None => (None, None),
        };
        let saved = saved_path.is_some();
        let decode_ms = decoding.elapsed().as_millis() as u64;

        let placed = match (&dib, &text) {
            (Some(dib), Some(text)) => self.place_both(dib, text),
            (Some(dib), None) => self
                .place(Some(dib), None, PASTE_SETTLE_DELAY)
                .map(|placed| Delivered {
                    image: Some(placed.part),
                    reason: placed.reason,
                    ..Default::default()
                }),
            (None, Some(text)) => self
                .place(None, Some(text), PASTE_SETTLE_DELAY)
                .map(|placed| Delivered {
                    text: Some(placed.part),
                    reason: placed.reason,
                    ..Default::default()
                }),
            (None, None) => Ok(Delivered::default()),
        };
        match placed {
            Ok(delivered) => Ok(Delivered {
                dib_bytes: dib.as_ref().map_or(0, Dib::byte_len),
                saved,
                decode_ms,
                ..delivered
            }),
            Err(err) if saved => Err(AppError::SavedOnly(Box::new(err))),
            Err(err) => Err(err),
        }
    }

    fn check(&self) -> (Gate, Live) {
        let live = (self.live)();
        let may_paste = live.mode == OperatingMode::CopyAndAutoPaste;
        let window_changed = may_paste
            && self
                .expected_window
                .is_some_and(|window| window != self.desktop.foreground_window());
        let elevated = may_paste && self.desktop.foreground_is_elevated();
        (
            decide(live.mode, live.same_session, window_changed, elevated),
            live,
        )
    }

    /// One clipboard write and, if allowed, one Ctrl+V.
    fn place(
        &self,
        dib: Option<&Dib>,
        text: Option<&str>,
        settle: Duration,
    ) -> Result<Placed, AppError> {
        let copied = |reason| {
            Ok(Placed {
                part: Part::Copied,
                reason,
            })
        };
        let (gate, live) = self.check();
        if let Gate::Cancel(cancel) = gate {
            return Err(cancel.into());
        }
        self.desktop.write(dib, text, live.allow_history)?;
        if let Gate::CopyOnly(reason) = gate {
            return copied(reason);
        }
        self.desktop.settle(settle);
        match self.check().0 {
            Gate::Paste => {}
            Gate::CopyOnly(reason) => return copied(reason),
            // Too late to take it back, so report what is true: it was copied and not pasted.
            Gate::Cancel(_) => return copied(None),
        }
        match self.desktop.send_paste() {
            Ok(()) => Ok(Placed {
                part: Part::Pasted,
                reason: None,
            }),
            Err(err) => {
                tracing::warn!(error = %err, "Clipboard written but Ctrl+V could not be sent");
                copied(Some(CopyReason::PasteBlocked))
            }
        }
    }

    /// Copy Only places both formats at once. Auto-paste pastes the image, then the text.
    fn place_both(&self, dib: &Dib, text: &str) -> Result<Delivered, AppError> {
        let outcome = |image, text, reason| Delivered {
            image: Some(image),
            text: Some(text),
            reason,
            ..Default::default()
        };
        let (gate, live) = self.check();
        match gate {
            Gate::Cancel(cancel) => return Err(cancel.into()),
            Gate::CopyOnly(reason) => {
                self.desktop
                    .write(Some(dib), Some(text), live.allow_history)?;
                return Ok(outcome(Part::Copied, Part::Copied, reason));
            }
            Gate::Paste => {}
        }

        let image = self.place(Some(dib), None, DUAL_PASTE_SETTLE_DELAY)?;
        if image.part != Part::Pasted {
            // The image waits on the clipboard, so the text has to join it there.
            let (gate, live) = self.check();
            if matches!(gate, Gate::Cancel(_)) {
                return Ok(outcome(Part::Copied, Part::Failed, image.reason));
            }
            return match self
                .desktop
                .write(Some(dib), Some(text), live.allow_history)
            {
                Ok(()) => Ok(outcome(Part::Copied, Part::Copied, image.reason)),
                // A busy clipboard was never opened, so it still holds the image.
                Err(AppError::ClipboardBusy) => {
                    Ok(outcome(Part::Copied, Part::Failed, image.reason))
                }
                Err(err) => Err(err),
            };
        }

        self.desktop.settle(INTER_PASTE_DELAY);
        match self.place(None, Some(text), DUAL_PASTE_SETTLE_DELAY) {
            Ok(text) => Ok(outcome(Part::Pasted, text.part, text.reason)),
            Err(err) => {
                tracing::warn!(error = %err, "Image pasted but the text could not be delivered");
                Ok(outcome(Part::Pasted, Part::Failed, None))
            }
        }
    }
}

#[cfg(test)]
pub mod testing {
    use super::*;
    use std::sync::atomic::{AtomicBool, AtomicIsize, Ordering};
    use std::sync::Mutex;

    type Hook = Box<dyn FnMut(&str) -> Result<(), AppError> + Send>;

    /// Records every step. The hook runs before each one and can change the world or fail it.
    #[derive(Default)]
    pub struct FakeDesktop {
        pub log: Mutex<Vec<String>>,
        pub hook: Mutex<Option<Hook>>,
        pub window: AtomicIsize,
        pub elevated: AtomicBool,
    }

    impl FakeDesktop {
        pub fn on_step(
            self,
            hook: impl FnMut(&str) -> Result<(), AppError> + Send + 'static,
        ) -> Self {
            *self.hook.lock().unwrap() = Some(Box::new(hook));
            self
        }

        pub fn steps(&self) -> Vec<String> {
            self.log.lock().unwrap().clone()
        }

        fn step(&self, name: &str) -> Result<(), AppError> {
            if let Some(hook) = self.hook.lock().unwrap().as_mut() {
                hook(name)?;
            }
            if name != "settle" {
                self.log.lock().unwrap().push(name.into());
            }
            Ok(())
        }
    }

    impl Desktop for FakeDesktop {
        fn write(&self, dib: Option<&Dib>, text: Option<&str>, _: bool) -> Result<(), AppError> {
            self.step(match (dib, text) {
                (Some(_), Some(_)) => "copy both",
                (Some(_), None) => "copy image",
                _ => "copy text",
            })
        }

        fn settle(&self, _: Duration) {
            let _ = self.step("settle");
        }

        fn send_paste(&self) -> anyhow::Result<()> {
            Ok(self.step("paste")?)
        }

        fn foreground_window(&self) -> isize {
            self.window.load(Ordering::SeqCst)
        }

        fn foreground_is_elevated(&self) -> bool {
            self.elevated.load(Ordering::SeqCst)
        }
    }
}

#[cfg(test)]
mod tests {
    use super::testing::FakeDesktop;
    use super::*;
    use std::sync::atomic::Ordering;
    use std::sync::{Arc, Mutex};

    fn image() -> Option<ParsedImagePart> {
        let mut jpg = std::io::Cursor::new(Vec::new());
        image::DynamicImage::new_rgb8(4, 4)
            .write_to(&mut jpg, image::ImageFormat::Jpeg)
            .unwrap();
        Some(ParsedImagePart {
            format: image::ImageFormat::Jpeg,
            bytes: jpg.into_inner().into(),
        })
    }

    fn text() -> Option<Zeroizing<String>> {
        Some(Zeroizing::new("note".into()))
    }

    fn live(mode: OperatingMode) -> Live {
        Live {
            mode,
            same_session: true,
            max_image_kb: None,
            save_to_documents: false,
            allow_history: false,
        }
    }

    const PASTE: OperatingMode = OperatingMode::CopyAndAutoPaste;

    /// Runs a delivery in auto-paste mode and changes the settings before the given step.
    fn run_with_change(
        image: Option<ParsedImagePart>,
        text: Option<Zeroizing<String>>,
        step: &'static str,
        nth: usize,
        change: impl Fn(&mut Live) + Send + 'static,
    ) -> (Result<Delivered, AppError>, Vec<String>) {
        let state = Arc::new(Mutex::new(live(PASTE)));
        let changing = state.clone();
        let mut seen = 0;
        let desktop = FakeDesktop::default().on_step(move |name| {
            if name == step {
                if seen == nth {
                    change(&mut changing.lock().unwrap());
                }
                seen += 1;
            }
            Ok(())
        });
        let result = Delivery {
            desktop: &desktop,
            live: &|| *state.lock().unwrap(),
            expected_window: None,
        }
        .run(image, text);
        (result, desktop.steps())
    }

    #[test]
    fn gate_puts_unpairing_first_and_only_explains_unexpected_copies() {
        use OperatingMode::*;
        assert_eq!(
            decide(Disabled, false, false, false),
            Gate::Cancel(Cancel::Unpaired)
        );
        assert_eq!(
            decide(Disabled, true, true, true),
            Gate::Cancel(Cancel::Disabled)
        );
        assert_eq!(decide(CopyOnly, true, true, true), Gate::CopyOnly(None));
        assert_eq!(
            decide(PASTE, true, true, true),
            Gate::CopyOnly(Some(CopyReason::WindowChanged))
        );
        assert_eq!(
            decide(PASTE, true, false, true),
            Gate::CopyOnly(Some(CopyReason::Elevated))
        );
        assert_eq!(decide(PASTE, true, false, false), Gate::Paste);
    }

    #[test]
    fn copy_only_during_the_settle_delay_stops_the_paste() {
        let (result, steps) = run_with_change(image(), None, "settle", 0, |live| {
            live.mode = OperatingMode::CopyOnly
        });
        let done = result.unwrap();
        assert_eq!((done.status(), done.reason), ("copied", None));
        assert_eq!(steps, ["copy image"]);
    }

    #[test]
    fn disabling_or_unpairing_between_the_two_pastes_drops_the_text() {
        // Settle 0 is before the image paste, settle 1 between the pastes.
        for unpair in [false, true] {
            let (result, steps) = run_with_change(image(), text(), "settle", 1, move |live| {
                if unpair {
                    live.same_session = false;
                } else {
                    live.mode = OperatingMode::Disabled;
                }
            });
            let done = result.unwrap();
            assert_eq!(done.image, Some(Part::Pasted));
            assert_eq!(done.text, Some(Part::Failed));
            assert_eq!(steps, ["copy image", "paste"]);
        }
    }

    #[test]
    fn switching_to_copy_only_before_the_text_paste_leaves_the_text_copied() {
        let (result, steps) = run_with_change(image(), text(), "settle", 2, |live| {
            live.mode = OperatingMode::CopyOnly
        });
        assert_eq!(result.unwrap().text, Some(Part::Copied));
        assert_eq!(steps, ["copy image", "paste", "copy text"]);
    }

    #[test]
    fn copy_only_places_both_parts_in_one_write() {
        let desktop = FakeDesktop::default();
        let done = Delivery {
            desktop: &desktop,
            live: &|| live(OperatingMode::CopyOnly),
            expected_window: None,
        }
        .run(image(), text())
        .unwrap();
        assert_eq!(
            (done.image, done.text),
            (Some(Part::Copied), Some(Part::Copied))
        );
        assert_eq!(desktop.steps(), ["copy both"]);
    }

    #[test]
    fn a_failed_text_write_keeps_the_pasted_image_as_a_success() {
        let desktop = FakeDesktop::default().on_step(|name| match name {
            "copy text" => Err(AppError::ClipboardBusy),
            _ => Ok(()),
        });
        let done = Delivery {
            desktop: &desktop,
            live: &|| live(PASTE),
            expected_window: None,
        }
        .run(image(), text())
        .unwrap();
        assert_eq!(done.status(), "pasted");
        assert_eq!(done.text, Some(Part::Failed));
    }

    #[test]
    fn a_blocked_image_paste_leaves_both_parts_on_the_clipboard() {
        let desktop = FakeDesktop::default().on_step(|name| match name {
            "paste" => Err(AppError::Internal("blocked".into())),
            _ => Ok(()),
        });
        let done = Delivery {
            desktop: &desktop,
            live: &|| live(PASTE),
            expected_window: None,
        }
        .run(image(), text())
        .unwrap();
        assert_eq!(done.reason, Some(CopyReason::PasteBlocked));
        assert_eq!(done.text, Some(Part::Copied));
        assert_eq!(desktop.steps(), ["copy image", "copy both"]);
    }

    #[test]
    fn a_changed_window_only_matters_when_one_was_expected() {
        for (expected, status) in [(None, "pasted"), (Some(7), "pasted"), (Some(8), "copied")] {
            let desktop = FakeDesktop::default();
            desktop.window.store(7, Ordering::SeqCst);
            let done = Delivery {
                desktop: &desktop,
                live: &|| live(PASTE),
                expected_window: expected,
            }
            .run(None, text())
            .unwrap();
            assert_eq!(done.status(), status, "{expected:?}");
        }
    }

    #[test]
    fn an_elevated_window_gets_a_copy_and_a_reason() {
        let desktop = FakeDesktop::default();
        desktop.elevated.store(true, Ordering::SeqCst);
        let done = Delivery {
            desktop: &desktop,
            live: &|| live(PASTE),
            expected_window: None,
        }
        .run(image(), None)
        .unwrap();
        assert_eq!(done.reason, Some(CopyReason::Elevated));
        assert_eq!(desktop.steps(), ["copy image"]);
    }

    #[test]
    fn a_busy_clipboard_is_reported_when_nothing_was_delivered() {
        let desktop = FakeDesktop::default().on_step(|_| Err(AppError::ClipboardBusy));
        let result = Delivery {
            desktop: &desktop,
            live: &|| live(PASTE),
            expected_window: None,
        }
        .run(image(), None);
        assert!(matches!(result, Err(AppError::ClipboardBusy)));
    }
}
