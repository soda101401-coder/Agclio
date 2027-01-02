//! Group dispatch lifecycle, stored with the Dot history transaction. A claim is not native delivery.

use super::chat_routing::{Request, Pace, WaveProgress, WaveReply, WorkEvidence};
use serde::{Deserialize, Serialize};
use serde_json::{Value, json};
use std::collections::{BTreeMap, BTreeSet};
use std::io;
use sha2::{Digest,Sha256};

const MAX_RECEIPT_MESSAGES: usize = 40;

// Final reply interpretation is committed once on the native terminal attempt.
#[derive(Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
pub(super) struct FinalReplyInput {
    raw: String,
    protocol: bool,
    allow_silent_pass: bool,
    suppress_filler: bool,
    work_handoff: bool,
    public_discussion: bool,
    suppress_repeat: bool,
    #[serde(default)]
    published_texts: Vec<String>,
    has_tools: bool,
}
#[derive(Clone, Debug, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
struct FinalReplyOutcome {
    text: String,
    disposition: String,
    stop: bool,
    silent: bool,
    quote: Option<String>,
    handoff_to: Option<String>,
    receipt: GroupReceiptStatus,
}
static LEADING_REPLY_REGEX: std::sync::LazyLock<regex::Regex> = std::sync::LazyLock::new(|| regex::Regex::new(r"(?i)^\s*\[\[?\s*reply(?:_to)?\s*[:#]\s*#?([A-Za-z0-9_-]{1,24})\s*\]?\]\s*").expect("constant reply pattern"));
static LEADING_SILENT_ONLY_REGEX: std::sync::LazyLock<regex::Regex> = std::sync::LazyLock::new(|| regex::Regex::new(r"(?i)^\s*(?:\[\[?\s*(?:PASS|SKIP|NO_REPLY|HEARTBEAT_OK)\s*\]?\]|NO_REPLY|HEARTBEAT_OK)(?:[\s.!。！]*(?:\[\[?\s*(?:PASS|SKIP|NO_REPLY|HEARTBEAT_OK)\s*\]?\]|NO_REPLY|HEARTBEAT_OK))*[\s.!。！]*$").expect("constant reply pattern"));
static TRAILING_STOP_REGEX: std::sync::LazyLock<regex::Regex> = std::sync::LazyLock::new(|| regex::Regex::new(r"(?i)\s*\[\s*(PASS|DONE|SKIP|STOP)\s*\][.。!！]*\s*$").expect("constant reply pattern"));
static PARTIAL_TRAILING_CONTROL_REGEX: std::sync::LazyLock<regex::Regex> = std::sync::LazyLock::new(|| regex::Regex::new(r"(?i)\s*\[(?:P(?:A(?:S(?:S)?)?)?|D(?:O(?:N(?:E)?)?)?|S(?:(?:K(?:I(?:P)?)?)|(?:T(?:O(?:P)?)?))?)$").expect("constant reply pattern"));
static HANDOFF_MARKER: std::sync::LazyLock<regex::Regex> = std::sync::LazyLock::new(|| regex::Regex::new(r"(?i)\[handoff:@([^\]\r\n]{1,160})\]").expect("constant reply pattern"));
static PARTIAL_HANDOFF: std::sync::LazyLock<regex::Regex> = std::sync::LazyLock::new(|| regex::Regex::new(r"(?i)\s*\[(?:h|ha|han|hand|hando|handof|handoff(?::@?[^\]\r\n]*)?)?$").expect("constant reply pattern"));
static LOW_VALUE_FILLER_REGEX: std::sync::LazyLock<regex::Regex> = std::sync::LazyLock::new(|| regex::Regex::new(r"(?i)^(?:i\s+(?:have|don'?t have)\s+(?:nothing|anything)\s+(?:to add|new)|nothing to add|no further comments?|passing(?: on this)?|i'?ll pass|我?没(?:什么)?(?:好|要)?补充(?:的)?|先不插嘴了?|同意[，,]?\s*没补充)[.!。！~]*$").expect("constant reply pattern"));
static LEGACY_STOP: std::sync::LazyLock<regex::Regex> = std::sync::LazyLock::new(|| regex::Regex::new(r"(?i)\s*\[(PASS|DONE)\][.。!！]*\s*$").unwrap());

fn final_reply(input: &FinalReplyInput) -> FinalReplyOutcome {
    let raw = input.raw.trim();
    if !input.protocol {
        let stop = LEGACY_STOP.is_match(raw);
        let text = LEGACY_STOP.replace(raw, "").trim().to_owned();
        let failed = text.is_empty() && !stop && !input.has_tools;
        return FinalReplyOutcome { text, disposition: if failed {"failed"} else {"completed"}.into(),
            stop, silent:false, quote:None, handoff_to:None, receipt:if failed {GroupReceiptStatus::Read} else {GroupReceiptStatus::Spoke} };
    }
    let mut handoff_to = None;
    let trimmed = if input.work_handoff {
        let mut markers = HANDOFF_MARKER.captures_iter(raw);
        let first = markers.next();
        if markers.next().is_none() {
            handoff_to = first.filter(|m|m.get(0).is_some_and(|m|m.end()==raw.len()))
                .and_then(|m|m.get(1)).map(|m|m.as_str().trim().to_owned()).filter(|x|!x.is_empty());
        }
        PARTIAL_HANDOFF.replace(&HANDOFF_MARKER.replace_all(raw,""),"").trim().to_owned()
    } else { raw.to_owned() };
    let (mut text, quote, mut stop, silent) = if trimmed.is_empty() || LEADING_SILENT_ONLY_REGEX.is_match(&trimmed) {
        (String::new(), None, false, input.allow_silent_pass)
    } else {
        let quote = LEADING_REPLY_REGEX.captures(&trimmed).and_then(|m|m.get(1)).map(|m|m.as_str().to_ascii_lowercase());
        let working = LEADING_REPLY_REGEX.replace(&trimmed,"");
        let marker = TRAILING_STOP_REGEX.captures(&working).and_then(|m|m.get(1)).map(|m|m.as_str().to_ascii_uppercase());
        let stripped = TRAILING_STOP_REGEX.replace(&working,"");
        let text = PARTIAL_TRAILING_CONTROL_REGEX.replace(&stripped,"").trim().to_owned();
        let silent = input.allow_silent_pass && (text.is_empty() || LEADING_SILENT_ONLY_REGEX.is_match(&text)
             || (input.suppress_filler && text.encode_utf16().count()<=48 && LOW_VALUE_FILLER_REGEX.is_match(&text)));
        let stop = matches!(marker.as_deref(),Some("STOP"|"DONE")) || (marker.is_some()&&!text.is_empty()&&!silent);
        (if silent {String::new()} else {text}, quote, stop, silent)
    };
    if text.is_empty() || silent { handoff_to=None; }
    let repeat = input.suppress_repeat && input.published_texts.iter().any(|x|x==&text);
    let dropped = (silent || repeat) && !input.has_tools;
    let failed = text.is_empty() && !input.has_tools && !dropped;
    let receipt = if dropped && !raw.is_empty() {GroupReceiptStatus::Passed}
        else if dropped || failed || text.is_empty() {GroupReceiptStatus::Read} else {GroupReceiptStatus::Spoke};
    if dropped { text.clear(); stop &= input.public_discussion; handoff_to=None; }
    FinalReplyOutcome { text, disposition:if dropped {"silent"} else if failed {"failed"} else {"completed"}.into(),
        stop, silent:dropped, quote, handoff_to, receipt }
}


#[derive(Clone, Copy, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "SCREAMING_SNAKE_CASE")]
pub(super) enum GroupReceiptStatus {
    Reading,
    Speaking,
    Read,
    Spoke,
    Passed,
}

#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
struct MessageReceipts {
    message_id: String,
    #[serde(default, skip_serializing_if = "BTreeMap::is_empty")]
    members: BTreeMap<String, GroupReceiptStatus>,
}

#[derive(Default, Serialize, Deserialize)]
pub(super) struct GroupQueue {
    waves: Vec<Wave>,
    #[serde(default)]
    revision: u64,
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    receipts: Vec<MessageReceipts>,
}

#[derive(Serialize, Deserialize)]
struct Wave {
    message_id: String,
    state: WaveState,
    #[serde(default)]
    worker: String,
    #[serde(default)]
    claim_id: String,
    #[serde(default)]
    attempts: BTreeMap<String, Attempt>,
    #[serde(default,skip_serializing_if="Option::is_none")]
    progress: Option<WaveProgress>,
    #[serde(default, skip_serializing_if = "BTreeSet::is_empty")]
    reading_members: BTreeSet<String>,
}

#[derive(Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
enum WaveState { Queued, Claimed, Completed, Failed, Cancelled, Unknown }

#[derive(Serialize, Deserialize)]
struct Attempt {
    member_id: String,
    state: AttemptState,
    #[serde(default)]
    session_id: String,
    #[serde(default, skip_serializing_if="Option::is_none")]
    native: Option<GroupNativeBinding>,
    #[serde(default,skip_serializing_if="Option::is_none")]
    peer: Option<PeerOrigin>,
    #[serde(default,skip_serializing_if="Vec::is_empty")]
    work_evidence: Vec<WorkEvidence>,
    #[serde(default, skip_serializing_if="Option::is_none")]
    final_reply: Option<FinalReplyOutcome>,
}
impl Attempt {
    fn contains_work_evidence(&self, source:&str, text_digest:&str)->bool {
        self.peer.as_ref().is_some_and(|p|p.source_member==source&&p.text_digest==text_digest)
            || self.work_evidence.iter().any(|p|p.source_member==source&&p.text_digest==text_digest)
    }
    fn delivered_work_evidence(&self, source:&str, text_digest:&str)->bool {
        self.native.is_some() && matches!(self.state,AttemptState::Delivered|AttemptState::Completed|AttemptState::Unknown) &&
            self.contains_work_evidence(source,text_digest)
    }
}

#[derive(Serialize, Deserialize)]
struct PeerOrigin {
    source_member: String,
    message_id: String,
    text_digest: String,
}
fn digest(text: &str) -> String { format!("{:x}",Sha256::digest(text.trim().as_bytes())) }

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub(super) struct GroupNativeBinding {
    pub(super) profile: String,
    pub(super) provider: String,
    pub(super) session_id: String,
    pub(super) runtime_id: String,
    pub(super) generation: Option<String>,
    pub(super) execution_id: Option<String>,
    pub(super) bridge_epoch: u64,
    pub(super) baseline_turn: Option<String>,
    #[serde(default)]
    pub(super) expected_turn: Option<String>,
    #[serde(default)]
    pub(super) transport_confirmed: bool,
}

#[derive(Debug, Clone, Deserialize)]
pub(super) struct GroupDispatchRef {
    pub(super) room_id: String,
    pub(super) message_id: String,
    pub(super) worker: String,
    pub(super) claim_id: String,
    pub(super) attempt_id: String,
    pub(super) member_id: String,
}

pub(super) struct NativeDispatchEvidence {
    pub(super) state: AttemptState,
    pub(super) expected_turn: Option<String>,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub(super) enum AttemptState { Reserved, Dispatched, Accepted, Delivered, Completed, Failed, Cancelled, Unknown }

#[derive(Debug, Deserialize)]
#[serde(tag = "operation", rename_all = "snake_case")]
pub(super) enum Command {
    Claim { worker: String, claim_id: String },
    ClaimConcurrent { worker: String, claim_id: String },
    Reserve { worker: String, claim_id: String, attempt_id: String, member_id: String },
    ReservePeer { worker: String, claim_id: String, source_attempt_id: String, message: Value, active_targets: Vec<String> },
    BeginWave { worker: String, claim_id: String, request: Request, pace: Pace },
    AdvanceWave { worker: String, claim_id: String, step: u32, replies: Vec<WaveReply> },
    Observe { worker: String, claim_id: String, attempt_id: String, session_id: String },
    Settle { worker: String, claim_id: String, attempt_id: String, state: AttemptState, #[serde(default)] session_id: String, #[serde(default)] final_reply: Option<FinalReplyInput> },
    UpdatePresence {
        worker: String,
        claim_id: String,
        member_id: String,
        #[serde(default)]
        reading: Option<bool>,
        #[serde(default)]
        receipt: Option<GroupReceiptStatus>,
        #[serde(default)]
        clear_receipt: bool,
    },
    Finish { worker: String, claim_id: String, successful: bool, #[serde(default)] abandoned: bool },
}

impl GroupQueue {
    pub(super) fn revision(&self) -> u64 { self.revision }

    pub(super) fn terminal_ids(&self) -> Vec<&str> {
        self.waves.iter().filter(|w| !matches!(w.state, WaveState::Queued | WaveState::Claimed))
            .map(|w| w.message_id.as_str()).collect()
    }

    pub(super) fn has_open_wave(&self) -> bool {
        self.waves.iter().any(|wave| matches!(wave.state, WaveState::Queued | WaveState::Claimed))
    }

    pub(super) fn pending(&self) -> bool {
        self.waves.iter().any(|w| w.state == WaveState::Queued)
    }

    pub(super) fn presence_json(&self) -> Value {
        let mut reading = BTreeSet::new();
        let mut active_waves = 0usize;
        for wave in &self.waves {
            if wave.state == WaveState::Claimed {
                active_waves += 1;
                for member in &wave.reading_members {
                    reading.insert(member.as_str());
                }
            }
        }
        let mut receipts_map = serde_json::Map::new();
        for entry in &self.receipts {
            if !entry.members.is_empty() {
                receipts_map.insert(entry.message_id.clone(), json!(entry.members));
            }
        }
        json!({
            "running": active_waves > 0,
            "readingMemberIds": reading.into_iter().collect::<Vec<_>>(),
            "receipts": Value::Object(receipts_map),
        })
    }

    fn set_receipt(&mut self, message_id: &str, member_id: &str, status: Option<GroupReceiptStatus>) -> bool {
        if message_id.trim().is_empty() || member_id.trim().is_empty() {
            return false;
        }
        if let Some(pos) = self.receipts.iter().position(|entry| entry.message_id == message_id) {
            let changed = match status {
                Some(next) => self.receipts[pos].members.insert(member_id.to_owned(), next) != Some(next),
                None => self.receipts[pos].members.remove(member_id).is_some(),
            };
            if self.receipts[pos].members.is_empty() {
                self.receipts.remove(pos);
            }
            return changed;
        }
        let Some(next) = status else { return false; };
        let mut members = BTreeMap::new();
        members.insert(member_id.to_owned(), next);
        self.receipts.push(MessageReceipts {
            message_id: message_id.to_owned(),
            members,
        });
        while self.receipts.len() > MAX_RECEIPT_MESSAGES {
            self.receipts.remove(0);
        }
        true
    }

    pub(super) fn clear_receipts(&mut self) {
        if !self.receipts.is_empty() {
            self.receipts.clear();
            self.revision = self.revision.saturating_add(1);
        }
    }

    pub(super) fn enqueue(&mut self, message_id: String) {
        if self.waves.iter().any(|w| w.message_id == message_id) { return; }
        self.revision = self.revision.saturating_add(1);
        self.waves.push(Wave { message_id, state: WaveState::Queued, worker: String::new(),
            claim_id: String::new(), attempts: BTreeMap::new(), progress: None, reading_members: BTreeSet::new() });
    }

    pub(super) fn cancel(&mut self) {
        let mut changed = false;
        for wave in &mut self.waves {
            if !wave.reading_members.is_empty() {
                wave.reading_members.clear();
                changed = true;
            }
            match wave.state {
                WaveState::Queued => { wave.state = WaveState::Cancelled; changed = true; },
                WaveState::Claimed => {
                    changed = true;
                    if wave.has_native_risk(){
                        wave.settle_unfinished();wave.state=wave.interrupted_state();
                    }else{
                        wave.state=WaveState::Cancelled;
                        wave.settle_unfinished();
                    }
                    wave.progress=None;
                }
                _ => {}
            }
        }
        if changed { self.revision = self.revision.saturating_add(1); }
    }

    fn claim_mut(&mut self, worker: &str, claim: &str) -> Option<&mut Wave> {
        self.waves.iter_mut().find(|w| w.state == WaveState::Claimed && w.worker == worker && w.claim_id == claim)
    }

    /// Only the existing protected native dispatch can bind a reserved attempt.
    /// Reusing the same token cannot submit to the CLI twice.
    pub(super) fn bind_native(&mut self, reference: &GroupDispatchRef, binding: GroupNativeBinding) -> bool {
        let Some(index)=self.waves.iter().position(|w|w.state==WaveState::Claimed && w.worker==reference.worker &&
            w.claim_id==reference.claim_id && w.message_id==reference.message_id) else{return false};
        let (through_current,later)=self.waves.split_at_mut(index+1);
        let wave=&mut through_current[index];
        if wave.progress.as_ref().is_some_and(WaveProgress::is_autonomous_followup) &&
            later.iter().any(|w|w.state!=WaveState::Cancelled) {return false;}
        if wave.attempts.get(&reference.attempt_id).is_some_and(|a|a.peer.is_some()) &&
            later.iter().any(|w|matches!(w.state,WaveState::Queued|WaveState::Claimed)) {return false;}
        let Some(attempt)=wave.attempts.get_mut(&reference.attempt_id).filter(|a|a.member_id==reference.member_id&&a.state==AttemptState::Reserved&&a.native.is_none()) else{return false};
        attempt.session_id=binding.session_id.clone();
        attempt.native=Some(binding);
        self.revision=self.revision.saturating_add(1);
        true
    }

    /// Evidence originates in the actual native driver result, not a UI bubble.
    pub(super) fn record_native(&mut self, reference: &GroupDispatchRef, binding: &GroupNativeBinding, evidence: NativeDispatchEvidence) -> bool {
        let Some(attempt)=self.waves.iter_mut().find(|w|w.worker==reference.worker&&w.claim_id==reference.claim_id&&w.message_id==reference.message_id)
            .and_then(|w|w.attempts.get_mut(&reference.attempt_id)).filter(|a|a.member_id==reference.member_id&&a.native.as_ref()==Some(binding)) else{return false};
        if !matches!(attempt.state,AttemptState::Reserved|AttemptState::Unknown){return false}
        let native=attempt.native.as_mut().expect("bound attempt");
        native.expected_turn=evidence.expected_turn;
        native.transport_confirmed=evidence.state!=AttemptState::Unknown;
        // An acknowledgement after cancellation or restart cannot turn an unknown
        // delivery into a live attempt. A real terminal result can still reconcile it.
        if attempt.state!=AttemptState::Unknown||matches!(evidence.state,AttemptState::Completed|AttemptState::Failed|AttemptState::Cancelled) {
            attempt.state=evidence.state;
        }
        self.revision=self.revision.saturating_add(1);
        true
    }

    pub(super) fn apply(&mut self, command: Command) -> io::Result<Value> {
        self.apply_verified(command, |_|None)
    }

    pub(super) fn apply_verified(&mut self, command: Command, verify: impl Fn(&GroupNativeBinding)->Option<AttemptState>) -> io::Result<Value> {
        self.apply_with_handoff(command, verify, |_|false)
    }

    pub(super) fn apply_with_handoff(&mut self, command: Command,
        verify: impl Fn(&GroupNativeBinding)->Option<AttemptState>,
        handoff_ready: impl Fn(&GroupNativeBinding)->bool) -> io::Result<Value> {
        let mut changed = false;
        let result = match command {
            Command::Claim { worker, claim_id } => {
                // The worker is a process lifetime identity. Never recover a dispatch from a
                // predecessor once it bound an attempt: the native send may have occurred.
                // Older individual reservations remain conservative.
                for wave in &mut self.waves {
                    if wave.state == WaveState::Claimed && (wave.worker != worker || wave.claim_id != claim_id) {
                        wave.reading_members.clear();
                        if wave.has_native_risk(){
                            wave.settle_unfinished();wave.state=wave.interrupted_state();wave.progress=None;
                        }else{
                            wave.state=WaveState::Queued;wave.attempts.clear();wave.progress=None;
                        }
                        changed = true;
                    }
                }
                if let Some(active) = self.waves.iter().find(|w| w.state == WaveState::Claimed) {
                    if active.worker == worker && active.claim_id == claim_id {
                        json!({ "messageId": active.message_id, "claimId": active.claim_id })
                    } else { json!({}) }
                } else if let Some(wave) = self.waves.iter_mut().find(|w| w.state == WaveState::Queued) {
                    wave.state = WaveState::Claimed;
                    wave.worker = worker;
                    wave.claim_id = claim_id;
                    changed = true;
                    json!({ "messageId": wave.message_id, "claimId": wave.claim_id })
                } else { json!({}) }
            }
            Command::ClaimConcurrent { worker, claim_id } => {
                // Same APP worker may claim later user interjections without invalidating
                // the current turn. A different process still recovers conservatively.
                for wave in &mut self.waves {
                    if wave.state == WaveState::Claimed && wave.worker != worker {
                        wave.reading_members.clear();
                        if wave.has_native_risk() {
                            wave.settle_unfinished();wave.state=wave.interrupted_state();wave.progress=None;
                        } else {
                            wave.state=WaveState::Queued;wave.attempts.clear();wave.progress=None;
                        }
                        changed=true;
                    }
                }
                if let Some(active)=self.waves.iter().find(|w|w.state==WaveState::Claimed&&w.worker==worker&&w.claim_id==claim_id) {
                    json!({"messageId":active.message_id,"claimId":active.claim_id})
                } else if let Some(wave)=self.waves.iter_mut().find(|w|w.state==WaveState::Queued) {
                    wave.state=WaveState::Claimed;wave.worker=worker;wave.claim_id=claim_id;changed=true;
                    json!({"messageId":wave.message_id,"claimId":wave.claim_id})
                } else {json!({})}
            },
            Command::BeginWave { worker,claim_id,request,pace }=>{
                let mut batch=None;
                // An unaddressed user interjection goes to the already reserved
                // work owner, not whichever role a new text happens to match.
                let active_owner=self.waves.iter().rev().skip_while(|w|w.claim_id!=claim_id||w.worker!=worker).skip(1).find_map(|w| {
                    if w.state!=WaveState::Claimed || w.worker!=worker{return None;}
                    let progress=w.progress.as_ref()?;
                    let owner=progress.work_owner()?;
                    let attempt=w.attempts.get(&progress.attempt_id(owner))?;
                    matches!(attempt.state,AttemptState::Reserved|AttemptState::Dispatched|AttemptState::Accepted|AttemptState::Delivered|AttemptState::Unknown)
                        .then(||owner.to_owned())
                });
                if let Some(wave)=self.claim_mut(&worker,&claim_id).filter(|w|w.progress.is_none()&&w.attempts.is_empty()){
                    if let Some((progress,planned))=WaveProgress::begin(request,pace,active_owner.as_deref()){
                        wave.reserve_batch(&progress);
                        wave.progress=Some(progress);changed=true;batch=Some(planned);
                    }
                }
                json!({"batch":batch})
            },
            Command::AdvanceWave {worker,claim_id,step,replies}=>{
                let interjected=self.waves.iter().skip_while(|w| w.worker!=worker || w.claim_id!=claim_id).skip(1).any(|w|w.state!=WaveState::Cancelled);
                let mut batch=None;
                if let Some(wave)=self.claim_mut(&worker,&claim_id){
                    // A second call for an already advanced step cannot reserve
                    // another identical wave, even after an ambiguous response.
                    if let Some(mut progress)=wave.progress.take(){
                        if progress.step==step&&progress.may_continue&&progress.current_members.iter().all(|member|
                            wave.attempts.get(&progress.attempt_id(member)).is_some_and(|a|
                                matches!(a.state,AttemptState::Delivered|AttemptState::Completed|AttemptState::Failed|AttemptState::Cancelled|AttemptState::Unknown))){
                            let authoritative = progress.current_members.iter().filter_map(|member| {
                                let attempt_id=progress.attempt_id(member);
                                let attempt=wave.attempts.get(&attempt_id)?;
                                let outcome=attempt.final_reply.as_ref()?;
                                if attempt.state!=AttemptState::Completed || outcome.disposition=="failed" {return None;}
                                Some(WaveReply {member_id:member.clone(),attempt_id,text:outcome.text.clone(),
                                    stop:outcome.stop,silent:outcome.silent,handoff_to:outcome.handoff_to.clone()})
                            });
                            let legacy=replies.iter().filter(|r|progress.can_contribute(&r.member_id)&&
                                r.attempt_id==progress.attempt_id(&r.member_id)&&wave.attempts.get(&r.attempt_id)
                                    .is_some_and(|a|a.member_id==r.member_id&&a.state==AttemptState::Completed&&a.final_reply.is_none())).cloned();
                            let verified:Vec<_>=authoritative.chain(legacy)
                                .filter(|r|progress.can_contribute(&r.member_id))
                                .map(|mut reply| {
                                    if reply.handoff_to.is_some() && (!progress.peer_work_handoff(&reply.member_id)
                                        || !wave.attempts.get(&reply.attempt_id).and_then(|a|a.native.as_ref()).is_some_and(&handoff_ready)) {
                                        // The ordinary public correction is still eligible; it cannot transfer work.
                                        reply.handoff_to=None;
                                    }
                                    reply
                                }).collect();
                            let autonomous=progress.is_autonomous_chat();
                            let work=progress.is_work();
                            batch=progress.advance(&verified.iter().collect::<Vec<_>>(),interjected,|speaker,target,text| wave.attempts.values().any(|a|
                                a.member_id==target && (
                                    // Never stack another casual round on an unresolved native delivery.
                                    (autonomous && a.peer.is_none() && a.state!=AttemptState::Completed)
                                    || (if work {a.delivered_work_evidence(speaker,&digest(text))}
                                      else {matches!(a.state,AttemptState::Delivered|AttemptState::Completed|AttemptState::Unknown)
                                        && a.native.is_some() && a.peer.as_ref().is_some_and(|p|p.source_member==speaker&&p.text_digest==digest(text))}))));
                            if batch.is_some(){wave.reserve_batch(&progress);}
                            changed=true;
                        }
                        wave.progress=Some(progress);
                    }
                }
                json!({"batch":batch})
            },
            Command::Reserve { worker, claim_id, attempt_id, member_id } => {
                let mut reserved = false;
                if let Some(wave) = self.claim_mut(&worker, &claim_id).filter(|w|w.progress.is_none()) {
                    // An ambiguous reservation response is never authorization to deliver twice.
                    if !wave.attempts.contains_key(&attempt_id) {
                        wave.attempts.insert(attempt_id, Attempt { member_id, state: AttemptState::Reserved, session_id: String::new(), native: None, peer: None, work_evidence:Vec::new(), final_reply:None });
                        reserved = true;
                        changed = true;
                    }
                }
                json!({"reserved": reserved})
            }
            Command::ReservePeer { worker, claim_id, source_attempt_id, message, active_targets } => {
                let later_user_pending=self.waves.iter().skip_while(|w|w.worker!=worker||w.claim_id!=claim_id)
                    .skip(1).any(|w|matches!(w.state,WaveState::Queued|WaveState::Claimed));
                let mut targets=BTreeMap::new();
                if !later_user_pending && message["type"]=="dot" && message["failed"]!=true
                    && message["groupStatus"].as_str().is_none_or(|s|s=="COMPLETED") {
                    if let (Some(sender),Some(id),Some(text))=(message["groupMemberId"].as_str(),message["id"].as_str(),message["text"].as_str()) {
                        if id.starts_with("dot-native-")&&!text.trim().is_empty() {
                            if let Some(wave)=self.claim_mut(&worker,&claim_id) {
                                if let Some(progress)=wave.progress.as_ref() {
                                    let valid_source=progress.attempt_id(sender)==source_attempt_id &&
                                        progress.current_members.iter().any(|m|m==sender) &&
                                        wave.attempts.get(&source_attempt_id).is_some_and(|a|a.member_id==sender&&a.peer.is_none()&&a.native.is_some()&&matches!(a.state,AttemptState::Reserved|AttemptState::Dispatched|AttemptState::Accepted));
                                    if valid_source {
                                        let peer_count=wave.attempts.values().filter(|a|a.peer.is_some()&&a.native.is_some()).count();
                                        let capacity=progress.peer_budget().saturating_sub(peer_count+
                                            wave.attempts.values().filter(|a|a.peer.is_some()&&a.state==AttemptState::Reserved&&a.native.is_none()).count());
                                        for target in progress.peer_targets(sender,text).into_iter().filter(|t|active_targets.contains(t)) {
                                            if targets.len()>=capacity {break}
                                            let attempt_id=format!("peer:{}",digest(&format!("{}:{id}{}",id.len(),target)));
                                            if wave.attempts.contains_key(&attempt_id) {continue}
                                            let text_digest=digest(text);
                                            if progress.is_work() && wave.attempts.values().any(|a|a.member_id==target &&
                                                (a.delivered_work_evidence(sender,&text_digest) ||
                                                 (matches!(a.state,AttemptState::Reserved|AttemptState::Dispatched|AttemptState::Accepted) &&
                                                    a.contains_work_evidence(sender,&text_digest)))) {continue}
                                            wave.attempts.insert(attempt_id.clone(),Attempt{member_id:target.clone(),state:AttemptState::Reserved,session_id:String::new(),native:None,
                                                peer:Some(PeerOrigin{source_member:sender.to_owned(),message_id:id.to_owned(),text_digest}),work_evidence:Vec::new(),final_reply:None});
                                            targets.insert(target,attempt_id);
                                            changed=true;
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
                json!({"peerAttempts":targets,"deliveryKey":super::chat_context::public_peer_delivery_key(&message)})
            }
            // Older clients may send this based on visible text. It is never native evidence.
            Command::Observe { .. } => json!({}),
            Command::Settle { worker, claim_id, attempt_id, state, session_id: _, final_reply: input } => {
                let mut settled = None;
                let mut outcome = None;
                let mut receipt_update = None;
                if let Some(index)=self.waves.iter().position(|w|w.worker==worker && w.claim_id==claim_id) {
                    let (through_current,later)=self.waves.split_at_mut(index+1);
                    let wave=&mut through_current[index];
                    let cancelled_followup=wave.progress.as_ref().is_some_and(WaveProgress::is_autonomous_followup) &&
                        later.iter().any(|w|w.state!=WaveState::Cancelled);
                    if let Some(attempt)=wave.attempts.get_mut(&attempt_id) {
                        if matches!(attempt.state, AttemptState::Reserved | AttemptState::Dispatched | AttemptState::Accepted | AttemptState::Unknown) {
                            let actual=if let Some(native)=attempt.native.as_ref() {
                                verify(native).filter(|s|matches!(s,AttemptState::Completed|AttemptState::Failed|AttemptState::Cancelled)).unwrap_or(AttemptState::Unknown)
                            } else if attempt.state==AttemptState::Reserved && cancelled_followup {
                                // No owner was bound; a newer user superseded this optional round.
                                AttemptState::Cancelled
                            } else if attempt.state==AttemptState::Reserved&&matches!(state,AttemptState::Failed|AttemptState::Cancelled) {
                                // No native dispatch was issued; a proven host preparation failure may end.
                                state
                            } else {AttemptState::Unknown};
                            if attempt.state!=actual {
                                attempt.state=actual; changed=true;
                            }
                        }
                        settled=Some(attempt.state);
                        if attempt.state==AttemptState::Completed && wave.state==WaveState::Claimed {
                            if attempt.final_reply.is_none() {
                                if let Some(input)=input.as_ref() {
                                    let parsed=final_reply(input);
                                    receipt_update=Some((wave.message_id.clone(),attempt.member_id.clone(),parsed.receipt));
                                    attempt.final_reply=Some(parsed);
                                    changed=true;
                                }
                            }
                        }
                        outcome=attempt.final_reply.clone();
                        if matches!(attempt.state, AttemptState::Completed | AttemptState::Failed | AttemptState::Cancelled | AttemptState::Delivered | AttemptState::Unknown) {
                            let member_id = attempt.member_id.clone();
                            if wave.reading_members.remove(&member_id) {
                                changed = true;
                            }
                        }
                    }
                }
                if let Some((message,member,receipt))=receipt_update {
                    changed |= self.set_receipt(&message,&member,Some(receipt));
                }
                json!({"attemptState":settled,"finalReply":outcome})
            }
            Command::UpdatePresence { worker, claim_id, member_id, reading, receipt, clear_receipt } => {
                let mut updated = false;
                let trimmed = member_id.trim();
                if !trimmed.is_empty() {
                    let claimed_message_id = if let Some(wave) = self.claim_mut(&worker, &claim_id) {
                        updated = true;
                        match reading {
                            Some(true) => {
                                if wave.reading_members.insert(trimmed.to_owned()) {
                                    changed = true;
                                }
                            }
                            Some(false) => {
                                if wave.reading_members.remove(trimmed) {
                                    changed = true;
                                }
                            }
                            None => {}
                        }
                        Some(wave.message_id.clone())
                    } else {
                        None
                    };
                    if let Some(message_id) = claimed_message_id {
                        if clear_receipt {
                            if self.set_receipt(&message_id, trimmed, None) {
                                changed = true;
                            }
                        } else if let Some(status) = receipt {
                            if self.set_receipt(&message_id, trimmed, Some(status)) {
                                changed = true;
                            }
                        }
                    }
                }
                json!({"updated": updated})
            }
            Command::Finish { worker, claim_id, successful, abandoned } => {
                let mut finished = false;
                if let Some(wave) = self.claim_mut(&worker, &claim_id) {
                    wave.reading_members.clear();
                    wave.settle_unfinished();
                    wave.state = if abandoned && !wave.has_native_risk() {
                        wave.attempts.clear();wave.progress=None;WaveState::Queued
                    } else if abandoned {
                        wave.interrupted_state()
                    } else if wave.attempts.values().any(|a| a.peer.is_none() && a.state == AttemptState::Unknown) {
                        WaveState::Unknown
                    } else if !successful || wave.attempts.values().any(|a| a.peer.is_none() && a.state == AttemptState::Failed) {
                        WaveState::Failed
                    } else if wave.attempts.values().any(|a| a.peer.is_none() && a.state == AttemptState::Cancelled) {
                        WaveState::Cancelled
                    } else { WaveState::Completed };
                    finished = wave.state != WaveState::Queued;
                    if finished{wave.progress=None;}
                    changed = true;
                }
                json!({"finished": finished})
            }
        };
        let mut result = result;
        if changed { self.revision = self.revision.saturating_add(1); }
        result["queueRevision"] = json!(self.revision);
        result["pending"] = json!(self.pending());
        result["changed"] = json!(changed);
        result["unknown"] = json!(self.waves.iter().filter(|w| w.state == WaveState::Unknown).map(|w| &w.message_id).collect::<Vec<_>>());
        result["terminalPayloads"] = json!(self.terminal_ids());
        result["groupPresence"] = self.presence_json();
        Ok(result)
    }
}

impl Wave {
    fn has_native_risk(&self)->bool{
        if self.progress.is_none(){!self.attempts.is_empty()}
        else{self.attempts.values().any(|attempt|attempt.native.is_some())}
    }
    fn reserve_batch(&mut self,progress:&WaveProgress){
        for member in &progress.current_members{
            self.attempts.entry(progress.attempt_id(member)).or_insert_with(||Attempt{member_id:member.clone(),state:AttemptState::Reserved,session_id:String::new(),native:None,peer:None,work_evidence:progress.ordinary_work_evidence(member),final_reply:None});
        }
    }
    fn settle_unfinished(&mut self) {
        let batch_reservations = self.progress.is_some();
        for attempt in self.attempts.values_mut() {
            if batch_reservations && attempt.native.is_none() &&
                matches!(attempt.state, AttemptState::Reserved | AttemptState::Unknown) {
                // New batches bind durably before their one native send. A
                // lost batch response or interrupted host cannot have sent
                // any still-unbound attempts.
                attempt.state = AttemptState::Cancelled;
            } else if matches!(attempt.state, AttemptState::Reserved | AttemptState::Dispatched | AttemptState::Accepted) {
                attempt.state = AttemptState::Unknown;
            }
        }
    }

    fn interrupted_state(&self) -> WaveState {
        // Preserve conservative recovery for old individual reservations.
        let Some(progress)=self.progress.as_ref() else{return WaveState::Unknown};
        if self.attempts.values().any(|a|a.peer.is_none()&&a.state==AttemptState::Unknown){WaveState::Unknown}
        else if self.attempts.values().any(|a|a.peer.is_none()&&a.state==AttemptState::Failed){WaveState::Failed}
        else if !progress.may_continue&&self.attempts.values().filter(|a|a.peer.is_none()).all(|a|matches!(a.state,AttemptState::Completed|AttemptState::Delivered)){WaveState::Completed}
        else{WaveState::Cancelled}
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn command(queue: &mut GroupQueue, value: Value) -> Value {
        queue.apply(serde_json::from_value(value).unwrap()).unwrap()
    }
    fn claim(queue: &mut GroupQueue, worker: &str, id: &str) -> Value {
        command(queue, json!({"operation":"claim","worker":worker,"claim_id":id}))
    }
    fn reserve(queue: &mut GroupQueue, worker: &str, id: &str, attempt: &str, member: &str) -> Value {
        command(queue, json!({"operation":"reserve","worker":worker,"claim_id":id,"attempt_id":attempt,"member_id":member}))
    }

    #[test]
    fn same_worker_interjection_preserves_first_claim_and_delivery_is_not_completion() {
        let mut q=GroupQueue::default();q.enqueue("first".into());q.enqueue("next".into());
        let concurrent=|q:&mut GroupQueue,claim:&str|command(q,json!({"operation":"claim_concurrent","worker":"worker","claim_id":claim}));
        assert_eq!(concurrent(&mut q,"claim")["messageId"],"first");
        assert_eq!(reserve(&mut q,"worker","claim","original","member")["reserved"],true);
        let original=reference("first","original","member");
        let binding=binding("native");
        assert!(q.bind_native(&original,binding.clone()));
        assert_eq!(concurrent(&mut q,"next-claim")["messageId"],"next");
        assert_eq!(reserve(&mut q,"worker","next-claim","supplement","member")["reserved"],true);
        let mut supplement=reference("next","supplement","member");supplement.claim_id="next-claim".into();
        assert!(q.bind_native(&supplement,binding.clone()));
        assert!(q.record_native(&supplement,&binding,NativeDispatchEvidence{state:AttemptState::Delivered,expected_turn:None}));
        assert_eq!(command(&mut q,json!({"operation":"settle","worker":"worker","claim_id":"next-claim","attempt_id":"supplement","state":"completed"}))["attemptState"],"delivered");
        assert_eq!(command(&mut q,json!({"operation":"finish","worker":"worker","claim_id":"next-claim","successful":true}))["finished"],true);
        assert!(q.claim_mut("worker","claim").is_some());
        assert!(!q.bind_native(&supplement,binding.clone()));
        assert!(q.record_native(&original,&binding,NativeDispatchEvidence{state:AttemptState::Completed,expected_turn:Some("native-turn".into())}));
    }

    #[test]
    fn only_unattempted_native_delivery_recovers_after_process_restart() {
        let mut q = GroupQueue::default();
        q.enqueue("original".into());
        q.enqueue("next".into());
        assert_eq!(claim(&mut q, "before", "claim")["messageId"], "original");
        let raw = serde_json::to_vec(&q).unwrap();
        let mut q: GroupQueue = serde_json::from_slice(&raw).unwrap();
        assert_eq!(claim(&mut q, "after", "claim2")["messageId"], "original");
        assert_eq!(reserve(&mut q, "after", "claim2", "a", "m")["reserved"], true);
        assert_eq!(reserve(&mut q, "after", "claim2", "a", "m")["reserved"], false);
        let raw = serde_json::to_vec(&q).unwrap();
        let mut q: GroupQueue = serde_json::from_slice(&raw).unwrap();
        assert_eq!(claim(&mut q, "after2", "claim3")["messageId"], "next");
        assert!(q.waves[0].state == WaveState::Unknown);
        assert!(q.waves[0].attempts["a"].state == AttemptState::Unknown);
        q.enqueue("original".into());
        assert_eq!(q.waves.len(), 2);
    }

    #[test]
    fn concurrent_members_have_distinct_native_attempt_receipts_and_cancel_clears_pending() {
        let mut q = GroupQueue::default();
        q.enqueue("first".into()); q.enqueue("queued".into());
        claim(&mut q, "worker", "claim");
        assert_eq!(reserve(&mut q, "worker", "claim", "a", "m1")["reserved"], true);
        assert_eq!(reserve(&mut q, "worker", "claim", "b", "m2")["reserved"], true);
        let reference=reference("first","a","m1");
        let binding=binding("session-a");
        assert!(q.bind_native(&reference,binding.clone()));
        assert!(q.record_native(&reference,&binding,NativeDispatchEvidence{state:AttemptState::Completed,expected_turn:Some("native-turn".into())}));
        command(&mut q,json!({"operation":"settle","worker":"worker","claim_id":"claim","attempt_id":"a","state":"completed"}));
        q.cancel();
        assert!(!q.pending());
        assert!(q.waves[0].attempts["a"].state == AttemptState::Completed);
        assert!(q.waves[0].attempts["b"].state == AttemptState::Unknown);
        assert!(q.waves[1].state == WaveState::Cancelled);
    }

    #[test]
    fn group_terminal_cannot_be_claimed_by_ui_without_native_binding() {
        let mut q=GroupQueue::default();
        q.enqueue("first".into()); claim(&mut q,"worker","claim");
        reserve(&mut q,"worker","claim","attempt","member");
        command(&mut q,json!({"operation":"settle","worker":"worker","claim_id":"claim","attempt_id":"attempt","state":"completed","session_id":"guessed"}));
        assert_eq!(q.waves[0].attempts["attempt"].state,AttemptState::Unknown);
    }

    fn reference(message: &str, attempt: &str, member: &str) -> GroupDispatchRef {
        GroupDispatchRef{room_id:"room".into(),message_id:message.into(),worker:"worker".into(),claim_id:"claim".into(),attempt_id:attempt.into(),member_id:member.into()}
    }
    fn binding(id: &str) -> GroupNativeBinding {
        GroupNativeBinding{profile:"default".into(),provider:"codex".into(),session_id:id.into(),runtime_id:"runtime".into(),generation:Some("1".into()),execution_id:None,bridge_epoch:1,baseline_turn:Some("previous-turn".into()),expected_turn:None,transport_confirmed:false}
    }

    #[test]
    fn native_attempt_is_exactly_bound_and_cannot_be_replayed_or_terminalized_by_ui() {
        let mut q=GroupQueue::default();
        q.enqueue("first".into()); claim(&mut q,"worker","claim");
        reserve(&mut q,"worker","claim","attempt","member");
        let reference=reference("first","attempt","member");
        let binding=binding("native");
        assert!(!q.bind_native(&super::tests::reference("different","attempt","member"),binding.clone()));
        assert!(!q.bind_native(&super::tests::reference("first","attempt","other"),binding.clone()));
        assert!(q.bind_native(&reference,binding.clone()));
        assert!(!q.bind_native(&reference,binding.clone()));
        assert!(q.record_native(&reference,&binding,NativeDispatchEvidence{state:AttemptState::Dispatched,expected_turn:Some("new-turn".into())}));
        let response=q.apply_verified(serde_json::from_value(json!({"operation":"settle","worker":"worker","claim_id":"claim","attempt_id":"attempt","state":"completed","session_id":"fake"})).unwrap(),|native|{
            assert_eq!(native.expected_turn.as_deref(),Some("new-turn"));None
        }).unwrap();
        assert_eq!(response["attemptState"],"unknown");
        assert_eq!(q.waves[0].attempts["attempt"].session_id,"native");
        let response=q.apply_verified(serde_json::from_value(json!({"operation":"settle","worker":"worker","claim_id":"claim","attempt_id":"attempt","state":"unknown"})).unwrap(),|_|Some(AttemptState::Completed)).unwrap();
        assert_eq!(response["attemptState"],"completed");
    }

    #[test]
    fn autonomous_public_replies_continue_through_real_reserved_attempts_until_cap() {
        for max_rounds in 3..=5 {
            let mut q=GroupQueue::default();
            q.enqueue("user".into());claim(&mut q,"worker","claim");
            let mut batch=begin_for_rounds(&mut q,"worker","claim","AUTONOMOUS",max_rounds)["batch"].clone();
            for step in 0..max_rounds {
                assert_eq!(batch["step"],step);
                finish_batch(&mut q,&batch,"user");
                let member=if step%2==0 {"a"} else {"b"};
                let input=json!({"operation":"advance_wave","worker":"worker","claim_id":"claim","step":step,
                    "replies":[{"memberId":member,"attemptId":batch["attempts"][member],"text":format!("A distinct opinion {step}"),"stop":false,"silent":false}]});
                let next=command(&mut q,input.clone());
                assert!(command(&mut q,input)["batch"].is_null(),"replayed step cannot reserve more attempts");
                batch=next["batch"].clone();
                if step+1<max_rounds {
                    assert_eq!(batch["deliveries"],json!([if member=="a" {"b"} else {"a"}]));
                } else {assert!(batch.is_null());}
            }
            assert_eq!(q.waves[0].attempts.len(),(max_rounds+2) as usize);
        }
    }

    #[test]
    fn autonomous_stops_after_silence_repetition_or_unconfirmed_peer() {
        for repeat in [false,true] {
            let mut q=GroupQueue::default();
            q.enqueue("user".into());claim(&mut q,"worker","claim");
            let mut batch=begin_for_rounds(&mut q,"worker","claim","AUTONOMOUS",5)["batch"].clone();
            for step in 0..3 {
                finish_batch(&mut q,&batch,"user");
                let member=if step%2==0 {"a"} else {"b"};
                let silent=!repeat && step==2;
                let text=if silent {"[PASS]"} else if step==2 {"  FIRST   idea "} else if step==0 {"First idea"} else {"A different idea"};
                batch=command(&mut q,json!({"operation":"advance_wave","worker":"worker","claim_id":"claim","step":step,
                    "replies":[{"memberId":member,"attemptId":batch["attempts"][member],"text":text,"stop":false,"silent":silent}]}))["batch"].clone();
            }
            assert!(batch.is_null());
        }
        let mut q=GroupQueue::default();
        q.enqueue("user".into());claim(&mut q,"worker","claim");
        let first=begin_for(&mut q,"worker","claim","AUTONOMOUS")["batch"].clone();
        for (member,id) in first["attempts"].as_object().unwrap() {
            let native=binding(member); let attempt=reference("user",id.as_str().unwrap(),member);
            assert!(q.bind_native(&attempt,native.clone()));
            assert!(q.record_native(&attempt,&native,NativeDispatchEvidence{
                state:if member=="b" {AttemptState::Unknown} else {AttemptState::Completed},
                expected_turn:Some(format!("turn-{member}"))}));
        }
        let next=command(&mut q,json!({"operation":"advance_wave","worker":"worker","claim_id":"claim","step":0,
            "replies":[{"memberId":"a","attemptId":first["attempts"]["a"],"text":"@b a new thought","stop":false,"silent":false}]}));
        assert!(next["batch"].is_null(),"unknown native recipient must not receive another optional turn");
    }

    #[test]
    fn newer_user_supersedes_reserved_but_not_bound_autonomous_round() {
        let mut q=GroupQueue::default();
        q.enqueue("user".into());claim(&mut q,"worker","claim");
        let first=begin_for(&mut q,"worker","claim","AUTONOMOUS")["batch"].clone();
        finish_batch(&mut q,&first,"user");
        let next=command(&mut q,json!({"operation":"advance_wave","worker":"worker","claim_id":"claim","step":0,
            "replies":[{"memberId":"a","attemptId":first["attempts"]["a"],"text":"@b Different idea","stop":false,"silent":false}]}))["batch"].clone();
        let attempt=next["attempts"]["b"].as_str().unwrap();
        q.enqueue("new user".into());
        assert!(!q.bind_native(&reference("user",attempt,"b"),binding("B")));
        assert_eq!(command(&mut q,json!({"operation":"settle","worker":"worker","claim_id":"claim","attempt_id":attempt,"state":"unknown"}))["attemptState"],"cancelled");
    }

    #[test]
    fn first_wave_reserves_all_members_once_and_peer_turn_requires_completed_current_speaker() {
        let mut q=GroupQueue::default();
        q.enqueue("user".into());claim(&mut q,"worker","claim");
        let members=json!([
            {"id":"a","displayName":"A","handle":"a","roleTitle":"","persona":"","activity":"CHATTY","mentionOnly":false},
            {"id":"b","displayName":"B","handle":"b","roleTitle":"","persona":"","activity":"LURKER","mentionOnly":true}
        ]);
        let begin=json!({"operation":"begin_wave","worker":"worker","claim_id":"claim","request":{"phase":"wave","members":members,"text":"@a Please help","hasAttachments":false,"quotedMember":null,"lastSpeaker":null,"policy":"AUTO_RELAY","pureChat":true,"maxRelayRounds":3},"pace":"BALANCED"});
        let first=command(&mut q,begin.clone());
        assert_eq!(first["batch"]["deliveries"],json!(["a","b"]));
        assert_eq!(first["batch"]["targets"],json!(["a"]));
        assert!(command(&mut q,begin)["batch"].is_null());
        let attempt=first["batch"]["attempts"]["a"].as_str().unwrap().to_owned();
        let b=first["batch"]["attempts"]["b"].as_str().unwrap().to_owned();
        // Forged visible text is never authority for a second native turn.
        let advance=json!({"operation":"advance_wave","worker":"worker","claim_id":"claim","step":0,
            "replies":[{"memberId":"a","attemptId":attempt,"text":"@b what do you think","stop":false,"silent":false}]});
        assert!(command(&mut q,advance.clone())["batch"].is_null());
        // Real confirmed terminal state is necessary.
        let ra=reference("user",&attempt,"a");let rb=reference("user",&b,"b");let na=binding("A");let nb=binding("B");
        assert!(q.bind_native(&ra,na.clone()));
        assert!(q.bind_native(&rb,nb.clone()));
        assert!(q.record_native(&ra,&na,NativeDispatchEvidence{state:AttemptState::Completed,expected_turn:Some("a-turn".into())}));
        assert!(q.record_native(&rb,&nb,NativeDispatchEvidence{state:AttemptState::Completed,expected_turn:Some("b-turn".into())}));
        let second=command(&mut q,advance.clone());
        assert_eq!(second["batch"]["deliveries"],json!(["b"]));
        assert_ne!(second["batch"]["attempts"]["b"],first["batch"]["attempts"]["b"]);
        assert!(command(&mut q,advance)["batch"].is_null());
    }

    fn reserve_public_peer(q: &mut GroupQueue, source_attempt: &str, item: &str, text: &str, status: &str) -> Value {
        command(q,json!({"operation":"reserve_peer","worker":"worker","claim_id":"claim",
            "source_attempt_id":source_attempt,"active_targets":["b","c"],
            "message":{"type":"dot","id":item,"groupMemberId":"a","text":text,"groupStatus":status}}))
    }

    #[test]
    fn sealed_peer_is_pinned_once_and_confirmed_delivery_is_not_followed_by_duplicate_turn() {
        let mut q=GroupQueue::default();q.enqueue("user".into());claim(&mut q,"worker","claim");
        let begin=begin_for(&mut q,"worker","claim","AUTO_RELAY");
        let a=begin["batch"]["attempts"]["a"].as_str().unwrap();
        let b=begin["batch"]["attempts"]["b"].as_str().unwrap();
        let c=begin["batch"]["attempts"]["c"].as_str().unwrap();
        let item="dot-native-item"; let text="@b stop, use the original plan";
        assert_eq!(reserve_public_peer(&mut q,a,item,text,"COMPLETED")["peerAttempts"],json!({}));
        let ra=reference("user",a,"a");let rb=reference("user",b,"b");let rc=reference("user",c,"c");
        let na=binding("A");let nb=binding("B");let nc=binding("C");
        assert!(q.bind_native(&ra,na.clone()));assert!(q.bind_native(&rb,nb.clone()));assert!(q.bind_native(&rc,nc.clone()));
        assert_eq!(reserve_public_peer(&mut q,a,item,text,"STREAMING")["peerAttempts"],json!({}));
        assert_eq!(reserve_public_peer(&mut q,a,item,"@all stop","COMPLETED")["peerAttempts"],json!({}));
        let reserved=reserve_public_peer(&mut q,a,item,text,"COMPLETED");
        let peer=reserved["peerAttempts"]["b"].as_str().unwrap();
        assert!(reserved["peerAttempts"]["c"].is_null());
        assert_eq!(reserve_public_peer(&mut q,a,item,text,"COMPLETED")["peerAttempts"],json!({}));
        assert!(q.bind_native(&reference("user",peer,"b"),nb.clone()));
        assert!(q.record_native(&reference("user",peer,"b"),&nb,NativeDispatchEvidence{state:AttemptState::Delivered,expected_turn:None}));
        for (r,n) in [(ra,na),(rb,nb),(rc,nc)] {
            assert!(q.record_native(&r,&n,NativeDispatchEvidence{state:AttemptState::Completed,expected_turn:Some("turn".into())}));
        }
        let advance=command(&mut q,json!({"operation":"advance_wave","worker":"worker","claim_id":"claim","step":0,
            "replies":[{"memberId":"a","attemptId":a,"text":text,"stop":false,"silent":false}]}));
        assert!(advance["batch"].is_null());
    }

    #[test]
    fn uncertain_native_peer_is_not_replayed_but_proven_unsent_peer_uses_normal_handoff() {
        for attempted in [false,true] {
            let mut q=GroupQueue::default();q.enqueue("user".into());claim(&mut q,"worker","claim");
            let begin=begin_for(&mut q,"worker","claim","AUTO_RELAY");
            let a=begin["batch"]["attempts"]["a"].as_str().unwrap();let na=binding("A");
            assert!(q.bind_native(&reference("user",a,"a"),na.clone()));
            let reserved=reserve_public_peer(&mut q,a,"dot-native-item","@b stop","COMPLETED");
            let peer=reserved["peerAttempts"]["b"].as_str().unwrap();
            if attempted {
                let r=reference("user",peer,"b");let b=binding("B");
                assert!(q.bind_native(&r,b.clone()));
                assert!(q.record_native(&r,&b,NativeDispatchEvidence{state:AttemptState::Unknown,expected_turn:None}));
            } else { command(&mut q,json!({"operation":"settle","worker":"worker","claim_id":"claim",
                "attempt_id":peer,"state":"cancelled"})); }
            for member in ["a","b","c"] {
                let id=begin["batch"]["attempts"][member].as_str().unwrap();let r=reference("user",id,member);
                let n=if member=="a"{na.clone()}else{binding(member)};
                if member!="a"{assert!(q.bind_native(&r,n.clone()));}
                assert!(q.record_native(&r,&n,NativeDispatchEvidence{state:AttemptState::Completed,expected_turn:Some("turn".into())}));
            }
            let advance=command(&mut q,json!({"operation":"advance_wave","worker":"worker","claim_id":"claim","step":0,
                "replies":[{"memberId":"a","attemptId":a,"text":"@b stop","stop":false,"silent":false}]}));
            if attempted { assert!(advance["batch"].is_null()); }
            else { assert_eq!(advance["batch"]["targets"],json!(["b"])); }
        }
    }

    #[test]
    fn later_user_prevents_peer_bind_and_unbound_peer_does_not_poison_main_wave() {
        let mut q=GroupQueue::default();q.enqueue("user".into());claim(&mut q,"worker","claim");
        let begin=begin_for(&mut q,"worker","claim","AUTO_RELAY");
        let a=begin["batch"]["attempts"]["a"].as_str().unwrap();
        let ra=reference("user",a,"a");let na=binding("A");
        assert!(q.bind_native(&ra,na.clone()));
        let reserved=reserve_public_peer(&mut q,a,"dot-native-item","@b stop","COMPLETED");
        let peer=reserved["peerAttempts"]["b"].as_str().unwrap();
        q.enqueue("later-user".into());
        assert!(!q.bind_native(&reference("user",peer,"b"),binding("B")));
        assert_eq!(reserve_public_peer(&mut q,a,"dot-native-other","@b stop","COMPLETED")["peerAttempts"],json!({}));
        assert_eq!(command(&mut q,json!({"operation":"settle","worker":"worker","claim_id":"claim",
            "attempt_id":peer,"state":"cancelled"}))["attemptState"],"cancelled");
        for member in ["a","b","c"] {
            let attempt=begin["batch"]["attempts"][member].as_str().unwrap();
            let r=reference("user",attempt,member);let n=if member=="a"{na.clone()}else{binding(member)};
            if member!="a"{assert!(q.bind_native(&r,n.clone()));}
            assert!(q.record_native(&r,&n,NativeDispatchEvidence{state:AttemptState::Completed,expected_turn:Some("turn".into())}));
        }
        let finished=command(&mut q,json!({"operation":"finish","worker":"worker","claim_id":"claim","successful":true}));
        assert_eq!(finished["finished"],true);
        assert!(q.waves[0].state==WaveState::Completed);
    }

    fn begin_for(queue:&mut GroupQueue,worker:&str,claim_id:&str,policy:&str)->Value {
        begin_for_rounds(queue,worker,claim_id,policy,3)
    }

    fn begin_for_rounds(queue:&mut GroupQueue,worker:&str,claim_id:&str,policy:&str,max_rounds:u32)->Value {
        command(queue,json!({"operation":"begin_wave","worker":worker,"claim_id":claim_id,
            "request":{"phase":"wave","members":[
                {"id":"a","displayName":"A","handle":"a","roleTitle":"","persona":"","activity":"CHATTY","mentionOnly":false},
                {"id":"b","displayName":"B","handle":"b","roleTitle":"","persona":"","activity":"CHATTY","mentionOnly":false},
                {"id":"c","displayName":"C","handle":"c","roleTitle":"","persona":"","activity":"LURKER","mentionOnly":true}
            ],"text":"@a help", "hasAttachments":false, "quotedMember":null,"lastSpeaker":null,"policy":policy,"pureChat":true,"maxRelayRounds":max_rounds},"pace":"BALANCED"}))
    }

    fn finish_batch(queue:&mut GroupQueue,batch:&Value,message:&str) {
        for (member,id) in batch["attempts"].as_object().unwrap() {
            let native=binding(member);
            let attempt=reference(message,id.as_str().unwrap(),member);
            assert!(queue.bind_native(&attempt,native.clone()));
            assert!(queue.record_native(&attempt,&native,NativeDispatchEvidence{state:AttemptState::Completed,expected_turn:Some(format!("turn-{member}-{id}"))}));
        }
    }

    #[test]
    fn full_fanout_and_relay_cap_preserve_original_policy() {
        let mut q=GroupQueue::default();q.enqueue("first".into());claim(&mut q,"worker","claim");
        let first=begin_for(&mut q,"worker","claim","AUTO_RELAY")["batch"].clone();
        assert_eq!(first["deliveries"],json!(["a","b","c"]));
        assert_eq!(first["targets"],json!(["a"]));
        finish_batch(&mut q,&first,"first");
        let second=command(&mut q,json!({"operation":"advance_wave","worker":"worker","claim_id":"claim","step":0,
            "replies":[{"memberId":"a","attemptId":first["attempts"]["a"],"text":"@b","stop":false,"silent":false}]}))["batch"].clone();
        assert_eq!(second["deliveries"],json!(["b"]));
        assert_eq!(second["peerFollowUp"],true);
        finish_batch(&mut q,&second,"first");
        let third=command(&mut q,json!({"operation":"advance_wave","worker":"worker","claim_id":"claim","step":1,
            "replies":[{"memberId":"b","attemptId":second["attempts"]["b"],"text":"@c","stop":false,"silent":false}]}))["batch"].clone();
        assert_eq!(third["deliveries"],json!(["c"]));
        assert_eq!(third["mayContinue"],false);
        finish_batch(&mut q,&third,"first");
        assert!(command(&mut q,json!({"operation":"advance_wave","worker":"worker","claim_id":"claim","step":2,
            "replies":[{"memberId":"c","attemptId":third["attempts"]["c"],"text":"@a","stop":false,"silent":false}]}))["batch"].is_null());
    }

    #[test]
    fn work_peer_correction_does_not_assign_work_but_confirmed_handoff_does_and_forgery_cannot() {
        let mut q=GroupQueue::default();q.enqueue("user".into());claim(&mut q,"worker","claim");
        let first=command(&mut q,json!({"operation":"begin_wave","worker":"worker","claim_id":"claim",
            "request":{"phase":"wave","members":[
                {"id":"director","displayName":"导演","handle":"导演","roleTitle":"","persona":"","activity":"MODERATE","mentionOnly":false},
                {"id":"editor","displayName":"编辑","handle":"编辑","roleTitle":"","persona":"","activity":"MODERATE","mentionOnly":false},
                {"id":"outside","displayName":"Gemini 外援","handle":"外援","roleTitle":"","persona":"","activity":"LURKER","mentionOnly":true}
            ],"text":"@导演 @编辑 请准备", "hasAttachments":false,"policy":"MENTION_ONLY","pureChat":false,"maxRelayRounds":3},"pace":"BALANCED"}))["batch"].clone();
        assert_eq!(first["targets"],json!(["director"]));
        assert_eq!(first["deliveries"],json!(["director","editor","outside"]));
        finish_batch(&mut q,&first,"user");
        let second=q.apply_with_handoff(serde_json::from_value(json!({"operation":"advance_wave","worker":"worker","claim_id":"claim","step":0,
            "replies":[
                {"memberId":"outside","attemptId":first["attempts"]["outside"],"text":"@导演","handoffTo":"编辑","stop":false,"silent":false},
                {"memberId":"director","attemptId":"forged","text":"@编辑","handoffTo":"编辑","stop":false,"silent":false},
                {"memberId":"director","attemptId":first["attempts"]["director"],"text":"请@外援接手剩余审阅","handoffTo":"外援","stop":false,"silent":false}
            ]})).unwrap(), |_|None, |_|true).unwrap()["batch"].clone();
        assert_eq!(second["deliveries"],json!(["director","outside"]));
        assert_eq!(second["targets"],json!(["outside"]));
        assert_eq!(second["peerFollowUp"],true);
        assert_eq!(second["mayContinue"],true);
    }

    #[test]
    fn work_public_broadcast_is_not_a_new_assignment_and_exact_evidence_is_not_replayed() {
        fn begin_work(q:&mut GroupQueue)->Value {
            q.enqueue("user".into());claim(q,"worker","claim");
            command(q,json!({"operation":"begin_wave","worker":"worker","claim_id":"claim",
                "request":{"phase":"wave","members":[
                    {"id":"a","displayName":"A","handle":"a","roleTitle":"","persona":"","activity":"MODERATE","mentionOnly":false},
                    {"id":"b","displayName":"B","handle":"b","roleTitle":"","persona":"","activity":"MODERATE","mentionOnly":false}
                ],"text":"@a work","hasAttachments":false,"policy":"AUTONOMOUS","pureChat":false,"maxRelayRounds":5},"pace":"BALANCED"}))["batch"].clone()
        }
        fn next(q:&mut GroupQueue,batch:&Value,member:&str,text:&str)->Value {
            command(q,json!({"operation":"advance_wave","worker":"worker","claim_id":"claim","step":batch["step"],
                "replies":[{"memberId":member,"attemptId":batch["attempts"][member],"text":text,"stop":false,"silent":false}]}))["batch"].clone()
        }
        let mut q=GroupQueue::default();
        let first=begin_work(&mut q);
        assert_eq!(first["deliveries"],json!(["a","b"]));
        finish_batch(&mut q,&first,"user");
        assert!(next(&mut q,&first,"a","@all finished review").is_null());

        let mut q=GroupQueue::default();
        let first=begin_work(&mut q);finish_batch(&mut q,&first,"user");
        let second=next(&mut q,&first,"a","@b evidence");
        assert_eq!(second["deliveries"],json!(["b"]));assert_eq!(second["targets"],json!([]));
        finish_batch(&mut q,&second,"user");
        let third=next(&mut q,&second,"b","@a review opinion");
        assert_eq!(third["deliveries"],json!(["a"]));finish_batch(&mut q,&third,"user");
        assert!(next(&mut q,&third,"a","@b evidence").is_null());
    }

    #[test]
    fn work_terminal_and_exact_roster_are_required_for_transfer() {
        for allowed in [false,true] {
            let mut q=GroupQueue::default();q.enqueue("first".into());claim(&mut q,"worker","claim");
            let first=command(&mut q,json!({"operation":"begin_wave","worker":"worker","claim_id":"claim",
                "request":{"phase":"wave","members":[
                    {"id":"a","displayName":"A","handle":"a","roleTitle":"","persona":"","activity":"MODERATE","mentionOnly":false},
                    {"id":"b","displayName":"B","handle":"b","roleTitle":"","persona":"","activity":"MODERATE","mentionOnly":false}
                ],"text":"@a work","hasAttachments":false,"policy":"ROUND_ROBIN","pureChat":false,"maxRelayRounds":3},"pace":"BALANCED"}))["batch"].clone();
            finish_batch(&mut q,&first,"first");
            let cmd=serde_json::from_value(json!({"operation":"advance_wave","worker":"worker","claim_id":"claim","step":0,
                "replies":[{"memberId":"a","attemptId":first["attempts"]["a"],"text":"@b please export remaining clip","handoffTo":"b","stop":false,"silent":false}]})).unwrap();
            let next=q.apply_with_handoff(cmd, |_|None, |_|allowed).unwrap()["batch"].clone();
            assert_eq!(next["deliveries"],json!(["b"]));
            if allowed {
                assert_eq!(next["targets"],json!(["b"]));
                assert_eq!(next["handoff"]["text"],"@b please export remaining clip");
            } else {
                assert_eq!(next["targets"],json!([]));
                assert!(next["handoff"].is_null());
            }
        }
    }

    fn reserved_peer_after_confirmed_first_wave(q:&mut GroupQueue) -> String {
        q.enqueue("first".into());claim(q,"worker","claim");
        let first=begin_for(q,"worker","claim","AUTO_RELAY")["batch"].clone();
        finish_batch(q,&first,"first");
        let next=command(q,json!({"operation":"advance_wave","worker":"worker","claim_id":"claim","step":0,
            "replies":[{"memberId":"a","attemptId":first["attempts"]["a"],"text":"@b","stop":false,"silent":false}]}));
        next["batch"]["attempts"]["b"].as_str().unwrap().to_owned()
    }

    #[test]
    fn lost_peer_batch_response_can_finish_without_unknown_native_delivery() {
        let mut q=GroupQueue::default();
        let peer=reserved_peer_after_confirmed_first_wave(&mut q);
        q.enqueue("next".into());
        let result=command(&mut q,json!({"operation":"finish","worker":"worker","claim_id":"claim","successful":false,"abandoned":false}));
        assert_eq!(result["unknown"],json!([]));
        assert!(q.waves[0].state==WaveState::Failed);
        assert_eq!(q.waves[0].attempts[&peer].state,AttemptState::Cancelled);
        assert_eq!(q.waves[0].attempts["wave-0:a"].state,AttemptState::Completed);
        assert_eq!(claim(&mut q,"new-worker","new-claim")["messageId"],"next");
    }

    #[test]
    fn interrupted_peer_batch_distinguishes_reserved_from_bound_delivery() {
        let mut q=GroupQueue::default();
        let peer=reserved_peer_after_confirmed_first_wave(&mut q);
        q.enqueue("next".into());
        let raw=serde_json::to_vec(&q).unwrap();
        let mut unbound:GroupQueue=serde_json::from_slice(&raw).unwrap();
        let result=claim(&mut unbound,"new-worker","new-claim");
        assert_eq!(result["messageId"],"next");
        assert_eq!(result["unknown"],json!([]));
        assert_eq!(unbound.waves[0].attempts[&peer].state,AttemptState::Cancelled);
        assert_eq!(unbound.waves[0].attempts["wave-0:a"].state,AttemptState::Completed);
        assert!(unbound.waves[0].state==WaveState::Cancelled);

        let attempt=reference("first",&peer,"b");
        assert!(q.bind_native(&attempt,binding("B")));
        let result=claim(&mut q,"new-worker","new-claim");
        assert_eq!(result["messageId"],"next");
        assert_eq!(result["unknown"],json!(["first"]));
        assert_eq!(q.waves[0].attempts[&peer].state,AttemptState::Unknown);
        assert_eq!(q.waves[0].attempts["wave-0:a"].state,AttemptState::Completed);
    }

    #[test]
    fn cancellation_never_claims_unbound_member_delivery_is_unknown() {
        let mut q=GroupQueue::default();
        q.enqueue("first".into());claim(&mut q,"worker","claim");
        let first=begin_for(&mut q,"worker","claim","AUTO_RELAY")["batch"].clone();
        let a=first["attempts"]["a"].as_str().unwrap();
        let b=first["attempts"]["b"].as_str().unwrap();
        assert!(q.bind_native(&reference("first",a,"a"),binding("A")));
        q.cancel();
        assert!(q.waves[0].state==WaveState::Unknown);
        assert_eq!(q.waves[0].attempts[a].state,AttemptState::Unknown);
        assert_eq!(q.waves[0].attempts[b].state,AttemptState::Cancelled);
        assert!(!q.bind_native(&reference("first",b,"b"),binding("B")));
    }

    #[test]
    fn interjection_prevents_peer_followup_and_unbound_batch_can_recover_but_bound_cannot() {
        let mut q=GroupQueue::default();q.enqueue("first".into());claim(&mut q,"worker","claim");
        let first=begin_for(&mut q,"worker","claim","AUTONOMOUS")["batch"].clone();
        finish_batch(&mut q,&first,"first");
        q.enqueue("interjection".into());
        assert!(command(&mut q,json!({"operation":"advance_wave","worker":"worker","claim_id":"claim","step":0,
            "replies":[{"memberId":"a","attemptId":first["attempts"]["a"],"text":"@b","stop":false,"silent":false}]}))["batch"].is_null());
        let mut unbound=GroupQueue::default();unbound.enqueue("first".into());claim(&mut unbound,"worker","claim");
        let first=begin_for(&mut unbound,"worker","claim","AUTO_RELAY")["batch"].clone();
        let raw=serde_json::to_vec(&unbound).unwrap();
        let mut reloaded:GroupQueue=serde_json::from_slice(&raw).unwrap();
        assert_eq!(claim(&mut reloaded,"new-worker","new-claim")["messageId"],"first");
        assert_eq!(begin_for(&mut reloaded,"new-worker","new-claim","AUTO_RELAY")["batch"]["deliveries"],first["deliveries"]);
        let attempt=reference("first",first["attempts"]["a"].as_str().unwrap(),"a");
        assert!(unbound.bind_native(&attempt,binding("A")));
        unbound.enqueue("next".into());
        let raw=serde_json::to_vec(&unbound).unwrap();
        let mut reloaded:GroupQueue=serde_json::from_slice(&raw).unwrap();
        assert_eq!(claim(&mut reloaded,"new-worker","new-claim")["messageId"],"next");
        assert!(reloaded.waves[0].state==WaveState::Unknown);
    }


    #[test]
    fn native_final_reply_protocol_preserves_silence_quotes_and_handoffs() {
        let parse = |raw:&str,work:bool,suppress:bool| final_reply(&FinalReplyInput {
            raw:raw.into(),protocol:true,allow_silent_pass:true,suppress_filler:suppress,
            work_handoff:work,public_discussion:true,suppress_repeat:false,published_texts:Vec::new(),has_tools:false,
        });
        let pass=parse("[PASS]",false,false);
        assert!(pass.silent && !pass.stop && pass.text.is_empty());
        assert_eq!(pass.receipt,GroupReceiptStatus::Passed);
        assert!(parse("",false,false).silent);
        assert_eq!(parse("",false,false).receipt,GroupReceiptStatus::Read);
        assert_eq!(parse("同意，没补充",false,false).text,"同意，没补充");
        assert!(parse("同意，没补充",false,true).silent);
        let quote=parse("[reply:#m1] Reply [DONE]",false,false);
        assert_eq!(quote.quote.as_deref(),Some("m1"));
        assert!(quote.stop && !quote.silent);
        assert_eq!(quote.text,"Reply");
        assert!(parse("[STOP]",false,false).stop);
        assert_eq!(parse("Remaining work [handoff:@审阅]",true,false).handoff_to.as_deref(),Some("审阅"));
        for raw in ["[handoff:@审阅]","Remaining [handoff:@审阅] [handoff:@审阅]","Remaining [handoff:@审阅] extra","@审阅 differing opinion"] {
            assert!(parse(raw,true,false).handoff_to.is_none());
        }
        assert!(parse("Remaining [handoff:@审阅]",false,false).handoff_to.is_none());
    }

    #[test]
    fn final_reply_is_committed_once_only_on_native_completion() {
        let mut q=GroupQueue::default();q.enqueue("first".into());claim(&mut q,"worker","claim");
        assert_eq!(reserve(&mut q,"worker","claim","a","m")["reserved"],true);
        let request=|text:&str|json!({"operation":"settle","worker":"worker","claim_id":"claim","attempt_id":"a","state":"completed",
            "final_reply":{"raw":text,"protocol":true,"allowSilentPass":true,"suppressFiller":false,
                "workHandoff":true,"publicDiscussion":true,"suppressRepeat":false,"hasTools":false}});
        let reference=reference("first","a","m");
        let native=binding("native");
        assert!(q.bind_native(&reference,native.clone()));
        assert!(command(&mut q,request("not completed"))["finalReply"].is_null());
        assert!(q.record_native(&reference,&native,NativeDispatchEvidence{state:AttemptState::Completed,expected_turn:Some("native-turn".into())}));
        let first=command(&mut q,request("Actual reply [handoff:@review]"));
        assert_eq!(first["attemptState"],"completed");
        assert_eq!(first["finalReply"]["text"],"Actual reply");
        assert_eq!(first["finalReply"]["handoffTo"],"review");
        assert_eq!(first["groupPresence"]["receipts"]["first"]["m"],"SPOKE");
        let duplicate=command(&mut q,request("[PASS]"));
        assert_eq!(duplicate["finalReply"],first["finalReply"]);
        assert_eq!(duplicate["queueRevision"],first["queueRevision"]);
    }
    #[test]
    fn advance_cannot_rewrite_native_final_reply_with_client_supplied_text() {
        let mut q=GroupQueue::default();q.enqueue("first".into());claim(&mut q,"worker","claim");
        let first=begin_for(&mut q,"worker","claim","AUTO_RELAY")["batch"].clone();
        finish_batch(&mut q,&first,"first");
        let settled=command(&mut q,json!({"operation":"settle","worker":"worker","claim_id":"claim",
            "attempt_id":first["attempts"]["a"],"state":"completed","final_reply":{
                "raw":"[PASS]","protocol":true,"allowSilentPass":true,"suppressFiller":false,"workHandoff":false,
                "publicDiscussion":false,"suppressRepeat":false,"hasTools":false}}));
        assert_eq!(settled["finalReply"]["silent"],true);
        let forged=command(&mut q,json!({"operation":"advance_wave","worker":"worker","claim_id":"claim","step":0,
            "replies":[{"memberId":"a","attemptId":first["attempts"]["a"],"text":"@b continue","stop":false,"silent":false}]}));
        assert!(forged["batch"].is_null());
    }

    #[test]
    fn presence_tracks_reading_receipts_eviction_and_clears_on_settle_finish_and_recovery() {
        let mut q = GroupQueue::default();
        q.enqueue("msg-1".into());
        let claimed = claim(&mut q, "worker-a", "claim-1");
        assert_eq!(claimed["groupPresence"]["running"], true);
        assert_eq!(claimed["groupPresence"]["readingMemberIds"], json!([]));

        let reading = command(&mut q, json!({
            "operation": "update_presence",
            "worker": "worker-a",
            "claim_id": "claim-1",
            "member_id": "m1",
            "reading": true
        }));
        assert_eq!(reading["updated"], true);
        assert_eq!(reading["groupPresence"]["readingMemberIds"], json!(["m1"]));

        let speaking = command(&mut q, json!({
            "operation": "update_presence",
            "worker": "worker-a",
            "claim_id": "claim-1",
            "member_id": "m1",
            "reading": false,
            "receipt": "SPEAKING"
        }));
        assert_eq!(speaking["groupPresence"]["readingMemberIds"], json!([]));
        assert_eq!(speaking["groupPresence"]["receipts"]["msg-1"]["m1"], "SPEAKING");

        let spoke = command(&mut q, json!({
            "operation": "update_presence",
            "worker": "worker-a",
            "claim_id": "claim-1",
            "member_id": "m1",
            "receipt": "SPOKE"
        }));
        assert_eq!(spoke["groupPresence"]["receipts"]["msg-1"]["m1"], "SPOKE");

        // SupplementAccepted clears receipt without leaving an empty message entry
        let cleared = command(&mut q, json!({
            "operation": "update_presence",
            "worker": "worker-a",
            "claim_id": "claim-1",
            "member_id": "m1",
            "clear_receipt": true
        }));
        assert_eq!(cleared["groupPresence"]["receipts"], json!({}));

        // Settle clears active reading flag for that member
        assert_eq!(reserve(&mut q, "worker-a", "claim-1", "att-2", "m2")["reserved"], true);
        command(&mut q, json!({
            "operation": "update_presence",
            "worker": "worker-a",
            "claim_id": "claim-1",
            "member_id": "m2",
            "reading": true,
            "receipt": "PASSED"
        }));
        let settled = command(&mut q, json!({
            "operation": "settle",
            "worker": "worker-a",
            "claim_id": "claim-1",
            "attempt_id": "att-2",
            "state": "cancelled"
        }));
        assert_eq!(settled["groupPresence"]["readingMemberIds"], json!([]));
        assert_eq!(settled["groupPresence"]["receipts"]["msg-1"]["m2"], "PASSED");

        // Worker crash recovery clears reading_members while preserving settled receipts
        command(&mut q, json!({
            "operation": "update_presence",
            "worker": "worker-a",
            "claim_id": "claim-1",
            "member_id": "m3",
            "reading": true
        }));
        let recovered = command(&mut q, json!({
            "operation": "claim_concurrent",
            "worker": "worker-b",
            "claim_id": "claim-2"
        }));
        assert_eq!(recovered["groupPresence"]["readingMemberIds"], json!([]));
        assert_eq!(recovered["groupPresence"]["receipts"]["msg-1"]["m2"], "PASSED");

        // 40-message eviction cap preserves newest 40 messages
        for i in 2..=45 {
            let msg_id = format!("msg-{i}");
            let cid = format!("claim-{i}");
            q.enqueue(msg_id.clone());
            command(&mut q, json!({"operation":"claim_concurrent","worker":"worker-b","claim_id":cid}));
            command(&mut q, json!({
                "operation": "update_presence",
                "worker": "worker-b",
                "claim_id": cid,
                "member_id": "m1",
                "receipt": "READ"
            }));
            command(&mut q, json!({"operation":"finish","worker":"worker-b","claim_id":cid,"successful":true}));
        }
        let presence = q.presence_json();
        let receipts_obj = presence["receipts"].as_object().unwrap();
        assert_eq!(receipts_obj.len(), 40);
        assert!(!receipts_obj.contains_key("msg-1"));
        assert!(!receipts_obj.contains_key("msg-5"));
        assert_eq!(receipts_obj["msg-6"]["m1"], "READ");
        assert_eq!(receipts_obj["msg-45"]["m1"], "READ");
        assert_eq!(presence["running"], false);

        // Serialization round-trip preserves receipts
        let raw = serde_json::to_vec(&q).unwrap();
        let restored: GroupQueue = serde_json::from_slice(&raw).unwrap();
        assert_eq!(restored.presence_json(), presence);

        q.clear_receipts();
        assert_eq!(q.presence_json()["receipts"], json!({}));
    }
}
