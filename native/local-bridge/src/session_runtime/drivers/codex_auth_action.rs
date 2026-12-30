use super::*;

pub(super) async fn dispatch(
    driver: &CodexDriver,
    ctx: &DriverContext,
    action: &str,
    mut params: Value,
) -> Result<Value, DriverError> {
    let mut ctx = ctx.clone();
    if let Some(generation) = params.get("generation") {
        let generation = generation.as_u64()
            .ok_or_else(|| DriverError::bad_request("Invalid Codex generation"))?;
        if ctx.codex_generation.is_some_and(|current| current != generation) {
            return Err(DriverError::conflict("Codex auth generation changed"));
        }
        ctx.codex_generation = Some(generation);
        if let Some(obj) = params.as_object_mut() {
            obj.remove("generation");
        }
    }
    if action == "login_transaction" {
        let scope = driver.ready_provider_context(&ctx, false).await?;
        let native = driver.resolve_codex(&scope)?;
        if ctx.codex_generation.is_some_and(|g| g != native.generation()) {
            return Err(DriverError::conflict("Codex auth generation changed"));
        }
        return Ok(native.login_transaction().await);
    }
    let native = match action {
        "login" | "loginStart" | "login-start" | "login_start" => "account/login/start",
        "loginCancel" | "login-cancel" | "login_cancel" => "account/login/cancel",
        "logout" => "account/logout",
        "loginStatus" | "login-state" | "login_state" | "status" => "account/read",
        "rate_limits" => "account/rateLimits/read",
        _ => return Err(DriverError::not_implemented("Unsupported native Codex auth action")),
    };
    let scope = driver.ready_provider_context(&ctx, native != "account/login/cancel").await?;
    let live = driver.resolve_codex(&scope).ok();
    if ctx.codex_generation.is_some_and(|g| live.as_ref().is_some_and(|native| native.generation() != g)) {
        return Err(DriverError::conflict("Codex auth generation changed"));
    }
    let inventory = driver.auth_catalog.as_ref().map(|catalog|catalog.inventory_revision(&scope.profile,ProviderId::Codex,scope.runtime_id.as_deref()));
    let (method, wire, timeout) = auth_request(native, params)?;
    let receipt = driver.rpc(&scope, method, wire, timeout).await?;
    let result = extract_rpc_result(&receipt)?.clone();
    if let (Some(catalog),Some(live),Some(inventory))=(driver.auth_catalog.as_ref(),live.as_ref(),inventory) {
        if driver.resolve_codex(&scope).ok().is_some_and(|owner|owner.generation()==live.generation()) {
            super::quota::project_auth_receipt(catalog,live,scope.runtime_id.as_deref(),method,&receipt,inventory).await;
        }
    }
    let transaction = if let Some(native) = live { native.login_transaction().await } else { Value::Null };
    Ok(json!({"success":true,"runtimeId":scope.runtime_id,"result":result,"transaction":transaction}))
}

fn auth_request(native: &str, mut params: Value) -> Result<(&'static str, Value, Duration), DriverError> {
    // Keep the old explicit native read deadline; a disconnected client does not stop the native wait.
    let timeout = if matches!(native, "account/read" | "account/rateLimits/read") {
        params.as_object_mut().and_then(|obj| obj.remove("timeoutMs"))
            .map(|value| value.as_u64().map(|ms| Duration::from_millis(ms.clamp(1, 600_000)))
                .ok_or_else(|| DriverError::bad_request("Invalid Codex read timeout")))
            .transpose()?
    } else {
        None
    };
    let (method, wire, default_timeout) = resolve_codex_native_action(native, "provider-auth", params)?;
    Ok((method, wire, timeout.unwrap_or(default_timeout)))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn native_auth_keeps_scoped_read_deadlines_out_of_codex_params() {
        for (operation, expected) in [
            ("account/read", json!({"refreshToken":false})),
            ("account/rateLimits/read", json!({})),
        ] {
            for millis in [4_000u64, 8_000, 10_000, 12_000, 120_000] {
                let (method, wire, deadline) = auth_request(operation, json!({"timeoutMs":millis})).unwrap();
                assert_eq!((method, &wire, deadline), (operation, &expected, Duration::from_millis(millis)));
            }
            let (_, wire, deadline) = auth_request(operation, json!({})).unwrap();
            assert_eq!((wire, deadline), (expected, Duration::from_secs(30)));
        }
        let (_, wire, deadline) = auth_request("account/login/start", json!({"type":"chatgpt"})).unwrap();
        assert_eq!((wire, deadline), (json!({"type":"chatgpt"}), Duration::from_secs(60)));
    }
}
