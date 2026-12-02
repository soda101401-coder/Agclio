use flate2::read::GzDecoder;
use sha2::{Digest, Sha256};
use std::{
    collections::HashSet,
    fs::{self, File, OpenOptions},
    io::{self, Read, Write},
    os::unix::fs::{symlink, PermissionsExt},
    path::{Component, Path, PathBuf},
};
use tar::{Archive, EntryType};
use zip::ZipArchive;

pub const MAX_TOOL_EXPANDED: u64 = 2 << 30;
pub const MAX_ARCHIVE_ENTRIES: usize = 200_000;

/// Normalize a slash-separated relative archive path (equivalent to Go's `path.Clean`).
pub fn clean_slash_path(p: &str) -> String {
    let mut parts: Vec<&str> = Vec::new();
    let is_abs = p.starts_with('/');
    for seg in p.split('/') {
        match seg {
            "" | "." => {}
            ".." => {
                if let Some(&last) = parts.last() {
                    if last != ".." {
                        parts.pop();
                        continue;
                    }
                }
                if !is_abs {
                    parts.push("..");
                }
            }
            other => parts.push(other),
        }
    }
    if is_abs {
        format!("/{}", parts.join("/"))
    } else if parts.is_empty() {
        ".".to_owned()
    } else {
        parts.join("/")
    }
}

pub fn is_safe_rel_path(rel: &str) -> bool {
    if rel.is_empty()
        || rel == "."
        || rel == ".."
        || rel.starts_with("../")
        || rel.starts_with('/')
        || rel.contains('\\')
        || rel == ".agclio-source-sha256"
    {
        return false;
    }
    if clean_slash_path(rel) != rel {
        return false;
    }
    Path::new(rel)
        .components()
        .all(|c| matches!(c, Component::Normal(_)))
}

pub fn write_tool_binary<R: Read>(reader: &mut R, stage: &Path, name: &str) -> io::Result<()> {
    let dir = stage.join("bin");
    fs::create_dir_all(&dir)?;
    let _ = fs::set_permissions(&dir, fs::Permissions::from_mode(0o700));
    write_bounded_executable(reader, &dir.join(name), MAX_TOOL_EXPANDED)
}

pub fn write_bounded_executable<R: Read>(
    reader: &mut R,
    dest: &Path,
    max_bytes: u64,
) -> io::Result<()> {
    let mut out = OpenOptions::new()
        .create_new(true)
        .write(true)
        .open(dest)?;
    fs::set_permissions(dest, fs::Permissions::from_mode(0o700))?;
    let mut limited = reader.take(max_bytes + 1);
    let n = io::copy(&mut limited, &mut out)?;
    out.flush()?;
    drop(out);
    if n == 0 || n > max_bytes {
        let _ = fs::remove_file(dest);
        return Err(io::Error::new(
            io::ErrorKind::InvalidData,
            "invalid executable size",
        ));
    }
    Ok(())
}

/// Extract a `.tar.gz` archive into an empty private stage directory.
/// Defers symlinks until regular files are extracted; rejects escape paths,
/// duplicate entries, and special files.
pub fn unpack_tar_gz(archive: &Path, stage: &Path, prefix: &str) -> io::Result<()> {
    let file = File::open(archive)?;
    let gz = GzDecoder::new(file);
    let mut tar = Archive::new(gz);
    tar.set_preserve_permissions(false);
    tar.set_unpack_xattrs(false);

    let mut links: Vec<(PathBuf, String)> = Vec::new();
    let mut seen: HashSet<String> = HashSet::new();
    let mut total: u64 = 0;

    for (count, entry_res) in tar.entries()?.enumerate() {
        if count >= MAX_ARCHIVE_ENTRIES {
            return Err(io::Error::new(
                io::ErrorKind::InvalidData,
                "archive entry limit",
            ));
        }
        let mut entry = entry_res?;
        let entry_type = entry.header().entry_type();
        let raw_name = entry
            .path()?
            .to_string_lossy()
            .into_owned();
        let mut name = raw_name.trim_end_matches('/').to_owned();
        if let Some(stripped) = name.strip_prefix("./") {
            name = stripped.to_owned();
        }
        if (name == prefix || name == "." || name.is_empty()) && entry_type == EntryType::Directory {
            continue;
        }
        if name.contains('\\') {
            return Err(io::Error::new(
                io::ErrorKind::InvalidData,
                format!("invalid archive path {name:?}"),
            ));
        }
        let rel = if !prefix.is_empty() {
            let expected = format!("{prefix}/");
            match name.strip_prefix(&expected) {
                Some(r) => r.to_owned(),
                None => {
                    return Err(io::Error::new(
                        io::ErrorKind::InvalidData,
                        format!("invalid archive path {name:?}"),
                    ))
                }
            }
        } else {
            name
        };

        if !is_safe_rel_path(&rel) || !seen.insert(rel.clone()) {
            return Err(io::Error::new(
                io::ErrorKind::InvalidData,
                format!("invalid archive entry {rel:?}"),
            ));
        }
        let dest = stage.join(&rel);
        if let Some(parent) = dest.parent() {
            fs::create_dir_all(parent)?;
        }

        match entry_type {
            EntryType::Directory => {
                fs::create_dir_all(&dest)?;
                let _ = fs::set_permissions(&dest, fs::Permissions::from_mode(0o700));
            }
            EntryType::Regular | EntryType::GNUSparse => {
                let size = entry.header().size()?;
                if size > MAX_TOOL_EXPANDED.saturating_sub(total) {
                    return Err(io::Error::new(
                        io::ErrorKind::InvalidData,
                        "expanded archive exceeds limit",
                    ));
                }
                total += size;
                let mode = if entry.header().mode().unwrap_or(0) & 0o111 != 0 {
                    0o700
                } else {
                    0o600
                };
                let mut out = OpenOptions::new()
                    .create_new(true)
                    .write(true)
                    .open(&dest)?;
                fs::set_permissions(&dest, fs::Permissions::from_mode(mode))?;
                let copied = io::copy(&mut entry.by_ref().take(size + 1), &mut out)?;
                out.flush()?;
                if copied != size {
                    return Err(io::Error::new(
                        io::ErrorKind::InvalidData,
                        "archive entry size mismatch",
                    ));
                }
            }
            EntryType::Symlink => {
                let target = entry
                    .link_name()?
                    .ok_or_else(|| {
                        io::Error::new(io::ErrorKind::InvalidData, format!("empty link {rel:?}"))
                    })?
                    .to_string_lossy()
                    .into_owned();
                let rel_dir = Path::new(&rel)
                    .parent()
                    .map(|p| p.to_string_lossy().into_owned())
                    .unwrap_or_default();
                let joined = if rel_dir.is_empty() {
                    target.clone()
                } else {
                    format!("{rel_dir}/{target}")
                };
                let resolved = clean_slash_path(&joined);
                if target.is_empty()
                    || target.starts_with('/')
                    || target.contains('\\')
                    || resolved == ".."
                    || resolved.starts_with("../")
                {
                    return Err(io::Error::new(
                        io::ErrorKind::InvalidData,
                        format!("unsafe link {rel:?}"),
                    ));
                }
                links.push((dest, target));
            }
            _ => {
                return Err(io::Error::new(
                    io::ErrorKind::InvalidData,
                    format!("unsupported entry {rel}"),
                ))
            }
        }
    }

    for (dest, target) in links {
        symlink(&target, &dest)?;
    }
    Ok(())
}

/// Extract a bounded ZIP archive preserving layout under `prefix`, rejecting symlinks and traversal.
pub fn unpack_zip_prefixed(archive: &Path, stage: &Path, prefix: &str) -> io::Result<()> {
    let file = File::open(archive)?;
    let mut zip = ZipArchive::new(file)
        .map_err(|e| io::Error::new(io::ErrorKind::InvalidData, e.to_string()))?;
    if zip.len() > MAX_ARCHIVE_ENTRIES {
        return Err(io::Error::new(
            io::ErrorKind::InvalidData,
            "archive entry limit",
        ));
    }
    let mut seen: HashSet<String> = HashSet::new();
    let mut total: u64 = 0;

    for i in 0..zip.len() {
        let mut entry = zip
            .by_index(i)
            .map_err(|e| io::Error::new(io::ErrorKind::InvalidData, e.to_string()))?;
        let raw_name = entry.name().to_owned();
        let is_dir = raw_name.ends_with('/') || entry.is_dir();
        let name = raw_name.trim_end_matches('/');
        if name == prefix && is_dir {
            continue;
        }
        let expected = format!("{prefix}/");
        if !name.starts_with(&expected) || name.contains('\\') {
            return Err(io::Error::new(
                io::ErrorKind::InvalidData,
                "invalid ZIP path",
            ));
        }
        let rel = &name[expected.len()..];
        if !is_safe_rel_path(rel) || !seen.insert(rel.to_owned()) {
            return Err(io::Error::new(
                io::ErrorKind::InvalidData,
                "invalid ZIP entry",
            ));
        }
        let dest = stage.join(rel);
        if is_dir {
            fs::create_dir_all(&dest)?;
            let _ = fs::set_permissions(&dest, fs::Permissions::from_mode(0o700));
            continue;
        }
        // Reject symlinks stored in ZIP unix mode (S_IFLNK = 0o120000)
        let unix_mode = entry.unix_mode().unwrap_or(0o600);
        if (unix_mode & 0o170000) == 0o120000 {
            return Err(io::Error::new(
                io::ErrorKind::InvalidData,
                "symlinks are not allowed in this ZIP archive",
            ));
        }
        let size = entry.size();
        if size > MAX_TOOL_EXPANDED.saturating_sub(total) {
            return Err(io::Error::new(
                io::ErrorKind::InvalidData,
                "ZIP exceeds limit",
            ));
        }
        total += size;
        if let Some(parent) = dest.parent() {
            fs::create_dir_all(parent)?;
        }
        let mode = if (unix_mode & 0o111) != 0 || rel == "bin/gradle" {
            0o700
        } else {
            0o600
        };
        let mut out = OpenOptions::new()
            .create_new(true)
            .write(true)
            .open(&dest)?;
        fs::set_permissions(&dest, fs::Permissions::from_mode(mode))?;
        let copied = io::copy(&mut entry.by_ref().take(size + 1), &mut out)?;
        out.flush()?;
        if copied != size {
            return Err(io::Error::new(
                io::ErrorKind::InvalidData,
                "ZIP file size mismatch",
            ));
        }
    }
    Ok(())
}

pub(super) struct CliElf {
    pub machine: u16,
    pub interpreter: Option<String>,
}

impl CliElf {
    pub fn compatible(&self, abi: &str, libc: &str, allow_glibc_loader: bool) -> bool {
        let machine = match abi { "arm64-v8a" => 183, "x86_64" => 62, _ => return false };
        if self.machine != machine { return false; }
        if self.interpreter.is_none() { return true; }
        self.libc().is_some_and(|actual| actual == libc || (allow_glibc_loader && actual == "glibc"))
    }

    pub(super) fn libc(&self) -> Option<&'static str> {
        let loader = self.interpreter.as_deref()?;
        if loader.starts_with("/system/bin/linker") || loader.starts_with("/apex/com.android.runtime/bin/linker") {
            Some("bionic")
        } else if loader.contains("ld-musl") {
            Some("musl")
        } else if loader.contains("ld-linux") {
            Some("glibc")
        } else { None }
    }

    pub fn repository_target(&self) -> &'static str {
        use super::store::{ARM64_MUSL_CLI_TARGET, TOOL_TARGET, X64_CLI_TARGET};
        match (self.machine, self.libc()) {
            (62, _) => X64_CLI_TARGET,
            (_, Some("musl")) => ARM64_MUSL_CLI_TARGET,
            (_, Some("bionic")) => "android-arm64",
            _ => TOOL_TARGET,
        }
    }

    pub fn codex_target(&self) -> &'static str {
        if self.machine == 62 { "x86_64-unknown-linux-musl" } else { "aarch64-unknown-linux-musl" }
    }
}

/// Inspect the same ELF headers used by publisher validation and component selection.
pub(super) fn read_cli_elf(path: &Path) -> io::Result<CliElf> {
    crate::components::store::require_executable(path)?;
    let mut f = File::open(path)?;
    let mut ehdr = [0u8; 64];
    f.read_exact(&mut ehdr)?;

    // ELF magic, ELFCLASS64 (2), ELFDATA2LSB (1)
    if &ehdr[0..4] != b"\x7fELF" || ehdr[4] != 2 || ehdr[5] != 1 {
        return Err(io::Error::new(
            io::ErrorKind::InvalidData,
            "incompatible CLI ELF",
        ));
    }
    let e_type = u16::from_le_bytes([ehdr[16], ehdr[17]]);
    let e_machine = u16::from_le_bytes([ehdr[18], ehdr[19]]);
    // ET_EXEC (2) or ET_DYN (3), matching the selected CPU.
    if (e_type != 2 && e_type != 3) || !matches!(e_machine, 183 | 62) {
        return Err(io::Error::new(
            io::ErrorKind::InvalidData,
            "incompatible CLI ELF",
        ));
    }

    let e_phoff = u64::from_le_bytes(ehdr[32..40].try_into().unwrap());
    let e_phentsize = u16::from_le_bytes([ehdr[54], ehdr[55]]) as usize;
    let e_phnum = u16::from_le_bytes([ehdr[56], ehdr[57]]) as usize;
    if e_phentsize < 56 || e_phnum > 1024 {
        return Err(io::Error::new(
            io::ErrorKind::InvalidData,
            "invalid CLI ELF program headers",
        ));
    }

    use std::io::{Seek, SeekFrom};
    let mut interpreter = None;
    for i in 0..e_phnum {
        f.seek(SeekFrom::Start(e_phoff + (i * e_phentsize) as u64))?;
        let mut phdr = [0u8; 56];
        f.read_exact(&mut phdr)?;
        let p_type = u32::from_le_bytes(phdr[0..4].try_into().unwrap());
        if p_type != 3 {
            // PT_INTERP = 3
            continue;
        }
        let p_offset = u64::from_le_bytes(phdr[8..16].try_into().unwrap());
        let p_filesz = u64::from_le_bytes(phdr[32..40].try_into().unwrap());
        if !(2..=4096).contains(&p_filesz) {
            return Err(io::Error::new(
                io::ErrorKind::InvalidData,
                "invalid CLI interpreter",
            ));
        }
        f.seek(SeekFrom::Start(p_offset))?;
        let mut interp = vec![0u8; p_filesz as usize];
        f.read_exact(&mut interp)?;
        if interp.last() != Some(&0) || interpreter.is_some() || interp[..interp.len() - 1].contains(&0) {
            return Err(io::Error::new(io::ErrorKind::InvalidData, "invalid CLI interpreter"));
        }
        interpreter = Some(String::from_utf8_lossy(&interp[..interp.len() - 1]).into_owned());
    }
    Ok(CliElf { machine: e_machine, interpreter })
}

/// Validate ELF64 CPU and the target loader without executing the payload.
pub fn validate_cli_elf(path: &Path, target: &str) -> io::Result<()> {
    use crate::components::store::{ARM64_MUSL_CLI_TARGET, TOOL_TARGET, X64_CLI_TARGET};
    let machine = match target {
        TOOL_TARGET | ARM64_MUSL_CLI_TARGET => 183,
        X64_CLI_TARGET => 62,
        _ => return Err(io::Error::new(io::ErrorKind::InvalidInput, "unsupported CLI target")),
    };
    let elf = read_cli_elf(path)?;
    if elf.machine != machine {
        return Err(io::Error::new(io::ErrorKind::InvalidData, "incompatible CLI ELF"));
    }
    if let Some(interpreter) = elf.interpreter {
        let (loader, error) = if target == ARM64_MUSL_CLI_TARGET {
            ("ld-musl-aarch64.so.1", "CLI is not compatible with musl Linux")
        } else {
            ("ld-linux", "CLI is not compatible with glibc Linux")
        };
        if !interpreter.contains(loader) {
            return Err(io::Error::new(io::ErrorKind::InvalidData, error));
        }
    }
    Ok(())
}

/// Validate that an ELF file is AArch64 (used for NDK clang / ld.lld).
pub fn validate_aarch64_elf(path: &Path) -> io::Result<()> {
    crate::components::store::require_executable(path)?;
    let mut f = File::open(path)?;
    let mut ehdr = [0u8; 20];
    f.read_exact(&mut ehdr)?;
    if &ehdr[0..4] != b"\x7fELF" || ehdr[4] != 2 || ehdr[5] != 1 {
        return Err(io::Error::new(
            io::ErrorKind::InvalidData,
            "not an ELF64 binary",
        ));
    }
    let e_machine = u16::from_le_bytes([ehdr[18], ehdr[19]]);
    if e_machine != 183 {
        return Err(io::Error::new(
            io::ErrorKind::InvalidData,
            "host tool is not ARM64",
        ));
    }
    Ok(())
}

pub fn same_cli_payload(a: &Path, b: &Path) -> io::Result<bool> {
    fn sha256_file(path: &Path) -> io::Result<String> {
        let mut f = File::open(path)?;
        let mut hasher = Sha256::new();
        let mut buf = [0u8; 65536];
        loop {
            let n = f.read(&mut buf)?;
            if n == 0 {
                break;
            }
            hasher.update(&buf[..n]);
        }
        Ok(hex::encode(hasher.finalize()))
    }
    Ok(sha256_file(a)? == sha256_file(b)?)
}
