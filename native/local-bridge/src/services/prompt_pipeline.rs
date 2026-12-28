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
    if let Some(name) = native_name {
        if !leading_slash_name(text).is_some_and(|token| token.eq_ignore_ascii_case(name)) {
            return Err(invalid_input("Native slash command does not match composed text"));
        }
        return Ok(ComposerPrepared { text: text.to_owned(), agy_native_slash: false });
    }
    if text.is_empty() { return Ok(ComposerPrepared { text: text.to_owned(), agy_native_slash: false }); }
    let Some(home) = home else { return Ok(ComposerPrepared { text: text.to_owned(), agy_native_slash: false }); };
    let svc = PromptPipelineService::new(home.to_path_buf());
    let store = svc.read_store(profile).await?;
    let expanded = expand_slash_command_for_provider(text, &store.slash_commands, Some(provider), native_commands)?;
    if expanded.agy_native_slash {
        return Ok(ComposerPrepared { text: expanded.text, agy_native_slash: true });
    }
    let (prefix, _) = build_context_block(&store.global_contexts, first_turn, &[]);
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

const LEGACY_AUTOMATION: &str = concat!(
    "Use Android Automation to do this on the user's phone: $ARGUMENTS\n",
    "If that is empty or unclear, first ask the user what they want done, then continue.\n\n",
    "1. Verify Android Automation tools (android_get_ui_tree, android_screenshot, android_tap).\n",
    "2. Start with android_get_status; if off/locked, ask the user to unlock.\n",
    "3. Inspect UI tree/screenshot before acting, use latest element ids, and verify after each step.\n",
    "4. Respect permission mode; stop on refusal, timeout, pause or stop, and report final phone state."
);

const PREVIOUS_AUTOMATION: &str = concat!(
    "Use Android Automation to do this on the user's phone: $ARGUMENTS\n",
    "If the request is empty or unclear, ask first. Respect permissions. If locked or off, ask the user to unlock.\n",
    "For UI context prefer android_get_ui_tree(compact=true). Use android_get_status for device state or android_screenshot for visual gaps.\n",
    "Use android_batch for predictable same-screen steps with known targets. Use single actions for navigation or uncertain outcomes.\n",
    "Verify and continue from the returned snapshot and latest ids. Read again only if needed. Stop on refusal, pause, stop or timeout. ",
    "Never replay dispatched actions. Report the verified state or what remains uncertain."
);

const AUTOMATION: &str = concat!(
    "Use Android Automation on the user's phone: $ARGUMENTS\n",
    "Clarify an unclear goal. Follow the user's permissions. Ask the user to unlock a locked or sleeping phone.\n",
    "Start with android_get_ui_tree(compact=true) for UI context. Use android_screenshot for visual details.\n",
    "Group predictable same-screen steps with android_batch. Navigate one action at a time. Dispatch each action once.\n",
    "Verify results using the returned snapshot and continue with its latest ids. Report the outcome. ",
    "On refusal, pause, stop or timeout, report progress and wait for the user."
);

fn upgrade_automation(entry: &mut SlashCommandEntry) {
    // A user-edited command can still carry the builtin flag.
    if entry.builtin && entry.name == "automation" && entry.provider_scope.is_none()
        && entry.plugin_id.is_empty() && entry.skill.is_empty()
        && matches!(entry.template.as_str(), LEGACY_AUTOMATION | PREVIOUS_AUTOMATION)
    {
        entry.template = AUTOMATION.to_owned();
    }
}

pub fn builtin_slash_commands() -> Vec<SlashCommandEntry> {
    vec![SlashCommandEntry {
        name: "automation".to_owned(),
        description: "使用安卓自动化工具控制此手机（读取屏幕、点击、输入、打开应用）".to_owned(),
        template: AUTOMATION.to_owned(),
        builtin: true,
        provider_scope: None,
        plugin_id: String::new(),
        skill: String::new(),
    }]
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

fn build_context_block(
    entries: &[GlobalContextEntry],
    is_first_turn: bool,
    memory_snippets: &[String],
) -> (Option<String>, Vec<String>) {
    let mut injected_ids = Vec::new();
    let mut blocks = Vec::new();

    for entry in entries {
        if !entry.enabled || entry.native_only.unwrap_or(false) || entry.content.trim().is_empty() { continue; }
        let include = match entry.frequency {
            ContextFrequency::FirstTurn => is_first_turn,
            ContextFrequency::EveryTurn => true,
            ContextFrequency::Manual => false,
        };
        if !include { continue; }
        injected_ids.push(entry.id.clone());
        blocks.push(if entry.title.trim().is_empty() {
            entry.content.trim().to_owned()
        } else {
            format!("### {}\n{}", entry.title.trim(), entry.content.trim())
        });
    }

    let mut sections = Vec::new();
    if !blocks.is_empty() { sections.push(format!("## User instructions\n{}", blocks.join("\n\n"))); }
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
                store.slash_commands.iter_mut().for_each(upgrade_automation);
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
                        for entry in &mut import_legacy {
                            entry.name = entry.name.trim().to_owned();
                            validate_slash_entry(entry)?;
                            upgrade_automation(entry);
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
            match mutation {
                ContextMutationRequest::Delete { delete_id } => {
                    store.global_contexts.retain(|e| e.id != delete_id.trim());
                }
                ContextMutationRequest::Replace { mut entries } => {
                    for entry in &mut entries {
                        validate_context_entry(entry)?;
                        if entry.updated_at_ms == 0 { entry.updated_at_ms = now_ms; }
                    }
                    store.global_contexts = entries;
                }
                ContextMutationRequest::Upsert { mut entry } | ContextMutationRequest::Direct(mut entry) => {
                    validate_context_entry(&entry)?;
                    if entry.updated_at_ms == 0 { entry.updated_at_ms = now_ms; }
                    if let Some(slot) = store.global_contexts.iter_mut().find(|e| e.id == entry.id) {
                        *slot = entry;
                    } else {
                        store.global_contexts.push(entry);
                    }
                }
            }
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

#[cfg(test)]
mod tests {
    use super::*;
    use crate::services::storage::ENV_HEADER;
    use axum::http::HeaderValue;

    fn expand_req(raw_text: &str, provider: Option<&str>, is_first_turn: bool, memory: &[&str]) -> ExpandPromptRequest {
        ExpandPromptRequest {
            profile: None, provider: provider.map(str::to_owned), conversation_id: Some("conv-1".to_owned()),
            raw_text: raw_text.to_owned(), is_first_turn, memory_snippets: memory.iter().map(|s| (*s).to_owned()).collect(),
        }
    }

    fn ctx(id: &str, title: &str, content: &str, enabled: bool, frequency: ContextFrequency) -> GlobalContextEntry {
        GlobalContextEntry { id: id.to_owned(), title: title.to_owned(), content: content.to_owned(), enabled, frequency, updated_at_ms: 1000, native_only: Some(false) }
    }

    #[test]
    fn legacy_context_delivery_is_unknown_until_explicit_edit() {
        let row: GlobalContextEntry = serde_json::from_value(json!({"id":"old","content":"body"})).unwrap();
        assert_eq!(row.native_only, None);
        let row: GlobalContextEntry = serde_json::from_value(json!({"id":"old","content":"body","native_only":false})).unwrap();
        assert_eq!(row.native_only, Some(false));
    }

    #[tokio::test]
    async fn native_file_context_is_persisted_but_not_injected_into_composer() {
        let dir = tempfile::tempdir().unwrap();
        let svc = PromptPipelineService::new(dir.path().to_owned());
        let mut native = ctx("file", "", "native file only", true, ContextFrequency::EveryTurn);
        native.native_only = Some(true);
        svc.mutate_context("default", ContextMutationRequest::Direct(native)).await.unwrap();
        assert_eq!(svc.list_context("default").await.unwrap()[0].native_only, Some(true));
        assert!(!svc.expand("default", &expand_req("hello", None, true, &[])).await.unwrap().expanded_text.contains("native file only"));
    }

    #[tokio::test]
    async fn composer_native_command_owns_exact_text_before_shortcuts_and_context() {
        let dir = tempfile::tempdir().unwrap();
        let svc = PromptPipelineService::new(dir.path().to_owned());
        svc.mutate_context("default", ContextMutationRequest::Direct(ctx(
            "global", "", "do not prefix a native command", true, ContextFrequency::EveryTurn,
        ))).await.unwrap();
        let raw = "  /automation  line one\nline two  ";
        let prepare = |text, name| prepare_composer_text(Some(dir.path()), "default", "acp", text, true, name, &[]);
        assert_eq!(prepare(raw, Some("automation")).await.unwrap().text, raw);
        let ordinary = prepare(raw, None).await.unwrap().text;
        assert!(ordinary.contains("do not prefix a native command"));
        assert_ne!(ordinary, raw);
        assert!(prepare(raw, Some("different")).await.is_err());
        assert!(prepare("/home/work file", Some("home")).await.is_err());
    }

    #[test]
    fn upgrade_only_stock_automation_template() {
        let mut stock = builtin_slash_commands().remove(0);
        stock.template = LEGACY_AUTOMATION.to_owned();
        let mut custom = stock.clone();
        custom.template.push_str(" Custom instructions.");
        let mut scoped = stock.clone();
        scoped.provider_scope = Some("codex".to_owned());
        let mut previous = stock.clone();
        previous.template = PREVIOUS_AUTOMATION.to_owned();
        upgrade_automation(&mut previous);
        assert_eq!(previous.template, AUTOMATION);
        upgrade_automation(&mut stock);
        upgrade_automation(&mut custom);
        upgrade_automation(&mut scoped);
        assert_eq!(stock.template, AUTOMATION);
        assert!(custom.template.ends_with(" Custom instructions."));
        assert_eq!(scoped.template, LEGACY_AUTOMATION);
    }

    #[tokio::test]
    async fn slash_expansion_replaces_arguments_and_respects_provider_scope() {
        let dir = tempfile::tempdir().unwrap();
        let svc = PromptPipelineService::new(dir.path().to_path_buf());

        let builtin = svc.expand("default", &expand_req("/automation open wifi settings", Some("codex"), false, &[])).await.unwrap();
        assert_eq!(builtin.matched_slash.as_deref(), Some("automation"));
        assert!(builtin.expanded_text.contains("open wifi settings"));
        assert!(builtin.expanded_text.contains("compact=true"));
        assert!(builtin.expanded_text.contains("android_batch"));
        assert!(!builtin.expanded_text.contains("$ARGUMENTS"));

        svc.mutate_slash("default", SlashMutationRequest::Direct(SlashCommandEntry {
            name: "review".to_owned(), description: "Review patch".to_owned(),
            template: "Inspect carefully: {{args}}".to_owned(), builtin: false, provider_scope: Some("claude".to_owned()),
            plugin_id: String::new(), skill: String::new(),
        })).await.unwrap();

        let matched = svc.expand("default", &expand_req("/review src/main.rs", Some("claude"), false, &[])).await.unwrap();
        assert_eq!(matched.matched_slash.as_deref(), Some("review"));
        assert!(matched.expanded_text.contains("Inspect carefully: src/main.rs"));
        assert!(!matched.expanded_text.contains("{{args}}"));

        let wrong = svc.expand("default", &expand_req("/review src/main.rs", Some("codex"), false, &[])).await.unwrap();
        assert_eq!(wrong.matched_slash, None);
        assert_eq!(wrong.expanded_text, "/review src/main.rs");
    }

    #[tokio::test]
    async fn context_frequency_filters_first_vs_subsequent_turns_and_merges_memory() {
        let dir = tempfile::tempdir().unwrap();
        let svc = PromptPipelineService::new(dir.path().to_path_buf());

        svc.mutate_context("default", ContextMutationRequest::Replace {
            entries: vec![
                ctx("ctx-first", "Intro", "Only on first turn", true, ContextFrequency::FirstTurn),
                ctx("ctx-every", "Rule", "Always concise", true, ContextFrequency::EveryTurn),
                ctx("ctx-manual", "Manual", "Do not auto inject", true, ContextFrequency::Manual),
                ctx("ctx-disabled", "Off", "Disabled content", false, ContextFrequency::EveryTurn),
            ],
        }).await.unwrap();

        let first = svc.expand("default", &expand_req("hello", None, true, &["User prefers Rust", "  "])).await.unwrap();
        assert_eq!(first.injected_context_ids, vec!["ctx-first", "ctx-every"]);
        assert!(first.expanded_text.contains("Only on first turn"));
        assert!(first.expanded_text.contains("Always concise"));
        assert!(first.expanded_text.contains("User prefers Rust"));
        assert!(!first.expanded_text.contains("Do not auto inject"));
        assert!(!first.expanded_text.contains("Disabled content"));

        let next = svc.expand("default", &expand_req("follow up", None, false, &[])).await.unwrap();
        assert_eq!(next.injected_context_ids, vec!["ctx-every"]);
        assert!(!next.expanded_text.contains("Only on first turn"));
        assert!(next.expanded_text.contains("Always concise"));
        assert!(next.expanded_text.ends_with("follow up"));
    }

    #[tokio::test]
    async fn profile_isolation_persists_separately_and_rejects_invalid_profiles() {
        let dir = tempfile::tempdir().unwrap();
        let svc = PromptPipelineService::new(dir.path().to_path_buf());

        svc.mutate_context("work", ContextMutationRequest::Direct(
            ctx("w1", "Work", "Work guidelines", true, ContextFrequency::EveryTurn),
        )).await.unwrap();
        svc.mutate_context("personal", ContextMutationRequest::Direct(
            ctx("p1", "Personal", "Personal notes", true, ContextFrequency::EveryTurn),
        )).await.unwrap();

        assert!(dir.path().join(".agclio/prompts/work.json").is_file());
        assert!(dir.path().join(".agclio/prompts/personal.json").is_file());
        assert_eq!(svc.list_context("work").await.unwrap()[0].id, "w1");
        assert_eq!(svc.list_context("personal").await.unwrap()[0].id, "p1");

        let mut headers = HeaderMap::new();
        headers.insert(ENV_HEADER, HeaderValue::from_static("shared:work"));
        assert_eq!(resolve_request_profile(&headers, None).unwrap(), "work");
        assert!(svc.list_context("../escape").await.is_err());
        assert!(svc.list_context("").await.is_err());
    }

    #[tokio::test]
    async fn slash_catalog_owns_plugin_metadata_and_commits_renames_atomically() {
        let dir = tempfile::tempdir().unwrap();
        let svc = PromptPipelineService::new(dir.path().to_path_buf());
        let mutation = |payload| serde_json::from_value::<SlashMutationRequest>(payload).unwrap();
        let original = json!({"name":"deploy","description":"Preview","template":"",
            "plugin_id":"dev@local","skill":"/skills/deploy/SKILL.md"});
        let occupied = json!({"name":"review","template":"Review the changes"});

        svc.mutate_slash("work", mutation(json!({"save_command":original}))).await.unwrap();
        svc.mutate_slash("work", mutation(json!({"save_command":occupied}))).await.unwrap();
        let mut renamed = original.clone();
        renamed["name"] = json!("review");
        assert!(svc.mutate_slash("work", mutation(json!({
            "save_command":renamed, "previous_name":"deploy"
        }))).await.is_err());
        assert!(svc.list_slash("work").await.unwrap().iter().any(|entry| entry.name == "deploy"));

        renamed["name"] = json!("ship");
        let commands = svc.mutate_slash("work", mutation(json!({
            "save_command":renamed, "previous_name":"deploy"
        }))).await.unwrap();
        assert!(commands.iter().all(|entry| entry.name != "deploy"));
        let reopened = PromptPipelineService::new(dir.path().to_path_buf());
        let actual = reopened.list_slash("work").await.unwrap();
        let serialized = serde_json::to_value(actual.iter().find(|entry| entry.name == "ship").unwrap()).unwrap();
        assert_eq!(serialized["plugin_id"], "dev@local");
        assert_eq!(serialized["skill"], "/skills/deploy/SKILL.md");
        assert!(reopened.list_slash("default").await.unwrap().iter().all(|entry| entry.name != "ship"));
    }

    #[tokio::test]
    async fn slash_legacy_import_preserves_intentional_deletions_and_native_records() {
        let dir = tempfile::tempdir().unwrap();
        let svc = PromptPipelineService::new(dir.path().to_path_buf());
        let mutation = |payload| serde_json::from_value::<SlashMutationRequest>(payload).unwrap();
        let backup = json!([{"name":"retained","template":"legacy"}]);
        svc.mutate_slash("work", mutation(json!({"import_legacy":backup}))).await.unwrap();
        assert_eq!(svc.list_slash("work").await.unwrap().iter().map(|c| c.name.as_str()).collect::<Vec<_>>(),
            vec!["retained"]);
        svc.mutate_slash("work", mutation(json!({"delete_command":{"name":"retained"}}))).await.unwrap();
        svc.mutate_slash("work", mutation(json!({"import_legacy":backup}))).await.unwrap();
        assert!(svc.list_slash("work").await.unwrap().is_empty());

        svc.mutate_slash("main", mutation(json!({"commands":[
            {"name":"existing","template":"native","description":"Reference"},
            {"name":"scoped","template":"another profile tool","provider_scope":"codex"}
        ]}))).await.unwrap();
        svc.mutate_slash("main", mutation(json!({"import_legacy":[
            {"name":"existing","template":"native","description":"Reference","plugin_id":"local"},
            {"name":"removed","template":"stale"}
        ]}))).await.unwrap();
        let commands = svc.mutate_slash("main", mutation(json!({"restore_defaults":true}))).await.unwrap();
        assert!(commands.iter().any(|entry| entry.name == "automation"));
        assert!(commands.iter().any(|entry| entry.name == "scoped"));
        assert!(commands.iter().all(|entry| entry.name != "removed"));
        let entry = commands.iter().find(|entry| entry.name == "existing").unwrap();
        assert_eq!(serde_json::to_value(entry).unwrap()["plugin_id"], "local");
    }

    #[tokio::test]
    async fn composer_expands_mid_sentence_commands_outside_hidden_blocks_and_binds_codex_and_agy() {
        let dir = tempfile::tempdir().unwrap();
        let svc = PromptPipelineService::new(dir.path().to_path_buf());
        let mutation = |payload| serde_json::from_value::<SlashMutationRequest>(payload).unwrap();
        svc.mutate_slash("default", mutation(json!({"commands": [
            {"name": "fix", "template": "Fix this bug: $ARGUMENTS"},
            {"name": "review", "template": "Review carefully."},
            {"name": "codexbind", "template": "Run task", "plugin_id": "greet@market", "skill": "/one/SKILL.md"},
            {"name": "codexbad", "template": "Run task", "plugin_id": "legacy"},
            {"name": "mine", "template": "focus on $ARGUMENTS", "skill": "deploy"}
        ]}))).await.unwrap();

        // Hidden context + attachment blocks must not block visible slash expansion.
        let wrapped = "<antigem-expansion command=\"\">\nctx\n</antigem-expansion>\nplease /fix login crash\n\n<antigem-expansion command=\"\">\n<attached-files>a.txt</attached-files>\n</antigem-expansion>";
        let prepared = prepare_composer_text(Some(dir.path()), "default", "claude", wrapped, false, None, &[]).await.unwrap();
        assert!(!prepared.agy_native_slash);
        assert!(prepared.text.contains("<antigem-expansion command=\"/fix login crash\">\nFix this bug: login crash\n</antigem-expansion>"));
        assert!(prepared.text.contains("<attached-files>a.txt</attached-files>"));

        // Re-running prepare_composer_text on already-expanded output is idempotent.
        let again = prepare_composer_text(Some(dir.path()), "default", "claude", &prepared.text, false, None, &[]).await.unwrap();
        assert_eq!(again.text, prepared.text);

        // Codex plugin + skill binding expands into structured markdown links.
        let codex = prepare_composer_text(Some(dir.path()), "default", "codex", "/codexbind", false, None, &[]).await.unwrap();
        assert!(codex.text.contains("[$greet](plugin://greet@market)"));
        assert!(codex.text.contains("[$skill](skill:///one/SKILL.md)"));
        assert!(codex.text.contains("Run task"));

        // Legacy Codex plugin ID is rejected explicitly.
        assert!(prepare_composer_text(Some(dir.path()), "default", "codex", "/codexbad", false, None, &[]).await.is_err());

        // AGY skill-bound leading command promotes to a raw native slash command.
        let agy = prepare_composer_text(
            Some(dir.path()), "default", "agy", "/mine workspace", false, None, &["/deploy".to_owned()]
        ).await.unwrap();
        assert!(agy.agy_native_slash);
        assert_eq!(agy.text, "/deploy focus on workspace");

        // Advertised native command owns its arguments even when a custom command shares the name.
        let native_keep = prepare_composer_text(
            Some(dir.path()), "default", "claude", "/fix keep args", false, None, &["/fix".to_owned()]
        ).await.unwrap();
        assert_eq!(native_keep.text, "/fix keep args");
    }
}
