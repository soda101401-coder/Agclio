//! AGY native history summaries. The queried backend, not a workspace path, identifies cloud sessions.
use super::projection::{parse_run_phase, parse_timestamp_ms};
use crate::session_runtime::types::{ProviderId, RunPhase, SessionKey, SessionSummary, now_ms};
use serde_json::{Value, json};

/// Maps `GetAllCascadeTrajectories` (`trajectorySummaries`) or `JetboxSubscribeToSummaries`
/// (`updates`) response into unified `SessionSummary` rows.
pub(crate) fn project_summaries(profile: &str, response: &Value) -> Vec<SessionSummary> {
    project_summaries_backend(profile, response, false)
}

pub(super) fn project_summaries_backend(profile: &str, response: &Value, cloud_backend: bool) -> Vec<SessionSummary> {
    let map = response["trajectorySummaries"]
        .as_object()
        .or_else(|| response["updates"].as_object());
    let Some(map) = map else {
        return Vec::new();
    };
    let mut rows = Vec::with_capacity(map.len());
    for (cid, summary_obj) in map {
        if summary_obj["killed"].as_bool() == Some(true)
            && summary_obj["status"].as_str().unwrap_or("") == "CASCADE_RUN_STATUS_UNSPECIFIED"
        {
            continue;
        }
        let Ok(key) = SessionKey::validated(profile, ProviderId::Agy, cid) else {
            continue;
        };
        let cloud = cloud_backend || summary_obj["cloud"] == true;
        let metadata = &summary_obj["trajectoryMetadata"];
        let annotations = &summary_obj["annotations"];
        let ann_title = annotations["title"]
            .as_str()
            .map(str::trim)
            .filter(|s| !s.is_empty());
        let raw_summary = summary_obj["summary"]
            .as_str()
            .map(str::trim)
            .filter(|s| !s.is_empty());
        let step_count = summary_obj["stepCount"].as_u64().unwrap_or(0);
        if !cloud && ann_title.is_none() && raw_summary.is_none() && step_count == 0 {
            continue;
        }
        let title = ann_title
            .or(raw_summary)
            .unwrap_or("Conversation")
            .to_owned();
        let cwd = (!cloud).then(|| metadata["workspaceUris"]
            .as_array()
            .and_then(|a| a.first())
            .and_then(Value::as_str)
            .or_else(|| {
                summary_obj["workspaces"]
                    .as_array()
                    .and_then(|a| a.first())
                    .and_then(|w| w["workspaceFolderAbsoluteUri"].as_str())
            })
            .filter(|s| !s.is_empty())
            .map(|u| u.strip_prefix("file://").unwrap_or(u).to_owned())).flatten();
        let created_at_ms=parse_timestamp_ms(&summary_obj["createdTime"]);
        let updated_at_ms=parse_timestamp_ms(&summary_obj["lastModifiedTime"])
            .or(created_at_ms).unwrap_or(0);
        let waiting_steps = summary_obj["waitingSteps"]
            .as_array()
            .map(|a| a.len())
            .unwrap_or(0);
        let phase = parse_run_phase(summary_obj["status"].as_str(), waiting_steps > 0);
        let status_code = match phase { RunPhase::Running => "AGY_STATUS_RUNNING", RunPhase::WaitingApproval => "AGY_STATUS_WAITING_APPROVAL", RunPhase::Cancelling => "AGY_STATUS_CANCELING", _ => "AGY_STATUS_IDLE" };
        let native_ext = json!({
            "createdAtMs":created_at_ms,"updatedAtMs":updated_at_ms,
            "stepCount": step_count, "trajectoryId": summary_obj["trajectoryId"], "runStatus": summary_obj["status"],
            "statusCode": status_code, "titleSource": if ann_title.is_some() {"annotation"} else if raw_summary.is_some() {"summary"} else {"placeholder"}, "titleKey": (ann_title.is_none() && raw_summary.is_none()).then_some("session.default_title"),
            "archived": annotations["archived"].as_bool().unwrap_or(false),
            "pinned": annotations["pinned"].as_bool().unwrap_or(false),
            "markedAsUnread": annotations["markedAsUnread"].as_bool().unwrap_or(false),
            "waitingStepCount": waiting_steps,
            "cloud": cloud,
            "cloudProjectId": cloud.then(|| metadata["projectId"].as_str().filter(|id| !id.is_empty())).flatten(),
            "cloudEnvironmentId": cloud.then(|| metadata["environmentId"].as_str().filter(|id| !id.is_empty())).flatten(),
            "notFullyIdle": summary_obj["notFullyIdle"].as_bool().unwrap_or(false),
            "parentConversationId": summary_obj["trajectoryMetadata"]["parentConversationId"],
            "annotations": annotations,
        });
        rows.push(SessionSummary {
            key,
            title,
            cwd,
            updated_at_ms,
            phase,
            native_ext,
            pending_approval_count: 0,
            canonical_meta: Default::default(),
        });
    }
    rows.sort_by(|a, b| b.updated_at_ms.cmp(&a.updated_at_ms));
    rows
}


#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn native_title_source_distinguishes_annotation_summary_and_placeholder() {
        let rows = project_summaries("default", &json!({"updates":{
            "manual":{"annotations":{"title":"Manual English"},"summary":"Auto English","stepCount":1},
            "automatic":{"summary":"Auto English","stepCount":1},
            "empty":{"stepCount":1}
        }}));
        let row = |id: &str| rows.iter().find(|r| r.key.conversation_id == id).unwrap();
        assert_eq!(row("manual").title, "Manual English");
        assert_eq!(row("manual").native_ext["titleSource"], "annotation");
        assert_eq!(row("automatic").native_ext["titleSource"], "summary");
        assert_eq!(row("empty").native_ext["titleSource"], "placeholder");
    }
}
