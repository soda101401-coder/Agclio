//! A side question is an explicit, independently completed native request,
//! never an ordinary user turn or a synthesized completion receipt.
use crate::session_runtime::{
    driver::DriverError,
    types::{RunPhase, RunState},
};
use serde_json::{Value, json};
use std::time::Duration;

pub(crate) const ACTION: &str = "side_question";
// The existing Android command reader has a 150s timeout. Leave room for the
// native owner/list validation; do not extend every ordinary HTTP operation.
pub(super) const TIMEOUT: Duration = Duration::from_secs(120);

pub(super) fn question(params: &Value) -> Result<&str, DriverError> {
    params["question"]
        .as_str()
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .ok_or_else(|| DriverError::bad_request("Side question is empty"))
}

pub(super) fn active_target(state: &RunState) -> Result<Option<(&str, bool)>, DriverError> {
    match state.phase {
        RunPhase::Running | RunPhase::WaitingApproval => state
            .active_turn_id
            .as_deref()
            .filter(|id| !id.is_empty())
            .map(|id| Some((id, true)))
            .ok_or_else(|| {
                DriverError::conflict("Native active turn is not confirmed; wait for its receipt")
            }),
        RunPhase::Starting | RunPhase::Cancelling => Err(DriverError::conflict(
            "Native turn is changing; ask the side question again once confirmed",
        )),
        RunPhase::Idle | RunPhase::Error => Ok(None),
    }
}

pub(super) fn listed_target(result: &Value) -> Result<(&str, bool), DriverError> {
    let turn = result["data"]
        .as_array()
        .and_then(|rows| rows.first())
        .ok_or_else(|| {
            DriverError::conflict("Start the conversation before asking a side question")
        })?;
    let id = turn["id"]
        .as_str()
        .filter(|id| !id.is_empty())
        .ok_or_else(|| DriverError::internal("Native latest turn has no identity"))?;
    let active = match turn["status"].as_str() {
        Some("inProgress") => true,
        Some("completed" | "failed" | "interrupted") => false,
        _ => {
            return Err(DriverError::conflict(
                "Native latest turn status was not confirmed",
            ));
        }
    };
    Ok((id, active))
}

pub(super) fn codex_params(thread: &str, turn: &str, active: bool, prompt: &str) -> Value {
    let mut params = json!({"threadId":thread,"expectedTurnId":turn,"prompt":prompt});
    if active {
        params["allowInProgressTurn"] = json!(true);
    }
    params
}

pub(super) fn codex_answer(result: &Value, parent: &str, turn: &str) -> Result<Value, DriverError> {
    if result["sourceTurnId"].as_str() != Some(turn) {
        return Err(DriverError::internal(
            "Codex side question source turn was not confirmed",
        ));
    }
    let response_id = result["responseId"]
        .as_str()
        .filter(|s| !s.is_empty())
        .ok_or_else(|| {
            DriverError::internal("Codex side question has no native response identity")
        })?;
    let answer = result["text"]
        .as_str()
        .filter(|s| !s.trim().is_empty())
        .ok_or_else(|| DriverError::internal("Codex side question returned no text answer"))?;
    Ok(
        json!({"parentConversationId":parent,"sourceTurnId":turn,"responseId":response_id,"answer":answer}),
    )
}

pub(super) fn claude_answer(reply: &Value, parent: &str) -> Result<Value, DriverError> {
    if reply["subtype"] != "success" {
        let text = reply["error"]
            .as_str()
            .unwrap_or("Claude side question was rejected or unsupported");
        let lower = text.to_ascii_lowercase();
        return Err(
            if lower.contains("unsupported")
                || lower.contains("unknown subtype")
                || lower.contains("not supported")
            {
                DriverError::not_implemented(
                    "This Claude version does not support native side questions",
                )
            } else {
                DriverError::internal(text)
            },
        );
    }
    let answer = reply["response"]["response"]
        .as_str()
        .filter(|s| !s.trim().is_empty())
        .ok_or_else(|| DriverError::internal("Claude side question returned no text answer"))?;
    let request_id = reply["request_id"]
        .as_str()
        .filter(|s| !s.is_empty())
        .ok_or_else(|| {
            DriverError::internal("Claude side question has no native response identity")
        })?;
    Ok(json!({"parentConversationId":parent,"responseId":request_id,"answer":answer}))
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn explicit_native_target_and_answer_never_fall_back_to_a_new_turn() {
        let state = RunState {
            phase: RunPhase::Running,
            active_turn_id: Some("active".into()),
            ..Default::default()
        };
        assert_eq!(active_target(&state).unwrap(), Some(("active", true)));
        assert!(
            active_target(&RunState {
                active_turn_id: None,
                ..state.clone()
            })
            .is_err()
        );
        assert!(
            active_target(&RunState {
                phase: RunPhase::Starting,
                ..state
            })
            .is_err()
        );
        let listed = json!({"data":[{"id":"latest","status":"completed"}]});
        assert_eq!(listed_target(&listed).unwrap(), ("latest", false));
        assert!(listed_target(&json!({"data":[{"id":"latest","status":"unknown"}]})).is_err());
        assert_eq!(
            codex_params("parent", "active", true, "why?"),
            json!({"threadId":"parent","expectedTurnId":"active","prompt":"why?","allowInProgressTurn":true})
        );
        assert!(
            codex_params("parent", "latest", false, "why?")
                .get("allowInProgressTurn")
                .is_none()
        );
        let actual = json!({"sourceTurnId":"active","responseId":"native-answer","text":"because"});
        assert_eq!(
            codex_answer(&actual, "parent", "active").unwrap()["answer"],
            "because"
        );
        assert!(codex_answer(&actual, "parent", "other").is_err());
        assert!(
            codex_answer(
                &json!({"sourceTurnId":"active","responseId":"id","text":null}),
                "parent",
                "active"
            )
            .is_err()
        );
    }

    #[test]
    fn claude_requires_matching_control_response_with_text_not_ack() {
        let actual = json!({"subtype":"success","request_id":"native-control","response":{"response":"answer"}});
        assert_eq!(
            claude_answer(&actual, "parent").unwrap()["answer"],
            "answer"
        );
        assert!(
            claude_answer(
                &json!({"subtype":"success","request_id":"id","response":{}}),
                "parent"
            )
            .is_err()
        );
        assert_eq!(
            claude_answer(
                &json!({"subtype":"error","error":"unknown subtype side_question"}),
                "parent"
            )
            .unwrap_err()
            .outcome,
            Some("notSupported")
        );
    }
}
