//! Read-only export of one native thread, independent of the live session projection.
use super::*;

pub(super) const READ_ACTION: &str = "thread/history/read";
pub(super) const EXPORT_ACTION: &str = "thread/history/export";
pub(super) const EDIT_ACTION: &str = "thread/history/edit";

impl CodexDriver {
    pub(super) async fn native_history_page(
        &self,
        ctx: &DriverContext,
        key: &SessionKey,
        limit: usize,
        cursor: Option<&str>,
    ) -> Result<(Vec<Value>, Option<String>), DriverError> {
        self.native_history_page_on_epoch(ctx, key, limit, cursor, None).await
    }

    async fn native_history_page_on_epoch(
        &self,
        ctx: &DriverContext,
        key: &SessionKey,
        limit: usize,
        cursor: Option<&str>,
        epoch: Option<u64>,
    ) -> Result<(Vec<Value>, Option<String>), DriverError> {
        let mut params = json!({
            "threadId": key.conversation_id, "limit": limit,
            "itemsView": "full", "sortDirection": "desc",
        });
        if let Some(cursor) = cursor { params["cursor"] = json!(cursor); }
        let mut page = self.rpc(ctx, "thread/turns/list", params, Duration::from_secs(30)).await?;
        extract_rpc_result(&page)?;
        ensure_history_epoch(epoch, &page)?;
        let next = crate::session_runtime::native_history::decode_cursor(&page["result"]["nextCursor"])?;
        match page["result"]["data"].take() {
            Value::Array(rows) if rows.len() <= limit && rows.iter().all(Value::is_object) => Ok((rows, next)),
            _ => Err(DriverError::internal("Codex returned an invalid history page")),
        }
    }

    // Keep the existing complete snapshot contract. The native reply is thin,
    // then bounded full-item pages are collected in native chronological order.
    // A later page failure or repeated cursor must never publish a partial history.
    pub(super) async fn hydrate_resume_history(
        &self,
        ctx: &DriverContext,
        key: &SessionKey,
        result: &Value,
        thin: bool,
        epoch: Option<u64>,
    ) -> Result<Value, DriverError> {
        let native_turns = result["thread"]["turns"].as_array()
            .or_else(|| result["turns"].as_array())
            .ok_or_else(|| DriverError::internal("Codex native history was not returned"))?;
        let mut seen = NativeCursor::default();
        let mut cursor = seen.next(&result["turnsBackwardsCursor"])?;
        if !thin || (cursor.is_none() && !native_turns.is_empty()
            && native_turns.iter().all(full_turn)) {
            // Older servers may ignore the new resume parameter and return the
            // complete native history directly.
            return Ok(result.clone());
        }
        let mut turns = Vec::new();
        let mut turn_ids = std::collections::HashSet::new();
        loop {
            let (rows, next) = match self.native_history_page_on_epoch(ctx, key, 30, cursor.as_deref(), epoch).await {
                // A native server explicitly lacking the pagination RPC can
                // still expose the legacy read-only full history, without
                // performing a second resume or starting another thread.
                Err(error) if error.outcome == Some("notSupported") && turns.is_empty() => {
                    let reply = self.rpc(ctx, "thread/read", json!({
                        "threadId": key.conversation_id, "includeTurns": true,
                    }), Duration::from_secs(60)).await?;
                    let thread = &extract_rpc_result(&reply)?["thread"];
                    ensure_history_epoch(epoch, &reply)?;
                    if thread["id"].as_str() != Some(key.conversation_id.as_str()) {
                        return Err(DriverError::internal("Codex read an unexpected native thread"));
                    }
                    let rows = thread["turns"].as_array().filter(|rows| rows.iter().all(full_turn))
                        .ok_or_else(|| DriverError::internal("Codex native history was not returned"))?;
                    let mut hydrated = result.clone();
                    hydrated["thread"]["turns"] = json!(rows);
                    return Ok(hydrated);
                }
                other => other?,
            };
            for row in rows {
                if !full_turn(&row) {
                    return Err(DriverError::internal("Codex returned a partial native history turn"));
                }
                let id = row["id"].as_str().unwrap();
                if !turn_ids.insert(id.to_owned()) {
                    return Err(DriverError::internal("Codex native history repeated a turn"));
                }
                turns.push(row);
            }
            cursor = seen.next(&json!(next))?;
            if cursor.is_none() { break; }
        }
        turns.reverse();
        let mut hydrated = result.clone();
        hydrated["thread"]["turns"] = json!(turns);
        Ok(hydrated)
    }

    // Cold history is read-only: it can read an unimported thread or a thread
    // on a restarted generation of its *same* runtime. Never prepare/resume.
    pub(super) fn history_read_context(&self, ctx: &DriverContext, key: &SessionKey) -> Result<DriverContext, DriverError> {
        if key.profile != ctx.profile {
            return Err(DriverError::conflict("Codex storage profile changed"));
        }
        let CodexSource::Hosted(host) = &self.source else { return Ok(ctx.clone()); };
        let runtime = self.store.inspect_snapshot(key, |s| s.native_ext["codexOwner"]["runtimeId"].as_str().map(str::to_owned)).flatten();
        let selected = ctx.runtime_selection().ok_or_else(|| DriverError::bad_request("Codex history requires its existing runtime"))?;
        if runtime.as_deref().is_some_and(|id| id != selected) {
            return Err(DriverError::conflict("Codex session belongs to another runtime"));
        }
        let generation = ctx.codex_generation.ok_or_else(|| DriverError::bad_request("Codex history requires its existing generation"))?;
        let native = self.resolve_codex(ctx)?;
        if native.generation() != generation || host.runtime_for_generation(generation).as_deref() != Some(selected) {
            return Err(DriverError::conflict("Codex runtime changed"));
        }
        Ok(ctx.clone())
    }

    pub(super) async fn read_history(
        &self, ctx: &DriverContext, key: &SessionKey, params: &Value,
    ) -> Result<Value, DriverError> {
        let ctx = self.history_read_context(ctx, key)?;
        // A native child must be confirmed against this exact parent, once,
        // before reading it. Keep the parent key as the dispatch scope.
        let (target, status, page_size, pages) = if let Some(child) = params.get("childId") {
            let child = child.as_str().ok_or_else(|| DriverError::bad_request("Invalid Codex child ID"))?;
            let child_key = SessionKey::validated(&key.profile, ProviderId::Codex, child)
                .map_err(DriverError::bad_request)?;
            if child_key == *key || child_key.conversation_id != child {
                return Err(DriverError::bad_request("Invalid Codex child ID"));
            }
            self.history_read_context(&ctx, &child_key)?;
            let reply = self.rpc(&ctx, "thread/read", json!({"threadId": child}), Duration::from_secs(10)).await?;
            let thread = &extract_rpc_result(&reply)?["thread"];
            let parent = inventory::parent_id(thread);
            if thread["id"].as_str() != Some(child) || parent != Some(key.conversation_id.as_str()) {
                return Err(DriverError::conflict("Codex child belongs to another session"));
            }
            (child_key, thread["status"].clone(), 30, 4)
        } else {
            (key.clone(), Value::Null, 50, 1)
        };
        let mut turns = Vec::new();
        let mut cursor = None;
        let mut seen = NativeCursor::default();
        for _ in 0..pages {
            let (rows, next) = self.native_history_page(&ctx, &target, page_size, cursor.as_deref()).await?;
            turns.extend(rows);
            cursor = seen.next(&json!(next))?;
            if cursor.is_none() { break; }
        }
        let latest = turns.first().map(|turn| json!({"status":turn["status"]})).unwrap_or(Value::Null);
        turns.reverse();
        let messages = simple_history_messages(&turns);
        let truncated = cursor.is_some();
        Ok(json!({"key":key,"threadId":target.conversation_id,"messages":messages,
            "turnCount":turns.len(),"nextCursor":cursor,"truncated":truncated,
            "status":status,"latestTurn":latest}))
    }

    pub(super) async fn export_history(
        &self,
        ctx: &DriverContext,
        key: &SessionKey,
    ) -> Result<Value, DriverError> {
        let (mut turns, _) = self.native_history_page(ctx, key, 100, None).await?;
        turns.reverse();

        // Rollout telemetry enriches known native turns; it must not replace history.
        // The original export also keeps turns when the optional disk data is absent.
        let mut meta = std::collections::BTreeMap::new();
        if let Some(paths) = self.rollout_paths(ctx) {
            if let Ok(reply) = self
                .rpc(ctx, "thread/read", json!({"threadId": key.conversation_id}), Duration::from_secs(30))
                .await
            {
                let path = extract_rpc_result(&reply).ok().and_then(|result| {
                    let thread = &result["thread"];
                    (thread["id"].as_str() == Some(key.conversation_id.as_str()))
                        .then(|| thread["path"].as_str().map(std::path::PathBuf::from))
                        .flatten()
                });
                if let Some(path) = path {
                    if let Ok(Ok(rollout)) = tokio::task::spawn_blocking(move || paths.read(&path)).await {
                        let ids: std::collections::HashSet<&str> =
                            turns.iter().filter_map(|turn| turn["id"].as_str()).collect();
                        meta.extend(rollout.into_iter().filter(|(id, _)| ids.contains(id.as_str())));
                    }
                }
            }
        }
        // Return one read-only result. Never resume, mutate the live snapshot, or dispatch a turn.
        Ok(json!({"key": key, "turns": turns, "turnsMeta": meta}))
    }

    pub(super) async fn edit_history_message(
        &self,
        ctx: &DriverContext,
        key: &SessionKey,
        params: &Value,
    ) -> Result<Value, DriverError> {
        let message_id = params["messageId"].as_str().filter(|id| !id.is_empty())
            .ok_or_else(|| DriverError::bad_request("缺少 Codex 原生消息 ID。"))?;
        let mut binding = ctx.clone();
        // Independent clients are allowed to omit the generation. Resolve it
        // once here so a replacement runtime cannot receive the second RPC.
        let unbound = binding.codex_generation.is_none();
        #[cfg(test)]
        let unbound = unbound && !matches!(&self.source, CodexSource::Mock(..));
        if unbound {
            binding.codex_generation = Some(self.resolve_codex(ctx)?.generation());
        }
        let ctx = &binding;
        let (turns, _) = self.native_history_page(ctx, key, 100, None).await?;
        let active = self.store.snapshot(key).is_some_and(|snapshot| matches!(
            snapshot.run_state.phase,
            RunPhase::Starting | RunPhase::Running | RunPhase::WaitingApproval | RunPhase::Cancelling
        ));
        if active || turns.iter().any(|turn| turn["status"].as_str() == Some("inProgress")) {
            return Err(DriverError::conflict("请先停止 Codex 当前回复。"));
        }
        let mut matching = turns.iter().filter_map(|turn| {
            let turn_id = turn["id"].as_str().filter(|id| !id.is_empty())?;
            let user = turn["items"].as_array()?.iter().find(|item| {
                item["id"].as_str() == Some(message_id) && item["type"].as_str() == Some("userMessage")
            })?;
            Some((turn_id, user))
        });
        let (turn_id, user) = matching.next().ok_or_else(|| DriverError::bad_request("此 Codex 消息暂时无法编辑。"))?;
        if matching.next().is_some() {
            return Err(DriverError::conflict("无法确认 Codex 消息所属的唯一轮次。"));
        }
        let content = user["content"].as_array().filter(|parts| !parts.is_empty())
            .ok_or_else(|| DriverError::bad_request("Codex 未返回原始消息，历史已保留。"))?;
        let text = content.iter().filter(|part| part["type"].as_str() == Some("text"))
            .filter_map(|part| part["text"].as_str()).collect::<Vec<_>>().join("\n");

        // Codex identifies the boundary by turn ID. Never infer a destructive
        // count-based rollback when the official native revert is unavailable.
        let reply = self.rpc(ctx, "thread/revert", json!({
            "threadId": key.conversation_id,
            "beforeTurnId": turn_id,
        }), Duration::from_secs(30)).await?;
        let reverted = extract_rpc_result(&reply)?;
        if reverted["thread"]["id"].as_str() != Some(key.conversation_id.as_str()) {
            return Err(DriverError::internal("Codex returned an unexpected thread after revert"));
        }

        // The notification only carries the thread ID. Refresh the authoritative
        // transcript on this same profile and generation, even if the client leaves.
        let refresh = self.resume_session(ctx, key, json!({})).await;
        let mut result = json!({"key": key, "text": text});
        if let Err(error) = refresh {
            result["refreshError"] = json!(error.message);
        }
        Ok(result)
    }
}

// A response stamped by the native reader belongs to the same account
// epoch as the resume receipt, or must be discarded with the incomplete read.
pub(super) fn ensure_history_epoch(expected: Option<u64>, reply: &Value) -> Result<(), DriverError> {
    if expected.is_some() && reply["account_epoch"].as_u64() != expected {
        return Err(DriverError::conflict("Codex account changed during the native history read"));
    }
    Ok(())
}

fn full_turn(row: &Value) -> bool {
    row["id"].as_str().is_some_and(|id| !id.is_empty())
        && row["items"].is_array()
        && (row["itemsView"].is_null() || row["itemsView"] == "full")
}

/// Preserve the lightweight history preview (not the live timeline projection
/// or full native export): content and order are identical across callers.
fn simple_history_messages(turns: &[Value]) -> Vec<Value> {
    let mut messages = Vec::new();
    for turn in turns {
        let turn_id = turn["id"].as_str().map(str::to_owned).unwrap_or_else(|| format!("t{}", messages.len()));
        for item in turn["items"].as_array().into_iter().flatten() {
            let (role, text) = match item["type"].as_str() {
                Some("userMessage") => ("user", item["content"].as_array().into_iter().flatten()
                    .filter_map(|part| part["text"].as_str()).collect::<Vec<_>>().join("\n")),
                Some("agentMessage") => ("assistant", item["text"].as_str().unwrap_or_default().to_owned()),
                _ => continue,
            };
            let text = text.trim();
            if text.is_empty() { continue; }
            let sequence = messages.len();
            let id = item["id"].as_str().map(str::to_owned).unwrap_or_else(|| format!("{turn_id}_{sequence}"));
            messages.push(json!({"id":id,"role":role,"text":text,"sequence":sequence}));
        }
    }
    messages
}
