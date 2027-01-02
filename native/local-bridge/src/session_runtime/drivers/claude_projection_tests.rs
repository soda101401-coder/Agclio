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
    let usage = json!({"rate_limits":{
        "five_hour":{"utilization":0.5},
        "seven_day":{"utilization":25.0},
        "limits":[{"kind":"weekly_scoped","percent":20.0,"scope":{"model":{"display_name":"Opus"}}}]
    }});
    let annotated = usage_with_quota_groups(usage).unwrap();
    assert_eq!(annotated["quotaGroups"][0]["fiveHour"]["remaining"], 0.995);
    assert_eq!(annotated["quotaGroups"][1]["weekly"][0]["remaining"], 0.8);
    assert_eq!(annotated["quotaGroups"].as_array().unwrap().len(), 2);
    assert_eq!(usage_with_quota_groups(json!({})).unwrap()["quotaGroups"], json!([]));
    assert!(usage_with_quota_groups(Value::Null).is_none());
}

#[test]
fn claude_quota_event_is_a_generation_bound_refresh_hint_not_an_account_receipt() {
    let store = SessionStore::new();
    let key = SessionKey::validated("owner", ProviderId::Claude, "quota-focus").unwrap();
    let foreign = SessionKey::validated("other", ProviderId::Claude, "quota-focus").unwrap();
    store.apply_delta(&key, SessionDelta::NativeExtPatched {
        patch: json!({"claudeOwner":{"runtimeId":"linux-debian","generation":4}}),
    });
    let event = json!({"type":"rate_limit_event","rate_limit_info":{"rateLimitType":"five_hour","utilization":0.25}});
    for (profile, runtime, generation) in [
        (&key, "linux-debian", 3), (&key, "linux-ubuntu", 4), (&foreign, "linux-debian", 4),
    ] {
        project_claude_stream_event_owned(&store, profile, &event, Some((runtime,generation)));
        assert!(store.snapshot(&key).unwrap().native_ext["rateLimit"].is_null());
    }
    assert!(store.snapshot(&foreign).is_none());
    project_claude_stream_event_owned(&store, &key, &event, Some(("linux-debian",4)));
    let ext = store.snapshot(&key).unwrap().native_ext;
    assert_eq!(ext["rateLimit"], event);
    assert!(ext["quotaGroups"].is_null());
}

#[test]
fn claude_model_effort_capabilities_are_native_and_not_a_fixed_list() {
    assert_eq!(native_claude_efforts(&json!({"value":"old","supportsEffort":false})), Some(Vec::new()));
    assert_eq!(native_claude_efforts(&json!({"value":"unknown","supportsEffort":true})), None);
    let wrapped=json!({"id":"model","native":{"value":"model","supportedEffortLevels":["low","future-effort"]}});
    let choices=native_claude_efforts(&wrapped).unwrap();
    assert_eq!(choices,vec![json!({"id":"default","label":"Default","value":null}),json!("low"),json!("future-effort")]);
    let store=SessionStore::new();
    let key=SessionKey::validated("default", ProviderId::Claude,"native-effort").unwrap();
    project_claude_stream_event(&store,&key,&json!({"type":"system","subtype":"init","model":"model","models":[wrapped],"effort":"future-effort"}));
    let snap=store.snapshot(&key).unwrap();
    assert_eq!(snap.config_options.iter().find(|o|o.id=="effort").unwrap().choices,choices);
    project_claude_stream_event(&store,&key,&json!({"type":"system","subtype":"status","effortLevel":null}));
    assert!(store.snapshot(&key).unwrap().config_options.iter().find(|o|o.id=="effort").unwrap().value.is_null());
}


#[test]
fn native_edit_diff_is_kept_with_exact_tool_and_plain_receipt() {
    let store = SessionStore::new();
    let key = SessionKey::validated("default", ProviderId::Claude, "native-edit-diff").unwrap();
    project_claude_stream_event(&store, &key, &json!({
        "type":"assistant", "message":{"id":"m1","content":[
            {"type":"tool_use","id":"edit-1","name":"Edit","input":{"file_path":"/workspace/file.txt"}}
        ]}
    }));
    let receipt = json!({"filePath":"/workspace/file.txt","structuredPatch":[
        {"oldStart":2,"oldLines":1,"newStart":2,"newLines":1,"lines":["-old","+new"]}
    ]});
    project_claude_stream_event(&store, &key, &json!({
        "type":"user","message":{"content":[{"type":"tool_result","tool_use_id":"edit-1","content":"Edited"}]},
        "tool_use_result":receipt
    }));
    let snapshot=store.snapshot(&key).unwrap();
    let tool=&snapshot.messages[0].tool_calls[0];
    assert_eq!(tool.output,"Edited");
    assert_eq!(tool.meta["diffs"][0]["path"],"/workspace/file.txt");
    assert_eq!(tool.meta["diffs"][0]["diff"],"@@ -2,1 +2,1 @@\n-old\n+new");
}

#[test]
fn native_failed_write_does_not_fabricate_diff_from_input() {
    let store = SessionStore::new();
    let key = SessionKey::validated("default", ProviderId::Claude, "native-failed-write").unwrap();
    project_claude_stream_event(&store, &key, &json!({
        "type":"assistant", "message":{"id":"m1","content":[
            {"type":"tool_use","id":"write-1","name":"Write","input":{"file_path":"/workspace/file.txt","content":"planned"}}
        ]}
    }));
    project_claude_stream_event(&store, &key, &json!({
        "type":"user","message":{"content":[{"type":"tool_result","tool_use_id":"write-1","is_error":true,"content":"Rejected"}]},
        "tool_use_result":{"filePath":"/workspace/file.txt","type":"create","content":"planned","structuredPatch":[]}
    }));
    let snapshot=store.snapshot(&key).unwrap();
    assert!(snapshot.messages[0].tool_calls[0].meta.get("diffs").is_none());
}


#[test]
fn native_api_retry_is_transient_and_keeps_turn_identity() {
    let store = SessionStore::new();
    let key = SessionKey::validated("default", ProviderId::Claude, "native-retry").unwrap();
    store.apply_delta(&key, SessionDelta::RunStateChanged {
        run_state: RunState {phase:RunPhase::Running,active_turn_id:Some("turn-1".into()),status_text:None,error:None},
    });
    project_claude_stream_event(&store, &key, &json!({
        "type":"system","subtype":"api_retry","attempt":2,"max_retries":5,
        "retry_delay_ms":1500,"error_status":529,"error":"overloaded",
        "usage_limit":{"rate_limit_type":"weekly","resets_at":1893456000}
    }));
    let snapshot=store.snapshot(&key).unwrap();
    assert_eq!(snapshot.run_state.phase,RunPhase::Running);
    assert_eq!(snapshot.run_state.active_turn_id.as_deref(),Some("turn-1"));
    assert_eq!(snapshot.native_ext["claudeApiRetry"]["attempt"],2);
    assert_eq!(snapshot.native_ext["claudeApiRetry"]["retryDelayMs"],1500);
    assert_eq!(snapshot.native_ext["claudeApiRetry"]["usageLimit"]["rate_limit_type"],"weekly");
    assert!(snapshot.run_state.status_text.as_deref().unwrap().contains("529"));
    project_claude_stream_event(&store, &key, &json!({"type":"stream_event","parent_tool_use_id":"child-1","event":{"type":"content_block_delta","delta":{"type":"text_delta","text":"child"}}}));
    assert!(!store.snapshot(&key).unwrap().native_ext["claudeApiRetry"].is_null());
    project_claude_stream_event(&store, &key, &json!({"type":"stream_event","event":{"type":"content_block_delta","delta":{"type":"text_delta","text":"resumed"}}}));
    let resumed=store.snapshot(&key).unwrap();
    assert!(resumed.native_ext["claudeApiRetry"].is_null());
    assert!(resumed.run_state.status_text.is_none());
    assert_eq!(resumed.run_state.active_turn_id.as_deref(),Some("turn-1"));
    project_claude_stream_event(&store,&key,&json!({"type":"system","subtype":"api_retry","attempt":3,"retry_delay_ms":1000}));
    project_claude_stream_event(&store,&key,&json!({"type":"result","is_error":true,"api_error_status":429}));
    let complete=store.snapshot(&key).unwrap();
    assert!(complete.native_ext["claudeApiRetry"].is_null());
    assert_eq!(complete.run_state.phase,RunPhase::Error);
}

#[test]
fn ultracode_requested_is_native_and_not_inferred_from_effort() {
    let store=SessionStore::new();
    let key=SessionKey::validated("default",ProviderId::Claude,"native-ultracode").unwrap();
    project_claude_stream_event(&store,&key,&json!({"type":"system","subtype":"init","model":"opus","effortLevel":"xhigh"}));
    assert!(!store.snapshot(&key).unwrap().config_options.iter().any(|o|o.id=="ultracode"));
    project_claude_stream_event(&store,&key,&json!({"type":"control_response","response":{"subtype":"success","response":{"applied":{"ultracodeAvailable":true,"ultracodeRequested":true,"ultracode":false}}}}));
    let snap=store.snapshot(&key).unwrap();
    assert_eq!(snap.config_options.iter().find(|o|o.id=="ultracode").unwrap().value,true);
    assert_eq!(snap.native_ext["claudeUltracode"]["effective"],false);
    assert_eq!(snap.config_options.iter().find(|o|o.id=="effort").unwrap().value,"xhigh");
    project_claude_stream_event(&store,&key,&json!({"type":"control_response","response":{"subtype":"success","response":{"applied":{"ultracodeRequested":false}}}}));
    assert_eq!(store.snapshot(&key).unwrap().config_options.iter().find(|o|o.id=="ultracode").unwrap().value,false);
    project_claude_stream_event(&store,&key,&json!({"type":"system","subtype":"status","model":"other"}));
    assert!(!store.snapshot(&key).unwrap().config_options.iter().any(|o|o.id=="ultracode"));
}

#[test]
fn native_session_title_change_refreshes_only_current_owner() {
    let store = SessionStore::new();
    let key = SessionKey::validated("owner", ProviderId::Claude, "rename-focus").unwrap();
    let foreign = SessionKey::validated("other", ProviderId::Claude, "rename-focus").unwrap();
    store.apply_delta(&key, SessionDelta::NativeExtPatched {
        patch: json!({"claudeOwner":{"runtimeId":"linux-debian","generation":4},"title":"Before","model":"opus"}),
    });
    let event = json!({"type":"system","subtype":"session_title_changed","title":"  New title  ","session_id":"rename-focus"});
    for (target, runtime, generation) in [
        (&key, "linux-debian", 3), (&key, "linux-ubuntu", 4), (&foreign, "linux-debian", 4),
    ] {
        project_claude_stream_event_owned(&store, target, &event, Some((runtime,generation)));
        assert_eq!(store.snapshot(&key).unwrap().native_ext["title"],"Before");
    }
    assert!(store.snapshot(&foreign).is_none());
    for invalid in [
        json!({"type":"system","subtype":"session_title_changed","title":" "}),
        json!({"type":"system","subtype":"session_title_changed","title":"Child","session_id":"another-session"}),
        json!({"type":"system","subtype":"session_title_changed","title":"Child","parent_tool_use_id":"tool"}),
    ] {
        project_claude_stream_event_owned(&store,&key,&invalid,Some(("linux-debian",4)));
        assert_eq!(store.snapshot(&key).unwrap().native_ext["title"],"Before");
    }
    project_claude_stream_event_owned(&store,&key,&event,Some(("linux-debian",4)));
    let snap=store.snapshot(&key).unwrap();
    assert_eq!(snap.native_ext["title"],"New title");
    assert_eq!(snap.native_ext["model"],"opus");
    project_claude_stream_event_owned(&store,&key,&event,Some(("linux-debian",4)));
    assert_eq!(store.snapshot(&key).unwrap().revision,snap.revision);
}

#[test]
fn native_priority_lifecycle_owns_current_running_prompt() {
    let store = SessionStore::new();
    let key = SessionKey::validated("default", ProviderId::Claude, "priority").unwrap();
    for (id,state) in [("old","queued"),("old","started"),("new","queued"),("old","cancelled"),("new","started")] {
        project_claude_stream_event(&store,&key,&json!({"type":"command_lifecycle","command_uuid":id,"state":state}));
    }
    let run = store.snapshot(&key).unwrap().run_state;
    assert_eq!(run.phase, RunPhase::Running);
    assert_eq!(run.active_turn_id.as_deref(), Some("new"));
    project_claude_stream_event(&store,&key,&json!({"type":"result","is_error":true,"terminal_reason":"aborted_streaming","user_message_uuids":["old"]}));
    let run = store.snapshot(&key).unwrap().run_state;
    assert_eq!(run.phase, RunPhase::Running);
    assert_eq!(run.active_turn_id.as_deref(), Some("new"));
    project_claude_stream_event(&store,&key,&json!({"type":"result","is_error":false,"user_message_uuids":["new"]}));
    assert_eq!(store.snapshot(&key).unwrap().run_state.phase, RunPhase::Idle);
}


#[test]
fn only_native_root_assistant_envelopes_establish_public_message_boundaries() {
    let store=SessionStore::new();
    let key=SessionKey::validated("default",ProviderId::Claude,"public").unwrap();
    store.apply_delta(&key,SessionDelta::RunStateChanged{run_state:RunState{phase:RunPhase::Running,active_turn_id:Some("turn".into()),..Default::default()}});
    project_claude_stream_event(&store,&key,&json!({"type":"stream_event","uuid":"transport-frame","event":{"type":"content_block_delta","delta":{"type":"text_delta","text":"token"}}}));
    for (id, parent, stop) in [("a",Value::Null,"tool_use"),("b",Value::Null,"end_turn"),("child",json!("tool"),"tool_use")] {
        project_claude_stream_event(&store,&key,&json!({"type":"assistant","parent_tool_use_id":parent,"message":{"id":id,"stop_reason":stop,"content":[{"type":"text","text":id}]}}));
    }
    let snap=store.snapshot(&key).unwrap();
    let row=|id:&str|snap.messages.iter().find(|m|m.id==id).unwrap();
    assert!(row("transport-frame").meta["nativeMessageId"].is_null());
    assert!(row("child").meta["claudeNativeAssistant"].is_null());
    assert_eq!(row("a").meta["nativeMessageId"],"a");
    assert_eq!(row("a").meta["nativeTurnId"],"turn");
    assert_eq!(row("a").meta["claudePublicIntermediate"],true);
    assert_eq!(row("b").meta["nativeMessageId"],"b");
    assert!(row("b").meta["claudePublicIntermediate"].is_null());
}

#[test]
fn recall_context_advances_only_on_owned_native_compact_boundary() {
    use crate::session_runtime::memory_context_boundary::current;
    let store=SessionStore::new();
    let key=SessionKey::validated("work",ProviderId::Claude,"s").unwrap();
    store.apply_delta(&key,SessionDelta::NativeExtPatched{patch:json!({"claudeOwner":{"runtimeId":"linux","generation":2}})});
    let event=|id:&str|json!({"type":"system","subtype":"compact_boundary","uuid":id,
        "session_id":"s","compact_metadata":{"trigger":"auto","pre_tokens":1000}});
    project_claude_stream_event_owned(&store,&key,&event("stale"),Some(("linux",1)));
    assert_eq!(current(&store,&key),None);
    let mut child=event("child");child["parent_tool_use_id"]=json!("task");
    project_claude_stream_event_owned(&store,&key,&child,Some(("linux",2)));
    assert_eq!(current(&store,&key),None);
    project_claude_stream_event_owned(&store,&key,&event("one"),Some(("linux",2)));
    let first=current(&store,&key);assert!(first.is_some());
    project_claude_stream_event_owned(&store,&key,&event("one"),Some(("linux",2)));
    assert_eq!(current(&store,&key),first);
    project_claude_stream_event_replay(&store,&key,&event("historical"),Some(("linux",2)));
    assert_eq!(current(&store,&key),first);
    project_claude_stream_event_owned(&store,&key,&event("two"),Some(("linux",2)));
    assert_ne!(current(&store,&key),first);
}

#[test]
fn long_history_stream_tool_delta_keeps_exact_message_and_generation() {
    use crate::session_runtime::types::SessionSnapshot;
    let store = SessionStore::new();
    let key = SessionKey::validated("default", ProviderId::Claude, "long-partials").unwrap();
    let mut snapshot = SessionSnapshot::empty(key.clone());
    snapshot.native_ext = json!({"claudeOwner":{"runtimeId":"linux","generation":7}});
    snapshot.run_state.phase = RunPhase::Running;
    snapshot.run_state.active_turn_id = Some("turn-1".into());
    snapshot.messages = (0..10_000).map(|i| serde_json::from_value(json!({
        "id":format!("old-{i}"),"role":"assistant","text":"historical content"
    })).unwrap()).collect();
    store.replace_snapshot(snapshot);
    let current = Some(("linux", 7));
    let start = |id: &str, tool: &str, index: u64| json!({
        "type":"stream_event","uuid":id,"event":{"type":"content_block_start","index":index,
            "content_block":{"type":"tool_use","id":tool,"name":"Bash","input":{}}}
    });
    let delta = |id: &str, index: Option<u64>, partial: &str| json!({
        "type":"stream_event","uuid":id,"event":{"type":"content_block_delta","index":index,
            "delta":{"type":"input_json_delta","partial_json":partial}}
    });
    for event in [start("target","tool-first",1),start("target","tool-second",2),start("later","tool-later",1)] {
        project_claude_stream_event_owned(&store,&key,&event,current);
    }
    for partial in ["{\"command\":", "", "\"echo first\"}"] {
        project_claude_stream_event_owned(&store,&key,&delta("target",Some(1),partial),current);
    }
    project_claude_stream_event_owned(&store,&key,&delta("target",None,"{\"command\":\"echo second\"}"),current);
    for partial in ["{\"command\":", "\"echo later\"}"] {
        project_claude_stream_event_owned(&store,&key,&delta("frame-uuid",Some(1),partial),current);
    }
    project_claude_stream_event_owned(&store,&key,&delta("target",Some(1),"stale"),Some(("linux",6)));
    let snap=store.snapshot(&key).unwrap();
    let target=snap.messages.iter().find(|m|m.id=="target").unwrap();
    let first=target.tool_calls.iter().find(|t|t.id=="tool-first").unwrap();
    let second=target.tool_calls.iter().find(|t|t.id=="tool-second").unwrap();
    let later=snap.messages.iter().find(|m|m.id=="later").unwrap();
    assert_eq!(first.meta["inputRaw"],"{\"command\":\"echo first\"}");
    assert_eq!(first.command.as_deref(),Some("echo first"));
    assert_eq!(second.command.as_deref(),Some("echo second"));
    assert_eq!(later.tool_calls[0].command.as_deref(),Some("echo later"));
    assert_eq!(snap.messages.len(),10_002);
    // The full native assistant envelope must preserve its stream raw input and turn.
    project_claude_stream_event_owned(&store,&key,&json!({
        "type":"assistant","message":{"id":"target","content":[
            {"type":"tool_use","id":"tool-first","name":"Bash","input":{"command":"echo first"}},
            {"type":"tool_use","id":"tool-second","name":"Bash","input":{"command":"echo second"}}
        ]}
    }),current);
    let snap=store.snapshot(&key).unwrap();
    let target=snap.messages.iter().find(|m|m.id=="target").unwrap();
    assert_eq!(target.tool_calls[0].meta["inputRaw"],"{\"command\":\"echo first\"}");
    assert_eq!(target.tool_calls[1].meta["inputRaw"],"{\"command\":\"echo second\"}");
    assert_eq!(target.meta["nativeTurnId"],"turn-1");
    project_claude_stream_event_owned(&store,&key,&json!({
        "type":"user","message":{"content":[
            {"type":"tool_result","tool_use_id":"tool-second","content":"second output"},
            {"type":"tool_result","tool_use_id":"tool-first","content":"first output"}
        ]}
    }),current);
    let snap=store.snapshot(&key).unwrap();
    let target=snap.messages.iter().find(|m|m.id=="target").unwrap();
    assert_eq!(target.tool_calls[0].output,"first output");
    assert_eq!(target.tool_calls[1].output,"second output");
    project_claude_stream_event_owned(&store,&key,&json!({
        "type":"stream_event","uuid":"todo-msg","event":{"type":"content_block_start","index":3,
            "content_block":{"type":"tool_use","id":"todo-tool","name":"TodoWrite","input":{}}}
    }),current);
    for partial in ["{\"todos\":[", "{\"content\":\"synthetic task\",\"status\":\"pending\"}]}"] {
        project_claude_stream_event_owned(&store,&key,&delta("todo-msg",Some(3),partial),current);
    }
    let snap=store.snapshot(&key).unwrap();
    let plan=snap.plans.iter().find(|p|p.plan_id=="claude-todos").unwrap();
    assert_eq!(plan.entries[0].content,"synthetic task");
    assert_eq!(plan.entries[0].status,"pending");
}

#[test]
fn retry_progress_is_scoped_to_native_parent_and_generation() {
    let store=SessionStore::new();
    let key=SessionKey::validated("default",ProviderId::Claude,"retry-owner").unwrap();
    store.apply_delta(&key,SessionDelta::NativeExtPatched{patch:json!({"claudeOwner":{"runtimeId":"linux","generation":7}})});
    store.apply_delta(&key,SessionDelta::RunStateChanged{run_state:RunState{
        phase:RunPhase::Running,active_turn_id:Some("turn-1".into()),status_text:None,error:None
    }});
    let current=Some(("linux",7));
    let progress=|parent:&str|json!({"type":"stream_event","parent_tool_use_id":parent,"event":{"type":"content_block_delta","delta":{"type":"text_delta","text":"x"}}});
    for _ in 0..5 {project_claude_stream_event_owned(&store,&key,&progress("child-a"),current);}
    assert!(store.snapshot(&key).unwrap().native_ext["claudeApiRetry"].is_null());
    let retry=json!({"type":"system","subtype":"api_retry","attempt":2,"parent_tool_use_id":"child-a"});
    project_claude_stream_event_owned(&store,&key,&retry,current);
    project_claude_stream_event_owned(&store,&key,&progress("child-b"),current);
    project_claude_stream_event_owned(&store,&key,&progress("child-a"),Some(("linux",6)));
    assert_eq!(store.snapshot(&key).unwrap().native_ext["claudeApiRetry"]["attempt"],2);
    project_claude_stream_event_owned(&store,&key,&progress("child-a"),current);
    let snap=store.snapshot(&key).unwrap();
    assert!(snap.native_ext["claudeApiRetry"].is_null());
    assert!(snap.run_state.status_text.is_none());
    assert_eq!(snap.run_state.active_turn_id.as_deref(),Some("turn-1"));
}
