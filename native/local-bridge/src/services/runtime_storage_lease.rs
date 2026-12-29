//! Shared native owner/use locks for the APP's actual environment storage.
use super::{fs_actions::open_directory, fs_stream::open_at};
use std::{
    ffi::OsStr,
    fs::File,
    io,
    os::{fd::AsRawFd, unix::fs::MetadataExt},
    path::Path,
};

fn invalid() -> io::Error {
    io::Error::new(
        io::ErrorKind::InvalidInput,
        "Invalid native environment lease",
    )
}

pub(super) fn shared_lock(dir: &File, name: &str, create: bool) -> io::Result<File> {
    let file = open_at(
        dir,
        OsStr::new(name),
        libc::O_RDWR | libc::O_NONBLOCK | if create { libc::O_CREAT } else { 0 },
        0o600,
    )?;
    let meta = file.metadata()?;
    if !meta.is_file() || meta.nlink() != 1 || meta.uid() != unsafe { libc::geteuid() } {
        return Err(invalid());
    }
    let mut lock: libc::flock = unsafe { std::mem::zeroed() };
    lock.l_type = libc::F_RDLCK as _;
    lock.l_whence = libc::SEEK_SET as _;
    if unsafe { libc::fcntl(file.as_raw_fd(), libc::F_OFD_SETLK, &lock) } != 0 {
        return Err(io::Error::new(
            io::ErrorKind::WouldBlock,
            "Runtime maintenance is active",
        ));
    }
    Ok(file)
}

// APP useDirectory holds the owner and use POSIX shared locks. Match that
// contract for a direct native edit; historical maintenance markers are not
// an admission gate once both real locks have been acquired.
pub(crate) fn lock_runtime_use(leases: &Path, environment: &str) -> io::Result<(File, File)> {
    if environment.is_empty()
        || environment.contains('/')
        || environment == "."
        || environment == ".."
    {
        return Err(invalid());
    }
    let backup = leases.parent().ok_or_else(invalid)?;
    let runtime_dir = open_directory(backup, &leases.join(environment))?;
    let owner = shared_lock(&runtime_dir, "owner.lock", false)?;
    let usage = shared_lock(&runtime_dir, "use.lock", false)?;
    Ok((owner, usage))
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn shared_owner_and_use_are_required_but_stale_marker_is_not_a_gate() {
        let root = tempfile::tempdir().unwrap();
        let leases = root.path().join("linux-environment-leases-v1");
        let env = leases.join("termux");
        std::fs::create_dir_all(&env).unwrap();
        File::create(env.join("owner.lock")).unwrap();
        File::create(env.join("use.lock")).unwrap();
        std::fs::create_dir_all(root.path().join("linux-maintenance-v1")).unwrap();
        File::create(root.path().join("linux-maintenance-v1/termux.json")).unwrap();
        let handles = lock_runtime_use(&leases, "termux").unwrap();
        let writer = std::fs::OpenOptions::new()
            .read(true)
            .write(true)
            .open(env.join("owner.lock"))
            .unwrap();
        let mut lock: libc::flock = unsafe { std::mem::zeroed() };
        lock.l_type = libc::F_WRLCK as _;
        lock.l_whence = libc::SEEK_SET as _;
        assert_ne!(
            unsafe { libc::fcntl(writer.as_raw_fd(), libc::F_OFD_SETLK, &lock) },
            0
        );
        drop(handles);
        assert_eq!(
            unsafe { libc::fcntl(writer.as_raw_fd(), libc::F_OFD_SETLK, &lock) },
            0
        );
        assert!(lock_runtime_use(&leases, "termux").is_err());
        assert!(lock_runtime_use(&leases, "../termux").is_err());
    }
}
