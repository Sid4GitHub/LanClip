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
cargo test
cargo build --release
```

Expected release binary: `windows-host\target\release\lanclip-host.exe` (subsystem `windows`, no console window). Runtime logs are written with size rotation to `%LOCALAPPDATA%\LanClip\lanclip.log`.

### 2.2 Android Client (Gradle / Kotlin)

Run from repository root:

```powershell
.\gradlew.bat :app:testDebugUnitTest
.\gradlew.bat :app:assembleDebug
```

Install debug APK to a USB-connected phone on the same Private Wi-Fi:

```powershell
adb install -r app\build\outputs\apk\debug\app-debug.apk
```

---

## 3. Functional End-to-End Pairing & Clipboard Tests

1. **Startup Safe Default:** Launch `lanclip-host.exe`. Verify the LanClip tray icon appears in the Windows notification area without stealing foreground focus, and confirm the tray menu has **Copy Only** checked by default and **Enable Notifications** checked.
2. **QR Pairing & MAC Binding:**
   - Click **Show Pairing QR** in the tray menu. Confirm a non-focus-stealing QR popup renders crisply with a 120-second countdown.
   - Open **LanClip** on Android, grant `CAMERA` permission, tap **Scan QR**, and point at the QR window.
   - Verify Android transitions to the live viewfinder showing the green status pill (`Connected: <HOST>`), the Windows QR window closes automatically, a Windows notification confirms pairing, and `%LOCALAPPDATA%\LanClip\session.bin` is created.
3. **Copy Only Mode & Zero Local Storage Check:**
   - Focus Notepad or an AI chat window on Windows; capture a document or diagram on Android.
   - Verify Android shows `"Copied to PC"` and does **not** paste automatically. Press `Ctrl+V` manually on Windows to verify the `CF_DIB` bitmap pastes cleanly with crisp text and opaque white background (for WebP alpha).
   - Open the Android Gallery / Files app (`DCIM/` and `Pictures/`) and confirm zero captured photos were written to disk.
4. **Copy & Auto-Paste Mode:**
   - Select **Copy & Auto-Paste** in the Windows tray menu.
   - Place cursor focus inside a browser AI chat input (e.g., Gemini, ChatGPT, Claude) on Windows, capture a photo on Android, and confirm Android reports `"Pasted to PC"` while the image auto-pastes into the focused window.
5. **Persistence Across Reboot & Unpair Flow:**
   - Exit and restart `lanclip-host.exe` (or reboot Windows). Re-open LanClip on Android and confirm the green `Connected` badge restores automatically via `/v1/ping` (`Copy Only` mode restored as safe default).
   - Toggle **Enable Notifications** off in the tray menu and verify routine `/v1/ping` and `/v1/image` communications no longer raise toast banners.
   - Click **Unpair Device** on Windows and verify `%LOCALAPPDATA%\LanClip\session.bin` is deleted and Android updates to `"Session Expired — Scan QR to Re-pair"`.

---

## 4. Security Hardening & Adversarial Verification

Replace `<LAN_IP>` and `<PORT>` (default `54821`) with the bound address printed in `%LOCALAPPDATA%\LanClip\lanclip.log`.

1. **Browser Anti-CSRF (`Origin` / `Sec-Fetch-*` Rejection -> `403 Forbidden`):**
   ```powershell
   curl.exe -i -X POST "http://<LAN_IP>:<PORT>/v1/ping" `
     -H "Origin: https://evil.example" `
     -H "X-LanClip-Client: android-v1"
   ```
   Expected: `HTTP/1.1 403 Forbidden` with JSON error `FORBIDDEN_ORIGIN`.

2. **Missing Custom Client Header (`403 Forbidden`):**
   ```powershell
   curl.exe -i -X POST "http://<LAN_IP>:<PORT>/v1/handshake" -d "{}"
   ```
   Expected: `HTTP/1.1 403 Forbidden` (`FORBIDDEN_ORIGIN`).

3. **Handshake Rejected After Pairing (`403 Forbidden`):**
   ```powershell
   curl.exe -i -X POST "http://<LAN_IP>:<PORT>/v1/handshake" `
     -H "X-LanClip-Client: android-v1" `
     -H "Content-Type: application/json" `
     -d "{}"
   ```
   Expected: `HTTP/1.1 403 Forbidden` (`ALREADY_PAIRED`).

4. **Disabled Mode Fail-Fast (`403 Forbidden`):**
   - Switch tray menu to **Disabled** and tap the Android shutter button (or send `/v1/image` with `X-LanClip-Client: android-v1`).
   - Expected: `HTTP/1.1 403 Forbidden` (`DISABLED`).

5. **Replay Attack & Tampering (`409 Conflict` / `400 Bad Request`):**
   - Covered deterministically in `windows-host` automated unit tests (`cargo test`): replaying an identical `LCLP` `SeqNum` returns `409 Conflict` (`REPLAY_REJECTED`), and flipping any header or ciphertext byte returns `400 Bad Request`.

6. **MAC Mismatch Forced Warning (`403 MAC_MISMATCH`):**
   - With notifications **disabled** in the tray menu, send a request from a second LAN device on the same Wi-Fi subnet (`X-LanClip-Client: android-v1`) while paired to the first phone.
   - Expected: Windows host returns `403 Forbidden` (`MAC_MISMATCH`) **and** pushes a Windows Security Warning toast notification despite routine notifications being disabled.

7. **Pre-Auth Rate Limiting (`429 Too Many Requests`):**
   - Send 6 consecutive invalid `/v1/handshake` or `/v1/ping` requests from the same LAN IP within 60 seconds; the 6th attempt returns `429 Too Many Requests` (`RATE_LIMITED`).

---

## 5. Camera/Audio Modes & Groq Whisper Verification

1. **Settings Guard & Disabled Mode:**
   - In Android **Settings**, try turning off both **Camera** and **Audio**; verify the last remaining toggle stays ON with a warning message.
   - Switch Windows tray mode to **Disabled**; verify Android displays **Host Disabled on PC** and blocks **Capture** (both Camera and Audio-only) while **Scan Pairing QR** and Retry remain accessible.
2. **Camera-Only & Gallery Share:**
   - Camera ON, Audio OFF, Crop OFF: verify **Capture** sends immediately without the review screen.
   - Camera ON, Audio ON, Crop OFF: verify **Capture** (and Gallery Share) opens the **Review & Voice** layout.
3. **Audio-Only Mode (No `CAMERA` Permission Required):**
   - Camera OFF, Audio ON: verify **Capture** requests only `RECORD_AUDIO`, opens **Voice Note**, records up to 120s, and sends `FLAG_AUDIO_WAV`.
   - With Windows **Enable Audio Transcription (Groq)** OFF: verify `403 AUDIO_DISABLED` and zero Groq call in `lanclip.log`.
   - With Windows Audio ON and pure silence recorded: verify skipped cleanly without hallucinated text.
   - With Windows Audio ON and speech recorded: verify `Copy Only` copies text and `Copy & Auto-Paste` pastes text into the focused window.
4. **Bundle Mode (`Image + Audio`) & Zero-LLM Guarantee:**
   - Enable **Camera** and **Audio** on Android, snap a photo, attach a voice note, and send with Windows **Write Audio Text with Image** OFF -> verify image arrives, `audio_status` is `"ignored"`, and `lanclip.log` shows zero Groq request.
   - Turn **Write Audio Text with Image** ON: in `Copy Only`, verify `CF_DIB` and `CF_UNICODETEXT` are both written; in `Copy & Auto-Paste`, focus an AI chat input (Gemini/ChatGPT) and verify the image pastes first followed by the transcribed text after `~350ms`.
5. **Failure Isolation & Privacy Log Audit:**
   - Lock the phone mid-recording and confirm the OS microphone indicator turns off immediately.
   - Unset `GROQ_API_KEY_LANCLIP` (or disconnect PC internet) and send an image+audio bundle -> verify the image still arrives safely with a warning toast.
   - Inspect `%LOCALAPPDATA%\LanClip\lanclip.log` and confirm zero API key values, raw audio bytes, or transcript text appear.
