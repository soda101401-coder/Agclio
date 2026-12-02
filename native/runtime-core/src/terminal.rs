use crate::{
    process::guard_parent,
    pty,
    session::{Phase, Registration},
};
use std::io;
use std::path::Path;
use std::process::Command;

pub struct RawTerminal {
    saved: libc::termios,
    flags: [libc::c_int; 2],
}

impl RawTerminal {
    fn enter() -> io::Result<Self> {
        let mut saved = unsafe { std::mem::zeroed() };
        if unsafe { libc::tcgetattr(0, &mut saved) } < 0 {
            return Err(io::Error::last_os_error());
        }
        let flags = unsafe { [libc::fcntl(0, libc::F_GETFL), libc::fcntl(1, libc::F_GETFL)] };
        if flags.iter().any(|flag| *flag < 0) {
            return Err(io::Error::last_os_error());
        }
        let mut raw = saved;
        unsafe { libc::cfmakeraw(&mut raw) };
        if unsafe { libc::tcsetattr(0, libc::TCSANOW, &raw) } < 0 {
            return Err(io::Error::last_os_error());
        }
        Ok(Self { saved, flags })
    }
}

impl Drop for RawTerminal {
    fn drop(&mut self) {
        unsafe {
            libc::tcsetattr(0, libc::TCSANOW, &self.saved);
            libc::fcntl(0, libc::F_SETFL, self.flags[0]);
            libc::fcntl(1, libc::F_SETFL, self.flags[1]);
        }
    }
}

pub fn run(args: &[String]) -> io::Result<i32> {
    let [parent, directory, ownership, program, argv0, args @ ..] = args else {
        return Err(io::Error::new(
            io::ErrorKind::InvalidInput,
            "invalid terminal arguments",
        ));
    };
    let parent = parent.parse::<libc::pid_t>().unwrap_or(0);
    if parent <= 1 || crate::stopped(parent) || !Path::new(program).is_absolute() {
        return Err(io::Error::new(
            io::ErrorKind::InvalidInput,
            "invalid terminal host or executable",
        ));
    }
    let owned = match ownership.as_str() {
        "owned" => true,
        "group" => false,
        _ => {
            return Err(io::Error::new(
                io::ErrorKind::InvalidInput,
                "invalid terminal ownership",
            ))
        }
    };
    crate::install_signals()?;
    let mut record = Registration::claim(Path::new(directory), "terminal-v1")?;
    if record.environment_bound() && !owned {
        eprintln!("Environment-bound terminal requires owned-tree supervision");
        let code = crate::session::complete(Some(&mut record), Ok((Phase::Cancelled, 143)))?;
        crate::session::confirm_owned_cleanup(record.directory(), code)?;
        return Ok(code);
    }
    let run = |parent| {
        let result = (|| {
            let size = pty::Size::from_tty()?;
            let _raw = RawTerminal::enter()?;
            use std::os::unix::process::CommandExt;
            let mut command = Command::new(program);
            command.arg0(argv0).args(args);
            guard_parent(&mut command);
            pty::run(
                command,
                size,
                owned,
                true,
                || crate::stopped(parent),
                || record.transition(Phase::Running, None),
            )
        })();
        crate::session::complete(Some(&mut record), result)
    };
    if owned {
        let code = crate::process::supervise_owned(parent, run)?;
        crate::session::confirm_owned_cleanup(record.directory(), code)?;
        Ok(code)
    } else {
        let mut run = run;
        run(parent)
    }
}
