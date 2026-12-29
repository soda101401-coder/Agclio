//! Project only native, actually returned edit details into the common file-diff card.
use serde_json::{json, Value};

fn structured_patch(result: &Value) -> Option<String> {
    let hunks = result["structuredPatch"].as_array()?;
    if hunks.is_empty() { return None; }
    let mut diff = Vec::with_capacity(hunks.len());
    for hunk in hunks {
        let lines = hunk["lines"].as_array()?.iter().map(Value::as_str).collect::<Option<Vec<_>>>()?;
        diff.push(format!("@@ -{},{} +{},{} @@\n{}",
            hunk["oldStart"].as_u64()?, hunk["oldLines"].as_u64()?,
            hunk["newStart"].as_u64()?, hunk["newLines"].as_u64()?,
            lines.join("\n")));
    }
    Some(diff.join("\n"))
}

pub(super) fn native_file_diff(result: &Value) -> Option<Value> {
    let git = &result["gitDiff"];
    let path = result["filePath"].as_str().or_else(|| git["file"]["filePath"].as_str())
        .filter(|path| !path.is_empty())?;
    let diff = structured_patch(result).or_else(|| {
        git["patch"].as_str().filter(|patch| !patch.is_empty()).map(str::to_owned)
    })?;
    let kind = if result["type"] == "create" || git["status"] == "added" { "add" } else { "modify" };
    Some(json!([{"path":path,"changeType":kind,"diff":diff}]))
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn converts_only_real_hunks_or_native_git_patch() {
        let raw=json!({"filePath":"/file","structuredPatch":[
            {"oldStart":1,"oldLines":1,"newStart":1,"newLines":2,"lines":["-a","+b","+c"]}
        ]});
        assert_eq!(native_file_diff(&raw).unwrap()[0]["diff"],"@@ -1,1 +1,2 @@\n-a\n+b\n+c");
        let raw=json!({"filePath":"/file","type":"create","gitDiff":{"status":"added","patch":"@@ -0,0 +1,1 @@\n+x"}});
        assert_eq!(native_file_diff(&raw).unwrap()[0]["changeType"],"add");
        assert!(native_file_diff(&json!({"filePath":"/file","content":"not a diff","structuredPatch":[]})).is_none());
        assert!(native_file_diff(&json!({"structuredPatch":[{"oldStart":1}]})).is_none());
    }
}
