//! End-to-end encryption layer (NaCl `secretbox`: XSalsa20 + Poly1305, 256-bit key).
//!
//! The 256-bit key is generated on the PC and travels to the phone ONLY inside the
//! QR code's URL fragment (`#k=...`). Browsers never send the fragment over the
//! network, so nobody on the Wi-Fi can learn the key by sniffing traffic.
//!
//! Wire format (compatible with tweetnacl on the phone):
//!     nonce (24 bytes, random) || tag (16 bytes) || ciphertext

use crypto_secretbox::{
    aead::{generic_array::GenericArray, AeadInPlace, KeyInit},
    XSalsa20Poly1305,
};
use rand::{rngs::SysRng, TryRng};
use sha2::{Digest, Sha512};

pub const NONCE_LEN: usize = 24;
pub const TAG_LEN: usize = 16;

pub fn generate_key() -> [u8; 32] {
    let mut k = [0u8; 32];
    SysRng
        .try_fill_bytes(&mut k)
        .expect("OS random source unavailable");
    k
}

pub fn seal(key: &[u8; 32], plaintext: &[u8]) -> Vec<u8> {
    let mut nonce = [0u8; NONCE_LEN];
    SysRng
        .try_fill_bytes(&mut nonce)
        .expect("OS random source unavailable");
    let cipher = XSalsa20Poly1305::new(GenericArray::from_slice(key));
    let mut buf = plaintext.to_vec();
    let tag = cipher
        .encrypt_in_place_detached(GenericArray::from_slice(&nonce), b"", &mut buf)
        .expect("encryption failed");
    let mut out = Vec::with_capacity(NONCE_LEN + TAG_LEN + buf.len());
    out.extend_from_slice(&nonce);
    out.extend_from_slice(&tag);
    out.extend_from_slice(&buf);
    out
}

pub fn open(key: &[u8; 32], data: &[u8]) -> Option<Vec<u8>> {
    if data.len() < NONCE_LEN + TAG_LEN {
        return None;
    }
    let (nonce, rest) = data.split_at(NONCE_LEN);
    let (tag, ct) = rest.split_at(TAG_LEN);
    let cipher = XSalsa20Poly1305::new(GenericArray::from_slice(key));
    let mut buf = ct.to_vec();
    cipher
        .decrypt_in_place_detached(
            GenericArray::from_slice(nonce),
            b"",
            &mut buf,
            GenericArray::from_slice(tag),
        )
        .ok()?;
    Some(buf)
}

/// WhatsApp-style "security code": derived from the key, shown on BOTH the PC and the
/// phone so you can visually confirm both ends hold the same key.
pub fn safety_code(key: &[u8; 32]) -> String {
    let digest = Sha512::digest(key);
    (0..6)
        .map(|g| {
            let n = u32::from_be_bytes([
                digest[g * 4],
                digest[g * 4 + 1],
                digest[g * 4 + 2],
                digest[g * 4 + 3],
            ]);
            format!("{:05}", n % 100_000)
        })
        .collect::<Vec<_>>()
        .join(" ")
}

#[cfg(test)]
mod tests {
    use super::*;

    fn unhex(s: &str) -> Vec<u8> {
        (0..s.len())
            .step_by(2)
            .map(|i| u8::from_str_radix(&s[i..i + 2], 16).unwrap())
            .collect()
    }

    /// Vector produced by tweetnacl (the library running on the phone).
    #[test]
    fn decrypts_tweetnacl_box() {
        let mut key = [0u8; 32];
        for (i, b) in key.iter_mut().enumerate() {
            *b = i as u8;
        }
        let mut wire = unhex("6465666768696a6b6c6d6e6f707172737475767778797a7b");
        wire.extend(unhex(
            "f1931f9c98914f5055dcd6b11c07f4bc65d5f0ad5f96abdbd5dd57f144f0",
        ));
        let pt = open(&key, &wire).expect("must decrypt tweetnacl output");
        assert_eq!(pt, b"glide e2e test");
    }

    #[test]
    fn roundtrip_and_tamper_detection() {
        let key = generate_key();
        let sealed = seal(&key, b"hello glide");
        assert_eq!(open(&key, &sealed).unwrap(), b"hello glide");

        let mut bad = sealed.clone();
        let last = bad.len() - 1;
        bad[last] ^= 1;
        assert!(open(&key, &bad).is_none(), "tampered data must be rejected");

        let other = generate_key();
        assert!(open(&other, &sealed).is_none(), "wrong key must be rejected");
    }
}
