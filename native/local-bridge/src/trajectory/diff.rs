use crate::trajectory::types::{
    ExtractedFileDiff, FileChangeType, RawCodeAction, RawFileChange, RawReplacementChunk,
    RawStep, RawUnifiedDiff, RawWriteToFile, UnifiedDiffLineType,
};
use serde_json::Value;

pub fn strip_file_scheme(raw: &str) -> String {
    let trimmed = raw.trim();
    if let Some(rest) = trimmed.strip_prefix("file://") {
        rest.to_string()
    } else {
        trimmed.to_string()
    }
}

pub fn basename(path: &str) -> String {
    let clean = strip_file_scheme(path);
    clean
        .rsplit(['/', '\\'])
        .find(|s| !s.is_empty())
        .unwrap_or(&clean)
        .to_string()
}

fn render_unified_diff(diff: &RawUnifiedDiff) -> (String, i32, i32) {
    let mut additions = 0i32;
    let mut deletions = 0i32;
    let mut out = String::new();
    for line in &diff.lines {
        match line.line_type {
            UnifiedDiffLineType::Insert => {
                additions += 1;
                out.push('+');
                out.push_str(&line.text);
                out.push('\n');
            }
            UnifiedDiffLineType::Delete => {
                deletions += 1;
                out.push('-');
                out.push_str(&line.text);
                out.push('\n');
            }
            UnifiedDiffLineType::Unchanged | UnifiedDiffLineType::Unspecified | UnifiedDiffLineType::Unknown => {
                out.push(' ');
                out.push_str(&line.text);
                out.push('\n');
            }
        }
    }
    (out.trim_end_matches('\n').to_string(), additions, deletions)
}

fn render_replacement_chunks(chunks: &[RawReplacementChunk]) -> (String, i32, i32) {
    let mut additions = 0i32;
    let mut deletions = 0i32;
    let mut parts = Vec::new();
    for chunk in chunks {
        let mut hunk = String::new();
        if chunk.start_line > 0 {
            hunk.push_str(&format!("@@ -{},{} @@\n", chunk.start_line, chunk.end_line.max(chunk.start_line)));
        }
        if !chunk.target_content.is_empty() {
            for line in chunk.target_content.lines() {
                deletions += 1;
                hunk.push('-');
                hunk.push_str(line);
                hunk.push('\n');
            }
        }
        if !chunk.replacement_content.is_empty() {
            for line in chunk.replacement_content.lines() {
                additions += 1;
                hunk.push('+');
                hunk.push_str(line);
                hunk.push('\n');
            }
        }
        if !hunk.is_empty() {
            parts.push(hunk.trim_end_matches('\n').to_string());
        }
    }
    (parts.join("\n"), additions, deletions)
}

fn nested_str<'a>(val: &'a Value, path: &[&str]) -> Option<&'a str> {
    let mut cur = val;
    for key in path {
        cur = cur.get(*key)?;
    }
    cur.as_str().map(str::trim).filter(|s| !s.is_empty())
}

fn extract_from_code_action(action: &RawCodeAction) -> Option<ExtractedFileDiff> {
    let mut path = String::new();
    let mut change_type = "modify";
    let mut unified_from_result: Option<RawUnifiedDiff> = None;

    if let Some(res) = &action.action_result {
        if let Some(edit) = res.get("edit") {
            if let Some(uri) = nested_str(edit, &["absoluteUri"])
                .or_else(|| nested_str(edit, &["absolute_uri"]))
                .or_else(|| nested_str(edit, &["absolutePathMigrateMeToUri"]))
                .or_else(|| nested_str(edit, &["absolute_path_migrate_me_to_uri"]))
            {
                path = strip_file_scheme(uri);
            }
            if let Some(diff_val) = edit.get("diff") {
                if let Some(ud_val) = diff_val.get("unifiedDiff").or_else(|| diff_val.get("unified_diff")) {
                    unified_from_result = serde_json::from_value(ud_val.clone()).ok();
                }
            }
        }
    }

    if let Some(spec) = &action.action_spec {
        if spec.get("createFile").is_some() || spec.get("create_file").is_some() {
            change_type = "create";
            if path.is_empty() {
                if let Some(uri) = nested_str(spec, &["createFile", "path", "absoluteUri"])
                    .or_else(|| nested_str(spec, &["create_file", "path", "absolute_uri"]))
                {
                    path = strip_file_scheme(uri);
                }
            }
        } else if spec.get("deleteFile").is_some() || spec.get("delete_file").is_some() {
            change_type = "delete";
            if path.is_empty() {
                if let Some(uri) = nested_str(spec, &["deleteFile", "path", "absoluteUri"])
                    .or_else(|| nested_str(spec, &["delete_file", "path", "absolute_uri"]))
                {
                    path = strip_file_scheme(uri);
                }
            }
        } else if path.is_empty() {
            if let Some(uri) = nested_str(spec, &["command", "file", "absoluteUri"])
                .or_else(|| nested_str(spec, &["command", "file_", "absolute_uri"]))
                .or_else(|| nested_str(spec, &["sed", "path", "absoluteUri"]))
                .or_else(|| nested_str(spec, &["sed", "path", "absolute_uri"]))
            {
                path = strip_file_scheme(uri);
            }
        }
    }

    let (unified_diff, mut additions, mut deletions) = if let Some(ud) = unified_from_result.as_ref().filter(|u| !u.lines.is_empty()) {
        render_unified_diff(ud)
    } else {
        let chunks: Vec<RawReplacementChunk> = action
            .replacement_infos
            .iter()
            .filter_map(|i| i.original_chunk.clone())
            .collect();
        render_replacement_chunks(&chunks)
    };

    if let Some(stats) = &action.diff_stats {
        if additions == 0 && deletions == 0 {
            additions = stats.additions.max(0);
            deletions = stats.deletions.max(0);
        }
    }

    if path.is_empty() && unified_diff.is_empty() && additions == 0 && deletions == 0 {
        return None;
    }

    Some(ExtractedFileDiff {
        path,
        change_type: change_type.to_string(),
        additions,
        deletions,
        unified_diff,
    })
}

fn extract_from_write_to_file(write: &RawWriteToFile) -> Option<ExtractedFileDiff> {
    let path = strip_file_scheme(&write.target_file_uri);
    let change_type = if write.file_created { "create" } else { "modify" };
    let (unified_diff, additions, deletions) = if let Some(ud) = write
        .diff
        .as_ref()
        .and_then(|d| d.unified_diff.as_ref())
        .filter(|u| !u.lines.is_empty())
    {
        render_unified_diff(ud)
    } else if !write.code_content.is_empty() {
        let joined = write.code_content.join("\n");
        let lines: Vec<String> = joined.lines().map(|l| format!("+{l}")).collect();
        let add_count = lines.len() as i32;
        (lines.join("\n"), add_count, 0)
    } else {
        (String::new(), 0, 0)
    };

    if path.is_empty() && unified_diff.is_empty() {
        return None;
    }

    Some(ExtractedFileDiff {
        path,
        change_type: change_type.to_string(),
        additions,
        deletions,
        unified_diff,
    })
}

fn extract_from_file_change(fc: &RawFileChange) -> Option<ExtractedFileDiff> {
    let path = strip_file_scheme(&fc.absolute_path_uri);
    let change_type = match fc.file_change_type {
        FileChangeType::Create => "create",
        FileChangeType::Delete => "delete",
        FileChangeType::Modify | FileChangeType::Unspecified | FileChangeType::Unknown => "modify",
    };
    let (unified_diff, additions, deletions) = if let Some(ud) = fc
        .diff
        .as_ref()
        .and_then(|d| d.unified_diff.as_ref())
        .filter(|u| !u.lines.is_empty())
    {
        render_unified_diff(ud)
    } else if !fc.replacement_chunks.is_empty() {
        render_replacement_chunks(&fc.replacement_chunks)
    } else {
        (String::new(), 0, 0)
    };

    if path.is_empty() && unified_diff.is_empty() {
        return None;
    }

    Some(ExtractedFileDiff {
        path,
        change_type: change_type.to_string(),
        additions,
        deletions,
        unified_diff,
    })
}

pub fn extract_file_diff(step: &RawStep) -> Option<ExtractedFileDiff> {
    if let Some(ca) = &step.code_action {
        if let Some(diff) = extract_from_code_action(ca) {
            return Some(diff);
        }
    }
    if let Some(wt) = &step.write_to_file {
        if let Some(diff) = extract_from_write_to_file(wt) {
            return Some(diff);
        }
    }
    if let Some(fc) = &step.file_change {
        if let Some(diff) = extract_from_file_change(fc) {
            return Some(diff);
        }
    }
    None
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::trajectory::types::{RawDiff, RawUnifiedDiffLine};

    #[test]
    fn extracts_unified_diff_from_file_change() {
        let step = RawStep {
            file_change: Some(RawFileChange {
                absolute_path_uri: "file:///workspace/src/app.kt".to_string(),
                file_change_type: FileChangeType::Modify,
                diff: Some(RawDiff {
                    unified_diff: Some(RawUnifiedDiff {
                        lines: vec![
                            RawUnifiedDiffLine {
                                line_type: UnifiedDiffLineType::Unchanged,
                                text: "val a = 1".to_string(),
                            },
                            RawUnifiedDiffLine {
                                line_type: UnifiedDiffLineType::Delete,
                                text: "val b = 2".to_string(),
                            },
                            RawUnifiedDiffLine {
                                line_type: UnifiedDiffLineType::Insert,
                                text: "val b = 3".to_string(),
                            },
                        ],
                    }),
                }),
                ..Default::default()
            }),
            ..Default::default()
        };

        let diff = extract_file_diff(&step).expect("expected diff");
        assert_eq!(diff.path, "/workspace/src/app.kt");
        assert_eq!(diff.change_type, "modify");
        assert_eq!(diff.additions, 1);
        assert_eq!(diff.deletions, 1);
        assert!(diff.unified_diff.contains("-val b = 2"));
        assert!(diff.unified_diff.contains("+val b = 3"));
    }

    #[test]
    fn falls_back_to_replacement_chunks_when_unified_diff_missing() {
        let step = RawStep {
            file_change: Some(RawFileChange {
                absolute_path_uri: "file:///workspace/README.md".to_string(),
                file_change_type: FileChangeType::Modify,
                replacement_chunks: vec![RawReplacementChunk {
                    target_content: "old line".to_string(),
                    replacement_content: "new line 1\nnew line 2".to_string(),
                    start_line: 10,
                    end_line: 10,
                }],
                ..Default::default()
            }),
            ..Default::default()
        };

        let diff = extract_file_diff(&step).expect("expected chunk diff");
        assert_eq!(diff.additions, 2);
        assert_eq!(diff.deletions, 1);
        assert!(diff.unified_diff.contains("@@ -10,10 @@"));
    }

    #[test]
    fn extracts_write_to_file_creation_without_unified_diff() {
        let step = RawStep {
            write_to_file: Some(RawWriteToFile {
                target_file_uri: "file:///tmp/hello.rs".to_string(),
                code_content: vec!["fn main() {".to_string(), "}".to_string()],
                file_created: true,
                diff: None,
            }),
            ..Default::default()
        };

        let diff = extract_file_diff(&step).expect("expected create diff");
        assert_eq!(diff.path, "/tmp/hello.rs");
        assert_eq!(diff.change_type, "create");
        assert_eq!(diff.additions, 2);
        assert_eq!(diff.deletions, 0);
    }
}
