use super::*;

#[derive(Debug, Clone, Copy, Default, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "snake_case")]
pub enum ScriptSource {
    #[default]
    Auto,
    UserText,
    Original,
    Reference,
    Visual,
    Voiceover,
}

#[derive(Debug, Clone, Copy, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "snake_case")]
pub enum AssetRole {
    Auto,
    Visual,
    Speech,
    Voiceover,
    Reference,
    Bgm,
    Ambience,
}


/// Full declarative editing intent that deterministically compiles into an `EditPlan`.
#[derive(Debug, Clone, Serialize, Deserialize, PartialEq)]
#[serde(rename_all = "camelCase")]
pub struct EditRequest {
    #[serde(default)]
    pub style: EditStyle,
    #[serde(default)]
    pub aspect_ratio: AspectRatio,
    #[serde(default)]
    pub caption_preset: CaptionPreset,
    #[serde(default = "default_true")]
    pub remove_fillers: bool,
    #[serde(default = "default_true")]
    pub remove_retakes: bool,
    #[serde(default = "default_true")]
    pub remove_pauses: bool,
    #[serde(default = "default_true")]
    pub punch_in: bool,
    /// Explicit token IDs the user or Agent wants deleted.
    #[serde(default)]
    pub cut_token_ids: Vec<usize>,
    /// Explicit token IDs the user or Agent wants restored (overrides auto-cut).
    #[serde(default)]
    pub restore_token_ids: Vec<usize>,
    /// Canonical, disjoint manual source time overrides (half-open milliseconds).
    #[serde(default)]
    pub range_edits: Vec<TimelineRangeEdit>,
    /// Exact text replacements applied to subtitle tokens (e.g. ASR typo fixes).
    #[serde(default)]
    pub replace_terms: BTreeMap<String, String>,
    #[serde(default)]
    pub token_corrections: BTreeMap<usize, String>,
    #[serde(default)]
    pub caption_break_before: BTreeSet<usize>,
    /// Optional explicit pause threshold override in ms.
    #[serde(default)]
    pub override_pause_ms: Option<u64>,
    /// Optional explicit min cut worth threshold override in ms.
    #[serde(default)]
    pub override_min_cut_ms: Option<u64>,
    /// Optional explicit max caption visual width units per line.
    #[serde(default)]
    pub override_max_caption_chars: Option<usize>,
    /// Ordered multi-clip, B-roll, speed, color, transform, and transition operations.
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub clip_ops: Vec<ClipEditOp>,
    /// User-configured independent audio tracks (BGM, voiceover, SFX).
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub audio_tracks: Vec<AudioTrackClip>,
    /// Auto-ducking parameters applied to BGM tracks under speech.
    #[serde(default)]
    pub ducking: AudioDuckingConfig,
    /// Enable on-device GTCRN AI speech denoising on primary / detached talking-head voice.
    #[serde(default)]
    pub voice_denoise: bool,
    /// Dry/wet blend strength for GTCRN speech denoising (`0.0..=1.0`, default `0.85`).
    #[serde(default = "default_voice_denoise_strength")]
    pub voice_denoise_strength: f32,
    /// Timed title cards, callouts, lower thirds, watermarks, stickers, and image overlays.
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub overlays: Vec<OverlayItem>,
    /// Global video layout, independent of caption typography.
    #[serde(default)]
    pub canvas_layout: crate::framing::CanvasLayout,
    #[serde(default)]
    pub reference_audio: bool,
    #[serde(default)]
    pub script_source: ScriptSource,
    #[serde(default, skip_serializing_if = "BTreeMap::is_empty")]
    pub asset_roles: BTreeMap<String, AssetRole>,
    #[serde(default, skip_serializing_if="Vec::is_empty")]
    pub framing: Vec<crate::framing::Framing>,
    #[serde(default, skip_serializing_if = "is_default_short_form_preset")]
    pub short_form_preset: ShortFormPreset,
    /// Picture-in-Picture overlay tracks composited over Track 0.
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub pip_tracks: Vec<PipTrackItem>,
    /// Optional user-imported local font ID applied to captions (and titles when enabled).
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub caption_font_id: Option<String>,
    /// Whether `caption_font_id` also applies to timed title/callout overlays.
    #[serde(default = "default_true")]
    pub apply_font_to_titles: bool,
    /// Optional fine-grained subtitle style (stroke, soft fade, and backdrop strip).
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub caption_style: Option<CaptionStyleConfig>,
    /// Optional per-cue secondary/translated subtitle lines keyed by 1-based caption index.
    #[serde(default, skip_serializing_if = "BTreeMap::is_empty")]
    pub caption_translations: BTreeMap<usize, String>,
    /// Keep word identity even while the caption layer is hidden.
    #[serde(default, skip_serializing_if = "BTreeMap::is_empty")]
    pub translation_anchors: BTreeMap<usize, Vec<usize>>,
    /// Whether secondary/translated bilingual subtitle lines are rendered when present.
    #[serde(default = "default_true")]
    pub show_bilingual_captions: bool,
}

impl Default for EditRequest {
    fn default() -> Self {
        Self {
            style: EditStyle::Natural,
            aspect_ratio: AspectRatio::Portrait9x16,
            caption_preset: CaptionPreset::Clean,
            remove_fillers: true,
            remove_retakes: true,
            remove_pauses: true,
            punch_in: true,
            cut_token_ids: Vec::new(),
            restore_token_ids: Vec::new(),
            range_edits: Vec::new(),
            replace_terms: BTreeMap::new(),
            token_corrections: BTreeMap::new(),
            caption_break_before: BTreeSet::new(),
            override_pause_ms: None,
            override_min_cut_ms: None,
            override_max_caption_chars: None,
            clip_ops: Vec::new(),
            audio_tracks: Vec::new(),
            ducking: AudioDuckingConfig::default(),
            voice_denoise: false,
            voice_denoise_strength: default_voice_denoise_strength(),
            overlays: Vec::new(),
            canvas_layout: Default::default(),
            reference_audio: false,
            script_source: ScriptSource::Auto,
            asset_roles: BTreeMap::new(),
            framing: Vec::new(),
            short_form_preset: ShortFormPreset::None,
            pip_tracks: Vec::new(),
            caption_font_id: None,
            apply_font_to_titles: true,
            caption_style: None,
            caption_translations: BTreeMap::new(),
            translation_anchors: BTreeMap::new(),
            show_bilingual_captions: true,
        }
    }
}

/// Incremental patch against an existing `EditRequest`.
///
/// Only fields explicitly supplied (`Some(...)` or non-empty delta lists) are modified,
/// so changing a single option such as `captionPreset` or adding one cut token never
/// wipes prior edits made in earlier plan versions.
#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Default)]
#[serde(rename_all = "camelCase")]
pub struct EditPatch {
    #[serde(default)]
    pub canvas_layout: Option<crate::framing::CanvasLayout>,
    #[serde(default)]
    pub reference_audio: Option<bool>,
    #[serde(default)]
    pub script_source: Option<ScriptSource>,
    #[serde(default)]
    pub asset_roles: BTreeMap<String, AssetRole>,
    #[serde(default)]
    pub framing: Option<Vec<crate::framing::Framing>>,
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub merge_framing: Vec<crate::framing::Framing>,
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub framing_shot_ids: Vec<String>,
    #[serde(default)]
    pub style: Option<EditStyle>,
    #[serde(default)]
    pub aspect_ratio: Option<AspectRatio>,
    #[serde(default)]
    pub caption_preset: Option<CaptionPreset>,
    #[serde(default)]
    pub remove_fillers: Option<bool>,
    #[serde(default)]
    pub remove_retakes: Option<bool>,
    #[serde(default)]
    pub remove_pauses: Option<bool>,
    #[serde(default)]
    pub punch_in: Option<bool>,
    /// Full replacement of manual cuts (only applied when `Some`).
    #[serde(default)]
    pub cut_token_ids: Option<Vec<usize>>,
    /// Full replacement of manual restores (only applied when `Some`).
    #[serde(default)]
    pub restore_token_ids: Option<Vec<usize>>,
    /// Incremental token IDs to add to manual cuts (also removes them from restores).
    #[serde(default)]
    pub add_cut_token_ids: Vec<usize>,
    /// Incremental token IDs to add to manual restores (also removes them from cuts).
    #[serde(default)]
    pub add_restore_token_ids: Vec<usize>,
    /// Ordered manual cut/restore operations. Output coordinates are resolved by the versioned service.
    #[serde(default)]
    pub range_edits: Vec<TimelineRangeEdit>,
    #[serde(default)]
    pub clear_range_edits: bool,
    #[serde(default)]
    pub expected_version: Option<u32>,
    /// Full replacement of subtitle term substitutions (only applied when `Some`).
    #[serde(default)]
    pub replace_terms: Option<BTreeMap<String, String>>,
    /// Incremental term substitutions merged on top of existing `replace_terms`.
    #[serde(default)]
    pub merge_replace_terms: BTreeMap<String, String>,
    #[serde(default)]
    pub token_corrections: Option<BTreeMap<usize, String>>,
    #[serde(default)]
    pub merge_token_corrections: BTreeMap<usize, String>,
    #[serde(default)]
    pub caption_break_before: Option<BTreeSet<usize>>,
    #[serde(default)]
    pub override_pause_ms: Option<u64>,
    #[serde(default)]
    pub clear_override_pause_ms: bool,
    #[serde(default)]
    pub override_min_cut_ms: Option<u64>,
    #[serde(default)]
    pub clear_override_min_cut_ms: bool,
    #[serde(default)]
    pub override_max_caption_chars: Option<usize>,
    #[serde(default)]
    pub clear_override_max_caption_chars: bool,
    /// Full replacement of `clip_ops` when `Some`.
    #[serde(default)]
    pub clip_ops: Option<Vec<ClipEditOp>>,
    /// Append incremental multi-clip / B-roll / speed / color / transition ops.
    #[serde(default)]
    pub add_clip_ops: Vec<ClipEditOp>,
    #[serde(default)]
    pub clear_clip_ops: bool,
    /// Full replacement of user audio tracks when `Some`.
    #[serde(default)]
    pub audio_tracks: Option<Vec<AudioTrackClip>>,
    /// Upsert (replace by `clipId` or append) audio tracks.
    #[serde(default)]
    pub add_audio_tracks: Vec<AudioTrackClip>,
    #[serde(default)]
    pub remove_audio_track_ids: Vec<String>,
    #[serde(default)]
    pub clear_audio_tracks: bool,
    /// Update auto-ducking parameters.
    #[serde(default)]
    pub ducking: Option<AudioDuckingConfig>,
    /// Enable or disable on-device GTCRN AI speech denoising.
    #[serde(default)]
    pub voice_denoise: Option<bool>,
    /// Update GTCRN speech denoising strength (`0.0..=1.0`).
    #[serde(default)]
    pub voice_denoise_strength: Option<f32>,
    /// Full replacement of overlays when `Some`.
    #[serde(default)]
    pub overlays: Option<Vec<OverlayItem>>,
    /// Upsert (replace by `overlayId` or append) overlays.
    #[serde(default)]
    pub add_overlays: Vec<OverlayItem>,
    #[serde(default)]
    pub remove_overlay_ids: Vec<String>,
    #[serde(default)]
    pub clear_overlays: bool,
    /// Optional curated short-form preset (`feed_ad`, `talking_head`, `commentary_montage`, `none`).
    #[serde(default)]
    pub short_form_preset: Option<ShortFormPreset>,
    /// Full replacement of PiP tracks when `Some`.
    #[serde(default)]
    pub pip_tracks: Option<Vec<PipTrackItem>>,
    /// Upsert (replace by `pipId` or append) PiP tracks.
    #[serde(default)]
    pub add_pip_tracks: Vec<PipTrackItem>,
    #[serde(default)]
    pub remove_pip_track_ids: Vec<String>,
    #[serde(default)]
    pub clear_pip_tracks: bool,
    #[serde(default)]
    pub caption_font_id: Option<String>,
    #[serde(default)]
    pub clear_caption_font_id: bool,
    #[serde(default)]
    pub apply_font_to_titles: Option<bool>,
    #[serde(default)]
    pub caption_style: Option<CaptionStyleConfig>,
    #[serde(default)]
    pub clear_caption_style: bool,
    #[serde(default)]
    pub layout_preset: Option<LayoutPreset>,
    /// Full replacement of per-cue secondary/translated subtitle lines (1-based cue index -> text).
    #[serde(default)]
    pub caption_translations: Option<BTreeMap<usize, String>>,
    /// Incremental upsert of per-cue secondary/translated subtitle lines (blank value removes entry).
    #[serde(default)]
    pub merge_caption_translations: BTreeMap<usize, String>,
    #[serde(default)]
    pub clear_caption_translations: bool,
    #[serde(default)]
    pub show_bilingual_captions: Option<bool>,
}

impl EditRequest {
    /// Applies an incremental `EditPatch` in place without losing unspecified fields.
    pub fn apply_patch(&mut self, patch: EditPatch) {
        if let Some(source) = patch.script_source { self.script_source = source; }
        for (id, role) in patch.asset_roles {
            if role == AssetRole::Auto {
                self.asset_roles.remove(&id);
            } else {
                self.asset_roles.insert(id, role);
            }
        }
        if let Some(value) = patch.reference_audio { self.reference_audio = value; }
        if let Some(layout) = patch.canvas_layout { self.canvas_layout = layout; }
        if let Some(framing) = patch.framing { self.framing = framing; }
        for item in patch.merge_framing {
            self.framing.retain(|f| f.asset_id != item.asset_id || f.start_ms != item.start_ms || f.end_ms != item.end_ms);
            self.framing.push(item);
        }
        if let Some(preset) = patch.short_form_preset {
            self.short_form_preset = preset;
            match preset {
                ShortFormPreset::FeedAd => {
                    if patch.style.is_none() {
                        self.style = EditStyle::Tight;
                    }
                    if patch.aspect_ratio.is_none() {
                        self.aspect_ratio = AspectRatio::Portrait9x16;
                    }
                    if patch.caption_preset.is_none() {
                        self.caption_preset = CaptionPreset::BoldCard;
                    }
                    if patch.punch_in.is_none() {
                        self.punch_in = true;
                    }
                    if patch.ducking.is_none() {
                        self.ducking = AudioDuckingConfig {
                            enabled: true,
                            attack_ms: 15,
                            release_ms: 180,
                            duck_db: -14.0,
                            speech_threshold_db: -22.0,
                        };
                    }
                }
                ShortFormPreset::TalkingHead => {
                    if patch.style.is_none() {
                        self.style = EditStyle::Natural;
                    }
                    if patch.aspect_ratio.is_none() {
                        self.aspect_ratio = AspectRatio::Portrait9x16;
                    }
                    if patch.caption_preset.is_none() {
                        self.caption_preset = CaptionPreset::Clean;
                    }
                    if patch.punch_in.is_none() {
                        self.punch_in = true;
                    }
                }
                ShortFormPreset::CommentaryMontage => {
                    if patch.style.is_none() {
                        self.style = EditStyle::Tight;
                    }
                    if patch.aspect_ratio.is_none() {
                        self.aspect_ratio = AspectRatio::Portrait9x16;
                    }
                    if patch.caption_preset.is_none() {
                        self.caption_preset = CaptionPreset::BoldCard;
                    }
                    if patch.punch_in.is_none() {
                        self.punch_in = false;
                    }
                }
                ShortFormPreset::None => {}
            }
        }
        if let Some(v) = patch.style {
            self.style = v;
        }
        if let Some(v) = patch.aspect_ratio {
            self.aspect_ratio = v;
        }
        if let Some(v) = patch.caption_preset {
            self.caption_preset = v;
        }
        if let Some(v) = patch.remove_fillers {
            self.remove_fillers = v;
        }
        if let Some(v) = patch.remove_retakes {
            self.remove_retakes = v;
        }
        if let Some(v) = patch.remove_pauses {
            self.remove_pauses = v;
        }
        if let Some(v) = patch.punch_in {
            self.punch_in = v;
        }

        if let Some(cuts) = patch.cut_token_ids {
            let deduped: BTreeSet<usize> = cuts.into_iter().collect();
            let mut restores: BTreeSet<usize> = self.restore_token_ids.iter().copied().collect();
            for id in &deduped {
                restores.remove(id);
            }
            self.cut_token_ids = deduped.into_iter().collect();
            self.restore_token_ids = restores.into_iter().collect();
        }
        if let Some(restores) = patch.restore_token_ids {
            let deduped: BTreeSet<usize> = restores.into_iter().collect();
            let mut cuts: BTreeSet<usize> = self.cut_token_ids.iter().copied().collect();
            for id in &deduped {
                cuts.remove(id);
            }
            self.cut_token_ids = cuts.into_iter().collect();
            self.restore_token_ids = deduped.into_iter().collect();
        }

        if !patch.add_cut_token_ids.is_empty() || !patch.add_restore_token_ids.is_empty() {
            let mut cuts: BTreeSet<usize> = self.cut_token_ids.iter().copied().collect();
            let mut restores: BTreeSet<usize> = self.restore_token_ids.iter().copied().collect();
            for id in patch.add_cut_token_ids {
                restores.remove(&id);
                cuts.insert(id);
            }
            for id in patch.add_restore_token_ids {
                cuts.remove(&id);
                restores.insert(id);
            }
            self.cut_token_ids = cuts.into_iter().collect();
            self.restore_token_ids = restores.into_iter().collect();
        }

        if patch.clear_range_edits {
            self.range_edits.clear();
        }
        for edit in patch.range_edits {
            overlay(&mut self.range_edits, edit);
        }

        if let Some(terms) = patch.replace_terms {
            self.replace_terms = terms;
        }
        for (k, v) in patch.merge_replace_terms {
            self.replace_terms.insert(k, v);
        }

        if let Some(map) = patch.token_corrections {
            self.token_corrections = map;
        }
        self.token_corrections.extend(patch.merge_token_corrections);
        if let Some(ids) = patch.caption_break_before {
            self.caption_break_before = ids;
        }

        if patch.clear_override_pause_ms {
            self.override_pause_ms = None;
        } else if let Some(v) = patch.override_pause_ms {
            self.override_pause_ms = Some(v);
        }

        if patch.clear_override_min_cut_ms {
            self.override_min_cut_ms = None;
        } else if let Some(v) = patch.override_min_cut_ms {
            self.override_min_cut_ms = Some(v);
        }

        if patch.clear_override_max_caption_chars {
            self.override_max_caption_chars = None;
        } else if let Some(v) = patch.override_max_caption_chars {
            self.override_max_caption_chars = Some(v);
        }

        if patch.clear_clip_ops {
            self.clip_ops.clear();
        }
        if let Some(ops) = patch.clip_ops {
            self.clip_ops = ops;
        }
        self.clip_ops.extend(patch.add_clip_ops);

        if patch.clear_audio_tracks {
            self.audio_tracks.clear();
        }
        if let Some(tracks) = patch.audio_tracks {
            self.audio_tracks = tracks;
        }
        if !patch.remove_audio_track_ids.is_empty() {
            let remove: BTreeSet<&str> = patch
                .remove_audio_track_ids
                .iter()
                .map(String::as_str)
                .collect();
            self.audio_tracks
                .retain(|t| !remove.contains(t.clip_id.as_str()));
        }
        for track in patch.add_audio_tracks {
            if let Some(existing) = self
                .audio_tracks
                .iter_mut()
                .find(|t| t.clip_id == track.clip_id)
            {
                *existing = track;
            } else {
                self.audio_tracks.push(track);
            }
        }

        if let Some(ducking) = patch.ducking {
            self.ducking = ducking.clamped();
        }
        if let Some(v) = patch.voice_denoise {
            self.voice_denoise = v;
        }
        if let Some(s) = patch.voice_denoise_strength {
            if s.is_finite() {
                self.voice_denoise_strength = s.clamp(0.0, 1.0);
            }
        }

        if patch.clear_overlays {
            self.overlays.clear();
        }
        if let Some(overlays) = patch.overlays {
            self.overlays = overlays;
        }
        if !patch.remove_overlay_ids.is_empty() {
            let remove: BTreeSet<&str> = patch
                .remove_overlay_ids
                .iter()
                .map(String::as_str)
                .collect();
            self.overlays
                .retain(|o| !remove.contains(o.overlay_id.as_str()));
        }
        for item in patch.add_overlays {
            if let Some(existing) = self
                .overlays
                .iter_mut()
                .find(|o| o.overlay_id == item.overlay_id)
            {
                *existing = item;
            } else {
                self.overlays.push(item);
            }
        }

        if patch.clear_pip_tracks {
            self.pip_tracks.clear();
        }
        if let Some(pips) = patch.pip_tracks {
            self.pip_tracks = pips;
        }
        if !patch.remove_pip_track_ids.is_empty() {
            let remove: BTreeSet<&str> = patch
                .remove_pip_track_ids
                .iter()
                .map(String::as_str)
                .collect();
            self.pip_tracks
                .retain(|p| !remove.contains(p.pip_id.as_str()));
        }
        for pip in patch.add_pip_tracks {
            if let Some(existing) = self.pip_tracks.iter_mut().find(|p| p.pip_id == pip.pip_id) {
                *existing = pip;
            } else {
                self.pip_tracks.push(pip);
            }
        }
        if patch.clear_caption_font_id {
            self.caption_font_id = None;
        }
        if let Some(font_id) = patch.caption_font_id {
            let trimmed = font_id.trim();
            self.caption_font_id = if trimmed.is_empty() {
                None
            } else {
                Some(trimmed.to_owned())
            };
        }
        if let Some(apply_titles) = patch.apply_font_to_titles {
            self.apply_font_to_titles = apply_titles;
        }
        if patch.clear_caption_style {
            self.caption_style = None;
        }
        if let Some(style) = patch.caption_style {
            self.caption_style = Some(style.clamped());
        }
        if let Some(preset) = patch.layout_preset {
            let layout = CaptionLayout::initial(preset);
            self.aspect_ratio = layout.aspect();
            self.caption_style
                .get_or_insert_with(Default::default)
                .layout = Some(layout);
        }
        if patch.clear_caption_translations {
            self.caption_translations.clear();
        }
        if let Some(map) = patch.caption_translations {
            self.caption_translations = map
                .into_iter()
                .filter_map(|(k, v)| {
                    let trimmed = v.trim();
                    if k > 0 && !trimmed.is_empty() {
                        Some((k, trimmed.to_owned()))
                    } else {
                        None
                    }
                })
                .collect();
        }
        for (k, v) in patch.merge_caption_translations {
            if k == 0 {
                continue;
            }
            let trimmed = v.trim();
            if trimmed.is_empty() {
                self.caption_translations.remove(&k);
            } else {
                self.caption_translations.insert(k, trimmed.to_owned());
            }
        }
        if let Some(show_bilingual) = patch.show_bilingual_captions {
            self.show_bilingual_captions = show_bilingual;
        }
    }
}
