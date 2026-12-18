# Security Policy

Security and privacy are the core foundation of **Glide**.

## Security Architecture

- **End-to-End Encryption (`XSalsa20-Poly1305`):** Every session generates a cryptographically random 256-bit key (`CSPRNG`) embedded strictly inside the QR code's URL fragment (`#k=...`). Browsers never transmit URL fragments over the network, ensuring no intermediary or signaling relay can ever read filenames, file contents, or text clips.
- **Transport Encryption:**
  - **Direct P2P WebRTC Mode:** Native WebRTC **DTLS** + `XSalsa20-Poly1305` E2E encryption, loaded over trusted HTTPS (`https://vorpilo.github.io/glide/`).
  - **Offline Wi-Fi Mode:** Local self-signed **TLS 1.3** (`rustls` + `ring`) + `XSalsa20-Poly1305` E2E encryption.
- **Zero-Trust Pairing:**
  - 6-digit CSPRNG Pairing PIN required on both Wi-Fi and P2P before the PC approval prompt appears.
  - Explicit manual **Approve / Deny & Ban IP** gate on the host PC.
  - **Auto-Lock After 1st Device** prevents forwarded links from being abused.
  - **Auto-Rotating Session Keys:** Disconnecting rotates the 256-bit token, E2E key, and PIN so old QR codes cannot be reused.
- **Filesystem & Link Hardening:**
  - Strict filename sanitization blocks path traversal (`../`), hidden paths, and Windows reserved device names (`CON`, `NUL`, etc.).
  - Temporary `.glide-part` files are stored privately in `%LOCALAPPDATA%\Glide\tmp` and only moved into the user's save folder upon completion.
  - Offline URL threat scanner flags phishing tricks, executable downloads, punycode spoofing, and raw IP links.
- **Signed Auto-Updates:** Updates are verified against an embedded **Ed25519** public key (`tauri-plugin-updater`) before installation.
- **Zero Cloud & Zero Telemetry:** Glide collects no analytics, no crash reports, and stores zero files in the cloud.

## Supported Versions

| Version | Supported |
| ------- | --------- |
| `1.0.x` | Yes |

## Reporting a Vulnerability

If you discover a security vulnerability in Glide, **please do not open a public GitHub issue**.

Instead, report it privately via **GitHub Security Advisories** (`Security` tab → `Report a vulnerability` on `https://github.com/Vorpilo/glide/security/advisories`). Please include steps to reproduce and any relevant logs. We will respond promptly and coordinate a fix before public disclosure.
