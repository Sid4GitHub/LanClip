# LanClip Architecture

LanClip moves photos (and optional voice notes) from an Android phone straight to a Windows 10/11 clipboard over your private Wi-Fi—encrypted end-to-end with **ML-KEM-768 + X25519 + AES-256-GCM**, kept in RAM on the phone, with zero cloud relays.

[HLD](#1-system-hld) · [Components](#2-component-hld) · [Flows](#3-pairing--core-flows) · [Wire Protocol](#4-wire-protocol-lclp-v1) · [Security](#5-security--audio-boundary) · [Storage & Limits](#6-storage-config--limits) · [Decisions](#7-why-things-are-built-this-way)

---

## 1. System HLD

```mermaid
flowchart LR
    Phone["Android App (RAM and LAN only)"] -->|"HTTP/1.1 + LCLP v1 (AES-256-GCM)"| Host["Windows Host (lanclip-host.exe)"]
    Gallery["Gallery Share (ACTION_SEND)"] --> Phone
    Host -->|"CF_DIB / CF_UNICODETEXT"| Clip["Windows Clipboard"]
    Host -->|"Optional archive"| Docs["Documents/LanClip"]
    Host -.->|"Opt-in TLS 1.2+ (speech only)"| Groq["api.groq.com:443"]
```

**At a glance**

- **Android is strictly local:** No storage or location permissions, no temp files, no internet calls—every outbound socket binds to `TRANSPORT_WIFI` and must match RFC 1918 IPv4.
- **Windows owns the clipboard & egress:** Runs silently from the system tray (`#![windows_subsystem = "windows"]`), binds only to the active private LAN IPv4 (default port `54821`), and is the only side that can optionally call Groq Whisper.
- **Safe defaults everywhere:** Windows always starts in `Copy Only`. Audio transcription, audio-with-image writing, and saving to `Documents\LanClip` all default to `false`.
- **Single-device trust:** One host pairs with one phone at a time, pinned by `sid`, monotonic `SeqNum`, and L2 MAC address (`SendARP`).

---

## 2. Component HLD

### Android (`:app` — Kotlin, Compose, CameraX, Bouncy Castle `1.87`)

```mermaid
flowchart TB
    UI["Activity and Compose UI (Standby, Camera, Crop, Voice Note)"] --> VM["LanClipViewModel (State, 60s Idle Close, Lock Teardown)"]
    VM --> Capture["Capture and Media (CameraX, CaptureQueue max 5, Crop, Audio)"]
    VM --> Crypto["Crypto and Storage (ML-KEM-768, X25519, LCLP, Keystore DataStore)"]
    VM --> Net["LAN Transport (WifiNetworkMonitor, Rfc1918Validator, OkHttp)"]
    UI --> QR["QrPairingAnalyzer (Bundled ML Kit)"]
    QR --> Crypto
    Crypto --> Net
```

- **UI & Lifecycle:** Opens in **Standby Home** (`CameraMode.OFF`). CameraX unmounts on close, `ON_STOP`, device lock (`ACTION_SCREEN_OFF`), or 60s idle; status reconnects on resume / unlock (`ACTION_USER_PRESENT`). `LanClipApplication` caps CameraX logs at `Log.ERROR` and limits probing to the back camera.
- **Capture & Queue:** Non-crop shots go into `CaptureQueue` (`max 5`, `500ms` cooldown) as compressed JPEGs so rapid snaps don't pile up ~48 MB bitmaps in RAM. Crop mode and `ACTION_SEND` gallery shares stay in memory (`content://` only, EXIF-rotated).
- **Crop & Brush / Whitener:** `CropImageScreen` uses wide, unclipped handles (`42dp` corner / `32dp` edge hit zones, `12dp` Crop-mode inset, adaptive tight-crop clamping). **Brush** starts disabled (`isBrushMode = false`) on every photo, fits only `cropRect` to the viewport (`1×–5×` pinch-zoom/pan, `NaN`/zero zoom guard, stray-dot cancellation), stores opaque midpoint Bézier strokes in unrotated source `[0, 1]` coords (`MAX_STROKES = 200`, `MAX_POINTS_PER_STROKE = 2000`), offers **White** + Uni-ball Air Micro **Black/Blue/Red** presets + **Match Paper** (`11×11` 85th-pct) + **`+` exact picker** (`3×3` median, max 2 custom swatches), and provides a unified 50-step **Undo** stack (strokes, crop, rotate, Reset). `ImagePayloadEncoder` runs a single crop-paint-rotate pass into one `ARGB_8888` bitmap (no duplicate rotated copy).
- **Audio:** `AudioPayloadRecorder` captures 16 kHz mono 16-bit PCM into fixed `16 KiB` chunks (no `ByteArrayOutputStream` resize leftovers), stops immediately on OS mic-silence or lock, and zeroes every buffer on exit.
- **Crypto & Net:** Bouncy Castle lightweight classes avoid Android's stripped `"BC"` provider. `SessionStore` locks and persists `SeqNum` *before* encryption; `LanClipClient` shares one `OkHttpClient` pool bound to the Wi-Fi `Network`.

### Windows (`windows-host/` — Rust `2021`, Axum `0.8`, Tokio, Win32)

```mermaid
flowchart TB
    Tray["Win32 Main Thread (tray, QR popup, Size slider, WinRT Toast)"] <-->|"mpsc(64) + RwLock"| Server["Axum Server (security middleware, route handlers)"]
    Server --> Crypto["crypto.rs and persistence.rs (LCLP v1, DPAPI)"]
    Server --> Policy["audio.rs (AudioPolicyGate, VAD, sanitizer)"]
    Policy --> Groq["groq_client.rs (PublicOnlyGroqResolver, Whisper)"]
    Server --> Clip["clipboard.rs (Decode cap, CF_DIB, Ctrl+V, Docs save)"]
    Main["main.rs and network.rs (RFC 1918 bind, SendARP, 2 MiB log)"] --> Server
```

- **Threading model:** Win32 tray/popups run on the STA main thread (`HWND_MESSAGE` wakes `GetMessageW` via `PostMessageW`). Tokio handles HTTP, while `spawn_blocking` isolates `15 MB` AEAD decryption, `SendARP`, DPAPI I/O, image decoding, and WAV parsing so nothing blocks the event loop or holds `AppState` write locks.
- **Delivery serialization:** A `delivery_lock` mutex ensures concurrent image/text arrivals never interleave clipboard writes or `Ctrl+V` pastes.

---

## 3. Pairing & Core Flows

### Pairing Lifecycle

```mermaid
stateDiagram-v2
    [*] --> Unpaired : Start (no session.bin)
    [*] --> Paired : Start (valid DPAPI session.bin)
    Unpaired --> PairingOpen : Tray - Show Pairing QR (120s TTL)
    PairingOpen --> Unpaired : Expired or window closed (zeroize keys)
    PairingOpen --> Paired : Valid /v1/handshake (Save MAC + DPAPI)
    Paired --> Unpaired : Tray - Unpair Device (wipe + delete)
```

Re-pairing is blocked while `Paired` (`403 ALREADY_PAIRED`)—you must click **Unpair Device** first. On startup, if `54821` is taken, an unpaired host falls back to an OS-assigned port; a paired host fails loudly so the phone's endpoint never silently drifts.

### QR Pairing Handshake

```mermaid
sequenceDiagram
    autonumber
    actor User
    participant Win as "Windows Host"
    participant Phone as "Android App"
    User->>Win: Click Show Pairing QR
    Win-->>User: Display ~1.75 KB JSON QR (ECC L, 120s TTL)
    User->>Phone: Scan QR
    Phone->>Phone: Check RFC 1918, TTL, sizes -> X25519 + ML-KEM-768 -> HKDF
    Phone->>Win: POST /v1/handshake (ct_kem, pk_c, client_proof)
    Win->>Win: SendARP MAC, decaps, verify HANDSHAKE_OK
    Win-->>Phone: 200 OK (server_proof, max_image_kb, audio flags)
    Win->>Win: Zeroize ephemerals, close QR, save DPAPI session.bin
    Phone->>Phone: Verify HANDSHAKE_ACK, save Keystore session (seq=0)
```

### Encrypted Media & Opt-In Audio Flow

```mermaid
sequenceDiagram
    autonumber
    participant Phone as "Android App"
    participant Srv as "Windows server.rs"
    participant Gate as "AudioPolicyGate / Groq"
    participant Clip as "clipboard.rs"
    Phone->>Phone: Persist seqNum+1, encrypt 46B LCLP frame
    Phone->>Srv: POST /v1/image (<= 15 MB)
    Srv->>Srv: Middleware, Disabled check, header, MAC, off-lock decrypt
    Srv->>Srv: Commit last_seq_num to DPAPI BEFORE audio handling
    Srv->>Gate: Evaluate (mode, audio_enabled, write_enabled, has_image)
    alt Permitted and speech detected
        Gate-->>Srv: Sanitized transcript (<= 16,384 chars)
    else Ignored, disabled, or silence
        Gate-->>Srv: Zeroize wav bytes (no Groq call)
    end
    Srv->>Clip: Lock delivery, decode, write CF_DIB / text (+ optional Ctrl+V)
    Srv-->>Phone: 200 OK (status, max_image_kb, audio_status)
```

- **Copy Only vs. Auto-Paste:** In `Copy Only`, image + transcript write `CF_DIB` and `CF_UNICODETEXT` atomically. In `Copy & Auto-Paste`, image pastes first (`100ms` settle), waits `350ms`, then text pastes (`100ms` settle). Single-item paste settles `60ms`.
- **Live Size Sync:** Moving the Windows **Image Size** slider updates `max_image_kb`, which rides back on every `200 OK` from `/v1/handshake`, `/v1/ping`, and `/v1/image`.

---

## 4. Wire Protocol (`LCLP v1`)

### Binary Frame (`POST /v1/image` & `/v1/ping`)

```text
 0      4    5     6                22        30           42       46
 +------+----+-----+----------------+---------+------------+--------+--------------------+
 | LCLP | 01 | Flg |   SessionID    | SeqNum  |   Nonce    | CT Len | Ciphertext + Tag   |
 |  4B  | 1B | 1B  |      16B       |  8B BE  | 4B Rnd+Seq | 4B BE  |    N bytes (>=16)  |
 +------+----+-----+----------------+---------+------------+--------+--------------------+
 |<----------------------- 46-byte AAD (AES-256-GCM) -------------->|
```

- **Flags (single bit only):** `0x01` JPEG · `0x02` WebP · `0x04` Ping (`CT Len == 16`) · `0x08` Audio WAV · `0x10` Media Bundle.
- **Nonce binding:** Trailing 8 bytes of `Nonce` must equal `SeqNum` (`>= 1`, strictly increasing).
- **Bundle envelope (`0x10`):** `[1B ver=0x01][1B img_flag][4B BE img_len <= 10 MiB][img][4B BE wav_len <= 4 MB][wav]` with checked math and zero trailing bytes.

### Hybrid Key Schedule

```text
transcript = SHA256(u8(1) || sid(16) || utf8(ip) || u16_be(port) || pk_x_s(32) || ek_kem(1184) || pk_x_c(32) || ct_kem(1088))
PRK        = HKDF-Extract(SHA-256, salt = sid || transcript, ikm = ss_kem(32) || ss_x25519(32))
k_c2s      = HKDF-Expand(PRK, "lanclip-v1-c2s", 32)   // client_proof: AES-GCM("HANDSHAKE_OK", aad=transcript)
k_s2c      = HKDF-Expand(PRK, "lanclip-v1-s2c", 32)   // server_proof: AES-GCM("HANDSHAKE_ACK", aad=transcript)
```

All `/v1/handshake` binary fields use unpadded `base64url` (`sid` 16B, X25519 32B, ML-KEM-768 `ek` 1184B / `ct` 1088B / `ss` 32B, nonces 12B, GCM tag 16B). Bit-for-bit parity is enforced by `CryptoProtocolTest`.

### Endpoints

All routes require `POST` + `X-LanClip-Client: android-v1`.

| Route | Max Body | Android Timeouts (call / conn / read / write) | Key Response Fields |
| :--- | :--- | :--- | :--- |
| `/v1/handshake` | `4 KB` | `10s / 3s / 5s / 5s` | `server_nonce`, `server_proof`, `max_image_kb`, `audio_enabled`, `audio_write_enabled` |
| `/v1/ping` | `64 B` | `1500 / 1000 / 1500 / 1000 ms` | `status` (`"ok"`), `mode`, `max_image_kb`, `audio_enabled`, `audio_write_enabled` |
| `/v1/image` | `15 MB` | Image: `10s / 3s / 5s / 5s` · Audio/Bundle: `55s / 3s / 40s / 12s` | `status` (`"copied" \| "pasted" \| "skipped"`), `max_image_kb`, `audio_status` |

<details>
<summary><strong>Full HTTP Error Code Matrix</strong></summary>

| Status | `error` Code | When |
| :--- | :--- | :--- |
| `400` | `BAD_REQUEST` | Malformed JSON/base64, bad `LCLP` header/nonce/length, GCM tag failure, bad bundle envelope |
| `400` | `INVALID_IMAGE` | Corrupt image, dimension `> 4096`, decode alloc `> 128 MiB`, DIB overflow |
| `400` | `INVALID_AUDIO` | Bad RIFF/WAVE, not 16 kHz mono PCM16, duration outside `0.15s–120s`, `> 4 MB`, disguised magic |
| `401` | `UNAUTHORIZED` | Unpaired host or `sid` fails constant-time check (shows *Session Expired* on Android) |
| `403` | `DISABLED` | Host mode is `Disabled` on `/v1/image` |
| `403` | `AUDIO_DISABLED` | Post-auth `FLAG_AUDIO_WAV` while host audio toggle is off |
| `403` | `ALREADY_PAIRED` | `/v1/handshake` while already paired |
| `403` | `PAIRING_CLOSED` | QR window closed or `120s` TTL expired |
| `403` | `FORBIDDEN_ORIGIN` | Browser header present or missing `X-LanClip-Client: android-v1` |
| `403` | `SUBNET_MISMATCH` | Peer IP outside adapter subnet mask or IPv6 |
| `403` | `MAC_MISMATCH` | `SendARP` MAC differs from `paired_mac` (fires urgent toast bypassing mute) |
| `409` | `REPLAY_REJECTED` | `seq_num <= last_seq_num` |
| `413` | *(Axum limit)* | Body exceeds `4 KB`, `15 MB`, or `64 B` |
| `429` | `RATE_LIMITED` | `>= 5` failed auth/handshake attempts from one IP within `60s` |
| `500` | `INTERNAL_ERROR` | Unexpected OS, DPAPI, or clipboard failure |
| `502` | `TRANSCRIPTION_FAILED` | Groq error, timeout, bad/oversized JSON, or `10/min` egress cap |
| `503` | `GROQ_KEY_MISSING` | `GROQ_API_KEY_LANCLIP` unset/invalid on audio-only request |

</details>

---

## 5. Security & Audio Boundary

**Layered LAN guards** (in execution order):

1. **Private-network lock:** Android enforces RFC 1918 IPv4 in URL checks and OkHttp `Dns` while binding sockets to `TRANSPORT_WIFI`. Windows skips loopback, APIPA, and virtual/VPN adapters (`vEthernet`, WSL, Hyper-V, Docker, Tailscale, WireGuard, OpenVPN, etc.), preferring the lowest-metric interface with a default gateway, and checks `same_subnet` on every request.
2. **Browser & DoS guards:** Rejects `Origin`, `Referer`, and `Sec-Fetch-*`; requires `X-LanClip-Client: android-v1`; caps failed auth at `5 / 60s` per IP (`MAX_TRACKED_IPS = 512`, `5s` security toast cooldown).
3. **Identity & replay:** Constant-time `sid` check (`subtle::ConstantTimeEq`), `SendARP` L2 MAC pinning (mismatch raises an urgent toast even when muted), and `SeqNum` verification *before* decryption—forged high-sequence frames never bump `last_seq_num`.
4. **Memory hygiene:** Plaintext media and keys are zeroed after use (`Arrays.fill` on Android, `Zeroizing` / `ZeroizeOnDrop` on Windows). Windows caps image decode at `4096×4096` / `128 MiB` and retries `OpenClipboard` up to `5×` (`10ms`) behind an RAII `CloseClipboard()` guard.
5. **Post-auth `AudioPolicyGate`:** Evaluated *after* auth and DPAPI `last_seq_num` save (no unauthenticated `audio_enabled` oracle). Returns an unforgeable `TranscriptionPermit` only when `mode != Disabled`, `audio_enabled`, and `(!has_image || audio_write_enabled)`; otherwise bundled audio is zeroed with zero API-key read.
6. **Hardened Groq egress (`groq_client.rs`):** Hardcoded `https://api.groq.com/openai/v1/audio/transcriptions` (`whisper-large-v3`, `language=en`), `reqwest` with `rustls-tls-webpki-roots` (no proxy, no redirects, no compression, TLS 1.2+), `PublicOnlyGroqResolver` (blocks private, CGNAT, loopback, link-local, ULA, NAT64, IPv4-mapped), `Semaphore(1)`, `10/min` cap, `4s` connect / `18s` attempt / 1 retry `< 12s`, `256 KiB` response cap.
7. **Input/output sanitization:** `SanitizedWavAudio` strips non-`fmt`/`data` RIFF chunks, rejects disguised JPEG/PNG/GIF/PDF/ZIP/RIFF magic, and trims silence (`20ms` windows, `RMS >= 65.0` or `peak >= 350`, `>= 3` active, `~240ms` padding). Transcripts drop `\0`, unsafe controls, zero-width chars, and Unicode BiDi overrides (`<= 16,384` chars).

> [!NOTE]
> Android allows cleartext HTTP in [network_security_config.xml](../app/src/main/res/xml/network_security_config.xml) only because Android XML cannot express CIDR rules for dynamic LAN IPs; `Rfc1918Validator` enforces the restriction at runtime. On Windows, `reqwest::multipart::Part::bytes` requires an owned `Vec<u8>`, creating one short-lived non-`Zeroizing` copy of the sanitized WAV during upload.

> [!WARNING]
> **Windows OS limits:** Clipboard History (`Win+V`), Cloud Clipboard Sync, and third-party clipboard managers can capture anything written as `CF_DIB` or `CF_UNICODETEXT`. Standard-user `SendInput` (`Ctrl+V`) is also blocked by UIPI against elevated (Admin) windows.

---

## 6. Storage, Config & Limits

| Side | Location | Contents / Defaults |
| :--- | :--- | :--- |
| Android | Keystore `lanclip_session_master_v1` | Hardware-backed AES-256-GCM wrapping key (non-exportable) |
| Android | DataStore `lanclip_session` | Sealed session JSON + UX flags (`cropCamera=false`, `cropGallery=false`, `camera=true`, `audio=false`) + brush color prefs (`last_brush_color_argb`, `last_brush_color_is_paper`, `custom_brush_colors_argb`, max 2 hex CSV, kept on `clearSession()`); excluded from backups (`allowBackup="false"`) |
| Windows | `%LOCALAPPDATA%\LanClip\session.bin` | DPAPI-sealed session + `last_seq_num` + `paired_mac` (atomic `.tmp` write, deleted on Unpair) |
| Windows | `%LOCALAPPDATA%\LanClip\prefs.json` | `notifications_enabled: true`, `max_image_kb: null`, `save_to_documents: false`, `audio_enabled: false`, `audio_write_enabled: false` |
| Windows | `%LOCALAPPDATA%\LanClip\lanclip.log` | Metadata-only logs (no keys, bytes, or transcripts), rotates at `2 MiB` to `.log.1` |
| Windows | `HKCU\Software\Classes\AppUserModelId\LanClip.Host` | Toast AUMID + icon (`lanclip_icon.png`); `GROQ_API_KEY_LANCLIP` read from env or `HKCU\Environment` (rejects unexpanded `REG_EXPAND_SZ`) |
| Windows | `Documents\LanClip\` | Opt-in archived images (`LanClip_YYYYMMDD_HHMMSS_mmm.<ext>`, collision-safe) |

**Release logging:** Android R8 ([rules.keep](../app/src/main/keepRules/rules.keep)) strips `Log.v/d/i/w` while keeping `ComponentRegistrar.<init>()` for ML Kit.

**Media & editor limits:** `Original` encodes at `<= 4096px`, JPEG `q=90`; bounded sizes (`50–2900 KB`) scale to `720–2048px` (`320px` floor, quality passes `82/68/55/42` then `×0.8` shrink at `68/52/38`). Alpha composites onto `#FFFFFF`. Audio accepts `0.15s–120s` (`4.8 KB`–`3.84 MB` PCM, `<= 4 MB` WAV). Brush caps at `200` strokes, `2000` points/stroke, `50` undo steps, `2` custom swatches, `1×–5×` zoom (`50×` effective spacing cap), and `MIN_CANVAS = 0.0002f`.

<details>
<summary><strong>Image Size Slider Tick Math (0–100)</strong></summary>

| Ticks | Step | `max_image_kb` |
| :--- | :--- | :--- |
| `0..=50` | `+4 KB` | `50–250 KB` |
| `51..=80` | `+25 KB` | `275–1000 KB` |
| `81..=99` | `+100 KB` | `1100–2900 KB` |
| `100` | — | `null` (`Original`, `4096px` @ `q=90`) |

</details>

---

## 7. Why Things Are Built This Way

| Choice | Reason |
| :--- | :--- |
| **Hybrid `ML-KEM-768` + `X25519` QR** | Protects against harvest-now-decrypt-later while fitting ~1.75 KB into an ECC `L` QR code. |
| **Bouncy Castle lightweight API** | Sidesteps collision with Android's stripped built-in `"BC"` JCA provider. |
| **Windows resets to `Copy Only` on boot** | A restart shouldn't silently paste `Ctrl+V` into whatever window happens to have focus. |
| **Groq egress only on Windows** | Keeps the phone 100% LAN-only with no API keys stored on mobile. |
| **Compressed JPEG `CaptureQueue` (`max 5`)** | Keeps rapid shutter UX snappy without stacking ~48 MB bitmaps in RAM. |
| **`max_image_kb` piggybacked on responses** | Syncs the Windows slider to Android with zero extra endpoints. |

<details>
<summary><strong>Code & Test Map</strong></summary>

- **Android (`app/src/main/java/com/lanclip/app/`):** `MainActivity.kt`, `LanClipApplication.kt`, `ui/` (`LanClipScreen`, `CropImageScreen`, `LanClipViewModel`), `camera/` (`CameraXImagePayloadProvider`, `CaptureQueue`, `ImagePayloadEncoder`, `CropGeometry`, `BrushStroke`, `SharedImageDecoder`), `audio/` (`AudioPayloadRecorder`), `crypto/` (`HybridKemHandshake`, `FrameCipher`, `KeystoreCipher`, `SessionStore`), `network/` (`LanClipClient`, `Rfc1918Validator`, `WifiNetworkMonitor`), `qr/` (`QrPairingAnalyzer`).
- **Android tests (`.\gradlew.bat :app:testDebugUnitTest` — 61 tests, 9 files):** `CryptoProtocolTest`, `Rfc1918ValidatorTest`, `CaptureQueueTest`, `CropGeometryTest`, `BrushGeometryTest`, `ImageSizingTest`, `CameraZoomTest`, `AudioPayloadTest`, `LanClipStateTest`.
- **Windows (`windows-host/src/`):** `main.rs`, `state.rs`, `network.rs`, `security.rs`, `server.rs`, `crypto.rs`, `audio.rs`, `groq_client.rs`, `clipboard.rs`, `persistence.rs`, `tray.rs`, `qr_window.rs`, `size_slider_window.rs`, `notify.rs`, `error.rs` (37 unit tests across 12 of the 15 modules; run `cargo test` in `windows-host/`).
- **Firewall & E2E checks:** See [VERIFICATION.md](VERIFICATION.md).

</details>
