use super::*;

pub(super) async fn apply_patches_core(
    state: &VideoStudioState,
    plan_id: &str,
    patches: Vec<EditPatch>,
) -> Result<(PlanSnapshot, Option<EditPlan>), EditError> {
    commit_patches(state, plan_id, patches, true).await
}

pub(super) async fn commit_patches(
    state: &VideoStudioState,
    plan_id: &str,
    patches: Vec<EditPatch>,
    preserve_layout: bool,
) -> Result<(PlanSnapshot, Option<EditPlan>), EditError> {
    let store = state.store_dir.clone();
    transact(state, plan_id, move |loaded| {
        let mut record =
            loaded.ok_or_else(|| edit_error(StatusCode::NOT_FOUND, "Session not found"))?;
        let previous = record.active_plan().cloned();
        let mut next_req = record.active_request();
        let active = previous.as_ref().ok_or_else(|| {
            edit_error(
                StatusCode::INTERNAL_SERVER_ERROR,
                "Active video version missing",
            )
        })?;
        for mut patch in range_edits::resolve_patches(patches, active)? {
            for id in patch.asset_roles.keys() {
                if !active.assets.iter().any(|a| &a.asset_id == id) {
                    return Err(edit_error(StatusCode::BAD_REQUEST, format!("Unknown assetId {id}")));
                }
            }
            for id in &patch.framing_shot_ids {
                let card = record.shot_cards.iter().find(|c| &c.shot_id == id)
                    .ok_or_else(||edit_error(StatusCode::BAD_REQUEST,format!("Unknown shotId {id}")))?;
                patch.merge_framing.push(card.into());
            }
            for id in patch.merge_token_corrections.keys()
                .chain(patch.token_corrections.iter().flat_map(|m| m.keys()))
                .chain(patch.caption_break_before.iter().flatten()) {
                if !active.tokens.iter().any(|t| t.id == *id) {
                    return Err(edit_error(StatusCode::BAD_REQUEST,format!("Unknown caption token {id}")));
                }
            }
            for index in patch.merge_caption_translations.keys()
                .chain(patch.caption_translations.iter().flat_map(|m| m.keys())) {
                if !active.captions.iter().any(|cue| cue.index == *index)
                    && !next_req.translation_anchors.contains_key(index) {
                    return Err(edit_error(StatusCode::BAD_REQUEST, format!("Unknown caption index {index}")));
                }
            }
            next_req.apply_patch(patch);
        }
        if preserve_layout {
            next_req.preserve_locked_layout(&record.active_request());
        }
        assets::register_catalog(&mut record, &next_req, &store)?;
        let next_version = record.versions.len() as u32 + 1;
        let transcript = effective_transcript(&record, &next_req);
        let mut plan = build_plan_with_assets(
            record.plan_id.clone(),
            next_version,
            &record.probe,
            &record.assets,
            transcript,
            &next_req,
        );
        remap_translations(active, &mut plan, &mut next_req);
        assets::validate_tracks(&plan, active)?;
        let parent = Some(record.active_version);
        record.requests.push(next_req);
        record.redo_versions.clear();
        record.versions.push(plan);
        record
            .parent_versions
            .resize(next_version.saturating_sub(1) as usize, None);
        record.parent_versions.push(parent);
        record.active_version = next_version;
        record.updated_at_ms = chrono::Utc::now().timestamp_millis();
        let snap = snapshot(&record, next_version)?;
        Ok((record, snap, previous))
    })
    .await
}

/// Cue numbers are display positions in the pre-edit version. Never shift a translation to unrelated words.
fn remap_translations(old: &EditPlan, new: &mut EditPlan, req: &mut EditRequest) {
    let mut anchors = std::mem::take(&mut req.translation_anchors);
    if req.caption_translations.is_empty() { return; }
    for cue in &old.captions {
        anchors.insert(cue.index, cue.token_ids.clone());
    }
    anchors.retain(|index, _| req.caption_translations.contains_key(index));
    if new.caption_preset == agclio_video_plan::CaptionPreset::Off {
        req.translation_anchors = anchors;
        return;
    }
    let mut translations = std::mem::take(&mut req.caption_translations);
    let indices: BTreeMap<_, _> = anchors.into_iter().map(|(index, ids)| (ids, index)).collect();
    for cue in &mut new.captions {
        cue.secondary_text = None;
        if let Some(text) = indices.get(&cue.token_ids).and_then(|index| translations.remove(index)) {
            if req.show_bilingual_captions { cue.secondary_text = Some(text.clone()); }
            req.translation_anchors.insert(cue.index, cue.token_ids.clone());
            req.caption_translations.insert(cue.index, text);
        }
    }
    if !translations.is_empty() {
        new.stats.warnings.push(format!("{} translated cues no longer match the edited words. Review captionSheet and retranslate.",translations.len()));
    }
}

pub(super) fn caption_sheet(plan: &EditPlan) -> Value {
    let mut sheet = numbered_cues(&plan.captions);
    sheet["planId"] = json!(plan.plan_id);
    sheet["version"] = json!(plan.version);
    sheet["timeline"] = json!("output");
    sheet
}

pub(super) fn numbered_cues(captions: &[agclio_video_plan::CaptionEvent]) -> Value {
    let rows: Vec<_> = captions.iter().map(|c| json!([c.index,c.out_start_ms,c.out_end_ms,c.text])).collect();
    let words: Vec<_> = captions.iter().map(|c| json!({
        "index":c.index, "words":c.words, "translation":c.secondary_text
    })).collect();
    json!({"timeline":"source","captions":rows,"details":words})
}

#[cfg(test)]
mod tests {
    use super::super::tests::{seed, test_state};
    use super::{apply_patch_core, apply_patches_core, json, EditPatch};

    #[tokio::test]
    async fn locked_template_survives_agent_batch_and_user_can_unlock() {
        let dir = tempfile::tempdir().unwrap();
        let state = test_state(dir.path());
        seed(&state, "layout").await;
        let patch = |value| serde_json::from_value::<EditPatch>(value).unwrap();
        let (saved, _) = apply_patch_core(
            &state,
            "layout",
            patch(json!({
                "captionFontId":"font_0123456789ab",
                "captionStyle":{"layout":{
                    "preset":"split","locked":true,"showTitle":true,
                    "caption":{"x":0.5,"y":0.5,"size":54,"style":"italic"},
                    "title":{"x":0.45,"y":0.2,"size":68,"style":"bold"}
                }}
            })),
        )
        .await
        .unwrap();
        let (changed, _) = apply_patches_core(&state,"layout",vec![
            patch(json!({"layoutPreset":"landscape","clearCaptionFontId":true})),
            patch(json!({"clearCaptionStyle":true,"addOverlays":[
                {"overlayId":"headline","kind":"title","text":"新标题","outStartMs":0,"outEndMs":900,"x":0.8}
            ]}))
        ]).await.unwrap();
        assert_eq!(changed.plan.caption_style, saved.plan.caption_style);
        assert_eq!(changed.plan.caption_font_id, saved.plan.caption_font_id);
        assert_eq!(changed.plan.aspect_ratio, saved.plan.aspect_ratio);
        assert_eq!(changed.plan.overlays[0].text, "新标题");
        assert_eq!(changed.plan.overlays[0].x, Some(0.45));
        assert!(changed.plan.captions.iter().all(|c| c.lines.len() == 1));
        assert!(changed
            .plan
            .captions
            .windows(2)
            .all(|p| p[0].out_end_ms <= p[1].out_start_ms));
        let (updated, _) =
            apply_patch_core(&state, "layout", patch(json!({"layoutPreset":"landscape"})))
                .await
                .unwrap();
        assert!(!updated.plan.caption_style.unwrap().layout.unwrap().locked);
        assert_ne!(changed.plan.aspect_ratio, updated.plan.aspect_ratio);
    }
}
