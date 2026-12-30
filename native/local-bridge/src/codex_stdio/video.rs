//! Video Studio is a native thread override. Keep the current host credential
//! out of the user's config, launch arguments and persisted session requests.
use super::{Codex, Duration, Instant, Value, json};
use crate::{auth::Auth, permissions::codex::restricts_device_tools};
use std::net::SocketAddr;

const NAME: &str = "agclio-video";
const KEY: &str = "mcp_servers.agclio-video";
const PATH: &str = "/api/mcp/video";

#[derive(Clone)]
pub(crate) struct VideoMcp {
    url: String,
    header: String,
}

impl VideoMcp {
    pub(crate) fn local(listener: SocketAddr, auth: &Auth) -> Option<Self> {
        (listener.ip().is_loopback() && listener.port() != 0).then(|| Self {
            url: format!("http://{listener}{PATH}"),
            header: auth.header_name().as_str().to_owned(),
        })
    }

    fn requested(method: &str, params: &Value) -> bool {
        if !matches!(method, "thread/start" | "thread/resume" | "thread/fork")
            || !params.is_object() || restricts_device_tools(params)
        {
            return false;
        }
        let config = &params["config"];
        if config.is_null() {
            return true;
        }
        let Some(config) = config.as_object() else { return false };
        // Required workflows and explicit disables take precedence, including
        // dotted overrides. Pure chat supplies its own complete server table.
        !config.keys().any(|k| k == KEY || k.starts_with("mcp_servers.agclio-video."))
            && config.get("mcp_servers").is_none_or(|table| {
                table.as_object().is_some_and(|servers| !servers.contains_key(NAME))
                    && config.get("features.shell_tool") != Some(&Value::Bool(false))
            })
    }

    fn project(&self, params: &mut Value, receipt: &Value) {
        let config = &receipt["result"]["config"];
        if receipt["success"] != true || !config.is_object() {
            eprintln!("[codex] Video MCP: effective config unavailable");
            return;
        }
        let servers = &config["mcp_servers"];
        if !servers.is_null() && !servers.is_object() {
            return;
        }
        let mut transport = json!({});
        if let Some(existing) = servers.get(NAME) {
            // Older releases wrote a loopback transport into the user layer.
            // Only rotate that exact transport, keeping all native tool filters.
            if existing["enabled"] == false || !legacy_transport(existing) {
                return;
            }
            if existing["url"] == self.url && existing["http_headers"][self.header.as_str()] == "1" {
                return;
            }
            transport = existing.clone();
        }
        if params["config"].is_null() {
            params["config"] = json!({});
        }
        transport["url"] = json!(self.url);
        transport["http_headers"] = json!({ (self.header.as_str()): "1" });
        if params["config"]["mcp_servers"].is_object() {
            params["config"]["mcp_servers"][NAME] = transport;
        } else {
            params["config"][KEY] = transport;
        }
    }
}

fn legacy_transport(server: &Value) -> bool {
    let Some(raw) = server["url"].as_str() else { return false };
    let Ok(url) = url::Url::parse(raw) else { return false };
    let Some(headers) = server["http_headers"].as_object() else { return false };
    url.scheme() == "http" && url.host_str() == Some("127.0.0.1")
        && url.path() == PATH && url.query().is_none() && url.fragment().is_none()
        && url.username().is_empty() && url.password().is_none()
        && headers.len() == 1 && headers.iter().any(|(name, value)| {
            let name = name.to_ascii_lowercase();
            name.starts_with("x-ag") && name.ends_with("_9qx") && name.len() == 20 && value == "1"
        })
}

impl Codex {
    pub(super) async fn prepare_video(&self, method: &str, params: &mut Value, deadline: Instant) {
        let Some(video) = &self.video else { return };
        if self.binding.shared_server_url.as_deref().is_some_and(|url| !url.starts_with("unix://")) {
            return;
        }
        if !VideoMcp::requested(method, params) {
            return;
        }
        // Use the same process and workspace as the actual launch. A failed
        // optional lookup must not consume the full native launch deadline.
        let limit = (deadline.saturating_duration_since(Instant::now()) / 2).min(Duration::from_secs(2));
        let mut request = json!({"includeLayers": false});
        if let Some(cwd) = params["cwd"].as_str() {
            request["cwd"] = json!(cwd);
        }
        let receipt = self.call("config/read", request, limit).await;
        video.project(params, &receipt);
    }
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

    fn effective(servers: Value) -> Value {
        json!({"success":true, "result":{"config":{"mcp_servers":servers}}})
    }

    #[test]
    fn work_threads_get_video_without_a_browser_or_existing_registration() {
        for method in ["thread/start", "thread/resume", "thread/fork"] {
            let mut params = json!({"config":{"mcp_servers.agclio_team":{"required":true},
                "model_reasoning_effort":"high"}});
            assert!(VideoMcp::requested(method, &params));
            endpoint().project(&mut params, &effective(json!({})));
            assert_eq!(params["config"][KEY]["url"], endpoint().url);
            assert_eq!(params["config"][KEY]["http_headers"]["x-ag000000000000_9qx"], "1");
            assert_eq!(params["config"]["mcp_servers.agclio_team"]["required"], true);
            assert_eq!(params["config"]["model_reasoning_effort"], "high");
            assert!(!VideoMcp::requested(method, &params));
        }
        let mut implicit = json!({"threadId":"cold", "excludeTurns":true});
        endpoint().project(&mut implicit, &effective(json!({})));
        assert_eq!(implicit["config"][KEY]["url"], endpoint().url);
    }

    #[test]
    fn preserve_user_choices_workflow_overrides_and_native_permissions() {
        for params in [
            json!({"config":{(KEY):{"required":true}}}),
            json!({"config":{"mcp_servers.agclio-video.enabled":false}}),
            json!({"config":{"mcp_servers":{(NAME):{"enabled":false}}}}),
            json!({"config":{"features.shell_tool":false,"mcp_servers":{}}}),
            json!({"sandbox":"read-only"}),
            json!({"permissions":":read-only"}),
        ] {
            assert!(!VideoMcp::requested("thread/start", &params));
        }
        for method in ["thread/read", "turn/start", "thread/archive", "config/read"] {
            assert!(!VideoMcp::requested(method, &json!({})));
        }
        for result in [
            json!({"success":false}),
            effective(json!({(NAME):{"command":"user-server"}})),
            effective(json!({(NAME):{"url":"https://example.invalid/api/mcp/video"}})),
            effective(json!({(NAME):{"url":endpoint().url,"enabled":false,
                "http_headers":{"x-ag111111111111_9qx":"1"}}})),
        ] {
            let mut params = json!({});
            endpoint().project(&mut params, &result);
            assert_eq!(params, json!({}));
        }
    }

    #[test]
    fn host_rotation_preserves_tool_filters_without_rewriting_the_native_layer() {
        let before = effective(json!({(NAME):{"url":"http://127.0.0.1:4321/api/mcp/video",
            "http_headers":{"x-ag111111111111_9qx":"1"}, "disabled_tools":["video_export"]}}));
        let mut params = json!({"config":{"mcp_servers":{"custom":{"command":"other"}}}});
        endpoint().project(&mut params, &before);
        let servers = &params["config"]["mcp_servers"];
        assert_eq!(servers["custom"]["command"], "other");
        assert_eq!(servers[NAME]["url"], endpoint().url);
        assert_eq!(servers[NAME]["disabled_tools"], json!(["video_export"]));
        assert_eq!(servers[NAME]["http_headers"], json!({"x-ag000000000000_9qx":"1"}));
        assert_eq!(before["result"]["config"]["mcp_servers"][NAME]["url"], "http://127.0.0.1:4321/api/mcp/video");
    }
}
