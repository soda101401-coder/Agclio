//! Pending callback accounting and shared attachment path mapping.
use super::*;
use std::os::unix::fs::OpenOptionsExt;

const MAX_PENDING_BYTES: usize = 2 * 1024 * 1024;

// Callbacks are replayed by the transport. Here only account for their size.
#[derive(Default)]
pub(super) struct Feedback {
    pending: BTreeMap<String, usize>,
    pending_bytes: usize,
}

impl Feedback {
    pub(super) fn pending_insert(&mut self, id: &str, v: &Value) -> io::Result<()> {
        let bytes = serde_json::to_vec(v)?.len();
        if bytes > MAX_PENDING_BYTES.saturating_sub(self.pending_bytes) {
            return Err(invalid("Claude pending callback snapshot exceeds limit"));
        }
        self.pending.insert(id.to_owned(), bytes);
        self.pending_bytes += bytes;
        Ok(())
    }

    pub(super) fn pending_remove(&mut self, id: &str) {
        if let Some(bytes) = self.pending.remove(id) {
            self.pending_bytes -= bytes;
        }
    }

    pub(super) fn close(&mut self) {
        self.pending.clear();
        self.pending_bytes = 0;
    }
}

// The Android runtime owns staging and supplies the host/guest mapping of
// a pre-created session directory. Public FS streaming uploads already exist;
// do not implement another base64 uploader or infer guest paths from host paths.
#[derive(Clone,Deserialize)]
#[serde(deny_unknown_fields)]
pub(super) struct AttachmentMapping { host_dir:PathBuf, guest_dir:PathBuf }
impl AttachmentMapping {
    pub(super) fn guest_path(&self,id:&str)->io::Result<String> {
        if !valid_session(id)||!self.host_dir.is_absolute()||!self.guest_dir.is_absolute()
            ||self.host_dir.file_name().and_then(|v|v.to_str())!=Some(id)
            ||self.guest_dir.file_name().and_then(|v|v.to_str())!=Some(id)
            ||self.guest_dir.components().any(|c|matches!(c,std::path::Component::ParentDir)) {
            return Err(invalid("Invalid Claude session attachment mapping"));
        }
        let dir=std::fs::OpenOptions::new().read(true).custom_flags(libc::O_DIRECTORY|libc::O_NOFOLLOW).open(&self.host_dir)?;
        if !dir.metadata()?.is_dir(){return Err(invalid("Claude attachment directory missing"));}
        self.guest_dir.to_str().map(str::to_owned).filter(|s|!s.contains('\0')).ok_or_else(||invalid("Invalid guest attachment path"))
    }
}
#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn cancellation_removes_pending_snapshot() {
        let mut f=Feedback::default();
        f.pending_insert("x",&json!({"type":"control_request","request_id":"x"})).unwrap();
        f.pending_remove("x");
        assert!(f.pending.is_empty());assert_eq!(f.pending_bytes,0);
    }
}
