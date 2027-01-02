use std::io;
use std::os::fd::{AsRawFd, FromRawFd, OwnedFd};
use std::os::unix::process::{CommandExt, ExitStatusExt};
use std::process::{self, Child, Command};
use std::time::{Duration, Instant};

const REAP_DEADLINE: Duration = Duration::from_secs(10);
const KILL_ESCALATION_DELAY: Duration = Duration::from_secs(3);
const TERM_GRACE_DELAY: Duration = Duration::from_millis(1500);

pub struct SupervisedChild {
    child: Child,
    pid: libc::pid_t,
    cleanup_needed: bool,
    owned_tree: bool,
}

pub fn guard_parent(command: &mut Command) {
    let supervisor = process::id() as libc::pid_t;
    // The child checks for a parent death between fork and installing the guard.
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
}

fn open_pidfd(pid: libc::pid_t) -> Option<OwnedFd> {
    let fd = unsafe { libc::syscall(libc::SYS_pidfd_open, pid, 0u32) };
    (fd >= 0).then(|| unsafe { OwnedFd::from_raw_fd(fd as libc::c_int) })
}

// pidfd is a wakeup only: waitid/waitpid still own child exit and reaping.
// Polling both child and parent pidfds wakes immediately on either exit or
// signal (EINTR) while avoiding 10 Hz idle CPU wakeups on Android.
fn wait_exit_hint(
    child_fd: Option<&OwnedFd>,
    parent_fd: Option<&OwnedFd>,
    timeout_ms: libc::c_int,
) -> io::Result<()> {
    let mut events = [
        libc::pollfd { fd: -1, events: 0, revents: 0 },
        libc::pollfd { fd: -1, events: 0, revents: 0 },
    ];
    let mut count = 0usize;
    if let Some(fd) = child_fd {
        events[count] = libc::pollfd {
            fd: fd.as_raw_fd(),
            events: libc::POLLIN,
            revents: 0,
        };
        count += 1;
    }
    if let Some(fd) = parent_fd {
        events[count] = libc::pollfd {
            fd: fd.as_raw_fd(),
            events: libc::POLLIN,
            revents: 0,
        };
        count += 1;
    }
    if count > 0 {
        if unsafe { libc::poll(events.as_mut_ptr(), count as libc::nfds_t, timeout_ms) } < 0 {
            let error = io::Error::last_os_error();
            if error.kind() != io::ErrorKind::Interrupted { return Err(error); }
        }
    } else {
        let sleep_ms = (timeout_ms.clamp(50, 250)) as u64;
        std::thread::sleep(Duration::from_millis(sleep_ms));
    }
    Ok(())
}

impl SupervisedChild {
    pub fn spawn(command: &mut Command, owned_tree: bool) -> io::Result<Self> {
        // Reparent orphaned members of the CLI group to the supervisor.
        if unsafe { libc::prctl(libc::PR_SET_CHILD_SUBREAPER, 1, 0, 0, 0) } < 0 {
            return Err(io::Error::last_os_error());
        }
        let child = command.spawn()?;
        let pid = child.id() as libc::pid_t;
        Ok(Self {
            child,
            pid,
            cleanup_needed: true,
            owned_tree,
        })
    }

    pub fn open_exit_fd(&self) -> Option<OwnedFd> {
        open_pidfd(self.pid)
    }

    pub fn exited(&mut self) -> io::Result<bool> {
        // WNOWAIT pins the group leader's PID until the group signal.
        let mut info: libc::siginfo_t = unsafe { std::mem::zeroed() };
        let result = unsafe {
            libc::waitid(
                libc::P_PID,
                self.pid as libc::id_t,
                &mut info,
                libc::WEXITED | libc::WNOHANG | libc::WNOWAIT,
            )
        };
        if result == 0 {
            return Ok(unsafe { info.si_pid() } != 0);
        }
        let error = io::Error::last_os_error();
        if error.raw_os_error() == Some(libc::ECHILD) {
            self.cleanup_needed = false;
        }
        if error.kind() == io::ErrorKind::Interrupted {
            return Ok(false);
        }
        Err(error)
    }

    /// The fd is only a wakeup. waitid still pins and verifies the group leader.
    pub fn wait_until_exit(&mut self, cancelled: impl Fn() -> bool) -> io::Result<()> {
        let fd = open_pidfd(self.pid);
        let parent_fd = open_pidfd(unsafe { libc::getppid() });
        let timeout_ms = if fd.is_some() && parent_fd.is_some() { 5_000 } else { 1_000 };
        while !cancelled() && !self.exited()? {
            wait_exit_hint(fd.as_ref(), parent_fd.as_ref(), timeout_ms)?;
        }
        Ok(())
    }

    pub fn finish(&mut self) -> io::Result<i32> {
        if !self.cleanup_needed {
            return Err(io::Error::from_raw_os_error(libc::ECHILD));
        }
        self.cleanup_needed = false;
        // Both transports spawn a process-group leader. Give still-running children
        // a brief SIGTERM grace window to flush state before escalating to SIGKILL.
        // Preserve the leader's PID/PGID through the final group signal.
        // Child::try_wait reaps an exited leader and releases that identity.
        // WNOWAIT observes an exit without consuming it; ECHILD means the
        // identity is already lost and we must not signal the numeric group.
        if !self.exited()? {
            if unsafe { libc::kill(-self.pid, libc::SIGTERM) } < 0 {
                let error = io::Error::last_os_error();
                if error.raw_os_error() != Some(libc::ESRCH) {
                    return Err(error);
                }
            }
            let term_deadline = Instant::now() + TERM_GRACE_DELAY;
            let mut attempt: u32 = 0;
            while !self.exited()? {
                if wait_for_cleanup(term_deadline, attempt).is_err() {
                    break;
                }
                attempt = attempt.saturating_add(1);
            }
        }
        // Test the actual kernel waitability immediately before signaling.
        // This is absent from release builds.
        #[cfg(test)]
        assert!(self.exited().is_ok(), "group leader was reaped before final signal");
        if unsafe { libc::kill(-self.pid, libc::SIGKILL) } < 0 {
            let error = io::Error::last_os_error();
            if error.raw_os_error() != Some(libc::ESRCH) {
                return Err(error);
            }
        }
        let deadline = Instant::now() + REAP_DEADLINE;
        let mut attempt: u32 = 0;
        // All group signals are complete: the leader may now be reaped.
        let status = loop {
            if let Some(exited) = self.child.try_wait()? {
                break exited;
            }
            wait_for_cleanup(deadline, attempt)?;
            attempt = attempt.saturating_add(1);
        };
        self.reap_descendants(deadline)?;
        Ok(status
            .code()
            .unwrap_or_else(|| 128 + status.signal().unwrap_or(0)))
    }
}

impl SupervisedChild {
    fn reap_descendants(&self, deadline: Instant) -> io::Result<()> {
        reap_descendants(if self.owned_tree { -1 } else { -self.pid }, deadline)
    }

    pub fn close(&mut self) -> io::Result<()> {
        if self.cleanup_needed {
            self.finish()?;
        }
        Ok(())
    }
}

// Owned sessions have two subreapers. If the API-facing process dies, the
// worker observes reparenting and cleans up. If the worker dies, the outer
// process adopts and cleans up the same tree.
pub fn supervise_owned(
    app_parent: libc::pid_t,
    run: impl FnOnce(libc::pid_t) -> io::Result<i32>,
) -> io::Result<i32> {
    if unsafe { libc::prctl(libc::PR_SET_CHILD_SUBREAPER, 1, 0, 0, 0) } < 0 {
        return Err(io::Error::last_os_error());
    }
    let outer = process::id() as libc::pid_t;
    // Each runtime invocation is single-threaded before starting its guest.
    let worker = unsafe { libc::fork() };
    if worker < 0 {
        return Err(io::Error::last_os_error());
    }
    if worker == 0 {
        let status = match run(outer) {
            Ok(status) => status,
            Err(error) => {
                eprintln!("Agclio runtime core: {error}");
                125
            }
        };
        unsafe { libc::_exit(status) };
    }
    let mut worker_fd = open_pidfd(worker);
    let mut parent_fd = open_pidfd(app_parent);
    let mut forwarded_at: Option<Instant> = None;
    let mut escalated = false;
    let mut status = 0;
    loop {
        if forwarded_at.is_none() && crate::stopped(app_parent) {
            // A live child or zombie pins this identity until our waitpid.
            unsafe { libc::kill(worker, libc::SIGTERM) };
            forwarded_at = Some(Instant::now());
        } else if !escalated
            && forwarded_at.is_some_and(|at| at.elapsed() >= KILL_ESCALATION_DELAY)
        {
            unsafe { libc::kill(worker, libc::SIGKILL) };
            escalated = true;
        }
        let result = unsafe { libc::waitpid(worker, &mut status, libc::WNOHANG) };
        if result == worker {
            break;
        }
        if result < 0 {
            let error = io::Error::last_os_error();
            if error.kind() != io::ErrorKind::Interrupted {
                return Err(error);
            }
        }
        let hint_timeout_ms = if forwarded_at.is_some() {
            100
        } else if worker_fd.is_some() && parent_fd.is_some() {
            5_000
        } else {
            1_000
        };
        if wait_exit_hint(worker_fd.as_ref(), parent_fd.as_ref(), hint_timeout_ms).is_err() {
            // Keep the owning supervisor alive if a wakeup fd becomes unusable.
            worker_fd = None;
            parent_fd = None;
            wait_exit_hint(None, None, 250)?;
        }
    }
    reap_descendants(-1, Instant::now() + REAP_DEADLINE)?;
    Ok(if libc::WIFEXITED(status) {
        libc::WEXITSTATUS(status)
    } else {
        128 + libc::WTERMSIG(status)
    })
}

fn reap_descendants(target: libc::pid_t, deadline: Instant) -> io::Result<()> {
    let mut attempt: u32 = 0;
    loop {
        // Reap ready zombies or confirm no children remain before scanning /proc.
        // In the common case where no orphaned descendants exist, waitpid returns
        // ECHILD immediately without walking /proc.
        let result = unsafe { libc::waitpid(target, std::ptr::null_mut(), libc::WNOHANG) };
        if result > 0 {
            continue;
        }
        if result < 0 {
            let error = io::Error::last_os_error();
            match error.raw_os_error() {
                Some(libc::ECHILD) => return Ok(()),
                Some(libc::EINTR) => {
                    wait_for_cleanup(deadline, attempt)?;
                    attempt = attempt.saturating_add(1);
                    continue;
                }
                _ => return Err(error),
            }
        }
        if target == -1 {
            // Only the single-threaded supervisor reaps these direct children.
            // A live child or zombie pins its PID until our own waitpid.
            for child in adopted_children()? {
                let mut info: libc::siginfo_t = unsafe { std::mem::zeroed() };
                let wait_result = unsafe {
                    libc::waitid(
                        libc::P_PID,
                        child as libc::id_t,
                        &mut info,
                        libc::WEXITED | libc::WNOHANG | libc::WNOWAIT,
                    )
                };
                if wait_result == 0 && unsafe { libc::kill(child, libc::SIGKILL) } < 0 {
                    let error = io::Error::last_os_error();
                    if error.raw_os_error() != Some(libc::ESRCH) {
                        return Err(error);
                    }
                }
            }
        }
        wait_for_cleanup(deadline, attempt)?;
        attempt = attempt.saturating_add(1);
    }
}
fn adopted_children() -> io::Result<Vec<libc::pid_t>> {
    let parent = process::id();
    match std::fs::read_to_string(format!("/proc/self/task/{parent}/children")) {
        Ok(children) => {
            return Ok(children
                .split_whitespace()
                .filter_map(|value| value.parse().ok())
                .filter(|pid| *pid > 1)
                .collect())
        }
        Err(error)
            if matches!(
                error.kind(),
                io::ErrorKind::NotFound | io::ErrorKind::PermissionDenied
            ) => {}
        Err(error) => return Err(error),
    }
    // Android kernels may omit CONFIG_PROC_CHILDREN. Read only visible process
    // metadata and verify direct parenthood with waitid before sending a signal.
    let parent = parent.to_string();
    let mut children = Vec::new();
    for entry in std::fs::read_dir("/proc")? {
        let entry = entry?;
        let Ok(pid) = entry.file_name().to_string_lossy().parse::<libc::pid_t>() else {
            continue;
        };
        if pid <= 1 {
            continue;
        }
        if let Ok(stat) = std::fs::read_to_string(entry.path().join("stat")) {
            if stat
                .rsplit_once(')')
                .and_then(|(_, fields)| fields.split_whitespace().nth(1))
                == Some(parent.as_str())
            {
                children.push(pid);
            }
        }
    }
    Ok(children)
}

fn wait_for_cleanup(deadline: Instant, attempt: u32) -> io::Result<()> {
    if Instant::now() >= deadline {
        return Err(io::Error::new(
            io::ErrorKind::TimedOut,
            "process group cleanup timed out",
        ));
    }
    let sleep_ms = match attempt {
        0 => 1,
        1 => 2,
        2 => 5,
        _ => 10,
    };
    std::thread::sleep(Duration::from_millis(sleep_ms));
    Ok(())
}

impl Drop for SupervisedChild {
    fn drop(&mut self) {
        let _ = self.close();
    }
}


#[cfg(all(test, target_os = "linux"))]
mod tests {
    use super::*;
    use std::io::{BufRead, BufReader};
    use std::process::Stdio;

    #[test]
    fn finish_signals_while_group_leader_is_still_waitable() {
        // The supervisor becomes a subreaper. Isolate this real process-tree
        // test from unrelated concurrently running Rust test cases.
        const ISOLATED: &str = "AGCLIO_TEST_GROUP_LEADER_ISOLATED";
        if std::env::var_os(ISOLATED).as_deref() != Some(std::ffi::OsStr::new("1")) {
            let status = Command::new(std::env::current_exe().unwrap())
                .args(["--exact", "process::tests::finish_signals_while_group_leader_is_still_waitable", "--nocapture"])
                .env(ISOLATED, "1")
                .status().unwrap();
            assert!(status.success());
            return;
        }

        fn ready_child(script: &str) -> SupervisedChild {
            let mut command = Command::new("/bin/sh");
            command.args(["-c", script]).process_group(0).stdout(Stdio::piped());
            let mut child = SupervisedChild::spawn(&mut command, false).unwrap();
            let mut line = String::new();
            BufReader::new(child.child.stdout.take().unwrap()).read_line(&mut line).unwrap();
            assert_eq!(line, "ready\n");
            child
        }

        let mut command = Command::new("/bin/sh");
        command.args(["-c", "exit 37"]).process_group(0);
        let mut child = SupervisedChild::spawn(&mut command, false).unwrap();
        child.wait_until_exit(|| false).unwrap();
        assert_eq!(child.finish().unwrap(), 37);

        // A cooperative provider exits during the real TERM grace. Its status
        // still belongs to the original leader and the group is cleaned up.
        let mut child = ready_child("trap 'exit 42' TERM; printf 'ready\\n'; while :; do sleep 60; done");
        assert_eq!(child.finish().unwrap(), 42);

        // An uncooperative provider needs the existing escalation.
        let mut child = ready_child("trap '' TERM; printf 'ready\\n'; exec sleep 60");
        assert_eq!(child.finish().unwrap(), 128 + libc::SIGKILL);

        // Deliberately lose the identity before finish. No numeric group
        // signal may be attempted; a cached Child status is not ownership.
        let mut command = Command::new("/bin/sh");
        command.args(["-c", "exit 11"]).process_group(0);
        let mut child = SupervisedChild::spawn(&mut command, false).unwrap();
        assert_eq!(child.child.wait().unwrap().code(), Some(11));
        assert_eq!(child.finish().unwrap_err().raw_os_error(), Some(libc::ECHILD));
    }
}
