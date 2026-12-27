use axum::http::StatusCode;

pub(super) fn infer_hub_error_code(status: StatusCode, message: &str) -> &'static str {
    let lower = message.to_ascii_lowercase();
    if lower.contains("hub binding failed") { return "AGY_HUB_BIND_FAILED"; }
    if lower.contains("hub binding task aborted") { return "AGY_HUB_BIND_ABORTED"; }
    if lower.contains("hub stop failed") { return "AGY_HUB_STOP_FAILED"; }
    if lower.contains("hub stop task aborted") { return "AGY_HUB_STOP_ABORTED"; }
    if lower.contains("generation changed") { return "AGY_HUB_GENERATION_CHANGED"; }
    if lower.contains("agy_saved_accounts_interrupted") { return "AGY_SAVED_ACCOUNTS_INTERRUPTED"; }
    if lower.contains("account operation not confirmed") || lower.contains("remote hub account operation") {
        return "AGY_HUB_ACCOUNT_UNCONFIRMED";
    }
    if lower.contains("remote hub archive") { return "AGY_HUB_ARCHIVE_UNCONFIRMED"; }
    if lower.contains("store reservation") { return "AGY_HUB_STORE_RESERVATION_CONFLICT"; }
    if lower.contains("authentication operation already active") { return "AGY_HUB_AUTH_ACTIVE"; }
    if lower.contains("login binding changed") { return "AGY_HUB_LOGIN_BINDING_CHANGED"; }
    if lower.contains("invalid agy authentication operation") { return "AGY_HUB_AUTH_INVALID_ACTION"; }
    if lower.contains("authentication runtime is ambiguous") { return "AGY_HUB_AUTH_RUNTIME_AMBIGUOUS"; }
    if lower.contains("authentication runtime unavailable") { return "AGY_HUB_AUTH_RUNTIME_UNAVAILABLE"; }
    match status {
        StatusCode::BAD_REQUEST => "AGY_HUB_BAD_REQUEST",
        StatusCode::CONFLICT => "AGY_HUB_CONFLICT",
        StatusCode::SERVICE_UNAVAILABLE => "AGY_HUB_UNAVAILABLE",
        _ => "AGY_HUB_INTERNAL_ERROR",
    }
}
