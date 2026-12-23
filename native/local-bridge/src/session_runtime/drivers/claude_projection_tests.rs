use super::*;
use crate::session_runtime::types::ProviderId;

#[test]
fn preserves_parent_tool_use_id_on_messages_and_tools() {
    let store = SessionStore::new();
    let key = SessionKey::validated("default", ProviderId::Claude, "subagent-link").unwrap();
    project_claude_stream_event(
        &store,
        &key,
        &json!({
            "type": "stream_event",
            "uuid": "child-m1",
            "parent_tool_use_id": "agent-tu-1",
            "event": {
                "type": "content_block_delta",
                "delta": { "type": "text_delta", "text": "Subagent working" }
            }
        }),
    );
    project_claude_stream_event(
        &store,
        &key,
        &json!({
            "type": "assistant",
            "parent_tool_use_id": "agent-tu-1",
            "message": {
                "id": "child-m1",
                "content": [
                    { "type": "text", "text": "Subagent working" },
                    { "type": "tool_use", "id": "child-tu-2", "name": "Read", "input": { "file_path": "/a.rs" } }
                ]
            }
        }),
    );
    let snap = store.snapshot(&key).unwrap();
    let msg = snap.messages.iter().find(|m| m.id == "child-m1").unwrap();
    assert_eq!(msg.meta["parent_tool_use_id"], "agent-tu-1");
    assert_eq!(msg.meta["parentToolUseId"], "agent-tu-1");
    assert_eq!(msg.tool_calls[0].meta["parent_tool_use_id"], "agent-tu-1");
    assert_eq!(msg.tool_calls[0].meta["parentToolUseId"], "agent-tu-1");
}

#[test]
fn accumulates_input_json_delta_into_input_raw() {
    let store = SessionStore::new();
    let key = SessionKey::validated("default", ProviderId::Claude, "delta-json").unwrap();
    project_claude_stream_event(
        &store,
        &key,
        &json!({
            "type": "stream_event",
            "uuid": "m-delta",
            "event": {
                "type": "content_block_start",
                "index": 1,
                "content_block": { "type": "tool_use", "id": "tu-bash", "name": "Bash", "input": {} }
            }
        }),
    );
    project_claude_stream_event(
        &store,
        &key,
        &json!({
            "type": "stream_event",
            "uuid": "m-delta",
            "event": {
                "type": "content_block_delta",
                "index": 1,
                "delta": { "type": "input_json_delta", "partial_json": "{\"command\":" }
            }
        }),
    );
    project_claude_stream_event(
        &store,
        &key,
        &json!({
            "type": "stream_event",
            "uuid": "m-delta",
            "event": {
                "type": "content_block_delta",
                "index": 1,
                "delta": { "type": "input_json_delta", "partial_json": "\"cargo test\"}" }
            }
        }),
    );
    let snap = store.snapshot(&key).unwrap();
    let tool = &snap.messages[0].tool_calls[0];
    assert_eq!(tool.meta["inputRaw"], "{\"command\":\"cargo test\"}");
    assert_eq!(tool.command.as_deref(), Some("cargo test"));
}

#[test]
fn detects_permission_denied_and_auth_and_billing_errors() {
    let store = SessionStore::new();
    let key = SessionKey::validated("default", ProviderId::Claude, "errs").unwrap();
    project_claude_stream_event(
        &store,
        &key,
        &json!({
            "type": "assistant",
            "message": {
                "id": "m1",
                "content": [{ "type": "tool_use", "id": "tu-deny", "name": "Bash", "input": { "command": "rm -rf /" } }]
            }
        }),
    );
    project_claude_stream_event(
        &store,
        &key,
        &json!({
            "type": "system",
            "subtype": "permission_denied",
            "tool_name": "Bash",
            "tool_use_id": "tu-deny",
            "message": "Command blocked by policy IMPORTANT: do not retry"
        }),
    );
    let snap = store.snapshot(&key).unwrap();
    assert_eq!(snap.native_ext["permissionDenied"], true);
    assert_eq!(snap.native_ext["lastPermissionDenied"]["message"], "Command blocked by policy");
    assert_eq!(snap.messages[0].tool_calls[0].status, "REJECTED");

    let auth_key = SessionKey::validated("default", ProviderId::Claude, "auth-err").unwrap();
    project_claude_stream_event(
        &store,
        &auth_key,
        &json!({
            "type": "result",
            "is_error": true,
            "api_error_status": 401,
            "result": "Not logged in · Please run /login"
        }),
    );
    let auth_snap = store.snapshot(&auth_key).unwrap();
    assert_eq!(auth_snap.run_state.phase, RunPhase::Error);
    assert_eq!(auth_snap.native_ext["needsLogin"], true);
    assert_eq!(auth_snap.native_ext["errorCategory"], "auth");

    let bill_key = SessionKey::validated("default", ProviderId::Claude, "bill-err").unwrap();
    project_claude_stream_event(
        &store,
        &bill_key,
        &json!({
            "type": "result",
            "is_error": true,
            "api_error_status": 402,
            "result": "Your credit balance is too low"
        }),
    );
    let bill_snap = store.snapshot(&bill_key).unwrap();
    assert_eq!(bill_snap.native_ext["billingError"], true);
    assert_eq!(bill_snap.native_ext["errorCategory"], "billing");
}

#[test]
fn projects_command_lifecycle_and_config_options() {
    let store = SessionStore::new();
    let key = SessionKey::validated("default", ProviderId::Claude, "cmd-cfg").unwrap();
    project_claude_stream_event(
        &store,
        &key,
        &json!({
            "type": "system",
            "subtype": "init",
            "model": "claude-sonnet-4-5",
            "permissionMode": "acceptEdits",
            "output_style": "default",
            "fast_mode_state": "off",
            "slash_commands": ["compact", "review"]
        }),
    );
    project_claude_stream_event(
        &store,
        &key,
        &json!({
            "type": "command_lifecycle",
            "command_uuid": "c-1",
            "state": "queued",
            "command": "/compact"
        }),
    );
    let queued_snap = store.snapshot(&key).unwrap();
    assert!(queued_snap.config_options.iter().any(|c| c.id == "model" && c.value == "claude-sonnet-4-5"));
    assert!(queued_snap.config_options.iter().any(|c| c.id == "permission_mode" && c.value == "acceptEdits"));
    assert_eq!(queued_snap.slash_commands.len(), 2);
    assert_eq!(queued_snap.slash_commands[0].name, "compact");
    assert_eq!(queued_snap.slash_commands[1].name, "review");
    assert_eq!(queued_snap.native_ext["queuedMessages"]["c-1"]["state"], "queued");

    project_claude_stream_event(
        &store,
        &key,
        &json!({
            "type": "command_lifecycle",
            "command_uuid": "c-1",
            "state": "completed",
            "command": "/compact",
            "output": "Compacted successfully"
        }),
    );
    let done_snap = store.snapshot(&key).unwrap();
    assert!(done_snap.native_ext["queuedMessages"].get("c-1").is_none());
    assert!(done_snap.messages.iter().any(|m| m.id == "cmd-c-1" && m.text == "Compacted successfully"));
}

#[test]
fn projects_claude_can_use_tool_preview_and_typed_options() {
    let store = SessionStore::new();
    let key = SessionKey::validated("default", ProviderId::Claude, "approval-typed").unwrap();
    project_claude_stream_event(
        &store,
        &key,
        &json!({
            "type": "control_request",
            "request_id": "req-claude-1",
            "request": {
                "subtype": "can_use_tool",
                "tool_name": "Bash",
                "input": { "command": "git diff --stat" },
                "permission_suggestions": [
                    { "type": "addRules", "behavior": "allow", "destination": "session" }
                ]
            }
        }),
    );
    let snap = store.snapshot(&key).unwrap();
    assert_eq!(snap.pending_approvals.len(), 1);
    let approval = &snap.pending_approvals[0];
    assert_eq!(approval.preview.as_deref(), Some("git diff --stat"));
    let ids: Vec<&str> = approval.options.iter().map(|o| o.id.as_str()).collect();
    assert_eq!(ids, vec!["allow", "alwaysAllow", "deny"]);
}

#[test]
fn native_claude_quota_projection_keeps_scoped_shares_and_actual_units() {
    let store = SessionStore::new();
    let key = SessionKey::validated("owner", ProviderId::Claude, "quota-focus").unwrap();
    let foreign = SessionKey::validated("other", ProviderId::Claude, "quota-focus").unwrap();
    let usage = json!({ "rate_limits": {
        "five_hour": { "utilization": 0.5 },
        "seven_day": { "utilization": 40.0 },
        "limits": [{ "kind":"weekly_scoped", "percent":20.0, "scope":{"model":{"display_name":"Fable"}} }],
        "model_scoped": [{ "display_name":"FABLE", "utilization":90.0 }]
    } });
    let annotated = usage_with_quota_groups(usage.clone()).unwrap();
    assert_eq!(annotated["quotaGroups"][0]["fiveHour"]["remaining"], 0.995);
    assert_eq!(annotated["quotaGroups"][1]["weekly"][0]["remaining"], 0.8);
    assert_eq!(annotated["quotaGroups"].as_array().unwrap().len(), 2);
    assert_eq!(usage_with_quota_groups(json!({})).unwrap()["quotaGroups"], json!([]));
    assert!(usage_with_quota_groups(Value::Null).is_none());

    store.replace_snapshot(crate::session_runtime::types::SessionSnapshot::empty(key.clone()));
    publish_quota_groups(&store, &key, Some(&usage), None, false);
    let live = json!({"type":"rate_limit_event","rate_limit_info":{"unifiedWindows":{
        "five_hour":{"utilization":0.25,"resetsAt":1700000000}
    }}});
    project_claude_stream_event(&store, &key, &live);
    let snap = store.snapshot(&key).unwrap();
    let groups = &snap.native_ext["quotaGroups"];
    assert_eq!(groups[0]["fiveHour"]["remaining"], 0.75);
    assert_eq!(groups[0]["fiveHour"]["resetIso"], "2023-11-14T22:13:20Z");
    assert_eq!(groups[1]["weekly"][0]["remaining"], 0.8);
    assert_eq!(groups[1]["weekly"][1]["label"], "7d all");
    assert!(store.snapshot(&foreign).is_none());

    // An explicit full account refresh overrides the old live window. A later
    // native event is still authoritative, without dropping scoped shares.
    let updated = publish_quota_groups(&store, &key, Some(&usage), None, true);
    assert_eq!(updated[0]["fiveHour"]["remaining"], 0.995);
    project_claude_stream_event(&store, &key, &live);
    assert_eq!(store.snapshot(&key).unwrap().native_ext["quotaGroups"][0]["fiveHour"]["remaining"], 0.75);
}
