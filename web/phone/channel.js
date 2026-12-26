// The phone side of the encrypted connection. It matches internal/secure:
// HKDF-SHA512 turns the key from the QR code and a fresh X25519 secret into two
// one-time keys, and every message is a NaCl secretbox with its own number.
const { nacl } = globalThis;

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

// Crew shares the encryption out to a few workers. One core alone is slower
// than good Wi-Fi.
class Crew {
  #next = 0;
  #workers = Array.from({ length: Math.min(Math.max((navigator.hardwareConcurrency ?? 2) - 1, 1), 4) }, () => {
    const worker = new Worker('worker.js');
    const waiting = [];
    worker.addEventListener('message', ({ data }) => waiting.shift().resolve(data));
    worker.addEventListener('error', ({ message }) => {
      for (const { reject } of waiting.splice(0)) reject(new Error(message));
    });
    return { worker, waiting };
  });

  // Takes over the buffer of bytes.
  run(open, bytes, nonce, key) {
    const { worker, waiting } = this.#workers[this.#next++ % this.#workers.length];
    const { promise, resolve, reject } = Promise.withResolvers();
    waiting.push({ resolve, reject });
    worker.postMessage({ open, bytes, nonce, key }, [bytes.buffer]);
    return promise;
  }
}

const crew = new Crew();

// Stream is one direction of a channel. Messages are worked on side by side
// but leave it in the order they came in.
class Stream {
  #key;
  #next = 0n;
  #turn = Promise.resolve();

  constructor(key) {
    this.#key = key;
  }

  #nonce() {
    const nonce = new Uint8Array(nacl.secretbox.nonceLength);
    new DataView(nonce.buffer).setBigUint64(16, this.#next++);
    return nonce;
  }

  // Seals or opens bytes and hands the result to use, or null if it was
  // tampered with. failed(error) hears about anything that goes wrong.
  pass(open, bytes, use, failed) {
    const work = crew.run(open, bytes, this.#nonce(), this.#key);
    this.#turn = Promise.all([work, this.#turn]).then(([result]) => use(result)).catch(failed);
  }

  // Resolves once everything passed in so far is through.
  get idle() {
    return this.#turn;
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
  #broken = false;
  #events;

  constructor(url, key, events) {
    this.#key = key;
    this.#events = events;
    this.#socket = new WebSocket(url);
    this.#socket.binaryType = 'arraybuffer';
    this.#socket.addEventListener('message', ({ data }) => this.#receive(new Uint8Array(data)));
    this.#socket.addEventListener('close', () => this.#end(), { once: true });
  }

  get isOpen() {
    return this.#out !== undefined && this.#socket.readyState === WebSocket.OPEN;
  }

  // Takes over the buffer of message.
  send(message) {
    if (!this.isOpen) return;
    this.#out.pass(false, message, (sealed) => this.isOpen && this.#socket.send(sealed), this.#fail);
  }

  close() {
    this.#socket.close();
  }

  #fail = (error) => {
    this.#broken = true;
    this.close();
    reportError(error);
  };

  #receive(bytes) {
    if (!this.#out) {
      this.#start(bytes);
      return;
    }
    this.#in.pass(true, bytes, (message) => this.#hear(message), this.#fail);
  }

  #hear(message) {
    if (this.#broken) return;
    if (!message) {
      this.#broken = true;
      this.close();
      return;
    }
    this.#heard = true;
    this.#events.received(message);
  }

  // The last messages may still be on their way through the workers.
  async #end() {
    await this.#in?.idle;
    this.#events.closed(this.#heard);
  }

  #start(theirs) {
    if (theirs.length !== nacl.box.publicKeyLength) {
      this.close();
      return;
    }
    const ours = nacl.box.keyPair();
    this.#socket.send(ours.publicKey);
    const secret = concat(this.#key, nacl.scalarMult(ours.secretKey, theirs));
    const salt = concat(theirs, ours.publicKey);
    this.#in = new Stream(hkdf(secret, salt, 'glide/2 pc to phone'));
    this.#out = new Stream(hkdf(secret, salt, 'glide/2 phone to pc'));
    this.#events.opened();
  }
}
