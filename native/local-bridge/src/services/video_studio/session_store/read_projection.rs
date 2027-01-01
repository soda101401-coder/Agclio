//! Cold read projections only. A partial result is never published as a
//! SessionRecord; writers and portable bundles still load complete history.
use super::*;

async fn read_project<T: Send + 'static>(
    state: &VideoStudioState,
    id: &str,
    warm: impl Fn(&SessionRecord) -> Result<T, EditError> + Send,
    cold: impl FnOnce(&Path, &str) -> io::Result<Option<Result<T, EditError>>> + Send + 'static,
) -> Result<T, EditError> {
    if !valid_plan_id(id) {
        return Err(edit_error(StatusCode::BAD_REQUEST, "Invalid plan_id"));
    }
    let cached = { state.sessions.lock().await.get(id).cloned() };
    if let Some(record) = cached {
        return warm(&record);
    }
    // Same ownership fence as the existing full cold load: do not read a
    // partial project while a delete, restore or editor commit owns the draft.
    let lock = {
        let mut locks = state.mutations.lock().await;
        locks
            .entry(id.to_owned())
            .or_insert_with(|| Arc::new(Mutex::new(())))
            .clone()
    };
    let _writer = lock.lock().await;
    let cached = { state.sessions.lock().await.get(id).cloned() };
    if let Some(record) = cached {
        return warm(&record);
    }
    let dir = state.store_dir.clone();
    let owner = id.to_owned();
    tokio::task::spawn_blocking(move || cold(&dir, &owner))
        .await
        .map_err(|e| edit_error(StatusCode::BAD_REQUEST, format!("Load task failed: {e}")))?
        .map_err(|e| edit_error(StatusCode::BAD_REQUEST, format!("Failed to read session: {e}")))?
        .ok_or_else(|| edit_error(StatusCode::NOT_FOUND, format!("Session not found: {id}")))?
}

fn check_import(conn: &Connection, id: &str) -> io::Result<()> {
    if let Some(error) = import_error(conn, id)? {
        return Err(invalid(&format!("Legacy video draft {id} needs explicit recovery: {error}")));
    }
    Ok(())
}

fn check_history_counts(conn: &Connection, id: &str, vc: usize, rc: usize) -> io::Result<()> {
    // The primary keys can answer counts without deserializing the version or
    // request payloads. Do not silently serve a truncated project.
    let (actual_v, actual_r) = conn
        .query_row(
            "SELECT (SELECT COUNT(*) FROM video_session_versions WHERE plan_id=?1),
                    (SELECT COUNT(*) FROM video_session_requests WHERE plan_id=?1)",
            [id],
            |row| Ok((read_count(row, 0)?, read_count(row, 1)?)),
        )
        .map_err(sql)?;
    if (actual_v, actual_r) != (vc, rc) {
        return Err(invalid("inconsistent video draft history"));
    }
    Ok(())
}

fn load_snapshot(dir: &Path, id: &str, version: Option<u32>) -> io::Result<Option<Result<PlanSnapshot, EditError>>> {
    let Some(mut conn) = open_read(dir)? else { return Ok(None); };
    // All values for the response must come from one committed WAL snapshot.
    let tx = conn.transaction().map_err(sql)?;
    check_import(&tx, id)?;
    let head = tx
        .query_row(
            "SELECT active_version,version_count,request_count,parents,redo FROM video_sessions WHERE plan_id=?1",
            [id],
            |r| Ok((r.get::<_, u32>(0)?, read_count(r, 1)?, read_count(r, 2)?, r.get::<_, String>(3)?, r.get::<_, String>(4)?)),
        )
        .optional()
        .map_err(sql)?;
    let Some((active, vc, rc, parents, redo)) = head else { return Ok(None); };
    check_history_counts(&tx, id, vc, rc)?;
    let parents: Vec<Option<u32>> = decode(parents)?;
    let redo: Vec<u32> = decode(redo)?;
    let version = version.unwrap_or(active);
    // Preserve first matching version in ordinal order, exactly like SessionRecord::plan.
    let plan: Option<String> = tx
        .query_row(
            "SELECT payload FROM video_session_versions WHERE plan_id=?1 AND version=?2 ORDER BY ordinal LIMIT 1",
            params![id, version],
            |r| r.get(0),
        )
        .optional()
        .map_err(sql)?;
    let Some(plan) = plan else {
        return Ok(Some(Err(edit_error(StatusCode::NOT_FOUND, format!("Version not found: {version}")))));
    };
    let plan: EditPlan = decode(plan)?;
    if plan.plan_id != id || plan.version != version {
        return Err(invalid("inconsistent video draft history"));
    }
    // The legacy snapshot uses requests[version - 1] *in ordinal order*, not
    // the matching version row's ordinal. OFFSET preserves that contract even
    // for imported records with duplicate versions or non-contiguous ordinals.
    let request: Option<String> = tx
        .query_row(
            "SELECT payload FROM video_session_requests WHERE plan_id=?1 ORDER BY ordinal LIMIT 1 OFFSET ?2",
            params![id, version.saturating_sub(1)],
            |r| r.get(0),
        )
        .optional()
        .map_err(sql)?;
    let Some(request) = request else {
        return Ok(Some(Err(edit_error(StatusCode::INTERNAL_SERVER_ERROR, "Version request not found"))));
    };
    let request = decode(request)?;
    Ok(Some(Ok(PlanSnapshot::from_selected(id, active, vc, &parents, &redo, plan, request))))
}

pub(in crate::services::video_studio) async fn required_snapshot(
    state: &VideoStudioState,
    id: &str,
    version: Option<u32>,
) -> Result<PlanSnapshot, EditError> {
    read_project(
        state, id,
        |record| snapshot(record, version.unwrap_or(record.active_version)),
        move |dir, id| load_snapshot(dir, id, version),
    ).await
}

#[derive(Debug, Serialize)]
#[serde(rename_all = "camelCase")]
pub(in crate::services::video_studio) struct StoryboardProjection {
    plan_id: String,
    active_version: u32,
    shot_cards: Vec<ShotCard>,
    shot_sheet: Option<ShotSheet>,
    contact_sheet_count: usize,
}

fn load_storyboard(dir: &Path, id: &str) -> io::Result<Option<Result<StoryboardProjection, EditError>>> {
    let Some(mut conn) = open_read(dir)? else { return Ok(None); };
    let tx = conn.transaction().map_err(sql)?;
    check_import(&tx, id)?;
    let head = tx.query_row(
        "SELECT active_version,version_count,request_count,shot_cards,shot_sheet,contact_sheets
         FROM video_sessions WHERE plan_id=?1",
        [id],
        |r| Ok((r.get::<_, u32>(0)?, read_count(r, 1)?, read_count(r, 2)?,
            r.get::<_, String>(3)?, r.get::<_, String>(4)?, r.get::<_, String>(5)?)),
    ).optional().map_err(sql)?;
    let Some((active_version, vc, rc, cards, sheet, contacts)) = head else { return Ok(None); };
    check_history_counts(&tx, id, vc, rc)?;
    // Contact sheets are already externalized. Decode the existing metadata
    // only to preserve its validation and exact count; never read image files.
    let contacts: Vec<ContactSheetArtifact> = decode(contacts)?;
    Ok(Some(Ok(StoryboardProjection {
        plan_id: id.to_owned(), active_version,
        shot_cards: decode(cards)?, shot_sheet: decode(sheet)?,
        contact_sheet_count: contacts.len(),
    })))
}

pub(in crate::services::video_studio) async fn required_storyboard(
    state: &VideoStudioState,
    id: &str,
) -> Result<StoryboardProjection, EditError> {
    read_project(
        state, id,
        |record| Ok(StoryboardProjection {
            plan_id: record.plan_id.clone(), active_version: record.active_version,
            shot_cards: record.shot_cards.clone(), shot_sheet: record.shot_sheet.clone(),
            contact_sheet_count: record.contact_sheets.len(),
        }),
        load_storyboard,
    ).await
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::services::video_studio::tests::{seed, test_state};

    async fn long_fixture(state: &VideoStudioState) -> SessionRecord {
        seed(state, "draft").await;
        let old = required_record(state, "draft").await.unwrap();
        let mut record = old.clone();
        for version in 2..=96u32 {
            let mut request = old.requests[0].clone();
            request.override_pause_ms = Some(500 + u64::from(version));
            let plan = build_plan_with_assets(
                record.plan_id.clone(), version, &record.probe, &record.assets, &record.transcript, &request,
            );
            record.versions.push(plan);
            record.requests.push(request);
            record.parent_versions.push(Some(if version == 52 { 7 } else { version - 1 }));
        }
        record.active_version = 40;
        record.redo_versions = vec![41];
        record.shot_cards = vec![serde_json::from_value(json!({
            "shotId":"shot1","assetId":"primary","startMs":100,"endMs":1100,"summary":"fixture"
        })).unwrap()];
        record.shot_sheet = Some(serde_json::from_value(json!({"title":"fixture sheet","entries":[]})).unwrap());
        record.contact_sheets = vec![ContactSheetArtifact {
            sheet_id: "sheet_01".into(), asset_id: Some("primary".into()),
            sampling_mode: agclio_video_plan::ShotSamplingMode::Auto,
            cols: 3, rows: 3, width: 960, height: 1704, mime_type: "image/jpeg".into(),
            jpeg_base64: String::new(), cells: vec![], created_at_ms: 1_700_000_000_000,
        }];
        record.updated_at_ms += 1;
        persist(&state.store_dir, &record, Some(Stamp::of(&old)), false).unwrap();
        record
    }

    #[tokio::test]
    async fn cold_selected_version_and_storyboard_match_full_record_without_populating_cache() {
        let dir = tempfile::tempdir().unwrap();
        let writer = test_state(dir.path());
        let record = long_fixture(&writer).await;
        let cold = test_state(dir.path());
        for (request, expected) in [(None, 40), (Some(52), 52), (Some(1), 1)] {
            let actual = required_snapshot(&cold, "draft", request).await.unwrap();
            assert_eq!(json!(actual), json!(snapshot(&record, expected).unwrap()));
        }
        let expected = json!({"planId":record.plan_id,"activeVersion":record.active_version,
            "shotCards":record.shot_cards,"shotSheet":record.shot_sheet,"contactSheetCount":record.contact_sheets.len()});
        assert_eq!(json!(required_storyboard(&cold, "draft").await.unwrap()), expected);
        assert!(cold.sessions.lock().await.is_empty(), "partial reads are not a second cache");
        // The real writer still loads all immutable history, appends and publishes.
        let (saved, _) = apply_patch_core(&cold, "draft", EditPatch::default()).await.unwrap();
        assert_eq!(saved.version_count, 97);
        assert_eq!(saved.parent_version, Some(40));
        let warm = required_snapshot(&cold, "draft", None).await.unwrap();
        assert_eq!(json!(warm), json!(snapshot(&load(&cold.store_dir,"draft").unwrap().unwrap(),saved.active_version).unwrap()));
    }

    #[tokio::test]
    async fn cold_projection_does_not_decode_unrequested_history_or_head_fields_but_writes_still_refuse_corruption() {
        let dir = tempfile::tempdir().unwrap();
        let writer = test_state(dir.path());
        let record = long_fixture(&writer).await;
        let conn = app_db::open_write(&writer.store_dir).unwrap();
        // 94 out of 96 plan rows and 94 request rows are unreadable. Both
        // selected snapshots and storyboard should need no other payload.
        assert_eq!(conn.execute(
            "UPDATE video_session_versions SET payload='broken' WHERE plan_id='draft' AND version NOT IN (40,52)",[]
        ).unwrap(),94);
        assert_eq!(conn.execute(
            "UPDATE video_session_requests SET payload='broken' WHERE plan_id='draft' AND ordinal NOT IN (39,51)",[]
        ).unwrap(),94);
        conn.execute("UPDATE video_sessions SET assets='broken',transcript='broken',asset_transcripts='broken' WHERE plan_id='draft'",[]).unwrap();
        let cold = test_state(dir.path());
        assert_eq!(json!(required_snapshot(&cold,"draft",None).await.unwrap()),json!(snapshot(&record,40).unwrap()));
        assert_eq!(json!(required_snapshot(&cold,"draft",Some(52)).await.unwrap()),json!(snapshot(&record,52).unwrap()));
        assert_eq!(json!(required_storyboard(&cold,"draft").await.unwrap())["contactSheetCount"],1);
        assert!(required_snapshot(&cold,"draft",Some(3)).await.is_err(),"requesting the broken historical plan must fail");
        // A correct plan paired with an invalid selected request must also fail.
        conn.execute("UPDATE video_session_requests SET payload='broken' WHERE plan_id='draft' AND ordinal=51",[]).unwrap();
        assert!(required_snapshot(&cold,"draft",Some(52)).await.is_err());
        assert!(cold.sessions.lock().await.is_empty());
        assert!(apply_patch_core(&cold,"draft",EditPatch::default()).await.is_err(),"full write still validates every row");
        assert_eq!(conn.query_row("SELECT version_count FROM video_sessions WHERE plan_id='draft'",[],|r|r.get::<_,u32>(0)).unwrap(),96);
        assert_eq!(conn.query_row("SELECT payload FROM video_session_versions WHERE plan_id='draft' AND version=3",[],|r|r.get::<_,String>(0)).unwrap(),"broken");
        assert!(cold.sessions.lock().await.is_empty());
    }

    #[tokio::test]
    async fn cold_projection_keeps_import_request_order_and_reports_missing_or_mismatched_rows() {
        let dir = tempfile::tempdir().unwrap();
        let writer = test_state(dir.path());
        let old = long_fixture(&writer).await;
        let mut record = old.clone();
        // Old imported drafts may contain repeated version numbers. The plan
        // uses the first matching row, but request uses version - 1 in order.
        record.versions[41].version = 40;
        persist(&writer.store_dir, &record, Some(Stamp::of(&old)), true).unwrap();
        let conn = app_db::open_write(&writer.store_dir).unwrap();
        conn.execute("UPDATE video_session_requests SET ordinal=ordinal+1000 WHERE plan_id='draft'",[]).unwrap();
        let cold = test_state(dir.path());
        assert_eq!(json!(required_snapshot(&cold,"draft",Some(40)).await.unwrap()),json!(snapshot(&record,40).unwrap()));
        assert_eq!(required_snapshot(&cold,"draft",Some(999)).await.unwrap_err().0,StatusCode::NOT_FOUND);
        assert_eq!(required_snapshot(&cold,"absent",None).await.unwrap_err().0,StatusCode::NOT_FOUND);
        // A missing row with an unchanged declared count is still corruption.
        conn.execute("DELETE FROM video_session_requests WHERE plan_id='draft' AND ordinal=1095",[]).unwrap();
        assert_eq!(required_snapshot(&cold,"draft",None).await.unwrap_err().0,StatusCode::BAD_REQUEST);
        // Even if declared count is adjusted, version 96 lacks its request.
        conn.execute("UPDATE video_sessions SET request_count=95 WHERE plan_id='draft'",[]).unwrap();
        assert_eq!(required_snapshot(&cold,"draft",Some(96)).await.unwrap_err().0,StatusCode::INTERNAL_SERVER_ERROR);
        let mut wrong_owner = record.plan(40).unwrap().clone();
        wrong_owner.plan_id = "another".into();
        conn.execute("UPDATE video_session_versions SET payload=?1 WHERE plan_id='draft' AND ordinal=39",
            params![encode(&wrong_owner).unwrap()]).unwrap();
        assert_eq!(required_snapshot(&cold,"draft",None).await.unwrap_err().0,StatusCode::BAD_REQUEST);
    }

    #[tokio::test]
    async fn first_projection_uses_existing_one_time_legacy_migration_and_never_replays_backup() {
        let source = tempfile::tempdir().unwrap();
        let src = test_state(source.path());
        seed(&src, "legacy").await;
        let legacy = required_record(&src, "legacy").await.unwrap();
        let dir = tempfile::tempdir().unwrap();
        let cold = test_state(dir.path());
        fs::create_dir_all(&cold.store_dir).unwrap();
        fs::write(cold.store_dir.join("legacy.json"), encode(&legacy).unwrap()).unwrap();
        fs::write(cold.store_dir.join("corrupt.json"), "{").unwrap();
        assert_eq!(json!(required_snapshot(&cold,"legacy",None).await.unwrap()),json!(snapshot(&legacy,1).unwrap()));
        assert!(marker_exists(&cold.store_dir).unwrap());
        assert!(required_storyboard(&cold,"corrupt").await.is_err());
        assert!(delete(&cold.store_dir,"legacy").unwrap());
        assert!(cold.store_dir.join("legacy.json").is_file());
        assert_eq!(required_snapshot(&cold,"legacy",None).await.unwrap_err().0,StatusCode::NOT_FOUND);
        fs::remove_file(app_db::path(&cold.store_dir)).unwrap();
        assert!(required_snapshot(&cold,"legacy",None).await.is_err());
        assert!(cold.sessions.lock().await.is_empty());
    }
}
