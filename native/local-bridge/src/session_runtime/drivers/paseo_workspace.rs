use crate::session_runtime::driver::DriverError;
use serde_json::Value;

pub(super) fn workspace_target<'a>(
    directory: &'a Value,
    requested: Option<&str>,
) -> Result<(&'a str, &'a str), DriverError> {
    let mut eligible = directory["entries"].as_array().into_iter().flatten().filter_map(|entry| {
        let id = entry["id"].as_str().filter(|value| !value.trim().is_empty())?;
        if requested.is_some_and(|wanted| wanted != id) { return None; }
        let cwd = ["workspaceDirectory", "projectRootPath"].iter()
            .filter_map(|field| entry[*field].as_str()).find(|path| !path.trim().is_empty())?;
        Some((cwd, id))
    });
    let chosen = eligible.next().ok_or_else(|| DriverError::bad_request("Choose a registered Paseo workspace"))?;
    if eligible.next().is_some() {
        return Err(DriverError::bad_request("Choose a Paseo workspace before starting a new agent"));
    }
    Ok(chosen)
}

#[cfg(test)]
mod workspace_tests {
    use super::*;
    use serde_json::json;

    #[test]
    fn paseo_uses_native_workspace_identity_and_directory_without_guessing() {
        let single = json!({"entries":[{"id":"workspace","workspaceDirectory":"/actual/worktree","projectRootPath":"/origin"}]});
        assert_eq!(workspace_target(&single, None).unwrap(), ("/actual/worktree", "workspace"));
        assert!(workspace_target(&single, Some("/actual/worktree")).is_err());
        let many = json!({"entries":[{"id":"first","workspaceDirectory":"/first"},{"id":"second","projectRootPath":"/second"}]});
        assert!(workspace_target(&many, None).is_err());
        assert_eq!(workspace_target(&many, Some("second")).unwrap(), ("/second", "second"));
    }
}
