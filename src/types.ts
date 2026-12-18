export interface ServerInfo {
  local_ip: string;
  port: number;
  url: string;
  local_url: string;
  universal_url: string | null;
  universal_mode: boolean;
  token: string;
  pin: string;
  safety_code: string;
  tls: boolean;
  tls_fingerprint: string;
  sharing_enabled: boolean;
  require_approval: boolean;
  require_pin: boolean;
  session_locked: boolean;
  single_use_lock: boolean;
  device_name: string;
  download_dir: string;
}

export interface PeerDevice {
  id: string;
  ip: string;
  country: string;
  via_tunnel: boolean;
  name: string;
  platform: string;
  pin_verified: boolean;
  online: boolean;
  status: "pending" | "approved" | "denied";
  connected_at: string;
}

export interface TransferRecord {
  id: string;
  filename: string;
  size: number;
  direction: "incoming" | "outgoing";
  peer_name: string;
  sha256: string;
  saved_path: string | null;
  timestamp: string;
}

export interface OutgoingFile {
  id: string;
  filename: string;
  size: number;
  path: string;
  sha256: string;
  added_at: string;
}

export interface TextClip {
  id: string;
  text: string;
  sender: string;
  timestamp: string;
  link_risk?: "none" | "safe" | "suspicious" | "danger" | string;
  link_reason?: string | null;
}

export interface ProgressEvent {
  id: string;
  filename: string;
  direction: "incoming" | "outgoing";
  transferred: number;
  total: number;
  speed_bps: number;
  done: boolean;
  failed: boolean;
  peer_name: string;
}

export interface DeleteResult {
  transfers: TransferRecord[];
  deleted_files: number;
  failed_files: number;
}
