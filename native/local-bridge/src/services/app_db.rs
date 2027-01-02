//! App-owned SQLite storage. Provider-native databases are never opened here.
use rusqlite::{Connection, OpenFlags};
use std::{
    fs, io,
    ops::{Deref, DerefMut},
    os::unix::fs::{MetadataExt, OpenOptionsExt},
    path::{Path, PathBuf},
    sync::{
        atomic::{AtomicBool, Ordering},
        Condvar, LazyLock, Mutex,
    },
    time::{Duration, Instant},
};

const WRITE_POOL_CAPACITY: usize = 8;
const WRITE_POOL_IDLE_TIMEOUT: Duration = Duration::from_secs(30);

pub(crate) fn path(dir: &Path) -> PathBuf {
    dir.join("app.sqlite3")
}

fn file_inode(file: &Path) -> Option<(u64, u64)> {
    fs::symlink_metadata(file).ok().map(|m| (m.dev(), m.ino()))
}

struct PoolEntry {
    dir: PathBuf,
    force_full_sync: bool,
    inode: (u64, u64),
    conn: Connection,
    last_used: Instant,
}

struct WritePool {
    entries: Mutex<Vec<PoolEntry>>,
    wake: Condvar,
    reaper_started: AtomicBool,
}

static WRITE_POOL: LazyLock<WritePool> = LazyLock::new(|| WritePool {
    entries: Mutex::new(Vec::new()),
    wake: Condvar::new(),
    reaper_started: AtomicBool::new(false),
});

impl WritePool {
    fn ensure_reaper(&self) {
        if !self.reaper_started.swap(true, Ordering::AcqRel) {
            let _ = std::thread::Builder::new()
                .name("agclio-sqlite-reaper".to_owned())
                .spawn(|| WRITE_POOL.reaper_loop());
        }
    }

    fn reaper_loop(&self) {
        loop {
            let mut expired = Vec::new();
            {
                let mut entries = self.entries.lock().unwrap_or_else(|e| e.into_inner());
                if entries.is_empty() {
                    drop(self.wake.wait(entries).unwrap_or_else(|e| e.into_inner()));
                    continue;
                }
                let now = Instant::now();
                let mut idx = 0;
                let mut next_expiry: Option<Instant> = None;
                while idx < entries.len() {
                    let expiry = entries[idx].last_used + WRITE_POOL_IDLE_TIMEOUT;
                    if expiry <= now {
                        expired.push(entries.swap_remove(idx));
                    } else {
                        next_expiry = Some(match next_expiry {
                            Some(prev) => prev.min(expiry),
                            None => expiry,
                        });
                        idx += 1;
                    }
                }
                if expired.is_empty() {
                    if let Some(deadline) = next_expiry {
                        let wait = deadline.saturating_duration_since(now);
                        drop(
                            self.wake
                                .wait_timeout(entries, wait)
                                .unwrap_or_else(|e| e.into_inner()),
                        );
                    }
                }
            }
            // Drop expired connections outside the pool lock so WAL close checkpoints
            // never stall checkouts for unrelated profiles.
            drop(expired);
        }
    }

    fn take(&self, dir: &Path, force_full_sync: bool) -> Option<PoolEntry> {
        let mut entries = self.entries.lock().unwrap_or_else(|e| e.into_inner());
        let pos = entries
            .iter()
            .position(|entry| entry.dir == dir && entry.force_full_sync == force_full_sync)?;
        Some(entries.swap_remove(pos))
    }

    fn put(&self, entry: PoolEntry) {
        let mut evicted = Vec::new();
        {
            let mut entries = self.entries.lock().unwrap_or_else(|e| e.into_inner());
            let was_empty = entries.is_empty();
            if let Some(pos) = entries
                .iter()
                .position(|e| e.dir == entry.dir && e.force_full_sync == entry.force_full_sync)
            {
                evicted.push(entries.swap_remove(pos));
            }
            while entries.len() >= WRITE_POOL_CAPACITY {
                if let Some((oldest, _)) = entries
                    .iter()
                    .enumerate()
                    .min_by_key(|(_, e)| e.last_used)
                {
                    evicted.push(entries.swap_remove(oldest));
                } else {
                    break;
                }
            }
            entries.push(entry);
            if was_empty {
                self.wake.notify_one();
            }
        }
        self.ensure_reaper();
        drop(evicted);
    }

    fn evict_dir(&self, dir: &Path) {
        let mut evicted = Vec::new();
        {
            let mut entries = self.entries.lock().unwrap_or_else(|e| e.into_inner());
            let mut idx = 0;
            while idx < entries.len() {
                if entries[idx].dir == dir {
                    evicted.push(entries.swap_remove(idx));
                } else {
                    idx += 1;
                }
            }
        }
        drop(evicted);
    }
}

/// Long-lived pooled SQLite write connection returned to the per-profile pool on drop.
/// Avoids repeated `open` + `PRAGMA` + implicit WAL close-checkpoint on every commit,
/// while closing idle connections after 30s to reclaim page cache memory.
pub(crate) struct PooledWriteConn {
    dir: PathBuf,
    force_full_sync: bool,
    inode: Option<(u64, u64)>,
    conn: Option<Connection>,
}

impl Deref for PooledWriteConn {
    type Target = Connection;
    fn deref(&self) -> &Self::Target {
        self.conn.as_ref().expect("pooled sqlite connection active")
    }
}

impl DerefMut for PooledWriteConn {
    fn deref_mut(&mut self) -> &mut Self::Target {
        self.conn.as_mut().expect("pooled sqlite connection active")
    }
}

impl Drop for PooledWriteConn {
    fn drop(&mut self) {
        if let (Some(conn), Some(inode)) = (self.conn.take(), self.inode) {
            if conn.is_autocommit() {
                WRITE_POOL.put(PoolEntry {
                    dir: std::mem::take(&mut self.dir),
                    force_full_sync: self.force_full_sync,
                    inode,
                    conn,
                    last_used: Instant::now(),
                });
            }
        }
    }
}

pub(crate) fn checkout_write(dir: &Path) -> io::Result<PooledWriteConn> {
    let file = path(dir);
    let current_inode = file_inode(&file);
    if let Some(entry) = WRITE_POOL.take(dir, false) {
        if current_inode == Some(entry.inode) {
            return Ok(PooledWriteConn {
                dir: entry.dir,
                force_full_sync: false,
                inode: Some(entry.inode),
                conn: Some(entry.conn),
            });
        }
        drop(entry);
    }
    let conn = open_write_with_sync(dir, false)?;
    let inode = file_inode(&file);
    Ok(PooledWriteConn {
        dir: dir.to_path_buf(),
        force_full_sync: false,
        inode,
        conn: Some(conn),
    })
}

pub(crate) fn evict_cached(dir: &Path) {
    WRITE_POOL.evict_dir(dir);
}

fn io_error(error: rusqlite::Error) -> io::Error {
    io::Error::other(error)
}

fn configure(connection: &Connection) -> io::Result<()> {
    connection.busy_timeout(Duration::from_secs(2)).map_err(io_error)?;
    // Per connection, bounded page cache; no retained process-wide snapshot.
    connection.pragma_update(None, "cache_size", -2048).map_err(io_error)?;
    Ok(())
}

fn open_write_with_sync(dir: &Path, force_full_sync: bool) -> io::Result<Connection> {
    fs::create_dir_all(dir)?;
    let file = path(dir);
    // SQLite creates WAL/SHM with the database file mode. Precreate only new
    // app-owned files with the same private mode as the legacy receipts.
    match fs::OpenOptions::new().write(true).create_new(true).mode(0o600).open(&file) {
        Ok(_) => {},
        Err(e) if e.kind() == io::ErrorKind::AlreadyExists => {},
        Err(e) => return Err(e),
    }
    let conn = Connection::open_with_flags(file,
        OpenFlags::SQLITE_OPEN_READ_WRITE | OpenFlags::SQLITE_OPEN_CREATE |
        OpenFlags::SQLITE_OPEN_NO_MUTEX | OpenFlags::SQLITE_OPEN_NOFOLLOW).map_err(io_error)?;
    configure(&conn)?;
    let journal: String = conn.pragma_query_value(None, "journal_mode", |r| r.get(0)).map_err(io_error)?;
    if !journal.eq_ignore_ascii_case("wal") {
        let _: String = conn.query_row("PRAGMA journal_mode=WAL", [], |r| r.get(0)).map_err(io_error)?;
    }
    // On Android (battery-backed mobile flash, matching AOSP/Room WAL default),
    // NORMAL avoids per-commit fsync overhead for high-frequency snapshots/caches
    // while preserving crash safety. Critical low-frequency receipts/task state
    // opt into FULL via `open_write_durable`, which fsyncs the shared WAL file.
    if force_full_sync || !cfg!(target_os = "android") {
        conn.pragma_update(None, "synchronous", "FULL").map_err(io_error)?;
    } else {
        conn.pragma_update(None, "synchronous", "NORMAL").map_err(io_error)?;
    }
    Ok(conn)
}

pub(crate) fn open_write(dir: &Path) -> io::Result<Connection> {
    open_write_with_sync(dir, false)
}

/// Opens a write connection with `PRAGMA synchronous=FULL` on all platforms
/// (including Android) for low-frequency critical receipts and task recovery state.
pub(crate) fn open_write_durable(dir: &Path) -> io::Result<Connection> {
    open_write_with_sync(dir, true)
}

pub(crate) fn open_read(dir: &Path) -> io::Result<Option<Connection>> {
    let db = path(dir);
    match fs::symlink_metadata(&db) {
        Ok(_) => {},
        Err(e) if e.kind() == io::ErrorKind::NotFound => return Ok(None),
        Err(e) => return Err(e),
    }
    let conn = Connection::open_with_flags(&db,
        OpenFlags::SQLITE_OPEN_READ_ONLY | OpenFlags::SQLITE_OPEN_NO_MUTEX |
        OpenFlags::SQLITE_OPEN_NOFOLLOW).map_err(io_error)?;
    configure(&conn)?;
    Ok(Some(conn))
}

/// Independent migration receipt, not a second data store. A retained legacy
/// backup is never a restore source solely because the SQLite file is missing.
/// Names come from fixed storage domains, not user input.
pub(crate) fn migration_recorded(dir: &Path, kind: &str) -> io::Result<bool> {
    let path = dir.join(format!(".{kind}.sqlite-migrated-v1"));
    match fs::symlink_metadata(&path) {
        Ok(meta) if meta.is_file() => Ok(true),
        Ok(_) => Err(io::Error::new(io::ErrorKind::InvalidData, "invalid migration receipt")),
        Err(e) if e.kind() == io::ErrorKind::NotFound => Ok(false),
        Err(e) => Err(e),
    }
}

pub(crate) fn record_migration(dir: &Path, kind: &str) -> io::Result<()> {
    let path = dir.join(format!(".{kind}.sqlite-migrated-v1"));
    // Atomically published private marker after the SQLite commit, before
    // admitting later domain mutations. Flush the directory explicitly:
    // this tiny receipt must survive independently of app.sqlite3.
    if !migration_recorded(dir, kind)? {
        super::storage::write_json_atomic(&path, &serde_json::json!({"version":1}))?;
        fs::File::open(dir)?.sync_all()?;
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn read_does_not_create_database_and_profiles_are_separate() {
        let root = tempfile::tempdir().unwrap();
        let one = root.path().join("one");
        let two = root.path().join("two");
        assert!(open_read(&one).unwrap().is_none());
        assert!(!one.exists());
        let conn = open_write(&one).unwrap();
        conn.execute_batch("CREATE TABLE test_rows(n INTEGER); INSERT INTO test_rows VALUES(7);").unwrap();
        let read = open_read(&one).unwrap().unwrap();
        assert_eq!(read.query_row("SELECT n FROM test_rows", [], |r|r.get::<_, i64>(0)).unwrap(),7);
        assert!(read.execute("DELETE FROM test_rows", []).is_err());
        use std::os::unix::fs::PermissionsExt;
        assert_eq!(fs::metadata(path(&one)).unwrap().permissions().mode() & 0o777, 0o600);
        assert!(open_read(&two).unwrap().is_none());
        assert!(!two.exists());
    }

    #[test]
    fn checkout_write_reuses_connection_and_invalidates_on_unlink() {
        let root = tempfile::tempdir().unwrap();
        let dir = root.path().join("pooled");
        {
            let conn = checkout_write(&dir).unwrap();
            conn.execute_batch("CREATE TEMP TABLE _pool_probe(n INTEGER); INSERT INTO _pool_probe VALUES(42);").unwrap();
        }
        {
            let conn = checkout_write(&dir).unwrap();
            let val: i64 = conn.query_row("SELECT n FROM _pool_probe", [], |r| r.get(0)).unwrap();
            assert_eq!(val, 42, "pooled checkout should reuse the same SQLite connection");
        }
        fs::remove_file(path(&dir)).unwrap();
        {
            let conn = checkout_write(&dir).unwrap();
            let reused = conn.query_row("SELECT n FROM _pool_probe", [], |r| r.get::<_, i64>(0));
            assert!(reused.is_err(), "unlinked database must invalidate cached inode connection");
        }
        evict_cached(&dir);
    }
}
