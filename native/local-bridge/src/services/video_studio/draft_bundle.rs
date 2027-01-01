//! Portable video draft bundle export/import endpoints for cloud sync & cross-device backup.
//!
//! - `GET /api/video/sessions/{plan_id}/bundle` exports the authoritative `SessionRecord`
//!   with externalized 3x3 contact-sheet JPEGs re-hydrated so Android can package a portable
//!   `.agclio-video.zip` archive.
//! - `POST /api/video/sessions/bundle/import` accepts a restored `SessionRecord` (whose media
//!   URIs have been rewritten to local durable URIs on the destination device), re-externalizes
//!   contact-sheet blobs to `<plan_id>_sheets/`, persists atomically, and returns `PlanSnapshot`.

use super::*;

#[derive(Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
struct ImportBundleEnvelope {
    record: Option<SessionRecord>,
}

pub(super) async fn export_bundle_http(
    State(state): State<VideoStudioState>,
    AxumPath(plan_id): AxumPath<String>,
) -> Response {
    match export_bundle_core(&state, &plan_id).await {
        Ok(record) => Json(json!({
            "success": true,
            "schemaVersion": 1,
            "record": record,
        }))
        .into_response(),
        Err(err) => edit_error_response(err),
    }
}

pub(super) async fn export_bundle_core(
    state: &VideoStudioState,
    plan_id: &str,
) -> Result<SessionRecord, EditError> {
    let mut record = required_record(state, plan_id).await?;
    if !record.contact_sheets.is_empty() {
        let (hydrated, _, _) =
            storyboard::list_contact_sheets_core(state, plan_id, None, None).await?;
        record.contact_sheets = hydrated;
    }
    Ok(record)
}

pub(super) async fn import_bundle_http(
    State(state): State<VideoStudioState>,
    Json(raw): Json<Value>,
) -> Response {
    let record: SessionRecord = if raw.get("record").is_some() {
        match serde_json::from_value::<ImportBundleEnvelope>(raw)
            .ok()
            .and_then(|e| e.record)
        {
            Some(r) => r,
            None => {
                return edit_error_response(edit_error(
                    StatusCode::BAD_REQUEST,
                    "Invalid draft bundle envelope",
                ));
            }
        }
    } else {
        match serde_json::from_value::<SessionRecord>(raw) {
            Ok(r) => r,
            Err(err) => {
                return edit_error_response(edit_error(
                    StatusCode::BAD_REQUEST,
                    format!("Invalid draft bundle record: {err}"),
                ));
            }
        }
    };

    match import_bundle_core(&state, record).await {
        Ok(snap) => Json(snap).into_response(),
        Err(err) => edit_error_response(err),
    }
}

pub(super) async fn import_bundle_core(
    state: &VideoStudioState,
    mut record: SessionRecord,
) -> Result<PlanSnapshot, EditError> {
    if !valid_plan_id(&record.plan_id) {
        return Err(edit_error(StatusCode::BAD_REQUEST, "Invalid planId in draft bundle"));
    }
    if record.versions.is_empty() || record.requests.is_empty() {
        return Err(edit_error(StatusCode::BAD_REQUEST, "Draft bundle has no valid versions"));
    }
    if record.active_version == 0 || (record.active_version as usize) > record.versions.len() {
        record.active_version = record.versions.len() as u32;
    }

    let plan_id = record.plan_id.clone();
    let contact_sheets = std::mem::take(&mut record.contact_sheets);
    record.updated_at_ms = chrono::Utc::now().timestamp_millis();

    let (snap, _) = transact_with_policy(state, &plan_id, true, move |_| {
        let snap = snapshot(&record, record.active_version)?;
        Ok((record, snap, ()))
    })
    .await?;

    if !contact_sheets.is_empty() {
        let _ = storyboard::save_contact_sheets_core(state, &plan_id, contact_sheets, true).await?;
    }

    Ok(snap)
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::services::video_studio::tests::{seed, test_state};
    use base64::Engine as _;

    #[tokio::test]
    async fn draft_bundle_export_and_import_round_trip_preserves_versions_and_sheets() {
        let src_dir = tempfile::tempdir().unwrap();
        let src_state = test_state(src_dir.path());
        seed(&src_state, "vp_cloud_rt").await;

        let jpeg_b64 = base64::engine::general_purpose::STANDARD.encode(b"\xff\xd8\xff\xe0bundle");
        let sheet = ContactSheetArtifact {
            sheet_id: "sheet_rt".to_owned(),
            asset_id: Some(PRIMARY_ASSET_ID.to_owned()),
            sampling_mode: agclio_video_plan::ShotSamplingMode::Auto,
            cols: 3,
            rows: 3,
            width: 960,
            height: 1704,
            mime_type: "image/jpeg".to_owned(),
            jpeg_base64: jpeg_b64.clone(),
            cells: vec![],
            created_at_ms: 1_700_000_000_000,
        };
        storyboard::save_contact_sheets_core(&src_state, "vp_cloud_rt", vec![sheet], true)
            .await
            .unwrap();

        let mut exported = export_bundle_core(&src_state, "vp_cloud_rt").await.unwrap();
        assert_eq!(exported.contact_sheets.len(), 1);
        assert_eq!(exported.contact_sheets[0].jpeg_base64, jpeg_b64);

        // Simulate restoring on another device with rewritten local URI.
        exported.probe.content_uri = Some("file:///data/user/0/app/files/video_imports/cloud_media/vp_cloud_rt/primary.mp4".to_owned());
        for v in &mut exported.versions {
            v.probe.content_uri = exported.probe.content_uri.clone();
        }

        let dst_dir = tempfile::tempdir().unwrap();
        let dst_state = test_state(dst_dir.path());
        let imported = import_bundle_core(&dst_state, exported).await.unwrap();
        assert_eq!(imported.plan_id, "vp_cloud_rt");
        assert_eq!(imported.active_version, 1);

        let restored_rec = required_record(&dst_state, "vp_cloud_rt").await.unwrap();
        assert_eq!(restored_rec.contact_sheets.len(), 1);
        assert!(restored_rec.contact_sheets[0].jpeg_base64.is_empty(), "blobs must re-externalize on disk");
        let (rehydrated, _, _) =
            storyboard::list_contact_sheets_core(&dst_state, "vp_cloud_rt", None, Some(4))
                .await
                .unwrap();
        assert_eq!(rehydrated[0].jpeg_base64, jpeg_b64);
    }
}
