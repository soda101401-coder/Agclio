use crate::model::*;
use crate::shots::{ShotCard, SubjectBox, SubjectSample};
use serde::{Deserialize, Serialize};
use std::collections::BTreeMap;

#[derive(Debug, Clone, Copy, PartialEq, Eq, Default, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum CanvasLayout {
    #[default]
    Single,
    RepeatVertical,
    RepeatHorizontal,
    CenterBand,
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct Framing {
    pub asset_id: String,
    pub start_ms: u64,
    pub peak_ms: Option<u64>,
    pub end_ms: u64,
    pub subject_box: Option<SubjectBox>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub face_box: Option<CropRect>,
    pub face_sample_ms: Option<u64>,
    #[serde(default)]
    pub subject_samples: Vec<SubjectSample>,
    #[serde(default)]
    pub avoid_rects: Vec<CropRect>,
}

impl From<&ShotCard> for Framing {
    fn from(c: &ShotCard) -> Self {
        Self {
            asset_id: c.asset_id.clone(),
            start_ms: c.start_ms,
            peak_ms: c.peak_ms,
            end_ms: c.end_ms,
            subject_box: c.subject_box,
            face_box: c.face_box,
            face_sample_ms: c.face_box.map(|_| c.keyframe_ms),
            subject_samples: c.subject_samples.clone().unwrap_or_default(),
            avoid_rects: c.avoid_rects.clone().unwrap_or_default(),
        }
    }
}

pub mod qa;

fn annotation<'a>(req: &'a EditRequest, seg: &KeptSegment) -> Option<&'a Framing> {
    req.framing
        .iter()
        .filter(|f| {
            f.start_ms < f.end_ms
                && f.asset_id == seg.asset_id
                && f.start_ms < seg.src_end_ms
                && f.end_ms > seg.src_start_ms
        })
        .max_by_key(|f| f.end_ms.min(seg.src_end_ms) - f.start_ms.max(seg.src_start_ms))
}

fn valid(r: CropRect) -> bool {
    r.left >= 0.
        && r.top >= 0.
        && r.right <= 1.
        && r.bottom <= 1.
        && r.left < r.right
        && r.top < r.bottom
}

const EPS: f32 = 1e-4;

// For a fixed scale the closest feasible origin lies at the ideal center or a constraint edge.
fn window(subject: Option<CropRect>, avoid: &[CropRect], ratio: f32) -> Option<CropRect> {
    if subject.is_some_and(|b| !valid(b)) || avoid.iter().any(|b| !valid(*b)) {
        return None;
    }
    let center = subject.unwrap_or_default();
    let mut best = None;
    let mut score = f32::INFINITY;
    for step in 0..=95 {
        let scale = 1. - step as f32 / 100.;
        let w = ratio.min(1.) * scale;
        let h = (1. / ratio).min(1.) * scale;
        if w < 0.05 || h < 0.05 {
            break;
        }
        let (mut x0, mut y0, mut x1, mut y1) = (0f32, 0f32, 1. - w, 1. - h);
        if let Some(b) = subject {
            x0 = x0.max(b.right - w);
            y0 = y0.max(b.bottom - h);
            x1 = x1.min(b.left);
            y1 = y1.min(b.top);
        }
        if x0 > x1 + EPS || y0 > y1 + EPS {
            break;
        }
        x0 = x0.min(x1);
        y0 = y0.min(y1);
        let x = ((center.left + center.right - w) * 0.5).clamp(x0, x1);
        let y = ((center.top + center.bottom - h) * 0.5).clamp(y0, y1);
        let mut xs = vec![x];
        let mut ys = vec![y];
        for b in avoid {
            xs.extend([b.left - w, b.right]);
            ys.extend([b.top - h, b.bottom]);
        }
        for left in xs.into_iter().filter(|v| *v >= x0 - EPS && *v <= x1 + EPS) {
            for &top in &ys {
                if top < y0 - EPS || top > y1 + EPS {
                    continue;
                }
                let left = left.clamp(0., 1.);
                let top = top.clamp(0., 1.);
                let right = (left + w).min(1.);
                let bottom = (top + h).min(1.);
                if avoid.iter().any(|b| {
                    left < b.right
                        && right > b.left
                        && top < b.bottom
                        && bottom > b.top
                }) {
                    continue;
                }
                let d = (left - x).powi(2) + (top - y).powi(2);
                if d < score {
                    score = d;
                    best = Some(CropRect {
                        left,
                        top,
                        right,
                        bottom,
                    });
                }
            }
        }
        if best.is_some() {
            break;
        }
    }
    best
}

pub(crate) fn apply(
    req: &EditRequest,
    probe: &MediaProbe,
    assets: &BTreeMap<String, MediaAsset>,
    segments: &mut [KeptSegment],
    warnings: &mut Vec<String>,
) {
    let aspect = match req.aspect_ratio {
        AspectRatio::Portrait9x16 => 9. / 16.,
        AspectRatio::Landscape16x9 => 16. / 9.,
        AspectRatio::Square1x1 => 1.,
        AspectRatio::Original => probe.width.max(1) as f32 / probe.height.max(1) as f32,
    } * match req.canvas_layout {
        CanvasLayout::Single => 1.,
        CanvasLayout::RepeatHorizontal => 0.5,
        _ => 2.,
    };
    for seg in segments {
        if seg.crop_rect.is_some() {
            continue;
        }
        let Some(f) = annotation(req, seg) else {
            continue;
        };
        let Some(asset) = assets.get(&seg.asset_id) else {
            continue;
        };
        let mut subject: Option<CropRect> = None;
        for b in f.subject_box.into_iter().chain(
            f.subject_samples
                .iter()
                .filter(|s| s.time_ms >= seg.src_start_ms && s.time_ms < seg.src_end_ms)
                .filter_map(|s| s.subject),
        ) {
            subject = Some(match subject {
                Some(r) => CropRect {
                    left: r.left.min(b.left),
                    right: r.right.max(b.right),
                    top: r.top.min(b.top),
                    bottom: r.bottom.max(b.bottom),
                },
                None => CropRect {
                    left: b.left,
                    right: b.right,
                    top: b.top,
                    bottom: b.bottom,
                },
            });
        }
        if subject.is_none() && f.avoid_rects.is_empty() {
            continue;
        }
        let p = &asset.probe;
        let source_ratio = p.width.max(1) as f32 / p.height.max(1) as f32;
        let ratio = aspect / source_ratio;
        seg.crop_rect = window(subject, &f.avoid_rects, ratio);
        if seg.crop_rect.is_some() {
            continue;
        }

        // Follow motion only when the complete pan stays clear of exclusions.
        if seg.keyframes.is_empty() && seg.crop_fit_mode == CropFitMode::Fill {
            let samples: Vec<_> = f
                .subject_samples
                .iter()
                .filter(|s| {
                    (seg.src_start_ms..seg.src_end_ms).contains(&s.time_ms) && s.subject.is_some()
                })
                .map(|s| SubjectSample {
                    time_ms: seg
                        .output_at_source(s.time_ms)
                        .saturating_sub(seg.out_start_ms),
                    ..*s
                })
                .collect();
            if samples.len() > 1 {
                let result = crate::shots::compute_window_reframe(
                    source_ratio,
                    aspect,
                    &samples,
                    Default::default(),
                );
                let base = result.crop_rect;
                let mut swept = base;
                for k in &result.keyframes {
                    let dx = -k.translate_x * (base.right - base.left);
                    let dy = -k.translate_y * (base.bottom - base.top);
                    swept.left = swept.left.min(base.left + dx);
                    swept.right = swept.right.max(base.right + dx);
                    swept.top = swept.top.min(base.top + dy);
                    swept.bottom = swept.bottom.max(base.bottom + dy);
                }
                if !result.keyframes.is_empty()
                    && f.avoid_rects.iter().all(|b| {
                        valid(*b)
                            && (swept.left >= b.right - EPS
                                || swept.right <= b.left + EPS
                                || swept.top >= b.bottom - EPS
                                || swept.bottom <= b.top + EPS)
                    })
                {
                    seg.crop_rect = Some(base);
                    seg.keyframes = result.keyframes;
                    warnings.push(format!(
                        "Segment {}: review tracking; motion exceeds one fixed window",
                        seg.index
                    ));
                    continue;
                }
            }
        }
        if let Some(b) = subject.filter(|r| valid(*r)) {
            let x = (b.left + b.right) * 0.5;
            let y = (b.top + b.bottom) * 0.5;
            let focus = CropRect {
                left: (x - EPS).max(0.),
                right: (x + EPS).min(1.),
                top: (y - EPS).max(0.),
                bottom: (y + EPS).min(1.),
            };
            seg.crop_rect = window(Some(focus), &f.avoid_rects, ratio)
                .or_else(|| window(None, &f.avoid_rects, ratio));
        }
        warnings.push(format!(
            "Segment {}: review framing; subject and exclusions cannot both fit",
            seg.index
        ));
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn exact_half_height_tolerates_rounding_at_exclusion_edge() {
        for (top, bottom) in [(0.16, 0.66), (0.35, 0.85)] {
            let subject = CropRect {
                top,
                bottom,
                ..Default::default()
            };
            let title = CropRect {
                bottom: top,
                ..Default::default()
            };
            let r = window(Some(subject), &[title], 2.).unwrap();
            assert!((r.top - top).abs() < EPS && (r.bottom - bottom).abs() < EPS);
        }
    }

    #[test]
    fn half_screen_keeps_back_and_avoids_title() {
        let subject = CropRect {
            left: 0.3,
            top: 0.48,
            right: 0.8,
            bottom: 0.94,
        };
        let title = CropRect {
            bottom: 0.16,
            ..Default::default()
        };
        let r = window(Some(subject), &[title], 2.).unwrap();
        assert!(r.bottom >= subject.bottom && r.top <= subject.top && r.top >= title.bottom);
        assert!(window(Some(subject), &[subject], 2.).is_none());
    }
}
