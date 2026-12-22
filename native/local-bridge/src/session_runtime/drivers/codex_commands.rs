use super::*;

impl ProviderDriver for CodexDriver {
    fn id(&self) -> ProviderId {
        ProviderId::Codex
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
            let reply = self
                .rpc(ctx, "thread/start", params, Duration::from_secs(60))
                .await?;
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
            let reply = self
                .rpc(ctx, "thread/resume", params, Duration::from_secs(60))
                .await?;
            let result = extract_rpc_result(&reply)?;
            let pending = match &self.source {
                #[cfg(test)]
                CodexSource::Mock(_, _) => Vec::new(),
                _ => self.resolve_codex(ctx)?.pending_requests().await,
            };
            let snapshot = build_codex_snapshot(key, result, &pending);
            Ok(self.store.replace_snapshot(snapshot))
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
            params["threadId"] = json!(key.conversation_id);
            params["input"] = Value::Array(inputs);
            apply_permission_overrides(&mut params, true)?;
            self.store.apply_delta(
                key,
                SessionDelta::RunStateChanged {
                    run_state: RunState {
                        phase: RunPhase::Starting,
                        active_turn_id: None,
                        status_text: Some("Starting turn".to_owned()),
                        error: None,
                    },
                },
            );
            let limit = Duration::from_millis(timeout_ms.unwrap_or(120_000).clamp(1, 600_000));
            let reply = self.rpc(ctx, "turn/start", params, limit).await?;
            if reply["success"] != true {
                let err_msg = reply["error"]
                    .as_str()
                    .unwrap_or("Codex turn/start failed")
                    .to_owned();
                self.store.apply_delta(
                    key,
                    SessionDelta::RunStateChanged {
                        run_state: RunState {
                            phase: RunPhase::Error,
                            active_turn_id: None,
                            status_text: None,
                            error: Some(err_msg.clone()),
                        },
                    },
                );
                return Err(DriverError::internal(err_msg));
            }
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
            self.store.apply_delta(
                key,
                SessionDelta::RunStateChanged {
                    run_state: RunState {
                        phase: RunPhase::Cancelling,
                        active_turn_id: self
                            .store
                            .snapshot(key)
                            .and_then(|s| s.run_state.active_turn_id),
                        status_text: Some("Cancelling".to_owned()),
                        error: None,
                    },
                },
            );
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
                self.store.apply_delta(
                    key,
                    SessionDelta::RunStateChanged {
                        run_state: RunState::default(),
                    },
                );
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
            let reply = codex
                .reply_request(request_id.to_owned(), result, error)
                .await;
            if reply["success"] != true {
                return Err(DriverError::bad_request(
                    reply["error"]
                        .as_str()
                        .unwrap_or("Codex approval reply rejected"),
                ));
            }
            self.store.apply_delta(
                key,
                SessionDelta::ApprovalResolved {
                    request_id: request_id.to_owned(),
                },
            );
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
            normalized["threadId"] = json!(key.conversation_id);
            let reply = self
                .rpc(
                    ctx,
                    "thread/settings/update",
                    normalized.clone(),
                    Duration::from_secs(30),
                )
                .await?;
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
            self.store.remove_session(key);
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
        mut params: Value,
    ) -> BoxFuture<'a, Result<Value, DriverError>> {
        Box::pin(async move {
            if !params.is_object() {
                params = json!({});
            }
            params["threadId"] = json!(key.conversation_id);
            self.store.apply_delta(
                key,
                SessionDelta::RunStateChanged {
                    run_state: RunState {
                        phase: RunPhase::Running,
                        active_turn_id: None,
                        status_text: Some("Compacting context".to_owned()),
                        error: None,
                    },
                },
            );
            let reply = self
                .rpc(ctx, "thread/compact/start", params, Duration::from_secs(60))
                .await?;
            if let Err(err) = extract_rpc_result(&reply) {
                self.store.apply_delta(
                    key,
                    SessionDelta::RunStateChanged {
                        run_state: RunState::default(),
                    },
                );
                return Err(err);
            }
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
            let (method, rpc_params, timeout) =
                resolve_codex_native_action(action, &key.conversation_id, params)?;
            let reply = self.rpc(ctx, method, rpc_params, timeout).await?;
            extract_rpc_result(&reply)?;
            Ok(reply)
        })
    }
}
