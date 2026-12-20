//! SSRF guards and safe HTTPS APK/repository downloader.

use futures_util::StreamExt;
use reqwest::redirect::Policy;
use std::net::{IpAddr, Ipv4Addr, Ipv6Addr};
use std::path::Path;
use std::time::Duration;
use tokio::io::AsyncWriteExt;
use url::Url;

pub const MAX_APK_BYTES: u64 = 50 * 1024 * 1024;
pub const MAX_REDIRECTS: usize = 5;

pub fn is_blocked_ip(ip: IpAddr) -> bool {
    match ip {
        IpAddr::V4(v4) => is_blocked_v4(v4),
        IpAddr::V6(v6) => is_blocked_v6(v6),
    }
}

fn is_blocked_v4(ip: Ipv4Addr) -> bool {
    let o = ip.octets();
    ip.is_loopback()
        || ip.is_private()
        || ip.is_link_local()
        || ip.is_multicast()
        || ip.is_broadcast()
        || ip.is_unspecified()
        || (o[0] == 100 && (o[1] & 0b1100_0000) == 64) // CGNAT 100.64.0.0/10
        || (o[0] == 192 && o[1] == 0 && o[2] == 0)
        || (o[0] == 198 && (o[1] == 18 || o[1] == 19))
        || o[0] >= 240
}

fn is_blocked_v6(ip: Ipv6Addr) -> bool {
    if let Some(v4) = ip.to_ipv4_mapped() {
        return is_blocked_v4(v4);
    }
    let segs = ip.segments();
    ip.is_loopback()
        || ip.is_unspecified()
        || ip.is_multicast()
        || (segs[0] & 0xfe00) == 0xfc00 // fc00::/7 ULA
        || (segs[0] & 0xffc0) == 0xfe80 // fe80::/10 link-local
}

/// Validates an HTTPS URL (no credentials, no localhost/.local, no private/loopback IP literal).
pub fn validate_https_url(raw: &str) -> Result<Url, String> {
    let parsed = Url::parse(raw).map_err(|_| "The URL must be a valid https URL".to_string())?;
    if !parsed.scheme().eq_ignore_ascii_case("https") {
        return Err("The URL must come from an https URL".to_string());
    }
    if !parsed.username().is_empty() || parsed.password().is_some() {
        return Err("The URL must not contain credentials".to_string());
    }
    let host = parsed
        .host_str()
        .filter(|h| !h.is_empty())
        .ok_or_else(|| "The URL must have a host".to_string())?;
    let lower = host.to_ascii_lowercase();
    if lower == "localhost" || lower.ends_with(".localhost") || lower.ends_with(".local") {
        return Err("The URL host is not allowed".to_string());
    }
    let bare = lower.trim_start_matches('[').trim_end_matches(']');
    if let Ok(ip) = bare.parse::<IpAddr>() {
        if is_blocked_ip(ip) {
            return Err("The URL host is not allowed".to_string());
        }
    }
    Ok(parsed)
}

/// Resolves DNS and rejects any host resolving to loopback/private/link-local addresses.
pub async fn require_public_host(url: &Url) -> Result<(), String> {
    let host = url
        .host_str()
        .ok_or_else(|| "URL missing host".to_string())?
        .trim_start_matches('[')
        .trim_end_matches(']');
    if let Ok(ip) = host.parse::<IpAddr>() {
        if is_blocked_ip(ip) {
            return Err("The URL host is not allowed".to_string());
        }
        return Ok(());
    }
    let port = url.port_or_known_default().unwrap_or(443);
    let addrs = tokio::net::lookup_host((host, port))
        .await
        .map_err(|_| format!("Could not resolve {host}"))?;
    let mut saw_any = false;
    for addr in addrs {
        saw_any = true;
        if is_blocked_ip(addr.ip()) {
            return Err("The URL host is not allowed".to_string());
        }
    }
    if !saw_any {
        return Err(format!("Could not resolve {host}"));
    }
    Ok(())
}

pub fn build_no_redirect_client() -> reqwest::Client {
    reqwest::Client::builder()
        .redirect(Policy::none())
        .connect_timeout(Duration::from_secs(20))
        .timeout(Duration::from_secs(120))
        .user_agent(format!("projektmanga-anime-engine/{}", env!("CARGO_PKG_VERSION")))
        .build()
        .expect("build reqwest client")
}

/// Downloads an HTTPS APK to `target`, validating SSRF on every redirect hop and enforcing `MAX_APK_BYTES`.
pub async fn download_apk_safely(
    client: &reqwest::Client,
    initial_url: &str,
    target: &Path,
) -> Result<u64, String> {
    let mut current = validate_https_url(initial_url)?;
    for _hop in 0..=MAX_REDIRECTS {
        require_public_host(&current).await?;
        let resp = client
            .get(current.clone())
            .send()
            .await
            .map_err(|e| format!("APK download failed: {e}"))?;
        let status = resp.status().as_u16();
        if matches!(status, 301 | 302 | 303 | 307 | 308) {
            let loc = resp
                .headers()
                .get(reqwest::header::LOCATION)
                .and_then(|v| v.to_str().ok())
                .ok_or_else(|| format!("Redirect response {status} missing Location header"))?;
            let next = current
                .join(loc)
                .map_err(|_| "Invalid redirect URI".to_string())?;
            current = validate_https_url(next.as_str())?;
            continue;
        }
        if status != 200 {
            return Err(format!("The APK download answered {status}"));
        }
        if let Some(len) = resp.content_length() {
            if len > MAX_APK_BYTES {
                return Err("The APK is larger than 50 MB".to_string());
            }
        }
        let mut file = tokio::fs::File::create(target)
            .await
            .map_err(|e| format!("Failed creating temp APK: {e}"))?;
        let mut stream = resp.bytes_stream();
        let mut total: u64 = 0;
        while let Some(chunk) = stream.next().await {
            let bytes = chunk.map_err(|e| format!("Error reading APK stream: {e}"))?;
            total += bytes.len() as u64;
            if total > MAX_APK_BYTES {
                return Err("The APK is larger than 50 MB".to_string());
            }
            file.write_all(&bytes)
                .await
                .map_err(|e| format!("Failed writing APK: {e}"))?;
        }
        file.flush()
            .await
            .map_err(|e| format!("Failed flushing APK: {e}"))?;
        if total == 0 {
            return Err("The downloaded APK was empty".to_string());
        }
        return Ok(total);
    }
    Err("Too many redirects while downloading APK".to_string())
}

/// Fetches a small JSON document (e.g., Tachiyomi/Keiyoushi `index.min.json`) with SSRF checks.
pub async fn fetch_https_json(
    client: &reqwest::Client,
    initial_url: &str,
    max_bytes: usize,
) -> Result<serde_json::Value, String> {
    let mut current = validate_https_url(initial_url)?;
    for _hop in 0..=MAX_REDIRECTS {
        require_public_host(&current).await?;
        let resp = client
            .get(current.clone())
            .send()
            .await
            .map_err(|e| format!("Repository fetch failed: {e}"))?;
        let status = resp.status().as_u16();
        if matches!(status, 301 | 302 | 303 | 307 | 308) {
            let loc = resp
                .headers()
                .get(reqwest::header::LOCATION)
                .and_then(|v| v.to_str().ok())
                .ok_or_else(|| format!("Redirect {status} missing Location"))?;
            let next = current
                .join(loc)
                .map_err(|_| "Invalid redirect URI".to_string())?;
            current = validate_https_url(next.as_str())?;
            continue;
        }
        if status != 200 {
            return Err(format!("Repository answered HTTP {status}"));
        }
        let bytes = resp
            .bytes()
            .await
            .map_err(|e| format!("Failed reading repository body: {e}"))?;
        if bytes.len() > max_bytes {
            return Err("Repository index exceeds size limit".to_string());
        }
        return serde_json::from_slice(&bytes)
            .map_err(|e| format!("Invalid repository JSON: {e}"));
    }
    Err("Too many redirects fetching repository".to_string())
}
