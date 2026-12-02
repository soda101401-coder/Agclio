//! Conservative Linux/Android listener ownership check for an owned Runtime
//! Core tree. Port reachability alone cannot establish a Hub's identity.
//! Based on the existing runtime's proc identity handling and CodexBar's
//! socket inode correlation. Unavailable proc evidence is not readiness.
use std::{
    collections::{BTreeMap, BTreeSet},
    fs,
    io::{self, Read},
    path::{Path, PathBuf},
    os::unix::fs::{MetadataExt, OpenOptionsExt},
    time::{Duration, SystemTime},
};

const MAX_PROCESSES: usize = 32768;
const MAX_FDS: usize = 32768;
const MAX_TCP: u64 = 4 * 1024 * 1024;

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub(crate) struct Identity {
    pub pid: u32,
    start: u64,
}

fn read_bounded(path: &Path, limit: u64) -> io::Result<String> {
    let mut bytes = Vec::new();
    fs::File::open(path)?.take(limit + 1).read_to_end(&mut bytes)?;
    if bytes.len() as u64 > limit {
        return Err(io::Error::other("Hub proc data exceeded limit"));
    }
    String::from_utf8(bytes).map_err(|_| io::Error::other("Invalid Hub proc data"))
}

fn parse_stat(value: &str) -> Option<(u32, u64)> {
    // Field 2 (comm) may contain spaces and parentheses.
    let fields: Vec<_> = value.rsplit_once(')')?.1.split_whitespace().collect();
    Some((fields.get(1)?.parse().ok()?, fields.get(19)?.parse().ok()?))
}

fn identity_at(root: &Path, pid: u32) -> io::Result<(u32, Identity)> {
    let stat = read_bounded(&root.join(pid.to_string()).join("stat"), 8192)?;
    let (parent, start) = parse_stat(&stat).ok_or_else(|| io::Error::other("Invalid process identity"))?;
    Ok((parent, Identity { pid, start }))
}

impl Identity {
    pub(crate) fn capture(pid: u32) -> io::Result<Self> {
        identity_at(Path::new("/proc"), pid).map(|(_, value)| value)
    }

    pub(crate) fn owns(self, pid: u32) -> io::Result<bool> {
        is_descendant(Path::new("/proc"), self, pid).map(|identity| identity.is_some())
    }
}

fn listener_inodes(table: &str, port: u16) -> BTreeSet<u64> {
    table.lines().filter_map(|line| {
        let columns: Vec<_> = line.split_whitespace().collect();
        if columns.get(3)? != &"0A" { return None; }
        let (_, hex_port) = columns.get(1)?.rsplit_once(':')?;
        if u16::from_str_radix(hex_port, 16).ok()? != port { return None; }
        columns.get(9)?.parse().ok()
    }).collect()
}

fn socket_inode(path: &Path) -> Option<u64> {
    path.to_str()?.strip_prefix("socket:[")?.strip_suffix(']')?.parse().ok()
}

fn descendants(root: &Path, owner: Identity) -> io::Result<Vec<Identity>> {
    if identity_at(root, owner.pid)?.1 != owner {
        return Err(io::Error::other("Hub supervisor identity changed"));
    }
    let mut children: BTreeMap<u32, Vec<Identity>> = BTreeMap::new();
    for (index, entry) in fs::read_dir(root)?.enumerate() {
        if index >= MAX_PROCESSES {
            return Err(io::Error::other("Hub process scan exceeded limit"));
        }
        let entry = entry?;
        let Some(pid) = entry.file_name().to_str().and_then(|s| s.parse::<u32>().ok()) else { continue };
        if let Ok((parent, id)) = identity_at(root, pid) {
            children.entry(parent).or_default().push(id);
        }
    }
    let mut tree = vec![owner];
    let mut visited = BTreeSet::from([owner.pid]);
    let mut index = 0;
    while index < tree.len() {
        let parent = tree[index];
        if let Some(items) = children.remove(&parent.pid) {
            for id in items {
                if id.start >= parent.start && visited.insert(id.pid) {
                    tree.push(id);
                }
            }
        }
        index += 1;
    }
    Ok(tree)
}

/// Verify that `pid` is a live strict descendant of `owner` by walking up the
/// parent-PID chain (O(tree depth), typically 2-5 stat reads) instead of
/// scanning the entire `/proc` process table.
fn is_descendant(root: &Path, owner: Identity, pid: u32) -> io::Result<Option<Identity>> {
    if pid == 0 || pid == owner.pid {
        return Ok(None);
    }
    if identity_at(root, owner.pid)?.1 != owner {
        return Err(io::Error::other("Hub supervisor identity changed"));
    }
    let Ok((mut parent, target)) = identity_at(root, pid) else {
        return Ok(None);
    };
    if target.start < owner.start {
        return Ok(None);
    }
    let mut child_start = target.start;
    let mut visited = BTreeSet::from([pid]);
    for _ in 0..64 {
        if parent == owner.pid {
            return if identity_at(root, owner.pid)?.1 == owner {
                Ok(Some(target))
            } else {
                Err(io::Error::other("Hub supervisor identity changed"))
            };
        }
        if parent <= 1 || !visited.insert(parent) {
            return Ok(None);
        }
        let Ok((next_parent, id)) = identity_at(root, parent) else {
            return Ok(None);
        };
        if child_start < id.start || id.start < owner.start {
            return Ok(None);
        }
        child_start = id.start;
        parent = next_parent;
    }
    Ok(None)
}

/// Private AGY daemon discovery records are an alternative to the proc
/// network table on Android, but never an alternative to process identity.
/// A record must be fresh for this launch, private, and name a live member
/// of the captured supervisor tree. The caller still verifies native RPC.
#[derive(Clone, Debug, PartialEq, Eq)]
pub(crate) struct Discovery {
    pub token: String,
    pub version: String,
    pub process: Identity,
    path: PathBuf,
    device: u64,
    inode: u64,
    modified: SystemTime,
}

impl Discovery {
    /// Fast re-validation of a previously verified discovery record without
    /// scanning `/proc` or re-reading the JSON file.
    pub(crate) fn is_still_valid(&self, owner: Identity) -> bool {
        let Ok(current_owner) = Identity::capture(owner.pid) else { return false; };
        if current_owner != owner {
            return false;
        }
        let Ok(current_proc) = Identity::capture(self.process.pid) else { return false; };
        if current_proc != self.process {
            return false;
        }
        let Ok(meta) = fs::symlink_metadata(&self.path) else { return false; };
        let Ok(modified) = meta.modified() else { return false; };
        meta.is_file()
            && meta.uid() == unsafe { libc::geteuid() }
            && meta.mode() & 0o077 == 0
            && meta.dev() == self.device
            && meta.ino() == self.inode
            && modified == self.modified
            && meta.nlink() == 1
    }
}

#[derive(serde::Deserialize)]
#[serde(rename_all = "camelCase")]
struct DiscoveryRecord {
    pid: u32,
    http_port: u16,
    csrf_token: String,
    ls_version: String,
}

fn parse_discovery(bytes: &[u8], port: u16) -> io::Result<DiscoveryRecord> {
    let record: DiscoveryRecord = serde_json::from_slice(bytes)
        .map_err(|_| io::Error::other("Invalid native Hub discovery record"))?;
    if record.pid == 0 || record.http_port != port ||
        record.csrf_token.is_empty() || record.csrf_token.len() > 4096 ||
        record.csrf_token.chars().any(|c| c.is_control() || c.is_whitespace()) ||
        record.ls_version.is_empty() || record.ls_version.len() > 128 ||
        !record.ls_version.bytes().all(|b| b.is_ascii_alphanumeric() || b".-+_".contains(&b)) {
        return Err(io::Error::other("Invalid native Hub discovery identity"));
    }
    Ok(record)
}

pub(crate) fn private_discovery(owner: Identity, home: &Path, port: u16,
    launched: SystemTime) -> io::Result<Discovery> {
    let proc = Path::new("/proc");
    if identity_at(proc, owner.pid)?.1 != owner {
        return Err(io::Error::other("Hub supervisor identity changed"));
    }
    let uid = unsafe { libc::geteuid() };
    if home.canonicalize()? != home || fs::symlink_metadata(home)?.uid() != uid {
        return Err(io::Error::other("Hub HOME identity changed"));
    }
    // Allow 1-second slack for filesystems / PRoot that truncate mtime to whole seconds.
    let freshness_floor = launched.checked_sub(Duration::from_secs(1)).unwrap_or(launched);
    let mut selected: Option<Discovery> = None;
    let mut rejection = "Native Hub discovery file has not appeared";
    // Desktop AGY uses antigravity; CLI may scope discovery by app_data_dir.
    // Neither path is accepted unless the actual native process wrote a fresh
    // private record matching the selected port and supervisor descendants.
    for app in ["antigravity", "antigravity-cli"] {
        let directory = home.join(".gemini").join(app).join("daemon");
        let path = directory.join(format!("hub_{port}.json"));
        let mut file = match fs::OpenOptions::new().read(true)
            .custom_flags(libc::O_NOFOLLOW | libc::O_NONBLOCK | libc::O_CLOEXEC).open(&path) {
            Ok(file) => file,
            Err(e) if e.kind() == io::ErrorKind::NotFound => continue,
            Err(e) => return Err(e),
        };
        if directory.canonicalize()? != directory {
            return Err(io::Error::other("Redirected Hub discovery directory"));
        }
        let meta = file.metadata()?;
        let modified = meta.modified()?;
        if !meta.is_file() || meta.uid() != uid || meta.mode() & 0o077 != 0 ||
            meta.nlink() != 1 || meta.len() > 64 * 1024 {
            rejection = "Native Hub discovery permissions or metadata rejected";
            continue;
        }
        if modified < freshness_floor {
            rejection = "Native Hub discovery is older than this launch";
            continue;
        }
        let mut bytes = Vec::new();
        (&mut file).take(64 * 1024 + 1).read_to_end(&mut bytes)?;
        let after = fs::symlink_metadata(&path)?;
        if bytes.len() as u64 != meta.len() || after.dev() != meta.dev() ||
            after.ino() != meta.ino() || after.modified()? != modified ||
            after.mode() != meta.mode() || after.uid() != uid || after.nlink() != 1 {
            return Err(io::Error::other("Hub discovery changed while reading"));
        }
        let record = match parse_discovery(&bytes, port) {
            Ok(record) => record,
            Err(_) => { rejection = "Native Hub discovery is incomplete or has a different port"; continue; }
        };
        let Some(process) = is_descendant(proc, owner, record.pid)? else {
            rejection = "Native Hub discovery PID is not owned by this launch";
            continue;
        };
        if Identity::capture(process.pid)? != process || Identity::capture(owner.pid)? != owner {
            return Err(io::Error::other("Hub discovery process changed"));
        }
        let candidate = Discovery { token: record.csrf_token, version: record.ls_version,
            process, path, device: meta.dev(), inode: meta.ino(), modified };
        if selected.is_some() {
            return Err(io::Error::other("Ambiguous native Hub discovery"));
        }
        selected = Some(candidate);
    }
    selected.ok_or_else(|| io::Error::other(rejection))
}

/// Return all listeners for the port only when every visible listening
/// socket belongs to the captured supervisor tree. No process is adopted
/// or signalled here. Check again after the HTTP probe.
pub(crate) fn owned_listeners(owner: Identity, port: u16) -> io::Result<BTreeSet<u64>> {
    let root = Path::new("/proc");
    // Read /proc/<pid>/net/tcp* FIRST so Android SELinux PermissionDenied fails
    // immediately without doing a wasted full /proc process scan.
    let net = root.join(owner.pid.to_string()).join("net");
    let mut listeners = BTreeSet::new();
    for name in ["tcp", "tcp6"] {
        let table = read_bounded(&net.join(name), MAX_TCP)?;
        listeners.extend(listener_inodes(&table, port));
    }
    if listeners.is_empty() || listeners.contains(&0) {
        return Err(io::Error::other("Hub listener not confirmed"));
    }
    let tree = descendants(root, owner)?;
    let mut owned = BTreeSet::new();
    let mut count = 0;
    for id in tree {
        let base: PathBuf = root.join(id.pid.to_string());
        if identity_at(root, id.pid).map(|(_, actual)| actual).ok() != Some(id) {
            continue;
        }
        let Ok(entries) = fs::read_dir(base.join("fd")) else { continue };
        let mut process_sockets = BTreeSet::new();
        for entry in entries {
            count += 1;
            if count > MAX_FDS {
                return Err(io::Error::other("Hub descriptor scan exceeded limit"));
            }
            if let Ok(link) = entry.and_then(|entry| fs::read_link(entry.path())) {
                if let Some(inode) = socket_inode(&link) {
                    process_sockets.insert(inode);
                }
            }
        }
        if identity_at(root, id.pid).map(|(_, actual)| actual).ok() == Some(id) {
            owned.extend(process_sockets.intersection(&listeners).copied());
        }
    }
    if owned != listeners || identity_at(root, owner.pid)?.1 != owner {
        return Err(io::Error::other("Hub listener ownership is unconfirmed"));
    }
    Ok(owned)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn parses_listeners_and_ignores_established_sockets() {
        let table = "sl local_address rem_address st tx_queue rx_queue tr tm->when retrnsmt uid timeout inode\n\
  0: 0100007F:04D3 00000000:0000 0A 00000000:00000000 00:00000000 00000000 1000 0 12345\n\
  1: 0100007F:04D3 0100007F:1234 01 00000000:00000000 00:00000000 00000000 1000 0 98765";
        assert_eq!(listener_inodes(table, 1235), BTreeSet::from([12345]));
        assert!(listener_inodes(table, 1236).is_empty());
        assert_eq!(socket_inode(Path::new("socket:[12345]")), Some(12345));
        assert_eq!(socket_inode(Path::new("pipe:[12345]")), None);
    }

    #[test]
    fn discovery_requires_exact_port_pid_and_token() {
        let good = br#"{"pid":123,"httpPort":1235,"httpsPort":4321,"lsVersion":"2.34.0","csrfToken":"test-token"}"#;
        assert!(parse_discovery(good, 1235).is_ok());
        assert!(parse_discovery(good, 1236).is_err());
        assert!(parse_discovery(br#"{"pid":0,"httpPort":1235,"lsVersion":"2.34.0","csrfToken":"test-token"}"#, 1235).is_err());
        assert!(parse_discovery(br#"{"pid":123,"httpPort":1235,"lsVersion":"2.34.0","csrfToken":""}"#, 1235).is_err());
    }

    #[test]
    fn stat_handles_parentheses_and_spaces() {
        let fields = ["S", "42", "0", "0", "0", "0", "0", "0", "0", "0",
            "0", "0", "0", "0", "0", "0", "0", "0", "0", "1234"];
        assert_eq!(parse_stat(&format!("123 (name with ) spaces) {}", fields.join(" "))),
            Some((42, 1234)));
    }

    #[test]
    fn is_descendant_walks_parent_chain_without_full_proc_scan() {
        let dir = tempfile::tempdir().unwrap();
        let make = |pid: u32, ppid: u32, start: u64| {
            let p = dir.path().join(pid.to_string());
            fs::create_dir_all(&p).unwrap();
            let rest = ["0"; 17].join(" ");
            fs::write(p.join("stat"), format!("{pid} (proc) S {ppid} {rest} {start}")).unwrap();
        };
        make(10, 1, 100);   // owner
        make(20, 10, 110);  // child
        make(30, 20, 120);  // grandchild
        make(40, 1, 130);   // unrelated
        make(50, 10, 90);   // impossible start < owner.start (PID reuse)
        let owner = Identity { pid: 10, start: 100 };
        assert_eq!(is_descendant(dir.path(), owner, 30).unwrap(), Some(Identity { pid: 30, start: 120 }));
        assert_eq!(is_descendant(dir.path(), owner, 20).unwrap(), Some(Identity { pid: 20, start: 110 }));
        assert_eq!(is_descendant(dir.path(), owner, 10).unwrap(), None);
        assert_eq!(is_descendant(dir.path(), owner, 40).unwrap(), None);
        assert_eq!(is_descendant(dir.path(), owner, 50).unwrap(), None);
    }
}
