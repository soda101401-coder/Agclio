//! Local workflow MCPs are native thread overrides. Keep the current host credential
//! out of the user's config, launch arguments and persisted session requests.
use super::{Codex, Duration, Instant, Value, json};
use crate::permissions::codex::restricts_device_tools;
use crate::services::video_transport::{VideoMcp, NAME, NOVEL_NAME};

#[cfg(test)]
const KEY: &str = "mcp_servers.agclio-video";

impl VideoMcp {
    fn requested_for(method: &str, params: &Value, name: &str) -> bool {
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
        let key = format!("mcp_servers.{name}");
        !config.keys().any(|k| k == &key || k.strip_prefix(&key).is_some_and(|tail| tail.starts_with('.')))
            && config.get("mcp_servers").is_none_or(|table| {
                table.as_object().is_some_and(|servers| !servers.contains_key(name))
                    && config.get("features.shell_tool") != Some(&Value::Bool(false))
            })
    }

    fn project_for(&self, params: &mut Value, receipt: &Value, name: &str) {
        let config = &receipt["result"]["config"];
        if receipt["success"] != true || !config.is_object() {
            eprintln!("[codex] Workflow MCP: effective config unavailable");
            return;
        }
        let servers = &config["mcp_servers"];
        if !servers.is_null() && !servers.is_object() {
            return;
        }
        let provider = crate::session_runtime::types::ProviderId::Codex;
        let transport = if name == NOVEL_NAME { self.novel_transport(servers, provider) } else { self.transport(servers, provider) };
        let Some(Value::Object(mut transport)) = transport else {
            return;
        };
        // Native config/read represents omitted options (e.g. tool_timeout_sec)
        // as JSON null; Codex converts null overrides to empty TOML strings.
        transport.retain(|_, value| !value.is_null());
        let transport = Value::Object(transport);
        if params["config"].is_null() {
            params["config"] = json!({});
        }
        if params["config"]["mcp_servers"].is_object() {
            params["config"]["mcp_servers"][name] = transport;
        } else {
            let key = format!("mcp_servers.{name}");
            params["config"][key.as_str()] = transport;
        }
    }

    fn project_novel_role(&self, params: &mut Value, role: &str) {
        let provider = crate::session_runtime::types::ProviderId::Codex;
        let Some(Value::Object(mut transport)) = self.role_locked_novel_transport(provider, role) else {
            return;
        };
        transport.retain(|_, value| !value.is_null());
        let transport = Value::Object(transport);
        if params["config"].is_null() {
            params["config"] = json!({});
        }
        if params["config"]["mcp_servers"].is_object() {
            params["config"]["mcp_servers"][NOVEL_NAME] = transport;
        } else {
            let key = format!("mcp_servers.{NOVEL_NAME}");
            params["config"][key.as_str()] = transport;
        }
    }
}

impl Codex {
    pub(super) async fn prepare_video(&self, method: &str, params: &mut Value, deadline: Instant) {
        let novel_role = params
            .as_object_mut()
            .and_then(|obj| obj.remove("_agclio_novel_role"))
            .and_then(|v| v.as_str().map(str::trim).filter(|s| !s.is_empty()).map(str::to_owned));
        let Some(video) = &self.video else { return };
        if self.binding.shared_server_url.as_deref().is_some_and(|url| !url.starts_with("unix://")) {
            return;
        }
        if let Some(ref role) = novel_role {
            if VideoMcp::requested_for(method, params, NOVEL_NAME) {
                video.project_novel_role(params, role);
            }
        }
        let workflows = [NAME, NOVEL_NAME].into_iter().filter(|name| VideoMcp::requested_for(method, params, name)).collect::<Vec<_>>();
        if workflows.is_empty() { return; }
        // Use the same process and workspace as the actual launch. A failed
        // optional lookup must not consume the full native launch deadline.
        let limit = (deadline.saturating_duration_since(Instant::now()) / 2).min(Duration::from_secs(2));
        let mut request = json!({"includeLayers": false});
        if let Some(cwd) = params["cwd"].as_str() {
            request["cwd"] = json!(cwd);
        }
        let receipt = self.call("config/read", request, limit).await;
        for workflow in workflows { video.project_for(params, &receipt, workflow); }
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
            assert!(VideoMcp::requested_for(method, &params, NAME));
            endpoint().project_for(&mut params, &effective(json!({})), NAME);
            assert_eq!(params["config"][KEY]["url"], endpoint().url);
            assert_eq!(params["config"][KEY]["http_headers"]["x-ag000000000000_9qx"], "1");
            assert_eq!(params["config"]["mcp_servers.agclio_team"]["required"], true);
            assert_eq!(params["config"]["model_reasoning_effort"], "high");
            assert!(!VideoMcp::requested_for(method, &params, NAME));
        }
        let mut implicit = json!({"threadId":"cold", "excludeTurns":true});
        endpoint().project_for(&mut implicit, &effective(json!({})), NAME);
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
            assert!(!VideoMcp::requested_for("thread/start", &params, NAME));
        }
        for method in ["thread/read", "turn/start", "thread/archive", "config/read"] {
            assert!(!VideoMcp::requested_for(method, &json!({}), NAME));
        }
        for result in [
            json!({"success":false}),
            effective(json!({(NAME):{"command":"user-server"}})),
            effective(json!({(NAME):{"url":"https://example.invalid/api/mcp/video"}})),
            effective(json!({(NAME):{"url":endpoint().url,"enabled":false,
                "http_headers":{"x-ag111111111111_9qx":"1"}}})),
        ] {
            let mut params = json!({});
            endpoint().project_for(&mut params, &result, NAME);
            assert_eq!(params, json!({}));
        }
    }

    #[test]
    fn host_rotation_preserves_tool_filters_without_rewriting_the_native_layer() {
        let before = effective(json!({(NAME):{"url":"http://127.0.0.1:4321/api/mcp/video",
            "http_headers":{"x-ag111111111111_9qx":"1"}, "disabled_tools":["video_export"]}}));
        let mut params = json!({"config":{"mcp_servers":{"custom":{"command":"other"}}}});
        endpoint().project_for(&mut params, &before, NAME);
        let servers = &params["config"]["mcp_servers"];
        assert_eq!(servers["custom"]["command"], "other");
        assert_eq!(servers[NAME]["url"], endpoint().url);
        assert_eq!(servers[NAME]["disabled_tools"], json!(["video_export"]));
        assert_eq!(servers[NAME]["http_headers"], json!({"x-ag000000000000_9qx":"1"}));
        assert_eq!(before["result"]["config"]["mcp_servers"][NAME]["url"], "http://127.0.0.1:4321/api/mcp/video");
    }
    #[test]
    fn config_read_null_timeouts_are_omitted_when_rotating_workflows() {
        for (name, path) in [(NAME, "/api/mcp/video"), (NOVEL_NAME, "/api/mcp/novel-memory")] {
            let before = effective(json!({
                (name): {
                    "url": format!("http://127.0.0.1:4321{path}"),
                    "http_headers": {"x-ag111111111111_9qx":"1"},
                    "tool_timeout_sec": null,
                    "startup_timeout_sec": 8.5,
                    "environment_id": "local",
                    "enabled": true,
                    "required": false,
                    "disabled_tools": ["fixture_tool"]
                },
                "other": {"command": "user-server", "tool_timeout_sec": 91}
            }));
            let mut params = json!({"config":{"mcp_servers":{"other":{"command":"user-server","tool_timeout_sec":91}}}});
            endpoint().project_for(&mut params, &before, name);
            let servers = &params["config"]["mcp_servers"];
            assert_eq!(servers[name]["url"], format!("http://127.0.0.1:1234{path}"));
            assert!(!servers[name].as_object().unwrap().contains_key("tool_timeout_sec"));
            assert_eq!(servers[name]["startup_timeout_sec"], 8.5);
            assert_eq!(servers[name]["required"], false);
            assert_eq!(servers[name]["disabled_tools"], json!(["fixture_tool"]));
            assert_eq!(servers["other"], json!({"command":"user-server","tool_timeout_sec":91}));
            assert!(before["result"]["config"]["mcp_servers"][name]["tool_timeout_sec"].is_null());

            let mut with_configured_timeout = before.clone();
            with_configured_timeout["result"]["config"]["mcp_servers"][name]["tool_timeout_sec"] =
                json!(84.5);
            let mut params = json!({});
            endpoint().project_for(&mut params, &with_configured_timeout, name);
            let key = format!("mcp_servers.{name}");
            assert_eq!(params["config"][key.as_str()]["tool_timeout_sec"], 84.5);
        }
    }

    #[test]
    fn novel_and_video_have_independent_native_overrides_and_preserve_role() {
        // Ordinary cold/resumed Codex sessions no longer need a settings UI event.
        let mut params=json!({"config":{"mcp_servers.agclio-video.enabled":false}});
        assert!(!VideoMcp::requested_for("thread/start",&params,NAME));
        assert!(VideoMcp::requested_for("thread/start",&params,NOVEL_NAME));
        endpoint().project_for(&mut params,&effective(json!({})),NOVEL_NAME);
        let key="mcp_servers.agclio-novel-memory";
        assert_eq!(params["config"][key]["url"],"http://127.0.0.1:1234/api/mcp/novel-memory");
        assert_eq!(params["config"]["mcp_servers.agclio-video.enabled"],false);
        let scoped=effective(json!({(NOVEL_NAME):{"url":"http://127.0.0.1:4321/api/mcp/novel-memory",
            "http_headers":{"x-ag000000000000_9qx":"1","X-Agclio-Novel-Role":"reader"}}}));
        let mut native=json!({});
        endpoint().project_for(&mut native,&scoped,NOVEL_NAME);
        assert_eq!(native,json!({}));
        let stale=effective(json!({(NOVEL_NAME):{"url":"http://127.0.0.1:4321/api/mcp/novel-memory",
            "http_headers":{"x-ag111111111111_9qx":"1"},"disabled_tools":["novel_memory_write"]}}));
        endpoint().project_for(&mut native,&stale,NOVEL_NAME);
        assert_eq!(native["config"][key]["url"],"http://127.0.0.1:1234/api/mcp/novel-memory");
        assert_eq!(native["config"][key]["disabled_tools"],json!(["novel_memory_write"]));

        let mut locked = json!({"cwd":"/tmp/novel"});
        endpoint().project_novel_role(&mut locked, "writer");
        assert_eq!(locked["config"][key]["http_headers"]["x-agclio-novel-role"], "writer");
        // Subsequent generic project_for must NOT clobber the role-locked transport.
        assert!(!VideoMcp::requested_for("thread/start", &locked, NOVEL_NAME));
    }

}
