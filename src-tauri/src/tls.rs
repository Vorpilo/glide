//! Self-signed HTTPS certificate for the local Wi-Fi server.
//!
//! Why: with HTTPS the whole connection is encrypted (TLS) on top of Glide's own
//! end-to-end layer, and the phone page runs in a "secure context".
//! The certificate is created once, stored in the user's app-data folder and reused,
//! so the phone's browser only needs to be told "continue" the first time.

use base64::{engine::general_purpose::STANDARD, Engine};
use chrono::Datelike;
use rcgen::{date_time_ymd, CertificateParams, DistinguishedName, DnType, KeyPair};
use sha2::{Digest, Sha256};
use std::path::Path;

const MAX_AGE_SECS: u64 = 300 * 24 * 3600; // regenerate well before the 1-year expiry

/// Returns (cert_pem, key_pem, sha256_fingerprint).
pub fn load_or_create(dir: &Path, ip: &str) -> Result<(Vec<u8>, Vec<u8>, String), String> {
    std::fs::create_dir_all(dir).map_err(|e| e.to_string())?;
    let cert_p = dir.join("cert.pem");
    let key_p = dir.join("key.pem");
    let ip_p = dir.join("ip.txt");

    let fresh = std::fs::metadata(&cert_p)
        .and_then(|m| m.modified())
        .ok()
        .and_then(|t| t.elapsed().ok())
        .map(|d| d.as_secs() < MAX_AGE_SECS)
        .unwrap_or(false);
    let same_ip = std::fs::read_to_string(&ip_p)
        .map(|s| s.trim() == ip)
        .unwrap_or(false);

    if fresh && same_ip {
        if let (Ok(c), Ok(k)) = (std::fs::read(&cert_p), std::fs::read(&key_p)) {
            if let Ok(fp) = fingerprint(&c) {
                return Ok((c, k, fp));
            }
        }
    }

    let mut sans = vec!["localhost".to_string(), "127.0.0.1".to_string()];
    if ip != "127.0.0.1" {
        sans.push(ip.to_string());
    }
    let mut params = CertificateParams::new(sans).map_err(|e| e.to_string())?;
    let mut dn = DistinguishedName::new();
    dn.push(DnType::CommonName, "Glide Local Transfer");
    dn.push(DnType::OrganizationName, "Glide");
    params.distinguished_name = dn;

    let start = chrono::Utc::now() - chrono::Duration::days(1);
    let now = chrono::Utc::now();
    params.not_before = date_time_ymd(start.year(), start.month() as u8, start.day().min(28) as u8);
    params.not_after = date_time_ymd(now.year() + 1, now.month() as u8, now.day().min(28) as u8);

    let key_pair = KeyPair::generate().map_err(|e| e.to_string())?;
    let cert = params.self_signed(&key_pair).map_err(|e| e.to_string())?;
    let cert_pem = cert.pem().into_bytes();
    let key_pem = key_pair.serialize_pem().into_bytes();

    let _ = std::fs::write(&cert_p, &cert_pem);
    let _ = std::fs::write(&key_p, &key_pem);
    let _ = std::fs::write(&ip_p, ip);

    let fp = fingerprint(&cert_pem)?;
    Ok((cert_pem, key_pem, fp))
}

fn fingerprint(cert_pem: &[u8]) -> Result<String, String> {
    let text = String::from_utf8_lossy(cert_pem);
    let b64: String = text
        .lines()
        .filter(|l| !l.starts_with("-----"))
        .map(|l| l.trim())
        .collect();
    let der = STANDARD.decode(b64).map_err(|e| e.to_string())?;
    let digest = Sha256::digest(&der);
    Ok(digest
        .iter()
        .map(|b| format!("{:02X}", b))
        .collect::<Vec<_>>()
        .join(":"))
}
