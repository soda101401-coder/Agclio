//! Authoritative speaker selection for Dot's group room; no model execution or transcript state here.

use axum::{Json, response::Response};
use regex::Regex;
use serde::{Deserialize, Serialize};
use serde_json::json;
use sha2::{Digest, Sha256};
use std::{collections::{BTreeMap,HashSet}, sync::LazyLock};

const MAX_AUTO_RESPONDERS: usize = 3;
const MAX_CONCURRENT_PEERS: usize = 4;

const TASK_KEYWORDS: &[&str] = &["查一下", "查下", "帮我查", "搜一下", "搜下", "帮我搜", "调研", "巡检", "监控", "盯着", "盯一下", "定时", "每天", "每小时", "每周", "提醒我", "更新", "新版本", "changelog", "release", "写一个", "帮我写", "改一下", "修复", "排查", "分析", "总结", "对比", "生成", "导出", "运行", "测试", "check ", "search ", "monitor ", "watch ", "schedule ", "every day", "daily ", "hourly ", "find out", "look up", "investigate", "summarize", "build ", "fix ", "debug "];
const FANOUT_CUES: &[&str] = &["都出来", "大家都", "你们都", "一起说", "一起来", "各说一个", "各讲一个", "讲个笑话", "讲个冷笑话", "说个笑话", "都在干嘛", "你们干嘛", "everyone", "all of you"];
static QUICK_BROADCAST: LazyLock<Regex> = LazyLock::new(|| Regex::new(r"(?i)^(?:在吗|在么|在不在|有人吗|有人在吗|都在吗|哈喽|你好|你们好|大家好|早|早安|早上好|午安|中午好|晚上好|晚安|冒个泡|报个到|报到|签到|测试|测试一下|hi|hello|hey|yo|ping|test|anyone there|you there)[!！?？~～.。\s]*$").unwrap());
static HAN: LazyLock<Regex> = LazyLock::new(|| Regex::new(r"^\p{Han}$").unwrap());
static ROLE_TOKENS: LazyLock<Regex> = LazyLock::new(|| Regex::new(r"[\s,，、/|()（）:：]+").unwrap());

#[derive(Debug, Clone, Copy, Deserialize, Serialize, PartialEq, Eq, PartialOrd, Ord)]
#[serde(rename_all = "SCREAMING_SNAKE_CASE")]
enum Activity { Lurker, Moderate, Chatty }

#[derive(Debug, Clone, Copy, Deserialize, Serialize, PartialEq, Eq)]
#[serde(rename_all = "SCREAMING_SNAKE_CASE")]
pub(super) enum Policy { MentionOnly, AutoRelay, RoundRobin, Autonomous }

#[derive(Debug, Clone, Copy, Deserialize, Serialize)]
#[serde(rename_all = "SCREAMING_SNAKE_CASE")]
pub(super) enum Pace { Quiet, Balanced, Lively }

#[derive(Debug, Clone, Deserialize, Serialize)]
#[serde(rename_all = "camelCase")]
pub(super) struct Member {
    id: String,
    #[serde(default)]
    membership_id: String,
    display_name: String,
    handle: String,
    role_title: String,
    persona: String,
    activity: Activity,
    mention_only: bool,
}

impl Member {
    fn lurks(&self) -> bool { self.mention_only || self.activity == Activity::Lurker }
}

#[derive(Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
pub(super) struct WorkAdministrator { member_id: String, membership_id: String }

#[derive(Debug, Deserialize)]
#[serde(tag = "phase", rename_all = "snake_case", rename_all_fields = "camelCase")]
pub(super) enum Request {
    Wave {
        members: Vec<Member>,
        text: String,
        has_attachments: bool,
        quoted_member: Option<String>,
        last_speaker: Option<String>,
        policy: Policy,
        pure_chat: bool,
        #[serde(default)]
        work_administrator: Option<WorkAdministrator>,
        max_relay_rounds: i32,
    },
    Relay {
        members: Vec<Member>,
        text: String,
        speaker: String,
    },
    Peers {
        members: Vec<Member>,
        text: String,
        speaker: String,
        task_targeted: bool,
        #[serde(default)]
        already_delivered: bool,
        pace: Pace,
    },
}

#[derive(Clone, Copy, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "snake_case")]
enum Shape { Parallel, Sequential, Relay, Autonomous }

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct Plan<'a> {
    shape: Shape,
    targets: Vec<&'a str>,
    deliveries: Vec<&'a str>,
    #[serde(skip_serializing_if = "Option::is_none")]
    max_rounds: Option<i32>,
    public_discussion: bool,
    allow_silent_pass: bool,
    task_targeted: bool,
    continue_on_silence: bool,
}

impl<'a> Plan<'a> {
    fn targets(shape: Shape, members: impl IntoIterator<Item = &'a Member>) -> Self {
        Self {
            shape, targets: members.into_iter().map(|m| m.id.as_str()).collect(),
            deliveries: Vec::new(),
            max_rounds: None, public_discussion: false, allow_silent_pass: false,
            task_targeted: false, continue_on_silence: false,
        }
    }
}


use serde_json::Value;

/// One immutable group policy snapshot per claimed user message. Selection and
/// continuation are product policy; native drivers are never reimplemented here.
#[derive(Serialize, Deserialize)]
pub(super) struct WaveProgress {
    members: Vec<Member>,
    shape: Shape,
    pace: Pace,
    pub(super) step: u32,
    max_rounds: u32,
    #[serde(default)]
    peer_budget: usize,
    pub(super) speaker: Option<String>,
    #[serde(default)]
    responders: Vec<String>,
    pub(super) current_members: Vec<String>,
    public_discussion: bool,
    task_targeted: bool,
    // Older queued waves retain their original routing when recovered.
    #[serde(default)]
    work_mode: bool,
    pub(super) may_continue: bool,
    #[serde(default)]
    autonomous_chat: bool,
    // Only bounded hashes of confirmed public replies, not another transcript.
    #[serde(default)]
    seen_public_replies: HashSet<String>,
    // Each ordinary WORK continuation carries only the evidence it forwards.
    #[serde(default)]
    work_evidence: BTreeMap<String, Vec<WorkEvidence>>,
}
#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
pub(super) struct WorkEvidence {
    pub(super) source_member: String,
    pub(super) text_digest: String,
}

#[derive(Debug, Clone, Deserialize)]
#[serde(rename_all="camelCase")]
pub(super) struct WaveReply {
    pub(super) member_id: String,
    pub(super) attempt_id: String,
    pub(super) text: String,
    pub(super) stop: bool,
    pub(super) silent: bool,
    #[serde(default)]
    pub(super) handoff_to: Option<String>,
}

impl WaveProgress {
    pub(super) fn begin(request: Request, pace: Pace, active_work_owner: Option<&str>) -> Option<(Self,Value)> {
        let Request::Wave{members,max_relay_rounds,pure_chat,policy,..}=&request else{return None};
        let planned=plan_with_owner(&request,active_work_owner);
        let shape=planned.shape;
        let autonomous_chat=*pure_chat && *policy==Policy::Autonomous;
        let max_rounds=planned.max_rounds.unwrap_or(1).max(1) as u32;
        // Casual autonomous and relay have different bounded continuation policies.
        let may_continue=if autonomous_chat {!planned.deliveries.is_empty()}
            else {(!*pure_chat||shape!=Shape::Relay||max_rounds>1)&&!planned.targets.is_empty()};
        let cap=(*max_relay_rounds).clamp(3,5) as usize;
        // Pace affects only additional explicit peer follow-ups in Autonomous
        // casual chat; every initial recipient still gets the user's message.
        let peer_budget=if *pure_chat && *policy==Policy::Autonomous {
            match pace {Pace::Quiet=>1,Pace::Balanced=>2,Pace::Lively=>cap}
        } else {cap};
        let progress=Self{members:members.clone(),shape,pace,step:0,max_rounds,
            peer_budget,
            speaker:planned.targets.first().map(|s|(*s).to_owned()),
            responders:planned.targets.iter().map(|s|(*s).to_owned()).collect(),
            current_members:planned.deliveries.iter().map(|s|(*s).to_owned()).collect(),
            public_discussion:planned.public_discussion,task_targeted:planned.task_targeted,work_mode:!*pure_chat,may_continue,autonomous_chat,seen_public_replies:HashSet::new(),work_evidence:BTreeMap::new()};
        let batch=progress.batch(&planned.targets.iter().map(|v|(*v).to_owned()).collect::<Vec<_>>(),false);
        Some((progress,batch))
    }
    pub(super) fn is_autonomous_chat(&self)->bool {self.autonomous_chat}
    pub(super) fn is_work(&self)->bool {self.work_mode}
    pub(super) fn ordinary_work_evidence(&self, target:&str)->Vec<WorkEvidence>{
        self.work_evidence.get(target).cloned().unwrap_or_default()
    }
    pub(super) fn is_autonomous_followup(&self)->bool {self.autonomous_chat && self.step>0}
    pub(super) fn attempt_id(&self, member:&str)->String {format!("wave-{}:{member}",self.step)}
    fn batch(&self, targets:&[String], peer_followup:bool)->Value{
        let attempts:std::collections::BTreeMap<_,_>=self.current_members.iter().map(|member|(member.as_str(),self.attempt_id(member))).collect();
        json!({"step":self.step,"targets":targets,"deliveries":self.current_members,"attempts":attempts,
            "publicDiscussion":self.public_discussion,"taskTargeted":if self.work_mode {!targets.is_empty()} else {self.task_targeted&&!peer_followup},
            "peerFollowUp":peer_followup,"mayContinue":self.may_continue})
    }
    pub(super) fn is_responder(&self, member: &str) -> bool {
        // Persisted waves from older versions only stored their first speaker.
        if self.responders.is_empty() && !self.work_mode {
            self.speaker.as_deref() == Some(member)
        } else {
            self.responders.iter().any(|id| id == member)
        }
    }
    /// Work assignments and useful public observations are distinct. Only a
    /// native-confirmed assigned member may hand off a new portion of the work.
    pub(super) fn can_contribute(&self, member: &str) -> bool {
        // A real published native reply from any delivered member may address
        // its peers. Assignment eligibility remains separate and WORK-only.
        self.current_members.iter().any(|id| id == member)
    }
    pub(super) fn work_owner(&self) -> Option<&str> {
        if self.work_mode && self.responders.len()==1 {self.responders.first().map(String::as_str)} else {None}
    }
    pub(super) fn peer_work_handoff(&self, member: &str) -> bool {
        self.work_mode && self.is_responder(member)
    }
    /// Live peer corrections share the room's configured relay budget; @all cannot
    /// interrupt every active agent. Ordinary handoffs continue to use advance().
    pub(super) fn peer_targets(&self, speaker: &str, text: &str) -> Vec<String> {
        direct_mentions(text, &self.members, false).into_iter()
            .filter(|member| member.id != speaker)
            .map(|member| member.id.clone()).collect()
    }
    pub(super) fn peer_budget(&self) -> usize { self.peer_budget }
    /// A work observer with a native-confirmed reply may address a peer, but
    /// addressing alone does not delegate work. Assigned members may hand off
    /// their distinct portion. The first wave delivered to the whole roster.
    pub(super) fn advance(&mut self, replies: &[&WaveReply], interjected: bool, already_delivered: impl Fn(&str, &str, &str)->bool) -> Option<Value>{
        if !self.may_continue{return None}
        self.may_continue=false;
        if interjected{return None}
        if self.autonomous_chat {return self.advance_autonomous(replies, already_delivered);}
        let eligible = |reply: &&WaveReply| self.can_contribute(&reply.member_id) &&
            reply.attempt_id == self.attempt_id(&reply.member_id) &&
            !reply.stop && !reply.silent && !reply.text.trim().is_empty();
        let mut seen=HashSet::new();
        let mut next=Vec::new();
        let mut handoff=None;
        let unique_owner_reply=replies.iter().copied().filter(|reply|
            eligible(reply)&&self.peer_work_handoff(&reply.member_id)).count()==1;
        let mut had_explicit=false;
        let mut evidence:BTreeMap<String,Vec<WorkEvidence>>=BTreeMap::new();
        for reply in replies.iter().copied().filter(|reply| eligible(reply)) {
            let addressed=if self.work_mode {direct_mentions(&reply.text,&self.members,false)}
                else {mentions(&reply.text,&self.members)};
            for target in addressed {
                if target.id!=reply.member_id { had_explicit=true; }
                if target.id!=reply.member_id&&!already_delivered(&reply.member_id,&target.id,&reply.text) {
                    if seen.insert(target.id.as_str()){next.push(target.id.clone());}
                    if self.work_mode {
                        let origin=WorkEvidence{source_member:reply.member_id.clone(),
                            text_digest:format!("{:x}",Sha256::digest(reply.text.trim().as_bytes()))};
                        let origins=evidence.entry(target.id.clone()).or_default();
                        if !origins.contains(&origin){origins.push(origin);}
                    }
                }
            }
            if unique_owner_reply && self.peer_work_handoff(&reply.member_id) {
                if let Some(handle)=reply.handoff_to.as_deref() {
                    let mut matching=self.members.iter().filter(|member|
                        [&member.handle,&member.display_name,&member.id].iter().any(|alias|
                            alias.trim().to_lowercase()==handle.trim().to_lowercase()));
                    if let Some(target)=matching.next().filter(|target|target.id!=reply.member_id) {
                        if matching.next().is_none() {
                            // A prior informational @ receipt is not an assignment receipt.
                            if seen.insert(target.id.as_str()) {next.push(target.id.clone());}
                            handoff=Some((reply.member_id.clone(),target.id.clone(),reply.text.clone()));
                        }
                    }
                }
            }
        }
        if next.is_empty() && !had_explicit && !self.work_mode && self.shape==Shape::Relay && self.step+1<self.max_rounds {
            let speaker=self.speaker.as_deref()?;
            let reply=replies.iter().copied().filter(|reply| eligible(reply)).find(|reply| reply.member_id==speaker)?;
            let request=Request::Relay{members:self.members.clone(),text:reply.text.clone(),speaker:speaker.to_owned()};
            next=plan(&request).targets.into_iter().filter(|target|!already_delivered(&reply.member_id,target,&reply.text)).map(str::to_owned).collect();
        }
        if !self.work_mode {
            // Legacy mention/rotation/relay retain their existing explicit
            // peer-call budget. Casual autonomous is handled separately.
            next.truncate(self.peer_budget);
            self.peer_budget=self.peer_budget.saturating_sub(next.len());
        }
        if next.is_empty(){return None}
        self.step+=1;
        self.work_evidence=evidence;
        self.current_members=next.clone();
        self.speaker=next.first().cloned();
        self.responders=if self.work_mode {handoff.iter().map(|(_,target,_)|target.clone()).collect()} else {next.clone()};
        self.may_continue=if self.work_mode {self.step+1<self.max_rounds}
            else {self.peer_budget>0&&(self.shape!=Shape::Relay||self.step+1<self.max_rounds)};
        let mut batch=self.batch(&self.responders,true);
        if let Some((source,target,text))=handoff {
            batch["handoff"]=json!({"from":source,"to":target,"text":text});
        }
        Some(batch)
    }
    fn advance_autonomous(&mut self, replies: &[&WaveReply], already_delivered: impl Fn(&str,&str,&str)->bool) -> Option<Value> {
        if self.step+1>=self.max_rounds{return None}
        let mut fresh=Vec::new();
        for reply in replies {
            if !self.can_contribute(&reply.member_id) || reply.attempt_id!=self.attempt_id(&reply.member_id) ||
                reply.stop || reply.silent || reply.text.trim().is_empty(){continue}
            // Whitespace/case-only repetitions by the same member cannot drive
            // another round. Same words from different speakers remain valid.
            let normalized=reply.text.split_whitespace().collect::<Vec<_>>().join(" ").to_lowercase();
            let digest=format!("{:x}",Sha256::digest(format!("{}:{}{normalized}",reply.member_id.len(),reply.member_id)));
            if self.seen_public_replies.insert(digest){fresh.push(*reply);}
        }
        if fresh.is_empty(){return None}
        let mut seen=HashSet::new();
        let mut next=Vec::new();
        // Explicit addressees get first choice, including quiet members. They
        // still may pass. Other members can read/respond without needing an @.
        for reply in &fresh {
            for target in mentions(&reply.text,&self.members) {
                if target.id!=reply.member_id && !already_delivered(&reply.member_id,&target.id,&reply.text)
                    && seen.insert(target.id.as_str()) {next.push(target.id.clone());}
            }
        }
        for target in &self.members {
            if !target.lurks() && !seen.contains(target.id.as_str()) && fresh.iter().any(|reply|
                target.id!=reply.member_id && !already_delivered(&reply.member_id,&target.id,&reply.text)) {
                seen.insert(target.id.as_str());next.push(target.id.clone());
            }
        }
        if next.is_empty(){return None}
        self.step+=1;
        self.current_members=next.clone();
        self.speaker=next.first().cloned();
        self.responders=next;
        self.public_discussion=true;
        self.may_continue=self.step+1<self.max_rounds;
        Some(self.batch(&self.responders,true))
    }

}

pub(super) async fn handle(Json(request): Json<Request>) -> Response {
    super::ok_json(json!({ "plan": plan(&request) }))
}

fn is_task(text: &str, has_attachments: bool) -> bool {
    has_attachments || TASK_KEYWORDS.iter().any(|word| text.contains(word))
}

fn quick_broadcast(text: &str, has_attachments: bool, is_task: bool) -> bool {
    !has_attachments && !text.is_empty() && text.encode_utf16().count() <= 36
        && (QUICK_BROADCAST.is_match(text)
            || (!is_task && FANOUT_CUES.iter().any(|word| text.contains(word))))
}

fn is_han(ch: char) -> bool {
    HAN.is_match(ch.encode_utf8(&mut [0; 4]))
}

fn mention_prefix(tail: &str, alias: &str) -> Option<usize> {
    let alias = alias.trim().to_lowercase();
    if alias.is_empty() || !tail.starts_with(&alias) { return None; }
    let suffix = tail[alias.len()..].chars().next();
    if suffix.is_none_or(|ch| !(ch.is_alphanumeric() || ['_', '-', '@'].contains(&ch))
        || (is_han(ch) && alias.chars().last().is_some_and(is_han))) {
        Some(alias.len())
    } else { None }
}

fn mentions<'a>(text: &str, members: &'a [Member]) -> Vec<&'a Member> {
    direct_mentions(text, members, true)
}

fn direct_mentions<'a>(text: &str, members: &'a [Member], allow_broadcast: bool) -> Vec<&'a Member> {
    let mut seen = HashSet::new();
    let mut out = Vec::new();
    for (at, _) in text.match_indices('@') {
        if text[..at].chars().next_back().is_some_and(|ch|
            !is_han(ch) && (ch.is_alphanumeric() || ch == '_' || ch == '@')
        ) { continue; }
        let tail = text[at + 1..].to_lowercase();
        // Match only exact names/handles/IDs on the current roster. Prefer
        // the longest known alias (especially adjacent Chinese text), and
        // do not route an ambiguous equal-length display name.
        let all = ["all", "所有人", "全体"].iter().filter_map(|alias|
            mention_prefix(&tail, alias)).max();
        let mut matches: Vec<_> = members.iter().filter_map(|member| {
            [&member.handle, &member.display_name, &member.id].into_iter()
                .filter_map(|alias| mention_prefix(&tail, alias)).max()
                .map(|length| (length, member))
        }).collect();
        matches.sort_by(|a, b| b.0.cmp(&a.0));
        let longest = matches.first().map(|(length, _)| *length);
        if all.is_some_and(|length| longest.is_none_or(|known| length >= known)) {
            if allow_broadcast { return members.iter().collect(); }
            continue;
        }
        if let Some((length, member)) = matches.first() {
            if matches.iter().skip(1).any(|(other_len, other)| other_len == length && other.id != member.id) {
                continue;
            }
            if seen.insert(member.id.as_str()) { out.push(*member); }
        }
    }
    out
}

fn rotate_active<'a>(members: &'a [Member], after: Option<&str>) -> Vec<&'a Member> {
    let mut active: Vec<_> = members.iter().filter(|member| !member.lurks()).collect();
    if active.is_empty() { active.extend(members); }
    if let Some(pos) = active.iter().position(|m| Some(m.id.as_str()) == after) {
        let start = (pos + 1) % active.len();
        active.rotate_left(start);
    }
    active
}

fn implicit_owner<'a>(members: &'a [Member], text: &str, last_speaker: Option<&str>) -> Option<&'a Member> {
    let mut best = None;
    for member in members.iter().filter(|m| !m.lurks()) {
        let base = if member.activity == Activity::Chatty { 16 } else { 10 };
        let variety = if Some(member.id.as_str()) != last_speaker { 8 } else { 0 };
        let roles = format!("{} {} {}", member.role_title, member.persona, member.display_name).to_lowercase();
        let matches = ROLE_TOKENS.split(&roles)
            .filter(|token| token.encode_utf16().count() >= 2 && text.contains(token))
            .count();
        let score = base + variety + 28 * matches;
        if best.is_none_or(|(_, high)| score > high) { best = Some((member, score)); }
    }
    best.map(|(member, _)| member)
}

fn plan(request: &Request) -> Plan<'_> { plan_with_owner(request,None) }

fn plan_with_owner<'a>(request: &'a Request, active_work_owner: Option<&str>) -> Plan<'a> {
    let mut response = response_plan(request,active_work_owner);
    if let Request::Wave { members, .. } = request {
        let mut seen = HashSet::new();
        response.deliveries = members.iter().filter(|m| seen.insert(m.id.as_str())).map(|m| m.id.as_str()).collect();
    }
    response
}

fn response_plan<'a>(request: &'a Request, active_work_owner: Option<&str>) -> Plan<'a> {
    match request {
        Request::Wave { members, text, has_attachments, quoted_member, last_speaker, policy, pure_chat, work_administrator, max_relay_rounds } => {
            let mentioned = mentions(text, members);
            let quoted = quoted_member.as_deref().and_then(|id| members.iter().find(|member| member.id == id));
            let active = rotate_active(members, last_speaker.as_deref());
            let lower = text.trim().to_lowercase();
            if !*pure_chat {
                // The room mode is explicit; a greeting, attachment or keyword
                // is not authorization to start the same work on several CLIs.
                // All members still receive the message and can contribute.
                // One fixed WORK assignment: first explicit addressee, quote,
                // or stable role selection. Chat pace/rotation never assign work.
                let owner=mentioned.first().copied().or(quoted)
                    .or_else(||active_work_owner.and_then(|id|members.iter().find(|m|m.id==id)))
                    .or_else(|| work_administrator.as_ref().and_then(|admin|
                        members.iter().find(|m| m.id == admin.member_id && !admin.membership_id.is_empty()
                            && m.membership_id == admin.membership_id)))
                    .or_else(||implicit_owner(members,&lower,None))
                    .or_else(||members.first());
                let mut planned=Plan::targets(Shape::Autonomous,owner);
                planned.task_targeted=true;
                // Reuse the existing bounded room continuation capacity, not
                // automatic relay. Every handoff still needs a terminal receipt.
                planned.max_rounds=Some((*max_relay_rounds).clamp(3,5));
                return planned;
            }
            let task = is_task(&lower, *has_attachments);
            let quick = quick_broadcast(&lower, *has_attachments, task);
            match policy {
                Policy::MentionOnly => Plan::targets(Shape::Parallel, if !mentioned.is_empty() {
                    mentioned
                } else { quoted.or_else(|| active.first().copied()).into_iter().collect() }),
                Policy::RoundRobin => {
                    let parallel = mentioned.len() > 1 || (mentioned.is_empty() && quoted.is_none() && quick);
                    let targets = if !mentioned.is_empty() { mentioned }
                        else { quoted.into_iter().chain(active.into_iter().filter(|m| Some(m.id.as_str()) != quoted_member.as_deref()))
                            .take(MAX_AUTO_RESPONDERS).collect() };
                    Plan::targets(if parallel { Shape::Parallel } else { Shape::Sequential }, targets)
                }
                Policy::AutoRelay => {
                    let targets = if mentioned.is_empty() {
                        quoted.or_else(|| active.first().copied()).into_iter().collect()
                    } else { mentioned };
                    let mut plan = Plan::targets(Shape::Relay, targets);
                    plan.max_rounds = Some((*max_relay_rounds).clamp(3, 5));
                    plan
                }
                Policy::Autonomous => {
                    let explicit = if mentioned.is_empty() { quoted.into_iter().collect() } else { mentioned };
                    let public_discussion = !task && *pure_chat;
                    if explicit.len() > 1 || (explicit.is_empty() && quick) {
                        let targets = if explicit.is_empty() {
                            active.into_iter().take(MAX_CONCURRENT_PEERS).collect()
                        } else { explicit };
                        let mut plan = Plan::targets(Shape::Parallel, targets);
                        plan.public_discussion = public_discussion;
                        plan.max_rounds=Some((*max_relay_rounds).clamp(3,5));
                        return plan;
                    }
                    let addressed = !explicit.is_empty();
                    let primary = explicit.first().copied().or_else(|| implicit_owner(members, &lower, last_speaker.as_deref()));
                    let mut plan = Plan::targets(Shape::Autonomous, primary);
                    plan.public_discussion = public_discussion;
                    plan.max_rounds=Some((*max_relay_rounds).clamp(3,5));
                    plan.allow_silent_pass = *pure_chat && !task && !addressed;
                    // The selected work-mode primary owns the turn even without a keyword
                    // or an explicit mention. Its prompt decides whether work was requested.
                    plan.task_targeted = !*pure_chat || (task && addressed);
                    plan.continue_on_silence = public_discussion && !addressed;
                    plan
                }
            }
        }
        Request::Relay { members, text, speaker } => {
            let next = mentions(text, members).into_iter().find(|m| m.id != *speaker)
                .or_else(|| rotate_active(members, Some(speaker)).into_iter().find(|m| m.id != *speaker));
            Plan::targets(Shape::Relay, next)
        }
        Request::Peers { members, text, speaker, task_targeted, already_delivered, pace } => {
            let mut seen = HashSet::from([speaker.as_str()]);
            let mut targets: Vec<_> = mentions(text, members).into_iter().filter(|m| seen.insert(m.id.as_str())).collect();
            if *already_delivered {
                return Plan::targets(Shape::Parallel, targets);
            }
            if *task_targeted && targets.is_empty() {
                return Plan::targets(Shape::Parallel, []);
            }
            let mut active: Vec<_> = members.iter().filter(|m| !m.lurks() && !seen.contains(m.id.as_str())).collect();
            active.sort_by(|a, b| b.activity.cmp(&a.activity));
            targets.extend(active.into_iter().filter(|m| seen.insert(m.id.as_str())));
            targets.truncate(match pace { Pace::Quiet => 2, Pace::Balanced | Pace::Lively => MAX_CONCURRENT_PEERS });
            Plan::targets(Shape::Parallel, targets)
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn member(id: &str, activity: &str, role: &str) -> serde_json::Value {
        json!({"id":id,"displayName":id,"handle":id,"roleTitle":role,"persona":"","activity":activity,"mentionOnly":false})
    }

    fn roster() -> serde_json::Value {
        json!([member("active","CHATTY","Android"), member("mod","MODERATE","Rust"),
            member("静默","LURKER",""), member("third","MODERATE",""), member("fourth","MODERATE","")])
    }

    fn wave(text: &str, policy: &str) -> serde_json::Value {
        json!({"phase":"wave","members":roster(),"text":text,"policy":policy,"hasAttachments":false,"pureChat":true,"maxRelayRounds":19})
    }

    fn choose(input: serde_json::Value) -> serde_json::Value {
        let req = serde_json::from_value(input).unwrap();
        serde_json::to_value(plan(&req)).unwrap()
    }

    #[test]
    fn mentions_take_priority_without_triggering_on_emails_or_duplicate_mentions() {
        let chosen = choose(wave("mail@active @@third @静默 @MOD @mod", "ROUND_ROBIN"));
        assert_eq!(chosen["targets"], json!(["静默","mod"]));
        assert_eq!(chosen["shape"], "parallel");
        let chosen = choose(wave("@所有人", "MENTION_ONLY"));
        assert_eq!(chosen["targets"].as_array().unwrap().len(), 5);
    }

    #[test]
    fn current_room_video_reviewer_can_be_addressed_by_user_or_peer() {
        let members = json!([
            {"id":"CODEX:director","displayName":"主剪辑导演","handle":"导演","roleTitle":"","persona":"","activity":"MODERATE","mentionOnly":false},
            {"id":"AGY:gemini-neon","displayName":"Gemini Neon (High) 外援","handle":"外援","roleTitle":"","persona":"","activity":"LURKER","mentionOnly":true},
            {"id":"long","displayName":"备用外援","handle":"外援甲","roleTitle":"","persona":"","activity":"LURKER","mentionOnly":true}
        ]);
        for text in ["请@外援审阅", "@Gemini Neon (High) 外援，审阅", "@AGY:gemini-neon review"] {
            let mut input = wave(text, "AUTO_RELAY");
            input["members"] = members.clone();
            input["pureChat"] = json!(false);
            assert_eq!(choose(input)["targets"], json!(["AGY:gemini-neon"]));
        }
        let mut input=wave("请@外援甲检查 @导演回复","AUTONOMOUS");
        input["members"]=members.clone();
        assert_eq!(choose(input)["targets"],json!(["long","CODEX:director"]));
        let peer=choose(json!({"phase":"relay","members":members,"text":"请@外援核对素材","speaker":"CODEX:director"}));
        assert_eq!(peer["targets"],json!(["AGY:gemini-neon"]));
    }

    #[test]
    fn ambiguous_display_names_do_not_guess_and_explicit_fanout_is_not_truncated() {
        let mut input=wave("@all","AUTONOMOUS");
        assert_eq!(choose(input.clone())["targets"].as_array().unwrap().len(),5);
        input["policy"]=json!("AUTO_RELAY");
        assert_eq!(choose(input)["targets"].as_array().unwrap().len(),5);
        let mut input=wave("@同名","MENTION_ONLY");
        input["members"][1]["displayName"]=json!("同名");
        input["members"][2]["displayName"]=json!("同名");
        // Neither duplicate alias is selected; ordinary unaddressed policy applies.
        assert_eq!(choose(input)["targets"],json!(["active"]));
    }

    #[test]
    fn rotation_quote_and_relay_preserve_existing_limits() {
        let mut input = wave("What do you think?", "ROUND_ROBIN");
        input["lastSpeaker"] = json!("mod");
        assert_eq!(choose(input.clone())["targets"], json!(["third","fourth","active"]));
        input["quotedMember"] = json!("静默");
        assert_eq!(choose(input)["targets"], json!(["静默","third","fourth"]));
        assert_eq!(choose(wave("go @mod", "AUTO_RELAY"))["maxRounds"], 5);
        let relay = choose(json!({"phase":"relay","members":roster(),"text":"@mod @静默","speaker":"mod"}));
        assert_eq!(relay["targets"], json!(["静默"]));
    }

    #[test]
    fn autonomous_distinguishes_broadcast_public_chat_and_targeted_task() {
        let chosen = choose(wave("你好！", "AUTONOMOUS"));
        assert_eq!(chosen["shape"], "parallel");
        assert_eq!(chosen["targets"], json!(["active","mod","third","fourth"]));
        assert!(chosen["publicDiscussion"].as_bool().unwrap());
        let chosen = choose(wave("I like Rust today", "AUTONOMOUS"));
        assert_eq!(chosen["targets"], json!(["mod"]));
        assert_eq!(chosen["continueOnSilence"], true);
        let chosen = choose(wave("帮我查一下 @mod", "AUTONOMOUS"));
        assert_eq!(chosen["targets"], json!(["mod"]));
        assert_eq!(chosen["taskTargeted"], true);
        assert_eq!(chosen["allowSilentPass"], false);
        let mut attached = wave("hello", "AUTONOMOUS");
        attached["hasAttachments"] = json!(true);
        assert_eq!(choose(attached)["publicDiscussion"], false);
    }

    #[test]
    fn explicit_work_profile_does_not_depend_on_task_keywords_or_mentions() {
        let mut input = wave("Prepare the file", "AUTONOMOUS");
        input["pureChat"] = json!(false);
        let chosen = choose(input);
        assert_eq!(chosen["taskTargeted"], true);
        assert_eq!(chosen["allowSilentPass"], false);
        assert_eq!(chosen["publicDiscussion"], false);
    }

    #[test]
    fn task_owner_is_not_repeated_and_quiet_peers_honor_explicit_mentions() {
        let mut input = json!({"phase":"peers","members":roster(),"text":"I can handle it","speaker":"active","taskTargeted":true,"pace":"QUIET"});
        assert_eq!(choose(input.clone())["targets"], json!([]));
        input["text"] = json!("@active @静默");
        assert_eq!(choose(input)["targets"], json!(["静默","mod"]));
    }

    #[test]
    fn every_user_wave_delivers_to_all_members_without_changing_response_selection() {
        for policy in ["MENTION_ONLY", "ROUND_ROBIN", "AUTO_RELAY", "AUTONOMOUS"] {
            for message in ["@mod please edit", "hello", "@所有人"] {
                let chosen = choose(wave(message, policy));
                assert_eq!(chosen["deliveries"], json!(["active","mod","静默","third","fourth"]));
                if message.starts_with("@mod") { assert_eq!(chosen["targets"], json!(["mod"])); }
            }
        }
        let peer = choose(json!({"phase":"peers","members":roster(),"text":"I finished","speaker":"active","taskTargeted":false,"alreadyDelivered":true,"pace":"LIVELY"}));
        assert_eq!(peer["deliveries"], json!([]));
        assert_eq!(peer["targets"], json!([]));
        let explicit = choose(json!({"phase":"peers","members":roster(),"text":"@静默 please review","speaker":"active","taskTargeted":false,"alreadyDelivered":true,"pace":"LIVELY"}));
        assert_eq!(explicit["targets"], json!(["静默"]));
        assert_eq!(explicit["deliveries"], json!([]));
    }

    #[test]
    fn work_responsibility_is_not_a_chat_broadcast_or_task_keyword_guess() {
        for policy in ["MENTION_ONLY", "ROUND_ROBIN", "AUTO_RELAY", "AUTONOMOUS"] {
            for message in ["你好！", "Prepare the file", "帮我查一下", "大家都说说"] {
                let mut input=wave(message, policy);
                input["pureChat"]=json!(false);
                let selected=choose(input);
                assert_eq!(selected["deliveries"].as_array().unwrap().len(),5);
                assert_eq!(selected["targets"].as_array().unwrap().len(),1);
                assert_eq!(selected["taskTargeted"],true);
            }
            let mut explicit=wave("@mod review the source @third prepare the answer",policy);
            explicit["pureChat"]=json!(false);
            let selected=choose(explicit);
            assert_eq!(selected["targets"],json!(["mod"]));
            assert_eq!(selected["deliveries"].as_array().unwrap().len(),5);
        }
        assert_eq!(choose(wave("你好！","AUTONOMOUS"))["targets"].as_array().unwrap().len(),4);
    }

    #[test]
    fn pure_chat_peer_reply_is_allowed_from_a_verified_non_primary_delivery() {
        let make = || WaveProgress::begin(serde_json::from_value(wave("@mod what do you think?", "AUTONOMOUS")).unwrap(), Pace::Balanced, None).unwrap();
        let (mut progress, initial) = make();
        assert_eq!(initial["targets"], json!(["mod"]));
        let mut reply=WaveReply { member_id:"active".into(), attempt_id:initial["attempts"]["active"].as_str().unwrap().into(),
            text:"@third I disagree for a different reason".into(), stop:false, silent:false, handoff_to:None };
        let next=progress.advance(&[&reply],false,|_,_,_|false).unwrap();
        assert_eq!(next["deliveries"][0],json!("third"));
        assert!(next["targets"].as_array().unwrap().contains(&json!("mod")));
        let (mut progress,_) = make();
        assert!(progress.advance(&[&reply],true,|_,_,_|false).is_none());
        let (mut progress,_) = make();
        assert!(progress.advance(&[&reply],false,|_,_,_|true).is_none());
        let (mut progress,_) = make();
        reply.attempt_id="foreign".into();
        assert!(progress.advance(&[&reply],false,|_,_,_|false).is_none());
    }

    #[test]
    fn pure_chat_pace_keeps_live_peer_budget_without_limiting_autonomous_rounds() {
        for (pace, limit) in [(Pace::Quiet,1),(Pace::Balanced,2),(Pace::Lively,5)] {
            let (mut progress, initial)=WaveProgress::begin(serde_json::from_value(wave("@mod what do you think?", "AUTONOMOUS")).unwrap(),pace,None).unwrap();
            assert_eq!(initial["deliveries"].as_array().unwrap().len(),5);
            let reply=WaveReply { member_id:"mod".into(), attempt_id:initial["attempts"]["mod"].as_str().unwrap().into(),
                text:"@active @third @fourth @静默 different views?".into(),stop:false,silent:false,handoff_to:None };
            let next=progress.advance(&[&reply],false,|_,_,_|false).unwrap();
            assert_eq!(next["deliveries"].as_array().unwrap().len(),4);
            assert_eq!(progress.peer_budget(),limit);
            assert!(progress.may_continue);
        }
    }

    #[test]
    fn natural_chat_without_explicit_peer_address_can_continue() {
        let (mut progress, initial)=WaveProgress::begin(serde_json::from_value(wave("any thoughts?", "AUTONOMOUS")).unwrap(),Pace::Lively,None).unwrap();
        let reply=WaveReply {member_id:"active".into(),attempt_id:initial["attempts"]["active"].as_str().unwrap().into(),
            text:"I see that differently".into(),stop:false,silent:false,handoff_to:None};
        let next=progress.advance(&[&reply],false,|_,_,_|false).unwrap();
        assert!(!next["deliveries"].as_array().unwrap().contains(&json!("active")));
        assert!(!next["deliveries"].as_array().unwrap().contains(&json!("静默")));
    }

    #[test]
    fn work_observer_can_address_a_peer_without_assigning_new_work() {
        let mut input=wave("@mod implement","AUTO_RELAY");
        input["pureChat"]=json!(false);
        let (mut progress,initial)=WaveProgress::begin(serde_json::from_value(input).unwrap(),Pace::Balanced,None).unwrap();
        assert!(progress.may_continue);
        let observer=WaveReply{member_id:"active".into(),attempt_id:initial["attempts"]["active"].as_str().unwrap().into(),
            text:"@third here is a different conclusion".into(),stop:false,silent:false,handoff_to:Some("third".into())};
        let next=progress.advance(&[&observer],false,|_,_,_|false).unwrap();
        assert_eq!(next["deliveries"],json!(["third"]));
        assert_eq!(next["targets"],json!([]));
        assert!(!progress.is_responder("third"),"observer correction never becomes a work assignment");
    }

    #[test]
    fn work_explicit_handoff_can_assign_a_distinct_part_but_never_automatically_relay() {
        let mut input=wave("@mod implement","AUTO_RELAY");
        input["pureChat"]=json!(false);
        let req=||serde_json::from_value(input.clone()).unwrap();
        let (mut progress,initial)=WaveProgress::begin(req(),Pace::Balanced,None).unwrap();
        let owner=|text:&str|WaveReply{member_id:"mod".into(),attempt_id:initial["attempts"]["mod"].as_str().unwrap().into(),
            text:text.into(),stop:false,silent:false,handoff_to:None};
        assert!(progress.advance(&[&owner("I implemented it")],false,|_,_,_| false).is_none());
        let (mut progress,_)=WaveProgress::begin(req(),Pace::Balanced,None).unwrap();
        let info=progress.advance(&[&owner("@third I found evidence")],false,|_,_,_|false).unwrap();
        assert_eq!(info["targets"],json!([]));
        let (mut progress,_)=WaveProgress::begin(req(),Pace::Balanced,None).unwrap();
        let mut transfer=owner("I cannot complete this; @third please continue my assigned part");
        transfer.handoff_to=Some("third".into());
        let next=progress.advance(&[&transfer],false,|_,_,_|true).unwrap();
        assert_eq!(next["targets"],json!(["third"]));
        assert_eq!(next["deliveries"],json!(["third"]));
        assert_eq!(next["taskTargeted"],true);
        assert_eq!(next["handoff"]["from"],"mod");
        assert_eq!(next["handoff"]["to"],"third");
        let (mut progress,_)=WaveProgress::begin(req(),Pace::Balanced,None).unwrap();
        assert_eq!(progress.advance(&[&transfer,&transfer],false,|_,_,_|false).unwrap()["targets"],json!([]));
    }

    #[test]
    fn unaddressed_work_interjection_keeps_the_real_active_owner_but_explicit_at_wins() {
        let mut input=wave("new correction", "ROUND_ROBIN");
        input["pureChat"]=json!(false);
        let (_, batch)=WaveProgress::begin(serde_json::from_value(input.clone()).unwrap(),Pace::Balanced,Some("third")).unwrap();
        assert_eq!(batch["targets"],json!(["third"]));
        input["text"]=json!("@mod do a separate task");
        let (_, batch)=WaveProgress::begin(serde_json::from_value(input).unwrap(),Pace::Balanced,Some("third")).unwrap();
        assert_eq!(batch["targets"],json!(["mod"]));
    }

    #[test]
    fn work_administrator_is_only_a_default_for_the_exact_current_membership() {
        let mut input = wave("review the Android project", "ROUND_ROBIN");
        input["pureChat"] = json!(false);
        input["members"][3]["membershipId"] = json!("third-current");
        input["workAdministrator"] = json!({"memberId":"third","membershipId":"third-current"});
        assert_eq!(choose(input.clone())["targets"], json!(["third"]));
        let req = || serde_json::from_value(input.clone()).unwrap();
        let (_, active) = WaveProgress::begin(req(), Pace::Balanced, Some("mod")).unwrap();
        assert_eq!(active["targets"], json!(["mod"]));
        let (progress, _) = WaveProgress::begin(req(), Pace::Balanced, None).unwrap();
        let stored = serde_json::to_value(progress).unwrap();
        let restored: WaveProgress = serde_json::from_value(stored).unwrap();
        assert_eq!(restored.work_owner(), Some("third"));
        let mut explicit = input.clone();
        explicit["text"] = json!("@mod inspect the code");
        assert_eq!(choose(explicit)["targets"], json!(["mod"]));
        let mut quoted = input.clone();
        quoted["quotedMember"] = json!("fourth");
        assert_eq!(choose(quoted)["targets"], json!(["fourth"]));

        let mut stale = input.clone();
        stale["members"][3]["membershipId"] = json!("third-rejoined");
        assert_eq!(choose(stale)["targets"], json!(["active"]));
        let mut legacy = input.clone();
        legacy.as_object_mut().unwrap().remove("workAdministrator");
        assert_eq!(choose(legacy)["targets"], json!(["active"]));
        input["pureChat"] = json!(true);
        input["text"] = json!("hello");
        let mut normal_chat = input.clone();
        normal_chat.as_object_mut().unwrap().remove("workAdministrator");
        assert_eq!(choose(input), choose(normal_chat));
    }

    #[tokio::test]
    async fn team_control_room_entry_deserializes_and_returns_native_plan() {
        use axum::{Router, routing::post};
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let address = listener.local_addr().unwrap();
        let app = Router::new().route("/api/local/team/control/rooms/chat-routing", post(handle));
        let server = tokio::spawn(async move { axum::serve(listener, app).await.unwrap() });
        let result: serde_json::Value = reqwest::Client::new()
            .post(format!("http://{address}/api/local/team/control/rooms/chat-routing"))
            .json(&wave("@mod", "MENTION_ONLY")).send().await.unwrap()
            .error_for_status().unwrap().json().await.unwrap();
        server.abort();
        assert_eq!(result["ok"], true);
        assert_eq!(result["plan"]["targets"], json!(["mod"]));
        assert_eq!(result["plan"]["deliveries"], json!(["active","mod","静默","third","fourth"]));
    }
}
