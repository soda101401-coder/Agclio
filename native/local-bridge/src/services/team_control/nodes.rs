use super::*;

#[derive(Debug, Deserialize)]
#[serde(tag = "action", rename_all = "snake_case")]
pub(super) enum NodeAction {
    Upsert {
        session_id: String,
        root_session_id: String,
        parent_session_id: Option<String>,
        #[serde(default)]
        depth: u32,
        #[serde(default)]
        profile_id: String,
        #[serde(default)]
        agent_kind: String,
        #[serde(default)]
        model_id: String,
        #[serde(default)]
        title: String,
        #[serde(default = "default_running")]
        status: TeamNodeStatus,
        #[serde(default)]
        read_only: bool,
        worktree_path: Option<String>,
        #[serde(default)]
        binding_epoch: String,
        #[serde(default)]
        capabilities: TeamProviderCapabilities,
    },
    Phase {
        session_id: String,
        status: TeamNodeStatus,
        summary: Option<String>,
        triggered_by: Option<String>,
    },
    Heartbeat {
        session_id: String,
    },
    TurnFinished {
        session_id: String,
        status: TeamNodeStatus,
        #[serde(default)]
        summary: String,
        checkpoint_id: Option<String>,
        #[serde(default)]
        immediate_wake: bool,
        #[serde(default)]
        suppress_wakeup: bool,
    },
    CloseRoot {
        root_session_id: String,
    },
    Dismiss {
        session_id: String,
    },
}

fn default_running() -> TeamNodeStatus {
    TeamNodeStatus::Running
}

fn native_terminal(plane:&TeamControlPlane,node:&TeamNodeRecord)->Option<(String,TeamNodeStatus,String)> {
    use crate::session_runtime::types::{ProviderId,SessionKey};
    let owner=node.native_owner.as_ref()?;
    let runtime=plane.session_runtime()?;
    let key=SessionKey::validated(&owner.profile,owner.provider,&owner.conversation_id).ok()?;
    runtime.store().inspect_snapshot(&key,|snapshot|{
        let receipt=&snapshot.native_ext["teamTurnReceipt"];
        if receipt["runtimeId"].as_str()!=owner.runtime_id.as_deref(){return None}
        if owner.provider==ProviderId::Acp {if owner.execution_id.is_none()||receipt["executionId"].as_str()!=owner.execution_id.as_deref(){return None}}
        else {let observed=receipt["generation"].as_str().map(str::to_owned).or_else(||receipt["generation"].as_u64().map(|v|v.to_string()));if owner.generation.is_none()||observed!=owner.generation{return None}}
        let turn=receipt["turnId"].as_str().filter(|id|!id.is_empty())?.to_owned();
        let status=match receipt["status"].as_str()?{"COMPLETED"=>TeamNodeStatus::Completed,"FAILED"=>TeamNodeStatus::Failed,"CANCELLED"=>TeamNodeStatus::Cancelled,_=>return None};
        Some((turn,status,receipt["summary"].as_str().unwrap_or("").to_owned()))
    }).flatten()
}

fn codex_native_phase(plane:&TeamControlPlane,node:&TeamNodeRecord)->Option<TeamNodeStatus> {
    use crate::session_runtime::types::{ProviderId,SessionKey,RunPhase};
    let owner=node.native_owner.as_ref()?;
    if owner.provider!=ProviderId::Codex{return None}
    let runtime=plane.session_runtime()?;
    let key=SessionKey::validated(&owner.profile,owner.provider,&owner.conversation_id).ok()?;
    runtime.store().inspect_snapshot(&key,|snapshot|{
        let native=&snapshot.native_ext["codexOwner"];
        let generation=native["generation"].as_u64()?.to_string();
        if native["runtimeId"].as_str()!=owner.runtime_id.as_deref()||owner.generation.as_deref()!=Some(generation.as_str()){return None}
        let turn=snapshot.run_state.active_turn_id.as_deref()?;
        if node.last_native_turn_id.as_deref()==Some(turn){return None}
        match snapshot.run_state.phase {
            RunPhase::Running=>Some(TeamNodeStatus::Running),
            RunPhase::WaitingApproval=>Some(if snapshot.run_state.status_text.as_deref()==Some("waitingOnUserInput") {
                TeamNodeStatus::WaitingInput
            }else{TeamNodeStatus::WaitingApproval}),
            RunPhase::Cancelling=>Some(TeamNodeStatus::CancelRequested),
            _=>None,
        }
    }).flatten()
}

pub(super) fn reconcile_native_turns(plane:&TeamControlPlane){
    let nodes={let guard=plane.inner.lock().unwrap_or_else(|e|e.into_inner());guard.state.nodes.values().filter(|n|n.parent_session_id.is_some()&&n.native_owner.is_some()&&(!n.status.is_terminal()||n.status==TeamNodeStatus::Interrupted)).cloned().collect::<Vec<_>>()};
    for node in nodes {
        if let Some((turn,status,summary))=native_terminal(plane,&node) {
            if node.last_native_turn_id.as_deref()!=Some(turn.as_str()) {
                let _=apply_node_action(plane,NodeAction::TurnFinished{session_id:node.session_id,status,summary,checkpoint_id:None,immediate_wake:false,suppress_wakeup:node.status==TeamNodeStatus::Interrupted});
                continue;
            }
        }
        // A resumed Codex thread has no whole-turn Android observer. Its native
        // run signal is already authoritative: project only actual active phases.
        if !node.status.is_terminal() {
            if let Some(status)=codex_native_phase(plane,&node).filter(|status|*status!=node.status) {
                let _=apply_node_action(plane,NodeAction::Phase{session_id:node.session_id,status,summary:None,triggered_by:None});
            }
        }
    }
}

pub(super) async fn handle_nodes(
    State(plane): State<TeamControlPlane>,
    Json(req): Json<NodeAction>,
) -> Response {
    match tokio::task::spawn_blocking(move||apply_node_action(&plane,req)).await {Ok(response)=>response,Err(_)=>err_json(StatusCode::SERVICE_UNAVAILABLE,"Team lifecycle unavailable")}
}

fn apply_node_action(plane:&TeamControlPlane,req:NodeAction)->Response {
    let ts=now_ms();
    let _save=plane.save_lock.lock().unwrap_or_else(|e|e.into_inner());
    let mut guard=plane.inner.lock().unwrap_or_else(|e|e.into_inner());
    let inner=&mut *guard;
    let before=inner.state.clone();
    match req {
        NodeAction::Upsert {
            session_id,
            root_session_id,
            parent_session_id,
            depth,
            profile_id,
            agent_kind,
            model_id,
            title,
            status,
            read_only,
            worktree_path,
            binding_epoch,
            capabilities,
        } => {
            if session_id.trim().is_empty() || root_session_id.trim().is_empty() {
                return err_json(
                    StatusCode::BAD_REQUEST,
                    "session_id and root_session_id are required",
                );
            }
            let existing = inner.state.nodes.get(&session_id).cloned();
            if existing.as_ref().is_some_and(|n|n.native_owner.is_some()){return err_json(StatusCode::CONFLICT,"Native Team node uses authoritative admission")}
            let record = TeamNodeRecord {
                session_id: session_id.clone(),
                root_session_id: root_session_id.clone(),
                parent_session_id: parent_session_id.or_else(|| existing.as_ref().and_then(|e| e.parent_session_id.clone())),
                depth,
                profile_id,
                agent_kind,
                model_id,
                title,
                status,
                turn_count: existing.as_ref().map(|e| e.turn_count).unwrap_or(0),
                read_only,
                worktree_path: worktree_path.or_else(|| existing.as_ref().and_then(|n| n.worktree_path.clone())),
                binding_epoch,
                native_owner: existing.as_ref().and_then(|n|n.native_owner.clone()),
                last_native_turn_id: existing.as_ref().and_then(|n|n.last_native_turn_id.clone()),
                last_summary: existing.as_ref().map(|e| e.last_summary.clone()).unwrap_or_default(),
                error: existing.as_ref().and_then(|e| e.error.clone()),
                error_code: existing.as_ref().and_then(|e| e.error_code.clone()),
                capabilities,
                checkpoints: existing.as_ref().map(|e| e.checkpoints.clone()).unwrap_or_default(),
                last_triggered_by: existing.as_ref().and_then(|e| e.last_triggered_by.clone()),
                last_heartbeat_ms: ts,
                created_at_ms: existing.as_ref().map(|e| e.created_at_ms).unwrap_or(ts),
                updated_at_ms: ts,
            };
            inner.state.nodes.insert(session_id.clone(), record.clone());
            inner.mark_dirty();
            let ev = inner.events.emit(
                "node_upserted",
                Some(root_session_id),
                serde_json::to_value(&record).unwrap_or(Value::Null),
                ts,
                Some(&plane.ws_hub),
            );
            ok_json(json!({
                "epoch": ev.epoch,
                "seq": ev.seq,
                "node": record,
            }))
        }

        NodeAction::Phase {
            session_id,
            status,
            summary,
            triggered_by,
        } => {
            let Some(node) = inner.state.nodes.get_mut(&session_id) else {
                return err_json(StatusCode::NOT_FOUND, format!("Session not found: {session_id}"));
            };
            if node.native_owner.is_some(){
                if node.status.is_terminal(){return err_json(StatusCode::CONFLICT,"Native Team node already settled")}
                if status.is_terminal()&&status!=TeamNodeStatus::Interrupted{return err_json(StatusCode::CONFLICT,"Native terminal requires correlated receipt")}
                // A delayed native running/approval observation does not retract an accepted cancel.
                if node.status == TeamNodeStatus::CancelRequested && status != TeamNodeStatus::Interrupted {
                    return ok_json(json!({"node":node}));
                }
            }
            node.status = status;
            if let Some(s) = summary {
                node.last_summary = clip_summary(&s);
            }
            if triggered_by.is_some() {
                node.last_triggered_by = triggered_by;
            }
            node.last_heartbeat_ms = ts;
            node.updated_at_ms = ts;
            let updated = node.clone();
            if plane.persist_locked_mutation(inner,before,ts).is_err(){return err_json(StatusCode::SERVICE_UNAVAILABLE,"Team phase could not be committed")}
            let ev = inner.events.emit(
                "node_phase_changed",
                Some(updated.root_session_id.clone()),
                serde_json::to_value(&updated).unwrap_or(Value::Null),
                ts,
                Some(&plane.ws_hub),
            );
            ok_json(json!({
                "epoch": ev.epoch,
                "seq": ev.seq,
                "node": updated,
            }))
        }

        NodeAction::Heartbeat { session_id } => {
            let Some(node) = inner.state.nodes.get_mut(&session_id) else {
                return err_json(StatusCode::NOT_FOUND, format!("Session not found: {session_id}"));
            };
            node.last_heartbeat_ms = ts;
            node.updated_at_ms = ts;
            ok_json(json!({
                "session_id": session_id,
                "last_heartbeat_ms": ts,
            }))
        }

        NodeAction::TurnFinished {
            session_id,
            status,
            summary,
            checkpoint_id,
            immediate_wake,
            suppress_wakeup,
        } => {
            let Some(existing) = inner.state.nodes.get(&session_id).cloned() else {
                return err_json(StatusCode::NOT_FOUND, format!("Session not found: {session_id}"));
            };

            let (status,summary,native_turn)=if existing.native_owner.is_some(){
                let Some((turn,actual,actual_summary))=native_terminal(plane,&existing) else {return err_json(StatusCode::CONFLICT,"Native Team terminal is not confirmed");};
                // The event-driven Rust reconciler and the original host observer may see
                // the same native turn. Return the committed row; never enqueue it twice.
                if existing.last_native_turn_id.as_deref()==Some(turn.as_str()) {
                    return ok_json(json!({"node":existing,"already_observed":true}));
                }
                (actual,actual_summary,Some(turn))
            }else{(status,summary,None)};
            let waiting_summary = graph::compute_waiting_on(
                &session_id,
                &inner.state.nodes,
                &inner.state.subscriptions,
                &inner.state.mailbox,
            );

            // If child reports COMPLETED while still waiting on active descendants/subscriptions,
            // keep it IDLE rather than prematurely waking its parent.
            let effective_status = if status == TeamNodeStatus::Completed && existing.status!=TeamNodeStatus::Interrupted && waiting_summary.total_waiting_on > 0 {
                TeamNodeStatus::Idle
            } else {
                status
            };

            let clipped = clip_summary(&summary);
            let updated = {
                let node = inner.state.nodes.get_mut(&session_id).unwrap();
                node.turn_count = node.turn_count.saturating_add(1);
                if let Some(turn)=native_turn.as_ref(){node.last_native_turn_id=Some(turn.clone());}
                node.status = effective_status;
                if !clipped.is_empty() {
                    node.last_summary = clipped.clone();
                }
                node.last_heartbeat_ms = ts;
                node.updated_at_ms = ts;
                node.clone()
            };

            // Determine wake targets: parent (if settled/terminal) + any explicit subscribers,
            // applying loop suppression.
            let mut wake_targets: Vec<String> = Vec::new();
            if effective_status.is_terminal() && !suppress_wakeup && existing.status!=TeamNodeStatus::Interrupted {
                if let Some(parent_id) = updated.parent_session_id.as_ref() {
                    if !graph::should_suppress_completion_notice(&updated, parent_id) {
                        wake_targets.push(parent_id.clone());
                    }
                }
                for sub in &mut inner.state.subscriptions {
                    if sub.target_session_id == session_id
                        && sub.last_notified_turn < updated.turn_count
                        && !wake_targets.contains(&sub.subscriber_session_id)
                        && !graph::should_suppress_completion_notice(
                            &updated,
                            &sub.subscriber_session_id,
                        )
                    {
                        sub.last_notified_turn = updated.turn_count;
                        wake_targets.push(sub.subscriber_session_id.clone());
                    }
                }
            }

            let agent_label = if updated.model_id.trim().is_empty() {
                updated.agent_kind.clone()
            } else {
                format!("{}/{}", updated.agent_kind, updated.model_id)
            };

            let mut buffered_for = Vec::new();
            let mut flushed_messages = Vec::new();
            for target_parent in wake_targets {
                let notice = WakeupNotice {
                    child_session_id: updated.session_id.clone(),
                    child_title: if updated.title.trim().is_empty() {
                        updated.profile_id.clone()
                    } else {
                        updated.title.clone()
                    },
                    agent_label: agent_label.clone(),
                    status: effective_status,
                    turns: updated.turn_count,
                    read_only: updated.read_only,
                    worktree_path: updated.worktree_path.clone(),
                    checkpoint_id: checkpoint_id.clone(),
                    summary: clipped.clone(),
                    completed_at_ms: ts,
                };
                mailbox::buffer_wakeup_notice(
                    &mut inner.state.pending_wakeups,
                    target_parent.clone(),
                    notice,
                    ts,
                );
                buffered_for.push(target_parent);
            }

            if !buffered_for.is_empty() {
                let nodes_ref = &inner.state.nodes;
                flushed_messages = mailbox::drain_wakeup_batches_filtered(
                    &mut inner.state.pending_wakeups,
                    &mut inner.state.mailbox,
                    |pid| nodes_ref.get(pid).map(|n| n.capabilities.clone()),
                    ts,
                    immediate_wake,
                    Some(&buffered_for),
                );
            }
            if native_turn.is_some()&&effective_status.is_terminal(){
                for attempt in inner.state.attempts.values_mut().filter(|a|a.epoch==updated.binding_epoch&&a.owner.as_ref().is_some_and(|o|super::admission::node_id(o,&a.epoch)==updated.session_id)){
                    attempt.state=match effective_status {TeamNodeStatus::Completed=>"completed",TeamNodeStatus::Cancelled=>"cancelled",TeamNodeStatus::Failed=>"failed",_=>"uncertain"}.to_owned();attempt.observed_at_ms=ts;
                }
            }
            if plane.persist_locked_mutation(inner,before,ts).is_err(){return err_json(StatusCode::SERVICE_UNAVAILABLE,"Native Team terminal could not be committed")}
            if !flushed_messages.is_empty(){TeamControlPlane::emit_flushed_wakeups(inner,&flushed_messages,ts,&plane.ws_hub);}
            let ev = inner.events.emit(
                "node_turn_finished",
                Some(existing.root_session_id),
                json!({
                    "node": updated,
                    "buffered_wake_targets": buffered_for,
                    "flushed_messages": flushed_messages,
                }),
                ts,
                Some(&plane.ws_hub),
            );
            ok_json(json!({
                "epoch": ev.epoch,
                "seq": ev.seq,
                "node": updated,
                "buffered_wake_targets": buffered_for,
                "flushed_messages": flushed_messages,
            }))
        }

        NodeAction::CloseRoot { root_session_id } => {
            let mut closed = 0usize;
            let mut root_sessions = std::collections::HashSet::new();
            root_sessions.insert(root_session_id.clone());
            for node in inner.state.nodes.values_mut() {
                if node.root_session_id == root_session_id {
                    root_sessions.insert(node.session_id.clone());
                    if node.status.is_active() {
                        node.status = if node.native_owner.is_some(){TeamNodeStatus::Interrupted}else{TeamNodeStatus::Cancelled};
                        node.updated_at_ms = ts;
                        closed += 1;
                    }
                }
            }
            // Purge subscriptions, buffered wakeups, and undelivered mail for the closed root so
            // tick_supervisor never flushes stale wakes after a team closes.
            inner.state.subscriptions.retain(|s| {
                !root_sessions.contains(&s.subscriber_session_id)
                    && !root_sessions.contains(&s.target_session_id)
            });
            inner.state.pending_wakeups.retain(|parent_id, batch| {
                if root_sessions.contains(parent_id) {
                    return false;
                }
                batch.notices.retain(|n| !root_sessions.contains(&n.child_session_id));
                !batch.notices.is_empty()
            });
            for msg in &mut inner.state.mailbox {
                if (root_sessions.contains(&msg.recipient_session_id)
                    || root_sessions.contains(&msg.sender_session_id))
                    && matches!(
                        msg.status,
                        MailboxStatus::Queued | MailboxStatus::Held | MailboxStatus::Dispatching
                    )
                {
                    msg.status = if msg.status==MailboxStatus::Dispatching {MailboxStatus::Uncertain} else {MailboxStatus::Cancelled};
                    msg.updated_at_ms = ts;
                }
            }
            for attempt in inner.state.attempts.values_mut().filter(|a|a.root==root_session_id&&matches!(a.state.as_str(),"reserved"|"prepared")){attempt.state="uncertain".into();attempt.observed_at_ms=ts;}
            if plane.persist_locked_mutation(inner,before,ts).is_err(){return err_json(StatusCode::SERVICE_UNAVAILABLE,"Team root closure could not be committed")}
            let ev = inner.events.emit(
                "root_closed",
                Some(root_session_id.clone()),
                json!({ "root_session_id": root_session_id, "closed_nodes": closed }),
                ts,
                Some(&plane.ws_hub),
            );
            ok_json(json!({
                "epoch": ev.epoch,
                "seq": ev.seq,
                "closed_nodes": closed,
            }))
        }

        NodeAction::Dismiss { session_id } => {
            let Some(removed) = inner.state.nodes.remove(&session_id) else {
                return err_json(StatusCode::NOT_FOUND, format!("Session not found: {session_id}"));
            };
            inner.state.subscriptions.retain(|s| {
                s.subscriber_session_id != session_id && s.target_session_id != session_id
            });
            inner.state.pending_wakeups.remove(&session_id);
            for batch in inner.state.pending_wakeups.values_mut() {
                batch.notices.retain(|n| n.child_session_id != session_id);
            }
            inner.state.pending_wakeups.retain(|_, batch| !batch.notices.is_empty());
            inner.state.mailbox.retain(|m| {
                m.recipient_session_id != session_id && m.sender_session_id != session_id
            });
            inner.mark_dirty();
            let ev = inner.events.emit(
                "node_dismissed",
                Some(removed.root_session_id),
                json!({ "session_id": session_id }),
                ts,
                Some(&plane.ws_hub),
            );
            ok_json(json!({
                "epoch": ev.epoch,
                "seq": ev.seq,
                "dismissed": true,
            }))
        }
    }
}
