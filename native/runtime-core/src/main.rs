use serde::Deserialize;
use std::collections::BTreeMap;
use std::env;
use std::io::{self, Read, Write};
use std::os::fd::FromRawFd;
use std::os::unix::process::{CommandExt, ExitStatusExt};
use std::process::{self, Command};
use std::sync::atomic::{AtomicBool, Ordering};
use std::time::Duration;

const MAX_REQUEST: usize = 256 * 1024;
static STOPPING: AtomicBool = AtomicBool::new(false);

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct Launch {
    argv: Vec<String>,
    env: BTreeMap<String, String>,
}

extern "C" fn stop(_: libc::c_int) {
    STOPPING.store(true, Ordering::Relaxed);
}

fn read_launch() -> io::Result<Option<Launch>> {
    // Keep the CLI's raw stdin untouched after the launch frame, even when
    // the first protocol message is already waiting in the same pipe.
    let fd = unsafe { libc::dup(libc::STDIN_FILENO) };
    if fd < 0 {
        return Err(io::Error::last_os_error());
    }
    let mut input = unsafe { std::fs::File::from_raw_fd(fd) };
    let mut header = [0; 4];
    if input.read(&mut header[..1])? == 0 {
        return Ok(None);
    }
    input.read_exact(&mut header[1..])?;
    let size = u32::from_be_bytes(header) as usize;
    if !(1..=MAX_REQUEST).contains(&size) {
        return Err(io::Error::new(
            io::ErrorKind::InvalidData,
            "invalid launch frame length",
        ));
    }
    let mut bytes = vec![0; size];
    input.read_exact(&mut bytes)?;
    let request = serde_json::from_slice(&bytes)
        .map_err(|_| io::Error::new(io::ErrorKind::InvalidData, "invalid launch frame"))?;
    Ok(Some(request))
}

fn stopped(parent: libc::pid_t) -> bool {
    STOPPING.load(Ordering::Relaxed) || unsafe { libc::getppid() } != parent
}

fn run() -> io::Result<i32> {
    let args: Vec<_> = env::args().skip(1).collect();
    let [mode, nonce, parent] = args.as_slice() else {
        return Err(io::Error::new(
            io::ErrorKind::InvalidInput,
            "invalid startup arguments",
        ));
    };
    let parent = parent.parse::<libc::pid_t>().unwrap_or(0);
    if mode != "stdio-v1"
        || nonce.len() != 32
        || !nonce
            .bytes()
            .all(|byte| byte.is_ascii_digit() || (b'a'..=b'f').contains(&byte))
        || parent <= 1
        || stopped(parent)
    {
        return Err(io::Error::new(
            io::ErrorKind::InvalidInput,
            "invalid startup identity",
        ));
    }

    if unsafe { libc::signal(libc::SIGTERM, stop as *const () as libc::sighandler_t) }
        == libc::SIG_ERR
    {
        return Err(io::Error::last_os_error());
    }
    {
        let mut stdout = io::stdout().lock();
        writeln!(stdout, "AGCLIO/1 {nonce} {parent}")?;
        stdout.flush()?;
    }
    let Some(request) = read_launch()? else {
        return Ok(0);
    };
    if stopped(parent) {
        return Ok(143);
    }
    let Some((program, arguments)) = request.argv.split_first() else {
        return Err(io::Error::new(
            io::ErrorKind::InvalidInput,
            "missing executable",
        ));
    };
    // Command::spawn reports exec errors synchronously through its own pipe.
    let supervisor = process::id() as libc::pid_t;
    let mut command = Command::new(program);
    command
        .args(arguments)
        .env_clear()
        .envs(request.env)
        .process_group(0);
    // Covers a hard supervisor crash for the direct CLI. Group cancellation
    // during normal operation is handled by the supervisor itself.
    unsafe {
        command.pre_exec(move || {
            if libc::prctl(libc::PR_SET_PDEATHSIG, libc::SIGKILL, 0, 0, 0) < 0 {
                return Err(io::Error::last_os_error());
            }
            if libc::getppid() != supervisor {
                return Err(io::Error::from_raw_os_error(libc::ESRCH));
            }
            Ok(())
        });
    }
    let mut child = command.spawn()?;
    let pid = child.id() as libc::pid_t;
    let cancelled = loop {
        if stopped(parent) {
            break Ok(true);
        }
        // Observe exit without reaping the leader. Its PID remains reserved
        // until after the group signal, even when the CLI exits first.
        let mut info: libc::siginfo_t = unsafe { std::mem::zeroed() };
        let result = unsafe {
            libc::waitid(
                libc::P_PID,
                pid as libc::id_t,
                &mut info,
                libc::WEXITED | libc::WNOHANG | libc::WNOWAIT,
            )
        };
        if result < 0 {
            let error = io::Error::last_os_error();
            if error.kind() != io::ErrorKind::Interrupted {
                break Err(error);
            }
        } else if unsafe { info.si_pid() } != 0 {
            break Ok(false);
        }
        std::thread::sleep(Duration::from_millis(25));
    };
    // SAFETY: the group was created by spawn and the leader is still ours.
    // ECHILD would mean that the leader has already been reaped.
    if !matches!(&cancelled, Err(error) if error.raw_os_error() == Some(libc::ECHILD)) {
        unsafe { libc::kill(-pid, libc::SIGKILL) };
    }
    let status = child.wait();
    if cancelled? {
        return Ok(143);
    }
    let status = status?;
    Ok(status
        .code()
        .unwrap_or_else(|| 128 + status.signal().unwrap_or(0)))
}

fn main() {
    process::exit(match run() {
        Ok(code) => code,
        Err(error) => {
            eprintln!("Agclio runtime core: {error}");
            125
        }
    });
}
