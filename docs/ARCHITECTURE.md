# LanClip Architecture Reference, HLD & Wire Protocol Specification

| Field | Value |
| :--- | :--- |
| **Status** | Current (matches repository source) |
| **Protocol Version** | `LCLP v1` (QR pairing `v = 1`, bundle envelope `0x01`) |
| **Android Client** | `:app` (`com.lanclip.app`) — `minSdk 26`, `targetSdk 35`, `compileSdk 37`, Kotlin `2.3.21`, Jetpack Compose |
| **Windows Host** | `windows-host` (`lanclip-host.exe`) — Windows 10/11 `x86_64`, Rust Edition `2021`, `#![windows_subsystem = "windows"]` |
| **Primary Transport** | Private LAN IPv4 (RFC 1918), HTTP/1.1 carrying `AES-256-GCM` `LCLP v1` frames (default port `54821`) |
| **Cryptography** | NIST FIPS 203 `ML-KEM-768` + RFC 7748 `X25519` + RFC 5869 `HKDF-SHA256` + `AES-256-GCM` |
| **Last Verified** | 2026-12-20 |
| **Related Docs** | [README.md](../README.md) · [VERIFICATION.md](VERIFICATION.md) |

---

## Table of Contents

1. [Executive Summary and Architectural Goals](#1-executive-summary-and-architectural-goals)
2. [System Context and High-Level Design](#2-system-context-and-high-level-design)
3. [Component-Level High-Level Design](#3-component-level-high-level-design)
4. [Lifecycle and State Machines](#4-lifecycle-and-state-machines)
5. [End-to-End Runtime Flows](#5-end-to-end-runtime-flows)
6. [Cryptographic Protocol Specification](#6-cryptographic-protocol-specification)
7. [HTTP API and Error Contract](#7-http-api-and-error-contract)
8. [Audio Pipeline and Hardened Outbound Boundary](#8-audio-pipeline-and-hardened-outbound-boundary)
9. [Persistence, Configuration and Observability](#9-persistence-configuration-and-observability)
10. [Threat Model and Security Architecture](#10-threat-model-and-security-architecture)
11. [Build, Packaging and Release Hardening](#11-build-packaging-and-release-hardening)
12. [Architecture Decision Records](#12-architecture-decision-records)
13. [Testing and Verification Matrix](#13-testing-and-verification-matrix)

---

## 1. Executive Summary and Architectural Goals

LanClip is a **local-first, post-quantum-hardened LAN media-to-clipboard bridge** that captures photos, shared gallery images, and optional voice notes strictly into volatile memory (RAM) on Android and injects them as `CF_DIB` bitmaps and sanitized `CF_UNICODETEXT` transcripts into the Windows 10/11 system clipboard over private Wi-Fi. Android remains strictly LAN-only with zero storage or location permissions and zero cloud relays; outbound internet egress exists **only** on Windows when the user explicitly enables Groq Whisper transcription.

### 1.1 Quality Attributes and Non-Negotiable Invariants

| Attribute | Requirement | Enforcement Mechanism |
| :--- | :--- | :--- |
| **Confidentiality & PQ Readiness** | Protect LAN traffic against passive harvest-now-decrypt-later eavesdropping and active tampering. | Hybrid `ML-KEM-768` + `X25519` + `HKDF-SHA256` session keys (`k_c2s`, `k_s2c`); `AES-256-GCM` over every `LCLP` frame with full 46-byte header bound as AAD. |
| **Zero Disk Footprint (Android)** | No captured photos, shared bitmaps, or PCM voice clips persisted on phone storage. | `ImageProxy` in RAM, `SharedImageDecoder` streams `content://` directly to RAM, fixed `16 KiB` `ChunkedPcmBuffer`, zero storage permissions, `allowBackup="false"`, `datastore/` excluded from backup and transfer. |
| **Network Isolation** | Never leak LAN media over cellular, public IPs, loopback, link-local, or IPv6, and never expose the host to arbitrary browsers. | Android `Rfc1918Validator` + `TRANSPORT_WIFI` `socketFactory`; Windows binds strictly to `<lan_ipv4>:<port>`, checks adapter subnet mask, checks L2 `SendARP` MAC, rejects browser headers, enforces `X-LanClip-Client: android-v1`. |
| **Fail-Closed Safe Defaults** | Prevent accidental auto-paste, unauthorized transcription, or session hijack. | Host resets to `CopyOnly` on every launch; `audio_enabled`, `audio_write_enabled`, and `save_to_documents` default to `false`; re-pairing requires explicit **Unpair Device** first; `AudioPolicyGate` yields an unforgeable `TranscriptionPermit`. |
| **Replay & Crash Safety** | Never reuse an `AES-256-GCM` nonce or allow a replayed frame after restart. | Android allocates and persists monotonic `SeqNum` via `SessionStore` mutex *before* encrypting; Windows rejects `seq_num <= last_seq_num` with `409 REPLAY_REJECTED` and persists `last_seq_num` via DPAPI *before* invoking Groq. |
| **Battery & Resource Hygiene** | Do not drain battery or retain large bitmaps while idle. | App starts in Standby Home (`CameraMode.OFF`), unmounts CameraX on close/`ON_STOP`/device lock/60s idle, stores queued captures as compressed JPEG frames (`max 5`), caps decode alloc at `128 MiB`, shares one `OkHttpClient` pool. |

### 1.2 Explicit Non-Goals

- **No cloud relay or WAN traversal:** Pairing and transfer operate solely on a single RFC 1918 IPv4 subnet.
- **No Android internet egress:** Voice-note transcription is never called from the phone; `Rfc1918Validator` blocks non-private hosts in both DNS resolution and URL validation.
- **No concurrent multi-phone pairing:** Each Windows host holds at most one active `SessionState` bound to one paired device and MAC address.
- **No UIPI elevation bypass:** Standard-user `SendInput` (`Ctrl+V`) intentionally does not bypass Windows UIPI into Administrator windows.

---

## 2. System Context and High-Level Design

### 2.1 System Context and Trust Boundaries (C4 Level 1)

```mermaid
flowchart TB
    User(["User (Phone + Windows PC)"])

    subgraph AndroidZone["Trust Boundary: Android Device (LAN-Only, RAM-Only)"]
        AndroidApp["LanClip Android App (com.lanclip.app)"]
        Keystore["Android Keystore + Jetpack DataStore"]
        Gallery["Other Apps (ACTION_SEND image/*)"]
        AndroidApp --> Keystore
        Gallery --> AndroidApp
    end

    subgraph LanZone["Trust Boundary: Private Wi-Fi Subnet (RFC 1918 IPv4)"]
        Wire["HTTP/1.1 + LCLP v1 Frames (AES-256-GCM)"]
    end

    subgraph WinZone["Trust Boundary: Windows 10/11 Host (Local User)"]
        Host["lanclip-host.exe (Tray + Axum Server)"]
        Dpapi["%LOCALAPPDATA%\\LanClip (DPAPI + Prefs + Log)"]
        WinOS["Windows OS (Clipboard, SendInput, SendARP, WinRT Toast)"]
        Docs["Documents\\LanClip (Opt-In Image Archive)"]
        Host --> Dpapi
        Host --> WinOS
        Host --> Docs
    end

    subgraph ExtZone["External Trust Boundary (Opt-In Egress Only)"]
        Groq["api.groq.com:443 (Groq Whisper API, TLS 1.2/1.3)"]
    end

    User -->|"Touch, Camera, Mic, Gallery Share"| AndroidApp
    User -->|"Tray Menu, Pairing QR, Image Size Slider"| Host
    AndroidApp -->|"QR Scan (Out-of-Band Visual Channel)"| Host
    AndroidApp -->|"POST /v1/handshake, /v1/ping, /v1/image"| Wire
    Wire --> Host
    Host -.->|"Only if AudioPolicyGate permits"| Groq
```

### 2.2 Container, Process and Execution Topology (System HLD — C4 Level 2)

```mermaid
flowchart LR
    subgraph Phone["Android Process (com.lanclip.app)"]
        MainUI["Main Thread (Compose UI + Activity Lifecycle)"]
        VM["LanClipViewModel (viewModelScope)"]
        CapExec["Single-Thread Executor (lanclip-capture)"]
        QrExec["QR Analysis Executor (ML Kit)"]
        DefPool["Dispatchers.Default (Encode / Crop / Decode)"]
        IoPool["Dispatchers.IO (OkHttp + DataStore + AudioRecord)"]
        StorePhone["lanclip_session DataStore (Keystore AES-256-GCM)"]

        MainUI --> VM
        VM --> CapExec
        VM --> QrExec
        VM --> DefPool
        VM --> IoPool
        IoPool --> StorePhone
    end

    subgraph PC["Windows Process (lanclip-host.exe)"]
        WinMain["Main Thread (Win32 GetMessageW Pump, STA COM)"]
        WakeWin["HWND_MESSAGE Wake Window (WM_APP + 1..3)"]
        TokioRt["Tokio Multi-Thread Runtime (lanclip-net)"]
        Blocking["spawn_blocking Pool (AEAD, Decode, SendARP, DPAPI, Clipboard, VAD)"]
        DiskPC["%LOCALAPPDATA%\\LanClip (session.bin, prefs.json, lanclip.log)"]

        TokioRt -->|"mpsc::channel(64) + PostMessageW"| WakeWin
        WakeWin --> WinMain
        TokioRt --> Blocking
        Blocking --> DiskPC
        WinMain -->|"RwLock SharedState"| TokioRt
    end

    IoPool <-->|"Wi-Fi SocketFactory <-> Bound RFC 1918 TCP Listener"| TokioRt
```

### 2.3 Technology Stack

| Layer | Android (`:app`, [libs.versions.toml](../gradle/libs.versions.toml)) | Windows (`windows-host`, [Cargo.toml](../windows-host/Cargo.toml)) |
| :--- | :--- | :--- |
| **Language / Runtime** | Kotlin `2.3.21`, Coroutines, AGP `9.5.3` | Rust `2021`, `tokio` multi-thread runtime |
| **UI / Shell** | Jetpack Compose BOM `2026.09.00`, Material 3, Activity Compose `1.13.0`, Lifecycle `2.11.1` | `tray-icon 0.21`, raw Win32 GDI/Common Controls (`windows 0.58`), WinRT Toast notifications |
| **Media / Vision** | CameraX `1.7.0`, ML Kit Barcode Scanning `17.3.0`, `ExifInterface 1.4.2`, `AudioRecord` | `image 0.25` (`jpeg`, `webp`, `png`; default features off), `qrcode 0.14` |
| **HTTP / Networking** | OkHttp `5.5.1` (HTTP/1.1 only, no redirects), Android `ConnectivityManager` | `axum 0.8`, `tower 0.5`, `http 1`; `reqwest 0.12` (`rustls-tls-webpki-roots`, `multipart`, `json`) |
| **Cryptography** | Bouncy Castle `bcprov-jdk18on 1.87` lightweight API, JCA `AES/GCM/NoPadding`, Android Keystore | `ml-kem 0.2.1`, `x25519-dalek 2.0`, `hkdf 0.12`, `sha2 0.10`, `aes-gcm 0.10`, `subtle 2.6`, `zeroize 1.8` |
| **Persistence / Config** | Jetpack DataStore Preferences `1.3.0` sealed by `KeystoreCipher` | Windows DPAPI (`CryptProtectData` / `CryptUnprotectData`), atomic JSON `prefs.json` |
| **Diagnostics / Errors** | R8 log stripping (`Log.v/d/i/w`), CameraX `Log.ERROR` limiter | `tracing 0.1`, `tracing-subscriber 0.3`, `SizeBoundedLogWriter` (`2 MiB`), `anyhow 1`, `thiserror 2` |

---

## 3. Component-Level High-Level Design

### 3.1 Android Client Component HLD (C4 Level 3)

```mermaid
flowchart TB
    subgraph Lifecycle["App Shell and Lifecycle"]
        App["LanClipApplication (CameraX Log.ERROR + Back Camera Limiter)"]
        Act["MainActivity (Permissions, ACTION_SEND, Lock/Unlock Receiver)"]
    end

    subgraph Presentation["Presentation Layer (ui/)"]
        MainScr["LanClipScreen (StandbyHome, ActiveCamera, SettingsSheet)"]
        CropScr["CropImageScreen (Crop Canvas, AudioOnlyStudio, DockedVoiceNoteStrip)"]
        VM["LanClipViewModel + LanClipStateTransitions"]
    end

    subgraph Media["Capture, Queue, Crop and Audio"]
        CamProv["CameraXImagePayloadProvider"]
        Queue["CaptureQueue (max 5, 500ms cooldown, generation guard)"]
        Decoder["SharedImageDecoder (content:// + EXIF)"]
        Encoder["ImagePayloadEncoder (4096px q=90 / 50-2900 KB)"]
        Geom["CropGeometry (NormalizedCropRect, 9 handles)"]
        AudioRec["AudioPayloadRecorder (16 kHz PCM, 16 KiB chunks)"]
    end

    subgraph SecurityNet["QR, Crypto, Storage and LAN Transport"]
        Qr["QrPairingAnalyzer (ML Kit QR -> PairingQrData)"]
        Kem["HybridKemHandshake (ML-KEM-768 + X25519 + HKDF)"]
        Frame["FrameCipher (46B LCLP v1 AES-256-GCM)"]
        Store["SessionStore + KeystoreCipher (DataStore + Keystore)"]
        Wifi["WifiNetworkMonitor (TRANSPORT_WIFI handle)"]
        Val["Rfc1918Validator (Strict Private IPv4)"]
        Client["LanClipClient (Shared OkHttp Pool + Timeouts)"]
    end

    Act --> MainScr
    Act --> CropScr
    Act --> VM
    MainScr --> Qr
    MainScr --> CamProv
    CropScr --> Geom
    VM --> Queue
    VM --> CamProv
    VM --> Decoder
    VM --> Encoder
    VM --> AudioRec
    VM --> Store
    VM --> Wifi
    VM --> Client
    Qr --> Kem
    CamProv --> Encoder
    CamProv --> Geom
    Client --> Frame
    Client --> Kem
    Client --> Val
    Client --> Wifi
    Store --> Val
```

#### Android Component Responsibility Matrix

| Package / Component | Source File | Core Responsibilities | Threading & Security Invariants |
| :--- | :--- | :--- | :--- |
| `LanClipApplication` | [LanClipApplication.kt](../app/src/main/java/com/lanclip/app/LanClipApplication.kt) | Implements `CameraXConfig.Provider`; restricts CameraX logging to `Log.ERROR` and limits probing to `DEFAULT_BACK_CAMERA`. | Prevents CameraX log spam and unused front-camera probing. |
| `MainActivity` | [MainActivity.kt](../app/src/main/java/com/lanclip/app/MainActivity.kt) | Requests `CAMERA` / `RECORD_AUDIO` just-in-time; handles `ACTION_SEND` (`image/*`); registers `BroadcastReceiver` for `ACTION_SCREEN_OFF` and `ACTION_USER_PRESENT` with `500ms` reconnect dedupe; triggers lock/stop teardown. | `launchMode="singleTask"`, portrait locked, `enableEdgeToEdge()`, `enableOnBackInvokedCallback="true"`. |
| `LanClipScreen` | [LanClipScreen.kt](../app/src/main/java/com/lanclip/app/ui/LanClipScreen.kt) | Renders `StandbyHomeContent` (`CameraMode.OFF`), `ActiveCameraContent` (`CAPTURE` / `QR_SCAN` with pinch-to-zoom, single-tap AF, flash, queue gauge shutter), `LanClipSettingsSheet`, status/zoom pills, and 3:4 viewport sizing. | Unmounts CameraX whenever `cameraMode == OFF`; isolates zoom gestures from single-tap AF. |
| `CropImageScreen` | [CropImageScreen.kt](../app/src/main/java/com/lanclip/app/ui/CropImageScreen.kt) | Renders interactive crop/rotate canvas, `AudioOnlyStudioCard`, and `DockedVoiceNoteStrip` with live waveform bars (`WaveformLevelBars`). | Operates strictly on in-memory `Bitmap` and amplitude/duration flows. |
| `LanClipViewModel` | [LanClipViewModel.kt](../app/src/main/java/com/lanclip/app/ui/LanClipViewModel.kt) | Owns `LanClipUiState`, pure `LanClipStateTransitions`, `hardwareCaptureMutex`, `wireSeqMutex`, `60s` camera idle close (`CAMERA_IDLE_TIMEOUT_MS`), `3s` Wi-Fi cold-start wait, `300ms` transient retry, and batch worker lifecycle. | Pure state transitions are unit-tested without Android runtime; cancels/wipes all pending captures and recorded audio on lock/error/unpair. |
| `CameraXImagePayloadProvider` | [CameraXImagePayloadProvider.kt](../app/src/main/java/com/lanclip/app/camera/CameraXImagePayloadProvider.kt) | Captures `ImageProxy` in RAM (`12s` hardware timeout) into compressed `CapturedRawFrame` (`JPEG`), or decodes upright `Bitmap` for crop editing; supports non-JPEG fallback compression (`q=95`). | Always closes `ImageProxy` in `finally`; wipes raw JPEG bytes immediately after decode. |
| `CaptureQueue<T>` | [CaptureQueue.kt](../app/src/main/java/com/lanclip/app/camera/CaptureQueue.kt) | Bounded FIFO coordinator (`MAX_CAPTURE_QUEUE_SIZE = 5`, `SHUTTER_COOLDOWN_MS = 500ms`) tracking hardware reservations, waiting frames, and active worker under one lock. | `drainAndWipe()` increments `sessionGeneration` so late hardware completions cannot re-enter an aborted batch; wipes every waiting frame. |
| `ImagePayloadEncoder` | [ImagePayloadEncoder.kt](../app/src/main/java/com/lanclip/app/camera/ImagePayloadEncoder.kt) | Applies crop/rotation, composites alpha onto opaque white (`#FFFFFF`), applies EXIF orientation, and encodes JPEG honoring `maxImageKb` (`null` = `4096px` @ `q=90`; bounded `50–2900 KB` = linear `720–2048px`, qualities `82/68/55/42`, then `×0.8` downscale to `320px` floor at `68/52/38`). | Zeroes rejected intermediate candidate byte arrays; recycles every temporary `Bitmap` in `finally`. |
| `CropGeometry` | [CropGeometry.kt](../app/src/main/java/com/lanclip/app/camera/CropGeometry.kt) | Resolution-independent `NormalizedCropRect` (`[0f..1f]`), 9-handle drag clamping (`MIN_CROP_FRACTION = 0.08f`), 90° CW/CCW transforms, unrotation back to source pixels, and `ImageProxy.cropRect` scaling. | Guards non-finite drag deltas and clamps pixel rects within bitmap bounds. |
| `SharedImageDecoder` | [SharedImageDecoder.kt](../app/src/main/java/com/lanclip/app/camera/SharedImageDecoder.kt) | Validates `content://` scheme, reads EXIF orientation, performs bounds pass (`inJustDecodeBounds`), decodes with `inSampleSize` into `ARGB_8888`, rotates upright, and caps edge at `4096px`. | Rejects `file://` or non-content URIs; creates zero temp files. |
| `AudioPayloadRecorder` | [AudioPayloadRecorder.kt](../app/src/main/java/com/lanclip/app/audio/AudioPayloadRecorder.kt) | Records 16 kHz mono 16-bit PCM (`0.15s–120s`, `3,840,000 B` cap) using `ChunkedPcmBuffer` (`16 KiB` chunks), `AudioRecordingCallback` system-silence detection (API 29+), `WavEncoder` (44-byte RIFF/WAVE), and `MediaBundleEncoder`. | Fixed chunks avoid `ByteArrayOutputStream` resize copies; zeroes read scratch, chunks, and contiguous PCM on exit/cancel/error. |
| `QrPairingAnalyzer` | [QrPairingAnalyzer.kt](../app/src/main/java/com/lanclip/app/qr/QrPairingAnalyzer.kt) | Runs bundled ML Kit QR scanner (`FORMAT_QR_CODE`) over CameraX `ImageAnalysis` frames with `1500ms` invalid-feedback cooldown. | Closes `ImageProxy` in every path; guards single-shot decode via `AtomicBoolean`. |
| `HybridKemHandshake` | [HybridKemHandshake.kt](../app/src/main/java/com/lanclip/app/crypto/HybridKemHandshake.kt) | Parses QR JSON (version, RFC 1918 IP, expiry, exact sizes); executes Bouncy Castle `1.87` `X25519` + FIPS 203 `ML-KEM-768`; derives `k_c2s`/`k_s2c` via `HKDF-SHA256`; creates/verifies `HANDSHAKE_OK`/`HANDSHAKE_ACK` AES-GCM proofs. | Avoids Android's built-in `"BC"` provider collision; wipes `ssX25519`, `ssKem`, `secEnc`, nonces, proofs, and `PreparedHandshake` secrets. |
| `FrameCipher` | [FrameCipher.kt](../app/src/main/java/com/lanclip/app/crypto/FrameCipher.kt) | Constructs 46-byte `LCLP v1` header + `AES-256-GCM` ciphertext/tag (`4B CSPRNG prefix || 8B BE seqNum` nonce, header as AAD). | Zeroes temporary nonce, header, and intermediate sealed array in `finally`. |
| `KeystoreCipher` & `SessionStore` | [KeystoreCipher.kt](../app/src/main/java/com/lanclip/app/crypto/KeystoreCipher.kt), [SessionStore.kt](../app/src/main/java/com/lanclip/app/crypto/SessionStore.kt) | Hardware-backed `AndroidKeyStore` AES-256-GCM alias `lanclip_session_master_v1` seals session JSON in DataStore `lanclip_session`; stores `CropPreferences`. | `seqMutex` persists incremented `seqNum` *before* encryption; regenerates alias once if OS invalidates key. |
| `WifiNetworkMonitor` | [WifiNetworkMonitor.kt](../app/src/main/java/com/lanclip/app/network/WifiNetworkMonitor.kt) | Tracks active `TRANSPORT_WIFI` `Network` handle via `ConnectivityManager.NetworkCallback`. | Requires zero location permissions. |
| `Rfc1918Validator` | [Rfc1918Validator.kt](../app/src/main/java/com/lanclip/app/network/Rfc1918Validator.kt) | Strict dotted-quad parser (no leading zeros, no hostnames, no IPv6) allowing only `10.0.0.0/8`, `172.16.0.0/12`, `192.168.0.0/16` and ports `1..65535`. | Enforced before URL creation, inside OkHttp `Dns`, and during QR parsing. |
| `LanClipClient` | [LanClipClient.kt](../app/src/main/java/com/lanclip/app/network/LanClipClient.kt) | Single shared `OkHttpClient` (`HTTP/1.1`, no redirects, no retries, custom RFC 1918 `Dns`); binds `wifiNetwork.socketFactory` (evicts pool on network handle change); tiered timeouts (`PING`, `IMAGE`, `AUDIO_OR_BUNDLE`). | Zeroes serialized `LCLP` frame buffer in `finally`; attaches `X-LanClip-Client: android-v1`. |

---

### 3.2 Windows Host Component HLD (C4 Level 3)

```mermaid
flowchart TB
    subgraph Entry["Entry and Shared State"]
        Main["main.rs (Startup, Adapter Bind, Log Rotation, Runtime)"]
        State["state.rs (AppState, PairingState, OperatingMode, Slider Math)"]
        Err["error.rs (AppError -> HTTP Status & JSON ErrorBody)"]
    end

    subgraph WinUI["Win32 Main Thread (STA COM)"]
        Tray["tray.rs (Menu, Events, Wake Loop)"]
        QrWin["qr_window.rs (WS_EX_NOACTIVATE GDI QR + 120s TTL)"]
        Slider["size_slider_window.rs (TRACKBAR_CLASSW Piecewise 0..=100)"]
        Notify["notify.rs (HKCU AUMID + WinRT Toast)"]
    end

    subgraph HttpPipe["Async HTTP Pipeline (Tokio lanclip-net)"]
        Sec["security.rs (Anti-CSRF, Subnet Check, RateLimiter)"]
        Srv["server.rs (Axum Router, Handlers, delivery_lock)"]
        Groq["groq_client.rs (PublicOnlyGroqResolver, TLS 1.2/1.3 Whisper)"]
    end

    subgraph Core["Security, Media and Persistence Modules"]
        Net["network.rs (GetAdaptersAddresses, SendARP)"]
        Crypto["crypto.rs (ML-KEM-768, X25519, HKDF, LCLP v1)"]
        Audio["audio.rs (parse_media_envelope, AudioPolicyGate, SanitizedWavAudio)"]
        Clip["clipboard.rs (Decode Limits, CF_DIB, CF_UNICODETEXT, SendInput, Docs Save)"]
        Persist["persistence.rs (DPAPI session.bin, prefs.json)"]
    end

    Main --> Net
    Main --> Persist
    Main --> Tray
    Main --> Srv
    Tray --> QrWin
    Tray --> Slider
    Tray --> Notify
    Tray --> Crypto
    Tray --> Persist
    Srv --> Sec
    Sec --> Net
    Srv --> Crypto
    Srv --> Audio
    Srv --> Groq
    Srv --> Clip
    Srv --> Persist
    Audio --> Groq
    Srv --> Err
    Sec --> Err
    Tray --> State
    Srv --> State
```

#### Windows Host Component Responsibility Matrix

| Module | Source File | Core Responsibilities | Thread / Lock / Security Invariants |
| :--- | :--- | :--- | :--- |
| `main.rs` | [main.rs](../windows-host/src/main.rs) | Initializes `SizeBoundedLogWriter` (`2 MiB` rotation to `lanclip.log.1`), picks RFC 1918 adapter, loads prefs & DPAPI session, binds TCP listener (fallback port `0` only if unpaired; strict fail if paired), spawns Tokio `lanclip-net`, bridges `mpsc::channel(64)` to `HWND_MESSAGE` wake window, runs Win32 tray loop. | `#![windows_subsystem = "windows"]`; always initializes `mode = OperatingMode::CopyOnly`. |
| `state.rs` | [state.rs](../windows-host/src/state.rs) | Defines `AppState`, `PairingState`, `SessionState` (zeroizes `sid`, `k_c2s`, `k_s2c`, `paired_mac` on `Drop`), `EphemeralPairing` (`ZeroizeOnDrop`), `OperatingMode`, `UiCommand`, `MacResolver`, and piecewise slider mapping (`0..=100` ↔ `50–2900 KB` / `Original`). | `SharedState = Arc<RwLock<AppState>>`; `notify_security_warning` bypasses `notifications_enabled`. |
| `network.rs` | [network.rs](../windows-host/src/network.rs) | Enumerates adapters via `GetAdaptersAddresses(GAA_FLAG_INCLUDE_GATEWAYS)`; filters out down/loopback/non-RFC-1918 and virtual/VPN adapters; sorts by `(!has_gateway, Ipv4Metric)`; computes subnet mask from `OnLinkPrefixLength`; resolves peer MAC via `SendARP`. | Never binds `0.0.0.0` or `[::]`; `same_subnet` uses exact interface prefix length. |
| `security.rs` | [security.rs](../windows-host/src/security.rs) | Tower `security_middleware`: rejects `Origin`, `Referer`, `Sec-Fetch-Site/Mode/Dest`, enforces `X-LanClip-Client: android-v1`, enforces IPv4 same-subnet isolation, runs per-IP `RateLimiter` (`5` failures / `60s`, `MAX_TRACKED_IPS = 512`, `5s` security toast cooldown). | Blocks DNS rebinding and browser CSRF before any handler allocates body parsing logic. |
| `server.rs` | [server.rs](../windows-host/src/server.rs) | Defines `/v1/handshake` (`4 KB`), `/v1/image` (`15 MB`), `/v1/ping` (`64 B`); resolves peer MAC via `spawn_blocking`; performs optimistic read-lock check + off-lock `spawn_blocking` AEAD decrypt; persists `last_seq_num` before Groq; serializes paste delivery via `delivery_lock`. | `handle_image` fails fast on `Mode::Disabled` and gates `FLAG_AUDIO_WAV` post-auth via `AudioPolicyGate`. |
| `crypto.rs` | [crypto.rs](../windows-host/src/crypto.rs) | Generates ephemeral `sid`, `X25519`, `ML-KEM-768` (`120s` TTL); builds pairing QR JSON; decapsulates and verifies `client_proof` / signs `server_proof`; parses 46-byte `LCLP` headers; decrypts into `Zeroizing<Vec<u8>>`. | Uses `subtle::ConstantTimeEq`; enforces single-bit flag mask, `seq_num >= 1`, and `nonce[4..12] == seq_num`. |
| `audio.rs` | [audio.rs](../windows-host/src/audio.rs) | Enforces `AudioPolicyGate` (returning unforgeable `TranscriptionPermit`), parses `FLAG_BUNDLE_MEDIA`, canonicalizes RIFF/WAVE into `SanitizedWavAudio` (44-byte header, odd-chunk safe, magic-byte filter, 20ms RMS/peak VAD), sanitizes transcripts (`<= 16,384` chars). | Zeroizes rejected/ignored `wav_bytes` immediately without reading API key. |
| `groq_client.rs` | [groq_client.rs](../windows-host/src/groq_client.rs) | Lazy `OnceLock<reqwest::Client>` targeting hardcoded `https://api.groq.com/openai/v1/audio/transcriptions` (`whisper-large-v3`); custom `PublicOnlyGroqResolver`; reads `GROQ_API_KEY_LANCLIP` from env or `HKCU\Environment`; `Semaphore(1)` + `10/min` egress limiter; `256 KiB` response cap. | Requires `&TranscriptionPermit` and `SanitizedWavAudio` at compile time. |
| `clipboard.rs` | [clipboard.rs](../windows-host/src/clipboard.rs) | Decodes JPEG/WebP (`MAX_IMAGE_DIM = 4096`, `MAX_DECODE_ALLOC_BYTES = 128 MiB`), enforces KB budget resize (`320px` floor), optionally saves to `Documents\LanClip` (collision-safe timestamp), composites alpha onto `#FFFFFF`, builds bottom-up 24-bpp `CF_DIB`, writes `CF_UNICODETEXT`, injects `Ctrl+V`. | RAII `ClipboardGuard` ensures `CloseClipboard()`; retries `OpenClipboard` `5×` (`10ms`); `60ms` single / `100ms + 350ms + 100ms` dual paste settle. |
| `persistence.rs` | [persistence.rs](../windows-host/src/persistence.rs) | Seals/unseals `SessionState` via DPAPI (`CRYPTPROTECT_UI_FORBIDDEN`) into `%LOCALAPPDATA%\LanClip\session.bin` and reads/writes `prefs.json` atomically via `.tmp` rename. | Zeroes Windows-allocated DPAPI plaintext buffer before `LocalFree`. |
| `tray.rs` | [tray.rs](../windows-host/src/tray.rs) | Hosts Win32 `GetMessageW` loop (`COINIT_APARTMENTTHREADED`), builds tray context menu (Mode, Image Size, Save to Docs, Audio toggles, Notifications, Show Pairing QR, Unpair Device, Exit), routes `muda` and `TrayIconEvent` via `WM_APP_MENU_WAKE` / `WM_APP_TRAY_WAKE`. | Keeps UI strictly non-blocking; persists prefs immediately on toggle. |
| `qr_window.rs` | [qr_window.rs](../windows-host/src/qr_window.rs) | Renders pairing QR (ECC Level `L`, 4-module quiet zone, `>= 4 px/module`) in a topmost `WS_EX_NOACTIVATE` Win32 GDI popup with double-buffered 1s countdown footer. | Triggers zeroization callback on close or TTL expiration. |
| `size_slider_window.rs` | [size_slider_window.rs](../windows-host/src/size_slider_window.rs) | Topmost `WS_EX_TOOLWINDOW` popup with Win32 `TRACKBAR_CLASSW` (`0..=100` ticks) updating `max_image_kb` live (`Done` persists `prefs.json`). | Syncs updated `max_image_kb` on subsequent Android `/v1/ping` and `/v1/image` responses. |
| `notify.rs` | [notify.rs](../windows-host/src/notify.rs) | Registers `HKCU\Software\Classes\AppUserModelId\LanClip.Host` (`DisplayName`, `IconUri`), writes embedded PNG to `%LOCALAPPDATA%\LanClip\lanclip_icon.png`, dispatches XML-escaped WinRT Toast notifications (`scenario="urgent"` for warnings). | Prevents XML injection via `escape_xml()`. |
| `error.rs` | [error.rs](../windows-host/src/error.rs) | Maps `AppError` enum variants to HTTP status codes and JSON `{ "error", "message" }` responses. | Never leaks stack traces, secret keys, or raw audio/image bytes. |

#### Windows Concurrency and Locking Discipline

| Primitive | Scope | Why It Exists |
| :--- | :--- | :--- |
| `AppState` (`tokio::sync::RwLock`) | Shared across HTTP handlers & tray thread (`blocking_read` / lock) | Read lock serves fast `Disabled` checks and optimistic header/session checks; write lock is held only briefly to rotate `PairingState` or advance `last_seq_num`. |
| `spawn_blocking` off-lock decrypt | `handle_image` step 4 | Prevents up to `15 MB` `AES-256-GCM` decryption, `SendARP` blocking Win32 calls, DPAPI I/O, image decoding, and VAD parsing from stalling Tokio worker threads or holding `AppState` locks. |
| `delivery_lock` (`tokio::sync::Mutex<()>`) | `handle_image` step 8 | Serializes clipboard writes and `SendInput` (`Ctrl+V`) sequences so concurrent frames never interleave image/text pastes. |
| `RateLimiter` (`std::sync::Mutex`) | Per-IP sliding window (`MAX_TRACKED_IPS = 512`) | Sweeps expired entries when map reaches `64` IPs and caps map size against LAN scan memory exhaustion. |
| `GroqClient.concurrency` (`Semaphore(1)`) | Outbound Whisper calls | Limits outbound transcription to one concurrent upload plus `10/min` sliding egress cap. |
| `mpsc::channel(64)` + `HWND_MESSAGE` | Async Tokio → Win32 main thread | Non-blocking `try_send` + `PostMessageW(WM_APP_UI_WAKE)` wakes `GetMessageW` immediately without risking deadlock on UI events. |

---

### 3.3 Core Domain and Persistence Data Model

```mermaid
classDiagram
    class LanClipUiState {
        +ConnectionStatus status
        +CameraMode cameraMode
        +Boolean isCapturing
        +Boolean isShutterCooldown
        +Int hardwareCapturesPending
        +Int queuedUploadCount
        +Boolean cameraEnabled
        +Boolean audioEnabled
        +Boolean hostAudioEnabled
        +Boolean hostAudioWriteEnabled
        +Boolean cropAfterCameraCapture
        +Boolean cropAfterGalleryShare
        +Boolean isRecordingAudio
        +PendingCropState pendingCrop
        +Int maxImageKb
    }

    class ConnectionStatus {
        <<sealed>>
        Checking
        Unpaired
        Pairing(host)
        Connected(host, hostMode)
        SessionExpired(host)
        Unreachable(host, reason)
    }

    class PairedSession {
        +String host
        +String ip
        +Int port
        +ByteArray sid
        +ByteArray kC2s
        +ByteArray kS2c
        +Long seqNum
        +wipeInMemory()
    }

    class CropPreferences {
        +Boolean cropAfterCameraCapture
        +Boolean cropAfterGalleryShare
        +Boolean cameraEnabled
        +Boolean audioEnabled
    }

    class AppState {
        +OperatingMode mode
        +PairingState pairing
        +Boolean notifications_enabled
        +Option~u32~ max_image_kb
        +Boolean save_to_documents
        +Boolean audio_enabled
        +Boolean audio_write_enabled
        +Ipv4Addr bound_ip
        +Ipv4Addr netmask
        +u16 bound_port
    }

    class PairingState {
        <<enum>>
        Unpaired
        PairingOpen(EphemeralPairing)
        Paired(SessionState)
    }

    class SessionState {
        +Bytes16 sid
        +ZeroizingBytes32 k_c2s
        +ZeroizingBytes32 k_s2c
        +u64 last_seq_num
        +String client_name
        +u16 port
        +Option~MacBytes~ paired_mac
    }

    class HostPrefs {
        +bool notifications_enabled
        +Option~u32~ max_image_kb
        +bool save_to_documents
        +bool audio_enabled
        +bool audio_write_enabled
    }

    class AudioPolicyGate {
        +evaluate(mode, audio_enabled, audio_write_enabled, has_image) AudioPolicyDecision
    }

    LanClipUiState --> ConnectionStatus
    PairedSession ..> SessionState : paired over LCLP v1
    AppState --> PairingState
    PairingState --> SessionState
    AppState --> HostPrefs
    AppState ..> AudioPolicyGate
```

---

## 4. Lifecycle and State Machines

### 4.1 Windows Pairing and MAC Binding Lifecycle

```mermaid
stateDiagram-v2
    [*] --> LoadState : Host launch (mode = CopyOnly)
    LoadState --> Paired : Valid DPAPI session.bin
    LoadState --> Unpaired : No session.bin or decrypt error

    Unpaired --> PairingOpen : Tray - Show Pairing QR (120s TTL)
    PairingOpen --> Unpaired : TTL expired or QR window closed (zeroize keys)
    PairingOpen --> Paired : Valid POST /v1/handshake (SendARP MAC + DPAPI save + close QR)

    Paired --> Paired : POST /v1/ping or /v1/image (ct_eq sid + MAC match + monotonic SeqNum)
    Paired --> Unpaired : Tray - Unpair Device (zeroize SessionState + delete session.bin)

    note right of PairingOpen
        Fresh 16B sid, ephemeral X25519
        and FIPS 203 ML-KEM-768 keys.
        Zeroized immediately on exit.
    end note

    note right of Paired
        POST /v1/handshake returns 403 ALREADY_PAIRED.
        MAC mismatch fires urgent toast even if
        routine notifications are disabled.
    end note
```

- **Startup Safe Default:** Every host launch initializes `OperatingMode::CopyOnly`, loads `prefs.json`, and attempts `CryptUnprotectData` on `session.bin`. When `Unpaired`, the listener falls back to OS-assigned port `0` if `54821` is occupied; when `Paired`, binding the persisted `session.port` is mandatory (fails loudly via `MessageBoxW` rather than silently breaking the phone's endpoint).
- **Anti-Hijack Guard:** Re-pairing requires the desktop user to click **Unpair Device** first; **Show Pairing QR** cannot overwrite an active `PairingState::Paired` session.

### 4.2 Android UI, Camera and Media Capture State Machine

```mermaid
stateDiagram-v2
    [*] --> OffStandby : App launch (CameraMode.OFF)

    OffStandby --> QrScan : Scan Pairing QR (allowed when disconnected)
    QrScan --> OffStandby : QR paired, Back, ON_STOP, or lock

    OffStandby --> Capture : Open Camera (Connected + cameraEnabled)
    Capture --> OffStandby : Back, Close, 60s idle, ON_STOP, lock, Disabled, Unreachable, or SessionExpired

    Capture --> QueuedBatch : Shutter tap (crop OFF + audio OFF, max 5, 500ms cooldown)
    QueuedBatch --> Capture : Async JPEG encode + upload drains

    Capture --> PendingReview : Shutter tap (crop ON or audio ON)
    OffStandby --> PendingReview : Gallery ACTION_SEND image/* (content URI)
    OffStandby --> AudioOnlyStudio : Voice Note (Connected + cameraEnabled false + audioEnabled)

    PendingReview --> OffStandby : Confirm Send
    PendingReview --> Capture : Cancel (source == CAMERA and Connected)
    PendingReview --> OffStandby : Cancel (GALLERY_SHARE or disconnected)
    AudioOnlyStudio --> OffStandby : Send or Discard
```

- **Settings Guard:** `LanClipStateTransitions.toggleCameraEnabled` / `toggleAudioEnabled` prevent turning off both toggles simultaneously (`"Keep at least Camera or Audio enabled"`).
- **Background Send Isolation:** When a queued background upload completes while the user is inspecting a `PendingCropState`, `shouldClearPendingCrop` clears the active editor **only** if the send originated from that editor or returned `SessionExpired`.
- **Lock and Unlock Lifecycle:** `ACTION_SCREEN_OFF` (or `KeyguardManager.isKeyguardLocked` on focus loss) immediately unmounts CameraX, cancels active audio recording, and wipes buffers. Returning via `ACTION_USER_PRESENT` or `onResume` triggers a deduplicated (`500ms`) reconnect ping.

---

## 5. End-to-End Runtime Flows

### 5.1 Hybrid Post-Quantum QR Pairing and Mutual Key Confirmation

```mermaid
sequenceDiagram
    autonumber
    actor User
    participant Win as "Windows Host (tray.rs / server.rs / crypto.rs)"
    participant OS as "Win32 (GDI / SendARP / DPAPI)"
    participant Ph as "Android (QrPairingAnalyzer / HybridKemHandshake)"
    participant KS as "Android Keystore + DataStore"

    User->>Win: Click Show Pairing QR (while Unpaired)
    Win->>Win: Generate 16B sid, X25519 keypair, ML-KEM-768 keypair (TTL 120s)
    Win->>OS: Render WS_EX_NOACTIVATE QR popup (~1.75 KB JSON, ECC L)
    User->>Ph: Scan QR code
    Ph->>Ph: parseQrJson (v=1, Rfc1918Validator, exp >= now, exact byte sizes)
    Ph->>Ph: X25519 DH + ML-KEM-768 Encaps -> transcript_hash -> HKDF(k_c2s, k_s2c)
    Ph->>Ph: client_proof = AES-GCM(k_c2s, client_nonce, 'HANDSHAKE_OK', transcript_hash)
    Ph->>Win: POST /v1/handshake (X-LanClip-Client android-v1)
    Win->>OS: SendARP(peer_ip, host_ip) -> paired_mac
    Win->>Win: Check TTL, Decaps ML-KEM, X25519 DH, HKDF, verify client_proof
    Win->>Win: server_proof = AES-GCM(k_s2c, server_nonce, 'HANDSHAKE_ACK', transcript_hash)
    Win->>OS: Atomic PairingState Paired + close QR + zeroize ephemerals + DPAPI session.bin
    Win-->>Ph: 200 OK (server_nonce, server_proof, max_image_kb, audio flags)
    Ph->>Ph: Verify server_proof (MessageDigest.isEqual) + wipe ephemeral secrets
    Ph->>KS: Save Keystore-encrypted PairedSession (seqNum = 0)
    Ph->>Ph: Close QR CameraX & show Connected status
```

### 5.2 Encrypted Media Capture, Queueing, Verification and Delivery

```mermaid
sequenceDiagram
    autonumber
    participant UI as "Android UI / CaptureQueue"
    participant Enc as "ImagePayloadEncoder / AudioPayloadRecorder"
    participant Store as "SessionStore (seqMutex)"
    participant Net as "LanClipClient (Wi-Fi SocketFactory)"
    participant Srv as "Windows server.rs (security_middleware)"
    participant Gate as "AudioPolicyGate + groq_client.rs"
    participant Clip as "clipboard.rs (delivery_lock)"

    UI->>Enc: Capture JPEG raw frame (queue <= 5) and/or 16 kHz PCM WAV
    Enc->>Enc: Apply crop/rotation, white alpha, KB budget / pack FLAG_BUNDLE_MEDIA
    UI->>Store: allocateNextSeqNum() (persist seqNum BEFORE encrypt)
    Store-->>UI: (session, seqNum)
    UI->>Net: FrameCipher.buildEncryptedFrame (46B header AAD + AES-256-GCM)
    Net->>Srv: POST /v1/image (X-LanClip-Client android-v1, <= 15 MB)
    Note over Net: Zeroes frame buffer in finally
    Srv->>Srv: Anti-CSRF + subnet + RateLimiter -> Disabled fail-fast -> header check
    Srv->>Srv: SendARP MAC check -> optimistic read-lock -> spawn_blocking AEAD decrypt
    Srv->>Srv: Write-lock ct_eq(sid) & advance last_seq_num -> DPAPI save_session()
    Srv->>Gate: AudioPolicyGate evaluate(mode, audio_enabled, audio_write_enabled, has_image)
    alt Permit granted and speech present
        Gate-->>Srv: Sanitized transcript (<= 16,384 chars)
    else Audio ignored, silent, or failed on bundle
        Gate-->>Srv: Zeroize wav_bytes, record audio_status
    end
    Srv->>Clip: Acquire delivery_lock -> decode (<= 128 MiB) -> CF_DIB (+ Documents save)
    alt CopyOnly (default)
        Clip->>Clip: Write CF_DIB and/or CF_UNICODETEXT atomically
    else CopyAndAutoPaste
        Clip->>Clip: Image Ctrl+V (100ms) -> wait 350ms -> Text Ctrl+V (100ms)
    end
    Srv-->>Net: 200 OK (status, max_image_kb, audio_status)
    Net-->>UI: Update feedback + sync maxImageKb
```

### 5.3 Opt-In Hardened Groq Whisper Egress Flow

```mermaid
sequenceDiagram
    autonumber
    participant Srv as "server.rs (after DPAPI last_seq_num save)"
    participant Gate as "AudioPolicyGate"
    participant Wav as "SanitizedWavAudio"
    participant Groq as "GroqClient (groq_client.rs)"
    participant Dns as "PublicOnlyGroqResolver"
    participant API as "api.groq.com:443"

    Srv->>Gate: evaluate(mode, audio_enabled, audio_write_enabled, has_image)
    Gate-->>Srv: Transcribe(TranscriptionPermit) (unforgeable witness)
    Srv->>Wav: from_raw_wav(Zeroizing bytes)
    Wav->>Wav: Validate 16 kHz mono PCM16, strip metadata, reject magic bytes, 20ms RMS/peak VAD
    alt SilenceOnly
        Wav-->>Srv: Skip egress (audio_status = silence)
    else Speech(SanitizedWavAudio)
        Srv->>Groq: transcribe(&permit, clean_wav)
        Groq->>Groq: Load GROQ_API_KEY_LANCLIP (env or HKCU) -> 10/min cap -> Semaphore(1)
        Groq->>Dns: Resolve api.groq.com (block non-public IPv4/IPv6)
        Dns-->>Groq: Public global SocketAddrs only
        Groq->>API: HTTPS POST multipart (TLS 1.2/1.3, no_proxy, no redirects, whisper-large-v3)
        API-->>Groq: JSON response (streaming cap <= 256 KiB, max 1 retry within 12s)
        Groq->>Groq: sanitize_transcript (strip NUL, controls, BiDi, zero-width, <= 16,384 chars)
        Groq-->>Srv: Sanitized String (drop key & WAV Zeroizing buffers)
    end
```

### 5.4 Host Image Size Slider Sync Flow

Adjusting the **Image Size** flyout slider (`0..=100` piecewise ticks in [size_slider_window.rs](../windows-host/src/size_slider_window.rs)) updates `AppState.max_image_kb` immediately and persists `prefs.json` on **Done**. The updated `max_image_kb` (`50..=2900` or `null` for `Original`) piggybacks on every `200 OK` response from `/v1/handshake`, `/v1/ping`, and `/v1/image`, allowing Android's `ImagePayloadEncoder` to adapt future captures without adding a separate config endpoint. Windows also re-enforces `max_image_kb` defensively during decode in case the slider was lowered after capture.

| Slider Tick Range | Step Size | Resulting `max_image_kb` | Android Target Max Edge |
| :--- | :--- | :--- | :--- |
| `0..=50` | `+4 KB / tick` | `50 KB` – `250 KB` | Linearly interpolated `720px` – `2048px` |
| `51..=80` | `+25 KB / tick` | `275 KB` – `1000 KB` | Linearly interpolated `720px` – `2048px` |
| `81..=99` | `+100 KB / tick` | `1100 KB` – `2900 KB` | Linearly interpolated `720px` – `2048px` |
| `100` | — | `None` (`Original`) | `4096px` max edge, JPEG `q = 90` |

---

## 6. Cryptographic Protocol Specification

### 6.1 Pairing QR Payload Format

```json
{
  "v": 1,
  "host": "DESKTOP-WIN11",
  "ip": "192.168.1.42",
  "port": 54821,
  "sid": "<base64url_no_pad_16B>",
  "x25519": "<base64url_no_pad_32B>",
  "kem": "<base64url_no_pad_1184B>",
  "exp": 1797096000
}
```

- Payload size is ~1.75 KB, rendered with QR ECC Level `L`, 4-module quiet zone, and `>= 4 px/module`.
- Android rejects any QR where `v != 1`, `host` is blank, `ip` fails `Rfc1918Validator`, `exp < nowUnixSeconds`, or any decoded key/ID length differs from the canonical sizes below.

### 6.2 Canonical Primitive Sizes and Hybrid Key Schedule

| Primitive / Artifact | Standard | Exact Length (Bytes) |
| :--- | :--- | :--- |
| `sid` (Session ID) | CSPRNG | `16` |
| `pk_x25519_s`, `pk_x25519_c`, `ss_x25519` | RFC 7748 X25519 | `32` each |
| `ek_kem_s` (encapsulation key) | NIST FIPS 203 ML-KEM-768 | `1184` |
| `ct_kem` (ciphertext) | NIST FIPS 203 ML-KEM-768 | `1088` |
| `ss_kem` (shared secret) | NIST FIPS 203 ML-KEM-768 | `32` |
| `client_nonce`, `server_nonce`, frame `Nonce` | CSPRNG (`4B prefix \|\| 8B BE seqNum` for frames) | `12` |
| `k_c2s`, `k_s2c` | HKDF-SHA256 (`RFC 5869`) | `32` each |
| `AES-256-GCM` tag | NIST SP 800-38D | `16` |
| `client_proof` (`"HANDSHAKE_OK"`) | AES-256-GCM (`12B + 16B tag`) | `28` |
| `server_proof` (`"HANDSHAKE_ACK"`) | AES-256-GCM (`13B + 16B tag`) | `29` |

Key derivation (both peers must match bit-for-bit; verified by `CryptoProtocolTest.matchesRustCrossPlatformVectorBitForBit`):

```text
ss_x25519       = X25519(sk_x25519_c, pk_x25519_s)
(ct_kem, ss_kem)= MLKEM768.Encaps(ek_kem_s)       // Windows runs Decaps(dk_kem_s, ct_kem)

transcript_hash = SHA256(
    u8(v) || sid(16B) || utf8(ip) || u16_be(port) ||
    pk_x25519_s(32B) || ek_kem_s(1184B) ||
    pk_x25519_c(32B) || ct_kem(1088B)
)

salt  = sid(16B) || transcript_hash(32B)          // 48 bytes
ikm   = ss_kem(32B) || ss_x25519(32B)             // 64 bytes
PRK   = HKDF-Extract(SHA-256, salt, ikm)
k_c2s = HKDF-Expand(PRK, "lanclip-v1-c2s", 32)
k_s2c = HKDF-Expand(PRK, "lanclip-v1-s2c", 32)
```

- `client_name` is sanitized on both sides (control characters stripped, trimmed, truncated to `48` chars; must be non-blank on server).
- All binary fields in `/v1/handshake` JSON use unpadded `base64url`.
- Android invokes Bouncy Castle `1.87` lightweight classes directly (`X25519KeyPairGenerator`, `MLKEMGenerator`, `HKDFBytesGenerator`) rather than registering a JCA `"BC"` provider, avoiding collisions with Android's built-in stripped `"BC"` provider.

### 6.3 Binary Wire Frame Layout (`LCLP v1`)

```mermaid
flowchart LR
    M["0..4 Magic 'LCLP' (4B)"] --> V["4..5 Ver 0x01 (1B)"]
    V --> F["5..6 Flags 1-bit (1B)"]
    F --> S["6..22 SessionID (16B)"]
    S --> Q["22..30 SeqNum BE u64 (8B)"]
    Q --> N["30..42 Nonce: 4B rand + 8B SeqNum (12B)"]
    N --> L["42..46 CiphertextLen BE u32 (4B)"]
    L --> C["46..46+N AES-256-GCM Ciphertext + 16B Tag (AAD = bytes 0..46)"]
```

| Offset | Bytes | Field | Validation Rule |
| :--- | :--- | :--- | :--- |
| `0..4` | `4` | `Magic` | Exact ASCII `0x4C 0x43 0x4C 0x50` (`"LCLP"`). |
| `4..5` | `1` | `Version` | Must be `0x01`. |
| `5..6` | `1` | `Flags` | Exactly one bit set (`flags.count_ones() == 1`): `0x01 = JPEG`, `0x02 = WEBP`, `0x04 = PING`, `0x08 = AUDIO_WAV`, `0x10 = BUNDLE_MEDIA`. |
| `6..22` | `16` | `SessionID` | Matched against active `session.sid` via constant-time `subtle::ConstantTimeEq`. |
| `22..30` | `8` | `SeqNum` | Big-endian `u64`, must be `>= 1` and strictly greater than `last_seq_num`. |
| `30..42` | `12` | `Nonce` | `4B CSPRNG prefix \|\| 8B BE SeqNum`; server verifies `nonce[4..12] == header[22..30]`. |
| `42..46` | `4` | `CiphertextLen` | Big-endian `u32`, `>= 16` (and `== 16` for `FLAG_PING`). Total body must equal `46 + CiphertextLen`. |
| `46..46+N` | `N` | `Ciphertext + Tag` | `AES-256-GCM(key = k_c2s, nonce = Nonce, plaintext, aad = body[0..46])`. |

### 6.4 Binary Bundle Envelope (`FLAG_BUNDLE_MEDIA = 0x10`)

Inside the decrypted `LCLP` plaintext of a `FLAG_BUNDLE_MEDIA` frame:

| Offset | Bytes | Field | Validation Rule |
| :--- | :--- | :--- | :--- |
| `0..1` | `1` | `BundleVersion` | Must be `0x01` (`BUNDLE_ENVELOPE_VERSION`). |
| `1..2` | `1` | `ImageFlag` | Must be `0x01` (`JPEG`) or `0x02` (`WEBP`). |
| `2..6` | `4` | `ImageLen` | Big-endian `u32`, `1 <= img_len <= 10 MiB` (`10,485,760` bytes). |
| `6..6+img` | `img_len` | `ImageBytes` | Decoded under `image::Limits` (`4096×4096`, `128 MiB`). |
| `6+img..10+img` | `4` | `WavLen` | Big-endian `u32`, `1 <= wav_len <= 4,000,000` bytes. |
| `10+img..end` | `wav_len` | `WavBytes` | Checked arithmetic; total must equal `plaintext.len()` with zero trailing bytes. |

---

## 7. HTTP API and Error Contract

### 7.1 Endpoints, Body Limits and Client Timeouts

All endpoints require `X-LanClip-Client: android-v1`, accept `POST` only, and reject browser headers (`Origin`, `Referer`, `Sec-Fetch-Site`, `Sec-Fetch-Mode`, `Sec-Fetch-Dest`).

| Route | Server `DefaultBodyLimit` | Request Content | `200 OK` JSON Fields | Android Client Timeout (`call / conn / read / write`) |
| :--- | :--- | :--- | :--- | :--- |
| `POST /v1/handshake` | `4 KB` | JSON (`sid`, `pk_x25519_c`, `ct_kem`, `client_name`, `client_nonce`, `client_proof`) | `server_nonce`, `server_proof`, `max_image_kb`, `audio_enabled`, `audio_write_enabled` | `IMAGE` tier (`10s / 3s / 5s / 5s`) |
| `POST /v1/ping` | `64 B` | Binary `LCLP` (`Flags = 0x04`, `CiphertextLen = 16`) | `status` (`"ok"`), `mode` (`"copy_only" \| "auto_paste" \| "disabled"`), `max_image_kb`, `audio_enabled`, `audio_write_enabled` | `PING` tier (`1500ms / 1000ms / 1500ms / 1000ms`) |
| `POST /v1/image` | `15 MB` | Binary `LCLP` (`Flags = 0x01 \| 0x02 \| 0x08 \| 0x10`) | `status` (`"copied" \| "pasted" \| "skipped"`), `max_image_kb`, `audio_status` (`null \| "ignored" \| "silence" \| "transcribed" \| "key_missing" \| "failed"`) | `IMAGE`: `10s / 3s / 5s / 5s`; `AUDIO_OR_BUNDLE`: `55s / 3s / 40s / 12s` |

### 7.2 Fail-Fast Validation Order (`POST /v1/image`)

1. **Middleware:** Reject browser headers / missing `X-LanClip-Client` (`403 FORBIDDEN_ORIGIN`) → reject non-subnet IPv4/IPv6 (`403 SUBNET_MISMATCH`) → reject rate-limited IP (`429 RATE_LIMITED`).
2. **Mode Check (fail-fast):** If `mode == OperatingMode::Disabled`, emit toast (if enabled) and return `403 DISABLED` before header parsing or allocation.
3. **Header Check:** Validate `>= 46 B`, magic, version, single-bit flag mask, `seq_num >= 1`, `nonce[4..12] == seq_num`, exact total length (`400 BAD_REQUEST`).
4. **Optimistic Read-Lock Check:** Verify `Paired`, `ct_eq(sid)` (`401 UNAUTHORIZED`), `SendARP` peer MAC matches `paired_mac` (`403 MAC_MISMATCH` + urgent warning toast), and `seq_num > last_seq_num` (`409 REPLAY_REJECTED`).
5. **Off-Lock AEAD Decryption:** Decrypt via `spawn_blocking` into `Zeroizing<Vec<u8>>` with `aad = body[0..46]` (`400 BAD_REQUEST` on tag failure). Forged high-sequence frames **cannot** advance `last_seq_num`.
6. **Write-Lock Commit & Pre-Groq Persistence:** Re-check `mode != Disabled`, `ct_eq(sid)`, and `seq_num > last_seq_num`; advance `last_seq_num`; clear IP from `RateLimiter`; persist `session.bin` via DPAPI **before** any audio processing or Groq call.
7. **Post-Auth Audio Policy Gate:** Evaluate `AudioPolicyGate` (prevents unauthenticated `audio_enabled` oracle!). Audio-only returns `403 AUDIO_DISABLED` if disabled; bundles zeroize `wav_bytes` and set `audio_status = "ignored"`.
8. **Optional Sanitize + Groq Egress → Serialized Delivery:** Acquire `delivery_lock`, decode image (`<= 128 MiB`), archive to `Documents\LanClip` if enabled, write clipboard and optionally paste.

### 7.3 HTTP Status and Error Code Matrix

Derived directly from `AppError::status_and_code` in [error.rs](../windows-host/src/error.rs) (plus Axum's `DefaultBodyLimit` `413`):

| HTTP Status | `error` Code | Trigger Conditions |
| :--- | :--- | :--- |
| `400 Bad Request` | `BAD_REQUEST` | Malformed JSON/base64, invalid `client_name`, `LCLP` header/nonce/length mismatch, GCM tag failure, corrupt bundle envelope. |
| `400 Bad Request` | `INVALID_IMAGE` | Corrupt image stream, dimensions `> 4096`, decode allocation `> 128 MiB`, or DIB overflow. |
| `400 Bad Request` | `INVALID_AUDIO` | Non-RIFF/WAVE, duplicate/truncated chunks, non-16 kHz mono 16-bit PCM, duration outside `0.15s–120s`, `> 4 MB`, or disguised magic bytes. |
| `401 Unauthorized` | `UNAUTHORIZED` | Host unpaired or `sid` fails constant-time equality (triggers `"Session Expired"` on Android). |
| `403 Forbidden` | `DISABLED` | `OperatingMode::Disabled` on `/v1/image`. |
| `403 Forbidden` | `AUDIO_DISABLED` | Post-auth `FLAG_AUDIO_WAV` request while `audio_enabled == false`. |
| `403 Forbidden` | `ALREADY_PAIRED` | `POST /v1/handshake` while host is already `Paired`. |
| `403 Forbidden` | `PAIRING_CLOSED` | `POST /v1/handshake` while QR popup is closed or `120s` TTL expired. |
| `403 Forbidden` | `FORBIDDEN_ORIGIN` | Browser header present (`Origin`, `Referer`, `Sec-Fetch-*`) or missing/invalid `X-LanClip-Client`. |
| `403 Forbidden` | `SUBNET_MISMATCH` | Peer IP outside bound adapter's IPv4 subnet mask or IPv6 peer. |
| `403 Forbidden` | `MAC_MISMATCH` | Resolved `SendARP` MAC differs from `paired_mac` (fires urgent warning toast bypassing mute). |
| `409 Conflict` | `REPLAY_REJECTED` | `incoming.seq_num <= last_seq_num`. |
| `413 Payload Too Large` | *(Axum limit)* | Body exceeds `4 KB` (`/v1/handshake`), `15 MB` (`/v1/image`), or `64 B` (`/v1/ping`). |
| `429 Too Many Requests` | `RATE_LIMITED` | `>= 5` failed auth/handshake attempts from same peer IP within `60s`. |
| `500 Internal Server Error` | `INTERNAL_ERROR` | Unexpected OS/DPAPI/clipboard/join failure. |
| `502 Bad Gateway` | `TRANSCRIPTION_FAILED` | Groq API rejected, timed out, returned invalid/oversized JSON, or hit `10/min` egress limit. |
| `503 Service Unavailable` | `GROQ_KEY_MISSING` | `GROQ_API_KEY_LANCLIP` missing or invalid when audio-only transcription is requested. |

---

## 8. Audio Pipeline and Hardened Outbound Boundary

### 8.1 Android RAM-Only Capture (`AudioPayloadRecorder`)

- Captures `16 kHz`, mono, 16-bit signed PCM (`32,000 B/s`, min `0.15s` = `4,800 B`, max `120s` = `3,840,000 B`).
- Uses fixed `16 KiB` chunks (`ChunkedPcmBuffer`) rather than `ByteArrayOutputStream` so no resized backing arrays linger on the heap before zeroization.
- Registers `AudioManager.AudioRecordingCallback` (API 29+) to stop immediately if the OS silences the microphone for another app; UI updates emit every `50ms` with normalized RMS amplitude.
- Wraps contiguous PCM in a canonical 44-byte RIFF/WAVE header (`WavEncoder`), wipes the PCM buffer immediately, and wipes all scratch buffers on exit, lock, background, or discard.

### 8.2 Compile-Time `AudioPolicyGate` Decision Matrix

`AudioPolicyGate::evaluate(...)` in [audio.rs](../windows-host/src/audio.rs) returns an unforgeable `TranscriptionPermit` (private constructor) required by `GroqClient::transcribe(&permit, clean_wav)`:

| `mode` | `audio_enabled` | `audio_write_enabled` | `has_image` | Decision | Outcome |
| :--- | :--- | :--- | :--- | :--- | :--- |
| `Disabled` | any | any | `false` | `RejectAudioOnly` | `403 AUDIO_DISABLED` (actually blocked earlier as `403 DISABLED`). |
| `Disabled` | any | any | `true` | `IgnoreAudio` | Zeroize audio; no Groq call. |
| `CopyOnly` / `CopyAndAutoPaste` | `false` | any | `false` | `RejectAudioOnly` | `403 AUDIO_DISABLED`; zeroize audio; zero Groq call. |
| `CopyOnly` / `CopyAndAutoPaste` | `false` | any | `true` | `IgnoreAudio` | Deliver image; `audio_status = "ignored"`; zeroize audio. |
| `CopyOnly` / `CopyAndAutoPaste` | `true` | `false` | `true` | `IgnoreAudio` | Deliver image; `audio_status = "ignored"`; zeroize audio. |
| `CopyOnly` / `CopyAndAutoPaste` | `true` | any | `false` | `Transcribe(permit)` | Canonicalize, VAD trim, call Groq Whisper. |
| `CopyOnly` / `CopyAndAutoPaste` | `true` | `true` | `true` | `Transcribe(permit)` | Canonicalize, VAD trim, call Groq Whisper; bundle failure still delivers image. |

### 8.3 WAV Canonicalization and Two-Factor VAD Trimming

- Walks RIFF subchunks with checked arithmetic and odd-byte word-alignment padding (`chunk_size & 1`), accepting strictly one `fmt ` (`16` or `18` bytes with `cbSize == 0`, PCM `16 kHz` mono `16-bit`) and one even-length `data` chunk.
- Strips all metadata chunks (`LIST`, `INFO`, `JUNK`, `id3`, unknown) and rejects disguised non-audio signatures (`JPEG`, `PNG`, `GIF`, `PDF`, `ZIP`, nested `RIFF`).
- Evaluates `20ms` (`320`-sample) windows using two-factor thresholds (`RMS >= 65.0` **or** `peak >= 350`), requiring `>= 3` active windows (`>= 60ms`), and preserves `12` windows (`~240ms`) of edge padding. Pure silence returns `SilenceOnly` to avoid Whisper hallucinations and unnecessary API calls.
- Rebuilds a clean 44-byte RIFF/WAVE header in `Zeroizing<Vec<u8>>`.

### 8.4 Hardened Groq TLS Client Controls ([groq_client.rs](../windows-host/src/groq_client.rs))

- **Hardcoded target & model:** `https://api.groq.com/openai/v1/audio/transcriptions`, `model = "whisper-large-v3"`, `response_format = "json"`, `temperature = "0"`.
- **Transport hardening:** `reqwest 0.12` with `default-features = false` + `rustls-tls-webpki-roots` (no `native-tls`, no cookies, no gzip/brotli codecs), `.no_proxy()`, `.https_only(true)`, `min_tls_version(TLS 1.2)`, `redirect::Policy::none()`, `pool_max_idle_per_host(1)`.
- **SSRF / hosts-file defense (`PublicOnlyGroqResolver`):** Rejects any hostname other than `api.groq.com` and drops all non-public addresses:
  - IPv4: private, loopback, link-local, broadcast, documentation, multicast, unspecified, CGNAT/Tailscale `100.64.0.0/10`, benchmarking `198.18.0.0/15`, `0.0.0.0/8`, `240.0.0.0/4`.
  - IPv6: IPv4-mapped (re-checked via IPv4 rules), loopback, unspecified, multicast, ULA `fc00::/7`, link-local `fe80::/10`, documentation `2001:db8::/32`, NAT64 `64:ff9b::/96`.
- **API key hygiene:** Reads `GROQ_API_KEY_LANCLIP` from process env or `HKCU\Environment` (refusing unexpanded `REG_EXPAND_SZ` containing `%`), validates printable ASCII (`0x21..=0x7E`, `<= 512` chars), wraps in `Zeroizing<String>`, marks `AUTHORIZATION` header `set_sensitive(true)`.
- **Budgets & retries:** Lazy `OnceLock<Client>`, `Semaphore(1)`, `10` calls / `60s` sliding cap, `4s` connect timeout, `18s` per-attempt timeout, max `1` retry (`500ms` delay) on connect/timeout or `500/502/503/504` only if elapsed `< 12s`, streaming body cap `256 KiB`.
- **Transcript sanitization:** Normalizes CRLF/CR to LF, strips `\0`, unsafe control characters, zero-width chars, and Unicode BiDi override/isolate characters (Trojan Source defense), caps at `16,384` chars.
- **Known crate limitation:** `reqwest::multipart::Part::bytes` requires an owned `Vec<u8>`, so a transient non-`Zeroizing` copy of the sanitized WAV exists briefly during multipart submission while the original remains `Zeroizing`.

---

## 9. Persistence, Configuration and Observability

### 9.1 Storage and Artifact Inventory

| Platform | Path / Identifier | Contents | Protection / Retention |
| :--- | :--- | :--- | :--- |
| Android | `AndroidKeyStore` alias `lanclip_session_master_v1` | AES-256-GCM master wrapping key | Hardware-backed (OS randomized IV required, non-exportable). |
| Android | DataStore `lanclip_session` (`encrypted_session_v1`) | Sealed `PairedSession` JSON (`host`, `ip`, `port`, `sid`, `k_c2s`, `k_s2c`, `seq_num`) | Encrypted by `KeystoreCipher`; excluded via [backup_rules.xml](../app/src/main/res/xml/backup_rules.xml) and [data_extraction_rules.xml](../app/src/main/res/xml/data_extraction_rules.xml). |
| Android | DataStore `lanclip_session` boolean keys | `crop_after_camera_capture`, `crop_after_gallery_share`, `camera_enabled`, `audio_enabled` | Non-secret UX preferences; defaults `false, false, true, false`. |
| Windows | `%LOCALAPPDATA%\LanClip\session.bin` | DPAPI-sealed `SessionDiskRecord` (`sid`, `k_c2s`, `k_s2c`, `last_seq_num`, `client_name`, `port`, `paired_mac`) | `CryptProtectData` (`CRYPTPROTECT_UI_FORBIDDEN`); atomic `.tmp` rename; deleted on Unpair. |
| Windows | `%LOCALAPPDATA%\LanClip\prefs.json` | `HostPrefs` JSON (see schema below) | Atomic `.tmp` rename; backward-compatible `#[serde(default)]`. |
| Windows | `%LOCALAPPDATA%\LanClip\lanclip.log` (`.log.1`) | Structured `tracing` operational logs (no secrets/media/transcripts) | `SizeBoundedLogWriter` rotates at `2 MiB` (closes handle before rename). |
| Windows | `%LOCALAPPDATA%\LanClip\lanclip_icon.png` | Embedded toast icon asset | Rewritten only when bytes differ from embedded resource. |
| Windows | `HKCU\Software\Classes\AppUserModelId\LanClip.Host` | `DisplayName` + `IconUri` for unpackaged WinRT Toast notifications | Per-user registry, zero admin privileges required. |
| Windows | `HKCU\Environment` / env `GROQ_API_KEY_LANCLIP` | Opt-in Groq API key | Read lazily only on permitted transcription. |
| Windows | `Documents\LanClip\LanClip_YYYYMMDD_HHMMSS_mmm.<ext>` | Opt-in archived received images (`jpg` / `webp`) | Disabled by default (`save_to_documents = false`); `create_new(true)` collision-safe suffixes. |

### 9.2 `prefs.json` (`HostPrefs`) Schema

| Field | Type | Default | Constraint / Notes |
| :--- | :--- | :--- | :--- |
| `notifications_enabled` | `bool` | `true` | Controls routine info toasts; security warnings always bypass. |
| `max_image_kb` | `Option<u32>` | `null` (`Original`) | Clamped to `50..=2900` on load; synced to Android on ping/handshake/image. |
| `save_to_documents` | `bool` | `false` | Skipped when `mode == Disabled`. |
| `audio_enabled` | `bool` | `false` | Master switch for Groq Whisper transcription. |
| `audio_write_enabled` | `bool` | `false` | Controls whether audio attached to an image bundle is transcribed. |

### 9.3 Release Logging and Privacy Guarantees

- **Android:** [rules.keep](../app/src/main/keepRules/rules.keep) applies `-assumenosideeffects` to strip `Log.v`, `Log.d`, `Log.i`, and `Log.w` across app and dependencies (keeping `Log.e` for hardware/system faults), paired with CameraX `Log.ERROR`.
- **Windows:** `lanclip.log` logs metadata only (`peer_ip`, `mac`, `incoming_bytes`, `dib_bytes`, `latency_ms`, `http_status`, `transcript_chars`, `audio_status`). Raw image bytes, audio samples, transcript contents, pairing private keys, session keys, and API keys are **never** logged.

---

## 10. Threat Model and Security Architecture

### 10.1 Defense-in-Depth Request Gate Pipeline

```mermaid
flowchart LR
    G1["1. Wi-Fi Socket Bind + RFC 1918"] --> G2["2. Anti-CSRF + X-LanClip-Client"]
    G2 --> G3["3. IPv4 Subnet Mask Check"]
    G3 --> G4["4. Per-IP Rate Limiter (5/60s)"]
    G4 --> G5["5. Mode Disabled Fail-Fast"]
    G5 --> G6["6. LCLP 46B Header + 1-Bit Flag"]
    G6 --> G7["7. ct_eq(sid) + SendARP MAC"]
    G7 --> G8["8. SeqNum > last_seq_num"]
    G8 --> G9["9. Off-Lock AES-256-GCM (46B AAD)"]
    G9 --> G10["10. DPAPI Persist SeqNum"]
    G10 --> G11["11. AudioPolicyGate + Sanitizer"]
```

### 10.2 Threat Matrix

| Threat / Attack Vector | Security Control | Residual Risk / Caveat | Verification |
| :--- | :--- | :--- | :--- |
| **Passive Wi-Fi sniffing / harvest-now-decrypt-later** | `ML-KEM-768` + `X25519` hybrid KEM + `AES-256-GCM` `LCLP v1` frames | Local Wi-Fi metadata (timing, payload size, peer IP) remains visible on LAN | `CryptoProtocolTest`, `crypto.rs` tests |
| **Rogue QR or MITM during pairing** | Physical out-of-band visual QR scan, `120s` TTL, canonical `transcript_hash`, mutual `HANDSHAKE_OK`/`HANDSHAKE_ACK` proofs | User physically scanning an attacker-substituted screen | `CryptoProtocolTest`, `server.rs` tests |
| **Session hijack / re-pair overwrite** | `POST /v1/handshake` blocked with `403 ALREADY_PAIRED` while paired; requires desktop **Unpair Device** | Local attacker with desktop user account access | `VERIFICATION.md` §4.3 |
| **Spoofed LAN device on same Wi-Fi** | `sid` (`128-bit` secret) + `SendARP` L2 `paired_mac` check (`403 MAC_MISMATCH` + urgent toast) | Same-subnet MAC spoofing still fails `AES-256-GCM` without `k_c2s` | `server.rs` tests, `VERIFICATION.md` §4.6 |
| **Replay / forged high-SeqNum DoS** | Pre-encrypt DataStore `seqNum` mutex; server checks `seq_num > last_seq_num` before decrypt, commits only after GCM pass, persists via DPAPI before Groq | Intentional crash before DPAPI persist on pure image frame | `server.rs` `forged_high_seq_*` tests |
| **Browser CSRF / DNS rebinding from PC** | Rejects `Origin`, `Referer`, `Sec-Fetch-*`; mandates `X-LanClip-Client: android-v1`; binds single RFC 1918 IP | Malicious local native process running as same OS user | `server.rs` tests, `VERIFICATION.md` §4.1–4.2 |
| **Cellular / public IP exfiltration (Android)** | `Rfc1918Validator` in URL + OkHttp `Dns`, `wifiNetwork.socketFactory`, no redirects | Cleartext XML flag required because Android XML lacks CIDR matching | `Rfc1918ValidatorTest` |
| **Routed / VPN / virtual interface exposure** | Excludes `vEthernet`, `WSL`, `Hyper-V`, `Docker`, `Tailscale`, `WireGuard`, `WinTUN`, `TAP-Windows`, `OpenVPN`, `ZeroTier`, `Hamachi`, `VirtualBox`, `VMware`, `Npcap Loopback`, `Loopback`; tie-breaks by gateway then `Ipv4Metric` | Multi-homed physical LAN adapters select lowest-metric gateway adapter | `network.rs` tests |
| **Pre-auth brute-force / IP table DoS** | `5` failures / `60s` per IP (`429`), sweep at `64` entries, cap `MAX_TRACKED_IPS = 512`, `5s` toast cooldown | Distributed LAN flood across >512 spoofed subnet IPs | `security.rs`, `server.rs` tests |
| **Image decompression bomb / malformed WAV** | `4096×4096` dim limit, `128 MiB` decode cap, RIFF subchunk checked math, magic-byte smuggling rejection | — | `clipboard.rs`, `audio.rs` tests |
| **Audio feature oracle / unauthorized Groq egress** | Post-auth `AudioPolicyGate` + compile-time `TranscriptionPermit` + `PublicOnlyGroqResolver` + `10/min` cap + `no_proxy` + no redirects | `reqwest` `Part::bytes` creates one transient `Vec<u8>` copy during upload | `server.rs`, `audio.rs`, `groq_client.rs` tests |
| **Clipboard History / Cloud Sync leakage** | Not controllable by app; documented OS privacy guidance | Windows `Win+V` history, Cloud Clipboard Sync, and 3rd-party clip managers can capture `CF_DIB`/`CF_UNICODETEXT` | User Windows Settings |
| **UIPI / accidental focus auto-paste** | Always starts in `CopyOnly`; `SendInput` targets foreground window only when user opts into `CopyAndAutoPaste` | Elevated (Admin) windows silently block standard-user `Ctrl+V` | `VERIFICATION.md` §3.4 |
| **Trojan Source / BiDi clipboard injection** | `sanitize_transcript` strips `\0`, unsafe controls, zero-width chars, Unicode BiDi overrides/isolates | — | `audio.rs` tests |

---

## 11. Build, Packaging and Release Hardening

- **Android (`:app`, [app/build.gradle.kts](../app/build.gradle.kts)):**
  - `release` enables R8 optimization (`optimization { enable = true }`) and applies signing config from gitignored `keystore.properties` when present.
  - [rules.keep](../app/src/main/keepRules/rules.keep) preserves `ComponentRegistrar.<init>()` for `MlKitContext` reflective initialization under R8 full mode and strips `Log.v/d/i/w`.
  - Packaging excludes `META-INF/versions/**`, signature files (`*.SF`, `*.DSA`, `*.RSA`), `INDEX.LIST`, and `DEPENDENCIES`.
  - [AndroidManifest.xml](../app/src/main/AndroidManifest.xml) declares only `CAMERA`, `RECORD_AUDIO`, `INTERNET`, and `ACCESS_NETWORK_STATE`, with `allowBackup="false"`.
- **Windows (`windows-host`, [build.rs](../windows-host/build.rs)):**
  - `#![windows_subsystem = "windows"]` prevents a background console window.
  - `build.rs` locates `rc.exe` from the Windows 10/11 SDK to embed `assets/lanclip.rc` / `lanclip.ico` into `lanclip-host.exe`.
  - Tray (`lanclip_tray.png`) and toast (`lanclip_icon_256.png`) icons are compiled directly into the executable via `include_bytes!`.

---

## 12. Architecture Decision Records

| ID | Decision | Rationale & Trade-Off | Status |
| :--- | :--- | :--- | :--- |
| **ADR-001** | Hybrid `ML-KEM-768` + `X25519` over visual QR pairing | Combines NIST FIPS 203 post-quantum security with classical RFC 7748; ~1.75 KB payload fits cleanly in ECC `L` QR at `>= 4 px/module`. | Accepted |
| **ADR-002** | Use Bouncy Castle `1.87` lightweight API directly on Android | Prevents collision with Android's built-in stripped `"BC"` JCA security provider while giving exact FIPS 203 `ML-KEM-768` wire parity with Rust `ml-kem`. | Accepted |
| **ADR-003** | Permit cleartext HTTP in `network_security_config.xml` + enforce RFC 1918 in Kotlin | Android XML `<domain-config>` lacks IPv4 CIDR matching for dynamic LAN IPs; `Rfc1918Validator` + `TRANSPORT_WIFI` `socketFactory` enforce strict LAN isolation at runtime. | Accepted |
| **ADR-004** | Force `OperatingMode::CopyOnly` on every Windows host launch | Prevents unintended `Ctrl+V` injection into whatever window holds focus after reboot or accidental restart. | Accepted |
| **ADR-005** | Evaluate `AudioPolicyGate` post-auth using compile-time `TranscriptionPermit` | Prevents unauthenticated probing of host `audio_enabled` state and guarantees at compile time that `GroqClient::transcribe` cannot run without policy validation. | Accepted |
| **ADR-006** | Isolate Groq Whisper egress strictly to the Windows host | Keeps Android 100% LAN-only with no API key on the phone, centralizes egress firewalling/TLS/SSRF controls, and avoids exposing cloud secrets to mobile backups. | Accepted |
| **ADR-007** | Queue rapid non-crop captures as compressed JPEG (`max 5`, `500ms` cooldown) | Avoids holding multiple ~48 MB uncompressed bitmaps in RAM while keeping shutter UX responsive and allowing camera teardown mid-upload. | Accepted |
| **ADR-008** | Piecewise `0..=100` Image Size slider (`50–2900 KB` / `Original`) synced via API responses | Gives fine control (`4 KB` steps) in the document range (`50–250 KB`) and coarse steps up to `2900 KB` / `Original`, without adding a dedicated control endpoint. | Accepted |

---

## 13. Testing and Verification Matrix

### 13.1 Android Unit Tests (`.\gradlew.bat :app:testDebugUnitTest`)

| Test File | Architectural Invariants Covered |
| :--- | :--- |
| [CryptoProtocolTest.kt](../app/src/test/java/com/lanclip/app/CryptoProtocolTest.kt) | Bit-for-bit Rust cross-platform key derivation vector, `ML-KEM-768` wire sizes/encaps roundtrip, QR expiry/non-RFC-1918 rejection, audio & bundle `LCLP` frame headers. |
| [Rfc1918ValidatorTest.kt](../app/src/test/java/com/lanclip/app/Rfc1918ValidatorTest.kt) | Accepts `10/8`, `172.16/12`, `192.168/16`; rejects public, loopback, APIPA, hostnames, IPv6. |
| [CaptureQueueTest.kt](../app/src/test/java/com/lanclip/app/CaptureQueueTest.kt) | `500ms` monotonic cooldown, 5-item cap across hardware/queued/active slots, FIFO restart, `drainAndWipe` generation guard, abort release. |
| [CropGeometryTest.kt](../app/src/test/java/com/lanclip/app/CropGeometryTest.kt) | 9-handle drags, `0.08` min fraction, CW/CCW 90° roundtrips, `unrotatePixelCropRect`, `normalizeCapturedCropRect`. |
| [ImageSizingTest.kt](../app/src/test/java/com/lanclip/app/ImageSizingTest.kt) | Monotonic `50–2900 KB` → `720–2048px` scaling and iterative quality/edge budget fitting. |
| [CameraZoomTest.kt](../app/src/test/java/com/lanclip/app/CameraZoomTest.kt) | Pinch-to-zoom clamping, ultra-wide zoom floor, non-finite/inverted bounds safety, formatting. |
| [AudioPayloadTest.kt](../app/src/test/java/com/lanclip/app/AudioPayloadTest.kt) | `ChunkedPcmBuffer` chunking/cap/wipe, 44-byte RIFF/WAVE header, Rust-exact `MediaBundleEncoder` wire format, duration/size formatting. |
| [LanClipStateTest.kt](../app/src/test/java/com/lanclip/app/LanClipStateTest.kt) | Standby defaults, connected camera gating, crop confirm/cancel return modes, background send isolation, camera+audio toggle guard, disabled mode blocking, audio outcome messages. |

### 13.2 Windows Host Unit Tests (`cargo test` in `windows-host/`)

| Module | Test Coverage Scope |
| :--- | :--- |
| `server.rs` | Browser Origin / missing client header (`403`), off-subnet rejection (`403`), replay (`409`), MAC mismatch (`403`), disabled mode (`403`), `5`-failure rate limit (`429`), `max_image_kb` ping sync, forged high-seq non-advance, post-auth audio-only anti-oracle, bundle writing-off zero-Groq guarantee. |
| `crypto.rs` | Hybrid handshake vectors, `LCLP` header/nonce/flag/length validation, AEAD tamper rejection. |
| `audio.rs` | Bundle envelope bounds/overflows, `AudioPolicyGate` matrix, WAV chunk/odd-pad/magic rejection, two-factor VAD silence trimming, transcript BiDi/control sanitization. |
| `groq_client.rs` | `is_public_global_ip` CIDR filtering, API key validation, bounded response checks. |
| `network.rs` | RFC 1918 checks, `prefix_to_netmask`, `same_subnet`, virtual/VPN adapter blocklist. |
| `security.rs` | `RateLimiter` `MAX_TRACKED_IPS` cap and `5s` security toast throttling. |
| `persistence.rs` | DPAPI roundtrip, backward-compatible `HostPrefs` deserialization & `max_image_kb` clamping. |
| `clipboard.rs` | Image budget resizing, `CF_DIB` / UTF-16 encoding, `Documents\LanClip` file saving. |
| `state.rs` | Piecewise `0..=100` slider tick ↔ KB roundtrip and formatting. |
| `main.rs` | `SizeBoundedLogWriter` rotation to `.log.1` without Windows handle locks. |
| `qr_window.rs`, `tray.rs` | Window geometry / rect intersection and tray helpers. |

For Windows Firewall setup (`-Profile Private`, port `54821`), functional E2E pairing/clipboard checks, and adversarial `curl.exe` verification steps, see [VERIFICATION.md](VERIFICATION.md).
