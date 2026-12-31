use super::model::*;
use super::projection::project_story_snapshot;
pub use super::projection::apply_event;
use chrono::Utc;
use sha2::{Digest, Sha256};
use std::collections::{HashMap, HashSet};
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

        let mut affected: Vec<String> = Vec::new();
        for node in guard.nodes.values() {
            if node.validity != Validity::Active {
                continue;
            }
            let matched = node.source_refs.iter().any(|sr| {
                if normalize_path(&sr.file_path) != target_norm {
                    return false;
                }
                match new_content_sha256 {
                    Some(new_hash) if !new_hash.trim().is_empty() => {
                        sr.content_sha256.trim() != new_hash.trim()
                    }
                    _ => true,
                }
            });
            if matched {
                affected.push(node.id.clone());
            }
        }
        affected.sort();

        if !affected.is_empty() {
            let event = LedgerEvent::MarkStale {
                event_id: next_id("evt"),
                timestamp: Utc::now().to_rfc3339(),
                file_path: file_path.to_owned(),
                affected_node_ids: affected.clone(),
                reason: reason.to_owned(),
            };
            self.append_ledger_event(&event)?;
            apply_event(&mut guard, &event);
            self.write_snapshot_atomic(&guard)?;
        }

        Ok(MarkStaleResult {
            file_path: file_path.to_owned(),
            affected_node_ids: affected,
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

#[allow(dead_code)]
pub fn build_adjacency(snap: &MemorySnapshot) -> HashMap<String, Vec<MemoryEdge>> {
    let mut adj: HashMap<String, Vec<MemoryEdge>> = HashMap::new();
    for edge in snap.edges.values() {
        if edge.validity != Validity::Active {
            continue;
        }
        adj.entry(edge.from_id.clone())
            .or_default()
            .push(edge.clone());
        adj.entry(edge.to_id.clone())
            .or_default()
            .push(edge.clone());
    }
    adj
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
