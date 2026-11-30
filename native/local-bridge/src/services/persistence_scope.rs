//! Android owns environment selection. The Rust service accepts only a
//! per-request distro ID and derives the existing guest HOME under app storage.
use super::SharedStoreState;
use axum::http::HeaderMap;
use std::{fs, io, os::fd::AsRawFd, os::unix::fs::{MetadataExt,OpenOptionsExt}, path::{Path,PathBuf}, sync::Mutex};

// POSIX locks are process-scoped. Serialize opening/closing the environment
// lease file in this process so one request cannot release another's lock.
static ENVIRONMENT_GATE: Mutex<()> = Mutex::new(());
const HEADER: &str = "x-agclio-persistence-environment";
const IDENTITY: &str = "x-agclio-persistence-home-identity";

fn invalid(message:&str)->io::Error {io::Error::new(io::ErrorKind::InvalidInput,message)}
fn direct_directory(path:&Path)->io::Result<()> {
    if !fs::symlink_metadata(path)?.is_dir() || path.canonicalize()? != path {
        return Err(invalid("unsafe persistence environment directory"));
    }
    Ok(())
}
fn distro(value:&str)->bool {
    value.starts_with("agclio-") && value.len()<=80 &&
        value.bytes().all(|b|b.is_ascii_lowercase()||b.is_ascii_digit()||b==b'-')
}
fn guest_home(base:&Path,id:&str)->io::Result<PathBuf>{
    if !distro(id){return Err(invalid("invalid persistence environment"));}
    let mut path=base.canonicalize()?;
    for part in ["linux-runtimes",id,"rootfs","root"]{
        path.push(part);
        direct_directory(&path)?;
    }
    Ok(path)
}
pub(in crate::services) fn with_memory_scope<T>(state:&SharedStoreState,headers:&HeaderMap,action:impl FnOnce(&SharedStoreState)->io::Result<T>)->io::Result<T>{
    if std::env::var_os("AGCLIO_RUNTIME_CORE").is_none(){
        if headers.contains_key(HEADER)||headers.contains_key(IDENTITY){return Err(invalid("unexpected environment on standalone bridge"));}
        return action(state);
    }
    let id=headers.get(HEADER).and_then(|v|v.to_str().ok())
        .filter(|v|distro(v)).ok_or_else(||invalid("explicit persistence environment required"))?;
    let _guard=ENVIRONMENT_GATE.lock().map_err(|_|io::Error::other("environment gate poisoned"))?;
    let lease_root=PathBuf::from(std::env::var_os("AGCLIO_PERSISTENCE_LEASE_ROOT")
        .ok_or_else(||io::Error::other("persistence lease root not configured"))?);
    direct_directory(&lease_root)?;
    let lease_dir=lease_root.join(id);
    direct_directory(&lease_dir)?;
    let file=fs::OpenOptions::new().read(true).write(true).create(true).mode(0o600)
        .custom_flags(libc::O_NOFOLLOW).open(lease_dir.join("use.lock"))?;
    if !file.metadata()?.is_file(){return Err(invalid("invalid environment lease"));}
    // Same POSIX shared lock as Android LinuxEnvironmentLease. It remains held
    // until the server operation completes, even if the HTTP caller times out.
    let mut lock:libc::flock=unsafe{std::mem::zeroed()};
    lock.l_type=libc::F_RDLCK as _;
    lock.l_whence=libc::SEEK_SET as _;
    if unsafe{libc::fcntl(file.as_raw_fd(),libc::F_SETLK,&lock)}<0{
        return Err(io::Error::new(io::ErrorKind::WouldBlock,"environment maintenance is active or lease unavailable"));
    }
    // The shared use.lock excludes active maintenance, but its owner may
    // have died. Check the durable journal before resolving or editing HOME.
    let maintenance=lease_root.parent().ok_or_else(||invalid("missing lease parent"))?.join("linux-maintenance-v1");
    match fs::symlink_metadata(&maintenance) {
        Ok(_) => {
            direct_directory(&maintenance)?;
            match fs::symlink_metadata(maintenance.join(format!("{id}.json"))) {
                Ok(_) => return Err(io::Error::new(io::ErrorKind::WouldBlock,"interrupted environment maintenance; recover first")),
                Err(e) if e.kind()==io::ErrorKind::NotFound => {},
                Err(e) => return Err(e),
            }
        },
        Err(e) if e.kind()==io::ErrorKind::NotFound => {},
        Err(e) => return Err(e),
    }
    let home=guest_home(&state.home_dir,id)?;
    let meta=fs::metadata(&home)?;
    let identity=format!("{}:{}",meta.dev(),meta.ino());
    if headers.get(IDENTITY).and_then(|v|v.to_str().ok())!=Some(identity.as_str()){
        return Err(io::Error::new(io::ErrorKind::WouldBlock,"persistence HOME was replaced; reopen the page"));
    }
    let scoped=SharedStoreState{home_dir:home};
    action(&scoped)
}
#[cfg(test)]
mod tests{
    use super::*;
    #[test]
    fn guest_mapping_never_uses_host_home_or_other_distro(){
        let temp=tempfile::tempdir().unwrap();
        let root=temp.path().canonicalize().unwrap();
        let home=root.join("linux-runtimes/agclio-test/rootfs/root");
        fs::create_dir_all(&home).unwrap();
        assert_eq!(guest_home(&root,"agclio-test").unwrap(),home);
        assert!(guest_home(&root,"agclio-other").is_err());
        assert!(guest_home(&root,"../agclio-test").is_err());
        fs::remove_dir(&home).unwrap();
        std::os::unix::fs::symlink(&root,&home).unwrap();
        assert!(guest_home(&root,"agclio-test").is_err());
    }
}
