//! Android owns environment selection. The Rust service accepts only a
//! per-request distro ID and derives the existing guest HOME under app storage.
use super::SharedStoreState;
use axum::http::HeaderMap;
use std::{fs, io, os::fd::AsRawFd, os::unix::fs::{MetadataExt,OpenOptionsExt}, path::{Path,PathBuf}, sync::Mutex};

// Keep persistence requests serialized across environments. The lease itself
// uses an open-file-description lock, so unrelated host requests closing an
// fd for the same inode cannot release this worker's ownership.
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
    let mut path=base.canonicalize()?;
    if id=="termux"{path.push("home");direct_directory(&path)?;return Ok(path);}
    if !distro(id){return Err(invalid("invalid persistence environment"));}
    for part in ["linux-runtimes",id,"rootfs","root"]{
        path.push(part);
        direct_directory(&path)?;
    }
    Ok(path)
}

// Restore needs more than a per-HOME persistence mutex: the shared worktree
// may be used by another independent distro. Hold each installed distro's
// owner/use locks exclusively until the restore and its Git children finish.
fn lock_file(directory:&Path,name:&str,exclusive:bool)->io::Result<fs::File>{
    let file=fs::OpenOptions::new().read(true).write(true).create(true).mode(0o600)
        .custom_flags(libc::O_NOFOLLOW).open(directory.join(name))?;
    let meta=file.metadata()?;
    if !meta.is_file() || meta.uid()!=unsafe{libc::geteuid()} || meta.nlink()!=1{
        return Err(invalid("invalid environment lease"));
    }
    let mut lock:libc::flock=unsafe{std::mem::zeroed()};
    lock.l_type=if exclusive{libc::F_WRLCK as _}else{libc::F_RDLCK as _};
    lock.l_whence=libc::SEEK_SET as _;
    // Match runtime-core session ownership: OFD locks conflict with the JVM's
    // POSIX locks as well as other OFD locks, and survive unrelated fd closes.
    // Never downgrade to a process-scoped lock on an unsupported kernel.
    if unsafe{libc::fcntl(file.as_raw_fd(),libc::F_OFD_SETLK,&lock)}<0{
        let error=io::Error::last_os_error();
        if matches!(error.raw_os_error(),Some(libc::EACCES)|Some(libc::EAGAIN)){
            return Err(io::Error::new(io::ErrorKind::WouldBlock,"environment is in use; stop agents and terminals before restoring"));
        }
        return Err(error);
    }
    Ok(file)
}
fn check_maintenance(lease_root:&Path,id:&str)->io::Result<()>{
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
    Ok(())
}
// Unpublished ticket stages cannot launch a runtime. Only the exact
// Android-generated UUID name and a regular file are eligible for cleanup.
fn unpublished_ticket(name:&str)->bool{
    let Some(id)=name.strip_prefix(".pending-execution-") else{return false;};
    id.len()==36 && id.bytes().enumerate().all(|(i,b)|
        if matches!(i,8|13|18|23){b==b'-'}else{b.is_ascii_digit()||matches!(b,b'a'..=b'f')})
}
fn exclusive_leases(lease_root:&Path,selected:&str)->io::Result<Vec<fs::File>>{
    // Pin publication of new environment directories before enumerating.
    // Android takes a shared lock on this exact inode while publishing a
    // directory. The lock remains held until the restore worker returns.
    let parent=lease_root.parent().ok_or_else(||invalid("missing lease root parent"))?;
    let admission=lock_file(parent,"linux-environment-admission-v1.lock",true)?;
    let mut ids=std::collections::BTreeSet::new();
    ids.insert(selected.to_owned());
    for entry in fs::read_dir(lease_root)?{
        let entry=entry?;
        let id=entry.file_name().into_string().map_err(|_|invalid("invalid environment lease name"))?;
        if (id!="termux"&&!distro(&id))||!entry.file_type()?.is_dir(){return Err(invalid("invalid environment lease directory"));}
        ids.insert(id);
    }
    let mut held=vec![admission];
    for id in ids{
        let dir=lease_root.join(&id);
        direct_directory(&dir)?;
        held.push(lock_file(&dir,"owner.lock",true)?);
        held.push(lock_file(&dir,"use.lock",true)?);
        for entry in fs::read_dir(&dir)?{
            let entry=entry?;
            let name=entry.file_name();
            if name.to_str().is_some_and(unpublished_ticket) && entry.file_type()?.is_file(){
                fs::remove_file(entry.path())?;
                continue;
            }
            if name!="use.lock"&&name!="owner.lock"&&name!="dns.lock"{
                return Err(io::Error::new(io::ErrorKind::WouldBlock,"unconfirmed runtime execution; recover execution tickets before restoring"));
            }
        }
        check_maintenance(lease_root,&id)?;
    }
    Ok(held)
}

/// Shared admission for native public-service work that can mutate the
/// shared project without an Android environment record. The owner must hold
/// this guard until all supervised children have exited, including on errors.
/// Checkpoint Git already runs under the outer exclusive scope; never nest it.
pub(in crate::services) fn acquire_shared_project_use()->io::Result<Option<fs::File>>{
    if std::env::var_os("AGCLIO_RUNTIME_CORE").is_none(){return Ok(None);}
    let root=PathBuf::from(std::env::var_os("AGCLIO_PERSISTENCE_LEASE_ROOT")
        .ok_or_else(||invalid("persistence lease root not configured"))?);
    let parent=root.parent().ok_or_else(||invalid("missing lease root parent"))?;
    direct_directory(parent)?;
    Ok(Some(lock_file(parent,"linux-environment-admission-v1.lock",false)?))
}

/// Exact inode path also passed to Runtime Core. Both processes hold an OFD
/// shared lock, so cancellation or bridge shutdown cannot release admission
/// while the native supervisor is still reaping its process tree.
pub(in crate::services) fn shared_project_admission_lock_path()->io::Result<Option<PathBuf>>{
    if std::env::var_os("AGCLIO_RUNTIME_CORE").is_none(){return Ok(None);}
    let root=PathBuf::from(std::env::var_os("AGCLIO_PERSISTENCE_LEASE_ROOT")
        .ok_or_else(||invalid("persistence lease root not configured"))?);
    let parent=root.parent().ok_or_else(||invalid("missing lease root parent"))?;
    direct_directory(parent)?;
    Ok(Some(parent.join("linux-environment-admission-v1.lock")))
}

// Older persistent tmux servers are not owned by a Runtime Core record.
// Do not allow a cross-environment restore while the known socket remains.
// An absent socket alone is not cleanup proof; also check visible same-UID
// processes after acquiring the global and per-environment locks.
fn check_legacy_tmux(base:&Path)->io::Result<()>{
    let socket=base.join("usr/tmp/agclio-pty.sock");
    match fs::symlink_metadata(socket){
        Ok(_)=>Err(io::Error::new(io::ErrorKind::WouldBlock,"persistent Termux terminal server is present; close its sessions and confirm cleanup before restoring")),
        Err(e) if e.kind()==io::ErrorKind::NotFound=>Ok(()),
        Err(e)=>Err(e),
    }
}

// /proc/<pid>/stat's comm may contain spaces and right parentheses. Read
// fields after the LAST right parenthesis; state is field 3 and starttime
// is field 22. A zombie has already stopped executing, unlike an empty
// cmdline (which alone is not evidence of exit).
fn app_process_executable(path: Option<&Path>) -> bool {
    path.and_then(Path::file_name).and_then(|name| name.to_str())
        .is_some_and(|name| matches!(name, "app_process" | "app_process32" | "app_process64"))
}

fn executable_matches(path: Option<&Path>, expected: &Path) -> bool {
    path.and_then(|value| value.canonicalize().ok()).is_some_and(|value| value == expected)
}

#[cfg(any(target_os="android",test))]
fn process_stat(stat:&str)->io::Result<(&str,u32,u64)>{
    let fields=stat.rsplit_once(')').ok_or_else(||invalid("invalid process stat"))?.1;
    let mut fields=fields.split_whitespace();
    let state=fields.next().filter(|s|s.len()==1).ok_or_else(||invalid("invalid process state"))?;
    let parent=fields.next().and_then(|s|s.parse().ok()).ok_or_else(||invalid("invalid process parent"))?;
    let start=fields.nth(17).and_then(|s|s.parse().ok()).ok_or_else(||invalid("invalid process start identity"))?;
    Ok((state,parent,start))
}

// Legacy detached processes may outlive their socket and the application
// upgrade. After taking every execution lease, independently inspect visible
// same-UID processes. Never signal them or infer cleanup from missing sockets.
#[cfg(target_os="android")]
fn check_unowned_processes(base:&Path)->io::Result<()>{
    let app=base.canonicalize()?.parent().and_then(Path::file_name)
        .and_then(|n|n.to_str()).ok_or_else(||invalid("missing application identity"))?.to_owned();
    let uid=unsafe{libc::geteuid()};
    let self_pid=std::process::id();
    let core=PathBuf::from(std::env::var_os("AGCLIO_RUNTIME_CORE")
        .ok_or_else(||invalid("runtime core is unavailable"))?).canonicalize()?;
    // The bridge itself is a child of Runtime Core's outer/worker pair.
    // Only its actual ancestor supervisors are infrastructure, not arbitrary
    // processes with the same executable name or a different service record.
    let mut ancestors=std::collections::BTreeSet::new();
    let mut ancestor=unsafe{libc::getppid()} as u32;
    for _ in 0..8{
        if ancestor<=1 || ancestors.contains(&ancestor){break;}
        let process=PathBuf::from(format!("/proc/{ancestor}"));
        let executable=fs::read_link(process.join("exe")).ok();
        let cmd=fs::read(process.join("cmdline")).unwrap_or_default();
        let first=cmd.split(|b|*b==0).next().and_then(|v|std::str::from_utf8(v).ok()).unwrap_or("");
        if !Path::new(first).canonicalize().is_ok_and(|path|path==core) &&
            !executable_matches(executable.as_deref(),&core){break;}
        ancestors.insert(ancestor);
        let stat=fs::read_to_string(process.join("stat"))?;
        ancestor=process_stat(&stat)?.1;
        if ancestor<=1{break;}
        // Stop at the first non-supervisor (normally the app JVM) on the
        // next iteration; never walk into the system zygote's ancestry.
    }
    for entry in fs::read_dir("/proc")?{
        let entry=entry?;
        let Some(pid)=entry.file_name().to_str().and_then(|n|n.parse::<u32>().ok()) else{continue;};
        if pid==self_pid{continue;}
        let path=entry.path();
        let meta=match fs::metadata(&path){
            Ok(meta)=>meta,
            Err(e) if e.kind()==io::ErrorKind::NotFound=>continue,
            Err(e)=>return Err(e),
        };
        if meta.uid()!=uid{continue;}
        let stat=match fs::read_to_string(path.join("stat")){
            Ok(stat)=>stat,
            Err(e) if e.kind()==io::ErrorKind::NotFound=>continue,
            Err(e)=>return Err(e),
        };
        let (state,_,start)=process_stat(&stat)?;
        if matches!(state,"Z"|"X"|"x"){continue;}
        let executable=fs::read_link(path.join("exe")).ok();
        let cmd=match fs::read(path.join("cmdline")){
            Ok(cmd)=>cmd,
            Err(e) if e.kind()==io::ErrorKind::NotFound=>continue,
            Err(_) if app_process_executable(executable.as_deref())=>continue,
            Err(_) if ancestors.contains(&pid) && executable_matches(executable.as_deref(),&core)=>Vec::new(),
            Err(_)=>return Err(io::Error::new(io::ErrorKind::WouldBlock,"cannot verify same-UID process ownership; retry after stopping local tasks")),
        };
        // Do not use an infrastructure exemption for a reused PID.
        let observed=match fs::read_to_string(path.join("stat")){
            Ok(stat)=>stat,
            Err(e) if e.kind()==io::ErrorKind::NotFound=>continue,
            Err(e)=>return Err(e),
        };
        let (state,_,observed_start)=process_stat(&observed)?;
        if matches!(state,"Z"|"X"|"x"){continue;}
        if observed_start!=start{
            return Err(io::Error::new(io::ErrorKind::WouldBlock,"local process identity changed; retry restore"));
        }
        let first=cmd.split(|b|*b==0).next().unwrap_or_default();
        let title=std::str::from_utf8(first).unwrap_or("");
        if ancestors.contains(&pid) &&
            (Path::new(title).canonicalize().is_ok_and(|path|path==core) ||
                executable_matches(executable.as_deref(),&core)) {
            if executable.as_deref().is_some_and(|exe| !executable_matches(Some(exe),&core)){
                return Err(invalid("Runtime supervisor executable changed"));
            }
            continue;
        }
        let app_process=title==app || title.strip_prefix(app.as_str()).is_some_and(|rest|rest.starts_with(':')) ||
            (title.is_empty() && app_process_executable(executable.as_deref()));
        if app_process{
            // SELinux may hide /proc/<pid>/exe. A readable executable must
            // agree with Android's app_process runtime; otherwise fail closed.
            if executable.as_deref().is_some_and(|exe| !app_process_executable(Some(exe))){
                return Err(io::Error::new(io::ErrorKind::WouldBlock,format!("unowned local process {pid}; stop local tasks before restoring")));
            }
            continue;
        }
        if !path.exists(){continue;}
        return Err(io::Error::new(io::ErrorKind::WouldBlock,format!("unowned local process {pid}; stop local tasks before restoring")));
    }
    Ok(())
}
#[cfg(not(target_os="android"))]
fn check_unowned_processes(_base:&Path)->io::Result<()>{Ok(())}

/// Exclusive restoration admission for the Android-hosted shared worktree.
/// Keep the returned guards alive through the complete mutation and child
/// cleanup. Standalone remote bridges retain their independent contract.
pub(in crate::services) fn acquire_restore(lease_root:&Path,selected:&str,base:&Path)->io::Result<Vec<fs::File>>{
    let guards=exclusive_leases(lease_root,selected)?;
    check_unowned_processes(base)?;
    if let Err(error)=check_legacy_tmux(base){
        if error.kind()!=io::ErrorKind::WouldBlock{return Err(error);}
        // All execution locks remain held. Reuse Runtime Core's exact
        // socket inode and process validation; do not unlink blindly.
        let core=std::env::var_os("AGCLIO_RUNTIME_CORE")
            .ok_or_else(||invalid("runtime core is unavailable"))?;
        let status=std::process::Command::new(core)
            .arg("tmux-recover-socket-v1").arg(base)
            .env_clear().stdin(std::process::Stdio::null())
            .stdout(std::process::Stdio::null()).stderr(std::process::Stdio::null()).status()?;
        if !status.success(){return Err(error);}
        check_legacy_tmux(base)?;
    }
    Ok(guards)
}

pub(in crate::services) fn with_memory_scope<T>(state:&SharedStoreState,headers:&HeaderMap,action:impl FnOnce(&SharedStoreState)->io::Result<T>)->io::Result<T>{
    with_scope(state,headers,false,action)
}
pub(in crate::services) fn with_scope<T>(state:&SharedStoreState,headers:&HeaderMap,restore:bool,action:impl FnOnce(&SharedStoreState)->io::Result<T>)->io::Result<T>{
    if std::env::var_os("AGCLIO_RUNTIME_CORE").is_none(){
        if headers.contains_key(HEADER)||headers.contains_key(IDENTITY){return Err(invalid("unexpected environment on standalone bridge"));}
        return action(state);
    }
    if !restore && !headers.contains_key(HEADER) && !headers.contains_key(IDENTITY) {
        return action(state);
    }
    let id=headers.get(HEADER).and_then(|v|v.to_str().ok())
        .filter(|v|*v=="termux"||distro(v)).ok_or_else(||invalid("explicit persistence environment required"))?;
    let _guard=ENVIRONMENT_GATE.lock().map_err(|_|io::Error::other("environment gate poisoned"))?;
    let lease_root=PathBuf::from(std::env::var_os("AGCLIO_PERSISTENCE_LEASE_ROOT")
        .ok_or_else(||io::Error::other("persistence lease root not configured"))?);
    direct_directory(&lease_root)?;
    let lease_dir=lease_root.join(id);
    direct_directory(&lease_dir)?;
    // Shared reads/writes exclude maintenance. Restore excludes all known
    // independent runtime sessions and stale execution tickets as well.
    // These guards are retained past HTTP cancellation, until worker return.
    let _leases=if restore{acquire_restore(&lease_root,id,&state.home_dir)?}
        else{vec![lock_file(&lease_dir,"use.lock",false)?]};
    check_maintenance(&lease_root,id)?;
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
    fn proc_executable_fallback_recognizes_android_runtime() {
        assert!(app_process_executable(Some(Path::new("/system/bin/app_process64"))));
        assert!(app_process_executable(Some(Path::new("/system/bin/app_process32"))));
        assert!(!app_process_executable(Some(Path::new("/data/local/tmp/agent"))));
        let shell = Path::new("/bin/sh");
        let canonical_shell = shell.canonicalize().unwrap();
        let other = std::env::current_exe().unwrap().canonicalize().unwrap();
        assert!(executable_matches(Some(shell), &canonical_shell));
        assert!(!executable_matches(Some(shell), &other));
    }
    #[test]
    fn process_stat_distinguishes_zombies_and_preserves_identity(){
        // fields 5 through 21 are seventeen values.
        let suffix=std::iter::repeat_n("0",17).collect::<Vec<_>>().join(" ");
        let running=format!("123 (agent ) worker) R 42 {suffix} 91823");
        assert_eq!(process_stat(&running).unwrap(),("R",42,91823));
        let zombie=format!("123 (agent) Z 42 {suffix} 91823");
        assert_eq!(process_stat(&zombie).unwrap(),("Z",42,91823));
        assert!(process_stat("123 (truncated) R 42").is_err());
    }
    #[test]
    fn ordinary_project_admission_blocks_restore_until_worker_releases(){
        let temp=tempfile::tempdir().unwrap();
        let root=temp.path().canonicalize().unwrap().join("leases");
        fs::create_dir_all(root.join("termux")).unwrap();
        let writer=lock_file(root.parent().unwrap(),"linux-environment-admission-v1.lock",false).unwrap();
        assert_eq!(exclusive_leases(&root,"termux").unwrap_err().kind(),io::ErrorKind::WouldBlock);
        drop(writer);
        let restore=exclusive_leases(&root,"termux").unwrap();
        assert_eq!(lock_file(root.parent().unwrap(),"linux-environment-admission-v1.lock",false).unwrap_err().kind(),io::ErrorKind::WouldBlock);
        drop(restore);
        assert!(lock_file(root.parent().unwrap(),"linux-environment-admission-v1.lock",false).is_ok());
    }
    #[test]
    fn restore_lease_survives_unrelated_descriptor_close(){
        let temp=tempfile::tempdir().unwrap();
        let root=temp.path();
        let restore=lock_file(root,"use.lock",true).unwrap();
        let unrelated=fs::File::open(root.join("use.lock")).unwrap();
        drop(unrelated);
        assert_eq!(lock_file(root,"use.lock",false).unwrap_err().kind(),io::ErrorKind::WouldBlock);
        drop(restore);
        let reader=lock_file(root,"use.lock",false).unwrap();
        assert_eq!(lock_file(root,"use.lock",true).unwrap_err().kind(),io::ErrorKind::WouldBlock);
        drop(reader);
        assert!(lock_file(root,"use.lock",true).is_ok());
    }
    #[test]
    fn linux_restore_conflicts_with_termux_execution_lease(){
        let temp=tempfile::tempdir().unwrap();
        let root=temp.path().canonicalize().unwrap().join("leases");
        fs::create_dir(&root).unwrap();
        for id in ["termux","agclio-test"]{fs::create_dir(root.join(id)).unwrap();}
        let running=lock_file(&root.join("termux"),"use.lock",false).unwrap();
        assert_eq!(exclusive_leases(&root,"agclio-test").unwrap_err().kind(),io::ErrorKind::WouldBlock);
        drop(running);
        let held=exclusive_leases(&root,"agclio-test").unwrap();
        assert_eq!(lock_file(root.parent().unwrap(),"linux-environment-admission-v1.lock",false).unwrap_err().kind(),io::ErrorKind::WouldBlock);
        assert_eq!(lock_file(&root.join("termux"),"use.lock",false).unwrap_err().kind(),io::ErrorKind::WouldBlock);
        drop(held);
        assert!(lock_file(&root.join("termux"),"use.lock",false).is_ok());
    }
    #[test]
    fn legacy_tmux_socket_blocks_cross_environment_restore(){
        let temp=tempfile::tempdir().unwrap();
        let root=temp.path();
        let dir=root.join("usr/tmp");
        fs::create_dir_all(&dir).unwrap();
        assert!(check_legacy_tmux(root).is_ok());
        let socket=dir.join("agclio-pty.sock");
        let server=std::os::unix::net::UnixListener::bind(&socket).unwrap();
        assert_eq!(check_legacy_tmux(root).unwrap_err().kind(),io::ErrorKind::WouldBlock);
        drop(server);
        // Stale socket is not evidence that the old daemon tree was reaped.
        assert_eq!(check_legacy_tmux(root).unwrap_err().kind(),io::ErrorKind::WouldBlock);
        fs::remove_file(socket).unwrap();
        assert!(check_legacy_tmux(root).is_ok());
    }
    #[test]
    fn guest_mapping_never_uses_host_home_or_other_distro(){
        let temp=tempfile::tempdir().unwrap();
        let root=temp.path().canonicalize().unwrap();
        let termux=root.join("home");
        fs::create_dir(&termux).unwrap();
        assert_eq!(guest_home(&root,"termux").unwrap(),termux);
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
