//! Rust-owned detached Git review worktree operations (`/api/git/review/*`).
//! Runs strictly inside the scoped `git_runtime` middleware (both local Android bound
//! runtimes and remote/standalone bridges) without spawning ad-hoc client `git` processes.
use super::{git::run_git, git_runtime::review_host_path};
use std::os::unix::fs::MetadataExt;
use axum::{
    http::StatusCode,
    response::{IntoResponse, Response},
    Json,
};
use serde::{Deserialize, Serialize};
use serde_json::json;
use sha2::{Digest, Sha256};
use std::collections::BTreeSet;
use std::sync::atomic::{AtomicU64, Ordering};

const SAFE_GIT_FLAGS: &[&str] = &[
    "-c",
    "core.hooksPath=/dev/null",
    "-c",
    "core.fsmonitor=false",
    "-c",
    "protocol.allow=never",
    "-c",
    "submodule.recurse=false",
];

fn valid_oid(value: &str) -> bool {
    matches!(value.len(), 40 | 64)
        && value.bytes().all(|b| b.is_ascii_digit() || (b'a'..=b'f').contains(&b))
}

fn review_base(path: &str) -> Option<&str> {
    let leaf = path.rsplit('/').next()?;
    let idx = leaf.rfind("-agclio-review-")?;
    if idx == 0 {
        return None;
    }
    let tail = &leaf[idx + "-agclio-review-".len()..];
    let (oid, nonce) = tail.rsplit_once('-')?;
    if !valid_oid(oid)
        || nonce.len() != 12
        || !nonce.bytes().all(|b| b.is_ascii_digit() || (b'a'..=b'f').contains(&b))
    {
        return None;
    }
    Some(oid)
}

fn sibling_path(root: &str, base: &str, nonce: &str) -> Result<String, String> {
    if !valid_oid(base)
        || nonce.len() != 12
        || !nonce.bytes().all(|b| b.is_ascii_digit() || (b'a'..=b'f').contains(&b))
    {
        return Err("Invalid detached review identity".to_owned());
    }
    let (parent, name) = root
        .rsplit_once('/')
        .ok_or_else(|| "Invalid repository root".to_owned())?;
    if !parent.starts_with('/') || name.is_empty() {
        return Err("Invalid repository root".to_owned());
    }
    let truncated: String = name.chars().take(60).collect();
    Ok(format!("{parent}/{truncated}-agclio-review-{base}-{nonce}"))
}

fn detached_head(porcelain: &str, path: &str, require_unlocked: bool) -> Option<String> {
    if !path.starts_with('/') || path.chars().any(char::is_control) {
        return None;
    }
    let expected = format!("worktree {path}");
    let mut matches: Vec<Vec<&str>> = Vec::new();
    for block in porcelain.split("\0\0") {
        if block.is_empty() {
            continue;
        }
        let lines: Vec<&str> = block.split('\0').filter(|s| !s.is_empty()).collect();
        if lines.first().copied() == Some(expected.as_str()) {
            matches.push(lines);
        }
    }
    if matches.len() != 1 {
        return None;
    }
    let record = &matches[0];
    let detached_count = record.iter().filter(|&&l| l == "detached").count();
    if detached_count != 1
        || record.iter().any(|l| {
            l.starts_with("branch ")
                || *l == "bare"
                || *l == "prunable"
                || l.starts_with("prunable ")
        })
    {
        return None;
    }
    if require_unlocked
        && record
            .iter()
            .any(|l| *l == "locked" || l.starts_with("locked "))
    {
        return None;
    }
    let heads: Vec<&str> = record
        .iter()
        .filter_map(|l| l.strip_prefix("HEAD "))
        .collect();
    if heads.len() != 1 || !valid_oid(heads[0]) {
        return None;
    }
    Some(heads[0].to_owned())
}

fn review_nonce() -> String {
    static SEQ: AtomicU64 = AtomicU64::new(1);
    let now = std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|d| d.as_nanos())
        .unwrap_or(0);
    let seq = SEQ.fetch_add(1, Ordering::Relaxed);
    let digest = Sha256::digest(format!("{now}:{}:{seq}", std::process::id()).as_bytes());
    hex::encode(&digest[..6])
}

async fn run_safe_git(cwd: &str, args: &[&str]) -> Result<(bool, String, String), String> {
    let mut full = Vec::with_capacity(SAFE_GIT_FLAGS.len() + args.len());
    full.extend_from_slice(SAFE_GIT_FLAGS);
    full.extend_from_slice(args);
    let host = review_host_path(cwd, false).map_err(|e| e.to_string())?;
    run_git(host.to_str().ok_or_else(|| "Invalid Git review path encoding".to_owned())?, &full).await
}

async fn read_git(cwd: &str, args: &[&str]) -> Result<String, String> {
    let mut full = Vec::with_capacity(args.len() + 1);
    full.push("--no-replace-objects");
    full.extend_from_slice(args);
    let (ok, out, err) = run_safe_git(cwd, &full).await?;
    if !ok {
        return Err(if err.trim().is_empty() {
            "Git command failed".to_owned()
        } else {
            err.trim().to_owned()
        });
    }
    Ok(out.strip_suffix('\n').unwrap_or(&out).to_owned())
}

async fn filters_disabled(cwd: &str) -> Result<Vec<String>, String> {
    let (ok, out, _) = run_safe_git(
        cwd,
        &[
            "config",
            "--name-only",
            "--get-regexp",
            r"^filter\..*\.(process|clean|smudge|required)$",
        ],
    )
    .await?;
    if !ok {
        return Ok(Vec::new());
    }
    let mut names = BTreeSet::new();
    for line in out.lines().map(str::trim).filter(|l| !l.is_empty()) {
        let rest = line
            .strip_prefix("filter.")
            .ok_or_else(|| "Unexpected Git filter config key".to_owned())?;
        let name = rest
            .rsplit_once('.')
            .map(|(n, _)| n)
            .ok_or_else(|| "Unexpected Git filter config key".to_owned())?;
        if name.is_empty()
            || name.len() > 80
            || !name
                .bytes()
                .all(|b| b.is_ascii_alphanumeric() || b"._-".contains(&b))
        {
            return Err("Unsafe Git filter driver name".to_owned());
        }
        names.insert(name.to_owned());
    }
    if names.len() > 64 {
        return Err("Too many Git filter drivers".to_owned());
    }
    let mut flags = Vec::with_capacity(names.len() * 8);
    for name in names {
        flags.push("-c".to_owned());
        flags.push(format!("filter.{name}.process="));
        flags.push("-c".to_owned());
        flags.push(format!("filter.{name}.clean="));
        flags.push("-c".to_owned());
        flags.push(format!("filter.{name}.smudge="));
        flags.push("-c".to_owned());
        flags.push(format!("filter.{name}.required=false"));
    }
    Ok(flags)
}

fn directory_identity(path: &str) -> Result<String, String> {
    let host = review_host_path(path, false).map_err(|e| e.to_string())?;
    let meta = std::fs::symlink_metadata(host).map_err(|e| e.to_string())?;
    if !meta.is_dir() {
        return Err("Git review directory changed".to_owned());
    }
    Ok(format!("{}:{}", meta.dev(), meta.ino()))
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
struct ReviewIdentity {
    project: String,
    root: String,
    common: String,
    checkout: String,
    admin: String,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
struct VerifiedCheckout {
    root: String,
    path: String,
    base: String,
    head: String,
    common_dir: String,
    admin_dir: String,
    identity: ReviewIdentity,
}

async fn verify_checkout(
    project: &str,
    project_root: &str,
    selected_path: &str,
    expected_common_dir: Option<&str>,
    expected_admin_dir: Option<&str>,
    expected_identity: Option<&ReviewIdentity>,
) -> Result<VerifiedCheckout, String> {
    let base = review_base(selected_path)
        .ok_or_else(|| "Selected path is not a detached review checkout".to_owned())?
        .to_owned();
    if !project_root.starts_with('/')
        || project_root == selected_path
        || project_root.chars().any(char::is_control)
        || selected_path.chars().any(char::is_control)
        || project_root.rsplit_once('/').map(|(p, _)| p)
            != selected_path.rsplit_once('/').map(|(p, _)| p)
    {
        return Err("Review checkout must be a sibling of the repository root".to_owned());
    }
    let project_identity = directory_identity(project)?;
    let root_identity = directory_identity(project_root)?;
    let checkout_identity = directory_identity(selected_path)?;
    if root_identity == checkout_identity {
        return Err("Review checkout must be a separate worktree".to_owned());
    }
    let repo_raw = read_git(
        project,
        &[
            "rev-parse",
            "--path-format=absolute",
            "--show-toplevel",
            "--git-common-dir",
        ],
    )
    .await?;
    let repo: Vec<&str> = repo_raw.split('\n').collect();
    if repo.len() != 2 || repo[0] != project_root {
        return Err("Repository root mismatch".to_owned());
    }
    let common_dir = repo[1].to_owned();
    let common_identity = directory_identity(&common_dir)?;
    if expected_common_dir.is_some_and(|exp| exp != common_dir) {
        return Err("Repository common directory changed".to_owned());
    }

    let porcelain = read_git(project_root, &["worktree", "list", "--porcelain", "-z"]).await?;
    let head = detached_head(&porcelain, selected_path, false)
        .ok_or_else(|| "Detached worktree registration not found".to_owned())?;

    let base_commit = format!("{base}^{{commit}}");
    let target_raw = read_git(
        selected_path,
        &[
            "rev-parse",
            "--path-format=absolute",
            "--show-toplevel",
            "--git-common-dir",
            "--absolute-git-dir",
            "HEAD^{commit}",
            &base_commit,
        ],
    )
    .await?;
    let target: Vec<&str> = target_raw.split('\n').collect();
    let expected_prefix = format!("{common_dir}/worktrees/");
    if target.len() != 5
        || target[0] != selected_path
        || target[1] != common_dir
        || !target[2].starts_with(&expected_prefix)
        || target[2] == common_dir
        || target[3] != head
        || target[4] != base
    {
        return Err("Detached review checkout verification failed".to_owned());
    }
    let admin_dir = target[2].to_owned();
    if expected_admin_dir.is_some_and(|exp| exp != admin_dir) {
        return Err("Detached review administration directory changed".to_owned());
    }
    let identity = ReviewIdentity {
        project: project_identity,
        root: root_identity,
        common: common_identity,
        checkout: checkout_identity,
        admin: directory_identity(&admin_dir)?,
    };
    if identity.admin == identity.common
        || expected_identity.is_some_and(|expected| expected != &identity)
        || directory_identity(project)? != identity.project
        || directory_identity(project_root)? != identity.root
        || directory_identity(&common_dir)? != identity.common
        || directory_identity(selected_path)? != identity.checkout
        || directory_identity(&admin_dir)? != identity.admin
    {
        return Err("Detached review directory identity changed".to_owned());
    }
    Ok(VerifiedCheckout {
        root: project_root.to_owned(),
        path: selected_path.to_owned(),
        base,
        head,
        common_dir,
        admin_dir,
        identity,
    })
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ReviewCreateReq {
    project: String,
    expected_root: String,
    expected_head: String,
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ReviewOpenReq {
    project: String,
    expected_root: String,
    path: String,
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ReviewInspectReq {
    project: String,
    root: String,
    path: String,
    base: String,
    common_dir: String,
    admin_dir: String,
    identity: ReviewIdentity,
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ReviewDiffReq {
    project: String,
    root: String,
    path: String,
    base: String,
    common_dir: String,
    admin_dir: String,
    identity: ReviewIdentity,
    file: String,
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct ReviewFileChange {
    path: String,
    status: String,
    staged: bool,
    untracked: bool,
}

fn err_reply(msg: impl Into<String>) -> Response {
    (
        StatusCode::BAD_REQUEST,
        Json(json!({"success": false, "error": msg.into()})),
    )
        .into_response()
}

pub async fn review_create(Json(req): Json<ReviewCreateReq>) -> Response {
    let result: Result<VerifiedCheckout, String> = async {
        let project_identity = directory_identity(&req.project)?;
        let repo_args = ["rev-parse", "--path-format=absolute", "--show-toplevel",
            "--git-common-dir", "HEAD^{commit}"];
        let source = read_git(&req.project, &repo_args).await?;
        let info: Vec<&str> = source.split('\n').collect();
        if info.len() != 3 || info[0] != req.expected_root {
            return Err("Repository root mismatch".to_owned());
        }
        let (root, common_dir, head) = (info[0], info[1], info[2]);
        let root_identity = directory_identity(root)?;
        let common_identity = directory_identity(common_dir)?;
        if !valid_oid(&req.expected_head) || head != req.expected_head {
            return Err("HEAD commit changed before creating review".to_owned());
        }
        let path = sibling_path(root, head, &review_nonce())?;
        review_host_path(&path, true).map_err(|e| e.to_string())?;
        let filters = filters_disabled(root).await?;
        if read_git(&req.project, &repo_args).await? != source
            || directory_identity(&req.project)? != project_identity
            || directory_identity(root)? != root_identity
            || directory_identity(common_dir)? != common_identity
        {
            return Err("Repository identity changed before creating review".to_owned());
        }
        let mut argv: Vec<&str> = filters.iter().map(String::as_str).collect();
        argv.extend_from_slice(&["worktree", "add", "--detach", "--", &path, head]);
        let (ok, _, stderr) = run_safe_git(root, &argv).await?;
        if !ok {
            return Err(if stderr.trim().is_empty() {
                "Failed to create detached review worktree".to_owned()
            } else {
                stderr.trim().to_owned()
            });
        }
        let verified = verify_checkout(&req.project, root, &path, Some(common_dir), None, None).await?;
        if verified.head != head
            || verified.identity.project != project_identity
            || verified.identity.root != root_identity
            || verified.identity.common != common_identity
        {
            return Err("Detached review source or HEAD changed".to_owned());
        }
        Ok(verified)
    }
    .await;

    match result {
        Ok(v) => Json(json!({
            "success": true,
            "root": v.root,
            "path": v.path,
            "base": v.base,
            "head": v.head,
            "commonDir": v.common_dir,
            "adminDir": v.admin_dir,
            "identity": v.identity,
        }))
        .into_response(),
        Err(e) => err_reply(e),
    }
}

pub async fn review_open(Json(req): Json<ReviewOpenReq>) -> Response {
    let result: Result<VerifiedCheckout, String> = async {
        verify_checkout(&req.project, &req.expected_root, &req.path, None, None, None).await
    }
    .await;

    match result {
        Ok(v) => Json(json!({
            "success": true,
            "root": v.root,
            "path": v.path,
            "base": v.base,
            "head": v.head,
            "commonDir": v.common_dir,
            "adminDir": v.admin_dir,
            "identity": v.identity,
        }))
        .into_response(),
        Err(e) => err_reply(e),
    }
}

pub async fn review_inspect(Json(req): Json<ReviewInspectReq>) -> Response {
    let result: Result<Vec<ReviewFileChange>, String> = async {
        let verified =
            verify_checkout(&req.project, &req.root, &req.path, Some(&req.common_dir),
                Some(&req.admin_dir), Some(&req.identity)).await?;
        if verified.base != req.base {
            return Err("Detached review base mismatch".to_owned());
        }
        let filters = filters_disabled(&req.path).await?;
        let mut diff_args: Vec<&str> = filters.iter().map(String::as_str).collect();
        diff_args.extend_from_slice(&[
            "diff",
            "--no-ext-diff",
            "--no-textconv",
            "--no-renames",
            "--name-status",
            "-z",
            &req.base,
            "--",
        ]);
        let (ok, tracked_raw, err) = run_safe_git(&req.path, &diff_args).await?;
        if !ok {
            return Err(if err.trim().is_empty() {
                "Git diff name-status failed".to_owned()
            } else {
                err.trim().to_owned()
            });
        }
        let tracked: Vec<&str> = tracked_raw.split('\0').filter(|s| !s.is_empty()).collect();
        if tracked.len() % 2 != 0 {
            return Err("Malformed Git diff name-status output".to_owned());
        }
        let (ok_u, untracked_raw, err_u) = run_safe_git(
            &req.path,
            &["ls-files", "--others", "--exclude-standard", "-z"],
        )
        .await?;
        if !ok_u {
            return Err(if err_u.trim().is_empty() {
                "Git ls-files failed".to_owned()
            } else {
                err_u.trim().to_owned()
            });
        }
        let mut changes = Vec::new();
        for pair in tracked.chunks_exact(2) {
            changes.push(ReviewFileChange {
                status: pair[0].to_owned(),
                path: pair[1].to_owned(),
                staged: false,
                untracked: false,
            });
        }
        for path in untracked_raw.split('\0').filter(|s| !s.is_empty()) {
            changes.push(ReviewFileChange {
                path: path.to_owned(),
                status: "?".to_owned(),
                staged: false,
                untracked: true,
            });
        }
        changes.sort_by(|a, b| a.path.cmp(&b.path));
        verify_checkout(&req.project, &req.root, &req.path, Some(&req.common_dir),
            Some(&req.admin_dir), Some(&req.identity)).await?;
        Ok(changes)
    }
    .await;

    match result {
        Ok(changes) => Json(json!({
            "success": true,
            "path": req.path,
            "changes": changes,
        }))
        .into_response(),
        Err(e) => err_reply(e),
    }
}

pub async fn review_diff(Json(req): Json<ReviewDiffReq>) -> Response {
    let result: Result<String, String> = async {
        if req.file.trim().is_empty() || req.file.chars().any(char::is_control) {
            return Err("Invalid diff file path".to_owned());
        }
        let verified =
            verify_checkout(&req.project, &req.root, &req.path, Some(&req.common_dir),
                Some(&req.admin_dir), Some(&req.identity)).await?;
        if verified.base != req.base {
            return Err("Detached review base mismatch".to_owned());
        }
        let filters = filters_disabled(&req.path).await?;
        let mut diff_args: Vec<&str> = filters.iter().map(String::as_str).collect();
        diff_args.extend_from_slice(&[
            "diff",
            "--no-color",
            "--no-ext-diff",
            "--no-textconv",
            "--no-renames",
            &req.base,
            "--",
            &req.file,
        ]);
        let (ok, diff_out, err) = run_safe_git(&req.path, &diff_args).await?;
        if !ok {
            return Err(if err.trim().is_empty() {
                "Git diff failed".to_owned()
            } else {
                err.trim().to_owned()
            });
        }
        verify_checkout(&req.project, &req.root, &req.path, Some(&req.common_dir),
            Some(&req.admin_dir), Some(&req.identity)).await?;
        Ok(diff_out)
    }
    .await;

    match result {
        Ok(diff) => Json(json!({"success": true, "diff": diff})).into_response(),
        Err(e) => err_reply(e),
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::fs;
    use std::process::Command;

    #[test]
    fn validates_review_identity_and_porcelain_records() {
        let base = "a".repeat(40);
        let root = "/opt/agclio/projects/Repo X";
        let path = sibling_path(root, &base, "0123456789ab").unwrap();
        assert_eq!(review_base(&path), Some(base.as_str()));
        assert!(!valid_oid("deadbee"));
        assert!(valid_oid(&"b".repeat(64)));

        let valid = format!("worktree {path}\0HEAD {base}\0detached\0\0");
        assert_eq!(detached_head(&valid, &path, false).as_deref(), Some(base.as_str()));
        let locked = format!("worktree {path}\0HEAD {base}\0detached\0locked\0\0");
        assert_eq!(detached_head(&locked, &path, false).as_deref(), Some(base.as_str()));
        assert_eq!(detached_head(&locked, &path, true), None);
        let with_branch = format!("worktree {path}\0HEAD {base}\0detached\0branch refs/heads/main\0\0");
        assert_eq!(detached_head(&with_branch, &path, false), None);
    }

    #[tokio::test]
    async fn detached_review_lifecycle_create_open_inspect_and_diff() {
        let workspace = tempfile::tempdir().unwrap();
        let repo = workspace.path().join("demo");
        fs::create_dir_all(&repo).unwrap();
        let git = |args: &[&str]| {
            let out = Command::new("git")
                .current_dir(&repo)
                .args(args)
                .output()
                .unwrap();
            assert!(out.status.success(), "git {:?} failed: {}", args, String::from_utf8_lossy(&out.stderr));
            String::from_utf8_lossy(&out.stdout).trim().to_owned()
        };
        git(&["init"]);
        git(&["config", "user.email", "test@agclio.dev"]);
        git(&["config", "user.name", "Agclio Test"]);
        fs::write(repo.join("hello.txt"), "line1\n").unwrap();
        git(&["add", "hello.txt"]);
        git(&["commit", "-m", "initial"]);
        let head = git(&["rev-parse", "HEAD"]);
        let repo_canon = fs::canonicalize(&repo).unwrap().to_string_lossy().into_owned();

        super::super::git_runtime::standalone_scope(workspace.path().to_owned(), async {
            let created_resp = review_create(Json(ReviewCreateReq {
                project: repo_canon.clone(),
                expected_root: repo_canon.clone(),
                expected_head: head.clone(),
            }))
            .await;
            assert_eq!(created_resp.status(), StatusCode::OK);
            let created: serde_json::Value = serde_json::from_slice(
                &axum::body::to_bytes(created_resp.into_body(), 1024 * 1024).await.unwrap(),
            )
            .unwrap();
            assert_eq!(created["success"], true);
            let review_path = created["path"].as_str().unwrap().to_owned();
            let base = created["base"].as_str().unwrap().to_owned();
            let common_dir = created["commonDir"].as_str().unwrap().to_owned();
            let admin_dir = created["adminDir"].as_str().unwrap().to_owned();
            let identity: ReviewIdentity = serde_json::from_value(created["identity"].clone()).unwrap();
            assert_eq!(base, head);

            // Re-open existing review worktree
            let open_resp = review_open(Json(ReviewOpenReq {
                project: repo_canon.clone(),
                expected_root: repo_canon.clone(),
                path: review_path.clone(),
            }))
            .await;
            assert_eq!(open_resp.status(), StatusCode::OK);

            // Modify tracked file and create untracked file in the detached review worktree
            fs::write(std::path::Path::new(&review_path).join("hello.txt"), "line1\nline2\n").unwrap();
            fs::write(std::path::Path::new(&review_path).join("notes.md"), "untracked\n").unwrap();

            let inspect_resp = review_inspect(Json(ReviewInspectReq {
                project: repo_canon.clone(),
                root: repo_canon.clone(),
                path: review_path.clone(),
                base: base.clone(),
                common_dir: common_dir.clone(),
                admin_dir: admin_dir.clone(),
                identity: identity.clone(),
            }))
            .await;
            assert_eq!(inspect_resp.status(), StatusCode::OK);
            let inspected: serde_json::Value = serde_json::from_slice(
                &axum::body::to_bytes(inspect_resp.into_body(), 1024 * 1024).await.unwrap(),
            )
            .unwrap();
            let changes = inspected["changes"].as_array().unwrap();
            assert_eq!(changes.len(), 2);
            assert_eq!(changes[0]["path"], "hello.txt");
            assert_eq!(changes[0]["status"], "M");
            assert_eq!(changes[0]["untracked"], false);
            assert_eq!(changes[1]["path"], "notes.md");
            assert_eq!(changes[1]["untracked"], true);

            let diff_resp = review_diff(Json(ReviewDiffReq {
                project: repo_canon.clone(),
                root: repo_canon.clone(),
                path: review_path.clone(),
                base: base.clone(),
                common_dir: common_dir.clone(),
                admin_dir: admin_dir.clone(),
                identity: identity.clone(),
                file: "hello.txt".to_owned(),
            }))
            .await;
            assert_eq!(diff_resp.status(), StatusCode::OK);
            let diff_json: serde_json::Value = serde_json::from_slice(
                &axum::body::to_bytes(diff_resp.into_body(), 1024 * 1024).await.unwrap(),
            )
            .unwrap();
            assert!(diff_json["diff"].as_str().unwrap().contains("+line2"));

            // A selected project may not be replaced by another repository,
            // even when its detached review reply appears structurally valid.
            let other = workspace.path().join("other");
            fs::create_dir_all(&other).unwrap();
            assert!(Command::new("git").current_dir(&other).arg("init").status().unwrap().success());
            let mismatched = review_inspect(Json(ReviewInspectReq {
                project: other.to_string_lossy().into_owned(),
                root: repo_canon.clone(),
                path: review_path.clone(),
                base: base.clone(),
                common_dir: common_dir.clone(),
                admin_dir: admin_dir.clone(),
                identity: identity.clone(),
            })).await;
            assert_eq!(mismatched.status(), StatusCode::BAD_REQUEST);

            // Keep old directories alive to prevent reuse of their inode.
            fs::rename(&review_path, workspace.path().join("old-review")).unwrap();
            fs::rename(&admin_dir, workspace.path().join("old-admin")).unwrap();
            git(&["worktree", "prune", "--expire=now"]);
            git(&["worktree", "add", "--detach", "--", &review_path, &head]);
            let replaced = review_inspect(Json(ReviewInspectReq {
                project: repo_canon.clone(),
                root: repo_canon.clone(),
                path: review_path.clone(),
                base: base.clone(),
                common_dir: common_dir.clone(),
                admin_dir: admin_dir.clone(),
                identity: identity.clone(),
            })).await;
            assert_eq!(replaced.status(), StatusCode::BAD_REQUEST);
        })
        .await;
    }
}
