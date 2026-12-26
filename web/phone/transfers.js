import { concat } from './channel.js';

const frameData = 2;
const headerSize = 1 + 16 + 8;
const chunkSize = 256 * 1024;
const windowSize = 4 * 1024 * 1024;
const ackEvery = 1024 * 1024;
const blobEvery = 8 * 1024 * 1024;

export function newID() {
  return [...crypto.getRandomValues(new Uint8Array(16))].map((byte) => byte.toString(16).padStart(2, '0')).join('');
}

function idBytes(id) {
  return Uint8Array.from(id.match(/../g), (pair) => Number.parseInt(pair, 16));
}

function idText(bytes) {
  return [...bytes].map((byte) => byte.toString(16).padStart(2, '0')).join('');
}

// Uploads sends files to the PC one after another. A file that was cut off
// goes on from the last byte the PC has.
export class Uploads {
  #link;
  #changed;
  #queue = [];
  #run = 0;

  // link has say(message) and send(bytes). changed(upload) is called when an
  // upload should be drawn again.
  constructor(link, changed) {
    this.#link = link;
    this.#changed = changed;
  }

  add(file) {
    const upload = { id: newID(), file, done: 0, status: 'queued', time: Date.now() };
    this.#queue.push(upload);
    this.#changed(upload);
    if (this.#queue.length === 1) this.#announce();
  }

  get(id) {
    return this.#queue.find((upload) => upload.id === id);
  }

  get busy() {
    return this.#queue.length > 0;
  }

  resume() {
    this.#announce();
  }

  pause() {
    this.#run++;
    const [upload] = this.#queue;
    if (upload?.status === 'moving') {
      upload.status = 'paused';
      this.#changed(upload);
    }
  }

  // The PC finished, refused or dropped a file, or the user took it back.
  end(id) {
    const at = this.#queue.findIndex((upload) => upload.id === id);
    if (at < 0) return;
    this.#queue.splice(at, 1);
    if (at === 0) {
      this.#run++;
      this.#announce();
    }
  }

  acknowledge(id, offset) {
    const upload = this.get(id);
    if (!upload) return;
    upload.done = offset;
    upload.wake?.();
    this.#changed(upload);
  }

  #announce() {
    const [upload] = this.#queue;
    if (upload) this.#link.say({ type: 'send', id: upload.id, name: upload.file.name, size: upload.file.size });
  }

  // The PC is ready for a file from this byte on.
  async start(id, offset) {
    const upload = this.get(id);
    if (!upload) return;
    const run = ++this.#run;
    upload.status = 'moving';
    this.acknowledge(id, offset);
    const { file } = upload;
    const head = concat(Uint8Array.of(frameData), idBytes(id), new Uint8Array(8));
    const position = new DataView(head.buffer);
    while (offset < file.size) {
      while (offset - upload.done >= windowSize) {
        await new Promise((resolve) => {
          upload.wake = resolve;
        });
      }
      let chunk;
      try {
        chunk = new Uint8Array(await file.slice(offset, offset + chunkSize).arrayBuffer());
      } catch {
        if (run === this.#run) this.#unreadable(upload);
        return;
      }
      if (run !== this.#run) return;
      position.setBigUint64(17, BigInt(offset));
      this.#link.send(concat(head, chunk));
      offset += chunk.length;
    }
  }

  #unreadable(upload) {
    this.#link.say({ type: 'stop', id: upload.id });
    upload.status = 'failed';
    upload.error = 'The phone could not read this file. It may have been moved or changed.';
    this.#changed(upload);
    this.end(upload.id);
  }
}

// Downloads collects files from the PC. Full parts become blobs, which the
// browser can keep on disk instead of in memory.
export class Downloads {
  #link;
  #changed;
  #finished;
  #files = new Map();

  constructor(link, changed, finished) {
    this.#link = link;
    this.#changed = changed;
    this.#finished = finished;
  }

  get(id) {
    return this.#files.get(id);
  }

  get busy() {
    return this.#files.size > 0;
  }

  start({ id, name, size }) {
    if (this.#files.has(id)) return;
    this.#files.set(id, { id, name, size, done: 0, acked: 0, blobs: [], chunks: [], held: 0, status: 'moving' });
    this.#ask(id);
  }

  resume() {
    for (const [id, file] of this.#files) {
      file.status = 'moving';
      this.#ask(id);
    }
  }

  pause() {
    for (const file of this.#files.values()) {
      file.status = 'paused';
      this.#changed(file);
    }
  }

  end(id) {
    this.#files.delete(id);
  }

  receive(frame) {
    const id = idText(frame.subarray(1, 17));
    const offset = Number(new DataView(frame.buffer, frame.byteOffset).getBigUint64(17));
    const file = this.#files.get(id);
    // Bytes of a stopped file, or from before it was asked for again.
    if (!file || offset !== file.done) return;
    const chunk = frame.subarray(headerSize);
    file.chunks.push(chunk);
    file.held += chunk.length;
    file.done += chunk.length;
    if (file.held >= blobEvery) this.#pack(file);
    if (file.done - file.acked >= ackEvery) {
      file.acked = file.done;
      this.#link.say({ type: 'got', id, offset: file.done });
    }
    this.#changed(file);
    this.#check(file);
  }

  #ask(id) {
    const file = this.#files.get(id);
    file.acked = file.done;
    this.#link.say({ type: 'fetch', id, offset: file.done });
    this.#changed(file);
    this.#check(file);
  }

  #pack(file) {
    file.blobs.push(new Blob(file.chunks));
    file.chunks = [];
    file.held = 0;
  }

  #check(file) {
    if (file.done < file.size) return;
    this.#pack(file);
    this.#files.delete(file.id);
    this.#link.say({ type: 'saved', id: file.id });
    this.#finished(file, new Blob(file.blobs, { type: 'application/octet-stream' }));
  }
}
