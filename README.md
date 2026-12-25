<p align="center">
  <img src="windows-host/assets/lanclip_icon_256.png" alt="LanClip Logo" width="128" />
</p>

# LanClip

LanClip is a local-first, post-quantum-encrypted LAN camera, crop/whitener, and voice-note bridge for Android and Windows. Capture photos (or share from your gallery) and record optional voice notes strictly in RAM on your phone, then copy or auto-paste them onto your Windows PC over private Wi-Fi—with zero cloud relays and zero photo files written to phone storage.

---

## Key Features

- **Post-Quantum + Classical Pairing (`LCLP v2`)**: Pairs via a local QR scan using NIST FIPS 203 **ML-KEM-768** + **X25519** + **HKDF-SHA256** with AES-256-GCM transcript proofs. Requests and answers are both authenticated, keys change every 256 messages, and a 64-number window blocks replays.
- **Strict LAN & Network Isolation**:
  - **Android**: Rejects public, loopback, link-local, or IPv6 endpoints (`Rfc1918Validator`), binds HTTP requests strictly to `TRANSPORT_WIFI`, seals session keys via Android Keystore AES-256-GCM + DataStore (`allowBackup="false"`), and requests no storage or location permissions.
  - **Windows**: Binds `axum` only to the active private RFC 1918 adapter IP (default port `54821`), follows network changes, checks peer subnet masks, warns about a changed phone MAC address, blocks browser headers (`Origin`, `Referer`, `Sec-Fetch-*`), enforces pre-auth rate limits, persists session keys via DPAPI (`session.bin`), and resets to **Copy Only (Default)** on startup.
- **Battery-Safe Camera, 5-Shot Queue & Configurable Modes**:
  - Opens in **Standby Home** (`CameraMode.OFF`), reconnects automatically on app resume / screen unlock (`ACTION_USER_PRESENT`), and tears down CameraX on **Close** / **Back**, `ON_STOP`, device lock (`ACTION_SCREEN_OFF`), or 60 seconds of inactivity.
  - Rapid non-crop snaps enter an in-memory **5-shot `CaptureQueue`** (`500ms` cooldown, 20%-step shutter gauge) as compressed JPEGs. Supports pinch-to-zoom, tap autofocus, zoom-reset badge, and flash toggle.
  - **Settings** sheet toggles **Camera** (default ON) and **Audio** (default OFF) with an at-least-one-enabled guard, plus **Crop after camera capture** and **Crop shared image from gallery** (`ACTION_SEND`, `content://` only).
- **Crop, Rotate & Brush / Whitener Editor**:
  - Wide, unclipped crop handles (`42dp` corner / `32dp` edge hit zones, `12dp` Crop-mode inset clear of edge-back gestures) and `±90°` rotation.
  - **Brush** starts disabled on every photo; when opened, it fits **only the cropped region** to the viewport (`1×–5×` pinch-zoom/pan, stray-dot cancellation on pinch) and restores the full image with the same crop box on exit.
  - Includes **4 opaque presets** (**White** default + Uni-ball Air Micro **Black**, **Blue**, **Red**), a **Match Paper** pipette (`11×11` 85th-percentile luminance), a **`+` exact color picker** (`3×3` median, up to 2 deduplicated custom swatches), a logarithmic thickness slider with live double-ring preview, and a fixed-slot **50-step unified Undo** (strokes, crop drags, rotations, and accidental Reset). Your last-selected color persists across photos and restarts.
  - Composites strokes non-destructively in a single crop-paint-rotate pass into opaque JPEG bytes with zero EXIF/metadata leakage.
- **Optional Voice Notes & Hardened Groq Whisper**:
  - Android records 16 kHz mono 16-bit PCM (`0.15s–120s`, chunked `16 KiB` RAM buffers, zeroed on stop/lock) for **Voice Note** (audio-only) or **Review & Voice** (image + audio bundle).
  - Windows enforces a post-auth `AudioPolicyGate` (disabled by default) and is the only side that optionally calls Groq Whisper (`whisper-large-v3`, `language=en`) over TLS 1.2+ with public-only DNS filtering, silence trimming, and transcript sanitization.
- **Windows Tray Host & Live Size Sync**:
  - Lightweight Win32 tray binary with **Copy Only (Default)**, **Copy & Auto-Paste**, **Disabled**, **Image Size** flyout slider (`50 KB`–`2900 KB` or `Original`, synced live to Android), **Save Images to Documents\LanClip**, **Enable Audio Transcription (Groq)**, **Write Audio Text with Image**, **Allow Clipboard History** (off by default), **Enable Notifications**, **Start with Windows** (off by default), **Network** (automatic, or a fixed adapter), **Show Pairing QR** (`120s` TTL), **Trust Phone's New Address**, **Unpair Device**, **Open Log Folder** and **Copy Diagnostics**.
- **Production Hardening**:
  - Zero Android runtime temp photo files, release log stripping (`CameraXConfig` `Log.ERROR` + R8 `keepRules`), single shared `OkHttpClient` pool, `2 MiB` rotating metadata-only Windows logs, and signed R8-optimized Android release builds.

---

## Project Structure

```text
LanClip/
├── app/                     # Android client (Kotlin, Compose, CameraX, ZXing, Bouncy Castle)
│   ├── src/main/
│   │   ├── java/com/lanclip/app/
│   │   │   ├── audio/       # Chunked RAM-only 16 kHz PCM recorder & media bundle encoder
│   │   │   ├── camera/      # CameraX capture, CaptureQueue (max 5), Crop/Brush geometry & JPEG encoder
│   │   │   ├── crypto/      # ML-KEM-768 + X25519 handshake, LCLP frames & Keystore-sealed DataStore
│   │   │   ├── network/     # RFC 1918 validator, Wi-Fi monitor, PC discovery & OkHttp LAN client
│   │   │   ├── qr/          # Offline ZXing QR pairing frame analyzer
│   │   │   └── ui/          # Standby Home, ActiveCameraContent, CropImageScreen (Brush/Undo), ViewModel
│   │   └── keepRules/       # R8 log stripping
│   └── src/test/            # JVM unit tests (crypto, storage, network, view model flows, media)
├── windows-host/            # Windows tray receiver (Rust, Win32, Axum, ml-kem, x25519-dalek, DPAPI)
│   └── src/                 # LAN server, sessions, discovery, audio/Groq, clipboard & tray UI
├── scripts/                 # Interop test, release packaging & per-user installer
└── docs/
    ├── ARCHITECTURE.md      # HLD, component diagrams, LCLP v2 wire format, security & limits
    ├── VERIFICATION.md      # Firewall setup, build commands, E2E/audio/brush & security checks
    ├── SYSTEM_IMPROVEMENTS.md      # Stability, security, performance, quality & operations, with status
    └── FUNCTIONAL_IMPROVEMENTS.md  # Backlog: user-visible bugs, limitations & feature ideas
```

---

## Getting Started

### Prerequisites

- **Windows PC**: Windows 10/11 (`x86_64`), Rust toolchain (`cargo`), and an active Private Wi-Fi profile.
- **Android Phone**: Android 8.0+ (`minSdk = 26`, `targetSdk = 35`), connected to the same private Wi-Fi network.
- **Android Build Environment**: JDK 11+ / Android Studio SDK (`compileSdk = 37`).
- **Optional (Audio Transcription only)**: Set `GROQ_API_KEY_LANCLIP` as a Windows user environment variable (`HKCU\Environment`) and enable audio in the tray menu.

### 1. Build & Run Windows Host

From `windows-host/`:

```powershell
cargo test
cargo build --release
```

Run the host binary (starts silently in the Windows notification area):

```powershell
.\target\release\lanclip-host.exe
```

If prompted by Windows Firewall, allow inbound TCP traffic on port `54821` for the **Private** network profile only (see [docs/VERIFICATION.md](docs/VERIFICATION.md) for the exact PowerShell command).

### 2. Build & Install Android App

From the repository root:

```powershell
# Run JVM unit tests
.\gradlew.bat :app:testDebugUnitTest

# Build debug APK
.\gradlew.bat :app:assembleDebug

# Install onto a connected device via ADB
adb install -r app\build\outputs\apk\debug\app-debug.apk
```

#### Signed Release Build (`:app:assembleRelease`)

To build a R8-optimized, signed release APK, create a gitignored `keystore.properties` file in the repository root:

```properties
storeFile=lanclip-release.jks
storePassword=your-store-password
keyAlias=lanclip
keyPassword=your-key-password
```

Then run:

```powershell
.\gradlew.bat :app:assembleRelease
```

The signed APK is output to `app/build/outputs/apk/release/app-release.apk`. *(If switching from a debug install, uninstall `com.lanclip.app` first due to signing-key mismatch.)*

### 3. Package a Release

```powershell
.\scripts\package-release.ps1   # builds both apps into dist\<version> with SHA256SUMS.txt
```

It includes `install.ps1`, which installs the host for the current user, adds the Private firewall rule and can start it at sign-in (`-Autostart`). Pass `-CertificateThumbprint` to sign the host. See [CHANGELOG.md](CHANGELOG.md).

---

## Usage

1. Launch `lanclip-host.exe` on Windows and click **Show Pairing QR** from the system tray menu.
2. Open **LanClip** on Android, tap **Scan Pairing QR**, grant camera access when prompted, and point at the QR window.
3. Once paired, tap **Capture** (or share an image from your gallery):
   - **Camera-only (Crop OFF):** Snaps go straight to your PC via the 5-shot background queue.
   - **Crop / Review & Voice:** Adjust the wide crop handles or `±90°` rotate, tap **Brush** to white out or mark up inside the crop-focused viewport (pinch to zoom, **Match Paper** / **`+`** picker, thickness slider, **Undo**), optionally attach a voice note, and tap **Send to PC**.
   - **Audio-only (Camera OFF, Audio ON):** Requests only `RECORD_AUDIO`, opens **Voice Note**, and sends encrypted audio for transcription.
4. Use the Windows tray icon to switch modes (**Copy Only (Default)**, **Copy & Auto-Paste**, **Disabled**), adjust **Image Size** (`50 KB` – `Original`), toggle **Save Images to Documents\LanClip**, **Enable Audio Transcription (Groq)**, **Write Audio Text with Image**, **Enable Notifications**, or **Unpair Device**.
5. If a send fails, the item stays on the phone until you tap **Retry** or **Discard**. Unsent items are kept in memory only, so closing the app deletes them.

> **Start with Windows:** Task Manager can disable a startup app without removing its entry. If LanClip does not start although the menu item is ticked, check **Task Manager > Startup apps**.

---

## Documentation

- [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md) — System/component HLD, `LCLP v2` wire format, security/audio boundary, storage & limits.
- [docs/VERIFICATION.md](docs/VERIFICATION.md) — Private Firewall setup, build/test commands, E2E/audio/brush checks, and adversarial verification.
- [docs/SYSTEM_IMPROVEMENTS.md](docs/SYSTEM_IMPROVEMENTS.md) — Stability, security, performance, quality and operations items, with status.
- [docs/FUNCTIONAL_IMPROVEMENTS.md](docs/FUNCTIONAL_IMPROVEMENTS.md) — Backlog of user-visible bugs, limitations, and feature ideas.

---

## License

Copyright (c) 2026 Siddhartha Sadhukhan. All Rights Reserved.
