//! SSRF guards and safe HTTPS APK/repository downloader.

use futures_util::StreamExt;
use reqwest::dns::{Name, Resolve, Resolving};
use reqwest::header::{self, HeaderMap};
use reqwest::redirect::Policy;
use std::io;
use std::net::{IpAddr, Ipv4Addr, Ipv6Addr, SocketAddr};
use std::path::Path;
use std::sync::Arc;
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
    o[0] == 0
        || ip.is_loopback()
        || ip.is_private()
        || ip.is_link_local()
        || ip.is_multicast()
        || ip.is_broadcast()
        || ip.is_documentation()
        || (o[0] == 100 && (o[1] & 0b1100_0000) == 64) // CGNAT 100.64.0.0/10
        || (o[0] == 192 && o[1] == 0 && o[2] == 0)
        || (o[0] == 192 && o[1] == 88 && o[2] == 99)
        || (o[0] == 198 && (o[1] == 18 || o[1] == 19))
        || o[0] >= 240
}

fn is_blocked_v6(ip: Ipv6Addr) -> bool {
    if let Some(v4) = ip.to_ipv4_mapped() {
        return is_blocked_v4(v4);
    }
    let segs = ip.segments();
    (segs[0] & 0xe000) != 0x2000 // Outside global unicast 2000::/3.
        || (segs[0] == 0x2001 && (segs[1] < 0x0200 || segs[1] == 0x0db8))
        || segs[0] == 0x2002 // 6to4.
        || (segs[0] == 0x3fff && segs[1] < 0x1000) // Documentation.
}

/// Validates an HTTPS URL (no credentials, no localhost/.local, no private/loopback IP literal).
pub fn validate_https_url(raw: &str) -> Result<Url, String> {
    let parsed = Url::parse(raw).map_err(|_| "The URL must be a valid https URL".to_string())?;
    validate_https_target(&parsed)?;
    Ok(parsed)
}

fn validate_https_target(parsed: &Url) -> Result<(), String> {
    if !parsed.scheme().eq_ignore_ascii_case("https") {
        return Err("The URL must come from an https URL".to_string());
    }
    if !parsed.username().is_empty() || parsed.password().is_some() {
        return Err("The URL must not contain credentials".to_string());
    }
    let allowed = match parsed.host() {
        None => return Err("The URL must have a host".to_string()),
        Some(url::Host::Domain(host)) => is_public_name(host),
        Some(url::Host::Ipv4(ip)) => !is_blocked_v4(ip),
        Some(url::Host::Ipv6(ip)) => !is_blocked_ip(IpAddr::V6(ip)),
    };
    if !allowed {
        return Err("The URL host is not allowed".to_string());
    }
    Ok(())
}

fn is_public_name(host: &str) -> bool {
    let host = host.trim_end_matches('.').to_ascii_lowercase();
    !host.is_empty()
        && host != "localhost"
        && !host.ends_with(".localhost")
        && !host.ends_with(".local")
}

pub(crate) fn public_addresses(
    resolved: impl IntoIterator<Item = SocketAddr>,
) -> io::Result<Vec<SocketAddr>> {
    let addresses: Vec<_> = resolved.into_iter().collect();
    if addresses.is_empty() {
        return Err(io::Error::new(
            io::ErrorKind::NotFound,
            "Host did not resolve",
        ));
    }
    if addresses.iter().any(|address| is_blocked_ip(address.ip())) {
        return Err(io::Error::new(
            io::ErrorKind::PermissionDenied,
            "The URL host is not allowed",
        ));
    }
    Ok(addresses)
}

struct PublicResolver;

impl Resolve for PublicResolver {
    fn resolve(&self, name: Name) -> Resolving {
        Box::pin(async move {
            let host = name.as_str();
            if !is_public_name(host) {
                return Err(io::Error::new(
                    io::ErrorKind::PermissionDenied,
                    "The URL host is not allowed",
                )
                .into());
            }
            // These addresses are used by the connector itself. No separate DNS lookup
            // occurs between checking an address and connecting to it.
            let addresses = public_addresses(tokio::net::lookup_host((host, 0)).await?)?;
            Ok(Box::new(addresses.into_iter()) as reqwest::dns::Addrs)
        })
    }
}

#[derive(Clone)]
pub struct PublicHttpsClient(reqwest::Client);

pub fn build_no_redirect_client() -> PublicHttpsClient {
    PublicHttpsClient(
        reqwest::Client::builder()
            .https_only(true)
            .no_proxy()
            .referer(false)
            .redirect(Policy::none())
            .dns_resolver(Arc::new(PublicResolver))
            .connect_timeout(Duration::from_secs(20))
            .timeout(Duration::from_secs(120))
            .user_agent(format!("ProMa-Engines/{}", env!("CARGO_PKG_VERSION")))
            .build()
            .expect("build guarded HTTPS client"),
    )
}

pub(crate) fn redirect_target(previous: &Url, location: &str) -> Result<Url, String> {
    let next = previous
        .join(location)
        .map_err(|_| "Invalid redirect URI".to_string())?;
    validate_https_target(&next)?;
    Ok(next)
}

impl PublicHttpsClient {
    pub(crate) async fn get(
        &self,
        url: &str,
        headers_for: impl Fn(&Url) -> HeaderMap,
    ) -> Result<reqwest::Response, String> {
        let mut current = validate_https_url(url)?;
        for hop in 0..=MAX_REDIRECTS {
            let headers = headers_for(&current);
            let response = self
                .0
                .get(current.clone())
                .headers(headers)
                .send()
                .await
                .map_err(|error| error.without_url().to_string())?;
            let status = response.status().as_u16();
            if !matches!(status, 301 | 302 | 303 | 307 | 308) {
                return Ok(response);
            }
            if hop == MAX_REDIRECTS {
                break;
            }
            let location = response
                .headers()
                .get(header::LOCATION)
                .and_then(|value| value.to_str().ok())
                .ok_or_else(|| format!("Redirect {status} missing Location header"))?;
            current = redirect_target(&current, location)?;
        }
        Err("Too many redirects".to_string())
    }
}

/// Downloads an HTTPS APK to `target`, validating SSRF on every redirect hop and enforcing `MAX_APK_BYTES`.
pub async fn download_apk_safely(
    client: &PublicHttpsClient,
    initial_url: &str,
    target: &Path,
) -> Result<u64, String> {
    let response = client
        .get(initial_url, |_| HeaderMap::new())
        .await
        .map_err(|e| format!("APK download failed: {e}"))?;
    let status = response.status().as_u16();
    if status != 200 {
        return Err(format!("The APK download answered {status}"));
    }
    if response
        .content_length()
        .is_some_and(|len| len > MAX_APK_BYTES)
    {
        return Err("The APK is larger than 50 MB".to_string());
    }
    let mut file = tokio::fs::File::create(target)
        .await
        .map_err(|e| format!("Failed creating temp APK: {e}"))?;
    let mut stream = response.bytes_stream();
    let mut total: u64 = 0;
    while let Some(chunk) = stream.next().await {
        let bytes = chunk.map_err(|e| format!("Error reading APK stream: {}", e.without_url()))?;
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
    Ok(total)
}

/// Fetches a small JSON document (e.g., Tachiyomi/Keiyoushi `index.min.json`) with SSRF checks.
pub async fn fetch_https_json(
    client: &PublicHttpsClient,
    initial_url: &str,
    max_bytes: usize,
) -> Result<serde_json::Value, String> {
    let mut response = client
        .get(initial_url, |_| HeaderMap::new())
        .await
        .map_err(|e| format!("Repository fetch failed: {e}"))?;
    let status = response.status().as_u16();
    if status != 200 {
        return Err(format!("Repository answered HTTP {status}"));
    }
    if response
        .content_length()
        .is_some_and(|len| len > max_bytes as u64)
    {
        return Err("Repository index exceeds size limit".to_string());
    }
    let mut bytes = Vec::new();
    while let Some(chunk) = response
        .chunk()
        .await
        .map_err(|e| format!("Failed reading repository body: {}", e.without_url()))?
    {
        if chunk.len() > max_bytes - bytes.len() {
            return Err("Repository index exceeds size limit".to_string());
        }
        bytes.extend_from_slice(&chunk);
    }
    serde_json::from_slice(&bytes).map_err(|e| format!("Invalid repository JSON: {e}"))
}
