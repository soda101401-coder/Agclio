use serde::{Deserialize, Serialize};
use serde_json::Value;
use std::collections::BTreeMap;

pub const SCHEMA_VERSION: u32 = 1;
pub const MAX_EVENT_RING_SIZE: usize = 1024;
pub const MAX_MAILBOX_PER_RECIPIENT: usize = 100;
pub const WAKEUP_QUIET_WINDOW_MS: u64 = 2_000;
pub const WAKEUP_MAX_WAIT_MS: u64 = 10_000;
pub const MAX_SUMMARY_CHARS: usize = 4_000;
pub const MAX_ROOM_MESSAGES_PER_ROOT: usize = 500;
pub const DEFAULT_MAX_AUTO_ROUNDS: u32 = 3;
pub const MAX_ALLOWED_AUTO_ROUNDS: u32 = 5;
pub const MAX_ROOM_MESSAGES_PER_ROOM: usize = 500;
pub const DEFAULT_ROOM_MAX_AUTO_ROUNDS: u32 = 6;

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "SCREAMING_SNAKE_CASE")]
pub enum TeamNodeStatus {
    Pending,
    Running,
    Idle,
    WaitingApproval,
    WaitingInput,
    Completed,
    Failed,
    CancelRequested,
    Cancelled,
    Interrupted,
}

impl TeamNodeStatus {
    pub fn is_terminal(self) -> bool {
        matches!(
            self,
            Self::Completed | Self::Failed | Self::Cancelled | Self::Interrupted
        )
    }

    pub fn is_active(self) -> bool {
        !self.is_terminal()
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "SCREAMING_SNAKE_CASE")]
pub enum DeliveryMode {
    Queue,
    Steer,
    Interrupt,
}

impl Default for DeliveryMode {
    fn default() -> Self {
        Self::Queue
    }
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct TeamProviderCapabilities {
    #[serde(default = "default_true")]
    pub read_only: bool,
    #[serde(default = "default_true")]
    pub worktree: bool,
    #[serde(default = "default_true")]
    pub steer: bool,
    #[serde(default = "default_true")]
    pub queue: bool,
    #[serde(default = "default_true")]
    pub interrupt: bool,
    #[serde(default = "default_true")]
    pub multi_hop: bool,
}

fn default_true() -> bool {
    true
}

impl Default for TeamProviderCapabilities {
    fn default() -> Self {
        Self {
            read_only: true,
            worktree: true,
            steer: true,
            queue: true,
            interrupt: true,
            multi_hop: true,
        }
    }
}

impl TeamProviderCapabilities {
    pub fn supports_mode(&self, mode: DeliveryMode) -> bool {
        match mode {
            DeliveryMode::Queue => self.queue,
            DeliveryMode::Steer => self.steer,
            DeliveryMode::Interrupt => self.interrupt,
        }
    }

    /// Resolve effective delivery mode with graceful fallback to QUEUE when supported.
    pub fn resolve_delivery_mode(&self, requested: DeliveryMode) -> Option<DeliveryMode> {
        if self.supports_mode(requested) {
            Some(requested)
        } else if requested != DeliveryMode::Queue && self.queue {
            Some(DeliveryMode::Queue)
        } else {
            None
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct TeamCheckpointRef {
    pub checkpoint_id: String,
    pub workspace: String,
    pub turn: u32,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub label: Option<String>,
    pub created_at_ms: u64,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct TeamNodeRecord {
    pub session_id: String,
    pub root_session_id: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub parent_session_id: Option<String>,
    #[serde(default)]
    pub depth: u32,
    #[serde(default)]
    pub profile_id: String,
    #[serde(default)]
    pub agent_kind: String,
    #[serde(default)]
    pub model_id: String,
    #[serde(default)]
    pub title: String,
    pub status: TeamNodeStatus,
    #[serde(default)]
    pub turn_count: u32,
    #[serde(default)]
    pub read_only: bool,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub worktree_path: Option<String>,
    #[serde(default)]
    pub binding_epoch: String,
    #[serde(default)]
    pub last_summary: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub error: Option<String>,
    #[serde(default)]
    pub capabilities: TeamProviderCapabilities,
    #[serde(default)]
    pub checkpoints: Vec<TeamCheckpointRef>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub last_triggered_by: Option<String>,
    #[serde(default)]
    pub last_heartbeat_ms: u64,
    pub created_at_ms: u64,
    pub updated_at_ms: u64,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "SCREAMING_SNAKE_CASE")]
pub enum MailboxStatus {
    Queued,
    Held,
    Dispatching,
    Delivered,
    Cancelled,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct MailboxMessage {
    pub message_id: String,
    pub recipient_session_id: String,
    pub sender_session_id: String,
    pub requested_mode: DeliveryMode,
    pub effective_mode: DeliveryMode,
    pub body: String,
    pub status: MailboxStatus,
    #[serde(default)]
    pub from_subscription: bool,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub source_turn: Option<u32>,
    pub created_at_ms: u64,
    pub updated_at_ms: u64,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct WakeupNotice {
    pub child_session_id: String,
    pub child_title: String,
    pub agent_label: String,
    pub status: TeamNodeStatus,
    pub turns: u32,
    pub read_only: bool,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub worktree_path: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub checkpoint_id: Option<String>,
    pub summary: String,
    pub completed_at_ms: u64,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct PendingWakeupBatch {
    pub parent_session_id: String,
    pub first_enqueued_ms: u64,
    pub last_enqueued_ms: u64,
    pub notices: Vec<WakeupNotice>,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct SubscriptionEdge {
    pub subscriber_session_id: String,
    pub target_session_id: String,
    #[serde(default = "default_true")]
    pub bound_to_parent: bool,
    #[serde(default)]
    pub last_notified_turn: u32,
    pub created_at_ms: u64,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "SCREAMING_SNAKE_CASE")]
pub enum TaskStatus {
    Pending,
    InProgress,
    Blocked,
    Completed,
    Failed,
    Cancelled,
}

impl TaskStatus {
    pub fn is_terminal(self) -> bool {
        matches!(self, Self::Completed | Self::Failed | Self::Cancelled)
    }
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct TaskDagNode {
    pub task_id: String,
    pub root_session_id: String,
    pub title: String,
    #[serde(default)]
    pub description: String,
    pub status: TaskStatus,
    #[serde(default)]
    pub priority: i32,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub assigned_session_id: Option<String>,
    #[serde(default)]
    pub depends_on: Vec<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub parent_task_id: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub handoff_context: Option<String>,
    pub created_at_ms: u64,
    pub updated_at_ms: u64,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct ControlEvent {
    pub epoch: String,
    pub seq: u64,
    pub timestamp_ms: u64,
    pub kind: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub root_session_id: Option<String>,
    pub payload: Value,
}

#[derive(Debug, Clone, Default, Serialize, Deserialize)]
pub struct RecoveryStats {
    pub recovered_nodes: usize,
    pub recovered_messages: usize,
    pub recovered_tasks: usize,
    pub corrupt_backup_created: bool,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct ControlHealthSnapshot {
    pub ready: bool,
    pub epoch: String,
    pub seq: u64,
    pub total_nodes: usize,
    pub active_nodes: usize,
    pub queued_messages: usize,
    pub held_messages: usize,
    pub pending_wakeup_batches: usize,
    pub total_tasks: usize,
    pub ready_tasks: usize,
    pub subscriptions: usize,
    pub dirty: bool,
    pub recovery: RecoveryStats,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "SCREAMING_SNAKE_CASE")]
pub enum RoomMode {
    Supervisor,
    GroupChat,
}

impl Default for RoomMode {
    fn default() -> Self {
        Self::Supervisor
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "SCREAMING_SNAKE_CASE")]
pub enum GroupRoutingPolicy {
    MentionOnly,
    AutoRelay,
    RoundRobin,
}

impl Default for GroupRoutingPolicy {
    fn default() -> Self {
        Self::MentionOnly
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "SCREAMING_SNAKE_CASE")]
pub enum RoomMessageStatus {
    Queued,
    Streaming,
    Parked,
    Completed,
    Aborted,
    Failed,
}

impl Default for RoomMessageStatus {
    fn default() -> Self {
        Self::Completed
    }
}

fn default_max_auto_rounds() -> u32 {
    DEFAULT_MAX_AUTO_ROUNDS
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct RoomConfigRecord {
    pub root_session_id: String,
    #[serde(default)]
    pub mode: RoomMode,
    #[serde(default)]
    pub routing_policy: GroupRoutingPolicy,
    #[serde(default = "default_max_auto_rounds")]
    pub max_auto_rounds: u32,
    #[serde(default)]
    pub paused: bool,
    #[serde(default)]
    pub member_ids: Vec<String>,
    #[serde(default)]
    pub updated_at_ms: u64,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct RoomMessageRecord {
    pub message_id: String,
    pub root_session_id: String,
    pub seq: u64,
    pub sender_id: String,
    #[serde(default)]
    pub sender_name: String,
    #[serde(default)]
    pub agent_kind: String,
    #[serde(default)]
    pub model_id: String,
    #[serde(default)]
    pub mentions: Vec<String>,
    #[serde(default)]
    pub content: String,
    #[serde(default)]
    pub round_index: u32,
    #[serde(default)]
    pub status: RoomMessageStatus,
    pub created_at_ms: u64,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "SCREAMING_SNAKE_CASE")]
pub enum TeamRoomMode {
    Supervisor,
    GroupChat,
}

impl Default for TeamRoomMode {
    fn default() -> Self {
        Self::Supervisor
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "SCREAMING_SNAKE_CASE")]
pub enum RoomRoutingPolicy {
    RoundRobin,
    MentionOnly,
    AutoRelay,
}

impl Default for RoomRoutingPolicy {
    fn default() -> Self {
        Self::RoundRobin
    }
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct TeamRoomMember {
    pub member_id: String,
    #[serde(default)]
    pub profile_id: String,
    #[serde(default)]
    pub agent_kind: String,
    #[serde(default)]
    pub model_id: String,
    #[serde(default)]
    pub display_name: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub session_id: Option<String>,
    #[serde(default)]
    pub last_seen_seq: u64,
    #[serde(default)]
    pub muted: bool,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct TeamRoomRecord {
    pub room_id: String,
    #[serde(default)]
    pub root_session_id: String,
    #[serde(default)]
    pub title: String,
    #[serde(default)]
    pub mode: TeamRoomMode,
    #[serde(default)]
    pub routing_policy: RoomRoutingPolicy,
    #[serde(default = "default_room_max_auto_rounds")]
    pub max_auto_rounds: u32,
    #[serde(default)]
    pub members: Vec<TeamRoomMember>,
    #[serde(default)]
    pub paused: bool,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub active_speaker_id: Option<String>,
    #[serde(default, alias = "next_message_seq")]
    pub last_seq: u64,
    pub created_at_ms: u64,
    pub updated_at_ms: u64,
}

fn default_room_max_auto_rounds() -> u32 {
    DEFAULT_ROOM_MAX_AUTO_ROUNDS
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct TeamRoomMessage {
    pub message_id: String,
    pub room_id: String,
    #[serde(default, alias = "room_seq")]
    pub seq: u64,
    pub sender_id: String,
    #[serde(default)]
    pub sender_name: String,
    #[serde(default, alias = "sender_kind")]
    pub agent_kind: String,
    #[serde(default)]
    pub model_id: String,
    pub content: String,
    #[serde(default)]
    pub mentions: Vec<String>,
    #[serde(default)]
    pub round_index: u32,
    #[serde(default)]
    pub status: String,
    pub created_at_ms: u64,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct PersistedControlState {
    pub schema_version: u32,
    pub updated_at_ms: u64,
    #[serde(default)]
    pub nodes: BTreeMap<String, TeamNodeRecord>,
    #[serde(default)]
    pub mailbox: Vec<MailboxMessage>,
    #[serde(default)]
    pub pending_wakeups: BTreeMap<String, PendingWakeupBatch>,
    #[serde(default)]
    pub subscriptions: Vec<SubscriptionEdge>,
    #[serde(default)]
    pub tasks: BTreeMap<String, TaskDagNode>,
    #[serde(default)]
    pub room_configs: BTreeMap<String, RoomConfigRecord>,
    #[serde(default)]
    pub room_messages: BTreeMap<String, Vec<RoomMessageRecord>>,
    #[serde(default)]
    pub member_read_cursors: BTreeMap<String, u64>,
    #[serde(default)]
    pub rooms: BTreeMap<String, TeamRoomRecord>,
    #[serde(default)]
    pub group_chat_messages: BTreeMap<String, Vec<TeamRoomMessage>>,
}

impl Default for PersistedControlState {
    fn default() -> Self {
        Self {
            schema_version: SCHEMA_VERSION,
            updated_at_ms: 0,
            nodes: BTreeMap::new(),
            mailbox: Vec::new(),
            pending_wakeups: BTreeMap::new(),
            subscriptions: Vec::new(),
            tasks: BTreeMap::new(),
            room_configs: BTreeMap::new(),
            room_messages: BTreeMap::new(),
            member_read_cursors: BTreeMap::new(),
            rooms: BTreeMap::new(),
            group_chat_messages: BTreeMap::new(),
        }
    }
}

pub fn clip_summary(raw: &str) -> String {
    let trimmed = raw.trim();
    if trimmed.chars().count() <= MAX_SUMMARY_CHARS {
        return trimmed.to_owned();
    }
    let truncated: String = trimmed.chars().take(MAX_SUMMARY_CHARS - 14).collect();
    format!("{} … [truncated]", truncated.trim_end())
}
