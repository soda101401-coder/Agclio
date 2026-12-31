//! Native AGY waiting interaction presentation and exact reply choices.
use crate::session_runtime::types::{ApprovalItem, ApprovalOption};
use serde_json::{Value,json};
use super::super::approval_tool_summary::{identifier,tool_summary};

pub(super) fn resolve_interaction_type(step: &Value) -> &'static str {
    if let Some(ri) = step.get("requestedInteraction").and_then(Value::as_object) {
        for (field, kind) in [
            ("askQuestion", "ask_question"),
            ("runCommand", "run_command"),
            ("sendCommandInput", "send_command_input"),
            ("filePermission", "file_permission"),
            ("permission", "permission"),
            ("mcp", "mcp"),
            ("approvalInteraction", "approval_interaction"),
            ("readUrlContent", "read_url_content"),
            ("elicitation", "elicitation"),
            ("deploy", "deploy"),
            ("browserAction", "browser_action"),
            ("openBrowserUrl", "open_browser_url"),
            ("executeBrowserJavascript", "execute_browser_javascript"),
            ("captureBrowserScreenshot", "capture_browser_screenshot"),
            ("clickBrowserPixel", "click_browser_pixel"),
            ("openBrowserSetup", "open_browser_setup"),
            ("confirmBrowserSetup", "confirm_browser_setup"),
        ] {
            if ri.contains_key(field) {
                return kind;
            }
        }
    }
    if step.get("askQuestion").is_some()
        || step["type"] == "CORTEX_STEP_TYPE_ASK_QUESTION" || step["type"] == 138 || step["type"] == "138"
        || step["metadata"]["toolCall"]["name"] == "ask_question" {
        "ask_question"
    } else if step.get("runCommand").is_some() {
        "run_command"
    } else if step.get("mcpTool").is_some() {
        "mcp"
    } else if step.get("readUrlContent").is_some() {
        "read_url_content"
    } else {
        "permission"
    }
}

pub(super) fn approval_from_step(
    step_idx: usize,
    step: &Value,
    cascade_id: &str,
    trajectory_id: &str,
) -> ApprovalItem {
    let kind = resolve_interaction_type(step);
    let ri = &step["requestedInteraction"];
    let title = ri["permission"]["actionDescription"]
        .as_str()
        .filter(|s| !s.is_empty())
        .or_else(|| {
            ri["filePermission"]["absolutePathUri"]
                .as_str()
                .filter(|s| !s.is_empty())
        })
        .or_else(|| {
            ri["elicitation"]["message"]
                .as_str()
                .filter(|s| !s.is_empty())
        })
        .or_else(|| {
            step["runCommand"]["proposedCommandLine"]
                .as_str()
                .filter(|s| !s.is_empty())
        })
        .or_else(|| {
            step["runCommand"]["commandLine"]
                .as_str()
                .filter(|s| !s.is_empty())
        })
        .or_else(|| {
            step["metadata"]["toolSummary"]
                .as_str()
                .filter(|s| !s.is_empty())
        })
        .unwrap_or("Approval")
        .to_owned();
    let mut options=Vec::new();
    if !matches!(kind,"ask_question"|"elicitation"){
        let permission=&ri["permission"];
        let scopes=super::interactions::offered_permission_scopes(permission);
        if let Some(scopes)=scopes {
            for scope in scopes {options.push(ApprovalOption{id:format!("scope:{scope}"),label:scope.trim_start_matches("PERMISSION_SCOPE_").to_ascii_lowercase(),kind:Some(if scope=="PERMISSION_SCOPE_ONCE"{"allow_once"}else{"allow_always"}.into())});}
        }else{options.push(ApprovalOption{id:"allow".into(),label:"Allow".into(),kind:Some("allow_once".into())});}
        options.push(ApprovalOption{id:"deny".into(),label:"Deny".into(),kind:Some("reject_once".into())});
    }
    ApprovalItem {
        request_id: format!("step:{step_idx}"),
        kind: kind.to_owned(),
        title,
        preview: mcp_approval_preview(step),
        options,
        payload: json!({
            "cascadeId": cascade_id,
            "trajectoryId": trajectory_id,
            "stepIndex": step_idx,
            "interactionType": kind,
            "proposedCommandLine": step["runCommand"]["proposedCommandLine"].as_str().or_else(||step["runCommand"]["commandLine"].as_str()),
            "requestedInteraction": ri,
        }),
    }
}


fn mcp_approval_preview(step: &Value) -> Option<String> {
    let mcp = &step["mcpTool"];
    let requested = &step["requestedInteraction"]["mcp"];
    let metadata = &step["metadata"]["toolCall"];
    if !mcp.is_object() && !requested.is_object() {
        return None;
    }
    let name = identifier(&mcp["toolCall"]["name"])
        .or_else(|| identifier(&requested["toolCall"]["name"]))
        .or_else(|| identifier(&metadata["name"]))?;
    let server = identifier(&mcp["serverName"])
        .or_else(|| identifier(&requested["serverName"]));
    let args = [&mcp["toolCall"], &requested["toolCall"], metadata].into_iter()
        .find_map(|call| call["argumentsJson"].as_str().filter(|raw| raw.len() <= 4096)
            .and_then(|raw| serde_json::from_str::<Value>(raw).ok()))
        .unwrap_or(Value::Null);
    Some(tool_summary(server, name, &args))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn hub_mcp_waiting_step_preserves_scoped_native_target() {
        let raw = json!({"mcpTool":{"serverName":"agclio-video","toolCall":{"name":"video_session",
            "argumentsJson":"{\"action\":\"list\",\"token\":\"private\"}"}},
            "requestedInteraction":{"mcp":{}}});
        let approval = approval_from_step(4, &raw, "c", "t");
        assert_eq!(approval.kind, "mcp");
        assert_eq!(approval.preview.as_deref(), Some("agclio-video / video_session (action: list)"));
        assert_eq!(approval.request_id, "step:4");
        assert_eq!(approval.options.iter().map(|v|v.id.as_str()).collect::<Vec<_>>(), vec!["allow","deny"]);
        let mut scoped = raw;
        scoped["requestedInteraction"]["permission"] = json!({"approvalScopeFilter":[1,2]});
        let approval = approval_from_step(4, &scoped, "c", "t");
        assert_eq!(approval.options.iter().map(|v|v.id.as_str()).collect::<Vec<_>>(),
            vec!["scope:PERMISSION_SCOPE_ONCE", "scope:PERMISSION_SCOPE_CONVERSATION", "deny"]);
        assert_eq!(approval.preview.as_deref(), Some("agclio-video / video_session (action: list)"));
    }
}
