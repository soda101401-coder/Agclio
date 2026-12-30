use axum::{
    extract::Query,
    body::Body,
    http::{header, HeaderMap, StatusCode},
    response::{IntoResponse, Response},
    Json,
};
use serde::{Deserialize, Serialize};
use serde_json::json;
use std::path::Path;
use tokio::process::Command;

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
pub(super) struct GitFileStatus {
    pub(super) path: String,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub(super) old_path: Option<String>,
    pub(super) status: String,
    staged: bool,
    pub(super) additions: u32,
    pub(super) deletions: u32,
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct GitBranchInfo {
    name: String,
    is_current: bool,
    is_remote: bool,
    head: String,
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct GitCommitLog {
    hash: String,
    short_hash: String,
    parents: Vec<String>,
    refs: Vec<String>,
    author: String,
    date: String,
    message: String,
    is_unpushed: bool,
}

pub(super) fn is_allowed_git_url(raw: &str) -> bool {
    let trimmed = raw.trim();
    if trimmed.is_empty()
        || trimmed.starts_with('-')
        || trimmed.chars().any(char::is_control)
        || trimmed.chars().any(char::is_whitespace)
    {
        return false;
    }
    if trimmed.starts_with("https://")
        || trimmed.starts_with("http://")
        || trimmed.starts_with("ssh://")
    {
        return true;
    }
    // SCP-like SSH syntax: git@host:owner/repo.git
    if let Some(rest) = trimmed.strip_prefix("git@") {
        if let Some((host, path)) = rest.split_once(':') {
            return !host.is_empty()
                && !host.contains('/')
                && !path.is_empty()
                && !path.starts_with('-');
        }
    }
    false
}

pub(super) fn validate_standalone_path(raw: &str, allow_nonexistent_leaf: bool) -> Result<(), String> {
    let Some(root) = super::git_runtime::standalone_root() else {
        return Err("projects root unavailable".to_owned());
    };
    let canon_root = std::fs::canonicalize(&root)
        .map_err(|e| format!("projects root unavailable: {e}"))?;
    let target = Path::new(raw);
    if !target.is_absolute() {
        return Err("project path must be absolute".to_owned());
    }
    let resolved = if target.exists() {
        std::fs::canonicalize(target)
            .map_err(|e| format!("invalid project path: {e}"))?
    } else if allow_nonexistent_leaf {
        let mut ancestor = target.parent();
        let mut suffix = Vec::new();
        if let Some(name) = target.file_name() {
            suffix.push(name.to_os_string());
        }
        let base = loop {
            let Some(cur) = ancestor else {
                return Err("destination parent directory does not exist".to_owned());
            };
            if cur.exists() {
                break std::fs::canonicalize(cur)
                    .map_err(|e| format!("invalid destination parent: {e}"))?;
            }
            if let Some(name) = cur.file_name() {
                suffix.push(name.to_os_string());
            }
            ancestor = cur.parent();
        };
        let mut combined = base;
        for part in suffix.into_iter().rev() {
            if part == ".." || part == "." {
                return Err("destination path cannot contain relative segments".to_owned());
            }
            combined.push(part);
        }
        combined
    } else {
        return Err("project directory not found".to_owned());
    };
    if !resolved.starts_with(&canon_root) {
        return Err("project path must reside inside projects root".to_owned());
    }
    Ok(())
}

pub(super) async fn run_git(dir: &str,args:&[&str])->Result<(bool,String,String),String>{run_git_output(dir,args,false).await}
pub(super) async fn run_git_output(dir: &str, args: &[&str], strict:bool) -> Result<(bool, String, String), String> {
    let mut literal_args = vec!["--no-optional-locks", "--literal-pathspecs"];
    literal_args.extend_from_slice(args);
    let args = literal_args.as_slice();
    if let Some(result) = super::git_runtime::run_bound(dir, args).await {
        return result;
    }
    validate_standalone_path(dir, false)?;
    let mut cmd = Command::new("git");
    for (k, _) in std::env::vars_os() {
        if let Some(key) = k.to_str() {
            let upper = key.to_ascii_uppercase();
            if matches!(
                upper.as_str(),
                "GIT_DIR"
                    | "GIT_WORK_TREE"
                    | "GIT_INDEX_FILE"
                    | "GIT_COMMON_DIR"
                    | "GIT_OBJECT_DIRECTORY"
                    | "GIT_ALTERNATE_OBJECT_DIRECTORIES"
                    | "GIT_SSH_COMMAND"
                    | "GIT_EXEC_PATH"
                    | "GIT_CONFIG"
                    | "GIT_CONFIG_COUNT"
                    | "GIT_CONFIG_PARAMETERS"
                    | "GIT_CONFIG_GLOBAL"
                    | "GIT_CONFIG_SYSTEM"
            ) || upper.contains("TOKEN")
                || upper.contains("SECRET")
                || upper.contains("API_KEY")
                || upper.contains("PASSWORD")
                || upper.contains("CREDENTIAL")
                || upper.contains("PRIVATE_KEY")
            {
                cmd.env_remove(key);
            }
        }
    }
    let output = cmd
        .arg("-C")
        .arg(dir)
        .args(args)
        .env("GIT_TERMINAL_PROMPT", "0")
        .env("GIT_OPTIONAL_LOCKS", "0")
        .env("LC_ALL", "C")
        .env("LANG", "C")
        .kill_on_drop(true)
        .output()
        .await
        .map_err(|e| format!("failed to execute git: {e}"))?;
    if strict && output.stdout.len()+output.stderr.len()>2*1024*1024{return Err("Native Git output exceeds capture limit".into())}
    let stdout = if strict {String::from_utf8(output.stdout).map_err(|_|"Git stdout is not valid UTF-8".to_owned())?}else{String::from_utf8_lossy(&output.stdout).into_owned()};
    let stderr = if strict {String::from_utf8(output.stderr).map_err(|_|"Git stderr is not valid UTF-8".to_owned())?}else{String::from_utf8_lossy(&output.stderr).into_owned()};
    Ok((output.status.success(), stdout, stderr))
}

pub(super) struct WorkbenchStatus {
    pub(super) branch: String,
    pub(super) tracking: String,
    pub(super) ahead: i32,
    pub(super) behind: i32,
    pub(super) staged_files: Vec<GitFileStatus>,
    pub(super) unstaged_files: Vec<GitFileStatus>,
    pub(super) untracked_files: Vec<GitFileStatus>,
}

pub(super) fn decode_status_porcelain(branch_out: &str) -> Result<WorkbenchStatus, String> {
    if !branch_out.starts_with("## ") || !branch_out.ends_with('\0') {
        return Err("Incomplete Git status output".into());
    }
    let mut branch = String::new();
    let mut tracking = String::new();
    let mut ahead = 0i32;
    let mut behind = 0i32;
    let mut staged_files = Vec::new();
    let mut unstaged_files = Vec::new();
    let mut untracked_files = Vec::new();

    let mut records = branch_out.split_terminator('\0');
    while let Some(line) = records.next() {
        if let Some(rest) = line.strip_prefix("## ") {
            let (head_part, bracket) = match rest.split_once(" [") {
                Some((l, r)) => (l, Some(r.trim_end_matches(']'))),
                None => (rest, None),
            };
            if let Some((b, t)) = head_part.split_once("...") {
                branch = b.to_owned();
                tracking = t.to_owned();
            } else {
                branch = head_part
                    .strip_prefix("No commits yet on ")
                    .unwrap_or(head_part)
                    .to_owned();
            }
            if let Some(b) = bracket {
                for part in b.split(", ") {
                    if let Some(n) = part.strip_prefix("ahead ") {
                        ahead = n.parse().unwrap_or(0);
                    } else if let Some(n) = part.strip_prefix("behind ") {
                        behind = n.parse().unwrap_or(0);
                    }
                }
            }
            continue;
        }
        if line.len() < 4 || line.as_bytes()[2] != b' ' || !line.is_char_boundary(3) {
            return Err("Malformed Git status record".into());
        }
        let bytes = line.as_bytes();
        let x = bytes[0] as char;
        let y = bytes[1] as char;
        let path = line[3..].to_owned();
        // porcelain -z emits the new name first, then the old name in a
        // separate record. It does not quote spaces or non-ASCII names.
        let old_path = if matches!(x, 'R' | 'C') || matches!(y, 'R' | 'C') {
            Some(records.next().filter(|path| !path.is_empty()).ok_or("Missing old Git status path")?.to_owned())
        } else { None };

        if x == '?' && y == '?' {
            untracked_files.push(GitFileStatus {
                path,
                old_path: None,
                status: "U".to_owned(),
                staged: false,
                additions: 0,
                deletions: 0,
            });
            continue;
        }
        if x != ' ' && x != '?' {
            staged_files.push(GitFileStatus {
                path: path.clone(),
                old_path: old_path.clone(),
                status: x.to_string(),
                staged: true,
                additions: 0,
                deletions: 0,
            });
        }
        if y != ' ' && y != '?' {
            unstaged_files.push(GitFileStatus {
                path,
                old_path,
                status: y.to_string(),
                staged: false,
                additions: 0,
                deletions: 0,
            });
        }
    }

    Ok(WorkbenchStatus { branch, tracking, ahead, behind, staged_files, unstaged_files, untracked_files })
}

#[derive(Deserialize)]
pub struct ProjectQuery {
    pub project: String,
}

#[derive(Deserialize)]
pub struct GitStatusQuery {
    project: String,
    #[serde(default)]
    stats: bool,
}

#[path = "git_status_v2.rs"]
mod status_v2;

pub async fn git_status(Query(q): Query<GitStatusQuery>) -> Response {
    if !Path::new(&q.project).is_dir() {
        return (
            StatusCode::BAD_REQUEST,
            Json(json!({"success": false, "error": "project directory not found"})),
        ).into_response();
    }
    // v2 has branch/upstream/unborn and stash metadata in the same response.
    // Keep actual guest semantics for worktree filters, while eliminating
    // separate repo-detection and stash subprocesses.
    let raw = match super::git_workbench::read(&q.project, &["status", "--porcelain=v2", "-z", "--branch", "--show-stash"]).await {
        Ok((true, out, _)) => out,
        Ok((false, _, error)) if error.contains("not a git repository") || error.contains("must be run in a work tree") => {
            return Json(json!({
                "isGitRepo": false, "branch": "", "ahead": 0, "behind": 0,
                "unpushedCount": 0, "stagedFiles": [], "unstagedFiles": [], "untrackedFiles": [],
                "hasStash": false,
            })).into_response();
        }
        Ok((false, _, error)) => return (StatusCode::SERVICE_UNAVAILABLE, Json(json!({
            "success": false, "error": if error.is_empty() { "Git status failed".to_owned() } else { error }
        }))).into_response(),
        Err(error) => return (StatusCode::SERVICE_UNAVAILABLE, Json(json!({"success":false,"error":error}))).into_response(),
    };
    let status_v2::StatusSnapshot { status: WorkbenchStatus { branch, tracking, ahead, behind,
        mut staged_files, mut unstaged_files, untracked_files }, has_commits, has_stash } =
        match status_v2::decode(&raw) { Ok(status) => status, Err(error) => return action_response(Err(error)) };

    if q.stats {
        for (files, staged) in [(&mut staged_files, true), (&mut unstaged_files, false)] {
            if files.is_empty() { continue; }
            let stats = match super::git_workbench::numstat(&q.project, staged).await {
                Ok(stats) => stats,
                Err(error) => return action_response(Err(error)),
            };
            for file in files {
                (file.additions, file.deletions) = stats.get(&file.path).copied().unwrap_or_default();
            }
        }
    }
    let unpushed_count = if tracking.is_empty() && has_commits {
        let args = ["rev-list", "--count", "HEAD", "--not", "--remotes"];
        // This is raw reachability of the same physical object graph, not
        // an upstream/config-dependent worktree operation.
        let result = match super::git_runtime::run_bound_object(&q.project, &args).await {
            Some(result) => Ok(result),
            None => run_git(&q.project, &args).await,
        };
        match result {
            Ok((true, out, _)) => out.trim().parse::<i64>().unwrap_or(0),
            other => return action_response(other),
        }
    } else { i64::from(ahead) };
    Json(json!({
        "isGitRepo": true,
        "branch": branch,
        "tracking": tracking,
        "ahead": ahead,
        "behind": behind,
        "unpushedCount": unpushed_count,
        "stagedFiles": staged_files,
        "unstagedFiles": unstaged_files,
        "untrackedFiles": untracked_files,
        "hasStash": has_stash,
        "hasCommits": has_commits,
    }))
    .into_response()
}

#[derive(Deserialize)]
pub struct GitActionReq {
    pub project: String,
    #[serde(default)]
    pub paths: Vec<String>,
    #[serde(default)]
    pub branch: String,
    #[serde(default)]
    pub message: String,
    #[serde(default)]
    pub create: bool,
    #[serde(default)]
    pub reset_index: bool,
    #[serde(default)]
    pub expected_untracked: Option<bool>,
    #[serde(default)]
    pub expected_status: Option<String>,
    #[serde(default)]
    pub expected_head: Option<String>,
    #[serde(default, rename = "startPoint")]
    pub start_point: String,
    #[serde(default, rename = "stashRef")]
    pub stash_ref: String,
}

pub(super) fn action_response(res: Result<(bool, String, String), String>) -> Response {
    match res {
        Ok((true, stdout, stderr)) => Json(json!({
            "success": true,
            "output": if stdout.is_empty() { stderr } else { stdout },
        }))
        .into_response(),
        Ok((false, stdout, stderr)) => (StatusCode::UNPROCESSABLE_ENTITY, Json(json!({
            "success": false,
            "output": stdout,
            "error": if stderr.is_empty() { "git command failed".to_owned() } else { stderr },
        }))).into_response(),
        Err(e) => (
            StatusCode::SERVICE_UNAVAILABLE,
            Json(json!({"success": false, "error": e})),
        ).into_response(),
    }
}

pub async fn git_init(Json(req): Json<GitActionReq>) -> Response {
    action_response(run_git(&req.project, &["init"]).await)
}

pub async fn git_config_get(Query(q): Query<ProjectQuery>) -> Response {
    async fn value(project: String, key: &'static str) -> Result<String,String> {
        match run_git(&project,&["config","--get",key]).await {
            Ok((true,out,_))=>Ok(out.trim().to_owned()),
            Ok((false,out,err)) if out.is_empty() && err.is_empty()=>Ok(String::new()),
            Ok((false,_,err))=>Err(if err.is_empty(){format!("git config --get {key} failed")}else{err}),
            Err(error)=>Err(error),
        }
    }
    let (name,email,rebase,remote)=tokio::join!(
        value(q.project.clone(),"user.name"),
        value(q.project.clone(),"user.email"),
        value(q.project.clone(),"pull.rebase"),
        value(q.project.clone(),"remote.origin.url")
    );
    let (user_name,user_email,pull_rebase,remote_url)=match (name,email,rebase,remote) {
        (Ok(a),Ok(b),Ok(c),Ok(d))=>(a,b,c,d),
        (Err(e),_,_,_)|(_,Err(e),_,_)|(_,_,Err(e),_)|(_,_,_,Err(e))=>return action_response(Err(e)),
    };
    Json(json!({"userName":user_name,"userEmail":user_email,"pullRebase":pull_rebase,"remoteUrl":remote_url})).into_response()
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct GitSetConfigReq {
    pub project: String,
    #[serde(default)]
    pub user_name: Option<String>,
    #[serde(default)]
    pub user_email: Option<String>,
    #[serde(default)]
    pub pull_rebase: Option<String>,
    #[serde(default)]
    pub remote_url: Option<String>,
    #[serde(default)]
    pub is_global: bool,
}

pub async fn git_config_set(Json(req): Json<GitSetConfigReq>) -> Response {
    if req.is_global {
        return (
            StatusCode::FORBIDDEN,
            Json(json!({"success": false, "error": "Modifying global git config is not allowed"})),
        )
            .into_response();
    }
    let scope = "--local";
    let pairs = [
        ("user.name", req.user_name),
        ("user.email", req.user_email),
        ("pull.rebase", req.pull_rebase),
    ];
    for (k, v) in pairs {
        if let Some(val) = v {
            let res = run_git(&req.project, &["config", scope, "--", k, &val]).await;
            match res {
                Ok((true, _, _)) => {},
                other => return action_response(other),
            }
        }
    }
    if let Some(url) = req.remote_url.filter(|url| !url.trim().is_empty()) {
        if !is_allowed_git_url(&url) {
            return (
                StatusCode::BAD_REQUEST,
                Json(json!({"success": false, "error": "invalid remote URL"})),
            )
                .into_response();
        }
        let remotes = match run_git(&req.project, &["remote"]).await {
            Ok((true, out, _)) => out,
            other => return action_response(other),
        };
        let operation = if remotes.lines().any(|name| name == "origin") { "set-url" } else { "add" };
        match run_git(&req.project, &["remote", operation, "origin", &url]).await {
            Ok((true, _, _)) => {},
            other => return action_response(other),
        }
    }
    Json(json!({"success": true})).into_response()
}

pub async fn git_branches(Query(q): Query<ProjectQuery>) -> Response {
    let out = match run_git(&q.project, &["branch", "-a", "--format=%(HEAD)%x1f%(refname:short)%x1f%(refname)%x1f%(objectname:short)"]).await {
        Ok((true, out, _)) => out,
        other => return action_response(other),
    };
    let mut branches = Vec::new();
    for line in out.lines() {
        let mut parts = line.splitn(4, '\x1f');
        let head = parts.next().unwrap_or("");
        let name = parts.next().unwrap_or("");
        let full = parts.next().unwrap_or("");
        let oid = parts.next().unwrap_or("");
        if name.is_empty() || name.ends_with("/HEAD") { continue; }
        branches.push(GitBranchInfo {
            name: name.to_owned(),
            is_current: head == "*",
            is_remote: full.starts_with("refs/remotes/"),
            head: oid.to_owned(),
        });
    }
    Json(json!({"success": true, "branches": branches})).into_response()
}

pub async fn git_checkout(Json(req): Json<GitActionReq>) -> Response {
    if req.branch.trim().is_empty() || req.branch.starts_with('-') {
        return (
            StatusCode::BAD_REQUEST,
            Json(json!({"success": false, "error": "missing branch"})),
        )
            .into_response();
    }
    let start_point = req.start_point.trim();
    if !start_point.is_empty() && !refs::valid_git_ref_name(start_point) {
        return (StatusCode::BAD_REQUEST, Json(json!({"success": false, "error": "invalid start point"}))).into_response();
    }
    let res = if req.create {
        if start_point.is_empty() {
            run_git(&req.project, &["checkout", "-b", &req.branch]).await
        } else {
            run_git(&req.project, &["checkout", "-b", &req.branch, start_point]).await
        }
    } else {
        run_git(&req.project, &["checkout", &req.branch]).await
    };
    action_response(res)
}

pub async fn git_stage(Json(req): Json<GitActionReq>) -> Response {
    if req.paths.is_empty() {
        return action_response(run_git(&req.project, &["add", "-A"]).await);
    }
    let mut args = vec!["add", "--"];
    for p in &req.paths {
        args.push(p.as_str());
    }
    action_response(run_git(&req.project, &args).await)
}

pub async fn git_unstage(Json(req): Json<GitActionReq>) -> Response {
    let mut paths: Vec<&str> = req.paths.iter().map(String::as_str).collect();
    if paths.is_empty() { paths.push("."); }
    let mut args = vec!["restore", "--staged", "--"];
    args.extend(paths.iter().copied());
    let result = run_git(&req.project, &args).await;
    if matches!(&result, Ok((true, _, _))) { return action_response(result); }
    match run_git(&req.project, &["rev-parse", "--verify", "HEAD"]).await {
        Ok((false, _, _)) => {
            let mut args = vec!["rm", "--cached", "-r", "--ignore-unmatch", "--"];
            args.extend(paths);
            action_response(run_git(&req.project, &args).await)
        }
        _ => action_response(result),
    }
}

pub async fn git_discard(Json(req): Json<GitActionReq>) -> Response {
    if req.paths.is_empty() {
        return action_response(run_git(&req.project, &["restore", "--worktree", "--", "."]).await);
    }
    // Reject directory traversals and pathspec magic. The UI passes exact
    // repository-relative paths from porcelain status.
    for path in &req.paths {
        if path.is_empty() || Path::new(path).is_absolute() ||
            Path::new(path).components().any(|c| !matches!(c, std::path::Component::Normal(_))) {
            return (StatusCode::BAD_REQUEST, Json(json!({"success":false,"error":"invalid discard path"}))).into_response();
        }
    }
    let head = match run_git(&req.project, &["rev-parse", "--verify", "--quiet", "HEAD"]).await {
        Ok((true, out, _)) => Some(out.trim().to_owned()),
        Ok((false, out, err)) if out.is_empty() && err.is_empty() => None,
        other => return action_response(other),
    };
    let conflict = |message: &str| (StatusCode::CONFLICT, Json(json!({"success":false,"error":message}))).into_response();
    if req.expected_head.as_ref().is_some_and(|expected|
        head.as_deref() != Some(expected.as_str()) && !(head.is_none() && !expected.is_empty() && expected.bytes().all(|b| b == b'0')))
    {
        return conflict("Git HEAD changed; refresh before discarding");
    }
    for path in &req.paths {
        // Revalidate selected categories in the native repo; an untracked row
        // may now refer to a newly staged file or a staged deletion's replacement.
        let status = match run_git(&req.project, &["status", "--porcelain=v1", "-z", "-b", "--", path]).await {
            Ok((true, out, _)) => match decode_status_porcelain(&out) {
                Ok(status) => status,
                Err(error) => return action_response(Err(error)),
            },
            other => return action_response(other),
        };
        let staged = status.staged_files.iter().any(|file| file.path == *path);
        let unstaged = status.unstaged_files.iter().any(|file| file.path == *path);
        let untracked = status.untracked_files.iter().any(|file| file.path == *path);
        // Same status precedence as the confirmed Workbench row. A staged
        // deletion that became a staged modification is not the same edit.
        let actual_status = if untracked && !staged && !unstaged { "?" } else {
            ["U", "A", "D", "R", "C", "T"].into_iter().find(|code|
                status.staged_files.iter().chain(&status.unstaged_files)
                    .any(|file| file.path == *path && file.status == *code)).unwrap_or("M")
        };
        if req.expected_status.as_deref().is_some_and(|selected| selected != actual_status) {
            return conflict("Selected file status changed; refresh before discarding");
        }
        if req.expected_untracked.is_some_and(|selected|
            selected != untracked || req.reset_index != staged || !(staged || unstaged || untracked))
        {
            return conflict("File changes changed; refresh before discarding");
        }
        let tracked = match run_git(&req.project, &["ls-files", "-z", "--", path]).await {
            Ok((true, out, _)) => !out.is_empty(),
            other => return action_response(other),
        };
        let head_tracked = match head.as_deref() {
            Some(base) if !tracked => match run_git(&req.project, &["ls-tree", "-z", base, "--", path]).await {
                Ok((true, out, _)) => !out.is_empty(),
                other => return action_response(other),
            },
            _ => false,
        };
        let result = if tracked {
            if req.reset_index {
                let Some(base) = head.as_deref() else { return conflict("Git HEAD unavailable; cannot restore staged changes"); };
                run_git(&req.project, &["restore", &format!("--source={base}"), "--staged", "--worktree", "--", path]).await
            } else {
                run_git(&req.project, &["restore", "--worktree", "--", path]).await
            }
        } else if head_tracked {
            // A staged deletion is tracked in HEAD even though absent from the
            // index. Never clean a replacement, even if ignored by Git status.
            let replacement = match run_git(&req.project, &["ls-files", "--others", "-z", "--", path]).await {
                Ok((true, out, _)) => !out.is_empty(),
                other => return action_response(other),
            };
            if replacement || !req.reset_index || !staged {
                return conflict("Staged deletion or replacement at this path; refresh before discarding. New content was preserved.");
            }
            let base = head.as_deref().expect("head_tracked requires HEAD");
            let restored = run_git(&req.project, &["restore", &format!("--source={base}"), "--staged", "--", path]).await;
            if !matches!(&restored, Ok((true, _, _))) { return action_response(restored); }
            // No --force: if a file appears after the earlier read, checkout-index
            // refuses to overwrite it. Report the collision rather than claiming success.
            run_git(&req.project, &["checkout-index", "--", path]).await
        } else {
            if !untracked {
                return conflict("No matching untracked file to remove; refresh before discarding");
            }
            run_git(&req.project, &["clean", "-f", "-d", "--", path]).await
        };
        if !matches!(&result, Ok((true, _, _))) { return action_response(result); }
    }
    Json(json!({"success": true})).into_response()
}

pub async fn git_commit(Json(req): Json<GitActionReq>) -> Response {
    if req.message.trim().is_empty() {
        return (
            StatusCode::BAD_REQUEST,
            Json(json!({"success": false, "error": "commit message required"})),
        )
            .into_response();
    }
    action_response(run_git(&req.project, &["commit", "-m", &req.message]).await)
}

pub async fn git_push(headers: HeaderMap, Json(req): Json<GitActionReq>) -> Response {
    // Do not overwrite explicit user settings or persist application defaults.
    let setting = run_git(&req.project, &["config", "--get", "push.autoSetupRemote"]).await;
    let args: &[&str] = match setting {
        Ok((true, _, _)) => &["push"],
        Ok((false, out, err)) if out.is_empty() && err.is_empty() => &["-c", "push.autoSetupRemote=true", "push"],
        other => return action_response(other),
    };
    remote_action(headers, req.project, args).await
}

pub async fn git_pull(headers: HeaderMap, Json(req): Json<GitActionReq>) -> Response {
    remote_action(headers, req.project, &["pull"]).await
}

async fn remote_action(headers: HeaderMap, project: String, args: &[&str]) -> Response {
    let streaming = headers.get(header::ACCEPT).and_then(|v| v.to_str().ok()) == Some("application/x-ndjson");
    if !streaming { return action_response(run_git(&project, args).await); }
    // Capture before spawning: the request-local generation cannot be
    // inherited by the async worker or replaced by a later environment switch.
    let Some(binding) = super::git_runtime::captured() else {
        return (StatusCode::NOT_IMPLEMENTED, Json(json!({"success":false,"error":"Git live runtime binding unavailable"}))).into_response();
    };
    let mut argv = vec!["--literal-pathspecs".to_owned()];
    argv.extend(args.iter().map(|arg| (*arg).to_owned()));
    argv.push("--progress".to_owned());
    let (tx, rx) = tokio::sync::mpsc::channel::<Vec<u8>>(32);
    tokio::spawn(async move {
        let args: Vec<&str> = argv.iter().map(String::as_str).collect();
        let result = match super::git_runtime::run_owned_live(binding, &project, &args, Some(&tx)).await {
            Ok((true, stdout, stderr)) => json!({"success":true,"output":if stdout.is_empty(){stderr}else{stdout}}),
            Ok((false, stdout, stderr)) => json!({"success":false,"output":stdout,"error":if stderr.is_empty(){"Git command failed".to_owned()}else{stderr}}),
            Err(error) => json!({"success":false,"error":error.to_string()}),
        };
        let _ = tx.send(super::fs_actions::event_line(json!({"type":"result","result":result}))).await;
    });
    let stream = futures_util::stream::unfold(rx, |mut rx| async {
        rx.recv().await.map(|line| (Ok::<_, std::io::Error>(line), rx))
    });
    Response::builder().header(header::CONTENT_TYPE, "application/x-ndjson")
        .header(header::CACHE_CONTROL, "no-store").body(Body::from_stream(stream))
        .unwrap_or_else(|_| StatusCode::INTERNAL_SERVER_ERROR.into_response())
}

pub async fn git_stash(Json(req): Json<GitActionReq>) -> Response {
    if req.message.trim().is_empty() {
        action_response(run_git(&req.project, &["stash", "push"]).await)
    } else {
        action_response(run_git(&req.project, &["stash", "push", "-m", &req.message]).await)
    }
}

pub async fn git_stash_pop(Json(req): Json<GitActionReq>) -> Response {
    let stash_ref = req.stash_ref.trim();
    if stash_ref.is_empty() {
        return action_response(run_git(&req.project, &["stash", "pop"]).await);
    }
    if !refs::valid_stash_ref(stash_ref) {
        return (StatusCode::BAD_REQUEST, Json(json!({"success": false, "error": "invalid stash reference"}))).into_response();
    }
    action_response(run_git(&req.project, &["stash", "pop", stash_ref]).await)
}

#[path = "git_history.rs"]
mod history;
pub use history::{GitCommitQuery, GitDiffQuery, GitLogQuery, git_commit_content, git_commit_details, git_commit_diff, git_diff, git_log};

#[path = "git_refs.rs"]
mod refs;
pub use refs::{
    git_branch_delete, git_branch_merge, git_branch_rename, git_stash_apply, git_stash_drop,
    git_stashes, git_tag_create, git_tag_delete, git_tags,
};

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn allows_only_safe_git_url_schemes() {
        assert!(is_allowed_git_url("https://github.com/org/repo.git"));
        assert!(is_allowed_git_url("ssh://git@github.com/org/repo.git"));
        assert!(is_allowed_git_url("git@github.com:org/repo.git"));
        assert!(!is_allowed_git_url("file:///etc/passwd"));
        assert!(!is_allowed_git_url("ext::sh -c id"));
        assert!(!is_allowed_git_url("--upload-pack=evil"));
    }
}
