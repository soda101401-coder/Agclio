use super::*;

#[derive(Serialize, Debug, Clone, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct GitTagInfo {
    pub name: String,
    pub short_hash: String,
    pub message: String,
    pub date: String,
}

#[derive(Serialize, Debug, Clone, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct GitStashInfo {
    pub stash_ref: String,
    pub branch: String,
    pub message: String,
    pub date: String,
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct GitBranchDeleteReq {
    pub project: String,
    pub branch: String,
    #[serde(default)]
    pub force: bool,
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct GitBranchRenameReq {
    pub project: String,
    pub old_name: String,
    pub new_name: String,
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct GitBranchMergeReq {
    pub project: String,
    pub branch: String,
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct GitTagCreateReq {
    pub project: String,
    pub name: String,
    #[serde(default)]
    pub target: String,
    #[serde(default)]
    pub message: String,
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct GitTagDeleteReq {
    pub project: String,
    pub name: String,
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct GitStashRefReq {
    pub project: String,
    #[serde(default)]
    pub stash_ref: String,
}

pub(super) fn valid_git_ref_name(raw: &str) -> bool {
    let s = raw.trim();
    if s.is_empty()
        || s.starts_with('-')
        || s.starts_with('/')
        || s.ends_with('/')
        || s.ends_with('.')
        || s.ends_with(".lock")
        || s.contains("..")
        || s.contains("@{")
        || s.contains("//")
        || s == "@"
    {
        return false;
    }
    !s.chars().any(|c| {
        c.is_control()
            || c.is_whitespace()
            || matches!(c, '~' | '^' | ':' | '?' | '*' | '[' | '\\')
    })
}

pub(super) fn valid_stash_ref(raw: &str) -> bool {
    let s = raw.trim();
    let Some(inner) = s.strip_prefix("stash@{").and_then(|v| v.strip_suffix('}')) else {
        return false;
    };
    !inner.is_empty() && inner.bytes().all(|b| b.is_ascii_digit())
}

fn bad_request(error: &str) -> Response {
    (
        StatusCode::BAD_REQUEST,
        Json(json!({"success": false, "error": error})),
    )
        .into_response()
}

pub(super) fn parse_tags_output(out: &str) -> Vec<GitTagInfo> {
    let mut tags = Vec::new();
    for line in out.lines() {
        let parts: Vec<&str> = line.splitn(4, '\x1f').collect();
        if parts.len() >= 2 && !parts[0].trim().is_empty() {
            tags.push(GitTagInfo {
                name: parts[0].trim().to_owned(),
                short_hash: parts[1].trim().to_owned(),
                message: parts.get(2).copied().unwrap_or("").trim().to_owned(),
                date: parts.get(3).copied().unwrap_or("").trim().to_owned(),
            });
        }
    }
    tags
}

pub(super) fn parse_stashes_output(out: &str) -> Vec<GitStashInfo> {
    let mut stashes = Vec::new();
    for line in out.lines() {
        let parts: Vec<&str> = line.splitn(3, '\x1f').collect();
        if parts.len() >= 2 && !parts[0].trim().is_empty() {
            let raw_subject = parts[1].trim();
            let (branch, message) = parse_stash_subject(raw_subject);
            stashes.push(GitStashInfo {
                stash_ref: parts[0].trim().to_owned(),
                branch,
                message,
                date: parts.get(2).copied().unwrap_or("").trim().to_owned(),
            });
        }
    }
    stashes
}

fn parse_stash_subject(subject: &str) -> (String, String) {
    if let Some(rest) = subject
        .strip_prefix("WIP on ")
        .or_else(|| subject.strip_prefix("On "))
    {
        if let Some((branch, msg)) = rest.split_once(':') {
            return (branch.trim().to_owned(), msg.trim().to_owned());
        }
    }
    (String::new(), subject.to_owned())
}

pub async fn git_branch_delete(Json(req): Json<GitBranchDeleteReq>) -> Response {
    let branch = req.branch.trim();
    if !valid_git_ref_name(branch) {
        return bad_request("invalid branch name");
    }
    let flag = if req.force { "-D" } else { "-d" };
    action_response(run_git(&req.project, &["branch", flag, "--", branch]).await)
}

pub async fn git_branch_rename(Json(req): Json<GitBranchRenameReq>) -> Response {
    let old_name = req.old_name.trim();
    let new_name = req.new_name.trim();
    if !valid_git_ref_name(old_name) || !valid_git_ref_name(new_name) {
        return bad_request("invalid branch name");
    }
    action_response(run_git(&req.project, &["branch", "-m", "--", old_name, new_name]).await)
}

pub async fn git_branch_merge(Json(req): Json<GitBranchMergeReq>) -> Response {
    let branch = req.branch.trim();
    if !valid_git_ref_name(branch) {
        return bad_request("invalid branch name");
    }
    action_response(run_git(&req.project, &["merge", "--", branch]).await)
}

pub async fn git_tags(Query(q): Query<ProjectQuery>) -> Response {
    let out = match run_git(
        &q.project,
        &[
            "tag",
            "-l",
            "--sort=-creatordate",
            "--format=%(refname:short)%x1f%(objectname:short)%x1f%(subject)%x1f%(creatordate:iso-strict)",
        ],
    )
    .await
    {
        Ok((true, out, _)) => out,
        other => return action_response(other),
    };
    let tags = parse_tags_output(&out);
    Json(json!({"success": true, "tags": tags})).into_response()
}

pub async fn git_tag_create(Json(req): Json<GitTagCreateReq>) -> Response {
    let name = req.name.trim();
    if !valid_git_ref_name(name) {
        return bad_request("invalid tag name");
    }
    let target = req.target.trim();
    if !target.is_empty() && !valid_git_ref_name(target) {
        return bad_request("invalid tag target");
    }
    let msg = req.message.trim();
    let mut args: Vec<&str> = vec!["tag"];
    if !msg.is_empty() {
        args.push("-a");
        args.push(name);
        args.push("-m");
        args.push(msg);
    } else {
        args.push("--");
        args.push(name);
    }
    if !target.is_empty() {
        args.push(target);
    }
    action_response(run_git(&req.project, &args).await)
}

pub async fn git_tag_delete(Json(req): Json<GitTagDeleteReq>) -> Response {
    let name = req.name.trim();
    if !valid_git_ref_name(name) {
        return bad_request("invalid tag name");
    }
    action_response(run_git(&req.project, &["tag", "-d", "--", name]).await)
}

pub async fn git_stashes(Query(q): Query<ProjectQuery>) -> Response {
    let out = match run_git(&q.project, &["stash", "list", "--format=%gd%x1f%gs%x1f%aI"]).await {
        Ok((true, out, _)) => out,
        other => return action_response(other),
    };
    let stashes = parse_stashes_output(&out);
    Json(json!({"success": true, "stashes": stashes})).into_response()
}

pub async fn git_stash_apply(Json(req): Json<GitStashRefReq>) -> Response {
    let r = req.stash_ref.trim();
    if r.is_empty() {
        return action_response(run_git(&req.project, &["stash", "apply"]).await);
    }
    if !valid_stash_ref(r) {
        return bad_request("invalid stash reference");
    }
    action_response(run_git(&req.project, &["stash", "apply", r]).await)
}

pub async fn git_stash_drop(Json(req): Json<GitStashRefReq>) -> Response {
    let r = req.stash_ref.trim();
    if !valid_stash_ref(r) {
        return bad_request("invalid stash reference");
    }
    action_response(run_git(&req.project, &["stash", "drop", r]).await)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn validates_ref_and_stash_names() {
        assert!(valid_git_ref_name("feat/git-graph"));
        assert!(valid_git_ref_name("v2.7.0-rc1"));
        assert!(!valid_git_ref_name(""));
        assert!(!valid_git_ref_name("-D"));
        assert!(!valid_git_ref_name("a..b"));
        assert!(!valid_git_ref_name("bad space"));
        assert!(valid_stash_ref("stash@{0}"));
        assert!(valid_stash_ref("stash@{12}"));
        assert!(!valid_stash_ref("stash@{}"));
        assert!(!valid_stash_ref("stash@{abc}"));
        assert!(!valid_stash_ref("--all"));
    }

    #[test]
    fn parses_tags_and_stashes() {
        let tags = parse_tags_output("v2.7.0\x1fa12f354\x1fRelease baseline\x1f2026-12-28T10:00:00+08:00\n");
        assert_eq!(tags.len(), 1);
        assert_eq!(tags[0].name, "v2.7.0");
        assert_eq!(tags[0].short_hash, "a12f354");
        assert_eq!(tags[0].message, "Release baseline");

        let stashes = parse_stashes_output("stash@{0}\x1fOn rust: debug oauth\x1f2026-12-28T12:00:00+08:00\n");
        assert_eq!(stashes.len(), 1);
        assert_eq!(stashes[0].stash_ref, "stash@{0}");
        assert_eq!(stashes[0].branch, "rust");
        assert_eq!(stashes[0].message, "debug oauth");
    }
}
