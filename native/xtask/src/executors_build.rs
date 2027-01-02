use super::*;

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
