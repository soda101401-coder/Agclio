use super::deliverables::notification_message;
use serde_json::json;

#[test]
fn native_notify_preserves_explicit_files_even_without_message_text() {
    let row=notification_message(12,&json!({"type":"CORTEX_STEP_TYPE_NOTIFY_USER","status":"CORTEX_STEP_STATUS_DONE",
        "notifyUser":{"reviewAbsoluteUris":["file:///work/report%20final.txt","/work/report final.txt","file:///work/result.zip","https://example.test/invented"]}})).unwrap();
    assert!(row.text.is_empty());
    assert_eq!(row.id,"step:12");
    assert_eq!(row.meta["presentedFiles"],json!([
        {"path":"/work/report final.txt","name":"report final.txt"},
        {"path":"/work/result.zip","name":"result.zip"}
    ]));
}

#[test]
fn notification_does_not_extract_file_paths_from_prose_or_claim_pending_file() {
    let frame=json!({"type":"CORTEX_STEP_TYPE_NOTIFY_USER","status":"CORTEX_STEP_STATUS_RUNNING",
        "notifyUser":{"notificationContent":"Working on /work/private.txt","reviewAbsoluteUris":["file:///work/pending.txt"]}});
    let row=notification_message(2,&frame).unwrap();
    assert_eq!(row.text,"Working on /work/private.txt");
    assert!(row.meta["presentedFiles"].is_null());
}

#[test]
fn only_explicit_completed_native_notify_receipt_can_present_files() {
    let row=notification_message(3,&json!({"type":"CORTEX_STEP_TYPE_NOTIFY_USER","status":3,
        "notifyUser":{"notificationContent":"Done","reviewAbsoluteUris":["file:///work/result.pdf","../secret","file://elsewhere/a","/work/folder/","file:///work/"]}})).unwrap();
    assert_eq!(row.text,"Done");
    assert_eq!(row.meta["presentedFiles"],json!([{"path":"/work/result.pdf","name":"result.pdf"}]));
}

#[test]
fn native_notify_live_and_history_retain_the_same_explicit_delivery() {
    use crate::session_runtime::{store::SessionStore,types::{ProviderId,SessionKey}};
    use super::projection::{project_agy_event_inner,snapshot_from_steps};
    let key=SessionKey::validated("default",ProviderId::Agy,"notify-fixture").unwrap();
    let steps=vec![json!({"type":"CORTEX_STEP_TYPE_NOTIFY_USER","status":"CORTEX_STEP_STATUS_DONE",
        "notifyUser":{"reviewAbsoluteUris":["file:///work/report.pdf"]}})];
    let history=snapshot_from_steps(&key,&steps,None);
    let store=SessionStore::new();
    project_agy_event_inner(&store,&key,&json!({"update":{"conversationId":"notify-fixture",
        "trajectoryId":"traj","status":"CASCADE_RUN_STATUS_IDLE","fullyIdle":true,
        "mainTrajectoryUpdate":{"stepsUpdate":{"totalLength":1,"indices":[0],"steps":steps}}}}));
    let live=store.snapshot(&key).unwrap();
    assert_eq!(live.messages[0].id,history.messages[0].id);
    assert_eq!(live.messages[0].meta,history.messages[0].meta);
}
