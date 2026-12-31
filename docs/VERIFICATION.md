# LanClip Windows Firewall & End-to-End Verification Guide

## 1. Windows Firewall Configuration (Private Network Profile Only)

Run the following PowerShell command (as Administrator) to allow inbound TCP traffic strictly on the **Private** Windows Firewall profile for the LanClip host port (`54821` by default; adjust `-LocalPort` if a custom port is configured):

```powershell
New-NetFirewallRule `
  -DisplayName "LanClip Local Wi-Fi Bridge (Private)" `
  -Direction Inbound `
  -Action Allow `
  -Protocol TCP `
  -LocalPort 54821 `
  -Profile Private
```

To verify your active Wi-Fi profile is set to **Private** (not Public) and inspect the rule:

```powershell
Get-NetConnectionProfile
Get-NetFirewallRule -DisplayName "LanClip Local Wi-Fi Bridge (Private)" | Format-List DisplayName,Enabled,Profile,Direction,Action
```

---

## 2. Build & Unit Test Commands

### 2.1 Windows Host (Rust `x86_64-pc-windows-msvc`)

Run from `windows-host/`:

```powershell
cargo fmt --check
cargo clippy --all-targets --locked -- -D warnings
cargo test --locked        # 94 tests; 4 more run only on request
cargo build --release
```

Expected release binary: `windows-host\target\release\lanclip-host.exe` (subsystem `windows`, no console window). Runtime logs are written with size rotation (`2 MiB`) to `%LOCALAPPDATA%\LanClip\lanclip.log`.

### 2.2 Android Client (Gradle / Kotlin)

Run from repository root:

```powershell
.\gradlew.bat :app:testDebugUnitTest   # 121 JVM tests; 1 more runs only in the interop script
.\gradlew.bat :app:assembleDebug
.\gradlew.bat :app:assembleRelease      # R8-optimized signed APK (requires keystore.properties)
```

Install debug or signed release APK to a USB-connected phone on the same Private Wi-Fi:

```powershell
adb install -r app\build\outputs\apk\debug\app-debug.apk
# Or signed release (uninstall debug first if INSTALL_FAILED_UPDATE_INCOMPATIBLE):
adb install -r app\build\outputs\apk\release\app-release.apk
```

### 2.3 Other Checks

```powershell
.\scripts\interop-test.ps1                                       # real Kotlin client against the real host
cd windows-host
cargo deny check                                                 # licences, advisories, sources
cargo test --release bench_image -- --ignored --nocapture        # image benchmark
cargo test live_mdns -- --ignored                                # publishes a test record on the LAN
cargo test busy_clipboard -- --ignored                           # replaces the current clipboard
cargo +nightly fuzz run frame_header                             # also: media_envelope, wav
```

**UI tests:** use an emulator. `connectedDebugAndroidTest` runs on every attached device and removes the app afterwards, including its pairing.

**After changing a Gradle dependency,** update the checksums and review the diff:

```powershell
.\gradlew.bat --write-verification-metadata sha256 :app:testDebugUnitTest :app:lintDebug :app:assembleRelease :app:assembleDebugAndroidTest
```

This records only this PC's build of `aapt2`. To build on Linux after an Android Gradle Plugin update, add the Linux one by hand.

---

## 3. Functional End-to-End Pairing & Clipboard Tests

1. **Startup Safe Default:** Launch `lanclip-host.exe`. Verify the LanClip tray icon appears in the Windows notification area without stealing foreground focus, and confirm the tray menu has **Copy Only (Default)** checked and **Enable Notifications** checked (**Save Images to Documents\LanClip**, **Enable Audio Transcription (Groq)**, and **Write Audio Text with Image** default OFF).
2. **QR Pairing:**
   - Click **Show Pairing QR** in the tray menu. Confirm a non-focus-stealing QR popup renders crisply with a 120-second countdown.
   - Open **LanClip** on Android, tap **Scan Pairing QR**, grant `CAMERA` permission, and point at the QR window.
   - Verify Android returns to **Standby Home** with the green status pill (`Connected: <HOST>`), the Windows QR window closes automatically, a Windows notification confirms pairing, and `%LOCALAPPDATA%\LanClip\session.bin` is created.
3. **Copy Only Mode, 5-Shot Queue & Zero Local Storage Check:**
   - Tap **Capture** to open the live viewfinder; snap up to 5 photos quickly (Crop OFF, Audio OFF) and verify the `500ms` cooldown, 20%-step shutter gauge, and background upload queue finish cleanly while pressing `Ctrl+V` pastes `CF_DIB` bitmaps with crisp text and opaque white background (for WebP alpha).
   - Open the Android Gallery / Files app (`DCIM/` and `Pictures/`) and confirm zero captured photos were written to disk.
4. **Copy & Auto-Paste Mode & Optional Archive:**
   - Select **Copy & Auto-Paste** (and optionally **Save Images to Documents\LanClip**) in the Windows tray menu.
   - Place cursor focus inside a browser AI chat input (e.g., Gemini, ChatGPT, Claude) on Windows, capture a photo on Android, and confirm Android reports `"Paste sent to PC"` while the image auto-pastes into the focused window (and saves under `Documents\LanClip\` when toggled ON).
5. **Reconnect on Resume/Unlock, Persistence & Unpair Flow:**
   - Exit and restart `lanclip-host.exe` (or reboot Windows). Re-open LanClip or unlock the phone (`ACTION_USER_PRESENT`) and confirm the green `Connected` badge restores automatically via `/v2/ping` (**Copy Only (Default)** restored as safe default).
   - Toggle **Enable Notifications** off in the tray menu and verify routine `/v2/ping` and `/v2/image` communications no longer raise toast banners.
   - Click **Unpair Device** on Windows and verify `%LOCALAPPDATA%\LanClip\session.bin` is deleted and Android shows `"Could Not Verify PC"`. The phone keeps its keys until you scan a new QR code or unpair it there.

---

## 4. Security Hardening & Adversarial Verification

Replace `<LAN_IP>` and `<PORT>` (default `54821`) with the PC's address from `ipconfig` and the port from `%LOCALAPPDATA%\LanClip\lanclip.log`, which hides most of the address.

1. **Browser Anti-CSRF (`Origin` / `Sec-Fetch-*` Rejection -> `403 Forbidden`):**
   ```powershell
   curl.exe -i -X POST "http://<LAN_IP>:<PORT>/v2/ping" `
     -H "Origin: https://evil.example" `
     -H "X-LanClip-Client: android-v1"
   ```
   Expected: `HTTP/1.1 403 Forbidden` with JSON error `FORBIDDEN_ORIGIN`.

2. **Missing Custom Client Header (`403 Forbidden`):**
   ```powershell
   curl.exe -i -X POST "http://<LAN_IP>:<PORT>/v2/handshake" -d "{}"
   ```
   Expected: `HTTP/1.1 403 Forbidden` (`FORBIDDEN_ORIGIN`).

3. **Old Phone App (`426 Upgrade Required`):**
   ```powershell
   curl.exe -i -X POST "http://<LAN_IP>:<PORT>/v1/ping" -H "X-LanClip-Client: android-v1"
   ```
   Expected: `HTTP/1.1 426 Upgrade Required` (`UPDATE_REQUIRED`).

4. **Disabled Mode Fail-Fast (`403 Forbidden`):**
   - Switch tray menu to **Disabled** and tap the Android shutter button .
   - Expected: the phone shows "Host disabled on PC" and nothing reaches the clipboard. An unpaired sender gets `401`, not the mode.

5. **Replay Attack & Tampering (`409 Conflict` / `400 Bad Request`):**
   - Covered deterministically in `windows-host` automated unit tests (`cargo test`): replaying an identical `LCLP` `SeqNum` returns `409 Conflict` (`REPLAY_REJECTED`), and altered frames are refused. Altered, replayed and faked answers are covered in `ResponseReaderTest` and `SessionKeysTest`.

6. **New Phone Address:**
   - Change the phone's MAC address, for example by turning off the randomized MAC for this Wi-Fi, then reconnect and send a photo.
   - Expected: the photo arrives, a security warning appears even with notifications off, and **Trust Phone's New Address** becomes available in the tray.

7. **Pre-Auth Rate Limiting (`429 Too Many Requests`):**
   - Send 6 consecutive invalid `/v2/ping` requests from the same LAN IP within 60 seconds; the 6th attempt returns `429 Too Many Requests` (`RATE_LIMITED`).

---

## 5. Camera/Audio Modes & Groq Whisper Verification

1. **Settings Guard & Disabled Mode:**
   - In Android **Settings**, try turning off both **Camera** and **Audio**; verify the last remaining toggle stays ON with a warning message.
   - Switch Windows tray mode to **Disabled**; verify Android displays **Host Disabled on PC** and blocks **Capture** (both Camera and Audio-only) while **Reconnect** and the QR scan button remain accessible.
2. **Camera-Only & Gallery Share:**
   - Camera ON, Audio OFF, Crop OFF: verify **Capture** sends immediately without the review screen.
   - Camera ON, Audio ON, Crop OFF: verify **Capture** (and Gallery Share) opens the **Review & Voice** layout.
3. **Audio-Only Mode (No `CAMERA` Permission Required):**
   - Camera OFF, Audio ON: verify **Capture** requests only `RECORD_AUDIO`, opens **Voice Note**, records up to 120s, and sends `FLAG_AUDIO_WAV`.
   - With Windows **Enable Audio Transcription (Groq)** OFF: verify `403 AUDIO_DISABLED` and zero Groq call in `lanclip.log`.
   - With Windows Audio ON and pure silence recorded: verify skipped cleanly without hallucinated text.
   - With Windows Audio ON and short `2s–4s` English clips recorded: verify `Copy Only (Default)` copies and `Copy & Auto-Paste` pastes English Latin text consistently (`whisper-large-v3` with `language=en` pinned).
4. **Bundle Mode (`Image + Audio`) & Zero-LLM Guarantee:**
   - Enable **Camera** and **Audio** on Android, snap a photo, attach a voice note, and send with Windows **Write Audio Text with Image** OFF -> verify image arrives, `audio_status` is `"ignored"`, and `lanclip.log` shows zero Groq request.
   - Turn **Write Audio Text with Image** ON: in `Copy Only (Default)`, verify `CF_DIB` and `CF_UNICODETEXT` are both written; in `Copy & Auto-Paste`, focus an AI chat input (Gemini/ChatGPT) and verify the image pastes first followed by the transcribed text after `~350ms`.
5. **Failure Isolation & Privacy Log Audit:**
   - Lock the phone mid-recording and confirm the OS microphone indicator turns off immediately.
   - Unset `GROQ_API_KEY_LANCLIP` (env and `HKCU\Environment`) or disconnect PC internet and send an image+audio bundle -> verify the image still arrives safely with a warning toast.
   - Inspect `%LOCALAPPDATA%\LanClip\lanclip.log` and confirm zero API key values, raw audio bytes, or transcript text appear.

---

## 6. Crop, Brush / Whitener & Persistence Verification

1. **Wide Unclipped Handles:** Open a full photo with **Crop after camera capture** (or **Crop shared image from gallery**) enabled. Confirm all 8 handles render unclipped inside the `12dp` inset, grab cleanly on the first try without triggering Android's edge-back gesture, and keep center `MOVE` usable on tight crops.
2. **Brush Default-Off & Crop-Focused Viewport:** Confirm **Brush** starts **disabled** on every newly opened photo. Drag a tight crop around a few lines and tap **Brush** -> verify **only** the cropped region fills the preview viewport. Exit **Brush** (toggle or system Back) -> verify the full image returns with the exact same crop selection and strokes intact.
3. **Zoom, Sizing & Pickers:**
   - Pinch-zoom (`1×–5×`) inside the cropped view and confirm no stray dot appears when pinching, rapid overlapping-finger pinches never freeze zoom, and panning clamps cleanly to crop edges.
   - Drag the logarithmic thickness slider and confirm the centered double-ring preview matches the drawn stroke width; verify **White** + Uni-ball Air Micro **Black/Blue/Red** presets, **Match Paper** (`11×11` 85th-pct), and **`+` exact picker** (`3×3` median, max 2 custom swatches, floating swatch bubble above finger).
4. **Unified Undo & Single-Pass Rotated Send:** Undo strokes (staying zoomed in), crop drags, `±90°` rotations, and an accidental **Reset**; confirm the fixed-slot **Undo** button dims when empty and pan stays clamped when Undo changes the crop. Send a cropped, rotated, brushed photo to PC and confirm exact alignment and 100% opaque coverage (zero ink bleed-through).
5. **Color Persistence & Mode Coexistence:** Capture a second photo (and force-close/reopen the app) -> confirm **Brush** starts disabled again and tapping it restores your last-selected color (including a **Match Paper** tint or **`+`** custom swatch). Confirm **Review & Voice** shows Brush/Undo above the voice strip and **Audio-Only** hides both.

---

## 7. Checks That Need Real Devices

Automated tests do not cover these:

1. **QR scanning:** time a pairing scan on the phone, also with a dim or small screen.
2. **End to end on v2:** pair, send, auto-paste and unpair.
3. **Network recovery:** change the PC's IP, put it to sleep and wake it, and switch Wi-Fi. The phone should reconnect without a new QR code.
4. **Unlock:** with LanClip open and paired, on the phone:
   - Lock for 10 s, 2 min and 15+ min, and unlock several times each. It connects without a tap.
   - Turn Wi-Fi off while locked, unlock, then turn it on. It connects by itself.
   - Quit the PC app and unlock. After the retries, **Reconnect** is the main button. Start the PC app and tap it: connected, without a QR code.
   - Unpair on the PC and unlock. **Scan QR to Re-pair** appears.
5. **Large photos:** share 50 MP and 108 MP photos on a phone with little memory.
6. **Clipboard privacy:** with **Allow Clipboard History** off, confirm nothing appears in `Win+V` or on a synced device.
7. **Phone traffic:** capture traffic from a release build while scanning. Only LAN addresses should appear.
8. **Tray:** use **Open Log Folder** and **Copy Diagnostics**, and start a second copy to see the "already running" notice.

---

## 8. Regression Checklist for 2.1.0

None of these has been checked on real devices yet.

**Delivery**

- [ ] Toggle the size slider from the tray icon 20 times; the host keeps running.
- [ ] Switch to Disabled during transcription; nothing is copied or pasted.
- [ ] Switch windows during transcription; the text is copied and the notice says so.
- [ ] Paste into a window that runs as administrator; it copies with a notice.
- [ ] Hold the clipboard open for 500 ms; delivery still succeeds.
- [ ] Move the slider from 50 KB to Original between two photos; after the first response, the next photo is uncapped.

**Unsent items**

- [ ] Fail a photo + voice send, then send a new photo; no old audio is attached.
- [ ] Turn Wi-Fi off during a send from the editor; photo, edits and voice note remain and Retry works.
- [ ] Queue five photos and drop Wi-Fi after the second; the rest can be retried.
- [ ] Toggle dark mode while editing; crop, strokes and undo remain.
- [ ] Share an image while another is open; Replace and Keep editing both work.
- [ ] Unpair on the PC during an edit, then use Scan QR in the editor; the item is still there.
- [ ] Share a 50 MP or larger image on a low-memory phone; no crash.
- [ ] Share an image, kill the app and reopen it from Recents; nothing is sent again.

**Pairing and setup**

- [ ] Set the phone clock 5 minutes ahead; pairing succeeds.
- [ ] Unpair on the phone, then pair again without using the PC's Unpair menu.
- [ ] Use 2.1.0 with 2.0.0 in both directions, including unpair.
- [ ] Pick another adapter under Network, unplug it and plug it back in.
- [ ] Turn on Start with Windows and sign in again.
- [ ] Deny the camera and microphone permissions; Open Settings opens the app's page.

**After the library updates**

- [ ] Right-click the tray icon; the menu opens, check marks change and the Network submenu works.
- [ ] Restart Explorer; the tray icon comes back.
- [ ] Scan a pairing QR code with the camera.
- [ ] Open the phone's settings sheet, crop screen and brush slider; they look and work as before.
