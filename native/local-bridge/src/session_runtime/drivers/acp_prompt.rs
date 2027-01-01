use super::*;
use std::sync::atomic::{AtomicU64, Ordering};
use tokio::sync::oneshot;

const DEFAULT_PROMPT_TIMEOUT: Duration = Duration::from_secs(600);
static NEXT_TURN: AtomicU64 = AtomicU64::new(1);

impl AcpDriver {
    // An HTTP client observes the native write separately from the end of the turn.
    // The Rust owner continues to receive the result even if that client disconnects.
    pub(super) async fn submit_prompt(
        &self,
        ctx: &DriverContext,
        key: &SessionKey,
        input: Value,
        attachments: Vec<SessionAttachment>,
        params: Value,
        timeout_ms: Option<u64>,
    ) -> Result<Value, DriverError> {
        let steering = params["steer"] == true || params["deliveryMode"].as_str() == Some("steer");
        let exec = params["executionId"].as_str().or(ctx.instance_id.as_deref());
        let prompt_steering = steering && self.require_host()?.native_prompt_steering(
            &ctx.profile, &key.conversation_id, exec);
        let priority = steering && !prompt_steering && self.cooperative_priority(ctx, &params, exec)?;
        if steering && !prompt_steering && !priority {
            return self.run_prompt(ctx, key, input, attachments, params, timeout_ms, None, None).await;
        }
        let driver = self.clone();
        let ctx = ctx.clone();
        let key = key.clone();
        let published_driver = self.clone();
        let published_key = key.clone();
        let (written, wire_receipt) = oneshot::channel();
        let (published, mut receipt) = oneshot::channel();
        // Keep the native write proof even when this HTTP caller disconnects.
        tokio::spawn(async move {
            if wire_receipt.await.is_ok() {
                if !steering { published_driver.note_adopted_draft_written(&published_key); }
                let _ = published.send(());
            }
        });
        let turn_id = if prompt_steering || priority {
            self.active_steer_turn(&key, &params)?
        } else {
            params["clientTxnId"].as_str().filter(|id| !id.is_empty())
                .map(|id| format!("acp-prompt-client-{id}"))
                .unwrap_or_else(|| format!("acp-prompt-{}", NEXT_TURN.fetch_add(1, Ordering::Relaxed)))
        };
        let admitted_id=turn_id.clone();
        let mut turn = tokio::spawn(async move {
            driver
                .run_prompt(
                    &ctx,
                    &key,
                    input,
                    attachments,
                    params,
                    timeout_ms,
                    Some(written), Some(admitted_id),
                )
                .await
        });
        tokio::select! {
            biased;
            Ok(()) = &mut receipt => Ok(if priority { json!({"written":true,"turnId":turn_id,"steering":true,"priorityContinuation":true}) }
                else if prompt_steering { json!({"written": true,"turnId":turn_id,"steering":true}) }
                else { json!({"written": true,"turnId":turn_id}) }),
            result = &mut turn => {
                let mut result = result.map_err(|err| DriverError::internal(err.to_string()))??;
                // An immediate prompt response may win the writer notification.
                // Keep its exact host turn correlation, without claiming a native result.
                if !steering {
                    if !result.is_object() { result = json!({"nativeReply":result}); }
                    result["turnId"] = json!(turn_id);
                }
                Ok(result)
            },
        }
    }

    fn cooperative_priority(&self, ctx: &DriverContext, params: &Value, execution: Option<&str>) -> Result<bool, DriverError> {
        // Only a real DOT user-priority request, never ordinary peer mail or
        // the development queue. Native steering always remains the first choice.
        if !ctx.team_dispatch || params["dotUserPriority"]!=true { return Ok(false) }
        let host = self.require_host()?;
        Ok(execution.is_some_and(|execution|host.native_steering(&ctx.profile,execution)==Some(false)))
    }

    fn active_steer_turn(&self, key: &SessionKey, params: &Value) -> Result<String, DriverError> {
        let turn = self.store.inspect_snapshot(key, |s| {
            matches!(s.run_state.phase, RunPhase::Running | RunPhase::WaitingApproval)
                .then(|| s.run_state.active_turn_id.clone()).flatten()
        }).flatten().ok_or_else(|| DriverError::conflict("ACP has no active prompt to steer"))?;
        if params.get("expectedTurnId").is_some_and(|id| id.as_str() != Some(turn.as_str())) {
            return Err(DriverError::conflict("ACP steering target turn changed before dispatch"));
        }
        Ok(turn)
    }

    fn record_steer_result(&self, key: &SessionKey, execution: &str, turn: &str, transaction: &str, reason: &str) {
        let now = crate::session_runtime::types::now_ms();
        let mut patch = serde_json::Map::new();
        if let Some(mut receipts) = self.store.inspect_snapshot(key, |s| {
            s.native_ext["acpSteerReceipts"].as_object().map(|rows| rows.iter().filter(|(id, _)| *id != transaction)
                .map(|(id, row)| (id.clone(), row["atMs"].as_u64().unwrap_or(0))).collect::<Vec<_>>())
        }).flatten() {
            receipts.sort_by_key(|(_, at)| *at);
            for (id, _) in receipts.iter().take(receipts.len().saturating_sub(63)) {
                patch.insert(id.clone(), Value::Null);
            }
        }
        patch.insert(transaction.to_owned(), json!({"executionId":execution,
            "turnId":turn,"stopReason":reason,"atMs":now}));
        self.store.apply_delta_if(key, SessionDelta::NativeExtPatched {
            patch: json!({"acpSteerReceipts":patch}),
        }, |snap| snap.is_some_and(|s| s.native_ext["executionId"].as_str()==Some(execution)));
    }

    fn record_primary_unconfirmed(&self, key: &SessionKey, execution: Option<&str>, turn: &str, message: &str) {
        let actual = self.store.inspect_snapshot(key, |s| s.native_ext["executionId"].as_str().map(str::to_owned)).flatten();
        let Some(actual) = actual.filter(|actual| execution.is_none_or(|execution| actual == execution)) else { return };
        self.store.apply_delta_if(key, SessionDelta::NativeExtPatched {
            patch: json!({"lastPromptFailure":{"executionId":actual,"turnId":turn,"message":message}}),
        }, |snap| snap.is_some_and(|s| s.native_ext["executionId"].as_str()==Some(actual.as_str()) &&
            (s.run_state.active_turn_id.as_deref()==Some(turn) ||
                s.run_state.active_turn_id.is_none() && s.run_state.phase==RunPhase::Error)));
    }

    pub(super) async fn run_prompt(
        &self,
        ctx: &DriverContext,
        key: &SessionKey,
        input: Value,
        attachments: Vec<SessionAttachment>,
        params: Value,
        timeout_ms: Option<u64>,
        written: Option<oneshot::Sender<()>>,
        admitted_id:Option<String>,
    ) -> Result<Value, DriverError> {
        let host = self.require_host()?;
        self.require_adopted_draft_before_prompt(ctx, key, params["executionId"].as_str())?;
        let mut blocks = build_prompt_blocks(&input, &attachments)?;
        let dur = timeout_ms
            .map(Duration::from_millis)
            .unwrap_or(DEFAULT_PROMPT_TIMEOUT);
        let exec_hint = params["executionId"]
            .as_str()
            .or(ctx.instance_id.as_deref());
        if params["steer"] == true || params["deliveryMode"].as_str() == Some("steer") {
            let native_prompt = host.native_prompt_steering(&ctx.profile, &key.conversation_id, exec_hint);
            let priority = !native_prompt && self.cooperative_priority(ctx, &params, exec_hint)?;
            if native_prompt || priority {
                let active = self.active_steer_turn(key, &params)?;
                if admitted_id.as_ref().is_some_and(|parent| parent != &active) {
                    return Err(DriverError::conflict("ACP steering target turn changed before dispatch"));
                }
                // Same logical turn and native session: a second ordinary prompt.
                // The host keeps original usage, approvals and device lease alive.
                // Preserve the existing conversation history and user intent.
                // Native cancel pauses prior work; it does not authorize replaying tools.
                if priority {
                    blocks.insert(0,json!({"type":"text","text":"[Previous work was paused to prioritize this message. Answer the user first, then continue prior work only if appropriate; do not repeat completed actions.]"}));
                }
                let body = json!({"sessionId": key.conversation_id, "prompt": blocks});
                let native = if priority {
                    host.rpc_priority_prompt(key,exec_hint,body,dur,written,&active).await
                } else {
                    host.rpc_steer_prompt(&ctx.profile,&key.conversation_id,exec_hint,body,dur,written,&active).await
                };
                return match native {
                    Ok((execution, result)) => {
                        // The write acknowledgement is not delivery completion. Record the
                        // *actual* independent prompt response against its caller's transaction.
                        if let Some((transaction, reason)) = params["clientTxnId"].as_str()
                            .zip(result["stopReason"].as_str()).filter(|(id, reason)| !id.is_empty() && !reason.is_empty()) {
                            self.record_steer_result(key, &execution, &active, transaction, reason);
                        }
                        Ok(result)
                    }
                    Err(error) if error.kind() == std::io::ErrorKind::InvalidInput =>
                        Err(DriverError::conflict(error.to_string())),
                    Err(error) => Err(DriverError::internal(error.to_string())),
                };
            }
            if written.is_some() || admitted_id.is_some() {
                return Err(DriverError::conflict("ACP steering protocol owner changed before dispatch"));
            }
            // The extension cannot be supplied a caller-chosen turn on the
            // wire. Do not dispatch if a proven target has already changed.
            if params.get("expectedTurnId").is_some() { self.active_steer_turn(key, &params)?; }
            let body = json!({
                "sessionId": key.conversation_id,
                "prompt": blocks,
                "_meta": { "steering": { "idleBehavior": "promptRequired" } }
            });
            let (_, result) = host.rpc_request(
                &ctx.profile, Some(&key.conversation_id), exec_hint, "_session/steering", body, dur,
            ).await.map_err(Self::map_io_err)?;
            // Official steering extension distinguishes injection from no running
            // prompt. Never turn promptRequired into successful delivery/replay.
            return match result["outcome"].as_str() {
                Some("injected") => Ok(result),
                Some("promptRequired") => Err(DriverError::conflict(
                    "ACP steering was not consumed because the native turn already ended; send as a new prompt")),
                _ => Err(DriverError::internal("ACP native steering delivery is unconfirmed")),
            };
        }

        let turn_id = admitted_id.unwrap_or_else(||format!("acp-prompt-{}", NEXT_TURN.fetch_add(1, Ordering::Relaxed)));
        let started = self.store.apply_delta_if(
            key,
            SessionDelta::RunStateChanged {
                run_state: RunState {
                    phase: RunPhase::Running,
                    active_turn_id: Some(turn_id.clone()),
                    ..RunState::default()
                },
            },
            |snapshot| {
                snapshot.is_none_or(|snap| {
                    matches!(snap.run_state.phase, RunPhase::Idle | RunPhase::Error)
                })
            },
        );
        if started.is_none() {
            return Err(DriverError::conflict(
                "ACP session already has an active turn",
            ));
        }

        self.flush_pending_config(ctx, key, exec_hint).await;
        host.begin_usage_turn(&ctx.profile, &key.conversation_id, exec_hint, &turn_id);
        let body = json!({ "sessionId": key.conversation_id, "prompt": blocks });
        let observed_started = std::time::Instant::now();
        match host
            .rpc_request_with_receipt(
                &ctx.profile,
                Some(&key.conversation_id),
                exec_hint,
                "session/prompt",
                body,
                dur,
                written,
                Some(&turn_id),
            )
            .await
        {
            Ok((execution, result,timing)) => {
                if result["stopReason"].as_str().is_some_and(|reason| !reason.is_empty()) {
                    let duration = observed_started.elapsed().as_millis().min(u64::MAX as u128) as u64;
                    super::agy_usage::project_terminal(&self.store,key,&turn_id,&execution,&result,duration);
                    host.capture_acp_usage(&execution, &ctx.profile, &key.conversation_id, &result);
                    if let Some(timing)=timing{
                        crate::session_runtime::first_visible_timing::attach_acp_terminal(
                            &self.store,key,&execution,&turn_id,timing);
                    }
                }
                host.finish_usage_turn(&ctx.profile, &key.conversation_id, Some(&execution), &turn_id);
                self.note_adopted_draft_written(key);
                if result["stopReason"].as_str().filter(|reason| !reason.is_empty()).is_none() {
                    self.record_primary_unconfirmed(key, Some(&execution), &turn_id, "ACP prompt response has no stopReason");
                }
                host.publish_turn_state(
                    &self.store,
                    key,
                    Some(&execution),
                    &turn_id,
                    RunState::default(),
                    result["stopReason"].as_str().filter(|reason| !reason.is_empty()),
                );
                Ok(result)
            }
            Err(error) => {
                host.finish_usage_turn(&ctx.profile, &key.conversation_id, exec_hint, &turn_id);
                self.record_primary_unconfirmed(key, exec_hint, &turn_id, &error.to_string());
                host.publish_turn_state(
                    &self.store,
                    key,
                    exec_hint,
                    &turn_id,
                    RunState {
                        phase: RunPhase::Error,
                        error: Some(error.to_string()),
                        ..RunState::default()
                    },
                    None,
                );
                Err(Self::map_io_err(error))
            }
        }
    }
}
