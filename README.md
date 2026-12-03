# AlterDrop

Zero-config, ultra-fast LAN file and text transfer between **Windows PC** and **Android Mobile** — inspired by [AlterSend](https://github.com/denislupookov/altersend), without join codes, QR scanning, or internet relays.

## Built Apps & GitHub Releases

Download the latest installers anytime from [GitHub Releases](https://github.com/Mahmud-H/alterdrop/releases/latest):

- **Windows Desktop App:** `AlterDrop.exe` (portable standalone `.exe`)
- **Android Mobile App:** `AlterDrop.apk` (signed v1+v2+v3 APK, Android 7.0+)

## Key Features

1. **Automatic Same-Network Discovery:** Just open AlterDrop on both Phone & PC on the same Wi-Fi (or Mobile Hotspot). They find each other automatically in ~1 second. No links, no QR codes, no pairing codes.
2. **Works Even on Windows Public Wi-Fi:** Uses stateful UDP probe/ACK + outbound WebSocket & pull fallback so bidirectional transfers work even when Windows Firewall marks your Wi-Fi as Public.
3. **Instant Text & Clipboard Feed:** Type/paste text or links and hit Enter, or tap **Paste & Send** (1 tap). Incoming text can auto-copy directly to your clipboard.
4. **Full-Speed Streaming File Transfer:** Drag & drop files/folders (or paste screenshots with `Ctrl+V` on PC, or use **Share -> AlterDrop** from any Android app). Streams directly in chunks with SHA-256 verification.
5. **Built-in GitHub Auto-Update:** Both the Windows EXE and Android APK check GitHub automatically and include a **Check for Updates / Update Now** button in Settings (plus instant UI hot-updates without reinstalling!).
6. **Windows System Tray & Hotkey:** Closing the PC window minimizes to the system tray so it stays ready. Press `Ctrl+Shift+A` anytime to show/hide.

## Quick Setup

1. Copy `dist/android/AlterDrop.apk` to your phone and install it (or run `adb install -r dist/android/AlterDrop.apk`).
2. Run `dist/desktop/AlterDrop.exe` on your Windows PC.
3. Make sure both devices are on the same Wi-Fi (or connect your PC to your phone's hotspot).
4. Both screens show a green **Connected** badge automatically — start dropping text, links, photos, and files!

## Rebuild from Source

- **Desktop tests:** `cd desktop && npm test`
- **Desktop EXE:** `cd desktop && npm run build:win`
- **Android APK:** `python android/build_apk.py`
