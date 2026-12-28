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
        for patch in range_edits::resolve_patches(patches, active)? {
            next_req.apply_patch(patch);
        }
        if preserve_layout {
            next_req.preserve_locked_layout(&record.active_request());
        }
        let next_version = record.versions.len() as u32 + 1;
        let transcript = effective_transcript(&record, &next_req);
        let plan = build_plan_with_assets(
            record.plan_id.clone(),
            next_version,
            &record.probe,
            &record.assets,
            transcript,
            &next_req,
        );
        let parent = Some(record.active_version);
        record.requests.push(next_req);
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
