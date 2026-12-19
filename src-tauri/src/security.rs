use rand::{rngs::SysRng, TryRng};
use std::collections::HashMap;
use std::net::IpAddr;
use std::path::{Path, PathBuf};
use std::time::{Duration, Instant};
use subtle::ConstantTimeEq;

/// Generate a cryptographically secure 256-bit (64 hex chars) ephemeral session token.
pub fn generate_session_token() -> String {
    let mut bytes = [0u8; 32];
    SysRng
        .try_fill_bytes(&mut bytes)
        .expect("OS random source unavailable");
    hex::encode(bytes)
}

/// Generate a 6-digit numeric pairing code using CSPRNG.
pub fn generate_pin() -> String {
    let mut bytes = [0u8; 4];
    SysRng
        .try_fill_bytes(&mut bytes)
        .expect("OS random source unavailable");
    let num = u32::from_le_bytes(bytes) % 900_000 + 100_000;
    format!("{:06}", num)
}

/// Constant-time string comparison to prevent timing side-channel attacks.
pub fn constant_time_eq(a: &str, b: &str) -> bool {
    let a_bytes = a.as_bytes();
    let b_bytes = b.as_bytes();
    if a_bytes.len() != b_bytes.len() {
        return false;
    }
    bool::from(a_bytes.ct_eq(b_bytes))
}

/// Allow only private LAN / loopback IP addresses (defense-in-depth against WAN exposure).
pub fn is_private_lan_ip(ip: IpAddr) -> bool {
    match ip {
        IpAddr::V4(v4) => v4.is_private() || v4.is_loopback() || v4.is_link_local(),
        IpAddr::V6(v6) => {
            v6.is_loopback()
                || (v6.segments()[0] & 0xfe00) == 0xfc00 // Unique local (fc00::/7)
                || (v6.segments()[0] & 0xffc0) == 0xfe80 // Link-local (fe80::/10)
        }
    }
}

/// Windows reserved device filenames that must never be written directly.
const WINDOWS_RESERVED: &[&str] = &[
    "CON", "PRN", "AUX", "NUL", "COM1", "COM2", "COM3", "COM4", "COM5", "COM6", "COM7", "COM8",
    "COM9", "LPT1", "LPT2", "LPT3", "LPT4", "LPT5", "LPT6", "LPT7", "LPT8", "LPT9",
];

/// Strictly sanitize any incoming filename to prevent path traversal, hidden files,
/// Windows reserved device names, and illegal filesystem characters.
pub fn sanitize_filename(raw: &str) -> String {
    // Strip any directory components (both Unix and Windows separators)
    let base = raw.rsplit(['/', '\\']).next().unwrap_or("glide_file");

    // Remove control characters and Windows-forbidden characters
    let cleaned: String = base
        .chars()
        .filter(|&c| !c.is_control() && !matches!(c, '<' | '>' | ':' | '"' | '/' | '\\' | '|' | '?' | '*'))
        .collect();

    // Trim leading/trailing dots and spaces (prevents hidden files, `..`, and trailing-dot bypasses)
    let trimmed = cleaned.trim_matches(|c: char| c == '.' || c.is_whitespace());

    if trimmed.is_empty() {
        return "glide_file.bin".to_string();
    }

    // Truncate excessively long filenames while preserving extension
    let safe = if trimmed.len() > 180 {
        let mut s = trimmed.chars().take(180).collect::<String>();
        s = s.trim_end_matches(|c: char| c == '.' || c.is_whitespace()).to_string();
        if s.is_empty() {
            "glide_file.bin".to_string()
        } else {
            s
        }
    } else {
        trimmed.to_string()
    };

    // Guard against Windows reserved device names (e.g. CON.txt, NUL)
    let stem = safe.split('.').next().unwrap_or("").to_uppercase();
    if WINDOWS_RESERVED.contains(&stem.as_str()) {
        return format!("file_{}", safe);
    }

    safe
}

/// Compute a non-colliding file path strictly inside `base_dir` (never overwrites existing files).
pub fn unique_destination_path(base_dir: &Path, safe_name: &str) -> PathBuf {
    let candidate = base_dir.join(safe_name);
    if !candidate.exists() {
        return candidate;
    }

    let path = Path::new(safe_name);
    let stem = path
        .file_stem()
        .and_then(|s| s.to_str())
        .unwrap_or("glide_file");
    let ext = path.extension().and_then(|e| e.to_str());

    for i in 1..=9999 {
        let next_name = match ext {
            Some(e) if !e.is_empty() => format!("{} ({}).{}", stem, i, e),
            _ => format!("{} ({})", stem, i),
        };
        let next_path = base_dir.join(next_name);
        if !next_path.exists() {
            return next_path;
        }
    }

    base_dir.join(format!("{}_{}", uuid::Uuid::new_v4(), safe_name))
}

/// Simple per-IP brute-force rate limiter for failed token/PIN attempts.
pub struct RateLimiter {
    attempts: HashMap<IpAddr, Vec<Instant>>,
    banned_until: HashMap<IpAddr, Instant>,
}

impl RateLimiter {
    pub fn new() -> Self {
        Self {
            attempts: HashMap::new(),
            banned_until: HashMap::new(),
        }
    }

    pub fn is_blocked(&mut self, ip: IpAddr) -> bool {
        if let Some(&until) = self.banned_until.get(&ip) {
            if Instant::now() < until {
                return true;
            }
            self.banned_until.remove(&ip);
        }
        false
    }

    pub fn record_failure(&mut self, ip: IpAddr) {
        let now = Instant::now();
        let window = Duration::from_secs(60);
        let entry = self.attempts.entry(ip).or_default();
        entry.retain(|t| now.duration_since(*t) < window);
        entry.push(now);

        if entry.len() >= 10 {
            self.banned_until.insert(ip, now + Duration::from_secs(300));
            entry.clear();
        }
    }

    pub fn clear_ip(&mut self, ip: IpAddr) {
        self.attempts.remove(&ip);
        self.banned_until.remove(&ip);
    }
}

/// Offline heuristic URL threat analyzer (phishing, malware, homograph, shorteners).
/// Returns `(risk_level, reason)` where `risk_level` is `"none"`, `"safe"`, `"suspicious"`, or `"danger"`.
pub fn analyze_text_links(text: &str) -> (String, Option<String>) {
    let urls: Vec<&str> = text
        .split_whitespace()
        .filter(|w| {
            let l = w.to_lowercase();
            l.starts_with("http://") || l.starts_with("https://") || l.starts_with("www.")
        })
        .collect();

    if urls.is_empty() {
        return ("none".to_string(), None);
    }

    let danger_exts = [".exe", ".scr", ".bat", ".cmd", ".ps1", ".vbs", ".msi", ".apk", ".jar", ".dll"];
    let shorteners = ["bit.ly", "tinyurl.com", "t.co", "cutt.ly", "rb.gy", "is.gd", "ow.ly", "shorturl.at"];
    let risky_tlds = [".tk", ".ml", ".ga", ".cf", ".gq", ".zip", ".mov", ".click", ".top", ".loan", ".work"];
    let phish_words = ["login-", "verify-", "secure-", "update-account", "bank-verify", "free-gift", "claim-prize", "wallet-connect"];

    let mut worst_level = "safe";
    let mut reason: Option<String> = None;

    for raw in urls {
        let lower = raw
            .trim_end_matches(['.', ',', ')', ']', ';', '!', '?'])
            .to_lowercase();
        let after_scheme = lower
            .strip_prefix("https://")
            .or_else(|| lower.strip_prefix("http://"))
            .unwrap_or(&lower);
        let host_port = after_scheme.split(['/', '?', '#']).next().unwrap_or("");
        let path_part = after_scheme.split_once('/').map(|(_, p)| p).unwrap_or("");
        let path_no_query = path_part.split(['?', '#']).next().unwrap_or("");

        // 1. Credential-phishing `@` trick (e.g. https://google.com@evil.com)
        if host_port.contains('@') {
            return ("danger".to_string(), Some("Phishing trick detected (@ redirect in URL)".to_string()));
        }

        // 2. Direct executable / malware file link
        if danger_exts.iter().any(|ext| path_no_query.ends_with(ext)) {
            return ("danger".to_string(), Some("Direct executable/installer download link — high malware risk".to_string()));
        }

        let host = host_port.split(':').next().unwrap_or("");

        // 3. Punycode / IDN homograph spoofing
        if host.contains("xn--") {
            return ("danger".to_string(), Some("Lookalike punycode domain (possible spoofing)".to_string()));
        }

        // 4. Raw public IP address URL (allow private LAN/loopback IPs including 172.16.0.0/12)
        if let Ok(ip) = host.parse::<IpAddr>() {
            if !is_private_lan_ip(ip) {
                return ("danger".to_string(), Some("Raw public IP link (common in malware/phishing)".to_string()));
            }
        }

        // 5. Suspicious phishing patterns
        if phish_words.iter().any(|w| lower.contains(w)) {
            worst_level = "suspicious";
            reason = Some("Suspicious phishing keywords in URL".to_string());
        } else if shorteners.iter().any(|s| host == *s || host.ends_with(&format!(".{}", s))) {
            if worst_level == "safe" {
                worst_level = "suspicious";
                reason = Some("Shortened URL — hidden destination".to_string());
            }
        } else if risky_tlds.iter().any(|t| host.ends_with(t)) {
            if worst_level == "safe" {
                worst_level = "suspicious";
                reason = Some("High-risk spam/phishing domain extension".to_string());
            }
        } else if lower.starts_with("http://") && worst_level == "safe" {
            worst_level = "suspicious";
            reason = Some("Unencrypted HTTP link (not HTTPS)".to_string());
        }
    }

    (worst_level.to_string(), reason)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn os_random_values_preserve_pairing_formats() {
        let token = generate_session_token();
        assert_eq!(token.len(), 64);
        assert!(token.bytes().all(|b| b.is_ascii_hexdigit()));
        let pin = generate_pin();
        assert_eq!(pin.len(), 6);
        assert!(pin.bytes().all(|b| b.is_ascii_digit()));
    }

    #[test]
    fn sanitize_filename_strips_traversal_and_invalid_chars() {
        assert_eq!(sanitize_filename("../../etc/passwd"), "passwd");
        assert_eq!(sanitize_filename(r"C:\Users\victim\..\evil.txt"), "evil.txt");
        assert_eq!(sanitize_filename("photo:2026*?.jpg"), "photo2026.jpg");
        assert_eq!(sanitize_filename("...hidden..."), "hidden");
        assert_eq!(sanitize_filename("..."), "glide_file.bin");
        assert_eq!(sanitize_filename("   "), "glide_file.bin");
    }

    #[test]
    fn sanitize_filename_guards_windows_reserved_names() {
        assert_eq!(sanitize_filename("CON"), "file_CON");
        assert_eq!(sanitize_filename("con.txt"), "file_con.txt");
        assert_eq!(sanitize_filename("NUL.pdf"), "file_NUL.pdf");
        assert_eq!(sanitize_filename("COM1"), "file_COM1");
        assert_eq!(sanitize_filename("LPT9.doc"), "file_LPT9.doc");
    }

    #[test]
    fn analyze_text_links_catches_fragment_bypass_and_handles_private_ips() {
        // Fragment `#` after executable extension must still be flagged as danger
        let (risk, _) = analyze_text_links("Download https://example.com/setup.exe#readme");
        assert_eq!(risk, "danger");

        let (risk, _) = analyze_text_links("Check https://example.com/run.ps1?v=1#top");
        assert_eq!(risk, "danger");

        // RFC1918 172.16.0.0/12 private LAN IPs should not be flagged as public IP danger
        let (risk, _) = analyze_text_links("Local server https://172.16.0.10:8443/app");
        assert_eq!(risk, "safe");

        let (risk, _) = analyze_text_links("Local server https://172.31.255.1/app");
        assert_eq!(risk, "safe");

        // 172.32.0.1 is outside 172.16.0.0/12 and must be flagged as public IP danger
        let (risk, _) = analyze_text_links("Public IP https://172.32.0.1/app");
        assert_eq!(risk, "danger");

        // Standard public IP danger
        let (risk, _) = analyze_text_links("Public IP https://8.8.8.8/file");
        assert_eq!(risk, "danger");

        // Plain text without URLs
        let (risk, reason) = analyze_text_links("Just a normal note without links");
        assert_eq!(risk, "none");
        assert!(reason.is_none());

        // Safe HTTPS link
        let (risk, reason) = analyze_text_links("Visit https://example.com/docs");
        assert_eq!(risk, "safe");
        assert!(reason.is_none());

        // Phishing `@` redirect and punycode
        assert_eq!(analyze_text_links("https://google.com@evil.com/login").0, "danger");
        assert_eq!(analyze_text_links("https://xn--pple-43d.com/").0, "danger");
    }
}
