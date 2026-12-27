//! Projects a native command's explicit, non-interactive device authorization challenge.
//! No process execution, credential collection or arbitrary stdout link discovery.
use crate::session_runtime::types::ToolRecord;
use serde_json::{json, Value};

const GH_DEVICE_URL: &str = "https://github.com/login/device";
const KEY: &str = "externalConnectionRequest";

fn plain_command(command: &str) -> Option<&str> {
    let mut command = command.trim();
    // Native commandExecution may report the literal shell wrapper around its argv.
    for prefix in ["/bin/bash -lc ", "bash -lc ", "/bin/sh -c ", "sh -c "] {
        if let Some(rest) = command.strip_prefix(prefix) {
            command = rest.strip_prefix('\'').and_then(|s| s.strip_suffix('\''))
                .or_else(|| rest.strip_prefix('"').and_then(|s| s.strip_suffix('"')))?;
            break;
        }
    }
    (!command.contains(|c: char| c.is_control() || ";|&<>$`\\\"'".contains(c))).then_some(command)
}

pub(super) fn is_device_login(tool: &ToolRecord) -> bool {
    if tool.kind != "bash" || tool.name != "commandExecution" || tool.status != "RUNNING" || tool.exit_code.is_some() {
        return false;
    }
    let Some(command) = tool.command.as_deref().and_then(plain_command) else { return false };
    let mut words = command.split_ascii_whitespace();
    let Some(executable) = words.next() else { return false };
    executable.rsplit('/').next() == Some("gh") && words.next() == Some("auth") && words.next() == Some("login")
}

fn plain_line(line: &str) -> String {
    // GH colors the leading notice and one-time code. Strip CSI presentation only.
    let mut chars = line.chars().peekable();
    let mut result = String::new();
    while let Some(c) = chars.next() {
        if c == '\u{1b}' && chars.peek() == Some(&'[') {
            chars.next();
            for code in chars.by_ref() {
                if ('@'..='~').contains(&code) { break; }
            }
        } else { result.push(c); }
    }
    result
}

fn valid_code(code: &str) -> bool {
    let bytes = code.trim().as_bytes();
    bytes.len() == 9 && bytes[4] == b'-' &&
        bytes.iter().enumerate().all(|(i, c)| i == 4 || c.is_ascii_uppercase() || c.is_ascii_digit())
}

fn observed_device_challenge(output: &str) -> bool {
    let mut has_code = false;
    for line in output.split_inclusive('\n').filter(|line| line.ends_with('\n')) {
        let plain = plain_line(line);
        let line = plain.trim().trim_start_matches('!').trim();
        if let Some(code) = line.strip_prefix("First copy your one-time code: ") {
            has_code = valid_code(code);
        } else if let Some(code) = line.strip_prefix("One-time code (").and_then(|s| s.strip_suffix(") copied to clipboard")) {
            has_code = valid_code(code);
        } else if has_code && line.strip_prefix("Open this URL to continue in your web browser: ") == Some(GH_DEVICE_URL) {
            // This is GH's non-interactive BrowseURL path; the CLI itself polls.
            return true;
        }
    }
    false
}

pub(super) fn has_request(tool: &ToolRecord) -> bool {
    tool.meta.get(KEY).is_some()
}

pub(super) fn project(tool: &mut ToolRecord, output: Option<&str>) {
    let challenge = is_device_login(tool) && observed_device_challenge(output.unwrap_or(&tool.output));
    if let Some(meta) = tool.meta.as_object_mut() { meta.remove(KEY); }
    if challenge {
        if tool.meta.is_null() { tool.meta = json!({}); }
        if let Some(meta) = tool.meta.as_object_mut() {
            meta.insert(KEY.to_owned(), json!({"kind":"githubDevice","url":GH_DEVICE_URL}));
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    fn tool(command: &str, output: &str) -> ToolRecord {
        ToolRecord { id:"tool".into(), kind:"bash".into(), name:"commandExecution".into(),
            status:"RUNNING".into(), command:Some(command.into()), output:output.into(), exit_code:None, meta:Value::Null }
    }
    const CHALLENGE: &str = "! First copy your one-time code: AB12-CD34\nOpen this URL to continue in your web browser: https://github.com/login/device\n";
    #[test]
    fn device_challenge_is_explicit_and_does_not_copy_credentials() {
        let mut record = tool("/bin/bash -lc 'gh auth login --web'", CHALLENGE);
        project(&mut record, None);
        assert_eq!(record.meta[KEY]["url"], GH_DEVICE_URL);
        assert!(!record.meta.to_string().contains("AB12"));
        record.status = "SUCCESS".into();
        project(&mut record, None);
        assert!(!has_request(&record));
    }
    #[test]
    fn ordinary_urls_installation_interactive_prompt_and_shell_injection_do_not_trigger() {
        for (cmd, out) in [
            ("gh auth login --web", GH_DEVICE_URL),
            ("apt install gh", CHALLENGE),
            ("echo gh auth login", CHALLENGE),
            ("gh auth login; echo anything", CHALLENGE),
            ("gh auth login --web", "! First copy your one-time code: AB12-CD34\nPress Enter to open https://github.com/login/device in your browser..."),
            ("gh auth login --web", "! First copy your one-time code: AB12-CD34\nOpen this URL to continue in your web browser: https://example.org/login/device"),
        ] {
            let mut record = tool(cmd,out);
            project(&mut record,None);
            assert!(!has_request(&record),"{cmd}");
        }
    }
    #[test]
    fn split_and_colored_native_challenge_requires_complete_real_prompt() {
        let mut record=tool("gh auth login --web", "\u{1b}[33m!\u{1b}[0m First copy your one-time code: \u{1b}[1mAB12-CD34\u{1b}[0m\n");
        project(&mut record,None);
        assert!(!has_request(&record));
        let combined = format!("{}Open this URL to continue in your web browser: {}\n",record.output,GH_DEVICE_URL);
        project(&mut record,Some(&combined));
        assert!(has_request(&record));
        record.status="TERMINATED".into();
        project(&mut record,Some(&combined));
        assert!(!has_request(&record));
    }
}
