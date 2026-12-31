use super::super::opencode_approvals::{legacy_location, pending_approval, session_directory};
use super::*;
use crate::session_runtime::types::ApprovalItem;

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
    let mut selected = false;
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
        let revisions: HashMap<_, _> = pending
            .iter()
            .filter_map(|key| {
                store
                    .inspect_snapshot(key, |snap| snap.revision)
                    .map(|revision| (key.clone(), revision))
            })
            .collect();
        let active = read(client, auth, format!("{base}/session/active")).await;
        let active = active.as_ref().and_then(|body| body["data"].as_object());
        if !selected && active.is_none() && attempt < 2 {
            continue;
        }
        if !selected {
            selected = true;
            pending.retain(|key| {
                active.is_some_and(|list| list.contains_key(&key.conversation_id))
                    || store.has_subscribers(key)
                    || store.inspect_snapshot(key, |snapshot| {
                        !matches!(snapshot.run_state.phase, RunPhase::Idle | RunPhase::Error)
                            || !snapshot.pending_approvals.is_empty()
                    }) == Some(true)
            });
        }
        let snapshots: Vec<_> = pending
            .iter()
            .filter_map(|key| store.snapshot(key))
            .collect();
        pending = futures_util::stream::iter(snapshots)
            .map(|mut snapshot| {
                let base = &base;
                let revision = revisions.get(&snapshot.key).copied();
                async move {
                    let key = snapshot.key.clone();
                    if revision != Some(snapshot.revision) {
                        return Some(key);
                    }
                    let revision = snapshot.revision;
                    let is_active = active.map(|list| list.contains_key(&key.conversation_id));
                    let receipt = read_session(client, auth, base, &snapshot).await;
                    let retry = project_session(&mut snapshot, receipt, is_active, false)
                        .unwrap_or(true);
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
                    (!applied || retry || active.is_none()).then_some(key)
                }
            })
            .buffer_unordered(4)
            .filter_map(std::future::ready)
            .collect()
            .await;
    }
}

// Opening a native session and repairing an interrupted event stream use the
// same receipts and projection. An unavailable active/approval read is not an
// idle receipt, and an unavailable transcript must not replace cached history.
struct SessionRead {
    messages: Result<Vec<Value>, DriverError>,
    permissions: PendingList,
    forms: PendingList,
    questions: PendingList,
    directory: Option<String>,
}

async fn read_session(
    client: &Client,
    auth: &OpenCodeAuth,
    base: &str,
    snapshot: &SessionSnapshot,
) -> SessionRead {
    let requests = async {
        let directory = if session_directory(snapshot).is_none() {
            // A cold imported session has no snapshot cwd yet. Obtain the
            // exact native session's directory for legacy question/permission
            // routes (which are directory scoped), not the UI's current cwd.
            read(client, auth, format!("{base}/session/{}", encode_seg(&snapshot.key.conversation_id)))
                .await.and_then(|body| {
                    let row = unwrap_data(&body);
                    if row["id"].as_str() != Some(snapshot.key.conversation_id.as_str()) {
                        return None;
                    }
                    row["location"]["directory"].as_str().or_else(|| row["directory"].as_str())
                        .filter(|value| !value.is_empty()).map(str::to_owned)
                })
        } else {
            None
        };
        let requests = load_pending(client, auth, base, &snapshot.key.conversation_id,
            directory.as_deref().or_else(||session_directory(snapshot))).await;
        (requests, directory)
    };
    let (messages, ((permissions, forms, questions), directory)) = tokio::join!(
        load_transcript(client, auth, base, &snapshot.key),
        requests,
    );
    SessionRead { messages, permissions, forms, questions, directory }
}

fn project_session(
    snapshot: &mut SessionSnapshot,
    receipt: SessionRead,
    is_active: Option<bool>,
    require_transcript: bool,
) -> Result<bool, DriverError> {
    let SessionRead { messages, permissions, forms, questions, directory } = receipt;
    let retry = messages.is_err() || permissions.is_err() || forms.is_err() || questions.is_err();
    match messages {
        Ok(messages) => project_transcript(snapshot, &messages),
        Err(error) if require_transcript => return Err(error),
        Err(_) => {}
    }
    if let Some(directory) = directory {
        if !snapshot.native_ext.is_object() { snapshot.native_ext = json!({}); }
        snapshot.native_ext["directory"] = json!(directory);
    }
    replace_pending(snapshot, &["permission.asked", "permission.updated"], permissions);
    replace_pending(snapshot, &["form.created"], forms);
    replace_pending(snapshot, &["question.asked"], questions);
    if !snapshot.pending_approvals.is_empty() {
        snapshot.run_state.phase = RunPhase::WaitingApproval;
    } else if is_active == Some(true) {
        if snapshot.run_state.phase != RunPhase::Cancelling {
            snapshot.run_state.phase = RunPhase::Running;
        }
    } else if is_active == Some(false)
        && !matches!(snapshot.run_state.phase, RunPhase::Idle | RunPhase::Error)
    {
        let revision = snapshot.revision;
        crate::session_runtime::store::apply_delta_to_snapshot(
            snapshot,
            &SessionDelta::RunStateChanged { run_state: RunState::default() },
            revision,
            now_ms(),
        );
    } else if snapshot.run_state.phase == RunPhase::WaitingApproval {
        snapshot.run_state.phase = RunPhase::Running;
    }
    Ok(retry)
}

/// A single native receipt round on explicit resume, not a periodic status read.
pub(super) async fn resume_read(
    client: &Client,
    auth: &OpenCodeAuth,
    base: &str,
    snapshot: &mut SessionSnapshot,
) -> Result<(), DriverError> {
    let (receipt, active) = tokio::join!(
        read_session(client, auth, base, snapshot),
        read(client, auth, format!("{base}/session/active")),
    );
    let is_active = active.as_ref().and_then(|body| body["data"].as_object())
        .map(|sessions| sessions.contains_key(&snapshot.key.conversation_id));
    project_session(snapshot, receipt, is_active, true)?;
    Ok(())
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

type PendingList = Result<Option<Vec<ApprovalItem>>, DriverError>;

async fn load_pending(
    client: &Client,
    auth: &OpenCodeAuth,
    base: &str,
    session_id: &str,
    directory: Option<&str>,
) -> (PendingList, PendingList, PendingList) {
    let session = format!("{base}/session/{}", encode_seg(session_id));
    let permissions = async {
        let rows = read_list(client, auth, format!("{session}/permission")).await?;
        if rows.is_some() {
            return Ok(rows);
        }
        read_list(
            client,
            auth,
            legacy_location(format!("{base}/permission"), directory),
        )
        .await
    };
    let (permissions, forms, questions) = tokio::join!(
        permissions,
        read_list(client, auth, format!("{session}/form")),
        read_list(
            client,
            auth,
            legacy_location(format!("{base}/question"), directory)
        ),
    );
    (
        project_pending(permissions, session_id, "permission.asked"),
        project_pending(forms, session_id, "form.created"),
        project_pending(questions, session_id, "question.asked"),
    )
}

async fn read_list(
    client: &Client,
    auth: &OpenCodeAuth,
    url: String,
) -> Result<Option<Vec<Value>>, DriverError> {
    let (status, mut body) = OpenCodeDriver::request_json(
        client,
        Method::GET,
        url,
        auth,
        None,
        Duration::from_secs(10),
    )
    .await?;
    if matches!(
        status,
        StatusCode::NOT_FOUND | StatusCode::METHOD_NOT_ALLOWED
    ) {
        return Ok(None);
    }
    ensure_ok(status, &body, "read pending requests")?;
    match body {
        Value::Array(rows) => Ok(Some(rows)),
        _ => match body["data"].take() {
            Value::Array(rows) => Ok(Some(rows)),
            _ => Err(DriverError::internal(
                "OpenCode returned no pending request list",
            )),
        },
    }
}

fn project_pending(
    rows: Result<Option<Vec<Value>>, DriverError>,
    session_id: &str,
    kind: &str,
) -> PendingList {
    let Some(rows) = rows? else {
        return Ok(None);
    };
    let mut approvals = Vec::new();
    for row in rows {
        let Some(owner) = row["sessionID"]
            .as_str()
            .or_else(|| row["form"]["sessionID"].as_str())
        else {
            return Err(DriverError::internal(
                "OpenCode pending request has no session ID",
            ));
        };
        if owner == session_id {
            let approval = pending_approval(kind, &row).ok_or_else(|| {
                DriverError::internal("OpenCode returned an invalid pending request")
            })?;
            approvals.push(approval);
        }
    }
    Ok(Some(approvals))
}

fn replace_pending(snapshot: &mut SessionSnapshot, kinds: &[&str], pending: PendingList) {
    if let Ok(Some(approvals)) = pending {
        snapshot
            .pending_approvals
            .retain(|item| !kinds.contains(&item.kind.as_str()));
        snapshot.pending_approvals.extend(approvals);
    }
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
    let mut seen = std::collections::HashSet::new();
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
    // History owns message receipts; an existing native absolute usage
    // observation additionally covers title/background requests not in messages.
    if snapshot.native_ext["opencodeCumulativeUsage"] != true {
        snapshot.usage = projected.usage;
    } else {
        snapshot.usage.total_requests = projected.usage.total_requests;
        snapshot.usage.total_duration_ms = projected.usage.total_duration_ms;
    }
    snapshot.context_state.used_tokens = projected.context_state.used_tokens;
    snapshot.plans = projected.plans;
}
