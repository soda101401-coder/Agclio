//! Reusable custom editing templates (recipes) for `video_studio`.
//!
//! Inspired by `pocketscreen/Macro.kt` and `agent-vscreen/VScreenMap.kt`:
//! Separates reusable knowledge into two layers inside one custom template:
//! 1. `outputTemplate`: strongly-typed deterministic layout, aspect ratio, caption typography
//!    (including calibrated `CaptionLayout` coordinates/lock), audio ducking, and editing style
//!    that can be snapshotted from any finished `EditPlan` (`fromVersion`) and atomically
//!    applied to new projects via `apply_recipe`.
//! 2. `workflowSteps` + soft style guidance (`colorGrade`, `transitionStyle`, `notes`):
//!    structured playbook fed directly to the model so it follows the user's exact format
//!    while adapting shot selection and pacing to fresh footage.

use super::*;
use agclio_video_plan::{
    framing::CanvasLayout, AspectRatio, AudioDuckingConfig, CaptionPreset, CaptionStyleConfig,
    model::LayoutPreset, EditPatch, EditRequest, EditStyle, ShortFormPreset,
};
use std::collections::BTreeMap;

const RECIPES_FILE: &str = "video_workflow_recipes.json";
const MAX_RECIPES: usize = 128;

#[derive(Debug, Clone, Serialize, Deserialize, Default)]
#[serde(rename_all = "camelCase")]
struct RecipeStore {
    #[serde(default)]
    recipes: BTreeMap<String, WorkflowRecipe>,
}

#[derive(Debug, Clone, Serialize, Deserialize, Default, PartialEq)]
#[serde(rename_all = "camelCase")]
pub(super) struct OutputTemplate {
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub aspect_ratio: Option<AspectRatio>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub canvas_layout: Option<CanvasLayout>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub layout_preset: Option<LayoutPreset>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub caption_preset: Option<CaptionPreset>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub caption_style: Option<CaptionStyleConfig>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub caption_font_id: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub apply_font_to_titles: Option<bool>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub short_form_preset: Option<ShortFormPreset>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub style: Option<EditStyle>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub reference_audio: Option<bool>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub ducking: Option<AudioDuckingConfig>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub voice_denoise: Option<bool>,
    /// Soft visual guidance for per-clip grading (e.g. `"warm"`, `"cinematic"`, `"clean"`).
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub color_grade: Option<String>,
    /// Soft visual guidance for default transitions (e.g. `"none"`, `"cross_fade"`, `"dip_black"`).
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub transition_style: Option<String>,
}

impl OutputTemplate {
    /// Snapshots deterministic layout, typography, preset, and audio defaults from an `EditRequest`.
    pub(super) fn from_request(req: &EditRequest) -> Self {
        let layout_preset = req
            .caption_style
            .as_ref()
            .and_then(|s| s.layout.as_ref())
            .map(|l| l.preset);
        Self {
            aspect_ratio: Some(req.aspect_ratio),
            canvas_layout: Some(req.canvas_layout),
            layout_preset,
            caption_preset: Some(req.caption_preset),
            caption_style: req.caption_style.clone(),
            caption_font_id: req.caption_font_id.clone(),
            apply_font_to_titles: Some(req.apply_font_to_titles),
            short_form_preset: (req.short_form_preset != ShortFormPreset::None)
                .then_some(req.short_form_preset),
            style: Some(req.style),
            reference_audio: Some(req.reference_audio),
            ducking: Some(req.ducking.clone()),
            voice_denoise: Some(req.voice_denoise),
            color_grade: None,
            transition_style: None,
        }
    }

    /// Overlays explicit user-supplied overrides onto a base template (e.g. captured from a plan).
    pub(super) fn merge_overrides(mut base: Self, overrides: Self) -> Self {
        if overrides.aspect_ratio.is_some() {
            base.aspect_ratio = overrides.aspect_ratio;
        }
        if overrides.canvas_layout.is_some() {
            base.canvas_layout = overrides.canvas_layout;
        }
        if overrides.layout_preset.is_some() {
            base.layout_preset = overrides.layout_preset;
        }
        if overrides.caption_preset.is_some() {
            base.caption_preset = overrides.caption_preset;
        }
        if overrides.caption_style.is_some() {
            base.caption_style = overrides.caption_style;
        }
        if overrides.caption_font_id.is_some() {
            base.caption_font_id = overrides.caption_font_id;
        }
        if overrides.apply_font_to_titles.is_some() {
            base.apply_font_to_titles = overrides.apply_font_to_titles;
        }
        if overrides.short_form_preset.is_some() {
            base.short_form_preset = overrides.short_form_preset;
        }
        if overrides.style.is_some() {
            base.style = overrides.style;
        }
        if overrides.reference_audio.is_some() {
            base.reference_audio = overrides.reference_audio;
        }
        if overrides.ducking.is_some() {
            base.ducking = overrides.ducking;
        }
        if overrides.voice_denoise.is_some() {
            base.voice_denoise = overrides.voice_denoise;
        }
        if overrides.color_grade.is_some() {
            base.color_grade = overrides.color_grade;
        }
        if overrides.transition_style.is_some() {
            base.transition_style = overrides.transition_style;
        }
        base
    }

    /// Converts deterministic template settings into an atomic `EditPatch`.
    /// Returns `(None, [])` when the template only contains soft guidance fields.
    pub(super) fn to_edit_patch(&self) -> (Option<EditPatch>, Vec<&'static str>) {
        let mut patch = EditPatch::default();
        let mut applied = Vec::new();

        if let Some(preset) = self.short_form_preset {
            patch.short_form_preset = Some(preset);
            applied.push("shortFormPreset");
        }
        if let Some(style) = self.style {
            patch.style = Some(style);
            applied.push("style");
        }
        if let Some(aspect) = self.aspect_ratio {
            patch.aspect_ratio = Some(aspect);
            applied.push("aspectRatio");
        }
        if let Some(canvas) = self.canvas_layout {
            patch.canvas_layout = Some(canvas);
            applied.push("canvasLayout");
        }
        if let Some(caption) = self.caption_preset {
            patch.caption_preset = Some(caption);
            applied.push("captionPreset");
        }
        if let Some(caption_style) = &self.caption_style {
            patch.caption_style = Some(caption_style.clone());
            applied.push("captionStyle");
        }
        // Only apply `layout_preset` when `caption_style.layout` is absent; otherwise
        // `EditRequest::apply_patch` would overwrite calibrated coordinates & `locked`.
        let has_explicit_layout = self
            .caption_style
            .as_ref()
            .and_then(|s| s.layout.as_ref())
            .is_some();
        if !has_explicit_layout {
            if let Some(layout_preset) = self.layout_preset {
                patch.layout_preset = Some(layout_preset);
                applied.push("layoutPreset");
            }
        }
        if let Some(font_id) = &self.caption_font_id {
            let trimmed = font_id.trim();
            if !trimmed.is_empty() {
                patch.caption_font_id = Some(trimmed.to_owned());
                applied.push("captionFontId");
            }
        }
        if let Some(apply_titles) = self.apply_font_to_titles {
            patch.apply_font_to_titles = Some(apply_titles);
            applied.push("applyFontToTitles");
        }
        if let Some(ref_audio) = self.reference_audio {
            patch.reference_audio = Some(ref_audio);
            applied.push("referenceAudio");
        }
        if let Some(ducking) = &self.ducking {
            patch.ducking = Some(ducking.clone());
            applied.push("ducking");
        }
        if let Some(denoise) = self.voice_denoise {
            patch.voice_denoise = Some(denoise);
            applied.push("voiceDenoise");
        }

        if applied.is_empty() {
            (None, applied)
        } else {
            (Some(patch), applied)
        }
    }

    /// Short human/model-readable summary for `get_edit_brief` recipe index.
    pub(super) fn compact_summary(&self) -> String {
        let mut parts = Vec::new();
        if let Some(a) = self.aspect_ratio {
            if let Ok(s) = serde_json::to_value(a) {
                if let Some(v) = s.as_str() {
                    parts.push(v.to_owned());
                }
            }
        }
        if let Some(c) = self.canvas_layout {
            if let Ok(s) = serde_json::to_value(c) {
                if let Some(v) = s.as_str() {
                    parts.push(v.to_owned());
                }
            }
        }
        if let Some(p) = self.short_form_preset {
            if p != ShortFormPreset::None {
                if let Ok(s) = serde_json::to_value(p) {
                    if let Some(v) = s.as_str() {
                        parts.push(v.to_owned());
                    }
                }
            }
        }
        if let Some(c) = self.caption_preset {
            if let Ok(s) = serde_json::to_value(c) {
                if let Some(v) = s.as_str() {
                    parts.push(format!("caption:{v}"));
                }
            }
        }
        if let Some(grade) = self.color_grade.as_deref().map(str::trim).filter(|s| !s.is_empty()) {
            parts.push(format!("grade:{grade}"));
        }
        parts.join(" · ")
    }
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

impl WorkflowRecipe {
    /// Builds model-facing guidance returned by `apply_recipe` so the agent knows
    /// which format parameters are already locked in and which creative steps to follow.
    pub(super) fn build_model_instructions(&self, applied_fields: &[&str]) -> String {
        let mut lines = Vec::new();
        if applied_fields.is_empty() {
            lines.push(format!(
                "已载入自定义模板「{}」（该模板无固定版式参数，仅包含剪辑规范）。",
                self.name
            ));
        } else {
            lines.push(format!(
                "已按自定义模板「{}」自动套用固定版式参数（{}），请保持这些版式与字幕规格不要随意覆盖。",
                self.name,
                applied_fields.join(", ")
            ));
        }
        if let Some(tpl) = &self.output_template {
            let mut soft = Vec::new();
            if let Some(g) = tpl.color_grade.as_deref().map(str::trim).filter(|s| !s.is_empty()) {
                soft.push(format!("默认调色预设: {g}"));
            }
            if let Some(t) = tpl
                .transition_style
                .as_deref()
                .map(str::trim)
                .filter(|s| !s.is_empty())
            {
                soft.push(format!("默认转场风格: {t}"));
            }
            if !soft.is_empty() {
                lines.push(format!("风格要求：{}。", soft.join("；")));
            }
        }
        if !self.workflow_steps.is_empty() {
            lines.push("请严格对照以下自定义流程步骤执行选镜、配文与验收：".to_owned());
            for (idx, step) in self.workflow_steps.iter().enumerate() {
                lines.push(format!("{}. {}", idx + 1, step));
            }
        }
        if let Some(notes) = self.notes.as_deref().map(str::trim).filter(|s| !s.is_empty()) {
            lines.push(format!("补充说明：{notes}"));
        }
        lines.join("\n")
    }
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
            let summary = r
                .output_template
                .as_ref()
                .map(OutputTemplate::compact_summary)
                .unwrap_or_default();
            json!({
                "recipeId": r.recipe_id,
                "name": r.name,
                "tags": r.tags,
                "stepCount": r.workflow_steps.len(),
                "hasOutputTemplate": r.output_template.is_some(),
                "templateSummary": summary,
            })
        })
        .collect()
}

#[cfg(test)]
mod tests {
    use super::*;
    use agclio_video_plan::model::CaptionLayout;

    #[test]
    fn sanitize_recipe_id_handles_cjk_and_ascii() {
        assert_eq!(sanitize_recipe_id("", "Qipao Feed Ad"), "qipao_feed_ad");
        let cjk = sanitize_recipe_id("", "旗袍上下分屏广告");
        assert!(cjk.starts_with("recipe_"));
        assert_eq!(cjk, sanitize_recipe_id("", "旗袍上下分屏广告"));
    }

    #[test]
    fn output_template_roundtrip_preserves_calibrated_caption_layout() {
        let mut req = EditRequest::default();
        req.aspect_ratio = AspectRatio::Portrait9x16;
        req.canvas_layout = CanvasLayout::RepeatVertical;
        req.caption_preset = CaptionPreset::BoldCard;
        req.short_form_preset = ShortFormPreset::FeedAd;
        req.caption_font_id = Some("font_serif_01".into());
        let mut layout = CaptionLayout::initial(LayoutPreset::Split);
        layout.locked = true;
        layout.caption.x = 0.5;
        layout.caption.y = 0.52;
        layout.caption.size = 64.0;
        req.caption_style = Some(CaptionStyleConfig {
            layout: Some(layout.clone()),
            ..Default::default()
        });

        let tpl = OutputTemplate::from_request(&req);
        let (patch_opt, fields) = tpl.to_edit_patch();
        let patch = patch_opt.expect("template should produce EditPatch");
        // Must NOT set `layout_preset` when explicit calibrated `caption_style.layout` exists.
        assert!(patch.layout_preset.is_none());
        assert!(fields.contains(&"captionStyle"));
        assert!(fields.contains(&"canvasLayout"));

        let mut target = EditRequest::default();
        target.apply_patch(patch);
        assert_eq!(target.canvas_layout, CanvasLayout::RepeatVertical);
        assert_eq!(target.caption_preset, CaptionPreset::BoldCard);
        assert_eq!(target.caption_font_id.as_deref(), Some("font_serif_01"));
        let applied_layout = target
            .caption_style
            .as_ref()
            .and_then(|s| s.layout.as_ref())
            .expect("calibrated layout preserved");
        assert!(applied_layout.locked);
        assert!((applied_layout.caption.y - 0.52).abs() < 1e-4);
    }

    #[test]
    fn output_template_rejects_invalid_enum_strings() {
        let bad = json!({
            "aspectRatio": "99:1",
            "canvasLayout": "repeat_vertical"
        });
        assert!(serde_json::from_value::<OutputTemplate>(bad).is_err());
    }
}
