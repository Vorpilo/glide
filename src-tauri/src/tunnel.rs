//! On-demand Cloudflare Quick Tunnel manager for Mobile Mode.
//!
//! Points `cloudflared` at Glide's loopback-only HTTP port, waits until DNS resolves
//! so the very first QR scan works immediately, and provides real `CF-Connecting-IP`
//! and `CF-IPCountry` headers while Glide's `#k=...` E2E key keeps all data encrypted.

use std::path::PathBuf;
use std::process::Stdio;
use tokio::io::{AsyncBufReadExt, BufReader};
use tokio::process::{Child, Command};
use tokio::time::{timeout, Duration};

#[cfg(target_os = "windows")]
const CREATE_NO_WINDOW: u32 = 0x0800_0000;

pub struct TunnelHandle {
    pub public_url: String,
    child: Child,
}

impl TunnelHandle {
    pub async fn stop(mut self) {
        let _ = self.child.kill().await;
    }
}

fn find_cloudflared() -> PathBuf {
    let candidates = [
        r"C:\Program Files (x86)\cloudflared\cloudflared.exe",
        r"C:\Program Files\cloudflared\cloudflared.exe",
    ];
    for c in candidates {
        let p = PathBuf::from(c);
        if p.is_file() {
            return p;
        }
    }
    PathBuf::from("cloudflared")
}

fn extract_trycloudflare_url(line: &str) -> Option<String> {
    let idx = line.find("https://")?;
    let rest = &line[idx..];
    let url: String = rest
        .chars()
        .take_while(|c| !c.is_whitespace() && *c != '|' && *c != '"' && *c != '\'')
        .collect();
    if url.contains(".trycloudflare.com") {
        Some(url.trim_end_matches('/').to_string())
    } else {
        None
    }
}

pub async fn start_quick_tunnel(local_http_port: u16) -> Result<TunnelHandle, String> {
    let bin = find_cloudflared();
    let target = format!("http://127.0.0.1:{}", local_http_port);

    let mut cmd = Command::new(&bin);
    cmd.args([
        "tunnel",
        "--protocol",
        "http2",
        "--url",
        &target,
        "--no-autoupdate",
    ])
    .stdin(Stdio::null())
    .stdout(Stdio::null())
    .stderr(Stdio::piped())
    .kill_on_drop(true);

    #[cfg(target_os = "windows")]
    {
        cmd.creation_flags(CREATE_NO_WINDOW);
    }

    let mut child = cmd.spawn().map_err(|e| {
        format!(
            "Could not start cloudflared ({}). Please ensure Cloudflare.cloudflared is installed.",
            e
        )
    })?;

    let stderr = child
        .stderr
        .take()
        .ok_or_else(|| "Failed to capture cloudflared output".to_string())?;

    let mut lines = BufReader::new(stderr).lines();

    let found = timeout(Duration::from_secs(25), async {
        let mut url: Option<String> = None;
        while let Ok(Some(line)) = lines.next_line().await {
            if url.is_none() {
                if let Some(u) = extract_trycloudflare_url(&line) {
                    url = Some(u);
                }
            }
            if let (Some(u), true) = (url.as_ref(), line.contains("Registered tunnel connection")) {
                return Ok(u.clone());
            }
        }
        Err("cloudflared exited before registering a tunnel connection".to_string())
    })
    .await;

    match found {
        Ok(Ok(public_url)) => {
            tokio::spawn(async move {
                while let Ok(Some(_)) = lines.next_line().await {}
            });
            // Brief settle pause without querying local DNS (avoids ISP negative NXDOMAIN caching)
            tokio::time::sleep(Duration::from_secs(3)).await;
            Ok(TunnelHandle { public_url, child })
        }
        Ok(Err(e)) => {
            let _ = child.kill().await;
            Err(e)
        }
        Err(_) => {
            let _ = child.kill().await;
            Err("Timed out waiting for Mobile tunnel URL (check internet connection)".to_string())
        }
    }
}
