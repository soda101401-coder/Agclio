//! Remote/standalone `/api/agent-skills/*` HTTP route parity backed by `skills_catalog`.
use super::{
    archive, assign, checked_dir, guest_path, invalid, list, Layout, Request as CatalogRequest,
};
use crate::services::mcp_memory::SharedStoreState;
use axum::{
    body::Bytes,
    extract::{Path as AxumPath, Query, State},
    http::{header, Method, StatusCode},
    response::{IntoResponse, Response},
    Json,
};
use serde::Deserialize;
use serde_json::{json, Value};
use std::{
    collections::BTreeMap,
    fs::{self, OpenOptions},
    io::{self, Write},
    os::unix::fs::OpenOptionsExt,
    path::{Path, PathBuf},
    sync::{Mutex, OnceLock},
    time::Duration,
};

const ARCHIVE_LIMIT: u64 = 256 * 1024 * 1024;

fn remote_lock() -> &'static Mutex<()> {
    static LOCK: OnceLock<Mutex<()>> = OnceLock::new();
    LOCK.get_or_init(|| Mutex::new(()))
}

fn valid_repo_segment(s: &str) -> bool {
    !s.is_empty()
        && s.len() <= 100
        && s != "."
        && s != ".."
        && s.bytes().all(|b| b.is_ascii_alphanumeric() || b"._-".contains(&b))
}

fn valid_safe_path(s: &str) -> bool {
    s.is_empty()
        || (s.len() <= 4096
            && s.split('/').all(|part| {
                !part.is_empty()
                    && part != "."
                    && part != ".."
                    && !part.chars().any(|c| c == '\\' || c == ':' || c.is_control())
            }))
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub(super) struct GitHubSource {
    pub repo: String,
    pub reference: String,
    pub subpath: String,
}

pub(super) fn parse_github_source(input: &str) -> io::Result<GitHubSource> {
    let trimmed = input
        .trim()
        .split(['?', '#'])
        .next()
        .unwrap_or("")
        .trim_end_matches('/');
    let lower = trimmed.to_ascii_lowercase();
    let stripped = if let Some(rest) = lower.strip_prefix("https://www.github.com/") {
        &trimmed[trimmed.len() - rest.len()..]
    } else if let Some(rest) = lower.strip_prefix("https://github.com/") {
        &trimmed[trimmed.len() - rest.len()..]
    } else if let Some(rest) = lower.strip_prefix("http://www.github.com/") {
        &trimmed[trimmed.len() - rest.len()..]
    } else if let Some(rest) = lower.strip_prefix("http://github.com/") {
        &trimmed[trimmed.len() - rest.len()..]
    } else if let Some(rest) = lower.strip_prefix("www.github.com/") {
        &trimmed[trimmed.len() - rest.len()..]
    } else if let Some(rest) = lower.strip_prefix("github.com/") {
        &trimmed[trimmed.len() - rest.len()..]
    } else {
        trimmed
    };

    let parts: Vec<&str> = stripped.split('/').collect();
    let (repo, reference, subpath) = if parts.len() >= 4 && matches!(parts[2], "tree" | "blob") {
        let repo = format!("{}/{}", parts[0], parts[1]);
        let reference = parts[3].to_owned();
        let rest = parts[4..].join("/");
        let rest = rest.trim_matches('/');
        let subpath = if parts[2] == "blob" {
            match rest.rsplit_once('/') {
                Some((parent, _)) => parent.to_owned(),
                None => String::new(),
            }
        } else {
            rest.to_owned()
        };
        (repo, reference, subpath)
    } else {
        let (repo_part, ref_part) = match stripped.split_once('@') {
            Some((r, rf)) => {
                if rf.trim().is_empty() {
                    return Err(invalid("Invalid repository ref"));
                }
                (r, rf)
            }
            None => (stripped, ""),
        };
        let repo = repo_part.strip_suffix(".git").unwrap_or(repo_part).to_owned();
        (repo, ref_part.to_owned(), String::new())
    };

    let repo_parts: Vec<&str> = repo.split('/').collect();
    if repo_parts.len() != 2 || !repo_parts.iter().all(|p| valid_repo_segment(p)) {
        return Err(invalid("Invalid GitHub repository"));
    }
    if !valid_safe_path(&reference) || !valid_safe_path(&subpath) {
        return Err(invalid("Invalid repository path or ref"));
    }
    Ok(GitHubSource { repo, reference, subpath })
}

struct StagedArchive {
    token: String,
    file: PathBuf,
}

impl Drop for StagedArchive {
    fn drop(&mut self) {
        let _ = fs::remove_file(&self.file);
    }
}

async fn download_github_archive(home: &Path, source: &GitHubSource) -> io::Result<StagedArchive> {
    let root = checked_dir(&fs::canonicalize(home)?, Path::new(".extension-staging"), true)?;
    let token = {
        use sha2::{Digest, Sha256};
        use std::sync::atomic::{AtomicU64, Ordering};
        static SEQ: AtomicU64 = AtomicU64::new(1);
        let now = std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .map(|d| d.as_nanos())
            .unwrap_or(0);
        let seq = SEQ.fetch_add(1, Ordering::Relaxed);
        let digest = Sha256::digest(format!("{now}:{}:{seq}", std::process::id()).as_bytes());
        hex::encode(&digest[..16])
    };
    let file_path = root.join(format!("{token}.zip"));
    let ref_segment = if source.reference.is_empty() { "HEAD" } else { &source.reference };
    let url = format!("https://codeload.github.com/{}/zip/{ref_segment}", source.repo);

    let client = reqwest::Client::builder()
        .redirect(reqwest::redirect::Policy::none())
        .connect_timeout(Duration::from_secs(12))
        .timeout(Duration::from_secs(240))
        .build()
        .map_err(io::Error::other)?;
    let mut resp = client
        .get(&url)
        .header(reqwest::header::USER_AGENT, "Agclio")
        .send()
        .await
        .map_err(io::Error::other)?;
    if !resp.status().is_success() {
        return Err(io::Error::other(format!("GitHub archive download failed: HTTP {}", resp.status().as_u16())));
    }
    if resp.content_length().is_some_and(|len| len > ARCHIVE_LIMIT) {
        return Err(invalid("Repository archive too large"));
    }

    let mut file = OpenOptions::new()
        .write(true)
        .create_new(true)
        .custom_flags(libc::O_NOFOLLOW)
        .open(&file_path)?;
    let staged = StagedArchive { token, file: file_path };
    let mut total = 0u64;
    while let Some(chunk) = resp.chunk().await.map_err(io::Error::other)? {
        total = total.saturating_add(chunk.len() as u64);
        if total > ARCHIVE_LIMIT {
            return Err(invalid("Repository archive too large"));
        }
        file.write_all(&chunk)?;
    }
    file.sync_all()?;
    Ok(staged)
}

fn empty_catalog_request(operation: &str, agent: String) -> CatalogRequest {
    CatalogRequest {
        container: String::new(),
        termux: false,
        home_identity: String::new(),
        profile: String::new(),
        operation: operation.to_owned(),
        agent,
        id: String::new(),
        enabled: false,
        archive: String::new(),
        repo: String::new(),
        reference: String::new(),
        subpath: String::new(),
        paths: Vec::new(),
        replace: false,
        expected_source: None,
        config_dirs: BTreeMap::new(),
    }
}

fn parse_json_body<T: for<'de> Deserialize<'de>>(body: &Bytes) -> io::Result<T> {
    serde_json::from_slice(body).map_err(|e| invalid(&format!("Invalid JSON payload: {e}")))
}

#[derive(Deserialize)]
struct InspectPayload {
    source: String,
    #[serde(default = "default_shared")]
    agent: String,
}

#[derive(Deserialize)]
struct InstallPayload {
    #[serde(default = "default_shared")]
    agent: String,
    source: String,
    #[serde(default)]
    paths: Vec<String>,
    #[serde(default)]
    replace: bool,
}

#[derive(Deserialize)]
struct UpdateRemovePayload {
    #[serde(default = "default_shared")]
    agent: String,
    id: String,
}

#[derive(Deserialize)]
struct AssignPayload {
    agent: String,
    id: String,
    enabled: bool,
}

#[derive(Deserialize)]
struct AgyPluginPayload {
    source: String,
}

fn default_shared() -> String {
    "shared".to_owned()
}

fn json_reply(status: StatusCode, body: Value) -> Response {
    (status, [(header::CACHE_CONTROL, "no-store")], Json(body)).into_response()
}

fn io_reply(result: io::Result<Value>) -> Response {
    match result {
        Ok(value) => json_reply(StatusCode::OK, value),
        Err(err) => json_reply(StatusCode::BAD_REQUEST, json!({"success": false, "error": err.to_string()})),
    }
}

pub async fn remote_root_dispatch(
    State(state): State<SharedStoreState>,
    method: Method,
    Query(query): Query<BTreeMap<String, String>>,
    body: Bytes,
) -> Response {
    remote_dispatch_inner(state, method, "", query, body).await
}

pub async fn remote_subroute_dispatch(
    State(state): State<SharedStoreState>,
    method: Method,
    AxumPath(route): AxumPath<String>,
    Query(query): Query<BTreeMap<String, String>>,
    body: Bytes,
) -> Response {
    remote_dispatch_inner(state, method, route.trim_matches('/'), query, body).await
}

async fn remote_dispatch_inner(
    state: SharedStoreState,
    method: Method,
    route: &str,
    query: BTreeMap<String, String>,
    body: Bytes,
) -> Response {
    let home_dir = state.home_dir.clone();
    match (method.as_str(), route) {
        ("GET", "" | "list") => {
            let agent = query.get("agent").cloned().filter(|s| !s.trim().is_empty()).unwrap_or_else(default_shared);
            let res = tokio::task::spawn_blocking(move || {
                let _guard = remote_lock().lock().map_err(|_| io::Error::other("Skills catalog lock failed"))?;
                let home = Layout::standalone(&home_dir)?;
                archive::recover(&home, "shared")?;
                if agent != "shared" { archive::recover(&home, &agent)?; }
                Ok(json!({"success": true, "dir": guest_path(&home, &agent)?, "skills": list(&home, &agent)?}))
            })
            .await
            .unwrap_or_else(|_| Err(io::Error::other("Skills list interrupted")));
            io_reply(res)
        }
        ("POST", "remove") => {
            let payload: UpdateRemovePayload = match parse_json_body(&body) {
                Ok(p) => p,
                Err(e) => return io_reply(Err(e)),
            };
            let res = tokio::task::spawn_blocking(move || {
                let _guard = remote_lock().lock().map_err(|_| io::Error::other("Skills catalog lock failed"))?;
                let home = Layout::standalone(&home_dir)?;
                archive::recover(&home, "shared")?;
                if payload.agent != "shared" { archive::recover(&home, &payload.agent)?; }
                archive::remove(&home, &payload.agent, &payload.id)?;
                Ok(json!({"success": true}))
            })
            .await
            .unwrap_or_else(|_| Err(io::Error::other("Skills remove interrupted")));
            io_reply(res)
        }
        ("POST", "assign") => {
            let payload: AssignPayload = match parse_json_body(&body) {
                Ok(p) => p,
                Err(e) => return io_reply(Err(e)),
            };
            let res = tokio::task::spawn_blocking(move || {
                let _guard = remote_lock().lock().map_err(|_| io::Error::other("Skills catalog lock failed"))?;
                let home = Layout::standalone(&home_dir)?;
                archive::recover(&home, "shared")?;
                archive::recover(&home, &payload.agent)?;
                assign(&home, &payload.agent, &payload.id, payload.enabled)?;
                Ok(json!({"success": true}))
            })
            .await
            .unwrap_or_else(|_| Err(io::Error::other("Skills assign interrupted")));
            io_reply(res)
        }
        ("POST", "inspect") => {
            let payload: InspectPayload = match parse_json_body(&body) {
                Ok(p) => p,
                Err(e) => return io_reply(Err(e)),
            };
            let source = match parse_github_source(&payload.source) {
                Ok(s) => s,
                Err(e) => return io_reply(Err(e)),
            };
            let staged = match download_github_archive(&home_dir, &source).await {
                Ok(s) => s,
                Err(e) => return io_reply(Err(e)),
            };
            let token = staged.token.clone();
            let res = tokio::task::spawn_blocking(move || {
                let _guard = remote_lock().lock().map_err(|_| io::Error::other("Skills catalog lock failed"))?;
                let home = Layout::standalone(&home_dir)?;
                archive::recover(&home, "shared")?;
                if payload.agent != "shared" { archive::recover(&home, &payload.agent)?; }
                let mut req = empty_catalog_request("inspect", payload.agent);
                req.archive = token;
                req.repo = source.repo;
                req.reference = source.reference;
                req.subpath = source.subpath;
                archive::operate(&home_dir, &home, &req)
            })
            .await
            .unwrap_or_else(|_| Err(io::Error::other("Skills inspect interrupted")));
            drop(staged);
            io_reply(res)
        }
        ("POST", "install") => {
            let payload: InstallPayload = match parse_json_body(&body) {
                Ok(p) => p,
                Err(e) => return io_reply(Err(e)),
            };
            let source = match parse_github_source(&payload.source) {
                Ok(s) => s,
                Err(e) => return io_reply(Err(e)),
            };
            let staged = match download_github_archive(&home_dir, &source).await {
                Ok(s) => s,
                Err(e) => return io_reply(Err(e)),
            };
            let token = staged.token.clone();
            let res = tokio::task::spawn_blocking(move || {
                let _guard = remote_lock().lock().map_err(|_| io::Error::other("Skills catalog lock failed"))?;
                let home = Layout::standalone(&home_dir)?;
                archive::recover(&home, "shared")?;
                if payload.agent != "shared" { archive::recover(&home, &payload.agent)?; }
                let mut req = empty_catalog_request("install", payload.agent);
                req.archive = token;
                req.repo = source.repo;
                req.reference = source.reference;
                req.subpath = source.subpath;
                req.paths = payload.paths;
                req.replace = payload.replace;
                archive::operate(&home_dir, &home, &req)
            })
            .await
            .unwrap_or_else(|_| Err(io::Error::other("Skills install interrupted")));
            drop(staged);
            io_reply(res)
        }
        ("POST", "update") => {
            let payload: UpdateRemovePayload = match parse_json_body(&body) {
                Ok(p) => p,
                Err(e) => return io_reply(Err(e)),
            };
            let home_for_source = home_dir.clone();
            let agent_for_source = payload.agent.clone();
            let id_for_source = payload.id.clone();
            let existing_source = match tokio::task::spawn_blocking(move || {
                let _guard = remote_lock().lock().map_err(|_| io::Error::other("Skills catalog lock failed"))?;
                let home = Layout::standalone(&home_for_source)?;
                archive::source_for_update(&home, &agent_for_source, &id_for_source)
            })
            .await
            .unwrap_or_else(|_| Err(io::Error::other("Skills source lookup interrupted")))
            {
                Ok(v) => v,
                Err(e) => return io_reply(Err(e)),
            };
            let source = GitHubSource {
                repo: existing_source["repo"].as_str().unwrap_or_default().to_owned(),
                reference: existing_source["ref"].as_str().unwrap_or_default().to_owned(),
                subpath: existing_source["path"].as_str().unwrap_or_default().to_owned(),
            };
            let staged = match download_github_archive(&home_dir, &source).await {
                Ok(s) => s,
                Err(e) => return io_reply(Err(e)),
            };
            let token = staged.token.clone();
            let res = tokio::task::spawn_blocking(move || {
                let _guard = remote_lock().lock().map_err(|_| io::Error::other("Skills catalog lock failed"))?;
                let home = Layout::standalone(&home_dir)?;
                archive::recover(&home, "shared")?;
                if payload.agent != "shared" { archive::recover(&home, &payload.agent)?; }
                let mut req = empty_catalog_request("update", payload.agent);
                req.id = payload.id;
                req.archive = token;
                req.repo = source.repo;
                req.reference = source.reference;
                req.subpath = source.subpath;
                req.expected_source = Some(existing_source);
                archive::operate(&home_dir, &home, &req)
            })
            .await
            .unwrap_or_else(|_| Err(io::Error::other("Skills update interrupted")));
            drop(staged);
            io_reply(res)
        }
        ("POST", "agy-plugin") => {
            let payload: AgyPluginPayload = match parse_json_body(&body) {
                Ok(p) => p,
                Err(e) => return io_reply(Err(e)),
            };
            let source = match parse_github_source(&payload.source) {
                Ok(s) => s,
                Err(e) => return io_reply(Err(e)),
            };
            let staged = match download_github_archive(&home_dir, &source).await {
                Ok(s) => s,
                Err(e) => return io_reply(Err(e)),
            };
            let token = staged.token.clone();
            let home_for_stage = home_dir.clone();
            let token_for_stage = token.clone();
            let staged_path = match tokio::task::spawn_blocking(move || {
                let _guard = remote_lock().lock().map_err(|_| io::Error::other("Skills catalog lock failed"))?;
                let home = Layout::standalone(&home_for_stage)?;
                let mut req = empty_catalog_request("stage-plugin", "agy".to_owned());
                req.archive = token_for_stage;
                req.repo = source.repo;
                req.reference = source.reference;
                req.subpath = source.subpath;
                archive::stage_plugin(&home_for_stage, &home, &req)
            })
            .await
            .unwrap_or_else(|_| Err(io::Error::other("Plugin staging interrupted")))
            {
                Ok(v) => v["path"].as_str().unwrap_or_default().to_owned(),
                Err(e) => {
                    drop(staged);
                    return io_reply(Err(e));
                }
            };
            let cmd_out = tokio::process::Command::new("agy")
                .args(["plugin", "install", &staged_path])
                .output()
                .await;
            let home_for_cleanup = home_dir.clone();
            let _ = tokio::task::spawn_blocking(move || {
                if let Ok(_guard) = remote_lock().lock() {
                    if let Ok(home) = Layout::standalone(&home_for_cleanup) {
                        let mut req = empty_catalog_request("cleanup-plugin", "agy".to_owned());
                        req.archive = token;
                        let _ = archive::cleanup_plugin(&home, &req);
                    }
                }
            })
            .await;
            drop(staged);
            match cmd_out {
                Ok(output) => {
                    let combined = format!(
                        "{}{}",
                        String::from_utf8_lossy(&output.stdout),
                        String::from_utf8_lossy(&output.stderr)
                    )
                    .trim()
                    .to_owned();
                    if output.status.success() {
                        json_reply(StatusCode::OK, json!({"success": true, "output": combined}))
                    } else {
                        json_reply(
                            StatusCode::BAD_REQUEST,
                            json!({"success": false, "error": "agy plugin install failed", "output": combined}),
                        )
                    }
                }
                Err(err) => json_reply(
                    StatusCode::BAD_REQUEST,
                    json!({"success": false, "error": format!("failed to run agy plugin install: {err}")}),
                ),
            }
        }
        _ => json_reply(
            StatusCode::NOT_FOUND,
            json!({"success": false, "error": format!("unknown agent-skills call: {route}")}),
        ),
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use axum::{routing::any, Router};

    #[test]
    fn parses_github_sources_and_rejects_unsafe_paths() {
        let s1 = parse_github_source("https://github.com/owner/repo/tree/main/skills/a").unwrap();
        assert_eq!(s1, GitHubSource { repo: "owner/repo".into(), reference: "main".into(), subpath: "skills/a".into() });
        let s2 = parse_github_source("github.com/owner/repo/blob/v1/skills/a/SKILL.md").unwrap();
        assert_eq!(s2, GitHubSource { repo: "owner/repo".into(), reference: "v1".into(), subpath: "skills/a".into() });
        let s3 = parse_github_source("owner/repo.git@dev").unwrap();
        assert_eq!(s3, GitHubSource { repo: "owner/repo".into(), reference: "dev".into(), subpath: String::new() });
        assert!(parse_github_source("owner/repo/tree/main/../escape").is_err());
        assert!(parse_github_source("owner/repo@").is_err());
    }

    #[tokio::test]
    async fn remote_agent_skills_routes_support_list_assign_and_remove_without_404() {
        let dir = tempfile::tempdir().unwrap();
        let skill_dir = dir.path().join(".agclio/skills/demo-skill");
        fs::create_dir_all(&skill_dir).unwrap();
        fs::write(skill_dir.join("SKILL.md"), "---\nname: demo-skill\ndescription: Demo\n---\nBody\n").unwrap();

        let state = SharedStoreState { home_dir: dir.path().to_path_buf(), memory_namespace: None };
        let app = Router::new()
            .route("/api/agent-skills", any(remote_root_dispatch))
            .route("/api/agent-skills/", any(remote_root_dispatch))
            .route("/api/agent-skills/{*route}", any(remote_subroute_dispatch))
            .with_state(state);

        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let addr = listener.local_addr().unwrap();
        let server = tokio::spawn(async move {
            let _ = axum::serve(listener, app).await;
        });
        let client = reqwest::Client::new();
        let base = format!("http://{addr}");

        // GET /api/agent-skills/?agent=shared
        let resp = client.get(format!("{base}/api/agent-skills/?agent=shared")).send().await.unwrap();
        assert_eq!(resp.status(), StatusCode::OK);
        let list_json: Value = resp.json().await.unwrap();
        assert_eq!(list_json["success"], true);
        assert_eq!(list_json["skills"][0]["id"], "demo-skill");

        // POST /api/agent-skills/assign (enable for claude)
        let resp = client
            .post(format!("{base}/api/agent-skills/assign"))
            .json(&json!({"agent": "claude", "id": "demo-skill", "enabled": true}))
            .send()
            .await
            .unwrap();
        assert_eq!(resp.status(), StatusCode::OK);
        assert!(dir.path().join(".claude/skills/demo-skill").symlink_metadata().is_ok());

        // POST /api/agent-skills/assign (disable for claude)
        let resp = client
            .post(format!("{base}/api/agent-skills/assign"))
            .json(&json!({"agent": "claude", "id": "demo-skill", "enabled": false}))
            .send()
            .await
            .unwrap();
        assert_eq!(resp.status(), StatusCode::OK);

        // POST /api/agent-skills/remove (remove from shared)
        let resp = client
            .post(format!("{base}/api/agent-skills/remove"))
            .json(&json!({"agent": "shared", "id": "demo-skill"}))
            .send()
            .await
            .unwrap();
        assert_eq!(resp.status(), StatusCode::OK);
        assert!(!skill_dir.exists());

        server.abort();
    }
}
