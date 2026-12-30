//! Public Dot room prompt projection. Runs inside the existing local Team Control bridge.

use axum::{Json, extract::State, response::Response};
use regex::Regex;
use serde::{Deserialize, Serialize};
use serde_json::json;
use std::sync::LazyLock;

const GROUP_ITEMS: usize = 8;
const GROUP_BUDGET: usize = 8_000;
const LINE_LIMIT: usize = 2_000;
const SOLO_ITEMS: usize = 12;
const SOLO_BUDGET: usize = 4_000;
static COMPLEX: LazyLock<Regex> = LazyLock::new(|| Regex::new(
    r"(?i)(```|\.(kt|java|rs|ts|tsx|js|py|go|cpp|gradle|toml|yaml|yml|json)\b|\b(refactor|architect|architecture|debug|compile|build|crash|exception|stacktrace|migration|benchmark|optimize|implement|patch|diff)\b|重构|架构|排查|调试|编译|构建|报错|崩溃|异常|迁移|优化|实现|改代码|写代码|修\s*bug)"
).unwrap());
static SNIPPET_SPACES: LazyLock<Regex> = LazyLock::new(|| Regex::new(r"[ \t\n\r\x0b\x0c]+").unwrap());

#[derive(Deserialize)]
#[serde(rename_all = "snake_case")]
pub(super) enum Kind { User, Peer, Topic }

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
pub(super) struct Quote {
    sender: String,
    snippet: String,
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
pub(super) struct Bubble {
    id: String,
    kind: Kind,
    #[serde(default)]
    text: String,
    sender: Option<String>,
    handle: Option<String>,
    quote: Option<Quote>,
    #[serde(default)]
    has_attachments: bool,
    #[serde(default)]
    solo_context_receipt: Option<SoloReceipt>,
}

/// Rust context decision persisted with the confirmed native reply in the existing Dot journal.
#[derive(Clone, Debug, Deserialize, Serialize)]
#[serde(rename_all = "camelCase")]
struct SoloReceipt {
    room_id: String,
    topic_id: String,
    trigger_id: String,
    complex: bool,
    turn_count: u32,
    #[serde(default)]
    native_session_id: String,
    #[serde(default)]
    completed_at_ms: i64,
}

#[derive(Deserialize)]
#[serde(tag = "mode", rename_all = "snake_case", rename_all_fields = "camelCase")]
pub(super) enum Request {
    Group {
        transcript: Vec<Bubble>,
        trigger: Bubble,
        announcement: String,
        owner: String,
        peers: String,
        shared: String,
        #[serde(default = "default_pure_chat")]
        pure_chat: bool,
        autonomous: bool,
        relay: bool,
        public_discussion: bool,
        allow_silent_pass: bool,
        task_owner: bool,
        #[serde(default)]
        delivery_only: bool,
        #[serde(default)]
        peer_follow_up: bool,
    },
    Solo {
        transcript: Vec<Bubble>,
        trigger_id: String,
        text: String,
        room_id: String,
        topic_id: String,
        root_ids: Vec<String>,
        now_ms: i64,
        check_rotation: bool,
        manual_effort: String,
    },
}

fn default_pure_chat() -> bool { true }

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct Reference<'a> {
    key: String,
    message_id: &'a str,
    sender: &'a str,
    snippet: String,
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct GroupContext<'a> {
    room_prompt: String,
    effort: &'static str,
    refs: Vec<Reference<'a>>,
    published_texts: Vec<&'a str>,
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct SoloContext<'a> {
    history: String,
    effort: &'a str,
    complex: bool,
    receipt: SoloReceipt,
}

pub(super) async fn handle(State(plane): State<super::TeamControlPlane>, Json(request): Json<Request>) -> Response {
    match &request {
        Request::Group { .. } => super::ok_json(json!({ "context": group_context(&request) })),
        Request::Solo { root_ids, .. } => {
            let active = {
                let inner = plane.inner.lock().unwrap_or_else(|e| e.into_inner());
                inner.state.nodes.values().any(|node| node.parent_session_id.is_some() &&
                    root_ids.contains(&node.root_session_id) && node.status.is_active())
            };
            super::ok_json(json!({ "context": solo_context(&request, active) }))
        },
    }
}

fn units(s: &str) -> usize { s.encode_utf16().count() }

fn head(s: &str, limit: usize) -> &str {
    let mut remaining = limit;
    let mut end = 0;
    for (pos, c) in s.char_indices() {
        let Some(next) = remaining.checked_sub(c.len_utf16()) else { break };
        remaining = next;
        end = pos + c.len_utf8();
    }
    &s[..end]
}

fn tail(s: &str, limit: usize) -> &str {
    let mut remaining = limit;
    let mut start = s.len();
    for (pos, c) in s.char_indices().rev() {
        let Some(next) = remaining.checked_sub(c.len_utf16()) else { break };
        remaining = next;
        start = pos;
    }
    &s[start..]
}

fn topic_and_trigger<'a>(transcript: &'a [Bubble], id: &str) -> (&'a [Bubble], usize) {
    let topic = transcript.iter().rposition(|row| matches!(row.kind, Kind::Topic))
        .map_or(transcript, |pos| &transcript[pos + 1..]);
    let trigger = topic.iter().position(|row| row.id == id).unwrap_or(topic.len());
    (topic, trigger)
}

fn is_complex(text: &str) -> bool {
    let text = text.trim();
    units(text) >= 280 || COMPLEX.is_match(text)
}

fn quoted(row: &Bubble, join: &str, text: &str) -> String {
    match &row.quote {
        Some(quote) => format!("[Replying to {}: \"{}\"]{join}{text}", quote.sender, quote.snippet),
        None => text.to_owned(),
    }
}

fn clip(text: &str) -> String {
    let text = text.trim();
    if units(text) <= LINE_LIMIT { return text.to_owned(); }
    let start = head(text, 1300).trim_end();
    let end = tail(text, 500).trim_start();
    let omitted = units(text) - units(start) - units(end);
    format!("{start}\n[...{omitted} chars omitted...]\n{end}")
}

fn group_context(request: &Request) -> GroupContext<'_> {
    let Request::Group { transcript, trigger, announcement, owner, peers, shared,
        pure_chat, autonomous, relay, public_discussion, allow_silent_pass, task_owner, delivery_only, peer_follow_up } = request else { unreachable!() };
    let (topic, trigger_index) = topic_and_trigger(transcript, &trigger.id);
    let complex = is_complex(&trigger.text) || topic[..trigger_index].iter()
        .any(|row| matches!(row.kind, Kind::User) && is_complex(&row.text));
    let owner = if owner.trim().is_empty() { "User" } else { owner.trim() };
    let recent: Vec<_> = topic.iter().enumerate().rev().filter_map(|(index, row)| match row.kind {
        Kind::User if index < trigger_index && (!row.text.trim().is_empty() || row.has_attachments) => Some(row),
        Kind::Peer if !row.text.trim().is_empty() => Some(row),
        _ => None,
    }).take(GROUP_ITEMS).collect();

    let mut transcript_lines = Vec::new();
    let mut remaining = GROUP_BUDGET;
    for row in &recent {
        let sender = match row.kind {
            Kind::User => owner,
            _ => row.sender.as_deref().filter(|sender| !sender.trim().is_empty()).unwrap_or("Dot"),
        };
        let text = clip(&quoted(row, "\n", &row.text));
        if text.is_empty() { continue; }
        let overhead = units(sender) + 12;
        let Some(available) = remaining.checked_sub(overhead).filter(|limit| *limit > 0) else { break };
        let fitted = if units(&text) > available { format!("…{}", tail(&text, available - 1)) } else { text };
        remaining -= overhead + units(&fitted);
        transcript_lines.push((row, sender, fitted));
    }

    let mode = if *pure_chat {
        "[Current room mode: PURE_CHAT]\nDo not execute tasks or call tools in this mode. Discuss, answer or explain in chat; the current mode supersedes earlier app session modes.\n\n"
    } else {
        "[Current room mode: WORK]\nEarlier messages are conversation history, not a statement of current session capabilities. For the user's current task, perform the authorized work using available native tools, using its native starting directory and respecting actual provider permissions. Do not merely claim to act or assert a previous chat-only limitation. For ordinary discussion, reply normally without unnecessary tool calls; report actual results or a concrete blocker. Respect the user's instructions and native approval requirements.\n\n"
    };
    let mut room_prompt = String::from(mode);
    if !*pure_chat && crate::bootstrap::android().is_some() {
        room_prompt.push_str(&crate::services::workspace_policy::work_layout_hint("the shared user projects root"));
        room_prompt.push_str("\n\n");
    }
    room_prompt.push_str("[Group Announcement / Global Context]\nThis is the current saved announcement. It replaces any earlier group announcement.\n");
    let announcement = announcement.trim();
    room_prompt.push_str(if announcement.is_empty() { "(No active announcement.)" } else { announcement });
    room_prompt.push_str("\n\n");
    if !public_discussion && !shared.is_empty() {
        room_prompt.push_str(shared);
        room_prompt.push_str("\n\n");
    }
    if *public_discussion && !peers.trim().is_empty() {
        room_prompt.push_str(&format!("Other group members: {peers}\n"));
    }
    room_prompt.push_str("Recent group chat for context:\n");

    let mut refs = Vec::new();
    let mut last_sender = None;
    for (index, (row, sender, text)) in transcript_lines.into_iter().rev().enumerate() {
        if *autonomous {
            let short = format!("m{}", index + 1);
            let snippet_text = SNIPPET_SPACES.replace_all(&row.text, " ");
            let snippet = head(snippet_text.trim(), 72);
            if !snippet.trim().is_empty() {
                refs.push(Reference { key: short.clone(), message_id: &row.id, sender, snippet: snippet.to_owned() });
            }
            let label = row.handle.as_deref().filter(|handle| *public_discussion && !handle.trim().is_empty())
                .map_or_else(|| sender.to_owned(), |handle| format!("{sender} @{handle}"));
            room_prompt.push_str(&format!("[#{short}][{label}] {text}\n"));
        } else if last_sender == Some(sender) {
            room_prompt.push_str(&format!("{text}\n"));
        } else {
            room_prompt.push_str(&format!("[{sender}] {text}\n"));
        }
        last_sender = Some(sender);
    }

    room_prompt.push_str(&format!("\n{owner} message for this turn:\n{}\n", quoted(trigger, "\n", &trigger.text)));
    if *delivery_only {
        room_prompt.push_str("You received this user message as a group member; another member was selected to respond first. Read the message and retain the context. You may reply naturally if you have a useful contribution or it calls for your own role. Do not duplicate work assigned to other members. No reply is required; if your provider needs a text response to remain silent, use the existing [PASS] marker.");
    } else if !*pure_chat {
        room_prompt.push_str(if *task_owner {
            "You are the primary member for this turn. Carry out the assigned task within native permissions; coordinate with peers where useful. If the user asks for discussion only, answer normally."
        } else {
            "Handle the part of the task addressed to you within native permissions. Avoid duplicating work already completed or claimed by peers. If your part cannot run, report the actual blocker."
        });
        if *autonomous {
            room_prompt.push_str(" Start with [reply:#mX] when replying to an earlier message.");
        }
        if *allow_silent_pass {
            room_prompt.push_str(" If you have no additional work or useful contribution, reply with ONLY [PASS].");
        }
        if *relay {
            room_prompt.push_str(" Mention the next member when a handoff is needed, otherwise end with [PASS].");
        }
    } else {
        room_prompt.push_str(match (*autonomous, *task_owner, *public_discussion, *allow_silent_pass, *relay) {
            (true, true, _, _, _) => "You're the only member asked about this task. Discuss what is needed without executing it in PURE_CHAT. If it does not fit your role, reply with ONLY [PASS].",
            (_, _, true, true, _) => "Discuss the current idea in the group, not as a work assignment. Treat the listed messages as already published. Only speak to add evidence, a useful correction, a distinct idea, or a reasoned disagreement. If someone already made your point, reply with ONLY [PASS]. Start with [reply:#mX] to reply to a specific message. Use [STOP] only when the whole discussion should end.",
            (_, _, true, false, _) => "Discuss the current idea in the group, not as a work assignment. Treat the listed messages as already published. Answer the person who addressed you without repeating another member's points. Start with [reply:#mX] to reply to a specific message. Use [STOP] only when the whole discussion should end.",
            (true, _, _, true, _) => "Only speak if you have something useful to add (optionally starting with [reply:#mX]); otherwise reply with ONLY [PASS].",
            (true, _, _, _, _) => "Reply naturally in a concise chat bubble. Start with [reply:#mX] if replying to a specific earlier message.",
            (_, _, _, _, true) => "Reply to this turn in a short chat bubble and build on any answers already given. End with [PASS] if no further peer reply is needed.",
            _ => "Reply to this turn in a short chat bubble and build on any answers already given.",
        });
    }
    if *peer_follow_up {
        room_prompt.push_str("\nThis is a follow-up to the group message already received. Respond to the newer peer contribution or handoff, rather than repeating the original user task or work already performed.");
    }
    let published_texts = if *public_discussion {
        recent.into_iter().filter(|row| matches!(row.kind, Kind::Peer)).map(|row| row.text.trim()).collect()
    } else { Vec::new() };
    GroupContext { room_prompt, effort: if complex { "high" } else { "low" }, refs, published_texts }
}

fn solo_context(request: &Request, has_active_children: bool) -> SoloContext<'_> {
    let Request::Solo { transcript, trigger_id, text, room_id, topic_id, now_ms,
        check_rotation, manual_effort, .. } = request else { unreachable!() };
    let (topic, trigger) = topic_and_trigger(transcript, trigger_id);
    let prior = topic[..trigger].iter().rev().filter(|row| matches!(row.kind, Kind::Peer))
        .filter_map(|row| row.solo_context_receipt.as_ref())
        .find(|state| state.room_id == *room_id && (topic_id.is_empty() || state.topic_id == *topic_id) &&
            !state.native_session_id.is_empty() && state.completed_at_ms > 0 && state.trigger_id != *trigger_id);
    // A very long retained history may have already pruned the original topic divider.
    let topic_id = if topic_id.is_empty() { prior.map_or(topic_id, |state| &state.topic_id) } else { topic_id };
    let last_active_ms = prior.map_or(0, |state| state.completed_at_ms);
    let prior_turns = prior.map_or(0, |state| state.turn_count);
    let sticky_high = prior.is_some_and(|state| state.complex);
    let rotate = *check_rotation && !has_active_children
        && ((last_active_ms > 0 && now_ms.saturating_sub(last_active_ms) >= 45 * 60 * 1000) || prior_turns >= 24);
    let complex = (sticky_high && !rotate) || is_complex(text);
    let effort = if !manual_effort.trim().is_empty() { manual_effort } else if complex { "high" } else { "low" };
    let mut recent: Vec<_> = topic[..trigger].iter().rev()
        .filter(|row| matches!(row.kind, Kind::User | Kind::Peer) && !row.text.trim().is_empty())
        .take(SOLO_ITEMS).collect();
    let mut history = String::new();
    if !recent.is_empty() { history.push_str("\nRecent conversation in this Dot thread:\n"); }
    recent.reverse();
    let mut used = 0;
    for row in recent {
        let text = if matches!(row.kind, Kind::User) {
            format!("User: {}", quoted(row, " ", row.text.trim()))
        } else { format!("Dot: {}", row.text.trim()) };
        used += units(&text);
        if used > SOLO_BUDGET { break; }
        history.push_str(&text);
        history.push('\n');
    }
    SoloContext { history, effort, complex, receipt: SoloReceipt {
        room_id: room_id.clone(), topic_id: topic_id.clone(), trigger_id: trigger_id.clone(), complex,
        turn_count: if rotate { 1 } else { prior_turns.saturating_add(1) },
        native_session_id: String::new(), completed_at_ms: 0,
    } }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn group_uses_current_announcement_and_only_prior_user_or_public_member_replies() {
        let request = serde_json::from_value(json!({
            "mode":"group","announcement":" new announcement ","owner":"Soda","peers":"@a",
            "shared":"not public","autonomous":true,"relay":false,"publicDiscussion":true,"allowSilentPass":true,"taskOwner":false,
            "trigger":{"id":"now","kind":"user","text":"What do you think?"},
            "transcript":[{"id":"old","kind":"user","text":"old topic"},{"id":"divider","kind":"topic"},
                {"id":"before","kind":"user","text":"Prior architecture question"},{"id":"now","kind":"user","text":"What do you think?"},
                {"id":"future","kind":"user","text":"future user message"},
                {"id":"peer","kind":"peer","text":"A useful point","sender":"Sol","handle":"a"}]
        })).unwrap();
        let output = group_context(&request);
        assert!(output.room_prompt.contains("new announcement"));
        assert!(output.room_prompt.contains("[#m2][Sol @a] A useful point"));
        assert!(output.room_prompt.contains("What do you think?"));
        assert_eq!(output.effort, "high");
        for secret in ["old topic","future user message","not public"] {
            assert!(!output.room_prompt.contains(secret));
        }
        assert_eq!(output.refs.last().unwrap().message_id, "peer");
        assert_eq!(output.published_texts, ["A useful point"]);
    }

    #[test]
    fn user_delivery_only_allows_natural_reply_without_duplicating_task() {
        let mut input = json!({
            "mode":"group","pureChat":false,"announcement":"","owner":"Soda","peers":"@directed",
            "shared":"","autonomous":false,"relay":false,"publicDiscussion":false,
            "allowSilentPass":true,"taskOwner":false,"deliveryOnly":true,
            "trigger":{"id":"now","kind":"user","text":"@directed edit my clip"},
            "transcript":[]
        });
        let req = serde_json::from_value(input.clone()).unwrap();
        let prompt = group_context(&req).room_prompt;
        assert!(prompt.contains("@directed edit my clip"));
        assert!(prompt.contains("You may reply naturally"));
        assert!(prompt.contains("No reply is required"));
        assert!(!prompt.contains("Handle the part of the task addressed to you"));
        input["deliveryOnly"] = json!(false);
        input["peerFollowUp"] = json!(true);
        let req = serde_json::from_value(input).unwrap();
        assert!(group_context(&req).room_prompt.contains("rather than repeating the original user task"));
    }

    #[test]
    fn work_profile_is_current_even_when_transcript_was_pure_chat() {
        let mut input = json!({
            "mode":"group","pureChat":false,"announcement":"","owner":"Soda","peers":"@a",
            "shared":"","autonomous":false,"relay":false,"publicDiscussion":false,
            "allowSilentPass":false,"taskOwner":false,
            "trigger":{"id":"now","kind":"user","text":"Generate the file"},
            "transcript":[{"id":"old","kind":"peer","text":"I can only chat","sender":"Sol"}]
        });
        for autonomous in [false, true] {
            input["autonomous"] = json!(autonomous);
            let request = serde_json::from_value(input.clone()).unwrap();
            let work = group_context(&request).room_prompt;
            assert!(work.starts_with("[Current room mode: WORK]"));
            assert!(work.contains("native tools"));
            assert!(work.contains("native starting directory"));
            assert!(work.contains("actual provider permissions"));
            assert!(work.contains("native approval requirements"));
            assert!(!work.contains("within the bound workspace"));
            assert!(work.contains("I can only chat"));
            assert!(work.contains("Generate the file"));
            assert!(!work.contains("Reply to this turn in a short chat bubble"));
        }
        input["pureChat"] = json!(true);
        let request = serde_json::from_value(input).unwrap();
        let chat = group_context(&request).room_prompt;
        assert!(chat.starts_with("[Current room mode: PURE_CHAT]"));
        assert!(chat.contains("Do not execute tasks or call tools"));
    }

    #[test]
    fn unicode_budget_and_quote_keep_original_identity() {
        assert_eq!(head("🍊中国", 3), "🍊中");
        assert_eq!(tail("中国🍊", 3), "国🍊");
        let s = format!("{}tail", "🍊".repeat(1500));
        let clipped = clip(&s);
        assert!(clipped.ends_with("tail"));
        assert!(units(&clipped) < units(&s));
    }

    #[test]
    fn solo_context_ignores_unconfirmed_and_other_topic_receipts() {
        let input = json!({"mode":"solo","transcript":[
            {"id":"other","kind":"peer","text":"old","soloContextReceipt":{"roomId":"other","topicId":"topic","triggerId":"old","complex":true,"turnCount":23,"nativeSessionId":"native","completedAtMs":100}},
            {"id":"wrong-topic","kind":"peer","text":"old","soloContextReceipt":{"roomId":"room","topicId":"old","triggerId":"wrong","complex":true,"turnCount":23,"nativeSessionId":"native","completedAtMs":100}},
            {"id":"pending","kind":"peer","text":"pending","soloContextReceipt":{"roomId":"room","topicId":"topic","triggerId":"pending","complex":true,"turnCount":23}},
            {"id":"now","kind":"user","text":"hello"}],
            "triggerId":"now","text":"hello","roomId":"room","topicId":"topic","rootIds":[],"nowMs":100,
            "checkRotation":true,"manualEffort":""});
        let request = serde_json::from_value(input).unwrap();
        let next = solo_context(&request, false);
        assert!(!next.complex);
        assert_eq!(next.receipt.turn_count, 1);
        assert!(next.receipt.native_session_id.is_empty());
        assert_eq!(next.receipt.completed_at_ms, 0);
    }

    #[test]
    fn solo_sticky_effort_explicit_selection_and_child_safe_reset() {
        let mut input = json!({"mode":"solo","transcript":[
            {"id":"before","kind":"user","text":"before"},
            {"id":"reply","kind":"peer","text":"reply","soloContextReceipt":{"roomId":"room","topicId":"topic","triggerId":"before","complex":true,"turnCount":22,"nativeSessionId":"native","completedAtMs":1}},
            {"id":"now","kind":"user","text":"now"},
            {"id":"after","kind":"peer","text":"after"}],
            "triggerId":"now","text":"hello","roomId":"room","topicId":"topic","rootIds":[],"nowMs":3_000_000,
            "checkRotation":true,"manualEffort":"native-depth"});
        let request = serde_json::from_value(input.clone()).unwrap();
        let active = solo_context(&request, true);
        assert!(active.complex);
        assert_eq!(active.effort, "native-depth");
        assert_eq!(active.receipt.turn_count, 23);
        assert!(active.history.contains("User: before"));
        assert!(!active.history.contains("now") && !active.history.contains("after"));
        input["manualEffort"] = json!("");
        let request = serde_json::from_value(input).unwrap();
        let rotated = solo_context(&request, false);
        assert!(!rotated.complex);
        assert_eq!(rotated.effort, "low");
        assert_eq!(rotated.receipt.turn_count, 1);
    }
}
