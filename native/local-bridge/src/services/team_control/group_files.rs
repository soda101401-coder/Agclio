//! Durable notes shared by a Dot room, under the existing Team Control store.
use super::{TeamControlPlane, err_json, now_ms, ok_json, store::ControlStore};
use axum::{Json, extract::State, http::StatusCode, response::Response};
use serde::{Deserialize, Serialize};
use serde_json::{Value, json};
use std::{
    collections::{BTreeMap, HashSet},
    io,
    path::Path,
};

const MAX_FILES: usize = 20;
const MAX_ANNOUNCEMENT_UNITS: usize = 2_000;
const MAX_GROUP_NAME_UNITS: usize = 28;
const MAX_OWNER_NICKNAME_UNITS: usize = 24;
const MAX_AVATAR_EMOJI_UNITS: usize = 64;
const MAX_PINNED_MESSAGES: usize = 12;
const MAX_PINNED_CONTENT_UNITS: usize = 320;
const GROUP_ROOM: &str = "dot-stream-group";

#[derive(Clone, Deserialize, Serialize)]
#[serde(rename_all = "camelCase")]
pub(super) struct GroupFile {
    id: String,
    title: String,
    #[serde(default)]
    content: String,
    #[serde(default)]
    updated_at_ms: u64,
}

#[derive(Clone, Deserialize, Serialize)]
#[serde(rename_all = "camelCase")]
pub(super) struct PinnedMessage {
    id: String,
    source_message_id: String,
    #[serde(default)]
    sender_name: String,
    #[serde(default)]
    content: String,
    #[serde(default)]
    pinned_at_ms: u64,
}

#[derive(Default, Deserialize, Serialize)]
#[serde(rename_all = "camelCase")]
struct RoomData {
    files: Vec<GroupFile>,
    announcement: String,
    announcement_updated_at_ms: u64,
    #[serde(default)]
    group_name: String,
    #[serde(default)]
    group_avatar_emoji: String,
    #[serde(default)]
    owner_nickname: String,
    #[serde(default)]
    owner_avatar_emoji: String,
    #[serde(default)]
    pinned_messages: Vec<PinnedMessage>,
}

#[derive(Deserialize, Serialize)]
#[serde(untagged)]
enum StoredRoom {
    Shared(RoomData),
    NotesOnly(Vec<GroupFile>),
}

#[derive(Deserialize)]
pub(super) struct Request {
    root_session_id: String,
    #[serde(flatten)]
    action: Action,
}

#[derive(Deserialize)]
#[serde(tag = "action", rename_all = "snake_case")]
enum Action {
    List,
    Add { title: String, content: String },
    Remove { id: String },
    SetAnnouncement { text: String },
    SetProfile {
        #[serde(default, alias = "groupName")]
        group_name: String,
        #[serde(default, alias = "groupAvatarEmoji")]
        group_avatar_emoji: String,
        #[serde(default, alias = "ownerNickname")]
        owner_nickname: String,
        #[serde(default, alias = "ownerAvatarEmoji")]
        owner_avatar_emoji: String,
    },
    TogglePin {
        #[serde(alias = "sourceMessageId")]
        source_message_id: String,
        #[serde(default, alias = "senderName")]
        sender_name: String,
        #[serde(default)]
        content: String,
    },
    Unpin { id: String },
}

fn capped(s: &str, max: usize) -> String {
    let mut units = 0;
    s.chars()
        .take_while(|ch| {
            units += ch.len_utf16();
            units <= max
        })
        .collect()
}

fn read_optional_json<T: serde::de::DeserializeOwned>(path: &Path) -> io::Result<Option<T>> {
    match super::store::read_file_nofollow(path) {
        Ok(data) => serde_json::from_str(&data)
            .map(Some)
            .map_err(io::Error::other),
        Err(e) if e.kind() == io::ErrorKind::NotFound => Ok(None),
        Err(e) => Err(e),
    }
}

fn import_legacy(home: &Path) -> io::Result<RoomData> {
    let directory = home.join("team_dot");
    match std::fs::symlink_metadata(&directory) {
        Ok(meta) if meta.is_dir() => {}
        Ok(_) => return Err(io::Error::other("Invalid legacy Dot preferences directory")),
        Err(e) if e.kind() == io::ErrorKind::NotFound => return Ok(RoomData::default()),
        Err(e) => return Err(e),
    }
    let old: Option<Value> = read_optional_json(&directory.join("team_dot_prefs.json"))?;
    let old = old.unwrap_or_default();
    let mut seen = HashSet::new();
    let files = old["groupFiles"].as_array()
        .into_iter()
        .flatten()
        .take(MAX_FILES)
        .filter_map(|value| serde_json::from_value::<GroupFile>(value.clone()).ok())
        .filter_map(|mut file| {
            file.title = capped(&file.title, 80);
            file.content = capped(&file.content, 8_000);
            (!file.title.trim().is_empty()
                && !file.id.trim().is_empty()
                && seen.insert(file.id.clone()))
            .then_some(file)
        })
        .collect();
    let announcement = capped(old["groupAnnouncement"].as_str().unwrap_or("").trim(), MAX_ANNOUNCEMENT_UNITS);
    let announcement_updated_at_ms = if announcement.is_empty() {
        0
    } else {
        old["groupAnnouncementUpdatedAtMs"].as_u64().unwrap_or_default()
    };
    let group_name = capped(old["groupName"].as_str().unwrap_or("").trim(), MAX_GROUP_NAME_UNITS);
    let group_avatar_emoji = capped(old["groupAvatarEmoji"].as_str().unwrap_or("").trim(), MAX_AVATAR_EMOJI_UNITS);
    let owner_nickname = capped(old["ownerNickname"].as_str().unwrap_or("").trim(), MAX_OWNER_NICKNAME_UNITS);
    let owner_avatar_emoji = capped(old["ownerAvatarEmoji"].as_str().unwrap_or("").trim(), MAX_AVATAR_EMOJI_UNITS);
    let mut seen_pins = HashSet::new();
    let pinned_messages = old["pinnedMessages"]
        .as_array()
        .into_iter()
        .flatten()
        .take(MAX_PINNED_MESSAGES)
        .filter_map(|value| serde_json::from_value::<PinnedMessage>(value.clone()).ok())
        .filter_map(|mut pin| {
            pin.id = pin.id.trim().to_owned();
            pin.source_message_id = pin.source_message_id.trim().to_owned();
            pin.sender_name = {
                let s = pin.sender_name.trim();
                if s.is_empty() { "Dot".to_owned() } else { s.to_owned() }
            };
            pin.content = capped(pin.content.trim(), MAX_PINNED_CONTENT_UNITS);
            (!pin.id.is_empty()
                && !pin.source_message_id.is_empty()
                && !pin.content.is_empty()
                && seen_pins.insert(pin.source_message_id.clone()))
            .then_some(pin)
        })
        .collect();
    Ok(RoomData {
        files,
        announcement,
        announcement_updated_at_ms,
        group_name,
        group_avatar_emoji,
        owner_nickname,
        owner_avatar_emoji,
        pinned_messages,
    })
}

/// Called only inside the Dot store's existing home lock after a canonical tombstone.
pub(super) fn delete_room_locked(store: &ControlStore, room_id: &str) -> io::Result<()> {
    let path = store.data_dir().join("group-files.json");
    let mut index: BTreeMap<String, StoredRoom> = read_optional_json(&path)?.unwrap_or_default();
    if index.remove(room_id).is_some() {
        store.write_atomic_locked(&path, &index)?;
    }
    Ok(())
}

fn apply(store: &ControlStore, root: &str, action: Action) -> io::Result<Value> {
    // Use the existing inter-process lock and atomic write path, without cloning
    // or rewriting the graph/mailbox every time somebody edits a note.
    store.with_home_lock(|home| {
        if super::dot_store::room_deleted(home, root)? {
            return Err(io::Error::other("Dot room deleted"));
        }
        let path = store.data_dir().join("group-files.json");
        let mut index: BTreeMap<String, StoredRoom> = read_optional_json(&path)?.unwrap_or_default();
        let (mut changed, mut room) = match index.remove(root) {
            Some(StoredRoom::Shared(room)) => (false, room),
            Some(StoredRoom::NotesOnly(files)) => {
                let mut room = if root == GROUP_ROOM { import_legacy(home)? } else { RoomData::default() };
                room.files = files; // Preserve already-migrated files and empty deletion tombstones.
                (true, room)
            }
            None if root == GROUP_ROOM => (true, import_legacy(home)?),
            None => (false, RoomData::default()),
        };
        let mut created = None;
        let mut pinned_state: Option<bool> = None;
        match action {
            Action::List => {}
            Action::Add { title, content } => {
                let title = capped(title.trim(), 80);
                let content = capped(content.trim(), 8_000);
                if title.is_empty() || content.is_empty() {
                    return Err(io::Error::new(
                        io::ErrorKind::InvalidInput,
                        "Title and content are required",
                    ));
                }
                let updated_at_ms = now_ms();
                let id = (0u64..)
                    .map(|seq| format!("file-{updated_at_ms}-{seq}"))
                    .find(|id| room.files.iter().all(|file| file.id != *id))
                    .expect("finite room file count");
                let file = GroupFile {
                    id,
                    title,
                    content,
                    updated_at_ms,
                };
                room.files.insert(0, file.clone());
                room.files.truncate(MAX_FILES);
                created = Some(file);
                changed = true;
            }
            Action::Remove { id } => {
                let prior = room.files.len();
                room.files.retain(|file| file.id != id);
                changed |= prior != room.files.len();
            }
            Action::SetAnnouncement { text } => {
                room.announcement = capped(text.trim(), MAX_ANNOUNCEMENT_UNITS);
                room.announcement_updated_at_ms = if room.announcement.is_empty() { 0 } else { now_ms() };
                changed = true;
            }
            Action::SetProfile {
                group_name,
                group_avatar_emoji,
                owner_nickname,
                owner_avatar_emoji,
            } => {
                room.group_name = capped(group_name.trim(), MAX_GROUP_NAME_UNITS);
                room.group_avatar_emoji = capped(group_avatar_emoji.trim(), MAX_AVATAR_EMOJI_UNITS);
                room.owner_nickname = capped(owner_nickname.trim(), MAX_OWNER_NICKNAME_UNITS);
                room.owner_avatar_emoji = capped(owner_avatar_emoji.trim(), MAX_AVATAR_EMOJI_UNITS);
                changed = true;
            }
            Action::TogglePin {
                source_message_id,
                sender_name,
                content,
            } => {
                let source_id = source_message_id.trim();
                if source_id.is_empty() {
                    return Err(io::Error::new(
                        io::ErrorKind::InvalidInput,
                        "source_message_id is required",
                    ));
                }
                if let Some(pos) = room
                    .pinned_messages
                    .iter()
                    .position(|pin| pin.source_message_id == source_id)
                {
                    room.pinned_messages.remove(pos);
                    pinned_state = Some(false);
                } else {
                    let pinned_at_ms = now_ms();
                    let id = (0u64..)
                        .map(|seq| format!("pin-{pinned_at_ms}-{seq}"))
                        .find(|id| room.pinned_messages.iter().all(|pin| pin.id != *id))
                        .expect("finite pinned message count");
                    let sender = {
                        let s = sender_name.trim();
                        if s.is_empty() { "Dot".to_owned() } else { s.to_owned() }
                    };
                    room.pinned_messages.insert(
                        0,
                        PinnedMessage {
                            id,
                            source_message_id: source_id.to_owned(),
                            sender_name: sender,
                            content: capped(content.trim(), MAX_PINNED_CONTENT_UNITS),
                            pinned_at_ms,
                        },
                    );
                    room.pinned_messages.truncate(MAX_PINNED_MESSAGES);
                    pinned_state = Some(true);
                }
                changed = true;
            }
            Action::Unpin { id } => {
                let prior = room.pinned_messages.len();
                room.pinned_messages
                    .retain(|pin| pin.id != id && pin.source_message_id != id);
                changed |= prior != room.pinned_messages.len();
            }
        }
        let mut response = serde_json::to_value(&room).map_err(io::Error::other)?;
        response["created"] = json!(created);
        if let Some(p) = pinned_state {
            response["pinned"] = json!(p);
        }
        if changed {
            // Store even empty values; neither old notes nor cleared announcements should be reimported.
            index.insert(root.to_owned(), StoredRoom::Shared(room));
            store.write_atomic_locked(&path, &index)?;
        }
        Ok(response)
    })
}

fn execute(store: &ControlStore, request: Request) -> io::Result<Value> {
    let root = request.root_session_id.trim();
    if root.is_empty() || root.len() > 256 {
        return Err(io::Error::new(io::ErrorKind::InvalidInput, "Invalid group room ID"));
    }
    apply(store, root, request.action)
}

pub(crate) fn run_group_files_tool() -> io::Result<()> {
    super::store::run_local_data_tool(execute)
}

pub(super) async fn handle(
    State(plane): State<TeamControlPlane>,
    Json(request): Json<Request>,
) -> Response {
    match tokio::task::spawn_blocking(move || execute(&plane.store, request)).await {
        Ok(Ok(payload)) => ok_json(payload),
        Ok(Err(e)) if e.kind() == io::ErrorKind::InvalidInput => {
            err_json(StatusCode::BAD_REQUEST, e.to_string())
        }
        Ok(Err(_)) | Err(_) => err_json(
            StatusCode::SERVICE_UNAVAILABLE,
            "Group files are unavailable",
        ),
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn imports_announcement_without_resurrecting_previously_deleted_files_and_keeps_clear() {
        let d = tempfile::tempdir().unwrap();
        let home = d.path();
        std::fs::create_dir(home.join("team_dot")).unwrap();
        std::fs::write(home.join("team_dot/team_dot_prefs.json"),
            r#"{"groupAnnouncement":"  当前项目规则  ","groupAnnouncementUpdatedAtMs":42,
            "groupFiles":[{"id":"old","title":"旧资料","content":"删除过"}]}"#).unwrap();
        let store = ControlStore::new(home);
        std::fs::create_dir_all(store.data_dir()).unwrap();
        std::fs::write(store.data_dir().join("group-files.json"), r#"{"dot-stream-group":[]}"#).unwrap();
        let room = apply(&store, GROUP_ROOM, Action::List).unwrap();
        assert_eq!(room["files"], json!([]));
        assert_eq!(room["announcement"], "当前项目规则");
        assert_eq!(room["announcementUpdatedAtMs"], 42);
        assert_eq!(apply(&store, "other", Action::List).unwrap()["announcement"], "");
        let saved = apply(&store, GROUP_ROOM, Action::SetAnnouncement { text: "🙂".repeat(2_200) }).unwrap();
        assert_eq!(saved["announcement"].as_str().unwrap().encode_utf16().count(), MAX_ANNOUNCEMENT_UNITS);
        assert!(saved["announcementUpdatedAtMs"].as_u64().unwrap() > 0);
        let cleared = apply(&store, GROUP_ROOM, Action::SetAnnouncement { text: "  ".into() }).unwrap();
        assert_eq!(cleared["announcement"], "");
        assert_eq!(cleared["announcementUpdatedAtMs"], 0);
        let reopened = apply(&ControlStore::new(home), GROUP_ROOM, Action::List).unwrap();
        assert_eq!(reopened["announcement"], "");
        assert_eq!(reopened["files"], json!([]));
    }

    #[test]
    fn migrates_once_and_does_not_resurrect_removed_notes_or_cross_rooms() {
        let tmp = tempfile::tempdir().unwrap();
        let home = tmp.path();
        std::fs::create_dir(home.join("team_dot")).unwrap();
        std::fs::write(home.join("team_dot/team_dot_prefs.json"), r#"{"groupFiles":[{"id":"file-original","title":"说明","content":"旧资料","updatedAtMs":17}]}"#).unwrap();
        let store = ControlStore::new(home);
        assert_eq!(
            apply(&store, "other", Action::List).unwrap()["files"],
            json!([])
        );
        assert_eq!(
            apply(&store, GROUP_ROOM, Action::List).unwrap()["files"][0]["updatedAtMs"],
            17
        );
        let removed = apply(
            &store,
            GROUP_ROOM,
            Action::Remove {
                id: "file-original".into(),
            },
        )
        .unwrap();
        assert_eq!(removed["files"], json!([]));
        assert_eq!(
            apply(&ControlStore::new(home), GROUP_ROOM, Action::List).unwrap()["files"],
            json!([])
        );
    }

    #[test]
    fn persists_added_notes_rejects_empty_input_and_keeps_room_order_and_limits() {
        let tmp = tempfile::tempdir().unwrap();
        let store = ControlStore::new(tmp.path());
        let add = |title: String| Action::Add {
            title,
            content: " note ".into(),
        };
        assert!(apply(&store, "room", add(" ".into())).is_err());
        let mut ids = HashSet::new();
        for i in 0..=MAX_FILES {
            let result = apply(&store, "room", add(format!(" {i}{}", "🙂".repeat(100)))).unwrap();
            let created = &result["created"];
            assert_eq!(created["content"], "note");
            assert!(created["title"].as_str().unwrap().encode_utf16().count() <= 80);
            assert!(ids.insert(created["id"].as_str().unwrap().to_owned()));
        }
        let result = apply(&ControlStore::new(tmp.path()), "room", Action::List).unwrap();
        assert_eq!(result["files"].as_array().unwrap().len(), MAX_FILES);
        assert!(
            result["files"][0]["title"]
                .as_str()
                .unwrap()
                .starts_with("20")
        );
        assert_eq!(
            apply(&store, GROUP_ROOM, Action::List).unwrap()["files"],
            json!([])
        );
    }

    #[test]
    fn corrupt_store_is_not_replaced_by_a_new_edit() {
        let tmp = tempfile::tempdir().unwrap();
        let store = ControlStore::new(tmp.path());
        std::fs::create_dir_all(store.data_dir()).unwrap();
        let path = store.data_dir().join("group-files.json");
        std::fs::write(&path, "broken").unwrap();
        assert!(apply(&store, "room", Action::Remove { id: "x".into() }).is_err());
        assert_eq!(std::fs::read_to_string(path).unwrap(), "broken");
    }

    #[test]
    fn persists_group_profile_and_pinned_messages_with_legacy_import() {
        let tmp = tempfile::tempdir().unwrap();
        let home = tmp.path();
        std::fs::create_dir(home.join("team_dot")).unwrap();
        std::fs::write(
            home.join("team_dot/team_dot_prefs.json"),
            r#"{"groupName":"Legacy Squad","groupAvatarEmoji":"🚀","ownerNickname":"Alex","ownerAvatarEmoji":"🧑‍💻","pinnedMessages":[{"id":"pin-1","sourceMessageId":"msg-1","senderName":"Dot","content":"Remember this","pinnedAtMs":99}]}"#,
        )
        .unwrap();
        let store = ControlStore::new(home);
        let initial = apply(&store, GROUP_ROOM, Action::List).unwrap();
        assert_eq!(initial["groupName"], "Legacy Squad");
        assert_eq!(initial["ownerNickname"], "Alex");
        assert_eq!(initial["pinnedMessages"].as_array().unwrap().len(), 1);

        let updated = apply(
            &store,
            GROUP_ROOM,
            Action::SetProfile {
                group_name: "Core Team".into(),
                group_avatar_emoji: "🔥".into(),
                owner_nickname: "Soda".into(),
                owner_avatar_emoji: "✨".into(),
            },
        )
        .unwrap();
        assert_eq!(updated["groupName"], "Core Team");
        assert_eq!(updated["ownerNickname"], "Soda");

        let pinned = apply(
            &store,
            GROUP_ROOM,
            Action::TogglePin {
                source_message_id: "msg-2".into(),
                sender_name: "Claude".into(),
                content: "Ship it".into(),
            },
        )
        .unwrap();
        assert_eq!(pinned["pinned"], true);
        assert_eq!(pinned["pinnedMessages"].as_array().unwrap().len(), 2);

        let unpinned = apply(
            &store,
            GROUP_ROOM,
            Action::TogglePin {
                source_message_id: "msg-2".into(),
                sender_name: "Claude".into(),
                content: "Ship it".into(),
            },
        )
        .unwrap();
        assert_eq!(unpinned["pinned"], false);
        assert_eq!(unpinned["pinnedMessages"].as_array().unwrap().len(), 1);

        let after_unpin = apply(&store, GROUP_ROOM, Action::Unpin { id: "pin-1".into() }).unwrap();
        assert_eq!(after_unpin["pinnedMessages"].as_array().unwrap().len(), 0);
    }
}
