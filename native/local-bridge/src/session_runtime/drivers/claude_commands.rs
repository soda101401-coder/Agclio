use super::*;

impl ClaudeDriver {
    fn stage_offline_config(&self, key: &SessionKey, requests: &[Value]) -> Value {
        let mut pending = self
            .store
            .snapshot(key)
            .and_then(|s| s.native_ext.get("pendingConfig").cloned())
            .and_then(|v| v.as_object().cloned())
            .unwrap_or_default();
        let previous_mode = self.store.snapshot(key).and_then(|snap| {
            snap.config_options
                .into_iter()
                .find(|opt| opt.id == "permission_mode")
                .and_then(|opt| opt.value.as_str().map(str::to_owned))
        });
        for req in requests {
            if let Some(sub) = req["subtype"].as_str().filter(|s| !s.is_empty()) {
                pending.insert(sub.to_owned(), req.clone());
            }
            if req["subtype"] == "set_permission_mode" {
                let new_mode = req["mode"].as_str().filter(|mode| *mode != "plan");
                let prev = previous_mode.as_deref().filter(|mode| *mode != "plan");
                if let Some(mode) = new_mode.or(prev) {
                    self.store.apply_delta(
                        key,
                        SessionDelta::NativeExtPatched {
                            patch: json!({ "previousPermissionMode": mode }),
                        },
                    );
                }
            }
        }
        let merged = Value::Object(pending);
        apply_config_patch_to_store(&self.store, key, requests);
        self.store.apply_delta(
            key,
            SessionDelta::NativeExtPatched {
                patch: json!({ "pendingConfig": merged.clone() }),
            },
        );
        merged
    }

    async fn flush_pending_config(&self, key: &SessionKey) {
        let Some(pending) = self
            .store
            .snapshot(key)
            .and_then(|s| s.native_ext.get("pendingConfig").cloned())
            .and_then(|v| v.as_object().cloned())
            .filter(|m| !m.is_empty())
        else {
            return;
        };
        let mut all_ok = true;
        let mut confirmed_all = Vec::new();
        for (_sub, req) in pending {
            match self
                .host()
                .session_control(&key.conversation_id, req.clone(), Duration::from_secs(15))
                .await
            {
                Ok(resp) => {
                    if let Ok(confirmed) = acknowledged_claude_control(&req, &resp) {
                        confirmed_all.push(confirmed);
                    }
                }
                Err(_) => {
                    all_ok = false;
                }
            }
        }
        if !confirmed_all.is_empty() {
            apply_config_patch_to_store(&self.store, key, &confirmed_all);
        }
        if all_ok {
            self.store.apply_delta(
                key,
                SessionDelta::NativeExtPatched {
                    patch: json!({ "pendingConfig": Value::Null }),
                },
            );
        }
    }
}

impl ProviderDriver for ClaudeDriver {
    fn id(&self) -> ProviderId {
        ProviderId::Claude
    }

    fn capabilities(&self) -> crate::session_runtime::types::ProviderCapabilities {
        crate::session_runtime::types::ProviderCapabilities {
            provider: ProviderId::Claude,
            protocol: "stream-json".to_owned(),
            permission_model: "claude_permission_modes".to_owned(),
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
                supports_custom_providers: true,
                supports_instructions: true,
                supports_memory: true,
                ..Default::default()
            },
            native_actions: vec![
                "steer".to_owned(),
                "queue_message".to_owned(),
                "cancel_queued".to_owned(),
                "rewind_files".to_owned(),
                "context_usage".to_owned(),
                "export".to_owned(),
                "auto_title".to_owned(),
                "mcp".to_owned(),
                "prepare".to_owned(),
                "info".to_owned(),
                "status".to_owned(),
                "usage".to_owned(),
                "login".to_owned(),
                "login_status".to_owned(),
                "login_code".to_owned(),
                "login_cancel".to_owned(),
                "logout".to_owned(),
                "auth_status".to_owned(),
                "login_start".to_owned(),
                "login_state".to_owned(),
                "login_callback".to_owned(),
                "quota".to_owned(),
                "quota_groups".to_owned(),
                "mcp_status".to_owned(),
                "enqueue".to_owned(),
                "send_queued_now".to_owned(),
                "delete_queued".to_owned(),
                "export_conversation".to_owned(),
                "generate_session_title".to_owned(),
                "get_context_usage".to_owned(),
            ],
        }
    }

    fn list_sessions<'a>(
        &'a self,
        ctx: &'a DriverContext,
    ) -> BoxFuture<'a, Result<Vec<SessionSummary>, DriverError>> {
        Box::pin(async move {
            let mut out = Vec::new();
            let mut seen = HashSet::new();

            if let Ok(dir) = self.resolve_config_dir(&ctx.profile, None, None).await {
                if let Ok((rows, _rev)) =
                    claude_stdio::history::list_sessions(self.host(), dir).await
                {
                    for row in rows {
                        let Some(id) = row["id"].as_str().filter(|s| !s.is_empty()) else {
                            continue;
                        };
                        let Ok(key) = SessionKey::validated(&ctx.profile, ProviderId::Claude, id)
                        else {
                            continue;
                        };
                        seen.insert(id.to_owned());
                        let busy = row["busy"].as_bool().unwrap_or(false);
                        let phase = self.store.snapshot(&key).map_or_else(
                            || if busy { RunPhase::Running } else { RunPhase::Idle },
                            |s| {
                                if s.run_state.phase == RunPhase::Idle && busy {
                                    RunPhase::Running
                                } else {
                                    s.run_state.phase
                                }
                            },
                        );
                        let title = row["title"]
                            .as_str()
                            .filter(|s| !s.is_empty())
                            .unwrap_or(id)
                            .to_owned();
                        let cwd = row["cwd"]
                            .as_str()
                            .filter(|s| !s.is_empty())
                            .map(str::to_owned);
                        let updated_at_ms = row["updated_at"]
                            .as_i64()
                            .or_else(|| row["updated_at"].as_u64().map(|v| v as i64))
                            .unwrap_or_else(now_ms);
                        out.push(SessionSummary {
                            key,
                            title,
                            cwd,
                            updated_at_ms,
                            phase,
                            native_ext: json!({
                                "archived": row["archived"],
                                "live": row["live"],
                                "busy": busy,
                                "project": row["project"],
                                "subagent": row["subagent"],
                                "parentId": row["parent_id"],
                                "rootSessionId": row["root_session_id"],
                                "agentType": row["agent_type"],
                                "createdAt": row["created_at"],
                                "sizeBytes": row["size_bytes"],
                                "lastPrompt": row["last_prompt"],
                            }),
                            pending_approval_count: 0,
                            canonical_meta: Default::default(),
                        });
                    }
                }
            }

            for id in self.host().session_ids().await {
                if self.assert_managed_live_owner(&ctx.profile, &id).await.is_err() || !seen.insert(id.clone()) {
                    continue;
                }
                let Ok(key) = SessionKey::validated(&ctx.profile, ProviderId::Claude, &id) else {
                    continue;
                };
                let phase = self
                    .store
                    .snapshot(&key)
                    .map_or(RunPhase::Idle, |s| s.run_state.phase);
                out.push(SessionSummary {
                    title: id.clone(),
                    key,
                    cwd: None,
                    updated_at_ms: now_ms(),
                    phase,
                    native_ext: json!({ "live": true }),
                    pending_approval_count: 0,
                    canonical_meta: Default::default(),
                });
            }
            Ok(out)
        })
    }

    fn create_session<'a>(
        &'a self,
        ctx: &'a DriverContext,
        params: Value,
    ) -> BoxFuture<'a, Result<SessionSnapshot, DriverError>> {
        Box::pin(async move {
            let id = params["conversationId"]
                .as_str()
                .or_else(|| params["id"].as_str())
                .filter(|s| !s.is_empty())
                .map(str::to_owned)
                .unwrap_or_else(new_uuid_v4);
            let key = SessionKey::validated(&ctx.profile, ProviderId::Claude, &id)
                .map_err(DriverError::bad_request)?;
            let mut snapshot = SessionSnapshot::empty(key);
            let mut ext = Map::new();
            if let Some(cwd) = params["cwd"].as_str().filter(|s| !s.is_empty()) {
                ext.insert("cwd".to_owned(), json!(cwd));
            }
            if let Some(title) = params["title"].as_str().filter(|s| !s.is_empty()) {
                ext.insert("title".to_owned(), json!(title));
            }
            if let Some(model) = params["model"].as_str().filter(|s| !s.is_empty()) {
                ext.insert("model".to_owned(), json!(model));
            }
            if !ext.is_empty() {
                snapshot.native_ext = Value::Object(ext);
            }
            if params["prepare"].as_bool() == Some(true) {
                self.ensure_remote_prepared(&id, &params).await?;
                self.ensure_event_bridge(&snapshot.key).await;
            }
            Ok(self.store.replace_snapshot(snapshot))
        })
    }

    fn resume_session<'a>(
        &'a self,
        _ctx: &'a DriverContext,
        key: &'a SessionKey,
        params: Value,
    ) -> BoxFuture<'a, Result<SessionSnapshot, DriverError>> {
        Box::pin(async move {
            self.assert_managed_live_owner(&key.profile, &key.conversation_id).await?;
            let full = params["full"].as_bool().unwrap_or(false);
            let snapshot = self
                .hydrate_from_history_and_live(key, Some(&params), full)
                .await;
            self.ensure_event_bridge(key).await;
            if self.host().session_config_dir(&key.conversation_id).await.is_some() {
                self.flush_pending_config(key).await;
                return Ok(self.store.snapshot(key).unwrap_or(snapshot));
            }
            Ok(snapshot)
        })
    }

    fn send_turn<'a>(
        &'a self,
        _ctx: &'a DriverContext,
        key: &'a SessionKey,
        input: Value,
        attachments: Vec<SessionAttachment>,
        params: Value,
        _timeout_ms: Option<u64>,
    ) -> BoxFuture<'a, Result<Value, DriverError>> {
        Box::pin(async move {
            let msg_uuid = params["uuid"]
                .as_str()
                .filter(|s| !s.is_empty())
                .map(str::to_owned)
                .unwrap_or_else(new_uuid_v4);
            self.assert_managed_live_owner(&key.profile, &key.conversation_id).await?;
            let recalled = params["recalledMemory"]
                .as_str()
                .filter(|s| !s.trim().is_empty());
            let queue_text = input.as_str().map(str::to_owned);
            let frame = build_user_turn_frame(&msg_uuid, input, &attachments, &params, recalled)?;

            self.ensure_remote_prepared(&key.conversation_id, &params)
                .await?;
            let was_running = self
                .store
                .snapshot(key)
                .is_some_and(|s| s.run_state.phase == RunPhase::Running);
            if was_running {
                self.store.apply_delta(
                    key,
                    SessionDelta::NativeExtPatched {
                        patch: json!({
                            "queuedMessages": {
                                &msg_uuid: {
                                    "id": &msg_uuid,
                                    "text": queue_text,
                                    "state": "queued",
                                    "attachmentCount": attachments.len(),
                                    "updatedAtMs": now_ms(),
                                }
                            }
                        }),
                    },
                );
            } else {
                self.store.apply_delta(
                    key,
                    SessionDelta::RunStateChanged {
                        run_state: RunState {
                            phase: RunPhase::Running,
                            active_turn_id: Some(msg_uuid.clone()),
                            status_text: None,
                            error: None,
                        },
                    },
                );
            }
            self.ensure_event_bridge(key).await;
            self.flush_pending_config(key).await;
            if let Err(error) = self.host().send_frame(&key.conversation_id, frame).await {
                if was_running {
                    self.store.apply_delta(key, SessionDelta::NativeExtPatched {
                        patch: json!({ "queuedMessages": { &msg_uuid: Value::Null } }),
                    });
                } else {
                    self.store.apply_delta_if(key, SessionDelta::RunStateChanged {
                        run_state: RunState { phase: RunPhase::Error, error: Some(error.to_string()), ..RunState::default() },
                    }, |snapshot| snapshot.is_some_and(|snapshot| {
                        snapshot.run_state.phase == RunPhase::Running
                            && snapshot.run_state.active_turn_id.as_deref() == Some(msg_uuid.as_str())
                    }));
                }
                return Err(map_io_err(error));
            }
            Ok(json!({ "written": true, "uuid": msg_uuid, "queued": was_running }))
        })
    }

    fn cancel_turn<'a>(
        &'a self,
        _ctx: &'a DriverContext,
        key: &'a SessionKey,
    ) -> BoxFuture<'a, Result<Value, DriverError>> {
        Box::pin(async move {
            self.assert_managed_live_owner(&key.profile, &key.conversation_id).await?;
            let turn = self.store.snapshot(key).map(|snap| (snap.revision, snap.run_state.active_turn_id));
            let interrupt = json!({
                "type": "control_request",
                "request_id": format!("interrupt-{}", now_ms()),
                "request": { "subtype": "interrupt" }
            });
            self.host()
                .send_frame(&key.conversation_id, interrupt)
                .await
                .map_err(map_io_err)?;
            self.store.mark_turn_cancelling(key, turn);
            Ok(json!({ "interruptRequested": true }))
        })
    }

    fn respond_approval<'a>(
        &'a self,
        _ctx: &'a DriverContext,
        key: &'a SessionKey,
        request_id: &'a str,
        result: Option<Value>,
        error: Option<Value>,
    ) -> BoxFuture<'a, Result<Value, DriverError>> {
        Box::pin(async move {
            self.assert_managed_live_owner(&key.profile, &key.conversation_id).await?;
            let pending = self.store.snapshot(key).and_then(|s| {
                s.pending_approvals
                    .into_iter()
                    .find(|a| a.request_id == request_id)
            }).ok_or_else(|| DriverError::bad_request("Claude approval is no longer pending in this session"))?;
            let (response_frame, followup_mode_frame, _) =
                build_approval_frames(Some(&pending), request_id, result, error)?;
            self.ensure_event_bridge(key).await;
            self.host()
                .send_frame(&key.conversation_id, response_frame)
                .await
                .map_err(map_io_err)?;
            self.store.apply_delta(
                key,
                SessionDelta::ApprovalResolved {
                    request_id: request_id.to_owned(),
                },
            );
            let mut next_mode = Value::Null;
            if let Some(mode_frame) = followup_mode_frame {
                let req = &mode_frame["request"];
                let receipt = self.host().session_control(&key.conversation_id, req.clone(), Duration::from_secs(15))
                    .await.map_err(map_io_err)?;
                let confirmed = acknowledged_claude_control(req, &receipt)?;
                next_mode = confirmed["mode"].clone();
                apply_config_patch_to_store(&self.store, key, &[confirmed]);
            }
            Ok(json!({ "resolved": request_id, "permissionMode": next_mode }))
        })
    }

    fn set_config<'a>(
        &'a self,
        _ctx: &'a DriverContext,
        key: &'a SessionKey,
        patch: Value,
    ) -> BoxFuture<'a, Result<Value, DriverError>> {
        Box::pin(async move {
            self.assert_managed_live_owner(&key.profile, &key.conversation_id).await?;
            let scoped = patch.get("configId").is_some() || patch.get("planEnabled").is_some();
            let snapshot = self.store.snapshot(key);
            let patch = if scoped {
                native_session_config_patch(
                    &snapshot.ok_or_else(|| DriverError::unavailable("Claude session is not ready"))?,
                    &patch,
                )?
            } else {
                patch
            };
            let requests = build_config_control_requests(&patch)?;
            self.ensure_event_bridge(key).await;
            let mut responses = Vec::new();
            for req in &requests {
                let previous_mode = if req["subtype"] == "set_permission_mode" {
                    self.store.snapshot(key).and_then(|snap| {
                        snap.config_options.into_iter().find(|opt| opt.id == "permission_mode")
                            .and_then(|opt| opt.value.as_str().map(str::to_owned))
                    })
                } else {
                    None
                };
                let resp = match self
                    .host()
                    .session_control(&key.conversation_id, req.clone(), Duration::from_secs(15))
                    .await
                    .map_err(map_io_err)
                {
                    Ok(r) => r,
                    Err(err)
                        if err.status == axum::http::StatusCode::SERVICE_UNAVAILABLE
                            && responses.is_empty() =>
                    {
                        let pending = self.stage_offline_config(key, &requests);
                        return Ok(json!({
                            "written": false,
                            "deferred": true,
                            "appliedWhen": "next_wake",
                            "requests": requests,
                            "pendingConfig": pending,
                        }));
                    }
                    Err(err) => return Err(err),
                };
                let confirmed = acknowledged_claude_control(req, &resp)?;
                if confirmed["subtype"] == "set_permission_mode" {
                    let new_mode = confirmed["mode"].as_str().filter(|mode| *mode != "plan");
                    let previous = previous_mode.as_deref().filter(|mode| *mode != "plan");
                    if let Some(mode) = new_mode.or(previous) {
                        self.store.apply_delta(key, SessionDelta::NativeExtPatched {
                            patch: json!({ "previousPermissionMode": mode }),
                        });
                    }
                }
                apply_config_patch_to_store(&self.store, key, &[confirmed]);
                responses.push(resp);
            }
            Ok(json!({
                "written": true,
                "requests": requests,
                "responses": responses,
            }))
        })
    }

    fn delete_session<'a>(
        &'a self,
        _ctx: &'a DriverContext,
        key: &'a SessionKey,
    ) -> BoxFuture<'a, Result<Value, DriverError>> {
        Box::pin(async move {
            let dir = self
                .resolve_config_dir(&key.profile, Some(&key.conversation_id), None)
                .await?;
            claude_stdio::history::mutate_session(
                self.host(),
                dir,
                "delete",
                key.conversation_id.clone(),
                None,
                None,
                None,
            )
            .await
            .map_err(map_history_err)?;
            Ok(json!({ "success": true, "deleted": true }))
        })
    }

    fn rename_session<'a>(
        &'a self,
        _ctx: &'a DriverContext,
        key: &'a SessionKey,
        title: String,
    ) -> BoxFuture<'a, Result<Value, DriverError>> {
        Box::pin(async move {
            let clean = title.trim().to_owned();
            if clean.is_empty() {
                return Err(DriverError::bad_request("Claude session title is required"));
            }
            let dir = self
                .resolve_config_dir(&key.profile, Some(&key.conversation_id), None)
                .await?;
            claude_stdio::history::mutate_session(
                self.host(),
                dir,
                "rename",
                key.conversation_id.clone(),
                Some(clean.clone()),
                None,
                None,
            )
            .await
            .map_err(map_history_err)?;
            Ok(json!({ "success": true, "renamed": true, "title": clean }))
        })
    }

    fn archive_session<'a>(
        &'a self,
        _ctx: &'a DriverContext,
        key: &'a SessionKey,
        archived: bool,
    ) -> BoxFuture<'a, Result<Value, DriverError>> {
        Box::pin(async move {
            let dir = self
                .resolve_config_dir(&key.profile, Some(&key.conversation_id), None)
                .await?;
            claude_stdio::history::archive_session(
                self.host(),
                dir,
                key.conversation_id.clone(),
                archived,
            )
            .await
            .map_err(map_history_err)
        })
    }

    fn fork_session<'a>(
        &'a self,
        ctx: &'a DriverContext,
        key: &'a SessionKey,
        params: Value,
    ) -> BoxFuture<'a, Result<SessionSnapshot, DriverError>> {
        Box::pin(async move {
            let new_id = params["newId"]
                .as_str()
                .or_else(|| params["new_id"].as_str())
                .or_else(|| params["conversationId"].as_str())
                .filter(|s| !s.is_empty())
                .map(str::to_owned)
                .unwrap_or_else(new_uuid_v4);
            let title = params["title"]
                .as_str()
                .map(str::trim)
                .filter(|s| !s.is_empty())
                .map(str::to_owned);
            let dir = self
                .resolve_config_dir(&key.profile, Some(&key.conversation_id), Some(&params))
                .await?;
            claude_stdio::history::mutate_session(
                self.host(),
                dir,
                "fork",
                key.conversation_id.clone(),
                title.clone(),
                None,
                Some(new_id.clone()),
            )
            .await
            .map_err(map_history_err)?;
            let new_key = SessionKey::validated(&ctx.profile, ProviderId::Claude, &new_id)
                .map_err(DriverError::bad_request)?;
            let mut snap = self
                .hydrate_from_history_and_live(&new_key, Some(&params), true)
                .await;
            if let Some(t) = title {
                self.store.apply_delta(
                    &new_key,
                    SessionDelta::NativeExtPatched {
                        patch: json!({ "title": t }),
                    },
                );
                snap = self.store.snapshot_or_empty(&new_key);
            }
            Ok(snap)
        })
    }

    fn compact_session<'a>(
        &'a self,
        _ctx: &'a DriverContext,
        key: &'a SessionKey,
        params: Value,
    ) -> BoxFuture<'a, Result<Value, DriverError>> {
        Box::pin(async move {
            let instructions = params["instructions"]
                .as_str()
                .or_else(|| params["prompt"].as_str())
                .map(str::trim)
                .filter(|s| !s.is_empty());
            let command = match instructions {
                Some(extra) => format!("/compact {extra}"),
                None => "/compact".to_owned(),
            };
            let uuid = new_uuid_v4();
            let frame = json!({
                "type": "user",
                "uuid": uuid,
                "message": { "role": "user", "content": command }
            });
            self.ensure_remote_prepared(&key.conversation_id, &params)
                .await?;
            self.store.apply_delta(
                key,
                SessionDelta::RunStateChanged {
                    run_state: RunState {
                        phase: RunPhase::Running,
                        active_turn_id: Some(uuid.clone()),
                        status_text: Some("Compacting context".to_owned()),
                        error: None,
                    },
                },
            );
            self.ensure_event_bridge(key).await;
            self.host()
                .send_frame(&key.conversation_id, frame)
                .await
                .map_err(map_io_err)?;
            Ok(json!({ "written": true, "command": command, "uuid": uuid }))
        })
    }

    fn revert_session<'a>(
        &'a self,
        _ctx: &'a DriverContext,
        key: &'a SessionKey,
        params: Value,
    ) -> BoxFuture<'a, Result<Value, DriverError>> {
        Box::pin(async move {
            let raw_before = params["before"]
                .as_str()
                .or_else(|| params["userMessageId"].as_str())
                .or_else(|| params["messageId"].as_str())
                .filter(|s| !s.is_empty())
                .ok_or_else(|| DriverError::bad_request("Claude rewind requires 'before' prompt UUID"))?;
            let before = raw_before.strip_prefix("user_").unwrap_or(raw_before).to_owned();
            let restore_code = params["restoreCode"]
                .as_bool()
                .or_else(|| params["restore_code"].as_bool())
                .unwrap_or(false);
            let dry_run = params["dryRun"]
                .as_bool()
                .or_else(|| params["dry_run"].as_bool())
                .unwrap_or(false);

            let mut file_rewind = Value::Null;
            if (restore_code || dry_run) && self.host().has_live_session(&key.conversation_id).await {
                file_rewind = self
                    .host()
                    .session_control(
                        &key.conversation_id,
                        json!({
                            "subtype": "rewind_files",
                            "user_message_id": before,
                            "dry_run": dry_run,
                        }),
                        Duration::from_secs(30),
                    )
                    .await
                    .map_err(map_io_err)?;
                if dry_run {
                    return Ok(json!({ "success": true, "dryRun": true, "fileRewind": file_rewind }));
                }
            }

            let dir = self
                .resolve_config_dir(&key.profile, Some(&key.conversation_id), Some(&params))
                .await?;
            claude_stdio::history::mutate_session(
                self.host(),
                dir,
                "rewind",
                key.conversation_id.clone(),
                None,
                Some(before.clone()),
                None,
            )
            .await
            .map_err(map_history_err)?;
            let _ = self
                .hydrate_from_history_and_live(key, Some(&params), true)
                .await;
            Ok(json!({
                "success": true,
                "rewound": true,
                "before": before,
                "fileRewind": file_rewind,
            }))
        })
    }

    fn native_action<'a>(
        &'a self,
        _ctx: &'a DriverContext,
        key: &'a SessionKey,
        action: &'a str,
        params: Value,
    ) -> BoxFuture<'a, Result<Value, DriverError>> {
        Box::pin(async move {
            self.assert_managed_live_owner(&key.profile, &key.conversation_id).await?;
            let control = self.host().control();
            match action {
                "status" | "auth_status" => {
                    let plan = self.resolve_control_plan(&params)?;
                    control.status(plan).await.map_err(map_io_err)
                }
                "login" | "login_start" => {
                    let plan = self.resolve_control_plan(&params)?;
                    let method = params["method"]
                        .as_str()
                        .unwrap_or("claudeai")
                        .to_owned();
                    control
                        .start_login_flow(plan, method)
                        .await
                        .map_err(map_io_err)
                }
                "login_status" | "login_state" => {
                    let id = params["loginId"]
                        .as_u64()
                        .or_else(|| params["login_id"].as_u64())
                        .or_else(|| {
                            params["loginId"]
                                .as_str()
                                .or_else(|| params["login_id"].as_str())
                                .and_then(|s| s.parse::<u64>().ok())
                        });
                    control.login_status(id).await.map_err(map_io_err)
                }
                "login_code" | "login_callback" => {
                    let id = params["loginId"]
                        .as_u64()
                        .or_else(|| params["login_id"].as_u64())
                        .or_else(|| {
                            params["loginId"]
                                .as_str()
                                .or_else(|| params["login_id"].as_str())
                                .and_then(|s| s.parse::<u64>().ok())
                        })
                        .ok_or_else(|| DriverError::bad_request("login_code requires loginId"))?;
                    let code = params["code"]
                        .as_str()
                        .filter(|s| !s.trim().is_empty())
                        .ok_or_else(|| DriverError::bad_request("login_code requires code"))?
                        .to_owned();
                    control
                        .submit_login_code(id, code)
                        .await
                        .map_err(map_io_err)
                }
                "login_cancel" => {
                    let id = params["loginId"]
                        .as_u64()
                        .or_else(|| params["login_id"].as_u64());
                    control.cancel_login_flow(id).await.map_err(map_io_err)
                }
                "logout" => {
                    let plan = self.resolve_control_plan(&params)?;
                    control.logout(plan).await.map_err(map_io_err)
                }
                "info" => {
                    let plan = self.resolve_control_plan(&params)?;
                    control.query_kind(plan, "info").await.map_err(map_io_err)
                }
                "usage" | "quota" | "quota_groups" => {
                    let mut resp = if params["usage"].is_object() {
                        json!({ "success": true, "usage": params["usage"] })
                    } else {
                        let plan = self.resolve_control_plan(&params)?;
                        control.query_kind(plan, "usage").await.map_err(map_io_err)?
                    };
                    let groups = super::super::claude_projection::publish_quota_groups(
                        &self.store, key, resp.get("usage"), None, params["preferAccount"].as_bool() == Some(true),
                    );
                    resp["usage"]["quotaGroups"] = json!(groups);
                    resp["quotaGroups"] = json!(groups);
                    Ok(resp)
                }
                "mcp" | "mcp_status" => {
                    if params["live"].as_bool() == Some(true)
                        && self.host().has_live_session(&key.conversation_id).await
                    {
                        self.host()
                            .session_control(
                                &key.conversation_id,
                                json!({ "subtype": "mcp_status" }),
                                Duration::from_secs(30),
                            )
                            .await
                            .map_err(map_io_err)
                    } else {
                        let plan = self.resolve_control_plan(&params)?;
                        control.query_kind(plan, "mcp").await.map_err(map_io_err)
                    }
                }
                "queue_message" | "enqueue" => {
                    let text = params["text"]
                        .as_str()
                        .or_else(|| params["message"].as_str())
                        .filter(|s| !s.trim().is_empty())
                        .ok_or_else(|| DriverError::bad_request("queue_message requires text"))?;
                    let uuid = params["uuid"]
                        .as_str()
                        .filter(|s| !s.is_empty())
                        .map(str::to_owned)
                        .unwrap_or_else(new_uuid_v4);
                    let frame = json!({
                        "type": "user",
                        "uuid": uuid,
                        "message": { "role": "user", "content": text }
                    });
                    self.ensure_event_bridge(key).await;
                    self.host()
                        .send_frame(&key.conversation_id, frame)
                        .await
                        .map_err(map_io_err)?;
                    self.store.apply_delta(
                        key,
                        SessionDelta::NativeExtPatched {
                            patch: json!({
                                "queuedMessages": {
                                    &uuid: { "id": &uuid, "text": text, "state": "queued", "updatedAtMs": now_ms() }
                                }
                            }),
                        },
                    );
                    Ok(json!({ "queued": true, "uuid": uuid }))
                }
                "steer" | "send_queued_now" => {
                    self.ensure_event_bridge(key).await;
                    let mut steered_uuid = params["messageUuid"]
                        .as_str()
                        .or_else(|| params["id"].as_str())
                        .map(str::to_owned);
                    if let Some(text) = params["text"]
                        .as_str()
                        .or_else(|| params["message"].as_str())
                        .filter(|s| !s.trim().is_empty())
                    {
                        let uuid = steered_uuid.unwrap_or_else(new_uuid_v4);
                        self.host()
                            .send_frame(
                                &key.conversation_id,
                                json!({
                                    "type": "user",
                                    "uuid": uuid,
                                    "message": { "role": "user", "content": text }
                                }),
                            )
                            .await
                            .map_err(map_io_err)?;
                        steered_uuid = Some(uuid);
                    }
                    self.host()
                        .send_frame(
                            &key.conversation_id,
                            json!({
                                "type": "control_request",
                                "request_id": format!("steer-{}", new_uuid_v4()),
                                "request": { "subtype": "interrupt" }
                            }),
                        )
                        .await
                        .map_err(map_io_err)?;
                    Ok(json!({ "steered": true, "uuid": steered_uuid }))
                }
                "cancel_queued" | "delete_queued" => {
                    let message_uuid = params["messageUuid"]
                        .as_str()
                        .or_else(|| params["message_uuid"].as_str())
                        .or_else(|| params["id"].as_str())
                        .filter(|s| !s.is_empty())
                        .ok_or_else(|| {
                            DriverError::bad_request("cancel_queued requires messageUuid")
                        })?;
                    let resp = self
                        .host()
                        .session_control(
                            &key.conversation_id,
                            json!({
                                "subtype": "cancel_async_message",
                                "message_uuid": message_uuid,
                            }),
                            Duration::from_secs(10),
                        )
                        .await
                        .map_err(map_io_err)?;
                    if resp["subtype"] == "success" && resp["response"]["cancelled"] == true {
                        self.store.apply_delta(
                            key,
                            SessionDelta::NativeExtPatched {
                                patch: json!({ "queuedMessages": { message_uuid: Value::Null } }),
                            },
                        );
                    }
                    Ok(resp)
                }
                "export" | "export_conversation" => self
                    .host()
                    .session_control(
                        &key.conversation_id,
                        json!({ "subtype": "export_conversation" }),
                        Duration::from_secs(30),
                    )
                    .await
                    .map_err(map_io_err),
                "auto_title" | "generate_session_title" => {
                    let description = params["description"]
                        .as_str()
                        .map(str::trim)
                        .filter(|s| !s.is_empty())
                        .map(str::to_owned)
                        .or_else(|| {
                            self.store.snapshot(key).and_then(|s| {
                                s.messages
                                    .iter()
                                    .find(|m| m.role == "user" && !m.text.trim().is_empty())
                                    .map(|m| m.text.trim().chars().take(2000).collect())
                            })
                        })
                        .ok_or_else(|| {
                            DriverError::bad_request("auto_title requires description or user message")
                        })?;
                    let persist = params["persist"].as_bool().unwrap_or(true);
                    let resp = self
                        .host()
                        .session_control(
                            &key.conversation_id,
                            json!({
                                "subtype": "generate_session_title",
                                "description": description,
                                "persist": persist,
                            }),
                            Duration::from_secs(60),
                        )
                        .await
                        .map_err(map_io_err)?;
                    if let Some(title) = resp["response"]["title"]
                        .as_str()
                        .map(str::trim)
                        .filter(|s| !s.is_empty())
                    {
                        self.store.apply_delta(
                            key,
                            SessionDelta::NativeExtPatched {
                                patch: json!({ "title": title }),
                            },
                        );
                        if let Some(sync) = self.store.sync() {
                            sync.sync_rename(key, title);
                        }
                    }
                    Ok(resp)
                }
                "context_usage" | "get_context_usage" => {
                    let resp = self
                        .host()
                        .session_control(
                            &key.conversation_id,
                            json!({ "subtype": "get_context_usage" }),
                            Duration::from_secs(15),
                        )
                        .await
                        .map_err(map_io_err)?;
                    if let (Some(total), Some(max)) = (
                        resp["response"]["totalTokens"].as_u64(),
                        resp["response"]["maxTokens"].as_u64().filter(|m| *m > 0),
                    ) {
                        let pct = resp["response"]["percentage"]
                            .as_f64()
                            .map(|p| p as f32)
                            .unwrap_or_else(|| (total as f32 / max as f32) * 100.0);
                        self.store.apply_delta(
                            key,
                            SessionDelta::ContextUpdated {
                                context_state: ContextWindowState {
                                    used_tokens: total,
                                    max_tokens: max,
                                    percent: Some(pct),
                                },
                            },
                        );
                    }
                    Ok(resp)
                }
                "rewind_files" => {
                    let user_message_id = params["userMessageId"]
                        .as_str()
                        .or_else(|| params["user_message_id"].as_str())
                        .or_else(|| params["before"].as_str())
                        .filter(|s| !s.is_empty())
                        .ok_or_else(|| {
                            DriverError::bad_request("rewind_files requires userMessageId")
                        })?;
                    let dry_run = params["dryRun"]
                        .as_bool()
                        .or_else(|| params["dry_run"].as_bool())
                        .unwrap_or(false);
                    self.host()
                        .session_control(
                            &key.conversation_id,
                            json!({
                                "subtype": "rewind_files",
                                "user_message_id": user_message_id,
                                "dry_run": dry_run,
                            }),
                            Duration::from_secs(30),
                        )
                        .await
                        .map_err(map_io_err)
                }
                "prepare" => {
                    if let ClaudeSource::Remote(remote) = &self.source {
                        let res = remote
                            .prepare_session(&key.conversation_id, params)
                            .await
                            .map_err(map_io_err)?;
                        self.ensure_event_bridge(key).await;
                        Ok(res)
                    } else {
                        Err(DriverError::bad_request(
                            "prepare action is only supported in remote Claude mode",
                        ))
                    }
                }
                other => Err(DriverError::not_implemented(format!(
                    "native action '{other}' not implemented for provider 'claude'"
                ))),
            }
        })
    }
}
