use super::*;
use axum::body::to_bytes;
use tempfile::TempDir;

#[tokio::test]
async fn legacy_file_read_preserves_json_contract() {
    let dir = TempDir::new().unwrap();
    let root = dir.path().canonicalize().unwrap();
    let file = root.join("sample.txt");
    let original = b"hello\n\xff";
    fs::write(&file, original).unwrap();
    let response = file_read_under(&root, &file, false, &HeaderMap::new());
    assert_eq!(response.status(), StatusCode::OK);
    let body = to_bytes(response.into_body(), 65536).await.unwrap();
    let value: serde_json::Value = serde_json::from_slice(&body).unwrap();
    assert_eq!(
        value,
        json!({
            "success": true, "path": file.to_string_lossy(),
            "content": String::from_utf8_lossy(original), "size": original.len()
        })
    );
}

#[tokio::test]
async fn editor_text_hash_preserves_utf8_bom() {
    let dir = TempDir::new().unwrap();
    let root = dir.path().canonicalize().unwrap();
    let file = root.join("bom.txt");
    let original = b"\xef\xbb\xbfhello\n";
    fs::write(&file, original).unwrap();
    let response = file_read_under(&root, &file, true, &HeaderMap::new());
    assert_eq!(response.status(), StatusCode::OK);
    assert_eq!(
        response.headers()["X-Agclio-Text-Sha256"].to_str().unwrap(),
        digest(original)
    );
    assert_eq!(
        &to_bytes(response.into_body(), 1024).await.unwrap()[..],
        original
    );
}

#[tokio::test]
async fn editor_conditional_read_uses_exact_bytes_and_returns_changed_content() {
    let dir = TempDir::new().unwrap();
    let root = dir.path().canonicalize().unwrap();
    let file = root.join("text.txt");
    fs::write(&file, b"first").unwrap();
    let response = file_read_under(&root, &file, true, &HeaderMap::new());
    let mut headers = HeaderMap::new();
    headers.insert(
        header::IF_NONE_MATCH,
        response.headers()[header::ETAG].clone(),
    );
    let unchanged = file_read_under(&root, &file, true, &headers);
    assert_eq!(unchanged.status(), StatusCode::NOT_MODIFIED);
    assert!(
        to_bytes(unchanged.into_body(), 1024)
            .await
            .unwrap()
            .is_empty()
    );
    fs::write(&file, b"other").unwrap();
    let changed = file_read_under(&root, &file, true, &headers);
    assert_eq!(changed.status(), StatusCode::OK);
    assert_eq!(
        &to_bytes(changed.into_body(), 1024).await.unwrap()[..],
        b"other"
    );
}

#[tokio::test]
async fn scoped_editor_returns_display_paths_and_patches_under_root() {
    let dir = TempDir::new().unwrap();
    let root = dir.path().canonicalize().unwrap();
    let file = root.join("sample.txt");
    fs::write(&file, "alpha\nbeta").unwrap();
    let display = Path::new("/@agclio-guest/agclio-test/1:2/root");
    let response = file_tree_under(&root, &root, display, 2, true);
    assert_eq!(response.status(), StatusCode::OK);
    let bytes = to_bytes(response.into_body(), 65536).await.unwrap();
    let nodes: serde_json::Value = serde_json::from_slice(&bytes).unwrap();
    assert_eq!(nodes[0]["path"], json!(display.join("sample.txt")));
    let response = content_search_under(&root, &root, display, "beta", 10);
    let bytes = to_bytes(response.into_body(), 65536).await.unwrap();
    let matches: serde_json::Value = serde_json::from_slice(&bytes).unwrap();
    assert_eq!(
        matches[0],
        json!({"path":display.join("sample.txt"),"lineNumber":2,"lineText":"beta"})
    );
    let response = file_patch_under(
        &root,
        &file,
        &display.join("sample.txt"),
        FilePatchReq {
            project: None,
            path: display.join("sample.txt").to_string_lossy().into_owned(),
            old_text: None,
            new_text: None,
            start_line: Some(2),
            end_line: Some(2),
            replacement: Some("gamma".into()),
        },
    );
    assert_eq!(response.status(), StatusCode::OK);
    assert_eq!(fs::read_to_string(&file).unwrap(), "alpha\ngamma");
}

#[tokio::test]
async fn editor_save_conflicts_and_preserves_existing_content() {
    let dir = TempDir::new().unwrap();
    let file = dir.path().join("sample.txt");
    fs::write(&file, "disk").unwrap();
    let state = FsState {
        home_dir: dir.path().into(),
        workspace_dir: dir.path().into(),
        projects_dir: dir.path().into(),
    };
    let response = file_save(
        State(state.clone()),
        Json(FileSaveReq {
            project: None,
            path: file.to_string_lossy().into_owned(),
            content: "new".into(),
            expected_hash: Some(digest(b"old")),
            force: false,
        }),
    )
    .await;
    assert_eq!(response.status(), StatusCode::CONFLICT);
    assert_eq!(fs::read_to_string(&file).unwrap(), "disk");
    let response = file_save(
        State(state.clone()),
        Json(FileSaveReq {
            project: None,
            path: file.to_string_lossy().into_owned(),
            content: "new".into(),
            expected_hash: Some(digest(b"disk")),
            force: false,
        }),
    )
    .await;
    assert_eq!(response.status(), StatusCode::OK);
    let response = file_read(
        State(state),
        Query(FileReadQuery {
            project: None,
            path: file.to_string_lossy().into_owned(),
            android_compat: true,
        }),
        HeaderMap::new(),
    )
    .await;
    assert_eq!(response.headers()["X-File-Category"], "text");
    assert_eq!(
        &to_bytes(response.into_body(), 1024).await.unwrap()[..],
        b"new"
    );
}
