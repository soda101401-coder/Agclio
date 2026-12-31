//! Geometry in normalized display coordinates. This evaluates supplied annotations, not pixels.
use super::*;
use serde_json::{json, Value};

fn rect(left: f32, top: f32, right: f32, bottom: f32) -> CropRect {
    CropRect {
        left,
        top,
        right,
        bottom,
    }
}
fn width(r: CropRect) -> f32 {
    r.right - r.left
}
fn height(r: CropRect) -> f32 {
    r.bottom - r.top
}
fn area(r: CropRect) -> f32 {
    width(r) * height(r)
}
fn intersect(a: CropRect, b: CropRect) -> Option<CropRect> {
    let r = rect(
        a.left.max(b.left),
        a.top.max(b.top),
        a.right.min(b.right),
        a.bottom.min(b.bottom),
    );
    (width(r) > 0. && height(r) > 0.).then_some(r)
}
fn fraction(r: CropRect, window: CropRect) -> f32 {
    intersect(r, window).map_or(0., |v| (area(v) / area(r)).clamp(0., 1.))
}
fn map(r: CropRect, from: CropRect, to: CropRect) -> CropRect {
    let x = |v| to.left + (v - from.left) * width(to) / width(from);
    let y = |v| to.top + (v - from.top) * height(to) / height(from);
    rect(x(r.left), y(r.top), x(r.right), y(r.bottom))
}

fn cells(layout: CanvasLayout) -> Vec<CropRect> {
    match layout {
        CanvasLayout::Single => vec![CropRect::default()],
        CanvasLayout::RepeatVertical => vec![rect(0., 0., 1., 0.5), rect(0., 0.5, 1., 1.)],
        CanvasLayout::RepeatHorizontal => vec![rect(0., 0., 0.5, 1.), rect(0.5, 0., 1., 1.)],
        CanvasLayout::CenterBand => vec![rect(0., 0.25, 1., 0.75)],
    }
}

// Match KeyframeInterpolator and PreCropPanMatrixTransformation for translation-only pans.
fn pan(keys: &[TransformKeyframe], time: u64) -> (f32, f32) {
    let i = keys.partition_point(|k| k.time_ms <= time);
    let a = keys[i.saturating_sub(1)];
    let b = keys[i.min(keys.len() - 1)];
    let t = time.saturating_sub(a.time_ms) as f32 / (b.time_ms - a.time_ms).max(1) as f32;
    let t = match b.easing {
        EasingKind::Linear => t,
        EasingKind::EaseIn => t.powi(3),
        EasingKind::EaseOut => 1. - (1. - t).powi(3),
        EasingKind::EaseInOut => 0.5 * (1. - (std::f32::consts::PI * t).cos()),
    };
    (
        a.translate_x + (b.translate_x - a.translate_x) * t,
        a.translate_y + (b.translate_y - a.translate_y) * t,
    )
}

fn frame(plan: &EditPlan, req: &EditRequest, s: &KeptSegment, t: u64) -> Value {
    let src = s.source_at_output(t).min(s.src_end_ms.saturating_sub(1));
    let mut row =
        json!({"segmentId":s.index,"assetId":s.asset_id,"outputTimeMs":t,"sourceTimeMs":src});
    let Some(f) = annotation(req, s).filter(|f| src >= f.start_ms && src < f.end_ms) else {
        row["warnings"] = json!(["missingFraming"]);
        return row;
    };
    let mut warnings = Vec::new();
    if s.rotation_degrees != 0
        || s.flip_horizontal
        || s.flip_vertical
        || s.mask.is_some()
        || !s.effects.is_empty()
        || (s.scale - 1.).abs() > 0.005
        || s.keyframes
            .iter()
            .any(|k| k.scale != 1. || k.rotation_degrees != 0. || k.opacity != 1.)
        || (!s.keyframes.is_empty()
            && (s.crop_rect.is_none() || s.crop_fit_mode != CropFitMode::Fill))
    {
        row["warnings"] = json!(["reviewTransformInPreview"]);
        return row;
    }
    if plan
        .pip_tracks
        .iter()
        .any(|p| t >= p.out_start_ms && t < p.out_end_ms)
        || plan
            .overlays
            .iter()
            .any(|o| t >= o.out_start_ms && t < o.out_end_ms)
        || s.transition_in.is_some()
        || s.transition_out.is_some()
    {
        warnings.push("reviewLayersInPreview");
    }
    let Some(p) = plan
        .assets
        .iter()
        .find(|a| a.asset_id == s.asset_id)
        .map(|a| &a.probe)
        .or_else(|| s.is_primary_asset().then_some(&plan.probe))
        .filter(|p| p.width > 0 && p.height > 0)
    else {
        row["warnings"] = json!(["missingDimensions"]);
        return row;
    };
    let cells = cells(plan.canvas_layout);
    let aspect = match plan.aspect_ratio {
        AspectRatio::Portrait9x16 => 9. / 16.,
        AspectRatio::Landscape16x9 => 16. / 9.,
        AspectRatio::Square1x1 => 1.,
        AspectRatio::Original => plan.probe.width.max(1) as f32 / plan.probe.height.max(1) as f32,
    } * width(cells[0])
        / height(cells[0]);
    let mut crop = s.crop_rect.unwrap_or_default();
    if !s.keyframes.is_empty() {
        let (x, y) = pan(&s.keyframes, t - s.out_start_ms);
        let dx = (x * width(crop)).clamp(crop.right - 1., crop.left);
        let dy = (y * height(crop)).clamp(crop.bottom - 1., crop.top);
        crop = rect(
            crop.left - dx,
            crop.top - dy,
            crop.right - dx,
            crop.bottom - dy,
        );
    }
    let ratio = (p.width as f32 / p.height as f32) * width(crop) / height(crop) / aspect;
    let mut dest = CropRect::default();
    if s.crop_fit_mode == CropFitMode::Fill {
        if s.crop_rect.is_none() && ratio > 1.02 && (s.focus_x - 0.5).abs() > 0.01 {
            row["warnings"] = json!(["reviewOffCenterPan"]);
            return row;
        }
        let x = width(crop) * (1. - (1. / ratio).min(1.)) * 0.5;
        let y = height(crop) * (1. - ratio.min(1.)) * 0.5;
        crop = rect(crop.left + x, crop.top + y, crop.right - x, crop.bottom - y);
    } else {
        let x = (1. - ratio.min(1.)) * 0.5;
        let y = (1. - (1. / ratio).min(1.)) * 0.5;
        dest = rect(x, y, 1. - x, 1. - y);
        if s.crop_fit_mode == CropFitMode::BlurBg {
            warnings.push("reviewBlurBackground");
        }
    }
    row["sourceWindow"] = json!(crop);
    let sample = f
        .subject_samples
        .iter()
        .filter(|v| v.subject.is_some() && (s.src_start_ms..s.src_end_ms).contains(&v.time_ms))
        .min_by_key(|v| v.time_ms.abs_diff(src));
    let subject = sample
        .and_then(|v| v.subject)
        .or(f.subject_box)
        .map(|b| rect(b.left, b.top, b.right, b.bottom))
        .filter(|r| valid(*r));
    if let Some(v) = sample {
        row["subjectSampleMs"] = json!(v.time_ms);
    }
    let face = f.face_box.filter(|r| valid(*r));
    if let Some(ms) = f.face_sample_ms {
        row["faceSampleMs"] = json!(ms);
    }
    if face.is_none() {
        row["faceAssessment"] = json!("unavailable");
    }
    let z = plan.safe_zone;
    let safe = rect(z.left, z.top, 1. - z.right, 1. - z.bottom);
    for (name, region, warning) in [
        ("subject", subject, "subjectClipped"),
        ("face", face, "faceClipped"),
    ] {
        if let Some(r) = region {
            let visible = fraction(r, crop);
            if visible < 1. - EPS {
                warnings.push(warning);
            }
            row[format!("{name}VisibleRatio")] = json!(visible);
            if let Some(part) = intersect(r, crop) {
                let boxes: Vec<_> = cells
                    .iter()
                    .map(|&cell| map(map(part, crop, dest), CropRect::default(), cell))
                    .collect();
                if boxes.iter().any(|&r| fraction(r, safe) < 1. - EPS) {
                    warnings.push(if name == "face" {
                        "faceOutsideSafeZone"
                    } else {
                        "subjectOutsideSafeZone"
                    });
                }
                row[format!("{name}Bounds")] = json!(boxes);
            }
        } else if name == "subject" {
            warnings.push("missingSubject");
        }
    }
    if !f.avoid_rects.is_empty() {
        let ratios: Vec<_> = f
            .avoid_rects
            .iter()
            .map(|&b| valid(b).then(|| fraction(b, crop)))
            .collect();
        if ratios.iter().any(|r| r.is_none_or(|x| x > EPS)) {
            warnings.push("reviewAvoidRects");
        }
        row["avoidVisibleRatios"] = json!(ratios);
    }
    row["warnings"] = json!(warnings);
    row
}

pub fn report(
    plan: &EditPlan,
    req: &EditRequest,
    start: u64,
    end: u64,
    limit: usize,
    times: Option<&[u64]>,
) -> Value {
    let mut rows = Vec::new();
    if let Some(times) = times {
        for &t in times {
            let i = plan.kept_segments.partition_point(|s| s.out_end_ms <= t);
            if let Some(seg) = plan.kept_segments.get(i).filter(|s| s.out_start_ms <= t) {
                rows.push(frame(plan, req, seg, t));
            }
        }
    } else {
        for s in plan
            .kept_segments
            .iter()
            .filter(|s| s.out_end_ms > start && s.out_start_ms < end)
            .take(limit)
        {
            let a = start.max(s.out_start_ms);
            let b = end.min(s.out_end_ms);
            if a >= b {
                continue;
            }
            let t = annotation(req, s)
                .and_then(|f| f.peak_ms)
                .filter(|p| (s.src_start_ms..s.src_end_ms).contains(p))
                .map(|p| s.output_at_source(p))
                .filter(|t| (a..b).contains(t))
                .unwrap_or(a + (b - a) / 2);
            rows.push(frame(plan, req, s, t));
        }
    }
    let locked = plan
        .caption_style
        .as_ref()
        .and_then(|s| s.layout)
        .is_some_and(|l| l.locked);
    json!({"basis":"annotation geometry, normalized top-left canvas","sampling":if times.is_some(){"requested"}else{"peak_or_midpoint"},
        "safeZoneMargins":plan.safe_zone,"captionLayoutLocked":locked,"rows":rows})
}

pub fn attach_captions(report: &mut Value, frames: &Value) {
    let safe = serde_json::from_value::<SafeZone>(report["safeZoneMargins"].clone()).ok();
    let locked = report["captionLayoutLocked"] == true;
    for (row, frame) in report["rows"]
        .as_array_mut()
        .into_iter()
        .flatten()
        .zip(frames.as_array().into_iter().flatten())
    {
        if row["outputTimeMs"] != frame["requestedOutputMs"] {
            continue;
        }
        if let Some(edges) = frame["borderBlackRatio"].as_object() {
            let dark = |side: &str| {
                edges
                    .get(side)
                    .and_then(Value::as_f64)
                    .is_some_and(|x| x >= 0.98)
            };
            if dark("left") && dark("right") {
                row["warnings"]
                    .as_array_mut()
                    .unwrap()
                    .push(json!("reviewDarkSides"));
            }
        }
        let Ok(caption) = serde_json::from_value::<CropRect>(frame["captionBounds"].clone()) else {
            continue;
        };
        row["captionBounds"] = json!(caption);
        if !valid(caption) {
            row["warnings"]
                .as_array_mut()
                .unwrap()
                .push(json!("captionClipped"));
        }
        for (key, out, warning) in [
            (
                "subjectBounds",
                "captionSubjectOverlap",
                "checkCaptionOnSubject",
            ),
            ("faceBounds", "captionFaceOverlap", "checkCaptionOnFace"),
        ] {
            let Ok(boxes) = serde_json::from_value::<Vec<CropRect>>(row[key].clone()) else {
                continue;
            };
            let overlaps: Vec<_> = boxes.iter().map(|&b| fraction(b, caption)).collect();
            if overlaps.iter().any(|x| *x > EPS) {
                row["warnings"].as_array_mut().unwrap().push(json!(warning));
                // Only suggest a center for this sample. Keep locked templates untouched.
                if key == "faceBounds" && !locked {
                    if let Some(z) = safe {
                        let h = height(caption);
                        let center = (caption.top + caption.bottom) * 0.5;
                        let candidates = boxes
                            .iter()
                            .flat_map(|b| [b.top - h * 0.5 - 0.01, b.bottom + h * 0.5 + 0.01])
                            .chain([0.5, z.top + h * 0.5, 1. - z.bottom - h * 0.5]);
                        let y = candidates
                            .filter(|&y| {
                                let moved =
                                    rect(caption.left, y - h * 0.5, caption.right, y + h * 0.5);
                                moved.top >= z.top - EPS
                                    && moved.bottom <= 1. - z.bottom + EPS
                                    && boxes.iter().all(|&b| intersect(b, moved).is_none())
                            })
                            .min_by(|a, b| (a - center).abs().total_cmp(&(b - center).abs()));
                        if let Some(y) = y {
                            row["suggestedCaptionCenterY"] = json!(y);
                        }
                    }
                }
            }
            row[out] = json!(overlaps);
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn repeated_cell_reports_only_the_overlapped_face() {
        let part = rect(0.25, 0.25, 0.75, 0.75);
        let boxes: Vec<_> = cells(CanvasLayout::RepeatVertical)
            .into_iter()
            .map(|cell| map(part, CropRect::default(), cell))
            .collect();
        let mut report = json!({"rows":[{"outputTimeMs":123,"faceBounds":boxes,"warnings":[]}]});
        let frames = json!([{"requestedOutputMs":123,"captionBounds":rect(0.,0.625,1.,0.75)}]);
        attach_captions(&mut report, &frames);
        assert_eq!(report["rows"][0]["captionFaceOverlap"], json!([0., 0.5]));
        assert_eq!(report["rows"][0]["warnings"], json!(["checkCaptionOnFace"]));
    }

    #[test]
    fn clipped_area_and_touching_edges() {
        let subject = rect(0., 0.25, 1., 0.75);
        assert_eq!(fraction(subject, rect(0., 0.5, 1., 1.)), 0.5);
        assert_eq!(fraction(subject, rect(0., 0., 1., 0.25)), 0.);
    }
}
