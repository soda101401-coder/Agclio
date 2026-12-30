//! Read-only object access to a real ordinary shared checkout. Linked
//! worktrees or replaced object views retain their native guest owner.
use super::{Binding, run_raw_owned};
use std::{collections::BTreeMap, fs, path::{Path, PathBuf}};

fn ordinary_project(root: &Path, input: &Path) -> Option<PathBuf> {
    let root = root.canonicalize().ok()?;
    let project = input.canonicalize().ok()?;
    if !project.starts_with(root) { return None; }
    let git = project.join(".git");
    if !fs::symlink_metadata(&git).ok()?.is_dir() || git.canonicalize().ok()? != git { return None; }
    // A guest gitfile/commondir, replacement refs or non-files ref
    // storage can have a different object view from this physical checkout.
    // Do not rewrite it or treat it as an ordinary repository.
    for entry in ["commondir", "reftable", "refs/replace"] {
        match fs::symlink_metadata(git.join(entry)) {
            Err(e) if e.kind() == std::io::ErrorKind::NotFound => {},
            _ => return None,
        }
    }
    match fs::read_to_string(git.join("packed-refs")) {
        Ok(contents) if contents.lines().any(|line| line.split_whitespace().nth(1)
            .is_some_and(|name| name.starts_with("refs/replace/"))) => return None,
        Ok(_) => {},
        Err(e) if e.kind() == std::io::ErrorKind::NotFound => {},
        Err(_) => return None,
    }
    Some(project)
}

pub(super) async fn object_read(binding: &Binding, dir: &str, args: &[&str]) -> Option<(bool,String,String)> {
    let native = binding.plan.native_read.as_ref()?;
    let project = ordinary_project(&binding.root, Path::new(dir))?;
    // This operation reads a raw committed blob, not a working-tree filter,
    // hook, signing, credential, remote or arbitrary Git subcommand.
    let mut env = native.env.clone();
    env.retain(|key, _| !key.starts_with("GIT_"));
    env.extend(BTreeMap::from([
        ("GIT_CONFIG_NOSYSTEM".to_owned(),"1".to_owned()),
        ("GIT_CONFIG_GLOBAL".to_owned(),"/dev/null".to_owned()),
        ("GIT_OPTIONAL_LOCKS".to_owned(),"0".to_owned()),
        ("GIT_NO_LAZY_FETCH".to_owned(),"1".to_owned()),
        ("GIT_TERMINAL_PROMPT".to_owned(),"0".to_owned()),
        ("LC_ALL".to_owned(),"C".to_owned()),
    ]));
    let mut argv = vec![native.git.clone(), "-C".into(), project.to_str()?.into(),
        "--no-optional-locks".into(), "--literal-pathspecs".into()];
    argv.extend(args.iter().map(|arg| (*arg).to_owned()));
    let work = binding.reserve_work().ok()?;
    let (ok, out, err) = run_raw_owned(binding, argv, b"", 90, 16 * 1024 * 1024, None, work, &native.cwd, &env).await.ok()?;
    // A missing object, legacy alternate or unsupported host format falls back
    // to the exact existing guest reader. Never fall back on a write.
    ok.then(|| (true, String::from_utf8_lossy(&out).into_owned(), String::from_utf8_lossy(&err).into_owned()))
}

#[cfg(test)]
mod tests {
    use super::*;
    use super::super::GitRuntime;
    use axum::{Router, routing::{get,post}};
    use serde_json::{Value,json};
    use std::{os::unix::fs::PermissionsExt, process::Command, sync::Arc, sync::atomic::AtomicU64};
    use tokio::sync::RwLock;

    fn git(dir: &Path, args: &[&str]) -> String {
        let output=Command::new("git").arg("-C").arg(dir).args(args)
            .env("GIT_CONFIG_NOSYSTEM","1").env("GIT_CONFIG_GLOBAL","/dev/null").output().unwrap();
        assert!(output.status.success(), "{}", String::from_utf8_lossy(&output.stderr));
        String::from_utf8(output.stdout).unwrap()
    }

    #[tokio::test]
    async fn native_object_reader_preserves_head_blob_and_linked_owner_at_real_http_route() {
        let temp=tempfile::tempdir().unwrap();
        let root=temp.path().join("projects");
        let repo=root.join("repo");
        let linked=root.join("linked");
        fs::create_dir_all(&repo).unwrap();
        git(&repo,&["init","-q","-b","main"]);
        git(&repo,&["config","user.name","Fixture"]);
        git(&repo,&["config","user.email","fixture@example.invalid"]);
        fs::write(repo.join("text"),"committed\n").unwrap();
        git(&repo,&["add","text"]);
        git(&repo,&["commit","-qm","first"]);
        let first=git(&repo,&["rev-parse","HEAD"]).trim().to_owned();
        git(&repo,&["worktree","add","-qb","isolated",linked.to_str().unwrap()]);
        fs::write(repo.join("text"),"working\n").unwrap();
        assert_eq!(ordinary_project(&root,&repo),Some(repo.clone()));
        assert!(ordinary_project(&root,&linked).is_none());

        // Use the real Git client through the Runtime Core stdio handshake; only
        // the Android execution binary is substituted in this Linux test.
        let core=temp.path().join("runtime-core");
        fs::write(&core,r#"#!/usr/bin/python3
import json, os, struct, sys
print("AGCLIO/1", sys.argv[2], sys.argv[3], flush=True)
def read_n(n):
    buf = b''
    while len(buf) < n:
        piece = os.read(0, n-len(buf))
        if not piece: raise EOFError()
        buf += piece
    return buf
plan = json.loads(read_n(struct.unpack(">I", read_n(4))[0]))
os.execve(plan["argv"][0], plan["argv"], plan["env"])
"#).unwrap();
        fs::set_permissions(&core,fs::Permissions::from_mode(0o700)).unwrap();
        let actual_git=Command::new("sh").args(["-c","command -v git"]).output().unwrap();
        let git_bin=String::from_utf8(actual_git.stdout).unwrap().trim().to_owned();
        let host_marker=temp.path().join("host-calls");
        let guest_marker=temp.path().join("guest-calls");
        let make_wrapper=|name:&str,marker:&Path| {
            let path=temp.path().join(name);
            fs::write(&path,format!("#!/bin/sh\nprintf '%s\\n' \"$*\" >> '{}'\nexec '{}' \"$@\"\n",
                marker.display(),git_bin)).unwrap();
            fs::set_permissions(&path,fs::Permissions::from_mode(0o700)).unwrap();
            path
        };
        let host=make_wrapper("host-git",&host_marker);
        let guest=make_wrapper("guest-git",&guest_marker);
        let runtime=GitRuntime { core:Some(core), root:root.clone(), current:Arc::new(RwLock::new(None)),
            host_requests:None,lease_root:None,work:Default::default(),next:Arc::new(AtomicU64::new(1)) };
        let router:Router<()>=Router::new()
            .route("/api/git/commit/content",get(super::super::super::git::git_commit_content))
            .route("/api/git/status",get(super::super::super::git::git_status))
            .route_layer(axum::middleware::from_fn_with_state(runtime.clone(),GitRuntime::route))
            .route("/api/local/git/bind",post(GitRuntime::bind)).with_state(runtime);
        let listener=tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let base=format!("http://{}",listener.local_addr().unwrap());
        let server=tokio::spawn(async move{axum::serve(listener,router).await.unwrap()});
        let client=reqwest::Client::new();
        let plan=json!({"argv":[guest],"cwd":root,"guest_root":root,
            "env":{"PATH":"/usr/bin:/bin","HOME":temp.path(),"LC_ALL":"C","GIT_CONFIG_NOSYSTEM":"1","GIT_CONFIG_GLOBAL":"/dev/null"},
            "native_read":{"git":host,"cwd":root,"env":{"PATH":"/usr/bin:/bin","HOME":temp.path()}}});
        let binding:Value=client.post(format!("{base}/api/local/git/bind")).json(&plan)
            .send().await.unwrap().json().await.unwrap();
        let generation=binding["generation"].as_str().unwrap();
        let read=|path:&Path,hash:&str| client.get(format!("{base}/api/git/commit/content"))
            .header("x-agclio-git-generation",generation)
            .query(&[("project",path.to_str().unwrap()),("hash",hash),("file","text")]);
        for hash in ["HEAD",&first] {
            let receipt:Value=read(&repo,hash).send().await.unwrap().json().await.unwrap();
            assert_eq!(receipt["content"],"committed\n");
        }
        assert!(!guest_marker.exists());
        assert!(fs::read_to_string(&host_marker).unwrap().contains("cat-file blob HEAD:text"));
        let response:Value=read(&linked,"HEAD").send().await.unwrap().json().await.unwrap();
        assert_eq!(response["content"],"committed\n");
        assert!(fs::read_to_string(&guest_marker).unwrap().contains("show --no-ext-diff"));
        let status:Value=client.get(format!("{base}/api/git/status"))
            .header("x-agclio-git-generation",generation).query(&[("project",repo.to_str().unwrap()),("stats","false")])
            .send().await.unwrap().json().await.unwrap();
        assert_eq!(status["branch"],"main");
        assert_eq!(status["unpushedCount"],1);
        assert_eq!(status["unstagedFiles"][0]["path"],"text");
        assert!(fs::read_to_string(&host_marker).unwrap().contains("rev-list --count HEAD --not --remotes"));
        let calls=fs::read_to_string(&guest_marker).unwrap();
        assert_eq!(calls.matches("status --porcelain=v2").count(),1);
        assert!(!calls.contains("rev-parse --is-inside-work-tree"));
        assert!(!calls.contains("stash list"));
        git(&repo,&["commit","-qam","second"]);
        let second=git(&repo,&["rev-parse","HEAD"]).trim().to_owned();
        git(&repo,&["replace",&first,&second]);
        assert!(ordinary_project(&root,&repo).is_none());
        let replaced:Value=read(&repo,&first).send().await.unwrap().json().await.unwrap();
        assert_eq!(replaced["content"],"working\n");
        server.abort();
    }
}
