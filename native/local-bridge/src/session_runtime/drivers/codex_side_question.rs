//! Codex experimental native sampling; do not create or resume a thread here.
use super::*;
use crate::session_runtime::drivers::side_question as side;

impl CodexDriver {
    pub(super) async fn ask_native_side_question(
        &self,
        ctx: &DriverContext,
        key: &SessionKey,
        params: &Value,
    ) -> Result<Value, DriverError> {
        if ctx.profile != key.profile {
            return Err(DriverError::conflict("Codex storage profile changed"));
        }
        let question = side::question(params)?;
        let before = self.store.snapshot(key).ok_or_else(|| {
            DriverError::unavailable(
                "Open the native Codex conversation before asking a side question",
            )
        })?;
        let scoped = self.session_context(ctx, key, false)?;
        let epoch = match &self.source {
            #[cfg(test)]
            CodexSource::Mock(..) => None,
            _ => Some(self.resolve_codex(&scoped)?.account_epoch().await),
        };
        if let Some(recorded) = before.native_ext["codexOwner"]["accountEpoch"].as_u64() {
            if Some(recorded) != epoch {
                return Err(DriverError::conflict(
                    "Codex account changed; reopen the original conversation",
                ));
            }
        }
        let (turn, active) = if let Some((id, active)) = side::active_target(&before.run_state)? {
            (id.to_owned(), active)
        } else {
            let latest=self.rpc(&scoped,"thread/turns/list",json!({"threadId":key.conversation_id,"itemsView":"notLoaded","sortDirection":"desc","limit":1}),Duration::from_secs(15)).await?;
            let result = extract_rpc_result(&latest)?;
            history::ensure_history_epoch(epoch, &latest)?;
            // Prefer the actual newly started turn if native state advanced while listing.
            let now = self
                .store
                .snapshot(key)
                .ok_or_else(|| DriverError::conflict("Codex conversation changed"))?;
            if let Some((id, active)) = side::active_target(&now.run_state)? {
                (id.to_owned(), active)
            } else {
                let (id, active) = side::listed_target(result)?;
                (id.to_owned(), active)
            }
        };
        self.confirm_side_question_owner(ctx, key, &scoped, epoch)
            .await?;
        let reply = self
            .rpc(
                &scoped,
                "thread/sample",
                side::codex_params(&key.conversation_id, &turn, active, question),
                side::TIMEOUT,
            )
            .await?;
        if reply["code"] == -32601 || reply["outcome"] == "notSupported" {
            return Err(DriverError::not_implemented(
                "This Codex version does not support native side questions",
            ));
        }
        let result = extract_rpc_result(&reply)?;
        history::ensure_history_epoch(epoch, &reply)
            .map_err(|e| DriverError::internal(e.message))?;
        self.confirm_side_question_owner(ctx, key, &scoped, epoch)
            .await
            .map_err(|e| DriverError::internal(e.message))?;
        side::codex_answer(result, &key.conversation_id, &turn)
    }

    async fn confirm_side_question_owner(
        &self,
        ctx: &DriverContext,
        key: &SessionKey,
        scoped: &DriverContext,
        epoch: Option<u64>,
    ) -> Result<(), DriverError> {
        let current = self.session_context(ctx, key, false)?;
        if current.codex_generation != scoped.codex_generation
            || current.instance_id != scoped.instance_id
        {
            return Err(DriverError::internal(
                "Codex native side answer owner changed",
            ));
        }
        #[cfg(test)]
        if matches!(&self.source, CodexSource::Mock(..)) {
            return Ok(());
        }
        if Some(self.resolve_codex(&current)?.account_epoch().await) != epoch {
            return Err(DriverError::internal(
                "Codex account changed during the side question",
            ));
        }
        Ok(())
    }
}

#[cfg(test)]
#[tokio::test]
async fn native_side_question_preserves_the_running_main_turn() {
    let store = SessionStore::new();
    let key = SessionKey::validated("default", ProviderId::Codex, "parent").unwrap();
    let mut snapshot = SessionSnapshot::empty(key.clone());
    snapshot.run_state = RunState {
        phase: RunPhase::Running,
        active_turn_id: Some("running".into()),
        ..Default::default()
    };
    store.replace_snapshot(snapshot);
    let handler: MockRpcFn = Arc::new(|method, params| {
        assert_eq!(method, "thread/sample");
        assert_eq!(
            params,
            json!({
                "threadId":"parent", "expectedTurnId":"running",
                "prompt":"what is happening?", "allowInProgressTurn": true
            })
        );
        json!({"success":true,"result":{"sourceTurnId":"running","responseId":"native","text":"Still working"}})
    });
    let driver = CodexDriver::new(CodexSource::Mock(handler, None), store.clone());
    let ctx = DriverContext {
        profile: key.profile.clone(),
        ..Default::default()
    };
    let before = store.snapshot(&key).unwrap();
    let receipt = driver
        .native_action(
            &ctx,
            &key,
            side::ACTION,
            json!({"question":"what is happening?"}),
        )
        .await
        .unwrap();
    assert_eq!(receipt["answer"], "Still working");
    let after = store.snapshot(&key).unwrap();
    assert_eq!(after.revision, before.revision);
    assert_eq!(after.run_state, before.run_state);
}
