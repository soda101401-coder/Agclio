use super::*;

pub(super) enum Move {
    Undo,
    Redo,
    Select(u32),
}

pub(super) async fn navigate(
    state: &VideoStudioState,
    id: &str,
    op: Move,
    expected: Option<u32>,
) -> Result<(PlanSnapshot, u32), EditError> {
    transact(state, id, move |loaded| {
        let mut record =
            loaded.ok_or_else(|| edit_error(StatusCode::NOT_FOUND, "Session not found"))?;
        let previous = record.active_version;
        if expected.is_some_and(|v| v != previous) {
            return Err(edit_error(
                StatusCode::CONFLICT,
                format!("Active version changed to {previous}; inspect before navigating"),
            ));
        }
        let target = match op {
            Move::Undo => {
                let v = record.parent(previous).ok_or_else(|| {
                    edit_error(StatusCode::BAD_REQUEST, "Already at initial version")
                })?;
                record.redo_versions.push(previous);
                v
            }
            Move::Redo => {
                let v = record
                    .redo_versions
                    .pop()
                    .ok_or_else(|| edit_error(StatusCode::BAD_REQUEST, "No version to redo"))?;
                if record.parent(v) != Some(previous) {
                    return Err(edit_error(StatusCode::CONFLICT, "Redo branch changed"));
                }
                v
            }
            Move::Select(v) => {
                if v != previous {
                    record.redo_versions.clear();
                }
                v
            }
        };
        record.active_version = target;
        let snap = snapshot(&record, target)?;
        record.updated_at_ms = chrono::Utc::now().timestamp_millis();
        Ok((record, snap, previous))
    })
    .await
}

pub(super) async fn activate_core(
    state: &VideoStudioState,
    id: &str,
    version: Option<u32>,
) -> Result<(PlanSnapshot, u32), EditError> {
    navigate(state, id, version.map_or(Move::Undo, Move::Select), None).await
}

pub(super) async fn redo_version(
    State(state): State<VideoStudioState>,
    AxumPath(plan_id): AxumPath<String>,
) -> Response {
    match navigate(&state, &plan_id, Move::Redo, None).await {
        Ok((snap, _)) => Json(snap).into_response(),
        Err(e) => edit_error_response(e),
    }
}

pub(super) async fn select_version(
    State(state): State<VideoStudioState>,
    AxumPath((plan_id, version)): AxumPath<(String, u32)>,
) -> Response {
    match activate_core(&state, &plan_id, Some(version)).await {
        Ok((snap, _)) => Json(snap).into_response(),
        Err(e) => edit_error_response(e),
    }
}

pub(super) async fn undo_version(
    State(state): State<VideoStudioState>,
    AxumPath(plan_id): AxumPath<String>,
) -> Response {
    match activate_core(&state, &plan_id, None).await {
        Ok((snap, _)) => Json(snap).into_response(),
        Err(e) => edit_error_response(e),
    }
}
