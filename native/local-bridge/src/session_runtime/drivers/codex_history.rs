//! Read-only export of one native thread, independent of the live session projection.
use super::*;

pub(super) const EXPORT_ACTION: &str = "thread/history/export";

impl CodexDriver {
    pub(super) async fn export_history(
        &self,
        ctx: &DriverContext,
        key: &SessionKey,
    ) -> Result<Value, DriverError> {
        let page = self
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
        let turns = extract_rpc_result(&page)?["data"]
            .as_array()
            .filter(|rows| rows.iter().all(Value::is_object))
            .ok_or_else(|| DriverError::internal("Codex returned an invalid history page"))?;
        let turns: Vec<&Value> = turns.iter().rev().collect();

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
}
