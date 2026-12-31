use super::*;
use agclio_video_plan::KeptSegment;
use std::collections::BTreeSet;

fn segment_visual_differs(a: &KeptSegment, b: &KeptSegment) -> bool {
    a.asset_id != b.asset_id
        || a.src_start_ms != b.src_start_ms
        || a.src_end_ms != b.src_end_ms
        || a.out_start_ms != b.out_start_ms
        || a.out_end_ms != b.out_end_ms
        || (a.scale - b.scale).abs() > 1e-4
        || (a.focus_x - b.focus_x).abs() > 1e-4
        || (a.focus_y - b.focus_y).abs() > 1e-4
        || (a.speed - b.speed).abs() > 1e-4
        || a.speed_changes != b.speed_changes
        || a.rotation_degrees != b.rotation_degrees
        || a.flip_horizontal != b.flip_horizontal
        || a.flip_vertical != b.flip_vertical
        || a.color_grade != b.color_grade
        || a.transition_in != b.transition_in
        || a.transition_out != b.transition_out
        || a.crop_rect != b.crop_rect
        || a.crop_fit_mode != b.crop_fit_mode
        || a.mask != b.mask
        || a.effects != b.effects
        || a.keyframes != b.keyframes
}

fn segment_audio_differs(a: &KeptSegment, b: &KeptSegment) -> bool {
    (a.volume - b.volume).abs() > 1e-4
        || a.muted != b.muted
        || a.audio_detached != b.audio_detached
        || a.audio_fade_ms != b.audio_fade_ms
}

fn recommended_times_for_segments(plan: &EditPlan, changed: &[usize]) -> Vec<u64> {
    let mut times = BTreeSet::new();
    let total = plan.kept_segments.len();
    for &idx in changed.iter().take(4) {
        let Some(seg) = plan.kept_segments.get(idx) else {
            continue;
        };
        if seg.out_end_ms <= seg.out_start_ms {
            continue;
        }
        let mid = seg.out_start_ms + (seg.out_end_ms - seg.out_start_ms) / 2;
        times.insert(mid);
        if idx > 0 {
            times.insert(seg.out_start_ms.saturating_add(40).min(mid));
        }
        if idx + 1 < total {
            times.insert(seg.out_end_ms.saturating_sub(40).max(mid));
        }
    }
    times.into_iter().take(8).collect()
}

fn recommended_times_for_captions(prev: Option<&EditPlan>, next: &EditPlan) -> Vec<u64> {
    let mut times = BTreeSet::new();
    if let Some(p) = prev {
        for (i, cap) in next.captions.iter().enumerate() {
            if p.captions.get(i) != Some(cap) && cap.out_end_ms > cap.out_start_ms {
                times.insert(cap.out_start_ms + (cap.out_end_ms - cap.out_start_ms) / 2);
                if times.len() >= 4 {
                    break;
                }
            }
        }
    }
    if times.is_empty() && !next.captions.is_empty() {
        let pick = [0, next.captions.len() / 2, next.captions.len() - 1];
        for idx in pick {
            let cap = &next.captions[idx];
            if cap.out_end_ms > cap.out_start_ms {
                times.insert(cap.out_start_ms + (cap.out_end_ms - cap.out_start_ms) / 2);
            }
        }
    }
    times.into_iter().take(4).collect()
}

pub(super) fn compute_plan_diff(prev: Option<&EditPlan>, next: &EditPlan) -> Value {
    let mut changes: Vec<String> = Vec::new();
    let mut changed_segment_indices: Vec<usize> = Vec::new();
    let mut layout_or_global_visual_changed = prev.is_none();
    let mut captions_changed = false;
    let mut audio_changed = false;

    let (from_version, prev_dur) = if let Some(p) = prev {
        if p.canvas_layout != next.canvas_layout {
            layout_or_global_visual_changed = true;
            changes.push(format!(
                "画面版式 {:?} → {:?}",
                p.canvas_layout, next.canvas_layout
            ));
        }
        if p.reference_audio != next.reference_audio {
            audio_changed = true;
            changes.push(
                if next.reference_audio {
                    "开启参考原声"
                } else {
                    "关闭参考原声"
                }
                .to_owned(),
            );
        }
        if p.kept_segments
            .iter()
            .zip(&next.kept_segments)
            .any(|(a, b)| a.crop_rect != b.crop_rect || a.keyframes != b.keyframes)
        {
            changes.push("更新镜头构图或关键帧".to_owned());
        }
        if p.style != next.style {
            changes.push(format!("节奏 {:?} → {:?}", p.style, next.style));
        }
        if p.aspect_ratio != next.aspect_ratio {
            layout_or_global_visual_changed = true;
            changes.push(format!(
                "画幅 {:?} → {:?}",
                p.aspect_ratio, next.aspect_ratio
            ));
        }
        if p.caption_preset != next.caption_preset {
            captions_changed = true;
            changes.push(format!(
                "字幕 {:?} → {:?}",
                p.caption_preset, next.caption_preset
            ));
        }
        if p.caption_font_id != next.caption_font_id {
            captions_changed = true;
            let label = next.caption_font_id.as_deref().unwrap_or("系统默认");
            changes.push(format!("字幕字体 → {label}"));
        }
        if p.caption_style != next.caption_style {
            captions_changed = true;
            changes.push("更新字幕描边与底色样式".to_owned());
        }
        if p.captions != next.captions || p.show_bilingual_captions != next.show_bilingual_captions
        {
            captions_changed = true;
        }
        let added_cuts = next.stats.manual_cuts.saturating_sub(p.stats.manual_cuts);
        let restored = p.stats.manual_cuts.saturating_sub(next.stats.manual_cuts);
        if added_cuts > 0 {
            changes.push(format!("新增手动删词 {added_cuts} 个"));
        }
        if restored > 0 {
            changes.push(format!("恢复删词 {restored} 个"));
        }
        if p.stats.manual_range_cuts != next.stats.manual_range_cuts {
            changes.push(format!(
                "时间范围剪切 {} → {}",
                p.stats.manual_range_cuts, next.stats.manual_range_cuts
            ));
        }
        if p.stats.filler_cuts != next.stats.filler_cuts {
            changes.push(format!(
                "口癖删除 {} → {}",
                p.stats.filler_cuts, next.stats.filler_cuts
            ));
        }
        if p.stats.retake_cuts != next.stats.retake_cuts {
            changes.push(format!(
                "重录删除 {} → {}",
                p.stats.retake_cuts, next.stats.retake_cuts
            ));
        }
        if p.stats.pause_cuts != next.stats.pause_cuts {
            changes.push(format!(
                "停顿压缩 {} → {}",
                p.stats.pause_cuts, next.stats.pause_cuts
            ));
        }
        if p.kept_segments.len() != next.kept_segments.len() {
            changes.push(format!(
                "主轨片段 {} → {}",
                p.kept_segments.len(),
                next.kept_segments.len()
            ));
        }
        if p.audio_tracks != next.audio_tracks
            || p.ducking != next.ducking
            || p.voice_denoise != next.voice_denoise
            || (p.voice_denoise_strength - next.voice_denoise_strength).abs() > 1e-4
            || (p.target_lufs - next.target_lufs).abs() > 1e-3
        {
            audio_changed = true;
        }
        if p.audio_tracks.len() != next.audio_tracks.len() {
            changes.push(format!(
                "独立音轨 {} → {}",
                p.audio_tracks.len(),
                next.audio_tracks.len()
            ));
        }
        if p.overlays != next.overlays || p.pip_tracks != next.pip_tracks {
            layout_or_global_visual_changed = true;
        }
        if p.overlays.len() != next.overlays.len() {
            changes.push(format!(
                "花字贴片 {} → {}",
                p.overlays.len(),
                next.overlays.len()
            ));
        }

        for (i, seg) in next.kept_segments.iter().enumerate() {
            match p.kept_segments.get(i) {
                None => {
                    changed_segment_indices.push(i);
                    audio_changed = true;
                }
                Some(old) => {
                    if segment_visual_differs(old, seg) {
                        changed_segment_indices.push(i);
                    }
                    if segment_audio_differs(old, seg) {
                        audio_changed = true;
                    }
                }
            }
        }
        if p.kept_segments.len() > next.kept_segments.len() {
            if let Some(last_idx) = next.kept_segments.len().checked_sub(1) {
                if !changed_segment_indices.contains(&last_idx) {
                    changed_segment_indices.push(last_idx);
                }
            }
            audio_changed = true;
        }

        (p.version, p.stats.output_duration_ms)
    } else {
        (0, next.stats.source_duration_ms)
    };

    let delta_ms = next.stats.output_duration_ms as i64 - prev_dur as i64;
    if changes.is_empty() && delta_ms != 0 {
        changes.push(format!("成片时长变化 {:+.2}s", delta_ms as f64 / 1000.0));
    }

    let recommended_inspect_scope = if layout_or_global_visual_changed {
        "full_layout"
    } else if !changed_segment_indices.is_empty() {
        "changed_segments"
    } else if captions_changed {
        "captions_only"
    } else {
        "none"
    };
    let visual_review_needed = recommended_inspect_scope != "none";
    let audio_review_needed = audio_changed || !changed_segment_indices.is_empty();
    let recommended_times_ms = match recommended_inspect_scope {
        "changed_segments" => recommended_times_for_segments(next, &changed_segment_indices),
        "captions_only" => recommended_times_for_captions(prev, next),
        _ => Vec::new(),
    };

    json!({
        "fromVersion": from_version,
        "toVersion": next.version,
        "observationVersion": next.version,
        "prevDurationMs": prev_dur,
        "newDurationMs": next.stats.output_duration_ms,
        "deltaMs": delta_ms,
        "changes": changes,
        "visualReviewNeeded": visual_review_needed,
        "audioReviewNeeded": audio_review_needed,
        "changedSegmentIndices": changed_segment_indices,
        "recommendedInspectScope": recommended_inspect_scope,
        "recommendedTimesMs": recommended_times_ms,
    })
}

#[cfg(test)]
mod tests {
    use super::*;
    use agclio_video_plan::{build_plan_with_assets, EditRequest, Transcript};

    fn make_plan(version: u32) -> EditPlan {
        let probe = MediaProbe {
            duration_ms: 9_000,
            width: 1080,
            height: 1920,
            fps: 30.0,
            has_audio: true,
            is_hdr: false,
            rotation_degrees: 0,
            file_name: "clip.mp4".into(),
            content_uri: None,
            file_size_bytes: None,
            content_hash: None,
        };
        let mut plan = build_plan_with_assets(
            "p1",
            version,
            &probe,
            &[],
            &Transcript::default(),
            &EditRequest::default(),
        );
        plan.kept_segments = vec![
            KeptSegment {
                index: 0,
                asset_id: PRIMARY_ASSET_ID.into(),
                src_start_ms: 0,
                src_end_ms: 3_000,
                out_start_ms: 0,
                out_end_ms: 3_000,
                scale: 1.0,
                focus_x: 0.5,
                focus_y: 0.5,
                audio_fade_ms: 20,
                speed: 1.0,
                speed_changes: vec![],
                volume: 1.0,
                muted: false,
                rotation_degrees: 0,
                flip_horizontal: false,
                flip_vertical: false,
                color_grade: None,
                transition_in: None,
                transition_out: None,
                audio_detached: false,
                crop_rect: None,
                crop_fit_mode: agclio_video_plan::CropFitMode::Fill,
                mask: None,
                effects: vec![],
                keyframes: vec![],
            },
            KeptSegment {
                index: 1,
                asset_id: PRIMARY_ASSET_ID.into(),
                src_start_ms: 3_000,
                src_end_ms: 6_000,
                out_start_ms: 3_000,
                out_end_ms: 6_000,
                scale: 1.0,
                focus_x: 0.5,
                focus_y: 0.5,
                audio_fade_ms: 20,
                speed: 1.0,
                speed_changes: vec![],
                volume: 1.0,
                muted: false,
                rotation_degrees: 0,
                flip_horizontal: false,
                flip_vertical: false,
                color_grade: None,
                transition_in: None,
                transition_out: None,
                audio_detached: false,
                crop_rect: None,
                crop_fit_mode: agclio_video_plan::CropFitMode::Fill,
                mask: None,
                effects: vec![],
                keyframes: vec![],
            },
        ];
        plan
    }

    #[test]
    fn audio_only_change_skips_visual_review() {
        let prev = make_plan(1);
        let mut next = make_plan(2);
        next.kept_segments[0].volume = 0.6;
        let diff = compute_plan_diff(Some(&prev), &next);
        assert_eq!(diff["observationVersion"], 2);
        assert_eq!(diff["visualReviewNeeded"], false);
        assert_eq!(diff["audioReviewNeeded"], true);
        assert_eq!(diff["recommendedInspectScope"], "none");
        assert_eq!(diff["recommendedTimesMs"], json!([]));
    }

    #[test]
    fn single_segment_crop_targets_only_changed_segment() {
        let prev = make_plan(1);
        let mut next = make_plan(2);
        next.kept_segments[1].crop_rect = Some(agclio_video_plan::CropRect {
            left: 0.1,
            top: 0.1,
            right: 0.9,
            bottom: 0.9,
        });
        let diff = compute_plan_diff(Some(&prev), &next);
        assert_eq!(diff["visualReviewNeeded"], true);
        assert_eq!(diff["recommendedInspectScope"], "changed_segments");
        assert_eq!(diff["changedSegmentIndices"], json!([1]));
        let times = diff["recommendedTimesMs"].as_array().unwrap();
        assert!(times.contains(&json!(4500)));
        assert!(times.contains(&json!(3040)));
    }
}
