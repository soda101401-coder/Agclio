//! ACP session MCP setup: provider registry, explicit overrides, shared assignments, and scoped Team extension.
use super::*;

impl AcpDriver {
    fn configured_mcp_servers(
        &self,
        params: &Value,
        provider: Option<&str>,
        runtime_id: Option<&str>,
    ) -> Result<Vec<Value>, DriverError> {
        if let Some(explicit) = params.get("mcpServers") {
            return explicit
                .as_array()
                .cloned()
                .ok_or_else(|| DriverError::bad_request("ACP mcpServers must be an array"));
        }
        let (Some(home), Some(provider), Some(runtime_id)) =
            (self.home_dir.as_ref(), provider, runtime_id)
        else {
            return Ok(Vec::new());
        };
        let registry = crate::services::acp_discovery::AcpDiscoveryService::new(home.clone())
            .load_registry()
            .map_err(Self::map_io_err)?;
        Ok(registry
            .providers
            .into_iter()
            .find(|config| {
                config.id == provider
                    && config.enabled
                    && config
                        .detected_runtime_id
                        .as_deref()
                        .is_none_or(|id| id == runtime_id)
            })
            .map(|config| config.mcp_servers)
            .unwrap_or_default())
    }

    pub(super) async fn shared_mcp_servers(
        &self,
        ctx: &DriverContext,
        params: &Value,
        provider: Option<&str>,
        runtime: Option<&str>,
        session: Option<&str>,
        execution: Option<&str>,
    ) -> Result<(Vec<Value>, Option<crate::acp_host::PreparedHostMcp>), DriverError> {
        let existing = self.configured_mcp_servers(params, provider, runtime)?;
        let (Some(runtime), Some(_)) = (runtime, provider) else {
            return Ok((append_scoped_team(existing, params)?, None));
        };
        let local = ctx.host_requests.as_ref().and_then(|host| host.video());
        let assigned = || {
            let mut defs = crate::services::shared_mcp::assigned_acp(&ctx.profile, runtime)
                .map_err(|_| DriverError::unavailable("Shared MCP catalog unavailable"))?;
            // The live owner supplies the current transport even before the
            // background catalog transaction or after a listener rotation.
            if local.is_some() {
                defs.retain(|d| d["id"] != crate::session_runtime::shared_mcp_native::VIDEO_BUILTIN_ID);
            }
            Ok::<_, DriverError>(defs)
        };
        let defs = assigned()?;
        let negotiated = self.host.as_ref()
            .and_then(|host| host.channel_mcp_transports(&ctx.profile, session, execution));
        let mut prepared = None;
        let existing = match local {
            Some(video) => {
                let caps = negotiated.unwrap_or_default();
                let len = existing.len();
                let mut merged = video.merge_acp(existing, if caps & 8 != 0 { caps | 2 } else { caps });
                if caps & 8 != 0 && merged.len() > len {
                    prepared = self.host.as_ref().and_then(|host|
                        host.prepare_video_mcp(&ctx.profile,session,execution,&mut merged[len]));
                    if prepared.is_none() && caps & 2 == 0 { merged.pop(); }
                }
                merged
            }
            None => existing,
        };
        if defs.is_empty() {
            return Ok((append_scoped_team(existing, params)?, prepared));
        }
        let caps = negotiated.ok_or_else(|| {
            DriverError::unavailable("ACP native MCP capabilities not negotiated")
        })?;
        let revealed = if defs.iter().any(|d| d.get("credential_v1").is_some()) {
            let receipt = ctx
                .request_host(crate::session_runtime::host_requests::HostRequest {
                    provider: ProviderId::Acp,
                    profile: ctx.profile.clone(),
                    runtime_id: Some(runtime.to_owned()),
                    conversation_id: session.map(str::to_owned),
                    kind: "sharedMcpCredentials".into(),
                    intent: json!({"definitions":defs}),
                })
                .await?;
            receipt["definitions"].as_array().cloned().ok_or_else(|| {
                DriverError::unavailable("Shared MCP credential receipt incomplete")
            })?
        } else {
            defs.clone()
        };
        crate::services::shared_mcp::validate_revealed_acp(&defs, &revealed)
            .map_err(|_| DriverError::conflict("Shared MCP credential receipt changed"))?;
        if assigned()? != defs {
            return Err(DriverError::conflict(
                "Shared MCP assignment changed; retry before opening session",
            ));
        }
        Ok((append_scoped_team(
            crate::services::shared_mcp::merge_acp_servers(existing, &revealed, caps),
            params,
        )?, prepared))
    }
}

fn append_scoped_team(mut servers: Vec<Value>, params: &Value) -> Result<Vec<Value>, DriverError> {
    let Some(mut team) = params.get("scopedTeamMcpServer").cloned() else {
        return Ok(servers);
    };
    let name = team["name"]
        .as_str()
        .filter(|name| !name.is_empty())
        .ok_or_else(|| DriverError::bad_request("ACP scoped Team MCP server requires a name"))?
        .to_owned();
    if servers.contains(&team) {
        return Ok(servers);
    }
    // Keep both native configurations on a name collision; the scoped actor is
    // bound by its request headers rather than by the ACP server display name.
    let taken = |candidate: &str| {
        servers
            .iter()
            .any(|server| server["name"].as_str() == Some(candidate))
    };
    if taken(&name) {
        let replacement = (2..)
            .map(|n| format!("{name}-{n}"))
            .find(|n| !taken(n))
            .unwrap();
        team["name"] = json!(replacement);
    }
    servers.push(team);
    Ok(servers)
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::services::acp_discovery::{AcpDiscoveryService, AcpRegistryFile};

    #[test]
    fn scoped_team_keeps_provider_and_shared_servers_and_explicit_override() {
        let dir = tempfile::tempdir().unwrap();
        let own = json!({"name":"own", "command":"tool", "args":[], "env":[]});
        let registry: AcpRegistryFile = serde_json::from_value(json!({"providers":[
            {"id":"provider", "name":"Provider", "command":["agent"], "mcpServers":[own.clone()]}
        ]}))
        .unwrap();
        AcpDiscoveryService::new(dir.path().to_path_buf())
            .save_registry(&registry)
            .unwrap();
        let driver = AcpDriver::new(SessionStore::with_home_dir(dir.path().to_path_buf()));
        let team = json!({"type":"http","name":"agclio-team","url":"http://127.0.0.1:12345/api/mcp/team",
            "headers":[{"name":"X-Agclio-Team-Session","value":"actor"},{"name":"X-Agclio-Team-Token","value":"token"}]});
        // Former Kotlin payload uses the explicit override, so the registered server disappears.
        assert_eq!(
            driver
                .configured_mcp_servers(
                    &json!({"mcpServers":[team.clone()]}),
                    Some("provider"),
                    Some("runtime")
                )
                .unwrap(),
            vec![team.clone()]
        );
        let params = json!({"scopedTeamMcpServer":team.clone()});
        let native = driver
            .configured_mcp_servers(&params, Some("provider"), Some("runtime"))
            .unwrap();
        let definitions =
            [json!({"name":"shared", "url":"https://example.invalid/mcp", "headers":{}})];
        let shared = crate::services::shared_mcp::merge_acp_servers(native, &definitions, 3);
        let wire = append_scoped_team(shared, &params).unwrap();
        assert_eq!(
            wire,
            vec![
                own,
                json!({"type":"http","name":"shared","url":"https://example.invalid/mcp","headers":[]}),
                team
            ]
        );
        // Explicit empty override remains explicit (not a fallback to the registry).
        assert!(
            driver
                .configured_mcp_servers(
                    &json!({"mcpServers":[]}),
                    Some("provider"),
                    Some("runtime")
                )
                .unwrap()
                .is_empty()
        );
    }

    #[test]
    fn scoped_team_keeps_foreign_same_name_and_is_idempotent() {
        let saved = json!({"name":"agclio-team", "command":"user-tool"});
        let team =
            json!({"type":"http","name":"agclio-team","url":"http://127.0.0.1:12345/api/mcp/team"});
        let params = json!({"scopedTeamMcpServer":team.clone()});
        let result = append_scoped_team(vec![saved.clone()], &params).unwrap();
        assert_eq!(result[0], saved);
        assert_eq!(result[1]["name"], "agclio-team-2");
        assert_eq!(
            append_scoped_team(vec![team.clone()], &params).unwrap(),
            vec![team]
        );
        assert_eq!(
            append_scoped_team(result.clone(), &json!({})).unwrap(),
            result
        );
    }
}
