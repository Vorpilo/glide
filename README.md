<div align="center">

# Glide

**Ultra-Lightweight, End-to-End Encrypted File & Text Transfer for Windows 10/11 & Mobile**

[![Build Glide (Windows)](https://github.com/Vorpilo/glide/actions/workflows/build.yml/badge.svg)](https://github.com/Vorpilo/glide/actions/workflows/build.yml)
[![Latest Release](https://img.shields.io/github/v/release/Vorpilo/glide?color=8b5cf6)](https://github.com/Vorpilo/glide/releases/latest)
[![License: MIT](https://img.shields.io/badge/License-MIT-6366f1.svg)](LICENSE)
[![Platform](https://img.shields.io/badge/Platform-Windows%2010%20%2F%2011-a855f7.svg)](https://github.com/Vorpilo/glide/releases/latest)

[Download Latest Release](https://github.com/Vorpilo/glide/releases/latest) • [Security Policy](SECURITY.md) • [Changelog](CHANGELOG.md) • [Contributing](CONTRIBUTING.md)

</div>

---

## Why Glide?

- **Tiny & Fast (~5.3 MB):** Built with **Rust + Tauri v2** — zero Electron bloat, ~4 MB Rust backend RAM, native Windows WebView2 UI.
- **Direct P2P WebRTC (Wi-Fi & 4G/5G):** Scan the QR code from any Android or iPhone browser (no mobile app install required) via `https://vorpilo.github.io/glide/` with a **Green SSL Shield** and direct device-to-device speed.
- **100% Offline Wi-Fi Mode:** Works even with zero internet connection over your local Wi-Fi or hotspot.
- **Encrypted transfers:** The QR link carries the session key in its URL fragment. The paired phone can retain the key in browser session storage. The desktop app is the receiving endpoint and decrypts incoming files and messages. Compare the 30-digit safety codes on both devices before sharing anything sensitive. Disconnect if they differ.
- **Zero-Trust Security:** 6-digit Pairing PIN required before PC Approval, Auto-Lock after 1st device, IP ban, auto-rotating keys on disconnect, and an offline URL phishing/malware scanner.
- **Built for Everyday Use:** Multi-file queue, Pause/Resume & Cancel, Auto-ZIP folder transfers, Custom Save Folder, Windows Right-Click `"Send with Glide"`, Windows Toast Notifications, System Tray minimize, and cryptographically signed one-click **Auto-Updates**.

---

## Quick Start

1. Download the latest installer (`.msi` or `.exe`) from **[GitHub Releases](https://github.com/Vorpilo/glide/releases/latest)**.
2. Open **Glide** on Windows 10 or 11.
3. Scan the QR code with your phone camera, enter the **6-digit PIN**, and click **Approve** on your PC.
4. Drag & drop files or folders—or send photos, songs, PDFs, and links straight from your phone!

---

## Build From Source

```powershell
git clone https://github.com/Vorpilo/glide.git
cd glide
npm install
npm run tauri dev     # Development
npm run tauri build   # Release build
```

---

## License

Released under the [MIT License](LICENSE) — Built by **Vorpilo**.
