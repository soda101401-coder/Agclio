use super::model::{
    MailboxStatus, PersistedControlState, RecoveryStats, SCHEMA_VERSION, TaskStatus,
    TeamNodeStatus,
};
use std::fs::{self, File, OpenOptions};
use std::io::{self, Read, Write};
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicU64, Ordering};
use std::time::{Duration, SystemTime, UNIX_EPOCH};

#[cfg(unix)]
use std::os::unix::fs::{DirBuilderExt, OpenOptionsExt};
#[cfg(unix)]
use std::os::unix::io::AsRawFd;

#[path = "store_sqlite.rs"]
mod sqlite;

const STORE_REL_DIR: &str = ".antigem_bridge/team-control";
const STATE_FILENAME: &str = "state.json";
const LOCK_FILENAME: &str = ".lock";
static TEMP_SEQ: AtomicU64 = AtomicU64::new(0);

#[derive(Debug, Clone)]
pub struct ControlStore {
    dir: PathBuf,
}

impl ControlStore {
    pub fn new(home_dir: &Path) -> Self {
        Self {
            dir: home_dir.join(STORE_REL_DIR),
        }
    }

    pub(super) fn with_home_lock<T>(&self, operation: impl FnOnce(&Path) -> io::Result<T>) -> io::Result<T> {
        let _guard = self.acquire_lock()?;
        operation(self.dir.ancestors().nth(2).expect("Team Store under HOME"))
    }

    pub fn state_path(&self) -> PathBuf {
        self.dir.join(STATE_FILENAME)
    }

    fn lock_path(&self) -> PathBuf {
        self.dir.join(LOCK_FILENAME)
    }

    fn ensure_dir(&self) -> io::Result<()> {
        if self.dir.exists() {
            #[cfg(unix)]
            {
                use std::os::unix::fs::PermissionsExt;
                let _ = fs::set_permissions(&self.dir, fs::Permissions::from_mode(0o700));
            }
            return Ok(());
        }
        let mut builder = fs::DirBuilder::new();
        builder.recursive(true);
        #[cfg(unix)]
        builder.mode(0o700);
        builder.create(&self.dir)?;
        if let Some(parent) = self.dir.parent() {
            sync_dir(parent);
        }
        sync_dir(&self.dir);
        Ok(())
    }

    fn acquire_lock(&self) -> io::Result<FileLockGuard> {
        self.ensure_dir()?;
        let lock_path = self.lock_path();
        let mut opts = OpenOptions::new();
        opts.create(true).read(true).write(true);
        #[cfg(unix)]
        opts.mode(0o600).custom_flags(libc::O_NOFOLLOW);
        let file = opts.open(&lock_path)?;

        #[cfg(unix)]
        {
            let fd = file.as_raw_fd();
            for _ in 0..120 {
                // SAFETY: `fd` is a valid open file descriptor owned by `file`.
                let rc = unsafe { libc::flock(fd, libc::LOCK_EX | libc::LOCK_NB) };
                if rc == 0 {
                    return Ok(FileLockGuard { _file: file });
                }
                let err = io::Error::last_os_error();
                if err.raw_os_error() == Some(libc::EWOULDBLOCK)
                    || err.raw_os_error() == Some(libc::EAGAIN)
                {
                    std::thread::sleep(Duration::from_millis(25));
                    continue;
                }
                return Err(err);
            }
            return Err(io::Error::new(
                io::ErrorKind::WouldBlock,
                "timed out waiting for team-control persistence lock",
            ));
        }

        #[cfg(not(unix))]
        {
            Ok(FileLockGuard { _file: file })
        }
    }

    /// Load durable state from disk and reconcile any interrupted authority left behind by a prior crash.
    pub fn load_and_recover(&self, now_ms: u64) -> io::Result<(PersistedControlState, RecoveryStats)> {
        let _guard = self.acquire_lock()?;
        let path = self.state_path();
        let mut stats = RecoveryStats::default();

        let db_dir = self.dir.ancestors().nth(2).expect("Team Store under HOME").join("agent-data");
        let sqlite_state = sqlite::load(&db_dir)?;
        // Only a valid first-time legacy state is imported; never overwrite a
        // committed DB with the stale backup, even when its state is empty.
        let migrating = sqlite_state.is_none();
        let mut state = match sqlite_state {
            Some(state) => state,
            None => {
                if !path.exists() {
                    return Ok((PersistedControlState::default(), stats));
                }
                let raw = read_file_nofollow(&path)?;
                match serde_json::from_str(&raw) {
                    Ok(parsed) => parsed,
                    Err(err) => {
                        // Preserve existing corruption quarantine behavior.
                        eprintln!("[agclio:team_control] state corrupt, backing up: {err}");
                        let backup = self.dir.join(format!("state.corrupt-{now_ms}.json"));
                        if fs::rename(&path, &backup).is_ok() {
                            sync_dir(&self.dir);
                            stats.corrupt_backup_created = true;
                        }
                        return Ok((PersistedControlState::default(), stats));
                    }
                }
            }
        };

        let mut recovered_attempts=false;
        for attempt in state.attempts.values_mut(){if matches!(attempt.state.as_str(),"reserved"|"prepared"){attempt.state="uncertain".into();attempt.observed_at_ms=now_ms;recovered_attempts=true;}}
        // 1. Reconcile orphaned live nodes: never assume stale RUNNING/PENDING authority survived reboot.
        for node in state.nodes.values_mut() {
            if matches!(
                node.status,
                TeamNodeStatus::Pending
                    | TeamNodeStatus::Running
                    | TeamNodeStatus::WaitingApproval
                    | TeamNodeStatus::WaitingInput
                    | TeamNodeStatus::CancelRequested
            ) {
                node.status = TeamNodeStatus::Interrupted;
                node.updated_at_ms = now_ms;
                if node.last_summary.trim().is_empty() {
                    node.last_summary = "Interrupted by bridge restart".to_owned();
                }
                if node.error.is_none() {
                    node.error = Some("Interrupted by bridge restart".to_owned());
                }
                if node.error_code.is_none() {
                    node.error_code = Some("TEAM_NODE_INTERRUPTED_BRIDGE_RESTART".to_owned());
                }
                stats.recovered_nodes += 1;
            }
        }

        // 2. A persisted claim may already have been accepted by a native provider. Never replay it blindly.
        for msg in &mut state.mailbox {
            if msg.status == MailboxStatus::Dispatching {
                msg.status = MailboxStatus::Uncertain;
                msg.updated_at_ms = now_ms;
                stats.recovered_messages += 1;
            }
        }

        // 3. Keep interrupted assignments blocked until a native terminal receipt or an explicit new assignment.
        let interrupted_sessions: std::collections::HashSet<String> = state
            .nodes
            .values()
            .filter(|n| n.status == TeamNodeStatus::Interrupted)
            .map(|n| n.session_id.clone())
            .collect();
        for task in state.tasks.values_mut() {
            if task.status == TaskStatus::InProgress {
                let assignee_lost = task
                    .assigned_session_id
                    .as_ref()
                    .map(|sid| interrupted_sessions.contains(sid))
                    .unwrap_or(true);
                if assignee_lost {
                    task.status = TaskStatus::Blocked;
                    task.updated_at_ms = now_ms;
                    stats.recovered_tasks += 1;
                }
            }
        }

        state.schema_version = SCHEMA_VERSION;
        state.updated_at_ms = now_ms;

        if migrating || stats.recovered_nodes > 0
            || stats.recovered_messages > 0
            || stats.recovered_tasks > 0
            || recovered_attempts
        {
            sqlite::save(&db_dir, &state)?;
        }

        Ok((state, stats))
    }

    pub fn save(&self, state: &PersistedControlState) -> io::Result<()> {
        let _guard = self.acquire_lock()?;
        let db_dir = self.dir.ancestors().nth(2).expect("Team Store under HOME").join("agent-data");
        sqlite::save(&db_dir, state)
    }

    pub(super) fn data_dir(&self) -> &Path {
        &self.dir
    }

    pub(super) fn write_atomic_locked(&self, path: &Path, data: &impl serde::Serialize) -> io::Result<()> {
        self.ensure_dir()?;
        let seq = TEMP_SEQ.fetch_add(1, Ordering::Relaxed);
        let ts = SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .map(|d| d.as_millis() as u64)
            .unwrap_or(0);
        let tmp_name = format!(".state-{}-{ts}-{seq}.tmp", std::process::id());
        let tmp_path = self.dir.join(tmp_name);
        let serialized = serde_json::to_vec_pretty(data)
            .map_err(|e| io::Error::new(io::ErrorKind::InvalidData, e))?;

        let mut opts = OpenOptions::new();
        opts.create_new(true).write(true);
        #[cfg(unix)]
        opts.mode(0o600);
        let mut tmp_file = opts.open(&tmp_path)?;
        if let Err(err) = tmp_file.write_all(&serialized).and_then(|_| tmp_file.sync_all()) {
            let _ = fs::remove_file(&tmp_path);
            return Err(err);
        }
        drop(tmp_file);

        if let Err(err) = fs::rename(&tmp_path, path) {
            let _ = fs::remove_file(&tmp_path);
            return Err(err);
        }
        sync_dir(&self.dir);
        Ok(())
    }
}

struct FileLockGuard {
    _file: File,
}

fn sync_dir(dir: &Path) {
    #[cfg(unix)]
    if let Ok(d) = File::open(dir) {
        let _ = d.sync_all();
    }
    #[cfg(not(unix))]
    let _ = dir;
}

pub(super) fn read_file_nofollow(path: &Path) -> io::Result<String> {
    use std::io::Read;
    let mut opts = OpenOptions::new();
    opts.read(true);
    #[cfg(unix)]
    opts.custom_flags(libc::O_NOFOLLOW);
    let mut file = opts.open(path)?;
    let mut buf = String::new();
    file.read_to_string(&mut buf)?;
    Ok(buf)
}

pub(super) fn run_local_data_tool<Request: serde::de::DeserializeOwned>(
    apply: impl FnOnce(&ControlStore, Request) -> io::Result<serde_json::Value>,
) -> io::Result<()> {
    const INPUT_LIMIT: usize = 2 * 1024 * 1024;
    let home = std::env::var_os("HOME")
        .map(std::path::PathBuf::from)
        .filter(|p| p.is_absolute())
        .ok_or_else(|| io::Error::new(io::ErrorKind::InvalidInput, "Missing local Team home"))?;
    let mut input = Vec::new();
    io::stdin()
        .lock()
        .take(INPUT_LIMIT as u64 + 1)
        .read_to_end(&mut input)?;
    if input.len() > INPUT_LIMIT {
        return Err(io::Error::new(io::ErrorKind::InvalidInput, "Team data request is too large"));
    }
    let request = serde_json::from_slice(&input).map_err(io::Error::other)?;
    let reply = apply(&ControlStore::new(&home), request)?;
    serde_json::to_writer(io::stdout().lock(), &reply).map_err(io::Error::other)
}
