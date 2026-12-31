//! Unified Rust prompt pipeline: slash command expansion, global context injection,
//! and profile-isolated atomic persistence under `<home>/.agclio/prompts/<profile>.json`.

use super::{
    fs::atomic_save,
    mcp_memory::persistence_scope::shared_profile,
    storage::{reply_err, resolve_profile, ProfileLocks},
};
use axum::{
    extract::{DefaultBodyLimit, State},
    http::HeaderMap,
    response::{IntoResponse, Response},
    routing::{get, post},
    Json, Router,
};
use chrono::Utc;
use serde::{Deserialize, Serialize};
use serde_json::json;
use std::{fs, io, path::{Path, PathBuf}};

const MAX_BODY_BYTES: usize = 2 * 1024 * 1024;
const EXPANSION_TAG: &str = "antigem-expansion";

// Only an initial slash token can be a provider command; paths and prose cannot.
pub(crate) fn leading_slash_name(text: &str) -> Option<&str> {
    let name = text.trim_start().strip_prefix('/')?.split_whitespace().next()?;
    (!name.is_empty() && !name.contains(['/', '\\']) && !name.chars().any(char::is_control)).then_some(name)
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub(crate) struct ComposerPrepared {
    pub text: String,
    pub agy_native_slash: bool,
}

/// Text explicitly composed in an interactive client. The selected native driver's validation still applies.
pub(crate) async fn prepare_composer_text(
    home: Option<&Path>, profile: &str, provider: &str, text: &str, first_turn: bool,
    native_name: Option<&str>, native_commands: &[String],
) -> io::Result<ComposerPrepared> {
    prepare_composer_with_context(home, profile, provider, text, first_turn, native_name, native_commands, None).await
}

/// A native composer renders the profile catalog once. Existing clients can
/// also explicitly deliver a previously rendered block or omit ordinary context.
pub(crate) async fn prepare_composer_with_context(
    home: Option<&Path>, profile: &str, provider: &str, text: &str, first_turn: bool,
    native_name: Option<&str>, native_commands: &[String], delivery: Option<&ComposerContextDelivery>,
) -> io::Result<ComposerPrepared> {
    if let Some(name) = native_name {
        if !leading_slash_name(text).is_some_and(|token| token.eq_ignore_ascii_case(name)) {
            return Err(invalid_input("Native slash command does not match composed text"));
        }
        return Ok(ComposerPrepared { text: text.to_owned(), agy_native_slash: false });
    }
    if text.is_empty() { return Ok(ComposerPrepared { text: text.to_owned(), agy_native_slash: false }); }
    let owns_delivery = |value: &ComposerContextDelivery| validate_profile(profile).ok().as_deref() == Some(value.profile.as_str());
    // A rendered block from another profile must not be forwarded as though it
    // were the selected profile's instructions, nor suppress its catalog.
    if delivery.is_some_and(|intent| intent.render_mode != CatalogRenderMode::Native && !owns_delivery(intent)) {
        return Err(invalid_input("Composer context delivery belongs to another profile"));
    }
    let delivery = delivery.filter(|value| owns_delivery(value));
    let Some(home) = home else {
        let prefix = delivery.and_then(|value| render_composer_context(&[], value, first_turn));
        let text = prefix.map(|prefix|format!("{prefix}\n{text}")).unwrap_or_else(||text.to_owned());
        return Ok(ComposerPrepared { text, agy_native_slash: false });
    };
    let svc = PromptPipelineService::new(home.to_path_buf());
    let store = svc.read_store(profile).await?;
    let expanded = expand_slash_command_for_provider(text, &store.slash_commands, Some(provider), native_commands)?;
    if expanded.agy_native_slash {
        return Ok(ComposerPrepared { text: expanded.text, agy_native_slash: true });
    }
    let prefix = match delivery {
        Some(intent) => render_composer_context(&store.global_contexts, intent, first_turn),
        None => build_context_block(&store.global_contexts, first_turn, &[]).0,
    };
    let final_text = match prefix { Some(p) => format!("{p}\n{}", expanded.text), None => expanded.text };
    Ok(ComposerPrepared { text: final_text, agy_native_slash: false })
}

fn default_true() -> bool { true }
fn invalid_input(msg: &str) -> io::Error { io::Error::new(io::ErrorKind::InvalidInput, msg) }

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct SlashCommandEntry {
    pub name: String,
    #[serde(default)] pub description: String,
    pub template: String,
    #[serde(default)] pub builtin: bool,
    #[serde(default, alias = "providerScope")] pub provider_scope: Option<String>,
    #[serde(default)] pub plugin_id: String,
    #[serde(default)] pub skill: String,
}

#[derive(Debug, Clone, Copy, Serialize, Deserialize, PartialEq, Eq, Default)]
#[serde(rename_all = "snake_case")]
pub enum ContextFrequency {
    #[default]
    FirstTurn,
    EveryTurn,
    Manual,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct GlobalContextEntry {
    pub id: String,
    #[serde(default)] pub title: String,
    pub content: String,
    #[serde(default = "default_true")] pub enabled: bool,
    #[serde(default)] pub frequency: ContextFrequency,
    #[serde(default, alias = "updatedAtMs")] pub updated_at_ms: i64,
    #[serde(default, alias = "nativeOnly")] pub native_only: Option<bool>,
}


#[derive(Debug, Clone, Copy, Deserialize, PartialEq, Eq, Default)]
#[serde(rename_all = "snake_case")]
enum CatalogRenderMode {
    #[default]
    Native,
    AlreadyRendered,
    Omit,
}

#[derive(Debug, Clone, Deserialize)]
#[serde(rename_all = "camelCase")]
pub(crate) struct ComposerContextDelivery {
    profile: String,
    // Missing is the original native/default delivery contract.
    #[serde(default)]
    render_mode: CatalogRenderMode,
    #[serde(default)]
    send_first: bool,
    #[serde(default)]
    replace_first: bool,
    #[serde(default)]
    clear_first: bool,
    #[serde(default)]
    host_before: Option<String>,
    #[serde(default)]
    host_after: Vec<String>,
    /// An offline submission freezes the actual selected catalog at enqueue.
    #[serde(default)]
    catalog: Option<Vec<GlobalContextEntry>>,
    /// Live turns use the durable catalog plus only explicit pending UI edits.
    #[serde(default)]
    pending: Vec<PendingContextEdit>,
    /// Preserve explicitly native-only legacy entries when the older durable row has no marker.
    #[serde(default)]
    legacy_native_only: Vec<GlobalContextEntry>,
}

#[derive(Debug, Clone, Deserialize)]
struct PendingContextEdit {
    id: String,
    entry: Option<GlobalContextEntry>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct ExpandPromptRequest {
    #[serde(default)] pub profile: Option<String>,
    #[serde(default)] pub provider: Option<String>,
    #[serde(default, alias = "conversationId")] pub conversation_id: Option<String>,
    #[serde(alias = "rawText")] pub raw_text: String,
    #[serde(default, alias = "isFirstTurn")] pub is_first_turn: bool,
    #[serde(default, alias = "memorySnippets")] pub memory_snippets: Vec<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct ExpandPromptResponse {
    pub expanded_text: String,
    pub matched_slash: Option<String>,
    pub injected_context_ids: Vec<String>,
}

#[derive(Debug, Deserialize)]
#[serde(untagged)]
pub enum SlashMutationRequest {
    Save { save_command: SlashCommandEntry, #[serde(default)] previous_name: Option<String> },
    DeleteCommand { delete_command: SlashCommandKey },
    RestoreDefaults { restore_defaults: bool },
    ImportLegacy { import_legacy: Vec<SlashCommandEntry> },
    Delete { delete: String },
    Replace { commands: Vec<SlashCommandEntry> },
    Upsert { command: SlashCommandEntry },
    Direct(SlashCommandEntry),
}

#[derive(Debug, Deserialize)]
pub struct SlashCommandKey {
    name: String,
    #[serde(default)]
    provider_scope: Option<String>,
}

#[derive(Debug, Deserialize)]
#[serde(untagged)]
pub enum ContextMutationRequest {
    Delete { #[serde(alias = "deleteId", alias = "delete")] delete_id: String },
    Replace { #[serde(alias = "contexts")] entries: Vec<GlobalContextEntry> },
    Upsert { entry: GlobalContextEntry },
    Direct(GlobalContextEntry),
}

#[derive(Debug, Clone, Serialize, Deserialize)]
struct ProfilePromptStore {
    #[serde(default)] slash_commands: Vec<SlashCommandEntry>,
    #[serde(default)] slash_legacy_imported: bool,
    #[serde(default)] global_contexts: Vec<GlobalContextEntry>,
}

impl Default for ProfilePromptStore {
    fn default() -> Self {
        Self {
            slash_commands: builtin_slash_commands(),
            slash_legacy_imported: false,
            global_contexts: Vec::new(),
        }
    }
}

const LEGACY_AUTOMATION: &str = "Use Android Automation to do this on the user's phone: $ARGUMENTS\nIf that is empty or unclear, first ask the user what they want done, then continue.\n\n1. Verify Android Automation tools (android_get_ui_tree, android_screenshot, android_tap).\n2. Start with android_get_status; if off/locked, ask the user to unlock.\n3. Inspect UI tree/screenshot before acting, use latest element ids, and verify after each step.\n4. Respect permission mode; stop on refusal, timeout, pause or stop, and report final phone state.";

const PREVIOUS_AUTOMATION: &str = "Use Android Automation to do this on the user's phone: $ARGUMENTS\nIf the request is empty or unclear, ask first. Respect permissions. If locked or off, ask the user to unlock.\nFor UI context prefer android_get_ui_tree(compact=true). Use android_get_status for device state or android_screenshot for visual gaps.\nUse android_batch for predictable same-screen steps with known targets. Use single actions for navigation or uncertain outcomes.\nVerify and continue from the returned snapshot and latest ids. Read again only if needed. Stop on refusal, pause, stop or timeout. Never replay dispatched actions. Report the verified state or what remains uncertain.";

const PREVIOUS_AUTOMATION_V2: &str = "Use Android Automation on the user's phone: $ARGUMENTS\nClarify an unclear goal. Follow the user's permissions. Ask the user to unlock a locked or sleeping phone.\nStart with android_get_ui_tree(compact=true) for UI context. Use android_screenshot for visual details.\nGroup predictable same-screen steps with android_batch. Navigate one action at a time. Dispatch each action once.\nVerify results using the returned snapshot and continue with its latest ids. Report the outcome. On refusal, pause, stop or timeout, report progress and wait for the user.";

const PREVIOUS_AUTOMATION_V3: &str = "Complete on the user's phone: $ARGUMENTS\n- Start: open a known app/link directly via android_launch_app or android_open_intent (first step on an empty secondary display); otherwise call android_get_ui_tree(compact=true).\n- Read: use android_screenshot for visual details, android_get_status for display mode and screen state, android_list_apps for package names.\n- Act: chain same-screen steps with android_batch; use single actions for navigation and back via android_global_action(action=\"back\") or android_press_key(key=\"BACK\").\n- Continue: every action returns the updated compact snapshot and fresh element ids; reuse those ids and snapshot token directly.\n- Finish: pass expected_text with include_final_snapshot=false for a final text check, then report the verified result. On pause, stop, refusal or timeout, report progress to the user.";

const AUTOMATION: &str = concat!(
    "Complete on the user's phone: $ARGUMENTS\n",
    "- Start: open a known app/link directly via android_launch_app or android_open_intent (first step on an empty secondary display); otherwise call android_get_ui_tree(compact=true).\n",
    "- Read: use android_screenshot for visual details, android_get_status for display mode and screen state, android_list_apps for package names.\n",
    "- Act: chain same-screen steps with android_batch; use single actions for navigation and back via android_global_action(action=\"back\") or android_press_key(key=\"BACK\").\n",
    "- Continue: every action returns the updated compact snapshot and fresh element ids; reuse those ids and snapshot token directly.\n",
    "- Memory: saved app notes appear automatically on launch; use android_app_note(action=\"save\") only for reusable navigation paths, direct intents, or recurring quirks.\n",
    "- Finish: pass expected_text with include_final_snapshot=false for a final text check, then report the verified result. On pause, stop, refusal or timeout, report progress to the user."
);

fn is_retired_builtin_automation(entry: &SlashCommandEntry) -> bool {
    entry.builtin
        && entry.name.eq_ignore_ascii_case("automation")
        && entry.provider_scope.is_none()
        && entry.plugin_id.is_empty()
        && entry.skill.is_empty()
        && matches!(
            entry.template.as_str(),
            LEGACY_AUTOMATION | PREVIOUS_AUTOMATION | PREVIOUS_AUTOMATION_V2 | PREVIOUS_AUTOMATION_V3 | AUTOMATION
        )
}

fn prune_retired_builtin_automation(commands: &mut Vec<SlashCommandEntry>) {
    commands.retain(|entry| !is_retired_builtin_automation(entry));
}

pub fn builtin_slash_commands() -> Vec<SlashCommandEntry> {
    Vec::new()
}

fn validate_profile(raw: &str) -> io::Result<String> {
    let trimmed = raw.trim();
    let profile = trimmed.strip_prefix("shared:").unwrap_or(trimmed);
    if !shared_profile(profile) { return Err(invalid_input("invalid shared profile")); }
    Ok(profile.to_owned())
}

fn resolve_request_profile(headers: &HeaderMap, body_profile: Option<&str>) -> io::Result<String> {
    match body_profile.filter(|s| !s.trim().is_empty()) {
        Some(raw) => validate_profile(raw),
        None => resolve_profile(headers),
    }
}

fn validate_slash_entry(entry: &SlashCommandEntry) -> io::Result<()> {
    let name = entry.name.trim();
    let ok = !name.is_empty()
        && name.len() <= 48
        && name.as_bytes()[0].is_ascii_alphanumeric()
        && name.bytes().all(|b| b.is_ascii_alphanumeric() || b == b'_' || b == b'-');
    if !ok { return Err(invalid_input("slash command name must be 1-48 ASCII letters, digits, '_' or '-'")); }
    if name.eq_ignore_ascii_case("plu") { return Err(invalid_input("/plu is reserved for custom Agclio plugins")); }
    if entry.template.trim().is_empty() && entry.plugin_id.trim().is_empty() && entry.skill.trim().is_empty() {
        return Err(invalid_input("slash command must have text or a plugin/skill binding"));
    }
    Ok(())
}

fn validate_context_entry(entry: &GlobalContextEntry) -> io::Result<()> {
    if entry.id.trim().is_empty() || entry.id.len() > 128 {
        return Err(invalid_input("global context id must be 1-128 characters"));
    }
    Ok(())
}

fn apply_context_mutation(entries:&mut Vec<GlobalContextEntry>,mutation:ContextMutationRequest,now_ms:i64)->io::Result<()> {
    match mutation {
        ContextMutationRequest::Delete { delete_id } => {
            entries.retain(|e| e.id != delete_id.trim());
        }
        ContextMutationRequest::Replace { entries: mut replacement } => {
            for entry in &mut replacement {
                validate_context_entry(entry)?;
                if entry.updated_at_ms == 0 { entry.updated_at_ms = now_ms; }
            }
            *entries = replacement;
        }
        ContextMutationRequest::Upsert { mut entry } | ContextMutationRequest::Direct(mut entry) => {
            validate_context_entry(&entry)?;
            if entry.updated_at_ms == 0 { entry.updated_at_ms = now_ms; }
            if let Some(slot) = entries.iter_mut().find(|e| e.id == entry.id) {
                *slot = entry;
            } else {
                entries.push(entry);
            }
        }
    }
    Ok(())
}

fn normalize_scope(scope: Option<&str>) -> Option<String> {
    scope.map(str::trim).filter(|s| !s.is_empty() && !s.eq_ignore_ascii_case("all")).map(str::to_ascii_lowercase)
}

fn same_slash_key(entry: &SlashCommandEntry, name: &str, scope: Option<&str>) -> bool {
    entry.name.eq_ignore_ascii_case(name.trim()) &&
        normalize_scope(entry.provider_scope.as_deref()) == normalize_scope(scope)
}

fn provider_matches(scope: Option<&str>, provider: Option<&str>) -> bool {
    match normalize_scope(scope) {
        None => true,
        Some(target) => provider.map(str::trim).filter(|p| !p.is_empty()).is_some_and(|p| p.eq_ignore_ascii_case(&target)),
    }
}

/// Product context follows the existing hidden composer representation, so it
/// never becomes a visible user message or history title.
pub(crate) fn prepend_hidden_context(text: &str, body: &str) -> String {
    format!("{}\n{text}", expansion_block("", body))
}

fn expansion_block(command: &str, body: &str) -> String {
    let attr = command.replace('&', "&amp;").replace('"', "&quot;").replace('<', "&lt;").replace('>', "&gt;");
    let safe_body = body.replace(&format!("</{EXPANSION_TAG}>"), &format!("</{EXPANSION_TAG}\u{2060}>"));
    format!("<{EXPANSION_TAG} command=\"{attr}\">\n{safe_body}\n</{EXPANSION_TAG}>")
}

struct SlashExpansionResult {
    text: String,
    matched_slash: Option<String>,
    agy_native_slash: bool,
}

fn find_slash_command<'a>(
    commands: &'a [SlashCommandEntry],
    name: &str,
    provider: Option<&str>,
) -> Option<&'a SlashCommandEntry> {
    // Prefer an explicit provider-scoped match over an unscoped fallback.
    commands
        .iter()
        .find(|c| {
            c.name.eq_ignore_ascii_case(name)
                && normalize_scope(c.provider_scope.as_deref()).is_some()
                && provider_matches(c.provider_scope.as_deref(), provider)
        })
        .or_else(|| {
            commands.iter().find(|c| {
                c.name.eq_ignore_ascii_case(name) && normalize_scope(c.provider_scope.as_deref()).is_none()
            })
        })
}

fn valid_codex_plugin_id(id: &str) -> bool {
    let Some((left, right)) = id.split_once('@') else { return false; };
    !left.is_empty()
        && !right.is_empty()
        && !right.contains('@')
        && left.bytes().all(|b| b.is_ascii_alphanumeric() || b"_.-".contains(&b))
        && right.bytes().all(|b| b.is_ascii_alphanumeric() || b"_.-".contains(&b))
}

fn valid_codex_skill_path(path: &str) -> bool {
    path.starts_with('/') && path.ends_with("/SKILL.md") && !path.contains([')', '\r', '\n'])
}

fn codex_prompt_binding(cmd: &SlashCommandEntry) -> io::Result<String> {
    let plugin = cmd.plugin_id.trim();
    let skill = cmd.skill.trim();
    let mut links = Vec::new();
    if !plugin.is_empty() {
        if !valid_codex_plugin_id(plugin) {
            return Err(invalid_input(&format!(
                "提示词 /{} 的旧插件 ID 不属于 Codex，请在提示词设置中改为原生插件 ID。",
                cmd.name
            )));
        }
        let prefix = plugin.split('@').next().unwrap_or(plugin).replace('.', "-");
        links.push(format!("[${prefix}](plugin://{plugin})"));
    }
    if !skill.is_empty() {
        if !valid_codex_skill_path(skill) {
            return Err(invalid_input(&format!(
                "提示词 /{} 的 Skill 无法唯一匹配，请选择原生 Skill 路径。",
                cmd.name
            )));
        }
        links.push(format!("[$skill](skill://{skill})"));
    }
    Ok(links.join(" "))
}

fn is_valid_slash_token_name(name: &str) -> bool {
    !name.is_empty()
        && name.len() <= 48
        && name.as_bytes()[0].is_ascii_alphanumeric()
        && name.bytes().all(|b| b.is_ascii_alphanumeric() || b == b'_' || b == b'-')
}

/// Split raw text into `(is_expansion_block, slice)` segments so hidden context/attachment
/// blocks (`<antigem-expansion ...>...</antigem-expansion>`) are preserved verbatim and
/// never interfere with expanding visible user slash commands.
fn split_expansion_segments(raw_text: &str) -> Vec<(bool, &str)> {
    let open_prefix = format!("<{EXPANSION_TAG} ");
    let close_tag = format!("</{EXPANSION_TAG}>");
    let mut segments = Vec::new();
    let mut cursor = 0usize;
    while cursor < raw_text.len() {
        let Some(rel_start) = raw_text[cursor..].find(&open_prefix) else {
            segments.push((false, &raw_text[cursor..]));
            break;
        };
        let start = cursor + rel_start;
        if start > cursor {
            segments.push((false, &raw_text[cursor..start]));
        }
        let after_open = start + open_prefix.len();
        let Some(rel_end) = raw_text[after_open..].find(&close_tag) else {
            segments.push((false, &raw_text[start..]));
            break;
        };
        let end = after_open + rel_end + close_tag.len();
        segments.push((true, &raw_text[start..end]));
        cursor = end;
    }
    segments
}

fn expand_slash_command_for_provider(
    raw_text: &str,
    commands: &[SlashCommandEntry],
    provider: Option<&str>,
    native_commands: &[String],
) -> io::Result<SlashExpansionResult> {
    if !raw_text.contains('/') {
        return Ok(SlashExpansionResult { text: raw_text.to_owned(), matched_slash: None, agy_native_slash: false });
    }
    let is_agy = provider.is_some_and(|p| p.eq_ignore_ascii_case("agy"));
    let is_codex = provider.is_some_and(|p| p.eq_ignore_ascii_case("codex"));
    let segments = split_expansion_segments(raw_text);

    // If the first non-whitespace visible segment starts with an advertised native command,
    // that native command owns its entire argument string.
    if let Some((_, first_visible)) = segments.iter().find(|(is_block, s)| !*is_block && !s.trim().is_empty()) {
        if let Some(leading_name) = leading_slash_name(first_visible) {
            if native_commands.iter().any(|n| n.trim_start_matches('/').eq_ignore_ascii_case(leading_name)) {
                return Ok(SlashExpansionResult { text: raw_text.to_owned(), matched_slash: None, agy_native_slash: false });
            }
            // AGY explicitly invokes Skills by a leading native slash command without a synthetic wrapper.
            if is_agy {
                if let Some(cmd) = find_slash_command(commands, leading_name, provider) {
                    if !cmd.skill.trim().is_empty() {
                        let target = cmd.skill.trim().trim_start_matches('/');
                        let matches: Vec<&String> = native_commands
                            .iter()
                            .filter(|item| item.trim_start_matches('/') == target)
                            .collect();
                        if matches.len() != 1 {
                            return Err(invalid_input(&format!(
                                "提示词 /{} 的 AGY Skill 未在当前会话唯一匹配。请核对原生 Skill 名称及插件，必要时重新连接。",
                                cmd.name
                            )));
                        }
                        let raw_native = matches[0].trim();
                        let native_cmd = if raw_native.starts_with('/') {
                            raw_native.to_owned()
                        } else {
                            format!("/{raw_native}")
                        };
                        if native_cmd.len() <= 1 || native_cmd[1..].chars().any(|c| c.is_whitespace() || c.is_control()) {
                            return Err(invalid_input("AGY 未返回有效的原生命令。"));
                        }
                        let trimmed = first_visible.trim_start();
                        let args = trimmed
                            .find(char::is_whitespace)
                            .map(|idx| trimmed[idx..].trim())
                            .unwrap_or("");
                        let body = if cmd.template.contains("$ARGUMENTS") || cmd.template.contains("{{args}}") {
                            cmd.template.replace("$ARGUMENTS", args).replace("{{args}}", args)
                        } else {
                            [cmd.template.trim(), args]
                                .into_iter()
                                .filter(|part| !part.is_empty())
                                .collect::<Vec<_>>()
                                .join("\n")
                        };
                        let promoted = if body.is_empty() {
                            native_cmd
                        } else {
                            format!("{native_cmd} {body}")
                        };
                        return Ok(SlashExpansionResult {
                            text: promoted,
                            matched_slash: Some(cmd.name.clone()),
                            agy_native_slash: true,
                        });
                    }
                }
            }
        }
    }

    let mut out = String::with_capacity(raw_text.len());
    let mut first_matched: Option<String> = None;
    let mut changed = false;

    for (is_block, seg) in segments {
        if is_block || !seg.contains('/') {
            out.push_str(seg);
            continue;
        }
        let bytes = seg.as_bytes();
        let mut cursor = 0usize;
        let mut i = 0usize;
        while i < bytes.len() {
            if bytes[i] == b'/' {
                let prev_ok = i == 0 || seg[..i].chars().next_back().is_some_and(char::is_whitespace);
                if prev_ok {
                    let mut end = i + 1;
                    while end < bytes.len() && !seg[end..].chars().next().is_some_and(char::is_whitespace) {
                        end += seg[end..].chars().next().map_or(1, char::len_utf8);
                    }
                    let token = &seg[i..end];
                    let name = &token[1..];
                    if is_valid_slash_token_name(name) {
                        if let Some(cmd) = find_slash_command(commands, name, provider) {
                            let has_binding = !cmd.plugin_id.trim().is_empty() || !cmd.skill.trim().is_empty();
                            let extension = if is_codex && has_binding {
                                codex_prompt_binding(cmd)?
                            } else if is_agy && has_binding {
                                return Err(invalid_input(&format!(
                                    "提示词 /{} 绑定了 AGY 插件或 Skill，请从消息开头使用并绑定真实的 Skill。插件本身没有通用调用命令。",
                                    cmd.name
                                )));
                            } else if has_binding {
                                // Provider-native plugin/skill binding is not an executable generic text expansion.
                                i = end;
                                continue;
                            } else {
                                String::new()
                            };
                            let expansion = [extension.as_str(), cmd.template.as_str()]
                                .into_iter()
                                .filter(|part| !part.trim().is_empty())
                                .collect::<Vec<_>>()
                                .join("\n");
                            if expansion.is_empty() {
                                i = end;
                                continue;
                            }
                            out.push_str(&seg[cursor..i]);
                            if first_matched.is_none() {
                                first_matched = Some(cmd.name.clone());
                            }
                            changed = true;
                            if expansion.contains("$ARGUMENTS") || expansion.contains("{{args}}") {
                                let args = seg[end..].trim();
                                let body = expansion.replace("$ARGUMENTS", args).replace("{{args}}", args);
                                let label = if args.is_empty() { token.to_owned() } else { format!("{token} {args}") };
                                out.push_str(&expansion_block(&label, &body));
                                cursor = seg.len();
                                break;
                            } else {
                                out.push_str(&expansion_block(token, &expansion));
                                cursor = end;
                                i = end;
                                continue;
                            }
                        }
                    }
                    i = end;
                    continue;
                }
            }
            i += seg[i..].chars().next().map_or(1, char::len_utf8);
        }
        if cursor < seg.len() {
            out.push_str(&seg[cursor..]);
        }
    }

    Ok(SlashExpansionResult {
        text: if changed { out } else { raw_text.to_owned() },
        matched_slash: first_matched,
        agy_native_slash: false,
    })
}

fn catalog_user_section(
    entries: &[GlobalContextEntry],
    include: impl Fn(ContextFrequency) -> bool,
) -> (Option<String>, Vec<String>) {
    let mut ids = Vec::new();
    let mut blocks = Vec::new();
    for entry in entries {
        if !entry.enabled || entry.native_only.unwrap_or(false) || entry.content.trim().is_empty() ||
            !include(entry.frequency) { continue; }
        ids.push(entry.id.clone());
        blocks.push(if entry.title.trim().is_empty() { entry.content.trim().to_owned() }
            else { format!("### {}\n{}", entry.title.trim(), entry.content.trim()) });
    }
    ((!blocks.is_empty()).then(||format!("## User instructions\n{}",blocks.join("\n\n"))), ids)
}

fn effective_delivery_catalog(entries:&[GlobalContextEntry], intent:&ComposerContextDelivery)->Vec<GlobalContextEntry> {
    if let Some(frozen)=&intent.catalog {
        return frozen.iter().filter(|entry|validate_context_entry(entry).is_ok()).cloned().collect();
    }
    let mut out=entries.to_vec();
    for entry in &mut out {
        if entry.native_only.is_none() && intent.legacy_native_only.iter().any(|legacy| {
            legacy.native_only == Some(true) && entry.id == legacy.id && entry.title == legacy.title &&
                entry.content == legacy.content && entry.enabled == legacy.enabled && entry.frequency == legacy.frequency
        }) { entry.native_only = Some(true); }
    }
    for edit in &intent.pending {
        match &edit.entry {
            Some(entry) if entry.id==edit.id && validate_context_entry(entry).is_ok() => {
                apply_context_mutation(&mut out,ContextMutationRequest::Direct(entry.clone()),0).ok();
            }
            None if !edit.id.trim().is_empty() => {
                apply_context_mutation(&mut out,ContextMutationRequest::Delete{delete_id:edit.id.clone()},0).ok();
            }
            _=>{}
        }
    }
    out
}

fn render_composer_context(entries:&[GlobalContextEntry], intent:&ComposerContextDelivery, first_turn:bool)->Option<String>{
    if intent.render_mode != CatalogRenderMode::Native { return None; }
    let effective=effective_delivery_catalog(entries,intent);
    let first=intent.send_first||first_turn;
    let mut sections=Vec::new();
    if intent.clear_first {
        sections.push("[Agclio app context cleared. Continue with user and native instructions.]".to_owned());
    } else if first {
        if intent.replace_first { sections.push("[Agclio context replaces the previous version.]".to_owned()); }
        if let Some(host)=intent.host_before.as_ref().filter(|value|!value.trim().is_empty()){sections.push(host.clone());}
        if let Some(user)=catalog_user_section(&effective,|frequency|frequency==ContextFrequency::FirstTurn).0 {sections.push(user);}
        sections.extend(intent.host_after.iter().filter(|value|!value.trim().is_empty()).cloned());
    }
    if let Some(user)=catalog_user_section(&effective,|frequency|frequency==ContextFrequency::EveryTurn).0{sections.push(user);}
    (!sections.is_empty()).then(|| expansion_block("",&sections.join("\n\n")))
}

fn build_context_block(
    entries: &[GlobalContextEntry],
    is_first_turn: bool,
    memory_snippets: &[String],
) -> (Option<String>, Vec<String>) {
    let (user, injected_ids)=catalog_user_section(entries, |frequency|match frequency {
        ContextFrequency::FirstTurn=>is_first_turn,
        ContextFrequency::EveryTurn=>true,
        ContextFrequency::Manual=>false,
    });
    let mut sections:Vec<String>=user.into_iter().collect();
    let memories: Vec<String> = memory_snippets
        .iter()
        .map(|s| s.trim())
        .filter(|s| !s.is_empty())
        .map(|s| format!("- {s}"))
        .collect();
    if !memories.is_empty() { sections.push(format!("## Relevant memory\n{}", memories.join("\n"))); }

    let wrapped = (!sections.is_empty()).then(|| expansion_block("", &sections.join("\n\n")));
    (wrapped, injected_ids)
}

#[derive(Clone)]
pub struct PromptPipelineService {
    home_dir: PathBuf,
    locks: ProfileLocks,
}

impl PromptPipelineService {
    pub fn new(home_dir: PathBuf) -> Self {
        Self { home_dir, locks: ProfileLocks::new() }
    }

    pub fn routes<S: Clone + Send + Sync + 'static>(self) -> Router<S> {
        let limit = DefaultBodyLimit::max(MAX_BODY_BYTES);
        Router::new()
            .route("/api/v2/prompts/slash", get(get_slash_commands).post(post_slash_commands).layer(limit))
            .route("/api/v2/prompts/context", get(get_global_context).post(post_global_context).layer(limit))
            .route("/api/v2/prompts/expand", post(post_expand_prompt).layer(limit))
            .with_state(self)
    }

    fn store_path(&self, profile: &str) -> PathBuf {
        self.home_dir.join(".agclio").join("prompts").join(format!("{profile}.json"))
    }

    fn read_store_sync(path: &Path) -> io::Result<ProfilePromptStore> {
        match fs::read(path) {
            Ok(bytes) => {
                let mut store: ProfilePromptStore = serde_json::from_slice(&bytes)
                    .map_err(|e| io::Error::new(io::ErrorKind::InvalidData, e))?;
                prune_retired_builtin_automation(&mut store.slash_commands);
                Ok(store)
            }
            Err(err) if err.kind() == io::ErrorKind::NotFound => Ok(ProfilePromptStore::default()),
            Err(err) => Err(err),
        }
    }

    async fn read_store(&self, profile: &str) -> io::Result<ProfilePromptStore> {
        let profile = validate_profile(profile)?;
        let lock = self.locks.for_profile(&profile);
        let _guard = lock.read().await;
        let path = self.store_path(&profile);
        tokio::task::spawn_blocking(move || Self::read_store_sync(&path)).await.map_err(io::Error::other)?
    }

    async fn update_store<F, R>(&self, profile: &str, f: F) -> io::Result<R>
    where
        F: FnOnce(&mut ProfilePromptStore) -> io::Result<R> + Send + 'static,
        R: Send + 'static,
    {
        let profile = validate_profile(profile)?;
        let lock = self.locks.for_profile(&profile);
        let _guard = lock.write().await;
        let path = self.store_path(&profile);
        tokio::task::spawn_blocking(move || {
            let mut store = Self::read_store_sync(&path)?;
            let out = f(&mut store)?;
            let bytes = serde_json::to_vec_pretty(&store).map_err(io::Error::other)?;
            atomic_save(&path, &bytes)?;
            Ok(out)
        }).await.map_err(io::Error::other)?
    }

    pub async fn list_slash(&self, profile: &str) -> io::Result<Vec<SlashCommandEntry>> {
        Ok(self.read_store(profile).await?.slash_commands)
    }

    pub async fn mutate_slash(&self, profile: &str, mutation: SlashMutationRequest) -> io::Result<Vec<SlashCommandEntry>> {
        self.update_store(profile, move |store| {
            match mutation {
                SlashMutationRequest::Save { mut save_command, previous_name } => {
                    save_command.name = save_command.name.trim().to_owned();
                    validate_slash_entry(&save_command)?;
                    let scope = save_command.provider_scope.as_deref();
                    let previous = match previous_name {
                        Some(name) => Some(store.slash_commands.iter().position(|entry| {
                            same_slash_key(entry, &name, scope)
                        }).ok_or_else(|| invalid_input("the edited slash command no longer exists"))?),
                        None => None,
                    };
                    if store.slash_commands.iter().enumerate().any(|(i, entry)| {
                        Some(i) != previous && same_slash_key(entry, &save_command.name, scope)
                    }) {
                        return Err(invalid_input("that slash command already exists"));
                    }
                    save_command.builtin = builtin_slash_commands().iter().any(|entry| {
                        same_slash_key(entry, &save_command.name, save_command.provider_scope.as_deref())
                    });
                    if let Some(i) = previous {
                        store.slash_commands[i] = save_command;
                    } else {
                        store.slash_commands.push(save_command);
                    }
                }
                SlashMutationRequest::DeleteCommand { delete_command } => {
                    store.slash_commands.retain(|entry| !same_slash_key(
                        entry, &delete_command.name, delete_command.provider_scope.as_deref(),
                    ));
                }
                SlashMutationRequest::RestoreDefaults { restore_defaults } => {
                    if !restore_defaults { return Err(invalid_input("invalid default restore")); }
                    for builtin in builtin_slash_commands() {
                        if let Some(entry) = store.slash_commands.iter_mut().find(|entry| same_slash_key(
                            entry, &builtin.name, builtin.provider_scope.as_deref(),
                        )) {
                            *entry = builtin;
                        } else {
                            store.slash_commands.push(builtin);
                        }
                    }
                }
                SlashMutationRequest::ImportLegacy { mut import_legacy } => {
                    if !store.slash_legacy_imported {
                        prune_retired_builtin_automation(&mut import_legacy);
                        for entry in &mut import_legacy {
                            entry.name = entry.name.trim().to_owned();
                            validate_slash_entry(entry)?;
                        }
                        if store.slash_commands == builtin_slash_commands() {
                            store.slash_commands = import_legacy;
                        } else {
                            // An existing native list wins, including deliberate omissions. A
                            // legacy mirror did not carry plugin/skill; fill that data only when
                            // the native command is demonstrably the same record.
                            for entry in &mut store.slash_commands {
                                if entry.plugin_id.is_empty() && entry.skill.is_empty() {
                                    if let Some(legacy) = import_legacy.iter().find(|legacy| {
                                        same_slash_key(legacy, &entry.name, entry.provider_scope.as_deref())
                                            && legacy.template == entry.template && legacy.description == entry.description
                                    }) {
                                        entry.plugin_id.clone_from(&legacy.plugin_id);
                                        entry.skill.clone_from(&legacy.skill);
                                    }
                                }
                            }
                        }
                        store.slash_legacy_imported = true;
                    }
                }
                SlashMutationRequest::Delete { delete } => {
                    store.slash_commands.retain(|c| !c.name.eq_ignore_ascii_case(delete.trim()));
                }
                SlashMutationRequest::Replace { commands } => {
                    for cmd in &commands { validate_slash_entry(cmd)?; }
                    store.slash_commands = commands;
                }
                SlashMutationRequest::Upsert { command } | SlashMutationRequest::Direct(command) => {
                    validate_slash_entry(&command)?;
                    let scope = normalize_scope(command.provider_scope.as_deref());
                    if let Some(slot) = store.slash_commands.iter_mut().find(|c| {
                        c.name.eq_ignore_ascii_case(&command.name) && normalize_scope(c.provider_scope.as_deref()) == scope
                    }) {
                        *slot = command;
                    } else {
                        store.slash_commands.push(command);
                    }
                }
            }
            Ok(store.slash_commands.clone())
        }).await
    }

    pub async fn list_context(&self, profile: &str) -> io::Result<Vec<GlobalContextEntry>> {
        Ok(self.read_store(profile).await?.global_contexts)
    }

    pub async fn mutate_context(&self, profile: &str, mutation: ContextMutationRequest) -> io::Result<Vec<GlobalContextEntry>> {
        let now_ms = Utc::now().timestamp_millis();
        self.update_store(profile, move |store| {
            apply_context_mutation(&mut store.global_contexts, mutation, now_ms)?;
            Ok(store.global_contexts.clone())
        }).await
    }

    pub async fn expand(&self, profile: &str, req: &ExpandPromptRequest) -> io::Result<ExpandPromptResponse> {
        let store = self.read_store(profile).await?;
        let expanded =
            expand_slash_command_for_provider(&req.raw_text, &store.slash_commands, req.provider.as_deref(), &[])?;
        let (prefix, injected_context_ids) =
            build_context_block(&store.global_contexts, req.is_first_turn, &req.memory_snippets);
        let expanded_text = match prefix { Some(p) => format!("{p}\n{}", expanded.text), None => expanded.text };
        Ok(ExpandPromptResponse { expanded_text, matched_slash: expanded.matched_slash, injected_context_ids })
    }
}

pub fn routes<S: Clone + Send + Sync + 'static>(home_dir: PathBuf) -> Router<S> {
    PromptPipelineService::new(home_dir).routes()
}

fn reply_list<T: Serialize>(profile: &str, key: &str, res: io::Result<Vec<T>>) -> Response {
    match res {
        Ok(items) => Json(json!({ "success": true, "profile": profile, key: items })).into_response(),
        Err(err) => reply_err(err),
    }
}

async fn get_slash_commands(State(svc): State<PromptPipelineService>, headers: HeaderMap) -> Response {
    match resolve_profile(&headers) { Ok(p) => reply_list(&p, "commands", svc.list_slash(&p).await), Err(e) => reply_err(e) }
}

async fn post_slash_commands(State(svc): State<PromptPipelineService>, headers: HeaderMap, Json(req): Json<SlashMutationRequest>) -> Response {
    match resolve_profile(&headers) { Ok(p) => reply_list(&p, "commands", svc.mutate_slash(&p, req).await), Err(e) => reply_err(e) }
}

async fn get_global_context(State(svc): State<PromptPipelineService>, headers: HeaderMap) -> Response {
    match resolve_profile(&headers) { Ok(p) => reply_list(&p, "entries", svc.list_context(&p).await), Err(e) => reply_err(e) }
}

async fn post_global_context(State(svc): State<PromptPipelineService>, headers: HeaderMap, Json(req): Json<ContextMutationRequest>) -> Response {
    match resolve_profile(&headers) { Ok(p) => reply_list(&p, "entries", svc.mutate_context(&p, req).await), Err(e) => reply_err(e) }
}

async fn post_expand_prompt(State(svc): State<PromptPipelineService>, headers: HeaderMap, Json(req): Json<ExpandPromptRequest>) -> Response {
    let profile = match resolve_request_profile(&headers, req.profile.as_deref()) { Ok(p) => p, Err(e) => return reply_err(e) };
    match svc.expand(&profile, &req).await { Ok(resp) => Json(resp).into_response(), Err(e) => reply_err(e) }
}

#[cfg(test)] #[path = "prompt_pipeline_tests.rs"]
mod tests;
