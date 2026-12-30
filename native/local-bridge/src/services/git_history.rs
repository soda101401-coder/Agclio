use super::*;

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
        revision = match crate::services::git_workbench::head_or_empty(&q.project).await {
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
    let mut diff = match crate::services::git_workbench::read(&q.project, &args).await {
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
    #[serde(default)]
    pub all: bool,
}

fn default_log_limit() -> usize {
    50
}

pub async fn git_log(Query(q): Query<GitLogQuery>) -> Response {
    let limit = q.limit.clamp(1, 200).to_string();
    let skip = q.skip.to_string();
    let mut args = vec!["log", "--topo-order", "--decorate=full", "-n", &limit, "--skip", &skip];
    if q.all {
        args.push("--all");
    }
    args.push("--format=%H%x1f%h%x1f%P%x1f%D%x1f%an%x1f%aI%x1f%s");
    let out = match run_git(&q.project, &args).await {
        Ok((true, out, _)) => out,
        other => return action_response(other),
    };
    let unpushed = if out.is_empty() {
        String::new()
    } else {
        match run_git(&q.project, &["rev-list", "@{upstream}..HEAD"]).await {
            Ok((true, hashes, _)) => hashes,
            Ok((false, _, error)) if error.contains("no upstream") => {
                let args = ["rev-list", "HEAD", "--not", "--remotes"];
                let result = match super::super::git_runtime::run_bound_object(&q.project,&args).await {
                    Some(result) => Ok(result),
                    None => run_git(&q.project,&args).await,
                };
                match result {
                    Ok((true, hashes, _)) => hashes,
                    other => return action_response(other),
                }
            }
            other => return action_response(other),
        }
    };
    let unpushed: std::collections::HashSet<&str> = unpushed.lines().collect();
    let mut logs = Vec::new();
    for line in out.lines() {
        let parts: Vec<&str> = line.split('\x1f').collect();
        if parts.len() == 7 {
            let parents: Vec<String> = parts[2]
                .split_whitespace()
                .filter(|p| !p.is_empty())
                .map(str::to_owned)
                .collect();
            let refs: Vec<String> = parts[3]
                .split(", ")
                .map(str::trim)
                .filter(|r| !r.is_empty())
                .map(str::to_owned)
                .collect();
            logs.push(GitCommitLog {
                hash: parts[0].to_owned(),
                short_hash: parts[1].to_owned(),
                parents,
                refs,
                author: parts[4].to_owned(),
                date: parts[5].to_owned(),
                message: parts[6].to_owned(),
                is_unpushed: unpushed.contains(parts[0]),
            });
        }
    }
    Json(json!({"success": true, "commits": logs})).into_response()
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
    // HEAD is the only symbolic revision used by the IDE baseline. Never accept
    // arbitrary revision expressions from the file preview request.
    if q.hash != "HEAD" && !valid_commit_hash(&q.hash) { return invalid_commit(); }
    let path = Path::new(&q.path);
    if q.path.is_empty() || q.path.contains('\0') || path.is_absolute()
        || path.components().any(|p| !matches!(p, std::path::Component::Normal(_) | std::path::Component::CurDir)) {
        return (StatusCode::BAD_REQUEST, Json(json!({"success":false,"error":"invalid revision file path"}))).into_response();
    }
    let spec=format!("{}:{}",q.hash,q.path);
    let args = ["show", "--no-ext-diff", "--no-textconv", &spec];
    // A full immutable hash or HEAD in a physical ordinary checkout can use
    // the APK object reader; linked worktrees and non-portable object stores
    // keep their actual guest owner. Only a read may fall back.
    let read = if q.hash == "HEAD" || matches!(q.hash.len(),40|64) {
        match super::super::git_runtime::run_bound_object(&q.project,&["cat-file","blob",&spec]).await {
            Some(result) => Ok(result),
            None => run_git(&q.project,&args).await,
        }
    } else { run_git(&q.project,&args).await };
    match read {
        Ok((true,content,_))=>Json(json!({"success":true,"content":content})).into_response(),
        Ok((false,_,error)) if error.contains("does not exist in") =>
            (StatusCode::NOT_FOUND,Json(json!({"success":false,"error":error}))).into_response(),
        other=>action_response(other),
    }
}
