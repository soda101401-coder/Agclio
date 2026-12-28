//! Install the scoped bridge in the real native ACP MCP setup, never registry.
use super::*;

fn is_legacy_phone(server: &Value) -> bool {
    // Only retire the actual old local device endpoint, not other MCP servers.
    server["url"].as_str().and_then(|url|url::Url::parse(url).ok())
        .is_some_and(|u|u.scheme()=="http"&&u.host_str()==Some("127.0.0.1")&&u.path()=="/android"&&u.port().is_some())
        && server["headers"].as_array().is_some_and(|headers| headers.len()==1 &&
            headers[0]["name"].as_str().is_some_and(|name|name.eq_ignore_ascii_case("X-Device-Id")) && headers[0]["value"].as_str().is_some_and(|value| value.len()>5))
}

impl AcpDriver {
    pub(super) fn prepare_phone_setup(
        &self, ctx: &DriverContext, runtime: Option<&str>, session: Option<&str>,
        execution: Option<&str>, mcp_servers: &mut Vec<Value>,
    ) -> Option<acp_host::PreparedPhone> {
        let broker = ctx.host_requests.as_ref()?;
        let grant = self.host.as_ref()?.prepare_phone(broker, &ctx.profile, runtime?, session, execution, mcp_servers)?;
        mcp_servers.retain(|s| !is_legacy_phone(s));
        mcp_servers.push(grant.server());
        Some(grant)
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn retire_only_the_old_device_transport() {
        let old = json!({"type":"http","name":"phone","url":"http://127.0.0.1:20817/android","headers":[{"name":"X-Device-Id","value":"fixture-device"}]});
        assert!(is_legacy_phone(&old));
        let mut foreign = old.clone();
        foreign["url"] = json!("https://example.invalid/android");
        assert!(!is_legacy_phone(&foreign));
        let mut different = old.clone();
        different["headers"][0]["name"] = json!("Authorization");
        assert!(!is_legacy_phone(&different));
    }
}
