//! One action footer per native Codex turn. Completing an item only seals its text.
use super::*;

pub(super) fn text_meta(item: &Value) -> Value {
    let mut meta = json!({
        "itemType": item["type"],
        "phase": item["phase"],
        "replyFinal": false,
    });
    if let Some(questions) = async_questions::questions(item) {
        meta["delivery"] = json!("async");
        meta["codexAsyncQuestions"] = questions;
    }
    meta
}

fn duration_ms(turn: &Value) -> Option<i64> {
    turn["durationMs"]
        .as_i64()
        .filter(|ms| *ms > 0)
        .or_else(|| {
            let start = turn["startedAt"].as_i64().filter(|s| *s > 0)?;
            turn["completedAt"]
                .as_i64()?
                .checked_sub(start)?
                .checked_mul(1000)
                .filter(|ms| *ms > 0)
        })
}

fn reply_index(messages: &[SessionMessage], turn_id: Option<&str>) -> Option<usize> {
    let mut fallback = None;
    for (i, msg) in messages.iter().enumerate().rev() {
        if msg.turn_id.as_deref() != turn_id {
            continue;
        }
        if msg.role != "assistant" || msg.text.trim().is_empty() {
            continue;
        }
        match msg.meta["phase"].as_str() {
            Some("final_answer") => return Some(i),
            Some("commentary") => continue,
            _ => {
                fallback.get_or_insert(i);
            }
        }
    }
    fallback
}

fn settle(message: &mut SessionMessage, turn: &Value) {
    if !message.meta.is_object() && !message.meta.is_null() {
        return;
    }
    message.meta["replyFinal"] = json!(true);
    if let Some(ms) = duration_ms(turn) {
        message.meta["responseDurationMs"] = json!(ms);
    }
}

pub(super) fn settle_history(messages: &mut [SessionMessage], turn: &Value) {
    if !turn["status"].as_str().is_some_and(crate::codex_stdio::terminal_turn_status) {
        return;
    }
    if let Some(i) = reply_index(messages, turn["id"].as_str()) {
        settle(&mut messages[i], turn);
    }
}

pub(super) fn completed_reply(
    snapshot: &SessionSnapshot,
    id: &str,
    turn: &Value,
) -> Option<SessionMessage> {
    let i = reply_index(&snapshot.messages, Some(id))?;
    let mut message = snapshot.messages[i].clone();
    settle(&mut message, turn);
    (message != snapshot.messages[i]).then_some(message)
}
