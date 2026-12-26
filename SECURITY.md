# Security

## Reporting a problem

Please use "Report a vulnerability" on the Security tab of the repository instead of a public issue.

## How a transfer is protected

- The QR code holds a random 256-bit key. The phone reads it from the part of the address after `#`, which browsers never send over the network.
- Each connection mixes that key with fresh random bytes from both sides (HKDF-SHA512) and gets a new key for each direction.
- Every message is encrypted and checked with XSalsa20-Poly1305 (NaCl secretbox), using golang.org/x/crypto on the PC and TweetNaCl.js on the phone. Messages are numbered, so a changed, repeated or reordered one ends the connection.
- A new phone also has to type a PIN and be allowed on the PC. Five wrong PINs block a phone.
- Each QR code works for one phone. Once a phone connects, the PC makes a new code and PIN, and the old code only lets that same phone come back. The PC forgets a phone that is gone for 10 minutes, or right away with "Disconnect".
- The PC only answers addresses on the local network, and the phone can only fetch files that were put in the list on the PC.

## Known limits

The phone page itself is loaded over plain HTTP, because a PC on a home network cannot get a certificate that phones trust. Someone who only listens on the Wi-Fi cannot read your files or texts. Someone who can actively change traffic on the same Wi-Fi could replace the page while it loads and get around the encryption. Use Glide on networks you trust.

Anyone who sees the QR code has the key, so do not share pictures of it.
