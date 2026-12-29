use super::*;

pub(super) fn clamp_transition(tr: Option<ClipTransition>) -> Option<ClipTransition> {
    tr.and_then(|t| {
        if t.kind == TransitionKind::None || t.duration_ms == 0 {
            None
        } else {
            Some(ClipTransition {
                kind: t.kind,
                duration_ms: t.duration_ms.clamp(50, 2_000),
            })
        }
    })
}

pub(super) fn recompute_timeline(segments: &mut [KeptSegment]) -> u64 {
    let mut cursor = 0u64;
    for (idx, seg) in segments.iter_mut().enumerate() {
        seg.index = idx;
        seg.speed = seg.speed.clamp(0.25, 4.0);
        seg.volume = seg.volume.clamp(0.0, 2.0);
        let raw_dur = seg.src_end_ms.saturating_sub(seg.src_start_ms);
        let out_dur =
            (seg.output_at_source(seg.src_end_ms) - seg.out_start_ms).max(u64::from(raw_dur > 0));
        seg.out_start_ms = cursor;
        seg.out_end_ms = cursor + out_dur;
        cursor += out_dur;
    }
    cursor
}

pub(super) fn split_segment_at_out_offset(
    seg: &KeptSegment,
    offset_ms: u64,
) -> Option<(KeptSegment, KeptSegment)> {
    let out_dur = seg.out_end_ms.saturating_sub(seg.out_start_ms);
    if offset_ms == 0 || offset_ms >= out_dur {
        return None;
    }
    let raw_dur = seg.src_end_ms.saturating_sub(seg.src_start_ms);
    let split_src = seg.source_at_output(seg.out_start_ms + offset_ms).clamp(
        seg.src_start_ms + 1,
        seg.src_start_ms + raw_dur.saturating_sub(1).max(1),
    );
    if split_src <= seg.src_start_ms || split_src >= seg.src_end_ms {
        return None;
    }

    let mut left = seg.clone();
    left.src_end_ms = split_src;
    left.trim_speed();
    left.out_end_ms = seg.out_start_ms + offset_ms;
    left.transition_out = None;

    let mut right = seg.clone();
    right.src_start_ms = split_src;
    right.trim_speed();
    right.out_start_ms = left.out_end_ms;
    right.transition_in = None;

    Some((left, right))
}

pub(super) fn apply_clip_ops(
    segments: &mut Vec<KeptSegment>,
    detached_audio: &mut Vec<AudioTrackClip>,
    assets: &BTreeMap<String, MediaAsset>,
    ops: &[ClipEditOp],
    warnings: &mut Vec<String>,
) {
    let mut detached_counter = 0usize;
    for op in ops {
        let total_out = recompute_timeline(segments);
        match op {
            ClipEditOp::AppendClip {
                asset_id,
                src_start_ms,
                src_end_ms,
                speed,
                volume,
                muted,
                color_grade,
                transition_in,
                transition_out,
            } => {
                let Some(asset) = assets.get(asset_id.as_str()) else {
                    warnings.push(format!(
                        "Ignored append_clip for unknown assetId '{asset_id}'."
                    ));
                    continue;
                };
                if asset.kind == AssetKind::Audio {
                    warnings.push(format!("Ignored append_clip for audio-only asset '{asset_id}'; use audioTracks instead."));
                    continue;
                }
                let max_src = if asset.kind == AssetKind::Image && asset.probe.duration_ms == 0 {
                    src_end_ms.unwrap_or(DEFAULT_IMAGE_DURATION_MS).max(200)
                } else {
                    asset.probe.duration_ms
                };
                let start = (*src_start_ms).min(max_src);
                let end = src_end_ms.unwrap_or(max_src).clamp(start, max_src);
                if end <= start {
                    warnings.push(format!(
                        "Ignored empty append_clip range for asset '{asset_id}'."
                    ));
                    continue;
                }
                segments.push(KeptSegment {
                    index: segments.len(),
                    asset_id: asset.asset_id.clone(),
                    src_start_ms: start,
                    src_end_ms: end,
                    out_start_ms: total_out,
                    out_end_ms: total_out + (end - start),
                    scale: 1.0,
                    focus_x: 0.5,
                    focus_y: EYE_LINE_FOCUS_Y,
                    audio_fade_ms: 24,
                    speed: speed.clamp(0.25, 4.0),
                    speed_changes: Vec::new(),
                    volume: volume.clamp(0.0, 2.0),
                    muted: *muted || !asset.probe.has_audio,
                    rotation_degrees: 0,
                    flip_horizontal: false,
                    flip_vertical: false,
                    color_grade: color_grade.clone().filter(|g| !g.is_identity()),
                    transition_in: clamp_transition(*transition_in),
                    transition_out: clamp_transition(*transition_out),
                    audio_detached: false,
                    crop_rect: None,
                    crop_fit_mode: CropFitMode::Fill,
                    mask: None,
                    effects: Vec::new(),
                    keyframes: Vec::new(),
                });
            }
            ClipEditOp::InsertBroll {
                asset_id,
                out_start_ms,
                out_end_ms,
                src_start_ms,
                src_end_ms,
                keep_primary_audio,
                transition_in,
                transition_out,
            } => {
                let Some(asset) = assets.get(asset_id.as_str()) else {
                    warnings.push(format!(
                        "Ignored insert_broll for unknown assetId '{asset_id}'."
                    ));
                    continue;
                };
                if asset.kind == AssetKind::Audio {
                    warnings.push(format!(
                        "Ignored insert_broll for audio-only asset '{asset_id}'."
                    ));
                    continue;
                }
                let win_start = (*out_start_ms).min(total_out);
                let win_end = (*out_end_ms).min(total_out);
                if win_end <= win_start {
                    warnings.push(
                        "Ignored insert_broll with empty or out-of-range output window.".to_owned(),
                    );
                    continue;
                }
                let window_ms = win_end - win_start;
                let max_src = if asset.kind == AssetKind::Image && asset.probe.duration_ms == 0 {
                    src_end_ms.unwrap_or(window_ms).max(window_ms)
                } else {
                    asset.probe.duration_ms
                };
                let broll_src_start = (*src_start_ms).min(max_src);
                let requested_end = src_end_ms
                    .unwrap_or_else(|| broll_src_start.saturating_add(window_ms))
                    .min(max_src);
                if requested_end <= broll_src_start {
                    warnings.push(format!(
                        "Ignored insert_broll with empty source window for asset '{asset_id}'."
                    ));
                    continue;
                }
                let avail_src = requested_end - broll_src_start;
                let (final_src_end, broll_speed) = if asset.kind == AssetKind::Image {
                    (broll_src_start + window_ms, 1.0f32)
                } else if avail_src >= window_ms {
                    (broll_src_start + window_ms, 1.0f32)
                } else {
                    // Gently slow B-roll so Track 0 output timeline duration stays locked to primary audio.
                    let ratio = (avail_src as f32 / window_ms as f32).clamp(0.25, 1.0);
                    (requested_end, ratio)
                };

                let mut next_segments = Vec::with_capacity(segments.len() + 2);
                let mut inserted = false;
                for seg in segments.iter() {
                    if seg.out_end_ms <= win_start || seg.out_start_ms >= win_end {
                        next_segments.push(seg.clone());
                        continue;
                    }
                    // Optional left piece before `win_start`
                    let mut mid = seg.clone();
                    if win_start > seg.out_start_ms {
                        if let Some((left, right)) =
                            split_segment_at_out_offset(seg, win_start - seg.out_start_ms)
                        {
                            next_segments.push(left);
                            mid = right;
                            mid.out_start_ms = win_start;
                        }
                    }
                    // Optional right piece after `win_end`
                    let mut trailing = None;
                    if win_end < mid.out_end_ms {
                        if let Some((covered, right)) =
                            split_segment_at_out_offset(&mid, win_end - mid.out_start_ms)
                        {
                            mid = covered;
                            mid.out_end_ms = win_end;
                            trailing = Some(right);
                        }
                    }
                    if *keep_primary_audio && !mid.muted {
                        detached_counter += 1;
                        detached_audio.push(AudioTrackClip {
                            clip_id: format!("detached_voice_{detached_counter}"),
                            asset_id: mid.asset_id.clone(),
                            role: AudioTrackRole::DetachedVoice,
                            src_start_ms: mid.src_start_ms,
                            src_end_ms: Some(mid.src_end_ms),
                            out_start_ms: mid.out_start_ms,
                            out_end_ms: Some(mid.out_end_ms),
                            volume: mid.volume,
                            looping: false,
                            fade_in_ms: 20,
                            fade_out_ms: 20,
                            duck_under_speech: false,
                            speed_changes: std::iter::once(crate::speed::SpeedChange {
                                src_ms: mid.src_start_ms,
                                speed: mid.speed,
                            })
                            .chain(mid.speed_changes.iter().copied())
                            .collect(),
                            word_anchor: None,
                        });
                    }
                    if !inserted {
                        inserted = true;
                        next_segments.push(KeptSegment {
                            index: 0,
                            asset_id: asset.asset_id.clone(),
                            src_start_ms: broll_src_start,
                            src_end_ms: final_src_end,
                            out_start_ms: win_start,
                            out_end_ms: win_end,
                            scale: 1.0,
                            focus_x: 0.5,
                            focus_y: EYE_LINE_FOCUS_Y,
                            audio_fade_ms: 24,
                            speed: broll_speed,
                            speed_changes: Vec::new(),
                            volume: if *keep_primary_audio { 0.0 } else { 1.0 },
                            muted: *keep_primary_audio || !asset.probe.has_audio,
                            rotation_degrees: 0,
                            flip_horizontal: false,
                            flip_vertical: false,
                            color_grade: None,
                            transition_in: clamp_transition(*transition_in),
                            transition_out: clamp_transition(*transition_out),
                            audio_detached: *keep_primary_audio,
                            crop_rect: None,
                            crop_fit_mode: CropFitMode::Fill,
                            mask: None,
                            effects: Vec::new(),
                            keyframes: Vec::new(),
                        });
                    }
                    if let Some(right) = trailing {
                        next_segments.push(right);
                    }
                }
                *segments = next_segments;
            }
            ClipEditOp::SetSpeedRange(range) => {
                if let Err(reason) = range.apply(segments, assets) {
                    warnings.push(format!("Ignored set_speed_range: {reason}"));
                }
            }
            ClipEditOp::SetSpeedCurve(curve) => {
                if let Err(reason) = curve.apply(segments, assets) {
                    warnings.push(format!("Ignored set_speed_curve: {reason}"));
                }
            }
            ClipEditOp::SetClipSpeed {
                segment_index,
                speed,
            } => {
                let clamped = speed.clamp(0.25, 4.0);
                match segment_index {
                    Some(idx) => {
                        if let Some(seg) = segments.get_mut(*idx) {
                            seg.speed = clamped;
                            seg.speed_changes.clear();
                        } else {
                            warnings.push(format!(
                                "Ignored set_clip_speed for out-of-range segmentIndex {idx}."
                            ));
                        }
                    }
                    None => {
                        for seg in segments.iter_mut() {
                            seg.speed = clamped;
                            seg.speed_changes.clear();
                        }
                    }
                }
            }
            ClipEditOp::SetClipAudio {
                segment_index,
                volume,
                muted,
            } => {
                let apply = |seg: &mut KeptSegment| {
                    if let Some(v) = volume {
                        seg.volume = v.clamp(0.0, 2.0);
                    }
                    if let Some(m) = muted {
                        seg.muted = *m;
                    }
                };
                match segment_index {
                    Some(idx) => {
                        if let Some(seg) = segments.get_mut(*idx) {
                            apply(seg);
                        }
                    }
                    None => segments.iter_mut().for_each(apply),
                }
            }
            ClipEditOp::SetClipColor {
                segment_index,
                color_grade,
            } => {
                let grade = color_grade.clone().filter(|g| !g.is_identity());
                match segment_index {
                    Some(idx) => {
                        if let Some(seg) = segments.get_mut(*idx) {
                            seg.color_grade = grade;
                        }
                    }
                    None => {
                        for seg in segments.iter_mut() {
                            seg.color_grade = grade.clone();
                        }
                    }
                }
            }
            ClipEditOp::SetClipTransform {
                segment_index,
                scale,
                focus_x,
                focus_y,
                rotation_degrees,
                flip_horizontal,
                flip_vertical,
            } => {
                let apply = |seg: &mut KeptSegment| {
                    if let Some(s) = scale {
                        seg.scale = s.clamp(0.5, 3.0);
                    }
                    if let Some(fx) = focus_x {
                        seg.focus_x = fx.clamp(0.0, 1.0);
                    }
                    if let Some(fy) = focus_y {
                        seg.focus_y = fy.clamp(0.0, 1.0);
                    }
                    if let Some(rot) = rotation_degrees {
                        seg.rotation_degrees = ((rot % 360) + 360) % 360;
                    }
                    if let Some(fh) = flip_horizontal {
                        seg.flip_horizontal = *fh;
                    }
                    if let Some(fv) = flip_vertical {
                        seg.flip_vertical = *fv;
                    }
                };
                match segment_index {
                    Some(idx) => {
                        if let Some(seg) = segments.get_mut(*idx) {
                            apply(seg);
                        }
                    }
                    None => segments.iter_mut().for_each(apply),
                }
            }
            ClipEditOp::SetClipTransition {
                segment_index,
                transition_in,
                transition_out,
            } => {
                let t_in = clamp_transition(*transition_in);
                let t_out = clamp_transition(*transition_out);
                match segment_index {
                    Some(idx) => {
                        if let Some(seg) = segments.get_mut(*idx) {
                            if transition_in.is_some() {
                                seg.transition_in = t_in;
                            }
                            if transition_out.is_some() {
                                seg.transition_out = t_out;
                            }
                        }
                    }
                    None => {
                        for seg in segments.iter_mut() {
                            if transition_in.is_some() {
                                seg.transition_in = t_in;
                            }
                            if transition_out.is_some() {
                                seg.transition_out = t_out;
                            }
                        }
                    }
                }
            }
            ClipEditOp::SplitSegment {
                segment_index,
                offset_ms,
            } => {
                if let Some(seg) = segments.get(*segment_index) {
                    if let Some((left, right)) = split_segment_at_out_offset(seg, *offset_ms) {
                        segments.splice(*segment_index..=*segment_index, [left, right]);
                    } else {
                        warnings.push(format!("Ignored split_segment at invalid offset {offset_ms}ms on segment {segment_index}."));
                    }
                }
            }
            ClipEditOp::DeleteSegment { segment_index } => {
                if *segment_index < segments.len() && segments.len() > 1 {
                    segments.remove(*segment_index);
                } else {
                    warnings.push(format!("Ignored delete_segment for segmentIndex {segment_index} (out of range or last segment)."));
                }
            }
            ClipEditOp::ReorderSegments { order } => {
                let n = segments.len();
                let valid = order.len() == n
                    && order.iter().all(|&i| i < n)
                    && order.iter().copied().collect::<BTreeSet<_>>().len() == n;
                if valid {
                    let snapshot = segments.clone();
                    *segments = order.iter().map(|&i| snapshot[i].clone()).collect();
                } else {
                    warnings.push(
                        "Ignored reorder_segments because index permutation was invalid."
                            .to_owned(),
                    );
                }
            }
            ClipEditOp::SetClipCrop {
                segment_index,
                crop_rect,
                crop_fit_mode,
            } => {
                let normalized_crop = crop_rect.and_then(|c| c.normalized());
                let apply = |seg: &mut KeptSegment| {
                    seg.crop_rect = normalized_crop;
                    if let Some(mode) = crop_fit_mode {
                        seg.crop_fit_mode = *mode;
                    }
                };
                match segment_index {
                    Some(idx) => {
                        if let Some(seg) = segments.get_mut(*idx) {
                            apply(seg);
                        } else {
                            warnings.push(format!(
                                "Ignored set_clip_crop for out-of-range segmentIndex {idx}."
                            ));
                        }
                    }
                    None => segments.iter_mut().for_each(apply),
                }
            }
            ClipEditOp::SetClipMask {
                segment_index,
                mask,
            } => {
                let normalized_mask = mask.and_then(|m| m.normalized());
                match segment_index {
                    Some(idx) => {
                        if let Some(seg) = segments.get_mut(*idx) {
                            seg.mask = normalized_mask;
                        } else {
                            warnings.push(format!(
                                "Ignored set_clip_mask for out-of-range segmentIndex {idx}."
                            ));
                        }
                    }
                    None => {
                        for seg in segments.iter_mut() {
                            seg.mask = normalized_mask;
                        }
                    }
                }
            }
            ClipEditOp::SetClipEffects {
                segment_index,
                effects,
            } => {
                let clamped: Vec<_> = effects.iter().copied().map(|e| e.clamped()).collect();
                match segment_index {
                    Some(idx) => {
                        if let Some(seg) = segments.get_mut(*idx) {
                            seg.effects = clamped;
                        } else {
                            warnings.push(format!(
                                "Ignored set_clip_effects for out-of-range segmentIndex {idx}."
                            ));
                        }
                    }
                    None => {
                        for seg in segments.iter_mut() {
                            seg.effects = clamped.clone();
                        }
                    }
                }
            }
            ClipEditOp::AssembleTimeline {
                clips,
                mute_video_audio,
            } => {
                if clips.is_empty() {
                    warnings.push("Ignored assemble_timeline with empty clips list.".to_owned());
                    continue;
                }
                let mut rebuilt = Vec::with_capacity(clips.len());
                let mut cursor = 0u64;
                for clip in clips {
                    let Some(asset) = assets.get(clip.asset_id.as_str()) else {
                        warnings.push(format!(
                            "Ignored assemble_timeline clip for unknown assetId '{}'.",
                            clip.asset_id
                        ));
                        continue;
                    };
                    if asset.kind == AssetKind::Audio {
                        warnings.push(format!(
                            "Ignored assemble_timeline clip for audio-only asset '{}'.",
                            clip.asset_id
                        ));
                        continue;
                    }
                    let target_ms = clip.target_duration_ms.unwrap_or(0);
                    let max_src = if asset.kind == AssetKind::Image && asset.probe.duration_ms == 0
                    {
                        clip.src_end_ms.unwrap_or(target_ms.max(2_000))
                    } else {
                        asset.probe.duration_ms
                    };
                    let src_start = clip.src_start_ms.min(max_src);
                    let req_end = clip
                        .src_end_ms
                        .unwrap_or_else(|| {
                            if target_ms > 0 {
                                src_start.saturating_add(target_ms)
                            } else {
                                max_src
                            }
                        })
                        .min(max_src);
                    let avail_src = req_end.saturating_sub(src_start);
                    if avail_src == 0 && asset.kind != AssetKind::Image {
                        warnings.push(format!(
                            "Ignored assemble_timeline clip with empty source window for '{}'.",
                            clip.asset_id
                        ));
                        continue;
                    }
                    let (final_src_end, speed, out_dur) = if asset.kind == AssetKind::Image {
                        let d = target_ms.max(avail_src).max(1_000);
                        (src_start + d, 1.0f32, d)
                    } else if target_ms > 0 {
                        if avail_src >= target_ms {
                            (src_start + target_ms, 1.0f32, target_ms)
                        } else {
                            let ratio = (avail_src as f32 / target_ms as f32).clamp(0.25, 1.0);
                            let dur = ((avail_src as f64) / (ratio as f64)).round().max(1.0) as u64;
                            (req_end, ratio, dur)
                        }
                    } else {
                        (req_end, 1.0f32, avail_src)
                    };
                    let muted = *mute_video_audio || !clip.keep_audio;
                    let push_seg = |rebuilt: &mut Vec<KeptSegment>,
                                    cursor: &mut u64,
                                    seg_src_end: u64,
                                    seg_speed: f32,
                                    seg_dur: u64,
                                    is_first: bool| {
                        let out_end = cursor.saturating_add(seg_dur);
                        rebuilt.push(KeptSegment {
                            index: rebuilt.len(),
                            asset_id: clip.asset_id.clone(),
                            src_start_ms: src_start,
                            src_end_ms: seg_src_end,
                            out_start_ms: *cursor,
                            out_end_ms: out_end,
                            scale: 1.0,
                            focus_x: 0.5,
                            focus_y: 0.38,
                            rotation_degrees: 0,
                            flip_horizontal: false,
                            flip_vertical: false,
                            speed: seg_speed,
                            speed_changes: Vec::new(),
                            volume: if muted { 0.0 } else { 1.0 },
                            muted,
                            audio_detached: false,
                            color_grade: None,
                            transition_in: if is_first {
                                clip.transition_in
                                    .filter(|t| t.kind != TransitionKind::None)
                            } else {
                                None
                            },
                            transition_out: None,
                            audio_fade_ms: 0,
                            crop_rect: clip.crop_rect.and_then(|c| c.normalized()),
                            crop_fit_mode: clip.crop_fit_mode,
                            mask: None,
                            effects: if is_first {
                                clip.effects.iter().copied().map(|e| e.clamped()).collect()
                            } else {
                                Vec::new()
                            },
                            keyframes: Vec::new(),
                        });
                        *cursor = out_end;
                    };
                    push_seg(
                        &mut rebuilt,
                        &mut cursor,
                        final_src_end,
                        speed,
                        out_dur,
                        true,
                    );
                    // Keep audio-driven timeline locked to target_ms when even 0.25x slow-mo falls short.
                    if asset.kind != AssetKind::Image && target_ms > 0 && out_dur < target_ms {
                        let mut remaining = target_ms.saturating_sub(out_dur);
                        let mut guard = 0usize;
                        while remaining >= 80 && guard < 8 {
                            guard += 1;
                            if avail_src >= remaining {
                                push_seg(
                                    &mut rebuilt,
                                    &mut cursor,
                                    src_start + remaining,
                                    1.0,
                                    remaining,
                                    false,
                                );
                                remaining = 0;
                            } else {
                                let rep_ratio =
                                    (avail_src as f32 / remaining as f32).clamp(0.25, 1.0);
                                let rep_dur = ((avail_src as f64) / (rep_ratio as f64))
                                    .round()
                                    .max(1.0) as u64;
                                push_seg(
                                    &mut rebuilt,
                                    &mut cursor,
                                    req_end,
                                    rep_ratio,
                                    rep_dur,
                                    false,
                                );
                                remaining = remaining.saturating_sub(rep_dur);
                            }
                        }
                    }
                }
                if !rebuilt.is_empty() {
                    *segments = rebuilt;
                }
            }
            ClipEditOp::SetClipKeyframes {
                segment_index,
                keyframes,
            } => {
                let mut sorted: Vec<TransformKeyframe> =
                    keyframes.iter().copied().map(|k| k.clamped()).collect();
                sorted.sort_by_key(|k| k.time_ms);
                sorted.dedup_by_key(|k| k.time_ms);
                match segment_index {
                    Some(idx) => {
                        if let Some(seg) = segments.get_mut(*idx) {
                            seg.keyframes = sorted;
                        } else {
                            warnings.push(format!(
                                "Ignored set_clip_keyframes for out-of-range segmentIndex {idx}."
                            ));
                        }
                    }
                    None => {
                        for seg in segments.iter_mut() {
                            seg.keyframes = sorted.clone();
                        }
                    }
                }
            }
        }
    }
}
