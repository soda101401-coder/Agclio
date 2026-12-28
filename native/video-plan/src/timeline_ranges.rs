//! Explicit, half-open source ranges override heuristic transcript edits.
//! Canonical overrides are disjoint, sorted, and last edit wins.
use serde::{Deserialize, Serialize};

#[derive(Clone, Copy, Debug, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "snake_case")]
pub enum RangeAction { Cut, Restore }

#[derive(Clone, Copy, Debug, Default, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "snake_case")]
pub enum RangeTimeline { #[default] Source, Output }

#[derive(Clone, Copy, Debug, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all="camelCase")]
pub struct TimelineRangeEdit {
    pub action: RangeAction,
    pub start_ms: u64,
    pub end_ms: u64,
    #[serde(default)]
    pub timeline: RangeTimeline,
}

impl TimelineRangeEdit {
    pub fn source(action:RangeAction,start_ms:u64,end_ms:u64)->Self {
        Self {action,start_ms,end_ms,timeline:RangeTimeline::Source}
    }
}

// Existing source overrides are canonical. Replace any covered intervals with
// the new operation; preserve their unaffected tails, then merge like neighbors.
pub fn overlay(edits:&mut Vec<TimelineRangeEdit>,edit:TimelineRangeEdit) {
    if edit.timeline!=RangeTimeline::Source || edit.start_ms>=edit.end_ms {return;}
    let mut next=Vec::with_capacity(edits.len()+2);
    for old in edits.drain(..) {
        if old.end_ms<=edit.start_ms || old.start_ms>=edit.end_ms {next.push(old);continue;}
        if old.start_ms<edit.start_ms {
            next.push(TimelineRangeEdit{end_ms:edit.start_ms,..old});
        }
        if old.end_ms>edit.end_ms {
            next.push(TimelineRangeEdit{start_ms:edit.end_ms,..old});
        }
    }
    next.push(edit);
    next.sort_unstable_by_key(|r|r.start_ms);
    for item in next {
        if let Some(last)=edits.last_mut() {
            if last.action==item.action && last.end_ms==item.start_ms {
                last.end_ms=item.end_ms;
                continue;
            }
        }
        edits.push(item);
    }
}

fn union_spans(mut spans:Vec<(u64,u64)>)->Vec<(u64,u64)> {
    spans.sort_unstable();
    let mut merged:Vec<(u64,u64)>=Vec::with_capacity(spans.len());
    for (start,end) in spans {
        if start>=end {continue;}
        if let Some(last)=merged.last_mut() {
            if start<=last.1 {last.1=last.1.max(end);continue;}
        }
        merged.push((start,end));
    }
    merged
}

/// Apply explicit overrides AFTER all speech padding and anti-flicker rules.
/// No later heuristic can bridge or extend a deliberate time cut.
pub(crate) fn override_spans(base:Vec<(u64,u64)>,edits:&[TimelineRangeEdit],duration:u64)->(Vec<(u64,u64)>,usize) {
    if edits.is_empty(){return (base,0);}
    let mut spans=union_spans(base);
    let mut cuts=0;
    for edit in edits {
        if edit.timeline!=RangeTimeline::Source {continue;}
        let lo=edit.start_ms.min(duration);
        let hi=edit.end_ms.min(duration);
        if lo>=hi {continue;}
        match edit.action {
            RangeAction::Cut=>{
                let mut next=Vec::with_capacity(spans.len()+1);
                let mut removed=false;
                for (start,end) in spans {
                    if end<=lo || start>=hi {next.push((start,end));continue;}
                    removed=true;
                    if start<lo {next.push((start,lo));}
                    if end>hi {next.push((hi,end));}
                }
                cuts+=usize::from(removed);
                spans=next;
            }
            RangeAction::Restore=>{
                spans.push((lo,hi));
                spans=union_spans(spans);
            }
        }
    }
    (spans,cuts)
}

pub(crate) fn covered_duration(start:u64,end:u64,spans:&[(u64,u64)])->u64 {
    let first=spans.partition_point(|s|s.1<=start);
    spans[first..].iter().take_while(|s|s.0<end)
        .map(|s|s.1.min(end).saturating_sub(s.0.max(start))).sum()
}
