use super::*;

pub(super) fn compute_plan_diff(prev: Option<&EditPlan>, next: &EditPlan) -> Value {
    let mut changes: Vec<String> = Vec::new();
    let (from_version, prev_dur) = if let Some(p) = prev {
        if p.canvas_layout != next.canvas_layout {
            changes.push(format!(
                "画面版式 {:?} → {:?}",
                p.canvas_layout, next.canvas_layout
            ));
        }
        if p.reference_audio != next.reference_audio {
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
            changes.push(format!(
                "画幅 {:?} → {:?}",
                p.aspect_ratio, next.aspect_ratio
            ));
        }
        if p.caption_preset != next.caption_preset {
            changes.push(format!(
                "字幕 {:?} → {:?}",
                p.caption_preset, next.caption_preset
            ));
        }
        if p.caption_font_id != next.caption_font_id {
            let label = next.caption_font_id.as_deref().unwrap_or("系统默认");
            changes.push(format!("字幕字体 → {label}"));
        }
        if p.caption_style != next.caption_style {
            changes.push("更新字幕描边与底色样式".to_owned());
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
        if p.audio_tracks.len() != next.audio_tracks.len() {
            changes.push(format!(
                "独立音轨 {} → {}",
                p.audio_tracks.len(),
                next.audio_tracks.len()
            ));
        }
        if p.overlays.len() != next.overlays.len() {
            changes.push(format!(
                "花字贴片 {} → {}",
                p.overlays.len(),
                next.overlays.len()
            ));
        }
        (p.version, p.stats.output_duration_ms)
    } else {
        (0, next.stats.source_duration_ms)
    };
    let delta_ms = next.stats.output_duration_ms as i64 - prev_dur as i64;
    if changes.is_empty() && delta_ms != 0 {
        changes.push(format!("成片时长变化 {:+.2}s", delta_ms as f64 / 1000.0));
    }
    json!({
        "fromVersion": from_version,
        "toVersion": next.version,
        "prevDurationMs": prev_dur,
        "newDurationMs": next.stats.output_duration_ms,
        "deltaMs": delta_ms,
        "changes": changes,
    })
}
