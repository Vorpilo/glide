// The phone side of the encrypted connection. It matches internal/secure:
// HKDF-SHA512 turns the key from the QR code and fresh random bytes into two
// one-time keys, and every message is a NaCl secretbox with its own number.
const { nacl } = globalThis;

const randomSize = 32;
const text = new TextEncoder();

export function concat(...parts) {
  const all = new Uint8Array(parts.reduce((size, part) => size + part.length, 0));
  let at = 0;
  for (const part of parts) {
    all.set(part, at);
    at += part.length;
  }
  return all;
}

function hmac(key, message) {
  const inner = new Uint8Array(128).fill(0x36);
  const outer = new Uint8Array(128).fill(0x5c);
  key.forEach((byte, i) => {
    inner[i] ^= byte;
    outer[i] ^= byte;
  });
  return nacl.hash(concat(outer, nacl.hash(concat(inner, message))));
}

export function hkdf(key, salt, info) {
  return hmac(hmac(salt, key), concat(text.encode(info), Uint8Array.of(1))).slice(0, nacl.secretbox.keyLength);
}

class Stream {
  #key;
  #next = 0n;

  constructor(key) {
    this.#key = key;
  }

  #nonce() {
    const nonce = new Uint8Array(nacl.secretbox.nonceLength);
    new DataView(nonce.buffer).setBigUint64(16, this.#next++);
    return nonce;
  }

  seal(message) {
    return nacl.secretbox(message, this.#nonce(), this.#key);
  }

  open(sealed) {
    return nacl.secretbox.open(sealed, this.#nonce(), this.#key);
  }
}

// Channel is one connection to the PC. It calls opened() when messages can be
// sent, received(bytes) for each message, and closed(heard) once at the end,
// where heard tells whether the PC ever answered with the right key.
export class Channel {
  #socket;
  #key;
  #in;
  #out;
  #heard = false;
  #events;

  constructor(url, key, events) {
    this.#key = key;
    this.#events = events;
    this.#socket = new WebSocket(url);
    this.#socket.binaryType = 'arraybuffer';
    this.#socket.addEventListener('message', ({ data }) => this.#receive(new Uint8Array(data)));
    this.#socket.addEventListener('close', () => events.closed(this.#heard), { once: true });
  }

  get isOpen() {
    return this.#out !== undefined && this.#socket.readyState === WebSocket.OPEN;
  }

  send(message) {
    if (this.isOpen) this.#socket.send(this.#out.seal(message));
  }

  close() {
    this.#socket.close();
  }

  #receive(bytes) {
    if (!this.#out) {
      this.#start(bytes);
      return;
    }
    const message = this.#in.open(bytes);
    if (!message) {
      this.close();
      return;
    }
    this.#heard = true;
    this.#events.received(message);
  }

  #start(theirs) {
    if (theirs.length !== randomSize) {
      this.close();
      return;
    }
    const ours = nacl.randomBytes(randomSize);
    this.#socket.send(ours);
    const salt = concat(theirs, ours);
    this.#in = new Stream(hkdf(this.#key, salt, 'glide/1 pc to phone'));
    this.#out = new Stream(hkdf(this.#key, salt, 'glide/1 phone to pc'));
    this.#events.opened();
  }
}
