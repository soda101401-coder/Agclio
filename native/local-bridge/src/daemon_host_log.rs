use std::{
    fs::{self, OpenOptions},
    os::unix::fs::OpenOptionsExt,
    path::{Path, PathBuf},
};
use tokio::io::AsyncWriteExt;

const REDACT_OVERLAP_BYTES: usize = 256;

pub(super) fn drain_redacted_chunk(pending: &mut Vec<u8>, chunk: &[u8]) -> Vec<u8> {
    pending.extend_from_slice(chunk);
    if let Some(last_nl) = pending.iter().rposition(|&b| b == b'\n') {
        let ready = super::redact_secrets(&String::from_utf8_lossy(&pending[..=last_nl]));
        pending.drain(..=last_nl);
        return ready.into_bytes();
    }
    if pending.len() > super::MAX_LINE_BUFFER_BYTES {
        let safe_end = pending.len().saturating_sub(REDACT_OVERLAP_BYTES);
        let split_at = pending[..safe_end]
            .iter()
            .rposition(|b| b.is_ascii_whitespace())
            .map(|idx| idx + 1)
            .unwrap_or(safe_end);
        if split_at > 0 {
            let ready = super::redact_secrets(&String::from_utf8_lossy(&pending[..split_at]));
            pending.drain(..split_at);
            return ready.into_bytes();
        }
    }
    Vec::new()
}

pub(super) fn flush_redacted_pending(pending: &mut Vec<u8>) -> Vec<u8> {
    if pending.is_empty() {
        return Vec::new();
    }
    let ready = super::redact_secrets(&String::from_utf8_lossy(pending));
    pending.clear();
    ready.into_bytes()
}

fn rotated_log_path(log_path: &Path) -> PathBuf {
    let mut os = log_path.as_os_str().to_os_string();
    os.push(".1");
    PathBuf::from(os)
}

pub(super) async fn write_rotating_log(
    log: &mut Option<tokio::fs::File>,
    log_path: &Path,
    written: &mut usize,
    max_segment_bytes: usize,
    bytes: &[u8],
) {
    if bytes.is_empty() || max_segment_bytes == 0 {
        return;
    }
    let Some(active) = log.as_mut() else { return; };
    if *written > 0 && written.saturating_add(bytes.len()) > max_segment_bytes {
        let _ = active.flush().await;
        *log = None;
        let rotated = rotated_log_path(log_path);
        let _ = fs::rename(log_path, &rotated);
        match OpenOptions::new().write(true).create(true).truncate(true).mode(0o600).open(log_path) {
            Ok(fresh) => {
                *log = Some(tokio::fs::File::from_std(fresh));
                *written = 0;
            }
            Err(_) => return,
        }
    }
    if let Some(active) = log.as_mut() {
        let slice = if bytes.len() > max_segment_bytes {
            &bytes[bytes.len() - max_segment_bytes..]
        } else {
            bytes
        };
        if active.write_all(slice).await.is_ok() {
            *written = written.saturating_add(slice.len());
        } else {
            *log = None;
        }
    }
}
