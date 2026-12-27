//! Native AGY trajectory actions. The frontend renders the confirmed receipt.

use super::*;

impl AgyDriver {
    async fn recovery_steps(&self, target: &AgyHubTarget, key: &SessionKey) -> Result<Vec<Value>, DriverError> {
        let mut reply = self.rpc(
            target,
            "GetCascadeTrajectorySteps",
            &json!({
                "cascadeId": key.conversation_id,
                "trajectoryVerbosity": "CLIENTTRAJECTORYVERBOSITY_CLIENT_TRAJECTORY_VERBOSITY_UNSPECIFIED"
            }),
            DEFAULT_RPC_TIMEOUT,
        ).await?;
        match reply.get_mut("steps").map(Value::take) {
            Some(Value::Array(steps)) => Ok(steps),
            _ => Err(DriverError::unavailable("AGY Hub did not return the native trajectory")),
        }
    }

    pub(super) async fn recover_message(
        &self, ctx: &DriverContext, key: &SessionKey, target: &AgyHubTarget, params: &Value, retry: bool,
    ) -> Result<Value, DriverError> {
        let id = params["messageId"].as_str().filter(|id| !id.is_empty())
            .ok_or_else(|| DriverError::bad_request("Missing AGY message ID"))?;
        let observed = self.store.inspect_snapshot(key, |snapshot| {
            let message = snapshot.messages.iter().find(|message| message.id == id)?;
            let step = usize::try_from(message.meta["stepIndex"].as_u64()?).ok()?;
            Some((step, message.role == "user", snapshot.run_state.phase))
        }).flatten().ok_or_else(|| DriverError::conflict("AGY message is no longer in the observed session"))?;
        let (observed_step, observed_user, phase) = observed;
        if !matches!(phase, RunPhase::Idle | RunPhase::Error) {
            return Err(DriverError::conflict("Finish the active AGY turn before rewinding"));
        }
        if !retry && !observed_user {
            return Err(DriverError::bad_request("Only a native user message can be rewound for editing"));
        }

        let steps = self.recovery_steps(target, key).await?;
        let chosen = steps.get(observed_step)
            .ok_or_else(|| DriverError::conflict("AGY trajectory changed before rewinding"))?;
        let is_user = |step: &Value| step["userInput"].is_object();
        let user_step = if observed_user {
            if !is_user(chosen) || id != format!("step:{observed_step}") {
                return Err(DriverError::conflict("AGY user message no longer matches the native trajectory"));
            }
            observed_step
        } else {
            let native_id = if chosen["plannerResponse"].is_object() {
                chosen["plannerResponse"]["messageId"].as_str().filter(|id| !id.is_empty())
                    .map(str::to_owned).unwrap_or_else(|| format!("step:{observed_step}"))
            } else if projection::tool_record_from_step(observed_step, chosen).is_some() {
                format!("step:{observed_step}:turn")
            } else if chosen["notifyUser"].is_object() {
                format!("step:{observed_step}")
            } else {
                return Err(DriverError::conflict("AGY response no longer matches the native trajectory"));
            };
            if native_id != id {
                return Err(DriverError::conflict("AGY response no longer matches the native trajectory"));
            }
            steps[..observed_step].iter().rposition(is_user)
                .ok_or_else(|| DriverError::conflict("No native user turn precedes this response"))?
        };
        let input = &steps[user_step]["userInput"];
        let draft = projection::extract_user_input_text(input);
        if retry && user_step == 0 {
            // The only native edit-before-zero path deletes the cascade. A
            // regenerate click must not silently destroy an entire conversation.
            return Err(DriverError::conflict("Retrying the first AGY turn in place is unavailable; use edit and resend"));
        }
        let retry_request = if retry {
            let cfg = self.session_config(key);
            let (client_id, mut body) = build_send_message_request(
                &key.conversation_id, &json!(draft), &[], &json!({}), &cfg, None,
            );
            for field in ["items", "images", "media", "artifactComments", "fileDiffComments", "fileComments"] {
                if let Some(values) = input.get(field).filter(|v| v.as_array().is_some_and(|a| !a.is_empty())) {
                    body[field] = values.clone();
                }
            }
            let has_items = body["items"].as_array().is_some_and(|items| items.iter().any(|item|
                item["text"].as_str().is_some_and(|text| !text.is_empty()) || item["item"].is_object()));
            if !has_items && !["images", "media", "artifactComments", "fileDiffComments", "fileComments"]
                .into_iter().any(|field| body[field].as_array().is_some_and(|v| !v.is_empty())) {
                return Err(DriverError::conflict("AGY did not retain the original user input"));
            }
            if let Some(tags) = body["tags"].as_array_mut() {
                for tag in input["tags"].as_array().into_iter().flatten().filter_map(Value::as_str) {
                    if !tag.starts_with("client_msg:") && !tags.iter().any(|value| value.as_str() == Some(tag)) {
                        tags.push(json!(tag));
                    }
                }
            }
            Some((client_id, body))
        } else { None };

        // Only mutate the observed scoped session and step, never a new chat.
        if self.store.inspect_snapshot(key, |snapshot| {
            matches!(snapshot.run_state.phase, RunPhase::Idle | RunPhase::Error)
                && snapshot.messages.iter().any(|message| message.id == id
                    && message.meta["stepIndex"].as_u64() == Some(observed_step as u64))
        }) != Some(true) {
            return Err(DriverError::conflict("AGY session changed before rewinding"));
        }
        if user_step == 0 {
            self.rpc(target, "DeleteCascadeTrajectory", &json!({"cascadeId":key.conversation_id}), DEFAULT_RPC_TIMEOUT).await?;
            stop_keyed_stream(&self.active_streams, key);
            self.store.remove_session(key).map_err(|error| DriverError::internal(format!(
                "AGY removed the native conversation, but Agclio could not remove its local snapshot: {error}"
            )))?;
            self.session_configs.lock().unwrap_or_else(|e| e.into_inner()).remove(key);
            self.cached_annotations.lock().unwrap_or_else(|e| e.into_inner()).remove(key);
            return Ok(json!({"deleted":true,"draftText":draft,"revertedToStep":-1}));
        }
        let native_step = i32::try_from(user_step - 1).map_err(|_| DriverError::bad_request("Invalid native rewind step"))?;
        self.rpc(target, "RevertToCascadeStep", &json!({
            "cascadeId":key.conversation_id,"stepIndex":native_step,"conversationOnly":true
        }), DEFAULT_RPC_TIMEOUT).await?;
        stop_keyed_stream(&self.active_streams, key);
        let initial = self.store.snapshot(key);
        let mut snapshot = snapshot_from_steps_with_store(Some(&self.store), key, &steps[..user_step], initial.as_ref());
        snapshot.run_state = RunState::default();
        self.store.replace_snapshot(snapshot);
        self.ensure_state_stream(ctx, key, target);

        if let Some((client_id, body)) = retry_request {
            if let Err(error) = self.rpc(target, "SendUserCascadeMessage", &body, DEFAULT_RPC_TIMEOUT).await {
                return Ok(json!({"revertedToStep":native_step,"retryAccepted":false,"draftText":draft,
                    "notice":format!("AGY rewound the conversation, but resend was not confirmed. Check the current session before sending again: {}", error.message)}));
            }
            return Ok(json!({"revertedToStep":native_step,"retryAccepted":true,"clientMessageId":client_id}));
        }
        Ok(json!({"deleted":false,"draftText":draft,"revertedToStep":native_step}))
    }

    pub(super) async fn continue_after_termination(
        &self, ctx: &DriverContext, key: &SessionKey, target: &AgyHubTarget, params: &Value,
    ) -> Result<Value, DriverError> {
        let id = params["toolId"].as_str().and_then(|id| id.strip_prefix("step:"))
            .and_then(|step| step.parse::<usize>().ok())
            .ok_or_else(|| DriverError::bad_request("Missing native AGY terminal step"))?;
        let steps = self.recovery_steps(target, key).await?;
        let step = steps.get(id).filter(|step| step["status"] == "CORTEX_STEP_STATUS_CANCELED")
            .ok_or_else(|| DriverError::conflict("AGY has not confirmed that the terminal step is cancelled"))?;
        let tool = projection::tool_record_from_step(id, step).filter(|tool| tool.kind == "run_command")
            .ok_or_else(|| DriverError::conflict("The cancelled AGY step is not a terminal command"))?;
        let command = tool.command.as_deref().unwrap_or("");
        let output = if tool.output.is_empty() { "(No output before termination)" } else { &tool.output };
        let feedback = params["userInstructions"].as_str().map(str::trim)
            .filter(|text| !text.is_empty()).map(|text| format!("\nUser Feedback: {text}")).unwrap_or_default();
        let prompt = format!("[Terminal Command `{command}` was terminated by user]:\n```\n{output}\n```{feedback}");
        let cfg = self.session_config(key);
        let (client_message_id, body) = build_send_message_request(
            &key.conversation_id, &json!(prompt), &[], &json!({}), &cfg, None,
        );
        self.rpc(target, "SendUserCascadeMessage", &body, DEFAULT_RPC_TIMEOUT).await?;
        self.ensure_state_stream(ctx, key, target);
        Ok(json!({"continued":true,"clientMessageId":client_message_id}))
    }
}
