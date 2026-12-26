# Security

## Reporting a problem

Please use "Report a vulnerability" on the Security tab of the repository instead of a public issue.

## How a transfer is protected

- The QR code holds a random 256-bit key. The phone reads it from the part of the address after `#`, which browsers never send over the network.
- Each connection also makes a fresh X25519 key pair on both sides and mixes what they agree on with the key from the QR code (HKDF-SHA512). That gives a new key for each direction, and the private halves are never stored, so someone who records the traffic cannot open it later with the QR code.
- Every message is encrypted and checked. The Android app uses ChaCha20-Poly1305, which is built into Android, and the phone page uses XSalsa20-Poly1305 (NaCl secretbox) from TweetNaCl.js. The PC does both with golang.org/x/crypto and keeps separate keys for them. Messages are numbered, so a changed, repeated or reordered one ends the connection.
- A new phone also has to type a PIN and be allowed on the PC. Five wrong PINs block a phone.
- Each QR code works for one phone. Once a phone connects, the PC makes a new code and PIN, and the old code only lets that same phone come back. The PC forgets a phone that is gone for 10 minutes, or right away with "Disconnect" on either side. The app does not store the code, so closing it ends the session too.
- The PC only answers addresses on the local network, and the phone can only fetch files that were put in the list on the PC.

## Known limits

The phone page itself is loaded over plain HTTP, because a PC on a home network cannot get a certificate that phones trust. Someone who only listens on the Wi-Fi cannot read your files or texts. Someone who can actively change traffic on the same Wi-Fi could replace the page while it loads and get around the encryption. Use Glide on networks you trust.

Anyone who sees a QR code before it is used can try to connect with it, so do not share pictures of it.
