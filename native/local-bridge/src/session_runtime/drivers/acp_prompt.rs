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
        if params["steer"] == true || params["deliveryMode"].as_str() == Some("steer") {
            return self
                .run_prompt(ctx, key, input, attachments, params, timeout_ms, None, None)
                .await;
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
                published_driver.note_adopted_draft_written(&published_key);
                let _ = published.send(());
            }
        });
        let turn_id = params["clientTxnId"].as_str().filter(|id| !id.is_empty())
            .map(|id| format!("acp-prompt-client-{id}"))
            .unwrap_or_else(|| format!("acp-prompt-{}", NEXT_TURN.fetch_add(1, Ordering::Relaxed)));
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
            Ok(()) = &mut receipt => Ok(json!({"written": true,"turnId":turn_id})),
            result = &mut turn => result.map_err(|err| DriverError::internal(err.to_string()))?,
        }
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
        let blocks = build_prompt_blocks(&input, &attachments)?;
        let dur = timeout_ms
            .map(Duration::from_millis)
            .unwrap_or(DEFAULT_PROMPT_TIMEOUT);
        let exec_hint = params["executionId"]
            .as_str()
            .or(ctx.instance_id.as_deref());
        if params["steer"] == true || params["deliveryMode"].as_str() == Some("steer") {
            let body = json!({
                "sessionId": key.conversation_id,
                "prompt": blocks,
                "_meta": { "steering": { "idleBehavior": "promptRequired" } }
            });
            return host
                .rpc_request(
                    &ctx.profile,
                    Some(&key.conversation_id),
                    exec_hint,
                    "_session/steering",
                    body,
                    dur,
                )
                .await
                .map(|(_, result)| result)
                .map_err(Self::map_io_err);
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
            Ok((execution, result)) => {
                host.finish_usage_turn(&ctx.profile, &key.conversation_id, Some(&execution), &turn_id);
                self.note_adopted_draft_written(key);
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
