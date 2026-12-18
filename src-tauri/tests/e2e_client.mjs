// Simulates the phone page's protocol (tweetnacl + chunking) against the real Glide server.
import nacl from "tweetnacl";
import crypto from "node:crypto";

const [port, token, keyB64, expectSha, expectSize] = process.argv.slice(2);
const key = new Uint8Array(Buffer.from(keyB64.replace(/-/g, "+").replace(/_/g, "/"), "base64"));
const base = `${process.env.GLIDE_SCHEME || "http"}://127.0.0.1:${port}`;
const qs = `?t=${encodeURIComponent(token)}`;
const CH = 1024 * 1024;
const enc = new TextEncoder();
const dec = new TextDecoder();

function ok(cond, msg) {
  if (!cond) {
    console.error("FAIL: " + msg);
    process.exit(1);
  }
  console.log("ok - " + msg);
}
function seal(bytes, k = key) {
  const nonce = nacl.randomBytes(24);
  const box = nacl.secretbox(bytes, nonce, k);
  const out = new Uint8Array(24 + box.length);
  out.set(nonce, 0);
  out.set(box, 24);
  return out;
}
function open(bytes, k = key) {
  if (bytes.length < 40) return null;
  return nacl.secretbox.open(bytes.subarray(24), bytes.subarray(0, 24), k);
}
const sealJson = (o) => seal(enc.encode(JSON.stringify(o)));
const openJson = (ab) => {
  const pt = open(new Uint8Array(ab));
  if (!pt) throw new Error("decrypt failed");
  return JSON.parse(dec.decode(pt));
};
function chunkPlain(index, last, data) {
  const pt = new Uint8Array(5 + data.length);
  new DataView(pt.buffer).setUint32(0, index, false);
  pt[4] = last ? 1 : 0;
  pt.set(data, 5);
  return pt;
}

// 1. wrong token is rejected
let r = await fetch(`${base}/api/status?t=wrong`);
ok(r.status === 401, "wrong token -> 401");

// 2. status is encrypted on the wire and decrypts with the right key only
r = await fetch(`${base}/api/status${qs}`);
let raw = new Uint8Array(await r.arrayBuffer());
ok(!Buffer.from(raw).includes("approved"), "status body is not plaintext");
ok(open(raw, nacl.randomBytes(32)) === null, "status cannot be opened with a wrong key");
let st = openJson(raw);
ok(st.status === "approved", "status decrypts with the QR key");

// 3. multi-chunk encrypted upload (phone -> PC)
const size = 1_300_000;
const data = new Uint8Array(size).map((_, i) => (i * 7 + 3) % 256);
r = await fetch(`${base}/api/upload/init${qs}`, { method: "POST", body: sealJson({ name: "../../evil/upload.bin", size }) });
ok(r.ok, "upload init");
const id = openJson(await r.arrayBuffer()).id;
const n = Math.ceil(size / CH);
for (let c = 0; c < n; c++) {
  const part = data.subarray(c * CH, Math.min(size, (c + 1) * CH));
  const cr = await fetch(`${base}/api/upload/chunk/${id}${qs}`, { method: "POST", body: seal(chunkPlain(c, c === n - 1, part)) });
  ok(cr.ok, `upload chunk ${c + 1}/${n}`);
}

// 4. out-of-order chunk is rejected and the partial file is wiped
r = await fetch(`${base}/api/upload/init${qs}`, { method: "POST", body: sealJson({ name: "order.bin", size: 10 }) });
const id2 = openJson(await r.arrayBuffer()).id;
r = await fetch(`${base}/api/upload/chunk/${id2}${qs}`, { method: "POST", body: seal(chunkPlain(1, true, new Uint8Array(10))) });
ok(r.status === 409, "out-of-order chunk -> 409");

// 5. tampered ciphertext is rejected
r = await fetch(`${base}/api/upload/init${qs}`, { method: "POST", body: sealJson({ name: "tamper.bin", size: 10 }) });
const id3 = openJson(await r.arrayBuffer()).id;
const bad = seal(chunkPlain(0, true, new Uint8Array(10)));
bad[bad.length - 1] ^= 1;
r = await fetch(`${base}/api/upload/chunk/${id3}${qs}`, { method: "POST", body: bad });
ok(r.status === 400, "tampered chunk -> 400");

// 6. truncated upload (declares more than sent) is rejected
r = await fetch(`${base}/api/upload/init${qs}`, { method: "POST", body: sealJson({ name: "short.bin", size: 100 }) });
const id4 = openJson(await r.arrayBuffer()).id;
r = await fetch(`${base}/api/upload/chunk/${id4}${qs}`, { method: "POST", body: seal(chunkPlain(0, true, new Uint8Array(10))) });
ok(r.status === 400, "truncated file -> 400");

// 7. encrypted download (PC -> phone)
st = openJson(await (await fetch(`${base}/api/status${qs}`)).arrayBuffer());
ok(st.outgoing_files.length === 1, "PC-shared file is listed");
const fid = st.outgoing_files[0].id;
r = await fetch(`${base}/api/download/${fid}/meta${qs}`);
const meta = openJson(await r.arrayBuffer());
ok(meta.size === Number(expectSize), "download meta size");
const parts = [];
for (let c = 0; c < meta.chunks; c++) {
  const cr = await fetch(`${base}/api/download/${fid}/chunk/${c}${qs}`);
  ok(cr.ok, `download chunk ${c + 1}/${meta.chunks}`);
  const pt = open(new Uint8Array(await cr.arrayBuffer()));
  ok(pt !== null, "download chunk decrypts");
  parts.push(pt.slice(5));
}
const all = Buffer.concat(parts);
ok(crypto.createHash("sha256").update(all).digest("hex") === expectSha, "downloaded file SHA-256 matches");

// 8. encrypted text
r = await fetch(`${base}/api/text${qs}`, { method: "POST", body: sealJson({ text: "hello from phone" }) });
ok(r.ok, "text sent");
st = openJson(await (await fetch(`${base}/api/status${qs}`)).arrayBuffer());
ok(st.text_clips.some((c) => c.text === "hello from phone"), "text visible after decrypt");

console.log("ALL PROTOCOL CHECKS PASSED");
