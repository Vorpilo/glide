import { createProgressTimers } from "./progressTimers";
import { useEffect, useState, useCallback } from "react";
import { invoke } from "@tauri-apps/api/core";
import { listen } from "@tauri-apps/api/event";
import { open as openDialog } from "@tauri-apps/plugin-dialog";
import { isPermissionGranted, requestPermission, sendNotification } from "@tauri-apps/plugin-notification";
import { getCurrentWebview } from "@tauri-apps/api/webview";
import QRCode from "qrcode";
import type {
  DeleteResult,
  OutgoingFile,
  PeerDevice,
  ProgressEvent,
  ServerInfo,
  TextClip,
  TransferRecord,
} from "../types";

const isTauri = () => typeof window !== "undefined" && "__TAURI_INTERNALS__" in window;

const DEMO_INFO: ServerInfo = {
  local_ip: "192.168.1.42",
  port: 47821,
  url: "https://192.168.1.42:47821/?t=demo#k=demo",
  local_url: "https://192.168.1.42:47821/?t=demo#k=demo",
  universal_url: null,
  universal_mode: false,
  token: "demo",
  pin: "482910",
  safety_code: "48291 03857 66120 90543 12876 77304",
  tls: true,
  tls_fingerprint: "AB:12:CD:34:EF:56:78:90:AB:CD:EF:12:34:56:78:90",
  sharing_enabled: true,
  require_approval: true,
  require_pin: true,
  session_locked: false,
  single_use_lock: true,
  device_name: "Windows PC",
  download_dir: "C:\\Users\\Demo\\Downloads\\Glide",
};

const DEMO_TRANSFERS: TransferRecord[] = [
  { id: "d1", filename: "IMG_2041.jpg", size: 3482112, direction: "incoming", peer_name: "iPhone", sha256: "9f2c61aa00b1", saved_path: "C:\\Users\\Demo\\Downloads\\Glide\\IMG_2041.jpg", timestamp: "" },
  { id: "d2", filename: "Trip video.mp4", size: 182000000, direction: "incoming", peer_name: "iPhone", sha256: "a41be20c77d9", saved_path: "C:\\Users\\Demo\\Downloads\\Glide\\Trip video.mp4", timestamp: "" },
  { id: "d3", filename: "Invoice.pdf", size: 412000, direction: "outgoing", peer_name: "iPhone", sha256: "77aa10e5c3d2", saved_path: "C:\\Users\\Demo\\Documents\\Invoice.pdf", timestamp: "" },
];

function playChime() {
  try {
    const ctx = new AudioContext();
    const now = ctx.currentTime;
    [880, 1318.5].forEach((freq, i) => {
      const osc = ctx.createOscillator();
      const gain = ctx.createGain();
      osc.type = "sine";
      osc.frequency.setValueAtTime(freq, now + i * 0.09);
      gain.gain.setValueAtTime(0.0001, now + i * 0.09);
      gain.gain.exponentialRampToValueAtTime(0.11, now + i * 0.09 + 0.02);
      gain.gain.exponentialRampToValueAtTime(0.0001, now + i * 0.09 + 0.35);
      osc.connect(gain);
      gain.connect(ctx.destination);
      osc.start(now + i * 0.09);
      osc.stop(now + i * 0.09 + 0.38);
    });
    setTimeout(() => ctx.close(), 700);
  } catch {}
}

export function useGlide() {
  const [info, setInfo] = useState<ServerInfo | null>(null);
  const [qrDataUrl, setQrDataUrl] = useState<string>("");
  const [peers, setPeers] = useState<PeerDevice[]>([]);
  const [transfers, setTransfers] = useState<TransferRecord[]>([]);
  const [outgoing, setOutgoing] = useState<OutgoingFile[]>([]);
  const [texts, setTexts] = useState<TextClip[]>([]);
  const [progress, setProgress] = useState<Record<string, ProgressEvent>>({});
  const [isDragging, setIsDragging] = useState(false);
  const [tunnelBusy, setTunnelBusy] = useState(false);
  const [toast, setToast] = useState<string | null>(null);
  const [finishedPopup, setFinishedPopup] = useState<string | null>(null);
  const [autoSwitchDrop, setAutoSwitchDrop] = useState(0);

  const notify = useCallback((msg: string) => {
    setToast(msg);
    setTimeout(() => setToast((prev) => (prev === msg ? null : prev)), 3000);
  }, []);

  useEffect(() => {
    if (!info?.url) return;
    QRCode.toDataURL(info.url, {
      width: 300,
      margin: 1,
      errorCorrectionLevel: "M",
      color: { dark: "#14103a", light: "#ffffff" },
    }).then(setQrDataUrl);
  }, [info?.url]);

  useEffect(() => {
    if (!isTauri()) {
      // Browser preview mode (design review only)
      setInfo(DEMO_INFO);
      setTransfers(DEMO_TRANSFERS);
      let t = 0;
      const timer = setInterval(() => {
        t = (t + 2) % 105;
        setProgress({
          demo: {
            id: "demo",
            filename: "Trip video.mp4",
            direction: "incoming",
            transferred: Math.min(100, t) * 1820000,
            total: 182000000,
            speed_bps: 14_600_000 + Math.sin(t / 8) * 2_000_000,
            done: false,
            failed: false,
            peer_name: "iPhone",
          },
        });
      }, 200);
      return () => clearInterval(timer);
    }

    const timers = createProgressTimers();
    let unlisteners: Array<() => void> = [];
    let cancelled = false;

    (async () => {
      try {
        const snap = await invoke<{
          info: ServerInfo;
          peers: PeerDevice[];
          transfers: TransferRecord[];
          outgoing: OutgoingFile[];
          texts: TextClip[];
        }>("get_initial_snapshot");
        setInfo(snap.info);
        setPeers(snap.peers);
        setTransfers(snap.transfers);
        setOutgoing(snap.outgoing);
        setTexts(snap.texts);
      } catch (e) {
        console.error(e);
      }

      const add = async <T,>(name: string, cb: (p: T) => void) => {
        const un = await listen<T>(name, (e) => cb(e.payload));
        if (cancelled) un();
        else unlisteners.push(un);
      };

      await add<PeerDevice[]>("glide:peers-updated", setPeers);

      await add<string>("glide:peer-disconnected", (name) => {
        notify(`${name} closed browser — E2E session off`);
      });

      await add<TransferRecord>("glide:transfer-complete", async (rec) => {
        setTransfers((prev) => (prev.some((x) => x.id === rec.id) ? prev : [rec, ...prev]));
        const label =
          rec.direction === "incoming"
            ? `Received "${rec.filename}" from ${rec.peer_name}`
            : `Sent "${rec.filename}" to ${rec.peer_name}`;
        setFinishedPopup(label);
        playChime();
        if (rec.direction === "incoming" && isTauri()) {
          try {
            let granted = await isPermissionGranted();
            if (!granted) {
              granted = (await requestPermission()) === "granted";
            }
            if (granted) {
              sendNotification({ title: "Glide — File Received", body: `${rec.filename} saved safely` });
            }
          } catch {}
        }
      });

      await add<OutgoingFile[]>("glide:outgoing-updated", (files) => {
        setOutgoing(files);
        setAutoSwitchDrop((n) => n + 1);
        notify("Added to Glide share queue");
      });

      await add<TextClip>("glide:text-received", (clip) => {
        setTexts((prev) => [clip, ...prev]);
        notify(`New text from ${clip.sender}`);
      });

      await add<ServerInfo>("glide:session-updated", setInfo);

      await add<null>("glide:tray-hint", () =>
        notify("Glide is still running in the tray — right-click the tray icon → Quit to exit")
      );

      await add<ProgressEvent>("glide:progress", (p) => {
        if (cancelled) return;
        setProgress((prev) => ({ ...prev, [p.id]: p }));
        timers.cancel(p.id);
        if (p.done || p.failed) {
          timers.schedule(p.id, p.failed ? 3500 : 1800, () => {
            setProgress((prev) => {
              if (prev[p.id] !== p) return prev;
              const next = { ...prev };
              delete next[p.id];
              return next;
            });
          });
        }
      });

      try {
        const unDrop = await getCurrentWebview().onDragDropEvent(async (event) => {
          const t = event.payload.type;
          if (t === "over" || t === "enter") {
            setIsDragging(true);
          } else if (t === "leave") {
            setIsDragging(false);
          } else if (t === "drop") {
            setIsDragging(false);
            const paths = (event.payload as { paths: string[] }).paths;
            if (paths.length > 0) {
              const updated = await invoke<OutgoingFile[]>("share_local_files", { paths });
              setOutgoing(updated);
              notify(`${paths.length} file${paths.length > 1 ? "s" : ""} ready for your phone`);
            }
          }
        });
        if (cancelled) unDrop();
        else unlisteners.push(unDrop);
      } catch (e) {
        console.error("DragDrop listener error:", e);
      }
    })();

    return () => {
      cancelled = true;
      timers.clear();
      unlisteners.forEach((fn) => fn());
    };
  }, [notify]);

  const toggleSharing = async () => {
    if (!info) return;
    const next = !info.sharing_enabled;
    if (!isTauri()) return setInfo({ ...info, sharing_enabled: next });
    setInfo(await invoke<ServerInfo>("set_sharing_enabled", { enabled: next }));
    notify(next ? "Glide server active" : "Sharing paused — phones are locked out");
  };

  const toggleApproval = async () => {
    if (!info) return;
    const next = !info.require_approval;
    if (!isTauri()) return setInfo({ ...info, require_approval: next });
    setInfo(await invoke<ServerInfo>("set_require_approval", { require: next }));
    notify(next ? "Device approval enabled" : "Auto-approve enabled");
  };

  const toggleRequirePin = async () => {
    if (!info) return;
    const next = !info.require_pin;
    if (!isTauri()) return setInfo({ ...info, require_pin: next });
    setInfo(await invoke<ServerInfo>("set_require_pin", { require: next }));
    notify(next ? "6-digit PIN required for remote visitors" : "Remote PIN gate disabled");
  };

  const toggleSessionLock = async () => {
    if (!info) return;
    const next = !info.session_locked;
    if (!isTauri()) return setInfo({ ...info, session_locked: next });
    setInfo(await invoke<ServerInfo>("set_session_locked", { locked: next }));
    notify(next ? "Room locked — new visitors are blocked" : "Room unlocked — new devices can request to join");
  };

  const toggleSingleUseLock = async () => {
    if (!info) return;
    const next = !info.single_use_lock;
    if (!isTauri()) return setInfo({ ...info, single_use_lock: next });
    setInfo(await invoke<ServerInfo>("set_single_use_lock", { enabled: next }));
    notify(next ? "Auto-lock after 1st approved device ON" : "Auto-lock after 1st device OFF");
  };

  const switchUniversalMode = async (enabled: boolean) => {
    if (!info || tunnelBusy || info.universal_mode === enabled) return;
    if (!isTauri()) return setInfo({ ...info, universal_mode: enabled });
    setTunnelBusy(true);
    try {
      const updated = await invoke<ServerInfo>("set_universal_mode", { enabled });
      setInfo(updated);
      notify(
        enabled
          ? "Universal Mode active — works on 4G/5G & remote networks (E2E encrypted)"
          : "Switched back to Wi-Fi LAN Mode — public tunnel closed"
      );
    } catch (e) {
      notify(`Universal Mode error: ${e}`);
    } finally {
      setTunnelBusy(false);
    }
  };

  const rotateSession = async () => {
    if (!isTauri()) return notify("New encryption key generated");
    setInfo(await invoke<ServerInfo>("rotate_session"));
    setPeers([]);
    notify("New encryption key — all previous phones revoked");
  };

  const decidePeer = async (peerId: string, approve: boolean) => {
    if (!isTauri()) return;
    setPeers(await invoke<PeerDevice[]>("set_peer_status", { peerId, approve }));
    notify(approve ? "Device approved" : "Device blocked");
  };

  /** Opens the native file picker and shares the chosen files with the phone. */
  const browseFiles = async () => {
    if (!isTauri()) return notify("File picker works in the desktop app");
    try {
      const picked = await openDialog({ multiple: true, title: "Choose files to send to your phone" });
      if (!picked) return;
      const paths = Array.isArray(picked) ? picked : [picked];
      if (paths.length === 0) return;
      setOutgoing(await invoke<OutgoingFile[]>("share_local_files", { paths }));
      notify(`${paths.length} file${paths.length > 1 ? "s" : ""} ready for your phone`);
    } catch (e) {
      notify(`Could not open the file picker: ${e}`);
    }
  };

  /** Opens the native folder picker, auto-zips it, and shares it with the phone. */
  const browseFolder = async () => {
    if (!isTauri()) return;
    try {
      const picked = await openDialog({ directory: true, title: "Choose a folder to zip & send" });
      if (!picked || Array.isArray(picked)) return;
      notify("Zipping folder…");
      setOutgoing(await invoke<OutgoingFile[]>("share_local_files", { paths: [picked] }));
      notify("Folder zipped & ready for your phone!");
    } catch (e) {
      notify(`Could not zip folder: ${e}`);
    }
  };

  /** Lets the user choose a custom save folder for received files. */
  const changeDownloadDir = async () => {
    if (!isTauri()) return;
    try {
      const picked = await openDialog({ directory: true, title: "Choose Glide Save Folder" });
      if (!picked || Array.isArray(picked)) return;
      const updated = await invoke<ServerInfo>("set_download_dir", { path: picked });
      setInfo(updated);
      notify(`Save folder updated to ${picked}`);
    } catch (e) {
      notify(`Could not change folder: ${e}`);
    }
  };

  const updateDeviceName = async (name: string) => {
    if (!isTauri()) return;
    try {
      const updated = await invoke<ServerInfo>("set_device_name", { name });
      setInfo(updated);
      notify(`PC name updated to "${updated.device_name}"`);
    } catch (e) {
      notify(`${e}`);
    }
  };

  const removeOutgoing = async (fileId: string) => {
    if (!isTauri()) return;
    setOutgoing(await invoke<OutgoingFile[]>("remove_shared_file", { fileId }));
  };

  const addSentText = (text: string, sender: string) => {
    const clip = { id: globalThis.crypto.randomUUID(), text, sender, timestamp: new Date().toISOString() };
    setTexts((previous) => [clip, ...previous]);
  };

  const sendText = async (text: string) => {
    if (!text.trim()) return;
    if (!isTauri()) {
      setTexts((prev) => [
        { id: String(Date.now()), text: text.trim(), sender: "Windows PC", timestamp: "" },
        ...prev,
      ]);
      return;
    }
    const clip = await invoke<TextClip>("send_text_clip", { text });
    setTexts((previous) => [clip, ...previous]);
    notify("Text sent over Wi-Fi");
  };

  const cancelTransfer = async (transferId: string) => {
    if (!isTauri()) return;
    await invoke("cancel_transfer", { transferId });
    notify("Transfer cancelled");
  };

  const openDownloads = async () => {
    if (!isTauri()) return;
    await invoke("open_downloads_folder");
  };

  const openFile = async (path: string | null) => {
    if (!path || !isTauri()) return;
    try {
      await invoke("open_file", { path });
    } catch (e) {
      notify(`Cannot open file: ${e}`);
    }
  };

  const revealInFolder = async (path: string | null) => {
    if (!path || !isTauri()) return;
    try {
      await invoke("reveal_in_folder", { path });
    } catch (e) {
      notify(`Cannot locate file: ${e}`);
    }
  };

  /** Remove history entries; optionally delete received files from the Glide folder. */
  const deleteTransfers = async (ids: string[], deleteFiles: boolean) => {
    if (ids.length === 0) return;
    if (!isTauri()) {
      setTransfers((prev) => prev.filter((t) => !ids.includes(t.id)));
      return;
    }
    const res = await invoke<DeleteResult>("delete_transfers", { ids, deleteFiles });
    setTransfers(res.transfers);
    if (res.failed_files > 0) {
      notify(`${res.failed_files} file(s) could not be deleted (in use?)`);
    } else if (deleteFiles && res.deleted_files > 0) {
      notify(`Permanently deleted ${res.deleted_files} file${res.deleted_files > 1 ? "s" : ""} from the folder`);
    } else {
      notify("Removed from history");
    }
  };

  const clearHistory = async () => {
    if (!isTauri()) {
      setTransfers([]);
      return;
    }
    setTransfers(await invoke<TransferRecord[]>("clear_history"));
    notify("History cleared");
  };

  return {
    info,
    qrDataUrl,
    peers,
    transfers,
    outgoing,
    texts,
    progress,
    isDragging,
    tunnelBusy,
    toast,
    finishedPopup,
    setFinishedPopup,
    notify,
    cancelTransfer,
    toggleSharing,
    toggleApproval,
    toggleRequirePin,
    toggleSessionLock,
    toggleSingleUseLock,
    switchUniversalMode,
    rotateSession,
    decidePeer,
    removeOutgoing,
    sendText,
    addSentText,
    openDownloads,
    openFile,
    revealInFolder,
    deleteTransfers,
    clearHistory,
    browseFiles,
    browseFolder,
    changeDownloadDir,
    updateDeviceName,
    autoSwitchDrop,
  };
}
