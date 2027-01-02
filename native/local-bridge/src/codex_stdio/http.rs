use super::*;

pub(crate) fn protocol_routes<S: Clone + Send + Sync + 'static>() -> Router<S> {
        Router::new()
            .route("/api/codex/status", get(status))
            .route("/api/codex/rpc", post(rpc).layer(DefaultBodyLimit::max(64 * 1024 * 1024)))
            .route("/api/codex/turns-meta", get(turns_meta))
            .route(
                "/api/codex/attachment",
                post(save_attachment).layer(DefaultBodyLimit::max(64 * 1024 * 1024)),
            )
            .route("/api/codex/requests", get(requests))
            .route("/api/codex/requests/{key}/reply", post(reply))
            .route("/api/codex/ws", get(websocket))
}

async fn status(Extension(codex): Extension<Codex>) -> Json<Value> {
    Json(codex_status(&codex).await)
}

pub(crate) async fn codex_status(codex: &Codex) -> Value {
    let session = codex.inner.lock().await;
    json!({"success": true, "installed": true, "running": session.running, "generation": codex.generation(), "binary": codex.binding.label.as_str(),
        "bound": true, "stopping": *codex.stop_requested.borrow(), "reaped": *codex.reaped.borrow()})
}

#[derive(Deserialize)]
struct AttachmentQuery {
    filename: String,
}

async fn save_attachment(
    Extension(codex): Extension<Codex>,
    Query(query): Query<AttachmentQuery>,
    bytes: Bytes,
) -> (StatusCode, Json<Value>) {
    let Some(home) = codex.binding.rollout.clone() else {
        return (
            StatusCode::SERVICE_UNAVAILABLE,
            Json(json!({"error": "Codex home is unavailable"})),
        );
    };
    match tokio::task::spawn_blocking(move || {
        crate::codex_attachment::save(&home, &query.filename, &bytes)
    })
    .await
    {
        Ok(Ok(path)) => (StatusCode::OK, Json(json!({"path": path}))),
        Ok(Err(error)) if error.kind() == io::ErrorKind::InvalidInput => (
            StatusCode::BAD_REQUEST,
            Json(json!({"error": "Missing attachment filename or content"})),
        ),
        _ => (
            StatusCode::INTERNAL_SERVER_ERROR,
            Json(json!({"error": "Could not save attachment in Codex home"})),
        ),
    }
}

#[derive(Deserialize)]
struct ThreadMetaQuery {
    thread: Option<String>,
}

async fn turns_meta(
    Extension(codex): Extension<Codex>,
    Query(query): Query<ThreadMetaQuery>,
) -> (axum::http::StatusCode, Json<Value>) {
    use axum::http::StatusCode;
    let Some(thread) = query.thread.filter(|id| !id.is_empty()) else {
        return (
            StatusCode::BAD_REQUEST,
            Json(json!({"success": false, "error": "thread is required"})),
        );
    };
    let reply = codex
        .dispatch(
            "thread/read".to_owned(),
            json!({"threadId": thread}),
            Duration::from_secs(30),
        )
        .await;
    if reply["success"] != true {
        return (StatusCode::OK, Json(reply));
    }
    let path = reply["result"]["thread"]["path"]
        .as_str()
        .map(std::path::PathBuf::from);
    let turns = if let (Some(rollout), Some(path)) = (codex.binding.rollout.clone(), path) {
        tokio::task::spawn_blocking(move || rollout.read(&path))
            .await
            .ok()
            .and_then(Result::ok)
            .unwrap_or_default()
    } else {
        BTreeMap::new()
    };
    (
        StatusCode::OK,
        Json(json!({"success": true, "turns": turns})),
    )
}

async fn rpc(Extension(codex): Extension<Codex>, Json(request): Json<Rpc>) -> Json<Value> {
    if request.method.is_empty() || matches!(request.method.as_str(), "initialize" | "initialized")
    {
        return Json(json!({"success": false, "error": "Invalid Codex RPC method"}));
    }
    if request.method == model_instructions::ACTION {
        // Hold the same native binding through file publication and native
        // config CAS, including if the original UI request disconnects.
        return Json(tokio::spawn(model_instructions::write(codex,request.params)).await
            .unwrap_or_else(|_|unknown_outcome("Native model instructions operation interrupted")));
    }
    let limit = Duration::from_millis(request.timeout_ms.unwrap_or(120_000).clamp(1, 600_000));
    Json(codex.dispatch(request.method, request.params, limit).await)
}

async fn requests(Extension(codex): Extension<Codex>) -> Json<Value> {
    let session = codex.inner.lock().await;
    Json(
        json!({"success": true, "requests": session.pending_snapshot()}),
    )
}

impl Codex {
    pub(crate) async fn login_transaction(&self)->Value{
        let session=self.inner.lock().await;
        json!({"generation":self.generation(),"loginStart":session.login_start,"loginCompletion":session.login_completion,"running":session.running})
    }
    pub(crate) fn subscribe_events(&self) -> broadcast::Receiver<Utf8Bytes> {
        self.events.subscribe()
    }
}

pub(super) async fn reply(
    Extension(codex): Extension<Codex>,
    Path(key): Path<String>,
    Json(body): Json<Value>,
) -> Json<Value> {
    Json(
        codex
            .reply_request(
                key,
                None,
                body.get("result").cloned(),
                body.get("error").cloned(),
            )
            .await,
    )
}

async fn websocket(
    Extension(codex): Extension<Codex>,
    Query(query): Query<BTreeMap<String, String>>,
    upgrade: WebSocketUpgrade,
) -> axum::response::Response {
    let since = query
        .get("since")
        .and_then(|since| since.parse::<u64>().ok());
    upgrade.max_message_size(WS_MAX_MESSAGE).max_frame_size(WS_MAX_MESSAGE).on_upgrade(move |mut socket| async move {
        let (mut live, frames) = {
            let session = codex.inner.lock().await;
            let live = codex.events.subscribe();
            let mut frames = vec![codex.state_frame(&session, "attached", None)];
            // An expired or future cursor cannot be repaired by replaying a suffix.
            // The attached snapshot exposes the gap so the client reloads history.
            if let Some(since) = since.filter(|since| session.can_replay(*since)) {
                frames.extend(session.events.iter().filter(|(seq, _)| *seq >= since).map(|(_, frame)| frame.to_utf8()));
            }
            (live, frames)
        };
        for frame in frames {
            if !matches!(timeout(EVENT_SEND_TIMEOUT, socket.send(Message::Text(frame))).await, Ok(Ok(()))) { return; }
        }
        if !codex.running.load(Ordering::Acquire) { return; }
        let mut ping = tokio::time::interval(WS_PING_INTERVAL);
        ping.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Delay);
        ping.tick().await;
        loop {
            tokio::select! {
                incoming = socket.recv() => match incoming {
                    None | Some(Err(_)) | Some(Ok(Message::Close(_))) => return,
                    _ => {}
                },
                frame = live.recv() => {
                    let Ok(frame) = frame else { return; };
                    if !matches!(timeout(EVENT_SEND_TIMEOUT, socket.send(Message::Text(frame))).await, Ok(Ok(()))) { return; }
                    if !codex.running.load(Ordering::Acquire) { return; }
                }
                _ = ping.tick() => {
                    if !matches!(timeout(EVENT_SEND_TIMEOUT, socket.send(Message::Ping(Bytes::new()))).await, Ok(Ok(()))) { return; }
                }
            }
        }
    })
}
