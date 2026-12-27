//! Session-owned AGY side questions and remote VM operations.
use super::*;
use crate::agy_hub_host::CloudHubOwner;

fn side_question_requests(key: &SessionKey, params: &Value, cfg: &SessionCascadeConfig) -> Result<(String, Value, Value), DriverError> {
    let question = params["question"].as_str().map(str::trim).filter(|s| !s.is_empty())
        .ok_or_else(|| DriverError::bad_request("Side question is empty"))?;
    let mut create = json!({
        "sideQuestion": true, "parentConversationId": key.conversation_id,
        "isInteractive": false,
        "modelEnum": params["modelEnum"].as_str().filter(|id| !id.is_empty()).or(cfg.model.as_deref())
    });
    if cfg.cloud {
        let project = cfg.cloud_project_id.as_deref().ok_or_else(||
            DriverError::conflict("AGY cloud parent project is unknown; reopen its native history"))?;
        create["cloudProjectId"] = json!(project);
        create["environmentId"] = json!(cfg.cloud_environment_id);
    } else {
        create["workspaceUri"] = params["workspaceUri"].clone();
    }
    let (id, start) = build_start_cascade_request(&create);
    let side_cfg = SessionCascadeConfig {
        model: create["modelEnum"].as_str().map(str::to_owned),
        cloud: cfg.cloud,
        is_interactive: Some(false),
        auto_execution_policy: Some("CASCADE_COMMANDS_AUTO_EXECUTION_OFF".into()),
        ..Default::default()
    };
    let send_params = json!({"deliveryStrategy":"MESSAGE_DELIVERY_STRATEGY_NEXT_INVOCATION"});
    let (_, send) = build_send_message_request(&id, &json!(question), &[], &send_params, &side_cfg, None);
    Ok((id, start, send))
}

impl AgyDriver {
    async fn action_target(&self, ctx: &DriverContext, key: &SessionKey, params: &Value, cloud_required: bool)
        -> Result<(DriverContext, AgyHubTarget, SessionCascadeConfig), DriverError> {
        // Explicit operations use the session's native owner, never the UI's foreground Hub.
        let scoped = self.ready_session_context(ctx, key, params).await?;
        let target = self.resolve_session_target(&scoped, key, params, true).await?;
        let mut cfg = self.session_config(key);
        if (cloud_required || params["cloud"] == true || cfg.cloud) && cfg.cloud_account.is_none() {
            self.confirm_cloud_identity(&scoped, key, &target).await?;
            cfg = self.session_config(key);
        }
        if cloud_required && !cfg.cloud {
            return Err(DriverError::conflict("AGY session is not confirmed cloud history"));
        }
        Ok((scoped, target, cfg))
    }

    async fn action_lease(target: &AgyHubTarget, cfg: &SessionCascadeConfig) -> Result<Option<CloudHubOwner>, DriverError> {
        if !cfg.cloud { return Ok(None); }
        let (runtime, generation) = target.runtime_binding.as_ref()
            .ok_or_else(|| DriverError::unavailable("AGY cloud Hub is unavailable"))?;
        let lease = CloudHubOwner::acquire(Some(runtime), Some(*generation), &target.profile).await.map_err(DriverError::unavailable)?;
        if cfg.cloud_account.as_deref() != Some(lease.account.as_str()) || lease.endpoint.base_url != target.base_url ||
            lease.endpoint.csrf != target.csrf || lease.endpoint.framed_header != target.framed_header {
            return Err(DriverError::conflict("AGY cloud session owner changed"));
        }
        Ok(Some(lease))
    }

    async fn confirm_action_owner(&self, ctx: &DriverContext, target: &AgyHubTarget, lease: Option<&CloudHubOwner>) -> Result<(), DriverError> {
        self.confirm_read_owner(ctx, target).await?;
        if let Some(lease) = lease { lease.verify().await.map_err(DriverError::conflict)?; }
        Ok(())
    }

    pub(super) async fn ask_side_question(&self, ctx: &DriverContext, key: &SessionKey, params: &Value)
        -> Result<Value, DriverError> {
        let (scoped, target, cfg) = self.action_target(ctx, key, params, false).await?;
        // A side question belongs to the actual parent, not a new local draft.
        let (requested, start, mut send) = side_question_requests(key, params, &cfg)?;
        let lease = Self::action_lease(&target, &cfg).await?;
        self.confirm_action_owner(&scoped, &target, lease.as_ref()).await?;
        let response = self.rpc(&target, "StartCascade", &start, DEFAULT_RPC_TIMEOUT).await?;
        let id = response["cascadeId"].as_str().filter(|id| !id.is_empty()).unwrap_or(&requested).to_owned();
        self.confirm_action_owner(&scoped, &target, lease.as_ref()).await?;
        send["cascadeId"] = json!(id);
        self.rpc(&target, "SendUserCascadeMessage", &send, DEFAULT_RPC_TIMEOUT).await?;
        self.confirm_action_owner(&scoped, &target, lease.as_ref()).await?;
        Ok(json!({"success": true, "accepted": true, "parentConversationId": key.conversation_id, "sideCascadeId": id}))
    }

    pub(super) async fn cloud_session_action(&self, ctx: &DriverContext, key: &SessionKey, action: &str, params: &Value)
        -> Result<Value, DriverError> {
        let (scoped, target, cfg) = self.action_target(ctx, key, params, true).await?;
        let lease = Self::action_lease(&target, &cfg).await?;
        self.confirm_action_owner(&scoped, &target, lease.as_ref()).await?;
        let result = match action {
            "WarmUpEnvironment" => self.rpc(&target, action, &json!({"cascadeId": key.conversation_id}), DEFAULT_RPC_TIMEOUT).await?,
            "FetchSandboxPort" => {
                // The official RPC forwards HTTP to the bound remote VM; no local port or filesystem substitution.
                let port = params["port"].as_u64().filter(|p| (1..=65535).contains(p))
                    .ok_or_else(|| DriverError::bad_request("Invalid remote preview port"))?;
                let mut body = json!({
                    "conversationId": key.conversation_id, "port": port,
                    "method": params["method"].as_str().unwrap_or("GET"),
                    "path": params["path"].as_str().filter(|p| !p.is_empty()).unwrap_or("/"),
                    "headers": params["headers"].as_array().cloned().unwrap_or_default(),
                });
                if let Some(raw) = params["body"].as_str() { body["body"] = json!(raw); }
                self.read_receipt(&target, action, &body, DEFAULT_RPC_TIMEOUT).await?
            }
            _ => return Err(DriverError::not_implemented("Unknown AGY cloud session operation")),
        };
        self.confirm_action_owner(&scoped, &target, lease.as_ref()).await?;
        Ok(result)
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    fn key() -> SessionKey { SessionKey::validated("default", ProviderId::Agy, "parent").unwrap() }

    #[test]
    fn cloud_side_question_uses_parent_identity_and_native_config() {
        let cfg = SessionCascadeConfig { cloud: true, model: Some("MODEL_TEST".into()),
            cloud_project_id: Some("actual-project".into()), cloud_environment_id: Some("actual-env".into()),
            ..Default::default() };
        let (_, start, send) = side_question_requests(&key(), &json!({"question":"why?", "workspaceUri":"file:///local", "cloudProjectId":"other"}), &cfg).unwrap();
        assert_eq!(start["backend"], "BACKEND_TYPE_REMOTE_AICODE");
        assert_eq!(start["projectEnvConfig"], json!({"projectId":"actual-project","environmentId":"actual-env"}));
        assert!(start.get("workspaceUris").is_none());
        assert_eq!(start["parentConversationId"], "parent");
        assert_eq!(send.pointer("/cascadeConfig/plannerConfig/requestedModel/model"), Some(&json!("MODEL_TEST")));
        assert_eq!(send.pointer("/cascadeConfig/plannerConfig/planModel"), Some(&json!("MODEL_TEST")));
        assert_eq!(send.pointer("/cascadeConfig/plannerConfig/toolConfig/runCommand/autoCommandConfig/autoExecutionPolicy"), Some(&json!("CASCADE_COMMANDS_AUTO_EXECUTION_OFF")));
    }

    #[test]
    fn unknown_cloud_project_never_falls_back_local() {
        let cfg = SessionCascadeConfig { cloud: true, ..Default::default() };
        assert!(side_question_requests(&key(), &json!({"question":"q","workspaceUri":"file:///local"}), &cfg).is_err());
        let (_, start, send) = side_question_requests(&key(), &json!({"question":"q","workspaceUri":"file:///local"}), &SessionCascadeConfig::default()).unwrap();
        assert_eq!(start["workspaceUris"], json!(["file:///local"]));
        assert!(start.get("backend").is_none());
        assert!(send.pointer("/cascadeConfig/plannerConfig/planModel").is_none());
    }
}
