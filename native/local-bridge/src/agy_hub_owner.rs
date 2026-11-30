//! Conservative Linux/Android listener ownership check for an owned Runtime
//! Core tree. Port reachability alone cannot establish a Hub's identity.
//! Based on the existing runtime's proc identity handling and CodexBar's
//! socket inode correlation. Unavailable proc evidence is not readiness.
use std::{
    collections::{BTreeMap, BTreeSet},
    fs,
    io::{self, Read},
    path::{Path, PathBuf},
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

/// Return all listeners for the port only when every visible listening
/// socket belongs to the captured supervisor tree. No process is adopted
/// or signalled here. Check again after the HTTP probe.
pub(crate) fn owned_listeners(owner: Identity, port: u16) -> io::Result<BTreeSet<u64>> {
    let root = Path::new("/proc");
    let tree = descendants(root, owner)?;
    let net = root.join(owner.pid.to_string()).join("net");
    let mut listeners = BTreeSet::new();
    for name in ["tcp", "tcp6"] {
        let table = read_bounded(&net.join(name), MAX_TCP)?;
        listeners.extend(listener_inodes(&table, port));
    }
    if listeners.is_empty() || listeners.contains(&0) {
        return Err(io::Error::other("Hub listener not confirmed"));
    }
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
    fn stat_handles_parentheses_and_spaces() {
        let fields = ["S", "42", "0", "0", "0", "0", "0", "0", "0", "0",
            "0", "0", "0", "0", "0", "0", "0", "0", "0", "1234"];
        assert_eq!(parse_stat(&format!("123 (name with ) spaces) {}", fields.join(" "))),
            Some((42, 1234)));
    }
}
