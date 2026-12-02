//! Translate native Hub startup output into bounded, generation-scoped
//! feedback. Do not retain raw lines or print OAuth URLs/credentials.
use std::{sync::Arc, time::{Duration, Instant}};
use tokio::{io::{AsyncRead, AsyncReadExt}, sync::Mutex};
const MAX_LINE: usize = 16 * 1024;
const MAX_URL: usize = 4096;
const URL_TTL: Duration = Duration::from_secs(120);

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub(crate) enum Diagnostic {
    Panic,
    Fatal,
    Signal,
    Loader,
    ExecutableFormat,
    PermissionDenied,
    PortOccupied,
    Dns,
    Tls,
    NetworkUnreachable,
    MissingFile,
    StorageFull,
    ReadOnly,
}

#[derive(Default)]
pub(crate) struct Feedback {
    login: Option<(String, Instant)>,
    login_attempt: u64,
    login_deadline: Option<Instant>,
    pub(crate) login_event: Arc<tokio::sync::Notify>,
    pub(crate) recent_diagnostics: std::collections::VecDeque<Diagnostic>,
    pub diagnostic: Option<Diagnostic>,
    pub output_lines: u64,
    pub oversized_lines: u64,
}

impl Feedback {
    fn line(&mut self, line: &[u8]) {
        self.output_lines = self.output_lines.saturating_add(1);
        let Ok(text) = std::str::from_utf8(line) else { return };
        let text = text.trim();
        let lower = text.to_ascii_lowercase();
        let detail = if lower.contains("address already in use") || lower.contains("eaddrinuse") {
            Some(Diagnostic::PortOccupied)
        } else if lower.contains("cannot open shared object file") || lower.contains("error while loading shared libraries") ||
            lower.contains("cannot link executable") || (lower.contains("ld-linux") && lower.contains("not found")) {
            Some(Diagnostic::Loader)
        } else if lower.contains("exec format error") {
            Some(Diagnostic::ExecutableFormat)
        } else if lower.contains("permission denied") {
            Some(Diagnostic::PermissionDenied)
        } else if lower.contains("no space left on device") {
            Some(Diagnostic::StorageFull)
        } else if lower.contains("read-only file system") {
            Some(Diagnostic::ReadOnly)
        } else if lower.contains("certificate signed by unknown authority") || lower.contains("certificate verify failed") ||
            lower.contains("x509:") {
            Some(Diagnostic::Tls)
        } else if lower.contains("no such host") || lower.contains("temporary failure in name resolution") ||
            lower.contains("eai_again") {
            Some(Diagnostic::Dns)
        } else if lower.contains("network is unreachable") {
            Some(Diagnostic::NetworkUnreachable)
        } else if lower.contains("no such file or directory") {
            Some(Diagnostic::MissingFile)
        } else { None };
        if let Some(detail) = detail { self.diagnostic = Some(detail); }
        if text.starts_with("panic:") {
            self.diagnostic = Some(Diagnostic::Panic);
        } else if text.starts_with("fatal error:") {
            self.diagnostic = Some(Diagnostic::Fatal);
        } else if ["SIGSEGV", "SIGBUS", "SIGABRT"].iter().any(|prefix| text.starts_with(prefix)) {
            self.diagnostic = Some(Diagnostic::Signal);
        }
        if let Some(kind) = self.diagnostic {
            if self.recent_diagnostics.back() != Some(&kind) {
                if self.recent_diagnostics.len() == 16 { self.recent_diagnostics.pop_front(); }
                self.recent_diagnostics.push_back(kind);
            }
        }
        if self.login_deadline.is_some_and(|deadline| Instant::now() < deadline) {
            if let Some(url) = login_url(text) {
                self.login = Some((url, Instant::now()));
                self.login_event.notify_one();
            }
        }
    }

    /// Keep the URL available for the current attempt until it expires.
    pub(crate) fn begin_login(&mut self) -> u64 {
        self.login_attempt = self.login_attempt.wrapping_add(1).max(1);
        self.login = None;
        self.login_deadline = Some(Instant::now() + URL_TTL);
        self.login_event.notify_one();
        self.login_attempt
    }

    pub(crate) fn login_url(&self, attempt: u64) -> Option<String> {
        if attempt != self.login_attempt ||
            !self.login_deadline.is_some_and(|deadline| Instant::now() < deadline) {
            return None;
        }
        self.login.as_ref().and_then(|(url, observed)| {
            (observed.elapsed() <= URL_TTL).then(|| url.clone())
        })
    }

    pub(crate) fn clear_login(&mut self) {
        self.login = None;
        self.login_deadline = None;
    }
}

fn login_url(line: &str) -> Option<String> {
    // Same source pattern as Go, additionally verify the parsed origin.
    static RE: std::sync::LazyLock<regex::Regex> = std::sync::LazyLock::new(||
        regex::Regex::new(r#"https://accounts\.google\.com/[^\s"'<>]+"#).expect("constant login URL regex"));
    let re = &*RE;
    let login = re.find_iter(line).find_map(|m| {
        let value = m.as_str();
        if value.len() > MAX_URL { return None; }
        let parsed = url::Url::parse(value).ok()?;
        if parsed.scheme() == "https" && parsed.host_str() == Some("accounts.google.com")
            && parsed.username().is_empty() && parsed.password().is_none()
            && parsed.port_or_known_default() == Some(443) {
            Some(value.to_owned())
        } else {
            None
        }
    });
    login
}

/// Drain both pipes concurrently in fixed-size chunks. Overlong lines are
/// discarded through their next newline; they never become truncated URLs.
pub(crate) async fn drain<R: AsyncRead + Unpin>(mut reader: R, feedback: Arc<Mutex<Feedback>>) {
    let mut chunk = [0_u8; 4096];
    let mut line = Vec::new();
    let mut oversized = false;
    loop {
        let n = match reader.read(&mut chunk).await {
            Ok(0) | Err(_) => break,
            Ok(n) => n,
        };
        for &byte in &chunk[..n] {
            if byte == b'\n' {
                let mut state = feedback.lock().await;
                if oversized {
                    state.oversized_lines = state.oversized_lines.saturating_add(1);
                } else {
                    state.line(&line);
                }
                line.clear();
                oversized = false;
            } else if !oversized {
                if line.len() == MAX_LINE {
                    line.clear();
                    oversized = true;
                } else {
                    line.push(byte);
                }
            }
        }
    }
    let mut state = feedback.lock().await;
    if oversized {
        state.oversized_lines = state.oversized_lines.saturating_add(1);
    } else if !line.is_empty() {
        state.line(&line);
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn reports_actionable_cli_failure_without_retaining_raw_output() {
        let mut feedback = Feedback::default();
        feedback.line(b"lookup private.example: no such host");
        assert_eq!(feedback.diagnostic, Some(Diagnostic::Dns));
        feedback.line(b"error while loading shared libraries: private/path");
        assert_eq!(feedback.diagnostic, Some(Diagnostic::Loader));
        feedback.line(b"bind: address already in use");
        assert_eq!(feedback.diagnostic, Some(Diagnostic::PortOccupied));
        assert!(feedback.login.is_none());
        assert_eq!(feedback.recent_diagnostics.iter().copied().collect::<Vec<_>>(),
            vec![Diagnostic::Dns, Diagnostic::Loader, Diagnostic::PortOccupied]);
    }

    #[tokio::test]
    async fn native_login_output_wakes_waiter_without_polling() {
        let mut feedback = Feedback::default();
        let attempt = feedback.begin_login();
        let event = feedback.login_event.clone();
        event.notified().await; // consume the attempt-change notification
        feedback.line(b"ordinary startup output");
        assert!(feedback.login_url(attempt).is_none());
        feedback.line(b"https://accounts.google.com/o/oauth2/auth?state=fixture");
        tokio::time::timeout(Duration::from_millis(100), event.notified()).await.unwrap();
        assert!(feedback.login_url(attempt).is_some());
    }

    #[test]
    fn login_url_survives_retrieval_and_is_scoped_to_attempt() {
        let mut feedback = Feedback::default();
        let attempt = feedback.begin_login();
        feedback.line(b"Sign in: https://accounts.google.com/o/oauth2/auth?state=example");
        let url = Some("https://accounts.google.com/o/oauth2/auth?state=example");
        assert_eq!(feedback.login_url(attempt).as_deref(), url);
        assert_eq!(feedback.login_url(attempt).as_deref(), url);
        let next = feedback.begin_login();
        assert!(feedback.login_url(attempt).is_none());
        feedback.line(b"https://accounts.google.com.evil.invalid/login");
        assert!(feedback.login_url(next).is_none());
        feedback.line(b"fatal error: example");
        assert_eq!(feedback.diagnostic, Some(Diagnostic::Fatal));
    }
}
