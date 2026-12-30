//! Native Git porcelain v2 workbench projection. A single status invocation
//! provides repository validity, unborn/branch/upstream state and stash count.
use super::{WorkbenchStatus, decode_status_porcelain};

pub(super) struct StatusSnapshot {
    pub status: WorkbenchStatus,
    pub has_commits: bool,
    pub has_stash: bool,
}

pub(super) fn decode(raw: &str) -> Result<StatusSnapshot, String> {
    let invalid = || "Malformed Git porcelain v2 output".to_owned();
    if !raw.ends_with('\0') { return Err(invalid()); }
    let mut branch = None;
    let mut tracking = String::new();
    let mut ahead = 0i32;
    let mut behind = 0i32;
    let mut has_commits = None;
    let mut has_stash = false;
    // Both native formats have the same two-letter XY status and NUL path
    // records. Reuse the existing projection of those records (including
    // rename origin, conflicted index, and unusual filenames).
    let mut entries = String::from("## status\0");
    let mut records = raw.split_terminator('\0');
    while let Some(record) = records.next() {
        if let Some(value) = record.strip_prefix("# branch.oid ") {
            has_commits = Some(value != "(initial)");
        } else if let Some(value) = record.strip_prefix("# branch.head ") {
            branch = Some(if value == "(detached)" { "HEAD (no branch)" } else { value }.to_owned());
        } else if let Some(value) = record.strip_prefix("# branch.upstream ") {
            tracking = value.to_owned();
        } else if let Some(value) = record.strip_prefix("# branch.ab ") {
            let (a,b) = value.split_once(' ').ok_or_else(invalid)?;
            // status.aheadBehind=false yields +? -? rather than a number.
            // Preserve the existing unknown-as-zero presentation contract.
            let count = |value: &str, sign| -> Result<i32,String> {
                let raw = value.strip_prefix(sign).ok_or_else(invalid)?;
                if raw == "?" { Ok(0) } else { raw.parse().map_err(|_| invalid()) }
            };
            ahead = count(a, '+')?;
            behind = count(b, '-')?;
        } else if let Some(value) = record.strip_prefix("# stash ") {
            has_stash = value.parse::<u64>().map_err(|_| invalid())? > 0;
        } else if record.starts_with("# ") {
            // Porcelain v2 permits future optional headers.
        } else if let Some(path) = record.strip_prefix("? ") {
            entries.push_str("?? ");
            entries.push_str(path);
            entries.push('\0');
        } else {
            let kind = record.as_bytes().first().copied().ok_or_else(invalid)?;
            let fields = match kind { b'1' => 9, b'2' => 10, b'u' => 11, _ => return Err(invalid()) };
            let mut values = record.splitn(fields, ' ');
            let _ = values.next();
            let xy = values.next().filter(|xy| xy.len()==2 && xy.is_ascii()).ok_or_else(invalid)?;
            let path = values.nth(fields-3).filter(|v| !v.is_empty()).ok_or_else(invalid)?;
            for code in xy.chars() {
                entries.push(if code == '.' { ' ' } else { code });
            }
            entries.push(' ');
            entries.push_str(path);
            entries.push('\0');
            if kind == b'2' {
                let source = records.next().filter(|s| !s.is_empty()).ok_or_else(invalid)?;
                entries.push_str(source);
                entries.push('\0');
            }
        }
    }
    let mut status = decode_status_porcelain(&entries)?;
    status.branch = branch.ok_or_else(invalid)?;
    status.tracking = tracking;
    status.ahead = ahead;
    status.behind = behind;
    Ok(StatusSnapshot { status, has_commits: has_commits.ok_or_else(invalid)?, has_stash })
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn parses_native_branch_stash_rename_and_unborn_state() {
        let raw="# branch.oid 123\0# branch.head main\0# branch.upstream origin/main\0# branch.ab +3 -2\0# stash 1\0\
2 RM N... 100644 100644 100644 abc abc R100 new\nfile\0old\tfile\0? untracked\0";
        let decoded=decode(raw).unwrap();
        assert_eq!(decoded.status.branch, "main");
        assert_eq!(decoded.status.tracking, "origin/main");
        assert_eq!((decoded.status.ahead, decoded.status.behind),(3,2));
        assert!(decoded.has_commits && decoded.has_stash);
        assert_eq!(decoded.status.staged_files[0].path,"new\nfile");
        assert_eq!(decoded.status.staged_files[0].old_path.as_deref(),Some("old\tfile"));
        assert_eq!(decoded.status.unstaged_files[0].path,"new\nfile");
        assert_eq!(decoded.status.untracked_files[0].path,"untracked");
        let unborn=decode("# branch.oid (initial)\0# branch.head topic\0").unwrap();
        assert!(!unborn.has_commits && !unborn.has_stash);
        assert!(decode("# branch.head main\0").is_err());
        assert!(decode("# branch.oid 123\0# branch.head main\0" ).is_ok());
        assert!(decode("# branch.oid 123\0# branch.head main\0" ).unwrap().status.staged_files.is_empty());
        let unknown=decode("# branch.oid 123\0# branch.head main\0# branch.upstream origin/main\0# branch.ab +? -?\0").unwrap();
        assert_eq!((unknown.status.ahead,unknown.status.behind),(0,0));
    }
    #[test]
    fn git_status_v2_restores_v1_projection_for_real_repositories() {
        use std::{fs, path::Path, process::{Command,Output}};
        fn run(git: &str, dir: &Path, args: &[&str]) -> Output {
            Command::new(git).arg("-C").arg(dir).args(args)
                .env("LC_ALL","C").env("GIT_CONFIG_NOSYSTEM","1").env("GIT_CONFIG_GLOBAL","/dev/null")
                .output().unwrap()
        }
        fn ok(git:&str,dir:&Path,args:&[&str])->String {
            let out=run(git,dir,args);
            assert!(out.status.success(),"{}",String::from_utf8_lossy(&out.stderr));
            String::from_utf8(out.stdout).unwrap()
        }
        fn compare(git:&str,root:&Path) -> StatusSnapshot {
            let v1=ok(git,root,&["status","--porcelain=v1","-z","-b"]);
            let old=decode_status_porcelain(&v1).unwrap();
            let new=decode(&ok(git,root,&["status","--porcelain=v2","-z","--branch","--show-stash"])).unwrap();
            assert_eq!((&old.branch,&old.tracking,old.ahead,old.behind),
                (&new.status.branch,&new.status.tracking,new.status.ahead,new.status.behind));
            assert_eq!(serde_json::to_value((&old.staged_files,&old.unstaged_files,&old.untracked_files)).unwrap(),
                serde_json::to_value((&new.status.staged_files,&new.status.unstaged_files,&new.status.untracked_files)).unwrap());
            assert_eq!(new.has_commits,!v1.starts_with("## No commits yet on "));
            assert_eq!(new.has_stash,!ok(git,root,&["stash","list"]).trim().is_empty());
            new
        }
        let mut versions=std::collections::HashSet::new();
        for git in ["git","/usr/bin/git"] {
            let Ok(version)=Command::new(git).arg("--version").output() else {continue};
            if !version.status.success() || !versions.insert(version.stdout) {continue}
            let temp=tempfile::tempdir().unwrap();
            let root=temp.path();
            ok(git,root,&["init","-q","-b","main"]);
            ok(git,root,&["config","user.name","Fixture"]);
            ok(git,root,&["config","user.email","fixture@example.invalid"]);
            assert!(!compare(git,root).has_commits);
            fs::write(root.join("old\tfile"),"base\n").unwrap();
            fs::write(root.join("conflict"),"base\n").unwrap();
            ok(git,root,&["add","-A"]);ok(git,root,&["commit","-qm","base"]);
            ok(git,root,&["mv","old\tfile","new\nfile"]);
            fs::write(root.join("new\nfile"),"modified\n").unwrap();
            fs::write(root.join("new-file"),"untracked").unwrap();
            assert_eq!(compare(git,root).status.staged_files[0].old_path.as_deref(),Some("old\tfile"));
            ok(git,root,&["stash","push","-qu"]);
            fs::write(root.join("conflict"),"stash two\n").unwrap();
            ok(git,root,&["stash","push","-q"]);
            assert_eq!(ok(git,root,&["stash","list"]).lines().count(),2);
            ok(git,root,&["checkout","--detach","-q","HEAD"]);
            let detached=compare(git,root);
            assert_eq!(detached.status.branch,"HEAD (no branch)");
            assert!(detached.has_stash);
            ok(git,root,&["checkout","-qb","side"]);
            fs::write(root.join("conflict"),"side\n").unwrap();
            ok(git,root,&["commit","-qam","side"]);
            ok(git,root,&["checkout","-q","main"]);
            fs::write(root.join("conflict"),"main\n").unwrap();
            ok(git,root,&["commit","-qam","main"]);
            assert!(!run(git,root,&["merge","--no-edit","side"]).status.success());
            let conflict=compare(git,root);
            assert_eq!(conflict.status.staged_files[0].status,"U");
            assert_eq!(conflict.status.unstaged_files[0].status,"U");
        }
        assert!(!versions.is_empty());
    }

}
