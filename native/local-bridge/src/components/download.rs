//! Archive transfer, cache verification and extraction handoff.
use super::{
    sources::{ToolRelease, MAX_NDK_ARCHIVE, MAX_TOOL_ARCHIVE},
    store::{is_cli_tool, is_valid_sha1, is_valid_sha256, is_valid_sha512},
    workspace::{archive_digest, ToolWorkspace},
};
use reqwest::Client;
use sha1::Sha1;
use sha2::{Digest, Sha256, Sha512};
use std::{
    fs::{self, File, OpenOptions},
    io::{self, BufWriter, Read, Write},
    os::unix::fs::PermissionsExt,
    path::Path,
    time::{Duration, Instant},
};

enum HasherKind {
    Sha256(Sha256),
    Sha1(Sha1),
    Sha512(Sha512),
}

impl HasherKind {
    fn from_spec(spec: &str) -> Result<(Self, &str), String> {
        let expected = archive_digest(spec);
        if let Some(s) = spec.strip_prefix("sha1:") {
            if is_valid_sha1(s) {
                return Ok((Self::Sha1(Sha1::new()), expected));
            }
        } else if let Some(s) = spec.strip_prefix("sha512:") {
            if is_valid_sha512(s) {
                return Ok((Self::Sha512(Sha512::new()), expected));
            }
        } else if is_valid_sha256(spec) {
            return Ok((Self::Sha256(Sha256::new()), expected));
        }
        Err("invalid publisher checksum".to_owned())
    }

    fn update(&mut self, data: &[u8]) {
        match self {
            Self::Sha256(h) => h.update(data),
            Self::Sha1(h) => h.update(data),
            Self::Sha512(h) => h.update(data),
        }
    }

    fn finalize_hex(self) -> String {
        match self {
            Self::Sha256(h) => hex::encode(h.finalize()),
            Self::Sha1(h) => hex::encode(h.finalize()),
            Self::Sha512(h) => hex::encode(h.finalize()),
        }
    }
}

fn verify_cached_archive(path: &Path, sha_spec: &str, limit: u64) -> Result<bool, String> {
    let (mut hasher, expected) = HasherKind::from_spec(sha_spec)?;
    let mut file = File::open(path).map_err(|e| e.to_string())?;
    let mut buf = [0u8; 65536];
    let mut total: u64 = 0;
    loop {
        let n = file.read(&mut buf).map_err(|e| e.to_string())?;
        if n == 0 {
            break;
        }
        total = total.saturating_add(n as u64);
        if total > limit {
            return Ok(false);
        }
        hasher.update(&buf[..n]);
    }
    Ok(hasher.finalize_hex() == expected)
}

pub(super) async fn download_and_extract<F, L>(
    client: &Client,
    work: &ToolWorkspace,
    rel: &ToolRelease,
    log: &mut L,
    extract: F,
) -> Result<(), String>
where
    F: FnOnce(&Path) -> Result<(), String>,
    L: FnMut(&str),
{
    let (_, expected) = HasherKind::from_spec(&rel.sha)?;
    let limit = if rel.prefix == "ndk-arm64" || rel.prefix == "ndk-official" {
        MAX_NDK_ARCHIVE
    } else if is_cli_tool(&work.name) {
        1 << 30
    } else {
        MAX_TOOL_ARCHIVE
    };

    let cache = work.dir.join(format!("archive-{expected}"));
    match fs::symlink_metadata(&cache) {
        Ok(meta) => {
            if !meta.file_type().is_file() {
                return Err("invalid cached archive".to_owned());
            }
            if verify_cached_archive(&cache, &rel.sha, limit)? {
                log("Reusing verified download; extracting");
                let result = extract(&cache);
                if result.is_ok() {
                    let _ = fs::remove_file(&cache);
                }
                return result;
            }
            fs::remove_file(&cache).map_err(|e| e.to_string())?;
        }
        Err(e) if e.kind() == io::ErrorKind::NotFound => {}
        Err(e) => return Err(e.to_string()),
    }

    let partial = work.dir.join(format!(
        ".partial-{}-{}",
        std::process::id(),
        std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .map(|d| d.as_nanos())
            .unwrap_or(0)
    ));
    let download_result = async {
        let file = OpenOptions::new()
            .create_new(true)
            .write(true)
            .open(&partial)
            .map_err(|e| e.to_string())?;
        let _ = fs::set_permissions(&partial, fs::Permissions::from_mode(0o600));
        let mut file = BufWriter::with_capacity(64 * 1024, file);
        log(&format!("Downloading {}", rel.url));

        let mut resp = client
            .get(&rel.url)
            .send()
            .await
            .map_err(|e| format!("download failed: {e}"))?;
        if !resp.status().is_success() {
            return Err(format!("HTTP {}: {}", resp.status().as_u16(), rel.url));
        }
        let total_bytes = resp.content_length().filter(|&n| n > 0);
        let (mut hasher, expected) = HasherKind::from_spec(&rel.sha)?;
        let mut downloaded: u64 = 0;
        let mut last_report = Instant::now() - Duration::from_secs(2);
        let format_progress = |done: u64| match total_bytes {
            Some(total) => format!("AGCLIO_DOWNLOAD_BYTES {done} {total}"),
            None => format!("AGCLIO_DOWNLOAD_BYTES {done}"),
        };

        log(&format_progress(0));
        while let Some(chunk) = resp
            .chunk()
            .await
            .map_err(|e| format!("download stream error: {e}"))?
        {
            downloaded = downloaded.saturating_add(chunk.len() as u64);
            if downloaded > limit {
                return Err("download exceeds limit".to_owned());
            }
            file.write_all(&chunk).map_err(|e| e.to_string())?;
            hasher.update(&chunk);
            if last_report.elapsed() >= Duration::from_millis(250) {
                log(&format_progress(downloaded));
                last_report = Instant::now();
            }
        }
        file.flush().map_err(|e| e.to_string())?;
        drop(file);

        if hasher.finalize_hex() != expected {
            return Err("publisher archive checksum mismatch".to_owned());
        }
        fs::rename(&partial, &cache).map_err(|e| e.to_string())?;
        log(&format_progress(downloaded));
        log("Verified; extracting");
        Ok(())
    }
    .await;

    if let Err(err) = download_result {
        let _ = fs::remove_file(&partial);
        return Err(err);
    }
    let result = extract(&cache);
    if result.is_ok() {
        let _ = fs::remove_file(&cache);
    }
    result
}
