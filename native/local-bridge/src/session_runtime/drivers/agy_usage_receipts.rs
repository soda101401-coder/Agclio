//! AGY native PLANNER_RESPONSE generation telemetry. Per-generation identity
//! is retained in the existing row's turnUsage; never estimate from a mutable
//! selected model or from the provider's session-level cumulative counters.
use crate::session_runtime::{
    turn_telemetry::{build_turn_usage_json, TurnUsageInput},
    types::{ProviderId, SessionSnapshot, UsageSummary},
};
use crate::services::pricing_catalog::PricingService;
use serde_json::{json, Value};

const LEAVES: &str = "agyNativeGenerations";

fn integer(v: &Value) -> Option<u64> {
    v.as_u64().or_else(|| v.as_str()?.parse().ok())
}
fn optional_counter(raw: &Value, name: &str) -> Option<u64> {
    match raw.get(name) { None => Some(0), Some(v) => integer(v) }
}
fn identity<'a>(v: &'a Value, name: &str) -> Option<&'a str> {
    v[name].as_str().map(str::trim).filter(|s| !s.is_empty())
}

pub(super) fn complete_generation_coverage(step:&Value)->bool {
    // The final modelUsage is one confirmed generation. A native retry list
    // may carry additional billable attempts; do not call the final receipt
    // a complete historical total when those attempts are not yet projected.
    step["metadata"]["retryInfos"].as_array().is_none_or(Vec::is_empty)
}

pub(super) fn receipt(step: &Value, step_idx: usize, cascade_id:&str, trajectory_id:&str,
    pricing: Option<&PricingService>) -> Option<Value> {
    let raw = &step["metadata"]["modelUsage"];
    if !raw.is_object() || (step["type"] != "CORTEX_STEP_TYPE_PLANNER_RESPONSE" && step.get("plannerResponse").is_none()) || super::super::tool_projection::map_step_status(&step["status"]) != "SUCCESS" {
        return None;
    }
    let source=&step["metadata"]["sourceTrajectoryStepInfo"];
    if identity(source,"cascadeId").is_some_and(|id|id!=cascade_id)
        || (!trajectory_id.is_empty()&&identity(source,"trajectoryId").is_some_and(|id|id!=trajectory_id)) { return None; }
    if let Some(idx)=integer(&source["stepIndex"]) {
        if idx != step_idx as u64 { return None; }
    }
    let input = integer(&raw["inputTokens"])?;
    let gross = integer(&raw["outputTokens"])?;
    // The native protobuf's omitted scalar defaults are zero. The actual
    // final modelUsage partition must independently close; reject incomplete
    // or contradictory subdivisions rather than guessing.
    let thinking = optional_counter(raw, "thinkingOutputTokens")?;
    let visible = optional_counter(raw, "responseOutputTokens")?;
    if thinking.checked_add(visible)? != gross { return None; }
    let read = optional_counter(raw, "cacheReadTokens")?;
    let write = optional_counter(raw, "cacheWriteTokens")?;
    let total = input.checked_add(gross)?.checked_add(read)?.checked_add(write)?;
    let model = identity(raw, "model").filter(|model| *model != "MODEL_UNSPECIFIED").map(str::to_owned);
    let created_ms = super::parse_timestamp_ms(&step["metadata"]["createdAt"]);
    let completed_ms = super::parse_timestamp_ms(&step["metadata"]["completedAt"]);
    let duration_ms = created_ms
        .zip(completed_ms)
        .and_then(|(start, end)| (end > start).then_some((end - start) as u64));
    let updated_at_ms = completed_ms.or(created_ms).unwrap_or(0);
    // A native completed step is a stable generation within its scoped
    // cascade. responseId further deduplicates repeated representations.
    let mut row = build_turn_usage_json(pricing, ProviderId::Agy, &TurnUsageInput {
        input_tokens: input, output_tokens: visible, reasoning_tokens: thinking,
        cache_creation_tokens: write, cached_tokens: read, total_tokens: total,
        model, duration_ms, request_count: 1, updated_at_ms, ..Default::default()
    });
    row["stepIndex"] = json!(step_idx);
    if let Some(version)=integer(&step["metadata"]["stepGenerationVersion"]){row["generationVersion"]=json!(version);}
    if let Some(id)=identity(source,"trajectoryId").or_else(||(!trajectory_id.is_empty()).then_some(trajectory_id)){row["trajectoryId"]=json!(id);}
    if let Some(id) = identity(raw, "responseId") { row["responseId"] = json!(id); }
    if let Some(id) = identity(raw, "messageId") { row["messageId"] = json!(id); }
    Some(row)
}

pub(super) fn leaves(meta: &Value) -> &[Value] {
    meta["turnUsage"][LEAVES].as_array().map(Vec::as_slice).unwrap_or(&[])
}
fn same_generation(a: &Value, b: &Value) -> bool {
    (a["stepIndex"].as_u64().zip(b["stepIndex"].as_u64()).is_some_and(|(a,b)| a == b)
        && identity(a,"trajectoryId").zip(identity(b,"trajectoryId")).is_none_or(|(a,b)|a==b))
        || identity(a,"responseId").zip(identity(b,"responseId")).is_some_and(|(a,b)| a == b)
}

pub(super) fn duplicate_reference(receipt:&Value)->Value {
    json!({"stepIndex":receipt["stepIndex"],"responseId":receipt["responseId"],"trajectoryId":receipt["trajectoryId"]})
}

pub(super) fn belongs_to_other_row(snapshot: &SessionSnapshot, row_id: &str, receipt: &Value) -> bool {
    snapshot.messages.iter().any(|row| row.id != row_id
        && leaves(&row.meta).iter().any(|old| same_generation(old, receipt)))
}

/// Keep the visible row unchanged: a merged history bubble may contain
/// several actual model calls. The parent turnUsage is a presentation total;
/// the common Rust aggregator consumes the leaves, not it a second time.
pub(super) fn with_receipt(meta: &mut Value, previous: &[Value], incoming: Value) -> bool {
    let mut rows = previous.to_vec();
    let old=rows.clone();
    if let Some(pos) = rows.iter().position(|r| same_generation(r, &incoming)) {
        if rows[pos]["stepIndex"] != incoming["stepIndex"] ||
            rows[pos]["generationVersion"].as_u64().is_some_and(|old|incoming["generationVersion"].as_u64().is_none_or(|new|old>new)) ||
            identity(&rows[pos],"responseId").zip(identity(&incoming,"responseId")).is_some_and(|(a,b)|a!=b) {
            return false;
        }
        rows[pos] = incoming;
    } else { rows.push(incoming); }
    let mut usage = json!({});
    for field in ["inputTokens","outputTokens","reasoningTokens","cachedTokens","cacheCreationTokens","totalTokens","requestCount"] {
        let sum = rows.iter().filter_map(|r| r[field].as_u64()).fold(0u64,u64::saturating_add);
        usage[field] = json!(sum);
    }
    // Never label mixed-model rows with one arbitrary model.
    if let Some(model) = rows.first().and_then(|r| identity(r,"model")).filter(|m|
        rows.iter().all(|r| identity(r,"model")==Some(*m))) {
        usage["model"] = json!(model);
    }
    for field in ["equivalentCostUsd","equivalentCostCny","costUsd"] {
        if let Some(sum) = rows.iter().try_fold(0.0f64, |total,r| {
            let value = r[field].as_f64().filter(|n| n.is_finite() && *n >= 0.0)?;
            let next=total+value;
            next.is_finite().then_some(next)
        }) {
            usage[field] = json!(sum);
        }
    }
    if usage["costUsd"].is_number() && rows.iter().all(|r|r["costEstimated"]==true && r["costCurrency"]=="USD") {
        usage["costCurrency"]=json!("USD"); usage["costEstimated"]=json!(true);
    } else if let Some(obj)=usage.as_object_mut(){ obj.remove("costUsd"); }
    let duration_sum = rows.iter().filter_map(|r| r["durationMs"].as_u64()).fold(0u64, u64::saturating_add);
    if duration_sum > 0 {
        usage["durationMs"] = json!(duration_sum);
        if meta["responseDurationMs"].as_u64().unwrap_or(0) == 0 {
            meta["responseDurationMs"] = json!(duration_sum);
        }
    }
    let updated_max = rows.iter().filter_map(|r| r["updatedAtMs"].as_i64()).max().unwrap_or(0);
    if updated_max > 0 {
        usage["updatedAtMs"] = json!(updated_max);
    }
    if !rows.is_empty() {
        usage["stepCount"] = json!(rows.len());
    }
    let changed = rows != old;
    usage[LEAVES] = json!(rows);
    crate::session_runtime::turn_telemetry::merge_turn_usage_into_meta(meta,usage);
    changed
}

/// A historical legacy session aggregate with no per-generation identity is
/// independent evidence, not a balance to which new partial rows may be added.
/// Only new native-only state or an exact already-accounted generation ledger
/// can safely replace the projected total while streaming.
pub(super) fn can_refresh_live(snapshot: &SessionSnapshot, current_step:usize) -> bool {
    if snapshot.history_window.is_some() || snapshot.native_ext["historyProjectionUnconfirmed"]==true {
        return false;
    }
    let mut known=0u64;
    for row in &snapshot.messages {
        let total=row.meta["turnUsage"]["totalTokens"].as_u64().unwrap_or(0);
        let confirmed_mirror=row.meta["agyNativeDuplicate"].is_object() &&
            snapshot.messages.iter().any(|other|other.id!=row.id && leaves(&other.meta).iter().any(|receipt|
                same_generation(receipt,&row.meta["agyNativeDuplicate"])));
        if leaves(&row.meta).is_empty() && !confirmed_mirror && (total>0 || (row.role=="assistant" && !row.streaming
            && !row.text.is_empty() && row.meta["stepIndex"].as_u64().is_some_and(|i|i != current_step as u64))) {
            return false;
        }
        known=known.saturating_add(total);
    }
    snapshot.usage.total_tokens==known
}

/// A complete native snapshot supplies its own cumulative conversational
/// counters, independent of any older synthetic summary. Pricing aggregation
/// remains in the common store and uses the actual generation records.
pub(super) fn native_summary(snapshot: &SessionSnapshot) -> UsageSummary {
    let mut usage=UsageSummary::default();
    let mut seen_steps=std::collections::HashSet::new();
    let mut seen_responses=std::collections::HashSet::new();
    for row in &snapshot.messages {
        for r in leaves(&row.meta) {
            let Some(step)=r["stepIndex"].as_u64() else {continue;};
            let response=identity(r,"responseId");
            if seen_steps.contains(&step) || response.is_some_and(|id|seen_responses.contains(id)){continue;}
            seen_steps.insert(step); if let Some(id)=response{seen_responses.insert(id);}
            usage.input_tokens=usage.input_tokens.saturating_add(r["inputTokens"].as_u64().unwrap_or(0));
            usage.output_tokens=usage.output_tokens.saturating_add(r["outputTokens"].as_u64().unwrap_or(0));
            usage.reasoning_tokens=usage.reasoning_tokens.saturating_add(r["reasoningTokens"].as_u64().unwrap_or(0));
            usage.cached_input_tokens=usage.cached_input_tokens.saturating_add(r["cachedTokens"].as_u64().unwrap_or(0));
            usage.cache_write_input_tokens=usage.cache_write_input_tokens.saturating_add(r["cacheCreationTokens"].as_u64().unwrap_or(0));
            usage.total_tokens=usage.total_tokens.saturating_add(r["totalTokens"].as_u64().unwrap_or(0));
            usage.total_requests=usage.total_requests.saturating_add(1);
        }
    }
    usage
}

/// When a previous aggregate is itself completely covered by the existing
/// native generation identities, the new native history may update the same
/// ledger even if an older snapshot lacked a stepCount field.
pub(super) fn covers_existing_ledger(old:&SessionSnapshot,new:&SessionSnapshot)->bool {
    if old.history_window.is_some() || old.usage.total_tokens==0
        || old.messages.iter().any(|r|r.meta["turnUsage"]["totalTokens"].as_u64().unwrap_or(0)>0 && leaves(&r.meta).is_empty())
        || native_summary(old).total_tokens!=old.usage.total_tokens {return false;}
    let by_step:std::collections::HashMap<_,_>=new.messages.iter().flat_map(|r|leaves(&r.meta))
        .filter_map(|r|Some((r["stepIndex"].as_u64()?,identity(r,"responseId")))).collect();
    let responses:std::collections::HashSet<_>=by_step.values().filter_map(|id|*id).collect();
    old.messages.iter().flat_map(|r|leaves(&r.meta)).all(|before| {
        let step=before["stepIndex"].as_u64();let response=identity(before,"responseId");
        response.is_some_and(|id|responses.contains(id)) || step.and_then(|idx|by_step.get(&idx))
            .is_some_and(|after|response.zip(*after).is_none_or(|(a,b)|a==b))
    })
}
