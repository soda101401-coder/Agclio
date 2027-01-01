//! The local bridge owns one Video Studio transport for its lifetime. Each
//! native adapter maps this endpoint into its own MCP wire format.
use crate::auth::Auth;
use crate::session_runtime::{shared_mcp_native::{http_server, VIDEO_BUILTIN_ID}, types::ProviderId};
use serde_json::{Value, json};
use std::net::SocketAddr;

pub(crate) const NAME: &str = "agclio-video";
pub(crate) const NOVEL_NAME: &str = "agclio-novel-memory";
const PATH: &str = "/api/mcp/video";
const NOVEL_PATH: &str = "/api/mcp/novel-memory";

#[derive(Clone)]
pub(crate) struct VideoMcp {
    pub(crate) url: String,
    pub(crate) header: String,
}

impl VideoMcp {
    pub(crate) fn local(listener: SocketAddr, auth: &Auth) -> Option<Self> {
        (listener.ip().is_loopback() && listener.port() != 0).then(|| Self {
            url: format!("http://{listener}{PATH}"),
            header: auth.header_name().as_str().to_owned(),
        })
    }

    pub(crate) fn merge_acp(&self, existing: Vec<Value>, caps: u8) -> Vec<Value> {
        // This endpoint implements Streamable HTTP, never the SSE fallback.
        if caps & 2 == 0 { return existing; }
        let definition = json!({"id": VIDEO_BUILTIN_ID, "name": NAME, "url": self.url,
            "headers": {(self.header.as_str()): "1"}});
        crate::services::shared_mcp::merge_acp_servers(existing, &[definition], caps)
    }

    // Only refresh our own previous loopback transport. User and project
    // definitions, explicit disables and native tool filters take precedence.
    pub(crate) fn transport(&self, servers: &Value, provider: ProviderId) -> Option<Value> {
        self.transport_at(servers, provider, NAME, PATH, &self.url)
    }

    // Novel is served by the same authenticated Rust listener. A role-locked
    // native workflow has an additional header and is never rotated/replaced
    // by this public global endpoint.
    pub(crate) fn novel_transport(&self, servers: &Value, provider: ProviderId) -> Option<Value> {
        let url = format!("{}{}", self.url.strip_suffix(PATH)?, NOVEL_PATH);
        self.transport_at(servers, provider, NOVEL_NAME, NOVEL_PATH, &url)
    }

    /// Build a role-locked novel-memory MCP transport carrying `x-agclio-novel-role`.
    /// Used when launching role-scoped writing/review/keeper sessions so ACLs and POV
    /// isolation are enforced by the local bridge rather than trusting model arguments.
    pub(crate) fn role_locked_novel_transport(&self, provider: ProviderId, role: &str) -> Option<Value> {
        let role = role.trim();
        if role.is_empty() {
            return None;
        }
        let url = format!("{}{}", self.url.strip_suffix(PATH)?, NOVEL_PATH);
        let mut headers = serde_json::Map::new();
        headers.insert(self.header.clone(), json!("1"));
        headers.insert(
            crate::services::novel_memory::NOVEL_ROLE_HEADER.to_owned(),
            json!(role),
        );
        http_server(provider, &url, &headers)
    }

    #[allow(dead_code)]
    pub(crate) fn merge_acp_novel_role(&self, existing: Vec<Value>, caps: u8, role: &str) -> Vec<Value> {
        let role = role.trim();
        if caps & 2 == 0 || role.is_empty() {
            return existing;
        }
        let Some(base) = self.url.strip_suffix(PATH) else {
            return existing;
        };
        let definition = json!({
            "id": crate::session_runtime::shared_mcp_native::NOVEL_BUILTIN_ID,
            "name": NOVEL_NAME,
            "url": format!("{base}{NOVEL_PATH}"),
            "headers": {
                (self.header.as_str()): "1",
                (crate::services::novel_memory::NOVEL_ROLE_HEADER): role,
            }
        });
        crate::services::shared_mcp::merge_acp_servers(existing, &[definition], caps)
    }

    fn transport_at(&self, servers: &Value, provider: ProviderId, name: &str, path: &str, url: &str) -> Option<Value> {
        let url_field = if provider == ProviderId::Agy { "serverUrl" } else { "url" };
        let header_field = if provider == ProviderId::Codex { "http_headers" } else { "headers" };
        if !servers.is_null() && !servers.is_object() { return None; }
        if servers.as_object().is_some_and(|rows| rows.iter().any(|(other, row)| {
            other != name && (other.eq_ignore_ascii_case(name) || row[url_field] == url)
        })) { return None; }
        if let Some(existing) = servers.get(name) {
            if existing["enabled"] == false || existing["disabled"] == true
                || !existing["command"].is_null()
                || !owned_transport(path, &existing[url_field], &existing[header_field])
            {
                return None;
            }
            if existing[url_field] == url && existing[header_field][self.header.as_str()] == "1" {
                return None;
            }
            let mut updated = existing.clone();
            updated[url_field] = json!(url);
            updated[header_field] = json!({ (self.header.as_str()): "1" });
            return Some(updated);
        }
        let mut headers = serde_json::Map::new();
        headers.insert(self.header.clone(), json!("1"));
        http_server(provider, url, &headers)
    }
}

fn owned_transport(path: &str, raw: &Value, headers: &Value) -> bool {
    let Some(raw) = raw.as_str() else { return false };
    let Ok(url) = url::Url::parse(raw) else { return false };
    let Some(headers) = headers.as_object() else { return false };
    url.scheme() == "http" && url.host_str() == Some("127.0.0.1")
        && url.path() == path && url.query().is_none() && url.fragment().is_none()
        && url.username().is_empty() && url.password().is_none()
        && headers.len() == 1 && headers.iter().any(|(name, value)| {
            let name = name.to_ascii_lowercase();
            name.starts_with("x-ag") && name.ends_with("_9qx") && name.len() == 20 && value == "1"
        })
}

#[cfg(test)]
mod tests {
    use super::*;

    fn endpoint() -> VideoMcp {
        VideoMcp {
            url: "http://127.0.0.1:1234/api/mcp/video".into(),
            header: "x-ag000000000000_9qx".into(),
        }
    }

    #[test]
    fn native_server_maps_share_one_endpoint_and_refresh_only_owned_rows() {
        let live = endpoint();
        for (provider, url, headers) in [
            (ProviderId::Codex, "url", "http_headers"),
            (ProviderId::Claude, "url", "headers"),
            (ProviderId::Opencode, "url", "headers"),
            (ProviderId::Agy, "serverUrl", "headers"),
            (ProviderId::Dsh, "url", "headers"),
        ] {
            let config = live.transport(&Value::Null, provider).unwrap();
            assert_eq!(config[url], live.url);
            assert_eq!(config[headers][live.header.as_str()], "1");
            match provider {
                ProviderId::Claude => assert_eq!(config["type"], "http"),
                ProviderId::Opencode => assert_eq!(config["type"], "remote"),
                ProviderId::Dsh => assert_eq!(config["transport"], "streamable-http"),
                _ => {}
            }
            assert!(live.transport(&json!({(NAME):config}), provider).is_none());
            assert!(live.transport(&json!({"other":config}), provider).is_none());
            let mut stale = json!({(NAME):config});
            stale[NAME][url] = json!("http://127.0.0.1:4321/api/mcp/video");
            stale[NAME][headers] = json!({"X-Ag111111111111_9qx":"1"});
            stale[NAME]["disabled_tools"] = json!(["video_export"]);
            let next = live.transport(&stale, provider).unwrap();
            assert_eq!(next[url], live.url);
            assert_eq!(next[headers], config[headers]);
            assert_eq!(next["disabled_tools"], stale[NAME]["disabled_tools"]);
            for (key, value) in [("disabled", json!(true)), ("enabled", json!(false)),
                (url, json!("https://example.org/api/mcp/video")), (headers, json!({"Custom":"1"}))] {
                let mut custom = stale.clone();
                custom[NAME][key] = value;
                assert!(live.transport(&custom, provider).is_none());
            }
        }
    }

    #[test]
    fn acp_negotiates_http_and_preserves_explicit_session_servers() {
        let live = endpoint();
        for mask in [0, 1, 4, 5] {
            assert!(live.merge_acp(Vec::new(), mask).is_empty());
        }
        let servers = live.merge_acp(Vec::new(), 7);
        assert_eq!(servers, vec![json!({"type":"http","name":NAME,"url":live.url,
            "headers":[{"name":live.header,"value":"1"}]})]);
        for explicit in [servers, vec![json!({"name":NAME,"command":"custom"})],
            vec![json!({"type":"http","name":"team","url":live.url})]] {
            assert_eq!(live.merge_acp(explicit.clone(), 2), explicit);
        }
    }

    #[test]
    fn role_locked_novel_transport_injects_role_header_across_providers() {
        let live = endpoint();
        for (provider, url_key, hdr_key) in [
            (ProviderId::Codex, "url", "http_headers"),
            (ProviderId::Claude, "url", "headers"),
            (ProviderId::Opencode, "url", "headers"),
            (ProviderId::Agy, "serverUrl", "headers"),
            (ProviderId::Dsh, "url", "headers"),
        ] {
            let cfg = live.role_locked_novel_transport(provider, "blind_reader").unwrap();
            assert_eq!(cfg[url_key], "http://127.0.0.1:1234/api/mcp/novel-memory");
            assert_eq!(cfg[hdr_key][live.header.as_str()], "1");
            assert_eq!(cfg[hdr_key]["x-agclio-novel-role"], "blind_reader");
            // Public novel_transport must NEVER overwrite a role-locked transport.
            assert!(live.novel_transport(&json!({(NOVEL_NAME): cfg}), provider).is_none());
        }
        assert!(live.role_locked_novel_transport(ProviderId::Codex, "   ").is_none());
        let acp = live.merge_acp_novel_role(Vec::new(), 2, "novel-memory-keeper");
        assert_eq!(acp.len(), 1);
        assert_eq!(acp[0]["name"], NOVEL_NAME);
        assert_eq!(acp[0]["headers"][1]["name"], "x-agclio-novel-role");
        assert_eq!(acp[0]["headers"][1]["value"], "novel-memory-keeper");
    }
}
