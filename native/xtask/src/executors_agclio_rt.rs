//! In-tree freestanding AArch64 seccomp-SIGSYS runtime (`agclio-rt`).
use super::*;

#[derive(Debug, Clone, Deserialize)]
pub struct AgclioRtLock {
    pub manifest_path: String,
    pub linker_script: String,
    pub target: String,
    pub binary_name: String,
}

pub(super) fn agclio_rt_source_files(root: &Path, lock: &ExecutorsLock) -> Result<Vec<PathBuf>> {
    let manifest = root.join(&lock.agclio_rt.manifest_path);
    let linker = root.join(&lock.agclio_rt.linker_script);
    let crate_dir = manifest
        .parent()
        .ok_or_else(|| format!("Invalid agclio_rt manifest_path: {}", manifest.display()))?;
    let src_dir = crate_dir.join("src");
    if !src_dir.is_dir() {
        return Err(format!("Missing agclio-rt src directory: {}", src_dir.display()));
    }

    let mut files = vec![manifest, linker];
    collect_rs_files(&src_dir, &mut files)?;
    files.sort();
    Ok(files)
}

fn collect_rs_files(dir: &Path, out: &mut Vec<PathBuf>) -> Result<()> {
    let mut entries: Vec<PathBuf> = fs::read_dir(dir)
        .map_err(|e| format!("Failed to read {}: {e}", dir.display()))?
        .filter_map(|e| e.ok().map(|e| e.path()))
        .collect();
    entries.sort();
    for path in entries {
        if path.is_dir() {
            collect_rs_files(&path, out)?;
        } else if path.extension().and_then(|s| s.to_str()) == Some("rs") {
            out.push(path);
        }
    }
    Ok(())
}

pub(super) fn agclio_rt_source_receipt(root: &Path, lock: &ExecutorsLock) -> Result<String> {
    let mut out = format!(
        "in-tree:{}\ntarget:{}\n",
        lock.agclio_rt.manifest_path, lock.agclio_rt.target
    );
    for path in agclio_rt_source_files(root, lock)? {
        let rel = path
            .strip_prefix(root)
            .unwrap_or(&path)
            .to_string_lossy()
            .replace('\\', "/");
        let digest = sha256_file(&path)?;
        out.push_str(&format!("{digest}  {rel}\n"));
    }
    Ok(out)
}

pub(super) fn build_agclio_rt(root: &Path, lock: &ExecutorsLock, output: &Path) -> Result<()> {
    let timer = StageTimer::start("build-agclio-rt");
    let pin = &lock.agclio_rt;
    let manifest_path = root.join(&pin.manifest_path);
    let linker_script = root.join(&pin.linker_script);
    let crate_dir = manifest_path
        .parent()
        .ok_or_else(|| format!("Invalid agclio_rt manifest_path: {}", manifest_path.display()))?;

    if Command::new("rustup").arg("--version").output().is_ok() {
        run_cmd(
            Command::new("rustup")
                .current_dir(root)
                .args(["target", "add", &pin.target]),
            "rustup target add agclio-rt target",
        )?;
    }

    let rustflags = format!(
        "-C link-arg=-T{} -C link-arg=-z -C link-arg=max-page-size=16384 -C link-arg=-z -C link-arg=common-page-size=16384 -C relocation-model=static",
        linker_script.display()
    );

    run_cmd(
        Command::new("cargo")
            .current_dir(root)
            .env("RUSTFLAGS", &rustflags)
            .args([
                "build",
                "--manifest-path",
                &manifest_path.to_string_lossy(),
                "--release",
                "--target",
                &pin.target,
                "--features",
                "freestanding-aarch64",
                "--bin",
                "agclio-rt",
            ]),
        "cargo build agclio-rt",
    )?;

    let built_elf = crate_dir
        .join("target")
        .join(&pin.target)
        .join("release/agclio-rt");
    let binary_rel = format!("jniLibs/{}/{}", lock.abi, pin.binary_name);
    fs::create_dir_all(output)
        .map_err(|e| format!("Failed to create {}: {e}", output.display()))?;
    install_if_changed(&built_elf, &output.join(&binary_rel), 0o755)?;

    let assets = output.join("assets/agclio-rt");
    fs::create_dir_all(&assets)
        .map_err(|e| format!("Failed to create {}: {e}", assets.display()))?;
    let source = agclio_rt_source_receipt(root, lock)?;
    fs::write(output.join("source.txt"), &source)
        .map_err(|e| format!("Write agclio-rt source.txt: {e}"))?;
    fs::write(assets.join("source.txt"), &source)
        .map_err(|e| format!("Write agclio-rt asset source.txt: {e}"))?;

    let sums = agclio_rt_sums(lock, output)?;
    fs::write(output.join("SHA256SUMS"), sums)
        .map_err(|e| format!("Write agclio-rt SHA256SUMS: {e}"))?;

    verify_agclio_rt_dir(root, lock, output)?;
    timer.finish();
    Ok(())
}

fn agclio_rt_sums(lock: &ExecutorsLock, dir: &Path) -> Result<String> {
    let binary = format!("jniLibs/{}/{}", lock.abi, lock.agclio_rt.binary_name);
    let mut sums = String::new();
    for rel in [binary.as_str(), "source.txt"] {
        sums.push_str(&format!("{}  {rel}\n", sha256_file(&dir.join(rel))?));
    }
    Ok(sums)
}

pub fn verify_agclio_rt_dir(root: &Path, lock: &ExecutorsLock, dir: &Path) -> Result<()> {
    let expected_source = agclio_rt_source_receipt(root, lock)?;
    let actual_source = fs::read_to_string(dir.join("source.txt"))
        .map_err(|e| format!("Missing agclio-rt source.txt: {e}"))?;
    if actual_source != expected_source {
        return Err("agclio-rt source.txt does not match in-tree native/agclio-rt sources".into());
    }

    let binary_rel = format!("jniLibs/{}/{}", lock.abi, lock.agclio_rt.binary_name);
    verify_elf_file(&dir.join(&binary_rel), ElfRole::Loader, None, None)?;

    let actual_sums = fs::read_to_string(dir.join("SHA256SUMS"))
        .map_err(|e| format!("Missing agclio-rt SHA256SUMS: {e}"))?;
    if actual_sums != agclio_rt_sums(lock, dir)? {
        return Err("agclio-rt SHA256SUMS mismatch".into());
    }

    let top = fs::read(dir.join("source.txt")).map_err(|e| e.to_string())?;
    let asset = fs::read(dir.join("assets/agclio-rt/source.txt")).map_err(|e| e.to_string())?;
    if top != asset {
        return Err("agclio-rt asset assets/agclio-rt/source.txt differs from source.txt".into());
    }
    Ok(())
}
