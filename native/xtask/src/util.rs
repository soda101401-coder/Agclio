use std::env;
use std::fs::{self, File};
use std::io::{self, Read};
use std::path::{Path, PathBuf};
use std::process::Command;
use std::time::Instant;

use flate2::Compression;
use flate2::read::GzDecoder;
use flate2::write::GzEncoder;
use sha2::{Digest, Sha256};

pub type Result<T> = std::result::Result<T, String>;

pub fn repo_root() -> Result<PathBuf> {
    let manifest_dir = PathBuf::from(env!("CARGO_MANIFEST_DIR"));
    manifest_dir
        .parent()
        .and_then(|p| p.parent())
        .map(Path::to_path_buf)
        .ok_or_else(|| format!("Cannot determine repo root from {}", manifest_dir.display()))
}

pub fn read_rust_toolchain_channel(root: &Path) -> Result<String> {
    let content = fs::read_to_string(root.join("rust-toolchain.toml"))
        .map_err(|e| format!("Failed to read rust-toolchain.toml: {e}"))?;
    for line in content.lines() {
        let trimmed = line.trim();
        if let Some(rest) = trimmed.strip_prefix("channel") {
            let rest = rest.trim().strip_prefix('=').unwrap_or("").trim();
            if let Some(val) = rest.strip_prefix('"').and_then(|s| s.strip_suffix('"'))
                && !val.is_empty()
            {
                return Ok(val.to_string());
            }
        }
    }
    Err("Missing channel in rust-toolchain.toml".to_string())
}

pub fn read_pinned_ndk_version(root: &Path) -> Result<String> {
    let path = root.join("native/native-executors-lock.json");
    let text = fs::read_to_string(&path)
        .map_err(|e| format!("Failed to read {}: {e}", path.display()))?;
    let val: serde_json::Value = serde_json::from_str(&text)
        .map_err(|e| format!("Invalid JSON in {}: {e}", path.display()))?;
    val.get("ndk")
        .and_then(|v| v.as_str())
        .map(str::to_string)
        .ok_or_else(|| format!("Missing ndk in {}", path.display()))
}

pub fn verify_ndk_dir(root: &Path, ndk_dir: &Path) -> Result<String> {
    let expected = read_pinned_ndk_version(root)?;
    let props_path = ndk_dir.join("source.properties");
    let props = fs::read_to_string(&props_path)
        .map_err(|e| format!("NDK source.properties missing at {}: {e}", props_path.display()))?;
    let actual = props
        .lines()
        .find_map(|line| {
            let (k, v) = line.split_once('=')?;
            if k.trim() == "Pkg.Revision" {
                Some(v.trim().to_string())
            } else {
                None
            }
        })
        .ok_or_else(|| format!("Missing Pkg.Revision in {}", props_path.display()))?;
    if actual != expected {
        return Err(format!("NDK mismatch: expected {expected}, got {actual}"));
    }
    Ok(expected)
}

pub fn find_ndk_llvm_bin(ndk_dir: &Path) -> Result<PathBuf> {
    let prebuilt = ndk_dir.join("toolchains/llvm/prebuilt");
    let preferred = prebuilt.join("linux-x86_64/bin");
    if preferred.is_dir() {
        return Ok(preferred);
    }
    if let Ok(entries) = fs::read_dir(&prebuilt) {
        for entry in entries.flatten() {
            let bin = entry.path().join("bin");
            if bin.is_dir() {
                return Ok(bin);
            }
        }
    }
    Err(format!("NDK LLVM bin directory not found under {}", ndk_dir.display()))
}

pub fn android_sdk_dir() -> Result<PathBuf> {
    env::var("ANDROID_HOME")
        .or_else(|_| env::var("ANDROID_SDK_ROOT"))
        .ok()
        .filter(|s| !s.trim().is_empty())
        .map(PathBuf::from)
        .ok_or_else(|| "ANDROID_HOME or ANDROID_SDK_ROOT must be set".to_string())
}

pub fn sha256_bytes(data: &[u8]) -> String {
    let mut hasher = Sha256::new();
    hasher.update(data);
    hex::encode(hasher.finalize())
}

pub fn sha256_file(path: &Path) -> Result<String> {
    let mut file = File::open(path)
        .map_err(|e| format!("Failed to open {} for hashing: {e}", path.display()))?;
    let mut hasher = Sha256::new();
    let mut buf = [0u8; 65536];
    loop {
        let n = file
            .read(&mut buf)
            .map_err(|e| format!("Failed to read {}: {e}", path.display()))?;
        if n == 0 {
            break;
        }
        hasher.update(&buf[..n]);
    }
    Ok(hex::encode(hasher.finalize()))
}

/// Copy `src` to `dst` only if content differs (preserves mtime for incremental Gradle builds).
pub fn install_if_changed(src: &Path, dst: &Path, mode: u32) -> Result<bool> {
    if let Some(parent) = dst.parent() {
        fs::create_dir_all(parent)
            .map_err(|e| format!("Failed to create {}: {e}", parent.display()))?;
    }
    let src_bytes = fs::read(src)
        .map_err(|e| format!("Failed to read {}: {e}", src.display()))?;
    let unchanged = fs::read(dst).map(|dst_bytes| dst_bytes == src_bytes).unwrap_or(false);
    if !unchanged {
        fs::write(dst, &src_bytes)
            .map_err(|e| format!("Failed to write {}: {e}", dst.display()))?;
    }
    set_unix_mode(dst, mode)?;
    Ok(!unchanged)
}

#[cfg(unix)]
pub fn set_unix_mode(path: &Path, mode: u32) -> Result<()> {
    use std::os::unix::fs::PermissionsExt;
    fs::set_permissions(path, fs::Permissions::from_mode(mode))
        .map_err(|e| format!("Failed to chmod {:o} {}: {e}", mode, path.display()))
}

#[cfg(not(unix))]
pub fn set_unix_mode(_path: &Path, _mode: u32) -> Result<()> {
    Ok(())
}

pub fn run_cmd(cmd: &mut Command, label: &str) -> Result<()> {
    let status = cmd
        .status()
        .map_err(|e| format!("Failed to start {label}: {e}"))?;
    if !status.success() {
        return Err(format!("{label} failed with status {status}"));
    }
    Ok(())
}

pub fn capture_cmd(cmd: &mut Command, label: &str) -> Result<String> {
    let output = cmd
        .output()
        .map_err(|e| format!("Failed to start {label}: {e}"))?;
    if !output.status.success() {
        let stderr = String::from_utf8_lossy(&output.stderr);
        return Err(format!("{label} failed ({}): {}", output.status, stderr.trim()));
    }
    String::from_utf8(output.stdout)
        .map_err(|e| format!("{label} output is not valid UTF-8: {e}"))
}

pub fn available_jobs() -> usize {
    if let Ok(val) = env::var("AGCLIO_NATIVE_JOBS")
        && let Ok(n) = val.trim().parse::<usize>()
        && n > 0
    {
        return n;
    }
    std::thread::available_parallelism()
        .map(|n| n.get())
        .unwrap_or(2)
}

pub struct StageTimer {
    name: String,
    started: Instant,
}

impl StageTimer {
    pub fn start(name: impl Into<String>) -> Self {
        let name = name.into();
        println!("[xtask] {name} started");
        Self {
            name,
            started: Instant::now(),
        }
    }

    pub fn finish(self) {
        let secs = self.started.elapsed().as_secs();
        println!("[xtask] {} completed in {}s", self.name, secs);
    }
}

pub fn tar_gz_dirs(archive_path: &Path, base_dir: &Path, rel_paths: &[&str]) -> Result<()> {
    if let Some(parent) = archive_path.parent() {
        fs::create_dir_all(parent)
            .map_err(|e| format!("Failed to create {}: {e}", parent.display()))?;
    }
    let file = File::create(archive_path)
        .map_err(|e| format!("Failed to create {}: {e}", archive_path.display()))?;
    let encoder = GzEncoder::new(file, Compression::default());
    let mut builder = tar::Builder::new(encoder);
    for rel in rel_paths {
        let full = base_dir.join(rel);
        if full.is_dir() {
            builder
                .append_dir_all(rel, &full)
                .map_err(|e| format!("Failed to tar directory {}: {e}", full.display()))?;
        } else if full.is_file() {
            builder
                .append_path_with_name(&full, rel)
                .map_err(|e| format!("Failed to tar file {}: {e}", full.display()))?;
        } else {
            return Err(format!("Missing tar input: {}", full.display()));
        }
    }
    let encoder = builder
        .into_inner()
        .map_err(|e| format!("Failed to finalize tar {}: {e}", archive_path.display()))?;
    encoder
        .finish()
        .map_err(|e| format!("Failed to finish gzip {}: {e}", archive_path.display()))?;
    Ok(())
}

pub fn untar_gz(archive_path: &Path, dest_dir: &Path) -> Result<()> {
    fs::create_dir_all(dest_dir)
        .map_err(|e| format!("Failed to create {}: {e}", dest_dir.display()))?;
    let file = File::open(archive_path)
        .map_err(|e| format!("Failed to open {}: {e}", archive_path.display()))?;
    let decoder = GzDecoder::new(file);
    let mut archive = tar::Archive::new(decoder);
    archive
        .unpack(dest_dir)
        .map_err(|e| format!("Failed to extract {} to {}: {e}", archive_path.display(), dest_dir.display()))?;
    Ok(())
}

pub fn is_f2fs(path: &Path) -> bool {
    Command::new("stat")
        .args(["-f", "-c", "%T"])
        .arg(path)
        .output()
        .ok()
        .filter(|o| o.status.success())
        .map(|o| String::from_utf8_lossy(&o.stdout).trim() == "f2fs")
        .unwrap_or(false)
}

pub fn write_github_env_or_output(path: &Path, lines: &[String]) -> Result<()> {
    let mut file = fs::OpenOptions::new()
        .create(true)
        .append(true)
        .open(path)
        .map_err(|e| format!("Failed to open {}: {e}", path.display()))?;
    for line in lines {
        io::Write::write_all(&mut file, line.as_bytes())
            .and_then(|_| io::Write::write_all(&mut file, b"\n"))
            .map_err(|e| format!("Failed to write {}: {e}", path.display()))?;
    }
    Ok(())
}
