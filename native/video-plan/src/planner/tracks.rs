use super::*;

pub(super) fn normalize_audio_tracks(
    tracks: &[AudioTrackClip],
    assets: &BTreeMap<String, MediaAsset>,
    total_out_ms: u64,
    warnings: &mut Vec<String>,
) -> Vec<AudioTrackClip> {
    let mut out = Vec::with_capacity(tracks.len());
    for track in tracks {
        let Some(asset) = assets.get(track.asset_id.as_str()) else {
            warnings.push(format!(
                "Ignored audioTrack '{}' referencing unknown asset '{}'.",
                track.clip_id, track.asset_id
            ));
            continue;
        };
        let mut normalized = track.clone();
        normalized.volume = normalized.volume.clamp(0.0, 2.0);
        normalized.fade_in_ms = normalized.fade_in_ms.min(5_000);
        normalized.fade_out_ms = normalized.fade_out_ms.min(5_000);
        if asset.probe.duration_ms > 0 {
            normalized.src_start_ms = normalized.src_start_ms.min(asset.probe.duration_ms);
            if let Some(src_end) = normalized.src_end_ms {
                normalized.src_end_ms =
                    Some(src_end.clamp(normalized.src_start_ms, asset.probe.duration_ms));
            }
        }
        if total_out_ms > 0 {
            normalized.out_start_ms = normalized.out_start_ms.min(total_out_ms);
            if let Some(out_end) = normalized.out_end_ms {
                normalized.out_end_ms = Some(out_end.clamp(normalized.out_start_ms, total_out_ms));
            }
        }
        out.push(normalized);
    }
    out
}

pub(super) fn normalize_keyframes(
    keyframes: &[TransformKeyframe],
    max_dur_ms: u64,
) -> Vec<TransformKeyframe> {
    let mut out: Vec<TransformKeyframe> = keyframes
        .iter()
        .copied()
        .map(|k| {
            let mut c = k.clamped();
            c.time_ms = c.time_ms.min(max_dur_ms);
            c
        })
        .collect();
    out.sort_by_key(|k| k.time_ms);
    out.dedup_by_key(|k| k.time_ms);
    out
}

pub(super) fn normalize_overlays(
    overlays: &[OverlayItem],
    assets: &BTreeMap<String, MediaAsset>,
    total_out_ms: u64,
    warnings: &mut Vec<String>,
) -> Vec<OverlayItem> {
    let mut out: Vec<OverlayItem> = overlays
        .iter()
        .filter_map(|item| {
            let is_image_overlay = matches!(item.kind, OverlayKind::Sticker | OverlayKind::Image);
            let text = item.text.trim();
            if is_image_overlay {
                let asset_id = item.asset_id.as_deref().map(str::trim).unwrap_or("");
                if asset_id.is_empty() || !assets.contains_key(asset_id) {
                    warnings.push(format!(
                        "Ignored {:?} overlay '{}' referencing unknown asset '{}'.",
                        item.kind, item.overlay_id, asset_id
                    ));
                    return None;
                }
            } else if text.is_empty() {
                return None;
            }
            let start = item.out_start_ms.min(total_out_ms);
            let end = item.out_end_ms.min(total_out_ms);
            if end <= start {
                return None;
            }
            let mut copy = item.clone();
            copy.text = text.to_owned();
            copy.subtitle = copy
                .subtitle
                .as_deref()
                .map(str::trim)
                .filter(|s| !s.is_empty())
                .map(str::to_owned);
            copy.out_start_ms = start;
            copy.out_end_ms = end;
            copy.x = copy.x.map(|v| v.clamp(0.0, 1.0));
            copy.y = copy.y.map(|v| v.clamp(0.0, 1.0));
            copy.scale = copy.scale.clamp(0.1, 3.0);
            copy.rotation_degrees = copy.rotation_degrees.clamp(-360.0, 360.0);
            copy.opacity = copy.opacity.clamp(0.0, 1.0);
            copy.mask = copy.mask.and_then(|m| m.normalized());
            copy.keyframes = normalize_keyframes(&copy.keyframes, end - start);
            Some(copy)
        })
        .collect();
    out.sort_by_key(|o| (o.out_start_ms, o.out_end_ms));
    out
}

pub(super) fn normalize_pip_tracks(
    pips: &[PipTrackItem],
    assets: &BTreeMap<String, MediaAsset>,
    total_out_ms: u64,
    warnings: &mut Vec<String>,
) -> Vec<PipTrackItem> {
    let mut out = Vec::with_capacity(pips.len());
    for pip in pips {
        let Some(asset) = assets.get(pip.asset_id.as_str()) else {
            warnings.push(format!(
                "Ignored pipTrack '{}' referencing unknown asset '{}'.",
                pip.pip_id, pip.asset_id
            ));
            continue;
        };
        if asset.kind == AssetKind::Audio {
            warnings.push(format!(
                "Ignored pipTrack '{}' referencing audio-only asset '{}'.",
                pip.pip_id, pip.asset_id
            ));
            continue;
        }
        let out_start = pip.out_start_ms.min(total_out_ms);
        let out_end = pip.out_end_ms.min(total_out_ms);
        if out_end <= out_start {
            continue;
        }
        let out_dur = out_end - out_start;
        let max_src = if asset.kind == AssetKind::Image && asset.probe.duration_ms == 0 {
            out_dur
        } else {
            asset.probe.duration_ms
        };
        let src_start = pip.src_start_ms.min(max_src);
        let src_end = pip
            .src_end_ms
            .unwrap_or_else(|| src_start.saturating_add(out_dur))
            .clamp(src_start, max_src);
        if src_end <= src_start {
            continue;
        }
        let mut copy = pip.clone();
        copy.src_start_ms = src_start;
        copy.src_end_ms = Some(src_end);
        copy.out_start_ms = out_start;
        // PiP plays at source rate. Keep following clips and preview on its actual end.
        copy.out_end_ms = out_end.min(out_start.saturating_add(src_end - src_start));
        copy.src_end_ms = Some(src_start + (copy.out_end_ms - out_start));
        copy.x = copy.x.clamp(0.0, 1.0);
        copy.y = copy.y.clamp(0.0, 1.0);
        copy.scale = copy.scale.clamp(0.1, 1.5);
        copy.rotation_degrees = copy.rotation_degrees.clamp(-360.0, 360.0);
        copy.opacity = copy.opacity.clamp(0.0, 1.0);
        copy.volume = copy.volume.clamp(0.0, 2.0);
        copy.muted = copy.muted || !asset.probe.has_audio;
        copy.crop_rect = copy.crop_rect.and_then(|c| c.normalized());
        copy.mask = copy.mask.and_then(|m| m.normalized());
        copy.keyframes = normalize_keyframes(&copy.keyframes, out_dur);
        out.push(copy);
    }
    out.sort_by_key(|p| (p.out_start_ms, p.out_end_ms));
    out
}

pub(super) fn use_reference(
    probe: &MediaProbe,
    duration: u64,
    segments: &mut [KeptSegment],
    tracks: &mut Vec<AudioTrackClip>,
    warnings: &mut Vec<String>,
) {
    let end = duration.min(probe.duration_ms);
    if !probe.has_audio || end == 0 {
        warnings.push("Reference audio unavailable; retained current audio".into());
        return;
    }
    if duration != probe.duration_ms {
        warnings.push(format!(
            "Reference audio covers {end}ms; check timeline length against {}ms source",
            probe.duration_ms
        ));
    }
    for s in segments {
        s.muted = true;
        s.audio_detached = true;
    }
    tracks.retain(|t| t.role != AudioTrackRole::DetachedVoice);
    tracks.push(AudioTrackClip {
        clip_id: "reference_primary".into(),
        asset_id: PRIMARY_ASSET_ID.into(),
        role: AudioTrackRole::DetachedVoice,
        src_start_ms: 0,
        src_end_ms: Some(end),
        out_start_ms: 0,
        out_end_ms: Some(end),
        volume: 1.,
        looping: false,
        fade_in_ms: 0,
        fade_out_ms: 0,
        duck_under_speech: false,
        speed_changes: vec![],
        word_anchor: None,
    });
}

// Only join generated speech. Preserve independently edited fades, anchors and speed curves.
pub(super) fn join_voice(voices: &mut Vec<AudioTrackClip>, edited: &[AudioTrackClip]) {
    voices.sort_by_key(|v| v.out_start_ms);
    voices.dedup_by(|next, prev| {
        if prev.asset_id != next.asset_id
            || prev.src_end_ms != Some(next.src_start_ms)
            || prev.out_end_ms != Some(next.out_start_ms)
            || prev.volume != next.volume
            || prev.speed_changes.len() != 1
            || next.speed_changes.len() != 1
            || prev.speed_changes[0].speed != next.speed_changes[0].speed
            || edited
                .iter()
                .any(|e| e.clip_id == prev.clip_id || e.clip_id == next.clip_id)
        {
            return false;
        }
        prev.src_end_ms = next.src_end_ms;
        prev.out_end_ms = next.out_end_ms;
        prev.fade_out_ms = next.fade_out_ms;
        true
    });
}
