//! Cross-platform turn operations on the existing, authenticated Codex host.

use super::{not_dispatched, unknown_outcome, Codex};
use axum::{
    extract::{DefaultBodyLimit, Extension},
    routing::post,
    Json, Router,
};
use serde::Deserialize;
use serde_json::{json, Value};
use std::time::Duration;
use tokio::time::Instant;

pub(crate) const CAPABILITY: &str = "codex-session-v1";

pub(super) fn routes<S: Clone + Send + Sync + 'static>() -> Router<S> {
    Router::new()
        .route("/api/v1/codex/turns/start", post(start).layer(DefaultBodyLimit::max(64 * 1024 * 1024)))
        .route("/api/v1/codex/turns/cancel", post(cancel).layer(DefaultBodyLimit::max(16 * 1024)))
}

#[derive(Deserialize)]
struct StartRequest {
    params: Value,
    timeout_ms: Option<u64>,
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct CancelRequest {
    thread_id: String,
}

fn identifier(value: &Value) -> Option<&str> {
    value.as_str().filter(|id| valid_id(id))
}

fn valid_id(id: &str) -> bool {
    !id.is_empty() && id.len() <= 256 && !id.chars().any(|ch| ch.is_control() || ch.is_whitespace())
}

async fn start(Extension(codex): Extension<Codex>, Json(request): Json<StartRequest>) -> Json<Value> {
    if identifier(&request.params["threadId"]).is_none()
        || !request.params["input"].as_array().is_some_and(|items| !items.is_empty())
    {
        return Json(not_dispatched("A Codex thread ID and non-empty input are required"));
    }
    // Preserve the native input union and per-turn controls used by existing clients.
    let limit = Duration::from_millis(request.timeout_ms.unwrap_or(120_000).clamp(1, 600_000));
    Json(codex.dispatch("turn/start".into(), request.params, limit).await)
}

async fn cancel(Extension(codex): Extension<Codex>, Json(request): Json<CancelRequest>) -> Json<Value> {
    if !valid_id(&request.thread_id) {
        return Json(not_dispatched("A valid Codex thread ID is required"));
    }
    let cancelled = tokio::spawn(async move {
        cancel_turn(&codex, &request.thread_id, Instant::now() + Duration::from_secs(30)).await
    }).await;
    Json(cancelled.unwrap_or_else(|_| unknown_outcome("Codex cancellation stopped")))
}

pub(crate) async fn cancel_turn(codex: &Codex, thread_id: &str, deadline: Instant) -> Value {
    let turn = codex.inner.lock().await.turns.interrupt_candidate(thread_id);
    let turn_id = match turn {
        Ok(Some(turn_id)) => turn_id,
        Err(message) => return not_dispatched(message),
        Ok(None) => {
            let history = codex.call_subscribed("thread/turns/list", json!({
                "threadId": thread_id, "limit": 1, "sortDirection": "desc",
            }), deadline).await;
            if history["success"] != true {
                let mut failure = history;
                failure["outcome"] = json!("notDispatched");
                return failure;
            }
            match latest_active_turn(&history["result"]) {
                Ok(Some(id)) => id.to_owned(),
                Ok(None) => match codex.inner.lock().await.turns.interrupt_candidate(thread_id) {
                    Ok(Some(id)) => id,
                    Ok(None) => return json!({"success": true, "result": {"status": "alreadyIdle"}}),
                    Err(message) => return not_dispatched(message),
                },
                Err(message) => return not_dispatched(message),
            }
        }
    };
    codex.call_subscribed("turn/interrupt", json!({
        "threadId": thread_id, "turnId": turn_id,
    }), deadline).await
}

fn latest_active_turn(result: &Value) -> Result<Option<&str>, &'static str> {
    let turns = result["data"].as_array().ok_or("Codex did not return a turn list")?;
    let Some(turn) = turns.first() else { return Ok(None) };
    match turn["status"].as_str() {
        Some("inProgress") => identifier(&turn["id"]).map(Some).ok_or("Codex did not return an active turn ID"),
        Some("completed" | "interrupted" | "failed") => Ok(None),
        _ => Err("Codex did not confirm the current turn status"),
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn selects_only_a_confirmed_active_turn() {
        assert_eq!(latest_active_turn(&json!({"data": [{"id": "t1", "status": "inProgress"}]})), Ok(Some("t1")));
        assert_eq!(latest_active_turn(&json!({"data": [{"id": "t1", "status": "completed"}]})), Ok(None));
        assert!(latest_active_turn(&json!({"data": [{"status": "inProgress"}]})).is_err());
        assert!(latest_active_turn(&json!({"data": [{"status": "unknown"}]})).is_err());
    }
}
