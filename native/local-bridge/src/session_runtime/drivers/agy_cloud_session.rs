//! Native AGY local and cloud session lifecycle; both use the same Hub owner.
use super::*;
use super::summary::project_summaries_backend;
use crate::agy_hub_host::{CloudHubOwner, LiveHubEndpoint};

impl AgyDriver {
    pub(super) async fn cloud_account_at_target(target: &AgyHubTarget) -> Result<String, DriverError> {
        let (runtime, generation) = target.runtime_binding.as_ref().ok_or_else(|| DriverError::unavailable("AGY Hub owner is unavailable"))?;
        CloudHubOwner::account_at(&LiveHubEndpoint { base_url: target.base_url.clone(), csrf: target.csrf.clone(), framed_header: target.framed_header.clone(), generation: *generation, runtime_id: runtime.clone(), profile: target.profile.clone() })
            .await.map_err(DriverError::unavailable)
    }

    async fn list_cloud_summaries(&self, ctx: &DriverContext, target: &AgyHubTarget) -> Result<(String, Vec<SessionSummary>), DriverError> {
        // Without the existing native account receipt no Cloud row can be bound
        // to its owner. Do not start the remote stream (or a second account read)
        // merely to discard its result; the local feed is independent.
        let before = Self::cloud_account_at_target(target).await?;
        let frame = agy_hub_rpc::first_stream_frame(&target.base_url, target.framed_header.clone(), &target.csrf, "JetboxSubscribeToSummaries", &json!({"backend":"BACKEND_TYPE_REMOTE_AICODE"}), STREAM_FIRST_FRAME_TIMEOUT).await.map_err(map_rpc_error)?;
        let after = Self::cloud_account_at_target(target).await?;
        if before != after { return Err(DriverError::conflict("AGY cloud account changed during history read")); }
        let mut rows = project_summaries_backend(&ctx.profile, &frame, true);
        for row in &mut rows { row.native_ext["cloudAccount"] = json!(before); }
        Ok((before, rows))
    }

    /// Recover the account identity of legacy cloud rows without trusting UI route flags or an old cache.
    pub(super) async fn confirm_cloud_identity(&self, ctx: &DriverContext, key: &SessionKey, target: &AgyHubTarget) -> Result<(), DriverError> {
        let (_, rows) = self.list_cloud_summaries(ctx, target).await?;
        let row = rows.into_iter().find(|row| row.key == *key)
            .ok_or_else(|| DriverError::unavailable("AGY cloud history did not confirm this conversation"))?;
        if !self.observe_inventory_hub(key, target) { return Err(DriverError::conflict("AGY cloud owner changed")); }
        let saved = self.saved_session_config(key);
        let cfg = {
            let mut configs = self.session_configs.lock().unwrap_or_else(|e| e.into_inner());
            let cfg = configs.entry(key.clone()).or_insert(saved);
            if cfg.cloud_account.as_deref().zip(row.native_ext["cloudAccount"].as_str()).is_some_and(|(old, new)| old != new) {
                return Err(DriverError::conflict("AGY cloud session belongs to another account"));
            }
            cfg.observe_cloud(&row.native_ext);
            cfg.clone()
        };
        let mut patch = json!({"config":cfg.to_config_summary()});
        cfg.publish_cloud(&mut patch);
        for field in ["cwd","directory","workspaceUris"] { patch[field] = Value::Null; }
        let _ = self.store.apply_delta_if(key, SessionDelta::NativeExtPatched { patch }, |snapshot| snapshot.is_some());
        Ok(())
    }

    pub(super) fn list_sessions_native<'a>(
        &'a self,
        ctx: &'a DriverContext,
    ) -> BoxFuture<'a, Result<Vec<SessionSummary>, DriverError>> {
        Box::pin(async move {
            let empty = json!({});
            let target = self.resolve_target(ctx, &empty).await?;
            let local = agy_hub_rpc::first_stream_frame(&target.base_url, target.framed_header.clone(), &target.csrf, "JetboxSubscribeToSummaries", &empty, STREAM_FIRST_FRAME_TIMEOUT);
            let (local, remote) = tokio::join!(local, self.list_cloud_summaries(ctx, &target));
            let mut summaries = match local {
                Ok(frame) => project_summaries(&ctx.profile, &frame),
                Err(error) if remote.is_err() => return Err(map_rpc_error(error)),
                Err(_) => Vec::new(),
            };
            // Never relabel rows from the local feed as confirmed cloud history if the cloud feed fails.
            summaries.retain(|row| row.native_ext["cloud"] != true);
            let mut cloud_account = None;
            if let Ok((account, cloud)) = remote {
                cloud_account = Some(account);
                // The cloud-specific native inventory is authoritative when a hub exposes a row on both feeds.
                let remote_ids: std::collections::HashSet<_> = cloud.iter().map(|row| row.key.clone()).collect();
                summaries.retain(|row| !remote_ids.contains(&row.key));
                summaries.extend(cloud);
            }
            let live = self.resolve_target(ctx, &empty).await?;
            if live.runtime_binding != target.runtime_binding || live.base_url != target.base_url || live.csrf != target.csrf || live.framed_header != target.framed_header {
                return Err(DriverError::conflict("AGY Hub changed during history read"));
            }
            summaries.retain(|s| self.observe_inventory_hub(&s.key, &target));
            summaries.retain_mut(|row| {
                let saved = self.saved_session_config(&row.key);
                let mut configs = self.session_configs.lock().unwrap_or_else(|e| e.into_inner());
                let cfg = configs.entry(row.key.clone()).or_insert(saved);
                // A known Cloud row cannot be re-labelled from a partial local feed.
                if cfg.cloud && row.native_ext["cloud"] != true { return false; }
                if cfg.cloud_account.as_deref().zip(row.native_ext["cloudAccount"].as_str()).is_some_and(|(known, observed)| known != observed) { return false; }
                cfg.observe_cloud(&row.native_ext);
                cfg.publish_cloud(&mut row.native_ext);
                if cfg.cloud { row.cwd = None; }
                if let Some((runtime, generation)) = target.runtime_binding.as_ref() { row.native_ext["agyHub"] = json!({"runtimeId":runtime,"generation":generation}); }
                true
            });
            for row in &summaries {
                let annotations = row.native_ext["annotations"].as_object().cloned().unwrap_or_default();
                self.cache_annotations_patch(&row.key, &Value::Object(annotations), true);
            }
            let seen_ids: std::collections::HashSet<String> = summaries.iter().map(|s| s.key.conversation_id.clone()).collect();
            for key in self.store.list_keys_for(&ctx.profile, Some(ProviderId::Agy)) {
                if seen_ids.contains(&key.conversation_id) {
                    continue;
                }
                let Some(snap) = self.store.snapshot(&key) else {
                    continue;
                };
                let is_active = matches!(
                    snap.run_state.phase,
                    RunPhase::Starting | RunPhase::Running | RunPhase::WaitingApproval | RunPhase::Cancelling
                );
                if !is_active && (snap.messages.is_empty() || snap.canonical_meta.archived) {
                    continue;
                }
                if target.runtime_binding.is_some() && self.persisted_binding(&key) != target.runtime_binding {
                    continue;
                }
                let cfg = self.session_config(&key);
                // A shared Hub generation can outlive an account switch. An old
                // cloud snapshot is not a row for this native account merely because
                // its runtime/generation match. Keep the local fallback independent.
                if cfg.cloud && (cloud_account.is_none() || cfg.cloud_account.as_deref() != cloud_account.as_deref()) {
                    continue;
                }
                let raw_title = snap
                    .canonical_meta
                    .title
                    .as_deref()
                    .filter(|s| !s.trim().is_empty())
                    .or_else(|| {
                        snap.messages.iter().find_map(|m| {
                            if m.role == "user" && !m.text.trim().is_empty() {
                                Some(m.text.as_str())
                            } else {
                                None
                            }
                        })
                    })
                    .unwrap_or("Antigravity");
                let cleaned = if snap.canonical_meta.title.as_deref().is_some_and(|title| !title.trim().is_empty()) {
                    crate::session_runtime::sync::clean_history_title(raw_title)
                } else { crate::session_runtime::sync::automatic_title_seed(&crate::session_runtime::sync::clean_history_title(raw_title)) };
                let title = if cleaned.is_empty() { "Antigravity".to_owned() } else { cleaned };
                let mut native_ext = json!({
                    "archived": snap.canonical_meta.archived,
                    "config": cfg.to_config_summary(),
                });
                cfg.publish_cloud(&mut native_ext);
                if let Some((runtime, generation)) = target.runtime_binding.as_ref() {
                    native_ext["agyHub"] = json!({"runtimeId": runtime, "generation": generation});
                }
                summaries.push(SessionSummary {
                    key,
                    title,
                    cwd: if cfg.cloud { None } else { snap.canonical_meta.cwd.clone() },
                    updated_at_ms: snap.updated_at_ms,
                    phase: snap.run_state.phase,
                    native_ext,
                    pending_approval_count: snap.pending_approvals.len() as u32,
                    canonical_meta: snap.canonical_meta.clone(),
                });
            }
            summaries.sort_by(|a, b| b.updated_at_ms.cmp(&a.updated_at_ms));
            Ok(summaries)
        })
    }

    pub(super) fn create_session_native<'a>(
        &'a self,
        ctx: &'a DriverContext,
        params: Value,
    ) -> BoxFuture<'a, Result<SessionSnapshot, DriverError>> {
        Box::pin(async move {
            let project = params["cloudProjectId"].as_str().filter(|id| !id.trim().is_empty());
            if params["cloud"] == true && project.is_none() { return Err(DriverError::bad_request("Select an AGY cloud project before starting a new cloud session")); }
            let scoped=self.ready_creation_context(ctx,&params).await?;let ctx=&scoped;
            let target = self.resolve_target(ctx, &params).await?;
            let lease = if let Some(project) = project {
                let (runtime, generation) = target.runtime_binding.as_ref().ok_or_else(|| DriverError::unavailable("AGY cloud Hub is unavailable"))?;
                let lease = CloudHubOwner::acquire(Some(runtime), Some(*generation), &ctx.profile).await.map_err(DriverError::unavailable)?;
                if lease.endpoint.base_url != target.base_url || lease.endpoint.csrf != target.csrf || lease.endpoint.framed_header != target.framed_header { return Err(DriverError::conflict("AGY cloud Hub changed")); }
                crate::services::agy_extras::cloud_projects::verify_creation(&lease, &params["cloudOwner"], project).await.map_err(DriverError::conflict)?;
                Some(lease)
            } else { None };
            let (requested_id, req_body) = build_start_cascade_request(&params);
            let resp = self
                .rpc(&target, "StartCascade", &req_body, DEFAULT_RPC_TIMEOUT)
                .await.map_err(|mut err| { if lease.is_some() && (err.status.is_server_error() || err.outcome.is_none()) { err.outcome = Some("unknown"); } err })?;
            let cascade_id = resp["cascadeId"]
                .as_str()
                .map(str::trim)
                .filter(|s| !s.is_empty())
                .map(str::to_owned)
                .unwrap_or(requested_id);
            let key = SessionKey::validated(&ctx.profile, ProviderId::Agy, cascade_id)
                .map_err(DriverError::bad_request)?;
            if let Some(lease) = lease.as_ref() { lease.verify().await.map_err(|message| DriverError { status: axum::http::StatusCode::CONFLICT, message: format!("AGY StartCascade result unconfirmed: {message}"), outcome: Some("unknown") })?; }
            let mut cfg = self.update_session_config(&key, &params);
            if let (Some(project), Some(lease)) = (project, lease.as_ref()) {
                cfg.observe_cloud(&json!({"cloud":true, "cloudProjectId":project, "cloudEnvironmentId":resp["projectEnvInfo"]["environmentId"], "cloudAccount":lease.account}));
                self.session_configs.lock().unwrap_or_else(|e| e.into_inner()).insert(key.clone(), cfg.clone());
            }
            let mut snap = SessionSnapshot::empty(key.clone());
            snap.config_options = build_config_options(&cfg);
            snap.native_ext = json!({
                "workspaceUris": req_body.get("workspaceUris").cloned().unwrap_or(Value::Null),
                "parentConversationId": req_body.get("parentConversationId").cloned().unwrap_or(Value::Null),
                "trajectoryType": req_body.get("trajectoryType").cloned().unwrap_or(Value::Null),
                "projectEnvInfo": resp.get("projectEnvInfo").cloned().unwrap_or(Value::Null),
                "config": cfg.to_config_summary(),
            });
            cfg.publish_cloud(&mut snap.native_ext);
            self.record_hub(ctx, &mut snap, &target).await.map_err(|mut err| { if lease.is_some() { err.outcome = Some("unknown"); } err })?;
            let stored = self.store.replace_snapshot(snap);
            if params["startStream"].as_bool().unwrap_or(false) {
                self.ensure_state_stream(ctx, &key, &target);
            }
            Ok(stored)
        })
    }

    pub(super) fn resume_session_native<'a>(
        &'a self,
        ctx: &'a DriverContext,
        key: &'a SessionKey,
        params: Value,
    ) -> BoxFuture<'a, Result<SessionSnapshot, DriverError>> {
        Box::pin(async move {
            let scoped=self.ready_session_context(ctx,key,&params).await?;let ctx=&scoped;
            let target = self.resolve_session_target(ctx, key, &params, true).await?;
            if params["cloud"] == true && self.session_config(key).cloud_account.is_none() {
                self.confirm_cloud_identity(ctx, key, &target).await?;
            }
            let mut req = Map::new();
            req.insert("cascadeId".to_owned(), json!(key.conversation_id));
            req.insert(
                "trajectoryVerbosity".to_owned(),
                json!(
                    params["trajectoryVerbosity"]
                        .as_str()
                        .filter(|s| !s.is_empty())
                        .unwrap_or("CLIENTTRAJECTORYVERBOSITY_CLIENT_TRAJECTORY_VERBOSITY_PROD_UI")
                ),
            );
            if let Some(dr) = params["disableRehydration"].as_bool() {
                req.insert("disableRehydration".to_owned(), json!(dr));
            }
            let existing = self.store.snapshot(key);
            if let Some(live) = existing.as_ref().filter(|s| {
                matches!(
                    s.run_state.phase,
                    RunPhase::Starting | RunPhase::Running | RunPhase::WaitingApproval | RunPhase::Cancelling
                ) && self.persisted_binding(key) == target.runtime_binding
            }) {
                if params["attachStream"].as_bool().unwrap_or(true) {
                    self.ensure_state_stream(ctx, key, &target);
                }
                return Ok(live.clone());
            }
            let expected = existing.as_ref().map_or(0, |s| s.revision);
            let resp = self
                .rpc(
                    &target,
                    "GetCascadeTrajectorySteps",
                    &Value::Object(req),
                    DEFAULT_RPC_TIMEOUT,
                )
                .await?;
            let steps = resp["steps"].as_array().ok_or_else(|| DriverError::unavailable("AGY Hub did not confirm this session's history"))?;
            if steps.iter().any(|step| !step.is_object()) || existing.as_ref().is_some_and(|old| {
                let observed = old.native_ext["stepCount"].as_u64().unwrap_or(0);
                (steps.len() as u64) < observed || (steps.is_empty() && !old.messages.is_empty())
            }) {
                return Err(DriverError::conflict("AGY history response is incomplete; retain observed session"));
            }
            let mut snapshot = snapshot_from_steps_with_store(Some(&self.store), key, steps, existing.as_ref());
            let mut cfg = self.session_config(key);
            if cfg.cloud {
                if cfg.model.is_none() {
                    cfg.model = steps.iter().rev().find_map(|step| step.pointer("/userInput/userConfig/plannerConfig/planModel").and_then(Value::as_str).filter(|model| !model.is_empty()).map(str::to_owned));
                }
                cfg.publish_cloud(&mut snapshot.native_ext);
                snapshot.native_ext["config"] = cfg.to_config_summary();
                snapshot.config_options = build_config_options(&cfg);
                self.session_configs.lock().unwrap_or_else(|e| e.into_inner()).insert(key.clone(), cfg);
            }
            if let Some(old) = &existing {
                let lost_user = old.messages.iter().filter(|m| m.role == "user" && !m.text.is_empty()).any(|m| {
                    !snapshot.messages.iter().any(|n| n.role == "user" && n.id == m.id && !n.text.is_empty())
                });
                let lost_tool = old.messages.iter().flat_map(|m| &m.tool_calls).any(|tool| {
                    !snapshot.messages.iter().flat_map(|m| &m.tool_calls).any(|new| new.id == tool.id)
                });
                if lost_user || lost_tool || (!old.messages.is_empty() && snapshot.messages.is_empty()) {
                    return Err(DriverError::conflict("AGY history omits observed messages or tools"));
                }
            }
            let current_binding = self.persisted_binding(key);
            if current_binding.as_ref().zip(target.runtime_binding.as_ref()).is_some_and(|(active, resumed)| active.0 != resumed.0) {
                return Err(DriverError::conflict("AGY session owner changed during resume"));
            }
            self.record_hub(ctx, &mut snapshot, &target).await?;
            let stored = match self.store.replace_snapshot_at_revision(snapshot, Some(expected)) {
                Some(stored) => stored,
                None => {
                    if current_binding == target.runtime_binding {
                        if let Some(live) = self.store.snapshot(key) {
                            if params["attachStream"].as_bool().unwrap_or(true) {
                                self.ensure_state_stream(ctx, key, &target);
                            }
                            return Ok(live);
                        }
                    }
                    return Err(DriverError::conflict("AGY live history advanced during resume; retain newer session"));
                }
            };
            if current_binding != target.runtime_binding {
                stop_keyed_stream(&self.active_streams, key);
            }
            if params["attachStream"].as_bool().unwrap_or(true) {
                self.ensure_state_stream(ctx, key, &target);
            }
            Ok(stored)
        })
    }

    pub(super) fn fork_session_native<'a>(
        &'a self,
        ctx: &'a DriverContext,
        key: &'a SessionKey,
        params: Value,
    ) -> BoxFuture<'a, Result<SessionSnapshot, DriverError>> {
        Box::pin(async move {
            let target = self.resolve_session_target(ctx, key, &params, false).await?;
            let source_cfg = self.session_config(key);
            let lease = if source_cfg.cloud {
                let expected = source_cfg.cloud_account.as_deref().ok_or_else(|| DriverError::conflict("AGY cloud fork source account is unavailable"))?;
                let (runtime,generation) = target.runtime_binding.as_ref().ok_or_else(|| DriverError::conflict("AGY cloud fork source Hub is unavailable"))?;
                let lease = CloudHubOwner::acquire(Some(runtime),Some(*generation),&ctx.profile).await.map_err(DriverError::unavailable)?;
                if lease.account != expected || lease.endpoint.base_url != target.base_url || lease.endpoint.csrf != target.csrf || lease.endpoint.framed_header != target.framed_header { return Err(DriverError::conflict("AGY cloud fork source owner changed")); }
                Some(lease)
            } else { None };
            let target_step = if let Some(step) = params["forkAtStepIndex"]
                .as_i64()
                .or_else(|| params["stepIndex"].as_i64())
            {
                if step < 0 {
                    return Err(DriverError::bad_request("forkAtStepIndex must be >= 0"));
                }
                i32::try_from(step)
                    .map_err(|_| DriverError::bad_request("forkAtStepIndex out of range"))?
            } else {
                let steps_resp = self
                    .rpc(
                        &target,
                        "GetCascadeTrajectorySteps",
                        &json!({
                            "cascadeId": key.conversation_id,
                            "trajectoryVerbosity": "CLIENTTRAJECTORYVERBOSITY_CLIENT_TRAJECTORY_VERBOSITY_UNSPECIFIED"
                        }),
                        DEFAULT_RPC_TIMEOUT,
                    )
                    .await?;
                let count = steps_resp["steps"].as_array().map(Vec::len).unwrap_or(0);
                if count == 0 {
                    return Err(DriverError::conflict(
                        "Cannot fork AGY conversation with zero trajectory steps",
                    ));
                }
                (count - 1) as i32
            };

            let req = build_fork_request(key, target_step, &params, source_cfg.cloud);
            let resp = self
                .rpc(
                    &target,
                    "ForkConversation",
                    &req,
                    DEFAULT_RPC_TIMEOUT,
                )
                .await.map_err(|mut err| { if source_cfg.cloud && (err.status.is_server_error() || err.outcome.is_none()) { err.outcome=Some("unknown"); } err })?;
            let new_id = resp["newCascadeId"]
                .as_str()
                .map(str::trim)
                .filter(|s| !s.is_empty())
                .ok_or_else(|| {
                    DriverError::internal("AGY ForkConversation returned no newCascadeId")
                })?
                .to_owned();
            let new_key = SessionKey::validated(&ctx.profile, ProviderId::Agy, new_id)
                .map_err(DriverError::bad_request)?;
            let mut snap = SessionSnapshot::empty(new_key.clone());
            snap.native_ext = json!({
                "forkedFrom": key.conversation_id,
                "forkedAtStepIndex": resp["forkedAtStepIndex"].as_i64().unwrap_or(target_step as i64),
                "newWorkspaceUri": resp["newWorkspaceUri"],
                "warnings": resp["warnings"],
            });
            if let Some(lease)=lease.as_ref() {
                let (_, rows) = self.list_cloud_summaries(ctx, &target).await.map_err(|e| cloud_fork_unconfirmed(e.message))?;
                let row = rows.into_iter().find(|row| row.key == new_key).ok_or_else(|| cloud_fork_unconfirmed("native cloud inventory has not published the fork; refresh history".into()))?;
                let cfg = cloud_fork_config(&source_cfg, &row.native_ext).map_err(cloud_fork_unconfirmed)?;
                lease.verify().await.map_err(cloud_fork_unconfirmed)?;
                snap.native_ext.as_object_mut().unwrap().remove("newWorkspaceUri");
                cfg.publish_cloud(&mut snap.native_ext);
                snap.native_ext["config"] = cfg.to_config_summary();
                snap.config_options = build_config_options(&cfg);
                self.session_configs.lock().unwrap_or_else(|e|e.into_inner()).insert(new_key, cfg);
            }
            self.record_hub(ctx, &mut snap, &target).await.map_err(|mut err| {if source_cfg.cloud {err.outcome=Some("unknown");} err})?;
            Ok(self.store.replace_snapshot(snap))
        })
    }

}

fn build_fork_request(key:&SessionKey, target_step:i32, params:&Value, cloud:bool) -> Value {
    let mut req = Map::new();
    req.insert("sourceCascadeId".to_owned(), json!(key.conversation_id));
    req.insert("forkAtStepIndex".to_owned(), json!(target_step));
    // Cloud parent owns its execution. Never feed it host/selected local workspace overrides.
    if !cloud {
        if let Some(ws_target) = params["targetForkWorkspace"].as_str().filter(|s| !s.is_empty()) {
            req.insert("targetForkWorkspace".to_owned(), json!(ws_target));
        }
        if let Some(uris) = params["sourceWorkspaceUris"].as_array().filter(|a| !a.is_empty()) {
            req.insert("sourceWorkspaceUris".to_owned(), Value::Array(uris.clone()));
        }
    }
    Value::Object(req)
}

fn cloud_fork_config(source: &SessionCascadeConfig, native: &Value) -> Result<SessionCascadeConfig,String> {
    if !source.cloud || native["cloud"] != true || source.cloud_account.is_none() || source.cloud_account.as_deref() != native["cloudAccount"].as_str() {
        return Err("native fork cloud account was not confirmed".into());
    }
    // Project and environment belong to the new native cascade, not the parent.
    let mut cfg = source.clone();
    cfg.cloud_project_id=None; cfg.cloud_environment_id=None; cfg.discovered_hub=None;
    cfg.queued_operations.clear();
    cfg.observe_cloud(native);
    if let Some(model)=native["planModel"].as_str().filter(|model|!model.is_empty()) { cfg.model=Some(model.to_owned()); }
    Ok(cfg)
}

fn cloud_fork_unconfirmed(message:String) -> DriverError {
    DriverError { status:axum::http::StatusCode::CONFLICT, message:format!("AGY cloud fork outcome unconfirmed: {message}"), outcome:Some("unknown") }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn cloud_fork_uses_native_identity_and_never_local_workspace() {
        let key=SessionKey::validated("work",ProviderId::Agy,"cloud-source").unwrap();
        let params=json!({"targetForkWorkspace":"file:///local","sourceWorkspaceUris":["file:///local"]});
        let request=build_fork_request(&key,4,&params,true);
        assert_eq!(request,json!({"sourceCascadeId":"cloud-source","forkAtStepIndex":4}));
        assert_eq!(build_fork_request(&key,4,&params,false)["targetForkWorkspace"],"file:///local");
        let mut source=SessionCascadeConfig::default();
        source.observe_cloud(&json!({"cloud":true,"cloudProjectId":"old-project","cloudEnvironmentId":"old-env","cloudAccount":"hash","planModel":"MODEL_CLOUD"}));
        let new=cloud_fork_config(&source,&json!({"cloud":true,"cloudAccount":"hash","cloudEnvironmentId":"new-env"})).unwrap();
        assert!(new.cloud_project_id.is_none()); assert_eq!(new.cloud_environment_id.as_deref(),Some("new-env"));
        assert_eq!(new.to_proto_json()["plannerConfig"]["planModel"],"MODEL_CLOUD");
        assert!(cloud_fork_config(&source,&json!({"cloud":true,"cloudAccount":"other"})).is_err());
        assert!(cloud_fork_config(&source,&json!({"cloud":false,"cloudAccount":"hash"})).is_err());
    }
}
