use super::model::{
    DeliveryMode, MAX_MAILBOX_PER_RECIPIENT, MailboxMessage, MailboxStatus, PendingWakeupBatch,
    TeamProviderCapabilities, WAKEUP_MAX_WAIT_MS, WAKEUP_QUIET_WINDOW_MS, WakeupNotice,
    clip_summary,
};
use std::collections::BTreeMap;
use std::sync::atomic::{AtomicU64, Ordering};

static MAILBOX_SEQ: AtomicU64 = AtomicU64::new(0);

fn next_message_id(now_ms: u64) -> String {
    let seq = MAILBOX_SEQ.fetch_add(1, Ordering::Relaxed);
    format!("tmsg-{now_ms}-{seq}")
}

#[derive(Debug, Clone)]
pub struct EnqueueResult {
    pub message: MailboxMessage,
    pub degraded_to_queue: bool,
}

/// Enqueue a durable message with capability-aware delivery fallback and per-recipient cap.
pub fn enqueue_message(
    mailbox: &mut Vec<MailboxMessage>,
    recipient_session_id: String,
    sender_session_id: String,
    requested_mode: DeliveryMode,
    recipient_caps: Option<&TeamProviderCapabilities>,
    body: String,
    from_subscription: bool,
    source_turn: Option<u32>,
    now_ms: u64,
) -> Result<EnqueueResult, String> {
    let active_for_recipient = mailbox
        .iter()
        .filter(|m| {
            m.recipient_session_id == recipient_session_id
                && matches!(
                    m.status,
                    MailboxStatus::Queued | MailboxStatus::Held | MailboxStatus::Dispatching | MailboxStatus::Uncertain
                )
        })
        .count();
    if active_for_recipient >= MAX_MAILBOX_PER_RECIPIENT {
        return Err(format!(
            "Mailbox full for recipient {recipient_session_id} (max {MAX_MAILBOX_PER_RECIPIENT})"
        ));
    }

    let effective_mode = match recipient_caps {
        Some(caps) => caps.resolve_delivery_mode(requested_mode).ok_or_else(|| {
            format!(
                "Recipient {recipient_session_id} does not support {:?} or fallback QUEUE delivery",
                requested_mode
            )
        })?,
        None => requested_mode,
    };
    let degraded_to_queue = effective_mode != requested_mode;

    let msg = MailboxMessage {
        message_id: next_message_id(now_ms),
        recipient_session_id,
        sender_session_id,
        requested_mode,
        effective_mode,
        body,
        status: MailboxStatus::Queued,
        from_subscription,
        source_turn,
        created_at_ms: now_ms,
        updated_at_ms: now_ms,
    };
    mailbox.push(msg.clone());
    Ok(EnqueueResult {
        message: msg,
        degraded_to_queue,
    })
}

/// Stop semantics: hold queued messages instead of dropping them.
pub fn hold_queued_for_recipient(
    mailbox: &mut [MailboxMessage],
    recipient_session_id: &str,
    now_ms: u64,
) -> usize {
    let mut held = 0usize;
    for msg in mailbox.iter_mut() {
        if msg.recipient_session_id == recipient_session_id && msg.status == MailboxStatus::Queued {
            msg.status = MailboxStatus::Held;
            msg.updated_at_ms = now_ms;
            held += 1;
        }
    }
    held
}

/// Reopen held messages for a recipient back into QUEUED state.
pub fn resume_held_for_recipient(
    mailbox: &mut [MailboxMessage],
    recipient_session_id: &str,
    now_ms: u64,
) -> usize {
    let mut resumed = 0usize;
    for msg in mailbox.iter_mut() {
        if msg.recipient_session_id == recipient_session_id && msg.status == MailboxStatus::Held {
            msg.status = MailboxStatus::Queued;
            msg.updated_at_ms = now_ms;
            resumed += 1;
        }
    }
    resumed
}

/// Record a native delivery already accepted by the existing caller. Never queue it again.
pub fn record_delivered(mailbox: &mut Vec<MailboxMessage>, recipient_session_id: String, sender_session_id: String, mode: DeliveryMode, body: String, source_turn: Option<u32>, now_ms: u64) -> EnqueueResult {
    let msg=MailboxMessage {message_id:next_message_id(now_ms),recipient_session_id,sender_session_id,requested_mode:mode,effective_mode:mode,body,status:MailboxStatus::Delivered,from_subscription:false,source_turn,created_at_ms:now_ms,updated_at_ms:now_ms};
    mailbox.push(msg.clone()); prune_delivered(mailbox); EnqueueResult{message:msg,degraded_to_queue:false}
}

/// Two-phase claim: marks the oldest QUEUED message for `recipient_session_id` as DISPATCHING.
pub fn claim_next_queued(
    mailbox: &mut [MailboxMessage],
    recipient_session_id: &str,
    now_ms: u64,
) -> Option<MailboxMessage> {
    if mailbox.iter().any(|m|m.recipient_session_id==recipient_session_id && m.status==MailboxStatus::Dispatching){return None;}
    let msg = mailbox.iter_mut().find(|m| {
        m.recipient_session_id == recipient_session_id && m.status == MailboxStatus::Queued
    })?;
    msg.status = MailboxStatus::Dispatching;
    msg.updated_at_ms = now_ms;
    Some(msg.clone())
}

/// Acknowledge actual native acceptance, or preserve an unknown receipt without replay.
pub fn resolve_dispatching(
    mailbox: &mut Vec<MailboxMessage>,
    message_id: &str,
    delivered: bool,
    now_ms: u64,
) -> Option<MailboxMessage> {
    let msg = mailbox.iter_mut().find(|m| m.message_id == message_id)?;
    if msg.status != MailboxStatus::Dispatching {
        return None;
    }
    msg.status = if delivered {
        MailboxStatus::Delivered
    } else {
        MailboxStatus::Uncertain
    };
    msg.updated_at_ms = now_ms;
    let out = msg.clone();
    prune_delivered(mailbox);
    Some(out)
}

fn prune_delivered(mailbox: &mut Vec<MailboxMessage>) {
    const MAX_RETAINED_TERMINAL: usize = 256;
    let terminal_count = mailbox
        .iter()
        .filter(|m| matches!(m.status, MailboxStatus::Delivered | MailboxStatus::Cancelled))
        .count();
    if terminal_count <= MAX_RETAINED_TERMINAL {
        return;
    }
    let mut to_drop = terminal_count - MAX_RETAINED_TERMINAL;
    mailbox.retain(|m| {
        if to_drop > 0 && matches!(m.status, MailboxStatus::Delivered | MailboxStatus::Cancelled) {
            to_drop -= 1;
            false
        } else {
            true
        }
    });
}

/// Terminal results and blocked requests are actionable immediately. Only low-priority
/// progress can wait for the quiet window or replace an older progress observation.
fn immediate_notice(notice: &WakeupNotice) -> bool {
    use super::model::TeamNodeStatus;
    notice.status.is_terminal() || matches!(notice.status, TeamNodeStatus::WaitingApproval | TeamNodeStatus::WaitingInput)
}

/// Buffer native notices durably until the recipient mailbox can accept them.
pub fn buffer_wakeup_notice(
    pending_wakeups: &mut BTreeMap<String, PendingWakeupBatch>,
    parent_session_id: String,
    notice: WakeupNotice,
    now_ms: u64,
) {
    pending_wakeups
        .entry(parent_session_id.clone())
        .and_modify(|batch| {
            batch.last_enqueued_ms = batch.last_enqueued_ms.max(now_ms);
            // A full mailbox must not collapse separate completed turns into the most recent
            // result. Only replace the same actionable observation or a low-priority status.
            if let Some(existing) = batch.notices.iter_mut().find(|n| {
                n.child_session_id == notice.child_session_id
                    && if immediate_notice(&notice) {
                        n.turns == notice.turns && n.status == notice.status
                    } else {
                        !immediate_notice(n)
                    }
            }) {
                *existing = notice.clone();
            } else {
                batch.notices.push(notice.clone());
            }
        })
        .or_insert_with(|| PendingWakeupBatch {
            parent_session_id,
            first_enqueued_ms: now_ms,
            last_enqueued_ms: now_ms,
            notices: vec![notice],
        });
}

/// Earliest instant the same batch is eligible for draining.
pub(super) fn wakeup_deadline_ms(batch: &PendingWakeupBatch) -> u64 {
    if batch.notices.iter().any(immediate_notice) {
        0
    } else {
        batch.last_enqueued_ms.saturating_add(WAKEUP_QUIET_WINDOW_MS)
            .min(batch.first_enqueued_ms.saturating_add(WAKEUP_MAX_WAIT_MS))
    }
}

/// Drain actionable batches immediately; low-priority-only batches wait 2s quiet / 10s max.
/// A ready batch becomes one durable mailbox message, never a direct success claim.
pub fn drain_ready_wakeup_batches(
    pending_wakeups: &mut BTreeMap<String, PendingWakeupBatch>,
    mailbox: &mut Vec<MailboxMessage>,
    parent_caps_lookup: impl Fn(&str) -> Option<TeamProviderCapabilities>,
    now_ms: u64,
    force_all: bool,
) -> Vec<MailboxMessage> {
    drain_wakeup_batches_filtered(pending_wakeups, mailbox, parent_caps_lookup, now_ms, force_all, None)
}

pub fn drain_wakeup_batches_filtered(
    pending_wakeups: &mut BTreeMap<String, PendingWakeupBatch>,
    mailbox: &mut Vec<MailboxMessage>,
    parent_caps_lookup: impl Fn(&str) -> Option<TeamProviderCapabilities>,
    now_ms: u64,
    force_all: bool,
    only_parents: Option<&[String]>,
) -> Vec<MailboxMessage> {
    let ready_parents: Vec<String> = pending_wakeups
        .iter()
        .filter(|(parent_id, batch)| {
            if let Some(filter) = only_parents {
                if !filter.iter().any(|p| p == *parent_id) {
                    return false;
                }
            }
            force_all || wakeup_deadline_ms(batch) <= now_ms
        })
        .map(|(k, _)| k.clone())
        .collect();

    let mut flushed = Vec::with_capacity(ready_parents.len());
    for parent_id in ready_parents {
        let Some(batch) = pending_wakeups.remove(&parent_id) else {
            continue;
        };
        if batch.notices.is_empty() {
            continue;
        }
        let body = format_wakeup_batch(&batch);
        let sender = if batch.notices.len() == 1 {
            batch.notices[0].child_session_id.clone()
        } else {
            "team-control-batch".to_owned()
        };
        let caps = parent_caps_lookup(&parent_id);
        let source_turn = (batch.notices.len() == 1).then(|| batch.notices[0].turns);
        match enqueue_message(
            mailbox,
            parent_id.clone(),
            sender,
            DeliveryMode::Queue,
            caps.as_ref(),
            body,
            true,
            source_turn,
            now_ms,
        ) {
            Ok(enqueued) => flushed.push(enqueued.message),
            Err(_) => {
                // Retain the batch so the next supervisor tick retries once mailbox space opens.
                pending_wakeups.insert(parent_id, batch);
            }
        }
    }
    flushed
}

pub fn format_wakeup_batch(batch: &PendingWakeupBatch) -> String {
    if batch.notices.len() == 1 {
        return format_single_notice(&batch.notices[0]);
    }
    let mut out = format!(
        "[Team Child Update] {} child agent updates in batch:\n",
        batch.notices.len()
    );
    for (idx, notice) in batch.notices.iter().enumerate() {
        if idx > 0 {
            out.push('\n');
        }
        out.push_str(&format_single_notice(notice));
    }
    out
}

fn format_single_notice(n: &WakeupNotice) -> String {
    let mut header = format!(
        "[Team Child Update] session={} title={} agent={} status={:?} turns={}",
        n.child_session_id, n.child_title, n.agent_label, n.status, n.turns
    );
    if n.read_only {
        header.push_str(" read_only=true");
    }
    if let Some(wt) = n.worktree_path.as_deref().filter(|s| !s.trim().is_empty()) {
        header.push_str(&format!(" worktree={wt}"));
    }
    if let Some(cp) = n.checkpoint_id.as_deref().filter(|s| !s.trim().is_empty()) {
        header.push_str(&format!(" checkpoint={cp}"));
    }
    let summary = clip_summary(&n.summary);
    if summary.is_empty() {
        header
    } else {
        format!("{header}\n{summary}")
    }
}
