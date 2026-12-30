use super::*;

pub(super) fn assistant_message_id(props: &Value) -> String {
    props["assistantMessageID"]
        .as_str()
        .or_else(|| props["messageID"].as_str())
        .or_else(|| props["id"].as_str())
        .filter(|s| !s.is_empty())
        .unwrap_or("opencode-live")
        .to_owned()
}

pub(super) fn project_inbox_event(store: &SessionStore, key: &SessionKey, ev_type: &str, props: &Value) {
    let Some(inbox_id) = props["inboxID"]
        .as_str()
        .or_else(|| props["id"].as_str())
        .filter(|s| !s.is_empty())
    else {
        return;
    };
    let patch = match ev_type {
        "session.inbox.enqueued" => {
            let item = &props["item"];
            json!({
                "inbox": {
                    inbox_id: {
                        "id": inbox_id,
                        "type": item["type"].as_str().unwrap_or("user"),
                        "delivery": item["delivery"].as_str().unwrap_or("queue"),
                        "text": item["payload"]["text"].as_str().unwrap_or(""),
                    }
                }
            })
        }
        "session.inbox.delivery.changed" => json!({
            "inbox": {
                inbox_id: {
                    "delivery": props["delivery"].as_str().unwrap_or("queue")
                }
            }
        }),
        "session.inbox.delivered" | "session.inbox.cancelled" => json!({
            "inbox": { inbox_id: Value::Null }
        }),
        _ => return,
    };
    store.apply_delta(key, SessionDelta::NativeExtPatched { patch });
}

pub(super) fn project_v2_tool_event(store: &SessionStore, key: &SessionKey, ev_type: &str, props: &Value) {
    let msg_id = assistant_message_id(props);
    let Some(tool_id) = props["id"].as_str().filter(|s| !s.is_empty()) else {
        return;
    };
    if ev_type == "session.tool.progress" {
        let delta = props["metadata"]["output"]
            .as_str()
            .or_else(|| props["metadata"]["stdout"].as_str())
            .unwrap_or("");
        if !delta.is_empty() {
            store.apply_delta(
                key,
                SessionDelta::ToolOutputAppend {
                    message_id: msg_id,
                    tool_id: tool_id.to_owned(),
                    delta: delta.to_owned(),
                },
            );
        }
        return;
    }
    let name = props["name"].as_str().unwrap_or("tool").to_owned();
    let status = match ev_type {
        "session.tool.success" => "SUCCESS",
        "session.tool.failed" => "FAILED",
        _ => "RUNNING",
    }
    .to_owned();
    let input = if props["input"].is_object() {
        props["input"].clone()
    } else if let Some(text) = props["text"].as_str() {
        serde_json::from_str::<Value>(text).unwrap_or(Value::Null)
    } else {
        Value::Null
    };
    let command = input["command"]
        .as_str()
        .or_else(|| input["filePath"].as_str())
        .or_else(|| input["path"].as_str())
        .or_else(|| props["title"].as_str())
        .map(str::to_owned);
    let output = extract_content_text(&props["content"])
        .or_else(|| props["error"]["message"].as_str().map(str::to_owned))
        .unwrap_or_default();
    let exit_code = props["metadata"]["exit"].as_i64().map(|v| v as i32);
    if name == "todowrite" && input.get("todos").is_some() {
        project_opencode_todos(store, key, input.get("todos"));
    }
    let tool = ToolRecord {
        id: tool_id.to_owned(),
        kind: classify_tool_kind(&name).to_owned(),
        name,
        status,
        command,
        output,
        exit_code,
        meta: input,
    };
    crate::session_runtime::drivers::subagent_projection::project_tool_subagent(store, key, &tool, None);
    store.apply_delta(
        key,
        SessionDelta::ToolRecordUpsert {
            message_id: msg_id,
            turn_id: None,
            tool,
        },
    );
}

pub(super) fn project_part_updated(store: &SessionStore, key: &SessionKey, props: &Value) {
    let part = &props["part"];
    let msg_id = part["messageID"]
        .as_str()
        .or_else(|| part["id"].as_str())
        .unwrap_or("opencode-live")
        .to_owned();
    match part["type"].as_str() {
        Some("text") => {
            if let Some(delta) = props["delta"].as_str().filter(|s| !s.is_empty()) {
                store.apply_delta(
                    key,
                    SessionDelta::MessageAppend {
                        message_id: msg_id,
                        role: "assistant".to_owned(),
                        turn_id: None,
                        delta: delta.to_owned(),
                    },
                );
            } else if let Some(text) = part["text"].as_str() {
                store.apply_delta(
                    key,
                    SessionDelta::MessageUpsert {
                        message: SessionMessage {
                            id: msg_id,
                            role: "assistant".to_owned(),
                            text: text.to_owned(),
                            thought: None,
                            tool_calls: Vec::new(),
                            turn_id: None,
                            streaming: true,
                            meta: Value::Null,
                            updated_at_ms: now_ms(),
                            blocks: Vec::new(),
                            content_rev: 0,
                        },
                    },
                );
            }
        }
        Some("reasoning") => {
            let chunk = props["delta"]
                .as_str()
                .or_else(|| part["text"].as_str())
                .filter(|s| !s.is_empty());
            if let Some(delta) = chunk {
                store.apply_delta(
                    key,
                    SessionDelta::ThoughtAppend {
                        message_id: msg_id,
                        turn_id: None,
                        delta: delta.to_owned(),
                    },
                );
            }
        }
        Some("tool") => {
            if let Some(tool) = parse_opencode_tool_part(part) {
                if tool.name == "todowrite" && tool.meta.get("todos").is_some() {
                    project_opencode_todos(store, key, tool.meta.get("todos"));
                }
                crate::session_runtime::drivers::subagent_projection::project_tool_subagent(store, key, &tool, None);
                store.apply_delta(
                    key,
                    SessionDelta::ToolRecordUpsert {
                        message_id: msg_id,
                        turn_id: None,
                        tool,
                    },
                );
            }
        }
        Some("patch") => {
            if let Some(tool) = parse_opencode_patch_part(part) {
                store.apply_delta(
                    key,
                    SessionDelta::ToolRecordUpsert {
                        message_id: msg_id,
                        turn_id: None,
                        tool,
                    },
                );
            }
        }
        Some("step-finish") => {
            emit_usage_and_context(store, key, &part["tokens"], part);
        }
        Some("compaction") => {
            store.apply_delta(
                key,
                SessionDelta::MessageUpsert {
                    message: SessionMessage {
                        id: part["id"]
                            .as_str()
                            .unwrap_or("opencode-compact")
                            .to_owned(),
                        role: "summary".to_owned(),
                        text: part["text"]
                            .as_str()
                            .unwrap_or("Context compacted")
                            .to_owned(),
                        thought: None,
                        tool_calls: Vec::new(),
                        turn_id: None,
                        streaming: false,
                        meta: json!({ "itemType": "compaction", "labelKey": "session.context_compacted" }),
                        updated_at_ms: now_ms(),
                        blocks: Vec::new(),
                        content_rev: 0,
                    },
                },
            );
        }
        _ => {}
    }
}

pub(super) fn extract_token_tuple(tokens: &Value) -> Option<(u64, u64, u64, u64)> {
    if !tokens.is_object() {
        return None;
    }
    let input = tokens["input"].as_u64().unwrap_or(0);
    let output = tokens["output"].as_u64().unwrap_or(0);
    let reasoning = tokens["reasoning"].as_u64().unwrap_or(0);
    let cache_read = tokens["cache"]["read"]
        .as_u64()
        .or_else(|| tokens["cacheRead"].as_u64())
        .unwrap_or(0);
    let cache_write = tokens["cache"]["write"]
        .as_u64()
        .or_else(|| tokens["cacheWrite"].as_u64())
        .unwrap_or(0);
    if input == 0 && output == 0 && reasoning == 0 && cache_read == 0 && cache_write == 0 {
        return None;
    }
    let ctx_used = input
        .saturating_add(cache_read)
        .saturating_add(cache_write);
    Some((input, output.saturating_add(reasoning), cache_read, ctx_used))
}

pub(super) fn emit_usage_and_context(store: &SessionStore, key: &SessionKey, tokens: &Value, container: &Value) {
    let existing = store.snapshot(key);
    let existing_max = existing.as_ref().map_or(0, |s| s.context_state.max_tokens);
    let max_tokens = container["contextWindow"]
        .as_u64()
        .or_else(|| container["maxTokens"].as_u64())
        .or_else(|| container["limit"]["context"].as_u64())
        .or_else(|| container["window"]["max"].as_u64())
        .unwrap_or(existing_max);

    if let Some((input, _combined_out, cached, ctx_used)) = extract_token_tuple(tokens) {
        let visible_out = tokens["output"].as_u64().unwrap_or(0);
        let reasoning = tokens["reasoning"].as_u64().unwrap_or(0);
        let cache_write = tokens["cache"]["write"]
            .as_u64()
            .or_else(|| tokens["cacheWrite"].as_u64())
            .unwrap_or(0);
        let step_cost = container["cost"]
            .as_f64()
            .filter(|v| v.is_finite() && *v > 0.0);
        let model = container["modelID"]
            .as_str()
            .or_else(|| container["model"]["id"].as_str())
            .map(str::to_owned)
            .or_else(|| existing.as_ref().and_then(crate::session_runtime::turn_telemetry::active_model_from_snapshot));
        let step_total = input
            .saturating_add(visible_out)
            .saturating_add(reasoning)
            .saturating_add(cached)
            .saturating_add(cache_write);

        let target_msg_id = container["messageID"]
            .as_str()
            .or_else(|| container["assistantMessageID"].as_str())
            .or_else(|| container["id"].as_str());
        if let Some(mut msg) = existing.as_ref().and_then(|s| {
            target_msg_id
                .and_then(|mid| s.messages.iter().rev().find(|m| m.id == mid).cloned())
                .or_else(|| s.messages.iter().rev().find(|m| m.role == "assistant").cloned())
        }) {
            let prev_tu = &msg.meta["turnUsage"];
            let turn_in = prev_tu["inputTokens"].as_u64().unwrap_or(0).saturating_add(input);
            let turn_out = prev_tu["outputTokens"].as_u64().unwrap_or(0).saturating_add(visible_out);
            let turn_reas = prev_tu["reasoningTokens"].as_u64().unwrap_or(0).saturating_add(reasoning);
            let turn_cached = prev_tu["cachedTokens"].as_u64().unwrap_or(0).saturating_add(cached);
            let turn_cw = prev_tu["cacheCreationTokens"].as_u64().unwrap_or(0).saturating_add(cache_write);
            let turn_req = prev_tu["requestCount"].as_u64().unwrap_or(0).saturating_add(1) as u32;
            let prev_cost = prev_tu["costUsd"]
                .as_f64()
                .filter(|_| prev_tu["costEstimated"].as_bool() != Some(true));
            let combined_native_cost = match (prev_cost, step_cost) {
                (Some(a), Some(b)) => Some(a + b),
                (Some(a), None) => Some(a),
                (None, Some(b)) => Some(b),
                (None, None) => None,
            };
            let turn_input = crate::session_runtime::turn_telemetry::TurnUsageInput {
                input_tokens: turn_in,
                output_tokens: turn_out,
                reasoning_tokens: turn_reas,
                cached_tokens: turn_cached,
                cache_creation_tokens: turn_cw,
                total_tokens: turn_in
                    .saturating_add(turn_out)
                    .saturating_add(turn_reas)
                    .saturating_add(turn_cached)
                    .saturating_add(turn_cw),
                model: model.clone(),
                request_count: turn_req,
                native_cost_usd: combined_native_cost,
                cost_currency: combined_native_cost.map(|_| "USD".to_owned()),
                updated_at_ms: now_ms(),
                ..Default::default()
            };
            let tu = crate::session_runtime::turn_telemetry::build_turn_usage_json(
                store.pricing_service(),
                crate::session_runtime::types::ProviderId::Opencode,
                &turn_input,
            );
            crate::session_runtime::turn_telemetry::merge_turn_usage_into_meta(&mut msg.meta, tu);
            store.apply_delta(key, SessionDelta::MessageUpsert { message: msg });
        }

        let prev = existing.as_ref().map(|s| &s.usage);
        let input_tokens = prev.map_or(0, |u| u.input_tokens).saturating_add(input);
        let output_tokens = prev.map_or(0, |u| u.output_tokens).saturating_add(visible_out);
        let reasoning_tokens = prev.map_or(0, |u| u.reasoning_tokens).saturating_add(reasoning);
        let cached_input_tokens = prev
            .map_or(0, |u| u.cached_input_tokens)
            .saturating_add(cached);
        let cache_write_input_tokens = prev
            .map_or(0, |u| u.cache_write_input_tokens)
            .saturating_add(cache_write);
        let prev_total = prev.map_or(0, |u| u.total_tokens);
        let total_tokens = prev_total.saturating_add(step_total);
        let next_cost = match (prev.and_then(|u| u.cost_usd.filter(|_| !u.cost_estimated)), step_cost) {
            (Some(a), Some(b)) => Some(a + b),
            (Some(a), None) => Some(a),
            (None, Some(b)) => Some(b),
            (None, None) => None,
        };
        store.apply_delta(
            key,
            SessionDelta::UsageUpdated {
                usage: UsageSummary {
                    input_tokens,
                    output_tokens,
                    cached_input_tokens,
                    total_tokens,
                    cache_write_input_tokens,
                    reasoning_tokens,
                    total_duration_ms: prev.map_or(0, |u| u.total_duration_ms),
                    total_requests: prev.map_or(0, |u| u.total_requests).saturating_add(1),
                    cost_usd: next_cost,
                    cost_currency: next_cost.map(|_| "USD".to_owned()),
                    cost_estimated: false,
                    quota_delta_label: prev.and_then(|u| u.quota_delta_label.clone()),
                },
            },
        );
        if ctx_used > 0 {
            let percent = (max_tokens > 0).then(|| ((ctx_used as f64 / max_tokens as f64) * 100.0) as f32);
            store.apply_delta(
                key,
                SessionDelta::ContextUpdated {
                    context_state: ContextWindowState {
                        used_tokens: ctx_used,
                        max_tokens,
                        percent,
                        model_id: model,
                        max_tokens_estimated: false,
                    },
                },
            );
        }
        return;
    }

    let direct_used = container["afterTokens"]
        .as_u64()
        .or_else(|| container["window"]["measured"].as_u64())
        .or_else(|| container["estimatedTotal"].as_u64())
        .or_else(|| container["usedTokens"].as_u64());
    if let Some(used_tokens) = direct_used {
        let percent = (max_tokens > 0).then(|| ((used_tokens as f64 / max_tokens as f64) * 100.0) as f32);
        store.apply_delta(
            key,
            SessionDelta::ContextUpdated {
                context_state: ContextWindowState {
                    used_tokens,
                    max_tokens,
                    percent,
                    ..Default::default()
                },
            },
        );
    }
}

pub(super) fn classify_tool_kind(name: &str) -> &'static str {
    match name {
        "bash" | "shell" => "bash",
        "edit" | "write" | "patch" | "multiedit" => "edit_file",
        "read" | "view" => "view_file",
        "websearch" | "webfetch" => "search_web",
        "task" | "agent" | "subagent" => "subagent",
        _ => "mcp",
    }
}

pub(super) fn extract_content_text(content: &Value) -> Option<String> {
    let arr = content.as_array()?;
    let joined = arr
        .iter()
        .filter_map(|item| item["text"].as_str())
        .collect::<Vec<_>>()
        .join("\n");
    (!joined.is_empty()).then_some(joined)
}

pub(super) fn parse_v2_tool_content(entry: &Value) -> Option<ToolRecord> {
    let id = entry["id"].as_str().filter(|s| !s.is_empty())?.to_owned();
    let name = entry["name"].as_str().unwrap_or("tool").to_owned();
    let state = &entry["state"];
    let status = match state["status"].as_str() {
        Some("completed") => "SUCCESS",
        Some("error" | "failed") => "FAILED",
        _ => "RUNNING",
    }
    .to_owned();
    let command = state["input"]["command"]
        .as_str()
        .or_else(|| state["input"]["filePath"].as_str())
        .or_else(|| state["input"]["path"].as_str())
        .or_else(|| state["title"].as_str())
        .map(str::to_owned);
    let output = extract_content_text(&state["content"])
        .or_else(|| state["error"]["message"].as_str().map(str::to_owned))
        .unwrap_or_default();
    Some(ToolRecord {
        id,
        kind: classify_tool_kind(&name).to_owned(),
        name,
        status,
        command,
        output,
        exit_code: state["metadata"]["exit"].as_i64().map(|v| v as i32),
        meta: state["input"].clone(),
    })
}

pub(super) fn parse_opencode_tool_part(part: &Value) -> Option<ToolRecord> {
    let id = part["callID"]
        .as_str()
        .or_else(|| part["id"].as_str())
        .filter(|s| !s.is_empty())?
        .to_owned();
    let name = part["tool"].as_str().unwrap_or("tool").to_owned();
    let state = &part["state"];
    let status = match state["status"].as_str() {
        Some("completed") => "SUCCESS",
        Some("error") => "FAILED",
        _ => "RUNNING",
    }
    .to_owned();
    let command = state["input"]["command"]
        .as_str()
        .or_else(|| state["input"]["filePath"].as_str())
        .or_else(|| state["title"].as_str())
        .map(str::to_owned);
    let output = state["output"]
        .as_str()
        .or_else(|| state["error"].as_str())
        .unwrap_or("")
        .to_owned();
    Some(ToolRecord {
        id,
        kind: classify_tool_kind(&name).to_owned(),
        name,
        status,
        command,
        output,
        exit_code: None,
        meta: state["input"].clone(),
    })
}

pub(super) fn parse_opencode_patch_part(part: &Value) -> Option<ToolRecord> {
    let id = part["id"].as_str().filter(|s| !s.is_empty())?.to_owned();
    let files: Vec<String> = part["files"]
        .as_array()
        .map(|arr| {
            arr.iter()
                .filter_map(|v| v.as_str().map(str::to_owned))
                .collect()
        })
        .unwrap_or_default();
    Some(ToolRecord {
        id,
        kind: "edit_file".to_owned(),
        name: "patch".to_owned(),
        status: "SUCCESS".to_owned(),
        command: files.first().cloned(),
        output: files.join("\n"),
        exit_code: None,
        meta: json!({ "files": files }),
    })
}


pub(super) fn parse_opencode_plan_entries(raw: Option<&Value>) -> Option<Vec<PlanEntry>> {
    let items = raw.and_then(Value::as_array)?;
    let entries = items
        .iter()
        .filter_map(|item| {
            let obj = item.as_object()?;
            let content = obj.get("content").and_then(Value::as_str)?.trim();
            if content.is_empty() {
                return None;
            }
            let status = match obj.get("status").and_then(Value::as_str).map(str::trim) {
                Some("completed" | "done") => "completed",
                Some("in_progress" | "in-progress" | "inProgress") => "in_progress",
                Some("cancelled" | "canceled") => "cancelled",
                _ => "pending",
            }
            .to_owned();
            let priority = obj
                .get("priority")
                .and_then(Value::as_str)
                .map(str::trim)
                .filter(|s| !s.is_empty())
                .map(str::to_owned);
            Some(PlanEntry {
                content: content.to_owned(),
                status,
                priority,
            })
        })
        .collect();
    Some(entries)
}

pub(super) fn project_opencode_todos(store: &SessionStore, key: &SessionKey, raw: Option<&Value>) {
    let Some(entries) = parse_opencode_plan_entries(raw) else {
        return;
    };
    if entries.is_empty() {
        store.apply_delta(
            key,
            SessionDelta::PlanRemoved {
                plan_id: "opencode-todos".to_owned(),
            },
        );
    } else {
        store.apply_delta(
            key,
            SessionDelta::PlanUpdated {
                plan: SessionPlan {
                    plan_id: "opencode-todos".to_owned(),
                    kind: "items".to_owned(),
                    explanation: None,
                    entries,
                    markdown: None,
                    path: None,
                },
            },
        );
    }
}

pub(super) fn extract_latest_todowrite_from_tools(tools: &[ToolRecord]) -> Option<Vec<PlanEntry>> {
    tools
        .iter()
        .rev()
        .find(|t| t.name == "todowrite" && t.meta.get("todos").is_some())
        .and_then(|t| parse_opencode_plan_entries(t.meta.get("todos")))
}
