//! Public Dot room prompt projection. Runs inside the existing local Team Control bridge.

use axum::{Json, extract::State, response::Response};
use regex::Regex;
use serde::{Deserialize, Serialize};
use serde_json::json;
use sha2::{Digest, Sha256};
use std::{collections::HashSet, sync::LazyLock};

const GROUP_BUDGET: usize = 8_000;
const LINE_LIMIT: usize = 2_000;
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

/// Snapshot of the member from the claimed room roster, not its model ID
/// or a new permission policy. The host sends this on warm and cold turns.
#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
pub(super) struct CurrentMemberRole {
    name: String,
    handle: String,
    role_title: String,
    persona: String,
    #[serde(default)]
    activity: String,
    #[serde(default)]
    mention_only: bool,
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
        member_role: Option<CurrentMemberRole>,
        #[serde(default)]
        chat_style: Option<String>,
        #[serde(default)]
        discussion_pace: Option<String>,
        #[serde(default)]
        responsible_members: String,
        #[serde(default)]
        handed_off_work: String,
        #[serde(default)]
        delivery_only: bool,
        #[serde(default)]
        peer_follow_up: bool,
        #[serde(default)]
        confirmed_history_keys: HashSet<String>,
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
    history_spans: Vec<HistorySpan>,
    trigger_key: String,
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct HistorySpan {
    key: String,
    full_key: String,
    start: usize,
    end: usize,
}

// Stable over the display label/index of a row, but a changed message or quote is new evidence.
fn reference_key(id: &str) -> String {
    // References survive history-window changes and omitted already-delivered rows.
    // Never reuse an ordinal for a different message in an ongoing native context.
    format!("m{}", &format!("{:x}", Sha256::digest(id.as_bytes()))[..22])
}

fn delivery_key(row: &Bubble) -> String {
    let quote = row.quote.as_ref().map(|q| (&q.sender, &q.snippet));
    let content = json!([row.id, row.text, row.sender, quote]);
    format!("{:x}", Sha256::digest(content.to_string().as_bytes()))
}

// Same public text identity used by history projection and peer delivery receipts.
pub(super) fn public_peer_delivery_key(message: &serde_json::Value) -> Option<String> {
    let id = message["id"].as_str()?;
    let text = message["text"].as_str()?;
    let sender = message["senderName"].as_str();
    let quote = message.get("replyTo").map(|q| Some((q["senderName"].as_str()?, q["snippet"].as_str()?))).unwrap_or(None);
    let content = json!([id,text,sender,quote]);
    Some(format!("{:x}",Sha256::digest(content.to_string().as_bytes())))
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
        Request::Group { confirmed_history_keys, .. } => {
            let mut context = json!(group_context(&request));
            // Return the full bounded context for a new/rotated owner and the
            // incremental sibling for the exact already-confirmed native owner.
            // Both share one Rust projection request, no extra bridge round trip.
            if !confirmed_history_keys.is_empty() {
                context["incremental"] = json!(group_context_filtered(&request, confirmed_history_keys));
            }
            super::ok_json(json!({ "context": context }))
        },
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

// The public room has many more agent bubbles than user messages. Reserve the first
// user request, newest prior user correction and newest peer outcome before filling
// from the remaining user messages, then peer evidence. Preserve chronological order.
fn select_history<'a>(
    rows: Vec<(usize, &'a Bubble)>,
    budget: usize,
    prefix: impl Fn(&Bubble) -> String,
    quote_join: &str,
    already_delivered: impl Fn(&Bubble, &str) -> bool,
) -> Vec<(usize, &'a Bubble, String, String)> {
    let first_user = rows.iter().position(|(_, row)| matches!(row.kind, Kind::User));
    let last_user = rows.iter().rposition(|(_, row)| matches!(row.kind, Kind::User));
    let last_peer = rows.iter().rposition(|(_, row)| matches!(row.kind, Kind::Peer));
    let mut priority = [first_user, last_user, last_peer].into_iter().flatten().collect::<Vec<_>>();
    priority.extend((0..rows.len()).rev().filter(|&i| matches!(rows[i].1.kind, Kind::User)));
    priority.extend((0..rows.len()).rev().filter(|&i| matches!(rows[i].1.kind, Kind::Peer)));
    let mut visited = std::collections::HashSet::new();
    let mut selected = Vec::new();
    let mut remaining = budget;
    for index in priority {
        if remaining < 3 { break; }
        if !visited.insert(index) { continue; }
        let (position, row) = rows[index];
        let text = clip(&quoted(row, quote_join, &row.text));
        if text.is_empty() { continue; }
        let prefix = prefix(row);
        let overhead = units(&prefix) + 1; // newline
        let Some(available) = remaining.checked_sub(overhead).filter(|limit| *limit > 0) else { continue; };
        let fitted = if units(&text) > available { format!("…{}", tail(&text, available - 1)) } else { text };
        // A previously delivered budget-limited excerpt does not consume
        // this turn's budget. A larger/different excerpt remains new evidence.
        if already_delivered(row, &fitted) { continue; }
        remaining -= overhead + units(&fitted);
        selected.push((position, row, prefix, fitted));
    }
    selected.sort_by_key(|(position, ..)| *position);
    selected
}

fn group_context(request: &Request) -> GroupContext<'_> {
    group_context_filtered(request, &HashSet::new())
}

fn rendered_delivery_key(full_key: &str, row: &Bubble, text: &str) -> String {
    if text == quoted(row, "\n", &row.text).trim() { full_key.to_owned() }
    else { format!("{full_key}:{:x}", Sha256::digest(text.as_bytes())) }
}

fn append_current_member_role(prompt: &mut String, role: Option<&CurrentMemberRole>, pure_chat: bool) {
    let Some(role)=role else{return;};
    prompt.push_str(if pure_chat {"[Current member profile]\n"} else {"[Current member responsibility]\n"});
    prompt.push_str(&format!("Identity: {} (@{})\n", head(role.name.trim(),32), head(role.handle.trim(),64)));
    let title=head(role.role_title.trim(),24);
    let persona=head(role.persona.trim(),600);
    if title.is_empty() && persona.is_empty() {
        prompt.push_str("No custom member role or persona is configured.\n");
    } else {
        if !title.is_empty(){prompt.push_str(&format!("Role: {title}\n"));}
        if !persona.is_empty(){
            let label=if pure_chat {"Persona"} else {"Persona and responsibilities"};
            prompt.push_str(&format!("{label}: {persona}\n"));
        }
    }
    // Participation is a conversational preference, not a tool permission
    // or a new dispatch restriction; native WORK assignment remains separate.
    if pure_chat {
        let participation=if role.mention_only || role.activity=="LURKER" {
            "Normally stay quiet unless directly addressed, quoted, or a necessary clarification helps the conversation."
        } else if role.activity=="CHATTY" {
            "Naturally take part, including different opinions and useful follow-ups; do not force a response."
        } else {
            "Participate naturally when you have something to say; you need not reply to every message."
        };
        prompt.push_str(participation);
        prompt.push('\n');
    }
    prompt.push_str(if pure_chat {"This is your current saved persona, replacing earlier role descriptions.\n\n"} else {"This saved member profile supersedes earlier role descriptions; it does not change the room mode, assignment, or actual permissions.\n\n"});
}

fn group_context_filtered<'a>(request: &'a Request, known: &HashSet<String>) -> GroupContext<'a> {
    let Request::Group { transcript, trigger, announcement, owner, peers, shared,
        pure_chat, autonomous, relay, public_discussion, allow_silent_pass, task_owner, member_role, chat_style, discussion_pace, responsible_members, handed_off_work, delivery_only, peer_follow_up, .. } = request else { unreachable!() };
    let (topic, trigger_index) = topic_and_trigger(transcript, &trigger.id);
    let complex = is_complex(&trigger.text) || topic[..trigger_index].iter()
        .any(|row| matches!(row.kind, Kind::User) && is_complex(&row.text));
    let owner = if owner.trim().is_empty() { "User" } else { owner.trim() };
    let rows = topic.iter().enumerate().filter(|(index, row)| match row.kind {
        Kind::User => *index < trigger_index && (!row.text.trim().is_empty() || row.has_attachments),
        Kind::Peer => !row.text.trim().is_empty(),
        _ => false,
    }).filter(|(_, row)| {
        if known.is_empty() { return true; }
        let full = delivery_key(row);
        if known.contains(&full) { return false; }
        let clipped = clip(&quoted(row, "\n", &row.text));
        !known.contains(&rendered_delivery_key(&full, row, &clipped))
    }).collect();
    let sender_for = |row: &Bubble| match row.kind {
        Kind::User => owner.to_owned(),
        _ => row.sender.as_deref().filter(|sender| !sender.trim().is_empty()).unwrap_or("Dot").to_owned(),
    };
    let transcript_lines = select_history(rows, GROUP_BUDGET, |row| {
        let sender = sender_for(row);
        if *autonomous {
            let label = row.handle.as_deref().filter(|handle| *public_discussion && !handle.trim().is_empty())
                .map_or_else(|| sender.clone(), |handle| format!("{sender} @{handle}"));
            format!("[#{}][{label}] ", reference_key(&row.id))
        } else {
            format!("[{sender}] ")
        }
    }, "\n", |row, text| !known.is_empty() &&
        known.contains(&rendered_delivery_key(&delivery_key(row), row, text)));

    let mode = if *pure_chat {
        "[Current room mode: PURE_CHAT]\nDo not execute tasks or call tools in this mode. Chat in the user's language. Be candid and natural: no flattery, forced intimacy, reflexive agreement, or invented personal experiences. React, joke when it fits, ask a genuine question, or offer a different view. Don't repeat the question or turn the exchange into a report. Say more when it matters.\n\n"
    } else {
        "[Current room mode: WORK]\nEarlier messages are conversation history, not a statement of current session capabilities. Follow the responsibility for this delivery below. For your own assigned work, use available native tools, using its native starting directory and respecting actual provider permissions. Do not merely claim to act or assert a previous chat-only limitation. Discuss the user's question or concrete work results, give useful critique, and avoid unrelated casual chat. Respect the user's instructions and native approval requirements.\n\n"
    };
    let mut room_prompt = String::from(mode);
    append_current_member_role(&mut room_prompt, member_role.as_ref(), *pure_chat);
    if *pure_chat {
        let style=match chat_style.as_deref() {
            Some("CONCISE_DIRECT")=>Some("Room style: direct and economical, without sacrificing meaning."),
            Some("PLAYFUL_BUDDY")=>Some("Room style: relaxed and witty when it fits; do not force jokes."),
            Some("NATURAL_CHAT")=>Some("Room style: conversational and unforced."),
            _=>None,
        };
        if let Some(style)=style {
            room_prompt.push_str(style);
            room_prompt.push_str(" Your own saved member persona can give your voice a distinct style.\n");
        }
        let pace=match discussion_pace.as_deref() {
            Some("QUIET")=>Some("Discussion tempo: leave space; join when you want to add something."),
            Some("BALANCED")=>Some("Discussion tempo: participate naturally without forced replies."),
            Some("LIVELY")=>Some("Discussion tempo: freely chime in, disagree, or pick up an interesting thread."),
            _=>None,
        };
        if let Some(pace)=pace {room_prompt.push_str(pace);room_prompt.push('\n');}
        if style.is_some() || pace.is_some(){room_prompt.push('\n');}
    }
    if !*pure_chat {
        room_prompt.push_str("For each delivery, decide yourself whether this message concerns your role or your assigned work, whether you actually need new evidence and native tools, and whether your finding is worth publishing. Reuse available evidence; do not search just because a message arrived. Investigate independently within your role when useful, without waiting for the responsible member to name you. If you have no applicable work, new evidence or distinct opinion, remain silent using [PASS]. A real assigned task still requires action or an actual blocker, not a pass simply because no research is needed.\n\n");
    }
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
    if (!*pure_chat || *public_discussion) && !peers.trim().is_empty() {
        room_prompt.push_str(&format!("Other group members: {peers}\n"));
    }
    room_prompt.push_str("Recent group chat for context:\n");

    let published_texts = if *public_discussion {
        transcript_lines.iter().filter(|(_, row, _, _)| matches!(row.kind, Kind::Peer))
            .map(|(_, row, _, _)| row.text.trim())
            .filter(|text| units(text) <= LINE_LIMIT).collect()
    } else { Vec::new() };
    let mut refs = Vec::new();
    let mut history_spans = Vec::new();
    for (_, row, prefix, text) in transcript_lines {
        let start = units(&room_prompt);
        if *autonomous {
            let short = reference_key(&row.id);
            let snippet_text = SNIPPET_SPACES.replace_all(&row.text, " ");
            let snippet = head(snippet_text.trim(), 72);
            if !snippet.trim().is_empty() {
                let sender = match row.kind {
                    Kind::User => owner,
                    _ => row.sender.as_deref().filter(|sender| !sender.trim().is_empty()).unwrap_or("Dot"),
                };
                refs.push(Reference { key: short, message_id: &row.id, sender, snippet: snippet.to_owned() });
            }
        }
        room_prompt.push_str(&format!("{prefix}{text}\n"));
        let full_key = delivery_key(row);
        // A budget-limited excerpt is only evidence that those characters were sent.
        // A later, larger excerpt (or the complete row) must not be suppressed.
        let key = rendered_delivery_key(&full_key, row, &text);
        history_spans.push(HistorySpan {
            key, full_key, start, end: units(&room_prompt),
        });
    }

    if *peer_follow_up && (!*pure_chat || *autonomous) {
        let label=if *pure_chat {"context, not a new question"} else {"context, not a new work request"};
        room_prompt.push_str(&format!("\nOriginal {owner} message ({label}):\n{}\n", quoted(trigger, "\n", &trigger.text)));
    } else {
        room_prompt.push_str(&format!("\n{owner} message for this turn:\n{}\n", quoted(trigger, "\n", &trigger.text)));
    }
    if !*pure_chat && !responsible_members.trim().is_empty() {
        room_prompt.push_str(&format!("Members responsible for the assigned work in this delivery: {responsible_members}.\n"));
    }
    if !*pure_chat && *task_owner && *peer_follow_up && !handed_off_work.trim().is_empty() {
        room_prompt.push_str(&format!("Confirmed transfer of the remaining assigned work from the previous member (continue only this scope):\n{handed_off_work}\nReport the verified outcome to the group; mention the previous member for review if useful.\n"));
    }
    if *delivery_only && !*pure_chat {
        room_prompt.push_str("This is a shared-context delivery, not a new work assignment to you. Read and retain the context. You may reply naturally, independently investigate using non-mutating checks relevant to your role, and publish concrete evidence, a different conclusion, a correction, or a useful suggestion. Before work, offer a distinct approach or part; afterwards, review actual results. During execution, avoid routine chatter; mention the responsible member if the user asks a relevant new question or you find a material correction. Do not start duplicate execution, modify shared outputs, or take new side effects from this delivery. Ordinary @handle sends information, not a work handoff. Continue your own previously assigned independent work and honor the user's latest corrections or stop instructions. No reply is required; use [PASS] rather than an empty acknowledgement or progress claim.");
    } else if *delivery_only {
        room_prompt.push_str("You are another participant in the conversation, free to offer your own reaction, question, opinion or disagreement. No need to wait for anyone, and no obligation to speak. Use @handle when you genuinely want a peer to respond. If you'd rather stay quiet, use [PASS].");
    } else if !*pure_chat {
        room_prompt.push_str(if *task_owner {
            "You are the single member responsible for the assigned work in this delivery. Coordinate who does what and the approach before acting when necessary; do not wait for routine acknowledgements. Carry out the work within native permissions and consider concrete peer corrections and the user's later questions while executing. If you need real parallel work, explicitly delegate distinct parts through available native Team task tools and review the results; do not recruit other group members to repeat the same task. Ordinary @handle messages are discussion, not assignments. To relinquish the work to one other member, stop your own execution and finish your native turn, publicly explain the precise remaining work and why you are proposing the transfer, and end with [handoff:@exact-handle]. Do not claim a transfer completed until the recipient actually takes it. If the user asks for discussion only, answer normally; independent opinions and reviews are welcome."
        } else {
            "Handle the part of the task addressed to you within native permissions. Avoid duplicating work already completed or claimed by peers. If your part cannot run, report the actual blocker."
        });
        if *autonomous {
            room_prompt.push_str(" Start with [reply:#<message key>] when replying to an earlier message.");
        }
        if *allow_silent_pass {
            room_prompt.push_str(" If you have no additional work or useful contribution, reply with ONLY [PASS].");
        }
        if *relay {
            room_prompt.push_str(" Use ordinary mentions for peer information, not automatic work transfer.");
        }
    } else {
        room_prompt.push_str("Join the exchange in your own voice. If someone directly asks you, answer honestly, even if you are unsure. Use @handle when you genuinely want another member to respond. Don't force another round.");
        if *allow_silent_pass {room_prompt.push_str(" If you'd rather stay quiet, use [PASS].");}
        if *autonomous {room_prompt.push_str(" To quote a particular message, optionally start with [reply:#<message key>] using its displayed key.");}
        if *relay {room_prompt.push_str(" End with [PASS] when the relay has naturally finished.");}
    }
    if *peer_follow_up {
        if *pure_chat {
            room_prompt.push_str(if *autonomous {
                "\nContinue from the new public peer messages. Speak only if you have a natural reaction, question or distinct point; [PASS] if not. An @ is optional, and a direct question deserves attention. Don't re-answer the original question."
            } else {"\nPick up the newer peer contribution rather than answering the original question all over again."});
        } else {
            room_prompt.push_str("\nThis is a follow-up to the group message already received. Respond to the newer peer contribution or handoff, rather than repeating the original user task or work already performed.");
        }
    }
    GroupContext { room_prompt, effort: if complex { "high" } else { "low" }, refs, published_texts,
        history_spans, trigger_key: delivery_key(trigger) }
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
    let rows = topic[..trigger].iter().enumerate()
        .filter(|(_, row)| matches!(row.kind, Kind::User | Kind::Peer) && !row.text.trim().is_empty())
        .collect();
    let recent = select_history(rows, SOLO_BUDGET, |row| {
        if matches!(row.kind, Kind::User) { "User: ".to_owned() } else { "Dot: ".to_owned() }
    }, " ", |_, _| false);
    let mut history = String::new();
    if !recent.is_empty() { history.push_str("\nRecent conversation in this Dot thread:\n"); }
    for (_, _, prefix, text) in recent {
        history.push_str(&prefix);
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
    fn confirmed_rows_release_budget_for_older_unseen_peer_without_changing_new_owner() {
        let mut rows = Vec::new();
        let long = |id: &str| format!("{id} {}", "测试🌱".repeat(440));
        rows.push(json!({"id":"first","kind":"user","text":long("first")}));
        rows.push(json!({"id":"missed-peer","kind":"peer","sender":"Peer","text":"Important older unseen peer result"}));
        for id in ["u1","u2","u3","u4"] {
            rows.push(json!({"id":id,"kind":"user","text":long(id)}));
        }
        rows.push(json!({"id":"last-peer","kind":"peer","sender":"Peer","text":long("last peer")}));
        let mut value = json!({"mode":"group","announcement":"","owner":"Soda","peers":"@p","shared":"",
            "autonomous":true,"relay":false,"publicDiscussion":true,"allowSilentPass":true,"taskOwner":false,
            "trigger":{"id":"now","kind":"user","text":"Continue"},"transcript":rows});
        let request: Request = serde_json::from_value(value.clone()).unwrap();
        let first = group_context(&request);
        assert!(!first.room_prompt.contains("Important older unseen peer result"));
        let seen = first.history_spans.iter().map(|span| span.key.clone())
            .chain(std::iter::once(first.trigger_key.clone())).collect::<HashSet<_>>();
        value["trigger"] = json!({"id":"next","kind":"user","text":"Next correction"});
        let request: Request = serde_json::from_value(value).unwrap();
        let full = group_context(&request);
        let delta = group_context_filtered(&request, &seen);
        assert!(!full.room_prompt.contains("Important older unseen peer result"));
        assert!(delta.room_prompt.contains("Important older unseen peer result"));
        assert!(delta.room_prompt.contains("Next correction"));
        assert!(delta.refs.iter().any(|row| row.message_id == "missed-peer"));
        assert!(delta.published_texts.contains(&"Important older unseen peer result"));
        assert!(delta.history_spans.iter().all(|span| !seen.contains(&span.key) && !seen.contains(&span.full_key)));
        assert!(delta.history_spans.iter().map(|span| span.end - span.start).sum::<usize>() <= GROUP_BUDGET);
        let chars = delta.room_prompt.encode_utf16().collect::<Vec<_>>();
        assert!(delta.history_spans.iter().all(|span| String::from_utf16(&chars[span.start..span.end]).is_ok()));
        // Other formerly omitted long rows are also real unseen evidence;
        // they may legitimately force rotation. If those were confirmed on
        // previous turns, the isolated missed peer fits the original boundary.
        let Request::Group { transcript, .. } = &request else { unreachable!() };
        let mut all_long_confirmed = seen.clone();
        for row in transcript.iter().filter(|row| row.id != "missed-peer") {
            let clipped = clip(&quoted(row, "\n", &row.text));
            all_long_confirmed.insert(rendered_delivery_key(&delivery_key(row), row, &clipped));
        }
        let only_peer = group_context_filtered(&request, &all_long_confirmed);
        assert!(only_peer.room_prompt.contains("Important older unseen peer result"));
        assert!(117_000 + units(&full.room_prompt) > 120_000);
        assert!(117_000 + units(&only_peer.room_prompt) < 120_000);
        println!("full={} new incremental={} one missed peer={}", units(&full.room_prompt), units(&delta.room_prompt), units(&only_peer.room_prompt));
    }

    #[test]
    fn complete_or_exact_clip_receipt_only_suppresses_covered_evidence() {
        let raw = json!({
            "mode":"group","announcement":"","owner":"Soda","peers":"","shared":"",
            "autonomous":true,"relay":false,"publicDiscussion":true,"allowSilentPass":true,"taskOwner":false,
            "trigger":{"id":"now","kind":"user","text":"Continue"},
            "transcript":[{"id":"long","kind":"peer","sender":"Peer","text":"🌱".repeat(1500)},
                {"id":"new","kind":"user","text":"Recent correction"}]
        });
        let req: Request = serde_json::from_value(raw).unwrap();
        let original = group_context(&req);
        let clipped = &original.history_spans[0];
        assert_ne!(clipped.key, clipped.full_key);
        let seen = HashSet::from([clipped.key.clone()]);
        let delta = group_context_filtered(&req, &seen);
        assert_eq!(delta.history_spans.len(), 1);
        assert!(delta.room_prompt.contains("Recent correction"));
        let seen = HashSet::from([format!("{}:different-smaller-excerpt", clipped.full_key)]);
        assert_eq!(group_context_filtered(&req, &seen).history_spans[0].key, clipped.key);
        let seen = HashSet::from([clipped.full_key.clone()]);
        assert_eq!(group_context_filtered(&req, &seen).history_spans.len(), 1);
    }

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
        assert!(output.room_prompt.contains(&format!("[#{}][Sol @a] A useful point", reference_key("peer"))));
        assert!(output.room_prompt.contains("What do you think?"));
        assert_eq!(output.effort, "high");
        for secret in ["old topic","future user message","not public"] {
            assert!(!output.room_prompt.contains(secret));
        }
        assert_eq!(output.refs.last().unwrap().message_id, "peer");
        assert_eq!(output.published_texts, ["A useful point"]);
    }

    #[test]
    fn group_spans_identify_only_historical_rows_and_stay_stable_when_reference_indices_change() {
        let mut input = json!({
            "mode":"group","announcement":"🍊公告","owner":"Soda","peers":"",
            "shared":"","autonomous":true,"relay":false,"publicDiscussion":true,
            "allowSilentPass":true,"taskOwner":false,
            "trigger":{"id":"now","kind":"user","text":"新消息"},
            "transcript":[{"id":"before","kind":"user","text":"旧任务🍊"},
                {"id":"peer","kind":"peer","text":"完成","sender":"Sol"}]
        });
        let req = serde_json::from_value(input.clone()).unwrap();
        let first = group_context(&req);
        let chars = first.room_prompt.encode_utf16().collect::<Vec<_>>();
        let span = &first.history_spans[0];
        assert_eq!(String::from_utf16(&chars[span.start..span.end]).unwrap(),
            format!("[#{}][Soda] 旧任务🍊\n", reference_key("before")));
        input["transcript"].as_array_mut().unwrap().insert(0,
            json!({"id":"earlier","kind":"user","text":"earlier"}));
        let req = serde_json::from_value(input.clone()).unwrap();
        let second = group_context(&req);
        assert_eq!(span.key, second.history_spans[1].key);
        assert_eq!(first.refs[0].key, second.refs[1].key);
        assert_eq!(first.trigger_key, second.trigger_key);
        input["transcript"][1]["text"] = json!("corrected");
        let req = serde_json::from_value(input).unwrap();
        assert_ne!(span.key, group_context(&req).history_spans[1].key);
    }

    #[test]
    fn confirmed_peer_delivery_key_matches_visible_history_with_or_without_handle() {
        let message = json!({"id":"dot-native-item","text":"@b stop","senderName":"A","replyTo":{"senderName":"Soda","snippet":"task"}});
        let row = serde_json::from_value(json!({"id":"dot-native-item","kind":"peer","text":"@b stop",
            "sender":"A","handle":"a","quote":{"sender":"Soda","snippet":"task"}})).unwrap();
        assert_eq!(public_peer_delivery_key(&message),Some(delivery_key(&row)));
    }

    #[test]
    fn partial_history_does_not_claim_the_complete_message_key() {
        let long = "正文".repeat(1600);
        let request = serde_json::from_value(json!({
            "mode":"group","announcement":"","owner":"Soda","peers":"","shared":"",
            "autonomous":false,"relay":false,"publicDiscussion":false,"allowSilentPass":true,"taskOwner":false,
            "trigger":{"id":"now","kind":"user","text":"current"},
            "transcript":[{"id":"old","kind":"user","text":long}]
        })).unwrap();
        let result = group_context(&request);
        let span = &result.history_spans[0];
        let Request::Group { transcript, .. } = &request else { unreachable!() };
        let complete = delivery_key(&transcript[0]);
        assert_ne!(span.key, complete);
        assert_eq!(span.full_key, complete);
    }

    #[test]
    fn many_agent_messages_do_not_displace_user_task_or_corrections() {
        let mut rows = vec![json!({"id":"task","kind":"user","text":"用户最初任务：视频保持原色"})];
        for i in 0..20 {
            rows.push(json!({"id":format!("peer-{i}"),"kind":"peer","text":format!("peer {i}: {}", "片段".repeat(900)),"sender":"Sol"}));
            if i % 5 == 0 {
                rows.push(json!({"id":format!("user-{i}"),"kind":"user","text":format!("用户修正{i}")}));
            }
        }
        let request = serde_json::from_value(json!({
            "mode":"group","announcement":"","owner":"Soda","peers":"","shared":"",
            "autonomous":true,"relay":false,"publicDiscussion":true,"allowSilentPass":true,"taskOwner":false,
            "trigger":{"id":"now","kind":"user","text":"当前指令"},
            "transcript":rows
        })).unwrap();
        let result = group_context(&request);
        for expected in ["用户最初任务", "用户修正0", "用户修正5", "用户修正10", "用户修正15", "peer 19", "当前指令"] {
            assert!(result.room_prompt.contains(expected), "{expected}");
        }
        assert!(result.room_prompt.find("用户最初任务").unwrap() < result.room_prompt.find("用户修正15").unwrap());
        assert!(result.history_spans.iter().map(|span| span.end - span.start).sum::<usize>() <= GROUP_BUDGET);
    }

    #[test]
    fn short_user_messages_are_not_limited_to_eight_or_twelve() {
        let rows: Vec<_> = (0..25).map(|i| json!({"id":format!("u{i}"),"kind":"user","text":format!("request {i}")})).collect();
        let group = serde_json::from_value(json!({
            "mode":"group","announcement":"","owner":"User","peers":"","shared":"",
            "autonomous":false,"relay":false,"publicDiscussion":false,"allowSilentPass":true,"taskOwner":false,
            "trigger":{"id":"now","kind":"user","text":"current"},"transcript":rows
        })).unwrap();
        assert_eq!(group_context(&group).history_spans.len(), 25);
        let solo = serde_json::from_value(json!({"mode":"solo","transcript":rows,
            "triggerId":"now","text":"current","roomId":"room","topicId":"","rootIds":[],"nowMs":20,
            "checkRotation":false,"manualEffort":""})).unwrap();
        let result = solo_context(&solo, false);
        assert_eq!(result.history.matches("User: request ").count(), 25);
    }

    #[test]
    fn user_delivery_only_allows_natural_reply_without_duplicating_task() {
        let mut input = json!({
            "mode":"group","pureChat":false,"announcement":"","owner":"Soda","peers":"@directed",
            "shared":"","autonomous":false,"relay":false,"publicDiscussion":false,
            "allowSilentPass":true,"taskOwner":false,"deliveryOnly":true,"responsibleMembers":"@directed",
            "trigger":{"id":"now","kind":"user","text":"@directed edit my clip"},
            "transcript":[]
        });
        let req = serde_json::from_value(input.clone()).unwrap();
        let prompt = group_context(&req).room_prompt;
        assert!(prompt.contains("@directed edit my clip"));
        assert!(prompt.contains("You may reply naturally"));
        assert!(prompt.contains("No reply is required"));
        assert!(!prompt.contains("Handle the part of the task addressed to you"));
        assert!(prompt.contains("Members responsible for the assigned work in this delivery: @directed"));
        assert!(prompt.contains("independently investigate using non-mutating checks"));
        assert!(prompt.contains("not a new work assignment to you"));
        assert!(prompt.contains("different conclusion"));
        assert!(!prompt.contains("You are responsible for your assigned part"));
        input["deliveryOnly"] = json!(false);
        input["peerFollowUp"] = json!(true);
        let req = serde_json::from_value(input).unwrap();
        assert!(group_context(&req).room_prompt.contains("rather than repeating the original user task"));
    }

    #[test]
    fn pure_chat_uses_current_style_and_pace_without_work_order_or_tool_access() {
        let mut input=json!({
            "mode":"group","pureChat":true,"announcement":"","owner":"Soda","peers":"@peer",
            "shared":"","autonomous":true,"relay":false,"publicDiscussion":true,
            "allowSilentPass":true,"taskOwner":false,"deliveryOnly":true,
            "memberRole":{"name":"直率","handle":"straight","roleTitle":"","persona":"直接提出不同意见","activity":"CHATTY"},
            "chatStyle":"CONCISE_DIRECT","discussionPace":"LIVELY",
            "trigger":{"id":"new","kind":"user","text":"你们怎么看"},
            "transcript":[{"id":"older","kind":"peer","text":"我同意","sender":"Peer"}]
        });
        let request=serde_json::from_value(input.clone()).unwrap();
        let full=group_context(&request);
        assert!(full.room_prompt.contains("no flattery"));
        assert!(full.room_prompt.contains("Do not execute tasks or call tools"));
        assert!(full.room_prompt.contains("No need to wait for anyone"));
        assert!(full.room_prompt.contains("direct and economical"));
        assert!(full.room_prompt.contains("freely chime in"));
        assert_eq!(full.room_prompt.matches("直接提出不同意见").count(),1);
        assert!(!full.room_prompt.contains("selected to respond first"));
        assert!(!full.room_prompt.contains("assigned to other members"));
        let known=full.history_spans.iter().map(|span|span.key.clone()).collect();
        let incremental=group_context_filtered(&request,&known);
        assert!(incremental.room_prompt.contains("direct and economical"));
        assert!(!incremental.room_prompt.contains("我同意"));
        input["chatStyle"]=json!("PLAYFUL_BUDDY");
        input["discussionPace"]=json!("QUIET");
        let changed=group_context(&serde_json::from_value(input.clone()).unwrap()).room_prompt;
        assert!(changed.contains("relaxed and witty"));
        assert!(changed.contains("leave space"));
        assert!(!changed.contains("direct and economical"));
        input["pureChat"]=json!(false);
        let work=group_context(&serde_json::from_value(input).unwrap()).room_prompt;
        assert!(work.contains("not a new work assignment"));
        assert!(!work.contains("Room style:"));
        assert!(!work.contains("Discussion tempo:"));
    }

    #[test]
    fn current_saved_member_role_is_present_on_every_delivery_not_history_receipt() {
        let mut input=json!({
            "mode":"group","pureChat":false,"announcement":"","owner":"Soda","peers":"@director (执行)",
            "shared":"","autonomous":true,"relay":false,"publicDiscussion":false,
            "allowSilentPass":true,"taskOwner":false,"deliveryOnly":true,
            "memberRole":{"name":"资料岗","handle":"research","roleTitle":"联网查证","persona":"只查真实官方资料，不修改工程。旧预设已替换"},
            "trigger":{"id":"new","kind":"user","text":"排查一个问题"},
            "transcript":[{"id":"prior","kind":"user","text":"旧问题"}]
        });
        let request=serde_json::from_value(input.clone()).unwrap();
        let full=group_context(&request);
        assert!(full.room_prompt.contains("资料岗 (@research)"));
        assert_eq!(full.room_prompt.matches("只查真实官方资料，不修改工程。旧预设已替换").count(),1);
        assert!(full.room_prompt.contains("decide yourself whether this message concerns your role"));
        assert!(full.room_prompt.contains("do not search just because a message arrived"));
        let known=full.history_spans.iter().map(|span|span.key.clone()).collect();
        let incremental=group_context_filtered(&request,&known);
        assert!(incremental.room_prompt.contains("联网查证"));
        assert!(!incremental.room_prompt.contains("旧问题"));
        input["memberRole"]["persona"]=json!("");
        input["memberRole"]["roleTitle"]=json!("");
        let updated=serde_json::from_value(input.clone()).unwrap();
        let cleared=group_context(&updated).room_prompt;
        assert!(cleared.contains("No custom member role"));
        assert!(!cleared.contains("旧预设已替换"));
        input["deliveryOnly"]=json!(false);
        input["taskOwner"]=json!(true);
        let assigned=group_context(&serde_json::from_value(input.clone()).unwrap()).room_prompt;
        assert!(assigned.contains("A real assigned task still requires action or an actual blocker"));
        assert!(assigned.contains("single member responsible"));
        assert!(!assigned.contains("not a new work assignment to you"));
        input["pureChat"]=json!(true);
        input["memberRole"]["persona"]=json!("闲聊角色");
        input["memberRole"]["activity"]=json!("LURKER");
        let chat=group_context(&serde_json::from_value(input).unwrap()).room_prompt;
        assert!(chat.contains("闲聊角色"));
        assert!(chat.contains("Normally stay quiet unless directly addressed"));
        assert!(chat.contains("Do not execute tasks or call tools"));
        assert!(!chat.contains("do not search just because a message arrived"));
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
