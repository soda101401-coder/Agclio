use std::collections::BTreeSet;
use std::env;
use std::fs;
use std::path::{Path, PathBuf};
use std::process::Command;

use crate::elf::{ElfRole, verify_elf_file};
use crate::util::{
    Result, StageTimer, capture_cmd, find_ndk_llvm_bin, install_if_changed,
    read_rust_toolchain_channel, run_cmd, set_unix_mode, sha256_file, tar_gz_dirs, verify_ndk_dir,
};

fn cargo_target_dir(root: &Path, toolchain: Option<&str>) -> Result<(PathBuf, PathBuf)> {
    let mut cmd = Command::new("cargo");
    if let Some(tc) = toolchain {
        cmd.arg(format!("+{tc}"));
    }
    cmd.current_dir(root.join("native"))
        .args(["metadata", "--locked", "--no-deps", "--format-version", "1"]);
    let raw = capture_cmd(&mut cmd, "cargo metadata")?;
    let val: serde_json::Value = serde_json::from_str(&raw)
        .map_err(|e| format!("Invalid cargo metadata JSON: {e}"))?;
    let ws = val
        .get("workspace_root")
        .and_then(|v| v.as_str())
        .map(PathBuf::from)
        .ok_or("Missing workspace_root in cargo metadata")?;
    let target = val
        .get("target_directory")
        .and_then(|v| v.as_str())
        .map(PathBuf::from)
        .ok_or("Missing target_directory in cargo metadata")?;
    Ok((ws, target))
}

fn configure_android_ndk_env(cmd: &mut Command, root: &Path, ndk_dir: &Path) -> Result<()> {
    verify_ndk_dir(root, ndk_dir)?;
    let ndk_bin = find_ndk_llvm_bin(ndk_dir)?;
    let cc = ndk_bin.join("aarch64-linux-android28-clang");
    let cxx = ndk_bin.join("aarch64-linux-android28-clang++");
    let ar = ndk_bin.join("llvm-ar");
    let ranlib = ndk_bin.join("llvm-ranlib");
    for tool in [&cc, &cxx, &ar, &ranlib] {
        if !tool.is_file() {
            return Err(format!("Missing Android NDK tool: {}", tool.display()));
        }
    }
    cmd.env("CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER", &cc)
        .env("CC_aarch64_linux_android", &cc)
        .env("CXX_aarch64_linux_android", &cxx)
        .env("AR_aarch64_linux_android", &ar)
        .env("RANLIB_aarch64_linux_android", &ranlib)
        .env(
            "CARGO_TARGET_AARCH64_LINUX_ANDROID_RUSTFLAGS",
            "-C link-arg=-Wl,-z,max-page-size=16384 -C link-arg=-Wl,--gc-sections -C link-arg=-Wl,--icf=safe -C link-arg=-Wl,--pack-dyn-relocs=android+relr",
        );
    Ok(())
}

pub fn run_rust_android_cmd(root: &Path, args: &[String]) -> Result<()> {
    let mut component = "core".to_string();
    let mut out_dir: Option<PathBuf> = None;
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
            "--out-dir" => {
                i += 1;
                out_dir = Some(PathBuf::from(args.get(i).ok_or("--out-dir requires a path")?));
            }
            "--ndk" => {
                i += 1;
                ndk_dir = Some(PathBuf::from(args.get(i).ok_or("--ndk requires a path")?));
            }
            other => return Err(format!("Unknown rust-android option: {other}")),
        }
        i += 1;
    }

    let components: Vec<&str> = match component.as_str() {
        "core" => vec!["runtime-core", "local-bridge"],
        "runtime-core" => vec!["runtime-core"],
        "local-bridge" => vec!["local-bridge"],
        other => return Err(format!("Unknown native component: {other}")),
    };
    let out_dir = out_dir.ok_or("Usage: cargo xtask rust-android --out-dir <abs-path> [--component core|runtime-core|local-bridge] [--ndk <path>]")?;
    if !out_dir.is_absolute() {
        return Err(format!("--out-dir must be an absolute path: {}", out_dir.display()));
    }
    let ndk_dir = ndk_dir.ok_or("Set ANDROID_NDK_HOME or pass --ndk <path>")?;

    let native_dir = root.join("native");
    if !native_dir.join("Cargo.toml").is_file() || !native_dir.join("Cargo.lock").is_file() {
        return Err("Missing unified Rust workspace under native/".to_string());
    }

    let toolchain = read_rust_toolchain_channel(root)?;
    let (workspace, target_dir) = cargo_target_dir(root, Some(&toolchain))?;
    let canonical_native = fs::canonicalize(&native_dir)
        .map_err(|e| format!("Failed to canonicalize native/: {e}"))?;
    let canonical_ws = fs::canonicalize(&workspace)
        .map_err(|e| format!("Failed to canonicalize workspace: {e}"))?;
    if canonical_ws != canonical_native || !workspace.join("Cargo.lock").is_file() {
        return Err(format!("Unexpected Rust workspace: {}", workspace.display()));
    }

    let target = "aarch64-linux-android";
    let timer = StageTimer::start(format!("rust-android ({component})"));

    let mut cmd = Command::new("cargo");
    cmd.current_dir(&native_dir)
        .arg(format!("+{toolchain}"))
        .args(["build", "--locked", "--release", "--target", target]);
    for item in &components {
        cmd.args(["--package", &format!("agclio-{item}")]);
    }
    configure_android_ndk_env(&mut cmd, root, &ndk_dir)?;

    if let Ok(jobs) = env::var("AGCLIO_NATIVE_JOBS")
        && !jobs.trim().is_empty()
    {
        if jobs.trim().parse::<usize>().ok().filter(|&n| n > 0).is_none() {
            return Err(format!("Invalid AGCLIO_NATIVE_JOBS: {jobs}"));
        }
        cmd.env("CARGO_BUILD_JOBS", jobs.trim());
    }

    if env::var("AGCLIO_USE_SCCACHE").as_deref() == Ok("1")
        && env::var("RUSTC_WRAPPER").map(|v| v.is_empty()).unwrap_or(true)
    {
        let sccache = capture_cmd(Command::new("which").arg("sccache"), "which sccache")?;
        cmd.env("RUSTC_WRAPPER", sccache.trim())
            .env("CARGO_INCREMENTAL", "0");
    }

    println!("[native] {component} target={target} workspace={}", workspace.display());
    run_cmd(&mut cmd, "cargo build aarch64-linux-android")?;

    let jni_dir = out_dir.join("arm64-v8a");
    for item in &components {
        let binary = target_dir.join(target).join("release").join(format!("agclio-{item}"));
        let so_name = format!("libagclio_{}.so", item.replace('-', "_"));
        let output = jni_dir.join(&so_name);
        verify_elf_file(&binary, ElfRole::Pie, None, None)?;
        install_if_changed(&binary, &output, 0o755)?;
        let digest = sha256_file(&output)?;
        println!("{digest}  {}", output.display());
    }

    timer.finish();
    Ok(())
}

pub fn run_rust_test_cmd(root: &Path, args: &[String]) -> Result<()> {
    let mut run_smoke = true;
    for arg in args {
        match arg.as_str() {
            "--no-smoke" => run_smoke = false,
            "--smoke" => run_smoke = true,
            other => return Err(format!("Unknown rust-test option: {other}")),
        }
    }

    let manifest = root.join("native/Cargo.toml");
    let timer = StageTimer::start("rust-test");
    run_cmd(
        Command::new("cargo")
            .current_dir(root)
            .args(["test", "--locked", "--manifest-path"])
            .arg(&manifest)
            .arg("--workspace"),
        "cargo test --workspace",
    )?;
    run_cmd(
        Command::new("cargo")
            .current_dir(root)
            .args(["build", "--locked", "--manifest-path"])
            .arg(&manifest)
            .args(["-p", "agclio-runtime-core", "-p", "agclio-local-bridge"]),
        "cargo build runtime-core & local-bridge",
    )?;

    if run_smoke {
        let (_, target_dir) = cargo_target_dir(root, None)?;
        let runtime_core = target_dir.join("debug/agclio-runtime-core");
        let local_bridge = target_dir.join("debug/agclio-local-bridge");
        run_cmd(
            Command::new("python3")
                .current_dir(root)
                .arg("native/runtime-core/smoke.py")
                .arg(&runtime_core),
            "runtime-core smoke.py",
        )?;
        run_cmd(
            Command::new("python3")
                .current_dir(root)
                .arg("native/local-bridge/smoke.py")
                .arg(&local_bridge)
                .arg(&runtime_core),
            "local-bridge smoke.py",
        )?;
    }

    timer.finish();
    Ok(())
}

pub fn run_rust_validate_cmd(root: &Path, args: &[String]) -> Result<()> {
    let mut ndk_dir: Option<PathBuf> = None;
    let mut i = 0;
    while i < args.len() {
        match args[i].as_str() {
            "--ndk" => {
                i += 1;
                ndk_dir = Some(PathBuf::from(args.get(i).ok_or("--ndk requires a path")?));
            }
            other => return Err(format!("Unknown rust-validate option: {other}")),
        }
        i += 1;
    }

    let timer = StageTimer::start("rust-validate");
    let manifest = root.join("native/Cargo.toml");

    // 1. Check workspace boundary & lockfile
    let raw_meta = capture_cmd(
        Command::new("cargo")
            .current_dir(root)
            .args(["metadata", "--locked", "--manifest-path"])
            .arg(&manifest)
            .args(["--format-version", "1"]),
        "cargo metadata boundary check",
    )?;
    let meta: serde_json::Value = serde_json::from_str(&raw_meta)
        .map_err(|e| format!("Invalid cargo metadata JSON: {e}"))?;
    let members = meta
        .get("workspace_members")
        .and_then(|v| v.as_array())
        .ok_or("Missing workspace_members")?;
    let packages = meta
        .get("packages")
        .and_then(|v| v.as_array())
        .ok_or("Missing packages")?;

    let native_root = fs::canonicalize(root.join("native"))
        .map_err(|e| format!("Failed to canonicalize native/: {e}"))?;
    let metadata_root = meta.get("workspace_root").and_then(|v| v.as_str())
        .ok_or("Missing workspace_root")?;
    let workspace_root = fs::canonicalize(metadata_root)
        .map_err(|e| format!("Failed to canonicalize workspace: {e}"))?;
    if workspace_root != native_root || !native_root.join("Cargo.lock").is_file() {
        return Err(format!("Unexpected Rust workspace: {}", workspace_root.display()));
    }

    // Cargo metadata owns the membership; validate each declared member's identity
    // and location instead of maintaining a second hard-coded package list.
    let member_ids: BTreeSet<&str> = members.iter()
        .map(|member| member.as_str().ok_or("Invalid workspace member ID"))
        .collect::<std::result::Result<_, _>>()?;
    if member_ids.is_empty() || member_ids.len() != members.len() {
        return Err("Missing or duplicate workspace members".to_string());
    }
    let mut verified = BTreeSet::new();
    for pkg in packages {
        let name = pkg.get("name").and_then(|v| v.as_str()).unwrap_or("");
        if name == "agclio-codex-cloud" {
            return Err("Forbidden workspace package agclio-codex-cloud found".to_string());
        }
        if let Some(id) = pkg.get("id").and_then(|v| v.as_str())
            && member_ids.contains(id)
        {
            let path = pkg.get("manifest_path").and_then(|v| v.as_str())
                .ok_or("Missing workspace member manifest_path")?;
            let canonical = fs::canonicalize(path)
                .map_err(|e| format!("Failed to canonicalize member manifest {path}: {e}"))?;
            if name.is_empty() || !canonical.starts_with(&native_root)
                || !canonical.is_file()
                || !pkg.get("source").is_some_and(serde_json::Value::is_null)
                || !verified.insert(id)
            {
                return Err(format!("Invalid local Rust workspace member: {id}"));
            }
        }
    }
    if verified != member_ids {
        return Err("Cargo metadata is missing declared workspace members".to_string());
    }

    // 2. Host check & tests
    run_cmd(
        Command::new("cargo")
            .current_dir(root)
            .args(["check", "--locked", "--manifest-path"])
            .arg(&manifest)
            .args(["--workspace", "--all-targets"]),
        "cargo check --workspace --all-targets",
    )?;
    run_rust_test_cmd(root, &[])?;

    // 3. Optional Android ARM64 check using pinned NDK
    if let Some(ndk) = ndk_dir {
        let mut cmd = Command::new("cargo");
        cmd.current_dir(root)
            .args(["check", "--locked", "--manifest-path"])
            .arg(&manifest)
            .args([
                "-p",
                "agclio-runtime-core",
                "-p",
                "agclio-local-bridge",
                "--all-targets",
                "--target",
                "aarch64-linux-android",
            ]);
        configure_android_ndk_env(&mut cmd, root, &ndk)?;
        run_cmd(&mut cmd, "cargo check aarch64-linux-android")?;
    }

    timer.finish();
    Ok(())
}

pub fn run_linux_server_cmd(root: &Path, args: &[String]) -> Result<()> {
    let mut arch: Option<String> = None;
    let mut out_dir: Option<PathBuf> = None;
    let mut i = 0;
    while i < args.len() {
        match args[i].as_str() {
            "--arch" => {
                i += 1;
                arch = Some(args.get(i).ok_or("--arch requires a value")?.clone());
            }
            "--out-dir" => {
                i += 1;
                out_dir = Some(PathBuf::from(args.get(i).ok_or("--out-dir requires a path")?));
            }
            other => return Err(format!("Unknown linux-server option: {other}")),
        }
        i += 1;
    }

    let arch = arch.ok_or("Usage: cargo xtask linux-server --arch <x86_64|aarch64> --out-dir <dir>")?;
    let out_dir = out_dir.ok_or("--out-dir is required")?;
    let host_arch = capture_cmd(Command::new("uname").arg("-m"), "uname -m")?;
    if host_arch.trim() != arch {
        return Err(format!("Host arch {} does not match --arch {arch}", host_arch.trim()));
    }

    let timer = StageTimer::start(format!("linux-server ({arch})"));
    let manifest = root.join("native/Cargo.toml");

    run_cmd(
        Command::new("cargo")
            .current_dir(root)
            .args(["test", "--locked", "--manifest-path"])
            .arg(&manifest)
            .arg("--workspace"),
        "cargo test --workspace",
    )?;

    run_cmd(
        Command::new("cargo")
            .current_dir(root)
            .args(["build", "--locked", "--release", "--manifest-path"])
            .arg(&manifest)
            .args(["-p", "agclio-runtime-core", "-p", "agclio-local-bridge"]),
        "cargo build --release linux-server",
    )?;

    let (_, target_dir) = cargo_target_dir(root, None)?;
    let bridge = target_dir.join("release/agclio-local-bridge");
    let runtime = target_dir.join("release/agclio-runtime-core");

    run_cmd(
        Command::new("python3")
            .current_dir(root)
            .arg("native/local-bridge/smoke.py")
            .arg(&bridge)
            .arg(&runtime),
        "local-bridge smoke.py (release)",
    )?;

    let stage_dir = out_dir.join(format!("linux-server-{arch}"));
    if stage_dir.exists() {
        fs::remove_dir_all(&stage_dir)
            .map_err(|e| format!("Failed to clean {}: {e}", stage_dir.display()))?;
    }
    fs::create_dir_all(&stage_dir)
        .map_err(|e| format!("Failed to create {}: {e}", stage_dir.display()))?;

    let dst_bridge = stage_dir.join("agclio-local-bridge");
    let dst_runtime = stage_dir.join("agclio-runtime-core");
    fs::copy(&bridge, &dst_bridge).map_err(|e| format!("Failed to copy bridge: {e}"))?;
    fs::copy(&runtime, &dst_runtime).map_err(|e| format!("Failed to copy runtime: {e}"))?;
    set_unix_mode(&dst_bridge, 0o700)?;
    set_unix_mode(&dst_runtime, 0o700)?;

    let rev = capture_cmd(
        Command::new("git").current_dir(root).args(["rev-parse", "HEAD"]),
        "git rev-parse HEAD",
    )?;
    let rev_path = stage_dir.join("SOURCE_REVISION");
    fs::write(&rev_path, format!("{}\n", rev.trim()))
        .map_err(|e| format!("Failed to write SOURCE_REVISION: {e}"))?;

    let sums = format!(
        "{}  agclio-local-bridge\n{}  agclio-runtime-core\n{}  SOURCE_REVISION\n",
        sha256_file(&dst_bridge)?,
        sha256_file(&dst_runtime)?,
        sha256_file(&rev_path)?
    );
    fs::write(stage_dir.join("SHA256SUMS"), sums)
        .map_err(|e| format!("Failed to write SHA256SUMS: {e}"))?;

    let archive = out_dir.join(format!("agclio-linux-{arch}.tar.gz"));
    tar_gz_dirs(
        &archive,
        &stage_dir,
        &["agclio-local-bridge", "agclio-runtime-core", "SOURCE_REVISION", "SHA256SUMS"],
    )?;

    println!("[linux-server] Packaged {}", archive.display());
    timer.finish();
    Ok(())
}
