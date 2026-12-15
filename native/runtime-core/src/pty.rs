use crate::process::SupervisedChild;
use crate::session::Phase;
use serde::Deserialize;
use std::fs::File;
use std::io::{self, Read, Write};
use std::os::fd::{AsRawFd, FromRawFd, RawFd};
use std::os::unix::process::CommandExt;
use std::process::{Command, Stdio};
use std::time::{Duration, Instant};

const INPUT_LIMIT: usize = 1024 * 1024;
const POLL_MS: libc::c_int = 50;
const IDLE_POLL_MS: libc::c_int = 1000;

#[derive(Clone, Copy, Deserialize, PartialEq)]
#[serde(deny_unknown_fields)]
pub struct Size {
    rows: u16,
    cols: u16,
}

impl Size {
    pub fn from_tty() -> io::Result<Self> {
        let mut size: libc::winsize = unsafe { std::mem::zeroed() };
        if unsafe { libc::ioctl(0, libc::TIOCGWINSZ, &mut size) } < 0 {
            return Err(io::Error::last_os_error());
        }
        Ok(Self {
            rows: size.ws_row.max(1),
            cols: size.ws_col.max(1),
        })
    }

    fn apply(&self, fd: RawFd) -> io::Result<()> {
        let size = self.winsize()?;
        if unsafe { libc::ioctl(fd, libc::TIOCSWINSZ, &size) } < 0 {
            return Err(io::Error::last_os_error());
        }
        Ok(())
    }

    fn winsize(&self) -> io::Result<libc::winsize> {
        if self.rows == 0 || self.cols == 0 {
            return Err(invalid("PTY size must be nonzero"));
        }
        Ok(libc::winsize {
            ws_row: self.rows,
            ws_col: self.cols,
            ws_xpixel: 0,
            ws_ypixel: 0,
        })
    }
}

fn invalid(message: &'static str) -> io::Error {
    io::Error::new(io::ErrorKind::InvalidData, message)
}

fn poll(fields: &mut [libc::pollfd], timeout_ms: libc::c_int) -> io::Result<()> {
    let result = unsafe { libc::poll(fields.as_mut_ptr(), fields.len() as libc::nfds_t, timeout_ms) };
    if result < 0 {
        let error = io::Error::last_os_error();
        if error.kind() != io::ErrorKind::Interrupted {
            return Err(error);
        }
    }
    Ok(())
}

fn watch(fd: RawFd, events: libc::c_short) -> libc::pollfd {
    libc::pollfd {
        fd: if events == 0 || fd < 0 { -1 } else { fd },
        events,
        revents: 0,
    }
}

pub(crate) fn readable(fd: RawFd) -> io::Result<bool> {
    let mut field = [watch(fd, libc::POLLIN)];
    poll(&mut field, POLL_MS)?;
    Ok(field[0].revents != 0)
}

fn nonblocking(fd: RawFd) -> io::Result<()> {
    let flags = unsafe { libc::fcntl(fd, libc::F_GETFL) };
    if flags < 0 || unsafe { libc::fcntl(fd, libc::F_SETFL, flags | libc::O_NONBLOCK) } < 0 {
        return Err(io::Error::last_os_error());
    }
    Ok(())
}

fn open(size: Size) -> io::Result<(File, File)> {
    let (mut master, mut slave) = (-1, -1);
    let size = size.winsize()?;
    if unsafe {
        libc::openpty(
            &mut master,
            &mut slave,
            std::ptr::null_mut(),
            std::ptr::null(),
            &size,
        )
    } < 0
    {
        return Err(io::Error::last_os_error());
    }
    let (master, slave) = unsafe { (File::from_raw_fd(master), File::from_raw_fd(slave)) };
    for fd in [master.as_raw_fd(), slave.as_raw_fd()] {
        if unsafe { libc::fcntl(fd, libc::F_SETFD, libc::FD_CLOEXEC) } < 0 {
            return Err(io::Error::last_os_error());
        }
    }
    nonblocking(master.as_raw_fd())?;
    Ok((master, slave))
}

#[derive(Default)]
struct Frames {
    header: [u8; 4],
    header_bytes: usize,
    payload: Vec<u8>,
    payload_bytes: usize,
}

enum Input {
    Bytes(Vec<u8>),
    Resize(Size),
    Cancel,
}

impl Frames {
    fn next(&mut self, input: &mut impl Read) -> io::Result<Option<Input>> {
        if self.header_bytes < self.header.len() {
            let n = input.read(&mut self.header[self.header_bytes..])?;
            if n == 0 {
                return if self.header_bytes == 0 {
                    Ok(Some(Input::Cancel))
                } else {
                    Err(invalid("partial PTY frame header"))
                };
            }
            self.header_bytes += n;
            if self.header_bytes < self.header.len() {
                return Ok(None);
            }
            let len = u32::from_be_bytes(self.header) as usize;
            if !(1..=INPUT_LIMIT).contains(&len) {
                return Err(invalid("invalid PTY frame length"));
            }
            self.payload.resize(len, 0);
        }
        let n = input.read(&mut self.payload[self.payload_bytes..])?;
        if n == 0 {
            return Err(invalid("partial PTY frame"));
        }
        self.payload_bytes += n;
        if self.payload_bytes < self.payload.len() {
            return Ok(None);
        }
        self.header_bytes = 0;
        self.payload_bytes = 0;
        let bytes = std::mem::take(&mut self.payload);
        match bytes.as_slice() {
            [1, data @ ..] if !data.is_empty() => Ok(Some(Input::Bytes(data.to_vec()))),
            [2, r1, r2, c1, c2] => Ok(Some(Input::Resize(Size {
                rows: u16::from_be_bytes([*r1, *r2]),
                cols: u16::from_be_bytes([*c1, *c2]),
            }))),
            [3] => Ok(Some(Input::Cancel)),
            _ => Err(invalid("invalid PTY frame")),
        }
    }
}

fn retryable(error: &io::Error) -> bool {
    matches!(
        error.kind(),
        io::ErrorKind::WouldBlock | io::ErrorKind::Interrupted
    )
}

pub fn run(
    mut command: Command,
    size: Size,
    owned_tree: bool,
    outer_tty: bool,
    cancelled: impl Fn() -> bool,
    started: impl FnOnce() -> io::Result<()>,
) -> io::Result<(Phase, i32)> {
    let (mut master, slave) = open(size)?;
    command
        .stdin(Stdio::from(slave.try_clone()?))
        .stdout(Stdio::from(slave.try_clone()?))
        .stderr(Stdio::from(slave));
    // setsid makes the new child the session and process group leader.
    unsafe {
        command.pre_exec(|| {
            if libc::setsid() < 0 || libc::ioctl(libc::STDIN_FILENO, libc::TIOCSCTTY, 0) < 0 {
                return Err(io::Error::last_os_error());
            }
            Ok(())
        });
    }
    nonblocking(libc::STDIN_FILENO)?;
    nonblocking(libc::STDOUT_FILENO)?;
    let mut child = SupervisedChild::spawn(&mut command, owned_tree)?;
    drop(command);
    let result = started().and_then(|()| {
        relay(
            &mut child,
            &mut master,
            outer_tty.then_some(size),
            cancelled,
        )
    });
    // Hang up the controlling terminal before terminating the owned group.
    drop(master);
    let cleanup = child.close();
    result.and_then(|status| cleanup.map(|()| status))
}

fn relay(
    child: &mut SupervisedChild,
    master: &mut File,
    mut tty_size: Option<Size>,
    cancelled: impl Fn() -> bool,
) -> io::Result<(Phase, i32)> {
    let fd = master.as_raw_fd();
    let mut input = Fd(libc::STDIN_FILENO);
    let mut output = Fd(libc::STDOUT_FILENO);
    let mut frames = Frames::default();
    let mut pending_input = Vec::new();
    let mut display = [0u8; 8192];
    let mut unread = 0..0;
    let mut open = true;
    let mut exited = None;
    let exit_fd = child.open_exit_fd();
    loop {
        if cancelled() || unsafe { libc::getppid() } == 1 {
            return Ok((Phase::Cancelled, 143));
        }
        if exited.is_none() && child.exited()? {
            exited = Some((child.finish()?, Instant::now() + Duration::from_secs(5)));
            pending_input.clear();
        }
        if let Some((status, deadline)) = exited {
            if !open && unread.is_empty() {
                return Ok((Phase::Exited, status));
            }
            if Instant::now() >= deadline {
                return Err(io::Error::new(
                    io::ErrorKind::TimedOut,
                    "PTY output drain timed out",
                ));
            }
        }
        if let Some(previous) = tty_size.filter(|_| exited.is_none()) {
            let size = match Size::from_tty() {
                Ok(size) => size,
                Err(error) if error.raw_os_error() == Some(libc::EIO) => {
                    return Ok((Phase::Cancelled, 143))
                }
                Err(error) => return Err(error),
            };
            if size != previous {
                size.apply(fd)?;
                tty_size = Some(size);
            }
        }
        let mut fields = [
            watch(
                input.0,
                if exited.is_none() && pending_input.is_empty() {
                    libc::POLLIN
                } else {
                    0
                },
            ),
            watch(
                fd,
                if open && unread.is_empty() {
                    libc::POLLIN
                } else {
                    0
                } | if open && !pending_input.is_empty() {
                    libc::POLLOUT
                } else {
                    0
                },
            ),
            watch(output.0, if unread.is_empty() { 0 } else { libc::POLLOUT }),
            watch(
                if exited.is_none() {
                    exit_fd.as_ref().map(|f| f.as_raw_fd()).unwrap_or(-1)
                } else {
                    -1
                },
                if exited.is_none() && exit_fd.is_some() {
                    libc::POLLIN
                } else {
                    0
                },
            ),
        ];
        if exited.is_none() && !pending_input.is_empty() {
            fields[0].fd = input.0;
        }
        let timeout_ms = if let Some((_, deadline)) = exited {
            let remaining = deadline.saturating_duration_since(Instant::now());
            remaining.as_millis().min(POLL_MS as u128) as libc::c_int
        } else if tty_size.is_some() || exit_fd.is_none() {
            POLL_MS
        } else {
            IDLE_POLL_MS
        };
        poll(&mut fields, timeout_ms)?;
        if !pending_input.is_empty() && fields[0].revents & (libc::POLLHUP | libc::POLLERR) != 0 {
            return Ok((Phase::Cancelled, 143));
        }
        if exited.is_none() && pending_input.is_empty() && fields[0].revents != 0 {
            let frame = if tty_size.is_some() {
                let mut data = vec![0u8; 4096];
                match input.read(&mut data) {
                    Ok(0) => Ok(Some(Input::Cancel)),
                    Ok(n) => {
                        data.truncate(n);
                        Ok(Some(Input::Bytes(data)))
                    }
                    Err(error) if error.raw_os_error() == Some(libc::EIO) => {
                        Ok(Some(Input::Cancel))
                    }
                    Err(error) => Err(error),
                }
            } else {
                frames.next(&mut input)
            };
            match frame {
                Ok(Some(Input::Bytes(data))) => pending_input = data,
                Ok(Some(Input::Resize(size))) => size.apply(fd)?,
                Ok(Some(Input::Cancel)) => return Ok((Phase::Cancelled, 143)),
                Ok(None) => {}
                Err(error) if retryable(&error) => {}
                Err(error) => return Err(error),
            }
        }
        if fields[1].revents & (libc::POLLIN | libc::POLLHUP | libc::POLLERR) != 0
            && unread.is_empty()
        {
            match master.read(&mut display) {
                Ok(0) => open = false,
                Ok(n) => unread = 0..n,
                Err(error) if error.raw_os_error() == Some(libc::EIO) => open = false,
                Err(error) if retryable(&error) => {}
                Err(error) => return Err(error),
            }
        }
        if exited.is_none() && open && fields[1].revents & libc::POLLOUT != 0 && !pending_input.is_empty() {
            match master.write(&pending_input) {
                Ok(n) => {
                    pending_input.drain(..n);
                }
                Err(error) if retryable(&error) => {}
                Err(error) => return Err(error),
            }
        }
        if fields[2].revents != 0 && !unread.is_empty() {
            match output.write(&display[unread.clone()]) {
                Ok(n) => unread.start += n,
                Err(error) if retryable(&error) => {}
                Err(error) => return Err(error),
            }
        }
    }
}

struct Fd(RawFd);

impl Read for Fd {
    fn read(&mut self, bytes: &mut [u8]) -> io::Result<usize> {
        let n = unsafe { libc::read(self.0, bytes.as_mut_ptr().cast(), bytes.len()) };
        if n < 0 {
            Err(io::Error::last_os_error())
        } else {
            Ok(n as usize)
        }
    }
}

impl Write for Fd {
    fn write(&mut self, bytes: &[u8]) -> io::Result<usize> {
        let n = unsafe { libc::write(self.0, bytes.as_ptr().cast(), bytes.len()) };
        if n < 0 {
            Err(io::Error::last_os_error())
        } else {
            Ok(n as usize)
        }
    }

    fn flush(&mut self) -> io::Result<()> {
        Ok(())
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn frames_preserve_payload_and_bound_size() {
        let mut frames = Frames::default();
        let mut stream = &[0, 0, 0, 4, 1, 0, 255, 10, 0, 0, 0, 1, 3][..];
        assert!(
            matches!(frames.next(&mut stream).unwrap(), Some(Input::Bytes(bytes)) if bytes == [0, 255, 10])
        );
        assert!(matches!(
            frames.next(&mut stream).unwrap(),
            Some(Input::Cancel)
        ));
        for length in [0, INPUT_LIMIT as u32 + 1] {
            assert_eq!(
                frames
                    .next(&mut &length.to_be_bytes()[..])
                    .err()
                    .unwrap()
                    .kind(),
                io::ErrorKind::InvalidData
            );
            frames = Frames::default();
        }
    }

    #[test]
    fn partial_header_and_rejected_resize() {
        let mut frames = Frames::default();
        assert!(frames.next(&mut &[0, 0][..]).unwrap().is_none());
        let mut stream = &[0, 5, 2, 0, 0, 0, 80][..];
        let Some(Input::Resize(size)) = frames.next(&mut stream).unwrap() else {
            panic!("resize frame expected");
        };
        assert!(size.winsize().is_err());
        assert!(frames.next(&mut &[0][..]).unwrap().is_none());
        assert!(frames.next(&mut &[][..]).is_err());
    }
}
