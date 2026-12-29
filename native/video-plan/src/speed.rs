//! Source-anchored speed changes. A change applies until the next source timestamp.
use crate::model::{AssetKind, KeptSegment, MediaAsset};
use serde::{Deserialize, Serialize};
use std::collections::BTreeMap;

#[derive(Debug, Clone, Copy, Serialize, Deserialize, PartialEq)]
#[serde(rename_all = "camelCase")]
pub struct SpeedChange {
    pub src_ms: u64,
    pub speed: f32,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq)]
#[serde(rename_all = "camelCase")]
pub struct SpeedNode {
    pub offset_ms: u64,
    pub speed: f32,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq)]
#[serde(rename_all = "camelCase")]
pub struct SpeedRange {
    pub segment_index: Option<usize>,
    pub start_ms: u64,
    pub end_ms: u64,
    pub speed: f32,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq)]
#[serde(rename_all = "camelCase")]
pub struct SpeedCurve {
    pub segment_index: usize,
    pub start_ms: Option<u64>,
    pub end_ms: Option<u64>,
    pub preset: Option<String>,
    pub focus_ms: Option<u64>,
    pub intensity: Option<f32>,
    #[serde(default)]
    pub nodes: Vec<SpeedNode>,
}

impl KeptSegment {
    fn rate(&self, src: u64) -> f32 {
        let i = self.speed_changes.partition_point(|p| p.src_ms <= src);
        if i == 0 {
            self.speed
        } else {
            self.speed_changes[i - 1].speed
        }
    }

    pub(crate) fn trim_speed(&mut self) {
        self.speed = self.rate(self.src_start_ms);
        let (start, end) = (self.src_start_ms, self.src_end_ms);
        self.speed_changes
            .retain(|p| p.src_ms > start && p.src_ms < end);
    }

    // Keep fractional milliseconds through the entire integral, rounding only once.
    fn spans(&self) -> impl Iterator<Item = (u64, u64, f64)> + '_ {
        let mut start = self.src_start_ms;
        let mut rate = self.speed;
        self.speed_changes
            .iter()
            .copied()
            .chain(std::iter::once(SpeedChange {
                src_ms: self.src_end_ms,
                speed: 1.,
            }))
            .map(move |p| {
                let span = (start, p.src_ms, rate as f64);
                start = p.src_ms;
                rate = p.speed;
                span
            })
    }
    pub fn output_at_source(&self, src: u64) -> u64 {
        let mut elapsed = 0.;
        for (a, b, rate) in self.spans() {
            elapsed += src.min(b).saturating_sub(a) as f64 / rate;
            if src <= b {
                break;
            }
        }
        self.out_start_ms + elapsed.round() as u64
    }
    pub fn source_at_output(&self, out: u64) -> u64 {
        if out >= self.out_end_ms {
            return self.src_end_ms;
        }
        let mut left = out.saturating_sub(self.out_start_ms) as f64;
        for (a, b, rate) in self.spans() {
            let dur = (b - a) as f64 / rate;
            if left <= dur {
                return a + ((left * rate).round() as u64).min(b - a);
            }
            left -= dur;
        }
        self.src_end_ms
    }

    fn replace_speed(&mut self, start: u64, end: u64, mut changes: Vec<SpeedChange>) {
        if start >= end {
            return;
        }
        if end < self.src_end_ms {
            changes.push(SpeedChange {
                src_ms: end,
                speed: self.rate(end),
            })
        }
        self.speed_changes
            .retain(|p| p.src_ms < start || p.src_ms > end);
        self.speed_changes.extend(changes);
        self.speed_changes.sort_by_key(|p| p.src_ms);
        self.trim_speed();
        let mut prev = self.speed;
        self.speed_changes.retain(|p| {
            let keep = prev != p.speed;
            prev = p.speed;
            keep
        });
    }
}

fn video(seg: &KeptSegment, assets: &BTreeMap<String, MediaAsset>) -> bool {
    !assets
        .get(&seg.asset_id)
        .is_some_and(|a| a.kind == AssetKind::Image)
}

impl SpeedRange {
    pub(crate) fn apply(
        &self,
        segs: &mut [KeptSegment],
        assets: &BTreeMap<String, MediaAsset>,
    ) -> Result<(), &'static str> {
        let (base, duration) = if let Some(i) = self.segment_index {
            let s = segs.get(i).ok_or("invalid segmentIndex")?;
            (s.out_start_ms, s.out_end_ms - s.out_start_ms)
        } else {
            (0, segs.last().map_or(0, |s| s.out_end_ms))
        };
        if self.start_ms >= self.end_ms
            || self.end_ms > duration
            || !(0.25..=4.).contains(&self.speed)
        {
            return Err("check startMs, endMs and speed (0.25–4)");
        }
        let mut edited = false;
        for s in segs.iter_mut().filter(|s| {
            s.out_end_ms > base + self.start_ms
                && s.out_start_ms < base + self.end_ms
                && video(s, assets)
        }) {
            let start = s.source_at_output(base + self.start_ms);
            let end = s.source_at_output(base + self.end_ms);
            if start < end {
                s.replace_speed(
                    start,
                    end,
                    vec![SpeedChange {
                        src_ms: start,
                        speed: self.speed,
                    }],
                );
                edited = true;
            }
        }
        if edited {
            Ok(())
        } else {
            Err("range contains no video samples")
        }
    }
}

// Original timing profiles. The middle node is the movable action beat.
fn profile(name: &str) -> Option<[f32; 7]> {
    Some(match name {
        "montage" => [1., 2.5, 1., 0.5, 1., 2.5, 1.],
        "hero_time" => [1., 1., 2., 0.3, 0.5, 1., 1.],
        "bullet" => [1., 2., 3., 0.25, 3., 2., 1.],
        "jump_cut" => [1., 1., 3.5, 1., 3.5, 1., 1.],
        "flash_in" => [4., 3., 1.5, 0.6, 1., 1., 1.],
        "flash_out" => [1., 1., 1., 0.6, 1.5, 3., 4.],
        _ => return None,
    })
}

impl SpeedCurve {
    pub(crate) fn apply(
        &self,
        segs: &mut [KeptSegment],
        assets: &BTreeMap<String, MediaAsset>,
    ) -> Result<(), &'static str> {
        let s = segs
            .get_mut(self.segment_index)
            .ok_or("invalid segmentIndex")?;
        let dur = s.out_end_ms - s.out_start_ms;
        let a = self.start_ms.unwrap_or(0);
        let b = self.end_ms.unwrap_or(dur);
        if !video(s, assets) || a >= b || b > dur {
            return Err("select a video interval within the segment");
        }
        let len = b - a;
        let intensity = self.intensity.unwrap_or(1.);
        if !(0.0..=1.).contains(&intensity) {
            return Err("intensity must be 0–1");
        }
        let nodes = if let Some(name) = &self.preset {
            if !self.nodes.is_empty() {
                return Err("choose preset or nodes");
            }
            let rates = profile(name).ok_or("unknown preset")?;
            let focus = self.focus_ms.unwrap_or(len / 2);
            if focus == 0 || focus >= len {
                return Err("focusMs must be inside the interval");
            }
            rates
                .into_iter()
                .enumerate()
                .map(|(i, speed)| {
                    let offset_ms = if i <= 3 {
                        focus * i as u64 / 3
                    } else {
                        focus + (len - focus) * (i - 3) as u64 / 3
                    };
                    SpeedNode { offset_ms, speed }
                })
                .collect()
        } else {
            if self.focus_ms.is_some() || self.nodes.len() < 2 {
                return Err("supply preset or at least two nodes");
            }
            self.nodes.clone()
        };
        if nodes.first().unwrap().offset_ms != 0 || nodes.last().unwrap().offset_ms != len {
            return Err("nodes must cover offsetMs 0 through interval duration");
        }
        let mut points = Vec::new();
        for n in nodes {
            if n.offset_ms > len || !(0.25..=4.).contains(&n.speed) {
                return Err("invalid offsetMs or speed (0.25–4)");
            }
            let src = s.source_at_output(s.out_start_ms + a + n.offset_ms);
            if points.last().is_some_and(|&(prev, _)| src <= prev) {
                return Err("use strictly increasing, distinct node times");
            }
            points.push((src, 1. + (n.speed - 1.) * intensity));
        }
        let mut changes = Vec::new();
        for pair in points.windows(2) {
            let (start, from) = pair[0];
            let (end, to) = pair[1];
            let count = (end - start).div_ceil(50).clamp(2, 64).min(end - start);
            for i in 0..count {
                let t = if count == 1 {
                    0.
                } else {
                    i as f32 / (count - 1) as f32
                };
                let speed = from + (to - from) * t * t * (3. - 2. * t);
                changes.push(SpeedChange {
                    src_ms: start + (end - start) * i / count,
                    speed,
                });
            }
        }
        s.replace_speed(points[0].0, points.last().unwrap().0, changes);
        Ok(())
    }
}

#[cfg(test)]
mod tests {
    use crate::{build_plan, map_src_to_out, EditRequest, MediaProbe, Transcript};
    use serde_json::{json, Value};

    fn plan(ops: Value) -> crate::EditPlan {
        let probe = MediaProbe {
            duration_ms: 10_000,
            width: 1080,
            height: 1920,
            fps: 30.,
            has_audio: false,
            is_hdr: false,
            rotation_degrees: 0,
            flip_horizontal: false,
            flip_vertical: false,
            file_name: "speed.mp4".into(),
            content_uri: None,
        };
        let req = EditRequest {
            clip_ops: serde_json::from_value(ops).unwrap(),
            ..Default::default()
        };
        build_plan("speed", 1, &probe, &Transcript::default(), &req)
    }

    #[test]
    fn range_survives_split_and_restores_original_rate() {
        let p = plan(json!([
            {"op":"set_speed_range","startMs":2000,"endMs":6000,"speed":2},
            {"op":"split_segment","segmentIndex":0,"offsetMs":3000}
        ]));
        assert_eq!(p.stats.output_duration_ms, 8000);
        assert_eq!(p.kept_segments.len(), 2);
        let right = &p.kept_segments[1];
        assert_eq!(right.src_start_ms, 4000);
        assert_eq!(right.speed, 2.);
        assert_eq!(right.source_at_output(5000), 7000);
        assert_eq!(map_src_to_out(5000, &p.kept_segments), Some(3500));
    }

    #[test]
    fn global_range_uses_pre_edit_coordinates_across_cuts() {
        let p = plan(json!([
            {"op":"split_segment","segmentIndex":0,"offsetMs":4000},
            {"op":"set_speed_range","startMs":2000,"endMs":6000,"speed":2}
        ]));
        assert_eq!(p.kept_segments[0].out_end_ms, 3000);
        assert_eq!(p.kept_segments[1].source_at_output(4000), 6000);
        assert_eq!(p.stats.output_duration_ms, 8000);
    }

    #[test]
    fn profiles_keep_one_clip_and_preserve_outer_windows() {
        for name in [
            "montage",
            "hero_time",
            "bullet",
            "jump_cut",
            "flash_in",
            "flash_out",
        ] {
            let p = plan(
                json!([{"op":"set_speed_curve","segmentIndex":0,"startMs":1000,"endMs":8000,"preset":name,"focusMs":1800,"intensity":0.8}]),
            );
            assert_eq!(p.kept_segments.len(), 1);
            let s = &p.kept_segments[0];
            assert!(!s.speed_changes.is_empty());
            assert_eq!(s.rate(900), 1.);
            assert_eq!(s.rate(8000), 1.);
            assert!(s.source_at_output(s.output_at_source(2800)).abs_diff(2800) <= 2);
        }
    }

    #[test]
    fn nodes_are_local_and_full_speed_override_clears_them() {
        let curve = json!({"op":"set_speed_curve","segmentIndex":0,"startMs":1000,"endMs":5000,
            "nodes":[{"offsetMs":0,"speed":1},{"offsetMs":2000,"speed":0.5},{"offsetMs":4000,"speed":2}]});
        let p = plan(json!([curve]));
        assert_eq!(p.kept_segments[0].rate(3000), 0.5);
        let reset = plan(json!([curve,{"op":"set_clip_speed","segmentIndex":0,"speed":1}]));
        assert!(reset.kept_segments[0].speed_changes.is_empty());
        assert_eq!(reset.stats.output_duration_ms, 10000);
    }
}
