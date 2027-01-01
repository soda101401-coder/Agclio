use std::collections::HashSet;
use std::env;
use std::fs;
use std::path::{Path, PathBuf};
use std::process::Command;

use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};

use crate::elf::{ElfRole, verify_elf_file};
use crate::util::{
    Result, StageTimer, available_jobs, capture_cmd, find_ndk_llvm_bin, install_if_changed,
    run_cmd, set_unix_mode, sha256_file, tar_gz_dirs, untar_gz, verify_ndk_dir,
    write_github_env_or_output,
};

#[derive(Debug, Clone, Deserialize)]
pub struct ExecutorsLock {
    pub abi: String,
    pub ndk: String,
    pub crest: SourceBinaryLock,
    pub termux_jni: TermuxJniLock,
    pub burrow: SourceBinaryLock,
    pub agclio_rt: AgclioRtLock,
    pub host_git: SourceBinaryLock,
    pub release_tag_prefix: String,
}

#[derive(Debug, Clone, Deserialize)]
pub struct PatchEntry {
    pub file: String,
    pub sha256: String,
}

#[derive(Debug, Clone, Deserialize)]
pub struct SourceBinaryLock {
    pub repository: String,
    pub revision: String,
    pub binary_name: String,
    #[serde(default)]
    pub patches_dir: Option<String>,
    #[serde(default)]
    pub patches: Vec<PatchEntry>,
}

#[derive(Debug, Clone, Deserialize)]
pub struct TermuxJniLock {
    pub source: String,
    pub source_sha256: String,
    pub api: u32,
    pub soname: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct ExecutorsManifest {
    pub schema: u32,
    pub abi: String,
    pub ndk: String,
    pub inputs_fingerprint: String,
    pub release_tag: String,
    pub crest_tar_sha256: String,
    pub termux_jni_tar_sha256: String,
    pub burrow_tar_sha256: String,
    pub agclio_rt_tar_sha256: String,
    pub host_git_tar_sha256: String,
}

pub fn read_lock(root: &Path) -> Result<ExecutorsLock> {
    let path = root.join("native/native-executors-lock.json");
    let text = fs::read_to_string(&path)
        .map_err(|e| format!("Failed to read {}: {e}", path.display()))?;
    serde_json::from_str(&text)
        .map_err(|e| format!("Invalid JSON in {}: {e}", path.display()))
}

pub fn compute_inputs_fingerprint(root: &Path, lock: &ExecutorsLock) -> Result<String> {
    let mut files: Vec<PathBuf> = vec![
        root.join("native/native-executors-lock.json"),
        root.join(&lock.termux_jni.source),
        root.join("native/runtime-core/verify_elf.py"),
        root.join("native/xtask/src/executors.rs"),
        root.join("native/xtask/src/executors_build.rs"),
        root.join("native/xtask/src/executors_agclio_rt.rs"),
        root.join("native/xtask/src/executors_host_git.rs"),
        root.join("native/host-git/build.sh"),
        root.join("native/xtask/src/elf.rs"),
    ];
    files.extend(agclio_rt_source_files(root, lock)?);

    for extra_rel in ["native/crest/patches", "native/burrow/patches", "native/host-git/patches"] {
        let extra_dir = root.join(extra_rel);
        if extra_dir.is_dir() {
            let mut extra_patches: Vec<PathBuf> = fs::read_dir(&extra_dir)
                .map_err(|e| format!("Failed to read {}: {e}", extra_dir.display()))?
                .filter_map(|e| e.ok().map(|e| e.path()))
                .filter(|p| p.extension().and_then(|s| s.to_str()) == Some("patch"))
                .collect();
            extra_patches.sort();
            files.extend(extra_patches);
        }
    }

    let mut hasher = Sha256::new();
    hasher.update(b"agclio-native-executors-v2\n");
    for path in &files {
        let rel = path
            .strip_prefix(root)
            .unwrap_or(path)
            .to_string_lossy();
        let digest = sha256_file(path)?;
        hasher.update(format!("{digest}  {rel}\n").as_bytes());
    }

    // Bind app minSdk so an SDK change invalidates cached executors.
    let gradle_text = fs::read_to_string(root.join("app/build.gradle.kts"))
        .map_err(|e| format!("Failed to read app/build.gradle.kts: {e}"))?;
    let min_sdk_lines: Vec<&str> = gradle_text
        .lines()
        .map(str::trim)
        .filter(|l| l.starts_with("minSdk") && l.contains('='))
        .collect();
    if min_sdk_lines.is_empty() {
        return Err("Failed to locate minSdk in app/build.gradle.kts".to_string());
    }
    for line in min_sdk_lines {
        hasher.update(format!("gradle:{line}\n").as_bytes());
    }

    Ok(hex::encode(hasher.finalize()))
}

pub fn release_tag_for(lock: &ExecutorsLock, fingerprint: &str) -> String {
    format!("{}{}", lock.release_tag_prefix, &fingerprint[..12])
}

pub fn format_source_txt(repository: &str, revision: &str, patches: &[PatchEntry]) -> String {
    let mut out = format!("{repository}\n{revision}\n");
    for patch in patches {
        out.push_str(&format!("patch:{}:{}\n", patch.file, patch.sha256));
    }
    out
}

pub fn apply_locked_patches(
    root: &Path,
    src_dir: &Path,
    patches_dir: Option<&str>,
    patches: &[PatchEntry],
    stage_patches_dir: &Path,
) -> Result<()> {
    let mut listed = HashSet::new();
    for entry in patches {
        if entry.file.is_empty()
            || entry.file.contains('/')
            || entry.file.contains('\\')
            || entry.file == "."
            || entry.file == ".."
        {
            return Err(format!("Invalid locked patch filename: {:?}", entry.file));
        }
        if !listed.insert(entry.file.as_str()) {
            return Err(format!("Duplicate locked patch entry: {}", entry.file));
        }
    }

    let Some(dir_rel) = patches_dir else {
        if !patches.is_empty() {
            return Err("Locked patches specified but patches_dir is not set".to_string());
        }
        return Ok(());
    };

    let dir_path = root.join(dir_rel);
    if dir_path.is_dir() {
        let mut on_disk: Vec<String> = fs::read_dir(&dir_path)
            .map_err(|e| format!("Failed to read {}: {e}", dir_path.display()))?
            .filter_map(|e| e.ok().map(|e| e.path()))
            .filter(|p| p.extension().and_then(|s| s.to_str()) == Some("patch"))
            .filter_map(|p| p.file_name().and_then(|s| s.to_str()).map(str::to_string))
            .collect();
        on_disk.sort();
        for name in on_disk {
            if !listed.contains(name.as_str()) {
                return Err(format!(
                    "Untracked patch file in {}: {name}",
                    dir_path.display()
                ));
            }
        }
    } else if !patches.is_empty() {
        return Err(format!(
            "Patches directory does not exist: {}",
            dir_path.display()
        ));
    }

    if patches.is_empty() {
        return Ok(());
    }

    fs::create_dir_all(stage_patches_dir)
        .map_err(|e| format!("Failed to create {}: {e}", stage_patches_dir.display()))?;

    for entry in patches {
        let patch_path = dir_path.join(&entry.file);
        if !patch_path.is_file() {
            return Err(format!("Missing locked patch file: {}", patch_path.display()));
        }
        let actual_sha = sha256_file(&patch_path)?;
        if actual_sha != entry.sha256 {
            return Err(format!(
                "Patch SHA-256 mismatch for {}: expected {}, got {actual_sha}",
                entry.file, entry.sha256
            ));
        }
        let staged_patch = stage_patches_dir.join(&entry.file);
        fs::copy(&patch_path, &staged_patch).map_err(|e| {
            format!(
                "Failed to stage patch {} to {}: {e}",
                patch_path.display(),
                staged_patch.display()
            )
        })?;
        run_cmd(
            Command::new("git")
                .arg("-C")
                .arg(src_dir)
                .args(["apply", "--check"])
                .arg(&patch_path),
            &format!("git apply --check {}", entry.file),
        )?;
        run_cmd(
            Command::new("git")
                .arg("-C")
                .arg(src_dir)
                .arg("apply")
                .arg(&patch_path),
            &format!("git apply {}", entry.file),
        )?;
    }

    Ok(())
}

pub fn verify_crest_dir(lock: &ExecutorsLock, crest_dir: &Path) -> Result<()> {
    let expected_source = format_source_txt(
        &lock.crest.repository,
        &lock.crest.revision,
        &lock.crest.patches,
    );
    let actual_source = fs::read_to_string(crest_dir.join("source.txt"))
        .map_err(|e| format!("Missing crest source.txt: {e}"))?;
    if actual_source != expected_source {
        return Err("Crest source.txt does not match locked repository/revision".to_string());
    }

    let binary_rel = format!("jniLibs/{}/{}", lock.abi, lock.crest.binary_name);
    let binary_path = crest_dir.join(&binary_rel);
    verify_elf_file(&binary_path, ElfRole::Loader, None, None)?;

    let mut expected_sums = String::new();
    for rel in [binary_rel.as_str(), "LICENSE", "NOTICE", "source.txt"] {
        let digest = sha256_file(&crest_dir.join(rel))?;
        expected_sums.push_str(&format!("{digest}  {rel}\n"));
    }
    let actual_sums = fs::read_to_string(crest_dir.join("SHA256SUMS"))
        .map_err(|e| format!("Missing crest SHA256SUMS: {e}"))?;
    if actual_sums != expected_sums {
        return Err("Crest SHA256SUMS mismatch".to_string());
    }

    for name in ["LICENSE", "NOTICE", "source.txt"] {
        let top = fs::read(crest_dir.join(name))
            .map_err(|e| format!("Missing crest {name}: {e}"))?;
        let asset = fs::read(crest_dir.join("assets/crest").join(name))
            .map_err(|e| format!("Missing crest assets/crest/{name}: {e}"))?;
        if top != asset {
            return Err(format!("Crest asset assets/crest/{name} differs from {name}"));
        }
    }
    Ok(())
}

pub fn verify_termux_jni_dir(lock: &ExecutorsLock, termux_dir: &Path) -> Result<()> {
    let so_path = termux_dir
        .join("jniLibs")
        .join(&lock.abi)
        .join(&lock.termux_jni.soname);
    verify_elf_file(&so_path, ElfRole::Shared, Some(&lock.termux_jni.soname), None)
}

pub fn verify_burrow_dir(lock: &ExecutorsLock, burrow_dir: &Path) -> Result<()> {
    let expected_source = format_source_txt(
        &lock.burrow.repository,
        &lock.burrow.revision,
        &lock.burrow.patches,
    );
    let actual_source = fs::read_to_string(burrow_dir.join("source.txt"))
        .map_err(|e| format!("Missing burrow source.txt: {e}"))?;
    if actual_source != expected_source {
        return Err("Burrow source.txt does not match locked repository/revision".to_string());
    }

    let binary_rel = format!("jniLibs/{}/{}", lock.abi, lock.burrow.binary_name);
    let binary_path = burrow_dir.join(&binary_rel);
    verify_elf_file(&binary_path, ElfRole::Loader, None, None)?;

    let mut expected_sums = String::new();
    for rel in [binary_rel.as_str(), "LICENSE", "source.txt"] {
        let digest = sha256_file(&burrow_dir.join(rel))?;
        expected_sums.push_str(&format!("{digest}  {rel}\n"));
    }
    let actual_sums = fs::read_to_string(burrow_dir.join("SHA256SUMS"))
        .map_err(|e| format!("Missing burrow SHA256SUMS: {e}"))?;
    if actual_sums != expected_sums {
        return Err("Burrow SHA256SUMS mismatch".to_string());
    }

    for name in ["LICENSE", "source.txt"] {
        let top = fs::read(burrow_dir.join(name))
            .map_err(|e| format!("Missing burrow {name}: {e}"))?;
        let asset = fs::read(burrow_dir.join("assets/burrow").join(name))
            .map_err(|e| format!("Missing burrow assets/burrow/{name}: {e}"))?;
        if top != asset {
            return Err(format!("Burrow asset assets/burrow/{name} differs from {name}"));
        }
    }
    Ok(())
}

#[path = "executors_build.rs"]
mod build;
use build::{build_burrow, build_crest, build_termux_jni};
#[path = "executors_agclio_rt.rs"]
mod agclio_rt;
use agclio_rt::{agclio_rt_source_files, build_agclio_rt};
pub use agclio_rt::{AgclioRtLock, verify_agclio_rt_dir};
#[path = "executors_host_git.rs"]
mod host_git;
use host_git::build_host_git;
pub use host_git::verify_host_git_dir;

pub fn run_native_executors_cmd(root: &Path, args: &[String]) -> Result<()> {
    let sub = args.first().map(String::as_str).unwrap_or("");
    let rest = if args.len() > 1 { &args[1..] } else { &[] };
    match sub {
        "fingerprint" => cmd_fingerprint(root, rest),
        "build" => cmd_build(root, rest),
        "verify" => cmd_verify(root, rest),
        "package" => cmd_package(root, rest),
        "prepare" => cmd_prepare(root, rest),
        _ => Err(
            "Usage: cargo xtask native-executors <fingerprint|build|verify|package|prepare> [options]"
                .to_string(),
        ),
    }
}

fn cmd_fingerprint(root: &Path, args: &[String]) -> Result<()> {
    let mut github_output = false;
    for arg in args {
        match arg.as_str() {
            "--github-output" => github_output = true,
            other => return Err(format!("Unknown fingerprint option: {other}")),
        }
    }
    let lock = read_lock(root)?;
    let fp = compute_inputs_fingerprint(root, &lock)?;
    let short_fp = &fp[..12];
    let tag = release_tag_for(&lock, &fp);

    if github_output {
        let out = env::var("GITHUB_OUTPUT").map_err(|_| "GITHUB_OUTPUT is not set".to_string())?;
        write_github_env_or_output(
            Path::new(&out),
            &[
                format!("fingerprint={fp}"),
                format!("short_fingerprint={short_fp}"),
                format!("release_tag={tag}"),
                format!("ndk={}", lock.ndk),
            ],
        )?;
    }

    println!("fingerprint={fp}");
    println!("release_tag={tag}");
    println!("ndk={}", lock.ndk);
    Ok(())
}

fn cmd_build(root: &Path, args: &[String]) -> Result<()> {
    let mut component = "all".to_string();
    let mut crest_dir = root.join("app/build/crest");
    let mut termux_dir = root.join("app/build/termux-jni");
    let mut burrow_dir = root.join("app/build/burrow");
    let mut agclio_rt_dir = root.join("app/build/agclio-rt");
    let mut host_git_dir = root.join("app/build/host-git");
    let mut ndk_dir: Option<PathBuf> = env::var("ANDROID_NDK_HOME")
        .ok()
        .filter(|s| !s.trim().is_empty())
        .map(PathBuf::from);

    let mut i = 0;
    while i < args.len() {
        match args[i].as_str() {
            "--component" => {
                i += 1;
                component = args.get(i).ok_or("--component requires a value")?.clone();
            }
            "--crest-dir" => {
                i += 1;
                crest_dir = PathBuf::from(args.get(i).ok_or("--crest-dir requires a path")?);
            }
            "--termux-dir" => {
                i += 1;
                termux_dir = PathBuf::from(args.get(i).ok_or("--termux-dir requires a path")?);
            }
            "--burrow-dir" => {
                i += 1;
                burrow_dir = PathBuf::from(args.get(i).ok_or("--burrow-dir requires a path")?);
            }
            "--agclio-rt-dir" => {
                i += 1;
                agclio_rt_dir = PathBuf::from(args.get(i).ok_or("--agclio-rt-dir requires a path")?);
            }
            "--host-git-dir" => {
                i += 1;
                host_git_dir = PathBuf::from(args.get(i).ok_or("--host-git-dir requires a path")?);
            }
            "--ndk" => {
                i += 1;
                ndk_dir = Some(PathBuf::from(args.get(i).ok_or("--ndk requires a path")?));
            }
            other => return Err(format!("Unknown build option: {other}")),
        }
        i += 1;
    }

    let lock = read_lock(root)?;
    match component.as_str() {
        "crest" => build_crest(root, &lock, &crest_dir)?,
        "termux-jni" => {
            let ndk = ndk_dir.ok_or("Set ANDROID_NDK_HOME or pass --ndk")?;
            build_termux_jni(root, &lock, &ndk, &termux_dir)?;
        }
        "burrow" => {
            let ndk = ndk_dir.ok_or("Set ANDROID_NDK_HOME or pass --ndk")?;
            build_burrow(root, &lock, &ndk, &burrow_dir)?;
        }
        "agclio-rt" => build_agclio_rt(root, &lock, &agclio_rt_dir)?,
        "host-git" => {
            let ndk = ndk_dir.ok_or("Set ANDROID_NDK_HOME or pass --ndk")?;
            build_host_git(root, &lock, &ndk, &host_git_dir)?;
        }
        "all" => {
            let ndk = ndk_dir.ok_or("Set ANDROID_NDK_HOME or pass --ndk")?;
            build_crest(root, &lock, &crest_dir)?;
            build_termux_jni(root, &lock, &ndk, &termux_dir)?;
            build_burrow(root, &lock, &ndk, &burrow_dir)?;
            build_agclio_rt(root, &lock, &agclio_rt_dir)?;
            build_host_git(root, &lock, &ndk, &host_git_dir)?;
        }
        other => return Err(format!("Unknown component: {other} (expected all|crest|termux-jni|burrow|agclio-rt|host-git)")),
    }
    Ok(())
}

fn cmd_verify(root: &Path, args: &[String]) -> Result<()> {
    let mut crest_dir = root.join("app/build/crest");
    let mut termux_dir = root.join("app/build/termux-jni");
    let mut burrow_dir = root.join("app/build/burrow");
    let mut agclio_rt_dir = root.join("app/build/agclio-rt");
    let mut host_git_dir = root.join("app/build/host-git");

    let mut i = 0;
    while i < args.len() {
        match args[i].as_str() {
            "--crest-dir" => {
                i += 1;
                crest_dir = PathBuf::from(args.get(i).ok_or("--crest-dir requires a path")?);
            }
            "--termux-dir" => {
                i += 1;
                termux_dir = PathBuf::from(args.get(i).ok_or("--termux-dir requires a path")?);
            }
            "--burrow-dir" => {
                i += 1;
                burrow_dir = PathBuf::from(args.get(i).ok_or("--burrow-dir requires a path")?);
            }
            "--agclio-rt-dir" => {
                i += 1;
                agclio_rt_dir = PathBuf::from(args.get(i).ok_or("--agclio-rt-dir requires a path")?);
            }
            "--host-git-dir" => {
                i += 1;
                host_git_dir = PathBuf::from(args.get(i).ok_or("--host-git-dir requires a path")?);
            }
            other => return Err(format!("Unknown verify option: {other}")),
        }
        i += 1;
    }

    let lock = read_lock(root)?;
    verify_crest_dir(&lock, &crest_dir)?;
    verify_termux_jni_dir(&lock, &termux_dir)?;
    verify_burrow_dir(&lock, &burrow_dir)?;
    verify_agclio_rt_dir(root, &lock, &agclio_rt_dir)?;
    verify_host_git_dir(&lock, &host_git_dir)?;
    println!("[xtask] native-executors verified successfully");
    Ok(())
}

fn cmd_package(root: &Path, args: &[String]) -> Result<()> {
    let mut crest_dir = root.join("app/build/crest");
    let mut termux_dir = root.join("app/build/termux-jni");
    let mut burrow_dir = root.join("app/build/burrow");
    let mut agclio_rt_dir = root.join("app/build/agclio-rt");
    let mut host_git_dir = root.join("app/build/host-git");
    let mut out_dir: Option<PathBuf> = None;

    let mut i = 0;
    while i < args.len() {
        match args[i].as_str() {
            "--crest-dir" => {
                i += 1;
                crest_dir = PathBuf::from(args.get(i).ok_or("--crest-dir requires a path")?);
            }
            "--termux-dir" => {
                i += 1;
                termux_dir = PathBuf::from(args.get(i).ok_or("--termux-dir requires a path")?);
            }
            "--burrow-dir" => {
                i += 1;
                burrow_dir = PathBuf::from(args.get(i).ok_or("--burrow-dir requires a path")?);
            }
            "--agclio-rt-dir" => {
                i += 1;
                agclio_rt_dir = PathBuf::from(args.get(i).ok_or("--agclio-rt-dir requires a path")?);
            }
            "--host-git-dir" => {
                i += 1;
                host_git_dir = PathBuf::from(args.get(i).ok_or("--host-git-dir requires a path")?);
            }
            "--out-dir" => {
                i += 1;
                out_dir = Some(PathBuf::from(args.get(i).ok_or("--out-dir requires a path")?));
            }
            other => return Err(format!("Unknown package option: {other}")),
        }
        i += 1;
    }

    let out_dir = out_dir.ok_or("--out-dir is required")?;
    let lock = read_lock(root)?;
    let fp = compute_inputs_fingerprint(root, &lock)?;
    let tag = release_tag_for(&lock, &fp);

    verify_crest_dir(&lock, &crest_dir)?;
    verify_termux_jni_dir(&lock, &termux_dir)?;
    verify_burrow_dir(&lock, &burrow_dir)?;
    verify_agclio_rt_dir(root, &lock, &agclio_rt_dir)?;
    verify_host_git_dir(&lock, &host_git_dir)?;

    fs::create_dir_all(&out_dir)
        .map_err(|e| format!("Failed to create {}: {e}", out_dir.display()))?;

    let crest_parent = crest_dir.parent().ok_or("Invalid crest dir")?;
    let crest_name = crest_dir
        .file_name()
        .and_then(|s| s.to_str())
        .ok_or("Invalid crest dir name")?;
    let crest_tar = out_dir.join("crest.tar.gz");
    tar_gz_dirs(&crest_tar, crest_parent, &[crest_name])?;

    let termux_parent = termux_dir.parent().ok_or("Invalid termux dir")?;
    let termux_name = termux_dir
        .file_name()
        .and_then(|s| s.to_str())
        .ok_or("Invalid termux dir name")?;
    let termux_tar = out_dir.join("termux-jni.tar.gz");
    tar_gz_dirs(&termux_tar, termux_parent, &[termux_name])?;

    let burrow_parent = burrow_dir.parent().ok_or("Invalid burrow dir")?;
    let burrow_name = burrow_dir
        .file_name()
        .and_then(|s| s.to_str())
        .ok_or("Invalid burrow dir name")?;
    let burrow_tar = out_dir.join("burrow.tar.gz");
    tar_gz_dirs(&burrow_tar, burrow_parent, &[burrow_name])?;

    let agclio_rt_parent = agclio_rt_dir.parent().ok_or("Invalid agclio-rt dir")?;
    let agclio_rt_name = agclio_rt_dir.file_name().and_then(|s| s.to_str()).ok_or("Invalid agclio-rt dir name")?;
    let agclio_rt_tar = out_dir.join("agclio-rt.tar.gz");
    tar_gz_dirs(&agclio_rt_tar, agclio_rt_parent, &[agclio_rt_name])?;

    let host_git_parent = host_git_dir.parent().ok_or("Invalid host Git dir")?;
    let host_git_name = host_git_dir.file_name().and_then(|s| s.to_str()).ok_or("Invalid host Git dir name")?;
    let host_git_tar = out_dir.join("host-git.tar.gz");
    tar_gz_dirs(&host_git_tar, host_git_parent, &[host_git_name])?;

    let manifest = ExecutorsManifest {
        schema: 5,
        abi: lock.abi.clone(),
        ndk: lock.ndk.clone(),
        inputs_fingerprint: fp,
        release_tag: tag,
        crest_tar_sha256: sha256_file(&crest_tar)?,
        termux_jni_tar_sha256: sha256_file(&termux_tar)?,
        burrow_tar_sha256: sha256_file(&burrow_tar)?,
        agclio_rt_tar_sha256: sha256_file(&agclio_rt_tar)?,
        host_git_tar_sha256: sha256_file(&host_git_tar)?,
    };

    let manifest_path = out_dir.join("native-executors-manifest.json");
    let manifest_json = serde_json::to_string_pretty(&manifest)
        .map_err(|e| format!("Failed to serialize manifest: {e}"))?;
    fs::write(&manifest_path, format!("{manifest_json}\n"))
        .map_err(|e| format!("Failed to write {}: {e}", manifest_path.display()))?;
    let bundle_tar = out_dir.join("agclio-native-executors-arm64.tar.gz");
    tar_gz_dirs(
        &bundle_tar,
        &out_dir,
        &[
            "crest.tar.gz",
            "termux-jni.tar.gz",
            "burrow.tar.gz",
            "agclio-rt.tar.gz",
            "host-git.tar.gz",
            "native-executors-manifest.json",
        ],
    )?;

    let sums = format!(
        "{}  agclio-native-executors-arm64.tar.gz\n{}  native-executors-manifest.json\n",
        sha256_file(&bundle_tar)?,
        sha256_file(&manifest_path)?
    );
    fs::write(out_dir.join("SHA256SUMS"), sums)
        .map_err(|e| format!("Failed to write SHA256SUMS: {e}"))?;

    println!("[xtask] Packaged native executors bundle: {}", bundle_tar.display());
    Ok(())
}

fn cmd_prepare(root: &Path, args: &[String]) -> Result<()> {
    let mut bundle_dir: Option<PathBuf> = None;

    let mut i = 0;
    while i < args.len() {
        match args[i].as_str() {
            "--bundle-dir" => {
                i += 1;
                bundle_dir = Some(PathBuf::from(args.get(i).ok_or("--bundle-dir requires a path")?));
            }
            other => return Err(format!("Unknown prepare option: {other}")),
        }
        i += 1;
    }

    let bundle_dir = bundle_dir.ok_or("--bundle-dir is required")?;
    let timer = StageTimer::start("prepare-native-executors");
    let lock = read_lock(root)?;
    let expected_fp = compute_inputs_fingerprint(root, &lock)?;

    // If individual component archives are not yet unpacked, extract the unified bundle tarball.
    let manifest_path = bundle_dir.join("native-executors-manifest.json");
    let unified_tar = bundle_dir.join("agclio-native-executors-arm64.tar.gz");
    let crest_tar = bundle_dir.join("crest.tar.gz");
    let termux_tar = bundle_dir.join("termux-jni.tar.gz");
    let burrow_tar = bundle_dir.join("burrow.tar.gz");
    let agclio_rt_tar = bundle_dir.join("agclio-rt.tar.gz");
    let host_git_tar = bundle_dir.join("host-git.tar.gz");
    if (!manifest_path.is_file() || !crest_tar.is_file() || !termux_tar.is_file() || !burrow_tar.is_file() || !agclio_rt_tar.is_file() || !host_git_tar.is_file())
        && unified_tar.is_file()
    {
        untar_gz(&unified_tar, &bundle_dir)?;
    }

    let manifest_text = fs::read_to_string(&manifest_path)
        .map_err(|e| format!("Missing {}: {e}", manifest_path.display()))?;
    let manifest: ExecutorsManifest = serde_json::from_str(&manifest_text)
        .map_err(|e| format!("Invalid manifest JSON: {e}"))?;

    if manifest.inputs_fingerprint != expected_fp {
        return Err(format!(
            "Native executors fingerprint mismatch: bundle has {}, checkout requires {}",
            manifest.inputs_fingerprint, expected_fp
        ));
    }
    if manifest.schema != 5 {
        return Err(format!("Unsupported native executors manifest schema: {}", manifest.schema));
    }
    if manifest.abi != lock.abi || manifest.ndk != lock.ndk {
        return Err("Native executors ABI/NDK mismatch".to_string());
    }

    if sha256_file(&crest_tar)? != manifest.crest_tar_sha256 {
        return Err("crest.tar.gz SHA-256 mismatch".to_string());
    }
    if sha256_file(&termux_tar)? != manifest.termux_jni_tar_sha256 {
        return Err("termux-jni.tar.gz SHA-256 mismatch".to_string());
    }
    if sha256_file(&burrow_tar)? != manifest.burrow_tar_sha256 {
        return Err("burrow.tar.gz SHA-256 mismatch".to_string());
    }
    if sha256_file(&agclio_rt_tar)? != manifest.agclio_rt_tar_sha256 {
        return Err("agclio-rt.tar.gz SHA-256 mismatch".to_string());
    }
    if sha256_file(&host_git_tar)? != manifest.host_git_tar_sha256 {
        return Err("host-git.tar.gz SHA-256 mismatch".to_string());
    }

    let app_build = root.join("app/build");
    untar_gz(&crest_tar, &app_build)?;
    untar_gz(&termux_tar, &app_build)?;
    untar_gz(&burrow_tar, &app_build)?;
    untar_gz(&agclio_rt_tar, &app_build)?;
    untar_gz(&host_git_tar, &app_build)?;

    verify_crest_dir(&lock, &app_build.join("crest"))?;
    verify_termux_jni_dir(&lock, &app_build.join("termux-jni"))?;
    verify_burrow_dir(&lock, &app_build.join("burrow"))?;
    verify_agclio_rt_dir(root, &lock, &app_build.join("agclio-rt"))?;
    verify_host_git_dir(&lock, &app_build.join("host-git"))?;

    println!(
        "[xtask] Prepared locked native executors (tag={})",
        manifest.release_tag,
    );
    timer.finish();
    Ok(())
}

#[cfg(test)]
#[path = "executors_tests.rs"]
mod tests;
