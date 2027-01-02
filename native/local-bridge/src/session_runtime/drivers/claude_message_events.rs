use super::*;
use std::collections::{HashMap, HashSet};

pub(super) fn project_stream_event(store: &ClaudeEventStore<'_>, key: &SessionKey, ev: &Value) {
    let inner = &ev["event"];
    let parent_id = extract_parent_tool_use_id(ev);
    let msg_id = ev["uuid"]
        .as_str()
        .filter(|s| !s.is_empty())
        .or_else(|| inner["message"]["id"].as_str().filter(|s| !s.is_empty()))
        .unwrap_or("claude-live")
        .to_owned();
    let block_index = inner["index"].as_u64();

    match inner["type"].as_str() {
        Some("content_block_delta") => match inner["delta"]["type"].as_str() {
            Some("text_delta") => {
                if let Some(delta) = inner["delta"]["text"].as_str() {
                    store.apply_delta(
                        key,
                        SessionDelta::MessageAppend {
                            message_id: msg_id.clone(),
                            role: "assistant".to_owned(),
                            turn_id: None,
                            delta: delta.to_owned(),
                        },
                    );
                    if let Some(pid) = parent_id {
                        attach_parent_to_message(store, key, &msg_id, pid);
                    }
                }
            }
            Some("thinking_delta") => {
                if let Some(delta) = inner["delta"]["thinking"].as_str() {
                    store.apply_delta(
                        key,
                        SessionDelta::ThoughtAppend {
                            message_id: msg_id.clone(),
                            turn_id: None,
                            delta: delta.to_owned(),
                        },
                    );
                    if let Some(pid) = parent_id {
                        attach_parent_to_message(store, key, &msg_id, pid);
                    }
                }
            }
            Some("input_json_delta") => {
                if let Some(partial) = inner["delta"]["partial_json"].as_str() {
                    accumulate_input_json_delta(
                        store,
                        key,
                        &msg_id,
                        block_index,
                        partial,
                        parent_id,
                    );
                }
            }
            _ => {}
        },
        Some("content_block_start") => {
            let block = &inner["content_block"];
            if block["type"].as_str() == Some("tool_use") {
                if let Some(mut tool) = parse_claude_tool_use(block, parent_id) {
                    if let Some(idx) = block_index {
                        ensure_meta_object(&mut tool.meta)
                            .insert("blockIndex".to_owned(), json!(idx));
                    }
                    store.apply_delta(
                        key,
                        SessionDelta::ToolRecordUpsert {
                            message_id: msg_id.clone(),
                            turn_id: None,
                            tool,
                        },
                    );
                    if let Some(pid) = parent_id {
                        attach_parent_to_message(store, key, &msg_id, pid);
                    }
                }
            }
        }
        _ => {}
    }
}

pub(super) fn accumulate_input_json_delta(
    store: &ClaudeEventStore<'_>,
    key: &SessionKey,
    msg_id: &str,
    block_index: Option<u64>,
    partial: &str,
    parent_id: Option<&str>,
) {
    // Resolve against one owner-checked snapshot; only the selected record leaves
    // the read lock. Keep exact message priority and the native block fallback.
    let found = store.inspect_snapshot(key, |snapshot| {
        snapshot.messages.iter().rev().find(|m| m.id == msg_id)
            .and_then(|m| {
                find_tool_for_block(&m.tool_calls, block_index).map(|t| (m.id.clone(), t.clone()))
            })
            .or_else(|| {
                snapshot.messages.iter().rev().find_map(|m| {
                    find_tool_for_block(&m.tool_calls, block_index).map(|t| (m.id.clone(), t.clone()))
                })
            })
    }).flatten();
    let Some((target_msg_id, mut tool)) = found else {
        return;
    };
    let obj = ensure_meta_object(&mut tool.meta);
    let mut raw = obj
        .get("inputRaw")
        .and_then(Value::as_str)
        .unwrap_or("")
        .to_owned();
    raw.push_str(partial);
    obj.insert("inputRaw".to_owned(), json!(raw));
    if let Ok(parsed_val) = serde_json::from_str::<Value>(&raw) {
        if let Some(parsed) = parsed_val.as_object() {
            if tool.command.is_none() {
                tool.command = parsed
                    .get("command")
                    .or_else(|| parsed.get("file_path"))
                    .or_else(|| parsed.get("pattern"))
                    .and_then(Value::as_str)
                    .map(str::to_owned);
            }
            for (k, v) in parsed {
                obj.entry(k.clone()).or_insert_with(|| v.clone());
            }
            plan_projection::project_tool_use_plan(store, key, &tool.id, &tool.name, &parsed_val);
        }
    }
    attach_parent_meta(&mut tool.meta, parent_id);
    store.apply_delta(
        key,
        SessionDelta::ToolRecordUpsert {
            message_id: target_msg_id,
            turn_id: None,
            tool,
        },
    );
}

pub(super) fn find_tool_for_block<'a>(
    tools: &'a [ToolRecord],
    block_index: Option<u64>,
) -> Option<&'a ToolRecord> {
    if let Some(idx) = block_index {
        if let Some(tool) = tools
            .iter()
            .rev()
            .find(|t| t.meta.get("blockIndex").and_then(Value::as_u64) == Some(idx))
        {
            return Some(tool);
        }
    }
    tools.iter().rev().find(|t| t.status == "RUNNING")
}

// Preserve find_tool_by_id's latest-message / first-matching-tool precedence
// while collecting only this event's observations in one reverse pass.
fn collect_tool_observations<'a, T>(
    messages: &[SessionMessage],
    wanted: &HashSet<&'a str>,
    mut capture: impl FnMut(&SessionMessage, &ToolRecord) -> T,
) -> HashMap<&'a str, T> {
    let mut found = HashMap::with_capacity(wanted.len());
    if wanted.is_empty() { return found; }
    for message in messages.iter().rev() {
        for tool in &message.tool_calls {
            if let Some(&id) = wanted.get(tool.id.as_str()) {
                found.entry(id).or_insert_with(|| capture(message, tool));
                if found.len() == wanted.len() { return found; }
            }
        }
    }
    found
}

pub(super) fn project_assistant_message(store: &ClaudeEventStore<'_>, key: &SessionKey, ev: &Value) {
    let parent_id = extract_parent_tool_use_id(ev);
    let msg = &ev["message"];
    let id = msg["id"]
        .as_str()
        .or_else(|| ev["uuid"].as_str())
        .unwrap_or("claude-assistant")
        .to_owned();
    let wanted: HashSet<_> = msg["content"].as_array().into_iter().flatten()
        .filter(|block| block["type"] == "tool_use")
        .filter_map(|block| block["id"].as_str().filter(|id| !id.is_empty()))
        .collect();
    let (active_turn, prior_raw) = store.inspect_snapshot(key, |snap| {
        let turn = snap.run_state.active_turn_id.clone();
        let raw = collect_tool_observations(&snap.messages, &wanted, |_, tool| {
            tool.meta.get("inputRaw").cloned()
        });
        (turn, raw)
    }).unwrap_or_default();
    let mut texts = Vec::new();
    let mut thoughts = Vec::new();
    let mut tools = Vec::new();
    if let Some(blocks) = msg["content"].as_array() {
        for block in blocks {
            match block["type"].as_str() {
                Some("text") => {
                    if let Some(t) = block["text"].as_str() {
                        texts.push(t);
                    }
                }
                Some("thinking") => {
                    if let Some(t) = block["thinking"].as_str() {
                        thoughts.push(t);
                    }
                }
                Some("tool_use") => {
                    if let Some(mut tool) = parse_claude_tool_use(block, parent_id) {
                        if let Some(Some(raw)) = prior_raw.get(tool.id.as_str()) {
                            ensure_meta_object(&mut tool.meta)
                                .entry("inputRaw".to_owned())
                                .or_insert_with(|| raw.clone());
                        }
                        plan_projection::project_tool_use_plan(
                            store,
                            key,
                            &tool.id,
                            &tool.name,
                            &block["input"],
                        );
                        tools.push(tool);
                    }
                }
                _ => {}
            }
        }
    }
    let joined_text = texts.join("\n");
    if let Some(err_code) = ev["error"].as_str().filter(|s| !s.is_empty()) {
        let (category, title) = classify_claude_error(Some(err_code), None, &joined_text, None);
        let mut ext = json!({
            "errorCategory": category,
            "lastError": {
                "category": category,
                "title": title,
                "message": joined_text,
                "errorCode": err_code,
            }
        });
        if category == "auth" {
            ext["needsLogin"] = json!(true);
        }
        if category == "billing" {
            ext["billingError"] = json!(true);
        }
        if category == "permission_denied" {
            ext["permissionDenied"] = json!(true);
        }
        store.apply_delta(key, SessionDelta::NativeExtPatched { patch: ext });
    }
    let mut meta = Value::Null;
    attach_parent_meta(&mut meta, parent_id);
    // Only the native full assistant envelope proves a public message boundary.
    // The stream_event UUID denotes a transport frame, not a public message.
    if parent_id.is_none() {
        let obj = ensure_meta_object(&mut meta);
        obj.insert("claudeNativeAssistant".to_owned(), json!(true));
        if let Some(native_id) = msg["id"].as_str().filter(|id| !id.is_empty()) {
            obj.insert("nativeMessageId".to_owned(), json!(native_id));
        }
        if let Some(turn) = active_turn.as_deref() {
            obj.insert("nativeTurnId".to_owned(), json!(turn));
        }
        if msg["stop_reason"] == "tool_use" || !tools.is_empty() {
            obj.insert("claudePublicIntermediate".to_owned(), json!(true));
        }
    }
    let attachments=extract_native_attachments(store,key,&msg["content"]);
    if !attachments.is_empty(){ensure_meta_object(&mut meta).insert("attachments".to_owned(),json!(attachments));}
    if let Some(model) = msg["model"].as_str().filter(|s| !s.is_empty() && *s != "<synthetic>") {
        ensure_meta_object(&mut meta).insert("model".to_owned(), json!(model));
    }
    store.apply_delta(
        key,
        SessionDelta::MessageUpsert {
            message: SessionMessage {
                id,
                role: "assistant".to_owned(),
                text: joined_text,
                thought: (!thoughts.is_empty()).then(|| thoughts.join("\n")),
                tool_calls: tools,
                turn_id: None,
                streaming: false,
                meta,
                updated_at_ms: now_ms(),
                blocks: Vec::new(),
                content_rev: 0,
            },
        },
    );
}

pub(super) fn project_user_event(store: &ClaudeEventStore<'_>, key: &SessionKey, ev: &Value) {
    let parent_id = extract_parent_tool_use_id(ev);
    let content = &ev["message"]["content"];
    let mut saw_tool_result = false;
    if let Some(blocks) = content.as_array() {
        let wanted: HashSet<_> = blocks.iter().filter(|block| block["type"] == "tool_result")
            .filter_map(|block| block["tool_use_id"].as_str().filter(|id| !id.is_empty()))
            .collect();
        let prior_tools = store.inspect_snapshot(key, |snap| {
            collect_tool_observations(&snap.messages, &wanted, |message, tool| {
                (message.id.clone(), tool.clone())
            })
        }).unwrap_or_default();
        // The SDK puts tool_use_result on the event, not on each content block.
        // Without a unique result block its attribution is unconfirmed.
        let single_result = blocks.iter().filter(|b| b["type"] == "tool_result").count() == 1;
        for block in blocks {
            if block["type"].as_str() != Some("tool_result") {
                continue;
            }
            saw_tool_result = true;
            let Some(tool_id) = block["tool_use_id"].as_str().filter(|s| !s.is_empty()) else {
                continue;
            };
            let is_error = block["is_error"].as_bool().unwrap_or(false);
            let output = extract_tool_result_text(&block["content"]);
            plan_projection::project_tool_result_plan(
                store,
                key,
                tool_id,
                is_error,
                &ev["tool_use_result"],
                &output,
            );
            if let Some((msg_id, mut updated)) = prior_tools.get(tool_id).cloned() {
                let lower = output.to_ascii_lowercase();
                updated.status = if !is_error {
                    "SUCCESS".to_owned()
                } else if lower.contains("rejected")
                    || lower.contains("denied")
                    || lower.contains("doesn't want to proceed")
                {
                    "REJECTED".to_owned()
                } else {
                    "FAILED".to_owned()
                };
                updated.output = output;
                if single_result && !is_error && updated.kind == "edit_file" {
                    if let Some(diffs) = super::tool_diff::native_file_diff(&ev["tool_use_result"]) {
                        ensure_meta_object(&mut updated.meta).insert("diffs".to_owned(), diffs);
                    }
                }
                attach_parent_meta(&mut updated.meta, parent_id);
                store.apply_delta(
                    key,
                    SessionDelta::ToolRecordUpsert {
                        message_id: msg_id,
                        turn_id: None,
                        tool: updated,
                    },
                );
            }
        }
    }
    if saw_tool_result || ev["isMeta"].as_bool().unwrap_or(false) {
        return;
    }
    let text = extract_user_text(content);
    if ev["isCompactSummary"].as_bool().unwrap_or(false) {
        if !text.is_empty() {
            let id = ev["uuid"]
                .as_str()
                .filter(|s| !s.is_empty())
                .map(|u| format!("summary-{u}"))
                .unwrap_or_else(|| format!("summary-{}", now_ms()));
            store.apply_delta(
                key,
                SessionDelta::MessageUpsert {
                    message: SessionMessage {
                        id,
                        role: "summary".to_owned(),
                        text,
                        thought: None,
                        tool_calls: Vec::new(),
                        turn_id: None,
                        streaming: false,
                        meta: json!({ "itemType": "compact_summary" }),
                        updated_at_ms: now_ms(),
                        blocks: Vec::new(),
                        content_rev: 0,
                    },
                },
            );
        }
        return;
    }
    if text.starts_with("<local-command-caveat>") {
        return;
    }
    if text.contains("<local-command-stdout>") || text.contains("<local-command-stderr>") {
        let cleaned = strip_local_command_tags(&text);
        if !cleaned.is_empty() {
            let id = ev["uuid"]
                .as_str()
                .filter(|s| !s.is_empty())
                .map(str::to_owned)
                .unwrap_or_else(|| format!("local-cmd-{}", now_ms()));
            store.apply_delta(
                key,
                SessionDelta::MessageUpsert {
                    message: SessionMessage {
                        id,
                        role: "system".to_owned(),
                        text: cleaned,
                        thought: None,
                        tool_calls: Vec::new(),
                        turn_id: None,
                        streaming: false,
                        meta: json!({ "itemType": "local_command" }),
                        updated_at_ms: now_ms(),
                        blocks: Vec::new(),
                        content_rev: 0,
                    },
                },
            );
        }
        return;
    }
    let attachments = extract_native_attachments(store,key,content);
    if text.is_empty() && attachments.is_empty() {
        return;
    }
    let id = ev["uuid"]
        .as_str()
        .filter(|s| !s.is_empty())
        .map(str::to_owned)
        .unwrap_or_else(|| format!("user-{}", now_ms()));
    let mut meta = Value::Null;
    attach_parent_meta(&mut meta, parent_id);
    if !attachments.is_empty() {
        ensure_meta_object(&mut meta).insert("attachments".to_owned(), json!(attachments));
    }
    store.apply_delta(
        key,
        SessionDelta::MessageUpsert {
            message: SessionMessage {
                id,
                role: "user".to_owned(),
                text,
                thought: None,
                tool_calls: Vec::new(),
                turn_id: None,
                streaming: false,
                meta,
                updated_at_ms: now_ms(),
                blocks: Vec::new(),
                content_rev: 0,
            },
        },
    );
}

pub(super) fn project_task_event(store: &ClaudeEventStore<'_>, key: &SessionKey, ev: &Value) {
    let Some(task_id) = ev["task_id"].as_str().filter(|s| !s.is_empty()) else {
        return;
    };
    let task_meta = json!({
        "taskId": task_id,
        "toolUseId": ev["tool_use_id"],
        "status": ev["status"].as_str().or_else(|| {
            matches!(ev["subtype"].as_str(), Some("task_started" | "task_progress")).then_some("running")
        }),
        "description": ev["description"],
        "summary": ev["summary"],
        "subagentType": ev["subagent_type"],
        "event": ev["subtype"],
    });
    store.apply_delta(
        key,
        SessionDelta::NativeExtPatched {
            patch: json!({ "tasks": { task_id: task_meta } }),
        },
    );
    if let Some(subagent) = crate::session_runtime::drivers::subagent_projection::build_claude_task_subagent(ev) {
        store.apply_delta(key, SessionDelta::SubagentUpdated { subagent });
    }
    if let (Some(tool_id), Some(snap)) = (
        ev["tool_use_id"].as_str().filter(|s| !s.is_empty()),
        store.snapshot(key),
    ) {
        if let Some((msg_id, mut tool)) = find_tool_by_id(&snap.messages, tool_id) {
            ensure_meta_object(&mut tool.meta).insert("task".to_owned(), task_meta);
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
}

pub(super) fn parse_claude_tool_use(block: &Value, parent_id: Option<&str>) -> Option<ToolRecord> {
    let id = block["id"].as_str().filter(|s| !s.is_empty())?.to_owned();
    let name = block["name"].as_str().unwrap_or("tool").to_owned();
    let kind = match name.as_str() {
        "Bash" => "bash",
        "Edit" | "Write" | "MultiEdit" => "edit_file",
        "Read" => "view_file",
        "WebSearch" | "WebFetch" => "search_web",
        _ => "mcp",
    }
    .to_owned();
    let command = block["input"]["command"]
        .as_str()
        .or_else(|| block["input"]["file_path"].as_str())
        .or_else(|| block["input"]["pattern"].as_str())
        .map(str::to_owned);
    let mut meta = if block["input"].is_object() {
        block["input"].clone()
    } else {
        json!({})
    };
    attach_parent_meta(&mut meta, parent_id);
    Some(ToolRecord {
        id,
        kind,
        name,
        status: "RUNNING".to_owned(),
        command,
        output: String::new(),
        exit_code: None,
        meta,
    })
}
