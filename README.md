<p align="center">
  <img src="windows-host/assets/lanclip_icon_256.png" alt="LanClip Logo" width="128" />
</p>

# LanClip

LanClip is a local-first, post-quantum-encrypted LAN camera-to-clipboard bridge for Android and Windows. Snap a photo directly into volatile memory on your phone and copy or auto-paste it as a bitmap (`CF_DIB`) onto your Windows PC over private Wi-Fi—with zero cloud relays and zero photo files written to phone storage.

---

## Key Features

- **Post-Quantum + Classical Pairing (`LCLP` v1)**: Pairs over a local QR scan using NIST FIPS 203 **ML-KEM-768** + **X25519** + **HKDF-SHA256**, verified with AES-256-GCM transcript proofs, and transports images inside AES-256-GCM frames with monotonic sequence replay protection (`SeqNum`).
- **Strict LAN & Network Isolation**:
  - **Android**: Refuses public, loopback, link-local, or IPv6 endpoints (`Rfc1918Validator`), binds HTTP requests strictly to `TRANSPORT_WIFI`, seals session keys via Android Keystore AES-256-GCM + DataStore, and avoids storage/location permissions.
  - **Windows**: Binds `axum` only to the active private RFC 1918 adapter IP (default port `54821`), checks peer subnet masks and L2 ARP MAC addresses, blocks browser-originated headers (`Origin`, `Referer`, `Sec-Fetch-*`), enforces pre-auth rate limits, persists session keys via DPAPI (`CryptProtectData`), and resets to **Copy Only** on startup.
- **Battery-Safe Camera & Pinch-to-Zoom UX**:
  - Opens in **Standby Home** (`CameraMode.OFF`) and unmounts CameraX on **Back** / **Close**, after QR pairing, on background (`ON_STOP`), and after 60 seconds of inactivity.
  - Supports two-finger pinch-to-zoom across hardware zoom bounds (`ZoomState`), isolated single-tap autofocus, a live zoom pill (`1.0x` tap-to-reset), and flash toggle.
- **Windows Tray Host & Image Size Control**:
  - Lightweight Win32 tray binary with **Show Pairing QR** (`120s` TTL), mode selection (**Copy Only (Default)**, **Copy & Auto-Paste**, **Disabled**), WinRT toast notifications, and a live **Image Size** flyout slider (`50 KB` – `2900 KB`, or `Original`) synced automatically to Android's adaptive compression pipeline.
- **Production Hardening**:
  - Zero Android runtime disk caches or temp photo files, no app logcat output in release (`CameraXConfig` `Log.ERROR` + R8 log stripping), shared `OkHttpClient` pool with cleanup on exit, and full R8 optimization + signing support.

---

## Project Structure

```text
LanClip/
├── app/                     # Android client (Kotlin, Jetpack Compose, CameraX, ML Kit, Bouncy Castle)
│   ├── src/main/
│   │   ├── java/com/lanclip/app/
│   │   │   ├── camera/      # In-memory ImageProxy capture, upright rotation & byte-budget sizing
│   │   │   ├── crypto/      # ML-KEM-768 + X25519 handshake, LCLP frames & Keystore-sealed DataStore
│   │   │   ├── network/     # RFC 1918 validator, Wi-Fi Network monitor & OkHttp LAN client
│   │   │   ├── qr/          # ML Kit QR pairing frame analyzer
│   │   │   └── ui/          # Standby Home, ActiveCameraContent (zoom/AF/flash), and ViewModel state
│   │   └── keepRules/       # R8 keep rules for ComponentRegistrar constructors & log stripping
│   └── src/test/            # JVM unit tests (crypto vectors, RFC 1918, state, image sizing, zoom)
├── windows-host/            # Windows tray receiver (Rust, Win32, Axum, ml-kem, x25519-dalek, DPAPI)
│   └── src/                 # Adapter selection, LAN HTTP server, QR popup, size slider & CF_DIB clipboard
└── docs/
    ├── ARCHITECTURE.md      # Protocol wire format, crypto flow, and threat model
    └── VERIFICATION.md      # Firewall rule setup, functional tests, and security checks
```

---

## Getting Started

### Prerequisites

- **Windows PC**: Windows 10/11 (`x86_64`), Rust toolchain (`cargo`), and an active Private Wi-Fi profile.
- **Android Phone**: Android 8.0+ (`minSdk = 26`, `targetSdk = 35`), connected to the same private Wi-Fi network.
- **Android Build Environment**: JDK 11+ / Android Studio SDK (`compileSdk = 37`).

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

The signed APK is output to `app/build/outputs/apk/release/app-release.apk`.

---

## Usage

1. Launch `lanclip-host.exe` on Windows and click **Show Pairing QR** from the system tray menu.
2. Open **LanClip** on Android, tap **Scan Pairing QR**, grant camera access when prompted, and point at the QR window.
3. Once paired, tap **Open Camera**, frame your subject (pinch to zoom, tap to focus, tap the zoom badge to reset to `1.0x`), and press the shutter button.
4. Use the Windows tray icon to switch modes (**Copy Only (Default)**, **Copy & Auto-Paste**, **Disabled**), adjust the **Image Size** slider (`50 KB` – `Original`), toggle notifications, or **Unpair Device**.

---

## Documentation

- [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md) — Cryptographic protocol specification (`LCLP` v1), adapter selection, and security controls.
- [docs/VERIFICATION.md](docs/VERIFICATION.md) — Private Firewall setup, build commands, and adversarial security verification steps.

---

## License

Copyright (c) 2026 Siddhartha Sadhukhan. All Rights Reserved.
