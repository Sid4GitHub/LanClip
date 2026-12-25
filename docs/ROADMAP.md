# LanClip Roadmap

What is still open after 2.1.0, and in which order to do it. Finished work is in [CHANGELOG.md](../CHANGELOG.md).

IDs: `GAP` is a limitation, `FEAT` a feature, `QUA` quality and `OPS` operations. They are never reused, so gaps in the numbers are finished items.

## Principles

New work should keep these:

1. **Local first.** The phone talks only to the paired PC. Only the PC may use the internet, and only for transcription the user turned on.
2. **Nothing unexpected.** The latest mode always applies. Copy Only at startup; audio and archiving off by default.
3. **Never lose or repeat work.** Unsent items stay in memory until sent or discarded. A repeated send is not pasted twice.
4. **Say what happened.** Report "sent", "copied" and "failed" as they are, and do not claim what cannot be known.
5. **Stay compatible.** Prefer additions that need no new pairing. If the protocol must break, do it once, in one coordinated release.

---

## 1. Now: confirm 2.1.0

No new features until these pass. More steps are in [VERIFICATION.md](VERIFICATION.md), sections 7 and 8.

- [ ] Paste into a window that runs as administrator: it copies and says so.
- [ ] Reopen the app from Recents after a share: nothing is sent again.
- [ ] Use 2.1.0 with 2.0.0 in both directions, including unpair.
- [ ] Share 50 MP and 108 MP photos on a phone with little memory: no crash.
- [ ] Drop Wi-Fi during a send, then retry; also with queued photos.
- [ ] Change mode, window or pairing during transcription.
- [ ] Put the PC to sleep, change its IP and switch Wi-Fi: the phone reconnects.
- [ ] Confirm that nothing appears in `Win+V` or on a synced device.
- [ ] Capture phone traffic while scanning a QR code: only LAN addresses appear.
- [ ] Send many large unauthenticated uploads: the PC's memory stays bounded.
- [ ] Finish the rest of the section 8 checklist.

**Finished when:** every check passes or has its own entry in this roadmap.

## 2. Next: small additions to the existing flow

| ID | Item | Notes |
| :--- | :--- | :--- |
| GAP-03 | Share several images at once | Accept `ACTION_SEND_MULTIPLE` and reuse the capture queue with its limit of 5. Decide what happens to a sixth image. |
| FEAT-03 | Send text and links to the PC | Accept `text/plain` shares. Needs a new frame type. A 2.0.0 or 2.1.0 PC will refuse it, so the phone must explain that. |
| FEAT-07 | Tray: open the saved-images folder, recent results, pause for a set time | Results must not include content. |
| GAP-07 | Document that a phone hotspot is not supported | Documentation only for now. |
| OPS-1 | Version tags and a signed Windows exe | `package-release.ps1` already accepts `-CertificateThumbprint`; only a certificate is missing. Also keep an offline backup of the Android signing key: without it, installed apps cannot be updated. |

**Watch out:** frame types use one bit each, and `0x40` is the last free one (`0x80` marks answers). Text sharing could take it, but anything after that needs another way to extend the format, so design that first.

## 3. Later: larger features

**Capture and documents**

| ID | Item | Depends on |
| :--- | :--- | :--- |
| FEAT-05 | Multi-page capture, sent in order or as one image or PDF | GAP-03 |
| FEAT-06 | Document mode: edge detection, perspective, contrast | None |

**Voice**

| ID | Item | Depends on |
| :--- | :--- | :--- |
| GAP-05 | Transcription in other languages: a setting with auto-detect, and English as default | None |
| FEAT-04 | Edit the transcript before it is pasted | A way to return text to the phone |
| FEAT-09 | Offline transcription on the PC | Choice of model and download size |

**Reach**

| ID | Item | Depends on |
| :--- | :--- | :--- |
| FEAT-11 | Accessibility: larger touch targets (several are 34–38 dp), TalkBack crop controls, landscape and tablet layouts | Easier after QUA-4 |
| GAP-10 | Move app text to string resources, then translate | None |
| GAP-08, FEAT-08 | Several phones or PCs | Separate keys, sequence numbers and names per device |

**Needs a decision before any work**

| ID | Item | Why |
| :--- | :--- | :--- |
| FEAT-10 | PC to phone clipboard | Reverses the one-way trust model |
| GAP-07 | Phone hotspot support | The phone only sends over a Wi-Fi client network today |

## 4. Ongoing: engineering health

| ID | Item | When |
| :--- | :--- | :--- |
| QUA-4 | Split `LanClipViewModel.kt`, `LanClipScreen.kt` and `CropImageScreen.kt` | When a feature touches that part. Each has more than 2,000 lines; start with connection, capture queue, voice note and shares. |
| QUA-2 | Android UI tests for permissions, crop, retry and activity recreation | Before large screen changes. Only connection status and refresh are covered today. Use an emulator: a test run removes the app and its pairing from a phone. |
| None | Raise `targetSdk` from 35 and replace the fixed portrait orientation | Together with FEAT-11, as newer Android versions ignore the lock in most cases |
| None | Update outdated libraries reported by Android lint | Regularly; review crypto and network libraries one by one |

## Threat model

New work should protect against another device on the same LAN, including one that can intercept traffic; a malicious web page; a lost phone; and other apps reading the clipboard. Malware already running as the same Windows user, or a rooted phone, is out of scope.

## Known limits

Accepted for now, not planned work:

- A mode change in the instant between the last check and the paste cannot be caught.
- Windows does not say whether a program accepted a paste, so LanClip can only report that it was sent.
- Unsent items are lost if Android closes the app, because nothing is written to storage.
- Retrying after a busy clipboard can save the same image to Documents twice.
- Task Manager can block **Start with Windows** while the tray still shows it as on.

## Not planned

- **CI on GitHub:** checks are run locally instead.
- **Tuned Rust release profile:** thin LTO was tried and was not faster.

## Open questions

| Question | Suggestion |
| :--- | :--- |
| Which feature comes first after the checks? | GAP-03, then FEAT-03: both reuse the share flow. |
| How should new frame types be added after `0x40`? | Decide before building FEAT-03. |
| Is a code-signing certificate worth the cost? | Only if other people will install the PC app. |
| Should the PC support more than one phone? | Decide early, as it changes pairing, storage and the tray menu. |
| Stay with Groq, or move to offline transcription? | Compare quality, speed and size on a typical PC first. |

## Keeping this up to date

- When an item ships, add it to the changelog, then remove it here.
- Add new ideas here with one line and a new ID.
