use super::{AsyncWriteExt, Host, LiveChannel, RpcId, Value, io, oneshot, timeout};
use crate::protocols::acp::encode_request;
use std::{sync::{Arc, Mutex, atomic::{AtomicU8, Ordering}}, time::{Duration,Instant}};
use crate::session_runtime::first_visible_timing::{FirstVisibleClock,FirstVisibleReceipt};
use tokio::io::AsyncWrite;

pub(super) struct StdinFrame {
    pub(super) line: String,
    pub(super) written: Option<oneshot::Sender<()>>,
    pub(super) phone: Option<super::phone::PhoneStart>,
    pub(super) timing: Option<Arc<FirstVisibleClock>>,
}

impl StdinFrame {
    pub(super) async fn write(mut self, stdin: &mut (impl AsyncWrite + Unpin)) -> io::Result<()> {
        // Start at actual dispatch, never when a request is merely queued.
        if let Some(timing)=&self.timing{timing.start();}
        let result=timeout(Duration::from_secs(30), async {
            self.line.push('\n');
            stdin.write_all(self.line.as_bytes()).await
        }).await;
        if !matches!(&result,Ok(Ok(()))){if let Some(timing)=&self.timing{timing.invalidate();}}
        result??;
        if let Some(phone) = &self.phone { phone.written(); }
        if let Some(written) = self.written {
            let _ = written.send(());
        }
        Ok(())
    }
}

#[cfg(test)]
pub(crate) struct FixtureStdin(pub(super) super::mpsc::Receiver<StdinFrame>);

#[cfg(test)]
impl FixtureStdin {
    pub(crate) async fn recv(&mut self) -> Option<String> {
        self.0.recv().await.map(Self::written)
    }

    pub(crate) fn try_recv(&mut self) -> Result<String, super::mpsc::error::TryRecvError> {
        self.0.try_recv().map(Self::written)
    }

    fn written(frame: StdinFrame) -> String {
        if let Some(timing)=&frame.timing{timing.start();}
        if let Some(phone) = &frame.phone { phone.written(); }
        if let Some(written) = frame.written {
            let _ = written.send(());
        }
        frame.line
    }
}

// A disconnected caller abandons its waiter, not the agent's native operation.
struct PendingRpc<'a> {
    channel: &'a LiveChannel,
    id: RpcId,
}

impl Drop for PendingRpc<'_> {
    fn drop(&mut self) {
        self.channel
            .pending
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .remove(&self.id);
    }
}

// AGY's native concurrent session/prompt requests share a logical turn.
// Track their RPC lifetime on the existing stdio channel, not as new sessions.
pub(super) struct PromptBatch {
    turn_id: String,
    state: Mutex<(bool, usize)>, // primary response seen, outstanding steers
    settled: tokio::sync::Notify,
    priority: Mutex<Option<PriorityPrompt>>,
    epoch:u64,
    timing:Arc<FirstVisibleClock>,
}
impl PromptBatch {
    fn new(turn_id: &str,epoch:u64) -> Self {
        Self { turn_id: turn_id.to_owned(), state: Mutex::new((false, 0)), settled: Default::default(), priority: Default::default(),epoch,timing:Arc::default() }
    }
    pub(super) fn observe_text(&self,turn:&str,epoch:u64,text:&str,at:Instant){
        if self.turn_id==turn&&self.epoch==epoch{self.timing.observe(text,at);}
    }
    pub(super) fn invalidate_timing(&self){self.timing.invalidate();}
    fn first_text_receipt(&self)->Option<FirstVisibleReceipt>{self.timing.receipt(self.epoch)}
    fn admit(self: &Arc<Self>, turn_id: &str) -> io::Result<SteerPrompt> {
        let mut state = self.state.lock().unwrap_or_else(|e| e.into_inner());
        if state.0 || self.turn_id != turn_id {
            return Err(io::Error::new(io::ErrorKind::InvalidInput, "ACP active prompt changed"));
        }
        state.1 += 1;
        self.invalidate_timing();
        Ok(SteerPrompt(self.clone()))
    }
    fn reserve_priority(&self, turn_id: &str, priority: PriorityPrompt) -> io::Result<()> {
        let state = self.state.lock().unwrap_or_else(|e| e.into_inner());
        let mut queued = self.priority.lock().unwrap_or_else(|e| e.into_inner());
        if state.0 || self.turn_id != turn_id || queued.is_some() {
            return Err(io::Error::new(io::ErrorKind::InvalidInput, "ACP active priority prompt changed"));
        }
        *queued = Some(priority);
        self.invalidate_timing();
        Ok(())
    }
    fn has_priority(&self) -> bool {
        self.priority.lock().unwrap_or_else(|e| e.into_inner()).is_some()
    }
    fn take_priority(&self) -> Option<PriorityPrompt> {
        let request = self.priority.lock().unwrap_or_else(|e| e.into_inner()).take()?;
        // Claim under approval-flow before writing. A timed out caller cannot
        // authorize a late replacement that has not already been admitted.
        request.admission.compare_exchange(0, 1, Ordering::AcqRel, Ordering::Acquire).ok()?;
        request.admitted.notify_one();
        Some(request)
    }
    pub(super) fn cancel_priority(&self) {
        self.priority.lock().unwrap_or_else(|e| e.into_inner()).take();
    }
    fn reopen_priority(&self) {
        self.state.lock().unwrap_or_else(|e| e.into_inner()).0 = false;
    }
    async fn close_and_wait(&self) {
        {
            let mut state = self.state.lock().unwrap_or_else(|e| e.into_inner());
            state.0 = true;
            if state.1 == 0 { return; }
        }
        // Only the primary request waits; notify_one retains a permit when the
        // final steer settles before the waiter registers.
        self.settled.notified().await;
    }
}
struct PriorityPrompt {
    params: Value,
    written: Option<oneshot::Sender<()>>,
    response: oneshot::Sender<(String, Value)>,
    admission: Arc<AtomicU8>, // 0 pending, 1 admitted, 2 abandoned before dispatch
    admitted: Arc<tokio::sync::Notify>,
}
struct PriorityWait(Arc<AtomicU8>);
impl Drop for PriorityWait {
    fn drop(&mut self) {
        let _ = self.0.compare_exchange(0, 2, Ordering::AcqRel, Ordering::Acquire);
    }
}
struct SteerPrompt(Arc<PromptBatch>);
impl Drop for SteerPrompt {
    fn drop(&mut self) {
        let mut state = self.0.state.lock().unwrap_or_else(|e| e.into_inner());
        state.1 -= 1;
        if state.0 && state.1 == 0 { self.0.settled.notify_one(); }
    }
}
struct PrimaryPrompt<'a> {
    channel: &'a LiveChannel,
    session: String,
    batch: Arc<PromptBatch>,
}
impl Drop for PrimaryPrompt<'_> {
    fn drop(&mut self) {
        let mut batches = self.channel.prompt_batches.lock().unwrap_or_else(|e| e.into_inner());
        if batches.get(&self.session).is_some_and(|current| Arc::ptr_eq(current, &self.batch)) {
            batches.remove(&self.session);
        }
    }
}

impl Host {
    pub(crate) async fn rpc_request(
        &self,
        profile: &str,
        session_id: Option<&str>,
        execution_id: Option<&str>,
        method: &str,
        params: Value,
        timeout_dur: Duration,
    ) -> io::Result<(String, Value)> {
        self.rpc_request_with_receipt(
            profile,
            session_id,
            execution_id,
            method,
            params,
            timeout_dur,
            None,
            None,
        )
        .await.map(|(execution,result,_)|(execution,result))
    }

    pub(crate) async fn rpc_request_with_receipt(
        &self,
        profile: &str,
        session_id: Option<&str>,
        execution_id: Option<&str>,
        method: &str,
        params: Value,
        timeout_dur: Duration,
        written: Option<oneshot::Sender<()>>,
        turn_id: Option<&str>,
    ) -> io::Result<(String, Value,Option<FirstVisibleReceipt>)> {
        self.rpc_request_inner(profile, session_id, execution_id, method, params, timeout_dur,
            written, turn_id, None, None).await
    }

    pub(crate) async fn rpc_steer_prompt(
        &self, profile: &str, session_id: &str, execution_id: Option<&str>,
        params: Value, timeout_dur: Duration, written: Option<oneshot::Sender<()>>, parent_turn: &str,
    ) -> io::Result<(String, Value)> {
        self.rpc_request_inner(profile, Some(session_id), execution_id, "session/prompt", params,
            timeout_dur, written, None, Some(parent_turn), None).await.map(|(execution,result,_)|(execution,result))
    }

    /// DOT user priority for a native ACP owner that cannot steer. Queue one
    /// exact request inside the existing active prompt batch, cooperatively
    /// cancel the same session, then wait for a real replacement write/result.
    pub(crate) async fn rpc_priority_prompt(
        &self, key: &super::SessionKey, execution_id: Option<&str>, params: Value,
        timeout_dur: Duration, written: Option<oneshot::Sender<()>>, parent_turn: &str,
    ) -> io::Result<(String, Value)> {
        let channel = self.resolve_channel(&key.profile, Some(&key.conversation_id), execution_id)?;
        if self.native_steering(&key.profile, &channel.execution_id) != Some(false) {
            return Err(io::Error::new(io::ErrorKind::InvalidInput, "ACP native priority mode changed"));
        }
        let store = self.session_store.read().unwrap_or_else(|e| e.into_inner()).clone()
            .ok_or_else(|| io::Error::new(io::ErrorKind::InvalidInput, "ACP session owner unavailable"))?;
        let (response, mut receiver) = oneshot::channel();
        let admission = Arc::new(AtomicU8::new(0));
        let admitted = Arc::new(tokio::sync::Notify::new());
        let _wait = PriorityWait(admission.clone());
        {
            let _flow = channel.approval_flow.lock().unwrap_or_else(|e| e.into_inner());
            let owns = store.inspect_snapshot(key, |s| {
                s.native_ext["executionId"].as_str()==Some(channel.execution_id.as_str()) &&
                    s.run_state.active_turn_id.as_deref()==Some(parent_turn) &&
                    matches!(s.run_state.phase, crate::session_runtime::types::RunPhase::Running |
                        crate::session_runtime::types::RunPhase::WaitingApproval)
            }).unwrap_or(false);
            if !owns { return Err(io::Error::new(io::ErrorKind::InvalidInput, "ACP active prompt changed")); }
            let batch = channel.prompt_batches.lock().unwrap_or_else(|e| e.into_inner()).get(&key.conversation_id).cloned()
                .ok_or_else(|| io::Error::new(io::ErrorKind::InvalidInput, "ACP active primary prompt unavailable"))?;
            batch.reserve_priority(parent_turn, PriorityPrompt { params, written, response,
                admission:admission.clone(), admitted:admitted.clone() })?;
            if let Err(error) = self.cancel_session_turn_locked(&channel, key, &store) {
                batch.cancel_priority();
                return Err(io::Error::other(error.to_string()));
            }
        }
        // Cancellation should complete promptly. If the native agent does not
        // acknowledge it, abandon only the still-unwritten replacement before
        // the outer HTTP caller's timeout; do not later replay a hidden prompt.
        // Once admitted, use the normal full native prompt timeout/receipt.
        let cancelled_wait = timeout_dur.min(Duration::from_secs(30));
        tokio::select! {
            result = &mut receiver => return result.map_err(|_|io::Error::other("ACP priority continuation did not produce a confirmed native result")),
            _ = admitted.notified() => {},
            _ = tokio::time::sleep(cancelled_wait) => {
                if admission.compare_exchange(0,2,Ordering::AcqRel,Ordering::Acquire).is_ok() {
                    return Err(io::Error::new(io::ErrorKind::TimedOut,"ACP priority cancellation is unconfirmed"));
                }
            }
        }
        timeout(timeout_dur, receiver).await
            .map_err(|_| io::Error::new(io::ErrorKind::TimedOut, "ACP priority continuation is unconfirmed"))?
            .map_err(|_| io::Error::other("ACP priority continuation did not produce a confirmed native result"))
    }

    async fn rpc_request_inner(
        &self, profile: &str, session_id: Option<&str>, execution_id: Option<&str>, method: &str,
        mut params: Value, timeout_dur: Duration, mut written: Option<oneshot::Sender<()>>,
        turn_id: Option<&str>, steer_parent: Option<&str>, continuation: Option<&Arc<PromptBatch>>,
    ) -> io::Result<(String, Value,Option<FirstVisibleReceipt>)> {
        let channel = self.resolve_channel(profile, session_id, execution_id)?;
        let native_prompt_steering = session_id.is_some_and(|session|
            self.native_prompt_steering(profile, session, Some(&channel.execution_id)));
        let native_owner = self.native_steering(profile, &channel.execution_id);
        let id_num = self.next_rpc_id.fetch_add(1, Ordering::Relaxed);
        let rpc_id = RpcId::Number(id_num);
        let (tx, rx) = oneshot::channel();
        channel
            .pending
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .insert(rpc_id.clone(), tx);
        let _pending = PendingRpc {
            channel: &channel,
            id: rpc_id,
        };
        // Scope admission to the actual session/prompt write, not queueing or
        // an optimistic UI state. Drop revokes even when the RPC times out.
        let (_phone_turn, primary, _steer, continuation_reply) = {
            let _flow = channel.approval_flow.lock().unwrap_or_else(|e| e.into_inner());
            let active = |session: &str, turn: &str| {
                super::SessionKey::validated(profile, super::ProviderId::Acp, session).ok()
                    .and_then(|key| self.session_store.read().unwrap_or_else(|e| e.into_inner()).as_ref()?
                        .inspect_snapshot(&key, |s| s.native_ext["executionId"].as_str() == Some(channel.execution_id.as_str()) &&
                            s.run_state.active_turn_id.as_deref() == Some(turn) &&
                            matches!(s.run_state.phase, crate::session_runtime::types::RunPhase::Running |
                                crate::session_runtime::types::RunPhase::WaitingApproval))).unwrap_or(false)
            };
            let mut primary = None;
            let mut steer = None;
            let mut continuation_reply = None;
            if let Some(batch) = continuation {
                let session = session_id.ok_or_else(||io::Error::new(io::ErrorKind::NotFound,"ACP priority owner changed"))?;
                let turn_id = turn_id.ok_or_else(||io::Error::new(io::ErrorKind::NotFound,"ACP priority owner changed"))?;
                let key = super::SessionKey::validated(profile, super::ProviderId::Acp, session)
                    .map_err(|_|io::Error::new(io::ErrorKind::NotFound,"ACP priority owner changed"))?;
                let store = self.session_store.read().unwrap_or_else(|e| e.into_inner()).clone()
                    .ok_or_else(||io::Error::new(io::ErrorKind::NotFound,"ACP priority owner changed"))?;
                let owns = |s: &crate::session_runtime::types::SessionSnapshot| {
                    s.native_ext["executionId"].as_str()==Some(channel.execution_id.as_str()) &&
                        s.run_state.active_turn_id.as_deref()==Some(turn_id) &&
                        matches!(s.run_state.phase, crate::session_runtime::types::RunPhase::Cancelling |
                            crate::session_runtime::types::RunPhase::Running | crate::session_runtime::types::RunPhase::WaitingApproval)
                };
                if native_owner != Some(false) || !channel.prompt_batches.lock().unwrap_or_else(|e|e.into_inner())
                    .get(session).is_some_and(|current| Arc::ptr_eq(current, batch)) ||
                    !store.inspect_snapshot(&key, owns).unwrap_or(false) {
                    return Err(io::Error::new(io::ErrorKind::NotFound,"ACP priority owner changed"));
                }
                let priority = batch.take_priority().ok_or_else(||io::Error::new(io::ErrorKind::NotFound,"ACP priority was withdrawn before dispatch"))?;
                if store.apply_delta_if(&key, crate::session_runtime::types::SessionDelta::RunStateChanged {
                    run_state: crate::session_runtime::types::RunState {
                        phase: crate::session_runtime::types::RunPhase::Running, active_turn_id: Some(turn_id.to_owned()), ..Default::default()
                    }
                }, |snap|snap.is_some_and(owns)).is_none() {
                    return Err(io::Error::new(io::ErrorKind::NotFound,"ACP priority owner changed"));
                }
                batch.reopen_priority();
                params = priority.params;
                written = priority.written;
                continuation_reply=Some(priority.response);
            } else if let Some(parent) = steer_parent {
                let session = session_id.ok_or_else(|| io::Error::new(io::ErrorKind::InvalidInput, "ACP steer requires session"))?;
                if !native_prompt_steering || !active(session, parent) {
                    return Err(io::Error::new(io::ErrorKind::InvalidInput, "ACP active prompt changed"));
                }
                let batch = channel.prompt_batches.lock().unwrap_or_else(|e| e.into_inner()).get(session).cloned()
                    .ok_or_else(|| io::Error::new(io::ErrorKind::InvalidInput, "ACP primary prompt not written"))?;
                steer = Some(batch.admit(parent)?);
            } else if native_owner.is_some() && method == "session/prompt" {
                if let Some((session, turn_id)) = session_id.zip(turn_id).filter(|(session, turn)| active(session, turn)) {
                    let epoch=self.session_store.read().unwrap_or_else(|e|e.into_inner()).as_ref()
                        .map(|store|store.bridge_epoch()).ok_or_else(||io::Error::other("ACP session owner unavailable"))?;
                    let batch = Arc::new(PromptBatch::new(turn_id,epoch));
                    let mut batches = channel.prompt_batches.lock().unwrap_or_else(|e| e.into_inner());
                    if batches.contains_key(session) {
                        return Err(io::Error::new(io::ErrorKind::InvalidInput, "ACP primary prompt is still active"));
                    }
                    batches.insert(session.to_owned(), batch.clone());
                    primary = Some(PrimaryPrompt { channel: &channel, session: session.to_owned(), batch });
                }
            }
            let turn = if method == "session/prompt" {
                session_id.zip(turn_id).and_then(|(session, turn)| {
                    let key = super::SessionKey::validated(profile, super::ProviderId::Acp, session).ok()?;
                    let store = self.session_store.read().unwrap_or_else(|e|e.into_inner()).clone()?;
                    let owned = store.inspect_snapshot(&key, |s| s.run_state.active_turn_id.as_deref() == Some(turn) &&
                        matches!(s.run_state.phase, crate::session_runtime::types::RunPhase::Running |
                            crate::session_runtime::types::RunPhase::WaitingApproval)).unwrap_or(false);
                    if owned { channel.phone_turn(session, turn) } else { None }
                })
            } else { None };
            let phone = turn.as_ref().map(|scope| scope.start());
            if method=="_session/steering"{
                if let Some(session)=session_id{
                    if let Some(batch)=channel.prompt_batches.lock().unwrap_or_else(|e|e.into_inner()).get(session){
                        batch.invalidate_timing();
                    }
                }
            }
            let timing=primary.as_ref().map(|primary|primary.batch.timing.clone());
            let line = serde_json::to_string(&encode_request(id_num, method, params)).map_err(io::Error::other)?;
            channel.queue_stdin(StdinFrame { line, written, phone,timing })?;
            (turn, primary, steer, continuation_reply)
        };
        let native_outcome = timeout(timeout_dur, rx).await;
        // Keep the original turn's usage/phone/approval lifetime until all
        // ordinary steering prompt RPCs actually settle, regardless of reply order.
        let batch = primary.as_ref().map(|primary| &primary.batch).or(continuation);
        if let Some(batch) = batch { batch.close_and_wait().await; }
        let outcome = match native_outcome {
            Ok(Ok(outcome)) => outcome,
            Ok(Err(_)) => {
                return Err(io::Error::new(
                    io::ErrorKind::BrokenPipe,
                    format!("ACP stdio closed while waiting for {method}"),
                ));
            }
            Err(_) => {
                return Err(io::Error::new(
                    io::ErrorKind::TimedOut,
                    format!("ACP JSON-RPC {method} timed out"),
                ));
            }
        };
        match outcome {
            Ok(result) => {
                if let Some(sid) = result["sessionId"].as_str().filter(|s| !s.is_empty()) {
                    if !self.register_session_route(profile, sid, &channel.execution_id) {
                        return Err(io::Error::new(
                            io::ErrorKind::AlreadyExists,
                            "ACP session id is already owned by another execution",
                        ));
                    }
                }
                if let Some(reply) = continuation_reply {
                    let _=reply.send((channel.execution_id.clone(), result.clone()));
                }
                if let Some(batch) = batch {
                    if native_owner==Some(false) && batch.has_priority() &&
                        matches!(result["stopReason"].as_str(),Some("cancelled"|"end_turn")) {
                        // Same conversation/turn, new actual native prompt only after
                        // a confirmed native terminal. Drop the old phone scope first.
                        drop(_phone_turn);
                        drop(_pending);
                        return match Box::pin(self.rpc_request_inner(profile,session_id,Some(&channel.execution_id),
                            "session/prompt",Value::Null,timeout_dur,None,turn_id,None,Some(batch))).await {
                            Err(error) if error.kind()==io::ErrorKind::NotFound => Ok((channel.execution_id.clone(),result,None)),
                            next => next,
                        };
                    }
                    batch.cancel_priority();
                }
                let timing=if result["stopReason"]=="end_turn"{batch.and_then(|b|b.first_text_receipt())}else{None};
                Ok((channel.execution_id.clone(), result,timing))
            }
            Err(error) => {
                let code = error["code"].as_i64().unwrap_or(-32603);
                let msg = error["message"].as_str().unwrap_or("ACP JSON-RPC error");
                if code == crate::protocols::acp::ERR_AUTH_REQUIRED {
                    self.record_acp_auth_required(profile, &channel.execution_id, msg);
                } else if code == crate::protocols::acp::ERR_QUOTA_EXCEEDED {
                    self.record_acp_quota_exceeded(
                        profile,
                        &channel.execution_id,
                        msg,
                        error.get("data"),
                    );
                } else if code == crate::protocols::acp::ERR_OVERLOADED {
                    self.record_acp_overloaded(
                        profile,
                        &channel.execution_id,
                        msg,
                        error.get("data"),
                    );
                } else if code == crate::protocols::acp::ERR_UNSUPPORTED_PROTOCOL_VERSION {
                    return Err(io::Error::new(
                        io::ErrorKind::Unsupported,
                        format!("ACP unsupported protocol version ({code}): {msg}"),
                    ));
                }
                Err(io::Error::other(format!("ACP RPC error ({code}): {msg}")))
            }
        }
    }
}


#[cfg(test)]
mod stdin_frame_tests {
    use super::*;
    use std::{future::{Future, poll_fn}, pin::Pin, task::{Context, Poll}};

    struct Writer {
        bytes: Vec<u8>,
        writes: Vec<usize>,
        max_chunk: usize,
        stop_at: usize,
        stall: bool,
        timing: Arc<FirstVisibleClock>,
    }

    impl Writer {
        fn new(max_chunk: usize, stop_at: usize, stall: bool, timing: Arc<FirstVisibleClock>) -> Self {
            Self { bytes: vec![], writes: vec![], max_chunk, stop_at, stall, timing }
        }
    }

    impl AsyncWrite for Writer {
        fn poll_write(mut self: Pin<&mut Self>, _: &mut Context<'_>, buf: &[u8]) -> Poll<io::Result<usize>> {
            self.timing.observe("fixture first visible", Instant::now());
            if self.bytes.len() >= self.stop_at {
                return if self.stall { Poll::Pending } else {
                    Poll::Ready(Err(io::Error::new(io::ErrorKind::BrokenPipe, "fixture closed")))
                };
            }
            let n = buf.len().min(self.max_chunk).min(self.stop_at - self.bytes.len());
            self.writes.push(n);
            self.bytes.extend_from_slice(&buf[..n]);
            Poll::Ready(Ok(n))
        }

        fn poll_flush(self: Pin<&mut Self>, _: &mut Context<'_>) -> Poll<io::Result<()>> { Poll::Ready(Ok(())) }
        fn poll_shutdown(self: Pin<&mut Self>, _: &mut Context<'_>) -> Poll<io::Result<()>> { Poll::Ready(Ok(())) }
    }

    fn frame(line: &str, timing: Arc<FirstVisibleClock>) -> (StdinFrame, oneshot::Receiver<()>) {
        let (tx, rx) = oneshot::channel();
        (StdinFrame { line: line.to_owned(), written: Some(tx), phone: None, timing: Some(timing) }, rx)
    }

    #[tokio::test]
    async fn owned_frame_writes_one_complete_line_and_handles_short_writes() {
        for line in ["", r#"{"id":7,"method":"fixture","params":{"text":"你好\n"}}"#, "already terminated\n"] {
            let expected = format!("{line}\n");
            for max_chunk in [usize::MAX, 2] {
                let timing = Arc::new(FirstVisibleClock::default());
                let (frame, mut ack) = frame(line, timing.clone());
                let mut writer = Writer::new(max_chunk, usize::MAX, false, timing.clone());
                assert!(matches!(ack.try_recv(), Err(oneshot::error::TryRecvError::Empty)));
                frame.write(&mut writer).await.unwrap();
                assert_eq!(writer.bytes, expected.as_bytes());
                assert_eq!(writer.writes.iter().sum::<usize>(), expected.len());
                if max_chunk == usize::MAX { assert_eq!(writer.writes, [expected.len()]); }
                assert_eq!(ack.await, Ok(()));
                assert!(timing.receipt(1).is_some());
            }
        }
    }

    #[tokio::test]
    async fn incomplete_frame_never_acknowledges_and_failure_invalidates_timing() {
        let line = r#"{"id":7,"method":"fixture"}"#;
        for stop_at in [0, 3, line.len()] {
            let timing = Arc::new(FirstVisibleClock::default());
            let (frame, ack) = frame(line, timing.clone());
            let mut writer = Writer::new(2, stop_at, false, timing.clone());
            assert_eq!(frame.write(&mut writer).await.unwrap_err().kind(), io::ErrorKind::BrokenPipe);
            assert_eq!(writer.bytes, &line.as_bytes()[..stop_at]);
            assert!(ack.await.is_err());
            assert!(timing.receipt(1).is_none());
        }
        // Dropping the outer write future while the terminating byte is stuck
        // must not produce a successful dispatch acknowledgement.
        let timing = Arc::new(FirstVisibleClock::default());
        let (frame, mut ack) = frame(line, timing.clone());
        let mut writer = Writer::new(2, line.len(), true, timing.clone());
        {
            let mut pending = Box::pin(frame.write(&mut writer));
            poll_fn(|cx| {
                assert!(pending.as_mut().poll(cx).is_pending());
                Poll::Ready(())
            }).await;
            assert!(matches!(ack.try_recv(), Err(oneshot::error::TryRecvError::Empty)));
        }
        assert_eq!(writer.bytes, line.as_bytes());
        assert!(ack.await.is_err());
    }
}
