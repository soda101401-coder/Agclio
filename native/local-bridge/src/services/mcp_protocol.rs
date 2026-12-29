use serde_json::Value;

// Memory and Team use the legacy initialize lifecycle.
pub(super) fn negotiate_mcp_protocol_version(
    req: &Value,
    headers: &axum::http::HeaderMap,
) -> &'static str {
    let requested = req
        .get("params")
        .and_then(|p| p.get("protocolVersion"))
        .and_then(Value::as_str)
        .or_else(|| {
            headers
                .get("mcp-protocol-version")
                .and_then(|v| v.to_str().ok())
        });
    negotiate_handshake_version(requested)
}

// Native phone tools (Claude SDK and scoped HTTP) also implement the
// 2024 tool-only handshake. Do not echo any newer/unknown protocol revision.
pub(crate) fn negotiate_phone_mcp_version(req: &Value) -> &'static str {
    let requested = req["params"]["protocolVersion"].as_str();
    if requested == Some("2024-11-05") {
        "2024-11-05"
    } else {
        negotiate_handshake_version(requested)
    }
}

fn negotiate_handshake_version(requested: Option<&str>) -> &'static str {
    match requested.map(str::trim) {
        Some("2025-03-26") | None => "2025-03-26",
        Some("2025-06-18") => "2025-06-18",
        Some(_) => "2025-11-25",
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;

    #[test]
    fn native_phone_does_not_echo_unsupported_modern_version() {
        for version in ["2024-11-05", "2025-03-26", "2025-06-18", "2025-11-25"] {
            assert_eq!(negotiate_phone_mcp_version(&json!({"params":{"protocolVersion":version}})), version);
        }
        assert_eq!(negotiate_phone_mcp_version(&json!({"params":{"protocolVersion":"2026-07-28"}})), "2025-11-25");
        assert_eq!(negotiate_phone_mcp_version(&json!({})), "2025-03-26");
    }
}
