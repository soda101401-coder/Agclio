use super::events::{EventLog, EventReplayResult};
use super::graph;
use super::mailbox;
use super::model::{
    DeliveryMode, MAX_MAILBOX_PER_RECIPIENT, MailboxMessage, MailboxStatus, PersistedControlState,
    RoomRoutingPolicy, TaskDagNode, TaskStatus, TeamNodeRecord, TeamNodeStatus,
    TeamProviderCapabilities, TeamRoomMember, TeamRoomMessage, TeamRoomMode, TeamRoomRecord,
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
        last_summary: String::new(),
        error: None,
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
    assert_eq!(recovered.mailbox[0].status, MailboxStatus::Queued);
    assert_eq!(recovered.tasks.get("t-1").unwrap().status, TaskStatus::Pending);
    assert!(recovered.tasks.get("t-1").unwrap().assigned_session_id.is_none());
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
        status: TeamNodeStatus::Completed,
        turns: 1,
        read_only: false,
        worktree_path: None,
        checkpoint_id: Some(format!("cp-{id}")),
        summary: format!("done {id}"),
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
    assert!(flushed[0].body.contains("2 child agents finished in batch"));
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
fn persisted_state_backward_compatible_without_rooms_and_roundtrips_rooms() {
    let legacy_json = r#"{
        "schema_version": 1,
        "updated_at_ms": 1000,
        "nodes": {},
        "mailbox": [],
        "pending_wakeups": {},
        "subscriptions": [],
        "tasks": {}
    }"#;
    let parsed: PersistedControlState = serde_json::from_str(legacy_json).unwrap();
    assert!(parsed.rooms.is_empty());
    assert!(parsed.group_chat_messages.is_empty());

    let dir = TempDir::new().unwrap();
    let store = ControlStore::new(dir.path());
    let mut state = PersistedControlState::default();
    state.rooms.insert(
        "room-1".to_owned(),
        TeamRoomRecord {
            room_id: "room-1".to_owned(),
            root_session_id: "room-1".to_owned(),
            title: "Architecture War Room".to_owned(),
            mode: TeamRoomMode::GroupChat,
            routing_policy: RoomRoutingPolicy::RoundRobin,
            max_auto_rounds: 6,
            members: vec![TeamRoomMember {
                member_id: "codex".to_owned(),
                profile_id: "codex:gpt-5".to_owned(),
                agent_kind: "CODEX".to_owned(),
                model_id: "gpt-5".to_owned(),
                display_name: "Codex".to_owned(),
                session_id: Some("sess-1".to_owned()),
                last_seen_seq: 1,
                muted: false,
            }],
            paused: false,
            active_speaker_id: None,
            last_seq: 1,
            created_at_ms: 1_000,
            updated_at_ms: 1_500,
        },
    );
    state
        .group_chat_messages
        .entry("room-1".to_owned())
        .or_default()
        .push(TeamRoomMessage {
            message_id: "rm-1".to_owned(),
            room_id: "room-1".to_owned(),
            seq: 1,
            sender_id: "user".to_owned(),
            sender_name: "User".to_owned(),
            agent_kind: "USER".to_owned(),
            model_id: String::new(),
            content: "What do you all think?".to_owned(),
            mentions: vec![],
            round_index: 0,
            status: "COMPLETED".to_owned(),
            created_at_ms: 1_500,
        });
    store.save(&state).unwrap();

    let (reloaded, _) = store.load_and_recover(2_000).unwrap();
    assert_eq!(reloaded.rooms.len(), 1);
    assert_eq!(reloaded.group_chat_messages.len(), 1);
    let room = reloaded.rooms.get("room-1").unwrap();
    assert_eq!(room.mode, TeamRoomMode::GroupChat);
    assert_eq!(room.routing_policy, RoomRoutingPolicy::RoundRobin);
    assert_eq!(room.members[0].last_seen_seq, 1);
}
