use super::{TeamControlPlane, err_json, now_ms, ok_json};
use super::model::{
    DEFAULT_MAX_AUTO_ROUNDS, DEFAULT_ROOM_MAX_AUTO_ROUNDS, GroupRoutingPolicy,
    MAX_ALLOWED_AUTO_ROUNDS, MAX_ROOM_MESSAGES_PER_ROOM, MAX_ROOM_MESSAGES_PER_ROOT,
    RoomConfigRecord, RoomMessageRecord, RoomMessageStatus, RoomMode, RoomRoutingPolicy,
    TeamRoomMember, TeamRoomMessage, TeamRoomMode, TeamRoomRecord, clip_summary,
};
use axum::{Json, extract::State, http::StatusCode, response::Response};
use serde::Deserialize;
use serde_json::json;

#[derive(Debug, Deserialize)]
#[serde(tag = "action", rename_all = "snake_case")]
pub(super) enum RoomAction {
    UpsertConfig {
        root_session_id: String,
        #[serde(default)]
        mode: RoomMode,
        #[serde(default)]
        routing_policy: GroupRoutingPolicy,
        max_auto_rounds: Option<u32>,
        #[serde(default)]
        paused: bool,
        #[serde(default)]
        member_ids: Vec<String>,
    },
    GetConfig {
        root_session_id: String,
    },
    SetPaused {
        root_session_id: String,
        paused: bool,
    },
    PostMessage {
        root_session_id: String,
        message_id: Option<String>,
        sender_id: String,
        #[serde(default)]
        sender_name: String,
        #[serde(default)]
        agent_kind: String,
        #[serde(default)]
        model_id: String,
        #[serde(default)]
        mentions: Vec<String>,
        content: String,
        #[serde(default)]
        round_index: u32,
        #[serde(default)]
        status: RoomMessageStatus,
    },
    ListMessages {
        root_session_id: String,
        #[serde(default)]
        after_seq: u64,
        limit: Option<usize>,
    },
    AdvanceCursor {
        root_session_id: String,
        member_id: String,
        seq: u64,
    },
    GetCursor {
        root_session_id: String,
        member_id: String,
    },
    ClearMessages {
        root_session_id: String,
    },
    UpsertRoom {
        room_id: String,
        #[serde(default)]
        root_session_id: String,
        #[serde(default)]
        title: String,
        #[serde(default)]
        mode: TeamRoomMode,
        #[serde(default)]
        routing_policy: RoomRoutingPolicy,
        #[serde(default)]
        members: Vec<TeamRoomMember>,
        max_auto_rounds: Option<u32>,
        paused: Option<bool>,
    },
    PostRoomMessage {
        room_id: String,
        message_id: Option<String>,
        sender_id: String,
        #[serde(default)]
        sender_name: String,
        #[serde(default, alias = "sender_kind")]
        agent_kind: String,
        #[serde(default)]
        model_id: String,
        content: String,
        #[serde(default)]
        mentions: Vec<String>,
        #[serde(default)]
        round_index: u32,
        #[serde(default)]
        status: String,
    },
    SetRoomSpeaker {
        room_id: String,
        #[serde(alias = "active_speaker_id")]
        speaker_id: Option<String>,
    },
    UpdateRoomMemberCursor {
        room_id: String,
        member_id: String,
        #[serde(default)]
        last_seen_seq: Option<u64>,
        session_id: Option<String>,
        #[serde(default)]
        muted: Option<bool>,
    },
    ClearRoomMessages {
        room_id: String,
    },
    DeleteRoom {
        room_id: String,
    },
}

fn room_cursor_key(root_session_id: &str, member_id: &str) -> String {
    format!("{root_session_id}:{member_id}")
}

pub(super) async fn handle_rooms(
    State(plane): State<TeamControlPlane>,
    Json(req): Json<RoomAction>,
) -> Response {
    let ts = now_ms();
    let mut guard = plane.inner.lock().unwrap_or_else(|e| e.into_inner());
    let inner = &mut *guard;

    match req {
        RoomAction::UpsertConfig {
            root_session_id,
            mode,
            routing_policy,
            max_auto_rounds,
            paused,
            member_ids,
        } => {
            let root = root_session_id.trim().to_owned();
            if root.is_empty() {
                return err_json(StatusCode::BAD_REQUEST, "root_session_id is required");
            }
            let clamped_rounds = max_auto_rounds
                .unwrap_or(DEFAULT_MAX_AUTO_ROUNDS)
                .clamp(1, MAX_ALLOWED_AUTO_ROUNDS);
            let record = RoomConfigRecord {
                root_session_id: root.clone(),
                mode,
                routing_policy,
                max_auto_rounds: clamped_rounds,
                paused,
                member_ids,
                updated_at_ms: ts,
            };
            inner.state.room_configs.insert(root.clone(), record.clone());
            inner.mark_dirty();
            let ev = inner.events.emit(
                "room_config_updated",
                Some(root),
                json!({ "config": record }),
                ts,
                Some(&plane.ws_hub),
            );
            ok_json(json!({
                "epoch": ev.epoch,
                "seq": ev.seq,
                "config": record,
            }))
        }
        RoomAction::GetConfig { root_session_id } => {
            let root = root_session_id.trim();
            if root.is_empty() {
                return err_json(StatusCode::BAD_REQUEST, "root_session_id is required");
            }
            let config = inner
                .state
                .room_configs
                .get(root)
                .cloned()
                .unwrap_or(RoomConfigRecord {
                    root_session_id: root.to_owned(),
                    mode: RoomMode::Supervisor,
                    routing_policy: GroupRoutingPolicy::MentionOnly,
                    max_auto_rounds: DEFAULT_MAX_AUTO_ROUNDS,
                    paused: false,
                    member_ids: Vec::new(),
                    updated_at_ms: 0,
                });
            ok_json(json!({ "config": config }))
        }
        RoomAction::SetPaused {
            root_session_id,
            paused,
        } => {
            let root = root_session_id.trim().to_owned();
            if root.is_empty() {
                return err_json(StatusCode::BAD_REQUEST, "root_session_id is required");
            }
            let entry = inner
                .state
                .room_configs
                .entry(root.clone())
                .or_insert_with(|| RoomConfigRecord {
                    root_session_id: root.clone(),
                    mode: RoomMode::GroupChat,
                    routing_policy: GroupRoutingPolicy::MentionOnly,
                    max_auto_rounds: DEFAULT_MAX_AUTO_ROUNDS,
                    paused,
                    member_ids: Vec::new(),
                    updated_at_ms: ts,
                });
            entry.paused = paused;
            entry.updated_at_ms = ts;
            let snapshot = entry.clone();
            inner.mark_dirty();
            let ev = inner.events.emit(
                "room_config_updated",
                Some(root),
                json!({ "config": snapshot }),
                ts,
                Some(&plane.ws_hub),
            );
            ok_json(json!({
                "epoch": ev.epoch,
                "seq": ev.seq,
                "config": snapshot,
            }))
        }
        RoomAction::PostMessage {
            root_session_id,
            message_id,
            sender_id,
            sender_name,
            agent_kind,
            model_id,
            mentions,
            content,
            round_index,
            status,
        } => {
            let root = root_session_id.trim().to_owned();
            let sender = sender_id.trim().to_owned();
            if root.is_empty() || sender.is_empty() {
                return err_json(
                    StatusCode::BAD_REQUEST,
                    "root_session_id and sender_id are required",
                );
            }
            let bucket = inner.state.room_messages.entry(root.clone()).or_default();
            let next_seq = bucket.last().map(|m| m.seq.saturating_add(1)).unwrap_or(1);
            let msg_id = message_id
                .map(|s| s.trim().to_owned())
                .filter(|s| !s.is_empty())
                .unwrap_or_else(|| format!("rmsg-{next_seq}-{ts}"));
            let record = RoomMessageRecord {
                message_id: msg_id,
                root_session_id: root.clone(),
                seq: next_seq,
                sender_id: sender,
                sender_name,
                agent_kind,
                model_id,
                mentions,
                content,
                round_index,
                status,
                created_at_ms: ts,
            };
            // Upsert by message_id to make retries idempotent without losing monotonic seq order.
            if let Some(existing) = bucket.iter_mut().find(|m| m.message_id == record.message_id) {
                existing.content = record.content.clone();
                existing.status = record.status;
                existing.mentions = record.mentions.clone();
                existing.sender_name = record.sender_name.clone();
                existing.agent_kind = record.agent_kind.clone();
                existing.model_id = record.model_id.clone();
                let updated = existing.clone();
                inner.mark_dirty();
                let ev = inner.events.emit(
                    "room_message_posted",
                    Some(root),
                    json!({ "message": updated }),
                    ts,
                    Some(&plane.ws_hub),
                );
                return ok_json(json!({
                    "epoch": ev.epoch,
                    "seq": ev.seq,
                    "message": updated,
                }));
            }
            bucket.push(record.clone());
            if bucket.len() > MAX_ROOM_MESSAGES_PER_ROOT {
                let overflow = bucket.len() - MAX_ROOM_MESSAGES_PER_ROOT;
                bucket.drain(0..overflow);
            }
            inner.mark_dirty();
            let ev = inner.events.emit(
                "room_message_posted",
                Some(root),
                json!({ "message": record }),
                ts,
                Some(&plane.ws_hub),
            );
            ok_json(json!({
                "epoch": ev.epoch,
                "seq": ev.seq,
                "message": record,
            }))
        }
        RoomAction::ListMessages {
            root_session_id,
            after_seq,
            limit,
        } => {
            let root = root_session_id.trim();
            if root.is_empty() {
                return err_json(StatusCode::BAD_REQUEST, "root_session_id is required");
            }
            let cap = limit.unwrap_or(MAX_ROOM_MESSAGES_PER_ROOT).min(MAX_ROOM_MESSAGES_PER_ROOT);
            let msgs: Vec<RoomMessageRecord> = inner
                .state
                .room_messages
                .get(root)
                .map(|list| {
                    list.iter()
                        .filter(|m| m.seq > after_seq)
                        .take(cap)
                        .cloned()
                        .collect()
                })
                .unwrap_or_default();
            ok_json(json!({ "messages": msgs }))
        }
        RoomAction::AdvanceCursor {
            root_session_id,
            member_id,
            seq,
        } => {
            let root = root_session_id.trim();
            let member = member_id.trim();
            if root.is_empty() || member.is_empty() {
                return err_json(
                    StatusCode::BAD_REQUEST,
                    "root_session_id and member_id are required",
                );
            }
            let key = room_cursor_key(root, member);
            let entry = inner.state.member_read_cursors.entry(key).or_insert(0);
            if seq > *entry {
                *entry = seq;
            }
            let effective_seq = *entry;
            inner.mark_dirty();
            let ev = inner.events.emit(
                "room_cursor_advanced",
                Some(root.to_owned()),
                json!({ "member_id": member, "cursor_seq": effective_seq }),
                ts,
                Some(&plane.ws_hub),
            );
            ok_json(json!({
                "epoch": ev.epoch,
                "seq": ev.seq,
                "cursor_seq": effective_seq,
            }))
        }
        RoomAction::GetCursor {
            root_session_id,
            member_id,
        } => {
            let root = root_session_id.trim();
            let member = member_id.trim();
            if root.is_empty() || member.is_empty() {
                return err_json(
                    StatusCode::BAD_REQUEST,
                    "root_session_id and member_id are required",
                );
            }
            let cursor_seq = inner
                .state
                .member_read_cursors
                .get(&room_cursor_key(root, member))
                .copied()
                .unwrap_or(0);
            ok_json(json!({ "cursor_seq": cursor_seq }))
        }
        RoomAction::ClearMessages { root_session_id } => {
            let root = root_session_id.trim();
            if root.is_empty() {
                return err_json(StatusCode::BAD_REQUEST, "root_session_id is required");
            }
            inner.state.room_messages.remove(root);
            let prefix = format!("{root}:");
            inner
                .state
                .member_read_cursors
                .retain(|k, _| !k.starts_with(&prefix));
            inner.mark_dirty();
            let ev = inner.events.emit(
                "room_messages_cleared",
                Some(root.to_owned()),
                json!({ "root_session_id": root }),
                ts,
                Some(&plane.ws_hub),
            );
            ok_json(json!({
                "epoch": ev.epoch,
                "seq": ev.seq,
                "cleared": true,
            }))
        }
        RoomAction::UpsertRoom {
            room_id,
            root_session_id,
            title,
            mode,
            routing_policy,
            members,
            max_auto_rounds,
            paused,
        } => {
            if room_id.trim().is_empty() || root_session_id.trim().is_empty() {
                return err_json(
                    StatusCode::BAD_REQUEST,
                    "room_id and root_session_id are required",
                );
            }
            let existing = inner.state.rooms.get(&room_id).cloned();
            let resolved_members = if members.is_empty() {
                existing.as_ref().map(|e| e.members.clone()).unwrap_or_default()
            } else {
                let prev_by_id: std::collections::HashMap<String, TeamRoomMember> = existing
                    .as_ref()
                    .map(|e| e.members.iter().cloned().map(|m| (m.member_id.clone(), m)).collect())
                    .unwrap_or_default();
                members
                    .into_iter()
                    .map(|mut m| {
                        if let Some(prev) = prev_by_id.get(&m.member_id) {
                            if m.last_seen_seq == 0 {
                                m.last_seen_seq = prev.last_seen_seq;
                            }
                            if m.session_id.is_none() {
                                m.session_id = prev.session_id.clone();
                            }
                        }
                        m
                    })
                    .collect()
            };
            let resolved_root_session_id = if root_session_id.trim().is_empty() {
                existing
                    .as_ref()
                    .map(|e| e.root_session_id.clone())
                    .filter(|s| !s.trim().is_empty())
                    .unwrap_or_else(|| room_id.clone())
            } else {
                root_session_id
            };
            let record = TeamRoomRecord {
                room_id: room_id.clone(),
                root_session_id: resolved_root_session_id.clone(),
                title: if title.trim().is_empty() {
                    existing.as_ref().map(|e| e.title.clone()).unwrap_or_else(|| room_id.clone())
                } else {
                    title
                },
                mode,
                routing_policy,
                members: resolved_members,
                max_auto_rounds: max_auto_rounds
                    .or_else(|| existing.as_ref().map(|e| e.max_auto_rounds))
                    .unwrap_or(DEFAULT_ROOM_MAX_AUTO_ROUNDS)
                    .clamp(1, 32),
                paused: paused.unwrap_or_else(|| existing.as_ref().map(|e| e.paused).unwrap_or(false)),
                active_speaker_id: existing.as_ref().and_then(|e| e.active_speaker_id.clone()),
                last_seq: existing.as_ref().map(|e| e.last_seq).unwrap_or(0),
                created_at_ms: existing.as_ref().map(|e| e.created_at_ms).unwrap_or(ts),
                updated_at_ms: ts,
            };
            inner.state.rooms.insert(room_id.clone(), record.clone());
            inner.mark_dirty();
            let ev = inner.events.emit(
                "room_updated",
                Some(resolved_root_session_id),
                json!({ "room": record }),
                ts,
                Some(&plane.ws_hub),
            );
            ok_json(json!({
                "epoch": ev.epoch,
                "seq": ev.seq,
                "room": record,
            }))
        }

        RoomAction::PostRoomMessage {
            room_id,
            message_id,
            sender_id,
            sender_name,
            agent_kind,
            model_id,
            content,
            mentions,
            round_index,
            status,
        } => {
            if room_id.trim().is_empty() || sender_id.trim().is_empty() {
                return err_json(
                    StatusCode::BAD_REQUEST,
                    "room_id and sender_id are required",
                );
            }
            let Some(room) = inner.state.rooms.get_mut(&room_id) else {
                return err_json(StatusCode::NOT_FOUND, format!("Room not found: {room_id}"));
            };
            room.last_seq = room.last_seq.saturating_add(1);
            let msg_seq = room.last_seq;
            room.updated_at_ms = ts;
            let root_session_id = room.root_session_id.clone();

            let msg = TeamRoomMessage {
                message_id: message_id
                    .filter(|id| !id.trim().is_empty())
                    .unwrap_or_else(|| format!("rmsg-{ts}-{msg_seq}")),
                room_id: room_id.clone(),
                seq: msg_seq,
                sender_id,
                sender_name,
                agent_kind,
                model_id,
                content: clip_summary(&content),
                mentions,
                round_index,
                status: if status.trim().is_empty() {
                    "COMPLETED".to_owned()
                } else {
                    status
                },
                created_at_ms: ts,
            };
            let entry = inner.state.group_chat_messages.entry(room_id.clone()).or_default();
            entry.push(msg.clone());
            if entry.len() > MAX_ROOM_MESSAGES_PER_ROOM {
                let excess = entry.len() - MAX_ROOM_MESSAGES_PER_ROOM;
                entry.drain(0..excess);
            }
            inner.mark_dirty();
            let ev = inner.events.emit(
                "room_message_posted",
                Some(root_session_id),
                json!({ "room_id": room_id, "message": msg }),
                ts,
                Some(&plane.ws_hub),
            );
            ok_json(json!({
                "epoch": ev.epoch,
                "seq": ev.seq,
                "message": msg,
            }))
        }

        RoomAction::SetRoomSpeaker { room_id, speaker_id } => {
            let Some(room) = inner.state.rooms.get_mut(&room_id) else {
                return err_json(StatusCode::NOT_FOUND, format!("Room not found: {room_id}"));
            };
            room.active_speaker_id = speaker_id.filter(|s| !s.trim().is_empty());
            room.updated_at_ms = ts;
            let updated = room.clone();
            inner.mark_dirty();
            let ev = inner.events.emit(
                "room_updated",
                Some(updated.root_session_id.clone()),
                json!({ "room": updated }),
                ts,
                Some(&plane.ws_hub),
            );
            ok_json(json!({
                "epoch": ev.epoch,
                "seq": ev.seq,
                "room": updated,
            }))
        }

        RoomAction::UpdateRoomMemberCursor {
            room_id,
            member_id,
            last_seen_seq,
            session_id,
            muted,
        } => {
            let Some(room) = inner.state.rooms.get_mut(&room_id) else {
                return err_json(StatusCode::NOT_FOUND, format!("Room not found: {room_id}"));
            };
            let Some(member) = room.members.iter_mut().find(|m| m.member_id == member_id) else {
                return err_json(
                    StatusCode::NOT_FOUND,
                    format!("Member not found in room {room_id}: {member_id}"),
                );
            };
            if let Some(seq) = last_seen_seq {
                member.last_seen_seq = member.last_seen_seq.max(seq);
            }
            if let Some(sid) = session_id {
                member.session_id = if sid.trim().is_empty() { None } else { Some(sid) };
            }
            if let Some(is_muted) = muted {
                member.muted = is_muted;
            }
            room.updated_at_ms = ts;
            let updated = room.clone();
            inner.mark_dirty();
            ok_json(json!({
                "ok": true,
                "room": updated,
            }))
        }

        RoomAction::ClearRoomMessages { room_id } => {
            let Some(room) = inner.state.rooms.get_mut(&room_id) else {
                return err_json(StatusCode::NOT_FOUND, format!("Room not found: {room_id}"));
            };
            room.last_seq = 0;
            room.active_speaker_id = None;
            for member in &mut room.members {
                member.last_seen_seq = 0;
                member.session_id = None;
            }
            room.updated_at_ms = ts;
            let updated = room.clone();
            inner.state.group_chat_messages.remove(&room_id);
            inner.mark_dirty();
            let ev = inner.events.emit(
                "room_updated",
                Some(updated.root_session_id.clone()),
                json!({ "room": updated }),
                ts,
                Some(&plane.ws_hub),
            );
            ok_json(json!({
                "epoch": ev.epoch,
                "seq": ev.seq,
                "room": updated,
            }))
        }

        RoomAction::DeleteRoom { room_id } => {
            let Some(removed) = inner.state.rooms.remove(&room_id) else {
                return err_json(StatusCode::NOT_FOUND, format!("Room not found: {room_id}"));
            };
            inner.state.group_chat_messages.remove(&room_id);
            inner.mark_dirty();
            let ev = inner.events.emit(
                "room_deleted",
                Some(removed.root_session_id),
                json!({ "room_id": room_id }),
                ts,
                Some(&plane.ws_hub),
            );
            ok_json(json!({
                "epoch": ev.epoch,
                "seq": ev.seq,
                "deleted": true,
            }))
        }
    }
}
