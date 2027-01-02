//! Bounded, explicit UI search over existing ordinary CLI history. No CLI
//! activation, path discovery, new index or transcript copies to the client.
use super::{conversations_root, legacy_owned_thread, native_product_id, read_index, read_thread_file,
    reply_err, SharedStoreState, ThreadIndex, UnifiedMessage, STORE_LOCK, MAX_STORED_MESSAGES,
    MAX_MESSAGE_CHARS};
use crate::{
    services::{conversation_catalog::{self, ConversationCatalogSnapshot}, storage, team_control},
    session_runtime::{store::SessionStore, sync::{clean_history_title, history_display_text},
        types::{MessageBlock, ProviderId, SessionKey, SessionSnapshot}},
};
use axum::{Extension, Json, extract::State, http::HeaderMap, response::{IntoResponse, Response}};
use serde::{Deserialize, Serialize};
use serde_json::{json, Value};
use std::{collections::HashSet, fs::File, io::{self, BufReader}, path::Path,
    sync::{Arc, OnceLock, atomic::{AtomicBool, Ordering}}};

const MAX_CANDIDATES: usize = 24;
const PAGE_READ_BUDGET: u64 = 8 * 1024 * 1024;
const MAX_QUERY_CHARS: usize = 256;
const SNIPPET_CHARS: usize = 320;

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
pub(super) struct SearchRequest {
    query: String,
    candidates: Vec<SessionKey>,
}

#[derive(Debug, Serialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
struct Hit { message_id: String, snippet: String }

#[derive(Debug, Serialize)]
#[serde(rename_all = "camelCase")]
struct CandidateResult {
    key: SessionKey,
    available: bool,
    partial: bool,
    hit: Option<Hit>,
}

#[derive(Debug, Default)]
struct SearchBody {
    available: bool,
    partial: bool,
    hit: Option<Hit>,
    read_bytes: u64,
}

struct CancelOnDrop(Arc<AtomicBool>);
impl Drop for CancelOnDrop {
    fn drop(&mut self) { self.0.store(true, Ordering::Relaxed); }
}

pub(super) async fn search_messages(
    State(state): State<SharedStoreState>,
    Extension(store): Extension<SessionStore>,
    headers: HeaderMap,
    Json(request): Json<SearchRequest>,
) -> Response {
    let cancel = CancelOnDrop(Arc::new(AtomicBool::new(false)));
    let cancelled = cancel.0.clone();
    let result = tokio::task::spawn_blocking(move || {
        let profile = storage::resolve_profile(&headers)?;
        let rows = search_page(&state.home_dir, &profile, &store, request, &cancelled)?;
        Ok(json!({"success": true, "results": rows}))
    }).await.unwrap_or_else(|err| Err(io::Error::other(err)));
    match result {
        Ok(value) => Json(value).into_response(),
        Err(err) => reply_err(err),
    }
}

fn unavailable(key: SessionKey) -> CandidateResult {
    CandidateResult { key, available: false, partial: false, hit: None }
}

pub(super) fn catalog_excluded(catalog: Option<&ConversationCatalogSnapshot>, key: &SessionKey) -> bool {
    catalog.is_some_and(|catalog| catalog.is_deleted(key.provider, &key.conversation_id)
        || catalog.rows.iter().any(|row| row.provider == Some(key.provider) && row.id == key.conversation_id
            && (row.hide_from_conversation_list || dot_metadata(&row.workspace_uri, &row.title, &row.preview))))
}

// Same private-workspace and old exposed-prompt markers as the existing
// DotIsolatedSessionRegistry. The actual bound/retired native IDs come from
// the existing Dot index, never its transcript or memory files.
pub(super) fn dot_metadata(workspace: &str, title: &str, preview: &str) -> bool {
    let path = workspace.trim().replace('\\', "/").to_ascii_lowercase();
    let path = path.trim_end_matches('/');
    let dot_prompt = |text: &str| {
        let text = text.to_ascii_lowercase();
        text.contains("you are dot, a personal im companion")
            || text.contains("(isolated from workspace and coding sessions)")
    };
    path.ends_with("/team-dot") || path.ends_with("/team-dot/workspace")
        || path.contains("/team-dot/workspace/") || dot_prompt(title) || dot_prompt(preview)
}

fn search_page(home: &Path, profile: &str, store: &SessionStore, request: SearchRequest,
    cancelled: &AtomicBool) -> io::Result<Vec<CandidateResult>> {
    if cancelled.load(Ordering::Relaxed) {
        return Err(io::Error::new(io::ErrorKind::Interrupted, "history search cancelled"));
    }
    let query = request.query.trim();
    if query.is_empty() || query.chars().count() > MAX_QUERY_CHARS
        || request.candidates.is_empty() || request.candidates.len() > MAX_CANDIDATES {
        return Err(io::Error::new(io::ErrorKind::InvalidInput, "invalid history search page"));
    }
    let mut unique = HashSet::new();
    for key in &request.candidates {
        if key.profile != profile || !unique.insert(key.clone())
            || SessionKey::validated(profile, key.provider, &key.conversation_id).ok().as_ref() != Some(key) {
            return Err(io::Error::new(io::ErrorKind::InvalidInput, "invalid history search owner"));
        }
    }
    let needle = fold(query);
    let root = conversations_root(home, profile);
    let catalog = conversation_catalog::read_existing_snapshot(home, profile)?;
    let hidden = team_control::history_hidden_native_ids(home)?;
    let index = {
        let _guard = STORE_LOCK.lock().unwrap_or_else(|err| err.into_inner());
        read_index(&root)?
    };
    let mut results = Vec::new();
    let mut bytes = 0u64;
    for key in request.candidates {
        if cancelled.load(Ordering::Relaxed) {
            return Err(io::Error::new(io::ErrorKind::Interrupted, "history search cancelled"));
        }
        // Always finish an individual conversation. A very large transcript can
        // occupy a page by itself; never silently search just its first bytes.
        if !results.is_empty() && bytes >= PAGE_READ_BUDGET { break; }
        if hidden.contains(&key.conversation_id) || catalog_excluded(catalog.as_ref(), &key) {
            results.push(unavailable(key));
            continue;
        }
        let body = store.read_history_for_search(&key, capture_loaded, |path| read_cold(path, &key), |header,rows| read_sql(header,rows,&key))
            .and_then(|source| match source {
                // A known snapshot (including a rewound or hidden one) wins
                // over stale mirror text. Uninitialized slots and absent
                // snapshots can read the existing confirmed offline mirror.
                Some(SearchSource::Known { messages, read_bytes }) => Ok(search_captured(messages, read_bytes, &needle, cancelled)),
                Some(SearchSource::Private { read_bytes }) => Ok(SearchBody { read_bytes, ..Default::default() }),
                Some(SearchSource::Uninitialized) | None => search_mirror(&root, &index, &key, &needle, cancelled),
            });
        match body {
            Ok(body) => {
                bytes = bytes.saturating_add(body.read_bytes);
                results.push(CandidateResult { key, available: body.available, partial: body.partial, hit: body.hit });
            }
            Err(err) => {
                // An unreadable/corrupt candidate is not proof of no match.
                eprintln!("agclio: history search body unavailable: {:?}", err.kind());
                results.push(unavailable(key));
            }
        }
    }
    // A deletion or private-room ownership change while reading wins over the
    // captured page, even if its old atomic transcript was still readable.
    let catalog = conversation_catalog::read_existing_snapshot(home, profile)?;
    let hidden = team_control::history_hidden_native_ids(home)?;
    for result in &mut results {
        if hidden.contains(&result.key.conversation_id) || catalog_excluded(catalog.as_ref(), &result.key) {
            *result = unavailable(result.key.clone());
        }
    }
    Ok(results)
}

// Cold JSON has large thought/tool/attachment fields. Deserialize only the
// real text and a few visibility fields from its already known exact path.
#[derive(Deserialize, Default)]
#[serde(rename_all = "camelCase")]
struct Visibility {
    hide_from_conversation_list: Option<bool>,
    cloud: Option<bool>,
    cloud_project_id: Option<String>,
    #[serde(rename = "cloud_project_id")] legacy_cloud_project_id: Option<String>,
    cwd: Option<String>,
    workspace_uri: Option<String>,
    title: Option<String>,
    runtime_id: Option<String>,
    dsh_owner: Option<NativeOwnerVisibility>,
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct NativeOwnerVisibility { runtime_id: Option<String> }

fn local_runtime(runtime: Option<&str>) -> bool {
    !runtime.is_some_and(|id| id.starts_with("dsh-remote-"))
}

impl Visibility {
    fn allowed(&self) -> bool {
        self.hide_from_conversation_list != Some(true) && self.cloud != Some(true) && self.cloud_project_id.is_none()
            && self.legacy_cloud_project_id.is_none()
            && local_runtime(self.runtime_id.as_deref()) && local_runtime(self.dsh_owner.as_ref().and_then(|owner| owner.runtime_id.as_deref()))
            && !dot_metadata(self.cwd.as_deref().unwrap_or(""), self.title.as_deref().unwrap_or(""), "")
            && !dot_metadata(self.workspace_uri.as_deref().unwrap_or(""), self.title.as_deref().unwrap_or(""), "")
    }
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct TextMessage {
    id: String,
    role: String,
    text: String,
    #[serde(default)] streaming: bool,
    #[serde(default)] blocks: Vec<TextBlock>,
}

// Decode only structured prose, never reasonings/arguments/results.
#[derive(Deserialize)]
#[serde(tag = "kind", rename_all = "camelCase")]
enum TextBlock {
    Text { text: String },
    #[serde(other)]
    Other,
}

#[derive(Deserialize, Default)]
#[serde(rename_all = "camelCase")]
struct CanonicalVisibility {
    cwd: Option<String>,
    title: Option<String>,
    runtime_id: Option<String>,
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct TextSnapshot {
    key: SessionKey,
    #[serde(default)] revision: u64,
    #[serde(default)] native_ext: Option<Visibility>,
    #[serde(default)] canonical_meta: CanonicalVisibility,
    #[serde(default)] messages: Vec<TextMessage>,
}

enum SearchSource {
    Known { messages: Vec<TextMessage>, read_bytes: u64 },
    Private { read_bytes: u64 },
    Uninitialized,
}

fn read_cold(path: &Path, key: &SessionKey) -> io::Result<SearchSource> {
    let file = File::open(path)?;
    let read_bytes = file.metadata()?.len();
    let snapshot: TextSnapshot = serde_json::from_reader(BufReader::new(file)).map_err(io::Error::other)?;
    if snapshot.key != *key {
        return Err(io::Error::new(io::ErrorKind::InvalidData, "history search snapshot owner mismatch"));
    }
    if !snapshot.native_ext.unwrap_or_default().allowed() || !local_runtime(snapshot.canonical_meta.runtime_id.as_deref()) || dot_metadata(
        snapshot.canonical_meta.cwd.as_deref().unwrap_or(""),
        snapshot.canonical_meta.title.as_deref().unwrap_or(""), "") {
        return Ok(SearchSource::Private { read_bytes });
    }
    if snapshot.revision == 0 && snapshot.messages.is_empty() {
        return Ok(SearchSource::Uninitialized);
    }
    Ok(SearchSource::Known { messages: snapshot.messages, read_bytes })
}

fn read_sql(header:&str,rows:&mut dyn Iterator<Item=io::Result<String>>,key:&SessionKey)->io::Result<(SearchSource,bool)>{
    let mut snapshot:TextSnapshot=serde_json::from_str(header).map_err(io::Error::other)?;
    if snapshot.key!=*key||!snapshot.messages.is_empty(){return Err(io::Error::new(io::ErrorKind::InvalidData,"history SQL snapshot owner mismatch"));}
    let mut read_bytes=header.len() as u64;
    if !snapshot.native_ext.take().unwrap_or_default().allowed()||!local_runtime(snapshot.canonical_meta.runtime_id.as_deref())||dot_metadata(snapshot.canonical_meta.cwd.as_deref().unwrap_or(""),snapshot.canonical_meta.title.as_deref().unwrap_or(""),""){
        return Ok((SearchSource::Private{read_bytes},false));
    }
    for row in rows{let row=row?;read_bytes=read_bytes.saturating_add(row.len() as u64);snapshot.messages.push(serde_json::from_str(&row).map_err(io::Error::other)?);}
    if snapshot.revision==0&&snapshot.messages.is_empty(){return Ok((SearchSource::Uninitialized,true))}
    Ok((SearchSource::Known{messages:snapshot.messages,read_bytes},true))
}

pub(super) fn snapshot_public(snapshot: &SessionSnapshot) -> bool {
    let visibility = Option::<Visibility>::deserialize(&snapshot.native_ext).ok();
    visibility.is_some_and(|v| v.unwrap_or_default().allowed())
        && local_runtime(snapshot.canonical_meta.runtime_id.as_deref())
        && !dot_metadata(snapshot.canonical_meta.cwd.as_deref().unwrap_or(""),
            snapshot.canonical_meta.title.as_deref().unwrap_or(""), "")
}

fn capture_loaded(snapshot: &SessionSnapshot) -> SearchSource {
    // Copy only this conversation's public fields while under the store read
    // lock. Folding/searching/snippet generation happens after releasing it,
    // so a large transcript cannot block other agents' message mutations.
    if !snapshot_public(snapshot) { return SearchSource::Private { read_bytes: 0 }; }
    if snapshot.revision == 0 && snapshot.messages.is_empty() { return SearchSource::Uninitialized; }
    let mut read_bytes = 0u64;
    let messages = snapshot.messages.iter().filter(|m| !m.streaming && (m.role.eq_ignore_ascii_case("user") || m.role.eq_ignore_ascii_case("assistant")))
        .map(|m| {
            let structured = m.role.eq_ignore_ascii_case("assistant") && !m.blocks.is_empty();
            let text = if structured { String::new() } else { m.text.clone() };
            let blocks = if structured {
                m.blocks.iter().map(|block| match block {
                    MessageBlock::Text { text, .. } => {
                        read_bytes = read_bytes.saturating_add(text.len() as u64);
                        TextBlock::Text { text: text.clone() }
                    },
                    _ => TextBlock::Other,
                }).collect()
            } else { Vec::new() };
            read_bytes = read_bytes.saturating_add(text.len() as u64);
            TextMessage { id: m.id.clone(), role: m.role.clone(), text, streaming: false, blocks }
        }).collect();
    SearchSource::Known { messages, read_bytes }
}

fn search_captured(messages: Vec<TextMessage>, read_bytes: u64, needle: &str, cancelled: &AtomicBool) -> SearchBody {
    let hit = messages.iter().rev().take_while(|_| !cancelled.load(Ordering::Relaxed)).find_map(|m| {
        if m.role.eq_ignore_ascii_case("assistant") && !m.blocks.is_empty() {
            m.blocks.iter().rev().find_map(|block| match block {
                TextBlock::Text { text } => message_hit(&m.id, &m.role, text, m.streaming, needle),
                TextBlock::Other => None,
            })
        } else { message_hit(&m.id, &m.role, &m.text, m.streaming, needle) }
    });
    // Some native directories have metadata only and no cached transcript.
    // Treat empty bodies as unavailable rather than promising a complete search.
    SearchBody { available: !messages.is_empty(), hit, read_bytes, ..Default::default() }
}

fn search_mirror(root: &Path, index: &ThreadIndex, key: &SessionKey, needle: &str, cancelled: &AtomicBool) -> io::Result<SearchBody> {
    // The older mirror did not record an AGY local/cloud or DSH
    // local/direct-account receipt. Without an authoritative native snapshot
    // those two owners cannot be safely distinguished. Report not cached
    // rather than searching a potentially different account's body.
    if matches!(key.provider, ProviderId::Agy | ProviderId::Dsh) { return Ok(SearchBody::default()); }
    let id = native_product_id(key);
    let thread = if index.threads.iter().any(|summary| summary.id == id && summary.native_key.as_ref() == Some(key)) {
        read_thread_file(root, &id)?
            .filter(|thread| thread.native_key.as_ref() == Some(key))
    } else { legacy_owned_thread(root, index, key)? };
    let Some(thread) = thread else { return Ok(SearchBody::default()); };
    if dot_metadata(&thread.workspace_uri, &thread.title, "") { return Ok(SearchBody::default()); }
    let partial = thread.messages.len() >= MAX_STORED_MESSAGES || thread.messages.iter().any(|m| m.content.chars().take(MAX_MESSAGE_CHARS).count() >= MAX_MESSAGE_CHARS);
    let read_bytes = thread.messages.iter().map(|m| (m.id.len()+m.content.len()+m.role.len()+m.agent.len()+m.model.len()) as u64).sum();
    let hit = search_messages_in(thread.messages.iter().map(|m: &UnifiedMessage| (m.id.as_str(),m.role.as_str(),m.content.as_str(),false)), needle, cancelled);
    Ok(SearchBody { available: !thread.messages.is_empty(), partial, hit, read_bytes })
}

fn search_messages_in<'a>(messages: impl DoubleEndedIterator<Item=(&'a str,&'a str,&'a str,bool)>,
    needle: &str, cancelled: &AtomicBool) -> Option<Hit> {
    // One most-recent real public matching message per conversation, in the
    // same order as the current history list. No synthetic IDs.
    for (id, role, text, streaming) in messages.rev() {
        if cancelled.load(Ordering::Relaxed) { return None; }
        if let Some(hit) = message_hit(id, role, text, streaming, needle) { return Some(hit); }
    }
    None
}

fn message_hit(id: &str, role: &str, text: &str, streaming: bool, needle: &str) -> Option<Hit> {
    if id.trim().is_empty() { return None; }
    let text = public_text(role, text, streaming)?;
    Some(Hit { message_id: id.to_owned(), snippet: matching_snippet(&text, needle)? })
}

fn public_text(role: &str, text: &str, streaming: bool) -> Option<String> {
    let mut visible = history_display_text(role, text, streaming)?;
    // Native realtime envelopes may contain a separate hidden transcript.
    if visible.trim_start().starts_with("<realtime_delegation") {
        visible = clean_history_title(&visible);
    }
    // Use the existing Markdown parser's reserved private markers (including
    // complete and truncated thought/tool/memory blocks), then generic HTML
    // comments. Merely dropping comment delimiters would expose old thoughts.
    static PRIVATE: OnceLock<regex::Regex> = OnceLock::new();
    let private = PRIVATE.get_or_init(|| regex::Regex::new(concat!(
        r"(?is)<(?:!--\s*)?thought[^>]*(?:>.*?(?:<(?:!--\s*)?/thought[^>]*>|\z)|\z)",
        r"|<(?:!--\s*)?error[^>]*(?:>.*?(?:<(?:!--\s*)?/error[^>]*>|\z)|\z)",
        r"|<tool_call[^>]*(?:>.*?(?:</tool_call>|\z)|\z)",
        r"|<execute_command[^>]*(?:>.*?(?:</execute_command>|\z)|\z)",
        r"|<web_search[^>]*(?:>.*?(?:</web_search>|\z)|\z)",
        r"|<read_url[^>]*(?:>.*?(?:</read_url>|\z)|\z)",
        r"|<ask_choices[^>]*(?:>.*?(?:</ask_choices>|\z)|\z)",
        r"|<user_choice[^>]*(?:>.*?(?:</user_choice>|\z)|\z)",
        r"|<antigem-expansion[^>]*(?:>.*?(?:</antigem-expansion>|\z)|\z)",
        r"|<attached-files[^>]*(?:>.*?(?:</attached-files>|\z)|\z)",
        r"|<transcript_delta[^>]*(?:>.*?(?:</transcript_delta>|\z)|\z)",
        r"|(?m:^[ \t]*(?:`{3,}|~{3,})(?:agclio-memory|antigem-memory)[^\n]*(?:\n.*?(?:^[ \t]*(?:`{3,}|~{3,})[ \t]*$|\z)|\z))",
        r"|<!--.*?(?:-->|\z)",
    )).expect("constant private history block patterns"));
    let clean = private.replace_all(&visible, " ");
    let mut result = String::with_capacity(clean.len());
    for word in clean.split_whitespace() {
        if !result.is_empty() { result.push(' '); }
        result.push_str(word);
    }
    (!result.is_empty()).then_some(result)
}

fn fold(text: &str) -> String {
    text.chars().flat_map(char::to_lowercase).collect()
}

fn matching_snippet(text: &str, needle: &str) -> Option<String> {
    let folded = fold(text);
    let position = folded.find(needle)?;
    // Case folding may expand a Unicode character; folded UTF-8 offsets
    // cannot be used as offsets into the original text.
    let mut folded_byte = 0usize;
    let mut first = 0usize;
    for ch in text.chars() {
        let next = folded_byte + ch.to_lowercase().map(char::len_utf8).sum::<usize>();
        if position < next { break; }
        folded_byte = next;
        first += 1;
    }
    let start = first.saturating_sub(48);
    let mut snippet = String::new();
    if start > 0 { snippet.push('…'); }
    let mut chars = text.chars().skip(start);
    snippet.extend(chars.by_ref().take(SNIPPET_CHARS));
    if chars.next().is_some() { snippet.push('…'); }
    Some(snippet)
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::session_runtime::types::ProviderId;
    use super::super::sync_thread_snapshot;

    fn key(profile: &str, provider: ProviderId, id: &str) -> SessionKey {
        SessionKey::validated(profile, provider, id).unwrap()
    }
    fn seed(store: &SessionStore, key: SessionKey, text: &str) {
        let mut snapshot = SessionSnapshot::empty(key);
        snapshot.messages = serde_json::from_value(json!([
            {"id":"old", "role":"user","text":text},
            {"id":"tool","role":"tool","text":"tool-secret"},
            {"id":"reasoning","role":"assistant","text":"actual prose", "thought":"thought-secret",
                "toolCalls":[], "blocks":[{"kind":"reasoning","text":"hidden-block"}]},
            {"id":"draft","role":"assistant","text":"draft-secret","streaming":true},
            {"id":"private","role":"user","text":"<antigem-expansion command=\"\">memory-secret</antigem-expansion><attached-files>file-secret</attached-files>"},
            {"id":"envelope","role":"user","text":"<realtime_delegation><input>语音</input><transcript_delta>transcript-secret</transcript_delta></realtime_delegation>"},
            {"id":"legacy","role":"assistant","text":"<!-- tool_call: comment-secret -->公开\n<!-- thought -->legacy-secret<!-- /thought -->\n<tool_call name='shell'>legacy-tool</tool_call>\n```agclio-memory\nprivate-fence\n```"},
            {"id":"structured","role":"assistant","text":"raw-not-visible","blocks":[{"kind":"text","text":"实际正文"},{"kind":"reasoning","text":"another-secret"}]}
        ])).unwrap();
        store.replace_snapshot(snapshot);
    }
    fn page(home: &Path, store: &SessionStore, candidates: Vec<SessionKey>, query: &str) -> io::Result<Vec<CandidateResult>> {
        search_page(home, "default", store, SearchRequest { query: query.to_owned(), candidates }, &AtomicBool::new(false))
    }

    #[test]
    fn unicode_snippets_point_to_real_messages_and_never_internal_blocks() {
        let home = tempfile::tempdir().unwrap();
        let store = SessionStore::new();
        let codex = key("default", ProviderId::Codex, "same");
        let claude = key("default", ProviderId::Claude, "same");
        seed(&store, codex.clone(), &format!("{}İ中文匹配🙂", "先前".repeat(100)));
        seed(&store, claude.clone(), "其他内容");
        let rows = page(home.path(), &store, vec![codex.clone(), claude], "i\u{307}中文匹配").unwrap();
        assert_eq!(rows[0].key, codex);
        let hit = rows[0].hit.as_ref().unwrap();
        assert_eq!(hit.message_id, "old");
        assert!(hit.snippet.contains("İ中文匹配🙂"));
        assert!(hit.snippet.starts_with('…'));
        assert!(rows[1].hit.is_none());
        for query in ["tool-secret","thought-secret","hidden-block","draft-secret","memory-secret","file-secret","transcript-secret","comment-secret","legacy-secret","legacy-tool","private-fence","raw-not-visible","another-secret"] {
            assert!(page(home.path(), &store, vec![codex.clone()], query).unwrap()[0].hit.is_none(), "{query}");
        }
        assert!(page(home.path(), &store, vec![codex.clone()], "语音").unwrap()[0].hit.is_some());
        assert_eq!(page(home.path(), &store, vec![codex.clone()], "实际正文").unwrap()[0].hit.as_ref().unwrap().message_id,"structured");
        assert!(page(home.path(), &store, vec![key("other",ProviderId::Codex,"same")], "中文").is_err());
        assert!(page(home.path(), &store, vec![codex.clone(),codex], "中文").is_err());
    }

    #[test]
    fn sql_private_header_never_steps_body_and_public_budget_counts_every_payload(){
        let home=tempfile::tempdir().unwrap();
        let live=SessionStore::with_home_dir(home.path().to_owned());
        let private=key("default",ProviderId::Codex,"private-sql-body");
        let public=key("default",ProviderId::Codex,"public-sql-body");
        for owner in [&private,&public]{
            let mut snapshot=SessionSnapshot::empty(owner.clone());
            snapshot.native_ext=json!({"hideFromConversationList":owner==&private});
            snapshot.messages=serde_json::from_value(json!([{"id":"m","role":"assistant","text":"public text","thought":"x".repeat(1024*1024)},{"id":"m2","role":"user","text":"second"}])).unwrap();
            live.replace_snapshot(snapshot);
        }
        drop(live);
        let conn=crate::services::app_db::open_write(&home.path().join("agent-data/profiles/default")).unwrap();
        let size=|id:&str| conn.query_row("SELECT length(CAST(header AS BLOB)) FROM runtime_snapshot WHERE conversation=?1",[id],|r|r.get::<_,i64>(0).map(|v|v as u64)).unwrap();
        let public_payload_size:u64=conn.query_row("SELECT sum(length(CAST(payload AS BLOB))) FROM runtime_message WHERE conversation=?1",[&public.conversation_id],|r|r.get::<_,i64>(0).map(|v|v as u64)).unwrap();
        // Corrupt the denied body's first payload and count. A drain would now
        // produce a type/count error, even though the header denies visibility.
        conn.execute("UPDATE runtime_message SET payload=x'00' WHERE conversation=?1 AND ordinal=0",[&private.conversation_id]).unwrap();
        conn.execute("DELETE FROM runtime_message WHERE conversation=?1 AND ordinal=1",[&private.conversation_id]).unwrap();
        let cold=SessionStore::with_home_dir(home.path().to_owned());
        let read=|owner:&SessionKey| cold.read_history_for_search(owner, |_|panic!("cold session materialized"), |_|panic!("unexpected legacy path"), |header,rows|read_sql(header,rows,owner));
        assert!(matches!(read(&private).unwrap(),Some(SearchSource::Private{read_bytes}) if read_bytes==size(&private.conversation_id)));
        assert!(matches!(read(&public).unwrap(),Some(SearchSource::Known{messages,read_bytes}) if messages.len()==2&&read_bytes==size(&public.conversation_id)+public_payload_size));
        conn.execute("DELETE FROM runtime_message WHERE conversation=?1 AND ordinal=1",[&public.conversation_id]).unwrap();
        assert!(read(&public).is_err(),"public path must enforce count consistency");
    }

    #[test]
    fn cold_mirror_and_snapshot_are_read_without_waking_or_crossing_owner() {
        let home = tempfile::tempdir().unwrap();
        let live = SessionStore::with_home_dir(home.path().to_owned());
        let cold_key = key("default",ProviderId::Dsh,"cold");
        let mut snapshot = SessionSnapshot::empty(cold_key.clone());
        snapshot.messages = serde_json::from_value(json!([{"id":"body","role":"assistant","text":"冷态旧正文"}])).unwrap();
        live.replace_snapshot(snapshot);
        drop(live);
        let cold = SessionStore::with_home_dir(home.path().to_owned());
        let mirror = key("default",ProviderId::Acp,"mirror");
        sync_thread_snapshot(home.path(), "default", mirror.provider, mirror.conversation_id.clone(),
            "title".into(), "acp".into(), "".into(), 1, vec![UnifiedMessage {
                id:"mirror-message".into(),role:"user".into(),content:"冷态旧正文".into(),
                agent:"acp".into(),model:"".into(),created_at:1,
            }], false).unwrap();
        let missing=key("default",ProviderId::Agy,"missing");
        let rows=page(home.path(), &cold, vec![cold_key.clone(), mirror.clone(), missing], "旧正文").unwrap();
        assert_eq!(rows[0].hit.as_ref().unwrap().message_id,"body");
        assert_eq!(rows[1].hit.as_ref().unwrap().message_id,"mirror-message");
        assert!(!rows[2].available);
        // A real deletion receipt, even with a stale body still present, wins.
        conversation_catalog::sync_mutate_row(home.path(),"default",cold_key.provider,cold_key.conversation_id.clone(),
            conversation_catalog::ConversationMutation::Delete).unwrap();
        assert!(!page(home.path(), &cold, vec![cold_key], "旧正文").unwrap()[0].available);
    }

    #[test]
    fn private_dot_hidden_and_malformed_saved_text_do_not_match() {
        let home=tempfile::tempdir().unwrap(); let store=SessionStore::new();
        let dot=key("default",ProviderId::Codex,"bound");
        seed(&store,dot.clone(),"private canary");
        let dir=home.path().join(".antigem_bridge/team-control/dot");
        std::fs::create_dir_all(&dir).unwrap();
        std::fs::write(dir.join("threads_index.json"),r#"{"threads":[{"id":"dot-room","boundBackendConversationIds":["bound"]}]}"#).unwrap();
        assert!(!page(home.path(),&store,vec![dot],"private canary").unwrap()[0].available);
        let hidden=key("default",ProviderId::Agy,"hidden");
        let mut snapshot=SessionSnapshot::empty(hidden.clone());
        snapshot.native_ext=json!({"hideFromConversationList":true});
        snapshot.messages=serde_json::from_value(json!([{"id":"h","role":"user","text":"private canary"}])).unwrap();
        store.replace_snapshot(snapshot);
        assert!(!page(home.path(),&store,vec![hidden],"private canary").unwrap()[0].available);
        assert_eq!(public_text("user","visible <antigem-expansion command=\"\">private",false).as_deref(),Some("visible"));
        assert_eq!(public_text("assistant","<!-- private",false),None);
        assert!(public_text("assistant","<attached-files>private</attached-files>",false).is_none());
    }

    #[test]
    fn remote_native_owners_are_not_searchable_through_shared_local_history() {
        let home = tempfile::tempdir().unwrap();
        let store = SessionStore::new();
        for (provider, ext) in [
            (ProviderId::Agy, json!({"cloudProjectId":"private-cloud"})),
            (ProviderId::Dsh, json!({"dshOwner":{"runtimeId":"dsh-remote-other-account"}})),
        ] {
            let k = key("default", provider, "same");
            let mut snapshot = SessionSnapshot::empty(k.clone());
            snapshot.native_ext = ext;
            snapshot.messages = serde_json::from_value(json!([{"id":"remote","role":"assistant","text":"remote canary"}])).unwrap();
            store.replace_snapshot(snapshot);
            assert!(!page(home.path(), &store, vec![k.clone()], "remote canary").unwrap()[0].available);
            sync_thread_snapshot(home.path(), "default", provider, k.conversation_id.clone(),
                "title".into(), provider.as_str().into(), "".into(), 1, vec![UnifiedMessage {
                    id:"remote".into(), role:"assistant".into(), content:"remote canary".into(),
                    agent:provider.as_str().into(), model:"".into(), created_at:1,
                }], false).unwrap();
            // If only a legacy mirror survives, remote/local provenance was
            // never persisted and cannot be inferred from its provider label.
            assert!(!page(home.path(), &SessionStore::new(), vec![k], "remote canary").unwrap()[0].available);
        }
    }

    #[tokio::test]
    async fn actual_search_route_uses_the_requested_profile_and_native_message_identity() {
        use tokio::io::{AsyncReadExt, AsyncWriteExt};
        let home = tempfile::tempdir().unwrap();
        let store = SessionStore::new();
        let first = key("default", ProviderId::Codex, "shared-id");
        let second = key("default", ProviderId::Claude, "shared-id");
        let other = key("other", ProviderId::Codex, "shared-id");
        seed(&store, first.clone(), "旧的中文正文");
        seed(&store, second.clone(), "different content");
        seed(&store, other.clone(), "foreign secret");
        let app: axum::Router = super::super::routes::<()>(
            SharedStoreState { home_dir: home.path().to_owned(), memory_namespace: None }, store);
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let address = listener.local_addr().unwrap();
        let server = tokio::spawn(async move { axum::serve(listener, app).await.unwrap(); });
        async fn request(address: std::net::SocketAddr, keys: Vec<SessionKey>, query: &str) -> (String, Value) {
            let body = json!({"query": query, "candidates": keys}).to_string();
            let mut socket = tokio::net::TcpStream::connect(address).await.unwrap();
            socket.write_all(format!(
                "POST /api/conversations/search HTTP/1.1\r\nHost: {address}\r\nContent-Type: application/json\r\nX-Agclio-Persistence-Environment: shared:default\r\nConnection: close\r\nContent-Length: {}\r\n\r\n{body}", body.len()
            ).as_bytes()).await.unwrap();
            let mut response = String::new();
            socket.read_to_string(&mut response).await.unwrap();
            let (headers, body) = response.split_once("\r\n\r\n").unwrap();
            (headers.to_owned(), serde_json::from_str(body).unwrap())
        }
        let (headers, payload) = request(address, vec![first.clone(), second], "中文").await;
        assert!(headers.starts_with("HTTP/1.1 200"));
        assert_eq!(payload["results"][0]["key"], serde_json::to_value(first).unwrap());
        assert_eq!(payload["results"][0]["hit"]["messageId"], "old");
        assert_eq!(payload["results"][1]["hit"], Value::Null);
        let (_, payload) = request(address, vec![other], "foreign").await;
        assert_eq!(payload["success"], false);
        assert!(payload.get("results").is_none());
        server.abort();
    }

    #[test]
    fn corrupt_or_deleted_transcripts_are_not_complete_and_cancelled_pages_are_not_results() {
        let home = tempfile::tempdir().unwrap();
        let store = SessionStore::new();
        let k = key("default", ProviderId::Opencode, "corrupt");
        sync_thread_snapshot(home.path(), "default", k.provider, k.conversation_id.clone(),
            "title".into(), "opencode".into(), "".into(), 1, vec![UnifiedMessage {
                id:"real-message".into(), role:"user".into(), content:"visible".into(),
                agent:"opencode".into(), model:"".into(), created_at:1,
            }], false).unwrap();
        let root = conversations_root(home.path(), "default");
        rusqlite::Connection::open(root.parent().unwrap().join("app.sqlite3")).unwrap().execute("UPDATE history_threads SET metadata='broken' WHERE id=?1",[native_product_id(&k)]).unwrap();
        assert!(!page(home.path(), &store, vec![k.clone()], "visible").unwrap()[0].available);
        let query = SearchRequest { query:"visible".into(), candidates:vec![k] };
        assert_eq!(search_page(home.path(), "default", &store, query, &AtomicBool::new(true)).unwrap_err().kind(), io::ErrorKind::Interrupted);
    }

    #[test]
    fn page_yields_after_real_budget_and_uses_prefix_cursor() {
        let home=tempfile::tempdir().unwrap(); let store=SessionStore::new();
        let first=key("default",ProviderId::Codex,"large");
        seed(&store,first.clone(),&"大".repeat(PAGE_READ_BUDGET as usize / 3 + 10));
        let next=key("default",ProviderId::Claude,"next");
        seed(&store,next.clone(),"匹配");
        let rows=page(home.path(),&store,vec![first.clone(),next.clone()],"匹配").unwrap();
        assert_eq!(rows.len(),1);
        assert_eq!(rows[0].key,first);
        assert_eq!(page(home.path(),&store,vec![next],"匹配").unwrap()[0].hit.as_ref().unwrap().message_id,"old");
    }
}
