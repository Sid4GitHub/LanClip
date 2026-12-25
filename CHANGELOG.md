# Changelog

Both apps share one version number and must be updated together when the protocol changes.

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
