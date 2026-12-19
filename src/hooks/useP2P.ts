import { useEffect, useRef, useState, useCallback } from "react";
import { invoke } from "@tauri-apps/api/core";
import { listen } from "@tauri-apps/api/event";
import Peer, { DataConnection } from "peerjs";
import nacl from "tweetnacl";
import type { OutgoingFile } from "../types";

export interface P2PPendingPeer {
  id: string;
  name: string;
  conn: DataConnection;
}

function computeSafetyCode(key: Uint8Array): string {
  const d = nacl.hash(key);
  const dv = new DataView(d.buffer, d.byteOffset, d.byteLength);
  const parts: string[] = [];
  for (let g = 0; g < 6; g++) {
    parts.push(String(dv.getUint32(g * 4, false) % 100000).padStart(5, "0"));
  }
  return parts.join(" ");
}

function bytesToB64(bytes: Uint8Array): string {
  let bin = "";
  const chunk = 0x8000;
  for (let i = 0; i < bytes.length; i += chunk) {
    bin += String.fromCharCode(...bytes.subarray(i, i + chunk));
  }
  return btoa(bin);
}

function bytesToB64Url(bytes: Uint8Array): string {
  return bytesToB64(bytes).replace(/\+/g, "-").replace(/\//g, "_").replace(/=+$/, "");
}

function b64ToBytes(b64: string): Uint8Array {
  const bin = atob(b64);
  const out = new Uint8Array(bin.length);
  for (let i = 0; i < bin.length; i++) out[i] = bin.charCodeAt(i);
  return out;
}

function sealBox(key: Uint8Array, plain: Uint8Array): Uint8Array {
  const nonce = nacl.randomBytes(24);
  const box = nacl.secretbox(plain, nonce, key);
  const out = new Uint8Array(24 + box.length);
  out.set(nonce, 0);
  out.set(box, 24);
  return out;
}

function openBox(key: Uint8Array, bytes: Uint8Array): Uint8Array | null {
  if (bytes.length < 40) return null;
  return nacl.secretbox.open(bytes.subarray(24), bytes.subarray(0, 24), key);
}

export function useP2P(
  active: boolean,
  localIp: string,
  port: number,
  tls: boolean,
  pin: string,
  outgoing: OutgoingFile[],
  notify: (msg: string) => void
) {
  const [p2pUrl, setP2pUrl] = useState<string>("");
  const [p2pSafetyCode, setP2pSafetyCode] = useState<string>("");
  const [p2pReady, setP2pReady] = useState(false);
  const [p2pPending, setP2pPending] = useState<P2PPendingPeer[]>([]);
  const [p2pConnected, setP2pConnected] = useState<Array<{ id: string; name: string }>>([]);

  const peerRef = useRef<Peer | null>(null);
  const keyRef = useRef<Uint8Array>(nacl.randomBytes(32));
  const pinRef = useRef<string>(pin);
  pinRef.current = pin;
  const outgoingRef = useRef<OutgoingFile[]>(outgoing);
  outgoingRef.current = outgoing;

  const approvedConns = useRef<Map<string, DataConnection>>(new Map());
  const enc = useRef(new TextEncoder());
  const dec = useRef(new TextDecoder());

  const sealFrame = (kind: number, payload: Uint8Array) => {
    const framed = new Uint8Array(1 + payload.length);
    framed[0] = kind;
    framed.set(payload, 1);
    return sealBox(keyRef.current, framed);
  };

  const sendCtrl = (conn: DataConnection, obj: Record<string, unknown>) => {
    conn.send(sealFrame(0x01, enc.current.encode(JSON.stringify(obj))));
  };

  const stopP2P = useCallback(() => {
    const bye = sealFrame(0x01, enc.current.encode(JSON.stringify({ type: "host_shutdown" })));
    approvedConns.current.forEach((c) => {
      try { c.send(bye); } catch {}
      c.close();
    });
    approvedConns.current.clear();
    peerRef.current?.destroy();
    peerRef.current = null;
    setP2pReady(false);
    setP2pUrl("");
    setP2pPending([]);
    setP2pConnected([]);
  }, []);

  useEffect(() => {
    if (!active || !localIp || !port) {
      stopP2P();
      return;
    }

    const key = nacl.randomBytes(32);
    keyRef.current = key;
    setP2pSafetyCode(computeSafetyCode(key));
    const roomId = "glide-" + bytesToB64Url(nacl.randomBytes(9)).replace(/[^a-zA-Z0-9]/g, "");

    const peer = new Peer(roomId, {
      config: {
        iceServers: [
          { urls: "stun:stun.l.google.com:19302" },
          { urls: "stun:stun.cloudflare.com:3478" },
        ],
      },
    });
    peerRef.current = peer;

    peer.on("open", (id) => {
      // GitHub Pages host for Direct P2P WebRTC (works on ANY 4G/5G/Wi-Fi worldwide!)
      const P2P_WEB_HOST = "https://vorpilo.github.io/glide-web/";
      const url = `${P2P_WEB_HOST}#r=${encodeURIComponent(id)}&k=${bytesToB64Url(key)}`;
      setP2pUrl(url);
      setP2pReady(true);
      notify("Direct P2P WebRTC ready — scan QR on any 4G/5G or Wi-Fi");
    });

    peer.on("error", (err) => {
      notify(`P2P signaling error: ${err.message}`);
    });

    const bannedPeers = new Set<string>();

    peer.on("connection", (conn) => {
      if (bannedPeers.has(conn.peer)) {
        conn.close();
        return;
      }
      let pinOk = false;
      let pinFailures = 0;
      let approved = false;
      let devName = "Mobile Phone";
      let connActiveFileId: string | null = null;
      let queue: Promise<void> = Promise.resolve();
      let sendingFile = false;

      conn.on("data", (raw: unknown) => {
        const bytes =
          raw instanceof Uint8Array
            ? raw
            : raw instanceof ArrayBuffer
            ? new Uint8Array(raw)
            : typeof raw === "string"
            ? enc.current.encode(raw)
            : null;
        if (!bytes) return;

        const opened = openBox(keyRef.current, bytes);
        if (!opened || opened.length < 2) return;
        const kind = opened[0];
        const body = opened.subarray(1);
        if (kind === 0x01 && pinOk && approved) {
          try {
            const message = JSON.parse(dec.current.decode(body));
            if (message.type === "text_clip" && typeof message.text === "string") {
              void invoke("receive_p2p_text_clip", { text: message.text, sender: devName }).catch(() => {});
              return;
            }
          } catch {
            return;
          }
        }

        // Keep file writes and file-end frames ordered. Text uses its own path.
        queue = queue.then(async () => {

          // 0x01 = Encrypted JSON Control Frame
          if (kind === 0x01) {
            try {
              const msg = JSON.parse(dec.current.decode(body));
              if (msg.type === "pin") {
                devName = String(msg.name || "Mobile Phone").slice(0, 48);
                const submitted = String(msg.pin || "").trim();
                const expected = pinRef.current;
                let diff = submitted.length ^ expected.length;
                for (let i = 0; i < Math.max(submitted.length, expected.length); i++) {
                  diff |= (submitted.charCodeAt(i) || 0) ^ (expected.charCodeAt(i) || 0);
                }
                if (diff === 0 && expected.length === 6) {
                  pinOk = true;
                  pinFailures = 0;
                  sendCtrl(conn, { type: "pin_ok" });
                  setP2pPending((prev) => [...prev.filter((p) => p.id !== conn.peer), { id: conn.peer, name: devName, conn }]);
                } else {
                  pinFailures++;
                  sendCtrl(conn, { type: "pin_bad" });
                  if (pinFailures >= 5) {
                    bannedPeers.add(conn.peer);
                    sendCtrl(conn, { type: "denied" });
                    conn.close();
                  }
                }
                return;
              }
              if (!pinOk || !approved) return;

              if (msg.type === "file_start") {
                connActiveFileId = String(msg.id || "");
                await invoke("p2p_begin_file", {
                  id: connActiveFileId,
                  filename: String(msg.name || "file"),
                  size: Number(msg.size || 0),
                  peerName: devName,
                });
              } else if (msg.type === "file_end") {
                connActiveFileId = null;
                await invoke("p2p_finish_file", { id: String(msg.id || "") });
                sendCtrl(conn, { type: "file_saved", id: String(msg.id || "") });
              } else if (msg.type === "file_abort") {
                connActiveFileId = null;
                await invoke("cancel_transfer", { transferId: String(msg.id || "") });
              } else if (msg.type === "text_clip" && msg.text) {
                if (typeof msg.text === "string") {
                  await invoke("receive_p2p_text_clip", { text: msg.text, sender: devName });
                }
              } else if (msg.type === "download_req" && msg.id) {
                const file = outgoingRef.current.find((f) => f.id === msg.id);
                if (!file) return;
                if (sendingFile) return;
                sendingFile = true;
                void (async () => {
                  const CH = 64 * 1024;
                  sendCtrl(conn, { type: "dl_start", id: file.id, name: file.filename, size: file.size });
                  const dc = conn.dataChannel;
                  try {
                    for (let off = 0; off < file.size; off += CH) {
                      while (conn.open && dc && dc.bufferedAmount > 256 * 1024) {
                        await new Promise((r) => setTimeout(r, 20));
                      }
                      if (!conn.open) return;
                      const want = Math.min(CH, file.size - off);
                      const b64 = await invoke<string>("p2p_read_chunk", {
                        fileId: file.id,
                        offset: off,
                        len: want,
                        peerName: devName,
                      });
                      conn.send(sealFrame(0x02, b64ToBytes(b64)));
                    }
                    sendCtrl(conn, { type: "dl_end", id: file.id });
                  } catch {
                    if (conn.open) sendCtrl(conn, { type: "dl_abort", id: file.id });
                  }
                })().catch(() => {}).finally(() => { sendingFile = false; });
              }
            } catch {}
            return;
          }

          // 0x02 = Encrypted Binary File Chunk
          if (kind === 0x02 && pinOk && approved && connActiveFileId) {
            await invoke("p2p_write_chunk", { id: connActiveFileId, dataB64: bytesToB64(body) });
          }
        }).catch(() => {});
      });

      conn.on("close", () => {
        approvedConns.current.delete(conn.peer);
        setP2pPending((prev) => prev.filter((p) => p.id !== conn.peer));
        setP2pConnected((prev) => prev.filter((p) => p.id !== conn.peer));
      });

      // Expose approve flag via conn metadata
      (conn as unknown as { __setApproved?: (v: boolean) => void }).__setApproved = (v: boolean) => {
        approved = v;
      };
    });

    const pingTimer = setInterval(() => {
      const ping = sealFrame(0x01, enc.current.encode(JSON.stringify({ type: "ping" })));
      approvedConns.current.forEach((c) => {
        try { c.send(ping); } catch {}
      });
    }, 3000);

    const onUnload = () => stopP2P();
    window.addEventListener("beforeunload", onUnload);

    let cancelled = false;
    let unlistenShutdown: (() => void) | undefined;
    if ("__TAURI_INTERNALS__" in window) {
      listen("glide:host-shutdown", () => stopP2P()).then((fn) => {
        if (cancelled) fn();
        else unlistenShutdown = fn;
      });
    }

    return () => {
      cancelled = true;
      clearInterval(pingTimer);
      window.removeEventListener("beforeunload", onUnload);
      unlistenShutdown?.();
      stopP2P();
    };
  }, [active, localIp, port, tls, notify, stopP2P]);

  // Push updated PC outgoing files list to all connected P2P phones
  useEffect(() => {
    const payload = sealFrame(
      0x01,
      enc.current.encode(
        JSON.stringify({
          type: "outgoing_list",
          files: outgoing.map((f) => ({ id: f.id, filename: f.filename, size: f.size, sha256: f.sha256 })),
        })
      )
    );
    approvedConns.current.forEach((c) => {
      try { c.send(payload); } catch {}
    });
  }, [outgoing]);

  const decideP2PPeer = (id: string, approve: boolean) => {
    const entry = p2pPending.find((p) => p.id === id);
    if (!entry) return;
    setP2pPending((prev) => prev.filter((p) => p.id !== id));
    if (approve && approvedConns.current.size > 0) {
      sendCtrl(entry.conn, { type: "denied" });
      entry.conn.close();
      notify("Glide already has a connected phone.");
      return;
    }
    if (approve) {
      (entry.conn as unknown as { __setApproved?: (v: boolean) => void }).__setApproved?.(true);
      approvedConns.current.set(id, entry.conn);
      setP2pConnected((prev) => [...prev.filter((p) => p.id !== id), { id, name: entry.name }]);
      sendCtrl(entry.conn, { type: "approved" });
      sendCtrl(entry.conn, {
        type: "outgoing_list",
        files: outgoingRef.current.map((f) => ({
          id: f.id,
          filename: f.filename,
          size: f.size,
          sha256: f.sha256,
        })),
      });
      notify(`Direct P2P approved: ${entry.name}`);
    } else {
      sendCtrl(entry.conn, { type: "denied" });
      entry.conn.close();
      notify(`Denied ${entry.name}`);
    }
  };

  const sendP2PText = (text: string, sender: string) => {
    let sent = 0;
    let unavailable = 0;
    for (const conn of approvedConns.current.values()) {
      if (!conn.open) {
        unavailable++;
        continue;
      }
      try {
        sendCtrl(conn, { type: "text_clip", text, sender });
        sent++;
      } catch {
        unavailable++;
      }
    }
    if (!sent) throw new Error("No approved phone is connected.");
    return unavailable;
  };

  return { p2pUrl, p2pSafetyCode, p2pReady, p2pPending, p2pConnected, decideP2PPeer, sendP2PText };
}
