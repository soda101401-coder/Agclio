//! Hunk and conflict actions regenerate the patch from the selected native checkout.
//! Client supplies selection/receipt, never raw patch bytes or a command.
use super::*;

fn single_hunk(raw: &str, index: usize) -> Option<String> {
    let lines = raw.split_inclusive('\n').collect::<Vec<_>>();
    let starts = lines.iter().enumerate().filter_map(|(i, l)| l.starts_with("@@ ").then_some(i)).collect::<Vec<_>>();
    let first = *starts.first()?;
    let start = *starts.get(index)?;
    let end = starts.get(index + 1).copied().unwrap_or(lines.len());
    let header = &lines[..first];
    // Git's own diff must describe exactly one file and a textual patch.
    if header.iter().filter(|l| l.starts_with("diff --git ")).count() != 1 ||
        !header.iter().any(|l| l.starts_with("--- ")) || !header.iter().any(|l| l.starts_with("+++ ")) ||
        lines.iter().skip(first).any(|l| l.starts_with("diff --git ")) {
        return None;
    }
    Some(header.iter().chain(&lines[start..end]).copied().collect())
}

fn quote_path(prefix: &str, path: &str) -> String {
    let mut out = String::from("\"");
    for b in prefix.bytes().chain(path.bytes()) {
        match b {
            b'\\' | b'"' => { out.push('\\'); out.push(b as char); }
            32..=126 => out.push(b as char),
            _ => out.push_str(&format!("\\{b:03o}")),
        }
    }
    out.push('"');
    out
}

fn working_text(raw: &str) -> Option<String> {
    let mut out = String::new();
    let mut hunk = false;
    for line in raw.split_inclusive('\n') {
        if line.starts_with("@@ ") { hunk = true; continue }
        if !hunk { continue }
        if let Some(text) = line.strip_prefix('+') { out.push_str(text); }
        else if line.starts_with("\\ No newline at end of file") { if out.ends_with('\n') { out.pop(); } }
        else { return None }
    }
    hunk.then_some(out)
}

fn resolve_markers(text: &str, strategy: &str) -> Option<String> {
    let mut state = 0; // normal, ours, base (diff3/zdiff3), theirs
    let mut blocks = 0;
    let mut out = String::new();
    for line in text.split_inclusive('\n') {
        let marker = line.trim_end_matches(['\r','\n']);
        if marker.starts_with("<<<<<<<") {
            if state != 0 { return None; }
            state = 1; continue;
        }
        if marker.starts_with("|||||||") {
            if state != 1 { return None; }
            state = 2; continue;
        }
        if marker.starts_with("=======") {
            if !matches!(state,1|2) { return None; }
            state = 3; continue;
        }
        if marker.starts_with(">>>>>>>") {
            if state != 3 { return None; }
            blocks += 1; state = 0; continue;
        }
        match state {
            0 => out.push_str(line),
            1 if strategy == "ours" || strategy == "both" => out.push_str(line),
            3 if strategy == "theirs" || strategy == "both" => out.push_str(line),
            _ => (),
        }
    }
    (blocks > 0 && state == 0).then_some(out)
}

fn replacement_patch(path: &str, before: &str, after: &str) -> String {
    let old = quote_path("a/", path);
    let new = quote_path("b/", path);
    let old_count = before.split_inclusive('\n').count();
    let new_count = after.split_inclusive('\n').count();
    let mut patch = format!("diff --git {old} {new}\n--- {old}\n+++ {new}\n@@ -{},{} +{},{} @@\n",
        usize::from(old_count > 0), old_count, usize::from(new_count > 0), new_count);
    for (prefix, text) in [('-',before),('+',after)] {
        for line in text.split_inclusive('\n') {
            patch.push(prefix);
            patch.push_str(line);
            if !line.ends_with('\n') { patch.push_str("\n\\ No newline at end of file\n"); }
        }
    }
    patch
}

fn stale() -> DriverError { DriverError::conflict("Git selection changed; refresh before acting") }

pub(super) async fn run(s:&StateData,ctx:&DriverContext,req:&Request,root:&str,common:&str,head:&str,repo_id:&str)->Result<Value,DriverError>{
    if req.repository_id.as_deref()!=Some(repo_id)||req.expected_head.as_deref()!=Some(head){return Err(stale());}
    verify_head(s,ctx,root,head).await?;
    let file=req.path.as_deref().filter(|v|file_path(v)).ok_or_else(||DriverError::bad_request("Invalid repository-relative file"))?;
    let requested_mode=req.edit_mode.as_deref().ok_or_else(||DriverError::bad_request("Git edit mode required"))?;
    let conflict=s.read(ctx,root,"conflict_entries",json!({"file":file})).await?;
    let is_conflict=!conflict.is_empty();
    let mode=if req.operation=="edit_preview"&&is_conflict {"conflict"} else {requested_mode};
    let diff=if mode=="conflict" {
        if !is_conflict{return Err(stale());}
        s.read(ctx,root,"conflict_diff",json!({"file":file})).await?
    } else {
        if is_conflict{return Err(DriverError::conflict("Resolve merge conflict before selecting hunks"));}
        match mode {
            "working"=>s.read(ctx,root,"hunk_working",json!({"file":file})).await?,
            "staged"=>s.read(ctx,root,"hunk_staged",json!({"file":file})).await?,
            _=>return Err(DriverError::bad_request("Unknown Git edit mode")),
        }
    };
    // Combined diff can omit a line equal to one parent. Include the actual
    // native working-file preview and index entries in the conflict receipt.
    let working=if mode=="conflict"{Some(s.git(ctx,root,"diff_untracked",json!({"file":file})).await?)}else{None};
    let fingerprint=match &working{
        Some((ok,raw))=>hash(&[&conflict,&diff,if *ok {"present"}else{"unavailable"},raw]),
        None=>hash(&[&conflict,&diff]),
    };
    let (actual_root,actual_common)=s.identity(ctx,root).await?;
    if actual_root!=root||actual_common!=common{return Err(stale());}
    verify_head(s,ctx,root,head).await?;
    if req.operation=="edit_preview"{
        return Ok(json!({"success":true,"repoRoot":root,"repositoryId":repo_id,"head":head,
                         "path":file,"mode":mode,"diff":diff,"fingerprint":fingerprint}));
    }
    if req.expected_diff.as_deref()!=Some(&fingerprint){return Err(stale());}
    let action=req.edit_action.as_deref().ok_or_else(||DriverError::bad_request("Git edit action required"))?;
    if mode=="conflict" {
        if !matches!(action,"ours"|"theirs"|"both"){return Err(DriverError::bad_request("Unknown conflict resolution"));}
        // Obtain the exact working file via the existing pinned-parent Git preview.
        // Marker resolution preserves edits outside conflicts. Binary/deleted files
        // retain Git's native ours/theirs behavior instead of inventing text.
        let text=working.as_ref().and_then(|(ok,raw)|if *ok{working_text(raw)}else{None});
        let resolved=text.as_deref().and_then(|v|resolve_markers(v,action));
        match (text,resolved) {
            (Some(original),Some(result))=>{
                let patch=replacement_patch(file,&original,&result);
                s.read(ctx,root,"apply_hunk",json!({"patch":patch,"cached":false,"reverse":false})).await?;
                let (ok,raw)=s.git(ctx,root,"diff_untracked",json!({"file":file})).await?;
                if !ok||working_text(&raw).as_deref()!=Some(result.as_str()){
                    return Err(DriverError::conflict("Resolved file changed; refresh before staging"));
                }
            }
            _ if action=="both"=>return Err(DriverError::conflict("No complete text conflict markers; merge the file manually")),
            _=>{s.read(ctx,root,"checkout_conflict",json!({"file":file,"strategy":action})).await?;}
        }
        s.read(ctx,root,"stage_file",json!({"file":file})).await?;
        if !s.read(ctx,root,"conflict_entries",json!({"file":file})).await?.is_empty(){
            return Err(DriverError::conflict("Conflict resolution not confirmed; refresh before retry"));
        }
    } else {
        let (cached,reverse)=match(mode,action){
            ("working","stage")=>(true,false),("staged","unstage")=>(true,true),
            ("working","discard")=>(false,true),_=>return Err(DriverError::bad_request("Action does not match selected diff")),
        };
        let index=req.hunk_index.ok_or_else(||DriverError::bad_request("Hunk index required"))?;
        let patch=single_hunk(&diff,index).ok_or_else(||DriverError::bad_request("Selected text hunk unavailable"))?;
        s.read(ctx,root,"apply_hunk",json!({"patch":patch,"cached":cached,"reverse":reverse})).await?;
    }
    let (after_root,after_common)=s.identity(ctx,root).await?;
    if after_root!=root||after_common!=common{return Err(DriverError::conflict("Git mutation receipt unavailable; refresh before retry"));}
    verify_head(s,ctx,root,head).await?;
    Ok(json!({"success":true,"repoRoot":root,"repositoryId":repo_id,"head":head,"path":file,"action":action}))
}

#[cfg(test)]
mod tests{
    use super::*;
    #[test]fn split_exact_hunk(){
        let diff="diff --git a/f b/f\n--- a/f\n+++ b/f\n@@ -1 +1 @@\n-a\n+b\n@@ -9 +9 @@\n-x\n+y\n";
        assert_eq!(single_hunk(diff,1).unwrap(),"diff --git a/f b/f\n--- a/f\n+++ b/f\n@@ -9 +9 @@\n-x\n+y\n");
        assert!(single_hunk(diff,2).is_none());
        assert!(single_hunk(&format!("{diff}diff --git a/g b/g\n"),0).is_none());
    }
    #[test]fn marker_resolution(){
        let input="top\r\n<<<<<<< HEAD\r\nours\r\n||||||| base\r\nbase\r\n=======\r\ntheirs\r\n>>>>>>> branch\r\nbottom";
        assert_eq!(resolve_markers(input,"both").as_deref(),Some("top\r\nours\r\ntheirs\r\nbottom"));
        assert_eq!(resolve_markers(input,"ours").as_deref(),Some("top\r\nours\r\nbottom"));
        assert!(resolve_markers("<<<<<<< HEAD\nunfinished","both").is_none());
        assert_eq!(working_text("@@ -0,0 +1,1 @@\n+no newline\n\\ No newline at end of file\n").as_deref(),Some("no newline"));
        assert!(replacement_patch("x y","one\n","two").contains("+++ \"b/x y\"\n"));
    }
    fn git(dir:&std::path::Path,args:&[&str],input:Option<&str>)->(bool,String){
        use std::io::Write;
        let mut cmd=std::process::Command::new("git");
        cmd.current_dir(dir).args(args).env("LC_ALL","C")
            .stdout(std::process::Stdio::piped()).stderr(std::process::Stdio::piped());
        if input.is_some(){cmd.stdin(std::process::Stdio::piped());}
        let mut child=cmd.spawn().unwrap();
        if let Some(data)=input{child.stdin.take().unwrap().write_all(data.as_bytes()).unwrap();}
        let out=child.wait_with_output().unwrap();
        (out.status.success(),String::from_utf8(out.stdout).unwrap())
    }
    #[test]
    fn native_git_selected_hunk_stage_unstage_discard_and_merge() {
        let path=std::env::temp_dir().join(format!("agclio-hunk-{}-{}",std::process::id(),std::time::SystemTime::now().duration_since(std::time::UNIX_EPOCH).unwrap().as_nanos()));
        struct Cleanup(std::path::PathBuf);impl Drop for Cleanup{fn drop(&mut self){let _=std::fs::remove_dir_all(&self.0);}}
        std::fs::create_dir(&path).unwrap();let _cleanup=Cleanup(path.clone());
        for args in [&["init","-q"][..],&["config","user.name","Test"],&["config","user.email","test@example.invalid"],&["config","core.autocrlf","false"]]{assert!(git(&path,args,None).0);}
        let file=path.join("space name");
        let baseline=(1..=35).map(|v|format!("line {v}\n")).collect::<String>().replace("\n","
");
        std::fs::write(&file,&baseline).unwrap();
        assert!(git(&path,&["add","--","space name"],None).0);assert!(git(&path,&["commit","-qm","base"],None).0);
        let changed=baseline.replace("line 2
","first
").replace("line 30
","second
");
        std::fs::write(&file,&changed).unwrap();
        let diff=git(&path,&["diff","--no-ext-diff","--no-textconv","--no-renames","--full-index","--","space name"],None).1;
        let first=single_hunk(&diff,0).unwrap();let second=single_hunk(&diff,1).unwrap();
        assert!(git(&path,&["apply","--cached"],Some(&first)).0);
        let staged=git(&path,&["diff","--cached","--","space name"],None).1;
        assert!(staged.contains("+first"));assert!(!staged.contains("+second"));
        assert!(git(&path,&["apply","--cached","--reverse"],Some(&first)).0);
        assert!(git(&path,&["diff","--cached"],None).1.is_empty());
        assert!(git(&path,&["apply","--reverse"],Some(&second)).0);
        assert_eq!(std::fs::read_to_string(&file).unwrap(),baseline.replace("line 2
","first
"));
        // Reapplying the already-discarded exact hunk fails without touching the first.
        assert!(!git(&path,&["apply","--reverse"],Some(&second)).0);
        // Explicit staged-only commit does not stage the remaining working hunk.
        let staged_only=baseline.replace("line 2
","first
").replace("line 30
","third
");
        std::fs::write(&file,&staged_only).unwrap();
        let diff=git(&path,&["diff","--","space name"],None).1;
        assert!(git(&path,&["apply","--cached"],Some(&single_hunk(&diff,0).unwrap())).0);
        assert!(git(&path,&["commit","-qm","partial commit"],None).0);
        let working=git(&path,&["diff","--","space name"],None).1;
        assert!(working.contains("+third")&&!working.contains("+first"));
        assert!(git(&path,&["diff","--cached"],None).1.is_empty());
        assert!(git(&path,&["restore","--","space name"],None).0);
        let branch=git(&path,&["branch","--show-current"],None).1.trim().to_owned();
        assert!(git(&path,&["checkout","-qb","other"],None).0);
        std::fs::write(&file,"top
theirs
bottom
").unwrap();assert!(git(&path,&["commit","-qam","theirs"],None).0);
        assert!(git(&path,&["checkout","-q",&branch],None).0);
        std::fs::write(&file,"top
ours
bottom
").unwrap();assert!(git(&path,&["commit","-qam","ours"],None).0);
        assert!(!git(&path,&["merge","other"],None).0);
        let raw=git(&path,&["diff","--no-index","--","/dev/null","space name"],None).1;
        let before=working_text(&raw).unwrap();let after=resolve_markers(&before,"both").unwrap();
        assert!(git(&path,&["apply"],Some(&replacement_patch("space name",&before,&after))).0);
        assert!(git(&path,&["add","--","space name"],None).0);
        assert!(git(&path,&["ls-files","--unmerged","-z","--","space name"],None).1.is_empty());
        assert_eq!(std::fs::read_to_string(&file).unwrap(),"top
ours
theirs
bottom
");
    }

}
