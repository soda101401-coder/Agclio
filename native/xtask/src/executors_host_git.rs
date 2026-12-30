//! Android's local checkpoint Git is independent of guest Git/gh and GPLv2.
use super::*;

pub(super) fn build_host_git(root: &Path, lock: &ExecutorsLock, ndk: &Path, output: &Path) -> Result<()> {
    let timer = StageTimer::start("build-host-git");
    verify_ndk_dir(root, ndk)?;
    let llvm = find_ndk_llvm_bin(ndk)?;
    let pin = &lock.host_git;
    let src = env::temp_dir().join(format!("agclio-host-git-src-{}", std::process::id()));
    fs::create_dir(&src).map_err(|e| format!("Create Git source staging: {e}"))?;
    let result = (|| -> Result<()> {
        run_cmd(Command::new("git").args(["init", "-q"]).arg(&src), "git init host Git")?;
        run_cmd(Command::new("git").arg("-C").arg(&src)
            .args(["fetch", "--depth=1", &pin.repository, &pin.revision]), "fetch official Git")?;
        run_cmd(Command::new("git").arg("-C").arg(&src).args(["checkout", "--detach", "FETCH_HEAD"]),
            "checkout locked Git")?;
        let head = capture_cmd(Command::new("git").arg("-C").arg(&src).args(["rev-parse", "HEAD"]), "Git revision")?;
        if head.trim() != pin.revision { return Err("Host Git source revision mismatch".into()); }
        fs::create_dir_all(output).map_err(|e| format!("Create host Git output: {e}"))?;
        // Corresponding source is a separate archive, not embedded code or a
        // second installation. Archive exact upstream source before applying our
        // patch and add the exact real build recipe and patch to the archive.
        let staging = output.join("source-stage");
        fs::create_dir_all(&staging).map_err(|e| format!("Create source archive staging: {e}"))?;
        run_cmd(Command::new("git").arg("-C").arg(&src)
            .args(["archive", "--format=tar.gz", "--prefix=git/", "-o"])
            .arg(staging.join("git-upstream.tar.gz")).arg(&pin.revision), "archive Git source")?;
        apply_locked_patches(root, &src, pin.patches_dir.as_deref(), &pin.patches, &staging.join("patches"))?;
        install_if_changed(&root.join("native/host-git/build.sh"), &staging.join("build.sh"), 0o644)?;
        let license = src.join("COPYING");
        install_if_changed(&license, &staging.join("COPYING"), 0o644)?;
        let source = source_receipt(lock);
        fs::write(staging.join("source.txt"), &source).map_err(|e| format!("Write Git source receipt: {e}"))?;
        tar_gz_dirs(&output.join("host-git-source.tar.gz"), &staging,
            &["git-upstream.tar.gz", "patches", "build.sh", "COPYING", "source.txt"])?;
        fs::remove_dir_all(&staging).map_err(|e| format!("Remove completed source staging: {e}"))?;

        run_cmd(Command::new("sh").arg(root.join("native/host-git/build.sh")).arg(&src).arg(&llvm)
            .arg(available_jobs().to_string()), "build Android local Git")?;
        let binary_rel = format!("jniLibs/{}/{}", lock.abi, pin.binary_name);
        install_if_changed(&src.join("git"), &output.join(&binary_rel), 0o755)?;
        let assets = output.join("assets/host-git");
        fs::create_dir_all(&assets).map_err(|e| format!("Create Git notices: {e}"))?;
        install_if_changed(&license, &output.join("COPYING"), 0o644)?;
        install_if_changed(&license, &assets.join("COPYING"), 0o644)?;
        fs::write(output.join("source.txt"), &source).map_err(|e| format!("Write source receipt: {e}"))?;
        fs::write(assets.join("source.txt"), &source).map_err(|e| format!("Write source asset: {e}"))?;
        let sums = git_sums(lock, output)?;
        fs::write(output.join("SHA256SUMS"), sums).map_err(|e| format!("Write Git SHA256SUMS: {e}"))?;
        verify_host_git_dir(lock, output)
    })();
    let _ = fs::remove_dir_all(&src);
    result?;
    timer.finish();
    Ok(())
}

fn source_receipt(lock: &ExecutorsLock) -> String {
    let pin = &lock.host_git;
    format!("{}corresponding-source: host-git-source.tar.gz (distributed alongside APK)\n",
        format_source_txt(&pin.repository, &pin.revision, &pin.patches))
}

fn git_sums(lock: &ExecutorsLock, dir: &Path) -> Result<String> {
    let binary = format!("jniLibs/{}/{}", lock.abi, lock.host_git.binary_name);
    let mut sums = String::new();
    for rel in [binary.as_str(), "COPYING", "source.txt", "host-git-source.tar.gz"] {
        sums.push_str(&format!("{}  {rel}\n", sha256_file(&dir.join(rel))?));
    }
    Ok(sums)
}

pub fn verify_host_git_dir(lock: &ExecutorsLock, dir: &Path) -> Result<()> {
    let pin = &lock.host_git;
    let expected_source = source_receipt(lock);
    let source = fs::read_to_string(dir.join("source.txt")).map_err(|e| format!("Git source receipt: {e}"))?;
    if source != expected_source { return Err("Host Git source revision mismatch".into()); }
    let binary = dir.join("jniLibs").join(&lock.abi).join(&pin.binary_name);
    crate::elf::verify_host_git_elf(&binary)?;
    let sums = fs::read_to_string(dir.join("SHA256SUMS")).map_err(|e| format!("Git SHA256SUMS: {e}"))?;
    if sums != git_sums(lock, dir)? { return Err("Host Git SHA256SUMS mismatch".into()); }
    for name in ["COPYING", "source.txt"] {
        let expected = fs::read(dir.join(name)).map_err(|e| e.to_string())?;
        let asset = fs::read(dir.join("assets/host-git").join(name)).map_err(|e| e.to_string())?;
        if asset != expected { return Err(format!("Host Git notice mismatch: {name}")); }
    }
    Ok(())
}
