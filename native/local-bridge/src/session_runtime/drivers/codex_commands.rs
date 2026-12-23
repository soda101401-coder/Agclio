use super::*;

impl CodexDriver {
    fn stage_offline_config(&self, key: &SessionKey, normalized: &Value) -> Value {
        let mut pending = self
            .store
            .snapshot(key)
            .and_then(|s| s.native_ext.get("pendingConfig").cloned())
            .and_then(|v| v.as_object().cloned())
            .unwrap_or_default();
        if let Some(obj) = normalized.as_object() {
            for (k, v) in obj {
                if k == "threadId" {
                    continue;
                }
                pending.insert(k.clone(), v.clone());
            }
        }
        let merged = Value::Object(pending);
        merge_config_options(&self.store, key, extract_config_options(&merged));
        self.store.apply_delta(
            key,
            SessionDelta::NativeExtPatched {
                patch: json!({ "pendingConfig": merged.clone() }),
            },
        );
        merged
    }

    async fn flush_pending_config(
        &self,
        ctx: &DriverContext,
        key: &SessionKey,
        override_pending: Option<Value>,
    ) {
        let pending = override_pending.or_else(|| {
            self.store
                .snapshot(key)
                .and_then(|s| s.native_ext.get("pendingConfig").cloned())
        });
        let Some(mut payload) = pending.filter(|v| v.as_object().is_some_and(|m| !m.is_empty())) else {
            return;
        };
        payload["threadId"] = json!(key.conversation_id);
        if let Ok(reply) = self
            .rpc(ctx, "thread/settings/update", payload.clone(), Duration::from_secs(15))
            .await
        {
            if let Ok(result) = extract_rpc_result(&reply) {
                let settings = if result["threadSettings"].is_object() {
                    &result["threadSettings"]
                } else {
                    &payload
                };
                let mut opts = extract_config_options(settings);
                if opts.is_empty() {
                    opts = extract_config_options(&payload);
                }
                merge_config_options(&self.store, key, opts);
                self.store.apply_delta(
                    key,
                    SessionDelta::NativeExtPatched {
                        patch: json!({ "pendingConfig": Value::Null }),
                    },
                );
            }
        }
    }
}

impl ProviderDriver for CodexDriver {
    fn id(&self) -> ProviderId {
        ProviderId::Codex
    }

    fn capabilities(&self) -> crate::session_runtime::types::ProviderCapabilities {
        crate::session_runtime::types::ProviderCapabilities {
            provider: ProviderId::Codex,
            protocol: "app-server".to_owned(),
            permission_model: "codex_sandbox_and_policy".to_owned(),
            supports_delete: true,
            supports_rename: true,
            supports_archive: true,
            supports_fork: true,
            supports_compact: true,
            supports_revert: true,
            supports_steer: true,
            supports_queue: true,
            supports_slash_commands: true,
            supports_mcp: true,
            native_actions_complete: true,
            settings: crate::session_runtime::types::ProviderSettingsCapabilities {
                supports_hooks: true,
                supports_rules: true,
                supports_instructions: true,
                ..Default::default()
            },
            native_actions: vec![
                "turn/steer".to_owned(),
                "review/start".to_owned(),
                "model/list".to_owned(),
                "collaborationMode/list".to_owned(),
                "skills/list".to_owned(),
                "hooks/list".to_owned(),
                "mcpServerStatus/list".to_owned(),
                "mcpServer/oauth/login".to_owned(),
                "thread/read".to_owned(),
                history::EXPORT_ACTION.to_owned(),
                history::EDIT_ACTION.to_owned(),
                "thread/memory/read".to_owned(),
                "thread/goal/dispatch".to_owned(),
                "thread/goal/get".to_owned(),
                "thread/goal/set".to_owned(),
                "thread/goal/clear".to_owned(),
                "thread/queue/list".to_owned(),
                "thread/queue/add".to_owned(),
                "thread/queue/delete".to_owned(),
                "thread/queue/start".to_owned(),
                "account/read".to_owned(),
                "account/rateLimits/read".to_owned(),
                "account/login/start".to_owned(),
                "account/login/cancel".to_owned(),
                "account/logout".to_owned(),
                "account.read".to_owned(),
                "account_read".to_owned(),
                "account.login.start".to_owned(),
                "login_start".to_owned(),
                "account.login.cancel".to_owned(),
                "login_cancel".to_owned(),
                "account.logout".to_owned(),
                "logout".to_owned(),
                "account.rateLimits.read".to_owned(),
                "rate_limits".to_owned(),
                "model.list".to_owned(),
                "models".to_owned(),
                "collaboration_modes".to_owned(),
                "queue_add".to_owned(),
                "queue_list".to_owned(),
                "queue_start".to_owned(),
                "queue_delete".to_owned(),
                "review_start".to_owned(),
                "hooks_list".to_owned(),
                "goal_get".to_owned(),
                "goal_set".to_owned(),
                "goal_clear".to_owned(),
                "memory_read".to_owned(),
                "mcp_oauth_login".to_owned(),
                "mcp_status".to_owned(),
                "skills_list".to_owned(),
            ],
        }
    }

    fn list_sessions<'a>(
        &'a self,
        ctx: &'a DriverContext,
    ) -> BoxFuture<'a, Result<Vec<SessionSummary>, DriverError>> {
        Box::pin(async move {
            let reply = self
                .rpc(ctx, "thread/list", json!({}), Duration::from_secs(30))
                .await?;
            let result = extract_rpc_result(&reply)?;
            let rows = result["data"]
                .as_array()
                .or_else(|| result["threads"].as_array())
                .cloned()
                .unwrap_or_default();
            let mut summaries = Vec::with_capacity(rows.len());
            for row in rows {
                let Some(id) = row["id"].as_str().filter(|s| !s.is_empty()) else {
                    continue;
                };
                let Ok(key) = SessionKey::validated(&ctx.profile, ProviderId::Codex, id) else {
                    continue;
                };
                let title = row["name"]
                    .as_str()
                    .filter(|s| !s.is_empty())
                    .or_else(|| row["preview"].as_str())
                    .or_else(|| row["title"].as_str())
                    .unwrap_or("Codex")
                    .to_owned();
                let cwd = row["cwd"].as_str().map(str::to_owned);
                let updated_at_ms = row["updatedAt"]
                    .as_i64()
                    .or_else(|| row["createdAt"].as_i64())
                    .unwrap_or_else(now_ms);
                let phase = self
                    .store
                    .snapshot(&key)
                    .map_or(RunPhase::Idle, |s| s.run_state.phase);
                summaries.push(SessionSummary {
                    key,
                    title,
                    cwd,
                    updated_at_ms,
                    phase,
                    native_ext: json!({
                        "model": row["model"],
                        "archived": row["archived"].as_bool().unwrap_or(false),
                    }),
                    pending_approval_count: 0,
                    canonical_meta: Default::default(),
                });
            }
            Ok(summaries)
        })
    }

    fn create_session<'a>(
        &'a self,
        ctx: &'a DriverContext,
        params: Value,
    ) -> BoxFuture<'a, Result<SessionSnapshot, DriverError>> {
        Box::pin(async move {
            let params = if params.is_object() { params } else { json!({}) };
            let (reply, team) = self.team_launch_rpc(ctx, "thread/start", params).await?;
            let result = extract_rpc_result(&reply)?;
            let thread_id = result["thread"]["id"]
                .as_str()
                .or_else(|| result["threadId"].as_str())
                .filter(|s| !s.is_empty())
                .ok_or_else(|| DriverError::internal("Codex thread/start returned no thread id"))?;
            let key = SessionKey::validated(&ctx.profile, ProviderId::Codex, thread_id)
                .map_err(DriverError::internal)?;
            let mut snapshot = SessionSnapshot::empty(key);
            snapshot.config_options = extract_config_options(result);
            snapshot.native_ext = json!({ "thread": result["thread"] });
            if let Some((codex, launch)) = team {
                self.attach_team_projection(&codex, &mut snapshot, result, launch).await;
            }
            Ok(self.store.replace_snapshot(snapshot))
        })
    }

    fn resume_session<'a>(
        &'a self,
        ctx: &'a DriverContext,
        key: &'a SessionKey,
        mut params: Value,
    ) -> BoxFuture<'a, Result<SessionSnapshot, DriverError>> {
        Box::pin(async move {
            if !params.is_object() {
                params = json!({});
            }
            params["threadId"] = json!(key.conversation_id);
            #[cfg(test)]
            if let CodexSource::Mock(handler, _) = &self.source {
                let reply = handler("thread/resume", params);
                return Ok(self.store.replace_snapshot(build_codex_snapshot(key, extract_rpc_result(&reply)?)));
            }
            let (reply, team) = self.team_launch_rpc(ctx, "thread/resume", params).await?;
            let (codex, launch) = team.ok_or_else(|| DriverError::internal("Missing Codex runtime"))?;
            let result = extract_rpc_result(&reply)?;
            if result["thread"]["id"].as_str() != Some(key.conversation_id.as_str()) {
                return Err(DriverError::internal("Codex resumed an unexpected thread"));
            }
            let prior_pending = self
                .store
                .snapshot(key)
                .and_then(|s| s.native_ext.get("pendingConfig").cloned())
                .filter(|v| v.as_object().is_some_and(|m| !m.is_empty()));
            let mut snapshot = build_codex_snapshot(key, result);
            self.attach_team_projection(&codex, &mut snapshot, result, launch).await;
            let published = publish_codex_resume(&self.store, &codex.native_requests(), snapshot)
                .await
                .ok_or_else(|| DriverError::unavailable("Codex app-server stopped during resume"))?;
            if let Some(pending) = prior_pending {
                self.flush_pending_config(ctx, key, Some(pending)).await;
                return Ok(self.store.snapshot(key).unwrap_or(published));
            }
            Ok(published)
        })
    }

    fn send_turn<'a>(
        &'a self,
        ctx: &'a DriverContext,
        key: &'a SessionKey,
        input: Value,
        attachments: Vec<SessionAttachment>,
        mut params: Value,
        timeout_ms: Option<u64>,
    ) -> BoxFuture<'a, Result<Value, DriverError>> {
        Box::pin(async move {
            if !params.is_object() {
                params = json!({});
            }
            let rollout = self.rollout_paths(ctx);
            let inputs = build_codex_turn_inputs(&input, &attachments, &params, rollout).await?;
            if inputs.is_empty() {
                return Err(DriverError::bad_request(
                    "Codex send requires non-empty input or attachments",
                ));
            }
            // Flush any settings changed while Codex was sleeping before starting the turn.
            let pending_before = self
                .store
                .snapshot(key)
                .and_then(|s| s.native_ext.get("pendingConfig").cloned())
                .filter(|v| v.as_object().is_some_and(|m| !m.is_empty()));
            if let Some(ref pending) = pending_before {
                self.flush_pending_config(ctx, key, Some(pending.clone())).await;
                if let (Some(p_obj), Some(src)) = (params.as_object_mut(), pending.as_object()) {
                    for field in ["model", "effort", "approvalPolicy", "sandboxPolicy", "collaborationMode"] {
                        if !p_obj.contains_key(field) {
                            if let Some(val) = src.get(field) {
                                p_obj.insert(field.to_owned(), val.clone());
                            }
                        }
                    }
                }
            }
            params["threadId"] = json!(key.conversation_id);
            params["input"] = Value::Array(inputs);
            apply_permission_overrides(&mut params, true)?;
            self.note_team_turn_policy(ctx, key, &params);
            // Only native turn notifications may change the run state; the RPC
            // can fail before dispatch or return after the native turn has ended.
            let limit = Duration::from_millis(timeout_ms.unwrap_or(120_000).clamp(1, 600_000));
            let reply = self.rpc(ctx, "turn/start", params, limit).await?;
            extract_rpc_result(&reply)?;
            Ok(reply)
        })
    }

    fn cancel_turn<'a>(
        &'a self,
        ctx: &'a DriverContext,
        key: &'a SessionKey,
    ) -> BoxFuture<'a, Result<Value, DriverError>> {
        Box::pin(async move {
            let codex = self.resolve_codex(ctx)?;
            let turn = self.store.inspect_snapshot(key, |snap| {
                (snap.revision, snap.run_state.active_turn_id.clone())
            });
            let deadline = Instant::now() + Duration::from_secs(30);
            let reply = codex_stdio::session_routes::cancel_turn(
                &codex,
                &key.conversation_id,
                deadline,
            )
            .await;
            if reply["success"] != true {
                return Err(DriverError::internal(
                    reply["error"].as_str().unwrap_or("Codex cancel failed"),
                ));
            }
            if reply["result"]["status"].as_str() == Some("alreadyIdle") {
                if let Some((revision, _)) = turn {
                    self.store.apply_delta_if(
                        key,
                        SessionDelta::RunStateChanged {
                            run_state: RunState::default(),
                        },
                        |snapshot| {
                            snapshot.is_some_and(|snap| {
                                snap.revision == revision
                                    && matches!(
                                        snap.run_state.phase,
                                        RunPhase::Starting
                                            | RunPhase::Running
                                            | RunPhase::WaitingApproval
                                            | RunPhase::Cancelling
                                    )
                            })
                        },
                    );
                }
            } else {
                self.store.mark_turn_cancelling(key, turn);
            }
            Ok(reply)
        })
    }

    fn respond_approval<'a>(
        &'a self,
        ctx: &'a DriverContext,
        key: &'a SessionKey,
        request_id: &'a str,
        result: Option<Value>,
        error: Option<Value>,
    ) -> BoxFuture<'a, Result<Value, DriverError>> {
        Box::pin(async move {
            let codex = self.resolve_codex(ctx)?;
            let reply = codex.reply_request(
                request_id.to_owned(), Some(key.conversation_id.clone()), result, error,
            ).await;
            if reply["outcome"].as_str() == Some("notDispatched") {
                return Err(DriverError::bad_request(reply["error"].as_str().unwrap_or("Codex reply not sent")));
            }
            extract_rpc_result(&reply)?;
            // The write acknowledgement does not settle the native request.
            Ok(reply)
        })
    }

    fn set_config<'a>(
        &'a self,
        ctx: &'a DriverContext,
        key: &'a SessionKey,
        patch: Value,
    ) -> BoxFuture<'a, Result<Value, DriverError>> {
        Box::pin(async move {
            let mut normalized = normalize_codex_config_patch(&patch)?;
            if super::team::turn_denies_team(&normalized) { self.note_team_turn_policy(ctx, key, &normalized); }
            normalized["threadId"] = json!(key.conversation_id);
            let reply = match self
                .rpc(
                    ctx,
                    "thread/settings/update",
                    normalized.clone(),
                    Duration::from_secs(30),
                )
                .await
            {
                Ok(r) => r,
                Err(err) if err.status == axum::http::StatusCode::SERVICE_UNAVAILABLE => {
                    let pending = self.stage_offline_config(key, &normalized);
                    return Ok(json!({
                        "success": true,
                        "deferred": true,
                        "appliedWhen": "next_wake",
                        "pendingConfig": pending,
                    }));
                }
                Err(err) => return Err(err),
            };
            let result = extract_rpc_result(&reply)?;
            let settings = if result["threadSettings"].is_object() {
                &result["threadSettings"]
            } else {
                &normalized
            };
            let mut opts = extract_config_options(settings);
            if opts.is_empty() {
                opts = extract_config_options(&normalized);
            }
            merge_config_options(&self.store, key, opts);
            Ok(reply)
        })
    }

    fn delete_session<'a>(
        &'a self,
        ctx: &'a DriverContext,
        key: &'a SessionKey,
    ) -> BoxFuture<'a, Result<Value, DriverError>> {
        Box::pin(async move {
            let params = json!({ "threadId": key.conversation_id });
            let mut reply = self
                .rpc(ctx, "thread/delete", params.clone(), Duration::from_secs(30))
                .await?;
            if reply["success"] != true && is_method_not_found(&reply) {
                reply = self
                    .rpc(ctx, "thread/archive", params, Duration::from_secs(30))
                    .await?;
            }
            extract_rpc_result(&reply)?;
            Ok(reply)
        })
    }

    fn rename_session<'a>(
        &'a self,
        ctx: &'a DriverContext,
        key: &'a SessionKey,
        title: String,
    ) -> BoxFuture<'a, Result<Value, DriverError>> {
        Box::pin(async move {
            let reply = self
                .rpc(
                    ctx,
                    "thread/name/set",
                    json!({ "threadId": key.conversation_id, "name": title }),
                    Duration::from_secs(30),
                )
                .await?;
            extract_rpc_result(&reply)?;
            self.store.apply_delta(
                key,
                SessionDelta::NativeExtPatched {
                    patch: json!({ "title": title }),
                },
            );
            Ok(reply)
        })
    }

    fn archive_session<'a>(
        &'a self,
        ctx: &'a DriverContext,
        key: &'a SessionKey,
        archived: bool,
    ) -> BoxFuture<'a, Result<Value, DriverError>> {
        Box::pin(async move {
            let method = if archived {
                "thread/archive"
            } else {
                "thread/unarchive"
            };
            let reply = self
                .rpc(
                    ctx,
                    method,
                    json!({ "threadId": key.conversation_id }),
                    Duration::from_secs(30),
                )
                .await?;
            extract_rpc_result(&reply)?;
            self.store.apply_delta(
                key,
                SessionDelta::NativeExtPatched {
                    patch: json!({ "archived": archived }),
                },
            );
            Ok(reply)
        })
    }

    fn fork_session<'a>(
        &'a self,
        ctx: &'a DriverContext,
        key: &'a SessionKey,
        mut params: Value,
    ) -> BoxFuture<'a, Result<SessionSnapshot, DriverError>> {
        Box::pin(async move {
            if !params.is_object() {
                params = json!({});
            }
            params["threadId"] = json!(key.conversation_id);
            let reply = self
                .rpc(ctx, "thread/fork", params, Duration::from_secs(60))
                .await?;
            let result = extract_rpc_result(&reply)?;
            let new_id = result["thread"]["id"]
                .as_str()
                .or_else(|| result["threadId"].as_str())
                .filter(|s| !s.is_empty())
                .ok_or_else(|| DriverError::internal("Codex thread/fork returned no thread id"))?;
            let new_key = SessionKey::validated(&ctx.profile, ProviderId::Codex, new_id)
                .map_err(DriverError::internal)?;
            let mut snap = SessionSnapshot::empty(new_key);
            snap.config_options = extract_config_options(result);
            snap.native_ext = json!({ "thread": result["thread"] });
            Ok(self.store.replace_snapshot(snap))
        })
    }

    fn compact_session<'a>(
        &'a self,
        ctx: &'a DriverContext,
        key: &'a SessionKey,
        _params: Value,
    ) -> BoxFuture<'a, Result<Value, DriverError>> {
        Box::pin(async move {
            let reply = self.rpc(ctx, "thread/compact/start",
                json!({"threadId": key.conversation_id}), Duration::from_secs(60)).await?;
            // An empty native response only acknowledges the request. The
            // existing contextCompaction and token-usage events own UI state.
            extract_rpc_result(&reply)?;
            Ok(reply)
        })
    }

    fn revert_session<'a>(
        &'a self,
        ctx: &'a DriverContext,
        key: &'a SessionKey,
        mut params: Value,
    ) -> BoxFuture<'a, Result<Value, DriverError>> {
        Box::pin(async move {
            if !params.is_object() {
                params = json!({});
            }
            params["threadId"] = json!(key.conversation_id);
            let has_before_turn = params.get("beforeTurnId").is_some();
            let mut reply = self
                .rpc(
                    ctx,
                    "thread/rollback",
                    params.clone(),
                    Duration::from_secs(30),
                )
                .await?;
            if reply["success"] != true && (is_method_not_found(&reply) || has_before_turn) {
                let fallback = self
                    .rpc(ctx, "thread/revert", params, Duration::from_secs(30))
                    .await?;
                if fallback["success"] == true || is_method_not_found(&reply) {
                    reply = fallback;
                }
            }
            extract_rpc_result(&reply)?;
            Ok(reply)
        })
    }

    fn native_action<'a>(
        &'a self,
        ctx: &'a DriverContext,
        key: &'a SessionKey,
        action: &'a str,
        params: Value,
    ) -> BoxFuture<'a, Result<Value, DriverError>> {
        Box::pin(async move {
            match action {
                history::EXPORT_ACTION => return self.export_history(ctx, key).await,
                history::EDIT_ACTION => return self.edit_history_message(ctx, key, &params).await,
                _ => {}
            }
            if matches!(action, "team_deliver" | "team_release") {
                return self.team_action(ctx, key, action, &params).await;
            }
            let (method, rpc_params, timeout) =
                resolve_codex_native_action(action, &key.conversation_id, params)?;
            let reply = self.rpc(ctx, method, rpc_params, timeout).await?;
            extract_rpc_result(&reply)?;
            Ok(reply)
        })
    }
}
