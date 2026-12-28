use std::net::{IpAddr, Ipv4Addr, Ipv6Addr};
use url::Url;

pub(super) fn is_loopback_host(host: &str) -> bool {
    matches!(host, "127.0.0.1" | "localhost" | "::1" | "[::1]")
}

pub(super) fn validate_oauth_url(raw: &str, label: &str) -> Result<Url, String> {
    let trimmed = raw.trim();
    let parsed = Url::parse(trimmed).map_err(|_| format!("Invalid {label} URL"))?;
    if !parsed.username().is_empty() || parsed.password().is_some() {
        return Err(format!("{label} URL must not contain embedded credentials"));
    }
    if parsed.fragment().is_some() {
        return Err(format!("{label} URL must not contain a fragment"));
    }
    let host = parsed
        .host_str()
        .ok_or_else(|| format!("{label} URL is missing a host"))?;
    match parsed.scheme() {
        "https" => Ok(parsed),
        "http" if is_loopback_host(host) => Ok(parsed),
        _ => Err(format!(
            "{label} URL must use HTTPS (or loopback HTTP for local development)"
        )),
    }
}

pub(super) fn canonical_origin(url: &Url) -> Result<String, String> {
    let host = url.host_str().ok_or_else(|| "URL missing host".to_owned())?;
    let host_part = if host.contains(':') && !host.starts_with('[') {
        format!("[{host}]")
    } else {
        host.to_owned()
    };
    match url.port() {
        Some(port) => Ok(format!("{}://{}:{port}", url.scheme(), host_part)),
        None => Ok(format!("{}://{}", url.scheme(), host_part)),
    }
}

pub(super) fn is_forbidden_ipv4(ip: Ipv4Addr) -> bool {
    let octets = ip.octets();
    let is_cgnat = octets[0] == 100 && (octets[1] & 0xc0) == 64;
    let is_current_net = octets[0] == 0;
    ip.is_loopback()
        || ip.is_private()
        || ip.is_link_local()
        || ip.is_broadcast()
        || ip.is_unspecified()
        || ip.is_multicast()
        || ip.is_documentation()
        || is_cgnat
        || is_current_net
}

pub(super) fn is_forbidden_ipv6(ip: Ipv6Addr) -> bool {
    if let Some(mapped) = ip.to_ipv4_mapped() {
        return is_forbidden_ipv4(mapped);
    }
    let seg0 = ip.segments()[0];
    let is_unique_local = (seg0 & 0xfe00) == 0xfc00;
    let is_link_local = (seg0 & 0xffc0) == 0xfe80;
    ip.is_loopback()
        || ip.is_unspecified()
        || ip.is_multicast()
        || is_unique_local
        || is_link_local
}

pub(super) fn is_forbidden_remote_ip(ip: IpAddr) -> bool {
    match ip {
        IpAddr::V4(v4) => is_forbidden_ipv4(v4),
        IpAddr::V6(v6) => is_forbidden_ipv6(v6),
    }
}

/// Ensures an outbound OAuth URL does not resolve to private, loopback, link-local,
/// or CGNAT addresses unless the caller explicitly targeted a literal loopback host.
pub(super) async fn ensure_url_network_safe(url: &Url, label: &str) -> Result<(), String> {
    let host = url
        .host_str()
        .ok_or_else(|| format!("{label} URL is missing a host"))?;
    if is_loopback_host(host) {
        return Ok(());
    }
    let stripped = host.trim_start_matches('[').trim_end_matches(']');
    if let Ok(literal_ip) = stripped.parse::<IpAddr>() {
        if is_forbidden_remote_ip(literal_ip) {
            return Err(format!("{label} URL targets a blocked private or local IP"));
        }
        return Ok(());
    }
    let port = url.port_or_known_default().unwrap_or(443);
    let resolved = tokio::net::lookup_host((stripped, port))
        .await
        .map_err(|e| format!("Failed resolving {label} host: {e}"))?;
    let mut count = 0usize;
    for addr in resolved {
        count += 1;
        if is_forbidden_remote_ip(addr.ip()) {
            return Err(format!(
                "{label} URL resolved to a blocked private or loopback IP"
            ));
        }
    }
    if count == 0 {
        return Err(format!("{label} host resolved to no IP addresses"));
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn validates_https_and_loopback_urls_only() {
        assert!(validate_oauth_url("https://mcp.example.com/v1", "server").is_ok());
        assert!(validate_oauth_url("http://127.0.0.1:8787/mcp", "server").is_ok());
        assert!(validate_oauth_url("http://localhost:3000/mcp", "server").is_ok());
        assert!(validate_oauth_url("http://mcp.example.com/v1", "server").is_err());
        assert!(validate_oauth_url("https://user:pass@mcp.example.com/v1", "server").is_err());
        assert!(validate_oauth_url("https://mcp.example.com/v1#frag", "server").is_err());
    }

    #[test]
    fn blocks_private_loopback_link_local_cgnat_and_mapped_ipv6() {
        assert!(is_forbidden_remote_ip("127.0.0.1".parse().unwrap()));
        assert!(is_forbidden_remote_ip("10.0.0.5".parse().unwrap()));
        assert!(is_forbidden_remote_ip("172.16.1.1".parse().unwrap()));
        assert!(is_forbidden_remote_ip("192.168.1.10".parse().unwrap()));
        assert!(is_forbidden_remote_ip("169.254.169.254".parse().unwrap()));
        assert!(is_forbidden_remote_ip("100.64.0.1".parse().unwrap()));
        assert!(is_forbidden_remote_ip("::1".parse().unwrap()));
        assert!(is_forbidden_remote_ip("fc00::1".parse().unwrap()));
        assert!(is_forbidden_remote_ip("fe80::1".parse().unwrap()));
        assert!(is_forbidden_remote_ip("::ffff:127.0.0.1".parse().unwrap()));
        assert!(is_forbidden_remote_ip("::ffff:169.254.169.254".parse().unwrap()));

        assert!(!is_forbidden_remote_ip("8.8.8.8".parse().unwrap()));
        assert!(!is_forbidden_remote_ip("2606:4700:4700::1111".parse().unwrap()));
    }
}
