//! Read-only export of one native thread, independent of the live session projection.
use super::*;

pub(super) const EXPORT_ACTION: &str = "thread/history/export";
pub(super) const EDIT_ACTION: &str = "thread/history/edit";

impl CodexDriver {
    async fn native_history_page(
        &self,
        ctx: &DriverContext,
        key: &SessionKey,
    ) -> Result<Vec<Value>, DriverError> {
        let mut page = self
            .rpc(
                ctx,
                "thread/turns/list",
                json!({
                    "threadId": key.conversation_id,
                    "limit": 100,
                    "itemsView": "full",
                    "sortDirection": "desc",
                }),
                Duration::from_secs(30),
            )
            .await?;
        extract_rpc_result(&page)?;
        match page["result"]["data"].take() {
            Value::Array(rows) if rows.iter().all(Value::is_object) => Ok(rows),
            _ => Err(DriverError::internal("Codex returned an invalid history page")),
        }
    }

    pub(super) async fn export_history(
        &self,
        ctx: &DriverContext,
        key: &SessionKey,
    ) -> Result<Value, DriverError> {
        let mut turns = self.native_history_page(ctx, key).await?;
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
        let turns = self.native_history_page(ctx, key).await?;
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
