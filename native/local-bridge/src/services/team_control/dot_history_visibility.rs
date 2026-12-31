use super::{index_path, read_document};
use serde_json::Value;
use std::{io, path::Path};

/// The ordinary CLI history search never opens Dot message/remembered content.
pub(crate) fn history_hidden_native_ids(home: &Path) -> io::Result<std::collections::HashSet<String>> {
    let index = read_document(&index_path(home), Value::Null)?.value;
    let mut hidden = std::collections::HashSet::new();
    let mut add = |value: &Value| {
        hidden.extend(value.as_array().into_iter().flatten().filter_map(Value::as_str).map(str::to_owned));
    };
    add(&index["hiddenBackendConversationIds"]);
    for thread in index["threads"].as_array().into_iter().flatten() {
        add(&thread["boundBackendConversationIds"]);
        add(&thread["boundTeamRootIds"]);
    }
    // Room IDs themselves are not ordinary CLI sessions either.
    hidden.extend(index["threads"].as_array().into_iter().flatten().filter_map(|t|t["id"].as_str()).map(str::to_owned));
    Ok(hidden)
}
