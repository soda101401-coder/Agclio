use super::projection::tool_record_from_step;
use serde_json::{Value, json};

fn diff(step: Value) -> Value {
    let record = tool_record_from_step(7, &step).expect("native step must produce a tool record");
    assert_eq!(record.id, "step:7");
    record.meta["diffs"].as_array().expect("native edit must project file diff").first().unwrap().clone()
}

#[test]
fn native_code_action_keeps_stats_without_inventing_preview() {
    let entry = diff(json!({
        "type":"CORTEX_STEP_TYPE_CODE_ACTION","status":"CORTEX_STEP_STATUS_DONE",
        "codeAction":{"actionSpec":{"command":{"file":{"absoluteUri":"file:///workspace/Main.kt"}}},
            "actionResult":{"edit":{"absoluteUri":"file:///workspace/Main.kt"}},
            "diffStats":{"additions":14,"deletions":6}}
    }));
    assert_eq!(entry["path"], "/workspace/Main.kt");
    assert_eq!(entry["changeType"], "modify");
    assert_eq!(entry["addedLines"], 14);
    assert_eq!(entry["removedLines"], 6);
    assert_eq!(entry["diffPreview"], "");
}

#[test]
fn native_write_to_file_creation_uses_actual_lines() {
    let entry = diff(json!({"type":"CORTEX_STEP_TYPE_GENERIC","status":"CORTEX_STEP_STATUS_DONE",
        "writeToFile":{"targetFileUri":"file:///workspace/Helper.kt","codeContent":["package demo","fun ok() = true"],"fileCreated":true}}));
    assert_eq!(entry["path"], "/workspace/Helper.kt");
    assert_eq!(entry["changeType"], "add");
    assert_eq!(entry["addedLines"], 2);
    assert_eq!(entry["removedLines"], 0);
    assert_eq!(entry["diffPreview"], "+package demo\n+fun ok() = true");
}

#[test]
fn native_replacement_info_keeps_removed_and_replacement_lines() {
    let entry = diff(json!({
        "type":"CORTEX_STEP_TYPE_CODE_ACTION","status":"CORTEX_STEP_STATUS_DONE",
        "metadata":{"toolCall":{"name":"multi_replace_file_content","argumentsJson":"{\"TargetFile\":\"/workspace/Config.kt\"}"}},
        "codeAction":{"replacementInfos":[{"originalChunk":{"targetContent":"val a = 1\nval b = 2",
            "replacementContent":"val a = 10\nval b = 20\nval c = 30","startLine":1,"endLine":2}}]}
    }));
    assert_eq!(entry["path"], "/workspace/Config.kt");
    assert_eq!(entry["addedLines"], 3);
    assert_eq!(entry["removedLines"], 2);
    let preview = entry["diffPreview"].as_str().unwrap();
    assert!(preview.contains("-val a = 1") && preview.contains("-val b = 2"));
    assert!(preview.contains("+val c = 30"));
}

#[test]
fn native_typed_lines_preserve_content_even_when_it_starts_with_diff_markers() {
    let entry = diff(json!({"type":"CORTEX_STEP_TYPE_CODE_ACTION","status":"CORTEX_STEP_STATUS_DONE",
        "codeAction":{"actionResult":{"edit":{"absoluteUri":"file:///work/a","diff":{"unifiedDiff":{"lines":[
            {"type":"UNIFIED_DIFF_LINE_TYPE_UNCHANGED","text":"context"},
            {"type":2,"text":"-- removed source"},
            {"type":1,"text":"+inserted source"},
            {"type":"UNIFIED_DIFF_LINE_TYPE_DELETE","text":""}
        ]}}}},"diffStats":{"additions":3,"deletions":4}}}));
    assert_eq!(entry["addedLines"], 3);
    assert_eq!(entry["removedLines"], 4);
    assert_eq!(entry["diffPreview"], " context\n--- removed source\n++inserted source\n-");
}

#[test]
fn native_file_delete_keeps_identity_and_does_not_guess_deleted_count() {
    let entry = diff(json!({"type":"CORTEX_STEP_TYPE_FILE_CHANGE","status":"CORTEX_STEP_STATUS_DONE",
        "fileChange":{"absolutePathUri":"file:///work/old.txt","fileChangeType":"FILE_CHANGE_TYPE_DELETE"}}));
    assert_eq!(entry["path"], "/work/old.txt");
    assert_eq!(entry["changeType"], "delete");
    assert!(entry["removedLines"].is_null());
    assert_eq!(entry["diffPreview"], "");
}

#[test]
fn native_delete_diff_preserves_every_removed_line_and_blank_line() {
    let entry = diff(json!({"type":"CORTEX_STEP_TYPE_FILE_CHANGE","status":"CORTEX_STEP_STATUS_DONE",
        "fileChange":{"absolutePathUri":"file:///work/old.txt","fileChangeType":3,"diff":{"unifiedDiff":{"lines":[
            {"type":2,"text":"old"},{"type":2,"text":""},{"type":2,"text":"- literal"}
        ]}}}}));
    assert_eq!(entry["addedLines"], 0);
    assert_eq!(entry["removedLines"], 3);
    assert_eq!(entry["diffPreview"], "-old\n-\n-- literal");
}

#[test]
fn native_move_is_one_rename_with_old_and_new_paths_not_fake_line_edits() {
    let entry = diff(json!({"type":"CORTEX_STEP_TYPE_MOVE","status":"CORTEX_STEP_STATUS_DONE",
        "move":{"srcAbsolutePathUri":"file:///work/from.kt","dstAbsolutePathUri":"file:///work/to.kt"}}));
    assert_eq!(entry["path"], "/work/to.kt");
    assert_eq!(entry["oldPath"], "/work/from.kt");
    assert_eq!(entry["changeType"], "rename");
    assert_eq!(entry["diffPreview"], "rename from /work/from.kt\nrename to /work/to.kt");
    assert!(entry["addedLines"].is_null() && entry["removedLines"].is_null());
}

#[test]
fn overwriting_without_native_before_content_is_not_a_new_file() {
    let entry = diff(json!({"type":"CORTEX_STEP_TYPE_GENERIC","status":"CORTEX_STEP_STATUS_DONE",
        "writeToFile":{"targetFileUri":"file:///work/existing","codeContent":["current line"]}}));
    assert_eq!(entry["changeType"], "modify");
    assert!(entry["addedLines"].is_null() && entry["removedLines"].is_null());
    assert_eq!(entry["diffPreview"], "");
}

#[test]
fn rejected_native_edit_does_not_claim_a_completed_diff() {
    let record = tool_record_from_step(7, &json!({
        "type":"CORTEX_STEP_TYPE_CODE_ACTION","status":"CORTEX_STEP_STATUS_DONE",
        "codeAction":{"actionSpec":{"command":{"file":{"absoluteUri":"file:///work/a"}}},
            "acknowledgementType":"ACKNOWLEDGEMENT_TYPE_REJECT","diffStats":{"additions":7,"deletions":3}}
    })).unwrap();
    assert_eq!(record.status,"REJECTED");
    assert!(record.meta["diffs"].is_null());
}

#[test]
fn native_numeric_status_uses_real_step_status() {
    let record = tool_record_from_step(7, &json!({"status":3,
        "writeToFile":{"targetFileUri":"file:///work/new","codeContent":["line"],"fileCreated":true}})).unwrap();
    assert_eq!(record.status,"SUCCESS");
    let unknown = tool_record_from_step(8, &json!({
        "writeToFile":{"targetFileUri":"file:///work/no-status"}})).unwrap();
    assert_eq!(unknown.status,"UNKNOWN");
}

#[test]
fn native_live_and_history_project_the_same_file_change() {
    use crate::session_runtime::{store::SessionStore, types::{ProviderId, SessionKey}};
    use super::projection::{project_agy_event_inner, snapshot_from_steps};
    let key = SessionKey::validated("default", ProviderId::Agy, "diff-fixture").unwrap();
    let steps = vec![
        json!({"type":"CORTEX_STEP_TYPE_USER_INPUT","status":"CORTEX_STEP_STATUS_DONE","userInput":{"query":"Remove old code"}}),
        json!({"type":"CORTEX_STEP_TYPE_FILE_CHANGE","status":"CORTEX_STEP_STATUS_DONE",
            "fileChange":{"absolutePathUri":"file:///work/a.kt","fileChangeType":"FILE_CHANGE_TYPE_EDIT",
                "diff":{"unifiedDiff":{"lines":[{"type":2,"text":"val old = true"},{"type":1,"text":"val new = true"}]}}}})
    ];
    let history = snapshot_from_steps(&key, &steps, None);
    let store = SessionStore::new();
    project_agy_event_inner(&store, &key, &json!({"update":{"conversationId":"diff-fixture",
        "trajectoryId":"trajectory","status":"CASCADE_RUN_STATUS_IDLE","fullyIdle":true,
        "mainTrajectoryUpdate":{"stepsUpdate":{"totalLength":2,"indices":[0,1],"steps":steps}}}}));
    let live = store.snapshot(&key).unwrap();
    let history_tool = history.messages.iter().flat_map(|m| &m.tool_calls).find(|t| t.id == "step:1").unwrap();
    let live_tool = live.messages.iter().flat_map(|m| &m.tool_calls).find(|t| t.id == "step:1").unwrap();
    assert_eq!(history_tool, live_tool);
    assert_eq!(live_tool.meta["diffs"][0]["diffPreview"], "-val old = true\n+val new = true");
}
