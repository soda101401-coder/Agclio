use std::time::Duration;
use tokio::{
    io::{AsyncReadExt, AsyncWriteExt},
    net::TcpListener,
    sync::oneshot,
};
use url::Url;

use super::SESSION_TTL;

fn constant_time_eq(a: &str, b: &str) -> bool {
    let ab = a.as_bytes();
    let bb = b.as_bytes();
    if ab.len() != bb.len() {
        return false;
    }
    let mut diff = 0u8;
    for (x, y) in ab.iter().zip(bb.iter()) {
        diff |= x ^ y;
    }
    diff == 0
}

fn escape_html(input: &str) -> String {
    input
        .replace('&', "&amp;")
        .replace('<', "&lt;")
        .replace('>', "&gt;")
        .replace('"', "&quot;")
        .replace('\'', "&#39;")
}

fn render_callback_html(ok: bool, detail: &str) -> String {
    let title = if ok {
        "Authorization Complete"
    } else {
        "Authorization Failed"
    };
    let heading = if ok {
        "MCP Authorization Complete"
    } else {
        "MCP Authorization Failed"
    };
    let body = if ok {
        "You can close this tab and return to Agclio.".to_owned()
    } else {
        escape_html(detail)
    };
    format!(
        "<!doctype html><html lang=\"en\"><head><meta charset=\"utf-8\"><meta name=\"viewport\" content=\"width=device-width,initial-scale=1\"><title>{title}</title><style>body{{font-family:-apple-system,BlinkMacSystemFont,sans-serif;background:#f7f8fa;color:#111827;display:flex;align-items:center;justify-content:center;min-height:100vh;margin:0;padding:24px}}main{{max-width:420px;background:#fff;border:1px solid #e5e7eb;border-radius:16px;padding:24px;box-shadow:0 8px 24px rgba(0,0,0,.06)}}h1{{font-size:18px;margin:0 0 8px}}p{{font-size:14px;line-height:1.5;color:#4b5563;margin:0}}</style></head><body><main><h1>{heading}</h1><p>{body}</p></main></body></html>"
    )
}

fn parse_callback_query(
    request_target: &str,
    expected_state: &str,
    expected_issuer: Option<&str>,
    require_iss: bool,
) -> Option<Result<String, String>> {
    let dummy = Url::parse(&format!("http://127.0.0.1{request_target}")).ok()?;
    if dummy.path() != "/oauth/callback" {
        return None;
    }
    let mut code: Option<String> = None;
    let mut state: Option<String> = None;
    let mut error: Option<String> = None;
    let mut error_description: Option<String> = None;
    let mut iss: Option<String> = None;
    for (k, v) in dummy.query_pairs() {
        match k.as_ref() {
            "code" => code = Some(v.into_owned()),
            "state" => state = Some(v.into_owned()),
            "error" => error = Some(v.into_owned()),
            "error_description" => error_description = Some(v.into_owned()),
            "iss" => iss = Some(v.into_owned()),
            _ => {}
        }
    }

    if let Some(err_code) = error {
        let msg = match error_description {
            Some(desc) if !desc.trim().is_empty() => format!("{err_code}: {desc}"),
            _ => err_code,
        };
        return Some(Err(msg));
    }

    match state {
        Some(actual) if constant_time_eq(&actual, expected_state) => {}
        _ => return Some(Err("OAuth state mismatch".to_owned())),
    }

    if let Some(expected) = expected_issuer {
        let norm_expected = expected.trim().trim_end_matches('/');
        match iss.as_deref().map(str::trim).filter(|s| !s.is_empty()) {
            Some(actual_iss) => {
                let norm_actual = actual_iss.trim_end_matches('/');
                if !norm_expected.is_empty() && norm_actual != norm_expected {
                    return Some(Err("OAuth issuer (iss) mismatch".to_owned()));
                }
            }
            None if require_iss && !norm_expected.is_empty() => {
                return Some(Err(
                    "Authorization callback missing required iss parameter".to_owned(),
                ));
            }
            None => {}
        }
    }

    match code.filter(|c| !c.trim().is_empty()) {
        Some(c) => Some(Ok(c)),
        None => Some(Err(
            "Authorization callback missing code parameter".to_owned(),
        )),
    }
}

async fn write_http_response(
    stream: &mut tokio::net::TcpStream,
    status_line: &str,
    content_type: &str,
    body: &str,
) {
    let payload = format!(
        "HTTP/1.1 {status_line}\r\nContent-Type: {content_type}\r\nContent-Length: {}\r\nCache-Control: no-store\r\nReferrer-Policy: no-referrer\r\nConnection: close\r\n\r\n{body}",
        body.len()
    );
    let _ = stream.write_all(payload.as_bytes()).await;
    let _ = stream.shutdown().await;
}

pub(super) fn spawn_loopback_callback_listener(
    listener: TcpListener,
    expected_state: String,
    expected_issuer: Option<String>,
    require_iss: bool,
    result_tx: oneshot::Sender<Result<String, String>>,
    mut cancel_rx: oneshot::Receiver<()>,
) {
    tokio::spawn(async move {
        let deadline = tokio::time::Instant::now() + SESSION_TTL;
        let mut result_tx = Some(result_tx);
        loop {
            let accept_res = tokio::select! {
                _ = &mut cancel_rx => {
                    if let Some(tx) = result_tx.take() {
                        let _ = tx.send(Err("Authorization cancelled".to_owned()));
                    }
                    break;
                }
                _ = tokio::time::sleep_until(deadline) => {
                    if let Some(tx) = result_tx.take() {
                        let _ = tx.send(Err("Authorization timed out waiting for callback".to_owned()));
                    }
                    break;
                }
                accepted = listener.accept() => accepted,
            };

            let Ok((mut stream, _)) = accept_res else {
                break;
            };

            let mut buf = [0u8; 8192];
            let read_len =
                match tokio::time::timeout(Duration::from_secs(5), stream.read(&mut buf)).await {
                    Ok(Ok(n)) if n > 0 => n,
                    _ => continue,
                };
            let req_text = String::from_utf8_lossy(&buf[..read_len]);
            let first_line = req_text.lines().next().unwrap_or("");
            let mut parts = first_line.split_whitespace();
            let method = parts.next().unwrap_or("");
            let target = parts.next().unwrap_or("");

            if method != "GET" {
                write_http_response(
                    &mut stream,
                    "405 Method Not Allowed",
                    "text/plain; charset=utf-8",
                    "Method Not Allowed",
                )
                .await;
                continue;
            }

            let Some(outcome) = parse_callback_query(
                target,
                &expected_state,
                expected_issuer.as_deref(),
                require_iss,
            ) else {
                write_http_response(
                    &mut stream,
                    "404 Not Found",
                    "text/plain; charset=utf-8",
                    "Not Found",
                )
                .await;
                continue;
            };

            match &outcome {
                Ok(_) => {
                    let html = render_callback_html(true, "");
                    write_http_response(&mut stream, "200 OK", "text/html; charset=utf-8", &html)
                        .await;
                }
                Err(err) => {
                    let html = render_callback_html(false, err);
                    write_http_response(
                        &mut stream,
                        "400 Bad Request",
                        "text/html; charset=utf-8",
                        &html,
                    )
                    .await;
                }
            }

            if let Some(tx) = result_tx.take() {
                let _ = tx.send(outcome);
            }
            break;
        }
    });
}


#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn validates_callback_state_and_strict_issuer() {
        let ok = parse_callback_query(
            "/oauth/callback?code=abc123&state=st99&iss=https%3A%2F%2Fauth.example.com",
            "st99",
            Some("https://auth.example.com/"),
            true,
        );
        assert_eq!(ok, Some(Ok("abc123".to_owned())));

        let missing_required_iss = parse_callback_query(
            "/oauth/callback?code=abc123&state=st99",
            "st99",
            Some("https://auth.example.com"),
            true,
        );
        assert!(matches!(missing_required_iss, Some(Err(_))));

        let optional_iss_ok = parse_callback_query(
            "/oauth/callback?code=abc123&state=st99",
            "st99",
            Some("https://auth.example.com"),
            false,
        );
        assert_eq!(optional_iss_ok, Some(Ok("abc123".to_owned())));

        let bad_state = parse_callback_query(
            "/oauth/callback?code=abc123&state=wrong",
            "st99",
            Some("https://auth.example.com"),
            false,
        );
        assert!(matches!(bad_state, Some(Err(_))));

        let bad_iss = parse_callback_query(
            "/oauth/callback?code=abc123&state=st99&iss=https%3A%2F%2Fevil.example.com",
            "st99",
            Some("https://auth.example.com"),
            false,
        );
        assert!(matches!(bad_iss, Some(Err(_))));

        assert!(parse_callback_query("/favicon.ico", "st99", None, false).is_none());
    }
}
