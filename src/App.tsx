import { useEffect, useMemo, useRef, useState } from "react";
import { invoke } from "@tauri-apps/api/core";
import { getCurrentWindow } from "@tauri-apps/api/window";
import { check, type Update } from "@tauri-apps/plugin-updater";
import { relaunch } from "@tauri-apps/plugin-process";
import QRCode from "qrcode";
import {
  AlertTriangle,
  ArrowDownLeft,
  ArrowUpRight,
  Check,
  Copy,
  Eraser,
  ExternalLink,
  FileUp,
  FolderOpen,
  Globe,
  History,
  Info,
  KeyRound,
  Lock,
  MessageSquare,
  Minus,
  RefreshCw,
  Send,
  ShieldAlert,
  ShieldCheck,
  Smartphone,
  Square,
  Trash2,
  Wifi,
  X,
} from "lucide-react";
import { useGlide } from "./hooks/useGlide";
import { useP2P } from "./hooks/useP2P";

function fmtSize(bytes: number): string {
  if (bytes < 1024) return `${bytes} B`;
  if (bytes < 1048576) return `${(bytes / 1024).toFixed(1)} KB`;
  if (bytes < 1073741824) return `${(bytes / 1048576).toFixed(1)} MB`;
  return `${(bytes / 1073741824).toFixed(2)} GB`;
}

function fmtEta(sec: number): string {
  if (!isFinite(sec) || sec < 0) return "--";
  if (sec < 60) return `${Math.ceil(sec)}s`;
  return `${Math.floor(sec / 60)}m ${Math.ceil(sec % 60)}s`;
}

function Checkbox({
  checked,
  indeterminate,
  onChange,
  label,
}: {
  checked: boolean;
  indeterminate?: boolean;
  onChange: () => void;
  label: string;
}) {
  return (
    <label className="check" title={label}>
      <input
        type="checkbox"
        aria-label={label}
        checked={checked}
        ref={(el) => {
          if (el) el.indeterminate = !!indeterminate && !checked;
        }}
        onChange={onChange}
      />
      <span className="box">
        {indeterminate && !checked ? <Minus size={13} strokeWidth={3} /> : <Check size={13} strokeWidth={3} />}
      </span>
    </label>
  );
}

type Confirm = null | { kind: "delete" } | { kind: "clear" };

export default function App() {
  const {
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
  } = useGlide();

  const [tab, setTab] = useState<"drop" | "activity" | "text">("drop");
  const [draftText, setDraftText] = useState("");
  const textSendPending = useRef(false);
  const [pcNameDraft, setPcNameDraft] = useState("");
  const [selected, setSelected] = useState<string[]>([]);
  const [confirm, setConfirm] = useState<Confirm>(null);
  const [showAbout, setShowAbout] = useState(false);
  const [p2pMode, setP2pMode] = useState(true);
  const [p2pQr, setP2pQr] = useState("");
  const [availableUpdate, setAvailableUpdate] = useState<Update | null>(null);
  const [updating, setUpdating] = useState(false);

  const checkForUpdates = async (silent = false) => {
    if (!("__TAURI_INTERNALS__" in window)) return;
    try {
      const upd = await check();
      if (upd) {
        setAvailableUpdate(upd);
        if (!silent) notify(`Update v${upd.version} is available!`);
      } else if (!silent) {
        notify("Glide is up to date!");
      }
    } catch {
      if (!silent) notify("Could not check for updates right now");
    }
  };

  const installUpdate = async () => {
    if (!availableUpdate || updating) return;
    setUpdating(true);
    try {
      await availableUpdate.downloadAndInstall();
      await relaunch();
    } catch (e) {
      notify(`Update failed: ${e}`);
      setUpdating(false);
    }
  };

  useEffect(() => {
    checkForUpdates(true);
  }, []);

  const { p2pUrl, p2pSafetyCode, p2pReady, p2pPending, p2pConnected, decideP2PPeer, sendP2PText } = useP2P(
    p2pMode,
    info?.local_ip ?? "",
    info?.port ?? 0,
    info?.tls ?? false,
    info?.pin ?? "",
    outgoing,
    notify
  );

  useEffect(() => {
    if (!p2pUrl) {
      setP2pQr("");
      return;
    }
    QRCode.toDataURL(p2pUrl, {
      width: 300,
      margin: 1,
      errorCorrectionLevel: "M",
      color: { dark: "#14103a", light: "#ffffff" },
    }).then(setP2pQr);
  }, [p2pUrl]);

  // Drop selections that no longer exist
  useEffect(() => {
    setSelected((prev) => prev.filter((id) => transfers.some((t) => t.id === id)));
  }, [transfers]);

  // Only show the PC Approval banner AFTER the phone has verified the 6-digit PIN
  const pendingPeers = peers.filter((p) => p.status === "pending" && p.pin_verified);
  const approvedPeers = peers.filter((p) => p.status === "approved" && p.online);
  const liveTransfers = Object.values(progress);

  const allSelected = transfers.length > 0 && selected.length === transfers.length;
  const someSelected = selected.length > 0 && !allSelected;

  const selectedRecords = useMemo(
    () => transfers.filter((t) => selected.includes(t.id)),
    [transfers, selected]
  );
  const deletableCount = selectedRecords.filter((t) => t.direction === "incoming").length;
  const keepCount = selectedRecords.length - deletableCount;

  const toggleOne = (id: string) =>
    setSelected((prev) => (prev.includes(id) ? prev.filter((x) => x !== id) : [...prev, id]));
  const toggleAll = () => setSelected(allSelected ? [] : transfers.map((t) => t.id));

  const winAction = async (action: "min" | "max" | "close") => {
    if (!("__TAURI_INTERNALS__" in window)) return;
    const win = getCurrentWindow();
    if (action === "min") await win.minimize();
    if (action === "max") await win.toggleMaximize();
    if (action === "close") await win.close();
  };

  const activeQr = p2pMode ? p2pQr : qrDataUrl;
  const activeUrl = p2pMode ? p2pUrl : info?.url ?? "";
  const totalConnected = approvedPeers.length + p2pConnected.length;

  // Auto-open Send to Phone tab when a file arrives via Windows Right-Click "Send to > Glide"
  useEffect(() => {
    if (autoSwitchDrop > 0) setTab("drop");
  }, [autoSwitchDrop]);

  // Automatically show/hide Windows "Send to > Glide" ONLY while a phone is connected & approved
  useEffect(() => {
    if (!("__TAURI_INTERNALS__" in window) || !info) return;
    invoke("sync_context_menu_live", {
      hasConnectedPhone: totalConnected > 0 && info.sharing_enabled,
    }).catch(() => {});
  }, [totalConnected, info?.sharing_enabled]);

  useEffect(() => {
    if (info?.device_name) setPcNameDraft(info.device_name);
  }, [info?.device_name]);

  const copyLink = async () => {
    if (!activeUrl) return;
    await navigator.clipboard.writeText(activeUrl);
    notify("Private link copied (contains the encryption key — share carefully)");
  };

  const handleSendText = async () => {
    const text = draftText.trim();
    if (!text || textSendPending.current) return;
    if (new TextEncoder().encode(text).length > 20_000) {
      notify("Quick Text messages can be up to 20 KB.");
      return;
    }
    textSendPending.current = true;
    try {
      if (p2pMode) {
        const sender = info?.device_name || "Windows PC";
        const unavailable = sendP2PText(text, sender);
        addSentText(text, sender);
        notify(unavailable ? "Text sent to connected phones. Some phones were unavailable." : "Text sent over Direct P2P");
      } else {
        await sendText(text);
      }
      setDraftText((current) => current === draftText ? "" : current);
    } catch (error) {
      notify(error instanceof Error ? error.message : String(error));
    } finally {
      textSendPending.current = false;
    }
  };

  const runDelete = async (withFiles: boolean) => {
    const ids = [...selected];
    setConfirm(null);
    setSelected([]);
    await deleteTransfers(ids, withFiles);
  };

  const runClear = async () => {
    setConfirm(null);
    setSelected([]);
    await clearHistory();
  };

  return (
    <div className="app-shell">
      <header className="titlebar" data-tauri-drag-region>
        <div className="titlebar-left" data-tauri-drag-region>
          <div className="brand-mark">G</div>
          <span className="brand-name">Glide</span>
          <div
            className={`security-badge ${
              !info?.sharing_enabled ? "paused" : totalConnected > 0 ? "" : "standby"
            }`}
          >
            <span className="pulse-dot" />
            {!info?.sharing_enabled
              ? "Sharing Paused"
              : totalConnected > 0
              ? `E2E Live (${totalConnected} Connected)`
              : "E2E Off • No Phone Connected"}
          </div>
        </div>

        <div className="window-controls">
          <button
            className="win-btn"
            style={{ width: "auto", padding: "0 9px", gap: 5, display: "inline-flex", fontSize: 12, fontWeight: 600 }}
            onClick={() => setShowAbout(true)}
            title="About Glide"
          >
            <Info size={14} /> About
          </button>
          <button className="win-btn" onClick={() => winAction("min")} title="Minimize">
            <Minus size={15} />
          </button>
          <button className="win-btn" onClick={() => winAction("max")} title="Maximize">
            <Square size={12} />
          </button>
          <button className="win-btn close" onClick={() => winAction("close")} title="Close">
            <X size={15} />
          </button>
        </div>
      </header>

      <main className="main-grid">
        {/* ---------------- Left: Mode + QR + security ---------------- */}
        <section className="panel left-panel">
          <div className="tab-group" style={{ width: "100%", display: "grid", gridTemplateColumns: "1fr 1fr" }}>
            <button
              className={`tab ${!p2pMode ? "active" : ""}`}
              style={{ justifyContent: "center" }}
              onClick={() => setP2pMode(false)}
            >
              <Wifi size={14} /> Wi-Fi
            </button>
            <button
              className={`tab ${p2pMode ? "active" : ""}`}
              style={{ justifyContent: "center" }}
              onClick={() => setP2pMode(true)}
            >
              <Globe size={14} /> {p2pMode && !p2pReady ? "Starting P2P..." : "P2P WebRTC"}
            </button>
          </div>

          <div className={`radar-hero ${info?.sharing_enabled ? "" : "paused"}`}>
            <div className="radar-ring r1" />
            <div className="radar-ring r2" />
            <div className="qr-wrap">
              <div className={`qr-frame ${info?.sharing_enabled ? "" : "paused"}`}>
                {activeQr ? (
                  <img src={activeQr} alt="Glide pairing QR code" />
                ) : (
                  <div style={{ width: 160, height: 160 }} />
                )}
              </div>
            </div>
            <div className="scan-caption">
              <h2>{p2pMode ? "Direct P2P WebRTC Ready" : "Scan to Pair on Wi-Fi"}</h2>
              <p>
                {p2pMode
                  ? "Direct device-to-device • Zero tunnel"
                  : info
                  ? `${info.local_ip}:${info.port}`
                  : "Starting local server..."}
              </p>
            </div>
          </div>

          <div className="action-row">
            <button className="btn" onClick={copyLink}>
              <Copy size={14} /> Copy Link
            </button>
            <button className="btn" onClick={rotateSession} title="Generate a new key and revoke all phones">
              <RefreshCw size={14} /> New Key
            </button>
          </div>

          {info?.require_pin && (
            <div className="e2e-box" style={{ borderColor: "rgba(52, 211, 153, 0.4)" }}>
              <div style={{ display: "flex", alignItems: "center", justifyContent: "space-between" }}>
                <b>
                  <KeyRound size={14} color="#34d399" /> 6-Digit Pairing PIN
                </b>
                <button
                  className="btn"
                  style={{ padding: "4px 8px", fontSize: 11 }}
                  onClick={async () => {
                    await navigator.clipboard.writeText(info.pin);
                    notify("6-digit PIN copied");
                  }}
                >
                  <Copy size={11} /> Copy
                </button>
              </div>
              <div className="code" style={{ fontSize: 18, fontWeight: 800, letterSpacing: "0.22em", color: "#34d399" }}>
                {info.pin}
              </div>
              <div className="hint">Required on both Wi-Fi &amp; Mobile before PC Approval appears.</div>
            </div>
          )}

          <div className="e2e-box">
            <b>
              <ShieldCheck size={14} color="#a5b4fc" /> Security code
            </b>
            <div className="code">{(p2pMode ? p2pSafetyCode : info?.safety_code) || "—"}</div>
            <div className="hint">The same code must appear on your phone.</div>
            {info?.tls && !p2pMode && (
              <div className="hint" style={{ marginTop: 8 }}>
                <b style={{ display: "inline", fontSize: 10.5 }}>HTTPS certificate</b> (self-signed) SHA-256:
                <div className="code" style={{ fontSize: 10, wordBreak: "break-all", marginTop: 2 }}>
                  {info.tls_fingerprint}
                </div>
                Your phone shows a warning once — choose <b style={{ display: "inline", fontSize: 10.5 }}>Advanced → Continue</b>.
              </div>
            )}
          </div>

          <div className="shield-box">
            <div className="shield-row">
              <span className="shield-label">
                <ShieldCheck size={14} color="#34d399" /> Sharing Active
              </span>
              <button
                className={`toggle ${info?.sharing_enabled ? "on" : ""}`}
                onClick={toggleSharing}
                aria-label="Toggle sharing"
              />
            </div>
            <div className="shield-row">
              <span className="shield-label">
                <Lock size={14} color="#a5b4fc" /> Require PC Approval
              </span>
              <button
                className={`toggle ${info?.require_approval ? "on" : ""}`}
                onClick={toggleApproval}
                aria-label="Toggle approval gate"
              />
            </div>
            <div className="shield-row">
              <span className="shield-label">
                <KeyRound size={14} color="#fbbf24" /> 6-Digit PIN (Remote)
              </span>
              <button
                className={`toggle ${info?.require_pin ? "on" : ""}`}
                onClick={toggleRequirePin}
                aria-label="Toggle remote PIN"
              />
            </div>
            <div className="shield-row">
              <span className="shield-label">
                <ShieldAlert size={14} color="#fb7185" /> Auto-Lock After 1st Device
              </span>
              <button
                className={`toggle ${info?.single_use_lock ? "on" : ""}`}
                onClick={toggleSingleUseLock}
                aria-label="Toggle single use lock"
              />
            </div>
            <div className="shield-row">
              <span className="shield-label">
                <Lock size={14} color={info?.session_locked ? "#fb7185" : "#94a3b8"} /> Room Locked
              </span>
              <button
                className={`toggle ${info?.session_locked ? "on" : ""}`}
                onClick={toggleSessionLock}
                aria-label="Toggle room lock"
              />
            </div>
            <div className="chips">
              <span className="chip">E2E XSalsa20-Poly1305</span>
              <span className="chip">TLS 1.3</span>
              <span className="chip">Anti-Trespass Lock</span>
              <span className="chip">IP Ban</span>
            </div>
          </div>

          {approvedPeers.length > 0 && (
            <div>
              <div style={{ fontSize: 11, color: "var(--muted)", marginBottom: 6, fontWeight: 700 }}>
                CONNECTED DEVICES
              </div>
              <div className="peer-strip">
                {approvedPeers.map((p) => (
                  <div key={p.id} className="peer-pill">
                    <Smartphone size={13} color="#34d399" />
                    <span>{p.name}</span>
                    <span style={{ color: "var(--muted)", fontSize: 11 }}>
                      {p.ip} • {p.country}
                    </span>
                    <button
                      onClick={() => decidePeer(p.id, false)}
                      title="Kick & ban this IP"
                      style={{
                        border: "none",
                        background: "transparent",
                        color: "var(--danger)",
                        cursor: "pointer",
                        padding: 0,
                        display: "grid",
                        placeItems: "center",
                      }}
                    >
                      <X size={12} />
                    </button>
                  </div>
                ))}
              </div>
            </div>
          )}
        </section>

        {/* ---------------- Right: work area ---------------- */}
        <section className="panel right-panel">
          {availableUpdate && (
            <div className="pending-banner" style={{ borderColor: "rgba(139, 92, 246, 0.55)", background: "linear-gradient(135deg, rgba(99,102,241,.22), rgba(168,85,247,.16))" }}>
              <div>
                <div style={{ fontSize: 13.5, fontWeight: 700 }}>
                  Glide v{availableUpdate.version} Available
                </div>
                <div style={{ fontSize: 11.5, color: "var(--muted)" }}>
                  Cryptographically verified update ready to install
                </div>
              </div>
              <button className="btn btn-primary" disabled={updating} onClick={installUpdate}>
                <RefreshCw size={14} /> {updating ? "Updating..." : "Update & Restart"}
              </button>
            </div>
          )}

          {p2pPending.map((peer) => (
            <div key={peer.id} className="pending-banner">
              <div>
                <div style={{ fontSize: 13.5, fontWeight: 700 }}>Direct P2P Request: {peer.name} ⚡</div>
                <div style={{ fontSize: 11.5, color: "var(--muted)" }}>
                  WebRTC DataChannel • PIN verified
                </div>
              </div>
              <div style={{ display: "flex", gap: 8 }}>
                <button className="btn btn-ok" onClick={() => decideP2PPeer(peer.id, true)}>
                  <Check size={14} /> Approve
                </button>
                <button className="btn btn-danger" onClick={() => decideP2PPeer(peer.id, false)}>
                  <X size={14} /> Deny
                </button>
              </div>
            </div>
          ))}

          {pendingPeers.map((peer) => (
            <div key={peer.id} className="pending-banner">
              <div>
                <div style={{ fontSize: 13.5, fontWeight: 700 }}>
                  New device: {peer.name} {peer.via_tunnel ? "🌐" : "📶"}
                </div>
                <div style={{ fontSize: 11.5, color: "var(--muted)" }}>
                  IP: <strong>{peer.ip}</strong> • {peer.country} • {peer.platform} •{" "}
                  {peer.pin_verified ? "PIN verified" : "Entering PIN..."}
                </div>
              </div>
              <div style={{ display: "flex", gap: 8 }}>
                <button className="btn btn-ok" onClick={() => decidePeer(peer.id, true)}>
                  <Check size={14} /> Approve
                </button>
                <button className="btn btn-danger" onClick={() => decidePeer(peer.id, false)}>
                  <X size={14} /> Deny &amp; Ban IP
                </button>
              </div>
            </div>
          ))}

          {liveTransfers.length > 0 && (
            <div className="xfers">
              {liveTransfers.map((p) => {
                const pct = p.total > 0 ? Math.min(100, (p.transferred / p.total) * 100) : 100;
                const eta = p.speed_bps > 0 ? (p.total - p.transferred) / p.speed_bps : NaN;
                return (
                  <div key={p.id} className={`xfer-card ${p.failed ? "failed" : ""}`}>
                    <div className="xfer-head">
                      <div className="xfer-title">
                        {p.direction === "incoming" ? (
                          <ArrowDownLeft size={16} color="#34d399" />
                        ) : (
                          <ArrowUpRight size={16} color="#a5b4fc" />
                        )}
                        <span className="name">{p.filename}</span>
                        <span style={{ color: "var(--muted)", fontWeight: 500, fontSize: 11.5 }}>
                          {p.direction === "incoming" ? "from" : "to"} {p.peer_name}
                        </span>
                      </div>
                      <div style={{ display: "flex", alignItems: "center", gap: 8 }}>
                        <div className="xfer-pct">{p.failed ? "Failed" : `${Math.floor(pct)}%`}</div>
                        {!p.done && !p.failed && p.direction === "incoming" && (
                          <button
                            className="btn btn-danger"
                            style={{ padding: "4px 8px", fontSize: 11 }}
                            onClick={() => cancelTransfer(p.id)}
                          >
                            <X size={12} /> Cancel
                          </button>
                        )}
                      </div>
                    </div>
                    <div className="bar-bg">
                      <div className="bar-fill" style={{ width: `${pct}%` }} />
                    </div>
                    <div className="xfer-stats">
                      <span>
                        <b>{fmtSize(p.speed_bps)}/s</b> speed
                      </span>
                      <span>
                        {fmtSize(p.transferred)} / {fmtSize(p.total)}
                      </span>
                      <span>
                        ETA <b>{p.done ? "done" : fmtEta(eta)}</b>
                      </span>
                    </div>
                  </div>
                );
              })}
            </div>
          )}

          <div className="tabs">
            <div className="tab-group">
              <button className={`tab ${tab === "drop" ? "active" : ""}`} onClick={() => setTab("drop")}>
                <FileUp size={14} /> Send to Phone
              </button>
              <button className={`tab ${tab === "activity" ? "active" : ""}`} onClick={() => setTab("activity")}>
                <History size={14} /> History ({transfers.length})
              </button>
              <button className={`tab ${tab === "text" ? "active" : ""}`} onClick={() => setTab("text")}>
                <MessageSquare size={14} /> Quick Text
              </button>
            </div>
            <div style={{ display: "flex", gap: 6 }}>
              <button className="btn" onClick={openDownloads} title={`Open ${info?.download_dir ?? "Glide folder"}`}>
                <FolderOpen size={14} /> Open Folder
              </button>
              <button className="btn" onClick={changeDownloadDir} title="Change where received files are saved">
                Change
              </button>
            </div>
          </div>

          <div className="tab-content">
            {tab === "drop" && (
              <>
                <div
                  className={`dropzone ${isDragging ? "dragging" : ""}`}
                  role="button"
                  tabIndex={0}
                  onClick={browseFiles}
                  onKeyDown={(e) => {
                    if (e.key === "Enter" || e.key === " ") browseFiles();
                  }}
                  title="Click to choose files"
                >
                  <div className="drop-icon">
                    <FileUp size={24} />
                  </div>
                  <div style={{ fontSize: 15, fontWeight: 800 }}>
                    {isDragging ? "Release to share with phone" : "Click to choose files, or drag & drop here"}
                  </div>
                  <div style={{ fontSize: 12.5, color: "var(--muted)", marginTop: 4 }}>
                    Files are encrypted end-to-end before they leave this PC.
                  </div>
                  <div style={{ display: "flex", justifyContent: "center", gap: 8, marginTop: 12, flexWrap: "wrap" }}>
                    <button
                      className="btn btn-primary"
                      onClick={(e) => {
                        e.stopPropagation();
                        browseFiles();
                      }}
                    >
                      <FolderOpen size={14} /> Browse files
                    </button>
                    <button
                      className="btn"
                      onClick={(e) => {
                        e.stopPropagation();
                        browseFolder();
                      }}
                    >
                      <FolderOpen size={14} /> Send Folder (ZIP)
                    </button>
                  </div>
                </div>

                {outgoing.length > 0 ? (
                  outgoing.map((f) => (
                    <div key={f.id} className="list-item">
                      <div className="item-main">
                        <div className="item-icon">
                          <ArrowUpRight size={16} />
                        </div>
                        <div style={{ minWidth: 0 }}>
                          <div className="item-title">{f.filename}</div>
                          <div className="item-sub">
                            <span>{fmtSize(f.size)}</span>
                            <span>SHA-256 {f.sha256.slice(0, 10)}</span>
                          </div>
                        </div>
                      </div>
                      <button className="btn btn-danger" onClick={() => removeOutgoing(f.id)} title="Stop sharing (original file is kept)">
                        <X size={13} /> Unshare
                      </button>
                    </div>
                  ))
                ) : (
                  <div className="empty-state">
                    <span>No files queued for your phone yet.</span>
                    <span style={{ fontSize: 11.5 }}>
                      Files from your phone are saved to <strong>Downloads\Glide</strong>.
                    </span>
                  </div>
                )}
              </>
            )}

            {tab === "activity" && (
              <>
                {transfers.length > 0 && (
                  <div className="history-toolbar">
                    <div className="left">
                      <Checkbox
                        checked={allSelected}
                        indeterminate={someSelected}
                        onChange={toggleAll}
                        label="Select all"
                      />
                      <span>
                        {selected.length > 0 ? `${selected.length} selected` : "Select all"}
                      </span>
                    </div>
                    <div className="right">
                      <button
                        className="btn btn-danger"
                        disabled={selected.length === 0}
                        onClick={() => setConfirm({ kind: "delete" })}
                      >
                        <Trash2 size={13} /> Delete selected
                      </button>
                      <button className="btn" onClick={() => setConfirm({ kind: "clear" })}>
                        <Eraser size={13} /> Clear history
                      </button>
                    </div>
                  </div>
                )}

                {transfers.length > 0 ? (
                  transfers.map((tr) => {
                    const isSel = selected.includes(tr.id);
                    return (
                      <div key={tr.id} className={`list-item ${isSel ? "selected" : ""}`}>
                        <div className="item-main">
                          <Checkbox
                            checked={isSel}
                            onChange={() => toggleOne(tr.id)}
                            label={`Select ${tr.filename}`}
                          />
                          <div className={`item-icon ${tr.direction === "incoming" ? "incoming" : ""}`}>
                            {tr.direction === "incoming" ? <ArrowDownLeft size={16} /> : <ArrowUpRight size={16} />}
                          </div>
                          <div style={{ minWidth: 0 }}>
                            <div className="item-title">{tr.filename}</div>
                            <div className="item-sub">
                              <span>{fmtSize(tr.size)}</span>
                              <span>• {tr.direction === "incoming" ? "from" : "to"} {tr.peer_name}</span>
                              <span>• SHA-256 {tr.sha256.slice(0, 8)}</span>
                            </div>
                          </div>
                        </div>
                        <div style={{ display: "flex", alignItems: "center", gap: 6, flexShrink: 0 }}>
                          {tr.saved_path && (
                            <>
                              <button
                                className="btn"
                                style={{ padding: "6px 8px" }}
                                onClick={() => openFile(tr.saved_path)}
                                title="Open / View file"
                              >
                                <ExternalLink size={13} />
                              </button>
                              <button
                                className="btn"
                                style={{ padding: "6px 8px" }}
                                onClick={() => revealInFolder(tr.saved_path)}
                                title="Show in folder"
                              >
                                <FolderOpen size={13} />
                              </button>
                            </>
                          )}
                          <button
                            className="btn btn-danger"
                            style={{ padding: "6px 8px" }}
                            onClick={() => {
                              setSelected([tr.id]);
                              setConfirm({ kind: "delete" });
                            }}
                            title="Delete"
                          >
                            <Trash2 size={13} />
                          </button>
                        </div>
                      </div>
                    );
                  })
                ) : (
                  <div className="empty-state">
                    <History size={26} opacity={0.5} />
                    <span>No transfers yet in this session.</span>
                  </div>
                )}
              </>
            )}

            {tab === "text" && (
              <>
                <div className="text-composer">
                  <input
                    type="text"
                    placeholder="Type or paste a link or note to push to your phone..."
                    value={draftText}
                    onChange={(e) => setDraftText(e.target.value)}
                    onKeyDown={(e) => {
                      if (e.key === "Enter") {
                        e.preventDefault();
                        handleSendText();
                      }
                    }}
                  />
                  <button className="btn btn-primary btn-send" onClick={handleSendText}>
                    <Send size={14} /> Send
                  </button>
                </div>

                {texts.length > 0 ? (
                  texts.map((clip) => (
                    <div key={clip.id} className="list-item">
                      <div style={{ minWidth: 0, flex: 1 }}>
                        <div className="item-title" style={{ whiteSpace: "pre-wrap" }}>
                          {clip.text}
                        </div>
                        {clip.link_risk === "danger" && (
                          <div style={{ fontSize: 11.5, color: "var(--danger)", fontWeight: 700, marginTop: 4 }}>
                            ⚠️ Danger: {clip.link_reason || "High-risk phishing/malware link"}
                          </div>
                        )}
                        {clip.link_risk === "suspicious" && (
                          <div style={{ fontSize: 11.5, color: "var(--warn)", fontWeight: 700, marginTop: 4 }}>
                            ⚠️ Caution: {clip.link_reason || "Suspicious link"}
                          </div>
                        )}
                        {clip.link_risk === "safe" && (
                          <div style={{ fontSize: 11.5, color: "var(--ok)", fontWeight: 700, marginTop: 4 }}>
                            ✓ Safe HTTPS Link
                          </div>
                        )}
                        <div className="item-sub">From {clip.sender}</div>
                      </div>
                      <button
                        className="btn"
                        onClick={async () => {
                          await navigator.clipboard.writeText(clip.text);
                          notify("Copied to clipboard");
                        }}
                      >
                        <Copy size={13} /> Copy
                      </button>
                    </div>
                  ))
                ) : (
                  <div className="empty-state">
                    <MessageSquare size={26} opacity={0.5} />
                    <span>Encrypted two-way links & notes appear here.</span>
                  </div>
                )}
              </>
            )}
          </div>
        </section>
      </main>

      {/* ---------------- Delete confirmation (warning) ---------------- */}
      {confirm?.kind === "delete" && (
        <div className="modal-overlay" onClick={() => setConfirm(null)}>
          <div className="modal" onClick={(e) => e.stopPropagation()} role="alertdialog" aria-modal="true">
            <div className="modal-head">
              <div className="modal-ico">
                <AlertTriangle size={24} />
              </div>
              <h3>Delete {selected.length} item{selected.length > 1 ? "s" : ""}?</h3>
            </div>

            {deletableCount > 0 ? (
              <>
                <p>
                  <strong style={{ color: "#fda4af" }}>Warning:</strong> {deletableCount} received file
                  {deletableCount > 1 ? "s" : ""} will be <strong>permanently deleted from your system folder</strong>{" "}
                  — not just from this list. This cannot be undone.
                </p>
                <div className="path">{info?.download_dir}</div>
              </>
            ) : (
              <p>These items will be removed from the history list.</p>
            )}

            {keepCount > 0 && (
              <div className="note">
                {keepCount} item{keepCount > 1 ? "s" : ""} you sent from your PC will only be removed from history —
                your original file{keepCount > 1 ? "s are" : " is"} never deleted.
              </div>
            )}

            <div className="modal-actions">
              <button className="btn" onClick={() => setConfirm(null)}>
                Cancel
              </button>
              <button className="btn" onClick={() => runDelete(false)}>
                History only
              </button>
              {deletableCount > 0 && (
                <button className="btn btn-solid-danger" onClick={() => runDelete(true)}>
                  <Trash2 size={14} /> Delete {deletableCount} file{deletableCount > 1 ? "s" : ""} permanently
                </button>
              )}
            </div>
          </div>
        </div>
      )}

      {/* ---------------- Clear history confirmation ---------------- */}
      {confirm?.kind === "clear" && (
        <div className="modal-overlay" onClick={() => setConfirm(null)}>
          <div className="modal neutral" onClick={(e) => e.stopPropagation()} role="alertdialog" aria-modal="true">
            <div className="modal-head">
              <div className="modal-ico">
                <Eraser size={22} />
              </div>
              <h3>Clear all history?</h3>
            </div>
            <p>
              This empties the history list ({transfers.length} entr{transfers.length === 1 ? "y" : "ies"}). Files already
              saved in your folder are <strong>kept</strong>. To also remove files, select them and use{" "}
              <strong>Delete selected</strong>.
            </p>
            <div className="modal-actions">
              <button className="btn" onClick={() => setConfirm(null)}>
                Cancel
              </button>
              <button className="btn btn-primary" onClick={runClear}>
                Clear history
              </button>
            </div>
          </div>
        </div>
      )}

      {/* ---------------- About Modal ---------------- */}
      {showAbout && (
        <div className="modal-overlay" onClick={() => setShowAbout(false)}>
          <div className="modal neutral" onClick={(e) => e.stopPropagation()} role="dialog" aria-modal="true">
            <div className="modal-head">
              <div className="brand-mark" style={{ width: 42, height: 42, fontSize: 20, borderRadius: 12 }}>
                G
              </div>
              <div>
                <h3>Glide <span style={{ fontSize: 12, color: "var(--muted)", fontWeight: 600 }}>v1.0.0</span></h3>
                <div style={{ fontSize: 12, color: "#c4b5fd", marginTop: 2 }}>Built by Vorpilo</div>
              </div>
            </div>
            <p>
              Instant, end-to-end encrypted file &amp; text transfer between Windows and any phone over Wi-Fi or Mobile Data.
            </p>
            <div className="note" style={{ display: "flex", flexDirection: "column", gap: 4 }}>
              <div><strong>Encryption:</strong> XSalsa20-Poly1305 (256-bit E2E) + TLS 1.3</div>
              <div><strong>Protection:</strong> 6-Digit PIN Gate • PC Approval • Auto-Lock • URL Scanner</div>
              <div><strong>Privacy:</strong> 100% Local-First • Zero Cloud Storage • Unlimited File Size</div>
              <div><strong>Engine:</strong> Rust + Tauri v2</div>
            </div>
            <div style={{ display: "flex", gap: 8, marginTop: 12, alignItems: "center" }}>
              <input
                type="text"
                value={pcNameDraft}
                onChange={(e) => setPcNameDraft(e.target.value)}
                placeholder="Custom PC Name (e.g. Vorpilo's Laptop)"
                style={{
                  flex: 1,
                  height: 36,
                  background: "rgba(10, 9, 30, 0.8)",
                  border: "1px solid var(--border)",
                  borderRadius: 10,
                  color: "var(--text)",
                  padding: "0 10px",
                  fontSize: 12.5,
                  outline: "none",
                  userSelect: "text",
                }}
              />
              <button className="btn" style={{ height: 36 }} onClick={() => updateDeviceName(pcNameDraft)}>
                Save Name
              </button>
            </div>
            <div className="modal-actions">
              <button className="btn" onClick={() => checkForUpdates(false)}>
                <RefreshCw size={14} /> Check for Updates
              </button>
              <button className="btn btn-primary" onClick={() => setShowAbout(false)}>
                Close
              </button>
            </div>
          </div>
        </div>
      )}

      {/* ---------------- Transfer Finished Popup ---------------- */}
      {finishedPopup && (
        <div className="modal-overlay" onClick={() => setFinishedPopup(null)}>
          <div className="modal neutral" onClick={(e) => e.stopPropagation()} role="dialog" aria-modal="true" style={{ maxWidth: 380, textAlign: "center" }}>
            <div style={{ width: 52, height: 52, margin: "0 auto 12px", borderRadius: "50%", background: "rgba(52, 211, 153, 0.16)", border: "2px solid var(--ok)", display: "grid", placeItems: "center", color: "var(--ok)" }}>
              <Check size={26} strokeWidth={3} />
            </div>
            <h3 style={{ color: "var(--ok)" }}>Upload Finished!</h3>
            <p style={{ marginTop: 6 }}>{finishedPopup}</p>
            <div className="modal-actions" style={{ justifyContent: "center" }}>
              <button className="btn btn-primary" onClick={() => setFinishedPopup(null)} style={{ minWidth: 110 }}>
                OK
              </button>
            </div>
          </div>
        </div>
      )}

      {toast && <div className="toast">{toast}</div>}
    </div>
  );
}
