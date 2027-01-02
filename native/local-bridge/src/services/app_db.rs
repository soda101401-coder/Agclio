//! App-owned SQLite storage. Provider-native databases are never opened here.
use rusqlite::{Connection, OpenFlags};
use std::{fs, io, os::unix::fs::OpenOptionsExt, path::{Path, PathBuf}, time::Duration};

pub(crate) fn path(dir: &Path) -> PathBuf {
    dir.join("app.sqlite3")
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
}
