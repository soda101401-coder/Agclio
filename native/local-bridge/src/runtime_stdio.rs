//! Shared owned stdio startup and shutdown for native CLI transports.
use std::{io, path::Path as FsPath, process::Stdio, time::Duration};
use tokio::{io::{AsyncReadExt, AsyncWriteExt, BufReader}, process::{Child, ChildStdin, Command}, time::timeout};

const STARTUP_TIMEOUT: Duration = Duration::from_secs(15);
const TERMINATE_GRACE_TIMEOUT: Duration = Duration::from_secs(12);
const TERMINATE_KILL_WAIT: Duration = Duration::from_secs(3);

fn invalid(message: &'static str) -> io::Error { io::Error::other(message) }

fn ensure_non_interactive_env(frame: &[u8]) -> std::borrow::Cow<'_, [u8]> {
    let Ok(mut value) = serde_json::from_slice::<serde_json::Value>(frame) else {
        return std::borrow::Cow::Borrowed(frame);
    };
    let Some(env) = value.get_mut("env").and_then(serde_json::Value::as_object_mut) else {
        return std::borrow::Cow::Borrowed(frame);
    };
    let mut changed = false;
    for (key, default) in [
        ("GIT_TERMINAL_PROMPT", "0"),
        ("GCM_INTERACTIVE", "never"),
        ("SSH_ASKPASS_REQUIRE", "never"),
    ] {
        if !env.contains_key(key) {
            env.insert(key.to_owned(), serde_json::Value::String(default.to_owned()));
            changed = true;
        }
    }
    if !changed {
        return std::borrow::Cow::Borrowed(frame);
    }
    match serde_json::to_vec(&value) {
        Ok(encoded) if encoded.len() <= 256 * 1024 => std::borrow::Cow::Owned(encoded),
        _ => std::borrow::Cow::Borrowed(frame),
    }
}

pub(crate) fn reset_protocol_read_buffer(buffer: &mut Vec<u8>) {
    // Reuse normal frames, but do not keep a rare multi-megabyte reply's
    // scratch allocation for the entire lifetime of the CLI connection.
    if buffer.capacity() > 8 * 1024 * 1024 {
        *buffer = Vec::new();
    } else {
        buffer.clear();
    }
}

pub(crate) async fn terminate(child: &mut Child) -> io::Result<std::process::ExitStatus> {
    if let Some(status) = child.try_wait()? { return Ok(status); }
    if let Some(pid) = child.id() {
        // Ask Runtime Core to clean up its owned process tree, not just the CLI.
        unsafe { libc::kill(pid as libc::pid_t, libc::SIGTERM); }
    }
    match timeout(TERMINATE_GRACE_TIMEOUT, child.wait()).await {
        Ok(result) => result,
        Err(_) => {
            let _ = child.start_kill();
            timeout(TERMINATE_KILL_WAIT, child.wait())
                .await
                .map_err(|_| invalid("Runtime Core process did not exit after SIGKILL"))?
        }
    }
}

pub(crate) async fn launch_runtime(core:&FsPath,cwd:&FsPath,frame:&[u8],record:Option<&FsPath>) -> io::Result<(Child,ChildStdin,BufReader<tokio::process::ChildStdout>,tokio::process::ChildStderr)> {
    launch_runtime_admitted(core, cwd, frame, record, || Ok(())).await
}

pub(crate) async fn launch_runtime_admitted(core:&FsPath,cwd:&FsPath,frame:&[u8],record:Option<&FsPath>,
    admit: impl FnOnce() -> io::Result<()>) -> io::Result<(Child,ChildStdin,BufReader<tokio::process::ChildStdout>,tokio::process::ChildStderr)> {
    launch_runtime_with_admission(core, cwd, frame, record, STARTUP_TIMEOUT, |_| admit()).await
}

// Hub captures the supervisor identity and releases its reserved port at
// the same admission point as other native CLI launchers.
pub(crate) async fn launch_runtime_with_admission(core:&FsPath,cwd:&FsPath,frame:&[u8],record:Option<&FsPath>,
    startup_timeout: Duration, admit: impl FnOnce(u32) -> io::Result<()>) -> io::Result<(Child,ChildStdin,BufReader<tokio::process::ChildStdout>,tokio::process::ChildStderr)> {
    let (child, input, reader, errors) = launch_runtime_with_stderr(core, cwd, frame, record,
        Stdio::piped(), startup_timeout, admit).await?;
    Ok((child, input, reader, errors.expect("piped runtime errors")))
}

// Codex already uses the host's stderr stream.
pub(crate) async fn launch_runtime_inherited_stderr(core:&FsPath,cwd:&FsPath,frame:&[u8],record:Option<&FsPath>)
    -> io::Result<(Child,ChildStdin,BufReader<tokio::process::ChildStdout>)> {
    let (child, input, reader, _) = launch_runtime_with_stderr(core, cwd, frame, record, Stdio::inherit(), STARTUP_TIMEOUT, |_| Ok(())).await?;
    Ok((child, input, reader))
}

async fn launch_runtime_with_stderr(core:&FsPath,cwd:&FsPath,frame:&[u8],record:Option<&FsPath>,
    stderr: Stdio, startup_timeout: Duration, admit: impl FnOnce(u32) -> io::Result<()>) -> io::Result<(Child,ChildStdin,BufReader<tokio::process::ChildStdout>,Option<tokio::process::ChildStderr>)> {
        let parent = std::process::id();
        let nonce = format!("{parent:032x}");
        let mut command=Command::new(core);
        command.args(["stdio-v1", &nonce, &parent.to_string()]);
        if let Some(record)=record {command.arg(record);}
        let mut child = command.current_dir(cwd).env_clear()
            .stdin(Stdio::piped()).stdout(Stdio::piped()).stderr(stderr)
            .kill_on_drop(true).spawn()?;
        let mut input = child.stdin.take().expect("piped input");
        let mut reader = BufReader::new(child.stdout.take().expect("piped output"));
        let errors = child.stderr.take();
        let supervisor_id = child.id();
        let startup = timeout(startup_timeout, async {
            let expected = format!("AGCLIO/1 {nonce} {parent}\n");
            let mut received = vec![0; expected.len()];
            reader.read_exact(&mut received).await?;
            if received != expected.as_bytes() { return Err(invalid("Runtime handshake mismatch")); }
            admit(supervisor_id.ok_or_else(|| invalid("Runtime supervisor exited before admission"))?)?;
            let launch_frame = ensure_non_interactive_env(frame);
            input.write_all(&(launch_frame.len() as u32).to_be_bytes()).await?;
            input.write_all(&launch_frame).await?;
            Ok::<(),io::Error>(())
        }).await;
    if let Err(error) = startup.unwrap_or_else(|_| Err(invalid("Runtime startup timed out"))) {
            drop(input);
            let _ = terminate(&mut child).await;
        return Err(error);
        }
        Ok((child,input,reader,errors))
}


fn scoped_execution_record(id: &str) -> io::Result<std::path::PathBuf> {
    use std::os::unix::fs::MetadataExt;
    if id.len()!=32 || !id.bytes().all(|b|b.is_ascii_digit() || (b'a'..=b'f').contains(&b)) {
        return Err(io::Error::other("invalid execution record ID"));
    }
    let leases=std::env::var_os("AGCLIO_PERSISTENCE_LEASE_ROOT")
        .map(std::path::PathBuf::from).ok_or_else(||io::Error::other("missing environment lease root"))?;
    let app=leases.parent().and_then(std::path::Path::parent)
        .ok_or_else(||io::Error::other("invalid environment lease root"))?;
    let record=app.join("files/runtime-stdio").join(id);
    let meta=std::fs::symlink_metadata(&record)?;
    let marker=record.join("environment-use");
    if !meta.is_dir() || meta.uid()!=unsafe{libc::geteuid()} || meta.mode()&0o077!=0 ||
        record.canonicalize()?!=record || !std::fs::symlink_metadata(&marker)?.is_file() {
        return Err(io::Error::other("Execution record is not scoped"));
    }
    Ok(record)
}

pub(crate) fn fresh_execution_record(id: &str) -> io::Result<std::path::PathBuf> {
    let record = scoped_execution_record(id)?;
    if std::fs::read_dir(&record)?.any(|entry|entry.map_or(true,|e|e.file_name()!="environment-use")) {
        return Err(io::Error::other("Execution record is not fresh"));
    }
    // Runtime Core validates the exact marker and takes the OFD lock
    // before sending its handshake or accepting a launch frame.
    Ok(record)
}

/// A bind that reuses a live child never hands its new record to a supervisor.
/// Seal that record using Runtime Core's existing atomic cancellation receipt.
pub(crate) async fn seal_unused_execution(core: &FsPath, id: &str) -> io::Result<()> {
    let record = scoped_execution_record(id)?;
    let sealed = timeout(STARTUP_TIMEOUT, Command::new(core)
        .arg("session-seal-unstarted-v1").arg(&record).arg("stdio-v1")
        .env_clear().kill_on_drop(true).output()).await??;
    if sealed.status.success() { Ok(()) }
    else { Err(io::Error::other("Unused execution record could not be sealed")) }
}

async fn execution_receipt(core: &FsPath, record: &FsPath) -> io::Result<serde_json::Value> {
    let result = timeout(STARTUP_TIMEOUT, Command::new(core)
        .arg("session-status-v1").arg(record)
        .env_clear().kill_on_drop(true).output()).await??;
    if !result.status.success() || result.stdout.len() > 4096 { return Err(invalid("Execution receipt unavailable")); }
    serde_json::from_slice(&result.stdout).map_err(io::Error::other)
}

fn verified_cleanup(value: &serde_json::Value, id: &str) -> bool {
    value["id"] == id && value["transport"] == "stdio-v1" &&
        value["cleanup_confirmed"] == true && value["lease_inactive"] == true
}

fn confirmed_exit(value: &serde_json::Value, id: &str) -> Option<i64> {
    if !verified_cleanup(value, id) || !value["revision"].as_u64().is_some_and(|revision| revision >= 3) {
        return None;
    }
    match (value["phase"].as_str(), value["exit_code"].as_i64()) {
        (Some("exited"), Some(code)) if (0..=255).contains(&code) && code != 125 => Some(code),
        (Some("cancelled"), Some(143)) => Some(143),
        _ => None,
    }
}

pub(crate) async fn record_cleanup_confirmed(core: &FsPath, record: &FsPath, code: Option<i32>) -> bool {
    let Some(code) = code else { return false; };
    let Some(id) = record.file_name().and_then(|name| name.to_str()) else { return false; };
    execution_receipt(core, record).await.is_ok_and(|value| confirmed_exit(&value, id) == Some(i64::from(code)))
}

pub(crate) async fn confirm_failed_start_cleanup(core: &FsPath, id: &str) -> bool {
    if fresh_execution_record(id).is_ok() {
        return seal_unused_execution(core, id).await.is_ok();
    }
    let Ok(record) = scoped_execution_record(id) else { return false; };
    execution_receipt(core, &record).await.is_ok_and(|value| confirmed_exit(&value, id).is_some())
}

/// Failure before native registration must not leave an unused admission ticket.
/// The Runtime Core registration lock arbitrates any concurrent claim.
pub(crate) async fn seal_failed_unstarted(core: &FsPath, id: &str) {
    if fresh_execution_record(id).is_ok() {
        let _ = seal_unused_execution(core, id).await;
    }
}

#[cfg(test)]
mod tests {
    #[test]
    fn protocol_reader_reuses_normal_scratch_and_releases_large_frames() {
        let mut line = Vec::with_capacity(16 * 1024);
        line.extend(b"typical frame");
        let allocation = line.as_ptr();
        super::reset_protocol_read_buffer(&mut line);
        assert!(line.is_empty());
        assert_eq!(line.as_ptr(), allocation);

        line.reserve_exact(16 * 1024 * 1024);
        line.extend(b"large frame");
        super::reset_protocol_read_buffer(&mut line);
        assert_eq!(line.capacity(), 0);
        line.extend(b"next frame");
        assert_eq!(line.as_slice(), b"next frame");
    }

    #[test]
    fn ensure_non_interactive_env_sets_defaults_without_overwriting() {
        let raw = serde_json::to_vec(&serde_json::json!({
            "argv": ["claude"],
            "env": {"GIT_TERMINAL_PROMPT": "1", "PATH": "/usr/bin"}
        })).unwrap();
        let updated = super::ensure_non_interactive_env(&raw);
        let parsed: serde_json::Value = serde_json::from_slice(&updated).unwrap();
        assert_eq!(parsed["env"]["GIT_TERMINAL_PROMPT"], "1");
        assert_eq!(parsed["env"]["GCM_INTERACTIVE"], "never");
        assert_eq!(parsed["env"]["SSH_ASKPASS_REQUIRE"], "never");
        assert_eq!(parsed["env"]["PATH"], "/usr/bin");
    }
}
