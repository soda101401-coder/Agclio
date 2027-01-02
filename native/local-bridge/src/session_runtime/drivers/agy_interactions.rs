//! AGY Hub proto3 JSON request builders: cascade creation, prompts/media/steering,
//! CascadeConfig, ConversationAnnotations, slash command resolution, and all
//! HandleCascadeUserInteraction payloads.

use super::config::{DEFAULT_AUTO_EXECUTION_POLICY, SessionCascadeConfig};
use crate::session_runtime::{
    driver::DriverError,
    types::{ApprovalItem, SessionAttachment},
};
use serde_json::{Map, Value, json};
use sha2::{Digest, Sha256};
use std::sync::atomic::{AtomicU64, Ordering};

#[path = "agy_question_answers.rs"]
mod question_answers;

pub(crate) const STEERING_TAG: &str = "agclio:steer";

static ID_COUNTER: AtomicU64 = AtomicU64::new(1);

/// Generates a valid RFC 4122 v4-formatted UUID string without extra crate dependencies.
pub(crate) fn generate_uuid() -> String {
    let seq = ID_COUNTER.fetch_add(1, Ordering::Relaxed);
    let now = std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .unwrap_or_default()
        .as_nanos();
    let mut hasher = Sha256::new();
    hasher.update(now.to_le_bytes());
    hasher.update(std::process::id().to_le_bytes());
    hasher.update(seq.to_le_bytes());
    let digest = hasher.finalize();
    let mut b = [0u8; 16];
    b.copy_from_slice(&digest[..16]);
    b[6] = (b[6] & 0x0f) | 0x40;
    b[8] = (b[8] & 0x3f) | 0x80;
    format!(
        "{:02x}{:02x}{:02x}{:02x}-{:02x}{:02x}-{:02x}{:02x}-{:02x}{:02x}-{:02x}{:02x}{:02x}{:02x}{:02x}{:02x}",
        b[0],
        b[1],
        b[2],
        b[3],
        b[4],
        b[5],
        b[6],
        b[7],
        b[8],
        b[9],
        b[10],
        b[11],
        b[12],
        b[13],
        b[14],
        b[15]
    )
}

pub(crate) fn rfc3339_now() -> String {
    chrono::Utc::now().to_rfc3339_opts(chrono::SecondsFormat::Millis, true)
}

pub(crate) fn normalize_workspace_uri(raw: &str) -> Option<String> {
    let trimmed = raw.trim();
    if trimmed.is_empty() {
        return None;
    }
    if trimmed.starts_with("file://") {
        Some(trimmed.to_owned())
    } else {
        Some(format!("file://{trimmed}"))
    }
}

pub(crate) fn build_start_cascade_request(params: &Value) -> (String, Value) {
    let cascade_id = params["cascadeId"]
        .as_str()
        .or_else(|| params["conversationId"].as_str())
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map(str::to_owned)
        .unwrap_or_else(generate_uuid);

    let is_side_question = params["sideQuestion"].as_bool().unwrap_or(false)
        || params["trajectoryType"].as_str() == Some("CORTEX_TRAJECTORY_TYPE_SIDE_QUESTION");
    let parent_conversation_id = params["parentConversationId"]
        .as_str()
        .map(str::trim)
        .filter(|s| !s.is_empty());
    let cloud_project_id = params["cloudProjectId"]
        .as_str()
        .map(str::trim)
        .filter(|s| !s.is_empty());
    let environment_id = params["environmentId"]
        .as_str()
        .map(str::trim)
        .filter(|s| !s.is_empty());

    let mut req = Map::new();
    req.insert("cascadeId".to_owned(), json!(cascade_id));
    req.insert(
        "source".to_owned(),
        json!(
            params["source"]
                .as_str()
                .filter(|s| !s.is_empty())
                .unwrap_or("CORTEX_TRAJECTORY_SOURCE_CASCADE_CLIENT")
        ),
    );
    if is_side_question {
        req.insert(
            "trajectoryType".to_owned(),
            json!("CORTEX_TRAJECTORY_TYPE_SIDE_QUESTION"),
        );
    } else if let Some(tt) = params["trajectoryType"].as_str().filter(|s| !s.is_empty()) {
        req.insert("trajectoryType".to_owned(), json!(tt));
    }
    if let Some(parent) = parent_conversation_id {
        req.insert("parentConversationId".to_owned(), json!(parent));
    }
    if let Some(model) = params["model"]
        .as_str()
        .or_else(|| params["modelEnum"].as_str())
        .or_else(|| params["requestedModel"].as_str())
        .map(str::trim)
        .filter(|s| !s.is_empty())
    {
        req.insert("requestedModel".to_owned(), json!(model));
    }

    let mut uris = Vec::new();
    if cloud_project_id.is_none() {
        if let Some(single) = params["workspaceUri"]
            .as_str()
            .or_else(|| params["cwd"].as_str())
            .and_then(normalize_workspace_uri)
        {
            uris.push(single);
        }
        if let Some(arr) = params["workspaceUris"].as_array() {
            for item in arr.iter().filter_map(Value::as_str) {
                if let Some(norm) = normalize_workspace_uri(item) {
                    if !uris.contains(&norm) {
                        uris.push(norm);
                    }
                }
            }
        }
    }
    if !uris.is_empty() {
        req.insert("workspaceUris".to_owned(), json!(uris));
        req.insert("overrideWorkspaceUris".to_owned(), json!(uris));
    }

    if let Some(project_id) = cloud_project_id {
        req.insert("backend".to_owned(), json!("BACKEND_TYPE_REMOTE_AICODE"));
        let mut env_cfg = Map::new();
        env_cfg.insert("projectId".to_owned(), json!(project_id));
        if let Some(env_id) = environment_id {
            env_cfg.insert("environmentId".to_owned(), json!(env_id));
        } else {
            env_cfg.insert("defaultProjectEnvironment".to_owned(), json!({}));
        }
        req.insert("projectEnvConfig".to_owned(), Value::Object(env_cfg));
    } else if let Some(env_id) = environment_id {
        req.insert(
            "projectEnvConfig".to_owned(),
            json!({ "environmentId": env_id }),
        );
    }

    let is_interactive = params["isInteractive"]
        .as_bool()
        .unwrap_or(!is_side_question);
    if !is_interactive {
        req.insert(
            "customAgentSpec".to_owned(),
            json!({
                "builtinAgent": {
                    "defaultAgent": {
                        "isGoogle": false,
                        "isInteractive": false
                    }
                }
            }),
        );
    }
    if let Some(tags) = params["tags"].as_array().filter(|a| !a.is_empty()) {
        req.insert("tags".to_owned(), Value::Array(tags.clone()));
    }
    if let Some(profile) = params["activeProfile"].as_str().filter(|s| !s.is_empty()) {
        req.insert("activeProfile".to_owned(), json!(profile));
    }
    if let Some(cloud_opts) = params.get("cloudOptions").filter(|v| v.is_object()) {
        req.insert("cloudOptions".to_owned(), cloud_opts.clone());
    }
    (cascade_id, Value::Object(req))
}

pub(crate) fn build_send_message_request(
    cascade_id: &str,
    input: &Value,
    attachments: &[SessionAttachment],
    params: &Value,
    session_cfg: &SessionCascadeConfig,
    override_items: Option<Vec<Value>>,
) -> (String, Value) {
    let mut effective_cfg = session_cfg.clone();
    effective_cfg.merge_patch(params); effective_cfg.cloud = session_cfg.cloud;
    effective_cfg
        .auto_execution_policy
        .get_or_insert_with(|| DEFAULT_AUTO_EXECUTION_POLICY.to_owned());

    let items = if let Some(resolved) = override_items {
        resolved
    } else if let Some(arr) = params["items"].as_array().filter(|a| !a.is_empty()) {
        arr.clone()
    } else {
        let prompt_text = extract_prompt_text(input, attachments, params);
        vec![json!({ "text": prompt_text })]
    };

    let mut media_items = Vec::new();
    for att in attachments {
        let mime = att.mime_type.as_deref().unwrap_or(if att.is_image {
            "image/jpeg"
        } else if att.is_audio {
            "audio/mp4"
        } else {
            "application/octet-stream"
        });
        let mut media = Map::new();
        media.insert("mimeType".to_owned(), json!(mime));
        // Text attachments already travel as composer prompt text. Binary Media
        // has a generic MIME + bytes contract, including audio/video/documents.
        let inline_text = mime.starts_with("text/") || matches!(mime,
            "application/json" | "application/xml" | "application/yaml" |
            "application/x-yaml" | "application/javascript");
        if let Some(b64) = att.base64.as_deref().filter(|s| !s.is_empty() && !inline_text) {
            media.insert("inlineData".to_owned(), json!(b64));
        } else if !att.reference {
            // Hub may move files passed as Media.uri. Never pass a shared
            // upload reference here; its existing native tool path stays in the prompt.
            if let Some(uri) = att.url.as_deref().filter(|s| !s.is_empty())
                .or_else(|| (!att.path.is_empty()).then_some(att.path.as_str())) {
                media.insert("uri".to_owned(), json!(uri));
            }
        }
        if !media.contains_key("inlineData") && !media.contains_key("uri") {
            continue;
        }
        if !att.name.is_empty() {
            media.insert("description".to_owned(), json!(att.name));
        }
        media_items.push(Value::Object(media));
    }
    if let Some(extra_media) = params["media"].as_array() {
        media_items.extend(extra_media.iter().cloned());
    }

    let client_message_id = params["clientMessageId"]
        .as_str()
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map(str::to_owned)
        .unwrap_or_else(generate_uuid);

    let is_steer = params["steer"].as_bool().unwrap_or(false)
        || params["isSupplement"].as_bool().unwrap_or(false)
        || params["deliveryMode"].as_str() == Some("steer");
    let is_queued = !is_steer
        && (params["queued"].as_bool().unwrap_or(false)
            || params["deliveryMode"].as_str() == Some("followUp"));
    let delivery_strategy = params["deliveryStrategy"]
        .as_str()
        .filter(|s| !s.is_empty())
        .unwrap_or(if is_steer {
            "MESSAGE_DELIVERY_STRATEGY_NEXT_INVOCATION"
        } else if is_queued {
            "MESSAGE_DELIVERY_STRATEGY_WHEN_IDLE"
        } else {
            "MESSAGE_DELIVERY_STRATEGY_NEXT_INVOCATION"
        });

    let mut tags: Vec<String> = vec![format!("client_msg:{client_message_id}")];
    if is_steer {
        tags.push(STEERING_TAG.to_owned());
    }
    if let Some(extra) = params["tags"].as_array() {
        for tag in extra.iter().filter_map(Value::as_str) {
            if !tag.is_empty() && !tags.iter().any(|t| t == tag) {
                tags.push(tag.to_owned());
            }
        }
    }

    let mut req = Map::new();
    req.insert("cascadeId".to_owned(), json!(cascade_id));
    req.insert("items".to_owned(), Value::Array(items));
    if !media_items.is_empty() {
        req.insert("media".to_owned(), Value::Array(media_items));
    }
    req.insert("cascadeConfig".to_owned(), effective_cfg.to_proto_json());
    req.insert(
        "customAgentSpec".to_owned(),
        json!({
            "builtinAgent": {
                "defaultAgent": {
                    "isGoogle": false,
                    "isInteractive": effective_cfg.is_interactive.unwrap_or(true)
                }
            }
        }),
    );
    req.insert("deliveryStrategy".to_owned(), json!(delivery_strategy));
    req.insert("tags".to_owned(), json!(tags));
    req.insert("clientMessageId".to_owned(), json!(client_message_id));
    if let Some(profile) = params["activeProfile"].as_str().filter(|s| !s.is_empty()) {
        req.insert("activeProfile".to_owned(), json!(profile));
    }
    (client_message_id, Value::Object(req))
}

fn extract_prompt_text(input: &Value, attachments: &[SessionAttachment], params: &Value) -> String {
    let base = input
        .as_str()
        .or_else(|| input["text"].as_str())
        .or_else(|| input["prompt"].as_str())
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map(str::to_owned)
        .unwrap_or_else(|| {
            if attachments.iter().any(|a| a.is_audio) {
                "Voice note".to_owned()
            } else if attachments.iter().any(|a| a.is_image) {
                "Image".to_owned()
            } else if !attachments.is_empty() {
                "Attachment".to_owned()
            } else {
                String::new()
            }
        });
    if let Some(recalled) = params["recalledMemory"]
        .as_str()
        .map(str::trim)
        .filter(|s| !s.is_empty())
    {
        if base.is_empty() {
            recalled.to_owned()
        } else {
            format!("{recalled}\n\n{base}")
        }
    } else {
        base
    }
}

fn native_command_type(info: &Value) -> Option<&'static str> {
    match (info["type"].as_str(), info["type"].as_u64()) {
        (Some("SLASH_COMMAND_TYPE_SYSTEM"), _) | (_, Some(1)) => Some("command"),
        (Some("SLASH_COMMAND_TYPE_SKILL"), _) | (_, Some(2)) => Some("skill"),
        _ => None,
    }
}

fn advertised_command_name(info: &Value) -> Option<&str> {
    let name = info["name"].as_str()?.trim().trim_start_matches('/');
    (!name.is_empty() && !name.chars().any(|c| c.is_whitespace() || c.is_control() || c == '/'))
        .then_some(name)
}

#[derive(Default)]
struct CommandCandidates<'a> {
    first: Option<&'a Value>,
    official: Option<&'a Value>,
    count: usize,
    official_count: usize,
}

impl<'a> CommandCandidates<'a> {
    fn include(&mut self, row: &'a Value) {
        let Some(kind) = native_command_type(&row["info"]) else { return; };
        self.count += 1;
        self.first.get_or_insert(row);
        if kind == "command" && row["info"]["plugin"]["name"].as_str().unwrap_or_default().is_empty() {
            self.official_count += 1;
            self.official.get_or_insert(row);
        }
    }

    fn winner(self) -> Option<&'a Value> {
        match (self.official_count, self.count) {
            (1, _) => self.official,
            (0, 1) => self.first,
            _ => None,
        }
    }
}

fn command_definition<'a>(response: &'a Value, name: &str) -> Option<&'a Value> {
    let mut candidates = CommandCandidates::default();
    for row in response["commands"].as_array()?.iter().filter(|cmd| {
        advertised_command_name(&cmd["info"]).is_some_and(|candidate| candidate.eq_ignore_ascii_case(name))
    }) {
        candidates.include(row);
    }
    candidates.winner()
}

pub(crate) fn project_slash_catalog(response: &Value) -> Vec<Value> {
    // Compute the same execution eligibility once per command, then present
    // the authoritative directory in stable name order.
    let mut positions = std::collections::HashMap::new();
    let mut candidates = Vec::<CommandCandidates<'_>>::new();
    for row in response["commands"].as_array().into_iter().flatten() {
        let Some(name) = advertised_command_name(&row["info"]) else { continue; };
        let index = *positions.entry(name.to_ascii_lowercase()).or_insert_with(|| {
            candidates.push(CommandCandidates::default());
            candidates.len() - 1
        });
        candidates[index].include(row);
    }
    let mut catalog: Vec<Value> = candidates.into_iter().filter_map(|choice| {
        let definition = choice.winner()?;
        let info = &definition["info"];
        let actual = advertised_command_name(info)?;
        let hint = definition["arguments"].as_array().into_iter().flatten().filter_map(|field| {
            let name = field["name"].as_str()?;
            Some(if field["required"] == true && field["defaultValue"].as_str().unwrap_or_default().is_empty() {
                format!("<{name}>")
            } else { format!("[{name}]") })
        }).collect::<Vec<_>>().join(" ");
        Some(json!({"name":actual, "command":format!("/{actual}"),
            "description":definition["description"].as_str().filter(|s| !s.is_empty()).or_else(|| definition["title"].as_str()).unwrap_or_default(),
            "type":native_command_type(info)?, "pluginName":info["plugin"]["name"],
            "path":info["definitionPath"], "argumentHint":hint}))
    }).collect();
    catalog.sort_by_cached_key(|row| row["name"].as_str().unwrap_or_default().to_lowercase());
    catalog
}

#[cfg(test)]
mod slash_catalog_sort_tests {
    use super::*;
    #[test]
    fn sorts_native_eligible_commands_without_duplicating_or_fabricating() {
        let raw = json!({"commands":[{"info":{"name":"zebra","type":1}},
            {"info":{"name":"alpha","type":2}},{"info":{"name":"Alpha","type":1}},
            {"info":{"name":"ambiguous","type":2}},{"info":{"name":"AMBIGUOUS","type":2}},
            {"info":{"name":"invalid","type":0}}]});
        let rows = project_slash_catalog(&raw);
        assert_eq!(rows.iter().map(|row|row["command"].as_str().unwrap()).collect::<Vec<_>>(), vec!["/Alpha","/zebra"]);
    }
}

fn take_positional_arg(input: &str) -> Result<(&str, &str), DriverError> {
    let input = input.trim_start();
    if let Some(quote) = input.chars().next().filter(|c| matches!(c, '\'' | '"')) {
        let rest = &input[1..];
        let close = rest.find(quote).ok_or_else(|| DriverError::bad_request("Unclosed native slash argument quote"))?;
        let tail = &rest[close + 1..];
        if !tail.is_empty() && !tail.starts_with(char::is_whitespace) {
            return Err(DriverError::bad_request("Missing space after quoted native slash argument"));
        }
        return Ok((&rest[..close], tail));
    }
    Ok(input.split_at(input.find(char::is_whitespace).unwrap_or(input.len())))
}

pub(crate) fn resolve_native_slash_items(response: &Value, text: &str) -> Result<Vec<Value>, DriverError> {
    let name = crate::services::prompt_pipeline::leading_slash_name(text)
        .ok_or_else(|| DriverError::bad_request("Missing advertised AGY slash command"))?;
    let definition = command_definition(response, name)
        .ok_or_else(|| DriverError::conflict("AGY native slash command is no longer available or is ambiguous"))?;
    let fields = definition["arguments"].as_array().map(Vec::as_slice).unwrap_or_default();
    let tail = &text.trim_start()[1 + name.len()..];
    let mut remaining = tail;
    let mut values = Map::new();
    for (i, field) in fields.iter().enumerate() {
        let key = field["name"].as_str().filter(|s| !s.is_empty())
            .ok_or_else(|| DriverError::unavailable("AGY returned an invalid slash argument schema"))?;
        let (value, rest) = if i + 1 == fields.len() {
            let raw = remaining.trim();
            let value = raw.strip_prefix('"').and_then(|v| v.strip_suffix('"'))
                .or_else(|| raw.strip_prefix('\'').and_then(|v| v.strip_suffix('\''))).unwrap_or(raw);
            (value, "")
        } else { take_positional_arg(remaining)? };
        if value.is_empty() && field["required"] == true && field["defaultValue"].as_str().unwrap_or_default().is_empty() {
            return Err(DriverError::bad_request(format!("/{name} requires {key}")));
        }
        if !value.is_empty() { values.insert(key.to_owned(), json!(value)); }
        remaining = rest;
    }
    let mut items = vec![json!({"item":{"slashCommand":{"info":definition["info"],"argumentValues":values}}})];
    if fields.is_empty() && !tail.trim().is_empty() { items.push(json!({"text":tail.trim_start()})); }
    Ok(items)
}

/// Validates and builds the native `/compact` slash-command `TextOrScopeItem`
/// from the `GetSlashCommands` response, rejecting third-party skills named `compact`.
pub(crate) fn resolve_native_compact_item(slash_resp: &Value) -> Result<Value, DriverError> {
    let definition = command_definition(slash_resp, "compact").ok_or_else(|| {
        DriverError::conflict("AGY Hub returned no unique native /compact command")
    })?;
    let info = &definition["info"];
    if native_command_type(info) != Some("command")
        || info["plugin"]["name"].as_str().is_some_and(|p| !p.trim().is_empty())
        || definition["arguments"].as_array().into_iter().flatten().any(|field| {
            field["required"] == true && field["defaultValue"].as_str().unwrap_or_default().is_empty()
        }) {
        return Err(DriverError::not_implemented(
            "AGY Hub session does not expose argument-free native system /compact",
        ));
    }
    Ok(json!({
        "item": {
            "slashCommand": {
                "info": info,
                "argumentValues": {}
            }
        }
    }))
}

pub(crate) fn normalize_permission_scope(raw: Option<&str>) -> &'static str {
    match raw.unwrap_or("").trim().to_ascii_uppercase().as_str() {
        "PERMISSION_SCOPE_CONVERSATION" | "CONVERSATION" => "PERMISSION_SCOPE_CONVERSATION",
        "PERMISSION_SCOPE_WORKSPACE" => "PERMISSION_SCOPE_WORKSPACE",
        "WORKSPACE" | "PERMISSION_SCOPE_PROJECT" | "PROJECT" => "PERMISSION_SCOPE_PROJECT",
        "PERMISSION_SCOPE_GLOBAL" | "GLOBAL" | "PERMISSION_SCOPE_PERMANENT" => {
            "PERMISSION_SCOPE_GLOBAL"
        }
        _ => "PERMISSION_SCOPE_ONCE",
    }
}

pub(crate) fn native_scope_name(value:&Value)->Option<&'static str>{
    match value.as_u64(){Some(1)=>Some("PERMISSION_SCOPE_ONCE"),Some(2)=>Some("PERMISSION_SCOPE_CONVERSATION"),Some(3)=>Some("PERMISSION_SCOPE_WORKSPACE"),Some(4)=>Some("PERMISSION_SCOPE_GLOBAL"),Some(5)=>Some("PERMISSION_SCOPE_PROJECT"),_=>match value.as_str(){Some("PERMISSION_SCOPE_ONCE")=>Some("PERMISSION_SCOPE_ONCE"),Some("PERMISSION_SCOPE_CONVERSATION")=>Some("PERMISSION_SCOPE_CONVERSATION"),Some("PERMISSION_SCOPE_WORKSPACE")=>Some("PERMISSION_SCOPE_WORKSPACE"),Some("PERMISSION_SCOPE_GLOBAL")=>Some("PERMISSION_SCOPE_GLOBAL"),Some("PERMISSION_SCOPE_PROJECT")=>Some("PERMISSION_SCOPE_PROJECT"),_=>None}}
}
pub(crate) fn offered_permission_scopes(permission:&Value)->Option<Vec<&'static str>>{
    if let Some(filter)=permission["approvalScopeFilter"].as_array().filter(|a|!a.is_empty()) {return Some(filter.iter().filter_map(native_scope_name).collect());}
    if permission["persistSuggestionType"].as_u64()==Some(2)||permission["persistSuggestionType"].as_str()==Some("PERSIST_SUGGESTION_TYPE_BLOCKED"){return Some(vec!["PERMISSION_SCOPE_ONCE"]);}
    None
}

pub(crate) enum ApprovalDispatch {
    Single {
        request_id: String,
        rpc_body: Value,
    },
    Batch(Vec<(String, Value)>),
    Terminate {
        request_id: String,
        step_indices: Vec<u32>,
    },
    TerminateAndContinue {
        request_id: String,
        step_indices: Vec<u32>,
        continue_prompt: String,
        params: Value,
    },
}

/// Translates `respond_approval` parameters into exact AGY Hub RPC dispatch instructions,
/// covering all interaction types, terminate / terminate-and-continue, and batch approvals.
pub(crate) fn build_approval_dispatch(
    cascade_id: &str,
    request_id: &str,
    result: Option<&Value>,
    error: Option<&Value>,
    pending_approvals: &[ApprovalItem],
) -> Result<ApprovalDispatch, DriverError> {
    let pending_approval = pending_approvals.iter().find(|item| item.request_id == request_id);
    let payload = result.filter(|v| v.is_object());

    // Batch approval support (`batch` or `approvals` array)
    if let Some(items) =
        payload.and_then(|p| p["batch"].as_array().or_else(|| p["approvals"].as_array()))
    {
        if items.is_empty() {
            return Err(DriverError::bad_request("Batch approval list is empty"));
        }
        let mut built = Vec::with_capacity(items.len());
        let mut seen = std::collections::HashSet::new();
        for item in items {
            let item_req_id = item["requestId"].as_str().filter(|id| !id.is_empty())
                .ok_or_else(|| DriverError::bad_request("AGY batch approval requires each native request ID"))?;
            if !seen.insert(item_req_id) {
                return Err(DriverError::bad_request("AGY batch repeats a native request"));
            }
            let observed = pending_approvals.iter().find(|pending| pending.request_id == item_req_id)
                .ok_or_else(|| DriverError::conflict("AGY request is no longer pending for this session"))?;
            let rpc_body = build_single_interaction_body(cascade_id, item_req_id, Some(item), error, Some(observed))?;
            built.push((item_req_id.to_owned(), rpc_body));
        }
        return Ok(ApprovalDispatch::Batch(built));
    }

    let action = payload
        .and_then(|p| {
            p["action"]
                .as_str()
                .or_else(|| p["interactionType"].as_str())
                .or_else(|| p["kind"].as_str())
        })
        .unwrap_or("")
        .to_ascii_lowercase();

    if matches!(
        action.as_str(),
        "terminate" | "terminate_terminal" | "cancel_step" | "cancel_steps"
    ) {
        let step_indices = extract_step_indices(payload, pending_approval, request_id)?;
        return Ok(ApprovalDispatch::Terminate {
            request_id: request_id.to_owned(),
            step_indices,
        });
    }

    if matches!(
        action.as_str(),
        "terminate_and_continue" | "terminateandcontinue" | "proceed_after_termination"
    ) {
        let step_indices = extract_step_indices(payload, pending_approval, request_id)?;
        let p = payload.cloned().unwrap_or_else(|| json!({}));
        let command = p["command"].as_str().unwrap_or("");
        let output = p["output"]
            .as_str()
            .unwrap_or("(No output before termination)");
        let user_instructions = p["userInstructions"]
            .as_str()
            .or_else(|| p["instructions"].as_str())
            .or_else(|| p["text"].as_str())
            .map(str::trim)
            .filter(|s| !s.is_empty());
        let continue_prompt = if let Some(explicit) = p["prompt"].as_str().filter(|s| !s.is_empty())
        {
            explicit.to_owned()
        } else {
            let feedback = user_instructions
                .map(|s| format!("\nUser Feedback: {s}"))
                .unwrap_or_default();
            format!(
                "[Terminal Command `{command}` was terminated by user]:\n```\n{output}\n```{feedback}"
            )
        };
        return Ok(ApprovalDispatch::TerminateAndContinue {
            request_id: request_id.to_owned(),
            step_indices,
            continue_prompt,
            params: p,
        });
    }

    let observed = pending_approval
        .ok_or_else(|| DriverError::conflict("AGY request is no longer pending for this session"))?;
    let rpc_body = build_single_interaction_body(cascade_id, request_id, payload, error, Some(observed))?;
    Ok(ApprovalDispatch::Single {
        request_id: request_id.to_owned(),
        rpc_body,
    })
}

fn extract_step_indices(
    payload: Option<&Value>,
    pending: Option<&ApprovalItem>,
    request_id: &str,
) -> Result<Vec<u32>, DriverError> {
    if let Some(arr) = payload.and_then(|p| p["stepIndices"].as_array()) {
        let parsed: Vec<u32> = arr
            .iter()
            .filter_map(|v| v.as_u64().and_then(|n| u32::try_from(n).ok()))
            .collect();
        if !parsed.is_empty() {
            return Ok(parsed);
        }
    }
    let idx = resolve_step_index(payload, pending, request_id)?;
    Ok(vec![idx])
}

fn resolve_step_index(
    payload: Option<&Value>,
    pending: Option<&ApprovalItem>,
    request_id: &str,
) -> Result<u32, DriverError> {
    if let Some(idx) = payload
        .and_then(|p| {
            p["stepIndex"]
                .as_u64()
                .or_else(|| p["interaction"]["stepIndex"].as_u64())
        })
        .and_then(|n| u32::try_from(n).ok())
    {
        return Ok(idx);
    }
    if let Some(idx) = pending
        .and_then(|a| a.payload["stepIndex"].as_u64())
        .and_then(|n| u32::try_from(n).ok())
    {
        return Ok(idx);
    }
    if let Some(raw) = request_id.strip_prefix("step:") {
        if let Ok(idx) = raw.parse::<u32>() {
            return Ok(idx);
        }
    }
    Err(DriverError::bad_request(
        "AGY interaction requires stepIndex (in params, pending approval, or step:<idx> requestId)",
    ))
}

fn build_single_interaction_body(
    cascade_id: &str,
    request_id: &str,
    payload: Option<&Value>,
    error: Option<&Value>,
    pending: Option<&ApprovalItem>,
) -> Result<Value, DriverError> {
    // Allow callers that already built a full HandleCascadeUserInteractionRequest.interaction object.
    if let Some(raw_interaction) = payload
        .and_then(|p| p.get("interaction"))
        .filter(|v| v.is_object())
    {
        return Ok(json!({
            "cascadeId": cascade_id,
            "interaction": raw_interaction
        }));
    }

    let step_index = resolve_step_index(payload, pending, request_id)?;
    let trajectory_id = payload
        .and_then(|p| p["trajectoryId"].as_str())
        .or_else(|| pending.and_then(|a| a.payload["trajectoryId"].as_str()))
        .unwrap_or("");
    let interaction_type = payload
        .and_then(|p| {
            p["interactionType"]
                .as_str()
                .or_else(|| p["kind"].as_str())
                .or_else(|| p["type"].as_str())
        })
        .or_else(|| pending.map(|a| a.kind.as_str()))
        .unwrap_or("permission")
        .to_ascii_lowercase();

    let choice=payload.and_then(|p|p["choiceId"].as_str().or_else(||p["decision"].as_str()));
    let explicit=payload.and_then(|p|p["allow"].as_bool().or_else(||p["confirm"].as_bool()).or_else(||p["approved"].as_bool()));
    let allow=if error.is_some(){false}else if let Some(allow)=explicit{allow}else if let Some(choice)=choice{
        match choice {"deny"=>false,"allow"=>true,choice if choice.strip_prefix("scope:").and_then(|s|native_scope_name(&json!(s))).is_some()=>true,_=>return Err(DriverError::bad_request("Unknown AGY decision"))}
    }else if matches!(interaction_type.as_str(),"ask_question"|"askquestion") {
        // Native question replies carry a response array / skip / cancel, not permission flags.
        let p=payload.ok_or_else(||DriverError::bad_request("Missing AGY question response"))?;
        if p["cancelled"].as_bool()==Some(true){false}else if p["responses"].is_array()||p["skip"].as_bool()==Some(true)||p["skipped"].as_bool()==Some(true){true}else{return Err(DriverError::bad_request("Missing AGY question response"));}
    }else if interaction_type=="elicitation" {
        match payload.and_then(|p|p["elicitationAction"].as_str().or_else(||p["action"].as_str())){Some("accept")=>true,Some("decline"|"cancel")=>false,_=>return Err(DriverError::bad_request("Missing AGY elicitation decision"))}
    }else{return Err(DriverError::bad_request("AGY approval requires an explicit decision"));};
    let scope=if allow {
        let scope=normalize_permission_scope(payload.and_then(|p|p["scope"].as_str()).or_else(||choice.and_then(|c|c.strip_prefix("scope:"))));
        if let Some(scopes)=pending.and_then(|p|offered_permission_scopes(&p.payload["requestedInteraction"]["permission"])) {
            if !scopes.contains(&scope){return Err(DriverError::bad_request("AGY did not offer this permission scope"));}
        }
        scope
    }else{"PERMISSION_SCOPE_ONCE"};
    let deny_reason = error
        .and_then(|e| e["message"].as_str().or_else(|| e.as_str()))
        .or_else(|| {
            payload.and_then(|p| {
                p["userDenyInstruction"]
                    .as_str()
                    .or_else(|| p["reason"].as_str())
                    .or_else(|| p["feedback"].as_str())
                    .or_else(|| p["message"].as_str())
            })
        })
        .filter(|s| !s.is_empty())
        .unwrap_or("User rejected this command.");

    let mut interaction = Map::new();
    if !trajectory_id.is_empty() {
        interaction.insert("trajectoryId".to_owned(), json!(trajectory_id));
    }
    interaction.insert("stepIndex".to_owned(), json!(step_index));

    match interaction_type.as_str() {
        "ask_question" | "askquestion" => {
            let cancelled = payload
                .and_then(|p| p["cancelled"].as_bool())
                .unwrap_or(error.is_some() || !allow);
            let skip_all = payload
                .and_then(|p| p["skipped"].as_bool().or_else(|| p["skip"].as_bool()))
                .unwrap_or(false);
            let responses = question_answers::native_responses(payload, pending, skip_all)?;
            interaction.insert(
                "askQuestion".to_owned(),
                json!({
                    "responses": responses,
                    "cancelled": cancelled
                }),
            );
        }
        "run_command" | "runcommand" => {
            let proposed = payload
                .and_then(|p| p["proposedCommandLine"].as_str())
                .or_else(||pending.and_then(|a|a.payload["proposedCommandLine"].as_str()))
                .unwrap_or("");
            let submitted = payload
                .and_then(|p| p["submittedCommandLine"].as_str())
                .filter(|s| !s.is_empty())
                .unwrap_or(proposed);
            let sandbox_override = payload
                .and_then(|p| p["sandboxOverride"].as_bool())
                .unwrap_or(false);
            interaction.insert(
                "runCommand".to_owned(),
                json!({
                    "confirm": allow,
                    "proposedCommandLine": proposed,
                    "submittedCommandLine": submitted,
                    "sandboxOverride": sandbox_override
                }),
            );
        }
        "send_command_input" | "sendcommandinput" => {
            interaction.insert("sendCommandInput".to_owned(), json!({ "confirm": allow }));
        }
        "file_permission" | "filepermission" => {
            let path_uri = payload
                .and_then(|p| p["absolutePathUri"].as_str())
                .or_else(||pending.and_then(|a|a.payload["requestedInteraction"]["filePermission"]["absolutePathUri"].as_str()))
                .unwrap_or("");
            interaction.insert(
                "filePermission".to_owned(),
                json!({
                    "allow": allow,
                    "scope": scope,
                    "absolutePathUri": path_uri
                }),
            );
        }
        "mcp" => {
            interaction.insert("mcp".to_owned(), json!({ "confirm": allow }));
        }
        "approval_interaction" | "approvalinteraction" => {
            interaction.insert(
                "approvalInteraction".to_owned(),
                json!({ "confirm": allow }),
            );
        }
        "read_url_content" | "readurlcontent" => {
            interaction.insert("readUrlContent".to_owned(), json!({ "confirm": allow }));
        }
        "elicitation" => {
            let action = payload
                .and_then(|p| {
                    p["elicitationAction"]
                        .as_str()
                        .or_else(|| p["action"].as_str())
                })
                .filter(|s| !s.is_empty())
                .unwrap_or(if allow { "accept" } else { "decline" });
            let content_json = payload
                .and_then(|p| {
                    p["elicitationContentJson"]
                        .as_str()
                        .or_else(|| p["contentJson"].as_str())
                })
                .unwrap_or("");
            interaction.insert(
                "elicitation".to_owned(),
                json!({
                    "action": action,
                    "contentJson": content_json
                }),
            );
        }
        "deploy" => {
            let mut dep = Map::new();
            dep.insert("cancel".to_owned(), json!(!allow));
            if let Some(target) = payload
                .and_then(|p| p.get("deployTarget"))
                .filter(|v| !v.is_null())
            {
                dep.insert("deployTarget".to_owned(), target.clone());
            }
            if let Some(sub) = payload
                .and_then(|p| p["subdomain"].as_str())
                .filter(|s| !s.is_empty())
            {
                dep.insert("subdomain".to_owned(), json!(sub));
            }
            interaction.insert("deploy".to_owned(), Value::Object(dep));
        }
        "browser_action" | "browseraction" => {
            interaction.insert("browserAction".to_owned(), json!({ "confirm": allow }));
        }
        "open_browser_url" | "openbrowserurl" => {
            interaction.insert("openBrowserUrl".to_owned(), json!({ "confirm": allow }));
        }
        "execute_browser_javascript" | "executebrowserjavascript" => {
            interaction.insert(
                "executeBrowserJavascript".to_owned(),
                json!({ "confirm": allow }),
            );
        }
        "capture_browser_screenshot" | "capturebrowserscreenshot" => {
            interaction.insert(
                "captureBrowserScreenshot".to_owned(),
                json!({ "confirm": allow }),
            );
        }
        "click_browser_pixel" | "clickbrowserpixel" => {
            interaction.insert("clickBrowserPixel".to_owned(), json!({ "confirm": allow }));
        }
        "open_browser_setup" | "openbrowsersetup" => {
            interaction.insert("openBrowserSetup".to_owned(), json!({ "confirm": allow }));
        }
        "confirm_browser_setup" | "confirmbrowsersetup" => {
            interaction.insert(
                "confirmBrowserSetup".to_owned(),
                json!({ "confirm": allow }),
            );
        }
        _ => {
            let sandbox_override = payload
                .and_then(|p| p["sandboxOverride"].as_bool())
                .unwrap_or(false);
            let mut perm = Map::new();
            perm.insert("allow".to_owned(), json!(allow));
            perm.insert("scope".to_owned(), json!(scope));
            if sandbox_override {
                perm.insert("sandboxOverride".to_owned(), json!(true));
            }
            if !allow {
                perm.insert("userDenyInstruction".to_owned(), json!(deny_reason));
            }
            interaction.insert("permission".to_owned(), Value::Object(perm));
        }
    }

    Ok(json!({
        "cascadeId": cascade_id,
        "interaction": Value::Object(interaction)
    }))
}

/// Extracts `ConversationAnnotations` fields from a config patch, if any are present.
pub(crate) fn extract_annotations_patch(patch: &Value) -> Option<(Value, bool)> {
    if let Some(explicit) = patch.get("annotations").filter(|v| v.is_object()) {
        let merge = patch["mergeAnnotations"].as_bool().unwrap_or(true);
        return Some((explicit.clone(), merge));
    }
    let mut ann = Map::new();
    let mut requires_whole = false;
    for key in [
        "title",
        "tags",
        "archived",
        "pinned",
        "starred",
        "markedAsUnread",
        "activeProfile",
        "permissionPreset",
        "groupId",
        "conversationGroupId",
        "lastUserViewTime",
    ] {
        if let Some(val) = patch.get(key) {
            if matches!(key, "archived" | "pinned" | "starred" | "markedAsUnread")
                && val.as_bool() == Some(false)
            {
                requires_whole = true;
            }
            ann.insert(key.to_owned(), val.clone());
        }
    }
    if ann.contains_key("archived") && !ann.contains_key("archivalStatusTimestamp") {
        ann.insert("archivalStatusTimestamp".to_owned(), json!(rfc3339_now()));
    }
    if ann.is_empty() {
        None
    } else {
        let merge = patch["mergeAnnotations"]
            .as_bool()
            .unwrap_or(!requires_whole);
        Some((Value::Object(ann), merge))
    }
}

#[cfg(test)]
mod unified_approval_tests {
    use super::*;
    #[test]
    fn unified_decision_never_implicitly_allows(){
        let item=ApprovalItem{request_id:"step:3".into(),kind:"permission".into(),title:"Native permission".into(),preview:None,options:Vec::new(),payload:json!({"trajectoryId":"t","stepIndex":3,"requestedInteraction":{"permission":{"approvalScopeFilter":[1,2]}}})};
        assert!(build_single_interaction_body("c","step:3",Some(&json!({})),None,Some(&item)).is_err());
        assert!(build_single_interaction_body("c","step:3",Some(&json!({"choiceId":"scope:PERMISSION_SCOPE_GLOBAL"})),None,Some(&item)).is_err());
        let allowed=build_single_interaction_body("c","step:3",Some(&json!({"choiceId":"scope:PERMISSION_SCOPE_CONVERSATION"})),None,Some(&item)).unwrap();
        assert_eq!(allowed["interaction"]["permission"]["scope"],"PERMISSION_SCOPE_CONVERSATION");
        let denied=build_single_interaction_body("c","step:3",Some(&json!({"decision":"deny","feedback":"revise"})),None,Some(&item)).unwrap();
        assert_eq!(denied["interaction"]["permission"]["allow"],false);assert_eq!(denied["interaction"]["permission"]["userDenyInstruction"],"revise");
    }
}

#[cfg(test)]
mod compact_catalog_tests {
    use super::*;

    #[test]
    fn aggregate_slashes_preserves_execution_winners_and_first_seen_order() {
        let unknown = json!({"info":{"name":"FIRST","type":9}});
        let skill = json!({"info":{"name":"first","type":2,"plugin":{"name":"extension"}}});
        let other = json!({"info":{"name":"other","type":2}});
        let official = json!({"info":{"name":"First","type":1},"arguments":[{"name":"topic","required":true}]});
        let ambiguous = json!({"info":{"name":"duplicate","type":1}});
        let input = json!({"commands":[unknown, other.clone(), skill, official.clone(),
            ambiguous.clone(), ambiguous, {"info":{"name":"bad/name","type":1}}]});
        let projected = project_slash_catalog(&input);
        assert_eq!(projected.iter().map(|row| row["command"].as_str().unwrap()).collect::<Vec<_>>(),
            vec!["/First","/other"]);
        assert_eq!(projected[0]["argumentHint"], "<topic>");
        assert_eq!(command_definition(&input,"first"), Some(&official));
        assert_eq!(command_definition(&input,"other"), Some(&other));
        assert!(command_definition(&input,"duplicate").is_none());
        assert!(resolve_native_slash_items(&input,"/duplicate").is_err());
        let actual = resolve_native_slash_items(&input,"/FIRST chosen").unwrap();
        assert_eq!(actual[0]["item"]["slashCommand"]["info"], official["info"]);
    }

    #[test]
    fn native_compact_catalog_and_execution_agree() {
        let native = json!({"info":{"name":"compact","type":1},"description":"Compact"});
        let catalog = json!({"commands":[native.clone()]});
        assert_eq!(project_slash_catalog(&catalog)[0]["type"], "command");
        assert_eq!(resolve_native_compact_item(&catalog).unwrap()["item"]["slashCommand"]["info"], native["info"]);
        let required = json!({"commands":[{"info":{"name":"compact","type":1},"arguments":[{"name":"reason","required":true}]}]});
        assert_eq!(project_slash_catalog(&required)[0]["argumentHint"], "<reason>");
        assert!(resolve_native_compact_item(&required).is_err());
        let duplicate = json!({"commands":[native.clone(), native.clone()]});
        assert!(project_slash_catalog(&duplicate).is_empty());
        assert!(resolve_native_compact_item(&duplicate).is_err());
        let plugin = json!({"commands":[{"info":{"name":"compact","type":2,"plugin":{"name":"skill"}}}]});
        assert!(resolve_native_compact_item(&plugin).is_err());
    }
}

#[cfg(test)]
#[path = "agy_media_tests.rs"]
mod media_tests;
