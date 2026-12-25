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
}
