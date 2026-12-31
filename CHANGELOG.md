# Changelog

Both apps share one version number and must be updated together when the protocol changes.

## Unreleased

### Fixed

- After an unlock, the phone could give up before Wi-Fi was ready and show **Scan Pairing QR** although it was still paired. It now keeps trying for a few seconds, and then offers **Reconnect** instead.

## 2.1.0

No new pairing is needed. 2.0.0 and 2.1.0 work together, but the new features need both apps updated.

### Your items are kept

- A failed send keeps the photo, crop, brush strokes and voice note, with **Retry** and **Discard**. They stay in memory only and are lost if the app is closed.
- One failed photo no longer deletes the queue. The rest wait for **Retry** or **Discard**.
- Changing the theme, font size or display no longer erases edits.
- Sharing an image while another item is open asks before replacing it.
- You can scan a new QR code without losing the open item. Unsent items go to the new PC only when you tap **Retry**.

### Delivery

- Switching to **Disabled** or **Copy Only**, or unpairing, now also applies to items that are already on their way.
- If you change windows during transcription, the result is copied instead of pasted.
- Windows that run as administrator get a copy and a notice, because Windows blocks the paste.
- The PC waits up to a second for a busy clipboard, and reports image and text separately.
- An old voice note can no longer be sent with a later photo.

### Pairing and setup

- Unpairing on the phone also unpairs the PC, after a confirmation.
- A failed pairing attempt keeps the pairing that already works.
- A wrong phone clock no longer blocks pairing.
- Tray: added **Start with Windows** and **Network**.
- Phone: added **Open Settings** when a permission is denied.
- Updated the encryption, tray, QR and user interface libraries. The protocol is unchanged.

### Fixed

- Clicking the tray icon while the size slider was open closed the host.
- PC errors were shown as "PC unreachable".
- The phone could show the wrong PC mode, and missed a change of the size limit to **Original**.
- Recording could start just after the phone was locked.

## 2.0.0

**Update both apps, then scan the QR code once.** The new protocol (LCLP v2) does not work with 1.x.

### Security

- The PC's answers are encrypted and tied to the request. A faked answer can no longer remove a pairing or claim a photo was delivered.
- Keys change every 256 messages, and old keys are erased.
- Unknown devices are refused before their upload is read. Connections and uploads are limited.
- Copied photos and text stay out of `Win+V` history and cloud clipboard, unless you turn on **Allow Clipboard History**.
- QR codes are read by ZXing, fully offline. ML Kit was removed.
- A new network address for your phone shows a warning you can accept, instead of blocking it.
- New phone setting to block screenshots of the camera and review screens.

### Reliability

- The PC follows network changes, and the phone finds it again after its address changes.
- Pairing survives a lost answer, and an unconfirmed pairing expires after 60 seconds.
- A repeated send is not pasted twice.
- Saving and unpairing can no longer overwrite each other. A failed save shows a warning.
- The PC server restarts after a crash. Only one copy can run.
- Large photos use less memory on the phone.

### Tray menu

- Added **Open Log Folder**, **Copy Diagnostics** and **Trust Phone's New Address**.
