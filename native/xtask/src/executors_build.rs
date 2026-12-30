use super::*;

pub(super) fn build_crest(root: &Path, lock: &ExecutorsLock, output_dir: &Path) -> Result<()> {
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
        // The pinned upstream revision names its Makefile output crest-chroot.
        install_if_changed(&obj_dir.join("crest-chroot"), &launcher, 0o755)?;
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

pub(super) fn build_termux_jni(root: &Path, lock: &ExecutorsLock, ndk_dir: &Path, output_dir: &Path) -> Result<()> {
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
                    "-Wl,--gc-sections",
                    "-Wl,--icf=safe",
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

pub(super) fn build_burrow(root: &Path, lock: &ExecutorsLock, ndk_dir: &Path, burrow_dir: &Path) -> Result<()> {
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

        let strip = llvm_bin.join("llvm-strip");
        if strip.is_file() {
            run_cmd(
                Command::new(&strip).arg("--strip-unneeded").arg(&output),
                "llvm-strip libburrow.so",
            )?;
        }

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
