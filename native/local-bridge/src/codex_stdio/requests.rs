//! Native app-server questions, approvals and elicitation. One entry survives
//! admission to the writer until the native typed, thread-scoped resolution.
use super::*;
use std::sync::Weak;
#[path = "interaction_intent.rs"]
mod intent;

pub(super) struct NativeRequest {
    id: Value,
    frame: Value,
    replied: bool,
}

impl NativeRequest {
    fn thread(&self) -> Option<&str> {
        thread_id(&self.frame["params"])
    }
}

impl Session {
    pub(super) fn pending_snapshot(&self) -> Vec<&Value> {
        let mut waiting: Vec<_> = self
            .pending
            .values()
            .filter(|request| !request.replied)
            .map(|request| &request.frame)
            .collect();
        waiting.sort_by_key(|value| value["seq"].as_u64());
        waiting
    }

    fn native_key(&self, thread: Option<&str>, id: &Value) -> Option<String> {
        self.pending
            .iter()
            .find(|(_, request)| request.thread() == thread && &request.id == id)
            .map(|(key, _)| key.clone())
    }

    pub(super) fn record_request(
        &mut self,
        generation: u64,
        seq: u64,
        id: &Value,
        data: &Value,
    ) -> String {
        // Codex can re-emit an outstanding request when a thread is resumed.
        if let Some(key) = self.native_key(thread_id(&data["params"]), id) {
            return key;
        }
        let key = format!("r{generation}-{seq}");
        let frame =
            json!({"key": key, "method": data["method"], "params": data["params"], "seq": seq});
        self.pending.insert(
            key.clone(),
            NativeRequest {
                id: id.clone(),
                frame,
                replied: false,
            },
        );
        key
    }

    pub(super) fn take_reply(&mut self, key: &str, expected_thread: Option<&str>) -> Option<Value> {
        let request = self.pending.get_mut(key)?;
        if request.replied || expected_thread.is_some_and(|thread| request.thread() != Some(thread))
        {
            return None;
        }
        request.replied = true;
        Some(request.id.clone())
    }

    pub(super) fn resolve_request(&mut self, params: &Value) -> Option<String> {
        let thread = thread_id(params)?;
        let key = self.native_key(Some(thread), params.get("requestId")?)?;
        self.pending.remove(&key);
        Some(key)
    }
}

/// Weak observer: the projector must not keep its own event sender alive.
pub(crate) struct NativeRequests {
    session: Weak<Mutex<Session>>,
    stopping: watch::Receiver<bool>,
}

impl NativeRequests {
    pub(crate) async fn with_open<T>(
        &self,
        thread: &str,
        publish: impl FnOnce(bool, Vec<&Value>) -> T,
    ) -> Option<T> {
        let native = self.session.upgrade()?;
        let state = native.lock().await;
        let mut open: Vec<_> = state
            .pending
            .values()
            .filter(|request| request.thread() == Some(thread))
            .map(|request| &request.frame)
            .collect();
        open.sort_by_key(|value| value["seq"].as_u64());
        // Order approval events and a resumed snapshot against the same native
        // source. Do not await external work while holding the transport lock.
        Some(publish(state.running && !*self.stopping.borrow(), open))
    }
}

impl Codex {
    pub(crate) fn native_requests(&self) -> NativeRequests {
        NativeRequests {
            session: Arc::downgrade(&self.inner),
            stopping: self.stop_requested.subscribe(),
        }
    }

    pub(crate) async fn reply_request(
        &self,
        key: String,
        expected_thread: Option<String>,
        result: Option<Value>,
        error: Option<Value>,
    ) -> Value {
        let (field, value) = match (result, error) {
            (Some(value), None) => ("result", value),
            (None, Some(value)) if value.is_object() => ("error", value),
            _ => return not_dispatched("Expected result or error"),
        };
        let codex = self.clone();
        // Admission and transport form one owned operation. Dropping the HTTP
        // request cannot strand an admitted approval between checking and writing.
        let sent = tokio::spawn(async move {
            let (id, field, value) = {
                let mut session = codex.inner.lock().await;
                if !session.running || *codex.stop_requested.borrow() {
                    return not_dispatched("Codex app-server is unavailable");
                }
                let Some(request) = session.pending.get(&key).filter(|request| !request.replied &&
                    expected_thread.as_deref().is_none_or(|thread| request.thread() == Some(thread))) else {
                    return not_dispatched("Unknown Codex request for this thread");
                };
                let (field, value) = match intent::native_reply(&request.frame, field, value) {
                    Ok(reply) => reply,
                    Err(error) => return not_dispatched(&error.message),
                };
                let Some(id) = session.take_reply(&key, expected_thread.as_deref()) else {
                    return not_dispatched("Unknown Codex request for this thread");
                };
                session.reply_writes += 1;
                (id, field, value)
            };
            let mut frame = json!({"id": id});
            frame[field] = value;
            let write_result = codex.write(&frame).await;
            codex.inner.lock().await.reply_writes -= 1;
            match write_result {
                Ok(()) => json!({"success": true}),
                Err(_) => unknown_outcome("Could not confirm reply to Codex app-server"),
            }
        })
        .await;
        sent.unwrap_or_else(|_| unknown_outcome("Codex reply operation stopped"))
    }
}
