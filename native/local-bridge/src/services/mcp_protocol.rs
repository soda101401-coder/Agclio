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
        })
        .map(str::trim);
    match requested {
        Some("2025-03-26") | None => "2025-03-26",
        Some("2025-06-18") => "2025-06-18",
        Some(_) => "2025-11-25",
    }
}
