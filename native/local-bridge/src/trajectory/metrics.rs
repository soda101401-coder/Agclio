use crate::trajectory::ingestion::{is_checkpoint_step, is_planner_step};
use crate::trajectory::types::{
    AgentRunPhase, AgentRunSnapshot, CascadeRunStatus, CompactionRecord, ContextWindowState,
    CortexStepStatus, ExecutorTerminationReason, MetricValue, ProjectedMessage,
    RawCompactionInfo, RawContextWindowUsage, RawStep, SessionUsageSnapshot, TurnUsageStats,
};
use std::collections::{BTreeMap, HashSet};

const MAX_COMPACTION_RECORDS: usize = 256;

pub fn compute_turn_usage_stats<'a>(
    turn_id: &str,
    steps: impl Iterator<Item = &'a RawStep>,
) -> Option<TurnUsageStats> {
    let mut input_tokens = 0i64;
    let mut output_tokens = 0i64;
    let mut reasoning_tokens = 0i64;
    let mut cache_read_tokens = 0i64;
    let mut cache_write_tokens = 0i64;
    let mut request_count = 0u32;
    let mut earliest_start: Option<i64> = None;
    let mut latest_end: Option<i64> = None;

    for step in steps {
        if let Some(meta) = &step.metadata {
            if let Some(start) = meta.created_at_ms.or(meta.started_at_ms).filter(|v| *v > 0) {
                earliest_start = Some(earliest_start.map_or(start, |cur| cur.min(start)));
            }
            if let Some(end) = meta.completed_at_ms.or(meta.finished_generating_at_ms).filter(|v| *v > 0) {
                latest_end = Some(latest_end.map_or(end, |cur| cur.max(end)));
            }

            if is_planner_step(step) && step.status == CortexStepStatus::Done {
                if let Some(usage) = &meta.model_usage {
                    request_count += 1;
                    input_tokens += usage.input_tokens.max(0);
                    cache_read_tokens += usage.cache_read_tokens.max(0);
                    cache_write_tokens += usage.cache_write_tokens.max(0);

                    let (vis_out, think_out) = if usage.response_output_tokens > 0 {
                        (usage.response_output_tokens, usage.thinking_output_tokens.max(0))
                    } else if usage.thinking_output_tokens > 0 && usage.output_tokens >= usage.thinking_output_tokens {
                        (
                            usage.output_tokens - usage.thinking_output_tokens,
                            usage.thinking_output_tokens,
                        )
                    } else {
                        (usage.output_tokens.max(0), usage.thinking_output_tokens.max(0))
                    };
                    output_tokens += vis_out;
                    reasoning_tokens += think_out;
                }
            }
        }
    }

    let duration_ms = match (earliest_start, latest_end) {
        (Some(s), Some(e)) if e >= s => e - s,
        _ => 0,
    };

    if input_tokens == 0
        && output_tokens == 0
        && reasoning_tokens == 0
        && cache_read_tokens == 0
        && cache_write_tokens == 0
        && duration_ms == 0
    {
        return None;
    }

    let total_gen = output_tokens + reasoning_tokens;
    let tokens_per_second = if total_gen > 0 && duration_ms > 0 {
        Some((total_gen as f64) * 1000.0 / (duration_ms as f64))
    } else {
        None
    };

    Some(TurnUsageStats {
        turn_id: turn_id.to_string(),
        input_tokens,
        output_tokens,
        reasoning_tokens,
        cache_read_tokens,
        cache_write_tokens,
        request_count,
        duration_ms,
        tokens_per_second,
        cost_usd: None,
    })
}

pub fn update_context_window_state(
    state: &mut ContextWindowState,
    seen_compacted_steps: &mut HashSet<i32>,
    last_estimated_after_compaction: &mut bool,
    active_steps: &BTreeMap<i32, RawStep>,
    cwu: Option<&RawContextWindowUsage>,
    compaction_info: Option<&RawCompactionInfo>,
    is_running: bool,
    now_ms: i64,
) {
    let previous_step = state.context_token_step_index;

    let mut completed_checkpoints: Vec<i32> = compaction_info
        .map(|ci| ci.compacted_at_step_indices.clone())
        .unwrap_or_default();
    for (&idx, step) in active_steps {
        if is_checkpoint_step(step) && step.status == CortexStepStatus::Done {
            completed_checkpoints.push(idx);
        }
    }
    completed_checkpoints.sort_unstable();
    completed_checkpoints.dedup();

    let last_checkpoint_step = completed_checkpoints.last().copied().unwrap_or(-1);
    let max_seen = seen_compacted_steps.iter().copied().max().unwrap_or(-1);
    let compacted_through = max_seen.max(last_checkpoint_step);

    if let Some(max_tok) = cwu.and_then(|c| c.max_context_tokens).filter(|v| *v > 0) {
        state.max_context_tokens = MetricValue::estimated(max_tok, now_ms);
    }

    let cwu_after = cwu.is_some_and(|c| c.estimated_after_compaction);
    let estimated_after = cwu_after && !*last_estimated_after_compaction;
    *last_estimated_after_compaction = cwu_after;

    let native_step = match cwu {
        Some(c) if estimated_after => c.last_step_index.max(compacted_through).max(last_checkpoint_step),
        Some(c) => c.last_step_index,
        None => -1,
    };

    let guard_step = previous_step.max(compacted_through);
    let native_tokens = cwu
        .filter(|c| c.estimated_tokens_used > 0 && native_step >= guard_step)
        .map(|c| c.estimated_tokens_used);

    let tokens_before_snapshot = state.current_tokens.value;
    let mut recorded_this_frame = false;

    for idx in &completed_checkpoints {
        if seen_compacted_steps.insert(*idx) {
            let after = native_tokens.filter(|_| native_step >= *idx);
            let rec = CompactionRecord {
                step_index: *idx,
                timestamp_ms: now_ms,
                tokens_before: tokens_before_snapshot,
                tokens_after: after,
                summary: None,
            };
            state.last_compaction = Some(rec.clone());
            state.compaction_records.push(rec);
            recorded_this_frame = true;
        }
    }

    if estimated_after && !recorded_this_frame && native_step >= guard_step {
        let rec = CompactionRecord {
            step_index: native_step,
            timestamp_ms: now_ms,
            tokens_before: tokens_before_snapshot,
            tokens_after: native_tokens,
            summary: None,
        };
        state.last_compaction = Some(rec.clone());
        state.compaction_records.push(rec);
    }

    if state.compaction_records.len() > MAX_COMPACTION_RECORDS {
        let drain_count = state.compaction_records.len() - MAX_COMPACTION_RECORDS;
        state.compaction_records.drain(0..drain_count);
    }

    // Occupied tokens precedence (never regress to pre-compaction prompt tokens)
    if let Some(tok) = native_tokens {
        state.context_token_step_index = native_step;
        state.current_tokens = MetricValue::estimated(tok, now_ms);
        if let Some(groups) = cwu.map(|c| &c.token_groups).filter(|g| !g.is_empty()) {
            state.token_groups = groups.clone();
        }
    } else if let Some((&p_idx, p_usage)) = active_steps
        .iter()
        .rev()
        .filter(|(&idx, s)| idx > guard_step && is_planner_step(s))
        .find_map(|(idx, s)| {
            s.metadata
                .as_ref()
                .and_then(|m| m.model_usage.as_ref())
                .map(|u| (idx, u))
        })
    {
        let occupied = p_usage.input_tokens.max(0)
            + p_usage.cache_read_tokens.max(0)
            + p_usage.cache_write_tokens.max(0);
        if occupied > 0 {
            state.context_token_step_index = p_idx;
            state.current_tokens = MetricValue::last_known(occupied, now_ms);
        }
    } else if compacted_through > previous_step {
        state.context_token_step_index = compacted_through;
        state.current_tokens = MetricValue::unknown();
        state.token_groups.clear();
    }

    if estimated_after && native_tokens.is_none() {
        state.token_groups.clear();
    }

    state.is_compacting = is_running
        && active_steps
            .values()
            .any(|s| is_checkpoint_step(s) && s.status.is_active());
}

pub fn update_session_usage_summary(
    conversation_id: &str,
    messages: &[ProjectedMessage],
    session_cost_usd: Option<f64>,
    now_ms: i64,
) -> SessionUsageSnapshot {
    let mut total_input = 0i64;
    let mut total_output = 0i64;
    let mut total_reasoning = 0i64;
    let mut total_cache_read = 0i64;
    let mut total_cache_write = 0i64;
    let mut total_requests = 0u32;
    let mut total_duration = 0i64;
    let mut summed_cost = 0.0f64;
    let mut has_turn_cost = false;

    for msg in messages {
        if let Some(u) = &msg.turn_usage {
            total_input += u.input_tokens;
            total_output += u.output_tokens;
            total_reasoning += u.reasoning_tokens;
            total_cache_read += u.cache_read_tokens;
            total_cache_write += u.cache_write_tokens;
            total_requests += u.request_count;
            total_duration += u.duration_ms;
            if let Some(c) = u.cost_usd.filter(|c| *c > 0.0) {
                summed_cost += c;
                has_turn_cost = true;
            }
        }
    }

    let total_cost_usd = session_cost_usd
        .filter(|c| *c > 0.0)
        .or_else(|| has_turn_cost.then_some(summed_cost));

    let has_data = total_input > 0
        || total_output > 0
        || total_reasoning > 0
        || total_requests > 0
        || total_cost_usd.is_some();

    SessionUsageSnapshot {
        conversation_id: conversation_id.to_string(),
        total_input_tokens: total_input,
        total_output_tokens: total_output,
        total_reasoning_tokens: total_reasoning,
        total_cache_read_tokens: total_cache_read,
        total_cache_write_tokens: total_cache_write,
        total_requests,
        total_duration_ms: total_duration,
        total_cost_usd,
        source: if has_data { "exact" } else { "unknown" }.to_string(),
        updated_at_ms: now_ms,
    }
}

pub fn derive_run_state(
    prev: &AgentRunSnapshot,
    status: CascadeRunStatus,
    termination: ExecutorTerminationReason,
    active_steps: &BTreeMap<i32, RawStep>,
    user_responded_steps: &HashSet<i32>,
    is_compacting: bool,
    had_active_run: bool,
    turn_id: Option<String>,
    now_ms: i64,
) -> AgentRunSnapshot {
    let is_canceling = status == CascadeRunStatus::Canceling;
    let is_running = matches!(status, CascadeRunStatus::Running | CascadeRunStatus::Busy);

    let waiting_step = active_steps.iter().rev().find(|(&idx, s)| {
        !user_responded_steps.contains(&idx)
            && (s.status == CortexStepStatus::Waiting || s.requested_interaction.is_some())
    });
    let is_waiting_interaction = waiting_step.is_some();

    let (phase, label, target_object) = if is_canceling {
        let p = if prev.phase.is_active() {
            prev.phase
        } else {
            AgentRunPhase::WaitingModel
        };
        (p, "正在取消...".to_string(), None)
    } else if is_compacting {
        (AgentRunPhase::Compacting, "正在压缩上下文...".to_string(), None)
    } else if let Some((_, ws)) = waiting_step {
        if ws.ask_question.is_some() {
            (AgentRunPhase::WaitingInput, "等待输入".to_string(), None)
        } else {
            (AgentRunPhase::WaitingApproval, "等待确认".to_string(), None)
        }
    } else if is_running {
        let executing = active_steps
            .values()
            .rev()
            .find(|s| s.status.is_executing());
        if let Some(step) = executing {
            if is_planner_step(step) {
                let has_resp = step
                    .planner_response
                    .as_ref()
                    .is_some_and(|p| !p.response.trim().is_empty());
                if has_resp {
                    (AgentRunPhase::Streaming, "生成回复中".to_string(), None)
                } else {
                    (AgentRunPhase::Thinking, "思考中".to_string(), None)
                }
            } else if step.invoke_subagent.is_some() || step.browser_subagent.is_some() {
                (AgentRunPhase::Delegating, "调度子代理".to_string(), None)
            } else {
                (AgentRunPhase::RunningCommand, "执行工具中".to_string(), None)
            }
        } else {
            (AgentRunPhase::WaitingModel, "思考中".to_string(), None)
        }
    } else if !had_active_run {
        (AgentRunPhase::Idle, String::new(), None)
    } else {
        match termination {
            ExecutorTerminationReason::EarlyContinue | ExecutorTerminationReason::Chained => {
                (AgentRunPhase::WaitingModel, "继续执行中".to_string(), None)
            }
            ExecutorTerminationReason::UserCanceled => {
                (AgentRunPhase::Canceled, "已取消".to_string(), None)
            }
            ExecutorTerminationReason::Error
            | ExecutorTerminationReason::MaxInvocations
            | ExecutorTerminationReason::MaxForcedInvocations
            | ExecutorTerminationReason::MaxTokenBudgetExceeded => {
                (AgentRunPhase::Failed, "执行失败".to_string(), None)
            }
            ExecutorTerminationReason::NoToolCall
            | ExecutorTerminationReason::TerminalStepType
            | ExecutorTerminationReason::TerminalCustomHook
            | ExecutorTerminationReason::InjectedResponse => {
                (AgentRunPhase::Completed, "已完成".to_string(), None)
            }
            ExecutorTerminationReason::Unspecified | ExecutorTerminationReason::Unknown => {
                (AgentRunPhase::Idle, String::new(), None)
            }
        }
    };

    let started_at_ms = if phase.is_active() {
        prev.started_at_ms.or(Some(now_ms))
    } else {
        None
    };

    AgentRunSnapshot {
        phase,
        label,
        target_object,
        turn_id,
        started_at_ms,
        is_waiting_interaction,
        is_compacting,
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::trajectory::types::{RawModelUsage, RawStepMetadata};

    fn planner_step(input_tokens: i64) -> RawStep {
        RawStep {
            step_type: "CORTEX_STEP_TYPE_PLANNER_RESPONSE".to_string(),
            status: CortexStepStatus::Done,
            metadata: Some(RawStepMetadata {
                model_usage: Some(RawModelUsage {
                    input_tokens,
                    output_tokens: 200,
                    ..Default::default()
                }),
                ..Default::default()
            }),
            ..Default::default()
        }
    }

    #[test]
    fn post_compact_occupancy_never_regresses_to_earlier_prompt() {
        let mut ctx = ContextWindowState::default();
        let mut seen = HashSet::new();
        let mut last_est = false;
        let mut steps = BTreeMap::new();
        steps.insert(4, planner_step(88_000));

        // Frame 1: pre-compaction occupancy at step 4
        let cwu1 = RawContextWindowUsage {
            last_step_index: 4,
            estimated_tokens_used: 88_000,
            max_context_tokens: Some(100_000),
            estimated_after_compaction: false,
            token_groups: BTreeMap::new(),
        };
        update_context_window_state(&mut ctx, &mut seen, &mut last_est, &steps, Some(&cwu1), None, true, 1000);
        assert_eq!(ctx.current_tokens.value, Some(88_000));

        // Frame 2: post-compaction occupancy at step 5 + checkpoint 5
        let cwu2 = RawContextWindowUsage {
            last_step_index: 5,
            estimated_tokens_used: 24_000,
            max_context_tokens: Some(100_000),
            estimated_after_compaction: true,
            token_groups: BTreeMap::new(),
        };
        let ci = RawCompactionInfo {
            compacted_at_step_indices: vec![5],
        };
        update_context_window_state(&mut ctx, &mut seen, &mut last_est, &steps, Some(&cwu2), Some(&ci), false, 2000);
        assert_eq!(ctx.current_tokens.value, Some(24_000));
        assert_eq!(ctx.current_tokens.source, "estimated");
        assert_eq!(ctx.last_compaction.as_ref().and_then(|c| c.tokens_after), Some(24_000));

        // Frame 3: delayed stale frame from step 4 must NOT regress occupancy to 88_000
        update_context_window_state(&mut ctx, &mut seen, &mut last_est, &steps, Some(&cwu1), None, false, 3000);
        assert_eq!(ctx.current_tokens.value, Some(24_000));
        assert_eq!(ctx.max_context_tokens.value, Some(100_000));
    }

    #[test]
    fn checkpoint_without_native_occupancy_clears_old_prompt_tokens() {
        let mut ctx = ContextWindowState::default();
        let mut seen = HashSet::new();
        let mut last_est = false;
        let mut steps = BTreeMap::new();
        steps.insert(4, planner_step(88_000));

        let cwu1 = RawContextWindowUsage {
            last_step_index: 4,
            estimated_tokens_used: 88_000,
            max_context_tokens: Some(100_000),
            estimated_after_compaction: false,
            token_groups: BTreeMap::new(),
        };
        update_context_window_state(&mut ctx, &mut seen, &mut last_est, &steps, Some(&cwu1), None, true, 1000);
        assert_eq!(ctx.current_tokens.value, Some(88_000));

        let ci = RawCompactionInfo {
            compacted_at_step_indices: vec![5],
        };
        update_context_window_state(&mut ctx, &mut seen, &mut last_est, &steps, None, Some(&ci), false, 2000);
        assert_eq!(ctx.current_tokens.value, None);
        assert_eq!(ctx.current_tokens.source, "unknown");
    }
}
