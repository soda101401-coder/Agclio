use base64::Engine;
use serde_json::{Value, json};
use std::{
    env,
    error::Error,
    fs,
    io::{Read, Write},
    net::TcpStream,
    path::PathBuf,
    time::{Duration, SystemTime, UNIX_EPOCH},
};

const USAGE: &str = "\
agclio-phone — Zero-MCP Rust CLI for Agclio Android Control & GPT Skydive

USAGE:
  agclio-phone live <task> [--timeout <sec>]          Requires new system screen-sharing consent; use the app to start live control
  agclio-phone tree [--all] [--filter <q>]            Dump compact foreground UI tree with fresh e-ids
  agclio-phone batch <json> [--snapshot <id>] [--final] Execute 1-20 UI steps in one round-trip
  agclio-phone tap <eN | x y> [--long]                Tap or long-press element or screen pixels
  agclio-phone type <text> [--id <eN>] [--append] [--submit] Type via native InputConnection
  agclio-phone key <name>                             Press enter/search/tab/backspace/back/home/recents
  agclio-phone swipe <x1> <y1> <x2> <y2> [--ms <dur>] Swipe or drag between screen coordinates
  agclio-phone scroll <up|down|left|right> [--id <eN>] Scroll list or viewport
  agclio-phone shot [--out <path>] [--width <px>]     Capture screenshot to file and print path
  agclio-phone launch <package_or_name>               Launch installed app
  agclio-phone apps [filter]                          List launchable apps
  agclio-phone wait <text> [--ms <timeout>] [--gone]  Wait for text to appear or disappear
  agclio-phone shell <command> [--timeout <sec>]      Run Shizuku/ADB shell command
  agclio-phone status                                 Check screen/accessibility/Shizuku status
";

pub fn run(args: &[String]) -> Result<(), Box<dyn Error>> {
    if args.is_empty() || matches!(args[0].as_str(), "-h" | "--help" | "help") {
        print!("{USAGE}");
        return Ok(());
    }

    let (action, payload, shot_out) = parse_command(args)?;
    let url = env::var("AGCLIO_PHONE_URL")
        .map_err(|_| "AGCLIO_PHONE_URL is not set (start Agclio local bridge first)")?;
    let token = env::var("AGCLIO_PHONE_TOKEN")
        .map_err(|_| "AGCLIO_PHONE_TOKEN is not set (requires an existing managed phone grant)")?;

    let timeout_secs = if action == "android_live_run" {
        payload
            .get("timeout_seconds")
            .and_then(Value::as_u64)
            .unwrap_or(120)
            + 30
    } else {
        60
    };

    let body = json!({
        "action": action,
        "args": payload,
    })
    .to_string();

    let (status, resp_body) = http_post_loopback(&url, &token, &body, Duration::from_secs(timeout_secs))?;
    let parsed: Value = serde_json::from_str(&resp_body)
        .unwrap_or_else(|_| json!({ "ok": false, "text": resp_body }));

    let ok = status == 200 && parsed.get("ok").and_then(Value::as_bool).unwrap_or(false);
    let text = parsed.get("text").and_then(Value::as_str).unwrap_or("");

    if let Some(b64) = parsed.get("image_base64").and_then(Value::as_str) {
        let bytes = base64::engine::general_purpose::STANDARD.decode(b64)?;
        let out_path = shot_out.unwrap_or_else(default_shot_path);
        fs::write(&out_path, &bytes)?;
        if text.is_empty() {
            println!("Saved: {}", out_path.display());
        } else {
            println!("Saved: {}\n{}", out_path.display(), text);
        }
    } else if !text.is_empty() {
        if ok {
            println!("{text}");
        } else {
            eprintln!("{text}");
        }
    }

    if !ok {
        std::process::exit(1);
    }
    Ok(())
}

fn default_shot_path() -> PathBuf {
    let ts = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_millis())
        .unwrap_or(0);
    env::temp_dir().join(format!("agclio-screen-{ts}.jpg"))
}

pub(crate) fn parse_command(
    args: &[String],
) -> Result<(String, Value, Option<PathBuf>), Box<dyn Error>> {
    let cmd = args[0].as_str();
    let rest = &args[1..];
    match cmd {
        "status" => Ok(("android_get_status".into(), json!({}), None)),
        "live" => {
            let mut timeout: Option<u64> = None;
            let mut parts = Vec::new();
            let mut i = 0;
            while i < rest.len() {
                if rest[i] == "--timeout" && i + 1 < rest.len() {
                    timeout = Some(rest[i + 1].parse()?);
                    i += 2;
                } else {
                    parts.push(rest[i].as_str());
                    i += 1;
                }
            }
            let task = parts.join(" ").trim().to_owned();
            if task.is_empty() {
                return Err("Usage: agclio-phone live <task> [--timeout <sec>]".into());
            }
            let mut obj = json!({ "task": task });
            if let Some(t) = timeout {
                obj["timeout_seconds"] = json!(t);
            }
            Ok(("android_live_run".into(), obj, None))
        }
        "tree" => {
            let mut compact = true;
            let mut all_windows = false;
            let mut filter: Option<String> = None;
            let mut i = 0;
            while i < rest.len() {
                match rest[i].as_str() {
                    "--full" => {
                        compact = false;
                        i += 1;
                    }
                    "--all" => {
                        all_windows = true;
                        compact = false;
                        i += 1;
                    }
                    "--filter" if i + 1 < rest.len() => {
                        filter = Some(rest[i + 1].clone());
                        i += 2;
                    }
                    _ => i += 1,
                }
            }
            let mut obj = json!({ "compact": compact, "all_windows": all_windows });
            if let Some(f) = filter {
                obj["filter"] = json!(f);
            }
            Ok(("android_get_ui_tree".into(), obj, None))
        }
        "batch" => {
            if rest.is_empty() {
                return Err("Usage: agclio-phone batch <json> [--snapshot <id>] [--final]".into());
            }
            let raw: Value = serde_json::from_str(&rest[0])?;
            let mut snapshot: Option<String> = None;
            let mut include_final = false;
            let mut i = 1;
            while i < rest.len() {
                match rest[i].as_str() {
                    "--snapshot" if i + 1 < rest.len() => {
                        snapshot = Some(rest[i + 1].clone());
                        i += 2;
                    }
                    "--final" => {
                        include_final = true;
                        i += 1;
                    }
                    _ => i += 1,
                }
            }
            let mut obj = if raw.is_array() {
                json!({ "steps": raw })
            } else {
                raw
            };
            if let Some(s) = snapshot {
                obj["snapshot"] = json!(s);
            }
            if include_final {
                obj["include_final_snapshot"] = json!(true);
            }
            Ok(("android_batch".into(), obj, None))
        }
        "tap" => {
            if rest.is_empty() {
                return Err("Usage: agclio-phone tap <eN | x y> [--long]".into());
            }
            let long_press = rest.iter().any(|a| a == "--long");
            let pos: Vec<&String> = rest.iter().filter(|a| *a != "--long").collect();
            let mut obj = if pos.len() == 1 && pos[0].starts_with('e') {
                json!({ "element_id": pos[0] })
            } else if pos.len() >= 2 {
                let x: f64 = pos[0].parse()?;
                let y: f64 = pos[1].parse()?;
                json!({ "x": x, "y": y })
            } else {
                return Err("Expected element id (e.g. e12) or <x> <y> coordinates".into());
            };
            if long_press {
                obj["long_press"] = json!(true);
            }
            Ok(("android_tap".into(), obj, None))
        }
        "type" => {
            if rest.is_empty() {
                return Err("Usage: agclio-phone type <text> [--id <eN>] [--append] [--submit]".into());
            }
            let mut id: Option<String> = None;
            let mut append = false;
            let mut submit = false;
            let mut text_parts = Vec::new();
            let mut i = 0;
            while i < rest.len() {
                match rest[i].as_str() {
                    "--id" if i + 1 < rest.len() => {
                        id = Some(rest[i + 1].clone());
                        i += 2;
                    }
                    "--append" => {
                        append = true;
                        i += 1;
                    }
                    "--submit" => {
                        submit = true;
                        i += 1;
                    }
                    other => {
                        text_parts.push(other);
                        i += 1;
                    }
                }
            }
            let mut obj = json!({
                "text": text_parts.join(" "),
                "append": append,
                "submit": submit,
            });
            if let Some(eid) = id {
                obj["element_id"] = json!(eid);
            }
            Ok(("android_type_text".into(), obj, None))
        }
        "key" => {
            let k = rest.first().ok_or("Usage: agclio-phone key <name>")?.to_lowercase();
            if matches!(
                k.as_str(),
                "back" | "home" | "recents" | "notifications" | "quick_settings" | "power_dialog" | "lock_screen"
            ) {
                Ok(("android_global_action".into(), json!({ "action": k }), None))
            } else {
                Ok(("android_press_key".into(), json!({ "key": k }), None))
            }
        }
        "swipe" => {
            if rest.len() < 4 {
                return Err("Usage: agclio-phone swipe <x1> <y1> <x2> <y2> [--ms <dur>]".into());
            }
            let x1: f64 = rest[0].parse()?;
            let y1: f64 = rest[1].parse()?;
            let x2: f64 = rest[2].parse()?;
            let y2: f64 = rest[3].parse()?;
            let mut dur = 300u64;
            if let Some(pos) = rest.iter().position(|a| a == "--ms") {
                if let Some(val) = rest.get(pos + 1) {
                    dur = val.parse()?;
                }
            }
            Ok((
                "android_swipe".into(),
                json!({ "x1": x1, "y1": y1, "x2": x2, "y2": y2, "duration_ms": dur }),
                None,
            ))
        }
        "scroll" => {
            let dir = rest.first().ok_or("Usage: agclio-phone scroll <up|down|left|right> [--id <eN>]")?;
            let mut obj = json!({ "direction": dir });
            if let Some(pos) = rest.iter().position(|a| a == "--id") {
                if let Some(val) = rest.get(pos + 1) {
                    obj["element_id"] = json!(val);
                }
            }
            Ok(("android_scroll".into(), obj, None))
        }
        "shot" => {
            let mut out: Option<PathBuf> = None;
            let mut width = 540u32;
            let mut i = 0;
            while i < rest.len() {
                match rest[i].as_str() {
                    "--out" if i + 1 < rest.len() => {
                        out = Some(PathBuf::from(&rest[i + 1]));
                        i += 2;
                    }
                    "--width" if i + 1 < rest.len() => {
                        width = rest[i + 1].parse()?;
                        i += 2;
                    }
                    _ => i += 1,
                }
            }
            Ok(("android_screenshot".into(), json!({ "max_width": width, "quality": 70 }), out))
        }
        "launch" => {
            let target = rest.join(" ");
            if target.is_empty() {
                return Err("Usage: agclio-phone launch <package_or_name>".into());
            }
            let obj = if target.contains('.') && !target.contains(' ') {
                json!({ "package": target })
            } else {
                json!({ "name": target })
            };
            Ok(("android_launch_app".into(), obj, None))
        }
        "apps" => {
            let filter = rest.join(" ");
            Ok(("android_list_apps".into(), json!({ "filter": filter }), None))
        }
        "wait" => {
            if rest.is_empty() {
                return Err("Usage: agclio-phone wait <text> [--ms <timeout>] [--gone]".into());
            }
            let mut ms = 5000u64;
            let mut gone = false;
            let mut parts = Vec::new();
            let mut i = 0;
            while i < rest.len() {
                match rest[i].as_str() {
                    "--ms" if i + 1 < rest.len() => {
                        ms = rest[i + 1].parse()?;
                        i += 2;
                    }
                    "--gone" => {
                        gone = true;
                        i += 1;
                    }
                    other => {
                        parts.push(other);
                        i += 1;
                    }
                }
            }
            Ok((
                "android_wait_for".into(),
                json!({ "text": parts.join(" "), "timeout_ms": ms, "gone": gone }),
                None,
            ))
        }
        "shell" => {
            let mut timeout = 30u64;
            let mut parts = Vec::new();
            let mut i = 0;
            while i < rest.len() {
                if rest[i] == "--timeout" && i + 1 < rest.len() {
                    timeout = rest[i + 1].parse()?;
                    i += 2;
                } else {
                    parts.push(rest[i].as_str());
                    i += 1;
                }
            }
            let command = parts.join(" ");
            if command.is_empty() {
                return Err("Usage: agclio-phone shell <command> [--timeout <sec>]".into());
            }
            Ok(("android_adb_shell".into(), json!({ "command": command, "timeout_seconds": timeout }), None))
        }
        other => Err(format!("Unknown agclio-phone subcommand: {other}\n\n{USAGE}").into()),
    }
}

fn http_post_loopback(
    url: &str,
    token: &str,
    body: &str,
    timeout: Duration,
) -> Result<(u16, String), Box<dyn Error>> {
    let parsed = url::Url::parse(url)?;
    if parsed.scheme() != "http" || parsed.host_str() != Some("127.0.0.1") ||
        parsed.path() != "/api/phone/exec" || parsed.query().is_some() ||
        !parsed.username().is_empty() || parsed.password().is_some() ||
        token.is_empty() || token.bytes().any(|b| b.is_ascii_control()) {
        return Err("Expected the local Android phone endpoint and a valid process grant".into());
    }
    let host = "127.0.0.1";
    let port = parsed.port().ok_or("Local phone port is required")?;
    let path = parsed.path();

    let mut stream = TcpStream::connect((host, port))?;
    stream.set_read_timeout(Some(timeout))?;
    stream.set_write_timeout(Some(Duration::from_secs(15)))?;

    let req = format!(
        "POST {path} HTTP/1.1\r\nHost: {host}:{port}\r\nContent-Type: application/json\r\nX-Agclio-Local-Phone: {token}\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{body}",
        body.len()
    );
    stream.write_all(req.as_bytes())?;
    stream.flush()?;

    let mut raw = Vec::new();
    stream.read_to_end(&mut raw)?;
    let text = String::from_utf8_lossy(&raw);
    let (head, resp_body) = text
        .split_once("\r\n\r\n")
        .or_else(|| text.split_once("\n\n"))
        .ok_or("Invalid HTTP response from Agclio bridge")?;
    let status = head
        .lines()
        .next()
        .and_then(|line| line.split_whitespace().nth(1))
        .and_then(|code| code.parse::<u16>().ok())
        .unwrap_or(500);
    Ok((status, resp_body.to_owned()))
}
