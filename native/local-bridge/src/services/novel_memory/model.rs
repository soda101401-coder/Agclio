use serde::{de, Deserialize, Deserializer, Serialize, Serializer};
use std::collections::BTreeMap;

pub const SCHEMA_VERSION: u32 = 1;
/// Hard anti-bloat cap for compact post-prose ledger fields so memory never swells into a second setting doc.
pub const MAX_COMPACT_FIELD_CHARS: usize = 200;
/// Maximum recent cognitive/psychological delta steps injected per character into a compiled working set.
pub const MAX_BRIEF_COGNITIVE_STEPS: usize = 3;
/// Maximum open foreshadowing threads injected into a compiled working set.
pub const MAX_BRIEF_FORESHADOWING: usize = 8;

#[derive(Debug, Clone, PartialEq, Eq, Hash, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum NodeKind {
    Entity,
    Event,
    Belief,
    ReaderState,
    Relation,
    WorldChange,
    OpenThread,
    ProceduralLesson,
    AuthorExemption,
}

#[derive(Debug, Clone, PartialEq, Eq, Hash, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum OpenThreadKind {
    ExplicitPromise,
    UnpaidConsequence,
    ReusableDetail,
    LooseHook,
}

#[derive(Debug, Clone, PartialEq, Eq, Hash, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum EdgeKind {
    Causes,
    Blocks,
    DependsOn,
    Echoes,
    Contradicts,
    Reinterprets,
    CandidateLink,
}

#[derive(Debug, Clone, PartialEq, Eq, Hash, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum EdgeConfirmation {
    CanonConfirmed,
    InterpretationCandidate,
}

#[derive(Debug, Clone, PartialEq, Eq, Hash)]
pub enum EpistemicLayer {
    WorldFact,
    CharBelief(String),
    ReaderKnown,
    AuthorPlan,
}

impl EpistemicLayer {
    pub fn is_canon_layer(&self) -> bool {
        !matches!(self, Self::AuthorPlan)
    }

    pub fn as_wire_str(&self) -> String {
        match self {
            Self::WorldFact => "world_fact".to_owned(),
            Self::CharBelief(id) => format!("char_belief:{id}"),
            Self::ReaderKnown => "reader_known".to_owned(),
            Self::AuthorPlan => "author_plan".to_owned(),
        }
    }

    pub fn parse_wire(raw: &str) -> Result<Self, String> {
        let trimmed = raw.trim();
        match trimmed {
            "world_fact" => Ok(Self::WorldFact),
            "reader_known" => Ok(Self::ReaderKnown),
            "author_plan" => Ok(Self::AuthorPlan),
            _ => {
                if let Some(rest) = trimmed.strip_prefix("char_belief:") {
                    let char_id = rest.trim();
                    if char_id.is_empty() {
                        Err("char_belief epistemic_layer requires a character id".to_owned())
                    } else {
                        Ok(Self::CharBelief(char_id.to_owned()))
                    }
                } else {
                    Err(format!("invalid epistemic_layer: {trimmed}"))
                }
            }
        }
    }
}

impl Serialize for EpistemicLayer {
    fn serialize<S: Serializer>(&self, serializer: S) -> Result<S::Ok, S::Error> {
        serializer.serialize_str(&self.as_wire_str())
    }
}

impl<'de> Deserialize<'de> for EpistemicLayer {
    fn deserialize<D: Deserializer<'de>>(deserializer: D) -> Result<Self, D::Error> {
        let raw = String::deserialize(deserializer)?;
        Self::parse_wire(&raw).map_err(de::Error::custom)
    }
}

#[derive(Debug, Clone, PartialEq, Eq, Hash, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum Validity {
    Active,
    Superseded,
    Stale,
    Archived,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct SourceRef {
    pub file_path: String,
    #[serde(default)]
    pub chapter: String,
    #[serde(default)]
    pub section: String,
    #[serde(default)]
    pub line_start: Option<u32>,
    #[serde(default)]
    pub line_end: Option<u32>,
    #[serde(default)]
    pub content_sha256: String,
    #[serde(default)]
    pub excerpt: String,
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct MemoryNode {
    pub id: String,
    pub kind: NodeKind,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub open_thread_kind: Option<OpenThreadKind>,
    pub title: String,
    pub summary: String,
    #[serde(default)]
    pub entity_ids: Vec<String>,
    #[serde(default)]
    pub tags: Vec<String>,
    #[serde(default = "default_revision")]
    pub revision: u32,
    pub story_seq: u64,
    pub epistemic_layer: EpistemicLayer,
    #[serde(default)]
    pub visibility: Vec<String>,
    #[serde(default = "default_validity")]
    pub validity: Validity,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub supersedes: Option<String>,
    #[serde(default = "default_confidence")]
    pub confidence: f32,
    #[serde(default)]
    pub source_refs: Vec<SourceRef>,
    #[serde(default)]
    pub created_at: String,
    #[serde(default)]
    pub updated_at: String,
}

fn default_revision() -> u32 {
    1
}

fn default_validity() -> Validity {
    Validity::Active
}

fn default_confidence() -> f32 {
    1.0
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct MemoryEdge {
    pub id: String,
    pub kind: EdgeKind,
    pub from_id: String,
    pub to_id: String,
    #[serde(default = "default_edge_confirmation")]
    pub confirmation: EdgeConfirmation,
    pub story_seq: u64,
    pub epistemic_layer: EpistemicLayer,
    #[serde(default)]
    pub visibility: Vec<String>,
    #[serde(default = "default_validity")]
    pub validity: Validity,
    #[serde(default)]
    pub rationale: String,
    #[serde(default)]
    pub source_refs: Vec<SourceRef>,
    #[serde(default)]
    pub created_at: String,
}

fn default_edge_confirmation() -> EdgeConfirmation {
    EdgeConfirmation::CanonConfirmed
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum ConflictSeverity {
    Hard,
    Soft,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct ConflictFinding {
    pub code: String,
    pub severity: ConflictSeverity,
    pub message: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub conflicting_node_id: Option<String>,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum CandidateStatus {
    Pending,
    Committed,
    Rejected,
}

/// Source provenance of a memory delta proposal.
/// - `FinalizedProse`: extracted from reviewed, finalized chapter prose (primary canon source).
/// - `AuthorExplicit`: explicitly instructed by the author to remember (bypasses prose file requirement).
/// - `Draft`: unfinalized draft or brainstorming (hard-blocked from committing into canon layers).
#[derive(Debug, Clone, Copy, PartialEq, Eq, Default, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum WriteOrigin {
    #[default]
    FinalizedProse,
    AuthorExplicit,
    Draft,
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct StateDeltaProposal {
    pub title: String,
    pub proposer_role: String,
    pub story_seq: u64,
    #[serde(default)]
    pub write_origin: WriteOrigin,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub author_instruction_excerpt: Option<String>,
    #[serde(default)]
    pub nodes_to_add: Vec<MemoryNode>,
    #[serde(default)]
    pub edges_to_add: Vec<MemoryEdge>,
    #[serde(default)]
    pub node_ids_to_resolve: Vec<String>,
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct StateDeltaCandidate {
    pub id: String,
    pub title: String,
    pub proposer_role: String,
    pub story_seq: u64,
    #[serde(default)]
    pub write_origin: WriteOrigin,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub author_instruction_excerpt: Option<String>,
    #[serde(default)]
    pub nodes_to_add: Vec<MemoryNode>,
    #[serde(default)]
    pub edges_to_add: Vec<MemoryEdge>,
    #[serde(default)]
    pub node_ids_to_resolve: Vec<String>,
    #[serde(default)]
    pub precheck_conflicts: Vec<ConflictFinding>,
    pub status: CandidateStatus,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub review_note: Option<String>,
    pub created_at: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub decided_at: Option<String>,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct EmergentOpportunityProposal {
    pub title: String,
    pub description: String,
    pub proposer_role: String,
    pub story_seq: u64,
    #[serde(default)]
    pub related_node_ids: Vec<String>,
    #[serde(default)]
    pub source_refs: Vec<SourceRef>,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct EmergentOpportunity {
    pub id: String,
    pub title: String,
    pub description: String,
    pub proposer_role: String,
    pub story_seq: u64,
    #[serde(default)]
    pub related_node_ids: Vec<String>,
    #[serde(default)]
    pub source_refs: Vec<SourceRef>,
    pub created_at: String,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct CompileCue {
    pub role: String,
    pub story_seq: u64,
    #[serde(default)]
    pub focus_entities: Vec<String>,
    #[serde(default)]
    pub scene_goal: String,
    #[serde(default = "default_char_budget")]
    pub char_budget: usize,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub allowed_epistemic_layers: Option<Vec<EpistemicLayer>>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub observer_character_id: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub story_package_id: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub manifest_id: Option<String>,
}

fn default_char_budget() -> usize {
    4000
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "UPPERCASE")]
pub enum AttentionTier {
    Primary,
    Secondary,
    Background,
    Suppressed,
    Forbidden,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct ManifestEntry {
    pub node_id: String,
    pub title: String,
    pub kind: NodeKind,
    pub tier: AttentionTier,
    pub reason: String,
    pub story_seq: u64,
    pub epistemic_layer: EpistemicLayer,
    pub char_cost: usize,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct ContextManifest {
    pub manifest_id: String,
    pub created_at: String,
    pub cue: CompileCue,
    pub entries: Vec<ManifestEntry>,
    pub included_count: usize,
    pub suppressed_count: usize,
    pub forbidden_count: usize,
    pub total_chars: usize,
    pub estimated_tokens: usize,
    pub payload_sha256: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub story_package_id: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub curator_role: Option<String>,
}

impl ContextManifest {
    /// The complete audit remains on disk; never include forbidden node metadata in model responses.
    pub(super) fn model_view(mut self) -> Self {
        self.entries.retain(|entry| entry.tier != AttentionTier::Forbidden);
        self
    }
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct WorkingSetItem {
    pub node_id: String,
    pub kind: NodeKind,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub open_thread_kind: Option<OpenThreadKind>,
    pub tier: AttentionTier,
    pub title: String,
    pub summary: String,
    pub story_seq: u64,
    pub epistemic_layer: EpistemicLayer,
    pub validity: Validity,
    pub source_refs: Vec<SourceRef>,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct WorkingSetEdge {
    pub edge_id: String,
    pub kind: EdgeKind,
    pub from_id: String,
    pub to_id: String,
    pub confirmation: EdgeConfirmation,
    pub rationale: String,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, Default, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum PacketDeliveryMode {
    CuratedHandoff,
    #[default]
    DeterministicFallback,
}

pub fn normalize_consumer_role(role: &str) -> String {
    match role.trim().to_lowercase().as_str() {
        "novel-downstream-lead" | "downstream" | "drafter" | "scene_writer" | "writer" => {
            "writer".to_owned()
        }
        "reader" | "blind_reader" | "beta_reader" => "blind_reader".to_owned(),
        "novel-memory-keeper" | "memory-keeper" | "memory_keeper" => {
            "novel-memory-keeper".to_owned()
        }
        "novel-upstream-lead" | "upstream" => "novel-upstream-lead".to_owned(),
        other => other.to_owned(),
    }
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct WorkingSetPacket {
    pub manifest_id: String,
    pub role: String,
    pub story_seq: u64,
    pub scene_goal: String,
    #[serde(default, skip_serializing_if = "String::is_empty")]
    pub author_memory_context: String,
    pub items: Vec<WorkingSetItem>,
    pub edges: Vec<WorkingSetEdge>,
    pub total_chars: usize,
    pub estimated_tokens: usize,
    pub payload_sha256: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub story_package_id: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub curator_role: Option<String>,
    #[serde(default)]
    pub delivery_mode: PacketDeliveryMode,
    #[serde(default, skip_serializing_if = "PostProseBrief::is_empty")]
    pub post_prose_brief: PostProseBrief,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct CompileResult {
    pub packet: WorkingSetPacket,
    pub manifest: ContextManifest,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct StageAnchor {
    pub anchor_id: String,
    pub label: String,
    pub up_to_story_seq: u64,
    pub created_at: String,
    pub active_nodes_count: usize,
    pub active_open_threads_count: usize,
    pub archived_threads_count: usize,
    pub stale_nodes_count: usize,
    pub snapshot_sha256: String,
    pub active_node_ids: Vec<String>,
    pub open_thread_ids: Vec<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub narrative_summary: Option<String>,
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct TraceReport {
    pub node: MemoryNode,
    pub supersedes_chain: Vec<MemoryNode>,
    pub superseded_by: Vec<MemoryNode>,
    pub outgoing_edges: Vec<MemoryEdge>,
    pub incoming_edges: Vec<MemoryEdge>,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct MarkStaleResult {
    pub file_path: String,
    pub affected_node_ids: Vec<String>,
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub affected_edge_ids: Vec<String>,
    pub reason: String,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct MemoryStats {
    pub schema_version: u32,
    pub event_count: u64,
    pub total_nodes: usize,
    pub active_nodes: usize,
    pub superseded_nodes: usize,
    pub stale_nodes: usize,
    pub archived_nodes: usize,
    pub total_edges: usize,
    pub pending_candidates: usize,
    pub emergent_opportunities: usize,
    pub stage_anchors: usize,
    #[serde(default)]
    pub workspace_artifacts: usize,
    #[serde(default)]
    pub open_foreshadowing: usize,
    #[serde(default)]
    pub tracked_characters: usize,
    #[serde(default)]
    pub cognitive_steps: usize,
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(tag = "event_type", rename_all = "snake_case")]
pub enum LedgerEvent {
    CommitDelta {
        event_id: String,
        timestamp: String,
        candidate_id: String,
        story_seq: u64,
        nodes: Vec<MemoryNode>,
        edges: Vec<MemoryEdge>,
        resolved_node_ids: Vec<String>,
        review_note: Option<String>,
    },
    MarkStale {
        event_id: String,
        timestamp: String,
        file_path: String,
        affected_node_ids: Vec<String>,
        #[serde(default, skip_serializing_if = "Vec::is_empty")]
        affected_edge_ids: Vec<String>,
        reason: String,
    },
    StageAnchorCreated {
        event_id: String,
        timestamp: String,
        anchor: StageAnchor,
    },
    UpsertForeshadowing {
        event_id: String,
        timestamp: String,
        event_seq: u64,
        thread: ForeshadowingThread,
    },
    UpdateCharacterState {
        event_id: String,
        timestamp: String,
        event_seq: u64,
        state: CharacterActiveState,
        #[serde(default, skip_serializing_if = "Option::is_none")]
        cognitive_step: Option<CognitiveStep>,
    },
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct MemorySnapshot {
    pub schema_version: u32,
    pub event_count: u64,
    pub nodes: BTreeMap<String, MemoryNode>,
    pub edges: BTreeMap<String, MemoryEdge>,
    #[serde(default)]
    pub anchors: Vec<StageAnchor>,
    #[serde(default)]
    pub foreshadowing: BTreeMap<String, ForeshadowingThread>,
    #[serde(default)]
    pub character_states: BTreeMap<String, CharacterActiveState>,
    #[serde(default)]
    pub cognitive_steps: Vec<CognitiveStep>,
}

impl Default for MemorySnapshot {
    fn default() -> Self {
        Self {
            schema_version: SCHEMA_VERSION,
            event_count: 0,
            nodes: BTreeMap::new(),
            edges: BTreeMap::new(),
            anchors: Vec::new(),
            foreshadowing: BTreeMap::new(),
            character_states: BTreeMap::new(),
            cognitive_steps: Vec::new(),
        }
    }
}

// ============================================================================
// Two-Phase Hybrid Attention (Rust Hard Gate -> Memory Keeper Curation)
// ============================================================================

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct CandidatePoolItem {
    pub node_id: String,
    pub kind: NodeKind,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub open_thread_kind: Option<OpenThreadKind>,
    pub suggested_tier: AttentionTier,
    pub suggested_reason: String,
    pub title: String,
    pub summary: String,
    #[serde(default)]
    pub entity_ids: Vec<String>,
    #[serde(default)]
    pub tags: Vec<String>,
    pub story_seq: u64,
    pub epistemic_layer: EpistemicLayer,
    pub validity: Validity,
    pub char_cost: usize,
    #[serde(default)]
    pub source_refs: Vec<SourceRef>,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct CandidatePool {
    pub pool_id: String,
    pub created_at: String,
    pub cue: CompileCue,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub story_package_id: Option<String>,
    #[serde(default, skip_serializing_if = "String::is_empty")]
    pub author_memory_context: String,
    pub candidates: Vec<CandidatePoolItem>,
    pub edges: Vec<WorkingSetEdge>,
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub forbidden_entries: Vec<ManifestEntry>,
    pub forbidden_count: usize,
    pub pool_chars: usize,
}

impl CandidatePool {
    /// Never expose forbidden node metadata to model callers; keep full audit on disk.
    pub(super) fn model_view(mut self) -> Self {
        self.forbidden_entries.clear();
        self
    }
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct CuratedSelection {
    pub node_id: String,
    pub tier: AttentionTier,
    #[serde(default)]
    pub reason: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub condensed_summary: Option<String>,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct CuratedSuppression {
    pub node_id: String,
    #[serde(default)]
    pub reason: String,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct FinalizePacketRequest {
    pub pool_id: String,
    pub curator_role: String,
    #[serde(default)]
    pub selections: Vec<CuratedSelection>,
    #[serde(default)]
    pub suppressions: Vec<CuratedSuppression>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub author_memory_override: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub curator_note: Option<String>,
}

// ============================================================================
// Lightweight A-Workspace Artifact Handoff & Lineage
// ============================================================================

#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum WorkspaceArtifactKind {
    StoryPackage,
    ChapterDraft,
    FinalizedProse,
    ReviewVerdict,
    MemoryHandoff,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum WorkspaceArtifactStatus {
    Draft,
    AuthorApproved,
    Superseded,
    Archived,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct WorkspaceArtifactProposal {
    pub kind: WorkspaceArtifactKind,
    pub title: String,
    pub producer_role: String,
    pub story_seq: u64,
    pub content: String,
    #[serde(default)]
    pub derived_from: Vec<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub manifest_id: Option<String>,
    #[serde(default)]
    pub source_refs: Vec<SourceRef>,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct WorkspaceArtifact {
    pub id: String,
    pub kind: WorkspaceArtifactKind,
    pub title: String,
    pub producer_role: String,
    pub story_seq: u64,
    pub status: WorkspaceArtifactStatus,
    pub content: String,
    pub content_sha256: String,
    #[serde(default)]
    pub derived_from: Vec<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub manifest_id: Option<String>,
    #[serde(default)]
    pub source_refs: Vec<SourceRef>,
    pub created_at: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub approved_at: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub approval_note: Option<String>,
}


// ============================================================================
// End-to-End Memory Chain: Prose Sync, Actionable Inbox, Evidence Query & Audit
// ============================================================================

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct ProseSyncReport {
    pub file_path: String,
    pub content_sha256: String,
    pub story_seq: u64,
    pub stale_node_ids: Vec<String>,
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub stale_edge_ids: Vec<String>,
    pub existing_node_ids: Vec<String>,
    pub needs_extraction: bool,
    pub artifact_id: String,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct InboxNodeSummary {
    pub node_id: String,
    pub kind: NodeKind,
    pub title: String,
    pub story_seq: u64,
    pub validity: Validity,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct InboxCandidateSummary {
    pub candidate_id: String,
    pub title: String,
    pub proposer_role: String,
    pub story_seq: u64,
    pub conflict_count: usize,
    pub created_at: String,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct InboxArtifactSummary {
    pub artifact_id: String,
    pub kind: WorkspaceArtifactKind,
    pub title: String,
    pub producer_role: String,
    pub story_seq: u64,
    pub status: WorkspaceArtifactStatus,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct MemoryInbox {
    pub stale_nodes: Vec<InboxNodeSummary>,
    pub pending_candidates: Vec<InboxCandidateSummary>,
    pub pending_artifacts: Vec<InboxArtifactSummary>,
    pub open_opportunities_count: usize,
    pub latest_story_seq: u64,
    pub last_anchor_story_seq: u64,
    pub anchor_recommended: bool,
    #[serde(default)]
    pub overdue_foreshadowing_count: usize,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct EvidenceQueryRequest {
    #[serde(default)]
    pub entities: Vec<String>,
    #[serde(default)]
    pub query_text: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub up_to_story_seq: Option<u64>,
    #[serde(default = "default_max_hops")]
    pub max_hops: usize,
    #[serde(default)]
    pub include_archived: bool,
}

fn default_max_hops() -> usize {
    2
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct EvidenceQueryReport {
    pub anchor_node_ids: Vec<String>,
    pub nodes: Vec<MemoryNode>,
    pub edges: Vec<MemoryEdge>,
    pub world_fact_ids: Vec<String>,
    pub char_belief_ids: Vec<String>,
    pub reader_known_ids: Vec<String>,
    pub author_plan_ids: Vec<String>,
    pub exemption_ids: Vec<String>,
    pub stale_node_ids: Vec<String>,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct IsolationAuditReport {
    pub manifest_id: String,
    pub role: String,
    pub story_seq: u64,
    pub delivery_mode: PacketDeliveryMode,
    pub passed: bool,
    pub checked_items: usize,
    pub violations: Vec<String>,
}

// ============================================================================
// Lean Post-Prose Dynamic Memory (Non-Bloating Ledgers & Rolling Trajectories)
// ============================================================================

#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, Default, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum ForeshadowingStatus {
    #[default]
    Open,
    Advanced,
    PaidOff,
    Dropped,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct ForeshadowingThread {
    pub id: String,
    pub kind: OpenThreadKind,
    pub cue: String,
    #[serde(default)]
    pub entity_ids: Vec<String>,
    pub planted_seq: u64,
    pub last_echo_seq: u64,
    #[serde(default)]
    pub echo_count: u32,
    #[serde(default)]
    pub status: ForeshadowingStatus,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub payoff_seq: Option<u64>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub payoff_note: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub source_ref: Option<SourceRef>,
    #[serde(default)]
    pub updated_at: String,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct ForeshadowingUpdate {
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub id: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub kind: Option<OpenThreadKind>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub cue: Option<String>,
    #[serde(default)]
    pub entity_ids: Vec<String>,
    pub story_seq: u64,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub status: Option<ForeshadowingStatus>,
    #[serde(default)]
    pub record_echo: bool,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub payoff_note: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub source_ref: Option<SourceRef>,
}

#[derive(Debug, Clone, Default, PartialEq, Eq, Serialize, Deserialize)]
pub struct ForeshadowingQuery {
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub status: Option<ForeshadowingStatus>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub kind: Option<OpenThreadKind>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub entity_id: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub up_to_story_seq: Option<u64>,
    #[serde(default)]
    pub only_open: bool,
}

/// Rolling single-row active state per character (overwritten on each update so snapshot never bloats).
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct CharacterActiveState {
    pub character_id: String,
    pub story_seq: u64,
    pub arc_stage: String,
    #[serde(default)]
    pub last_irreversible_action: String,
    #[serde(default)]
    pub active_goal: String,
    #[serde(default)]
    pub current_condition: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub source_ref: Option<SourceRef>,
    #[serde(default)]
    pub updated_at: String,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, Default, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum CognitiveTransition {
    #[default]
    Initial,
    Confirms,
    Shakes,
    Reframes,
    Resolves,
}

/// Compact delta transition in a character's cognitive and psychological evolution.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct CognitiveStep {
    pub id: String,
    pub character_id: String,
    pub story_seq: u64,
    pub trigger: String,
    pub local_conclusion: String,
    #[serde(default)]
    pub psych_shift: String,
    #[serde(default)]
    pub transition: CognitiveTransition,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub target_step_id: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub source_ref: Option<SourceRef>,
    #[serde(default)]
    pub created_at: String,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct CognitiveStepInput {
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub id: Option<String>,
    pub trigger: String,
    pub local_conclusion: String,
    #[serde(default)]
    pub psych_shift: String,
    #[serde(default)]
    pub transition: CognitiveTransition,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub target_step_id: Option<String>,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct CharacterStateUpdate {
    pub character_id: String,
    pub story_seq: u64,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub arc_stage: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub last_irreversible_action: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub active_goal: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub current_condition: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub cognitive_step: Option<CognitiveStepInput>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub source_ref: Option<SourceRef>,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct CharacterStateUpdateResult {
    pub active_state: CharacterActiveState,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub cognitive_step: Option<CognitiveStep>,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct CharacterTrajectoryReport {
    pub character_id: String,
    pub up_to_story_seq: u64,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub active_state: Option<CharacterActiveState>,
    #[serde(default)]
    pub cognitive_steps: Vec<CognitiveStep>,
}

/// Compact, role- and POV-isolated post-prose dynamic brief embedded in WorkingSetPacket.
#[derive(Debug, Clone, Default, PartialEq, Eq, Serialize, Deserialize)]
pub struct PostProseBrief {
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub open_foreshadowing: Vec<ForeshadowingThread>,
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub character_states: Vec<CharacterActiveState>,
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub recent_cognitive_steps: Vec<CognitiveStep>,
}

impl PostProseBrief {
    pub fn is_empty(&self) -> bool {
        self.open_foreshadowing.is_empty()
            && self.character_states.is_empty()
            && self.recent_cognitive_steps.is_empty()
    }

    pub fn estimate_chars(&self) -> usize {
        let mut total = 0usize;
        for f in &self.open_foreshadowing {
            total += f.cue.chars().count()
                + f.payoff_note.as_deref().map_or(0, |s| s.chars().count())
                + 24;
        }
        for c in &self.character_states {
            total += c.character_id.chars().count()
                + c.arc_stage.chars().count()
                + c.last_irreversible_action.chars().count()
                + c.active_goal.chars().count()
                + c.current_condition.chars().count()
                + 24;
        }
        for s in &self.recent_cognitive_steps {
            total += s.character_id.chars().count()
                + s.trigger.chars().count()
                + s.local_conclusion.chars().count()
                + s.psych_shift.chars().count()
                + 24;
        }
        total
    }
}
