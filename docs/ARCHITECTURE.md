# LanClip Architecture, Threat Model & Wire Protocol Specification

## 1. System Overview & Trust Boundaries

LanClip is a local-first, post-quantum-hardened LAN image bridge that captures photos directly into volatile memory (RAM) on Android (`minSdk = 26`, `targetSdk = 35`) and injects them as `CF_DIB` bitmaps into the Windows 10/11 system clipboard over private Wi-Fi—with zero cloud relays and zero persistent photo files on the phone.

| Subsystem | Module / Layer | Core Responsibilities | Security & Memory Invariants |
| :--- | :--- | :--- | :--- |
| **Android Capture** | `CameraXImagePayloadProvider` | Binds `Preview` (`FILL_CENTER`) + `ImageCapture` (`CAPTURE_MODE_MINIMIZE_LATENCY`); receives `ImageProxy` in RAM, applies upright rotation, downscales longest edge to `<= 2048px`, encodes JPEG (`q=85`) or WebP in `ByteArrayOutputStream`. | Never declares storage or location permissions; closes `ImageProxy` in `finally`; overwrites plaintext image byte buffers with `0x00` immediately after AEAD encryption. |
| **Android QR & PQC Crypto** | `QrPairingAnalyzer`, `HybridKemHandshake`, `FrameCipher`, `SessionStore` | Scans pairing QR via CameraX `ImageAnalysis` + bundled ML Kit; executes NIST FIPS 203 ML-KEM-768 + X25519 + HKDF-SHA256 mutual proof handshake; encrypts `LCLP` frames; stores keys in Jetpack DataStore encrypted by Android Keystore AES-256-GCM. | Uses Bouncy Castle `1.87` lightweight API directly to avoid Android's built-in `"BC"` provider collision; allocates monotonic `SeqNum` in DataStore before transmission to guarantee nonce uniqueness. |
| **Android LAN Transport** | `WifiNetworkMonitor`, `Rfc1918Validator`, `LanClipClient` | Tracks active `TRANSPORT_WIFI` `Network`; binds OkHttp `socketFactory` to `wifiNetwork.socketFactory`; validates target IPv4 is strictly RFC 1918 before socket creation; sends `X-LanClip-Client: android-v1`. | Prevents cellular fallback and stops outbound traffic to public, loopback, link-local, or IPv6 addresses despite `cleartextTrafficPermitted="true"`. |
| **Windows Adapter & Security** | `network.rs`, `security.rs`, `server.rs` | Selects best up RFC 1918 IPv4 adapter via `GetAdaptersAddresses`; binds `axum` strictly to `<lan_ipv4>:<port>`; verifies peer IPv4 subnet mask via `ConnectInfo<SocketAddr>`; resolves peer L2 MAC via `SendARP`; rejects browser headers and enforces per-IP rate limits and body caps. | Never binds `0.0.0.0` or `[::]`; rejects `Origin`, `Referer`, `Sec-Fetch-*` headers with `403`; limits image payloads to `15 MB` and decode allocations to `64 MB`. |
| **Windows Pairing & Persistence** | `crypto.rs`, `persistence.rs` | Manages pairing state machine; decapsulates ML-KEM-768 + X25519; verifies `sid`, monotonic `SeqNum`, and `LCLP` AEAD tags into `Zeroizing<Vec<u8>>`; persists `SessionState` (including `paired_mac`) via Windows DPAPI (`CryptProtectData`). | Zeroizes ephemeral pairing private keys immediately on handshake completion, timeout, or window close; never logs cryptographic secrets or image bytes. |
| **Windows Tray, Notify & Clipboard** | `tray.rs`, `notify.rs`, `qr_window.rs`, `clipboard.rs` | Runs `#![windows_subsystem = "windows"]` Win32 message pump for `tray-icon`, non-focus-stealing Win32 GDI QR popup, and WinRT Toast notifications; decodes JPEG/WebP, composites alpha onto white, constructs `CF_DIB`, and optionally injects `Ctrl+V`. | Always starts in `CopyOnly` mode; guards `CloseClipboard()` via RAII `Drop`; fires forced security warnings on MAC mismatch even if routine notifications are disabled. |

---

## 2. Pairing State Machine & MAC Binding Lifecycle

1. **Unpaired (`PairingState::Unpaired`):**
   - Host startup loads `%LOCALAPPDATA%\LanClip\prefs.json` (`notifications_enabled`, default `true`) and attempts to decrypt `%LOCALAPPDATA%\LanClip\session.bin` via DPAPI `CryptUnprotectData`.
   - If no valid `session.bin` exists, state begins in `Unpaired`. Every request to `/v1/image` or `/v1/ping` returns `401 Unauthorized` (`UNAUTHORIZED`), and `/v1/handshake` returns `403 Forbidden` (`PAIRING_CLOSED`).
2. **Pairing Open (`PairingState::PairingOpen`):**
   - Triggered exclusively when the user selects **Show Pairing QR** in the Windows system tray menu while unpaired (to prevent hijacking an already paired session, the user must click **Unpair Device** first before re-pairing).
   - Host generates a fresh 16-byte `sid`, an ephemeral X25519 keypair `(sk_x25519_s, pk_x25519_s)`, and an ephemeral FIPS 203 ML-KEM-768 keypair `(dk_kem_s, ek_kem_s)` with `expires_at = now + 120s`.
   - Host builds compact JSON (~1.75 KB) encoded as QR ECC Level `L` with a 4-module quiet zone at `>= 4 px/module` inside a `WS_EX_NOACTIVATE` Win32 GDI popup window showing host IP, port, and remaining TTL seconds.
   - If the 120-second TTL expires or the user closes the QR window, ephemeral private keys are zeroized and state returns to `Unpaired`.
3. **Handshake, MAC Mapping & Transition to Paired (`PairingState::Paired`):**
   - `POST /v1/handshake` succeeds only while `PairingOpen` is active and `now <= expires_at`.
   - Upon verifying `client_proof`, Windows resolves the client's 6-byte hardware MAC address (`paired_mac`) from `peer_ip` via Win32 `SendARP(peer_ip, host_ip)`.
   - State transitions atomically to `Paired(SessionState { sid, k_c2s, k_s2c, last_seq_num: 0, client_name, port, paired_mac })`, posts `WM_APP_CLOSE_QR` to close the QR popup, wipes ephemeral pairing private keys via `Zeroize`, atomically persists DPAPI-sealed `session.bin`, and sends a Windows Toast notification (`"Paired with <client_name>"`).
   - Any subsequent `POST /v1/handshake` while `Paired` immediately fails with `403 Forbidden` (`ALREADY_PAIRED`).
4. **MAC Address Enforcement & Forced Warning Notifications:**
   - While `Paired`, every incoming request resolves `incoming_mac` for the peer IPv4 address via `SendARP`.
   - If `incoming_mac` does not match `paired_mac` (or ARP resolution fails for an unknown peer), the host immediately pushes a high-priority **Windows Security Warning** toast notification—**bypassing the user's "Disable Notifications" setting**—and rejects the request with `403 Forbidden` (`MAC_MISMATCH`).
   - When `incoming_mac` matches `paired_mac` (or during pairing), communication events (`Handshake`, `Ping`, `Image Copied`, `Image Pasted`, `Disabled Rejected`) push a Windows Toast notification whenever `notifications_enabled` is enabled.
5. **Unpair Device (`Paired -> Unpaired`):**
   - Selecting **Unpair Device** in the tray menu zeroizes `SessionState` in memory, deletes `%LOCALAPPDATA%\LanClip\session.bin`, and shows a notification confirming unpairing. Subsequent phone requests receive `401 Unauthorized`, signaling the Android UI to display `Session Expired — Scan QR to Re-pair`.

---

## 3. Hybrid Post-Quantum Key Schedule (FIPS 203 ML-KEM-768 + X25519)

### 3.1 Pairing QR Payload Format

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

### 3.2 Canonical Byte Sizes & Key Derivation Steps

1. **Exact Primitive Wire Lengths:**
   - `sid`: `16` bytes
   - `pk_x25519_s`, `pk_x25519_c`, `ss_x25519`: `32` bytes each (RFC 7748)
   - `ek_kem_s`: `1184` bytes (NIST FIPS 203 ML-KEM-768)
   - `ct_kem`: `1088` bytes (NIST FIPS 203 ML-KEM-768)
   - `ss_kem`: `32` bytes (NIST FIPS 203 ML-KEM-768)
2. **Encapsulation & Shared Secrets (Android):**
   - Compute `ss_x25519 = X25519(sk_x25519_c, pk_x25519_s)`.
   - Compute `(ct_kem, ss_kem) = MLKEM768.Encaps(ek_kem_s)`.
3. **Canonical Transcript Hash (Both Peers):**
   - `transcript_hash = SHA256(u8(v) || sid(16B) || utf8(ip) || u16_be(port) || pk_x25519_s(32B) || ek_kem_s(1184B) || pk_x25519_c(32B) || ct_kem(1088B))`
4. **HKDF-SHA256 (RFC 5869, Both Peers):**
   - `salt = sid(16B) || transcript_hash(32B)` (`48` bytes)
   - `ikm = ss_kem(32B) || ss_x25519(32B)` (`64` bytes)
   - `PRK = HKDF-Extract(salt, ikm)`
   - `k_c2s = HKDF-Expand(PRK, info = b"lanclip-v1-c2s", len = 32)`
   - `k_s2c = HKDF-Expand(PRK, info = b"lanclip-v1-s2c", len = 32)`
5. **Mutual Key Confirmation:**
   - Android generates random 12-byte `client_nonce` and computes `client_proof = AES-256-GCM(key = k_c2s, nonce = client_nonce, plaintext = b"HANDSHAKE_OK", aad = transcript_hash)` (`12B ciphertext + 16B tag = 28 bytes`).
   - Android submits `POST /v1/handshake` JSON `{ "sid", "pk_x25519_c", "ct_kem", "client_name", "client_nonce", "client_proof" }` (all binary values `base64url` without padding).
   - Windows decapsulates `ss_kem = MLKEM768.Decaps(dk_kem_s, ct_kem)`, computes `ss_x25519`, derives `k_c2s` and `k_s2c`, verifies `client_proof`, generates random 12-byte `server_nonce`, and returns `200 OK` `{ "server_nonce", "server_proof" }` where `server_proof = AES-256-GCM(key = k_s2c, nonce = server_nonce, plaintext = b"HANDSHAKE_ACK", aad = transcript_hash)` (`13B ciphertext + 16B tag = 29 bytes`).
   - Android verifies `server_proof` before persisting session secrets into Keystore-encrypted DataStore.

---

## 4. Wire Protocol & 46-Byte Binary Frame (`LCLP`)

### 4.1 Frame Layout (`/v1/image` & `/v1/ping`)

| Byte Offset | Length (Bytes) | Field | Format & Validation Rule |
| :--- | :--- | :--- | :--- |
| `0..4` | `4` | `Magic` | Fixed ASCII `0x4C 0x43 0x4C 0x50` (`"LCLP"`). |
| `4..5` | `1` | `Version` | Protocol version `0x01`. |
| `5..6` | `1` | `Flags` | `0x01 = JPEG`, `0x02 = WEBP`, `0x04 = PING`. |
| `6..22` | `16` | `SessionID` | 16-byte `sid` matched with constant-time equality (`ct_eq`). |
| `22..30` | `8` | `SeqNum` | Big-endian unsigned `u64`, strictly increasing (`>= 1`). |
| `30..42` | `12` | `Nonce` | `4B CSPRNG prefix || 8B big-endian SeqNum`. |
| `42..46` | `4` | `CiphertextLen` | Big-endian `u32` byte length of `Ciphertext + Tag` (`>= 16`; exactly `16` for `PING`). |
| `46..46+N` | `N` | `Ciphertext + Tag` | `AES-256-GCM(key = k_c2s, nonce = Nonce, plaintext = image_bytes_or_empty, aad = header[0..46])`. |

### 4.2 Endpoints & Body Limits

| Route | Max Body (`DefaultBodyLimit`) | Payload Format | Purpose |
| :--- | :--- | :--- | :--- |
| `POST /v1/handshake` | `4 KB` | JSON | Mutual PQC key confirmation and pairing lock. |
| `POST /v1/image` | `15 MB` | Binary `LCLP` frame (`Flags = 0x01 \| 0x02`) | Encrypted photo delivery to Windows `CF_DIB` clipboard. |
| `POST /v1/ping` | `64 B` | Binary `LCLP` frame (`Flags = 0x04`, `CiphertextLen = 16`) | Authenticated reachability & mode heartbeat (`500ms` timeout). |

### 4.3 Fail-Fast Server Validation Order

1. For `POST /v1/image`, check `OperatingMode` immediately: if `Mode::Disabled`, push notification (if enabled) and return `403 Forbidden` (`DISABLED`) before parsing or allocating image buffers.
2. Verify `body.len() >= 46`, `Magic == b"LCLP"`, `Version == 0x01`, route-appropriate `Flags`, `CiphertextLen >= 16`, and exact total length `body.len() == 46 + CiphertextLen as usize` (and `CiphertextLen == 16` for `/v1/ping`).
3. Verify an active `Paired` session exists (`401 UNAUTHORIZED` otherwise) and compare `SessionID` via `subtle::ConstantTimeEq` (`401 UNAUTHORIZED` on mismatch).
4. Verify peer L2 MAC address against `paired_mac` (`403 MAC_MISMATCH` + forced security warning toast on mismatch).
5. Verify `incoming.SeqNum > state.last_seq_num` (`409 Conflict`, `REPLAY_REJECTED`) **before** invoking AEAD decryption.
6. Authenticate the exact 46-byte header (`aad = &body[0..46]`) and decrypt into a `Zeroizing<Vec<u8>>` buffer (`400 Bad Request` on GCM tag failure).
7. Advance `last_seq_num` (and atomically update DPAPI `session.bin` on `/v1/image`).

---

## 5. Threat Model, Network Hardening & Windows OS Security Notes

### 5.1 Security Controls

1. **Single-Interface RFC 1918 Binding:** Windows enumerates adapters via `GetAdaptersAddresses(GAA_FLAG_INCLUDE_GATEWAYS)`, selects `IfOperStatusUp` RFC 1918 IPv4 interfaces, excludes loopback (`127.0.0.1`), APIPA (`169.254.0.0/16`), and virtual/VPN adapters (`vEthernet`, WSL, Hyper-V, Docker, Tailscale, WireGuard, TAP-Windows), and breaks ties by valid IPv4 default gateway (`FirstGatewayAddress != null`) then lowest `Ipv4Metric`. `TcpListener` binds strictly to `<lan_ipv4>:<port>`—never `0.0.0.0` or `[::]`.
2. **Same-Subnet Peer Verification:** Every HTTP request extracts `ConnectInfo<SocketAddr>` and verifies `(peer_ipv4 & netmask) == (host_ipv4 & netmask)` using the selected adapter's exact `OnLinkPrefixLength` mask, rejecting routed/off-subnet peers with `403 Forbidden`.
3. **Anti-CSRF & Anti-DNS-Rebinding Middleware:** A Tower middleware layer rejects (`403 Forbidden`) any request carrying browser-originated headers (`Origin`, `Referer`, `Sec-Fetch-Site`, `Sec-Fetch-Mode`, `Sec-Fetch-Dest`) and mandates `X-LanClip-Client: android-v1`, preventing malicious webpages in a local PC browser from probing or interacting with the service.
4. **Pre-Auth Rate Limiting:** An in-memory per-IP sliding window caps failed handshake/authentication attempts at `5` failures per `60` seconds, returning `429 Too Many Requests` (`RATE_LIMITED`) thereafter.
5. **Decompression Bomb Protection:** Decryption feeds `image::ImageReader` configured with `image::Limits` (`max_image_width = 4096`, `max_image_height = 4096`, `max_alloc = 64 MiB`).
6. **Android Cleartext & Cellular Leak Prevention:** Android `network_security_config.xml` allows HTTP only because Android XML lacks CIDR matching for dynamic RFC 1918 LAN IPs. Every outbound call passes `Rfc1918Validator` in Kotlin and routes through `wifiNetwork.socketFactory` (`TRANSPORT_WIFI`), guaranteeing cellular data is never used.

### 5.2 Windows Clipboard Privacy & UIPI Constraints

1. **Clipboard History & Cloud Sync Exposure:** Any image written as `CF_DIB` to the Windows system clipboard may be recorded by Windows Clipboard History (`Win+V`), synchronized across devices via Microsoft Cloud Clipboard Sync, or read by third-party clipboard utilities. Users capturing sensitive documents should disable Windows Cloud Clipboard Sync and Clipboard History in Windows Settings.
2. **UIPI & Foreground Focus Risk:** Windows User Interface Privilege Isolation (UIPI) blocks a standard-user tray process from injecting `SendInput` (`Ctrl+V`) keystrokes into elevated (Administrator) foreground windows. In `Copy & Auto-Paste` mode, simulated `Ctrl+V` keystrokes target whichever window holds foreground focus at arrival time; therefore, LanClip forces `Copy Only` on every application launch.

---

## 6. HTTP Status & Error Code Matrix

| HTTP Status | JSON `error` Code | Trigger Conditions |
| :--- | :--- | :--- |
| `200 OK` | — | Handshake verified (`server_nonce`, `server_proof`); Ping verified (`status = "ok"`, `mode`); Image injected (`status = "copied" \| "pasted"`). |
| `400 Bad Request` | `BAD_REQUEST`, `INVALID_IMAGE`, `INVALID_AUDIO` | Malformed JSON/base64, `LCLP` header/length/envelope mismatch, GCM authentication failure, corrupt/oversized image decode, or non-16kHz-mono-PCM/disguised audio payload. |
| `401 Unauthorized` | `UNAUTHORIZED` | No paired session exists or `sid` fails constant-time comparison (triggers `"Session Expired"` on Android). |
| `403 Forbidden` | `DISABLED`, `AUDIO_DISABLED`, `ALREADY_PAIRED`, `PAIRING_CLOSED`, `FORBIDDEN_ORIGIN`, `SUBNET_MISMATCH`, `MAC_MISMATCH` | `Mode::Disabled` on `/v1/image`; post-auth `FLAG_AUDIO_WAV` when PC Audio is off; `/v1/handshake` when already paired or QR closed/expired; browser header present or missing `X-LanClip-Client`; non-subnet peer IP; peer MAC mismatch against `paired_mac`. |
| `409 Conflict` | `REPLAY_REJECTED` | `incoming.SeqNum <= last_seq_num`. |
| `413 Payload Too Large` | `PAYLOAD_TOO_LARGE` | Request body exceeds `4 KB` (`/v1/handshake`), `15 MB` (`/v1/image`), or `64 B` (`/v1/ping`). |
| `429 Too Many Requests` | `RATE_LIMITED` | More than `5` failed handshake/auth attempts from the peer IP within `60` seconds. |
| `502 Bad Gateway` | `TRANSCRIPTION_FAILED` | Outbound Groq Whisper call rejected, timed out, returned invalid/oversized body, or hit the host egress cap (`10/min`). |
| `503 Service Unavailable` | `GROQ_KEY_MISSING` | `GROQ_API_KEY_LANCLIP` is unset or invalid when audio-only transcription is requested. |

---

## 7. Camera/Audio Modes, Post-Quantum Audio & Hardened Groq Boundary

- **Identical Post-Quantum LAN Encryption:** `FLAG_AUDIO_WAV (0x08)` and `FLAG_BUNDLE_MEDIA (0x10)` travel over `/v1/image` using the exact same `ML-KEM-768 + X25519 + HKDF-SHA256` session keys (`k_c2s`, `k_s2c`) and `AES-256-GCM` 46-byte-AAD `LCLP v1` frames as images. Single-bit flags prevent flag-flipping/downgrade attacks.
- **Strict Binary Bundle Envelope (`FLAG_BUNDLE_MEDIA`):** `[1B version=0x01][1B img_flag][4B img_len BE][image_bytes][4B wav_len BE][wav_bytes]` with checked arithmetic, `image_len <= 10 MiB`, `wav_len <= 4 MB`, and zero trailing bytes.
- **Android Chunked RAM Audio:** `AudioPayloadRecorder` captures 16 kHz mono 16-bit PCM (`<= 120s`) into fixed `16 KiB` chunks (no `ByteArrayOutputStream` resize leftovers), writes zero disk files, stops immediately on lock/background/cancel, and zeroes all buffers on exit.
- **Windows Compile-Time Audio Policy Gate:** `AudioPolicyGate::evaluate(...)` returns an unforgeable `TranscriptionPermit` only after authentication, DPAPI `last_seq_num` persistence, and explicit verification of `mode != Disabled`, `audio_enabled == true`, and `(!has_image || audio_write_enabled)`. Otherwise bundled `wav_bytes` are immediately zeroized with zero API key read and zero outbound call.
- **Hardened Outbound TLS Boundary (`groq_client.rs`):** Android remains strictly LAN-only. Only when authorized does Windows send a **canonicalized 44-byte RIFF/WAVE 16 kHz mono PCM clip** (metadata stripped, odd-chunk safe, image-magic rejected, two-factor RMS+peak silence trimmed) to hardcoded `https://api.groq.com/openai/v1/audio/transcriptions` (`model=whisper-large-v3`, `response_format=json`, `temperature=0`) using `reqwest 0.12` (`rustls-tls-webpki-roots`, TLS 1.2/1.3, no compression codecs, `.no_proxy()`, `redirect::Policy::none()`, `PublicOnlyGroqResolver` blocking all non-public IPv4/IPv6 ranges, `Semaphore(1)`, `10/min` cap, `18s` per-attempt timeout with max 1 transient retry within `12s`, `256 KiB` streaming response cap).
- **Clipboard & Delivery Safety:** Transcripts are stripped of `\0`, unsafe controls, zero-width chars, and Unicode BiDi overrides (`<= 16,384` chars). In **Copy Only**, image+text writes `CF_DIB` and `CF_UNICODETEXT` atomically; in **Copy & Auto-Paste**, image pastes first (`100ms` settle), waits `350ms`, then text pastes (`100ms` settle) with UIPI fallback. Transcripts, audio bytes, and API keys are never logged or returned over LAN.
