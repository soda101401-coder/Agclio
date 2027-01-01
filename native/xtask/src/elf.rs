use std::collections::HashMap;
use std::fs::{self, File};
use std::io::Read;
use std::path::{Path, PathBuf};

use zip::CompressionMethod;
use zip::ZipArchive;

use crate::util::Result;

const PAGE_SIZE: u64 = 16384;
const SYSTEM_LIBS: &[&str] = &["libc.so", "libdl.so", "libm.so", "liblog.so", "libandroid.so"];
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum ElfRole {
    Pie,
    Loader,
    Shared,
}

impl ElfRole {
    pub fn parse(s: &str) -> Result<Self> {
        match s {
            "pie" => Ok(Self::Pie),
            "loader" => Ok(Self::Loader),
            "shared" => Ok(Self::Shared),
            other => Err(format!("Unknown ELF role: {other}")),
        }
    }
}

#[derive(Debug)]
struct ElfInfo {
    kind: u16,
    entry: u64,
    executable_entry: bool,
    writable_executable: bool,
    interpreter: Option<Vec<u8>>,
    needed: Vec<String>,
    soname: Vec<String>,
    runtime_paths: bool,
}

fn read_u16(buf: &[u8], off: usize) -> Result<u16> {
    let bytes: [u8; 2] = buf
        .get(off..off + 2)
        .ok_or("Unexpected EOF reading u16")?
        .try_into()
        .map_err(|_| "Slice conversion failed")?;
    Ok(u16::from_le_bytes(bytes))
}

fn read_u32(buf: &[u8], off: usize) -> Result<u32> {
    let bytes: [u8; 4] = buf
        .get(off..off + 4)
        .ok_or("Unexpected EOF reading u32")?
        .try_into()
        .map_err(|_| "Slice conversion failed")?;
    Ok(u32::from_le_bytes(bytes))
}

fn read_u64(buf: &[u8], off: usize) -> Result<u64> {
    let bytes: [u8; 8] = buf
        .get(off..off + 8)
        .ok_or("Unexpected EOF reading u64")?
        .try_into()
        .map_err(|_| "Slice conversion failed")?;
    Ok(u64::from_le_bytes(bytes))
}

fn read_i64(buf: &[u8], off: usize) -> Result<i64> {
    let bytes: [u8; 8] = buf
        .get(off..off + 8)
        .ok_or("Unexpected EOF reading i64")?
        .try_into()
        .map_err(|_| "Slice conversion failed")?;
    Ok(i64::from_le_bytes(bytes))
}

fn inspect_elf(elf: &[u8]) -> Result<ElfInfo> {
    if elf.len() < 64 || &elf[..7] != b"\x7fELF\x02\x01\x01" {
        return Err("Expected ELF64 little-endian".to_string());
    }
    let kind = read_u16(elf, 16)?;
    let machine = read_u16(elf, 18)?;
    if machine != 183 || (kind != 2 && kind != 3) {
        return Err("Expected AArch64 ET_EXEC/ET_DYN".to_string());
    }
    let entry = read_u64(elf, 24)?;
    let table = read_u64(elf, 32)? as usize;
    let phentsize = read_u16(elf, 54)? as usize;
    let phnum = read_u16(elf, 56)? as usize;
    if phentsize != 56 || phnum == 0 || table.saturating_add(phentsize.saturating_mul(phnum)) > elf.len() {
        return Err("Invalid program headers".to_string());
    }

    let mut loads: Vec<(u32, u64, u64, u64, u64)> = Vec::new();
    let mut dynamic: Vec<(u64, u64)> = Vec::new();
    let mut interpreters: Vec<&[u8]> = Vec::new();

    for i in 0..phnum {
        let base = table + i * phentsize;
        let segment = read_u32(elf, base)?;
        let flags = read_u32(elf, base + 4)?;
        let offset = read_u64(elf, base + 8)?;
        let address = read_u64(elf, base + 16)?;
        let file_size = read_u64(elf, base + 32)?;
        let mem_size = read_u64(elf, base + 40)?;
        let alignment = read_u64(elf, base + 48)?;

        if offset > elf.len() as u64 || file_size > (elf.len() as u64 - offset) {
            return Err("Truncated segment".to_string());
        }
        match segment {
            1 => {
                // PT_LOAD
                let valid_align = alignment >= PAGE_SIZE && (alignment & (alignment - 1)) == 0;
                let congruent = valid_align && (address.wrapping_sub(offset) % alignment == 0);
                if file_size > mem_size || !valid_align || !congruent {
                    return Err("16 KB PT_LOAD mismatch".to_string());
                }
                loads.push((flags, offset, address, file_size, mem_size));
            }
            2 => {
                // PT_DYNAMIC
                dynamic.push((offset, file_size));
            }
            3 => {
                // PT_INTERP
                interpreters.push(&elf[offset as usize..(offset + file_size) as usize]);
            }
            _ => {}
        }
    }

    if loads.is_empty() || interpreters.len() > 1 || dynamic.len() > 1 {
        return Err("Invalid load/interpreter/dynamic table".to_string());
    }

    let interpreter = if let Some(raw) = interpreters.first() {
        if !raw.ends_with(&[0]) || raw[..raw.len() - 1].contains(&0) {
            return Err("Invalid PT_INTERP".to_string());
        }
        Some(raw[..raw.len() - 1].to_vec())
    } else {
        None
    };

    let mut tags: HashMap<i64, Vec<u64>> = HashMap::new();
    if let Some(&(offset, length)) = dynamic.first() {
        if length % 16 != 0 {
            return Err("Invalid dynamic table".to_string());
        }
        let mut terminated = false;
        let mut pos = offset as usize;
        let end = (offset + length) as usize;
        while pos < end {
            let tag = read_i64(elf, pos)?;
            let val = read_u64(elf, pos + 8)?;
            if tag == 0 {
                terminated = true;
                break;
            }
            tags.entry(tag).or_default().push(val);
            pos += 16;
        }
        if !terminated {
            return Err("Missing DT_NULL".to_string());
        }
    }

    let mut strings: HashMap<i64, Vec<String>> = HashMap::new();
    if [1i64, 14, 15, 29].iter().any(|t| tags.contains_key(t)) {
        let strtab = tags.get(&5).filter(|v| v.len() == 1).map(|v| v[0]);
        let strsz = tags.get(&10).filter(|v| v.len() == 1).map(|v| v[0]);
        let (Some(addr), Some(length)) = (strtab, strsz) else {
            return Err("Missing dynamic strings".to_string());
        };
        let offsets: Vec<u64> = loads
            .iter()
            .filter_map(|&(_, off, va, fs, _)| {
                if va <= addr && addr.saturating_add(length) <= va.saturating_add(fs) {
                    Some(off + (addr - va))
                } else {
                    None
                }
            })
            .collect();
        if offsets.len() != 1 {
            return Err("Invalid DT_STRTAB".to_string());
        }
        let data = &elf[offsets[0] as usize..(offsets[0] + length) as usize];
        for tag in [1i64, 14, 15, 29] {
            let mut values = Vec::new();
            if let Some(starts) = tags.get(&tag) {
                for &start in starts {
                    let s = start as usize;
                    if s >= data.len() {
                        return Err("Invalid dynamic string".to_string());
                    }
                    let rel_end = data[s..]
                        .iter()
                        .position(|&b| b == 0)
                        .ok_or("Invalid dynamic string")?;
                    let slice = &data[s..s + rel_end];
                    if !slice.is_ascii() {
                        return Err("Non-ASCII dynamic string".to_string());
                    }
                    values.push(String::from_utf8_lossy(slice).into_owned());
                }
            }
            strings.insert(tag, values);
        }
    }

    let executable_entry = entry != 0
        && loads
            .iter()
            .any(|&(flags, _, va, fs, _)| (flags & 1) != 0 && va <= entry && entry < va + fs);

    Ok(ElfInfo {
        kind,
        entry,
        executable_entry,
        writable_executable: loads.iter().any(|load| load.0 & 3 == 3),
        interpreter,
        needed: strings.remove(&1).unwrap_or_default(),
        soname: strings.remove(&14).unwrap_or_default(),
        runtime_paths: tags.contains_key(&15) || tags.contains_key(&29),
    })
}

fn is_android_app_id(package: &[u8]) -> bool {
    // The framework package is special. Normal Android application IDs
    // have at least two dot-separated segments, each starting with a letter.
    if package == b"android" {
        return true;
    }
    let mut segments = 0;
    for part in package.split(|&b| b == b'.') {
        if !part.first().is_some_and(u8::is_ascii_alphabetic)
            || !part.iter().all(|b| b.is_ascii_alphanumeric() || *b == b'_')
        {
            return false;
        }
        segments += 1;
    }
    segments >= 2
}

fn contains_android_app_private_path(data: &[u8]) -> bool {
    let mut i = 0;
    while i + 10 < data.len() {
        if &data[i..i + 6] == b"/data/" {
            let rest = &data[i + 6..];
            let after_prefix = if let Some(r) = rest.strip_prefix(b"data/") {
                Some(r)
            } else if let Some(r) = rest.strip_prefix(b"user/") {
                strip_digits_then_slash(r)
            } else if let Some(r) = rest.strip_prefix(b"user_de/") {
                strip_digits_then_slash(r)
            } else {
                None
            };
            if let Some(pkg) = after_prefix {
                let mut len = 0;
                while len < pkg.len() {
                    let b = pkg[len];
                    if b.is_ascii_alphanumeric() || b == b'_' || b == b'.' {
                        len += 1;
                    } else {
                        break;
                    }
                }
                if pkg.get(len) == Some(&b'/') && is_android_app_id(&pkg[..len]) {
                    return true;
                }
            }
        }
        i += 1;
    }
    false
}

fn strip_digits_then_slash(data: &[u8]) -> Option<&[u8]> {
    let mut n = 0;
    while n < data.len() && data[n].is_ascii_digit() {
        n += 1;
    }
    if n > 0 && data.get(n) == Some(&b'/') {
        Some(&data[n + 1..])
    } else {
        None
    }
}

pub fn verify_elf_bytes(elf: &[u8], role: ElfRole, soname: Option<&str>) -> Result<()> {
    let info = inspect_elf(elf)?;
    match role {
        ElfRole::Pie => {
            if info.kind != 3
                || !info.executable_entry
                || info.interpreter.as_deref() != Some(b"/system/bin/linker64".as_slice())
            {
                return Err("Expected Android Bionic PIE".to_string());
            }
        }
        ElfRole::Loader => {
            if !info.executable_entry
                || info.interpreter.is_some()
                || !info.needed.is_empty()
                || !info.soname.is_empty()
            {
                return Err("Expected freestanding executable loader".to_string());
            }
        }
        ElfRole::Shared => {
            let expected_soname = soname.ok_or("Shared library verification requires --soname")?;
            if info.kind != 3
                || info.entry != 0
                || info.interpreter.is_some()
                || info.soname != vec![expected_soname.to_string()]
            {
                return Err("Invalid shared library role/SONAME".to_string());
            }
        }
    }

    if role != ElfRole::Pie {
        let allowed = SYSTEM_LIBS;
        for dep in &info.needed {
            if !allowed.contains(&dep.as_str()) {
                return Err(format!("Unexpected DT_NEEDED: {:?}", info.needed));
            }
        }
        if info.runtime_paths {
            return Err("RPATH/RUNPATH forbidden".to_string());
        }
        if contains_android_app_private_path(elf) {
            return Err("Compiled Android app-private path".to_string());
        }
    }

    Ok(())
}

/// A packaging-only strip may change ELF section-table metadata, never
/// program headers or any bytes mapped by the Android loader.
pub(crate) fn verify_stripped_copy(original: &[u8], stripped: &[u8]) -> Result<()> {
    verify_elf_bytes(original, ElfRole::Pie, None)?;
    verify_elf_bytes(stripped, ElfRole::Pie, None)?;
    if original[..40] != stripped[..40] || original[48..60] != stripped[48..60] {
        return Err("Strip changed ELF runtime header".to_string());
    }
    let phoff = read_u64(original, 32)? as usize;
    let phnum = read_u16(original, 56)? as usize;
    let phend = phoff + phnum * 56;
    if original.get(phoff..phend) != stripped.get(phoff..phend) {
        return Err("Strip changed ELF program headers".to_string());
    }
    for i in 0..phnum {
        let header = phoff + i * 56;
        if read_u32(original, header)? != 1 {
            continue;
        }
        let start = read_u64(original, header + 8)? as usize;
        let len = read_u64(original, header + 32)? as usize;
        let source = &original[start..start + len];
        let packaged = &stripped[start..start + len];
        let same = if start == 0 {
            source[..len.min(40)] == packaged[..len.min(40)]
                && source[len.min(48)..len.min(60)] == packaged[len.min(48)..len.min(60)]
                && source[len.min(64)..] == packaged[len.min(64)..]
        } else {
            source == packaged
        };
        if !same {
            return Err("Strip changed ELF loadable payload".to_string());
        }
    }
    Ok(())
}

/// Verify the APK-owned checkpoint-only Bionic Git build. This is build-time
/// artifact integrity, not a runtime allowlist for user-supplied executables.
pub fn verify_host_git_elf(binary: &Path) -> Result<()> {
    let data = fs::read(binary).map_err(|e| format!("Read local Git ELF: {e}"))?;
    verify_elf_bytes(&data, ElfRole::Pie, None)?;
    let info = inspect_elf(&data)?;
    if info.writable_executable || info.runtime_paths || !info.needed.iter().any(|v| v == "libc.so")
        || info.needed.iter().any(|v| v != "libz.so" && !SYSTEM_LIBS.contains(&v.as_str())) {
        return Err("Host Git must be an Android Bionic PIE using only its NDK system libraries and non-W+X segments".into());
    }
    Ok(())
}

pub fn verify_elf_file(binary: &Path, role: ElfRole, soname: Option<&str>, apk: Option<&Path>) -> Result<()> {
    let data = fs::read(binary)
        .map_err(|e| format!("Failed to read ELF {}: {e}", binary.display()))?;
    verify_elf_bytes(&data, role, soname)
        .map_err(|e| format!("ELF check failed for {}: {e}", binary.display()))?;
    if let Some(apk_path) = apk {
        verify_elf_in_apk(binary, &data, apk_path)?;
    }
    Ok(())
}

pub fn verify_elf_in_apk(binary: &Path, expected_bytes: &[u8], apk_path: &Path) -> Result<()> {
    let file_name = binary
        .file_name()
        .and_then(|n| n.to_str())
        .ok_or_else(|| format!("Invalid binary file name: {}", binary.display()))?;
    let entry_name = format!("lib/arm64-v8a/{file_name}");
    let file = File::open(apk_path)
        .map_err(|e| format!("Failed to open APK {}: {e}", apk_path.display()))?;
    let mut archive = ZipArchive::new(file)
        .map_err(|e| format!("Failed to read APK zip {}: {e}", apk_path.display()))?;

    let mut count = 0usize;
    for i in 0..archive.len() {
        let entry = archive
            .by_index(i)
            .map_err(|e| format!("Failed to read zip entry {i}: {e}"))?;
        if entry.name() == entry_name {
            count += 1;
        }
    }
    if count != 1 {
        return Err(format!("Missing or duplicate native executable {entry_name} in APK (count={count})"));
    }

    let mut entry = archive
        .by_name(&entry_name)
        .map_err(|e| format!("Failed to open {entry_name} in APK: {e}"))?;
    if entry.compression() != CompressionMethod::Deflated {
        return Err(format!("Expected install-time extraction (DEFLATE) for {entry_name}"));
    }
    let mut actual = Vec::with_capacity(expected_bytes.len());
    entry
        .read_to_end(&mut actual)
        .map_err(|e| format!("Failed to read {entry_name} from APK: {e}"))?;
    if actual != expected_bytes {
        return Err(format!("APK payload differs from verified ELF for {entry_name}"));
    }
    Ok(())
}

pub fn run_verify_elf_cmd(args: &[String]) -> Result<()> {
    let mut role = ElfRole::Pie;
    let mut soname: Option<String> = None;
    let mut apk: Option<PathBuf> = None;
    let mut positionals: Vec<PathBuf> = Vec::new();

    let mut i = 0;
    while i < args.len() {
        match args[i].as_str() {
            "--role" => {
                i += 1;
                let r = args.get(i).ok_or("--role requires a value")?;
                role = ElfRole::parse(r)?;
            }
            "--soname" => {
                i += 1;
                soname = Some(args.get(i).ok_or("--soname requires a value")?.clone());
            }
            "--apk" => {
                i += 1;
                apk = Some(PathBuf::from(args.get(i).ok_or("--apk requires a path")?));
            }
            other if other.starts_with('-') => {
                return Err(format!("Unknown verify-elf option: {other}"));
            }
            path => positionals.push(PathBuf::from(path)),
        }
        i += 1;
    }

    let binary = positionals
        .first()
        .ok_or("Usage: cargo xtask verify-elf <binary> [apk] [--role pie|loader|shared] [--soname <name>]")?;
    if apk.is_none() && positionals.len() >= 2 {
        apk = Some(positionals[1].clone());
    }

    verify_elf_file(binary, role, soname.as_deref(), apk.as_deref())?;
    println!("ELF verified: {}", binary.display());
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;

    fn build_fake_elf(align: u64, interp: Option<&[u8]>, entry: u64) -> Vec<u8> {
        let mut ph_count = 1u16;
        if interp.is_some() {
            ph_count += 1;
        }
        let mut buf = vec![0u8; 4096];
        buf[0..7].copy_from_slice(b"\x7fELF\x02\x01\x01");
        buf[16..18].copy_from_slice(&3u16.to_le_bytes()); // ET_DYN
        buf[18..20].copy_from_slice(&183u16.to_le_bytes()); // AArch64
        buf[24..32].copy_from_slice(&entry.to_le_bytes());
        buf[32..40].copy_from_slice(&64u64.to_le_bytes()); // phoff
        buf[54..56].copy_from_slice(&56u16.to_le_bytes()); // phentsize
        buf[56..58].copy_from_slice(&ph_count.to_le_bytes()); // phnum

        // PT_LOAD covering [0..4096]
        let p0 = 64;
        buf[p0..p0 + 4].copy_from_slice(&1u32.to_le_bytes()); // PT_LOAD
        buf[p0 + 4..p0 + 8].copy_from_slice(&5u32.to_le_bytes()); // PF_R | PF_X
        buf[p0 + 8..p0 + 16].copy_from_slice(&0u64.to_le_bytes()); // offset
        buf[p0 + 16..p0 + 24].copy_from_slice(&0u64.to_le_bytes()); // vaddr
        buf[p0 + 32..p0 + 40].copy_from_slice(&4096u64.to_le_bytes()); // filesz
        buf[p0 + 40..p0 + 48].copy_from_slice(&4096u64.to_le_bytes()); // memsz
        buf[p0 + 48..p0 + 56].copy_from_slice(&align.to_le_bytes());

        if let Some(interp_bytes) = interp {
            let str_off = 512usize;
            buf[str_off..str_off + interp_bytes.len()].copy_from_slice(interp_bytes);
            buf[str_off + interp_bytes.len()] = 0;
            let p1 = 64 + 56;
            buf[p1..p1 + 4].copy_from_slice(&3u32.to_le_bytes()); // PT_INTERP
            buf[p1 + 8..p1 + 16].copy_from_slice(&(str_off as u64).to_le_bytes());
            buf[p1 + 32..p1 + 40].copy_from_slice(&((interp_bytes.len() + 1) as u64).to_le_bytes());
            buf[p1 + 40..p1 + 48].copy_from_slice(&((interp_bytes.len() + 1) as u64).to_le_bytes());
        }
        buf
    }

    #[test]
    fn accepts_16kb_pie_and_rejects_4kb() {
        let valid = build_fake_elf(16384, Some(b"/system/bin/linker64"), 0x200);
        assert!(verify_elf_bytes(&valid, ElfRole::Pie, None).is_ok());

        let invalid_align = build_fake_elf(4096, Some(b"/system/bin/linker64"), 0x200);
        assert!(verify_elf_bytes(&invalid_align, ElfRole::Pie, None).is_err());

        let valid_loader = build_fake_elf(16384, None, 0x200);
        assert!(verify_elf_bytes(&valid_loader, ElfRole::Loader, None).is_ok());
    }

    #[test]
    fn stripped_copy_allows_only_section_header_metadata_outside_loaded_payload() {
        let original = build_fake_elf(16384, Some(b"/system/bin/linker64"), 0x200);
        let mut stripped = original.clone();
        stripped[40] = 1;
        stripped[60] = 2;
        stripped[62] = 3;
        assert!(verify_stripped_copy(&original, &stripped).is_ok());
        stripped[800] ^= 1;
        assert!(verify_stripped_copy(&original, &stripped).is_err());
        stripped[800] ^= 1;
        stripped[64 + 48..64 + 56].copy_from_slice(&32768u64.to_le_bytes());
        assert!(verify_stripped_copy(&original, &stripped).is_err());
    }

    #[test]
    fn detects_app_private_paths() {
        assert!(contains_android_app_private_path(b"foo /data/data/com.termux/files bar"));
        assert!(contains_android_app_private_path(b"/data/user/0/ai.antigem/files"));
        assert!(contains_android_app_private_path(b"/data/user_de/10/com.example_2/files"));
        assert!(contains_android_app_private_path(b"/data/data/android/files"));
        assert!(!contains_android_app_private_path(b"/data/data/rootfs/"));
        assert!(!contains_android_app_private_path(b"/data/user/0/1234/"));
        assert!(!contains_android_app_private_path(b"/data/user_de/12/abc..def/files"));
        assert!(!contains_android_app_private_path(b"/system/bin/linker64"));
    }
}
