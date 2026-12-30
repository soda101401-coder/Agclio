use super::*;
use std::{fs, os::unix::fs::PermissionsExt};

// Real Git processes via the existing stdio supervisor wire contract. The
// test driver only substitutes the platform-specific supervisor executable.
#[tokio::test]
async fn native_checkpoint_preserves_shadow_tree_across_guest_and_host_commands() {
    let fixture = tempfile::tempdir().unwrap();
    let root = fixture.path();
    let core = root.join("runtime-core");
    fs::write(&core, r#"#!/usr/bin/python3
import json, os, struct, sys
print("AGCLIO/1", sys.argv[2], sys.argv[3], flush=True)
# use unbuffered reads so Git receives any subsequent binary stdin
def read_n(n):
    buf = b''
    while len(buf) < n:
        b = os.read(0, n - len(buf))
        if not b: raise EOFError()
        buf += b
    return buf
plan = json.loads(read_n(struct.unpack(">I", read_n(4))[0]))
os.execve(plan["argv"][0], plan["argv"], plan["env"])
"#).unwrap();
    fs::set_permissions(&core, fs::Permissions::from_mode(0o700)).unwrap();
    let worktree = root.join("project");
    let shadow = root.join("shadow");
    fs::create_dir(&worktree).unwrap();
    fs::create_dir(&shadow).unwrap();
    fs::write(worktree.join("text"), b"before\n").unwrap();
    let git = "/usr/bin/git";
    let cwd = root.to_str().unwrap();
    let plan: GitPlan = serde_json::from_value(json!({
        "argv":["/usr/bin/env"], "cwd":cwd, "guest_root":root,
        "env":{"PATH":"/usr/bin:/bin","HOME":cwd},
        "persistence":{"environment":"termux","home_identity":"123:456","git":git,
            "native":{"git":git,"cwd":cwd,"env":{"PATH":"/usr/bin:/bin","HOME":cwd,"GIT_DIR":"/not-the-shadow"}}}
    })).unwrap();
    let binding=Binding{generation:1,current:Weak::new(),host_requests:None,lease_paths:None,
        work:Default::default(),core,root:root.into(),plan};
    assert!(binding.has_native_checkpoint());
    let mut env=BTreeMap::from([
        ("GIT_CONFIG_NOSYSTEM".to_owned(),"1".to_owned()),
        ("GIT_CONFIG_GLOBAL".to_owned(),"/dev/null".to_owned())
    ]);
    binding.checkpoint_native_raw(shadow.to_str().unwrap(),&["init","--bare","--object-format=sha1","-q"],b"",&env).await.unwrap();
    env.insert("GIT_DIR".into(),shadow.to_str().unwrap().into());
    env.insert("GIT_WORK_TREE".into(),worktree.to_str().unwrap().into());
    env.insert("GIT_INDEX_FILE".into(),root.join("index").to_str().unwrap().into());
    let dir=worktree.to_str().unwrap();
    fn argv<'a>(args:&[&'a str])->Vec<&'a str> {
        ["-c","core.bare=false"].into_iter().chain(args.iter().copied()).collect()
    }
    binding.checkpoint_native_raw(dir,&argv(&["read-tree","--empty"]),b"",&env).await.unwrap();
    assert_eq!(binding.checkpoint_raw(dir,&argv(&["ls-files","-z","--others"]),b"",&env).await.unwrap(),b"text\0");
    binding.checkpoint_native_raw(dir,&argv(&["update-index","--add","-z","--stdin"]),b"text\0",&env).await.unwrap();
    let tree=binding.checkpoint_native_raw(dir,&argv(&["write-tree"]),b"",&env).await.unwrap();
    let tree=std::str::from_utf8(&tree).unwrap().trim();
    assert_eq!(tree.len(),40);
    assert_eq!(binding.checkpoint_raw(dir,&argv(&["show",&format!("{tree}:text")]),b"",&env).await.unwrap(),b"before\n");
    assert_eq!(fs::read(worktree.join("text")).unwrap(),b"before\n");
    assert!(!worktree.join(".git").exists());
}
