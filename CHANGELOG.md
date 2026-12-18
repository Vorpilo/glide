# Changelog

All notable changes to **Glide** are documented in this file.

## [1.0.0] - 2026-12-18

### Initial Public Release
- **Direct P2P WebRTC Mode (Default):** Instant, Green-Shield device-to-device transfers over Wi-Fi and 4G/5G via `https://vorpilo.github.io/glide/`.
- **Offline Wi-Fi LAN Mode:** 100% offline local HTTPS transfer server with SHA-256 verification.
- **End-to-End Encryption:** 256-bit `XSalsa20-Poly1305` key embedded strictly in the QR code URL fragment (`#k=...`) with matching 30-digit Safety Code on PC & phone.
- **Zero-Trust Security:** 6-digit Pairing PIN required before PC Approval, Auto-Lock after 1st device, IP ban, auto-rotating keys on disconnect, and an offline URL phishing/malware scanner with one-tap **Open** on safe links.
- **Smart Automation:** Dynamic Windows **`Send to > Glide`** (appears only while a phone is connected), automatic **Smart Auto-Sort Subfolders** (`Photos/`, `Videos/`, `Audio/`, `Documents/`, `Other/`), and subtle **Completion Chime**.
- **Desktop & Mobile UX:** Multi-file queue, Pause/Resume & Cancel controls, Folder Transfer (Auto-ZIP), Custom Save Folder, Custom PC Name, Windows Toast Notifications, persistent history with Open/Folder/Delete actions, and Windows System Tray support.
- **Signed Auto-Updates:** Cryptographically verified Ed25519 one-click updates via GitHub Releases.
