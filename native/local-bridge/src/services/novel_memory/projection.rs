use super::model::*;
use std::fs::File;
use std::io::{BufRead, BufReader};
use std::path::Path;

/// Reconstruct validity at the requested story chapter without altering the ledger or the latest snapshot.
/// Keep future nodes so the compiler can still account for excluded items in its audit.
pub(super) fn project_story_snapshot(
    current: &MemorySnapshot,
    events_path: &Path,
    story_seq: u64,
) -> Result<MemorySnapshot, String> {
    // With no closed facts the current validity is sufficient; avoid a disk pass in this common case.
    let has_mutable_post_prose = !current.foreshadowing.is_empty()
        || !current.character_states.is_empty()
        || !current.cognitive_steps.is_empty();
    if (!current
        .nodes
        .values()
        .any(|n| matches!(n.validity, Validity::Superseded | Validity::Archived))
        && !has_mutable_post_prose)
        || !events_path.is_file()
    {
        return Ok(current.clone());
    }

    let file = File::open(events_path).map_err(|e| format!("failed to open events.jsonl: {e}"))?;
    let mut projected = MemorySnapshot::default();
    for (index, line) in BufReader::new(file).lines().enumerate() {
        let line =
            line.map_err(|e| format!("failed to read events.jsonl line {}: {e}", index + 1))?;
        if line.trim().is_empty() {
            continue;
        }
        let event = serde_json::from_str::<LedgerEvent>(&line)
            .map_err(|e| format!("corrupt events.jsonl line {}: {e}", index + 1))?;
        apply_event_for_story(&mut projected, &event, story_seq);
    }
    Ok(projected)
}

pub fn apply_event(snapshot: &mut MemorySnapshot, event: &LedgerEvent) {
    apply_event_for_story(snapshot, event, u64::MAX);
}

fn apply_event_for_story(snapshot: &mut MemorySnapshot, event: &LedgerEvent, story_seq: u64) {
    match event {
        LedgerEvent::CommitDelta {
            timestamp,
            story_seq: commit_seq,
            nodes,
            edges,
            resolved_node_ids,
            ..
        } => {
            // Preserve immutable history: mark superseded target nodes as Superseded without editing their content.
            for node in nodes {
                if node.story_seq <= story_seq {
                    if let Some(sup_id) = node.supersedes.as_deref() {
                        if let Some(old) = snapshot.nodes.get_mut(sup_id) {
                            old.validity = Validity::Superseded;
                            old.updated_at = timestamp.clone();
                        }
                    }
                }
                snapshot.nodes.insert(node.id.clone(), node.clone());
            }
            for edge in edges {
                snapshot.edges.insert(edge.id.clone(), edge.clone());
            }
            if *commit_seq <= story_seq {
                for res_id in resolved_node_ids {
                    if let Some(target) = snapshot.nodes.get_mut(res_id) {
                        target.validity = Validity::Archived;
                        target.updated_at = timestamp.clone();
                    }
                }
            }
        }
        LedgerEvent::MarkStale {
            timestamp,
            affected_node_ids,
            affected_edge_ids,
            ..
        } => {
            for id in affected_node_ids {
                if let Some(node) = snapshot.nodes.get_mut(id) {
                    node.validity = Validity::Stale;
                    node.updated_at = timestamp.clone();
                }
            }
            for id in affected_edge_ids {
                if let Some(edge) = snapshot.edges.get_mut(id) {
                    edge.validity = Validity::Stale;
                }
            }
        }
        LedgerEvent::StageAnchorCreated { anchor, .. } => {
            snapshot.anchors.push(anchor.clone());
        }
        LedgerEvent::UpsertForeshadowing {
            event_seq, thread, ..
        } => {
            if *event_seq <= story_seq {
                snapshot.foreshadowing.insert(thread.id.clone(), thread.clone());
            }
        }
        LedgerEvent::UpdateCharacterState {
            event_seq,
            state,
            cognitive_step,
            ..
        } => {
            if *event_seq <= story_seq {
                snapshot
                    .character_states
                    .insert(state.character_id.clone(), state.clone());
                if let Some(step) = cognitive_step {
                    if !snapshot.cognitive_steps.iter().any(|s| s.id == step.id) {
                        snapshot.cognitive_steps.push(step.clone());
                    }
                }
            }
        }
    }
    snapshot.event_count += 1;
}
