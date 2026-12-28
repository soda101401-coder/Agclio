//! Native session move admission, review/readback, and bounded export.
use super::*;

const MAX_ARCHIVE_BYTES: usize = 16 * 1024 * 1024;

fn move_source<'a>(
    session: &'a Value,
    active: &Value,
    inbox: &Value,
    id: &str,
) -> Result<&'a str, DriverError> {
    if session["id"].as_str() != Some(id)
        || !session["parentID"].is_null() && session["parentID"].as_str() != Some("")
    {
        return Err(DriverError::conflict(
            "Only the reviewed root session may move",
        ));
    }
    if !active["data"]
        .as_object()
        .is_some_and(|r| !r.contains_key(id))
        || !inbox["data"].as_array().is_some_and(Vec::is_empty)
        || !session["revert"].is_null()
    {
        return Err(DriverError::conflict(
            "OpenCode session has pending work or a staged revert",
        ));
    }
    session["location"]["directory"]
        .as_str()
        .filter(|s| !s.is_empty())
        .ok_or_else(|| DriverError::internal("OpenCode source location missing"))
}

fn verify_export(text: &str, id: &str) -> Result<Value, DriverError> {
    let data: Value = serde_json::from_str(text)
        .map_err(|_| DriverError::internal("Invalid OpenCode archive"))?;
    if data["data"]["info"]["id"].as_str() != Some(id) || !data["data"]["messages"].is_array() {
        return Err(DriverError::conflict(
            "OpenCode archive identity or structure does not match",
        ));
    }
    Ok(data)
}

impl OpenCodeDriver {
    async fn read_move_source(
        &self,
        client: &Client,
        auth: &OpenCodeAuth,
        base: &str,
        url: &str,
        key: &SessionKey,
    ) -> Result<Value, DriverError> {
        let (active, inbox, session) = tokio::try_join!(
            dispatch_simple(
                client,
                Method::GET,
                format!("{base}/session/active"),
                auth,
                None,
                "active sessions"
            ),
            dispatch_simple(
                client,
                Method::GET,
                format!("{url}/inbox"),
                auth,
                None,
                "session inbox"
            ),
            self.read_native_session(client, auth, url, key),
        )?;
        move_source(&session, &active, &inbox, &key.conversation_id)?;
        Ok(session)
    }

    pub(super) async fn native_transfer(
        &self,
        ctx: &DriverContext,
        key: &SessionKey,
        action: &str,
        params: &Value,
    ) -> Result<Value, DriverError> {
        // A review is tied to the observed native service. Never wake/rebind on read or replay the mutation.
        let scoped = self.resolved_context(ctx, Some(key))?;
        let (base, auth, client) = self.upstream(&scoped, Some(key))?;
        let sid = encode_seg(&key.conversation_id);
        let url = format!("{base}/session/{sid}");
        if matches!(action, "export" | "session.export") {
            let sanitize = params["sanitize"].as_bool().unwrap_or(false);
            let mut response = client
                .get(format!(
                    "{base}/experimental/session/{sid}/export?sanitize={sanitize}"
                ))
                .basic_auth(&auth.username, Some(&auth.password))
                .timeout(Duration::from_secs(30))
                .send()
                .await
                .map_err(|e| DriverError::internal(e.to_string()))?;
            ensure_ok(response.status(), &Value::Null, "export session")?;
            let mut bytes = Vec::new();
            while let Some(chunk) = response
                .chunk()
                .await
                .map_err(|e| DriverError::internal(e.to_string()))?
            {
                if bytes.len().saturating_add(chunk.len()) > MAX_ARCHIVE_BYTES {
                    return Err(DriverError::bad_request("OpenCode archive exceeds 16 MiB"));
                }
                bytes.extend_from_slice(&chunk);
            }
            let text = std::str::from_utf8(&bytes)
                .map_err(|_| DriverError::internal("Invalid OpenCode archive encoding"))?;
            let archive = verify_export(text, &key.conversation_id)?;
            self.resolved_context(&scoped, Some(key))?;
            return Ok(archive);
        }
        let target = require_str(params, &["directory", "cwd"])?;
        // Older raw clients use the existing native admission contract. Only
        // the reviewed history operation carries and verifies a source receipt.
        if action != "move_review" && params.get("expectedSource").is_none() {
            return dispatch_simple(&client, Method::POST, format!("{url}/move"), &auth,
                Some(&json!({"directory":target,"delivery":params["delivery"].as_str().unwrap_or("queue")})),
                "move session").await;
        }
        if !target.starts_with('/') || target.contains('\0') {
            return Err(DriverError::bad_request("Invalid OpenCode destination"));
        }
        let session = self
            .read_move_source(&client, &auth, &base, &url, key)
            .await?;
        let source = session["location"]["directory"].as_str().unwrap();
        if source == target {
            return Err(DriverError::conflict(
                "Session already belongs to this workspace",
            ));
        }
        if action == "move_review" {
            self.resolved_context(&scoped, Some(key))?;
            return Ok(
                json!({"key":key,"source":source,"destination":target,"title":session["title"]}),
            );
        }
        if let Some(expected) = params.get("expectedSource") {
            if expected.as_str() != Some(source) {
                return Err(DriverError::conflict("Reviewed source changed"));
            }
        }
        // Existing wire action uses the actual native delivery mode; reviewed UI always queues.
        let delivery = params["delivery"].as_str().unwrap_or("queue");
        self.resolved_context(&scoped, Some(key))?;
        let body = json!({"directory":target,"delivery":delivery});
        let (status, receipt) = Self::request_json_with_delivery(
            &client,
            Method::POST,
            format!("{url}/move"),
            &auth,
            Some(&body),
            Duration::from_secs(30),
            true,
        )
        .await?;
        ensure_ok(status, &receipt, "move session")?;
        // Native admission is not completion. An unreadable or unchanged destination
        // leaves the request accepted but unobserved; it is never resent here.
        let observed = self
            .read_native_session(&client, &auth, &url, key)
            .await
            .ok()
            .is_some_and(|s| s["location"]["directory"].as_str() == Some(target));
        let observed = observed && self.resolved_context(&scoped, Some(key)).is_ok();
        Ok(
            json!({"key":key,"accepted":true,"observed":observed,"source":source,"destination":target}),
        )
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn move_uses_true_root_and_current_pending_state() {
        let session = json!({"id":"s","location":{"directory":"/a"}});
        let active = json!({"data":{}});
        let inbox = json!({"data":[]});
        assert_eq!(move_source(&session, &active, &inbox, "s").unwrap(), "/a");
        assert!(move_source(&session, &json!({"data":{"s":{}}}), &inbox, "s").is_err());
        assert!(move_source(&session, &active, &json!({"data":[{}]}), "s").is_err());
        let mut child = session.clone();
        child["parentID"] = json!("parent");
        assert!(move_source(&child, &active, &inbox, "s").is_err());
        let mut revert = session.clone();
        revert["revert"] = json!({"messageID":"m"});
        assert!(move_source(&revert, &active, &inbox, "s").is_err());
    }
    #[test]
    fn export_only_accepts_native_archive_identity() {
        assert!(verify_export(r#"{"data":{"info":{"id":"s"},"messages":[]}}"#, "s").is_ok());
        assert!(verify_export(r#"{"data":{"info":{"id":"other"},"messages":[]}}"#, "s").is_err());
        assert!(verify_export(r#"{"data":{"info":{"id":"s"}}}"#, "s").is_err());
    }
}
