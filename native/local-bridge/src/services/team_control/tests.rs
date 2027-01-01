use super::events::{EventLog, EventReplayResult};
use super::graph;
use super::mailbox;
use super::model::{
    DeliveryMode, MAX_MAILBOX_PER_RECIPIENT, MailboxMessage, MailboxStatus, PersistedControlState,
    GroupRoutingPolicy, RoomConfigRecord, RoomMessageRecord, RoomMessageStatus, RoomMode,
    TaskDagNode, TaskStatus, TeamNodeRecord, TeamNodeStatus, TeamProviderCapabilities,
    WAKEUP_MAX_WAIT_MS, WAKEUP_QUIET_WINDOW_MS, WakeupNotice,
};
use super::store::ControlStore;
use std::collections::BTreeMap;
use tempfile::TempDir;

fn sample_node(session_id: &str, root: &str, parent: Option<&str>, status: TeamNodeStatus) -> TeamNodeRecord {
    TeamNodeRecord {
        session_id: session_id.to_owned(),
        root_session_id: root.to_owned(),
        parent_session_id: parent.map(str::to_owned),
        depth: if parent.is_some() { 1 } else { 0 },
        profile_id: "codex-worker".to_owned(),
        agent_kind: "CODEX".to_owned(),
        model_id: "gpt-5.3-codex".to_owned(),
        title: session_id.to_owned(),
        status,
        turn_count: 1,
        read_only: false,
        worktree_path: None,
        binding_epoch: "ep-1".to_owned(),
        native_owner: None,
        last_native_turn_id: None,
        last_summary: String::new(),
        error: None,
        error_code: None,
        capabilities: TeamProviderCapabilities {
            read_only: true,
            worktree: true,
            steer: false,
            queue: true,
            interrupt: true,
            multi_hop: true,
        },
        checkpoints: Vec::new(),
        last_triggered_by: None,
        last_heartbeat_ms: 100,
        created_at_ms: 100,
        updated_at_ms: 100,
    }
}

#[test]
fn store_recovers_interrupted_nodes_dispatching_mailbox_and_tasks() {
    let dir = TempDir::new().unwrap();
    let store = ControlStore::new(dir.path());

    let mut state = PersistedControlState::default();
    state.nodes.insert(
        "root-1".to_owned(),
        sample_node("root-1", "root-1", None, TeamNodeStatus::Idle),
    );
    state.nodes.insert(
        "child-1".to_owned(),
        sample_node("child-1", "root-1", Some("root-1"), TeamNodeStatus::Running),
    );
    state.mailbox.push(MailboxMessage {
        message_id: "m-1".to_owned(),
        recipient_session_id: "root-1".to_owned(),
        sender_session_id: "child-1".to_owned(),
        requested_mode: DeliveryMode::Queue,
        effective_mode: DeliveryMode::Queue,
        body: "in-flight".to_owned(),
        status: MailboxStatus::Dispatching,
        from_subscription: false,
        source_turn: Some(1),
        created_at_ms: 100,
        updated_at_ms: 100,
    });
    state.tasks.insert(
        "t-1".to_owned(),
        TaskDagNode {
            task_id: "t-1".to_owned(),
            root_session_id: "root-1".to_owned(),
            title: "Build".to_owned(),
            description: String::new(),
            status: TaskStatus::InProgress,
            priority: 10,
            assigned_session_id: Some("child-1".to_owned()),
            depends_on: Vec::new(),
            parent_task_id: None,
            handoff_context: None,
            created_at_ms: 100,
            updated_at_ms: 100,
        },
    );
    store.save(&state).unwrap();

    let (recovered, stats) = store.load_and_recover(5_000).unwrap();
    assert_eq!(stats.recovered_nodes, 1);
    assert_eq!(stats.recovered_messages, 1);
    assert_eq!(stats.recovered_tasks, 1);
    assert_eq!(
        recovered.nodes.get("child-1").unwrap().status,
        TeamNodeStatus::Interrupted
    );
    assert_eq!(recovered.nodes.get("root-1").unwrap().status, TeamNodeStatus::Idle);
    assert_eq!(recovered.mailbox[0].status, MailboxStatus::Uncertain);
    assert!(mailbox::claim_next_queued(&mut recovered.mailbox.clone(),"root-1",5_001).is_none());
    assert_eq!(recovered.tasks.get("t-1").unwrap().status, TaskStatus::Blocked);
    assert_eq!(recovered.tasks.get("t-1").unwrap().assigned_session_id.as_deref(),Some("child-1"));
}

#[test]
fn mailbox_enforces_stop_hold_capability_fallback_and_2s_10s_wakeup_batching() {
    let mut mailbox = Vec::new();
    let codex_caps = TeamProviderCapabilities {
        read_only: true,
        worktree: true,
        steer: false,
        queue: true,
        interrupt: true,
        multi_hop: true,
    };

    // Unsupported STEER degrades smoothly to QUEUE.
    let res = mailbox::enqueue_message(
        &mut mailbox,
        "child-1".to_owned(),
        "root-1".to_owned(),
        DeliveryMode::Steer,
        Some(&codex_caps),
        "focus on tests".to_owned(),
        false,
        None,
        1_000,
    )
    .unwrap();
    assert!(res.degraded_to_queue);
    assert_eq!(res.message.effective_mode, DeliveryMode::Queue);

    // Stop holds queued messages instead of dropping them.
    assert_eq!(mailbox::hold_queued_for_recipient(&mut mailbox, "child-1", 1_100), 1);
    assert!(mailbox::claim_next_queued(&mut mailbox, "child-1", 1_200).is_none());
    assert_eq!(mailbox::resume_held_for_recipient(&mut mailbox, "child-1", 1_300), 1);
    let claimed = mailbox::claim_next_queued(&mut mailbox, "child-1", 1_400).unwrap();
    assert_eq!(claimed.status, MailboxStatus::Dispatching);
    let acked = mailbox::resolve_dispatching(&mut mailbox, &claimed.message_id, true, 1_500).unwrap();
    assert_eq!(acked.status, MailboxStatus::Delivered);

    // 2s quiet window / 10s max wait wakeup batching.
    let mut batches = BTreeMap::new();
    let make_notice = |id: &str, ts: u64| WakeupNotice {
        child_session_id: id.to_owned(),
        child_title: id.to_owned(),
        agent_label: "CODEX/gpt-5.3".to_owned(),
        status: TeamNodeStatus::Running,
        turns: 1,
        read_only: false,
        worktree_path: None,
        checkpoint_id: Some(format!("cp-{id}")),
        summary: format!("progress {id}"),
        completed_at_ms: ts,
    };

    mailbox::buffer_wakeup_notice(&mut batches, "root-1".to_owned(), make_notice("c1", 10_000), 10_000);
    mailbox::buffer_wakeup_notice(&mut batches, "root-1".to_owned(), make_notice("c2", 11_000), 11_000);

    // At 11_500 (< 2s since last_enqueued 11_000), nothing flushes yet.
    let early = mailbox::drain_ready_wakeup_batches(&mut batches, &mut mailbox, |_| None, 11_500, false);
    assert!(early.is_empty());

    // At 11_000 + WAKEUP_QUIET_WINDOW_MS, both coalesce into ONE parent wakeup message.
    let flushed = mailbox::drain_ready_wakeup_batches(
        &mut batches,
        &mut mailbox,
        |_| None,
        11_000 + WAKEUP_QUIET_WINDOW_MS,
        false,
    );
    assert_eq!(flushed.len(), 1);
    assert!(flushed[0].body.contains("2 child agent updates in batch"));
    assert!(flushed[0].body.contains("checkpoint=cp-c1"));
    assert!(flushed[0].body.contains("checkpoint=cp-c2"));

    // Verify 10s max wait cap even under continuous trickle.
    mailbox::buffer_wakeup_notice(&mut batches, "root-1".to_owned(), make_notice("c3", 20_000), 20_000);
    mailbox::buffer_wakeup_notice(&mut batches, "root-1".to_owned(), make_notice("c4", 29_500), 29_500);
    let capped = mailbox::drain_ready_wakeup_batches(
        &mut batches,
        &mut mailbox,
        |_| None,
        20_000 + WAKEUP_MAX_WAIT_MS,
        false,
    );
    assert_eq!(capped.len(), 1);
}

#[test]
fn graph_rejects_cycles_suppresses_loops_and_schedules_ready_dag_tasks() {
    // Subscription cycle detection + loop suppression.
    let mut subs = Vec::new();
    graph::add_subscription(&mut subs, "a".to_owned(), "b".to_owned(), true, 10).unwrap();
    graph::add_subscription(&mut subs, "b".to_owned(), "c".to_owned(), true, 20).unwrap();
    assert!(graph::add_subscription(&mut subs, "c".to_owned(), "a".to_owned(), true, 30).is_err());

    let mut target = sample_node("b", "root", Some("a"), TeamNodeStatus::Completed);
    target.last_triggered_by = Some("a".to_owned());
    assert!(graph::should_suppress_completion_notice(&target, "a"));
    assert!(!graph::should_suppress_completion_notice(&target, "other"));
    target.status = TeamNodeStatus::Failed;
    assert!(!graph::should_suppress_completion_notice(&target, "a"));

    // Task DAG cycle detection & readiness ordering.
    let mut tasks = BTreeMap::new();
    let mk_task = |id: &str, prio: i32, deps: Vec<&str>, status: TaskStatus| TaskDagNode {
        task_id: id.to_owned(),
        root_session_id: "root".to_owned(),
        title: id.to_owned(),
        description: String::new(),
        status,
        priority: prio,
        assigned_session_id: None,
        depends_on: deps.into_iter().map(str::to_owned).collect(),
        parent_task_id: None,
        handoff_context: None,
        created_at_ms: 100,
        updated_at_ms: 100,
    };
    graph::upsert_task(&mut tasks, mk_task("t1", 1, vec![], TaskStatus::Completed)).unwrap();
    graph::upsert_task(&mut tasks, mk_task("t2", 5, vec!["t1"], TaskStatus::Pending)).unwrap();
    graph::upsert_task(&mut tasks, mk_task("t3", 10, vec!["t1"], TaskStatus::Pending)).unwrap();
    graph::upsert_task(&mut tasks, mk_task("t4", 20, vec!["t2"], TaskStatus::Pending)).unwrap();
    // Introducing cycle t1 -> t4 must fail.
    assert!(graph::upsert_task(&mut tasks, mk_task("t1", 1, vec!["t4"], TaskStatus::Pending)).is_err());

    let ready = graph::ready_tasks(&tasks, Some("root"));
    let ready_ids: Vec<&str> = ready.iter().map(|t| t.task_id.as_str()).collect();
    assert_eq!(ready_ids, vec!["t3", "t2"]);
}

#[test]
fn event_log_supports_freshness_current_replay_and_resync() {
    let mut log = EventLog::with_capacity("ep-1".to_owned(), 3);
    for i in 1..=4 {
        log.emit(format!("ev-{i}"), Some("root".to_owned()), serde_json::json!({"i": i}), i * 10, None);
    }
    // Current at head seq=4.
    match log.query_since(Some("ep-1"), Some(4), None) {
        EventReplayResult::Current { epoch, seq } => {
            assert_eq!(epoch, "ep-1");
            assert_eq!(seq, 4);
        }
        other => panic!("expected Current, got {other:?}"),
    }
    // Replay from seq=2 returns seq 3 & 4.
    match log.query_since(Some("ep-1"), Some(2), None) {
        EventReplayResult::Replay { events, .. } => {
            assert_eq!(events.len(), 2);
            assert_eq!(events[0].seq, 3);
            assert_eq!(events[1].seq, 4);
        }
        other => panic!("expected Replay, got {other:?}"),
    }
    // Evicted cursor seq=0 (ring holds 2,3,4) forces ResyncRequired.
    match log.query_since(Some("ep-1"), Some(0), None) {
        EventReplayResult::ResyncRequired { reason, .. } => {
            assert_eq!(reason, "cursor_expired");
        }
        other => panic!("expected ResyncRequired, got {other:?}"),
    }
    // Epoch mismatch forces ResyncRequired.
    match log.query_since(Some("old-ep"), Some(4), None) {
        EventReplayResult::ResyncRequired { reason, .. } => {
            assert_eq!(reason, "epoch_changed");
        }
        other => panic!("expected ResyncRequired, got {other:?}"),
    }
}

#[test]
fn resolve_dispatching_rejects_non_dispatching_and_wakeup_retains_on_full_mailbox() {
    let mut mb = Vec::new();
    let caps = TeamProviderCapabilities::default();
    let enq = mailbox::enqueue_message(
        &mut mb,
        "parent".into(),
        "child".into(),
        DeliveryMode::Queue,
        Some(&caps),
        "hello".into(),
        false,
        None,
        100,
    )
    .unwrap();
    let msg_id = enq.message.message_id;

    // Cannot ack before claiming
    assert!(mailbox::resolve_dispatching(&mut mb, &msg_id, true, 110).is_none());

    // Claim and ack once
    let claimed = mailbox::claim_next_queued(&mut mb, "parent", 120).unwrap();
    assert_eq!(claimed.message_id, msg_id);
    let done = mailbox::resolve_dispatching(&mut mb, &msg_id, true, 130).unwrap();
    assert_eq!(done.status, MailboxStatus::Delivered);

    // Duplicate ack(false) must NOT revert Delivered back to Queued
    assert!(mailbox::resolve_dispatching(&mut mb, &msg_id, false, 140).is_none());
    assert_eq!(mb[0].status, MailboxStatus::Delivered);

    // Fill recipient mailbox to cap (100 active) and verify wakeup batch is retained on flush
    for i in 0..MAX_MAILBOX_PER_RECIPIENT {
        mailbox::enqueue_message(
            &mut mb,
            "parent".into(),
            "worker".into(),
            DeliveryMode::Queue,
            Some(&caps),
            format!("msg-{i}"),
            false,
            None,
            200 + i as u64,
        )
        .unwrap();
    }
    let mut wakeups = BTreeMap::new();
    mailbox::buffer_wakeup_notice(
        &mut wakeups,
        "parent".into(),
        WakeupNotice {
            child_session_id: "c1".into(),
            child_title: "Coder".into(),
            agent_label: "Codex".into(),
            status: TeamNodeStatus::Completed,
            turns: 1,
            read_only: false,
            worktree_path: None,
            checkpoint_id: None,
            summary: "done".into(),
            completed_at_ms: 1_000,
        },
        1_000,
    );
    let flushed = mailbox::drain_ready_wakeup_batches(
        &mut wakeups,
        &mut mb,
        |_| Some(TeamProviderCapabilities::default()),
        5_000,
        true,
    );
    assert!(flushed.is_empty());
    assert!(wakeups.contains_key("parent"));
}

#[test]
fn recovery_sets_error_on_interrupted_nodes() {
    let dir = TempDir::new().unwrap();
    let store = ControlStore::new(dir.path());
    let mut state = PersistedControlState::default();
    state.nodes.insert(
        "child-1".to_owned(),
        sample_node("child-1", "root-1", Some("root-1"), TeamNodeStatus::Running),
    );
    store.save(&state).unwrap();

    let (recovered, stats) = store.load_and_recover(2_000).unwrap();
    assert_eq!(stats.recovered_nodes, 1);
    let node = recovered.nodes.get("child-1").unwrap();
    assert_eq!(node.status, TeamNodeStatus::Interrupted);
    assert_eq!(node.error.as_deref(), Some("Interrupted by bridge restart"));
}

#[test]
fn retired_room_records_survive_control_store_roundtrip() {
    let legacy_json = r#"{
        "schema_version": 1,
        "updated_at_ms": 1000,
        "nodes": {},
        "mailbox": [],
        "pending_wakeups": {},
        "subscriptions": [],
        "tasks": {},
        "rooms": { "legacy-room": { "room_id": "legacy-room" } },
        "group_chat_messages": { "legacy-room": [] }
    }"#;
    let parsed: PersistedControlState = serde_json::from_str(legacy_json).unwrap();
    assert!(parsed.room_configs.is_empty());
    assert!(parsed.room_messages.is_empty());
    assert!(parsed.member_read_cursors.is_empty());

    let dir = TempDir::new().unwrap();
    let store = ControlStore::new(dir.path());
    let mut state = PersistedControlState::default();
    state.room_configs.insert(
        "room-1".to_owned(),
        RoomConfigRecord {
            root_session_id: "room-1".to_owned(),
            mode: RoomMode::GroupChat,
            routing_policy: GroupRoutingPolicy::MentionOnly,
            max_auto_rounds: 3,
            paused: false,
            member_ids: vec!["codex".to_owned()],
            updated_at_ms: 1_500,
        },
    );
    state
        .room_messages
        .entry("room-1".to_owned())
        .or_default()
        .push(RoomMessageRecord {
            message_id: "rm-1".to_owned(),
            root_session_id: "room-1".to_owned(),
            seq: 1,
            sender_id: "user".to_owned(),
            sender_name: "User".to_owned(),
            agent_kind: String::new(),
            model_id: String::new(),
            mentions: vec!["codex".to_owned()],
            content: "What do you all think?".to_owned(),
            round_index: 0,
            status: RoomMessageStatus::Completed,
            created_at_ms: 1_500,
        });
    state.member_read_cursors.insert("room-1:codex".to_owned(), 1);
    store.save(&state).unwrap();

    let (reloaded, _) = store.load_and_recover(2_000).unwrap();
    assert_eq!(reloaded.room_configs.len(), 1);
    assert_eq!(reloaded.room_messages.len(), 1);
    assert_eq!(reloaded.room_messages["room-1"][0].content, "What do you all think?");
    let cfg = reloaded.room_configs.get("room-1").unwrap();
    assert_eq!(cfg.mode, RoomMode::GroupChat);
    assert_eq!(cfg.routing_policy, GroupRoutingPolicy::MentionOnly);
    assert_eq!(reloaded.member_read_cursors.get("room-1:codex"), Some(&1));
}

#[tokio::test]
async fn retired_room_endpoint_and_snapshot_fields_are_not_live() {
    use super::{TeamControlPlane, WsHub};
    use serde_json::{Value, json};

    let dir = TempDir::new().unwrap();
    let store = ControlStore::new(dir.path());
    let mut state = PersistedControlState::default();
    state.member_read_cursors.insert("legacy-room:member".to_owned(), 42);
    store.save(&state).unwrap();
    let plane = TeamControlPlane::new(dir.path().to_path_buf(), WsHub::new());
    plane.load_and_recover().unwrap();

    let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
    let address = listener.local_addr().unwrap();
    let app = plane.routes::<()>();
    let server = tokio::spawn(async move { axum::serve(listener, app).await.unwrap() });
    let client = reqwest::Client::new();
    let base = format!("http://{address}/api/local/team/control");
    let retired = client.post(format!("{base}/rooms"))
        .json(&json!({"action":"get_config","root_session_id":"legacy-room"}))
        .send().await.unwrap();
    assert_eq!(retired.status(), reqwest::StatusCode::NOT_FOUND);
    let snapshot: Value = client.get(format!("{base}/snapshot"))
        .send().await.unwrap().error_for_status().unwrap().json().await.unwrap();
    assert!(snapshot["nodes"].is_array());
    assert!(snapshot.get("room_configs").is_none());
    assert!(snapshot.get("room_messages").is_none());
    assert!(snapshot.get("member_read_cursors").is_none());
    // Malformed requests still reach the two active stateless routes rather than a 404.
    for suffix in ["chat-routing", "chat-context"] {
        let response = client.post(format!("{base}/rooms/{suffix}"))
            .json(&json!({})).send().await.unwrap();
        assert_ne!(response.status(), reqwest::StatusCode::NOT_FOUND);
    }
    server.abort();
    let (saved, _) = store.load_and_recover(2_000).unwrap();
    assert_eq!(saved.member_read_cursors.get("legacy-room:member"), Some(&42));
}

#[test]
fn failed_or_uncertain_mailbox_receipt_is_never_replayed() {
    let mut mb=Vec::new();
    let one=mailbox::enqueue_message(&mut mb,"r".into(),"s".into(),DeliveryMode::Queue,None,"wake".into(),true,None,10).unwrap();
    let two=mailbox::enqueue_message(&mut mb,"r".into(),"s".into(),DeliveryMode::Queue,None,"next".into(),true,None,11).unwrap();
    assert_eq!(mailbox::claim_next_queued(&mut mb,"r",12).unwrap().message_id,one.message.message_id);
    assert!(mailbox::claim_next_queued(&mut mb,"r",13).is_none());
    let uncertain=mailbox::resolve_dispatching(&mut mb,&one.message.message_id,false,14).unwrap();assert_eq!(uncertain.status,MailboxStatus::Uncertain);
    assert!(mailbox::resolve_dispatching(&mut mb,&one.message.message_id,true,15).is_none());
    assert_eq!(mailbox::resume_held_for_recipient(&mut mb,"r",16),0);
    assert_eq!(mailbox::claim_next_queued(&mut mb,"r",17).unwrap().message_id,two.message.message_id);
    let direct=mailbox::record_delivered(&mut mb,"x".into(),"s".into(),DeliveryMode::Queue,"accepted".into(),None,18);
    assert_eq!(direct.message.status,MailboxStatus::Delivered);assert!(mailbox::claim_next_queued(&mut mb,"x",19).is_none());
}
#[tokio::test]
async fn claim_survives_crash_before_supervisor_and_ack_is_durable() {
    use super::{TeamControlPlane,MailboxAction,handle_mailbox,WsHub};
    use axum::{extract::State,Json};
    let dir=TempDir::new().unwrap();let store=ControlStore::new(dir.path());
    let plane=TeamControlPlane::new(dir.path().to_path_buf(),WsHub::new());plane.load_and_recover().unwrap();
    let enqueue=|body:&str|MailboxAction::Enqueue{recipient_session_id:"r".into(),sender_session_id:"s".into(),mode:DeliveryMode::Queue,body:body.into(),from_subscription:true,recorded_delivery:false,source_turn:None};
    assert!(handle_mailbox(State(plane.clone()),Json(enqueue("wake"))).await.status().is_success());
    assert!(handle_mailbox(State(plane.clone()),Json(MailboxAction::Claim{recipient_session_id:"r".into()})).await.status().is_success());
    let recovered=store.load_and_recover(100).unwrap().0;assert_eq!(recovered.mailbox[0].status,MailboxStatus::Uncertain);
    drop(plane);
    let plane=TeamControlPlane::new(dir.path().to_path_buf(),WsHub::new());plane.load_and_recover().unwrap();
    assert!(handle_mailbox(State(plane.clone()),Json(enqueue("new"))).await.status().is_success());
    assert!(handle_mailbox(State(plane.clone()),Json(MailboxAction::Claim{recipient_session_id:"r".into()})).await.status().is_success());
    let id=plane.inner.lock().unwrap().state.mailbox.iter().find(|m|m.status==MailboxStatus::Dispatching).unwrap().message_id.clone();
    assert!(handle_mailbox(State(plane.clone()),Json(MailboxAction::Ack{message_id:id,delivered:true})).await.status().is_success());
    let recovered=store.load_and_recover(101).unwrap().0;assert_eq!(recovered.mailbox[0].status,MailboxStatus::Uncertain);assert_eq!(recovered.mailbox[1].status,MailboxStatus::Delivered);
}

#[test]
fn actionable_wakeups_bypass_quiet_wait_and_never_replace_another_turn() {
    let mut batches = BTreeMap::new();
    let mut mailbox = Vec::new();
    let notice = |status, turns, summary: &str| WakeupNotice {
        child_session_id:"child".into(),child_title:"Child".into(),agent_label:"Codex".into(),
        status,turns,read_only:false,worktree_path:None,checkpoint_id:None,
        summary:summary.to_owned(),completed_at_ms:100,
    };
    for (turn, status) in [(1,TeamNodeStatus::Completed),(2,TeamNodeStatus::WaitingInput),(3,TeamNodeStatus::Failed)] {
        mailbox::buffer_wakeup_notice(&mut batches,"parent".into(),notice(status,turn,&format!("result-{turn}")),100);
    }
    assert_eq!(batches["parent"].notices.len(),3);
    let ready=mailbox::drain_ready_wakeup_batches(&mut batches,&mut mailbox,|_|None,100,false);
    assert_eq!(ready.len(),1);
    for turn in [1,2,3] {assert!(ready[0].body.contains(&format!("result-{turn}")));}
    assert!(mailbox::drain_ready_wakeup_batches(&mut batches,&mut mailbox,|_|None,100,false).is_empty());
}

#[test]
fn full_mailbox_keeps_each_actionable_result_until_space_exists() {
    let mut batches=BTreeMap::new();let mut mailbox=Vec::new();
    for n in 0..MAX_MAILBOX_PER_RECIPIENT {
        mailbox::enqueue_message(&mut mailbox,"parent".into(),"sender".into(),DeliveryMode::Queue,None,format!("old-{n}"),false,None,1).unwrap();
    }
    for turn in [1,2] {
        mailbox::buffer_wakeup_notice(&mut batches,"parent".into(),WakeupNotice {
            child_session_id:"worker".into(),child_title:"Worker".into(),agent_label:"Codex".into(),
            status:TeamNodeStatus::Completed,turns:turn,read_only:false,worktree_path:None,checkpoint_id:None,
            summary:format!("completed-{turn}"),completed_at_ms:10,
        },10);
        assert!(mailbox::drain_ready_wakeup_batches(&mut batches,&mut mailbox,|_|None,10,false).is_empty());
    }
    assert_eq!(batches["parent"].notices.len(),2);
    let old=mailbox::claim_next_queued(&mut mailbox,"parent",11).unwrap();
    mailbox::resolve_dispatching(&mut mailbox,&old.message_id,true,11).unwrap();
    let ready=mailbox::drain_ready_wakeup_batches(&mut batches,&mut mailbox,|_|None,11,false);
    assert_eq!(ready.len(),1);
    assert!(ready[0].body.contains("completed-1") && ready[0].body.contains("completed-2"));
    assert!(batches.is_empty());
}

#[tokio::test]
async fn native_terminal_receipt_is_immediately_queued_and_duplicate_observer_only_reads() {
    use crate::session_runtime::{SessionRuntime,types::{ProviderId,SessionKey,SessionSnapshot}};
    use serde_json::json;
    let d=TempDir::new().unwrap();
    let plane=super::TeamControlPlane::new(d.path().to_path_buf(),crate::services::ws_hub::WsHub::new());
    plane.load_and_recover().unwrap();
    let runtime=SessionRuntime::builder().build();
    plane.attach_session_runtime(runtime.clone());
    let owner=super::admission::NativeOwner{profile:"work".into(),provider:ProviderId::Codex,
        conversation_id:"worker".into(),runtime_id:Some("rt".into()),generation:Some("7".into()),execution_id:None};
    let mut child=sample_node("child","root",Some("root"),TeamNodeStatus::Running);
    child.native_owner=Some(owner);
    {
        let mut inner=plane.inner.lock().unwrap();
        inner.state.nodes.insert("root".into(),sample_node("root","root",None,TeamNodeStatus::Running));
        inner.state.nodes.insert("child".into(),child);
    }
    let key=SessionKey::validated("work",ProviderId::Codex,"worker").unwrap();
    let mut snapshot=SessionSnapshot::empty(key);
    snapshot.native_ext=json!({"teamTurnReceipt":{"turnId":"native-turn","status":"COMPLETED","summary":"result","runtimeId":"rt","generation":"7"}});
    let mut changes=runtime.store().subscribe_run_changes();
    runtime.store().replace_snapshot(snapshot);
    assert!(changes.has_changed().unwrap());changes.borrow_and_update();
    super::nodes::reconcile_native_turns(&plane);
    {
        let inner=plane.inner.lock().unwrap();
        assert_eq!(inner.state.nodes["child"].status,TeamNodeStatus::Completed);
        assert_eq!(inner.state.mailbox.len(),1);
        assert!(inner.state.mailbox[0].body.contains("result"));
        assert!(inner.state.pending_wakeups.is_empty());
    }
    let reply=super::nodes::handle_nodes(axum::extract::State(plane.clone()),axum::Json(
        super::nodes::NodeAction::TurnFinished{session_id:"child".into(),
            status:TeamNodeStatus::Completed,summary:"old UI observation".into(),checkpoint_id:None,
            immediate_wake:false,suppress_wakeup:false})).await;
    assert_eq!(reply.status(),axum::http::StatusCode::OK);
    assert_eq!(plane.inner.lock().unwrap().state.mailbox.len(),1);
}

#[test]
fn supervisor_deadline_only_exists_for_real_pending_work() {
    let dir = TempDir::new().unwrap();
    let plane = super::TeamControlPlane::new(dir.path().to_path_buf(), super::WsHub::new());
    plane.load_and_recover().unwrap();
    assert_eq!(plane.supervisor_delay(100), None);
    {
        let mut inner = plane.inner.lock().unwrap();
        inner.mark_dirty();
    }
    assert_eq!(plane.supervisor_delay(100), Some(std::time::Duration::from_millis(500)));
    plane.tick_supervisor(600).unwrap();
    assert_eq!(plane.supervisor_delay(600), None);
    {
        let mut inner = plane.inner.lock().unwrap();
        mailbox::buffer_wakeup_notice(&mut inner.state.pending_wakeups, "parent".into(), WakeupNotice {
            child_session_id:"child".into(), child_title:"Child".into(), agent_label:"Codex".into(),
            status:TeamNodeStatus::Running, turns:1, read_only:false, worktree_path:None,
            checkpoint_id:None, summary:"progress".into(), completed_at_ms:1000,
        }, 1000);
    }
    assert_eq!(plane.supervisor_delay(1000), Some(std::time::Duration::from_millis(WAKEUP_QUIET_WINDOW_MS)));
    assert_eq!(plane.tick_supervisor(2000).unwrap(), 0);
    assert_eq!(plane.supervisor_delay(2000), Some(std::time::Duration::from_millis(1000)));
    assert_eq!(plane.tick_supervisor(3000).unwrap(), 1);
    assert_eq!(plane.supervisor_delay(3000), None);
}

#[tokio::test]
async fn supervisor_resumes_dirty_flush_and_recovered_due_wakeup_without_polling() {
    let dir = TempDir::new().unwrap();
    let store = ControlStore::new(dir.path());
    let mut state = PersistedControlState::default();
    mailbox::buffer_wakeup_notice(&mut state.pending_wakeups, "parent".into(), WakeupNotice {
        child_session_id:"child".into(), child_title:"Child".into(), agent_label:"Codex".into(),
        status:TeamNodeStatus::Running, turns:1, read_only:false, worktree_path:None,
        checkpoint_id:None, summary:"recovered progress".into(), completed_at_ms:1000,
    }, 1000);
    store.save(&state).unwrap();
    let plane = super::TeamControlPlane::new(dir.path().to_path_buf(), super::WsHub::new());
    plane.load_and_recover().unwrap();
    let (stop, rx) = tokio::sync::watch::channel(false);
    let supervisor = plane.start_supervisor(rx);
    // Wait only for the externally visible durable receipt (not implementation timing).
    async fn wait_until(mut condition: impl FnMut() -> bool) {
        tokio::time::timeout(std::time::Duration::from_secs(3), async {
            while !condition() { tokio::time::sleep(std::time::Duration::from_millis(20)).await; }
        }).await.unwrap();
    }
    wait_until(|| {
        let inner = plane.inner.lock().unwrap();
        inner.state.pending_wakeups.is_empty() && inner.state.mailbox.len() == 1
    }).await;
    assert_eq!(plane.supervisor_delay(super::now_ms()), None);
    {
        let mut inner = plane.inner.lock().unwrap();
        inner.state.nodes.insert("parent".into(), sample_node("parent", "parent", None, TeamNodeStatus::Idle));
        inner.mark_dirty();
    }
    wait_until(|| !plane.inner.lock().unwrap().is_dirty()).await;
    assert_eq!(plane.supervisor_delay(super::now_ms()), None);
    stop.send_replace(true);
    supervisor.shutdown().await.unwrap();
    let restored = store.load_and_recover(super::now_ms()).unwrap().0;
    assert!(restored.nodes.contains_key("parent"));
    assert_eq!(restored.mailbox.len(), 1);
    assert!(restored.mailbox[0].body.contains("recovered progress"));
}

#[tokio::test]
async fn dispatch_accepts_native_video_payload_without_relaxing_other_routes() {
    use super::{TeamControlPlane, WsHub};
    let dir = TempDir::new().unwrap();
    let plane = TeamControlPlane::new(dir.path().to_path_buf(), WsHub::new());
    let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
    let address = listener.local_addr().unwrap();
    let app = plane.routes::<()>();
    let server = tokio::spawn(async move { axum::serve(listener, app).await.unwrap() });
    let client = reqwest::Client::new();
    let base = format!("http://{address}/api/local/team/control");
    use base64::{Engine as _, engine::general_purpose::STANDARD};
    let payload = serde_json::json!({
        "session_id":"worker-1", "profile":"team-a", "provider":"agy",
        "action":"send", "input":"media",
        "attachments":[ {
            "id":"mp4", "name":"143871.mp4", "mimeType":"video/mp4",
            "base64":STANDARD.encode(vec![0u8; 4_300_000])
        }]
    });
    let response = client.post(format!("{base}/dispatch")).json(&payload).send().await.unwrap();
    assert_eq!(response.status(), reqwest::StatusCode::SERVICE_UNAVAILABLE);
    assert!(response.text().await.unwrap().contains("SessionRuntime is not attached"));
    let response = client.post(format!("{base}/mailbox")).json(&payload).send().await.unwrap();
    assert_eq!(response.status(), reqwest::StatusCode::PAYLOAD_TOO_LARGE);
    let oversized = " ".repeat(crate::session_runtime::MAX_COMMAND_BYTES + 1);
    let response = client.post(format!("{base}/dispatch"))
        .header("content-type", "application/json").body(oversized).send().await.unwrap();
    assert_eq!(response.status(), reqwest::StatusCode::PAYLOAD_TOO_LARGE);
    server.abort();
}
