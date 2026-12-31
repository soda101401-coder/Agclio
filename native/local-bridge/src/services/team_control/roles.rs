//! Team roles and approved Markdown, stored in the existing Android/host profile paths.
use super::store::ControlStore;
use super::{
    TeamControlPlane, err_json, now_ms, ok_json,
    role_templates::{DRAFT, NOVEL_TEAM_ROLES, RETIRED_PRESETS},
};
use crate::services::storage::shared_profile;
use axum::{Json, extract::State, http::StatusCode, response::Response};
use serde::{Deserialize, Serialize};
use serde_json::{Value, json};
use sha2::{Digest, Sha256};
use std::{
    collections::HashSet,
    fs::{self, File, OpenOptions},
    io::{self, Read, Write},
    path::Path,
};

const MARKDOWN_LIMIT: usize = 128 * 1024;
const REGISTRY_LIMIT: usize = 8 * 1024 * 1024;

fn default_agent() -> String {
    "AGY".into()
}

#[derive(Clone, Deserialize, Serialize)]
#[serde(rename_all = "camelCase")]
struct Role {
    id: String,
    display_name: String,
    #[serde(default)]
    summary: String,
    #[serde(default = "default_agent")]
    agent_kind: String,
    #[serde(default)]
    model_id: String,
    #[serde(default)]
    enabled: bool,
    #[serde(default)]
    approved_content: Option<String>,
    #[serde(default)]
    built_in: bool,
    #[serde(default)]
    updated_at_ms: u64,
    #[serde(default)]
    acp_provider_id: Option<String>,
}

#[derive(Deserialize, Serialize)]
#[serde(rename_all = "camelCase")]
struct Settings {
    #[serde(default = "default_depth")]
    max_depth: u8,
}

fn default_depth() -> u8 {
    3
}

impl Default for Settings {
    fn default() -> Self {
        Self {
            max_depth: default_depth(),
        }
    }
}

#[derive(Deserialize, Serialize)]
struct Registry {
    version: u8,
    #[serde(default)]
    roles: Vec<Role>,
    #[serde(default)]
    settings: Settings,
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct Draft {
    display_name: String,
    summary: String,
    agent_kind: String,
    model_id: String,
    enabled: bool,
    markdown: String,
    acp_provider_id: Option<String>,
}

#[derive(Deserialize)]
pub(super) struct Request {
    profile: String,
    #[serde(flatten)]
    action: Action,
}

#[derive(Deserialize)]
#[serde(tag = "action", rename_all = "snake_case")]
enum Action {
    List,
    Lookup,
    Depth,
    SetDepth {
        max_depth: u8,
    },
    Create {
        id: String,
        draft: Draft,
    },
    Update {
        id: String,
        expected_markdown: String,
        draft: Draft,
    },
    Enable {
        id: String,
        enabled: bool,
        viewed_markdown: Option<String>,
    },
    Reset {
        id: String,
        expected_markdown: String,
    },
    Delete {
        id: String,
        expected_markdown: String,
    },
    SeedNovelTeam,
}

fn invalid(msg: &str) -> io::Error {
    io::Error::new(io::ErrorKind::InvalidInput, msg)
}
fn conflict() -> io::Error {
    io::Error::new(
        io::ErrorKind::AlreadyExists,
        "Role changed on disk; reload before editing",
    )
}
fn missing() -> io::Error {
    io::Error::new(io::ErrorKind::NotFound, "Role does not exist")
}

fn slug(raw: &str) -> String {
    let mut text = String::new();
    for ch in raw.trim().chars().flat_map(char::to_lowercase) {
        if ch.is_ascii_lowercase() || ch.is_ascii_digit() {
            text.push(ch);
        } else if (matches!(ch, '_' | '-' | '.') || ch.is_whitespace())
            && !text.is_empty()
            && !text.ends_with('-')
        {
            text.push('-');
        }
        if text.len() == 48 {
            break;
        }
    }
    text.trim_end_matches('-').to_owned()
}

fn humanize(id: &str) -> String {
    id.split('-')
        .map(|part| {
            let mut chars = part.chars();
            chars
                .next()
                .map(|ch| ch.to_ascii_uppercase().to_string() + chars.as_str())
                .unwrap_or_default()
        })
        .collect::<Vec<_>>()
        .join(" ")
}

fn title(markdown: &str) -> Option<&str> {
    markdown
        .lines()
        .map(str::trim)
        .find_map(|line| line.strip_prefix("# "))
        .map(str::trim)
        .filter(|s| !s.is_empty())
}

fn lead(markdown: &str) -> String {
    markdown
        .lines()
        .map(str::trim)
        .find(|line| {
            !line.is_empty()
                && !line.starts_with('#')
                && !line.starts_with("---")
                && !line.starts_with("```")
        })
        .map(|line| {
            let line = line.strip_prefix('>').unwrap_or(line);
            let line = line.strip_prefix('-').unwrap_or(line);
            line.strip_prefix('*')
                .unwrap_or(line)
                .trim()
                .chars()
                .take(140)
                .collect()
        })
        .unwrap_or_default()
}

fn render_draft(name: &str, summary: &str) -> String {
    let intro = if summary.is_empty() {
        "Define this role's scope, boundaries, and deliverables."
    } else {
        summary
    };
    // Do not interpret braces contained in a user's title or summary.
    let (before, rest) = DRAFT.split_once("{title}").expect("role draft title");
    let (middle, after) = rest.split_once("{intro}").expect("role draft intro");
    [before, name, middle, intro, after].concat()
}

fn digest(markdown: &str) -> String {
    hex::encode(Sha256::digest(markdown.as_bytes()))
}

fn directory(path: &Path) -> io::Result<()> {
    match fs::symlink_metadata(path) {
        Ok(meta) if meta.is_dir() => Ok(()),
        Ok(_) => Err(invalid("Invalid Team roles directory")),
        Err(e) if e.kind() == io::ErrorKind::NotFound => {
            let mut builder = fs::DirBuilder::new();
            #[cfg(unix)]
            {
                use std::os::unix::fs::DirBuilderExt;
                builder.mode(0o700);
            }
            builder.create(path)
        }
        Err(e) => Err(e),
    }
}

fn metadata(path: &Path) -> io::Result<Option<fs::Metadata>> {
    match fs::symlink_metadata(path) {
        Ok(meta) if meta.is_file() => Ok(Some(meta)),
        Ok(_) => Err(invalid("Role path is not a regular file")),
        Err(e) if e.kind() == io::ErrorKind::NotFound => Ok(None),
        Err(e) => Err(e),
    }
}

fn read(path: &Path, limit: usize) -> io::Result<Option<String>> {
    if metadata(path)?.is_none() {
        return Ok(None);
    }
    let mut opts = OpenOptions::new();
    opts.read(true);
    #[cfg(unix)]
    {
        use std::os::unix::fs::OpenOptionsExt;
        opts.custom_flags(libc::O_NOFOLLOW | libc::O_NONBLOCK);
    }
    let file = opts.open(path)?;
    let meta = file.metadata()?;
    if !meta.is_file() || meta.len() > limit as u64 {
        return Err(invalid("Role file exceeds its storage limit"));
    }
    let mut content = String::new();
    file.take(limit as u64 + 1).read_to_string(&mut content)?;
    if content.len() > limit {
        return Err(invalid("Role file exceeds its storage limit"));
    }
    Ok(Some(content))
}

fn write(path: &Path, data: &[u8]) -> io::Result<()> {
    metadata(path)?;
    let parent = path
        .parent()
        .ok_or_else(|| invalid("Missing role parent"))?;
    let mut staged = tempfile::NamedTempFile::new_in(parent)?;
    staged.write_all(data)?;
    staged.as_file().sync_all()?;
    staged.persist(path).map_err(|e| e.error)?;
    #[cfg(unix)]
    File::open(parent)?.sync_all()?;
    Ok(())
}

fn write_md(path: &Path, body: &str) -> io::Result<()> {
    if body.len() > MARKDOWN_LIMIT {
        return Err(invalid("Role Markdown exceeds 128 KiB"));
    }
    write(path, body.as_bytes())
}

fn save(path: &Path, registry: &Registry) -> io::Result<()> {
    let bytes = serde_json::to_vec_pretty(registry).map_err(io::Error::other)?;
    if bytes.len() > REGISTRY_LIMIT {
        return Err(invalid("Role registry exceeds its storage limit"));
    }
    write(path, &bytes)
}

fn preset(id: &str, name: &str, summary: &str, ts: u64) -> Role {
    Role {
        id: id.into(),
        display_name: name.into(),
        summary: summary.into(),
        agent_kind: default_agent(),
        model_id: String::new(),
        enabled: false,
        approved_content: None,
        built_in: true,
        updated_at_ms: ts,
        acp_provider_id: None,
    }
}

fn is_untouched_retired_preset(role: &Role, roles_dir: &Path) -> bool {
    if !role.built_in
        || role.enabled
        || role.approved_content.is_some()
        || role.agent_kind != default_agent()
        || !role.model_id.is_empty()
        || role.acp_provider_id.is_some()
    {
        return false;
    }
    let Some((_, name, summary, body)) = RETIRED_PRESETS.iter().find(|(id, _, _, _)| *id == role.id)
    else {
        return false;
    };
    if role.display_name != *name || role.summary != *summary {
        return false;
    }
    let md = roles_dir.join(format!("{}.md", role.id));
    match read(&md, MARKDOWN_LIMIT) {
        Ok(None) => true,
        Ok(Some(existing)) => existing == *body,
        Err(_) => false,
    }
}

fn load(path: &Path, roles_dir: &Path, ts: u64) -> io::Result<Registry> {
    let Some(content) = read(path, REGISTRY_LIMIT)? else {
        let state = Registry {
            version: 1,
            roles: Vec::new(),
            settings: Settings::default(),
        };
        save(path, &state)?;
        return Ok(state);
    };
    let mut state: Registry = serde_json::from_str(&content).map_err(io::Error::other)?;
    if state.version != 1 {
        return Err(invalid("Unsupported Team role registry version"));
    }
    let mut seen = HashSet::new();
    let mut dirty = false;
    let mut retained = Vec::with_capacity(state.roles.len());
    for mut role in state.roles {
        if role.id.is_empty() || slug(&role.id) != role.id || !seen.insert(role.id.clone()) {
            dirty = true;
            continue;
        }
        if is_untouched_retired_preset(&role, roles_dir) {
            let md = roles_dir.join(format!("{}.md", role.id));
            if let Ok(Some(meta)) = metadata(&md)
                && meta.is_file()
            {
                let _ = fs::remove_file(&md);
            }
            dirty = true;
            continue;
        }
        if role.built_in {
            role.built_in = false;
            dirty = true;
        }
        retained.push(role);
    }
    state.roles = retained;
    let clamped = state.settings.max_depth.clamp(1, 5);
    if clamped != state.settings.max_depth {
        state.settings.max_depth = clamped;
        dirty = true;
    }
    if dirty {
        let _ = ts;
        save(path, &state)?;
    }
    Ok(state)
}

fn sync(state: &mut Registry, dir: &Path, ts: u64) -> io::Result<(Vec<String>, bool)> {
    let mut dirty = false;
    let mut known: HashSet<String> = state.roles.iter().map(|r| r.id.clone()).collect();
    let mut paths = fs::read_dir(dir)?
        .map(|item| item.map(|i| i.path()))
        .collect::<io::Result<Vec<_>>>()?;
    paths.sort();
    for path in paths {
        let Some(id) = path.file_stem().and_then(|s| s.to_str()) else {
            continue;
        };
        if path.extension().and_then(|s| s.to_str()) != Some("md")
            || known.contains(id)
            || id.is_empty()
            || slug(id) != id
        {
            continue;
        }
        let file = fs::symlink_metadata(&path)?;
        if !file.is_file() || file.len() > MARKDOWN_LIMIT as u64 {
            continue;
        }
        let Some(body) = read(&path, MARKDOWN_LIMIT)? else {
            continue;
        };
        let mut role = preset(id, "", "", ts);
        role.built_in = false;
        role.display_name = title(&body)
            .map(str::to_owned)
            .unwrap_or_else(|| humanize(id));
        role.summary = lead(&body);
        role.updated_at_ms = file
            .modified()
            .ok()
            .and_then(|time| time.duration_since(std::time::UNIX_EPOCH).ok())
            .map_or(ts, |elapsed| elapsed.as_millis() as u64);
        state.roles.push(role);
        known.insert(id.into());
        dirty = true;
    }
    let mut bodies = Vec::with_capacity(state.roles.len());
    for role in &mut state.roles {
        let path = dir.join(format!("{}.md", role.id));
        let body = match read(&path, MARKDOWN_LIMIT)? {
            Some(body) => body,
            None => {
                if role.enabled {
                    role.enabled = false;
                    role.approved_content = None;
                    dirty = true;
                }
                let body = render_draft(&role.display_name, &role.summary);
                write_md(&path, &body)?;
                body
            }
        };
        if role.enabled
            && (body.trim().is_empty()
                || role.approved_content.as_deref() != Some(digest(&body).as_str()))
        {
            role.enabled = false;
            role.approved_content = None;
            dirty = true;
        }
        bodies.push(body);
    }
    Ok((bodies, dirty))
}

fn from_draft(
    id: String,
    draft: Draft,
    built_in: bool,
    ts: u64,
    create: bool,
) -> io::Result<(Role, String)> {
    let name = draft.display_name.trim();
    let summary = draft.summary.trim();
    if name.is_empty() || draft.agent_kind.trim().is_empty() {
        return Err(invalid("Role requires a name and an agent"));
    }
    let body = if create && draft.markdown.trim().is_empty() {
        render_draft(name, summary)
    } else {
        draft.markdown
    };
    if draft.enabled && body.trim().is_empty() {
        return Err(invalid("Enable requires nonempty role Markdown"));
    }
    Ok((
        Role {
            id,
            display_name: name.into(),
            summary: summary.into(),
            agent_kind: draft.agent_kind,
            model_id: draft.model_id.trim().into(),
            enabled: draft.enabled,
            approved_content: draft.enabled.then(|| digest(&body)),
            built_in,
            updated_at_ms: ts,
            acp_provider_id: draft
                .acp_provider_id
                .map(|id| id.trim().to_owned())
                .filter(|id| !id.is_empty()),
        },
        body,
    ))
}

fn snapshot(
    state: &Registry,
    bodies: &[String],
    lookup: bool,
    ts: u64,
    changed_id: Option<&str>,
) -> Value {
    let records: Vec<_> = state.roles.iter().zip(bodies)
        .filter(|(role, _)| !lookup || role.enabled)
        .map(|(role, markdown)| json!({
            "config": role,
            "markdown": markdown,
            "description": if role.summary.trim().is_empty() { lead(markdown) } else { role.summary.clone() },
        })).collect();
    json!({
        "roles": records, "settings": state.settings, "syncedAtMs": ts,
        "draftTemplate": DRAFT, "changedId": changed_id,
    })
}

fn run(home: &Path, profile: &str, action: Action, ts: u64) -> io::Result<Value> {
    let base = home.join("agclio_team");
    directory(&base)?;
    let base = base.join(profile);
    directory(&base)?;
    let roles_dir = base.join("roles");
    directory(&roles_dir)?;
    let registry = base.join("roles.json");
    let mut state = load(&registry, &roles_dir, ts)?;
    if matches!(action, Action::Depth) {
        return Ok(json!({ "settings": state.settings }));
    }
    if let Action::SetDepth { max_depth } = action {
        state.settings.max_depth = max_depth.clamp(1, 5);
        save(&registry, &state)?;
        return Ok(json!({ "settings": state.settings }));
    }
    let (mut bodies, dirty) = sync(&mut state, &roles_dir, ts)?;
    if dirty {
        save(&registry, &state)?;
    }
    let lookup = matches!(action, Action::Lookup);
    let mut changed_id = None;
    let find = |roles: &[Role], id: &str| roles.iter().position(|r| r.id == id).ok_or_else(missing);
    match action {
        Action::List | Action::Lookup => {}
        Action::Create { id, draft } => {
            let id = slug(if id.trim().is_empty() {
                &draft.display_name
            } else {
                &id
            });
            if id.is_empty() {
                return Err(invalid("Role ID must contain letters or digits"));
            }
            if state.roles.iter().any(|role| role.id == id) {
                return Err(io::Error::new(
                    io::ErrorKind::AlreadyExists,
                    "Role ID already exists",
                ));
            }
            let (role, body) = from_draft(id.clone(), draft, false, ts, true)?;
            write_md(&roles_dir.join(format!("{id}.md")), &body)?;
            state.roles.push(role);
            bodies.push(body);
            changed_id = Some(id);
        }
        Action::Update {
            id,
            expected_markdown,
            draft,
        } => {
            let i = find(&state.roles, &id)?;
            if bodies[i] != expected_markdown {
                return Err(conflict());
            }
            let (role, body) = from_draft(id.clone(), draft, state.roles[i].built_in, ts, false)?;
            write_md(&roles_dir.join(format!("{id}.md")), &body)?;
            state.roles[i] = role;
            bodies[i] = body;
            changed_id = Some(id);
        }
        Action::Enable {
            id,
            enabled,
            viewed_markdown,
        } => {
            let i = find(&state.roles, &id)?;
            if enabled
                && (bodies[i].trim().is_empty()
                    || viewed_markdown.as_deref() != Some(bodies[i].as_str()))
            {
                return Err(conflict());
            }
            let role = &mut state.roles[i];
            role.enabled = enabled;
            role.approved_content = enabled.then(|| digest(&bodies[i]));
            role.updated_at_ms = ts;
            changed_id = Some(id);
        }
        Action::Reset {
            id,
            expected_markdown,
        } => {
            let i = find(&state.roles, &id)?;
            if bodies[i] != expected_markdown {
                return Err(conflict());
            }
            return Err(invalid("Role is not built in"));
        }
        Action::Delete {
            id,
            expected_markdown,
        } => {
            let i = find(&state.roles, &id)?;
            if state.roles[i].built_in {
                return Err(invalid("Built-in roles cannot be deleted"));
            }
            if bodies[i] != expected_markdown {
                return Err(conflict());
            }
            let from = roles_dir.join(format!("{id}.md"));
            let mut staged = tempfile::Builder::new()
                .prefix(".deleted-role-")
                .tempfile_in(&roles_dir)?;
            fs::rename(&from, staged.path())?;
            state.roles.remove(i);
            bodies.remove(i);
            if let Err(error) = save(&registry, &state) {
                if fs::rename(staged.path(), &from).is_err() {
                    staged.disable_cleanup(true); // preserve the user's Markdown for recovery
                }
                return Err(error);
            }
            return Ok(snapshot(&state, &bodies, false, ts, Some(&id)));
        }
        Action::SeedNovelTeam => {
            let mut last_seeded: Option<String> = None;
            for (id, name, summary, body) in NOVEL_TEAM_ROLES {
                if state.roles.iter().any(|r| r.id == id) {
                    continue;
                }
                let md = roles_dir.join(format!("{id}.md"));
                let actual_body = match read(&md, MARKDOWN_LIMIT)? {
                    Some(existing) => existing,
                    None => {
                        write_md(&md, body)?;
                        body.to_owned()
                    }
                };
                let mut role = preset(id, name, summary, ts);
                role.built_in = false;
                role.enabled = true;
                role.approved_content = Some(digest(&actual_body));
                state.roles.push(role);
                bodies.push(actual_body);
                last_seeded = Some(id.to_owned());
            }
            changed_id = last_seeded;
        }
        Action::Depth | Action::SetDepth { .. } => {
            unreachable!("Settings handled before reading Markdown")
        }
    };
    if changed_id.is_some() {
        save(&registry, &state)?;
    }
    Ok(snapshot(&state, &bodies, lookup, ts, changed_id.as_deref()))
}

fn execute(store: &ControlStore, request: Request) -> io::Result<Value> {
    if !shared_profile(&request.profile) {
        return Err(invalid("Invalid Team storage profile"));
    }
    store.with_home_lock(|home| run(home, &request.profile, request.action, now_ms()))
}

pub(super) fn current_depth(store:&ControlStore,profile:&str)->io::Result<u32>{
    let reply=execute(store,Request{profile:profile.to_owned(),action:Action::Depth})?;
    reply["settings"]["maxDepth"].as_u64().filter(|n|(1..=5).contains(n)).map(|n|n as u32).ok_or_else(||io::Error::other("Team depth unavailable"))
}

/// The Settings editor is local even when the selected development endpoint is remote.
/// Use the same native command and lock without booting a server or any Agent.
pub(crate) fn run_roles_tool() -> io::Result<()> {
    super::store::run_local_data_tool(execute)
}

pub(super) async fn handle(
    State(plane): State<TeamControlPlane>,
    Json(request): Json<Request>,
) -> Response {
    match tokio::task::spawn_blocking(move || execute(&plane.store, request)).await {
        Ok(Ok(result)) => ok_json(result),
        Ok(Err(e)) if e.kind() == io::ErrorKind::InvalidInput => {
            err_json(StatusCode::BAD_REQUEST, e.to_string())
        }
        Ok(Err(e)) if e.kind() == io::ErrorKind::AlreadyExists => {
            err_json(StatusCode::CONFLICT, e.to_string())
        }
        Ok(Err(e)) if e.kind() == io::ErrorKind::NotFound => {
            err_json(StatusCode::NOT_FOUND, e.to_string())
        }
        Ok(Err(_)) | Err(_) => err_json(
            StatusCode::SERVICE_UNAVAILABLE,
            "Team roles are unavailable",
        ),
    }
}

#[cfg(test)]
#[path = "roles_tests.rs"]
mod tests;
