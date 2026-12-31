//! Task-level execution diagnostics and repeat-edit loop detection for `video_studio`.
//!
//! Inspired by `agent-vscreen/TaskLog.kt` and `android-headless-vd-automation/farm/events.py`:
//! Analyzes recent immutable `EditPlan` transitions along the true parent lineage of
//! `active_version` to detect when the agent is repeatedly tweaking the same segment without
//! reducing warnings, returning structured edit history and a concrete pivot recommendation
//! (swap shot or `undo`).

use super::*;
use std::collections::{BTreeMap, BTreeSet};

/// Walks backwards from `record.active_version` via `record.parent(v)` (up to `max_len` nodes)
/// and returns plans in chronological ancestor -> active order.
fn active_lineage(record: &SessionRecord, max_len: usize) -> Vec<&EditPlan> {
    let mut chain = Vec::new();
    let mut visited = BTreeSet::new();
    let mut cursor = Some(record.active_version);
    while let Some(ver) = cursor {
        if chain.len() >= max_len || !visited.insert(ver) {
            break;
        }
        let Some(plan) = record.plan(ver) else {
            break;
        };
        chain.push(plan);
        cursor = record.parent(ver);
    }
    chain.reverse();
    chain
}

/// Analyzes the trailing ancestor lineage of `record` (up to the last 5 transitions)
/// and produces a compact diagnostic report for `video_plan` / `get_edit_brief`.
pub(super) fn summarize_session_diagnostics(record: &SessionRecord) -> Value {
    let total_versions = record.versions.len();
    let lineage = active_lineage(record, 6);
    if lineage.len() <= 1 {
        return json!({
            "totalVersions": total_versions,
            "activeVersion": record.active_version,
            "recentTransitions": [],
        });
    }

    let mut transitions = Vec::new();
    let mut segment_streaks: BTreeMap<usize, usize> = BTreeMap::new();
    let mut stalled_steps = 0usize;

    for pair in lineage.windows(2) {
        let prev = pair[0];
        let next = pair[1];
        let diff = compute_plan_diff(Some(prev), next);
        let changed_segs: Vec<usize> = diff["changedSegmentIndices"]
            .as_array()
            .map(|arr| {
                arr.iter()
                    .filter_map(|v| v.as_u64().map(|n| n as usize))
                    .collect()
            })
            .unwrap_or_default();
        let prev_warnings = prev.stats.warnings.len();
        let next_warnings = next.stats.warnings.len();
        if !changed_segs.is_empty() && next_warnings >= prev_warnings && next_warnings > 0 {
            stalled_steps += 1;
        } else {
            stalled_steps = 0;
        }

        // Update consecutive edit streak per segment.
        let active_set: BTreeSet<usize> = changed_segs.iter().copied().collect();
        segment_streaks.retain(|idx, _| active_set.contains(idx));
        for idx in active_set {
            *segment_streaks.entry(idx).or_insert(0) += 1;
        }

        transitions.push(json!({
            "fromVersion": prev.version,
            "toVersion": next.version,
            "scope": diff["recommendedInspectScope"],
            "changedSegmentIndices": changed_segs,
            "warningCount": next_warnings,
            "changes": diff["changes"],
        }));
    }

    let mut out = json!({
        "totalVersions": total_versions,
        "activeVersion": record.active_version,
        "recentTransitions": transitions,
    });

    if let Some((&hot_seg, &streak)) = segment_streaks
        .iter()
        .max_by_key(|(_, count)| *count)
    {
        let latest_warnings = lineage
            .last()
            .map(|p| p.stats.warnings.len())
            .unwrap_or(0);
        if streak >= 3 || (streak >= 2 && stalled_steps >= 2 && latest_warnings > 0) {
            let safe_rollback = lineage
                .len()
                .checked_sub(streak + 1)
                .and_then(|i| lineage.get(i))
                .map(|p| p.version)
                .unwrap_or(1);
            out["loopWarning"] = json!({
                "segmentIndex": hot_seg,
                "consecutiveEdits": streak,
                "stalledWarningCount": latest_warnings,
                "suggestedUndoVersion": safe_rollback,
                "recommendation": format!(
                    "镜头 #{hot_seg} 已连续修改 {streak} 次且当前仍有 {latest_warnings} 条警告；建议直接更换候选镜头，或调用 video_session(action=\"select_version\", version={safe_rollback}) / undo 回退，避免继续微调空转。"
                ),
            });
        }
    }

    out
}

#[cfg(test)]
mod tests {
    use super::*;
    use agclio_video_plan::{build_plan, CropRect, EditRequest, Transcript};

    fn dummy_plan(version: u32, left: f32, warnings: Vec<String>) -> EditPlan {
        let probe = MediaProbe {
            duration_ms: 6_000,
            width: 1080,
            height: 1920,
            fps: 30.0,
            has_audio: true,
            is_hdr: false,
            rotation_degrees: 0,
            file_name: "loop.mp4".into(),
            content_uri: None,
            file_size_bytes: None,
            content_hash: None,
        };
        let mut plan = build_plan(
            "vp_diag",
            version,
            &probe,
            &Transcript::default(),
            &EditRequest::default(),
        );
        if let Some(seg) = plan.kept_segments.first_mut() {
            seg.crop_rect = Some(CropRect {
                left,
                top: 0.0,
                right: 1.0,
                bottom: 1.0,
            });
        }
        plan.stats.warnings = warnings;
        plan
    }

    #[test]
    fn detects_consecutive_segment_edit_loop_with_stalled_warnings() {
        let v1 = dummy_plan(1, 0.0, vec!["主体贴边".into()]);
        let v2 = dummy_plan(2, 0.05, vec!["主体贴边".into()]);
        let v3 = dummy_plan(3, 0.08, vec!["主体贴边".into()]);
        let record = SessionRecord {
            plan_id: "vp_diag".into(),
            title: None,
            probe: v1.probe.clone(),
            assets: vec![],
            transcript: Transcript::default(),
            asset_transcripts: BTreeMap::new(),
            active_version: 3,
            requests: vec![],
            versions: vec![v1, v2, v3],
            parent_versions: vec![None, Some(1), Some(2)],
            redo_versions: vec![],
            shot_cards: vec![],
            shot_sheet: None,
            contact_sheets: vec![],
            updated_at_ms: 0,
        };
        let diag = summarize_session_diagnostics(&record);
        assert_eq!(diag["loopWarning"]["segmentIndex"], 0);
        assert_eq!(diag["loopWarning"]["consecutiveEdits"], 2);
        assert_eq!(diag["loopWarning"]["suggestedUndoVersion"], 1);
    }

    #[test]
    fn undo_branch_does_not_count_discarded_sibling_as_consecutive_loop() {
        let v1 = dummy_plan(1, 0.0, vec!["主体贴边".into()]);
        let v2 = dummy_plan(2, 0.05, vec!["主体贴边".into()]);
        // User undid back to v1 and branched v3 directly from v1 (v2 is discarded).
        let v3 = dummy_plan(3, 0.12, vec!["主体贴边".into()]);
        let record = SessionRecord {
            plan_id: "vp_branch".into(),
            title: None,
            probe: v1.probe.clone(),
            assets: vec![],
            transcript: Transcript::default(),
            asset_transcripts: BTreeMap::new(),
            active_version: 3,
            requests: vec![],
            versions: vec![v1, v2, v3],
            parent_versions: vec![None, Some(1), Some(1)],
            redo_versions: vec![],
            shot_cards: vec![],
            shot_sheet: None,
            contact_sheets: vec![],
            updated_at_ms: 0,
        };
        let diag = summarize_session_diagnostics(&record);
        assert!(diag.get("loopWarning").is_none());
        let transitions = diag["recentTransitions"].as_array().unwrap();
        assert_eq!(transitions.len(), 1);
        assert_eq!(transitions[0]["fromVersion"], 1);
        assert_eq!(transitions[0]["toVersion"], 3);
    }
}
