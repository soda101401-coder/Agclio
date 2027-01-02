use super::model::*;
use super::projection::project_story_snapshot;
pub use super::projection::apply_event;
use chrono::Utc;
use sha2::{Digest, Sha256};
use std::collections::{BTreeMap, HashMap, HashSet};
use std::fs::{self, OpenOptions};
use std::io::{BufRead, BufReader, Write};
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::RwLock;

const SNAPSHOT_CHECKPOINT_INTERVAL: u64 = 10;
static ID_COUNTER: AtomicU64 = AtomicU64::new(1);

pub trait MemoryStore: Send + Sync {
    fn snapshot(&self) -> Result<MemorySnapshot, String>;
    fn snapshot_at(&self, story_seq: u64) -> Result<MemorySnapshot, String>;
    fn stats(&self) -> Result<MemoryStats, String>;
    fn propose_delta(&self, proposal: StateDeltaProposal) -> Result<StateDeltaCandidate, String>;
    fn propose_opportunity(
        &self,
        proposal: EmergentOpportunityProposal,
    ) -> Result<EmergentOpportunity, String>;
    fn list_candidates(&self, status_filter: Option<CandidateStatus>) -> Result<Vec<StateDeltaCandidate>, String>;
    fn list_opportunities(&self) -> Result<Vec<EmergentOpportunity>, String>;
    fn commit_candidate(
        &self,
        candidate_id: &str,
        review_note: Option<String>,
    ) -> Result<StateDeltaCandidate, String>;
    fn reject_candidate(
        &self,
        candidate_id: &str,
        review_note: Option<String>,
    ) -> Result<StateDeltaCandidate, String>;
    fn trace_node(&self, node_id: &str) -> Result<TraceReport, String>;
    fn mark_stale(
        &self,
        file_path: &str,
        new_content_sha256: Option<&str>,
        reason: &str,
    ) -> Result<MarkStaleResult, String>;
    fn create_stage_anchor(
        &self,
        label: &str,
        up_to_story_seq: u64,
        narrative_summary: Option<String>,
    ) -> Result<StageAnchor, String>;
    fn save_manifest(&self, manifest: &ContextManifest) -> Result<(), String>;
    fn load_manifest(&self, manifest_id: &str) -> Result<ContextManifest, String>;
    fn save_pool(&self, pool: &CandidatePool) -> Result<(), String>;
    fn load_pool(&self, pool_id: &str) -> Result<CandidatePool, String>;
    fn record_workspace_artifact(
        &self,
        proposal: WorkspaceArtifactProposal,
    ) -> Result<WorkspaceArtifact, String>;
    fn load_workspace_artifact(&self, artifact_id: &str) -> Result<WorkspaceArtifact, String>;
    fn approve_workspace_artifact(
        &self,
        artifact_id: &str,
        approval_note: Option<String>,
    ) -> Result<WorkspaceArtifact, String>;
    fn list_workspace_artifacts(
        &self,
        kind_filter: Option<WorkspaceArtifactKind>,
    ) -> Result<Vec<WorkspaceArtifact>, String>;
    fn close_workspace_artifact(
        &self,
        artifact_id: &str,
        target_status: WorkspaceArtifactStatus,
        note: Option<String>,
    ) -> Result<WorkspaceArtifact, String>;
    fn save_packet(&self, packet: &WorkingSetPacket) -> Result<(), String>;
    fn load_packet(&self, manifest_id: &str) -> Result<WorkingSetPacket, String>;
    fn find_curated_packet(
        &self,
        role: &str,
        story_seq: u64,
        story_package_id: Option<&str>,
        observer_character_id: Option<&str>,
    ) -> Result<Option<WorkingSetPacket>, String>;
    fn sync_prose_file(
        &self,
        project_root: &Path,
        file_path: &str,
        story_seq: u64,
        chapter_label: Option<&str>,
        producer_role: &str,
    ) -> Result<ProseSyncReport, String>;
    fn memory_inbox(&self) -> Result<MemoryInbox, String>;
    fn query_evidence(&self, req: EvidenceQueryRequest) -> Result<EvidenceQueryReport, String>;
    fn record_foreshadowing(&self, update: ForeshadowingUpdate) -> Result<ForeshadowingThread, String>;
    fn list_foreshadowing(&self, query: ForeshadowingQuery) -> Result<Vec<ForeshadowingThread>, String>;
    fn update_character_state(
        &self,
        update: CharacterStateUpdate,
    ) -> Result<CharacterStateUpdateResult, String>;
    fn character_trajectory(
        &self,
        character_id: &str,
        up_to_story_seq: Option<u64>,
        limit: usize,
    ) -> Result<CharacterTrajectoryReport, String>;
}

pub struct JsonlGraphStore {
    root: PathBuf,
    cache: RwLock<MemorySnapshot>,
}

impl JsonlGraphStore {
    pub fn open(project_root: &Path) -> Result<Self, String> {
        let root = project_root.join(".agclio").join("novel_memory");
        fs::create_dir_all(root.join("accepted"))
            .map_err(|e| format!("failed to create accepted dir: {e}"))?;
        fs::create_dir_all(root.join("candidates"))
            .map_err(|e| format!("failed to create candidates dir: {e}"))?;
        fs::create_dir_all(root.join("opportunities"))
            .map_err(|e| format!("failed to create opportunities dir: {e}"))?;
        fs::create_dir_all(root.join("manifests"))
            .map_err(|e| format!("failed to create manifests dir: {e}"))?;
        fs::create_dir_all(root.join("pools"))
            .map_err(|e| format!("failed to create pools dir: {e}"))?;
        fs::create_dir_all(root.join("workspace"))
            .map_err(|e| format!("failed to create workspace dir: {e}"))?;
        fs::create_dir_all(root.join("packets"))
            .map_err(|e| format!("failed to create packets dir: {e}"))?;

        let snapshot = Self::load_or_rebuild_snapshot(&root)?;
        Ok(Self {
            root,
            cache: RwLock::new(snapshot),
        })
    }

    fn events_path(&self) -> PathBuf {
        self.root.join("accepted").join("events.jsonl")
    }

    fn snapshot_path(&self) -> PathBuf {
        self.root.join("accepted").join("snapshot.json")
    }

    fn candidate_path(&self, id: &str) -> Result<PathBuf, String> {
        validate_safe_id(id)?;
        Ok(self.root.join("candidates").join(format!("{id}.json")))
    }

    fn opportunity_path(&self, id: &str) -> Result<PathBuf, String> {
        validate_safe_id(id)?;
        Ok(self.root.join("opportunities").join(format!("{id}.json")))
    }

    fn manifest_path(&self, id: &str) -> Result<PathBuf, String> {
        validate_safe_id(id)?;
        Ok(self.root.join("manifests").join(format!("{id}.json")))
    }

    fn pool_path(&self, id: &str) -> Result<PathBuf, String> {
        validate_safe_id(id)?;
        Ok(self.root.join("pools").join(format!("{id}.json")))
    }

    fn workspace_artifact_path(&self, id: &str) -> Result<PathBuf, String> {
        validate_safe_id(id)?;
        Ok(self.root.join("workspace").join(format!("{id}.json")))
    }

    fn packet_path(&self, manifest_id: &str) -> Result<PathBuf, String> {
        validate_safe_id(manifest_id)?;
        Ok(self.root.join("packets").join(format!("{manifest_id}.json")))
    }

    fn load_or_rebuild_snapshot(root: &Path) -> Result<MemorySnapshot, String> {
        let events_path = root.join("accepted").join("events.jsonl");
        let snapshot_path = root.join("accepted").join("snapshot.json");

        let mut snapshot = if snapshot_path.is_file() {
            let raw = fs::read_to_string(&snapshot_path)
                .map_err(|e| format!("failed to read snapshot.json: {e}"))?;
            serde_json::from_str::<MemorySnapshot>(&raw).unwrap_or_default()
        } else {
            MemorySnapshot::default()
        };

        if !events_path.is_file() {
            return Ok(snapshot);
        }

        let file = fs::File::open(&events_path)
            .map_err(|e| format!("failed to open events.jsonl: {e}"))?;
        let reader = BufReader::new(file);
        let mut events: Vec<LedgerEvent> = Vec::new();
        for (idx, line_res) in reader.lines().enumerate() {
            let line = line_res.map_err(|e| format!("failed to read events.jsonl line {}: {e}", idx + 1))?;
            let trimmed = line.trim();
            if trimmed.is_empty() {
                continue;
            }
            let ev: LedgerEvent = serde_json::from_str(trimmed)
                .map_err(|e| format!("corrupt events.jsonl line {}: {e}", idx + 1))?;
            events.push(ev);
        }

        let total_events = events.len() as u64;
        if snapshot.event_count > total_events || snapshot.schema_version != SCHEMA_VERSION {
            // Snapshot ahead of ledger or schema mismatch -> full deterministic rebuild from ledger.
            snapshot = MemorySnapshot::default();
            for ev in &events {
                apply_event(&mut snapshot, ev);
            }
        } else if snapshot.event_count < total_events {
            for ev in &events[snapshot.event_count as usize..] {
                apply_event(&mut snapshot, ev);
            }
        }
        Ok(snapshot)
    }

    fn append_ledger_event(&self, event: &LedgerEvent) -> Result<(), String> {
        let path = self.events_path();
        let mut line = serde_json::to_string(event)
            .map_err(|e| format!("failed to serialize ledger event: {e}"))?;
        line.push('\n');
        let mut file = OpenOptions::new()
            .create(true)
            .append(true)
            .open(&path)
            .map_err(|e| format!("failed to open events.jsonl for append: {e}"))?;
        file.write_all(line.as_bytes())
            .map_err(|e| format!("failed to append events.jsonl: {e}"))?;
        file.sync_data()
            .map_err(|e| format!("failed to sync events.jsonl: {e}"))?;
        Ok(())
    }

    fn write_snapshot_atomic(&self, snapshot: &MemorySnapshot) -> Result<(), String> {
        let target = self.snapshot_path();
        let bytes = serde_json::to_vec_pretty(snapshot)
            .map_err(|e| format!("failed to serialize snapshot: {e}"))?;
        atomic_write(&target, &bytes)
    }

    fn run_precheck(&self, snap: &MemorySnapshot, proposal: &StateDeltaProposal) -> Vec<ConflictFinding> {
        let mut findings = Vec::new();
        let mut proposed_node_ids: HashSet<String> = HashSet::new();

        for node in &proposal.nodes_to_add {
            if node.id.trim().is_empty() {
                findings.push(ConflictFinding {
                    code: "EMPTY_NODE_ID".to_owned(),
                    severity: ConflictSeverity::Hard,
                    message: "Proposed node has an empty id".to_owned(),
                    conflicting_node_id: None,
                });
                continue;
            }
            if !proposed_node_ids.insert(node.id.clone()) {
                findings.push(ConflictFinding {
                    code: "DUPLICATE_PROPOSED_NODE_ID".to_owned(),
                    severity: ConflictSeverity::Hard,
                    message: format!("Duplicate node id '{}' inside the same delta", node.id),
                    conflicting_node_id: Some(node.id.clone()),
                });
            }
            if snap.nodes.contains_key(&node.id) {
                findings.push(ConflictFinding {
                    code: "EXISTING_NODE_ID".to_owned(),
                    severity: ConflictSeverity::Hard,
                    message: format!(
                        "Node '{}' already exists in accepted canon; create a new revision with `supersedes` instead of overwriting",
                        node.id
                    ),
                    conflicting_node_id: Some(node.id.clone()),
                });
            }
            if let Some(sup_id) = node.supersedes.as_deref() {
                match snap.nodes.get(sup_id) {
                    None => findings.push(ConflictFinding {
                        code: "MISSING_SUPERSEDES_TARGET".to_owned(),
                        severity: ConflictSeverity::Hard,
                        message: format!(
                            "Node '{}' declares supersedes='{}', which does not exist in accepted canon",
                            node.id, sup_id
                        ),
                        conflicting_node_id: Some(sup_id.to_owned()),
                    }),
                    Some(old) => {
                        if node.story_seq < old.story_seq {
                            findings.push(ConflictFinding {
                                code: "NON_MONOTONIC_SUPERSEDES".to_owned(),
                                severity: ConflictSeverity::Hard,
                                message: format!(
                                    "Node '{}' (story_seq={}) cannot supersede '{}' (story_seq={}) backwards in story sequence",
                                    node.id, node.story_seq, old.id, old.story_seq
                                ),
                                conflicting_node_id: Some(old.id.clone()),
                            });
                        }
                    }
                }
            } else {
                // Check for active fact collision (same kind + normalized title + epistemic_layer) without supersedes
                let norm_title = node.title.trim().to_lowercase();
                for existing in snap.nodes.values() {
                    if existing.validity == Validity::Active
                        && existing.kind == node.kind
                        && existing.epistemic_layer == node.epistemic_layer
                        && existing.title.trim().to_lowercase() == norm_title
                    {
                        findings.push(ConflictFinding {
                            code: "ACTIVE_FACT_COLLISION".to_owned(),
                            severity: ConflictSeverity::Hard,
                            message: format!(
                                "Active node '{}' already has the same kind, title ('{}'), and epistemic_layer; set `supersedes: \"{}\"` to update cleanly",
                                existing.id, existing.title, existing.id
                            ),
                            conflicting_node_id: Some(existing.id.clone()),
                        });
                        break;
                    }
                }
            }

            let is_canon = node.epistemic_layer.is_canon_layer();
            let role_norm = proposal.proposer_role.trim().to_lowercase();
            let is_upstream_role = matches!(
                role_norm.as_str(),
                "planner" | "architect" | "director" | "upstream" | "novel-upstream-lead"
            );
            let is_restricted_prose_writer = matches!(
                role_norm.as_str(),
                "writer"
                    | "drafter"
                    | "scene_writer"
                    | "reader"
                    | "blind_reader"
                    | "beta_reader"
                    | "novel-downstream-lead"
                    | "downstream"
            );

            match proposal.write_origin {
                WriteOrigin::Draft => {
                    if is_canon {
                        findings.push(ConflictFinding {
                            code: "DRAFT_CANON_WRITE_FORBIDDEN".to_owned(),
                            severity: ConflictSeverity::Hard,
                            message: format!(
                                "Node '{}' cannot commit unfinalized draft content into canon layer '{}'; finalize prose first or use write_origin='author_explicit' when the author asks to remember it",
                                node.id,
                                node.epistemic_layer.as_wire_str()
                            ),
                            conflicting_node_id: Some(node.id.clone()),
                        });
                    }
                }
                WriteOrigin::FinalizedProse => {
                    if is_canon {
                        if is_upstream_role {
                            findings.push(ConflictFinding {
                                code: "UPSTREAM_CANON_PROSE_WRITE_FORBIDDEN".to_owned(),
                                severity: ConflictSeverity::Hard,
                                message: format!(
                                    "Upstream role '{}' cannot commit finalized_prose canon node '{}'; write planning items to author_plan or use write_origin='author_explicit' when instructed by the author",
                                    proposal.proposer_role, node.id
                                ),
                                conflicting_node_id: Some(node.id.clone()),
                            });
                        } else if is_restricted_prose_writer {
                            findings.push(ConflictFinding {
                                code: "PROSE_WRITER_CANON_WRITE_FORBIDDEN".to_owned(),
                                severity: ConflictSeverity::Hard,
                                message: format!(
                                    "Role '{}' cannot directly commit finalized_prose canon node '{}'; route finalized chapter extraction through downstream maintenance/continuity review",
                                    proposal.proposer_role, node.id
                                ),
                                conflicting_node_id: Some(node.id.clone()),
                            });
                        }
                        if !has_valid_finalized_prose_ref(&node.source_refs) {
                            findings.push(ConflictFinding {
                                code: "FINALIZED_PROSE_SOURCE_REQUIRED".to_owned(),
                                severity: ConflictSeverity::Hard,
                                message: format!(
                                    "Canon node '{}' with write_origin='finalized_prose' requires a finalized prose source_ref (non-empty file_path and chapter, not an outline/draft path)",
                                    node.id
                                ),
                                conflicting_node_id: Some(node.id.clone()),
                            });
                        }
                    } else if node.source_refs.is_empty() {
                        findings.push(ConflictFinding {
                            code: "MISSING_SOURCE_REF".to_owned(),
                            severity: ConflictSeverity::Soft,
                            message: format!("Node '{}' has no source_refs attached", node.id),
                            conflicting_node_id: Some(node.id.clone()),
                        });
                    }
                }
                WriteOrigin::AuthorExplicit => {
                    let has_excerpt = proposal
                        .author_instruction_excerpt
                        .as_deref()
                        .is_some_and(|s| !s.trim().is_empty());
                    if !has_excerpt && node.summary.trim().is_empty() {
                        findings.push(ConflictFinding {
                            code: "AUTHOR_EXPLICIT_EVIDENCE_REQUIRED".to_owned(),
                            severity: ConflictSeverity::Hard,
                            message: format!(
                                "Author-explicit node '{}' requires author_instruction_excerpt or a non-empty summary",
                                node.id
                            ),
                            conflicting_node_id: Some(node.id.clone()),
                        });
                    }
                }
            }
        }

        let mut proposed_edge_ids: HashSet<String> = HashSet::new();
        for edge in &proposal.edges_to_add {
            if edge.id.trim().is_empty() {
                findings.push(ConflictFinding {
                    code: "EMPTY_EDGE_ID".to_owned(),
                    severity: ConflictSeverity::Hard,
                    message: "Proposed edge has an empty id".to_owned(),
                    conflicting_node_id: None,
                });
                continue;
            }
            if !proposed_edge_ids.insert(edge.id.clone()) {
                findings.push(ConflictFinding {
                    code: "DUPLICATE_PROPOSED_EDGE_ID".to_owned(),
                    severity: ConflictSeverity::Hard,
                    message: format!("Duplicate edge id '{}' inside the same delta", edge.id),
                    conflicting_node_id: None,
                });
            }
            if snap.edges.contains_key(&edge.id) {
                findings.push(ConflictFinding {
                    code: "EXISTING_EDGE_ID".to_owned(),
                    severity: ConflictSeverity::Hard,
                    message: format!("Edge '{}' already exists in accepted canon", edge.id),
                    conflicting_node_id: None,
                });
            }
            let from_exists =
                snap.nodes.contains_key(&edge.from_id) || proposed_node_ids.contains(&edge.from_id);
            let to_exists =
                snap.nodes.contains_key(&edge.to_id) || proposed_node_ids.contains(&edge.to_id);
            if !from_exists {
                findings.push(ConflictFinding {
                    code: "MISSING_EDGE_ENDPOINT".to_owned(),
                    severity: ConflictSeverity::Hard,
                    message: format!(
                        "Edge '{}' references missing from_id '{}'",
                        edge.id, edge.from_id
                    ),
                    conflicting_node_id: Some(edge.from_id.clone()),
                });
            }
            if !to_exists {
                findings.push(ConflictFinding {
                    code: "MISSING_EDGE_ENDPOINT".to_owned(),
                    severity: ConflictSeverity::Hard,
                    message: format!(
                        "Edge '{}' references missing to_id '{}'",
                        edge.id, edge.to_id
                    ),
                    conflicting_node_id: Some(edge.to_id.clone()),
                });
            }
        }

        for res_id in &proposal.node_ids_to_resolve {
            if !snap.nodes.contains_key(res_id) {
                findings.push(ConflictFinding {
                    code: "MISSING_RESOLVE_TARGET".to_owned(),
                    severity: ConflictSeverity::Hard,
                    message: format!(
                        "Cannot resolve/archive missing node '{}'",
                        res_id
                    ),
                    conflicting_node_id: Some(res_id.clone()),
                });
            }
        }

        findings
    }
}

impl MemoryStore for JsonlGraphStore {
    fn snapshot(&self) -> Result<MemorySnapshot, String> {
        let guard = self
            .cache
            .read()
            .map_err(|_| "memory snapshot lock poisoned".to_owned())?;
        Ok(guard.clone())
    }

    fn snapshot_at(&self, story_seq: u64) -> Result<MemorySnapshot, String> {
        let guard = self.cache.read().map_err(|_| "memory snapshot lock poisoned".to_owned())?;
        project_story_snapshot(&guard, &self.events_path(), story_seq)
    }

    fn stats(&self) -> Result<MemoryStats, String> {
        let snap = self.snapshot()?;
        let mut active = 0;
        let mut superseded = 0;
        let mut stale = 0;
        let mut archived = 0;
        for n in snap.nodes.values() {
            match n.validity {
                Validity::Active => active += 1,
                Validity::Superseded => superseded += 1,
                Validity::Stale => stale += 1,
                Validity::Archived => archived += 1,
            }
        }
        let pending_candidates = self
            .list_candidates(Some(CandidateStatus::Pending))?
            .len();
        let emergent_opportunities = self.list_opportunities()?.len();
        let workspace_artifacts = self.list_workspace_artifacts(None)?.len();

        let open_foreshadowing = snap
            .foreshadowing
            .values()
            .filter(|f| matches!(f.status, ForeshadowingStatus::Open | ForeshadowingStatus::Advanced))
            .count();

        Ok(MemoryStats {
            schema_version: snap.schema_version,
            event_count: snap.event_count,
            total_nodes: snap.nodes.len(),
            active_nodes: active,
            superseded_nodes: superseded,
            stale_nodes: stale,
            archived_nodes: archived,
            total_edges: snap.edges.len(),
            pending_candidates,
            emergent_opportunities,
            stage_anchors: snap.anchors.len(),
            workspace_artifacts,
            open_foreshadowing,
            tracked_characters: snap.character_states.len(),
            cognitive_steps: snap.cognitive_steps.len(),
        })
    }

    fn propose_delta(&self, mut proposal: StateDeltaProposal) -> Result<StateDeltaCandidate, String> {
        let now = Utc::now().to_rfc3339();
        for n in &mut proposal.nodes_to_add {
            if n.created_at.is_empty() {
                n.created_at = now.clone();
            }
            if n.updated_at.is_empty() {
                n.updated_at = now.clone();
            }
        }
        for e in &mut proposal.edges_to_add {
            if e.created_at.is_empty() {
                e.created_at = now.clone();
            }
        }

        let snap = self.snapshot()?;
        let conflicts = self.run_precheck(&snap, &proposal);
        let id = next_id("cand");

        let candidate = StateDeltaCandidate {
            id: id.clone(),
            title: proposal.title,
            proposer_role: proposal.proposer_role,
            story_seq: proposal.story_seq,
            write_origin: proposal.write_origin,
            author_instruction_excerpt: proposal.author_instruction_excerpt,
            nodes_to_add: proposal.nodes_to_add,
            edges_to_add: proposal.edges_to_add,
            node_ids_to_resolve: proposal.node_ids_to_resolve,
            precheck_conflicts: conflicts,
            status: CandidateStatus::Pending,
            review_note: None,
            created_at: now,
            decided_at: None,
        };

        let path = self.candidate_path(&id)?;
        let bytes = serde_json::to_vec_pretty(&candidate)
            .map_err(|e| format!("failed to serialize candidate: {e}"))?;
        atomic_write(&path, &bytes)?;
        Ok(candidate)
    }

    fn propose_opportunity(
        &self,
        proposal: EmergentOpportunityProposal,
    ) -> Result<EmergentOpportunity, String> {
        let id = next_id("opp");
        let opp = EmergentOpportunity {
            id: id.clone(),
            title: proposal.title,
            description: proposal.description,
            proposer_role: proposal.proposer_role,
            story_seq: proposal.story_seq,
            related_node_ids: proposal.related_node_ids,
            source_refs: proposal.source_refs,
            created_at: Utc::now().to_rfc3339(),
        };
        let path = self.opportunity_path(&id)?;
        let bytes = serde_json::to_vec_pretty(&opp)
            .map_err(|e| format!("failed to serialize opportunity: {e}"))?;
        atomic_write(&path, &bytes)?;
        Ok(opp)
    }

    fn list_candidates(
        &self,
        status_filter: Option<CandidateStatus>,
    ) -> Result<Vec<StateDeltaCandidate>, String> {
        let dir = self.root.join("candidates");
        let mut out = Vec::new();
        if !dir.is_dir() {
            return Ok(out);
        }
        for entry in fs::read_dir(&dir).map_err(|e| format!("failed to read candidates dir: {e}"))? {
            let entry = entry.map_err(|e| format!("failed to read dir entry: {e}"))?;
            let path = entry.path();
            if path.extension().and_then(|s| s.to_str()) != Some("json") {
                continue;
            }
            let raw = fs::read_to_string(&path)
                .map_err(|e| format!("failed to read candidate {:?}: {e}", path))?;
            if let Ok(cand) = serde_json::from_str::<StateDeltaCandidate>(&raw) {
                if status_filter.as_ref().is_none_or(|f| *f == cand.status) {
                    out.push(cand);
                }
            }
        }
        out.sort_by(|a, b| a.created_at.cmp(&b.created_at).then_with(|| a.id.cmp(&b.id)));
        Ok(out)
    }

    fn list_opportunities(&self) -> Result<Vec<EmergentOpportunity>, String> {
        let dir = self.root.join("opportunities");
        let mut out = Vec::new();
        if !dir.is_dir() {
            return Ok(out);
        }
        for entry in fs::read_dir(&dir).map_err(|e| format!("failed to read opportunities dir: {e}"))? {
            let entry = entry.map_err(|e| format!("failed to read dir entry: {e}"))?;
            let path = entry.path();
            if path.extension().and_then(|s| s.to_str()) != Some("json") {
                continue;
            }
            let raw = fs::read_to_string(&path)
                .map_err(|e| format!("failed to read opportunity {:?}: {e}", path))?;
            if let Ok(opp) = serde_json::from_str::<EmergentOpportunity>(&raw) {
                out.push(opp);
            }
        }
        out.sort_by(|a, b| a.created_at.cmp(&b.created_at).then_with(|| a.id.cmp(&b.id)));
        Ok(out)
    }

    fn commit_candidate(
        &self,
        candidate_id: &str,
        review_note: Option<String>,
    ) -> Result<StateDeltaCandidate, String> {
        let path = self.candidate_path(candidate_id)?;
        let mut guard = self
            .cache
            .write()
            .map_err(|_| "memory snapshot lock poisoned".to_owned())?;

        if !path.is_file() {
            return Err(format!("candidate '{candidate_id}' not found"));
        }
        let raw = fs::read_to_string(&path)
            .map_err(|e| format!("failed to read candidate '{candidate_id}': {e}"))?;
        let mut cand: StateDeltaCandidate = serde_json::from_str(&raw)
            .map_err(|e| format!("failed to parse candidate '{candidate_id}': {e}"))?;

        if cand.status != CandidateStatus::Pending {
            return Err(format!(
                "candidate '{candidate_id}' is already {:?}",
                cand.status
            ));
        }

        // Re-run precheck against latest accepted snapshot to guard against race/drift.
        let proposal = StateDeltaProposal {
            title: cand.title.clone(),
            proposer_role: cand.proposer_role.clone(),
            story_seq: cand.story_seq,
            write_origin: cand.write_origin,
            author_instruction_excerpt: cand.author_instruction_excerpt.clone(),
            nodes_to_add: cand.nodes_to_add.clone(),
            edges_to_add: cand.edges_to_add.clone(),
            node_ids_to_resolve: cand.node_ids_to_resolve.clone(),
        };
        let fresh_conflicts = self.run_precheck(&guard, &proposal);
        let hard_conflicts: Vec<&ConflictFinding> = fresh_conflicts
            .iter()
            .filter(|c| c.severity == ConflictSeverity::Hard)
            .collect();

        if !hard_conflicts.is_empty() {
            cand.precheck_conflicts = fresh_conflicts.clone();
            let bytes = serde_json::to_vec_pretty(&cand)
                .map_err(|e| format!("failed to serialize candidate: {e}"))?;
            let _ = atomic_write(&path, &bytes);
            let reasons: Vec<String> = hard_conflicts
                .iter()
                .map(|c| format!("[{}] {}", c.code, c.message))
                .collect();
            return Err(format!(
                "commit blocked by {} hard continuity conflict(s): {}",
                hard_conflicts.len(),
                reasons.join("; ")
            ));
        }

        let now = Utc::now().to_rfc3339();
        let event = LedgerEvent::CommitDelta {
            event_id: next_id("evt"),
            timestamp: now.clone(),
            candidate_id: cand.id.clone(),
            story_seq: cand.story_seq,
            nodes: cand.nodes_to_add.clone(),
            edges: cand.edges_to_add.clone(),
            resolved_node_ids: cand.node_ids_to_resolve.clone(),
            review_note: review_note.clone(),
        };

        self.append_ledger_event(&event)?;
        apply_event(&mut guard, &event);

        if guard.event_count % SNAPSHOT_CHECKPOINT_INTERVAL == 0 {
            self.write_snapshot_atomic(&guard)?;
        }

        cand.precheck_conflicts = fresh_conflicts;
        cand.status = CandidateStatus::Committed;
        cand.review_note = review_note;
        cand.decided_at = Some(now);
        let bytes = serde_json::to_vec_pretty(&cand)
            .map_err(|e| format!("failed to serialize committed candidate: {e}"))?;
        atomic_write(&path, &bytes)?;

        Ok(cand)
    }

    fn reject_candidate(
        &self,
        candidate_id: &str,
        review_note: Option<String>,
    ) -> Result<StateDeltaCandidate, String> {
        let path = self.candidate_path(candidate_id)?;
        let _guard = self
            .cache
            .write()
            .map_err(|_| "memory snapshot lock poisoned".to_owned())?;
        if !path.is_file() {
            return Err(format!("candidate '{candidate_id}' not found"));
        }
        let raw = fs::read_to_string(&path)
            .map_err(|e| format!("failed to read candidate '{candidate_id}': {e}"))?;
        let mut cand: StateDeltaCandidate = serde_json::from_str(&raw)
            .map_err(|e| format!("failed to parse candidate '{candidate_id}': {e}"))?;
        if cand.status != CandidateStatus::Pending {
            return Err(format!(
                "candidate '{candidate_id}' is already {:?}",
                cand.status
            ));
        }
        cand.status = CandidateStatus::Rejected;
        cand.review_note = review_note;
        cand.decided_at = Some(Utc::now().to_rfc3339());
        let bytes = serde_json::to_vec_pretty(&cand)
            .map_err(|e| format!("failed to serialize rejected candidate: {e}"))?;
        atomic_write(&path, &bytes)?;
        Ok(cand)
    }

    fn trace_node(&self, node_id: &str) -> Result<TraceReport, String> {
        let snap = self.snapshot()?;
        let node = snap
            .nodes
            .get(node_id)
            .cloned()
            .ok_or_else(|| format!("node '{node_id}' not found in accepted canon"))?;

        // Walk backward along supersedes chain (with cycle guard)
        let mut supersedes_chain = Vec::new();
        let mut seen = HashSet::new();
        seen.insert(node.id.clone());
        let mut cursor = node.supersedes.clone();
        while let Some(prev_id) = cursor {
            if !seen.insert(prev_id.clone()) {
                break;
            }
            if let Some(prev_node) = snap.nodes.get(&prev_id) {
                supersedes_chain.push(prev_node.clone());
                cursor = prev_node.supersedes.clone();
            } else {
                break;
            }
        }

        // Find forward successors that superseded this node
        let mut superseded_by: Vec<MemoryNode> = snap
            .nodes
            .values()
            .filter(|n| n.supersedes.as_deref() == Some(node_id))
            .cloned()
            .collect();
        superseded_by.sort_by(|a, b| a.story_seq.cmp(&b.story_seq).then_with(|| a.id.cmp(&b.id)));

        let mut outgoing_edges: Vec<MemoryEdge> = snap
            .edges
            .values()
            .filter(|e| e.from_id == node_id)
            .cloned()
            .collect();
        outgoing_edges.sort_by(|a, b| a.id.cmp(&b.id));

        let mut incoming_edges: Vec<MemoryEdge> = snap
            .edges
            .values()
            .filter(|e| e.to_id == node_id)
            .cloned()
            .collect();
        incoming_edges.sort_by(|a, b| a.id.cmp(&b.id));

        Ok(TraceReport {
            node,
            supersedes_chain,
            superseded_by,
            outgoing_edges,
            incoming_edges,
        })
    }

    fn mark_stale(
        &self,
        file_path: &str,
        new_content_sha256: Option<&str>,
        reason: &str,
    ) -> Result<MarkStaleResult, String> {
        let target_norm = normalize_path(file_path);
        if target_norm.is_empty() {
            return Err("file_path cannot be empty".to_owned());
        }
        let mut guard = self
            .cache
            .write()
            .map_err(|_| "memory snapshot lock poisoned".to_owned())?;

        let source_changed = |sr: &SourceRef| {
            if normalize_path(&sr.file_path) != target_norm {
                return false;
            }
            match new_content_sha256 {
                Some(new_hash) if !new_hash.trim().is_empty() => {
                    sr.content_sha256.trim() != new_hash.trim()
                }
                _ => true,
            }
        };
        let mut affected: Vec<String> = guard.nodes.values()
            .filter(|node| node.validity == Validity::Active && node.source_refs.iter().any(source_changed))
            .map(|node| node.id.clone()).collect();
        let mut affected_edges: Vec<String> = guard.edges.values()
            .filter(|edge| edge.validity == Validity::Active && edge.source_refs.iter().any(source_changed))
            .map(|edge| edge.id.clone()).collect();
        affected.sort();
        affected_edges.sort();

        if !affected.is_empty() || !affected_edges.is_empty() {
            let event = LedgerEvent::MarkStale {
                event_id: next_id("evt"),
                timestamp: Utc::now().to_rfc3339(),
                file_path: file_path.to_owned(),
                affected_node_ids: affected.clone(),
                affected_edge_ids: affected_edges.clone(),
                reason: reason.to_owned(),
            };
            self.append_ledger_event(&event)?;
            apply_event(&mut guard, &event);
            self.write_snapshot_atomic(&guard)?;
        }

        Ok(MarkStaleResult {
            file_path: file_path.to_owned(),
            affected_node_ids: affected,
            affected_edge_ids: affected_edges,
            reason: reason.to_owned(),
        })
    }

    fn create_stage_anchor(
        &self,
        label: &str,
        up_to_story_seq: u64,
        narrative_summary: Option<String>,
    ) -> Result<StageAnchor, String> {
        let mut guard = self
            .cache
            .write()
            .map_err(|_| "memory snapshot lock poisoned".to_owned())?;

        let mut active_node_ids = Vec::new();
        let mut open_thread_ids = Vec::new();
        let mut archived_threads_count = 0usize;
        let mut stale_nodes_count = 0usize;

        let historical = project_story_snapshot(&guard, &self.events_path(), up_to_story_seq)?;
        for node in historical.nodes.values() {
            if node.story_seq > up_to_story_seq {
                continue;
            }
            match node.validity {
                Validity::Active => {
                    active_node_ids.push(node.id.clone());
                    if node.kind == NodeKind::OpenThread {
                        open_thread_ids.push(node.id.clone());
                    }
                }
                Validity::Archived => {
                    if node.kind == NodeKind::OpenThread {
                        archived_threads_count += 1;
                    }
                }
                Validity::Stale => stale_nodes_count += 1,
                Validity::Superseded => {}
            }
        }

        let canonical_bytes = serde_json::to_vec(&(&active_node_ids, &open_thread_ids))
            .map_err(|e| format!("failed to hash anchor: {e}"))?;
        let snapshot_sha256 = sha256_hex(&canonical_bytes);

        let now = Utc::now().to_rfc3339();
        let anchor = StageAnchor {
            anchor_id: next_id("anchor"),
            label: label.to_owned(),
            up_to_story_seq,
            created_at: now.clone(),
            active_nodes_count: active_node_ids.len(),
            active_open_threads_count: open_thread_ids.len(),
            archived_threads_count,
            stale_nodes_count,
            snapshot_sha256,
            active_node_ids,
            open_thread_ids,
            narrative_summary: narrative_summary
                .map(|s| s.trim().to_owned())
                .filter(|s| !s.is_empty()),
        };

        let event = LedgerEvent::StageAnchorCreated {
            event_id: next_id("evt"),
            timestamp: now,
            anchor: anchor.clone(),
        };
        self.append_ledger_event(&event)?;
        apply_event(&mut guard, &event);
        self.write_snapshot_atomic(&guard)?;
        Ok(anchor)
    }

    fn save_manifest(&self, manifest: &ContextManifest) -> Result<(), String> {
        let path = self.manifest_path(&manifest.manifest_id)?;
        let bytes = serde_json::to_vec_pretty(manifest)
            .map_err(|e| format!("failed to serialize manifest: {e}"))?;
        atomic_write(&path, &bytes)
    }

    fn load_manifest(&self, manifest_id: &str) -> Result<ContextManifest, String> {
        let path = self.manifest_path(manifest_id)?;
        if !path.is_file() {
            return Err(format!("manifest '{manifest_id}' not found"));
        }
        let raw = fs::read_to_string(&path)
            .map_err(|e| format!("failed to read manifest '{manifest_id}': {e}"))?;
        serde_json::from_str(&raw)
            .map_err(|e| format!("failed to parse manifest '{manifest_id}': {e}"))
    }

    fn save_pool(&self, pool: &CandidatePool) -> Result<(), String> {
        let path = self.pool_path(&pool.pool_id)?;
        let bytes = serde_json::to_vec_pretty(pool)
            .map_err(|e| format!("failed to serialize candidate pool: {e}"))?;
        atomic_write(&path, &bytes)
    }

    fn load_pool(&self, pool_id: &str) -> Result<CandidatePool, String> {
        let path = self.pool_path(pool_id)?;
        if !path.is_file() {
            return Err(format!("candidate pool '{pool_id}' not found"));
        }
        let raw = fs::read_to_string(&path)
            .map_err(|e| format!("failed to read candidate pool '{pool_id}': {e}"))?;
        serde_json::from_str(&raw)
            .map_err(|e| format!("failed to parse candidate pool '{pool_id}': {e}"))
    }

    fn record_workspace_artifact(
        &self,
        proposal: WorkspaceArtifactProposal,
    ) -> Result<WorkspaceArtifact, String> {
        if proposal.title.trim().is_empty() {
            return Err("workspace artifact title cannot be empty".to_owned());
        }
        if proposal.content.trim().is_empty() {
            return Err("workspace artifact content cannot be empty".to_owned());
        }
        let id = next_id("art");
        let content_sha256 = sha256_hex(proposal.content.as_bytes());
        let artifact = WorkspaceArtifact {
            id: id.clone(),
            kind: proposal.kind,
            title: proposal.title.trim().to_owned(),
            producer_role: proposal.producer_role.trim().to_owned(),
            story_seq: proposal.story_seq,
            status: WorkspaceArtifactStatus::Draft,
            content: proposal.content,
            content_sha256,
            derived_from: proposal.derived_from,
            manifest_id: proposal.manifest_id,
            source_refs: proposal.source_refs,
            created_at: Utc::now().to_rfc3339(),
            approved_at: None,
            approval_note: None,
        };
        let path = self.workspace_artifact_path(&id)?;
        let bytes = serde_json::to_vec_pretty(&artifact)
            .map_err(|e| format!("failed to serialize workspace artifact: {e}"))?;
        atomic_write(&path, &bytes)?;
        Ok(artifact)
    }

    fn load_workspace_artifact(&self, artifact_id: &str) -> Result<WorkspaceArtifact, String> {
        let path = self.workspace_artifact_path(artifact_id)?;
        if !path.is_file() {
            return Err(format!("workspace artifact '{artifact_id}' not found"));
        }
        let raw = fs::read_to_string(&path)
            .map_err(|e| format!("failed to read workspace artifact '{artifact_id}': {e}"))?;
        serde_json::from_str(&raw)
            .map_err(|e| format!("failed to parse workspace artifact '{artifact_id}': {e}"))
    }

    fn approve_workspace_artifact(
        &self,
        artifact_id: &str,
        approval_note: Option<String>,
    ) -> Result<WorkspaceArtifact, String> {
        let path = self.workspace_artifact_path(artifact_id)?;
        let _guard = self
            .cache
            .write()
            .map_err(|_| "memory snapshot lock poisoned".to_owned())?;
        if !path.is_file() {
            return Err(format!("workspace artifact '{artifact_id}' not found"));
        }
        let raw = fs::read_to_string(&path)
            .map_err(|e| format!("failed to read workspace artifact '{artifact_id}': {e}"))?;
        let mut artifact: WorkspaceArtifact = serde_json::from_str(&raw)
            .map_err(|e| format!("failed to parse workspace artifact '{artifact_id}': {e}"))?;
        if artifact.status == WorkspaceArtifactStatus::AuthorApproved {
            return Err(format!("workspace artifact '{artifact_id}' is already approved"));
        }
        artifact.status = WorkspaceArtifactStatus::AuthorApproved;
        artifact.approved_at = Some(Utc::now().to_rfc3339());
        artifact.approval_note = approval_note
            .map(|s| s.trim().to_owned())
            .filter(|s| !s.is_empty());
        let bytes = serde_json::to_vec_pretty(&artifact)
            .map_err(|e| format!("failed to serialize approved workspace artifact: {e}"))?;
        atomic_write(&path, &bytes)?;
        Ok(artifact)
    }

    fn list_workspace_artifacts(
        &self,
        kind_filter: Option<WorkspaceArtifactKind>,
    ) -> Result<Vec<WorkspaceArtifact>, String> {
        let dir = self.root.join("workspace");
        let mut out = Vec::new();
        if !dir.is_dir() {
            return Ok(out);
        }
        for entry in
            fs::read_dir(&dir).map_err(|e| format!("failed to read workspace dir: {e}"))?
        {
            let entry = entry.map_err(|e| format!("failed to read dir entry: {e}"))?;
            let path = entry.path();
            if path.extension().and_then(|s| s.to_str()) != Some("json") {
                continue;
            }
            let raw = fs::read_to_string(&path)
                .map_err(|e| format!("failed to read workspace artifact {:?}: {e}", path))?;
            if let Ok(art) = serde_json::from_str::<WorkspaceArtifact>(&raw) {
                if kind_filter.is_none_or(|k| k == art.kind) {
                    out.push(art);
                }
            }
        }
        out.sort_by(|a, b| a.created_at.cmp(&b.created_at).then_with(|| a.id.cmp(&b.id)));
        Ok(out)
    }

    fn close_workspace_artifact(
        &self,
        artifact_id: &str,
        target_status: WorkspaceArtifactStatus,
        note: Option<String>,
    ) -> Result<WorkspaceArtifact, String> {
        if !matches!(
            target_status,
            WorkspaceArtifactStatus::Superseded | WorkspaceArtifactStatus::Archived
        ) {
            return Err(format!(
                "close_workspace_artifact only accepts 'superseded' or 'archived', got {target_status:?}"
            ));
        }
        let path = self.workspace_artifact_path(artifact_id)?;
        let _guard = self
            .cache
            .write()
            .map_err(|_| "memory snapshot lock poisoned".to_owned())?;
        if !path.is_file() {
            return Err(format!("workspace artifact '{artifact_id}' not found"));
        }
        let raw = fs::read_to_string(&path)
            .map_err(|e| format!("failed to read workspace artifact '{artifact_id}': {e}"))?;
        let mut artifact: WorkspaceArtifact = serde_json::from_str(&raw)
            .map_err(|e| format!("failed to parse workspace artifact '{artifact_id}': {e}"))?;
        artifact.status = target_status;
        if let Some(n) = note.map(|s| s.trim().to_owned()).filter(|s| !s.is_empty()) {
            artifact.approval_note = Some(n);
        }
        let bytes = serde_json::to_vec_pretty(&artifact)
            .map_err(|e| format!("failed to serialize closed workspace artifact: {e}"))?;
        atomic_write(&path, &bytes)?;
        Ok(artifact)
    }

    fn save_packet(&self, packet: &WorkingSetPacket) -> Result<(), String> {
        let path = self.packet_path(&packet.manifest_id)?;
        let bytes = serde_json::to_vec_pretty(packet)
            .map_err(|e| format!("failed to serialize working set packet: {e}"))?;
        atomic_write(&path, &bytes)
    }

    fn load_packet(&self, manifest_id: &str) -> Result<WorkingSetPacket, String> {
        let path = self.packet_path(manifest_id)?;
        if !path.is_file() {
            return Err(format!("working set packet '{manifest_id}' not found"));
        }
        let raw = fs::read_to_string(&path)
            .map_err(|e| format!("failed to read working set packet '{manifest_id}': {e}"))?;
        serde_json::from_str(&raw)
            .map_err(|e| format!("failed to parse working set packet '{manifest_id}': {e}"))
    }

    fn find_curated_packet(
        &self,
        role: &str,
        story_seq: u64,
        story_package_id: Option<&str>,
        observer_character_id: Option<&str>,
    ) -> Result<Option<WorkingSetPacket>, String> {
        let dir = self.root.join("packets");
        if !dir.is_dir() {
            return Ok(None);
        }
        let target_role = normalize_consumer_role(role);
        let target_pkg = story_package_id.map(str::trim).filter(|s| !s.is_empty());
        let target_obs = observer_character_id
            .map(str::trim)
            .filter(|s| !s.is_empty())
            .map(|s| s.to_lowercase());
        let live_snap = self.snapshot_at(story_seq)?;

        let mut best: Option<(String, WorkingSetPacket)> = None;
        for entry in fs::read_dir(&dir).map_err(|e| format!("failed to read packets dir: {e}"))? {
            let entry = entry.map_err(|e| format!("failed to read packet dir entry: {e}"))?;
            let path = entry.path();
            if path.extension().and_then(|s| s.to_str()) != Some("json") {
                continue;
            }
            let Ok(raw) = fs::read_to_string(&path) else {
                continue;
            };
            let Ok(packet) = serde_json::from_str::<WorkingSetPacket>(&raw) else {
                continue;
            };
            if packet.delivery_mode != PacketDeliveryMode::CuratedHandoff {
                continue;
            }
            if packet.story_seq != story_seq {
                continue;
            }
            if normalize_consumer_role(&packet.role) != target_role {
                continue;
            }
            if let Some(pkg) = target_pkg {
                if packet.story_package_id.as_deref() != Some(pkg) {
                    continue;
                }
            }
            let Ok(manifest) = self.load_manifest(&packet.manifest_id) else {
                continue;
            };
            let mfst_obs = manifest
                .cue
                .observer_character_id
                .as_deref()
                .map(str::trim)
                .filter(|s| !s.is_empty())
                .map(|s| s.to_lowercase());
            if mfst_obs != target_obs {
                continue;
            }
            // A packet's node and relationship evidence must both still be active.
            let all_live_active = packet.items.iter().all(|item| {
                live_snap.nodes.get(&item.node_id)
                    .is_some_and(|n| n.validity == Validity::Active)
            }) && packet.edges.iter().all(|edge| {
                live_snap.edges.get(&edge.edge_id)
                    .is_some_and(|e| e.validity == Validity::Active)
            });
            if !all_live_active {
                continue;
            }
            let created_at = manifest.created_at;
            let replace = match &best {
                None => true,
                Some((prev_ts, prev_pkt)) => {
                    created_at > *prev_ts
                        || (created_at == *prev_ts && packet.manifest_id > prev_pkt.manifest_id)
                }
            };
            if replace {
                best = Some((created_at, packet));
            }
        }
        Ok(best.map(|(_, p)| p))
    }

    fn sync_prose_file(
        &self,
        project_root: &Path,
        file_path: &str,
        story_seq: u64,
        chapter_label: Option<&str>,
        producer_role: &str,
    ) -> Result<ProseSyncReport, String> {
        let rel = file_path.trim();
        if rel.is_empty() {
            return Err("file_path cannot be empty".to_owned());
        }
        if Path::new(rel).is_absolute() || rel.split(['/', '\\']).any(|seg| seg == "..") {
            return Err(format!("unsafe prose file_path '{rel}': must be relative to project root"));
        }
        let canon_root = project_root
            .canonicalize()
            .map_err(|e| format!("failed to resolve project root: {e}"))?;
        let candidate_path = project_root.join(rel);
        if !candidate_path.is_file() {
            return Err(format!("prose file '{rel}' not found in project"));
        }
        let canon_file = candidate_path
            .canonicalize()
            .map_err(|e| format!("failed to resolve prose file '{rel}': {e}"))?;
        if !canon_file.starts_with(&canon_root) {
            return Err(format!("prose file '{rel}' escapes project root"));
        }

        let bytes = fs::read(&canon_file)
            .map_err(|e| format!("failed to read prose file '{rel}': {e}"))?;
        let content_sha256 = sha256_hex(&bytes);
        let norm_rel = normalize_path(rel);

        let existing_node_ids: Vec<String> = {
            let snap = self.snapshot()?;
            let mut ids: Vec<String> = snap
                .nodes
                .values()
                .filter(|n| {
                    n.validity == Validity::Active
                        && n.source_refs
                            .iter()
                            .any(|r| normalize_path(&r.file_path) == norm_rel)
                })
                .map(|n| n.id.clone())
                .collect();
            ids.sort();
            ids
        };

        let stale_res = self.mark_stale(&norm_rel, Some(&content_sha256), "prose_file_hash_changed")?;
        let stale_node_ids = stale_res.affected_node_ids;
        let stale_edge_ids = stale_res.affected_edge_ids;
        let needs_extraction = existing_node_ids.is_empty() || !stale_node_ids.is_empty()
            || !stale_edge_ids.is_empty();

        let chapter = chapter_label
            .map(str::trim)
            .filter(|s| !s.is_empty())
            .map(str::to_owned)
            .unwrap_or_else(|| format!("ch{story_seq}"));
        let excerpt: String = String::from_utf8_lossy(&bytes).chars().take(240).collect();

        let artifact = self.record_workspace_artifact(WorkspaceArtifactProposal {
            kind: WorkspaceArtifactKind::FinalizedProse,
            title: format!("Finalized prose sync: {chapter} ({norm_rel})"),
            producer_role: producer_role.to_owned(),
            story_seq,
            content: format!(
                "Synced finalized prose file '{norm_rel}' (story_seq={story_seq}, sha256={content_sha256}, needs_extraction={needs_extraction}, stale_count={}, stale_edge_count={}).",
                stale_node_ids.len(), stale_edge_ids.len()
            ),
            derived_from: Vec::new(),
            manifest_id: None,
            source_refs: vec![SourceRef {
                file_path: norm_rel.clone(),
                chapter,
                section: String::new(),
                line_start: None,
                line_end: None,
                content_sha256: content_sha256.clone(),
                excerpt,
            }],
        })?;

        Ok(ProseSyncReport {
            file_path: norm_rel,
            content_sha256,
            story_seq,
            stale_node_ids,
            stale_edge_ids,
            existing_node_ids,
            needs_extraction,
            artifact_id: artifact.id,
        })
    }

    fn memory_inbox(&self) -> Result<MemoryInbox, String> {
        let snap = self.snapshot()?;
        let mut stale_nodes: Vec<InboxNodeSummary> = snap
            .nodes
            .values()
            .filter(|n| n.validity == Validity::Stale)
            .map(|n| InboxNodeSummary {
                node_id: n.id.clone(),
                kind: n.kind.clone(),
                title: n.title.clone(),
                story_seq: n.story_seq,
                validity: n.validity.clone(),
            })
            .collect();
        stale_nodes.sort_by(|a, b| a.story_seq.cmp(&b.story_seq).then_with(|| a.node_id.cmp(&b.node_id)));

        let pending_candidates: Vec<InboxCandidateSummary> = self
            .list_candidates(Some(CandidateStatus::Pending))?
            .into_iter()
            .map(|c| InboxCandidateSummary {
                candidate_id: c.id,
                title: c.title,
                proposer_role: c.proposer_role,
                story_seq: c.story_seq,
                conflict_count: c.precheck_conflicts.len(),
                created_at: c.created_at,
            })
            .collect();

        let pending_artifacts: Vec<InboxArtifactSummary> = self
            .list_workspace_artifacts(None)?
            .into_iter()
            .filter(|a| a.status == WorkspaceArtifactStatus::Draft)
            .map(|a| InboxArtifactSummary {
                artifact_id: a.id,
                kind: a.kind,
                title: a.title,
                producer_role: a.producer_role,
                story_seq: a.story_seq,
                status: a.status,
            })
            .collect();

        let open_opportunities_count = self.list_opportunities()?.len();
        let latest_node_seq = snap.nodes.values().map(|n| n.story_seq).max().unwrap_or(0);
        let latest_char_seq = snap
            .character_states
            .values()
            .map(|c| c.story_seq)
            .max()
            .unwrap_or(0);
        let latest_fs_seq = snap
            .foreshadowing
            .values()
            .map(|f| f.last_echo_seq.max(f.payoff_seq.unwrap_or(0)))
            .max()
            .unwrap_or(0);
        let latest_story_seq = latest_node_seq.max(latest_char_seq).max(latest_fs_seq);
        let last_anchor_story_seq = snap
            .anchors
            .iter()
            .map(|a| a.up_to_story_seq)
            .max()
            .unwrap_or(0);
        let anchor_recommended = latest_story_seq >= last_anchor_story_seq.saturating_add(10);
        let overdue_foreshadowing_count = snap
            .foreshadowing
            .values()
            .filter(|f| {
                matches!(f.status, ForeshadowingStatus::Open | ForeshadowingStatus::Advanced)
                    && matches!(
                        f.kind,
                        OpenThreadKind::ExplicitPromise | OpenThreadKind::UnpaidConsequence
                    )
                    && latest_story_seq >= f.last_echo_seq.saturating_add(5)
            })
            .count();

        Ok(MemoryInbox {
            stale_nodes,
            pending_candidates,
            pending_artifacts,
            open_opportunities_count,
            latest_story_seq,
            last_anchor_story_seq,
            anchor_recommended,
            overdue_foreshadowing_count,
        })
    }

    fn query_evidence(&self, req: EvidenceQueryRequest) -> Result<EvidenceQueryReport, String> {
        let snap = match req.up_to_story_seq {
            Some(seq) => self.snapshot_at(seq)?,
            None => self.snapshot()?,
        };
        let entities_lower: Vec<String> = req
            .entities
            .iter()
            .map(|e| e.trim().to_lowercase())
            .filter(|e| !e.is_empty())
            .collect();
        let query_tokens = super::compiler::tokenize_mixed(&req.query_text);
        let max_hops = req.max_hops.clamp(1, 3);

        let is_eligible = |node: &MemoryNode| -> bool {
            if let Some(limit) = req.up_to_story_seq {
                if node.story_seq > limit {
                    return false;
                }
            }
            if !req.include_archived && matches!(node.validity, Validity::Archived) {
                return false;
            }
            true
        };

        let mut anchor_ids: Vec<String> = Vec::new();
        for node in snap.nodes.values() {
            if !is_eligible(node) {
                continue;
            }
            let id_l = node.id.to_lowercase();
            let title_l = node.title.to_lowercase();
            let summary_l = node.summary.to_lowercase();
            let entity_hit = entities_lower.iter().any(|e| {
                id_l == *e
                    || title_l.contains(e)
                    || summary_l.contains(e)
                    || node.tags.iter().any(|t| t.to_lowercase().contains(e))
            });
            let query_hit = !query_tokens.is_empty()
                && super::compiler::tokenize_mixed(&format!("{} {}", node.title, node.summary))
                    .intersection(&query_tokens)
                    .next()
                    .is_some();
            if entity_hit || query_hit {
                anchor_ids.push(node.id.clone());
            }
        }
        anchor_ids.sort();

        // Undirected adjacency across eligible nodes for multi-hop cross-chapter traversal
        let mut adj: HashMap<String, Vec<MemoryEdge>> = HashMap::new();
        for edge in snap.edges.values() {
            adj.entry(edge.from_id.clone()).or_default().push(edge.clone());
            adj.entry(edge.to_id.clone()).or_default().push(edge.clone());
        }

        let mut visited: HashSet<String> = anchor_ids.iter().cloned().collect();
        let mut frontier: Vec<String> = anchor_ids.clone();
        let mut collected_edges: BTreeMap<String, MemoryEdge> = BTreeMap::new();

        for _ in 0..max_hops {
            let mut next_frontier = Vec::new();
            for current_id in &frontier {
                if let Some(edges) = adj.get(current_id) {
                    for edge in edges {
                        let neighbor_id = if edge.from_id == *current_id {
                            &edge.to_id
                        } else {
                            &edge.from_id
                        };
                        let Some(neighbor) = snap.nodes.get(neighbor_id) else {
                            continue;
                        };
                        if !is_eligible(neighbor) {
                            continue;
                        }
                        collected_edges.insert(edge.id.clone(), edge.clone());
                        if visited.insert(neighbor_id.clone()) {
                            next_frontier.push(neighbor_id.clone());
                        }
                    }
                }
            }
            if next_frontier.is_empty() {
                break;
            }
            frontier = next_frontier;
        }

        let mut nodes: Vec<MemoryNode> = visited
            .iter()
            .filter_map(|id| snap.nodes.get(id).cloned())
            .collect();
        nodes.sort_by(|a, b| a.story_seq.cmp(&b.story_seq).then_with(|| a.id.cmp(&b.id)));

        let mut world_fact_ids = Vec::new();
        let mut char_belief_ids = Vec::new();
        let mut reader_known_ids = Vec::new();
        let mut author_plan_ids = Vec::new();
        let mut exemption_ids = Vec::new();
        let mut stale_node_ids = Vec::new();

        for n in &nodes {
            if n.kind == NodeKind::AuthorExemption {
                exemption_ids.push(n.id.clone());
            }
            if n.validity == Validity::Stale {
                stale_node_ids.push(n.id.clone());
            }
            match &n.epistemic_layer {
                EpistemicLayer::WorldFact => world_fact_ids.push(n.id.clone()),
                EpistemicLayer::CharBelief(_) => char_belief_ids.push(n.id.clone()),
                EpistemicLayer::ReaderKnown => reader_known_ids.push(n.id.clone()),
                EpistemicLayer::AuthorPlan => author_plan_ids.push(n.id.clone()),
            }
        }

        Ok(EvidenceQueryReport {
            anchor_node_ids: anchor_ids,
            nodes,
            edges: collected_edges.into_values().collect(),
            world_fact_ids,
            char_belief_ids,
            reader_known_ids,
            author_plan_ids,
            exemption_ids,
            stale_node_ids,
        })
    }

    fn record_foreshadowing(&self, update: ForeshadowingUpdate) -> Result<ForeshadowingThread, String> {
        let now = Utc::now().to_rfc3339();
        let mut cache = self.cache.write().map_err(|_| "store lock poisoned".to_owned())?;

        let thread = if let Some(existing_id) = update
            .id
            .as_deref()
            .map(str::trim)
            .filter(|s| !s.is_empty())
        {
            validate_safe_id(existing_id)?;
            if let Some(prev) = cache.foreshadowing.get(existing_id).cloned() {
                let mut next = prev;
                if let Some(kind) = update.kind {
                    next.kind = kind;
                }
                if let Some(cue) = update.cue.as_deref().map(str::trim).filter(|s| !s.is_empty()) {
                    validate_compact_field("cue", cue)?;
                    next.cue = cue.to_owned();
                }
                if !update.entity_ids.is_empty() {
                    next.entity_ids = update
                        .entity_ids
                        .into_iter()
                        .map(|e| e.trim().to_owned())
                        .filter(|e| !e.is_empty())
                        .collect();
                }
                if update.record_echo {
                    next.echo_count = next.echo_count.saturating_add(1);
                    next.last_echo_seq = next.last_echo_seq.max(update.story_seq);
                    if next.status == ForeshadowingStatus::Open && update.status.is_none() {
                        next.status = ForeshadowingStatus::Advanced;
                    }
                }
                if let Some(status) = update.status {
                    next.status = status;
                    if matches!(status, ForeshadowingStatus::PaidOff | ForeshadowingStatus::Dropped)
                    {
                        next.payoff_seq = Some(update.story_seq);
                    }
                }
                if let Some(note) = update
                    .payoff_note
                    .as_deref()
                    .map(str::trim)
                    .filter(|s| !s.is_empty())
                {
                    validate_compact_field("payoff_note", note)?;
                    next.payoff_note = Some(note.to_owned());
                }
                if update.source_ref.is_some() {
                    next.source_ref = update.source_ref;
                }
                next.updated_at = now.clone();
                next
            } else {
                let cue = update
                    .cue
                    .as_deref()
                    .map(str::trim)
                    .filter(|s| !s.is_empty())
                    .ok_or_else(|| "cue is required when planting a new foreshadowing thread".to_owned())?;
                validate_compact_field("cue", cue)?;
                if let Some(note) = update.payoff_note.as_deref().map(str::trim).filter(|s| !s.is_empty()) {
                    validate_compact_field("payoff_note", note)?;
                }
                let status = update.status.unwrap_or(ForeshadowingStatus::Open);
                ForeshadowingThread {
                    id: existing_id.to_owned(),
                    kind: update.kind.unwrap_or(OpenThreadKind::ExplicitPromise),
                    cue: cue.to_owned(),
                    entity_ids: update
                        .entity_ids
                        .into_iter()
                        .map(|e| e.trim().to_owned())
                        .filter(|e| !e.is_empty())
                        .collect(),
                    planted_seq: update.story_seq,
                    last_echo_seq: update.story_seq,
                    echo_count: if update.record_echo { 1 } else { 0 },
                    status,
                    payoff_seq: if matches!(status, ForeshadowingStatus::PaidOff | ForeshadowingStatus::Dropped) {
                        Some(update.story_seq)
                    } else {
                        None
                    },
                    payoff_note: update.payoff_note.map(|s| s.trim().to_owned()).filter(|s| !s.is_empty()),
                    source_ref: update.source_ref,
                    updated_at: now.clone(),
                }
            }
        } else {
            let cue = update
                .cue
                .as_deref()
                .map(str::trim)
                .filter(|s| !s.is_empty())
                .ok_or_else(|| "cue is required when planting a new foreshadowing thread".to_owned())?;
            validate_compact_field("cue", cue)?;
            if let Some(note) = update.payoff_note.as_deref().map(str::trim).filter(|s| !s.is_empty()) {
                validate_compact_field("payoff_note", note)?;
            }
            let status = update.status.unwrap_or(ForeshadowingStatus::Open);
            ForeshadowingThread {
                id: next_id("fsh"),
                kind: update.kind.unwrap_or(OpenThreadKind::ExplicitPromise),
                cue: cue.to_owned(),
                entity_ids: update
                    .entity_ids
                    .into_iter()
                    .map(|e| e.trim().to_owned())
                    .filter(|e| !e.is_empty())
                    .collect(),
                planted_seq: update.story_seq,
                last_echo_seq: update.story_seq,
                echo_count: if update.record_echo { 1 } else { 0 },
                status,
                payoff_seq: if matches!(status, ForeshadowingStatus::PaidOff | ForeshadowingStatus::Dropped) {
                    Some(update.story_seq)
                } else {
                    None
                },
                payoff_note: update.payoff_note.map(|s| s.trim().to_owned()).filter(|s| !s.is_empty()),
                source_ref: update.source_ref,
                updated_at: now.clone(),
            }
        };

        let event = LedgerEvent::UpsertForeshadowing {
            event_id: next_id("ev"),
            timestamp: now,
            event_seq: update.story_seq,
            thread: thread.clone(),
        };
        self.append_ledger_event(&event)?;
        apply_event(&mut cache, &event);
        self.write_snapshot_atomic(&cache)?;
        Ok(thread)
    }

    fn list_foreshadowing(&self, query: ForeshadowingQuery) -> Result<Vec<ForeshadowingThread>, String> {
        let snap = match query.up_to_story_seq {
            Some(seq) => self.snapshot_at(seq)?,
            None => self.snapshot()?,
        };
        let entity_lower = query
            .entity_id
            .as_deref()
            .map(str::trim)
            .filter(|s| !s.is_empty())
            .map(|s| s.to_lowercase());
        let mut list: Vec<ForeshadowingThread> = snap
            .foreshadowing
            .into_values()
            .filter(|f| {
                if query.only_open
                    && !matches!(f.status, ForeshadowingStatus::Open | ForeshadowingStatus::Advanced)
                {
                    return false;
                }
                if let Some(st) = query.status {
                    if f.status != st {
                        return false;
                    }
                }
                if let Some(ref k) = query.kind {
                    if &f.kind != k {
                        return false;
                    }
                }
                if let Some(ref ent) = entity_lower {
                    let hit = f
                        .entity_ids
                        .iter()
                        .any(|e| e.to_lowercase() == *ent)
                        || f.cue.to_lowercase().contains(ent);
                    if !hit {
                        return false;
                    }
                }
                true
            })
            .collect();
        list.sort_by(|a, b| {
            a.planted_seq
                .cmp(&b.planted_seq)
                .then_with(|| a.id.cmp(&b.id))
        });
        Ok(list)
    }

    fn update_character_state(
        &self,
        update: CharacterStateUpdate,
    ) -> Result<CharacterStateUpdateResult, String> {
        let char_id = update.character_id.trim();
        if char_id.is_empty() {
            return Err("character_id is required".to_owned());
        }
        let now = Utc::now().to_rfc3339();
        let mut cache = self.cache.write().map_err(|_| "store lock poisoned".to_owned())?;

        let prev = cache.character_states.get(char_id).cloned();
        let arc_stage = match update.arc_stage.as_deref().map(str::trim).filter(|s| !s.is_empty()) {
            Some(v) => {
                validate_compact_field("arc_stage", v)?;
                v.to_owned()
            }
            None => prev
                .as_ref()
                .map(|p| p.arc_stage.clone())
                .filter(|s| !s.is_empty())
                .ok_or_else(|| "arc_stage is required when initializing character state".to_owned())?,
        };
        let last_irreversible_action = match update
            .last_irreversible_action
            .as_deref()
            .map(str::trim)
            .filter(|s| !s.is_empty())
        {
            Some(v) => {
                validate_compact_field("last_irreversible_action", v)?;
                v.to_owned()
            }
            None => prev
                .as_ref()
                .map(|p| p.last_irreversible_action.clone())
                .unwrap_or_default(),
        };
        let active_goal = match update
            .active_goal
            .as_deref()
            .map(str::trim)
            .filter(|s| !s.is_empty())
        {
            Some(v) => {
                validate_compact_field("active_goal", v)?;
                v.to_owned()
            }
            None => prev
                .as_ref()
                .map(|p| p.active_goal.clone())
                .unwrap_or_default(),
        };
        let current_condition = match update
            .current_condition
            .as_deref()
            .map(str::trim)
            .filter(|s| !s.is_empty())
        {
            Some(v) => {
                validate_compact_field("current_condition", v)?;
                v.to_owned()
            }
            None => prev
                .as_ref()
                .map(|p| p.current_condition.clone())
                .unwrap_or_default(),
        };

        let active_state = CharacterActiveState {
            character_id: char_id.to_owned(),
            story_seq: update.story_seq,
            arc_stage,
            last_irreversible_action,
            active_goal,
            current_condition,
            source_ref: update.source_ref.clone().or_else(|| prev.and_then(|p| p.source_ref)),
            updated_at: now.clone(),
        };

        let cognitive_step = if let Some(step_in) = update.cognitive_step {
            let trigger = step_in.trigger.trim();
            let conclusion = step_in.local_conclusion.trim();
            let psych_shift = step_in.psych_shift.trim();
            if trigger.is_empty() || conclusion.is_empty() {
                return Err("cognitive_step requires non-empty trigger and local_conclusion".to_owned());
            }
            validate_compact_field("cognitive_step.trigger", trigger)?;
            validate_compact_field("cognitive_step.local_conclusion", conclusion)?;
            if !psych_shift.is_empty() {
                validate_compact_field("cognitive_step.psych_shift", psych_shift)?;
            }
            let target_step_id = step_in
                .target_step_id
                .as_deref()
                .map(str::trim)
                .filter(|s| !s.is_empty())
                .map(str::to_owned);
            if let Some(ref tid) = target_step_id {
                let exists = cache
                    .cognitive_steps
                    .iter()
                    .any(|s| s.id == *tid && s.character_id == char_id);
                if !exists {
                    return Err(format!(
                        "cognitive_step.target_step_id '{tid}' not found for character '{char_id}'"
                    ));
                }
            }
            let step_id = match step_in.id.as_deref().map(str::trim).filter(|s| !s.is_empty()) {
                Some(raw) => {
                    validate_safe_id(raw)?;
                    raw.to_owned()
                }
                None => next_id("cog"),
            };
            Some(CognitiveStep {
                id: step_id,
                character_id: char_id.to_owned(),
                story_seq: update.story_seq,
                trigger: trigger.to_owned(),
                local_conclusion: conclusion.to_owned(),
                psych_shift: psych_shift.to_owned(),
                transition: step_in.transition,
                target_step_id,
                source_ref: update.source_ref,
                created_at: now.clone(),
            })
        } else {
            None
        };

        let event = LedgerEvent::UpdateCharacterState {
            event_id: next_id("ev"),
            timestamp: now,
            event_seq: update.story_seq,
            state: active_state.clone(),
            cognitive_step: cognitive_step.clone(),
        };
        self.append_ledger_event(&event)?;
        apply_event(&mut cache, &event);
        self.write_snapshot_atomic(&cache)?;

        Ok(CharacterStateUpdateResult {
            active_state,
            cognitive_step,
        })
    }

    fn character_trajectory(
        &self,
        character_id: &str,
        up_to_story_seq: Option<u64>,
        limit: usize,
    ) -> Result<CharacterTrajectoryReport, String> {
        let char_id = character_id.trim();
        if char_id.is_empty() {
            return Err("character_id is required".to_owned());
        }
        let snap = match up_to_story_seq {
            Some(seq) => self.snapshot_at(seq)?,
            None => self.snapshot()?,
        };
        let effective_seq = up_to_story_seq.unwrap_or_else(|| {
            snap.character_states
                .get(char_id)
                .map(|c| c.story_seq)
                .unwrap_or(0)
        });
        let active_state = snap.character_states.get(char_id).cloned();
        let mut steps: Vec<CognitiveStep> = snap
            .cognitive_steps
            .into_iter()
            .filter(|s| s.character_id == char_id)
            .collect();
        steps.sort_by(|a, b| a.story_seq.cmp(&b.story_seq).then_with(|| a.id.cmp(&b.id)));
        let cap = if limit == 0 { 10 } else { limit.min(50) };
        if steps.len() > cap {
            steps = steps.split_off(steps.len() - cap);
        }
        Ok(CharacterTrajectoryReport {
            character_id: char_id.to_owned(),
            up_to_story_seq: effective_seq,
            active_state,
            cognitive_steps: steps,
        })
    }
}

fn validate_compact_field(field_name: &str, value: &str) -> Result<(), String> {
    let len = value.chars().count();
    if len > MAX_COMPACT_FIELD_CHARS {
        return Err(format!(
            "anti-bloat guard: '{field_name}' is {len} chars (max {MAX_COMPACT_FIELD_CHARS}); keep post-prose memory as concise deltas, not setting prose"
        ));
    }
    Ok(())
}

pub fn sha256_hex(bytes: &[u8]) -> String {
    let mut hasher = Sha256::new();
    hasher.update(bytes);
    hex::encode(hasher.finalize())
}

pub fn next_id(prefix: &str) -> String {
    let ts = Utc::now().timestamp_millis();
    let seq = ID_COUNTER.fetch_add(1, Ordering::Relaxed);
    format!("{prefix}_{ts}_{seq:04}")
}

fn validate_safe_id(id: &str) -> Result<(), String> {
    if id.is_empty()
        || id.len() > 128
        || !id
            .bytes()
            .all(|b| b.is_ascii_alphanumeric() || b == b'_' || b == b'-')
    {
        return Err(format!("invalid identifier: '{id}'"));
    }
    Ok(())
}

fn normalize_path(raw: &str) -> String {
    raw.trim().replace('\\', "/")
}

fn atomic_write(target: &Path, bytes: &[u8]) -> Result<(), String> {
    let parent = target
        .parent()
        .ok_or_else(|| "target path has no parent".to_owned())?;
    fs::create_dir_all(parent).map_err(|e| format!("failed to create dir {:?}: {e}", parent))?;
    let tmp_name = format!(
        ".{}.tmp.{}",
        target
            .file_name()
            .and_then(|s| s.to_str())
            .unwrap_or("file"),
        ID_COUNTER.fetch_add(1, Ordering::Relaxed)
    );
    let tmp_path = parent.join(tmp_name);
    {
        let mut f = fs::File::create(&tmp_path)
            .map_err(|e| format!("failed to create temp file {:?}: {e}", tmp_path))?;
        f.write_all(bytes)
            .map_err(|e| format!("failed to write temp file {:?}: {e}", tmp_path))?;
        f.sync_all()
            .map_err(|e| format!("failed to sync temp file {:?}: {e}", tmp_path))?;
    }
    fs::rename(&tmp_path, target)
        .map_err(|e| format!("failed to rename {:?} -> {:?}: {e}", tmp_path, target))?;
    Ok(())
}

fn has_valid_finalized_prose_ref(refs: &[SourceRef]) -> bool {
    refs.iter().any(|r| {
        let path = r.file_path.trim().to_lowercase();
        let chapter = r.chapter.trim();
        if path.is_empty() || chapter.is_empty() {
            return false;
        }
        let non_prose_markers = [
            "outline",
            "draft",
            "scratch",
            "worldbuilding",
            "bible",
            "notes",
            "plan",
            "大纲",
            "草稿",
            "设定",
        ];
        !non_prose_markers.iter().any(|m| path.contains(m))
    })
}
