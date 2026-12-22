use crate::trajectory::step_details::{first_text, subagent_details, tool_output};
use crate::trajectory::diff::{basename, extract_file_diff, strip_file_scheme};
use crate::trajectory::types::{
    CortexErrorDetails, CortexStepStatus, PlanStepItem, ProjectedBlock, ProjectedToolCall,
    RawStep,
};
use serde_json::Value;

pub fn is_user_input_step(step: &RawStep) -> bool {
    step.step_type == "CORTEX_STEP_TYPE_USER_INPUT" || step.user_input.is_some()
}

pub fn is_checkpoint_step(step: &RawStep) -> bool {
    step.step_type == "CORTEX_STEP_TYPE_CHECKPOINT"
}

pub fn is_planner_step(step: &RawStep) -> bool {
    step.step_type == "CORTEX_STEP_TYPE_PLANNER_RESPONSE" || step.planner_response.is_some()
}

pub fn is_noise_step(step: &RawStep) -> bool {
    matches!(
        step.step_type.as_str(),
        "CORTEX_STEP_TYPE_USER_INPUT"
            | "CORTEX_STEP_TYPE_DUMMY"
            | "CORTEX_STEP_TYPE_EPHEMERAL_MESSAGE"
            | "CORTEX_STEP_TYPE_CONVERSATION_HISTORY"
            | "CORTEX_STEP_TYPE_CHECKPOINT"
    )
}

pub fn extract_user_input_text(step: &RawStep) -> String {
    let Some(ui) = &step.user_input else {
        return String::new();
    };
    if let Some(text) = first_text(ui, &["userResponse", "user_response", "query"]) {
        return text.trim().to_owned();
    }
    if let Some(items) = ui.get("items").and_then(Value::as_array) {
        let joined: Vec<&str> = items
            .iter()
            .filter_map(|item| item.get("text").and_then(Value::as_str))
            .map(str::trim)
            .filter(|s| !s.is_empty())
            .collect();
        if !joined.is_empty() {
            return joined.join("\n");
        }
    }
    ui.get("text")
        .and_then(Value::as_str)
        .map(str::trim)
        .unwrap_or("")
        .to_string()
}

pub fn extract_step_error(step: &RawStep) -> Option<CortexErrorDetails> {
    if let Some(em) = &step.error_message {
        if let Some(err) = em.error.as_ref().and_then(CortexErrorDetails::real_error) {
            return Some(err.clone());
        }
        if let Some(msg) = em.message.as_deref().map(str::trim).filter(|s| !s.is_empty()) {
            return Some(CortexErrorDetails {
                user_error_message: msg.to_string(),
                ..Default::default()
            });
        }
    }
    if let Some(pr) = &step.planner_response {
        if let Some(err) = pr.error.as_ref().and_then(CortexErrorDetails::real_error) {
            return Some(err.clone());
        }
    }
    if let Some(err) = step.error.as_ref().and_then(CortexErrorDetails::real_error) {
        return Some(err.clone());
    }
    None
}

pub fn extract_plan_steps(step: &RawStep) -> Vec<PlanStepItem> {
    let mut items = Vec::new();
    if let Some(bu) = &step.brain_update {
        if let Some(deltas) = bu.get("deltas").and_then(Value::as_array) {
            for delta in deltas {
                if let Some(task_deltas) = delta
                    .get("summary")
                    .and_then(|s| s.get("task"))
                    .and_then(|t| t.get("deltas"))
                    .and_then(Value::as_array)
                {
                    for td in task_deltas {
                        let id = td.get("id").and_then(Value::as_str).unwrap_or("").to_string();
                        let content = td
                            .get("content")
                            .and_then(Value::as_str)
                            .unwrap_or("")
                            .trim()
                            .to_string();
                        if content.is_empty() {
                            continue;
                        }
                        let raw_status = td.get("status").and_then(Value::as_str).unwrap_or("");
                        let status = match raw_status {
                            "TASK_STATUS_DONE" => "completed",
                            "TASK_STATUS_IN_PROGRESS" => "in_progress",
                            "TASK_STATUS_TODO" => "pending",
                            _ => "unknown",
                        };
                        items.push(PlanStepItem {
                            id,
                            content,
                            status: status.to_string(),
                        });
                    }
                }
                if let Some(plan) = delta.get("summary").and_then(|s| s.get("plan")) {
                    if let Some(added) = plan
                        .get("itemsAdded")
                        .or_else(|| plan.get("items_added"))
                        .and_then(Value::as_array)
                    {
                        for (idx, val) in added.iter().enumerate() {
                            if let Some(text) = val.as_str().map(str::trim).filter(|s| !s.is_empty()) {
                                items.push(PlanStepItem {
                                    id: format!("added_{idx}"),
                                    content: text.to_string(),
                                    status: "pending".to_string(),
                                });
                            }
                        }
                    }
                    if let Some(done) = plan
                        .get("itemsCompleted")
                        .or_else(|| plan.get("items_completed"))
                        .and_then(Value::as_array)
                    {
                        for (idx, val) in done.iter().enumerate() {
                            if let Some(text) = val.as_str().map(str::trim).filter(|s| !s.is_empty()) {
                                items.push(PlanStepItem {
                                    id: format!("completed_{idx}"),
                                    content: text.to_string(),
                                    status: "completed".to_string(),
                                });
                            }
                        }
                    }
                }
            }
        }
    }
    items
}

fn step_status_str(status: CortexStepStatus) -> &'static str {
    match status {
        CortexStepStatus::Done => "SUCCESS",
        CortexStepStatus::Error => "FAILED",
        CortexStepStatus::Canceled | CortexStepStatus::Interrupted => "CANCELED",
        CortexStepStatus::Waiting => "PENDING_APPROVAL",
        _ => "RUNNING",
    }
}

fn infer_tool_name_and_type(step: &RawStep) -> (String, String, String) {
    if let Some(tc) = step.metadata.as_ref().and_then(|m| m.tool_call.as_ref()) {
        let name = tc.name.trim().to_string();
        if !name.is_empty() {
            let lower = name.to_lowercase();
            let tool_type = match lower.as_str() {
                "run_command" | "bash" | "terminal" | "shell_exec" => "BASH",
                "view_file" | "read_file" => "VIEW_FILE",
                "write_to_file" | "write_file" | "replace_file_content" | "multi_replace_file_content" | "edit_file" | "code_action" => "EDIT_FILE",
                "list_dir" | "list_directory" => "LIST_DIR",
                "grep_search" => "GREP_SEARCH",
                "find" | "find_by_name" => "FIND",
                "search_web" => "SEARCH_WEB",
                "ask_question" => "ASK_CHOICE",
                "invoke_subagent" | "browser_subagent" => "SUBAGENT",
                _ if lower.starts_with("mcp_") || lower == "call_mcp_tool" => "MCP",
                _ => "OTHER",
            };
            let cmd = step
                .metadata
                .as_ref()
                .map(|m| m.tool_summary.trim())
                .filter(|s| !s.is_empty())
                .unwrap_or(&name)
                .to_string();
            return (name, tool_type.to_string(), cmd);
        }
    }

    if let Some(rc) = &step.run_command {
        let cmd = rc
            .get("commandLine")
            .or_else(|| rc.get("command_line"))
            .or_else(|| rc.get("command"))
            .and_then(Value::as_str)
            .unwrap_or("run_command")
            .to_string();
        return ("run_command".to_string(), "BASH".to_string(), cmd);
    }
    if let Some(vf) = &step.view_file {
        let path = vf
            .get("absolutePathUri")
            .or_else(|| vf.get("absolute_path_uri"))
            .and_then(Value::as_str)
            .map(strip_file_scheme)
            .unwrap_or_default();
        return ("view_file".to_string(), "VIEW_FILE".to_string(), path);
    }
    if step.code_action.is_some() || step.write_to_file.is_some() || step.file_change.is_some() {
        let path = extract_file_diff(step).map(|d| d.path).unwrap_or_default();
        return ("edit_file".to_string(), "EDIT_FILE".to_string(), path);
    }
    if let Some(gs) = &step.grep_search {
        let q = gs
            .get("query")
            .and_then(Value::as_str)
            .unwrap_or("grep_search")
            .to_string();
        return ("grep_search".to_string(), "GREP_SEARCH".to_string(), q);
    }
    if let Some(sw) = &step.search_web {
        let q = sw
            .get("query")
            .and_then(Value::as_str)
            .unwrap_or("search_web")
            .to_string();
        return ("search_web".to_string(), "SEARCH_WEB".to_string(), q);
    }
    if step.ask_question.is_some() {
        return ("ask_question".to_string(), "ASK_CHOICE".to_string(), "等待选择".to_string());
    }
    if step.invoke_subagent.is_some() {
        return ("invoke_subagent".to_string(), "SUBAGENT".to_string(), "子代理".to_string());
    }
    if step.browser_subagent.is_some() {
        return ("browser_subagent".to_string(), "SUBAGENT".to_string(), "浏览器子代理".to_string());
    }
    if step.mcp_tool.is_some() {
        return ("mcp_tool".to_string(), "MCP".to_string(), "MCP".to_string());
    }

    let fallback = step
        .step_type
        .strip_prefix("CORTEX_STEP_TYPE_")
        .unwrap_or(&step.step_type)
        .to_lowercase();
    (fallback.clone(), "OTHER".to_string(), fallback)
}

pub fn extract_step_blocks(
    turn_id: &str,
    step: &RawStep,
    step_index: i32,
    is_streaming: bool,
    user_responded: bool,
) -> (Vec<ProjectedBlock>, Option<ProjectedToolCall>) {
    let mut blocks = Vec::new();
    let mut tool_call_out = None;

    if is_checkpoint_step(step) {
        if step.status == CortexStepStatus::Done {
            blocks.push(ProjectedBlock::CompactionEvent {
                id: format!("{turn_id}_compact_{step_index}"),
                step_index,
                status: "SUCCESS".to_string(),
            });
        }
        return (blocks, None);
    }

    // Planner response: thinking + text + optional error
    if let Some(pr) = &step.planner_response {
        let thinking = pr.thinking.trim();
        if !thinking.is_empty() {
            blocks.push(ProjectedBlock::Thinking {
                id: format!("{turn_id}_thought_{step_index}"),
                step_index,
                text: thinking.to_string(),
                status: if is_streaming { "RUNNING" } else { "SUCCESS" }.to_string(),
                duration_ms: pr.thinking_duration_ms,
            });
        }
        let response = pr.response.trim();
        if !response.is_empty() {
            blocks.push(ProjectedBlock::Text {
                id: format!("{turn_id}_text_{step_index}"),
                step_index,
                markdown: response.to_string(),
                is_intermediate: false,
                is_final: !is_streaming,
            });
        }
        if let Some(err) = pr.error.as_ref().and_then(CortexErrorDetails::real_error) {
            blocks.push(ProjectedBlock::ErrorDetail {
                id: format!("{turn_id}_err_{step_index}"),
                step_index,
                status: "FAILED".to_string(),
                message: err.display_summary(),
                error_code: err.error_code,
            });
        }
        return (blocks, None);
    }

    // Error-only step
    if let Some(err) = extract_step_error(step) {
        blocks.push(ProjectedBlock::ErrorDetail {
            id: format!("{turn_id}_err_{step_index}"),
            step_index,
            status: "FAILED".to_string(),
            message: err.display_summary(),
            error_code: err.error_code,
        });
        return (blocks, None);
    }

    // Plan / brain update
    let plan_items = extract_plan_steps(step);
    if !plan_items.is_empty() {
        let all_done = plan_items.iter().all(|p| p.status == "completed");
        blocks.push(ProjectedBlock::PlanProgress {
            id: format!("{turn_id}_plan_{step_index}"),
            step_index,
            status: if all_done { "SUCCESS" } else { "RUNNING" }.to_string(),
            steps: plan_items,
        });
        return (blocks, None);
    }

    // Notify user
    if let Some(nu) = &step.notify_user {
        let content = nu
            .get("notificationContent")
            .or_else(|| nu.get("notification_content"))
            .or_else(|| nu.get("message"))
            .and_then(Value::as_str)
            .map(str::trim)
            .unwrap_or("");
        if !content.is_empty() {
            blocks.push(ProjectedBlock::Text {
                id: format!("{turn_id}_notify_{step_index}"),
                step_index,
                markdown: content.to_string(),
                is_intermediate: false,
                is_final: !is_streaming,
            });
            return (blocks, None);
        }
    }

    // Task boundary
    if let Some(tb) = &step.task_boundary {
        let mode = tb.get("mode").and_then(Value::as_str).unwrap_or("");
        let mode_label = match mode {
            "PLANNING" => "规划",
            "EXECUTION" => "执行",
            "VERIFICATION" => "验证",
            _ => "",
        };
        let title_part = tb
            .get("taskName")
            .or_else(|| tb.get("task_name"))
            .or_else(|| tb.get("taskStatus"))
            .or_else(|| tb.get("task_status"))
            .and_then(Value::as_str)
            .map(str::trim)
            .unwrap_or("");
        let text = match (mode_label.is_empty(), title_part.is_empty()) {
            (false, false) => format!("{mode_label} · {title_part}"),
            (false, true) => mode_label.to_string(),
            (true, false) => title_part.to_string(),
            (true, true) => String::new(),
        };
        if !text.is_empty() {
            blocks.push(ProjectedBlock::SystemNotice {
                id: format!("{turn_id}_notice_{step_index}"),
                step_index,
                text,
            });
            return (blocks, None);
        }
    }

    // Waiting / interaction request
    let is_waiting = step.status == CortexStepStatus::Waiting || step.requested_interaction.is_some();
    if is_waiting {
        let (_, tool_type, cmd) = infer_tool_name_and_type(step);
        let interaction_kind = if tool_type == "ASK_CHOICE" {
            "ask_question"
        } else {
            "permission"
        };
        blocks.push(ProjectedBlock::InteractionRequest {
            id: format!("{turn_id}_perm_{step_index}"),
            step_index,
            interaction_kind: interaction_kind.to_string(),
            status: if user_responded {
                "RUNNING"
            } else {
                "PENDING_APPROVAL"
            }
            .to_string(),
            command: if cmd.is_empty() {
                "需要授权".to_string()
            } else {
                cmd
            },
        });
        return (blocks, None);
    }

    // Generic / concrete tool step
    if !is_noise_step(step) {
        let (name, tool_type, command) = infer_tool_name_and_type(step);
        let diff = extract_file_diff(step);
        let output = tool_output(step, diff.as_ref());
        let id = step
            .metadata
            .as_ref()
            .and_then(|m| m.tool_call.as_ref())
            .map(|t| t.id.trim().to_string())
            .filter(|s| !s.is_empty())
            .unwrap_or_else(|| format!("step_{step_index}"));
        let action_title = step
            .metadata
            .as_ref()
            .map(|m| m.tool_action.trim().to_string())
            .filter(|s| !s.is_empty());

        let tc = ProjectedToolCall {
            id: id.clone(),
            step_index,
            name: name.clone(),
            tool_type: tool_type.clone(),
            status: step_status_str(step.status).to_string(),
            command,
            action_title,
            output,
            file_diff: diff.clone(),
        };

        if matches!(name.to_lowercase().as_str(), "invoke_subagent" | "browser_subagent") {
            let (child_conversation_id, role, result_summary) = subagent_details(step, tc.output.as_deref());
            blocks.push(ProjectedBlock::SubagentActivity {
                id: format!("{turn_id}_subagent_{step_index}"),
                step_index,
                tool_name: name,
                child_conversation_id,
                role,
                result_summary,
                status: tc.status.clone(),
            });
        } else {
            blocks.push(ProjectedBlock::ToolExecution {
                id: format!("{turn_id}_tool_{step_index}"),
                step_index,
                tool_call: tc.clone(),
            });
        }

        if let Some(file_diff) = diff {
            let summary = basename(&file_diff.path);
            blocks.push(ProjectedBlock::FileDiff {
                id: format!("{turn_id}_diff_{step_index}"),
                step_index,
                summary,
                diff: file_diff,
            });
        }

        tool_call_out = Some(tc);
    }

    (blocks, tool_call_out)
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::trajectory::types::RawErrorMessage;
    use serde_json::json;

    #[test]
    fn ignores_empty_cloud_error_object_and_extracts_real_error() {
        let empty_step = RawStep {
            error_message: Some(RawErrorMessage {
                error: Some(CortexErrorDetails::default()),
                should_show_user: true,
                message: None,
            }),
            ..Default::default()
        };
        assert!(extract_step_error(&empty_step).is_none());

        let real_step = RawStep {
            error_message: Some(RawErrorMessage {
                error: Some(CortexErrorDetails {
                    user_error_message: "Rate limit exceeded".to_string(),
                    error_code: 429,
                    ..Default::default()
                }),
                should_show_user: true,
                message: None,
            }),
            ..Default::default()
        };
        let err = extract_step_error(&real_step).expect("expected real error");
        assert_eq!(err.error_code, 429);
        assert_eq!(err.display_summary(), "Rate limit exceeded");
    }

    #[test]
    fn extracts_brain_update_plan_items() {
        let step = RawStep {
            brain_update: Some(json!({
                "deltas": [{
                    "summary": {
                        "task": {
                            "deltas": [
                                { "id": "t1", "content": "Build Rust engine", "status": "TASK_STATUS_DONE" },
                                { "id": "t2", "content": "Wire Kotlin client", "status": "TASK_STATUS_IN_PROGRESS" }
                            ]
                        }
                    }
                }]
            })),
            ..Default::default()
        };
        let (blocks, _) = extract_step_blocks("conv_1", &step, 3, false, false);
        assert_eq!(blocks.len(), 1);
        match &blocks[0] {
            ProjectedBlock::PlanProgress { status, steps, .. } => {
                assert_eq!(status, "RUNNING");
                assert_eq!(steps.len(), 2);
                assert_eq!(steps[0].status, "completed");
                assert_eq!(steps[1].status, "in_progress");
            }
            other => panic!("unexpected block: {other:?}"),
        }
    }
}
