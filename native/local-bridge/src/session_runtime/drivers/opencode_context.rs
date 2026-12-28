use super::*;

impl OpenCodeDriver {
    pub(super) async fn read_native_session(
        &self,
        client: &Client,
        auth: &OpenCodeAuth,
        url: &str,
        key: &SessionKey,
    ) -> Result<Value, DriverError> {
        let reply = dispatch_simple(
            client,
            Method::GET,
            url.to_owned(),
            auth,
            None,
            "read session",
        )
        .await?;
        let session = unwrap_data(&reply);
        if session["id"].as_str() != Some(key.conversation_id.as_str()) {
            return Err(DriverError::conflict("OpenCode returned another session"));
        }
        Ok(session.clone())
    }

    pub(super) async fn read_context_action(
        &self,
        ctx: &DriverContext,
        key: &SessionKey,
        action: &str,
    ) -> Result<Value, DriverError> {
        // The details sheet only reads an existing connection.
        let (base, auth, client) = self.upstream(ctx, Some(key))?;
        let url = format!("{base}/session/{}", encode_seg(&key.conversation_id));
        if action == "revert_status" {
            let session = self.read_native_session(&client, &auth, &url, key).await?;
            return Ok(json!({"id":key.conversation_id,"revert":session["revert"]}));
        }
        dispatch_simple(
            &client,
            Method::GET,
            format!("{url}/context"),
            &auth,
            None,
            "session context",
        )
        .await
    }

    pub(super) async fn compact_native_session(
        &self,
        ctx: &DriverContext,
        key: &SessionKey,
        params: Value,
    ) -> Result<Value, DriverError> {
        let require_idle = params["requireIdle"] == true;
        let scoped = if require_idle {
            self.resolved_context(ctx, Some(key))?
        } else {
            self.resolved_context_with_host(ctx, Some(key)).await?
        };
        let (base, auth, client) = self.upstream(&scoped, Some(key))?;
        let url = format!("{base}/session/{}", encode_seg(&key.conversation_id));
        if require_idle {
            let (active, inbox, session) = tokio::try_join!(
                dispatch_simple(
                    &client,
                    Method::GET,
                    format!("{base}/session/active"),
                    &auth,
                    None,
                    "active sessions"
                ),
                dispatch_simple(
                    &client,
                    Method::GET,
                    format!("{url}/inbox"),
                    &auth,
                    None,
                    "session inbox"
                ),
                self.read_native_session(&client, &auth, &url, key),
            )?;
            if !active["data"]
                .as_object()
                .is_some_and(|rows| !rows.contains_key(&key.conversation_id))
                || !inbox["data"].as_array().is_some_and(Vec::is_empty)
                || !session["revert"].is_null()
            {
                return Err(DriverError::conflict(
                    "会话忙碌或有待处理回退/任务，请稍后再试。",
                ));
            }
            // A replaced upstream cannot receive a write authorized for this one.
            self.resolved_context(&scoped, Some(key))?;
        }

        let summarize = !require_idle
            && (params.get("providerID").is_some()
                || params.get("modelID").is_some()
                || params["useSummarize"] == true);
        if summarize {
            // A caller may explicitly request the older native summarization
            // method; do not replay a failed /compact through this route.
            let (status, reply) = Self::request_json(
                &client,
                Method::POST,
                format!("{url}/summarize"),
                &auth,
                Some(&params),
                Duration::from_secs(60),
            )
            .await?;
            ensure_ok(status, &reply, "summarize session")?;
            return Ok(reply);
        }

        let id = params["id"]
            .as_str()
            .map(str::to_owned)
            .unwrap_or_else(|| format!("cmp_{}", now_ms()));
        let payload = json!({"id":id,"delivery":params["delivery"].as_str().unwrap_or("steer")});
        let (status, reply) = Self::request_json(
            &client,
            Method::POST,
            format!("{url}/compact"),
            &auth,
            Some(&payload),
            Duration::from_secs(60),
        )
        .await?;
        ensure_ok(status, &reply, "compact session")?;
        let native = unwrap_data(&reply);
        if native["id"].as_str() != Some(id.as_str()) || native["type"] != "compaction" {
            return Err(DriverError::internal(
                "OpenCode did not confirm the native compaction request",
            ));
        }
        Ok(reply)
    }
}
