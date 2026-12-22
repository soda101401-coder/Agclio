//! Turn cancellation helper on the authenticated Codex host, used by `session_runtime::drivers::codex`.

use super::{not_dispatched, Codex};
use serde_json::{json, Value};
use tokio::time::Instant;

fn identifier(value: &Value) -> Option<&str> {
    value.as_str().filter(|id| valid_id(id))
}

fn valid_id(id: &str) -> bool {
    !id.is_empty() && id.len() <= 256 && !id.chars().any(|ch| ch.is_control() || ch.is_whitespace())
}

pub(crate) async fn cancel_turn(codex: &Codex, thread_id: &str, deadline: Instant) -> Value {
    let turn = codex.inner.lock().await.turns.interrupt_candidate(thread_id);
    let turn_id = match turn {
        Ok(Some(turn_id)) => turn_id,
        Err(message) => return not_dispatched(message),
        Ok(None) => {
            let history = codex
                .call_subscribed(
                    "thread/turns/list",
                    json!({
                        "threadId": thread_id, "limit": 1, "sortDirection": "desc",
                    }),
                    deadline,
                )
                .await;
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
    codex
        .call_subscribed(
            "turn/interrupt",
            json!({
                "threadId": thread_id, "turnId": turn_id,
            }),
            deadline,
        )
        .await
}

fn latest_active_turn(result: &Value) -> Result<Option<&str>, &'static str> {
    let turns = result["data"]
        .as_array()
        .ok_or("Codex did not return a turn list")?;
    let Some(turn) = turns.first() else {
        return Ok(None);
    };
    match turn["status"].as_str() {
        Some("inProgress") => identifier(&turn["id"])
            .map(Some)
            .ok_or("Codex did not return an active turn ID"),
        Some("completed" | "interrupted" | "failed") => Ok(None),
        _ => Err("Codex did not confirm the current turn status"),
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn selects_only_a_confirmed_active_turn() {
        assert_eq!(
            latest_active_turn(&json!({"data": [{"id": "t1", "status": "inProgress"}]})),
            Ok(Some("t1"))
        );
        assert_eq!(
            latest_active_turn(&json!({"data": [{"id": "t1", "status": "completed"}]})),
            Ok(None)
        );
        assert!(latest_active_turn(&json!({"data": [{"status": "inProgress"}]})).is_err());
        assert!(latest_active_turn(&json!({"data": [{"status": "unknown"}]})).is_err());
    }
}
