use crate::codex_turn_meta::RolloutPaths;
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
    time::{SystemTime, UNIX_EPOCH},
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
    let time = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .unwrap_or_default()
        .as_millis();
    let index = NEXT_ATTACHMENT.fetch_add(1, Ordering::Relaxed);
    let name = format!("{time}-{}-{index}-{name}", std::process::id());
    let entry = CString::new(name.as_str())?;
    let fd = unsafe {
        libc::openat(
            directory.as_raw_fd(),
            entry.as_ptr(),
            libc::O_WRONLY | libc::O_CLOEXEC | libc::O_CREAT | libc::O_EXCL | libc::O_NOFOLLOW,
            0o600,
        )
    };
    if fd < 0 {
        return Err(io::Error::last_os_error());
    }
    let mut file = unsafe { File::from_raw_fd(fd) };
    if let Err(error) = file.write_all(bytes) {
        unsafe { libc::unlinkat(directory.as_raw_fd(), entry.as_ptr(), 0) };
        return Err(error);
    }
    Ok(home.guest.join(DIRECTORY).join(name))
}
