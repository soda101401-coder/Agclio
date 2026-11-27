use std::io;
use std::os::unix::process::{CommandExt, ExitStatusExt};
use std::process::{self, Child, Command};
use std::time::{Duration, Instant};

pub struct SupervisedChild {
    child: Child,
    pid: libc::pid_t,
    cleanup_needed: bool,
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

impl SupervisedChild {
    pub fn spawn(command: &mut Command) -> io::Result<Self> {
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
        })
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

    pub fn finish(&mut self) -> io::Result<i32> {
        if !self.cleanup_needed {
            return Err(io::Error::from_raw_os_error(libc::ECHILD));
        }
        self.cleanup_needed = false;
        // Both transports spawn a process-group leader.
        if unsafe { libc::kill(-self.pid, libc::SIGKILL) } < 0 {
            let error = io::Error::last_os_error();
            if error.raw_os_error() != Some(libc::ESRCH) {
                return Err(error);
            }
        }
        let deadline = Instant::now() + Duration::from_secs(1);
        let status = loop {
            if let Some(status) = self.child.try_wait()? {
                break status;
            }
            wait_for_cleanup(deadline)?;
        };
        // Reap adopted descendants in the owned process group. Jobs that
        // established another process group are outside this guarantee.
        loop {
            let result = unsafe { libc::waitpid(-self.pid, std::ptr::null_mut(), libc::WNOHANG) };
            if result == 0 {
                wait_for_cleanup(deadline)?;
            } else if result < 0 {
                let error = io::Error::last_os_error();
                match error.raw_os_error() {
                    Some(libc::ECHILD) => break,
                    Some(libc::EINTR) => wait_for_cleanup(deadline)?,
                    _ => return Err(error),
                }
            }
        }
        Ok(status
            .code()
            .unwrap_or_else(|| 128 + status.signal().unwrap_or(0)))
    }
}

impl SupervisedChild {
    pub fn close(&mut self) -> io::Result<()> {
        if self.cleanup_needed {
            self.finish()?;
        }
        Ok(())
    }
}

fn wait_for_cleanup(deadline: Instant) -> io::Result<()> {
    if Instant::now() >= deadline {
        return Err(io::Error::new(
            io::ErrorKind::TimedOut,
            "process group cleanup timed out",
        ));
    }
    std::thread::sleep(Duration::from_millis(10));
    Ok(())
}

impl Drop for SupervisedChild {
    fn drop(&mut self) {
        let _ = self.close();
    }
}
