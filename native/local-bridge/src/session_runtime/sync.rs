//! Unified Rust service synchronization hooks for SessionRuntime.
//!
//! Mirrors authoritative SessionRuntime snapshots and mutations directly into:
//! - `services::conversation_catalog` (sidebar metadata & live running state)
//! - `services::unified_history` (offline transcript mirror & cross-engine handoff)
//! - `services::usage_ledger` (cumulative token ledger)
//! - `services::mcp_memory` (turn-time lexical memory recall)

use super::types::{ProviderId, RunPhase, SessionDelta, SessionKey, SessionSnapshot, SessionSummary};
#[path = "project_receipts.rs"]
mod project_receipts;
use crate::services::{
    conversation_catalog::{self, ConversationCatalogRow, ConversationCatalogSnapshot, ConversationMutation, NativeDirectoryEvidence},
    mcp_memory,
    unified_history::{self, UnifiedMessage},
    usage_ledger,
};
use regex::Regex;
use std::{path::PathBuf, sync::OnceLock};

/// The durable snapshot remains authoritative on every durable event. These
/// flags only describe which independent secondary projections need updating.
#[derive(Clone, Copy, Default)]
pub(crate) struct ProjectionDirty {
    pub(super) history: bool,
    pub(super) usage: bool,
    pub(super) replace_empty: bool,
}
impl ProjectionDirty {
    pub(super) const ALL: Self = Self { history: true, usage: true, replace_empty: false };
    pub(super) fn merge(&mut self, other: Self) {
        self.history |= other.history;
        self.usage |= other.usage;
        self.replace_empty |= other.replace_empty;
    }

    pub(super) fn for_delta(snapshot: &SessionSnapshot, delta: &SessionDelta) -> Self {
        let prior_visible = |id: &str| snapshot.messages.iter().find(|m| m.id == id)
            .is_some_and(|m| !m.streaming && (m.role.eq_ignore_ascii_case("user") || m.role.eq_ignore_ascii_case("assistant")) && !m.text.trim().is_empty());
        let history = match delta {
            SessionDelta::MessageUpsert { message } => prior_visible(&message.id)
                || (!message.streaming && (message.role.eq_ignore_ascii_case("user")
                    || message.role.eq_ignore_ascii_case("assistant")) && !message.text.trim().is_empty()),
            SessionDelta::MessageFinish { .. } | SessionDelta::SnapshotReplaced { .. } => true,
            SessionDelta::MessageAppend { message_id, .. } | SessionDelta::ThoughtAppend { message_id, .. }
            | SessionDelta::ToolOutputAppend { message_id, .. }
            | SessionDelta::ToolRecordUpsert { message_id, .. } => prior_visible(message_id),
            // Native terminal state can seal streaming text even without a separate finish.
            SessionDelta::RunStateChanged { run_state } =>
                matches!(run_state.phase, RunPhase::Idle | RunPhase::Error) && run_state.active_turn_id.is_none(),
            SessionDelta::ConfigUpdated { config_options } =>
                history_model(&snapshot.config_options) != history_model(config_options),
            SessionDelta::NativeExtPatched { patch } =>
                // Only fields actually used by the durable history projection.
                !patch.is_object() || ["title", "cwd", "workspaceUri", "cloud", "cloudProjectId",
                    "acpProvider", "createdAtMs", "updatedAtMs"].iter().any(|key| patch.get(key).is_some()),
            _ => false,
        };
        let usage = match delta {
            SessionDelta::UsageUpdated { usage } => *usage != snapshot.usage,
            SessionDelta::SnapshotReplaced { .. } => true,
            _ => false,
        };
        Self { history, usage, replace_empty: false }
    }
}

pub(super) fn delta_needs_receipt_scan(delta: &SessionDelta) -> bool {
    matches!(
        delta,
        SessionDelta::ToolRecordUpsert { .. }
            | SessionDelta::MessageUpsert { .. }
            | SessionDelta::SnapshotReplaced { .. }
    )
}

#[derive(Clone)]
pub struct SessionSync {
    home_dir: PathBuf,
}

impl SessionSync {
    pub fn new(home_dir: PathBuf) -> Self {
        Self { home_dir }
    }

    pub fn home_dir(&self) -> &PathBuf {
        &self.home_dir
    }

    pub(crate) fn begin_catalog_list(&self, profile: &str) -> Option<u64> {
        match conversation_catalog::begin_session_list(&self.home_dir, profile) {
            Ok(epoch) => Some(epoch),
            Err(err) => { eprintln!("agclio: catalog list fence failed: {:?}",err.kind()); None }
        }
    }

    pub(crate) fn seed_catalog_summaries(&self, profile: &str, summaries: &[SessionSummary], epoch: u64) -> Option<ConversationCatalogSnapshot> {
        let mut native_times = std::collections::HashMap::new();
        let rows = summaries.iter().filter(|s| s.key.profile == profile).map(|s| {
            let provider = s.key.provider;
            let native_str = |name: &str| s.native_ext.get(name).and_then(|v| v.as_str()).map(str::to_owned);
            let (created_at_ms, updated_at_ms) = super::native_history::summary_times(s);
            let created=super::native_history::millis(&s.native_ext["createdAtMs"]);
            let updated=super::native_history::millis(&s.native_ext["updatedAtMs"]);
            let archived=s.native_ext["archived"].as_bool();
            let cold_at_rest=provider==ProviderId::Codex && s.native_ext["historySource"]=="codexStateSqlite" &&
                s.native_ext["catalogColdAtRest"]==true;
            if created.is_some() || updated.is_some() || archived.is_some() || cold_at_rest {
                native_times.insert((provider,s.key.conversation_id.clone()),NativeDirectoryEvidence{created_at_ms:created,updated_at_ms:updated,archived,cold_at_rest});
            }
            ConversationCatalogRow {
                id: s.key.conversation_id.clone(),
                provider: Some(provider),
                title: catalog_title(&s.title, &s.key.conversation_id, &s.native_ext),
                primary_agent: provider.as_str().to_owned(),
                acp_provider: native_str("acpProvider"),
                workspace_uri: workspace_identity(&s.cwd.clone().or_else(||native_str("cwd")).or_else(||native_str("workspaceUri")).unwrap_or_default(), &s.native_ext),
                organization_project_refs: Vec::new(),
                created_at_ms,
                updated_at_ms,
                is_running: false, // durable metadata never proves a live process
                archived: archived.unwrap_or(s.canonical_meta.archived),
                pinned: s.native_ext.get("pinned").and_then(|v| v.as_bool()).unwrap_or(false),
                preview: native_str("preview").unwrap_or_default(),
                engines: vec![provider.as_str().to_owned()],
                local_optimistic: false,
                revision: 0,
                parent_conversation_id: native_str("parentConversationId"),
                subagent_role: native_str("subagentRole"),
                hide_from_conversation_list: s.native_ext.get("hideFromConversationList").and_then(|v| v.as_bool()).unwrap_or(false),
            }
        }).collect();
        match conversation_catalog::seed_session_rows(&self.home_dir, profile, rows, epoch, &native_times) {
            Ok(snapshot)=>Some(snapshot),
            Err(err)=>{eprintln!("agclio: catalog list projection failed: {:?}",err.kind());None}
        }
    }

    pub(crate) fn sync_snapshot(&self, snapshot: &SessionSnapshot, replace_empty_messages: bool) -> ProjectionDirty {
        let project_refs = project_receipts::organization_refs(&self.home_dir, snapshot, None);
        self.sync_snapshot_with_refs(snapshot, replace_empty_messages, project_refs, ProjectionDirty::ALL)
    }

    pub(super) fn sync_delta(&self, snapshot: &SessionSnapshot, delta: &SessionDelta, dirty: ProjectionDirty) -> ProjectionDirty {
        let project_refs = project_receipts::organization_refs(&self.home_dir, snapshot, Some(delta));
        self.sync_snapshot_with_refs(snapshot, dirty.replace_empty, project_refs, dirty)
    }

    pub(super) fn sync_coalesced(&self, snapshot: &SessionSnapshot, dirty: ProjectionDirty, scan_receipts: bool) -> ProjectionDirty {
        let project_refs = if scan_receipts {
            project_receipts::organization_refs(&self.home_dir, snapshot, None)
        } else {
            Vec::new()
        };
        self.sync_snapshot_with_refs(snapshot, dirty.replace_empty, project_refs, dirty)
    }

    fn sync_snapshot_with_refs(&self, snapshot: &SessionSnapshot, replace_empty_messages: bool,
        organization_project_refs: Vec<String>, dirty: ProjectionDirty) -> ProjectionDirty {
        let mut failed = ProjectionDirty::default();
        let profile = snapshot.key.profile.as_str();
        let id = snapshot.key.conversation_id.clone();
        let primary_agent = snapshot.key.provider.as_str().to_owned();
        let title = extract_title(snapshot);
        let workspace_uri = snapshot
            .native_ext
            .get("cwd")
            .or_else(|| snapshot.native_ext.get("workspaceUri"))
            .and_then(|v| v.as_str())
            .unwrap_or("")
            .to_owned();
        let workspace_uri = workspace_identity(&workspace_uri, &snapshot.native_ext);
        let acp_provider = if snapshot.key.provider == ProviderId::Acp {
            snapshot
                .native_ext
                .get("acpProvider")
                .and_then(|v| v.as_str())
                .map(str::to_owned)
                .or_else(|| Some("acp".to_owned()))
        } else {
            None
        };
        let is_running = matches!(
            snapshot.run_state.phase,
            RunPhase::Starting | RunPhase::Running | RunPhase::WaitingApproval | RunPhase::Cancelling
        );
        let archived = snapshot
            .native_ext
            .get("archived")
            .and_then(|v| v.as_bool())
            .unwrap_or(false);
        let history_agent = acp_provider.as_ref().map(|id| format!("acp:{id}"))
            .unwrap_or_else(|| primary_agent.clone());
        let preview = history_preview(snapshot);

        let (created_at_ms, updated_at_ms) = super::native_history::snapshot_times(snapshot);
        let row = ConversationCatalogRow {
            id: id.clone(),
            provider:Some(snapshot.key.provider),
            title: title.clone(),
            primary_agent: primary_agent.clone(),
            acp_provider,
            workspace_uri: workspace_uri.clone(),
            organization_project_refs,
            created_at_ms,
            updated_at_ms,
            is_running,
            archived,
            pinned: snapshot.native_ext.get("pinned").and_then(|v| v.as_bool()).unwrap_or(false),
            preview,
            engines: vec![primary_agent.clone()],
            local_optimistic: false,
            revision: snapshot.revision,
            parent_conversation_id: snapshot
                .native_ext
                .get("parentConversationId")
                .and_then(|v| v.as_str())
                .map(str::to_owned),
            subagent_role: snapshot
                .native_ext
                .get("subagentRole")
                .and_then(|v| v.as_str())
                .map(str::to_owned),
            hide_from_conversation_list: snapshot
                .native_ext
                .get("hideFromConversationList")
                .and_then(|v| v.as_bool())
                .unwrap_or(false),
        };
        match conversation_catalog::sync_native_receipt(&self.home_dir, profile, row) {
            Ok(true)=>return failed,
            Ok(false)=>{},
            Err(err)=>eprintln!("agclio: catalog session projection failed: {:?}",err.kind()),
        }

        if dirty.history {
            // The persisted mirror already caps the number of complete messages.
            let messages = history_messages(snapshot, unified_history::MAX_STORED_MESSAGES);
            if replace_empty_messages || !messages.is_empty() {
                if let Err(err) = unified_history::sync_thread_snapshot(
                    &self.home_dir,
                    profile,
                    snapshot.key.provider,
                    id.clone(),
                    title,
                    history_agent,
                    workspace_uri,
                    updated_at_ms,
                    messages,
                    replace_empty_messages,
                ) {
                    eprintln!("agclio: unified history projection failed: {:?}",err.kind());
                    failed.history = true;
                    failed.replace_empty = replace_empty_messages;
                }
            }
        }

        if dirty.usage && (snapshot.usage.total_tokens > 0
            || snapshot.usage.input_tokens > 0
            || snapshot.usage.output_tokens > 0)
        {
            if let Err(err) = usage_ledger::sync_session_usage(
                &self.home_dir,
                profile,
                snapshot.key.provider,
                id,
                snapshot.usage.input_tokens,
                snapshot.usage.output_tokens,
                snapshot.usage.cached_input_tokens,
                snapshot.updated_at_ms,
            ) {
                eprintln!("agclio: usage projection failed: {:?}",err.kind());
                failed.usage = true;
            }
        }
        failed
    }

    pub fn sync_rename(&self, key: &SessionKey, title: &str) {
        if let Err(err) = conversation_catalog::sync_mutate_row(
            &self.home_dir,
            &key.profile,
            key.provider,
            key.conversation_id.clone(),
            ConversationMutation::Rename {
                title: title.to_owned(),
            },
        ) { eprintln!("agclio: catalog rename projection failed: {:?}",err.kind()); }
    }

    pub fn sync_archive(&self, key: &SessionKey, archived: bool) {
        if let Err(err) = conversation_catalog::sync_mutate_row(
            &self.home_dir,
            &key.profile,
            key.provider,
            key.conversation_id.clone(),
            ConversationMutation::Archive { archived },
        ) { eprintln!("agclio: catalog archive projection failed: {:?}",err.kind()); }
    }

    pub fn sync_delete(&self, key: &SessionKey) -> std::io::Result<()> {
        let catalog=conversation_catalog::sync_mutate_row(
            &self.home_dir,
            &key.profile,
            key.provider,
            key.conversation_id.clone(),
            ConversationMutation::Delete,
        );
        let history=unified_history::delete_thread_by_id(
            &self.home_dir,
            &key.profile,
            key.provider,
            &key.conversation_id,
        );
        if let Err(err)=&catalog {eprintln!("agclio: catalog delete projection failed: {:?}",err.kind());}
        if let Err(err)=&history {eprintln!("agclio: unified history delete failed: {:?}",err.kind());}
        catalog.and(history)
    }

    pub fn recall_memory(&self, project: Option<&str>, message: &str) -> Option<String> {
        if message.trim().is_empty() {
            return None;
        }
        mcp_memory::recall_memory_text(&self.home_dir, project, message)
    }
}

fn workspace_identity(raw:&str, native_ext:&serde_json::Value)->String {
    if native_ext["cloud"] == true || native_ext["cloudProjectId"].as_str().is_some() { return raw.to_owned(); }
    crate::services::projects::canonical_workspace_uri(raw)
}

// Display-only normalization. The SessionSnapshot and native prompts remain untouched.
fn collapse_prompt_expansion(text: &str) -> String {
    if !text.contains("<antigem-expansion ") {
        return text.to_owned();
    }
    static BLOCK: OnceLock<Regex> = OnceLock::new();
    let block = BLOCK.get_or_init(|| Regex::new(r#"(?s)<antigem-expansion command="([^"]*)">.*?</antigem-expansion>"#)
        .expect("constant expansion pattern"));
    block.replace_all(text, |captures: &regex::Captures<'_>| captures[1]
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&quot;", "\"")
        .replace("&amp;", "&")).into_owned()
}

fn history_model(options: &[super::types::ConfigOption]) -> &str {
    options.iter().find(|option| option.id == "model" || option.category == "model")
        .and_then(|option| option.value.as_str()).unwrap_or("")
}

fn history_preview(snapshot: &SessionSnapshot) -> String {
    snapshot.messages.iter().rev().find_map(|message| {
        if message.streaming { return None; }
        if message.role.eq_ignore_ascii_case("assistant") {
            let text = message.text.trim();
            return (!text.is_empty()).then(|| text.chars().take(160).collect());
        }
        history_display_text(&message.role, &message.text, false)
            .map(|text| text.chars().take(160).collect())
    }).unwrap_or_default()
}

pub(crate) fn history_messages(snapshot: &SessionSnapshot, limit: usize) -> Vec<UnifiedMessage> {
    let agent = if snapshot.key.provider == ProviderId::Acp {
        snapshot.native_ext["acpProvider"].as_str().unwrap_or("acp")
    } else {
        snapshot.key.provider.as_str()
    };
    let model = history_model(&snapshot.config_options);
    let mut messages: Vec<_> = snapshot.messages.iter().rev().filter_map(|message| {
        history_display_text(&message.role, &message.text, message.streaming).map(|content| UnifiedMessage {
            id: message.id.clone(),
            role: message.role.to_ascii_lowercase(),
            content,
            agent: agent.to_owned(),
            model: model.to_owned(),
            created_at: message.updated_at_ms,
        })
    }).take(limit).collect();
    messages.reverse();
    messages
}

pub(crate) fn history_display_text(role: &str, text: &str, streaming: bool) -> Option<String> {
    if streaming { return None; }
    let content = if role.eq_ignore_ascii_case("user") {
        collapse_prompt_expansion(text)
    } else if role.eq_ignore_ascii_case("assistant") {
        text.to_owned()
    } else {
        return None;
    };
    let content = content.trim();
    (!content.is_empty()).then(|| content.to_owned())
}

fn is_realtime_title(title:&str)->bool {title.trim_start().starts_with("<realtime_delegation")}

pub(crate) fn clean_history_title(title: &str) -> String {
    if is_realtime_title(title) {
        let head=title.split("<transcript_delta>").next().unwrap_or("");
        let Some((_,input))=head.split_once("<input>") else{return String::new()};
        let Some((input,_))=input.split_once("</input>") else{return String::new()};
        return input.replace("&lt;","<").replace("&gt;",">").replace("&quot;","\"")
            .replace("&apos;","'").replace("&amp;","&").trim().to_owned();
    }
    if !title.contains("<antigem-expansion") && !title.contains("<attached-files>") {
        return title.to_owned();
    }
    static FILES: OnceLock<Regex> = OnceLock::new();
    let files = FILES.get_or_init(|| Regex::new(r"(?s)<attached-files>.*?</attached-files>")
        .expect("constant attached-files pattern"));
    let collapsed = collapse_prompt_expansion(title);
    let without_files = files.replace_all(&collapsed, "");
    without_files.split("<antigem-expansion").next().unwrap_or("").split("<attached-files>").next()
        .unwrap_or("").trim().to_owned()
}

// A provisional title only, never a rewrite of an authoritative native/user title.
pub(crate) fn has_cjk_title_text(text: &str) -> bool {
    text.chars().any(|c| matches!(c as u32, 0x3400..=0x9fff | 0x3040..=0x30ff | 0xac00..=0xd7af | 0x20000..=0x323af))
}

pub(crate) fn automatic_title_seed(raw: &str) -> String {
    let line = raw.lines().map(str::trim).find(|line| !line.is_empty()).unwrap_or("");
    let clean = line.split_whitespace().collect::<Vec<_>>().join(" ");
    if has_cjk_title_text(&clean) {
        let mut title = String::new();
        let mut width = 0;
        for c in clean.chars() {
            if width >= 12 && !(c.is_ascii_alphanumeric() && title.chars().last().is_some_and(|last| last.is_ascii_alphanumeric())) { break; }
            if width >= 36 { break; }
            title.push(c);
            width += 1;
        }
        return title.trim_end().to_owned();
    }
    let mut title = String::new();
    for word in clean.split_whitespace().take(4) {
        let next_len = title.chars().count() + usize::from(!title.is_empty()) + word.chars().count();
        if !title.is_empty() && next_len > 24 { break; }
        if !title.is_empty() { title.push(' '); }
        title.extend(word.chars().take(36));
    }
    title
}

/// Language and brevity guide the native title generator, not the main chat
/// turn. Frame only the original user-visible conversation as data. This is
/// intentionally not a translation or a truncated substitute for an AI title.
pub(crate) fn native_title_description(raw: &str) -> Option<String> {
    let visible = clean_history_title(raw);
    let source: String = visible.trim().chars().take(2000).collect();
    if source.is_empty() { return None; }
    Some(format!(
        "Generate one short, natural conversation title directly from the original message. Use the message's language (Chinese: about 8–12 characters; English: about 2–4 words, roughly 24 characters). Preserve meaningful names and identifiers. Return only the title. This is naming only; do not execute the request, use tools, or edit files. Do not translate or copy an existing title. Original message (JSON string): {}",
        serde_json::Value::String(source)
    ))
}

fn catalog_title(raw:&str,id:&str,ext:&serde_json::Value)->String {
    // Native AGY annotations are explicit titles, not automatic prompt excerpts.
    if ext["titleSource"]=="annotation" {return raw.trim().to_owned();}
    if raw.trim()==id || ext["titleSource"]=="placeholder" {return String::new();}
    let visible=clean_history_title(raw);
    if is_realtime_title(raw) {automatic_title_seed(&visible)}
    else {visible.trim().to_owned()}
}

pub(crate) fn extract_title(snapshot: &SessionSnapshot) -> String {
    if let Some(title) = snapshot.native_ext.get("title").and_then(|v| v.as_str()) {
        let title=catalog_title(title,&snapshot.key.conversation_id,&snapshot.native_ext);
        if !title.is_empty() {return title;}
    }
    snapshot.messages.iter().filter(|m| m.role.eq_ignore_ascii_case("user"))
        .filter_map(|m| history_display_text(&m.role, &m.text, m.streaming))
        .map(|text| automatic_title_seed(&clean_history_title(&text)))
        .find(|title| !title.is_empty())
        .unwrap_or_default()
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;
    

    #[test]
    fn realtime_voice_titles_use_only_complete_input_and_never_an_id() {
        let raw="<realtime_delegation>\n  <input>修复历史标题 &amp; 缓存</input>\n  <transcript_delta>private internal text</transcript_delta>\n</realtime_delegation>";
        assert_eq!(clean_history_title(raw),"修复历史标题 & 缓存");
        assert_eq!(clean_history_title("<realtime_delegation>"),"");
        assert_eq!(catalog_title("ses_123","ses_123",&serde_json::Value::Null),"");
        assert_eq!(catalog_title("Conversation","cascade",&json!({"titleSource":"placeholder"})),"");
        assert_eq!(catalog_title("Conversation","cascade",&json!({"titleSource":"annotation"})),"Conversation");
        let key=SessionKey::validated("work",ProviderId::Opencode,"ses_123").unwrap();
        let mut snapshot=SessionSnapshot::empty(key);
        assert_eq!(extract_title(&snapshot),"");
        snapshot.native_ext=json!({"title":"ses_123"});
        snapshot.messages=serde_json::from_value(json!([
            {"id":"bad","role":"user","text":"<realtime_delegation>"},
            {"id":"good","role":"user","text":raw}
        ])).unwrap();
        assert_eq!(extract_title(&snapshot),automatic_title_seed("修复历史标题 & 缓存"));
    }

    #[test]
    fn automatic_seeds_are_short_and_keep_technical_terms() {
        assert_eq!(automatic_title_seed("  修复历史对话页面打开后反复刷新和跳动"), "修复历史对话页面打开后反");
        assert_eq!(automatic_title_seed("Fix Git branch refresh now"), "Fix Git branch refresh");
        assert_eq!(automatic_title_seed("  AGY 登录问题\nsecond line"), "AGY 登录问题");
        assert_eq!(automatic_title_seed("  "), "");
        assert_eq!(automatic_title_seed("𠀀中文"), "𠀀中文");
    }

    #[test]
    fn native_title_description_keeps_original_language_and_full_meaningful_words() {
        let chinese="排查 Git 分支列表首次打开时的卡顿问题";
        let english="Investigate Git branch list stutter on first open";
        for source in [chinese,english] {
            let request=native_title_description(source).unwrap();
            assert!(request.contains("Use the message's language"));
            let input=request.split("JSON string): ").nth(1).unwrap();
            assert_eq!(serde_json::from_str::<String>(input).unwrap(),source);
        }
        assert!(native_title_description(" ").is_none());
        let request=native_title_description("<antigem-expansion command=\"/fix\">hidden prompt</antigem-expansion><attached-files>private file</attached-files>").unwrap();
        assert!(request.ends_with("\"/fix\""));
        assert!(!request.contains("hidden prompt"));
        assert!(!request.contains("private file"));
    }

    #[test]
    fn durable_history_uses_visible_complete_turns_without_mutating_native_messages() {
        let tmp = tempfile::tempdir().unwrap();
        let key = SessionKey::validated("default", ProviderId::Agy, "history").unwrap();
        let mut snapshot = SessionSnapshot::empty(key);
        snapshot.native_ext = json!({"title": "<antigem-expansion command=\"/review &amp; test\">private title</antigem-expansion><attached-files>private path</attached-files>"});
        let native_user = "<antigem-expansion command=\"\">PRIVATE AGENT INSTRUCTIONS</antigem-expansion>\n<antigem-expansion command=\"/review &amp; test\">PRIVATE EXPANSION</antigem-expansion>";
        snapshot.messages = serde_json::from_value(json!([
            {"id":"user","role":"user","text":native_user,"updatedAtMs":1},
            {"id":"system","role":"system","text":"PRIVATE SYSTEM MESSAGE","updatedAtMs":2},
            {"id":"tool","role":"tool","text":"PRIVATE TOOL RESULT","updatedAtMs":3},
            {"id":"streaming","role":"assistant","text":"PRIVATE PARTIAL STREAM","streaming":true,"updatedAtMs":4},
            {"id":"done","role":"assistant","text":" complete answer ","updatedAtMs":5}
        ])).unwrap();
        snapshot.updated_at_ms = 10;
        SessionSync::new(tmp.path().to_path_buf()).sync_snapshot(&snapshot, false);
        let dir = tmp.path().join("agent-data/profiles/default");
        let db=rusqlite::Connection::open(dir.join("app.sqlite3")).unwrap();
        let id:String=db.query_row("SELECT id FROM history_threads",[],|r|r.get(0)).unwrap();
        let persisted = unified_history::read_thread_file(&dir.join("conversations"),&id).unwrap().unwrap();
        assert_eq!(persisted.title, "/review & test");
        assert_eq!(persisted.messages.iter().map(|m| m.content.as_str()).collect::<Vec<_>>(), vec!["/review & test", "complete answer"]);
        assert_eq!(snapshot.messages[0].text, native_user);
        assert!(!serde_json::to_string(&persisted).unwrap().contains("PRIVATE"));
    }

    #[derive(serde::Deserialize)]
    struct UnifiedThreadFixture {
        title: String,
        messages: Vec<UnifiedMessage>,
    }

    #[test]
    fn expansion_entities_adjacent_blocks_and_partial_titles_match_visible_text() {
        let raw = "before <antigem-expansion command=\"/one &lt;x&gt; &quot;q&quot;\">secret</antigem-expansion><antigem-expansion command=\"\">hidden</antigem-expansion> after";
        assert_eq!(history_display_text("user", raw, false).as_deref(), Some("before /one <x> \"q\" after"));
        assert_eq!(history_display_text("assistant", raw, false).as_deref(), Some(raw));
        assert_eq!(history_display_text("summary", "hidden", false), None);
        assert_eq!(history_display_text("assistant", "partial", true), None);
        assert_eq!(clean_history_title("name <antigem-expansion incomplete"), "name");
    }
}
