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
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct GitCommitLog {
    hash: String,
    short_hash: String,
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

pub async fn git_status(Query(q): Query<GitStatusQuery>) -> Response {
    if !Path::new(&q.project).is_dir() {
        return (
            StatusCode::BAD_REQUEST,
            Json(json!({"success": false, "error": "project directory not found"})),
        )
            .into_response();
    }
    let (ok, out, error) = match super::git_workbench::read(&q.project, &["rev-parse", "--is-inside-work-tree"]).await {
        Ok(result) => result,
        Err(error) => return (StatusCode::SERVICE_UNAVAILABLE, Json(json!({"success": false, "error": error}))).into_response(),
    };
    if !ok && !error.contains("not a git repository") {
        return (StatusCode::SERVICE_UNAVAILABLE, Json(json!({
            "success": false, "error": if error.is_empty() { "Git execution failed".to_owned() } else { error }
        }))).into_response();
    }
    if !ok || out.trim() != "true" {
        return Json(json!({
            "isGitRepo": false,
            "branch": "",
            "ahead": 0,
            "behind": 0,
            "unpushedCount": 0,
            "stagedFiles": [],
            "unstagedFiles": [],
            "untrackedFiles": [],
            "hasStash": false,
        }))
        .into_response();
    }

    let branch_out = match super::git_workbench::read(&q.project, &["status", "--porcelain=v1", "-z", "-b"]).await {
        Ok((true, out, _)) => out,
        other => return action_response(other),
    };

    let WorkbenchStatus { branch, tracking, ahead, behind, mut staged_files, mut unstaged_files, untracked_files } =
        match decode_status_porcelain(&branch_out) {
            Ok(status) => status,
            Err(error) => return action_response(Err(error)),
        };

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
    let unpushed_count = if tracking.is_empty() && !branch_out.starts_with("## No commits yet on ") {
        match run_git(&q.project, &["rev-list", "--count", "HEAD", "--not", "--remotes"]).await {
            Ok((true, out, _)) => out.trim().parse::<i64>().unwrap_or(0),
            other => return action_response(other),
        }
    } else { i64::from(ahead) };
    let stash_out = match run_git(&q.project, &["stash", "list"]).await {
        Ok((true, out, _)) => out,
        other => return action_response(other),
    };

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
        "hasStash": !stash_out.trim().is_empty(),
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
    let out=match run_git(&q.project,&["branch","-a","--format=%(HEAD)|%(refname:short)|%(refname)"]).await {
        Ok((true,out,_))=>out,
        other=>return action_response(other),
    };
    let mut branches=Vec::new();
    for line in out.lines(){
        let mut parts=line.splitn(3,'|');
        let head=parts.next().unwrap_or("");
        let name=parts.next().unwrap_or("");
        let full=parts.next().unwrap_or("");
        if name.is_empty()||name.ends_with("/HEAD"){continue}
        branches.push(GitBranchInfo{name:name.to_owned(),is_current:head=="*",is_remote:full.starts_with("refs/remotes/")});
    }
    Json(json!({"success":true,"branches":branches})).into_response()
}

pub async fn git_checkout(Json(req): Json<GitActionReq>) -> Response {
    if req.branch.trim().is_empty() || req.branch.starts_with('-') {
        return (
            StatusCode::BAD_REQUEST,
            Json(json!({"success": false, "error": "missing branch"})),
        )
            .into_response();
    }
    let res = if req.create {
        run_git(&req.project, &["checkout", "-b", &req.branch]).await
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
    for path in &req.paths {
        let tracked = match run_git(&req.project, &["ls-files", "-z", "--", path]).await {
            Ok((true, out, _)) => !out.is_empty(),
            other => return action_response(other),
        };
        let result = if tracked {
            if req.reset_index {
                // Workbench asks to discard the staged edit too. Do not
                // silently use the current (staged) content as source.
                run_git(&req.project, &["restore", "--source=HEAD", "--staged", "--worktree", "--", path]).await
            } else {
                run_git(&req.project, &["restore", "--worktree", "--", path]).await
            }
        } else {
            // -f (not -ff) respects nested repositories; ignored files are
            // excluded by default. Never run a repository-wide clean.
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
    action_response(run_git(&req.project, &["stash", "pop"]).await)
}

#[derive(Deserialize)]
pub struct GitDiffQuery {
    pub project: String,
    #[serde(default, alias = "file")]
    pub path: String,
    #[serde(default)]
    pub staged: bool,
    #[serde(default)]
    pub head: bool,
}

pub async fn git_diff(Query(q): Query<GitDiffQuery>) -> Response {
    let mut args = vec!["diff", "--no-ext-diff", "--no-textconv"];
    let revision;
    if q.head {
        revision = match super::git_workbench::head_or_empty(&q.project).await {
            Ok(revision) => revision,
            Err(error) => return action_response(Err(error)),
        };
        args.push(&revision);
    } else if q.staged {
        args.push("--cached");
    }
    if !q.path.is_empty() {
        args.push("--");
        args.push(&q.path);
    }
    let mut diff = match super::git_workbench::read(&q.project, &args).await {
        Ok((true, diff, _)) => diff,
        other => return action_response(other),
    };
    if diff.is_empty() && !q.staged && !q.path.is_empty() {
        let path = Path::new(&q.path);
        let safe = !path.is_absolute() && path.components().all(|c| matches!(c, std::path::Component::Normal(_) | std::path::Component::CurDir));
        if safe {
            let untracked = match run_git(&q.project, &["ls-files", "--others", "--exclude-standard", "--", &q.path]).await {
                Ok((true, out, _)) => !out.is_empty(),
                other => return action_response(other),
            };
            let root = Path::new(&q.project).canonicalize().ok();
            let file = Path::new(&q.project).join(path);
            let valid = root.as_ref().is_some_and(|root| {
                file.canonicalize().ok().as_ref() == Some(&root.join(path)) &&
                    std::fs::symlink_metadata(&file).is_ok_and(|m| m.is_file())
            });
            if untracked && valid {
                match run_git(&q.project, &["diff", "--no-index", "--no-ext-diff", "--no-textconv", "--", "/dev/null", &q.path]).await {
                    Ok((true, out, _)) => diff = out,
                    Ok((false, out, err)) if !out.is_empty() && err.is_empty() => diff = out,
                    other => return action_response(other),
                }
            }
        }
    }
    let additions = diff
        .lines()
        .filter(|l| l.starts_with('+') && !l.starts_with("+++"))
        .count();
    let deletions = diff
        .lines()
        .filter(|l| l.starts_with('-') && !l.starts_with("---"))
        .count();
    Json(json!({
        "path": q.path,
        "staged": q.staged,
        "diff": diff,
        "additions": additions,
        "deletions": deletions,
    }))
    .into_response()
}

#[derive(Deserialize)]
pub struct GitLogQuery {
    pub project: String,
    #[serde(default = "default_log_limit")]
    pub limit: usize,
    #[serde(default)]
    pub skip: usize,
}

fn default_log_limit() -> usize {
    50
}

pub async fn git_log(Query(q): Query<GitLogQuery>) -> Response {
    let limit=q.limit.clamp(1,200).to_string();
    let skip=q.skip.to_string();
    let out=match run_git(&q.project,&["log","-n",&limit,"--skip",&skip,"--format=%H%x1f%h%x1f%an%x1f%aI%x1f%s"]).await {
        Ok((true,out,_))=>out,
        other=>return action_response(other),
    };
    let unpushed=if out.is_empty(){String::new()}else{
        match run_git(&q.project,&["rev-list","@{upstream}..HEAD"]).await{
            Ok((true,hashes,_))=>hashes,
            Ok((false,_,error)) if error.contains("no upstream") => match run_git(&q.project,&["rev-list","HEAD","--not","--remotes"]).await{
                Ok((true,hashes,_))=>hashes,
                other=>return action_response(other),
            },
            other=>return action_response(other),
        }
    };
    let unpushed:std::collections::HashSet<&str>=unpushed.lines().collect();
    let mut logs=Vec::new();
    for line in out.lines(){
        let parts:Vec<&str>=line.split('\x1f').collect();
        if parts.len()==5{
            logs.push(GitCommitLog{hash:parts[0].to_owned(),short_hash:parts[1].to_owned(),author:parts[2].to_owned(),
                date:parts[3].to_owned(),message:parts[4].to_owned(),is_unpushed:unpushed.contains(parts[0])});
        }
    }
    Json(json!({"success":true,"commits":logs})).into_response()
}

#[derive(Deserialize)]
pub struct GitCommitQuery {
    pub project: String,
    pub hash: String,
    #[serde(default, alias = "file")]
    pub path: String,
}

fn valid_commit_hash(hash: &str) -> bool {
    (4..=64).contains(&hash.len()) && hash.bytes().all(|b| b.is_ascii_hexdigit())
}
fn invalid_commit() -> Response {
    (StatusCode::BAD_REQUEST, Json(json!({"success": false, "error": "invalid commit hash"}))).into_response()
}

pub async fn git_commit_details(Query(q): Query<GitCommitQuery>) -> Response {
    if !valid_commit_hash(&q.hash) { return invalid_commit(); }
    let meta = match run_git(
        &q.project,
        &["show", "-s", "--format=%H%x1f%h%x1f%an%x1f%aI%x1f%s%x1f%b", &q.hash],
    ).await {
        Ok((true, meta, _)) => meta,
        Ok((false, _, error)) if error.contains("bad object") || error.contains("unknown revision") =>
            return (StatusCode::NOT_FOUND,Json(json!({"success":false,"error":"commit not found"}))).into_response(),
        other => return action_response(other),
    };
    let parts: Vec<&str> = meta.splitn(6, '\x1f').collect();
    if parts.len() < 5 {
        return (
            StatusCode::NOT_FOUND,
            Json(json!({"success": false, "error": "commit not found"})),
        )
            .into_response();
    }
    let files_out = match run_git(
        &q.project,
        &["diff-tree", "--no-commit-id", "--name-status", "--root", "-r", "-z", "-M", &q.hash],
    ).await {
        Ok((true, out, _)) => out,
        other => return action_response(other),
    };
    let mut changed_files = Vec::new();
    let mut fields = files_out.split_terminator('\0');
    while let Some(status) = fields.next() {
        let Some(code) = status.chars().next() else { break; };
        let Some(path) = fields.next() else { break; };
        if matches!(code, 'R' | 'C') {
            let Some(new_path) = fields.next() else { break; };
            changed_files.push(json!({"path": new_path, "oldPath": path, "status": code.to_string()}));
        } else {
            changed_files.push(json!({"path": path, "status": code.to_string()}));
        }
    }
    Json(json!({
        "hash": parts[0],
        "shortHash": parts[1],
        "author": parts[2],
        "date": parts[3],
        "subject": parts[4],
        "body": parts.get(5).copied().unwrap_or("").trim(),
        "changedFiles": changed_files,
    }))
    .into_response()
}

pub async fn git_commit_diff(Query(q): Query<GitCommitQuery>) -> Response {
    if !valid_commit_hash(&q.hash) { return invalid_commit(); }
    let mut args = vec!["show", "--format=", "--no-ext-diff", "--no-textconv", &q.hash];
    if !q.path.is_empty() {
        args.push("--");
        args.push(&q.path);
    }
    match run_git(&q.project, &args).await {
        Ok((true, diff, _)) => Json(json!({"success": true, "diff": diff})).into_response(),
        other => action_response(other),
    }
}

pub async fn git_commit_content(Query(q): Query<GitCommitQuery>) -> Response {
    if !valid_commit_hash(&q.hash){return invalid_commit();}
    let spec=format!("{}:{}",q.hash,q.path);
    match run_git(&q.project,&["show",&spec]).await{
        Ok((true,content,_))=>Json(json!({"success":true,"content":content})).into_response(),
        Ok((false,_,error)) if error.contains("does not exist in") =>
            (StatusCode::NOT_FOUND,Json(json!({"success":false,"error":error}))).into_response(),
        other=>action_response(other),
    }
}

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
