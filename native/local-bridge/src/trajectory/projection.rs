use crate::trajectory::ingestion::{extract_step_blocks, extract_user_input_text, is_user_input_step};
use crate::trajectory::metrics::compute_turn_usage_stats;
use crate::trajectory::step_details::{user_attachments, user_client_id};
use crate::trajectory::types::{
    ProjectedBlock, ProjectedMessage, ProjectedToolCall, RawStep,
};
use serde_json::Value;
use std::collections::{BTreeMap, HashSet};

fn apply_step_hook_label(tc: &mut ProjectedToolCall, hook: &Value) {
    let hook_type = hook
        .get("type")
        .or_else(|| hook.get("hookType"))
        .and_then(Value::as_str)
        .unwrap_or("");
    let base = match hook_type {
        "PRE_TOOL_USE" => "前置钩子",
        "POST_TOOL_USE" => "后置钩子",
        "PRE_INVOCATION" => "调用前钩子",
        "POST_INVOCATION" => "调用后钩子",
        "STOP" => "停止钩子",
        _ => "钩子",
    };
    let name = hook
        .get("name")
        .or_else(|| hook.get("hookName"))
        .and_then(Value::as_str)
        .map(str::trim)
        .unwrap_or("");
    let label = if name.is_empty() {
        base.to_string()
    } else {
        format!("{base} · {name}")
    };
    match &mut tc.action_title {
        None => tc.action_title = Some(label),
        Some(existing) if !existing.contains(&label) => {
            *existing = format!("{existing} · {label}");
        }
        _ => {}
    }
}

pub fn project_steps_to_messages(
    conversation_id: &str,
    steps: &BTreeMap<i32, RawStep>,
    step_hooks: &BTreeMap<i32, Value>,
    user_responded_steps: &HashSet<i32>,
    turn_cost_by_key: &BTreeMap<String, f64>,
    is_running: bool,
    is_waiting_interaction: bool,
) -> Vec<ProjectedMessage> {
    project_steps_from(
        conversation_id, steps.iter().map(|(&idx, step)| (idx, step)), step_hooks,
        user_responded_steps, turn_cost_by_key, is_running, is_waiting_interaction, 0,
    )
}

pub(super) fn project_steps_from<'a>(
    conversation_id: &str,
    steps: impl Iterator<Item = (i32, &'a RawStep)>,
    step_hooks: &BTreeMap<i32, Value>,
    user_responded_steps: &HashSet<i32>,
    turn_cost_by_key: &BTreeMap<String, f64>,
    is_running: bool,
    is_waiting_interaction: bool,
    mut assistant_turn_idx: usize,
) -> Vec<ProjectedMessage> {
    let mut messages = Vec::new();
    let mut current_asst_steps: Vec<(i32, &RawStep)> = Vec::new();

    let flush_assistant = |messages: &mut Vec<ProjectedMessage>,
                           asst_steps: &mut Vec<(i32, &RawStep)>,
                           asst_idx: &mut usize,
                           is_last_turn: bool| {
        if asst_steps.is_empty() {
            return;
        }
        let start_step = asst_steps.first().map(|(i, _)| *i).unwrap_or(0);
        let end_step = asst_steps.last().map(|(i, _)| *i).unwrap_or(start_step);
        let turn_id = format!("{conversation_id}_{start_step}");
        let streaming_turn = is_last_turn && is_running && !is_waiting_interaction;

        let mut blocks = Vec::new();
        let mut tool_calls = Vec::new();
        let mut seen_tool_steps = HashSet::new();
        let mut content_parts = Vec::new();
        let mut model_id: Option<String> = None;

        for (step_idx, step) in asst_steps.iter() {
            if model_id.is_none() {
                model_id = step
                    .metadata
                    .as_ref()
                    .and_then(|m| m.generator_model.clone())
                    .filter(|s| !s.trim().is_empty());
            }
            let step_streaming = streaming_turn && step.status.is_active();
            let user_responded = user_responded_steps.contains(step_idx);
            let (mut step_blocks, maybe_tc) =
                extract_step_blocks(&turn_id, step, *step_idx, step_streaming, user_responded);

            if let Some(mut tc) = maybe_tc {
                if seen_tool_steps.insert(*step_idx) {
                    if let Some(hook) = step_hooks.get(step_idx) {
                        apply_step_hook_label(&mut tc, hook);
                    }
                    // Sync updated tool_call back into ToolExecution block if present.
                    for blk in &mut step_blocks {
                        if let ProjectedBlock::ToolExecution { tool_call, .. } = blk {
                            *tool_call = tc.clone();
                        }
                    }
                    tool_calls.push(tc);
                }
            }

            for blk in step_blocks {
                match &blk {
                    ProjectedBlock::Text { markdown, .. } if !markdown.trim().is_empty() => {
                        content_parts.push(markdown.clone());
                    }
                    ProjectedBlock::Thinking { text, .. } if !text.trim().is_empty() => {
                        content_parts.push(format!("<!-- thought -->\n{text}\n<!-- /thought -->"));
                    }
                    ProjectedBlock::ToolExecution { tool_call, .. } => {
                        content_parts.push(format!("<!-- tool_call:{} -->", tool_call.id));
                    }
                    _ => {}
                }
                blocks.push(blk);
            }
        }

        // Mark intermediate vs final text blocks
        let last_tool_idx = blocks
            .iter()
            .rposition(|b| {
                matches!(
                    b,
                    ProjectedBlock::ToolExecution { .. }
                        | ProjectedBlock::SubagentActivity { .. }
                        | ProjectedBlock::InteractionRequest { .. }
                )
            });
        let last_text_idx = blocks
            .iter()
            .rposition(|b| matches!(b, ProjectedBlock::Text { markdown, .. } if !markdown.trim().is_empty()));

        for (idx, blk) in blocks.iter_mut().enumerate() {
            if let ProjectedBlock::Text {
                is_intermediate,
                is_final,
                ..
            } = blk
            {
                let has_tool_after = last_tool_idx.is_some_and(|ti| ti > idx);
                *is_intermediate = has_tool_after;
                *is_final = !streaming_turn && !has_tool_after && last_text_idx == Some(idx);
            }
        }

        let mut turn_usage = compute_turn_usage_stats(
            &turn_id,
            asst_steps.iter().map(|(_, s)| *s),
        );
        let cost = turn_cost_by_key
            .get(&turn_id)
            .or_else(|| turn_cost_by_key.get(&asst_idx.to_string()))
            .or_else(|| turn_id.rsplit('_').next().and_then(|k| turn_cost_by_key.get(k)))
            .copied();
        if let (Some(u), Some(c)) = (turn_usage.as_mut(), cost) {
            u.cost_usd = Some(c);
        }

        messages.push(ProjectedMessage {
            id: turn_id,
            role: "assistant".to_string(),
            step_index: start_step,
            end_step_index: end_step,
            content: content_parts.join("\n\n"),
            is_streaming: streaming_turn,
            model_id,
            blocks,
            tool_calls,
            turn_usage,
            attachments: Vec::new(),
            client_message_id: None,
        });
        *asst_idx += 1;
        asst_steps.clear();
    };

    for (step_idx, step) in steps {
        if is_user_input_step(step) {
            flush_assistant(&mut messages, &mut current_asst_steps, &mut assistant_turn_idx, false);
            let text = extract_user_input_text(step);
            messages.push(ProjectedMessage {
                id: format!("user_{conversation_id}_{step_idx}"),
                role: "user".to_string(),
                step_index: step_idx,
                end_step_index: step_idx,
                content: text,
                is_streaming: false,
                model_id: None,
                blocks: Vec::new(),
                tool_calls: Vec::new(),
                turn_usage: None,
                attachments: user_attachments(step, step_idx),
                client_message_id: user_client_id(step).map(ToString::to_string),
            });
        } else {
            current_asst_steps.push((step_idx, step));
        }
    }

    flush_assistant(&mut messages, &mut current_asst_steps, &mut assistant_turn_idx, true);
    messages
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::trajectory::types::{CortexStepStatus, RawPlannerResponse};
    use serde_json::json;

    #[test]
    fn projects_user_and_assistant_turns_with_final_flag() {
        let mut steps = BTreeMap::new();
        steps.insert(
            0,
            RawStep {
                step_type: "CORTEX_STEP_TYPE_USER_INPUT".to_string(),
                user_input: Some(json!({ "text": "hello" })),
                ..Default::default()
            },
        );
        steps.insert(
            1,
            RawStep {
                step_type: "CORTEX_STEP_TYPE_PLANNER_RESPONSE".to_string(),
                status: CortexStepStatus::Done,
                planner_response: Some(RawPlannerResponse {
                    thinking: "let me check".to_string(),
                    response: "hi there".to_string(),
                    ..Default::default()
                }),
                ..Default::default()
            },
        );

        let msgs = project_steps_to_messages(
            "conv1",
            &steps,
            &BTreeMap::new(),
            &HashSet::new(),
            &BTreeMap::new(),
            false,
            false,
        );
        assert_eq!(msgs.len(), 2);
        assert_eq!(msgs[0].role, "user");
        assert_eq!(msgs[0].content, "hello");
        assert_eq!(msgs[1].role, "assistant");
        assert_eq!(msgs[1].blocks.len(), 2);
        match &msgs[1].blocks[1] {
            ProjectedBlock::Text { is_final, is_intermediate, .. } => {
                assert!(*is_final);
                assert!(!*is_intermediate);
            }
            other => panic!("unexpected block: {other:?}"),
        }
    }
}
