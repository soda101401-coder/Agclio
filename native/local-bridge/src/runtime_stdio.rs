//! Shared owned stdio startup and shutdown for native CLI transports.
use std::{io, path::Path as FsPath, process::Stdio, time::Duration};
use tokio::{io::{AsyncReadExt, AsyncWriteExt, BufReader}, process::{Child, ChildStdin, Command}, time::timeout};

fn invalid(message: &'static str) -> io::Error { io::Error::other(message) }

pub(crate) async fn terminate(child: &mut Child) -> io::Result<std::process::ExitStatus> {
    if let Some(status) = child.try_wait()? { return Ok(status); }
    if let Some(pid) = child.id() {
        // Ask Runtime Core to clean up its owned process tree, not just the CLI.
        unsafe { libc::kill(pid as libc::pid_t, libc::SIGTERM); }
    }
    child.wait().await
}

pub(crate) async fn launch_runtime(core:&FsPath,cwd:&FsPath,frame:&[u8],record:Option<&FsPath>) -> io::Result<(Child,ChildStdin,BufReader<tokio::process::ChildStdout>,tokio::process::ChildStderr)> {
        let parent = std::process::id();
        let nonce = format!("{parent:032x}");
        let mut command=Command::new(core);
        command.args(["stdio-v1", &nonce, &parent.to_string()]);
        if let Some(record)=record {command.arg(record);}
        let mut child = command.current_dir(cwd).env_clear()
            .stdin(Stdio::piped()).stdout(Stdio::piped()).stderr(Stdio::piped())
            .kill_on_drop(true).spawn()?;
        let mut input = child.stdin.take().expect("piped input");
        let mut reader = BufReader::new(child.stdout.take().expect("piped output"));
        let errors = child.stderr.take().expect("piped errors");
        let startup = timeout(Duration::from_secs(3), async {
            let expected = format!("AGCLIO/1 {nonce} {parent}\n");
            let mut received = vec![0; expected.len()];
            reader.read_exact(&mut received).await?;
            if received != expected.as_bytes() { return Err(invalid("Runtime handshake mismatch")); }
            input.write_all(&(frame.len() as u32).to_be_bytes()).await?;
            input.write_all(frame).await?;
            Ok::<(),io::Error>(())
        }).await;
        if !matches!(startup, Ok(Ok(()))) {
            drop(input);
            let _ = terminate(&mut child).await;
            return Err(invalid("Runtime startup failed"));
        }
        Ok((child,input,reader,errors))
}

