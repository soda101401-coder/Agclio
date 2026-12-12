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
    pub crest: CrestLock,
    pub termux_jni: TermuxJniLock,
    pub proot: ProotLock,
    pub burrow: BurrowLock,
    pub release_tag_prefix: String,
}

#[derive(Debug, Clone, Deserialize)]
pub struct PatchEntry {
    pub file: String,
    pub sha256: String,
}

#[derive(Debug, Clone, Deserialize)]
pub struct CrestLock {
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

#[derive(Debug, Clone, Deserialize)]
pub struct ProotLock {
    pub profile: String,
    pub source_lock: String,
}

#[derive(Debug, Clone, Deserialize)]
pub struct BurrowLock {
    pub repository: String,
    pub revision: String,
    pub binary_name: String,
    #[serde(default)]
    pub patches_dir: Option<String>,
    #[serde(default)]
    pub patches: Vec<PatchEntry>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct ExecutorsManifest {
    pub schema: u32,
    pub abi: String,
    pub ndk: String,
    pub inputs_fingerprint: String,
    pub release_tag: String,
    pub proot_profile: String,
    pub proot_provenance_sha256: String,
    pub crest_tar_sha256: String,
    pub termux_jni_tar_sha256: String,
    pub proot_tar_sha256: String,
    pub burrow_tar_sha256: String,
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
        root.join(&lock.proot.source_lock),
        root.join("native/proot/talloc-cross-answers.txt"),
        root.join("scripts/build-proot-source.py"),
        root.join("scripts/verify-proot-bundle.py"),
        root.join("scripts/proot_source_identity.py"),
        root.join("native/runtime-core/verify_elf.py"),
        root.join("native/xtask/src/executors.rs"),
        root.join("native/xtask/src/elf.rs"),
    ];

    let patches_dir = root.join("native/proot/patches");
    let mut patch_files: Vec<PathBuf> = fs::read_dir(&patches_dir)
        .map_err(|e| format!("Failed to read {}: {e}", patches_dir.display()))?
        .filter_map(|e| e.ok().map(|e| e.path()))
        .filter(|p| p.extension().and_then(|s| s.to_str()) == Some("patch"))
        .collect();
    patch_files.sort();
    files.extend(patch_files);

    for extra_rel in ["native/crest/patches", "native/burrow/patches"] {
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
    hasher.update(b"agclio-native-executors-v1\n");
    for path in &files {
        let rel = path
            .strip_prefix(root)
            .unwrap_or(path)
            .to_string_lossy();
        let digest = sha256_file(path)?;
        hasher.update(format!("{digest}  {rel}\n").as_bytes());
    }

    // Bind app minSdk so an SDK change invalidates cached PRoot / executors.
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

pub fn verify_proot_dir(
    root: &Path,
    lock: &ExecutorsLock,
    proot_dir: &Path,
    expected_provenance_sha256: &str,
    apk: Option<&Path>,
) -> Result<()> {
    let mut cmd = Command::new("python3");
    cmd.current_dir(root)
        .arg(root.join("scripts/verify-proot-bundle.py"))
        .arg(proot_dir)
        .args(["--profile", &lock.proot.profile])
        .args(["--provenance-sha256", expected_provenance_sha256]);
    if let Some(apk_path) = apk {
        cmd.arg("--apk").arg(apk_path);
    }
    run_cmd(&mut cmd, "verify-proot-bundle.py")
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

fn build_crest(root: &Path, lock: &ExecutorsLock, output_dir: &Path) -> Result<()> {
    let timer = StageTimer::start("build-crest");
    let compiler = env::var("CC")
        .ok()
        .filter(|s| !s.trim().is_empty())
        .unwrap_or_else(|| "aarch64-linux-gnu-gcc".to_string());

    let temp_src = env::temp_dir().join(format!("agclio-crest-src-{}", std::process::id()));
    if temp_src.exists() {
        let _ = fs::remove_dir_all(&temp_src);
    }
    fs::create_dir_all(&temp_src)
        .map_err(|e| format!("Failed to create {}: {e}", temp_src.display()))?;

    let build_res = (|| -> Result<()> {
        run_cmd(
            Command::new("git").args(["init", "-q"]).arg(&temp_src),
            "git init crest",
        )?;
        run_cmd(
            Command::new("git")
                .arg("-C")
                .arg(&temp_src)
                .args(["fetch", "--depth=1", &lock.crest.repository, &lock.crest.revision]),
            "git fetch crest",
        )?;
        run_cmd(
            Command::new("git")
                .arg("-C")
                .arg(&temp_src)
                .args(["checkout", "--detach", "FETCH_HEAD"]),
            "git checkout crest",
        )?;
        let head = capture_cmd(
            Command::new("git")
                .arg("-C")
                .arg(&temp_src)
                .args(["rev-parse", "HEAD"]),
            "git rev-parse crest",
        )?;
        if head.trim() != lock.crest.revision {
            return Err(format!("Crest revision mismatch: {}", head.trim()));
        }

        apply_locked_patches(
            root,
            &temp_src,
            lock.crest.patches_dir.as_deref(),
            &lock.crest.patches,
            &output_dir.join("patches"),
        )?;

        fs::create_dir_all(output_dir)
            .map_err(|e| format!("Failed to create {}: {e}", output_dir.display()))?;
        let obj_dir = output_dir.join("obj");
        if obj_dir.exists() {
            let _ = fs::remove_dir_all(&obj_dir);
        }

        let jobs = available_jobs().to_string();
        run_cmd(
            Command::new("make")
                .arg("-C")
                .arg(&temp_src)
                .arg(format!("CC={compiler}"))
                .arg(format!("BUILD={}", obj_dir.display()))
                .args(["-j", &jobs]),
            "make Crest-Chroot",
        )?;

        let launcher = output_dir
            .join("jniLibs")
            .join(&lock.abi)
            .join(&lock.crest.binary_name);
        install_if_changed(&obj_dir.join("chroot-ng"), &launcher, 0o755)?;
        let _ = fs::remove_dir_all(&obj_dir);

        let assets_crest = output_dir.join("assets/crest");
        fs::create_dir_all(&assets_crest)
            .map_err(|e| format!("Failed to create {}: {e}", assets_crest.display()))?;
        for name in ["LICENSE", "NOTICE"] {
            install_if_changed(&temp_src.join(name), &output_dir.join(name), 0o644)?;
            install_if_changed(&temp_src.join(name), &assets_crest.join(name), 0o644)?;
        }
        let source_txt = format_source_txt(
            &lock.crest.repository,
            &lock.crest.revision,
            &lock.crest.patches,
        );
        fs::write(output_dir.join("source.txt"), &source_txt)
            .map_err(|e| format!("Failed to write crest source.txt: {e}"))?;
        fs::write(assets_crest.join("source.txt"), &source_txt)
            .map_err(|e| format!("Failed to write assets/crest/source.txt: {e}"))?;

        let binary_rel = format!("jniLibs/{}/{}", lock.abi, lock.crest.binary_name);
        let mut sums = String::new();
        for rel in [binary_rel.as_str(), "LICENSE", "NOTICE", "source.txt"] {
            let digest = sha256_file(&output_dir.join(rel))?;
            sums.push_str(&format!("{digest}  {rel}\n"));
        }
        fs::write(output_dir.join("SHA256SUMS"), sums)
            .map_err(|e| format!("Failed to write crest SHA256SUMS: {e}"))?;

        verify_crest_dir(lock, output_dir)?;
        Ok(())
    })();

    let _ = fs::remove_dir_all(&temp_src);
    build_res?;
    timer.finish();
    Ok(())
}

fn build_termux_jni(root: &Path, lock: &ExecutorsLock, ndk_dir: &Path, output_dir: &Path) -> Result<()> {
    let timer = StageTimer::start("build-termux-jni");
    verify_ndk_dir(root, ndk_dir)?;

    let source_c = root.join(&lock.termux_jni.source);
    let actual_sha = sha256_file(&source_c)?;
    if actual_sha != lock.termux_jni.source_sha256 {
        return Err(format!(
            "termux.c SHA-256 mismatch: expected {}, got {actual_sha}",
            lock.termux_jni.source_sha256
        ));
    }

    let llvm_bin = find_ndk_llvm_bin(ndk_dir)?;
    let clang = llvm_bin.join(format!("aarch64-linux-android{}-clang", lock.termux_jni.api));
    if !clang.is_file() {
        return Err(format!("NDK compiler not found: {}", clang.display()));
    }

    let jni_dir = output_dir.join("jniLibs").join(&lock.abi);
    fs::create_dir_all(&jni_dir)
        .map_err(|e| format!("Failed to create {}: {e}", jni_dir.display()))?;
    let target_so = jni_dir.join(&lock.termux_jni.soname);
    let staged = jni_dir.join(format!(".{}.tmp.{}", lock.termux_jni.soname, std::process::id()));

    let res = (|| -> Result<()> {
        run_cmd(
            Command::new(&clang)
                .args([
                    "-shared",
                    "-fPIC",
                    "-O2",
                    "-Wall",
                    "-Wextra",
                    "-Wl,-z,max-page-size=16384",
                    "-Wl,-z,common-page-size=16384",
                    &format!("-Wl,-soname,{}", lock.termux_jni.soname),
                    "-o",
                ])
                .arg(&staged)
                .arg(&source_c),
            "clang libtermux.so",
        )?;

        let strip = llvm_bin.join("llvm-strip");
        if strip.is_file() {
            run_cmd(
                Command::new(&strip).arg("--strip-unneeded").arg(&staged),
                "llvm-strip libtermux.so",
            )?;
        }

        verify_elf_file(&staged, ElfRole::Shared, Some(&lock.termux_jni.soname), None)?;
        install_if_changed(&staged, &target_so, 0o755)?;
        set_unix_mode(&target_so, 0o755)?;
        Ok(())
    })();

    let _ = fs::remove_file(&staged);
    res?;
    timer.finish();
    Ok(())
}

fn build_proot(root: &Path, lock: &ExecutorsLock, ndk_dir: &Path, proot_dir: &Path) -> Result<String> {
    let timer = StageTimer::start("build-proot");
    verify_ndk_dir(root, ndk_dir)?;
    let jobs = available_jobs().to_string();
    run_cmd(
        Command::new("python3")
            .current_dir(root)
            .arg(root.join("scripts/build-proot-source.py"))
            .arg(proot_dir)
            .args(["--profile", &lock.proot.profile])
            .arg("--ndk")
            .arg(ndk_dir)
            .args(["--jobs", &jobs]),
        "build-proot-source.py",
    )?;
    let digest = sha256_file(&proot_dir.join("assets/proot/provenance.json"))?;
    verify_proot_dir(root, lock, proot_dir, &digest, None)?;
    timer.finish();
    Ok(digest)
}

fn build_burrow(root: &Path, lock: &ExecutorsLock, ndk_dir: &Path, burrow_dir: &Path) -> Result<()> {
    let timer = StageTimer::start("build-burrow");
    verify_ndk_dir(root, ndk_dir)?;
    let llvm_bin = find_ndk_llvm_bin(ndk_dir)?;
    let clang = llvm_bin.join("clang");
    if !clang.is_file() {
        return Err(format!("NDK clang not found: {}", clang.display()));
    }

    let temp_src = env::temp_dir().join(format!("agclio-burrow-src-{}", std::process::id()));
    if temp_src.exists() {
        let _ = fs::remove_dir_all(&temp_src);
    }
    fs::create_dir_all(&temp_src)
        .map_err(|e| format!("Failed to create {}: {e}", temp_src.display()))?;

    let build_res = (|| -> Result<()> {
        run_cmd(
            Command::new("git").args(["init", "-q"]).arg(&temp_src),
            "git init burrow",
        )?;
        run_cmd(
            Command::new("git")
                .arg("-C")
                .arg(&temp_src)
                .args(["fetch", "--depth=1", &lock.burrow.repository, &lock.burrow.revision]),
            "git fetch burrow",
        )?;
        run_cmd(
            Command::new("git")
                .arg("-C")
                .arg(&temp_src)
                .args(["checkout", "--detach", "FETCH_HEAD"]),
            "git checkout burrow",
        )?;
        let head = capture_cmd(
            Command::new("git")
                .arg("-C")
                .arg(&temp_src)
                .args(["rev-parse", "HEAD"]),
            "git rev-parse burrow",
        )?;
        if head.trim() != lock.burrow.revision {
            return Err(format!("Burrow revision mismatch: {}", head.trim()));
        }

        apply_locked_patches(
            root,
            &temp_src,
            lock.burrow.patches_dir.as_deref(),
            &lock.burrow.patches,
            &burrow_dir.join("patches"),
        )?;

        fs::create_dir_all(burrow_dir)
            .map_err(|e| format!("Failed to create {}: {e}", burrow_dir.display()))?;
        let obj_dir = burrow_dir.join("obj");
        if obj_dir.exists() {
            let _ = fs::remove_dir_all(&obj_dir);
        }
        fs::create_dir_all(&obj_dir)
            .map_err(|e| format!("Failed to create {}: {e}", obj_dir.display()))?;
        let output = obj_dir.join(&lock.burrow.binary_name);
        let jobs = available_jobs().to_string();
        run_cmd(
            Command::new("make")
                .arg("-C")
                .arg(&temp_src)
                .arg(format!("CC={}", clang.display()))
                .arg("TARGET=aarch64-linux-gnu")
                .arg(format!("OUT={}", output.display()))
                .args(["-j", &jobs]),
            "make Burrow",
        )?;

        let launcher = burrow_dir
            .join("jniLibs")
            .join(&lock.abi)
            .join(&lock.burrow.binary_name);
        install_if_changed(&output, &launcher, 0o755)?;
        let _ = fs::remove_dir_all(&obj_dir);

        let assets_burrow = burrow_dir.join("assets/burrow");
        fs::create_dir_all(&assets_burrow)
            .map_err(|e| format!("Failed to create {}: {e}", assets_burrow.display()))?;
        install_if_changed(&temp_src.join("LICENSE"), &burrow_dir.join("LICENSE"), 0o644)?;
        install_if_changed(&temp_src.join("LICENSE"), &assets_burrow.join("LICENSE"), 0o644)?;
        let source_txt = format_source_txt(
            &lock.burrow.repository,
            &lock.burrow.revision,
            &lock.burrow.patches,
        );
        fs::write(burrow_dir.join("source.txt"), &source_txt)
            .map_err(|e| format!("Failed to write burrow source.txt: {e}"))?;
        fs::write(assets_burrow.join("source.txt"), &source_txt)
            .map_err(|e| format!("Failed to write assets/burrow/source.txt: {e}"))?;

        let binary_rel = format!("jniLibs/{}/{}", lock.abi, lock.burrow.binary_name);
        let mut sums = String::new();
        for rel in [binary_rel.as_str(), "LICENSE", "source.txt"] {
            let digest = sha256_file(&burrow_dir.join(rel))?;
            sums.push_str(&format!("{digest}  {rel}\n"));
        }
        fs::write(burrow_dir.join("SHA256SUMS"), sums)
            .map_err(|e| format!("Failed to write burrow SHA256SUMS: {e}"))?;
        verify_burrow_dir(lock, burrow_dir)?;
        Ok(())
    })();

    let _ = fs::remove_dir_all(&temp_src);
    build_res?;
    timer.finish();
    Ok(())
}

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
                format!("proot_profile={}", lock.proot.profile),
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
    let mut proot_dir: Option<PathBuf> = None;
    let mut ndk_dir: Option<PathBuf> = env::var("ANDROID_NDK_HOME")
        .ok()
        .filter(|s| !s.trim().is_empty())
        .map(PathBuf::from);
    let mut provenance_out: Option<PathBuf> = None;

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
            "--proot-dir" => {
                i += 1;
                proot_dir = Some(PathBuf::from(args.get(i).ok_or("--proot-dir requires a path")?));
            }
            "--ndk" => {
                i += 1;
                ndk_dir = Some(PathBuf::from(args.get(i).ok_or("--ndk requires a path")?));
            }
            "--provenance-out" => {
                i += 1;
                provenance_out = Some(PathBuf::from(args.get(i).ok_or("--provenance-out requires a path")?));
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
        "proot" => {
            let ndk = ndk_dir.ok_or("Set ANDROID_NDK_HOME or pass --ndk")?;
            let proot = proot_dir.ok_or("--proot-dir is required for proot build")?;
            let digest = build_proot(root, &lock, &ndk, &proot)?;
            if let Some(out) = provenance_out {
                fs::write(&out, format!("{digest}  assets/proot/provenance.json\n"))
                    .map_err(|e| format!("Failed to write {}: {e}", out.display()))?;
            }
        }
        "all" => {
            let ndk = ndk_dir.ok_or("Set ANDROID_NDK_HOME or pass --ndk")?;
            let proot = proot_dir.ok_or("--proot-dir is required for full build")?;
            build_crest(root, &lock, &crest_dir)?;
            build_termux_jni(root, &lock, &ndk, &termux_dir)?;
            build_burrow(root, &lock, &ndk, &burrow_dir)?;
            let digest = build_proot(root, &lock, &ndk, &proot)?;
            if let Some(out) = provenance_out {
                fs::write(&out, format!("{digest}  assets/proot/provenance.json\n"))
                    .map_err(|e| format!("Failed to write {}: {e}", out.display()))?;
            }
        }
        other => return Err(format!("Unknown component: {other} (expected all|crest|termux-jni|burrow|proot)")),
    }
    Ok(())
}

fn cmd_verify(root: &Path, args: &[String]) -> Result<()> {
    let mut crest_dir = root.join("app/build/crest");
    let mut termux_dir = root.join("app/build/termux-jni");
    let mut burrow_dir = root.join("app/build/burrow");
    let mut proot_dir: Option<PathBuf> = None;
    let mut proot_sha256: Option<String> = None;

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
            "--proot-dir" => {
                i += 1;
                proot_dir = Some(PathBuf::from(args.get(i).ok_or("--proot-dir requires a path")?));
            }
            "--proot-sha256" => {
                i += 1;
                proot_sha256 = Some(args.get(i).ok_or("--proot-sha256 requires a digest")?.clone());
            }
            other => return Err(format!("Unknown verify option: {other}")),
        }
        i += 1;
    }

    let lock = read_lock(root)?;
    verify_crest_dir(&lock, &crest_dir)?;
    verify_termux_jni_dir(&lock, &termux_dir)?;
    verify_burrow_dir(&lock, &burrow_dir)?;
    if let Some(proot) = proot_dir {
        let digest = match proot_sha256 {
            Some(d) => d,
            None => sha256_file(&proot.join("assets/proot/provenance.json"))?,
        };
        verify_proot_dir(root, &lock, &proot, &digest, None)?;
    }
    println!("[xtask] native-executors verified successfully");
    Ok(())
}

fn cmd_package(root: &Path, args: &[String]) -> Result<()> {
    let mut crest_dir = root.join("app/build/crest");
    let mut termux_dir = root.join("app/build/termux-jni");
    let mut burrow_dir = root.join("app/build/burrow");
    let mut proot_dir: Option<PathBuf> = None;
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
            "--proot-dir" => {
                i += 1;
                proot_dir = Some(PathBuf::from(args.get(i).ok_or("--proot-dir requires a path")?));
            }
            "--out-dir" => {
                i += 1;
                out_dir = Some(PathBuf::from(args.get(i).ok_or("--out-dir requires a path")?));
            }
            other => return Err(format!("Unknown package option: {other}")),
        }
        i += 1;
    }

    let proot_dir = proot_dir.ok_or("--proot-dir is required")?;
    let out_dir = out_dir.ok_or("--out-dir is required")?;
    let lock = read_lock(root)?;
    let fp = compute_inputs_fingerprint(root, &lock)?;
    let tag = release_tag_for(&lock, &fp);

    let proot_digest = sha256_file(&proot_dir.join("assets/proot/provenance.json"))?;
    verify_crest_dir(&lock, &crest_dir)?;
    verify_termux_jni_dir(&lock, &termux_dir)?;
    verify_burrow_dir(&lock, &burrow_dir)?;
    verify_proot_dir(root, &lock, &proot_dir, &proot_digest, None)?;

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

    let proot_parent = proot_dir.parent().ok_or("Invalid proot dir")?;
    let proot_name = proot_dir
        .file_name()
        .and_then(|s| s.to_str())
        .ok_or("Invalid proot dir name")?;
    let proot_tar = out_dir.join("proot.tar.gz");
    tar_gz_dirs(&proot_tar, proot_parent, &[proot_name])?;

    let manifest = ExecutorsManifest {
        schema: 2,
        abi: lock.abi.clone(),
        ndk: lock.ndk.clone(),
        inputs_fingerprint: fp,
        release_tag: tag,
        proot_profile: lock.proot.profile.clone(),
        proot_provenance_sha256: proot_digest.clone(),
        crest_tar_sha256: sha256_file(&crest_tar)?,
        termux_jni_tar_sha256: sha256_file(&termux_tar)?,
        proot_tar_sha256: sha256_file(&proot_tar)?,
        burrow_tar_sha256: sha256_file(&burrow_tar)?,
    };

    let manifest_path = out_dir.join("native-executors-manifest.json");
    let manifest_json = serde_json::to_string_pretty(&manifest)
        .map_err(|e| format!("Failed to serialize manifest: {e}"))?;
    fs::write(&manifest_path, format!("{manifest_json}\n"))
        .map_err(|e| format!("Failed to write {}: {e}", manifest_path.display()))?;
    fs::write(
        out_dir.join("proot-provenance.sha256"),
        format!("{proot_digest}  assets/proot/provenance.json\n"),
    )
    .map_err(|e| format!("Failed to write proot-provenance.sha256: {e}"))?;

    let bundle_tar = out_dir.join("agclio-native-executors-arm64.tar.gz");
    tar_gz_dirs(
        &bundle_tar,
        &out_dir,
        &[
            "crest.tar.gz",
            "termux-jni.tar.gz",
            "proot.tar.gz",
            "burrow.tar.gz",
            "proot-provenance.sha256",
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
    let mut proot_parent_dest: Option<PathBuf> = None;
    let mut write_github_env = false;

    let mut i = 0;
    while i < args.len() {
        match args[i].as_str() {
            "--bundle-dir" => {
                i += 1;
                bundle_dir = Some(PathBuf::from(args.get(i).ok_or("--bundle-dir requires a path")?));
            }
            "--proot-parent" => {
                i += 1;
                proot_parent_dest = Some(PathBuf::from(args.get(i).ok_or("--proot-parent requires a path")?));
            }
            "--github-env" => write_github_env = true,
            other => return Err(format!("Unknown prepare option: {other}")),
        }
        i += 1;
    }

    let bundle_dir = bundle_dir.ok_or("--bundle-dir is required")?;
    let proot_parent_dest = proot_parent_dest.ok_or("--proot-parent is required")?;
    if !proot_parent_dest.is_absolute() {
        return Err("--proot-parent must be an absolute path outside the repo".to_string());
    }

    let timer = StageTimer::start("prepare-native-executors");
    let lock = read_lock(root)?;
    let expected_fp = compute_inputs_fingerprint(root, &lock)?;

    // If individual component archives are not yet unpacked, extract the unified bundle tarball.
    let manifest_path = bundle_dir.join("native-executors-manifest.json");
    let unified_tar = bundle_dir.join("agclio-native-executors-arm64.tar.gz");
    let crest_tar = bundle_dir.join("crest.tar.gz");
    let termux_tar = bundle_dir.join("termux-jni.tar.gz");
    let proot_tar = bundle_dir.join("proot.tar.gz");
    let burrow_tar = bundle_dir.join("burrow.tar.gz");
    if (!manifest_path.is_file() || !crest_tar.is_file() || !termux_tar.is_file() || !proot_tar.is_file() || !burrow_tar.is_file())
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
    if manifest.schema != 2 {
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
    if sha256_file(&proot_tar)? != manifest.proot_tar_sha256 {
        return Err("proot.tar.gz SHA-256 mismatch".to_string());
    }
    if sha256_file(&burrow_tar)? != manifest.burrow_tar_sha256 {
        return Err("burrow.tar.gz SHA-256 mismatch".to_string());
    }

    let app_build = root.join("app/build");
    untar_gz(&crest_tar, &app_build)?;
    untar_gz(&termux_tar, &app_build)?;
    untar_gz(&burrow_tar, &app_build)?;
    untar_gz(&proot_tar, &proot_parent_dest)?;

    let proot_dir = proot_parent_dest.join("agclio-proot-source");
    verify_crest_dir(&lock, &app_build.join("crest"))?;
    verify_termux_jni_dir(&lock, &app_build.join("termux-jni"))?;
    verify_burrow_dir(&lock, &app_build.join("burrow"))?;
    verify_proot_dir(root, &lock, &proot_dir, &manifest.proot_provenance_sha256, None)?;

    if write_github_env {
        let gh_env = env::var("GITHUB_ENV").map_err(|_| "GITHUB_ENV is not set".to_string())?;
        write_github_env_or_output(
            Path::new(&gh_env),
            &[
                format!("AGCLIO_PROOT_DIR={}", proot_dir.display()),
                format!("AGCLIO_PROOT_SHA256={}", manifest.proot_provenance_sha256),
            ],
        )?;
    }

    println!(
        "[xtask] Prepared locked native executors (tag={}, proot={})",
        manifest.release_tag,
        proot_dir.display()
    );
    timer.finish();
    Ok(())
}

#[cfg(test)]
mod tests {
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
        assert_eq!(lock.burrow.repository, "https://github.com/RickyTr99/burrow.git");
        assert_eq!(lock.burrow.revision, "a41d53cb6e45ae5050e0a3b3e2753b5a413a5cce");
        assert_eq!(lock.burrow.binary_name, "libburrow.so");

        let manifest = ExecutorsManifest {
            schema: 2,
            abi: lock.abi.clone(),
            ndk: lock.ndk.clone(),
            inputs_fingerprint: "f".repeat(64),
            release_tag: "test".to_string(),
            proot_profile: lock.proot.profile.clone(),
            proot_provenance_sha256: "p".repeat(64),
            crest_tar_sha256: "c".repeat(64),
            termux_jni_tar_sha256: "t".repeat(64),
            proot_tar_sha256: "r".repeat(64),
            burrow_tar_sha256: "b".repeat(64),
        };
        assert_eq!(manifest.burrow_tar_sha256, "b".repeat(64));
    }

    #[test]
    fn burrow_verification_rejects_unlocked_source_identity() {
        let root = repo_root().unwrap();
        let lock = read_lock(&root).unwrap();
        let dir = std::env::temp_dir().join(format!("agclio-burrow-test-{}", std::process::id()));
        let _ = fs::remove_dir_all(&dir);
        fs::create_dir_all(&dir).unwrap();
        fs::write(dir.join("source.txt"), "https://example.invalid/burrow.git\nwrong\n").unwrap();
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

        run_cmd(Command::new("git").args(["init", "-q"]).arg(&src_dir), "git init").unwrap();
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
        assert_eq!(fs::read_to_string(src_dir.join("hello.txt")).unwrap(), "patched\n");
        assert_eq!(
            fs::read_to_string(stage_dir.join("0001-hello.patch")).unwrap(),
            patch_body
        );

        let _ = fs::remove_dir_all(&base);
    }

    #[test]
    fn fingerprint_hashes_crest_and_burrow_patches_deterministically() {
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
            lock.proot.source_lock.as_str(),
            "native/proot/talloc-cross-answers.txt",
            "scripts/build-proot-source.py",
            "scripts/verify-proot-bundle.py",
            "scripts/proot_source_identity.py",
            "native/runtime-core/verify_elf.py",
            "native/xtask/src/executors.rs",
            "native/xtask/src/elf.rs",
            "app/build.gradle.kts",
        ];
        for rel in files_to_copy {
            let dst = fake_root.join(rel);
            fs::create_dir_all(dst.parent().unwrap()).unwrap();
            fs::copy(real_root.join(rel), dst).unwrap();
        }
        let proot_patches = fake_root.join("native/proot/patches");
        fs::create_dir_all(&proot_patches).unwrap();

        let fp_base = compute_inputs_fingerprint(&fake_root, &lock).unwrap();
        assert_eq!(fp_base, compute_inputs_fingerprint(&fake_root, &lock).unwrap());

        fs::create_dir_all(fake_root.join("native/crest/patches")).unwrap();
        fs::write(fake_root.join("native/crest/patches/0001-a.patch"), "diff a\n").unwrap();
        let fp_crest = compute_inputs_fingerprint(&fake_root, &lock).unwrap();
        assert_ne!(fp_base, fp_crest);
        assert_eq!(fp_crest, compute_inputs_fingerprint(&fake_root, &lock).unwrap());

        fs::create_dir_all(fake_root.join("native/burrow/patches")).unwrap();
        fs::write(fake_root.join("native/burrow/patches/0001-b.patch"), "diff b\n").unwrap();
        let fp_both = compute_inputs_fingerprint(&fake_root, &lock).unwrap();
        assert_ne!(fp_crest, fp_both);
        assert_eq!(fp_both, compute_inputs_fingerprint(&fake_root, &lock).unwrap());

        let _ = fs::remove_dir_all(&fake_root);
    }
}
