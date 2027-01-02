//! Security settings of registered AGY workspaces, not Remote Agents cloud catalog.
use super::*;
use std::collections::HashSet;

const AUTO_UNSET: &str = "CASCADE_COMMANDS_AUTO_EXECUTION_UNSPECIFIED";
const REVIEW_UNSET: &str = "ARTIFACT_REVIEW_MODE_UNSPECIFIED";
const LOCAL_BACKEND: &str = "BACKEND_TYPE_LOCAL";
const DEFAULT_IDS: &[&str] = &["default-cli-project", "outside-of-project"];

#[derive(Deserialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
pub(super) struct WorkspaceQuery {
    runtime_id: Option<String>,
    #[serde(default)]
    generation: Option<u64>,
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
pub(super) struct WorkspaceCommand {
    runtime_id: Option<String>,
    #[serde(default)]
    generation: Option<u64>,
    #[serde(flatten)]
    action: WorkspaceAction,
}

#[derive(Deserialize)]
#[serde(tag = "action", rename_all = "camelCase", rename_all_fields = "camelCase", deny_unknown_fields)]
enum WorkspaceAction {
    Patch {
        project_id: String,
        auto_execution_policy: Option<String>,
        file_access_policy: Option<String>,
        artifact_review_mode: Option<String>,
        #[serde(default)]
        inherit_global: bool,
    },
    DisableLocalSandboxOverrides,
}

#[derive(Default)]
struct PolicyPatch<'a> {
    auto: Option<&'a str>,
    file: Option<&'a str>,
    review: Option<&'a str>,
    sandbox: Option<bool>,
    inherit: bool,
}

impl PolicyPatch<'_> {
    fn valid(&self) -> bool {
        let explicit = self.auto.is_some() || self.file.is_some() || self.review.is_some() || self.sandbox.is_some();
        self.inherit != explicit
            && self.auto.is_none_or(valid_auto_exec_policy)
            && self.file.is_none_or(valid_file_access_policy)
            && self.review.is_none_or(valid_artifact_review_mode)
    }
}

#[derive(Debug, Serialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
struct ProjectView {
    id: String,
    name: String,
    auto_execution_policy: Option<String>,
    file_access_policy: Option<String>,
    artifact_review_mode: Option<String>,
    sandbox_mode: Option<bool>,
    is_inheriting_global: bool,
    conversation_ids: Vec<String>,
    local_execution: bool,
    #[serde(skip)]
    preset: Option<String>,
}

fn field<'a>(value: &'a Value, camel: &str, snake: &str) -> Option<&'a Value> {
    value.get(camel).or_else(|| value.get(snake))
}
fn named(value: &Value, camel: &str, snake: &str, unset: &str) -> Option<String> {
    field(value, camel, snake).and_then(Value::as_str)
        .filter(|v| !v.is_empty() && *v != unset).map(str::to_owned)
}
fn project_view(project: &Value) -> Option<ProjectView> {
    let id = project.get("id")?.as_str()?;
    if id.trim().is_empty() { return None; }
    let settings = project.get("settings").filter(|v| v.is_object());
    let auto = settings.and_then(|v| named(v, "autoExecutionPolicy", "auto_execution_policy", AUTO_UNSET));
    let file = settings.and_then(|v| named(v, "fileAccessPolicy", "file_access_policy", POLICY_UNSPECIFIED));
    let review = settings.and_then(|v| named(v, "artifactReviewMode", "artifact_review_mode", REVIEW_UNSET));
    let sandbox = settings.map(|v| field(v,"sandboxMode","sandbox_mode").and_then(Value::as_bool).unwrap_or(false));
    let preset = settings.and_then(|v| named(v, "permissionPreset", "permission_preset", PRESET_UNSPECIFIED));
    let backend = field(project, "backendType", "backend_type").and_then(Value::as_str).unwrap_or("BACKEND_TYPE_UNSPECIFIED");
    let conversations = field(project, "projectConversations", "project_conversations").and_then(|v| v.get("conversations"))
        .and_then(Value::as_array).into_iter().flatten()
        .filter_map(|v| field(v, "conversationId", "conversation_id").and_then(Value::as_str))
        .filter(|v| !v.is_empty()).map(str::to_owned).collect();
    Some(ProjectView {
        id: id.to_owned(),
        name: project.get("name").and_then(Value::as_str).filter(|v| !v.trim().is_empty()).unwrap_or(id).to_owned(),
        is_inheriting_global: auto.is_none() && file.is_none() && review.is_none() && sandbox != Some(true) && preset.is_none(),
        auto_execution_policy: auto, file_access_policy: file, artifact_review_mode: review, sandbox_mode: sandbox,
        conversation_ids: conversations, preset,
        local_execution: backend == LOCAL_BACKEND || (backend == "BACKEND_TYPE_UNSPECIFIED" && DEFAULT_IDS.contains(&id)),
    })
}

fn set(obj: &mut serde_json::Map<String, Value>, camel: &str, snake: &str, value: Value) {
    obj.remove(snake);
    obj.insert(camel.to_owned(), value);
}

fn patched_project(mut raw: Value, patch: &PolicyPatch<'_>) -> Result<Value, String> {
    let project = raw.as_object_mut().ok_or("Invalid native project")?;
    if patch.inherit && project.get("settings").is_none_or(Value::is_null) { return Ok(raw); }
    let settings = project.entry("settings").or_insert_with(|| json!({}));
    if settings.is_null() { *settings = json!({}); }
    let settings = settings.as_object_mut().ok_or("Invalid native project settings")?;
    if let Some(value) = patch.auto.or(patch.inherit.then_some(AUTO_UNSET)) {
        set(settings, "autoExecutionPolicy", "auto_execution_policy", json!(value));
    }
    if let Some(value) = patch.file.or(patch.inherit.then_some(POLICY_UNSPECIFIED)) {
        set(settings, "fileAccessPolicy", "file_access_policy", json!(value));
    }
    if let Some(value) = patch.review.or(patch.inherit.then_some(REVIEW_UNSET)) {
        set(settings, "artifactReviewMode", "artifact_review_mode", json!(value));
    }
    if let Some(value) = patch.sandbox.or(patch.inherit.then_some(false)) {
        set(settings, "sandboxMode", "sandbox_mode", json!(value));
    }
    if patch.inherit || patch.auto.is_some() || patch.file.is_some() || patch.sandbox.is_some() {
        let preset_value = if patch.inherit {
            PRESET_UNSPECIFIED
        } else {
            let eff_auto = settings
                .get("autoExecutionPolicy")
                .and_then(Value::as_str)
                .unwrap_or(AUTO_UNSET);
            let eff_file = settings
                .get("fileAccessPolicy")
                .and_then(Value::as_str)
                .unwrap_or(POLICY_UNSPECIFIED);
            let eff_sandbox = settings
                .get("sandboxMode")
                .and_then(Value::as_bool)
                .unwrap_or(false);
            derive_native_permission_preset(eff_auto, eff_file, eff_sandbox)
        };
        set(settings, "permissionPreset", "permission_preset", json!(preset_value));
    }
    Ok(raw)
}

fn confirms(actual: &ProjectView, expected: &ProjectView) -> bool {
    actual.id == expected.id && actual.auto_execution_policy == expected.auto_execution_policy
        && actual.file_access_policy == expected.file_access_policy && actual.artifact_review_mode == expected.artifact_review_mode
        && actual.sandbox_mode.unwrap_or(false) == expected.sandbox_mode.unwrap_or(false)
        && actual.preset == expected.preset
}

async fn current(endpoint: &LiveHubEndpoint) -> bool {
    live_endpoint(Some(&endpoint.runtime_id), Some(endpoint.generation), Some(&endpoint.profile)).await
        .is_some_and(|live| live.base_url == endpoint.base_url && live.csrf == endpoint.csrf && live.framed_header == endpoint.framed_header)
}

async fn rpc(endpoint: &LiveHubEndpoint, method: &str, body: &Value) -> Result<Value, String> {
    if !current(endpoint).await { return Err("AGY workspace owner changed".to_owned()); }
    let reply = unary_rpc(&endpoint.base_url, endpoint.framed_header.clone(), &endpoint.csrf, method, body, RPC_TIMEOUT).await?;
    if !current(endpoint).await { return Err("AGY workspace owner changed".to_owned()); }
    Ok(reply)
}

async fn read_projects(endpoint: &LiveHubEndpoint, ids: &[String]) -> Result<Vec<Value>, String> {
    let response = rpc(endpoint, "ReadProjects", &json!({"ids": ids})).await?;
    if field(&response,"failedIds","failed_ids").and_then(Value::as_array).is_some_and(|ids| !ids.is_empty()) {
        return Err("AGY Hub failed to read one or more registered workspaces".to_owned());
    }
    match response.get("projects") {
        None => Ok(Vec::new()),
        Some(Value::Array(rows)) if rows.iter().all(|r|r["id"].as_str().is_some_and(|id|ids.iter().any(|i|i==id))) => Ok(rows.clone()),
        _ => Err("Invalid native workspace list".to_owned()),
    }
}

async fn discover(endpoint: &LiveHubEndpoint) -> Result<Vec<Value>, String> {
    let first = first_stream_frame(&endpoint.base_url, endpoint.framed_header.clone(), &endpoint.csrf,
        "ProjectUpdatesStream", &json!({}), STREAM_TIMEOUT).await?;
    let mut ids = parse_string_array(field(&first,"projectList","project_list")
        .and_then(|v| field(v,"projectIds","project_ids")));
    ids.retain(|id| !id.trim().is_empty());
    if ids.is_empty() { ids = DEFAULT_IDS.iter().map(|s| s.to_string()).collect(); }
    let mut seen = HashSet::new();
    ids.retain(|id| seen.insert(id.clone()));
    read_projects(endpoint, &ids).await
}

async fn read_one(endpoint: &LiveHubEndpoint, id: &str) -> Result<Value, String> {
    let mut rows = read_projects(endpoint, &[id.to_owned()]).await?.into_iter()
        .filter(|row| row.get("id").and_then(Value::as_str) == Some(id));
    let row = rows.next().ok_or("AGY workspace is not registered on this Hub")?;
    if rows.next().is_some() { return Err("Ambiguous AGY workspace ID".to_owned()); }
    Ok(row)
}

async fn write_project(endpoint: &LiveHubEndpoint, original: Value, patch: &PolicyPatch<'_>) -> Result<(ProjectView, bool), String> {
    let project = patched_project(original.clone(), patch)?;
    let expected = project_view(&project).ok_or("Invalid native workspace ID")?;
    if project == original { return Ok((expected, true)); }
    rpc(endpoint, "UpdateProject", &json!({"project": project})).await?;
    let mut latest = None;
    for attempt in 0..3 {
        if attempt != 0 { tokio::time::sleep(Duration::from_millis(150 * attempt)).await; }
        let observed = read_one(endpoint, &expected.id).await?;
        let view = project_view(&observed).ok_or("Invalid native workspace receipt")?;
        if confirms(&view, &expected) { return Ok((view, true)); }
        latest = Some(view);
    }
    Ok((latest.ok_or("Missing native workspace receipt")?, false))
}

fn result(endpoint: &LiveHubEndpoint, projects: Vec<ProjectView>, applied: bool) -> Response {
    reply_ok(&json!({"success": true, "runtimeId": endpoint.runtime_id, "generation": endpoint.generation,
        "projects": projects, "applied": applied}))
}

pub(super) async fn get_workspace(
    State(state): State<AgyExtrasState>, headers: HeaderMap, Query(query): Query<WorkspaceQuery>,
) -> Response {
    let profile = match resolve_profile(&headers) { Ok(p) => p, Err(err) => return reply_err(err) };
    let endpoint = match ensure_hub_for_profile(state.host.as_ref(), query.runtime_id.as_deref(), query.generation, Some(&profile)).await {
        Ok(ep) => ep, Err(reply) => return reply,
    };
    let lock = state.locks.for_profile(&profile);
    let _guard = lock.read().await;
    match discover(&endpoint).await {
        Ok(rows) => result(&endpoint, rows.iter().filter_map(project_view).collect(), true),
        Err(err) => reply_msg(StatusCode::BAD_GATEWAY, err),
    }
}

pub(super) async fn post_workspace(
    State(state): State<AgyExtrasState>, headers: HeaderMap, Json(req): Json<WorkspaceCommand>,
) -> Response {
    let profile = match resolve_profile(&headers) { Ok(p) => p, Err(err) => return reply_err(err) };
    let endpoint = match ensure_hub_for_profile(state.host.as_ref(), req.runtime_id.as_deref(), req.generation, Some(&profile)).await {
        Ok(ep) => ep, Err(reply) => return reply,
    };
    let lock = state.locks.for_profile(&profile);
    let _guard = lock.write().await;
    match req.action {
        WorkspaceAction::Patch { project_id, auto_execution_policy, file_access_policy, artifact_review_mode, inherit_global } => {
            let patch = PolicyPatch { auto: auto_execution_policy.as_deref(), file: file_access_policy.as_deref(),
                review: artifact_review_mode.as_deref(), inherit: inherit_global, ..PolicyPatch::default() };
            if project_id.trim().is_empty() || project_id.len() > 512 || project_id.chars().any(char::is_control) || !patch.valid() {
                return reply_msg(StatusCode::BAD_REQUEST, "Invalid AGY workspace policy intent");
            }
            let native = match read_one(&endpoint, &project_id).await { Ok(row) => row, Err(err) => return reply_msg(StatusCode::BAD_GATEWAY, err) };
            match write_project(&endpoint, native, &patch).await {
                Ok((row, applied)) => result(&endpoint, vec![row], applied),
                Err(err) => reply_msg(StatusCode::BAD_GATEWAY, err),
            }
        }
        WorkspaceAction::DisableLocalSandboxOverrides => {
            let global = match first_stream_frame(&endpoint.base_url, endpoint.framed_header.clone(), &endpoint.csrf,
                "JetboxSubscribeToState", &json!({}), STREAM_TIMEOUT).await {
                Ok(frame) => frame,
                Err(err) => return reply_msg(StatusCode::BAD_GATEWAY, err),
            };
            if !current(&endpoint).await || extract_user_settings(&global).is_none_or(|raw| parse_global_config(raw).enable_terminal_sandbox) {
                return reply_msg(StatusCode::CONFLICT, "Global sandbox is not confirmed disabled for this Hub");
            }
            let rows = match discover(&endpoint).await { Ok(rows) => rows, Err(err) => return reply_msg(StatusCode::BAD_GATEWAY, err) };
            let mut views = Vec::new();
            let mut applied = true;
            for row in rows {
                let Some(view) = project_view(&row) else { continue; };
                let sandbox_auto = view.auto_execution_policy.as_deref() == Some(SANDBOX_AUTO_EXEC);
                if !view.local_execution || (view.sandbox_mode != Some(true) && !sandbox_auto) {
                    views.push(view);
                    continue;
                }
                let patch = PolicyPatch { sandbox: Some(false), auto: sandbox_auto.then_some(REVIEW_AUTO_EXEC), ..PolicyPatch::default() };
                match read_one(&endpoint, &view.id).await {
                    Ok(raw) => {
                        let Some(current) = project_view(&raw) else { applied = false; continue; };
                        if current.local_execution && current.auto_execution_policy == view.auto_execution_policy && current.sandbox_mode == view.sandbox_mode {
                            match write_project(&endpoint, raw, &patch).await {
                                Ok((row, confirmed)) => { applied &= confirmed; views.push(row); }
                                Err(_) => { applied = false; }
                            }
                        } else { applied = false; views.push(current); }
                    }
                    Err(_) => { applied = false; }
                }
            }
            if !current(&endpoint).await { return reply_msg(StatusCode::CONFLICT, "AGY workspace owner changed"); }
            result(&endpoint, views, applied)
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn workspace_wire_is_intent_only_and_accepts_broker_generation() {
        assert!(serde_json::from_value::<WorkspaceCommand>(json!({"action":"patch","projectId":"p","generation":4,"artifactReviewMode":"ARTIFACT_REVIEW_MODE_ALWAYS"})).is_ok());
        let command = serde_json::from_value::<WorkspaceCommand>(json!({"action":"patch","projectId":"p","artifactReviewMode":"ARTIFACT_REVIEW_MODE_ALWAYS"})).unwrap();
        assert_eq!(command.generation, None);
        assert_eq!(command.runtime_id, None);
        assert!(!PolicyPatch::default().valid());
        assert!(serde_json::from_value::<WorkspaceCommand>(json!({"action":"patch","projectId":"p","generation":4,"permissionGrants":{"allow":["*"]}})).is_err());
        assert!(serde_json::from_value::<WorkspaceCommand>(json!({"action":"disableLocalSandboxOverrides","generation":4})).is_ok());
    }
    #[test]
    fn review_change_preserves_native_project_and_non_security_settings() {
        let original = json!({"id":"p","name":"existing","permissionGrants":{"deny":["*"]}, "projectResources":{"resources":[]},
            "settings":{"artifact_review_mode":"ARTIFACT_REVIEW_MODE_AUTO","permissionPreset":"FUTURE_NATIVE_PRESET","shellSetupScript":"untouched","internetPolicy":"AGENT_SETTING_POLICY_DENY"}});
        let patch = PolicyPatch { review: Some("ARTIFACT_REVIEW_MODE_ALWAYS"), ..PolicyPatch::default() };
        assert!(patch.valid());
        let patched = patched_project(original.clone(), &patch).unwrap();
        let result = project_view(&patched).unwrap();
        assert_eq!(result.artifact_review_mode.as_deref(), patch.review);
        assert_eq!(result.preset.as_deref(), Some("FUTURE_NATIVE_PRESET"));
        assert_eq!(patched["permissionGrants"], original["permissionGrants"]);
        assert_eq!(patched["projectResources"], original["projectResources"]);
        assert_eq!(patched["settings"]["internetPolicy"], original["settings"]["internetPolicy"]);
        assert_eq!(patched["settings"]["shellSetupScript"], "untouched");
        assert!(patched["settings"].get("artifact_review_mode").is_none());
        assert!(!confirms(&project_view(&original).unwrap(), &result));
    }
    #[test]
    fn inheritance_resets_five_managed_overrides_and_preserves_other_fields() {
        let raw = json!({"id":"default-cli-project", "project_conversations":{"conversations":[{"conversation_id":"c"}]},
            "settings":{"fileAccessPolicy":"AGENT_SETTING_POLICY_DENY","autoExecutionPolicy":SANDBOX_AUTO_EXEC,
            "artifactReviewMode":"ARTIFACT_REVIEW_MODE_ALWAYS","sandboxMode":true,"permissionPreset":PRESET_NONE,"securityPlugins":{"keep":{}}}});
        let updated = patched_project(raw, &PolicyPatch { inherit:true, ..PolicyPatch::default() }).unwrap();
        let view = project_view(&updated).unwrap();
        assert!(view.is_inheriting_global && view.local_execution);
        assert_eq!(view.conversation_ids, vec!["c".to_owned()]);
        assert_eq!(updated["settings"]["securityPlugins"], json!({"keep":{}}));
        assert!(!PolicyPatch { inherit:true, auto:Some(REVIEW_AUTO_EXEC), ..PolicyPatch::default() }.valid());
    }
    #[test]
    fn project_turbo_and_auto_presets_write_native_permission_preset() {
        let raw = json!({"id":"proj-1","name":"Video","settings":{"sandboxMode":false}});
        let turbo = patched_project(raw.clone(), &PolicyPatch {
            auto: Some(EAGER_AUTO_EXEC),
            file: Some(POLICY_ALLOW),
            ..PolicyPatch::default()
        }).unwrap();
        assert_eq!(project_view(&turbo).unwrap().preset.as_deref(), Some(PRESET_TURBO));

        let auto = patched_project(raw, &PolicyPatch {
            auto: Some(AUTO_AUTO_EXEC),
            file: Some(POLICY_ASK),
            ..PolicyPatch::default()
        }).unwrap();
        assert_eq!(project_view(&auto).unwrap().preset.as_deref(), Some(PRESET_AUTO));
    }
}
