//! Reusable editing workflow recipes (macros) for `video_studio`.
//!
//! Inspired by `pocketscreen/Macro.kt` and `agent-vscreen/VScreenMap.kt`:
//! Separates reusable knowledge into two layers inside one recipe:
//! 1. `outputTemplate`: aspect ratio, canvas layout, subtitle/layout presets, audio & transition defaults.
//! 2. `workflowSteps`: reusable editing playbooks (how to split copy, select shots, match actions, and QA).

use super::*;
use std::collections::BTreeMap;

const RECIPES_FILE: &str = "video_workflow_recipes.json";
const MAX_RECIPES: usize = 128;

#[derive(Debug, Clone, Serialize, Deserialize, Default)]
#[serde(rename_all = "camelCase")]
struct RecipeStore {
    #[serde(default)]
    recipes: BTreeMap<String, WorkflowRecipe>,
}

#[derive(Debug, Clone, Serialize, Deserialize, Default)]
#[serde(rename_all = "camelCase")]
pub(super) struct OutputTemplate {
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub aspect_ratio: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub canvas_layout: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub layout_preset: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub caption_preset: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub short_form_preset: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub reference_audio: Option<bool>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub color_grade: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub transition_style: Option<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub(super) struct WorkflowRecipe {
    #[serde(default)]
    pub recipe_id: String,
    pub name: String,
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub tags: Vec<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub output_template: Option<OutputTemplate>,
    #[serde(default)]
    pub workflow_steps: Vec<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub notes: Option<String>,
    #[serde(default)]
    pub updated_at_ms: i64,
}

fn sanitize_recipe_id(raw: &str, fallback_name: &str) -> String {
    let source = if raw.trim().is_empty() {
        fallback_name
    } else {
        raw
    };
    let cleaned: String = source
        .trim()
        .chars()
        .map(|c| {
            if c.is_ascii_alphanumeric() || c == '-' || c == '_' {
                c.to_ascii_lowercase()
            } else if c.is_whitespace() {
                '_'
            } else {
                // Keep CJK / non-ASCII alphanumerics by hashing below if empty.
                '\0'
            }
        })
        .filter(|&c| c != '\0')
        .take(48)
        .collect();
    if !cleaned.is_empty() {
        return cleaned;
    }
    let mut hash: u64 = 0xcbf2_9ce4_8422_2325;
    for b in source.as_bytes() {
        hash ^= u64::from(*b);
        hash = hash.wrapping_mul(0x0000_0100_0000_01b3);
    }
    format!("recipe_{hash:012x}")
}

fn recipes_path(store_dir: &Path) -> PathBuf {
    store_dir.join(RECIPES_FILE)
}

fn load_store_sync(path: &Path) -> RecipeStore {
    let Ok(bytes) = fs::read(path) else {
        return RecipeStore::default();
    };
    serde_json::from_slice(&bytes).unwrap_or_default()
}

fn save_store_sync(path: &Path, store: &RecipeStore) -> io::Result<()> {
    if let Some(parent) = path.parent() {
        fs::create_dir_all(parent)?;
    }
    let tmp = path.with_extension("json.tmp");
    let data = serde_json::to_vec_pretty(store)
        .map_err(|e| io::Error::new(io::ErrorKind::InvalidData, e))?;
    fs::write(&tmp, data)?;
    fs::rename(&tmp, path)?;
    Ok(())
}

pub(super) async fn save_recipe(
    state: &VideoStudioState,
    mut recipe: WorkflowRecipe,
) -> Result<WorkflowRecipe, EditError> {
    recipe.name = recipe.name.trim().to_owned();
    if recipe.name.is_empty() {
        return Err(edit_error(
            StatusCode::BAD_REQUEST,
            "Recipe name must not be empty",
        ));
    }
    recipe.workflow_steps = recipe
        .workflow_steps
        .into_iter()
        .map(|s| s.trim().to_owned())
        .filter(|s| !s.is_empty())
        .take(32)
        .collect();
    recipe.tags = recipe
        .tags
        .into_iter()
        .map(|t| t.trim().to_owned())
        .filter(|t| !t.is_empty())
        .take(16)
        .collect();
    recipe.recipe_id = sanitize_recipe_id(&recipe.recipe_id, &recipe.name);
    recipe.updated_at_ms = chrono::Utc::now().timestamp_millis();

    let _guard = state.asset_memory_lock.lock().await;
    let path = recipes_path(&state.store_dir);
    let saved = recipe.clone();
    tokio::task::spawn_blocking(move || -> io::Result<()> {
        let mut store = load_store_sync(&path);
        store.recipes.insert(recipe.recipe_id.clone(), recipe);
        if store.recipes.len() > MAX_RECIPES {
            let mut by_age: Vec<(String, i64)> = store
                .recipes
                .iter()
                .map(|(k, v)| (k.clone(), v.updated_at_ms))
                .collect();
            by_age.sort_by_key(|(_, ts)| *ts);
            let drop_n = store.recipes.len().saturating_sub(MAX_RECIPES);
            for (k, _) in by_age.into_iter().take(drop_n) {
                store.recipes.remove(&k);
            }
        }
        save_store_sync(&path, &store)
    })
    .await
    .map_err(|e| edit_error(StatusCode::INTERNAL_SERVER_ERROR, format!("Recipe I/O join: {e}")))?
    .map_err(|e| edit_error(StatusCode::INTERNAL_SERVER_ERROR, format!("Save recipe failed: {e}")))?;

    Ok(saved)
}

pub(super) async fn list_recipes(
    state: &VideoStudioState,
    tag: Option<&str>,
) -> Vec<WorkflowRecipe> {
    let needle = tag.map(|t| t.trim().to_lowercase()).filter(|t| !t.is_empty());
    let _guard = state.asset_memory_lock.lock().await;
    let path = recipes_path(&state.store_dir);
    tokio::task::spawn_blocking(move || {
        let store = load_store_sync(&path);
        let mut list: Vec<WorkflowRecipe> = store
            .recipes
            .into_values()
            .filter(|r| {
                needle.as_ref().is_none_or(|n| {
                    r.name.to_lowercase().contains(n)
                        || r.tags.iter().any(|t| t.to_lowercase().contains(n))
                })
            })
            .collect();
        list.sort_by(|a, b| b.updated_at_ms.cmp(&a.updated_at_ms));
        list
    })
    .await
    .unwrap_or_default()
}

pub(super) async fn get_recipe(
    state: &VideoStudioState,
    recipe_id: &str,
) -> Option<WorkflowRecipe> {
    let key = recipe_id.trim().to_owned();
    if key.is_empty() {
        return None;
    }
    let _guard = state.asset_memory_lock.lock().await;
    let path = recipes_path(&state.store_dir);
    tokio::task::spawn_blocking(move || {
        let store = load_store_sync(&path);
        store.recipes.get(&key).cloned()
    })
    .await
    .ok()
    .flatten()
}

pub(super) async fn delete_recipe(
    state: &VideoStudioState,
    recipe_id: &str,
) -> Result<bool, EditError> {
    let key = recipe_id.trim().to_owned();
    if key.is_empty() {
        return Err(edit_error(StatusCode::BAD_REQUEST, "recipeId is required"));
    }
    let _guard = state.asset_memory_lock.lock().await;
    let path = recipes_path(&state.store_dir);
    tokio::task::spawn_blocking(move || -> io::Result<bool> {
        let mut store = load_store_sync(&path);
        let removed = store.recipes.remove(&key).is_some();
        if removed {
            save_store_sync(&path, &store)?;
        }
        Ok(removed)
    })
    .await
    .map_err(|e| edit_error(StatusCode::INTERNAL_SERVER_ERROR, format!("Recipe I/O join: {e}")))?
    .map_err(|e| edit_error(StatusCode::INTERNAL_SERVER_ERROR, format!("Delete recipe failed: {e}")))
}

/// Compact summary index for `get_edit_brief` auto-injection (avoids extra discovery turns).
pub(super) fn compact_recipe_index(recipes: &[WorkflowRecipe]) -> Vec<Value> {
    recipes
        .iter()
        .take(12)
        .map(|r| {
            json!({
                "recipeId": r.recipe_id,
                "name": r.name,
                "tags": r.tags,
                "stepCount": r.workflow_steps.len(),
                "hasOutputTemplate": r.output_template.is_some(),
            })
        })
        .collect()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn sanitize_recipe_id_handles_cjk_and_ascii() {
        assert_eq!(sanitize_recipe_id("", "Qipao Feed Ad"), "qipao_feed_ad");
        let cjk = sanitize_recipe_id("", "旗袍上下分屏广告");
        assert!(cjk.starts_with("recipe_"));
        assert_eq!(cjk, sanitize_recipe_id("", "旗袍上下分屏广告"));
    }
}
