use super::*;
/// One time-stamped subject/face detection sample along a video clip.
#[derive(Debug, Clone, Copy, Serialize, Deserialize, PartialEq)]
#[serde(rename_all = "camelCase")]
pub struct SubjectSample {
    pub time_ms: u64,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub subject: Option<SubjectBox>,
}

/// Tuning knobs for deadband-smoothed auto-reframe trajectory generation.
#[derive(Debug, Clone, Copy, Serialize, Deserialize, PartialEq)]
#[serde(rename_all = "camelCase")]
pub struct ReframeConfig {
    /// Exponential smoothing factor in `0.05..=1.0` (lower = smoother camera).
    #[serde(default = "default_reframe_alpha")]
    pub smoothing_alpha: f32,
    /// Normalized pan deadband in `0.0..=0.25` suppressing micro-jitter.
    #[serde(default = "default_reframe_deadband")]
    pub deadband: f32,
    /// Minimum time gap (ms) between emitted transform keyframes.
    #[serde(default = "default_reframe_min_gap_ms")]
    pub min_keyframe_gap_ms: u64,
    /// Maximum number of emitted keyframes per clip.
    #[serde(default = "default_reframe_max_kf")]
    pub max_keyframes: usize,
    /// Natural vertical eye-line bias (`0.38` for talking heads, `0.5` for centered objects).
    #[serde(default = "default_eye_line_y")]
    pub default_focus_y: f32,
}

fn default_reframe_alpha() -> f32 {
    0.28
}
fn default_reframe_deadband() -> f32 {
    0.035
}
fn default_reframe_min_gap_ms() -> u64 {
    450
}
fn default_reframe_max_kf() -> usize {
    24
}
fn default_eye_line_y() -> f32 {
    0.42
}

impl Default for ReframeConfig {
    fn default() -> Self {
        Self {
            smoothing_alpha: default_reframe_alpha(),
            deadband: default_reframe_deadband(),
            min_keyframe_gap_ms: default_reframe_min_gap_ms(),
            max_keyframes: default_reframe_max_kf(),
            default_focus_y: default_eye_line_y(),
        }
    }
}

/// Output of `compute_auto_reframe`: an initial `CropRect` plus smoothed pan keyframes.
#[derive(Debug, Clone, Serialize, Deserialize, PartialEq)]
#[serde(rename_all = "camelCase")]
pub struct ReframeResult {
    pub crop_rect: CropRect,
    pub keyframes: Vec<TransformKeyframe>,
    pub detected_sample_count: usize,
    pub total_sample_count: usize,
}

/// Computes a smooth, jitter-free `CropRect` and optional `TransformKeyframe` pan track
/// to reframe a source video (`src_width x src_height`) into `target_aspect`.
pub fn compute_auto_reframe(
    src_width: u32,
    src_height: u32,
    target_aspect: AspectRatio,
    samples: &[SubjectSample],
    config: ReframeConfig,
) -> ReframeResult {
    let sw = src_width.max(1) as f32;
    let sh = src_height.max(1) as f32;
    let src_ratio = sw / sh;
    let target_ratio = match target_aspect {
        AspectRatio::Portrait9x16 => 9.0 / 16.0,
        AspectRatio::Landscape16x9 => 16.0 / 9.0,
        AspectRatio::Square1x1 => 1.0,
        AspectRatio::Original => src_ratio,
    };

    compute_window_reframe(src_ratio, target_ratio, samples, config)
}

pub fn compute_window_reframe(
    src_ratio: f32,
    target_ratio: f32,
    samples: &[SubjectSample],
    config: ReframeConfig,
) -> ReframeResult {
    // Normalized crop window dimensions inside the source frame.
    let (win_w, win_h) = if src_ratio > target_ratio + 1e-3 {
        ((target_ratio / src_ratio).clamp(0.15, 1.0), 1.0)
    } else if target_ratio > src_ratio + 1e-3 {
        (1.0, (src_ratio / target_ratio).clamp(0.15, 1.0))
    } else {
        (1.0, 1.0)
    };

    let alpha = config.smoothing_alpha.clamp(0.05, 1.0);
    let deadband = config.deadband.clamp(0.0, 0.25);
    let min_gap = config.min_keyframe_gap_ms.max(100);
    let max_kf = config.max_keyframes.clamp(2, 64);

    let mut ordered: Vec<SubjectSample> = samples.to_vec();
    ordered.sort_by_key(|s| s.time_ms);

    let detected_count = ordered.iter().filter(|s| s.subject.is_some()).count();

    // Seed initial center from first detected subject or neutral eye-line fallback.
    let (mut cur_x, mut cur_y) = ordered
        .iter()
        .find_map(|s| s.subject.map(|b| (b.center_x(), b.center_y())))
        .unwrap_or((0.5, config.default_focus_y.clamp(0.1, 0.9)));

    let half_w = win_w * 0.5;
    let half_h = win_h * 0.5;
    cur_x = cur_x.clamp(half_w, 1.0 - half_w);
    cur_y = cur_y.clamp(half_h, 1.0 - half_h);

    let base_crop = CropRect {
        left: (cur_x - half_w).clamp(0.0, 1.0 - win_w),
        top: (cur_y - half_h).clamp(0.0, 1.0 - win_h),
        right: (cur_x + half_w).clamp(win_w, 1.0),
        bottom: (cur_y + half_h).clamp(win_h, 1.0),
    };

    let mut keyframes: Vec<TransformKeyframe> = Vec::new();
    let base_x = cur_x;
    let base_y = cur_y;
    let mut last_emitted_x = base_x;
    let mut last_emitted_y = base_y;
    let mut last_emitted_t: Option<u64> = None;

    for sample in &ordered {
        if let Some(subj) = sample.subject {
            let target_x = subj.center_x().clamp(half_w, 1.0 - half_w);
            let target_y = subj.center_y().clamp(half_h, 1.0 - half_h);
            cur_x += alpha * (target_x - cur_x);
            cur_y += alpha * (target_y - cur_y);
        } else {
            // Gently drift 5% toward neutral center when subject temporarily leaves frame.
            let neutral_x = 0.5f32.clamp(half_w, 1.0 - half_w);
            let neutral_y = config.default_focus_y.clamp(half_h, 1.0 - half_h);
            cur_x += 0.05 * (neutral_x - cur_x);
            cur_y += 0.05 * (neutral_y - cur_y);
        }

        let moved = (cur_x - last_emitted_x)
            .abs()
            .max((cur_y - last_emitted_y).abs());
        let gap_ok = last_emitted_t.is_none_or(|t| sample.time_ms.saturating_sub(t) >= min_gap);
        if moved >= deadband && gap_ok && keyframes.len() < max_kf {
            if keyframes.is_empty() && sample.time_ms > 0 {
                keyframes.push(TransformKeyframe {
                    time_ms: 0,
                    scale: 1.0,
                    translate_x: 0.0,
                    translate_y: 0.0,
                    rotation_degrees: 0.0,
                    opacity: 1.0,
                    easing: EasingKind::EaseInOut,
                });
            }
            // Convert center shift relative to base_crop into normalized translation (`-1..=1`).
            let tx = if win_w < 0.999 {
                ((base_x - cur_x) / win_w).clamp(-0.85, 0.85)
            } else {
                0.0
            };
            let ty = if win_h < 0.999 {
                ((base_y - cur_y) / win_h).clamp(-0.85, 0.85)
            } else {
                0.0
            };
            keyframes.push(TransformKeyframe {
                time_ms: sample.time_ms,
                scale: 1.0,
                translate_x: tx,
                translate_y: ty,
                rotation_degrees: 0.0,
                opacity: 1.0,
                easing: EasingKind::EaseInOut,
            });
            last_emitted_x = cur_x;
            last_emitted_y = cur_y;
            last_emitted_t = Some(sample.time_ms);
        }
    }

    ReframeResult {
        crop_rect: base_crop,
        keyframes,
        detected_sample_count: detected_count,
        total_sample_count: ordered.len(),
    }
}
