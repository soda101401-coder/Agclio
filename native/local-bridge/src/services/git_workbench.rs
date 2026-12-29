//! Workbench-specific projections for the existing Git status and diff routes.
use super::git::run_git;
use std::collections::HashMap;

pub(super) async fn read(project: &str, args: &[&str]) -> Result<(bool, String, String), String> {
    let mut argv = vec!["-c", "core.fsmonitor=false", "-c", "core.hooksPath=/dev/null"];
    argv.extend_from_slice(args);
    run_git(project, &argv).await
}

pub(super) async fn numstat(project: &str, staged: bool) -> Result<HashMap<String, (u32, u32)>, String> {
    let mut args = vec!["diff", "--no-ext-diff", "--no-textconv", "--numstat", "-z"];
    if staged { args.push("--cached"); }
    let (ok, out, stderr) = read(project, &args).await?;
    if !ok { return Err(if stderr.is_empty() { "Git numstat failed".into() } else { stderr }); }
    decode_numstat(&out)
}

pub(super) fn decode_numstat(out: &str) -> Result<HashMap<String, (u32, u32)>, String> {
    let mut records = out.split_terminator('\0');
    let mut stats = HashMap::new();
    while let Some(line) = records.next() {
        let mut fields = line.splitn(3, '\t');
        let additions = fields.next().and_then(|n| n.parse().ok()).unwrap_or(0);
        let deletions = fields.next().and_then(|n| n.parse().ok()).unwrap_or(0);
        let path = fields.next().ok_or_else(|| "Malformed Git numstat entry".to_owned())?;
        // -z rename/copy records have an empty path followed by old and
        // new fields. A tab/newline within a filename is not a separator.
        let path = if path.is_empty() {
            records.next().filter(|s| !s.is_empty()).ok_or_else(|| "Missing old Git path".to_owned())?;
            records.next().filter(|s| !s.is_empty()).ok_or_else(|| "Missing new Git path".to_owned())?
        } else { path };
        stats.insert(path.to_owned(), (additions, deletions));
    }
    Ok(stats)
}

pub(super) async fn head_or_empty(project: &str) -> Result<String, String> {
    let (ok, out, err) = read(project, &["rev-parse", "--verify", "--quiet", "HEAD"]).await?;
    if ok { return Ok(out.trim().to_owned()); }
    if !err.is_empty() { return Err(err); }
    // Derive the tree from the repository's object format (SHA-1 or SHA-256).
    let (ok, out, err) = read(project, &["hash-object", "-t", "tree", "--no-filters", "/dev/null"]).await?;
    if ok && !out.trim().is_empty() { Ok(out.trim().to_owned()) }
    else { Err(if err.is_empty() { "Git could not resolve the empty tree".into() } else { err }) }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn numstat_preserves_rename_identity_and_unusual_filename_bytes() {
        let stat = decode_numstat("4\t1\ttext\tfile\0-\t-\tbinary\0".to_owned().as_str()).unwrap();
        assert_eq!(stat.get("text\tfile"), Some(&(4, 1)));
        assert_eq!(stat.get("binary"), Some(&(0, 0)));
        let stat = decode_numstat("2\t3\t\0old name\0new\nname\0").unwrap();
        assert_eq!(stat.get("new\nname"), Some(&(2, 3)));
        assert!(decode_numstat("2\t3\t\0old\0").is_err());
    }

    #[test]
    fn shared_status_preserves_unborn_head_and_literal_rename_names() {
        let raw="## No commits yet on topic\0A  -new file\0R  new\tname\0old\nname\0MM mod\0?? 文件 name\0";
        let decoded=super::super::git::decode_status_porcelain(raw).unwrap();
        assert_eq!(decoded.branch,"topic");
        let staged=serde_json::to_value(&decoded.staged_files).unwrap();
        assert_eq!(staged[0]["path"],"-new file");
        assert_eq!(staged[1]["path"],"new\tname");
        assert_eq!(staged[1]["oldPath"],"old\nname");
        assert_eq!(decoded.unstaged_files.len(),1);
        assert_eq!(decoded.untracked_files.len(),1);
        assert!(super::super::git::decode_status_porcelain("## main\0R  new\0").is_err());
        assert!(super::super::git::decode_status_porcelain("## main\0?? truncated").is_err());
    }

    #[tokio::test]
    async fn workbench_stats_and_head_basis_use_native_unborn_index() {
        let root = tempfile::tempdir().unwrap();
        let project = root.path().to_str().unwrap();
        super::super::git_runtime::standalone_scope(root.path().to_owned(), async {
            assert!(read(project, &["init", "-q"]).await.unwrap().0);
            std::fs::write(root.path().join("new file"), "one\ntwo\n").unwrap();
            assert!(run_git(project, &["add", "--", "new file"]).await.unwrap().0);
            assert_eq!(numstat(project, true).await.unwrap().get("new file"), Some(&(2, 0)));
            let head = head_or_empty(project).await.unwrap();
            let (ok, diff, err) = read(project, &["diff", &head, "--", "new file"]).await.unwrap();
            assert!(ok && diff.contains("+one"), "{err}");
        }).await;
    }
    #[tokio::test]
    async fn workbench_discard_staged_deletion_restores_and_never_cleans_replacement() {
        let root = tempfile::tempdir().unwrap();
        let project = root.path().to_str().unwrap();
        super::super::git_runtime::standalone_scope(root.path().to_owned(), async {
            for args in [&["init", "-q"][..], &["config", "user.name", "Test"], &["config", "user.email", "test@example.invalid"]] {
                assert!(run_git(project, args).await.unwrap().0);
            }
            let file = root.path().join("target");
            std::fs::write(&file, "original").unwrap();
            assert!(run_git(project, &["add", "--", "target"]).await.unwrap().0);
            assert!(run_git(project, &["commit", "-qm", "initial"]).await.unwrap().0);
            let head = run_git(project, &["rev-parse", "HEAD"]).await.unwrap().1.trim().to_owned();
            let discard = |path: &str, staged: bool, untracked: bool| serde_json::from_value::<super::super::git::GitActionReq>(
                serde_json::json!({"project":project,"paths":[path],"reset_index":staged,
                    "expected_untracked":untracked,"expected_head":head,"expected_status":if staged {"D"} else {"?"}})
            ).unwrap();
            assert!(run_git(project, &["rm", "--", "target"]).await.unwrap().0);
            let result = super::super::git::git_discard(axum::Json(discard("target", true, false))).await;
            assert!(result.status().is_success());
            assert_eq!(std::fs::read_to_string(&file).unwrap(), "original");
            assert!(run_git(project,&["status","--porcelain"]).await.unwrap().1.is_empty());

            assert!(run_git(project, &["rm", "--", "target"]).await.unwrap().0);
            std::fs::write(&file, "new content").unwrap();
            for (staged, untracked) in [(true,false),(false,true)] {
                assert_eq!(super::super::git::git_discard(axum::Json(discard("target",staged,untracked))).await.status(),
                    axum::http::StatusCode::CONFLICT);
                assert_eq!(std::fs::read_to_string(&file).unwrap(),"new content");
            }

            // The same name may be ignored after deletion; it is still user data.
            std::fs::write(root.path().join(".gitignore"),"target\n").unwrap();
            assert_eq!(super::super::git::git_discard(axum::Json(discard("target",true,false))).await.status(),
                axum::http::StatusCode::CONFLICT);
            assert_eq!(std::fs::read_to_string(&file).unwrap(),"new content");
            assert!(run_git(project,&["add","-f","--","target"]).await.unwrap().0);
            assert_eq!(super::super::git::git_discard(axum::Json(discard("target",true,false))).await.status(),
                 axum::http::StatusCode::CONFLICT);
            assert_eq!(std::fs::read_to_string(&file).unwrap(),"new content");

            let scratch = root.path().join("scratch");
            std::fs::write(&scratch,"untracked").unwrap();
            assert!(super::super::git::git_discard(axum::Json(discard("scratch",false,true))).await.status().is_success());
            assert!(!scratch.exists());
            std::fs::write(&scratch,"now staged").unwrap();
            assert!(run_git(project,&["add","--","scratch"]).await.unwrap().0);
            assert_eq!(super::super::git::git_discard(axum::Json(discard("scratch",false,true))).await.status(),
                axum::http::StatusCode::CONFLICT);
            assert_eq!(std::fs::read_to_string(&scratch).unwrap(),"now staged");
            assert!(run_git(project,&["commit","--allow-empty","-qm","changed HEAD"]).await.unwrap().0);
            let newer = root.path().join("newer");
            std::fs::write(&newer,"keep").unwrap();
            assert_eq!(super::super::git::git_discard(axum::Json(discard("newer",false,true))).await.status(),
                axum::http::StatusCode::CONFLICT);
            assert_eq!(std::fs::read_to_string(&newer).unwrap(),"keep");
        }).await;
    }
    #[tokio::test]
    async fn workbench_discard_untracked_unborn_head_and_unknown_head() {
        let root = tempfile::tempdir().unwrap();
        let project = root.path().to_str().unwrap();
        super::super::git_runtime::standalone_scope(root.path().to_owned(), async {
            assert!(run_git(project,&["init","-q"]).await.unwrap().0);
            for expected in [Some("0".repeat(40)), None] {
                let file=root.path().join("scratch");
                std::fs::write(&file,"remove").unwrap();
                let req=serde_json::from_value::<super::super::git::GitActionReq>(serde_json::json!({
                    "project":project,"paths":["scratch"],"expected_untracked":true,"expected_status":"?","expected_head":expected
                })).unwrap();
                assert!(super::super::git::git_discard(axum::Json(req)).await.status().is_success());
                assert!(!file.exists());
            }
            let file=root.path().join("scratch");
            std::fs::write(&file,"preserve").unwrap();
            let req=serde_json::from_value::<super::super::git::GitActionReq>(serde_json::json!({
                "project":project,"paths":["scratch"],"expected_untracked":true,"expected_status":"?","expected_head":""
            })).unwrap();
            assert_eq!(super::super::git::git_discard(axum::Json(req)).await.status(),axum::http::StatusCode::CONFLICT);
            assert_eq!(std::fs::read_to_string(file).unwrap(),"preserve");
        }).await;
    }
}
