use crate::codex_turn_meta::RolloutPaths;
use sha2::{Digest, Sha256};
use std::{
    ffi::CString,
    fs::{File, OpenOptions},
    io::{self, Write},
    os::{
        fd::{AsRawFd, FromRawFd},
        unix::fs::OpenOptionsExt,
    },
    path::PathBuf,
    sync::atomic::{AtomicU64, Ordering},
};

const DIRECTORY: &str = "agclio-attachments";
static NEXT_ATTACHMENT: AtomicU64 = AtomicU64::new(0);

pub(crate) fn save(home: &RolloutPaths, filename: &str, bytes: &[u8]) -> io::Result<PathBuf> {
    let name = filename.rsplit(['/', '\\']).next().unwrap_or_default();
    let name: String = name
        .chars()
        .take(140)
        .map(|ch| {
            if ch.is_ascii_alphanumeric() || matches!(ch, '.' | '-' | '_') {
                ch
            } else {
                '_'
            }
        })
        .collect();
    if name.is_empty() || name == "." || name == ".." || bytes.is_empty() {
        return Err(io::Error::new(
            io::ErrorKind::InvalidInput,
            "Missing attachment filename or content",
        ));
    }

    let root = OpenOptions::new()
        .read(true)
        .custom_flags(libc::O_DIRECTORY | libc::O_NOFOLLOW)
        .open(&home.host)?;
    let directory = CString::new(DIRECTORY)?;
    if unsafe { libc::mkdirat(root.as_raw_fd(), directory.as_ptr(), 0o700) } < 0 {
        let error = io::Error::last_os_error();
        if error.kind() != io::ErrorKind::AlreadyExists {
            return Err(error);
        }
    }
    let fd = unsafe {
        libc::openat(
            root.as_raw_fd(),
            directory.as_ptr(),
            libc::O_RDONLY | libc::O_CLOEXEC | libc::O_DIRECTORY | libc::O_NOFOLLOW,
        )
    };
    if fd < 0 {
        return Err(io::Error::last_os_error());
    }
    let directory = unsafe { File::from_raw_fd(fd) };

    // Content-hash deduplication: identical attachments reuse the existing file under CODEX_HOME.
    let digest = Sha256::digest(bytes);
    let prefix = hex::encode(&digest[..8]);
    let dedup_name = format!("{prefix}-{name}");
    let target_entry = CString::new(dedup_name.as_str())?;

    let existing_fd = unsafe {
        libc::openat(
            directory.as_raw_fd(),
            target_entry.as_ptr(),
            libc::O_RDONLY | libc::O_CLOEXEC | libc::O_NOFOLLOW,
        )
    };
    if existing_fd >= 0 {
        let existing = unsafe { File::from_raw_fd(existing_fd) };
        if let Ok(meta) = existing.metadata() {
            if meta.is_file() && meta.len() == bytes.len() as u64 {
                return Ok(home.guest.join(DIRECTORY).join(dedup_name));
            }
        }
    }

    let index = NEXT_ATTACHMENT.fetch_add(1, Ordering::Relaxed);
    let tmp_name = format!(".tmp-{}-{index}", std::process::id());
    let tmp_entry = CString::new(tmp_name.as_str())?;
    let fd = unsafe {
        libc::openat(
            directory.as_raw_fd(),
            tmp_entry.as_ptr(),
            libc::O_WRONLY | libc::O_CLOEXEC | libc::O_CREAT | libc::O_EXCL | libc::O_NOFOLLOW,
            0o600,
        )
    };
    if fd < 0 {
        return Err(io::Error::last_os_error());
    }
    let mut file = unsafe { File::from_raw_fd(fd) };
    if let Err(error) = file.write_all(bytes).and_then(|_| file.flush()) {
        unsafe { libc::unlinkat(directory.as_raw_fd(), tmp_entry.as_ptr(), 0) };
        return Err(error);
    }
    drop(file);

    if unsafe {
        libc::renameat(
            directory.as_raw_fd(),
            tmp_entry.as_ptr(),
            directory.as_raw_fd(),
            target_entry.as_ptr(),
        )
    } < 0
    {
        let error = io::Error::last_os_error();
        unsafe { libc::unlinkat(directory.as_raw_fd(), tmp_entry.as_ptr(), 0) };
        return Err(error);
    }

    Ok(home.guest.join(DIRECTORY).join(dedup_name))
}
