use super::*;

type StreamOwner = (u16, String, Option<String>);

pub(super) async fn reconcile(
    store: &SessionStore,
    proxy: &OpenCodeProxy,
    owners: &Mutex<HashMap<SessionKey, OpenCodeOwner>>,
    stream: &StreamOwner,
    client: &Client,
    auth: &OpenCodeAuth,
) {
    let (port, profile, generation) = stream;
    let base = format!("http://127.0.0.1:{port}/api");
    let mut pending = store.list_keys_for(profile, Some(ProviderId::Opencode));
    // The native event stream is volatile. Re-read the open transcripts and
    // active-session list after a reconnect, as the OpenCode TUI does.
    for attempt in 0..3 {
        if pending.is_empty() {
            break;
        }
        if attempt > 0 {
            tokio::time::sleep(Duration::from_secs(attempt)).await;
        }
        {
            let guard = owners.lock().unwrap();
            pending.retain(|key| owns_session(&guard, key, generation.as_deref()));
        }
        let snapshots: Vec<_> = pending
            .iter()
            .filter_map(|key| store.snapshot(key))
            .collect();
        let active = read(client, auth, format!("{base}/session/active")).await;
        let active = active.as_ref().and_then(|body| body["data"].as_object());
        pending = futures_util::stream::iter(snapshots)
            .map(|mut snapshot| {
                let base = &base;
                async move {
                    let key = snapshot.key.clone();
                    let revision = snapshot.revision;
                    let Ok(messages) = load_transcript(client, auth, base, &key).await else {
                        return Some(key);
                    };
                    project_transcript(&mut snapshot, &messages);
                    if let Some(active) = active {
                        if active.contains_key(&key.conversation_id) {
                            snapshot.run_state.phase = if snapshot.pending_approvals.is_empty() {
                                RunPhase::Running
                            } else {
                                RunPhase::WaitingApproval
                            };
                        } else {
                            crate::session_runtime::store::apply_delta_to_snapshot(
                                &mut snapshot,
                                &SessionDelta::RunStateChanged {
                                    run_state: RunState::default(),
                                },
                                revision,
                                now_ms(),
                            );
                        }
                    }
                    let guard = owners.lock().unwrap();
                    let same_upstream = proxy
                        .resolve_upstream_auth(generation.as_deref())
                        .is_some_and(|(current, username, password, _)| {
                            current == *port
                                && username == auth.username
                                && password == auth.password
                        });
                    if !same_upstream || !owns_session(&guard, &key, generation.as_deref()) {
                        return None;
                    }
                    // Live events and commands can advance this exact session during the read.
                    let applied = store
                        .replace_snapshot_at_revision(snapshot, Some(revision))
                        .is_some();
                    (!applied || active.is_none()).then_some(key)
                }
            })
            .buffer_unordered(4)
            .filter_map(std::future::ready)
            .collect()
            .await;
    }
}

fn owns_session(
    owners: &HashMap<SessionKey, OpenCodeOwner>,
    key: &SessionKey,
    generation: Option<&str>,
) -> bool {
    owners.get(key).map(|owner| owner.generation.as_str()) == generation
}

async fn read(client: &Client, auth: &OpenCodeAuth, url: String) -> Option<Value> {
    let (status, body) = OpenCodeDriver::request_json(
        client,
        Method::GET,
        url,
        auth,
        None,
        Duration::from_secs(10),
    )
    .await
    .ok()?;
    status.is_success().then_some(body)
}

pub(super) async fn load_transcript(
    client: &Client,
    auth: &OpenCodeAuth,
    base: &str,
    key: &SessionKey,
) -> Result<Vec<Value>, DriverError> {
    let endpoint = format!(
        "{base}/session/{}/message",
        encode_seg(&key.conversation_id)
    );
    let mut url = format!("{endpoint}?order=asc&limit=200");
    let mut seen = HashSet::new();
    let mut messages = Vec::new();
    for _ in 0..1024 {
        let (status, mut body) = OpenCodeDriver::request_json(
            client,
            Method::GET,
            url,
            auth,
            None,
            Duration::from_secs(30),
        )
        .await?;
        ensure_ok(status, &body, "read session messages")?;
        if let Value::Array(items) = body {
            messages.extend(items);
            return Ok(messages);
        }
        let Value::Array(items) = body["data"].take() else {
            return Err(DriverError::internal(
                "OpenCode returned no session messages",
            ));
        };
        messages.extend(items);
        let Some(cursor) = body["cursor"]["next"]
            .as_str()
            .filter(|value| !value.is_empty())
        else {
            return Ok(messages);
        };
        if !seen.insert(cursor.to_owned()) {
            break;
        }
        url = format!("{endpoint}?cursor={}&limit=200", encode_seg(cursor));
    }
    Err(DriverError::internal(
        "OpenCode session pagination did not complete",
    ))
}

pub(super) fn project_transcript(snapshot: &mut SessionSnapshot, items: &[Value]) {
    let projected = parse_opencode_messages(&snapshot.key, items);
    snapshot.messages = projected.messages;
    snapshot.usage = projected.usage;
    snapshot.context_state.used_tokens = projected.context_state.used_tokens;
    snapshot.plans = projected.plans;
}
