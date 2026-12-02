mod process;
mod pty;
mod session;
mod terminal;
mod native_feedback;

use process::{guard_parent, SupervisedChild};
use serde::Deserialize;
use session::{Phase, Registration};
use std::collections::BTreeMap;
use std::env;
use std::io::{self, Read, Write};
use std::os::fd::FromRawFd;
use std::os::unix::process::CommandExt;
use std::path::Path;
use std::process::Command;
use std::sync::atomic::{AtomicBool, Ordering};
use std::time::{Duration, Instant};

const MAX_REQUEST: usize = 256 * 1024;
static STOPPING: AtomicBool = AtomicBool::new(false);

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct Launch {
    argv: Vec<String>,
    env: BTreeMap<String, String>,
    terminal: Option<pty::Size>,
    #[serde(default)]
    owned_tree: bool,
}

extern "C" fn stop(_: libc::c_int) {
    STOPPING.store(true, Ordering::Relaxed);
}

fn read_startup(
    input: &mut std::fs::File,
    mut data: &mut [u8],
    parent: libc::pid_t,
    deadline: Instant,
) -> io::Result<usize> {
    let size = data.len();
    while !data.is_empty() {
        if stopped(parent) {
            return Err(io::Error::from(io::ErrorKind::Interrupted));
        }
        if Instant::now() >= deadline {
            return Err(io::Error::new(
                io::ErrorKind::TimedOut,
                "launch frame deadline exceeded",
            ));
        }
        if !pty::readable(libc::STDIN_FILENO)? {
            continue;
        }
        match input.read(data) {
            Ok(0) => break,
            Ok(n) => data = &mut data[n..],
            Err(error) if error.kind() == io::ErrorKind::Interrupted => {}
            Err(error) => return Err(error),
        }
    }
    Ok(size - data.len())
}

fn read_launch(parent: libc::pid_t) -> io::Result<Option<Launch>> {
    // Keep the CLI's raw stdin untouched after the launch frame, even when
    // the first protocol message is already waiting in the same pipe.
    let fd = unsafe { libc::dup(libc::STDIN_FILENO) };
    if fd < 0 {
        return Err(io::Error::last_os_error());
    }
    let mut input = unsafe { std::fs::File::from_raw_fd(fd) };
    let mut header = [0; 4];
    let deadline = Instant::now() + Duration::from_secs(3);
    match read_startup(&mut input, &mut header, parent, deadline)? {
        0 => return Ok(None),
        4 => {}
        _ => {
            return Err(io::Error::new(
                io::ErrorKind::UnexpectedEof,
                "partial launch frame",
            ))
        }
    }
    let size = u32::from_be_bytes(header) as usize;
    if !(1..=MAX_REQUEST).contains(&size) {
        return Err(io::Error::new(
            io::ErrorKind::InvalidData,
            "invalid launch frame length",
        ));
    }
    let mut bytes = vec![0; size];
    if read_startup(&mut input, &mut bytes, parent, deadline)? != size {
        return Err(io::Error::new(
            io::ErrorKind::UnexpectedEof,
            "partial launch frame",
        ));
    }
    let request = serde_json::from_slice(&bytes)
        .map_err(|_| io::Error::new(io::ErrorKind::InvalidData, "invalid launch frame"))?;
    Ok(Some(request))
}

fn stopped(parent: libc::pid_t) -> bool {
    STOPPING.load(Ordering::Relaxed) || unsafe { libc::getppid() } != parent
}

fn install_signals() -> io::Result<()> {
    for signal in [libc::SIGTERM, libc::SIGHUP] {
        if unsafe { libc::signal(signal, stop as *const () as libc::sighandler_t) } == libc::SIG_ERR
        {
            return Err(io::Error::last_os_error());
        }
    }
    Ok(())
}

fn publish_noreplace(source: &Path, target: &Path) -> io::Result<bool> {
    let source = std::ffi::CString::new(source.as_os_str().as_encoded_bytes())?;
    let target = std::ffi::CString::new(target.as_os_str().as_encoded_bytes())?;
    // Android untrusted apps can rename their own files but cannot hard-link them.
    let result = unsafe {
        libc::syscall(libc::SYS_renameat2, libc::AT_FDCWD, source.as_ptr(),
            libc::AT_FDCWD, target.as_ptr(), libc::RENAME_NOREPLACE)
    };
    if result == 0 {
        return Ok(true);
    }
    let failure = io::Error::last_os_error();
    if failure.kind() == io::ErrorKind::AlreadyExists { Ok(false) } else { Err(failure) }
}

#[cfg(test)]
mod publish_tests;

fn run() -> io::Result<i32> {
    let args: Vec<_> = env::args().skip(1).collect();
    if args.first().is_some_and(|mode| mode == "native-feedback-v1") {
        return native_feedback::run(&args[1..]);
    }
    if args.first().is_some_and(|mode| mode == "terminal-v1") {
        return terminal::run(&args[1..]);
    }
    if let [query, directory, mode] = args.as_slice() {
        if query == "publish-noreplace-v1" {
            return Ok(if publish_noreplace(Path::new(directory), Path::new(mode))? { 0 } else { 3 });
        }
        if query == "session-seal-unstarted-v1" {
            session::seal_unstarted(Path::new(directory), mode)?;
            return Ok(0);
        }
    }
    if let [query, directory] = args.as_slice() {
        if query == "tmux-recover-socket-v1" {
            session::recover_tmux_socket(Path::new(directory))?;
            return Ok(0);
        }
        if query == "session-status-v1" {
            println!(
                "{}",
                serde_json::to_string(&session::query(Path::new(directory))?)?
            );
            return Ok(0);
        }
    }
    let [mode, nonce, parent, rest @ ..] = args.as_slice() else {
        return Err(io::Error::new(
            io::ErrorKind::InvalidInput,
            "invalid startup arguments",
        ));
    };
    let parent = parent.parse::<libc::pid_t>().unwrap_or(0);
    if !matches!(mode.as_str(), "stdio-v1" | "pty-v1")
        || rest.len() > 1
        || !session::valid_id(nonce)
        || parent <= 1
        || stopped(parent)
    {
        return Err(io::Error::new(
            io::ErrorKind::InvalidInput,
            "invalid startup identity",
        ));
    }

    // The bridge holds the same shared admission lock. Runtime Core takes
    // its own OFD read lock before the handshake and keeps it through fork,
    // worker exit, and descendant reaping, including bridge death.
    let _shared_admission = if mode == "stdio-v1" {
        session::shared_admission_from_env()?
    } else {
        None
    };
    install_signals()?;
    let mut registration = rest
        .first()
        .map(|directory| Registration::claim(Path::new(directory), mode))
        .transpose()?;
    execute(mode, nonce, parent, registration.as_mut())
}

fn execute(
    mode: &str,
    nonce: &str,
    parent: libc::pid_t,
    mut registration: Option<&mut Registration>,
) -> io::Result<i32> {
    {
        let mut stdout = io::stdout().lock();
        writeln!(stdout, "AGCLIO/1 {nonce} {parent}")?;
        stdout.flush()?;
    }
    let request = match read_launch(parent) {
        Ok(Some(request)) => request,
        Ok(None) => return complete_unlaunched(registration, Phase::Exited, 0),
        Err(_) if stopped(parent) => {
            return complete_unlaunched(registration, Phase::Cancelled, 143);
        }
        // The admission deadline elapsed before a complete frame was accepted.
        // No CLI was started, so this is a confirmed prelaunch cancellation.
        Err(error) if error.kind() == io::ErrorKind::TimedOut =>
            return complete_unlaunched(registration, Phase::Cancelled, 143),
        Err(error) => {
            // No complete launch frame was accepted; this is a failed
            // admission, not an unknown child cleanup or successful command.
            eprintln!("Agclio runtime launch rejected: {error}");
            return complete_unlaunched(registration, Phase::Cancelled, 143);
        }
    };
    let owned = request.owned_tree;
    if !owned && registration.as_deref().is_some_and(Registration::environment_bound) {
        eprintln!("Environment-bound execution requires owned-tree supervision");
        return complete_unlaunched(registration, Phase::Cancelled, 143);
    }
    let cleanup_directory = registration.as_deref().map(|r| r.directory().to_owned());
    let run = |parent| {
        let result = run_request(mode, parent, request, registration.as_deref_mut());
        session::complete(registration, result)
    };
    if owned {
        let code = process::supervise_owned(parent, run)?;
        if let Some(directory) = cleanup_directory {
            session::confirm_owned_cleanup(&directory, code)?;
        }
        Ok(code)
    } else {
        run(parent)
    }
}

// No launch frame was accepted, so no CLI or descendant exists to reap.
fn complete_unlaunched(registration: Option<&mut Registration>, phase: Phase, code: i32) -> io::Result<i32> {
    let directory = registration.as_deref().map(|r| r.directory().to_owned());
    let result = session::complete(registration, Ok((phase, code)))?;
    if let Some(directory) = directory {
        session::confirm_owned_cleanup(&directory, result)?;
    }
    Ok(result)
}

fn run_request(
    mode: &str,
    parent: libc::pid_t,
    request: Launch,
    mut registration: Option<&mut Registration>,
) -> io::Result<(Phase, i32)> {
    if stopped(parent) {
        return Ok((Phase::Cancelled, 143));
    }
    let Some((program, arguments)) = request.argv.split_first() else {
        return Err(io::Error::new(
            io::ErrorKind::InvalidInput,
            "missing executable",
        ));
    };
    let mut command = Command::new(program);
    command.args(arguments).env_clear().envs(request.env);
    guard_parent(&mut command);
    let cancelled = || stopped(parent);
    let mut running = || {
        if let Some(registration) = &mut registration {
            registration.transition(Phase::Running, None)?;
        }
        Ok(())
    };
    match (mode, request.terminal) {
        ("pty-v1", Some(size)) => {
            pty::run(command, size, request.owned_tree, false, cancelled, running)
        }
        ("stdio-v1", None) => {
            command.process_group(0);
            let mut child = match SupervisedChild::spawn(&mut command, request.owned_tree) {
                Ok(child) => child,
                // A failed exec has no running CLI. Preserve conventional
                // command exit codes instead of the supervisor-failure code.
                Err(error) if matches!(error.raw_os_error(), Some(libc::ENOENT | libc::EACCES | libc::ENOEXEC)) => {
                    eprintln!("Agclio runtime could not execute {program}: {error}");
                    return Ok((Phase::Exited, if error.raw_os_error() == Some(libc::ENOENT) { 127 } else { 126 }));
                }
                Err(error) => return Err(error),
            };
            running()?;
            child.wait_until_exit(cancelled)?;
            let status = child.finish()?;
            Ok(if cancelled() {
                (Phase::Cancelled, 143)
            } else {
                (Phase::Exited, status)
            })
        }
        _ => Err(io::Error::new(
            io::ErrorKind::InvalidInput,
            "transport and terminal size do not match",
        )),
    }
}

fn main() {
    std::process::exit(match run() {
        Ok(code) => code,
        Err(error) => {
            eprintln!("Agclio runtime core: {error}");
            125
        }
    });
}
