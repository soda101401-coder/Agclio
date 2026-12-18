use super::*;
#[test]
fn nested_selection_and_legacy_manifest() {
    let temp = tempfile::tempdir().unwrap();
    let home = temp.path().join("home");
    let root = home.join("project");
    let child = root.join("child");
    fs::create_dir_all(&child).unwrap();
    assert!(select(&home, &[home.to_string_lossy().into_owned()]).is_err());
    let chosen = select(&home, &[child.to_string_lossy().into_owned(), root.to_string_lossy().into_owned()]).unwrap();
    assert_eq!(chosen[0].0, root.canonicalize().unwrap());
    assert_eq!(chosen.len(), 2);
    assert!(!existing_member(&root, Path::new("missing")).unwrap());
    assert!(existing_member(&root, Path::new("../project")).is_err());
}

#[test]
fn restore_plan_validates_all_destinations_and_nested_members() {
    let temp = tempfile::tempdir().unwrap();
    let home = temp.path().join("home");
    let stage = temp.path().join("stage");
    fs::create_dir_all(stage.join("projects/root/child")).unwrap();
    let root = home.join("root");
    let child = root.join("child");
    let manifest = |entries: serde_json::Value| {
        fs::write(stage.join(MANIFEST), serde_json::to_vec(&json!({
            "version": 1, "projects": entries
        })).unwrap()).unwrap();
    };
    let valid = json!([
        {"name":"child","original_path":child,"backup_subpath":"projects/root/child"},
        {"name":"root","original_path":root,"backup_subpath":"projects/root"}
    ]);
    manifest(valid.clone());
    let plan = restore_plan(&stage, &home, None, &[], "fixture").unwrap();
    assert_eq!(plan.len(), 2);
    assert_eq!(plan[0].name, "root");
    assert!(!plan[0].covered_by_parent);
    assert!(plan[1].covered_by_parent);
    assert!(!home.exists());

    let mut broken = valid.clone();
    broken[0]["backup_subpath"] = json!("../outside");
    manifest(broken);
    assert!(restore_plan(&stage, &home, None, &[], "fixture").is_err());

    let external = temp.path().join("external");
    manifest(json!([{"name":"root","original_path":external,"backup_subpath":"projects/root"}]));
    assert!(restore_plan(&stage, &home, None, &[], "fixture").is_err());
    assert!(restore_plan(&stage, &home, None, &[external], "fixture").is_ok());

    manifest(valid);
    assert!(restore_plan(&stage, &home, Some(&home), &[], "fixture").is_ok());
}

#[test]
fn bootstrap_archive_keeps_layout_and_default_secret_exclusions() {
    let tmp = tempfile::tempdir().unwrap();
    let prefix = tmp.path().join("usr");
    let home = tmp.path().join("home");
    fs::create_dir_all(prefix.join("bin")).unwrap();
    fs::create_dir_all(home.join(".ssh")).unwrap();
    fs::write(prefix.join("bin/bash"), b"shell").unwrap();
    fs::write(home.join(".ssh/id_ed25519"), b"fixture").unwrap();
    fs::write(home.join("project"), b"project").unwrap();
    let output = tmp.path().join("bootstrap.zip");
    backup_bootstrap(&prefix, &home, &output, false).unwrap();
    let mut archive = zip::ZipArchive::new(File::open(&output).unwrap()).unwrap();
    assert!(archive.by_name("usr/bin/bash").is_ok());
    assert!(archive.by_name("home/project").is_ok());
    assert!(archive.by_name("home/.ssh/id_ed25519").is_err());
    assert!(backup_bootstrap(&prefix, &home, &home.join("nested/out.zip"), false).is_err());
    assert!(!home.join("nested").exists());
    fs::remove_file(prefix.join("bin/bash")).unwrap();
    let broken = tmp.path().join("broken.zip");
    assert!(backup_bootstrap(&prefix, &home, &broken, false).is_err());
    assert!(!broken.exists());
}

#[test]
fn chat_archive_round_trip_preserves_previous_state_on_bad_password() {
    let tmp = tempfile::tempdir().unwrap();
    let home = tmp.path().join("home");
    let data = home.join(".gemini");
    fs::create_dir_all(data.join("antigravity-cli")).unwrap();
    fs::write(data.join("antigravity-cli/state"), b"archived").unwrap();
    let archive = tmp.path().join("chats.zip");
    backup_chats(&home, &archive, Some("fixture-password")).unwrap();
    fs::write(data.join("antigravity-cli/state"), b"current").unwrap();
    assert!(restore_chats(&home, &archive, Some("wrong"), "bad").is_err());
    assert_eq!(fs::read(data.join("antigravity-cli/state")).unwrap(), b"current");
    restore_chats(&home, &archive, Some("fixture-password"), "good").unwrap();
    assert_eq!(fs::read(data.join("antigravity-cli/state")).unwrap(), b"archived");
    assert_eq!(fs::read(home.join(".gemini.bak.good/antigravity-cli/state")).unwrap(), b"current");
}

#[test]
fn restore_retains_backup_and_merges_overwrite() {
    let tmp = tempfile::tempdir().unwrap();
    let home = tmp.path().join("home");
    let work = tmp.path().join("tmp");
    let root = home.join("project");
    fs::create_dir_all(&root).unwrap();
    fs::create_dir(&work).unwrap();
    fs::write(root.join("file"), b"archived").unwrap();
    let archive = tmp.path().join("backup.zip");
    backup(&home, &work, &archive, "full", &[root.to_string_lossy().into_owned()], "fixture").unwrap();
    fs::write(root.join("file"), b"current").unwrap();
    fs::write(root.join("extra"), b"keep").unwrap();
    restore(&home, &work, &archive, "overwrite", None, &[], "overwrite").unwrap();
    assert_eq!(fs::read(root.join("file")).unwrap(), b"archived");
    assert_eq!(fs::read(root.join("extra")).unwrap(), b"keep");
    fs::write(root.join("file"), b"before-backup").unwrap();
    restore(&home, &work, &archive, "bak", None, &[], "bak").unwrap();
    assert_eq!(fs::read(root.join("file")).unwrap(), b"archived");
    assert_eq!(fs::read(home.join("project.bak.bak/file")).unwrap(), b"before-backup");
    assert!(!root.join("extra").exists());
}

#[test]
fn git_mode_keeps_tracked_and_unignored_files_without_cache() {
    let temp = tempfile::tempdir().unwrap();
    let home = temp.path().join("home");
    let root = home.join("repo");
    fs::create_dir_all(root.join("node_modules")).unwrap();
    fs::write(root.join(".gitignore"), b"node_modules/\n").unwrap();
    fs::write(root.join("tracked.txt"), b"tracked").unwrap();
    fs::write(root.join("new.txt"), b"untracked").unwrap();
    fs::write(root.join("node_modules/cache"), b"ignored").unwrap();
    assert!(Command::new("git").current_dir(&root).args(["init", "-q"]).status().unwrap().success());
    assert!(Command::new("git").current_dir(&root).args(["add", "tracked.txt"]).status().unwrap().success());
    let output = temp.path().join("clean.zip");
    backup(&home, temp.path(), &output, "git", &[root.to_string_lossy().into_owned()], "fixture").unwrap();
    let mut zip = zip::ZipArchive::new(File::open(output).unwrap()).unwrap();
    assert!(zip.by_name("projects/proj_1_repo/tracked.txt").is_ok());
    assert!(zip.by_name("projects/proj_1_repo/new.txt").is_ok());
    assert!(zip.by_name("projects/proj_1_repo/.git/HEAD").is_ok());
    assert!(zip.by_name("projects/proj_1_repo/node_modules/cache").is_err());
}

#[test]
fn full_backup_is_readable_by_legacy_zip_reader() {
    let temp = tempfile::tempdir().unwrap();
    let home = temp.path().join("home");
    let root = home.join("project");
    let child = root.join("child");
    fs::create_dir_all(&child).unwrap();
    fs::write(child.join("file.txt"), b"hello").unwrap();
    std::os::unix::fs::symlink("child/file.txt", root.join("link")).unwrap();
    let output = temp.path().join("out.zip");
    backup(&home, temp.path(), &output, "full",
        &[root.to_string_lossy().into_owned(), child.to_string_lossy().into_owned()], "fixture").unwrap();
    let mut archive = zip::ZipArchive::new(File::open(&output).unwrap()).unwrap();
    let manifest: serde_json::Value = serde_json::from_reader(archive.by_name(MANIFEST).unwrap()).unwrap();
    assert_eq!(manifest["version"], 1);
    assert_eq!(manifest["projects"][1]["backup_subpath"], "projects/proj_1_project/child");
    assert_eq!(archive.by_name("projects/proj_1_project/link").unwrap().unix_mode().unwrap() & 0o170000, 0o120000);
    assert!(backup(&home, temp.path(), &output, "full", &[root.to_string_lossy().into_owned()], "fixture").is_err());
}
