//! Filesystem-as-source-of-truth lifecycle manager for chat upload directories.
//!
//! No SQLite index is kept for upload files; directory state itself is authoritative:
//! - In-flight / crashed partials (`.agclio-upload-*`, `*.part`): reclaimed after 1 hour.
//! - Uncommitted staged uploads (folder contains `.pending`): reclaimed after 24 hours.
//! - Empty upload folders: reclaimed after 1 hour grace.
//! - Committed uploads (`.pending` removed on send): retained until conversation deletion
//!   or total upload storage exceeds the soft LRU cap (default 2 GiB, trimmed to 85%).

use axum::{extract::State, http::StatusCode, response::IntoResponse, Json};
use serde::{Deserialize, Serialize};
use serde_json::{json, Value};
use std::{
    collections::BTreeSet,
    ffi::OsStr,
    fs::{self, File},
    io,
    path::{Path, PathBuf},
    time::{Duration, SystemTime},
};
use tokio::sync::watch;

use super::fs::FsState;
use super::fs_stream::open_at;
use crate::session_runtime::types::SessionAttachment;

pub(crate) const PENDING_MARKER: &str = ".pending";
pub(crate) const PARTIAL_MAX_AGE: Duration = Duration::from_secs(60 * 60);
pub(crate) const PENDING_MAX_AGE: Duration = Duration::from_secs(24 * 60 * 60);
pub(crate) const EMPTY_FOLDER_GRACE: Duration = Duration::from_secs(60 * 60);
pub(crate) const SWEEP_INTERVAL: Duration = Duration::from_secs(15 * 60);
pub(crate) const STARTUP_DELAY: Duration = Duration::from_secs(30);
pub(crate) const DEFAULT_MAX_UPLOADS_BYTES: u64 = 2 * 1024 * 1024 * 1024;
const LRU_LOW_WATERMARK_NUM: u64 = 85;
const LRU_LOW_WATERMARK_DEN: u64 = 100;

const UPLOAD_NAMESPACES: [&str; 2] = [".agclio", ".antigem"];

#[derive(Clone, Debug, Default, Eq, PartialEq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct SweepReport {
    pub partials_removed: usize,
    pub empty_removed: usize,
    pub pending_removed: usize,
    pub lru_removed: usize,
    pub reclaimed_bytes: u64,
    pub remaining_bytes: u64,
}

/// Configured soft byte cap for uploaded chat attachments (`AGCLIO_MAX_UPLOADS_BYTES`, `0` disables LRU).
pub(crate) fn configured_max_bytes() -> u64 {
    std::env::var("AGCLIO_MAX_UPLOADS_BYTES")
        .ok()
        .and_then(|v| v.trim().parse::<u64>().ok())
        .unwrap_or(DEFAULT_MAX_UPLOADS_BYTES)
}

/// Prevents user-uploaded `.part` files from colliding with partial-upload sweep patterns.
pub(crate) fn safe_upload_filename(name: &str) -> String {
    if name.to_ascii_lowercase().ends_with(".part") {
        format!("{name}.bin")
    } else {
        name.to_owned()
    }
}

/// Marks a newly published chat upload directory as uncommitted (`pending`, 24h TTL).
pub(crate) fn mark_pending(dir: &File) -> io::Result<()> {
    let _ = open_at(
        dir,
        OsStr::new(PENDING_MARKER),
        libc::O_WRONLY | libc::O_CREAT | libc::O_NOFOLLOW,
        0o600,
    )?;
    Ok(())
}

fn is_valid_upload_id(id: &str) -> bool {
    id.len() == 16 && id.bytes().all(|b| b.is_ascii_digit() || (b'a'..=b'f').contains(&b))
}

fn extract_upload_refs_from_str(text: &str, out: &mut BTreeSet<(String, String)>) {
    for ns in UPLOAD_NAMESPACES {
        let needle = format!("{ns}/uploads/");
        let mut cursor = text;
        while let Some(pos) = cursor.find(&needle) {
            let rest = &cursor[pos + needle.len()..];
            if rest.len() >= 16 {
                let id = &rest[..16];
                let after = rest.as_bytes().get(16).copied();
                if is_valid_upload_id(id) && matches!(after, None | Some(b'/') | Some(b'\\') | Some(b'`') | Some(b'"') | Some(b'\'') | Some(b' ') | Some(b'\n') | Some(b'\r')) {
                    out.insert((ns.to_owned(), id.to_owned()));
                }
            }
            cursor = &cursor[pos + needle.len()..];
        }
    }
}

fn collect_strings_from_value(value: &Value, out: &mut BTreeSet<(String, String)>) {
    match value {
        Value::String(s) => extract_upload_refs_from_str(s, out),
        Value::Array(items) => {
            for item in items {
                collect_strings_from_value(item, out);
            }
        }
        Value::Object(map) => {
            for v in map.values() {
                collect_strings_from_value(v, out);
            }
        }
        _ => {}
    }
}

fn claim_refs(projects_dir: &Path, refs: &BTreeSet<(String, String)>) -> usize {
    let mut claimed = 0usize;
    for (ns, id) in refs {
        let marker = projects_dir.join(ns).join("uploads").join(id).join(PENDING_MARKER);
        match fs::symlink_metadata(&marker) {
            Ok(meta) if meta.is_file() && !meta.file_type().is_symlink() => {
                if fs::remove_file(&marker).is_ok() {
                    claimed += 1;
                }
            }
            _ => {}
        }
    }
    claimed
}

/// Promotes referenced upload folders from `pending` (24h TTL) to `claimed` (session-retained)
/// by unlinking their `.pending` marker file. O(1), idempotent, zero byte copy.
pub(crate) fn claim_paths(projects_dir: &Path, raw_paths: &[&str]) -> usize {
    let mut refs = BTreeSet::new();
    for path in raw_paths {
        extract_upload_refs_from_str(path, &mut refs);
    }
    claim_refs(projects_dir, &refs)
}

/// Automatically claims any upload folders referenced by structured attachments or prompt input.
pub(crate) fn claim_from_text_and_attachments(
    projects_dir: &Path,
    attachments: &[SessionAttachment],
    input: &Value,
) -> usize {
    let mut refs = BTreeSet::new();
    for att in attachments {
        if !att.path.is_empty() {
            extract_upload_refs_from_str(&att.path, &mut refs);
        }
    }
    collect_strings_from_value(input, &mut refs);
    if refs.is_empty() {
        return 0;
    }
    claim_refs(projects_dir, &refs)
}

fn is_partial_name(name: &str) -> bool {
    name.starts_with(".agclio-upload-") || name.to_ascii_lowercase().ends_with(".part")
}

fn age(now: SystemTime, mtime: SystemTime) -> Duration {
    now.duration_since(mtime).unwrap_or(Duration::ZERO)
}

fn dir_stats(dir: &Path) -> io::Result<(u64, SystemTime, bool, usize)> {
    let dir_meta = fs::symlink_metadata(dir)?;
    let mut newest = dir_meta.modified().unwrap_or(SystemTime::UNIX_EPOCH);
    let mut total_bytes = 0u64;
    let mut has_pending = false;
    let mut payload_entries = 0usize;

    for entry in fs::read_dir(dir)? {
        let entry = entry?;
        let name = entry.file_name();
        let name_str = name.to_string_lossy();
        let meta = match fs::symlink_metadata(entry.path()) {
            Ok(m) => m,
            Err(_) => continue,
        };
        if let Ok(m) = meta.modified() {
            if m > newest {
                newest = m;
            }
        }
        if name_str == PENDING_MARKER {
            has_pending = true;
            continue;
        }
        payload_entries += 1;
        if meta.is_file() && !meta.file_type().is_symlink() {
            total_bytes = total_bytes.saturating_add(meta.len());
        }
    }

    Ok((total_bytes, newest, has_pending, payload_entries))
}

fn sweep_partials_in_dir(dir: &Path, now: SystemTime, report: &mut SweepReport) {
    let Ok(entries) = fs::read_dir(dir) else { return; };
    for entry in entries.flatten() {
        let name = entry.file_name();
        let name_str = name.to_string_lossy();
        if !is_partial_name(&name_str) {
            continue;
        }
        let path = entry.path();
        let Ok(meta) = fs::symlink_metadata(&path) else { continue; };
        if !meta.is_file() || meta.file_type().is_symlink() {
            continue;
        }
        let mtime = meta.modified().unwrap_or(SystemTime::UNIX_EPOCH);
        if age(now, mtime) >= PARTIAL_MAX_AGE {
            let len = meta.len();
            if fs::remove_file(&path).is_ok() {
                report.partials_removed += 1;
                report.reclaimed_bytes = report.reclaimed_bytes.saturating_add(len);
            }
        }
    }
}

/// Runs a complete pure-filesystem sweep across `.agclio/uploads`, `.antigem/uploads`,
/// and `.agclio/attachments` partial leftovers.
pub(crate) fn sweep(projects_dir: &Path, now: SystemTime, max_bytes: u64) -> SweepReport {
    let mut report = SweepReport::default();

    // Sweep stray partial files inside `.agclio/attachments` (base64 upload staging).
    let legacy_att_dir = projects_dir.join(".agclio").join("attachments");
    if legacy_att_dir.is_dir() {
        sweep_partials_in_dir(&legacy_att_dir, now, &mut report);
    }

    struct CommittedFolder {
        path: PathBuf,
        bytes: u64,
        newest: SystemTime,
    }
    let mut committed: Vec<CommittedFolder> = Vec::new();
    let mut total_remaining = 0u64;

    for ns in UPLOAD_NAMESPACES {
        let uploads_root = projects_dir.join(ns).join("uploads");
        let Ok(entries) = fs::read_dir(&uploads_root) else { continue; };

        for entry in entries.flatten() {
            let name = entry.file_name();
            let name_str = name.to_string_lossy();
            let path = entry.path();
            let Ok(meta) = fs::symlink_metadata(&path) else { continue; };

            // Never follow symlinks or touch non-upload entries.
            if meta.file_type().is_symlink() {
                continue;
            }
            if meta.is_file() {
                if is_partial_name(&name_str) {
                    let mtime = meta.modified().unwrap_or(SystemTime::UNIX_EPOCH);
                    if age(now, mtime) >= PARTIAL_MAX_AGE {
                        let len = meta.len();
                        if fs::remove_file(&path).is_ok() {
                            report.partials_removed += 1;
                            report.reclaimed_bytes = report.reclaimed_bytes.saturating_add(len);
                        }
                    }
                }
                continue;
            }
            if !meta.is_dir() || !is_valid_upload_id(&name_str) {
                continue;
            }

            // Pass 1: clean stale `.agclio-upload-*` / `*.part` files inside this upload folder.
            sweep_partials_in_dir(&path, now, &mut report);

            let Ok((bytes, newest, has_pending, payload_entries)) = dir_stats(&path) else {
                continue;
            };
            let folder_age = age(now, newest);

            // Pass 2: remove empty upload folders after 1h grace.
            if payload_entries == 0 {
                if folder_age >= EMPTY_FOLDER_GRACE && fs::remove_dir_all(&path).is_ok() {
                    report.empty_removed += 1;
                }
                continue;
            }

            // Pass 3: remove uncommitted `.pending` folders after 24h TTL.
            if has_pending {
                if folder_age >= PENDING_MAX_AGE {
                    if fs::remove_dir_all(&path).is_ok() {
                        report.pending_removed += 1;
                        report.reclaimed_bytes = report.reclaimed_bytes.saturating_add(bytes);
                    }
                } else {
                    total_remaining = total_remaining.saturating_add(bytes);
                }
                continue;
            }

            // Committed folder: track for optional LRU eviction if over soft byte cap.
            total_remaining = total_remaining.saturating_add(bytes);
            committed.push(CommittedFolder { path, bytes, newest });
        }
    }

    // Pass 4: soft LRU cap on committed uploads (sparing anything touched within 1h grace).
    if max_bytes > 0 && total_remaining > max_bytes {
        let low_watermark = max_bytes
            .saturating_mul(LRU_LOW_WATERMARK_NUM)
            / LRU_LOW_WATERMARK_DEN;
        committed.sort_by_key(|f| f.newest);
        for folder in committed {
            if total_remaining <= low_watermark {
                break;
            }
            if age(now, folder.newest) < EMPTY_FOLDER_GRACE {
                continue;
            }
            if fs::remove_dir_all(&folder.path).is_ok() {
                report.lru_removed += 1;
                report.reclaimed_bytes = report.reclaimed_bytes.saturating_add(folder.bytes);
                total_remaining = total_remaining.saturating_sub(folder.bytes);
            }
        }
    }

    report.remaining_bytes = total_remaining;
    report
}

/// Spawns the periodic background upload sweeper tied to bridge shutdown.
pub(crate) fn spawn_background_sweeper(projects_dir: PathBuf, mut shutdown: watch::Receiver<bool>) {
    tokio::spawn(async move {
        let delay = tokio::time::sleep(STARTUP_DELAY);
        tokio::pin!(delay);
        tokio::select! {
            _ = &mut delay => {}
            _ = shutdown.changed() => {
                if *shutdown.borrow() { return; }
            }
        }

        let mut interval = tokio::time::interval(SWEEP_INTERVAL);
        interval.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Skip);

        loop {
            if *shutdown.borrow() {
                break;
            }
            let dir = projects_dir.clone();
            let max_bytes = configured_max_bytes();
            let _ = tokio::task::spawn_blocking(move || sweep(&dir, SystemTime::now(), max_bytes)).await;

            tokio::select! {
                _ = interval.tick() => {}
                res = shutdown.changed() => {
                    if res.is_err() || *shutdown.borrow() {
                        break;
                    }
                }
            }
        }
    });
}

#[derive(Deserialize)]
pub struct ClaimRequest {
    #[serde(default)]
    pub paths: Vec<String>,
}

/// `POST /api/fs/uploads/claim` — explicitly promotes pending upload folders to committed state.
pub async fn claim_endpoint(State(state): State<FsState>, Json(req): Json<ClaimRequest>) -> impl IntoResponse {
    let dir = state.projects_dir.clone();
    let result = tokio::task::spawn_blocking(move || {
        let borrowed: Vec<&str> = req.paths.iter().map(String::as_str).collect();
        claim_paths(&dir, &borrowed)
    })
    .await;
    match result {
        Ok(claimed) => (StatusCode::OK, Json(json!({"success": true, "claimed": claimed}))).into_response(),
        Err(e) => (
            StatusCode::INTERNAL_SERVER_ERROR,
            Json(json!({"success": false, "error": e.to_string()})),
        )
            .into_response(),
    }
}

/// `POST /api/fs/uploads/sweep` — runs an immediate upload lifecycle sweep and returns reclaimed counts.
pub async fn sweep_endpoint(State(state): State<FsState>) -> impl IntoResponse {
    let dir = state.projects_dir.clone();
    let max_bytes = configured_max_bytes();
    let result = tokio::task::spawn_blocking(move || sweep(&dir, SystemTime::now(), max_bytes)).await;
    match result {
        Ok(report) => (
            StatusCode::OK,
            Json(json!({
                "success": true,
                "partialsRemoved": report.partials_removed,
                "emptyRemoved": report.empty_removed,
                "pendingRemoved": report.pending_removed,
                "lruRemoved": report.lru_removed,
                "reclaimedBytes": report.reclaimed_bytes,
                "remainingBytes": report.remaining_bytes,
            })),
        )
            .into_response(),
        Err(e) => (
            StatusCode::INTERNAL_SERVER_ERROR,
            Json(json!({"success": false, "error": e.to_string()})),
        )
            .into_response(),
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::ffi::CString;
    use std::os::unix::ffi::OsStrExt;
    use std::time::UNIX_EPOCH;

    fn set_age(path: &Path, now: SystemTime, age_secs: u64) {
        let target = now.checked_sub(Duration::from_secs(age_secs)).unwrap_or(UNIX_EPOCH);
        let dur = target.duration_since(UNIX_EPOCH).unwrap_or_default();
        let ts = libc::timespec {
            tv_sec: dur.as_secs() as libc::time_t,
            tv_nsec: dur.subsec_nanos() as libc::c_long,
        };
        let times = [ts, ts];
        let cpath = CString::new(path.as_os_str().as_bytes()).unwrap();
        let rc = unsafe { libc::utimensat(libc::AT_FDCWD, cpath.as_ptr(), times.as_ptr(), libc::AT_SYMLINK_NOFOLLOW) };
        assert_eq!(rc, 0, "utimensat failed for {:?}", path);
    }

    #[test]
    fn sweeps_stale_partials_pending_empty_and_lru_while_protecting_fresh_and_claimed() {
        let tmp = tempfile::tempdir().unwrap();
        let uploads = tmp.path().join(".agclio/uploads");
        let now = SystemTime::now();

        // 1. Stale partial (>1h) inside a fresh committed folder: partial removed, payload kept.
        let f_partial = uploads.join("1111111111111111");
        fs::create_dir_all(&f_partial).unwrap();
        let stale_part = f_partial.join(".agclio-upload-99-1");
        fs::write(&stale_part, b"half").unwrap();
        set_age(&stale_part, now, 3700);
        let good_file = f_partial.join("keep.txt");
        fs::write(&good_file, b"hello").unwrap();

        // 2. Stale uncommitted pending folder (>24h): removed.
        let f_old_pending = uploads.join("2222222222222222");
        fs::create_dir_all(&f_old_pending).unwrap();
        let old_payload = f_old_pending.join("draft.pdf");
        let old_marker = f_old_pending.join(PENDING_MARKER);
        fs::write(&old_payload, vec![b'a'; 100]).unwrap();
        fs::write(&old_marker, b"").unwrap();
        set_age(&old_payload, now, 25 * 3600);
        set_age(&old_marker, now, 25 * 3600);
        set_age(&f_old_pending, now, 25 * 3600);

        // 3. Fresh uncommitted pending folder (2h): kept.
        let f_fresh_pending = uploads.join("3333333333333333");
        fs::create_dir_all(&f_fresh_pending).unwrap();
        let fresh_payload = f_fresh_pending.join("fresh.png");
        let fresh_marker = f_fresh_pending.join(PENDING_MARKER);
        fs::write(&fresh_payload, vec![b'b'; 50]).unwrap();
        fs::write(&fresh_marker, b"").unwrap();
        set_age(&fresh_payload, now, 2 * 3600);
        set_age(&fresh_marker, now, 2 * 3600);
        set_age(&f_fresh_pending, now, 2 * 3600);

        // 4. Claimed folder (>48h): survives 24h pending TTL because `.pending` was unlinked.
        let f_claimed = uploads.join("4444444444444444");
        fs::create_dir_all(&f_claimed).unwrap();
        let claimed_payload = f_claimed.join("sent.bin");
        let claimed_marker = f_claimed.join(PENDING_MARKER);
        fs::write(&claimed_payload, vec![b'c'; 200]).unwrap();
        fs::write(&claimed_marker, b"").unwrap();
        assert_eq!(
            claim_paths(tmp.path(), &["~/.agclio/uploads/4444444444444444/sent.bin"]),
            1
        );
        assert!(!claimed_marker.exists());
        set_age(&claimed_payload, now, 48 * 3600);
        set_age(&f_claimed, now, 48 * 3600);

        // 5. Empty folder (>1h): removed.
        let f_empty = uploads.join("5555555555555555");
        fs::create_dir_all(&f_empty).unwrap();
        set_age(&f_empty, now, 2 * 3600);

        let report = sweep(tmp.path(), now, 10_000);
        assert_eq!(report.partials_removed, 1);
        assert_eq!(report.pending_removed, 1);
        assert_eq!(report.empty_removed, 1);
        assert_eq!(report.lru_removed, 0);
        assert!(!stale_part.exists());
        assert!(good_file.exists());
        assert!(!f_old_pending.exists());
        assert!(f_fresh_pending.exists());
        assert!(f_claimed.exists());
        assert!(!f_empty.exists());

        // 6. Trigger LRU cap (100 bytes): oldest committed folder (`f_claimed`, 200B, 48h old) is evicted,
        // while fresh committed folder (`f_partial`, 5B, <1h old) and fresh pending (`f_fresh_pending`) remain.
        let lru_report = sweep(tmp.path(), now, 100);
        assert_eq!(lru_report.lru_removed, 1);
        assert!(!f_claimed.exists());
        assert!(good_file.exists());
        assert!(f_fresh_pending.exists());
    }

    #[test]
    fn protects_dot_part_user_filenames() {
        assert_eq!(safe_upload_filename("archive.part"), "archive.part.bin");
        assert_eq!(safe_upload_filename("ARCHIVE.PART"), "ARCHIVE.PART.bin");
        assert_eq!(safe_upload_filename("report.pdf"), "report.pdf");
    }
}
