use super::*;
use crate::util::repo_root;

#[test]
fn computes_stable_fingerprint_from_repo() {
    let root = repo_root().unwrap();
    let lock = read_lock(&root).unwrap();
    let fp1 = compute_inputs_fingerprint(&root, &lock).unwrap();
    let fp2 = compute_inputs_fingerprint(&root, &lock).unwrap();
    assert_eq!(fp1.len(), 64);
    assert_eq!(fp1, fp2);
    let tag = release_tag_for(&lock, &fp1);
    assert!(tag.starts_with("native-executors-arm64-"));
}

#[test]
fn locks_burrow_revision_and_manifest_archive() {
    let root = repo_root().unwrap();
    let lock = read_lock(&root).unwrap();
    assert_eq!(
        lock.burrow.repository,
        "https://github.com/RickyTr99/burrow.git"
    );
    assert_eq!(
        lock.burrow.revision,
        "a41d53cb6e45ae5050e0a3b3e2753b5a413a5cce"
    );
    assert_eq!(lock.burrow.binary_name, "libburrow.so");

    assert_eq!(lock.agclio_rt.binary_name, "libagclio_rt.so");
    assert_eq!(lock.agclio_rt.target, "aarch64-unknown-none-softfloat");

    let manifest = ExecutorsManifest {
        schema: 6,
        abi: lock.abi.clone(),
        ndk: lock.ndk.clone(),
        inputs_fingerprint: "f".repeat(64),
        release_tag: "test".to_string(),
        termux_jni_tar_sha256: "t".repeat(64),
        agclio_rt_tar_sha256: "a".repeat(64),
        host_git_tar_sha256: "g".repeat(64),
    };
    assert_eq!(manifest.agclio_rt_tar_sha256, "a".repeat(64));
}

#[test]
fn burrow_verification_rejects_unlocked_source_identity() {
    let root = repo_root().unwrap();
    let lock = read_lock(&root).unwrap();
    let dir = std::env::temp_dir().join(format!("agclio-burrow-test-{}", std::process::id()));
    let _ = fs::remove_dir_all(&dir);
    fs::create_dir_all(&dir).unwrap();
    fs::write(
        dir.join("source.txt"),
        "https://example.invalid/burrow.git\nwrong\n",
    )
    .unwrap();
    let result = verify_burrow_dir(&lock, &dir);
    let _ = fs::remove_dir_all(&dir);
    let error = result.expect_err("unlocked Burrow source must be rejected");
    assert!(error.contains("source.txt"));
}

#[test]
fn formats_source_txt_with_and_without_patches() {
    let plain = format_source_txt("https://example.invalid/repo.git", "abc123", &[]);
    assert_eq!(plain, "https://example.invalid/repo.git\nabc123\n");

    let patched = format_source_txt(
        "https://example.invalid/repo.git",
        "abc123",
        &[
            PatchEntry {
                file: "0001-first.patch".to_string(),
                sha256: "11".repeat(32),
            },
            PatchEntry {
                file: "0002-second.patch".to_string(),
                sha256: "22".repeat(32),
            },
        ],
    );
    assert_eq!(
        patched,
        format!(
            "https://example.invalid/repo.git\nabc123\npatch:0001-first.patch:{}\npatch:0002-second.patch:{}\n",
            "11".repeat(32),
            "22".repeat(32),
        )
    );
}

#[test]
fn apply_locked_patches_validates_and_applies_in_order() {
    let base = std::env::temp_dir().join(format!(
        "agclio-patch-test-{}-{}",
        std::process::id(),
        std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .unwrap()
            .as_nanos()
    ));
    let src_dir = base.join("src");
    let patches_dir = base.join("native/burrow/patches");
    let stage_dir = base.join("stage/patches");
    fs::create_dir_all(&src_dir).unwrap();
    fs::create_dir_all(&patches_dir).unwrap();

    run_cmd(
        Command::new("git").args(["init", "-q"]).arg(&src_dir),
        "git init",
    )
    .unwrap();
    fs::write(src_dir.join("hello.txt"), "hello\n").unwrap();

    let patch_body = "diff --git a/hello.txt b/hello.txt\n--- a/hello.txt\n+++ b/hello.txt\n@@ -1 +1 @@\n-hello\n+patched\n";
    let patch_path = patches_dir.join("0001-hello.patch");
    fs::write(&patch_path, patch_body).unwrap();
    let patch_sha = sha256_file(&patch_path).unwrap();

    // Untracked patch on disk must be rejected when patches list is empty.
    let err = apply_locked_patches(
        &base,
        &src_dir,
        Some("native/burrow/patches"),
        &[],
        &stage_dir,
    )
    .expect_err("untracked patch must fail");
    assert!(err.contains("Untracked patch file"));

    // Wrong sha256 must be rejected.
    let err = apply_locked_patches(
        &base,
        &src_dir,
        Some("native/burrow/patches"),
        &[PatchEntry {
            file: "0001-hello.patch".to_string(),
            sha256: "0".repeat(64),
        }],
        &stage_dir,
    )
    .expect_err("wrong patch sha256 must fail");
    assert!(err.contains("SHA-256 mismatch"));

    // Matching entry applies cleanly and stages the patch file.
    apply_locked_patches(
        &base,
        &src_dir,
        Some("native/burrow/patches"),
        &[PatchEntry {
            file: "0001-hello.patch".to_string(),
            sha256: patch_sha,
        }],
        &stage_dir,
    )
    .unwrap();
    assert_eq!(
        fs::read_to_string(src_dir.join("hello.txt")).unwrap(),
        "patched\n"
    );
    assert_eq!(
        fs::read_to_string(stage_dir.join("0001-hello.patch")).unwrap(),
        patch_body
    );

    let _ = fs::remove_dir_all(&base);
}

#[test]
fn fingerprint_ignores_retired_patches_but_tracks_retained_inputs() {
    let real_root = repo_root().unwrap();
    let lock = read_lock(&real_root).unwrap();

    let fake_root = std::env::temp_dir().join(format!(
        "agclio-fp-test-{}-{}",
        std::process::id(),
        std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .unwrap()
            .as_nanos()
    ));

    let files_to_copy = [
        "native/native-executors-lock.json",
        lock.termux_jni.source.as_str(),
        "native/runtime-core/verify_elf.py",
        "native/xtask/src/executors.rs",
        "native/xtask/src/executors_build.rs",
        "native/xtask/src/executors_agclio_rt.rs",
        "native/xtask/src/executors_host_git.rs",
        "native/host-git/build.sh",
        "native/xtask/src/elf.rs",
        "app/build.gradle.kts",
    ];
    for rel in files_to_copy {
        let dst = fake_root.join(rel);
        fs::create_dir_all(dst.parent().unwrap()).unwrap();
        fs::copy(real_root.join(rel), dst).unwrap();
    }
    for src_file in agclio_rt_source_files(&real_root, &lock).unwrap() {
        let rel = src_file.strip_prefix(&real_root).unwrap();
        let dst = fake_root.join(rel);
        fs::create_dir_all(dst.parent().unwrap()).unwrap();
        fs::copy(&src_file, dst).unwrap();
    }

    let fp_base = compute_inputs_fingerprint(&fake_root, &lock).unwrap();
    assert_eq!(
        fp_base,
        compute_inputs_fingerprint(&fake_root, &lock).unwrap()
    );

    fs::create_dir_all(fake_root.join("native/crest/patches")).unwrap();
    fs::write(
        fake_root.join("native/crest/patches/0001-a.patch"),
        "diff a\n",
    )
    .unwrap();
    let fp_crest = compute_inputs_fingerprint(&fake_root, &lock).unwrap();
    assert_eq!(fp_base, fp_crest);
    assert_eq!(
        fp_crest,
        compute_inputs_fingerprint(&fake_root, &lock).unwrap()
    );

    fs::create_dir_all(fake_root.join("native/burrow/patches")).unwrap();
    fs::write(
        fake_root.join("native/burrow/patches/0001-b.patch"),
        "diff b\n",
    )
    .unwrap();
    let fp_both = compute_inputs_fingerprint(&fake_root, &lock).unwrap();
    assert_eq!(fp_crest, fp_both);
    assert_eq!(
        fp_both,
        compute_inputs_fingerprint(&fake_root, &lock).unwrap()
    );

    fs::create_dir_all(fake_root.join("native/host-git/patches")).unwrap();
    fs::write(fake_root.join("native/host-git/patches/0001-retained.patch"), "retained patch\n").unwrap();
    let fp_git = compute_inputs_fingerprint(&fake_root, &lock).unwrap();
    assert_ne!(fp_both, fp_git);

    let recipe = fake_root.join("native/xtask/src/executors_build.rs");
    fs::write(&recipe, "changed executor build recipe\n").unwrap();
    let fp_recipe = compute_inputs_fingerprint(&fake_root, &lock).unwrap();
    assert_ne!(fp_git, fp_recipe);
    assert_eq!(fp_recipe, compute_inputs_fingerprint(&fake_root, &lock).unwrap());

    let _ = fs::remove_dir_all(&fake_root);
}

#[test]
fn locks_android_checkpoint_git_source_and_patch() {
    let root = repo_root().unwrap();
    let lock = read_lock(&root).unwrap();
    let git = &lock.host_git;
    assert_eq!(git.repository, "https://github.com/git/git.git");
    assert_eq!(git.revision, "03b41523c576f26ad34085378717a0c1b287470f");
    assert_eq!(git.binary_name, "libagclio_git.so");
    assert!(git.patches.len() == 1);
    let patch = &git.patches[0];
    let dir = root.join(git.patches_dir.as_ref().unwrap());
    assert_eq!(sha256_file(&dir.join(&patch.file)).unwrap(), patch.sha256);
}
