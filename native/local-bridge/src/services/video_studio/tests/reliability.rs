use super::*;

async fn edit(state: &VideoStudioState, patch: Value) -> PlanSnapshot {
    apply_patch_core(state, "draft", serde_json::from_value(patch).unwrap())
        .await
        .unwrap()
        .0
}

#[tokio::test]
async fn catalog_assets_belong_to_new_snapshot_and_failing_edits_do_not_publish() {
    let dir = tempfile::tempdir().unwrap();
    let state = test_state(dir.path());
    seed(&state, "draft").await;
    let added = edit(&state,json!({
        "addAudioTracks":[{"clipId":"sound","role":"sfx","assetId":"sfx_whoosh_soft"}],
        "addOverlays":[{"overlayId":"st","kind":"sticker","assetId":"sticker_cool","outEndMs":400}],
        "addPipTracks":[{"pipId":"still","assetId":"broll_city_skyline","outEndMs":400}]
    })).await;
    assert_eq!(added.plan.assets.len(), 4);
    assert_eq!(added.plan.audio_tracks.len(), 1);
    assert_eq!(added.plan.overlays.len(), 1);
    assert_eq!(added.plan.pip_tracks.len(), 1);
    for bad in [
        json!({"addAudioTracks":[{"clipId":"bad","assetId":"missing"}]}),
        json!({"addPipTracks":[
            {"pipId":"a","assetId":"primary","outEndMs":400},
            {"pipId":"b","assetId":"primary","outStartMs":200,"outEndMs":600}
        ]}),
        json!({"mergeTokenCorrections":{"999":"unknown"}}),
    ] {
        assert!(
            apply_patch_core(&state, "draft", serde_json::from_value(bad).unwrap())
                .await
                .is_err()
        );
    }
    let record = required_record(&state, "draft").await.unwrap();
    assert_eq!(record.active_version, 2);
    assert_eq!(record.plan(1).unwrap().assets.len(), 1);
}

#[tokio::test]
async fn translations_follow_the_same_words_after_hiding_and_cutting() {
    let dir = tempfile::tempdir().unwrap();
    let state = test_state(dir.path());
    seed(&state, "draft").await;
    let snap = edit(
        &state,
        json!({"removePauses":false,"captionBreakBefore":[3],
        "mergeTokenCorrections":{"3":"今天聊剪辑。"}}),
    )
    .await;
    let cue = snap
        .plan
        .captions
        .iter()
        .find(|c| c.token_ids == [3])
        .unwrap();
    assert_eq!(cue.text, "今天聊剪辑。");
    assert_eq!(cue.lines.len(), 1);
    assert!(cue.index > 1);
    let mut patch = json!({"mergeCaptionTranslations":{}});
    patch["mergeCaptionTranslations"][cue.index.to_string()] = json!("Editing today");
    edit(&state, patch).await;
    edit(&state, json!({"captionPreset":"off"})).await;
    edit(&state, json!({"addCutTokenIds":[1,2]})).await;
    let visible = edit(&state, json!({"captionPreset":"clean"})).await;
    assert_eq!(visible.plan.captions[0].token_ids, [3]);
    assert_eq!(
        visible.plan.captions[0].secondary_text.as_deref(),
        Some("Editing today")
    );
    assert_eq!(visible.request.caption_translations.len(), 1);
}

#[tokio::test]
async fn listing_cold_and_legacy_drafts_does_not_load_history_into_sessions() {
    let dir = tempfile::tempdir().unwrap();
    let state = test_state(dir.path());
    seed(&state, "draft").await;
    // A true legacy installation, before the SQL migration marker exists.
    let legacy_root=tempfile::tempdir().unwrap();
    let legacy_state=test_state(legacy_root.path());
    let mut legacy=required_record(&state,"draft").await.unwrap();
    legacy.plan_id="legacy".into();
    for plan in &mut legacy.versions { plan.plan_id="legacy".into(); }
    let mut draft=required_record(&state,"draft").await.unwrap();
    draft.updated_at_ms=1;
    fs::create_dir_all(&legacy_state.store_dir).unwrap();
    fs::write(legacy_state.store_dir.join("legacy.json"),serde_json::to_vec(&legacy).unwrap()).unwrap();
    fs::write(legacy_state.store_dir.join("draft.json"),serde_json::to_vec(&draft).unwrap()).unwrap();
    edit(&legacy_state, json!({"removePauses":false})).await;
    let cold = test_state(legacy_root.path());
    let list = list_session_summaries(&cold).await.unwrap().sessions;
    assert_eq!(list.len(), 2);
    assert_eq!(
        list.iter()
            .find(|s| s.plan_id == "draft")
            .unwrap()
            .version_count,
        2
    );
    assert!(cold.sessions.lock().await.is_empty());
    assert_eq!(
        required_record(&cold, "draft")
            .await
            .unwrap()
            .versions
            .len(),
        2
    );
}

#[tokio::test]
async fn read_snapshots_share_history_but_writes_publish_new_immutable_revision() {
    let dir = tempfile::tempdir().unwrap();
    let state = test_state(dir.path());
    seed(&state, "shared").await;
    let before = required_shared_record(&state, "shared").await.unwrap();
    let another = required_shared_record(&state, "shared").await.unwrap();
    assert!(Arc::ptr_eq(&before, &another), "warm reads must not deep-clone history");
    assert_eq!(before.active_version, 1);
    apply_patch_core(&state, "shared", EditPatch::default()).await.unwrap();
    let after = required_shared_record(&state, "shared").await.unwrap();
    assert!(!Arc::ptr_eq(&before, &after));
    assert_eq!(before.active_version, 1);
    assert_eq!(before.versions.len(), 1);
    assert_eq!(after.active_version, 2);
    assert_eq!(after.versions.len(), 2);
    assert_eq!(snapshot(&after, 1).unwrap().plan.version, 1);
    assert_eq!(snapshot(&after, 2).unwrap().plan.version, 2);
    let cold = test_state(dir.path());
    let reopened = required_shared_record(&cold, "shared").await.unwrap();
    assert_eq!(reopened.active_version, 2);
    let reopened_again = required_shared_record(&cold, "shared").await.unwrap();
    assert!(Arc::ptr_eq(&reopened, &reopened_again));
}

#[tokio::test]
async fn committed_delete_survives_external_cleanup_failure() {
    let temp=tempfile::tempdir().unwrap();
    let state=test_state(temp.path());
    seed(&state,"cleanup").await;
    assert!(required_shared_record(&state,"cleanup").await.is_ok());
    // A non-file legacy path makes physical cleanup fail after logical SQL deletion.
    fs::create_dir(state.store_dir.join("cleanup.json")).unwrap();
    let err=delete_session_core(&state,"cleanup").await.unwrap_err();
    assert!(err.1.contains("Draft deleted"));
    assert!(required_shared_record(&state,"cleanup").await.is_err());
    assert!(list_session_summaries(&state).await.unwrap().sessions.is_empty());
    let cold=test_state(temp.path());
    assert!(required_shared_record(&cold,"cleanup").await.is_err());
}
