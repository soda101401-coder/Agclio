use super::model::*;
use super::store::{next_id, sha256_hex, MemoryStore};
use chrono::Utc;
use std::collections::{HashMap, HashSet, VecDeque};

pub fn compute_packet_sha256(
    items: &[WorkingSetItem],
    edges: &[WorkingSetEdge],
    author_memory_context: &str,
    post_prose_brief: &PostProseBrief,
) -> Result<String, String> {
    let payload_bytes = if post_prose_brief.is_empty() {
        serde_json::to_vec(&(items, edges, author_memory_context))
    } else {
        serde_json::to_vec(&(items, edges, author_memory_context, post_prose_brief))
    }
    .map_err(|e| format!("failed to hash working set payload: {e}"))?;
    Ok(sha256_hex(&payload_bytes))
}

/// Build a compact, strictly non-bloating, role- and POV-isolated post-prose dynamic brief
/// (open foreshadowing debt, rolling character arc states, and latest bounded cognitive deltas).
pub fn build_post_prose_brief(snap: &MemorySnapshot, cue: &CompileCue) -> PostProseBrief {
    let role_norm = normalize_consumer_role(&cue.role);
    let is_blind_reader = role_norm == "blind_reader";
    let observer_lower = cue
        .observer_character_id
        .as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map(|s| s.to_lowercase());
    let focus_lower: HashSet<String> = cue
        .focus_entities
        .iter()
        .map(|s| s.trim().to_lowercase())
        .filter(|s| !s.is_empty())
        .collect();

    // Determine which character IDs are legally visible for inner arc/cognitive state.
    let char_allowed = |char_id: &str| -> bool {
        let cid_l = char_id.to_lowercase();
        if is_blind_reader {
            // Blind readers only ever see an explicitly designated observer's state; never cross-POV.
            return observer_lower.as_deref() == Some(cid_l.as_str());
        }
        if role_norm == "writer" {
            if let Some(ref obs) = observer_lower {
                return cid_l == *obs;
            }
            return focus_lower.is_empty() || focus_lower.contains(&cid_l);
        }
        // Curator / upstream / author roles see focus characters (or all if focus is empty).
        focus_lower.is_empty()
            || focus_lower.contains(&cid_l)
            || observer_lower.as_deref() == Some(cid_l.as_str())
    };

    let mut open_foreshadowing = Vec::new();
    if !is_blind_reader {
        let mut threads: Vec<&ForeshadowingThread> = snap
            .foreshadowing
            .values()
            .filter(|f| {
                f.planted_seq <= cue.story_seq
                    && matches!(f.status, ForeshadowingStatus::Open | ForeshadowingStatus::Advanced)
                    && (focus_lower.is_empty()
                        || f.entity_ids
                            .iter()
                            .any(|e| focus_lower.contains(&e.to_lowercase()))
                        || observer_lower.as_deref().is_some_and(|obs| {
                            f.entity_ids.iter().any(|e| e.to_lowercase() == obs)
                        }))
            })
            .collect();
        // Prioritize ExplicitPromise / UnpaidConsequence, then oldest un-echoed first.
        threads.sort_by(|a, b| {
            let rank = |k: &OpenThreadKind| match k {
                OpenThreadKind::ExplicitPromise => 0u8,
                OpenThreadKind::UnpaidConsequence => 1u8,
                OpenThreadKind::ReusableDetail => 2u8,
                OpenThreadKind::LooseHook => 3u8,
            };
            rank(&a.kind)
                .cmp(&rank(&b.kind))
                .then_with(|| a.last_echo_seq.cmp(&b.last_echo_seq))
                .then_with(|| a.id.cmp(&b.id))
        });
        open_foreshadowing = threads
            .into_iter()
            .take(MAX_BRIEF_FORESHADOWING)
            .cloned()
            .collect();
    }

    let mut character_states: Vec<CharacterActiveState> = snap
        .character_states
        .values()
        .filter(|c| c.story_seq <= cue.story_seq && char_allowed(&c.character_id))
        .cloned()
        .collect();
    character_states.sort_by(|a, b| a.character_id.cmp(&b.character_id));

    // Group cognitive steps per allowed character and keep ONLY the latest MAX_BRIEF_COGNITIVE_STEPS.
    let mut by_char: HashMap<String, Vec<&CognitiveStep>> = HashMap::new();
    for step in &snap.cognitive_steps {
        if step.story_seq <= cue.story_seq && char_allowed(&step.character_id) {
            by_char
                .entry(step.character_id.clone())
                .or_default()
                .push(step);
        }
    }
    let mut recent_cognitive_steps = Vec::new();
    let mut char_keys: Vec<String> = by_char.keys().cloned().collect();
    char_keys.sort();
    for cid in char_keys {
        if let Some(mut steps) = by_char.remove(&cid) {
            steps.sort_by(|a, b| a.story_seq.cmp(&b.story_seq).then_with(|| a.id.cmp(&b.id)));
            let start = steps.len().saturating_sub(MAX_BRIEF_COGNITIVE_STEPS);
            for s in &steps[start..] {
                recent_cognitive_steps.push((*s).clone());
            }
        }
    }

    PostProseBrief {
        open_foreshadowing,
        character_states,
        recent_cognitive_steps,
    }
}

#[allow(dead_code)]
pub fn compile_working_memory(
    store: &dyn MemoryStore,
    cue: CompileCue,
) -> Result<CompileResult, String> {
    compile_working_memory_with_author(store, cue, String::new())
}

pub fn compile_working_memory_with_author(
    store: &dyn MemoryStore,
    cue: CompileCue,
    raw_author_memory: String,
) -> Result<CompileResult, String> {
    let snap = store.snapshot_at(cue.story_seq)?;
    let budget = if cue.char_budget == 0 {
        4000
    } else {
        cue.char_budget
    };

    let mut manifest_entries: Vec<ManifestEntry> = Vec::new();
    let mut eligible_nodes: HashMap<String, &MemoryNode> = HashMap::new();

    // =========================================================================
    // Stage 1: Hard Gate (FORBIDDEN)
    // - Future story_seq (> cue.story_seq)
    // - Disallowed epistemic_layer for role / observer_character_id
    // - Role visibility allowlist violation
    // - Stale / non-active validity handling
    // =========================================================================
    for node in snap.nodes.values() {
        let char_cost = estimate_node_chars(node);
        match node.validity {
            Validity::Superseded | Validity::Archived => {
                // Historical / closed records are not part of active working memory.
                continue;
            }
            Validity::Stale => {
                manifest_entries.push(ManifestEntry {
                    node_id: node.id.clone(),
                    title: node.title.clone(),
                    kind: node.kind.clone(),
                    tier: AttentionTier::Forbidden,
                    reason: "stale_source_ref".to_owned(),
                    story_seq: node.story_seq,
                    epistemic_layer: node.epistemic_layer.clone(),
                    char_cost,
                });
                continue;
            }
            Validity::Active => {}
        }

        if node.story_seq > cue.story_seq {
            manifest_entries.push(ManifestEntry {
                node_id: node.id.clone(),
                title: node.title.clone(),
                kind: node.kind.clone(),
                tier: AttentionTier::Forbidden,
                reason: format!(
                    "future_story_seq: node_seq={} > cue_seq={}",
                    node.story_seq, cue.story_seq
                ),
                story_seq: node.story_seq,
                epistemic_layer: node.epistemic_layer.clone(),
                char_cost,
            });
            continue;
        }

        if (normalize_consumer_role(&cue.role) == "blind_reader"
            && node.kind == NodeKind::AuthorExemption)
            || !is_epistemic_allowed(&node.epistemic_layer, &cue)
        {
            manifest_entries.push(ManifestEntry {
                node_id: node.id.clone(),
                title: node.title.clone(),
                kind: node.kind.clone(),
                tier: AttentionTier::Forbidden,
                reason: format!(
                    "epistemic_layer_blocked: role='{}' cannot access '{}'",
                    cue.role,
                    node.epistemic_layer.as_wire_str()
                ),
                story_seq: node.story_seq,
                epistemic_layer: node.epistemic_layer.clone(),
                char_cost,
            });
            continue;
        }

        if !is_visibility_allowed(&node.visibility, &cue.role) {
            manifest_entries.push(ManifestEntry {
                node_id: node.id.clone(),
                title: node.title.clone(),
                kind: node.kind.clone(),
                tier: AttentionTier::Forbidden,
                reason: format!("role_visibility_blocked: role='{}'", cue.role),
                story_seq: node.story_seq,
                epistemic_layer: node.epistemic_layer.clone(),
                char_cost,
            });
            continue;
        }

        eligible_nodes.insert(node.id.clone(), node);
    }

    // Build safe adjacency list using ONLY edges whose endpoints are both eligible AND whose own gate passes.
    let mut adj: HashMap<String, Vec<&MemoryEdge>> = HashMap::new();
    let mut eligible_edges: Vec<&MemoryEdge> = Vec::new();
    for edge in snap.edges.values() {
        if edge.validity != Validity::Active
            || edge.story_seq > cue.story_seq
            || !is_epistemic_allowed(&edge.epistemic_layer, &cue)
            || !is_visibility_allowed(&edge.visibility, &cue.role)
        {
            continue;
        }
        if !eligible_nodes.contains_key(&edge.from_id) || !eligible_nodes.contains_key(&edge.to_id) {
            continue;
        }
        eligible_edges.push(edge);
        adj.entry(edge.from_id.clone()).or_default().push(edge);
        adj.entry(edge.to_id.clone()).or_default().push(edge);
    }

    // =========================================================================
    // Stage 2: Exact State + 1-2 Hop Graph Adjacency (PRIMARY / SECONDARY)
    // =========================================================================
    let focus_lower: Vec<String> = cue
        .focus_entities
        .iter()
        .map(|s| s.trim().to_lowercase())
        .filter(|s| !s.is_empty())
        .collect();

    let mut primary_ids: HashSet<String> = HashSet::new();
    for (&ref id, node) in &eligible_nodes {
        if matches_focus(node, &focus_lower) {
            primary_ids.insert(id.clone());
        }
    }

    // Also promote active OpenThreads referencing any focus entity to PRIMARY.
    for (&ref id, node) in &eligible_nodes {
        if node.kind == NodeKind::OpenThread
            && node.entity_ids.iter().any(|e| {
                let el = e.to_lowercase();
                focus_lower.iter().any(|f| f == &el)
            })
        {
            primary_ids.insert(id.clone());
        }
    }

    // BFS 1-2 hops from PRIMARY nodes across structural edges -> SECONDARY.
    let mut secondary_hops: HashMap<String, u8> = HashMap::new();
    let mut queue: VecDeque<(String, u8)> = VecDeque::new();
    let mut sorted_primary: Vec<String> = primary_ids.iter().cloned().collect();
    sorted_primary.sort();
    for pid in &sorted_primary {
        queue.push_back((pid.clone(), 0));
    }

    while let Some((curr_id, depth)) = queue.pop_front() {
        if depth >= 2 {
            continue;
        }
        if let Some(edges) = adj.get(&curr_id) {
            for edge in edges {
                if !is_structural_edge(&edge.kind) {
                    continue;
                }
                let neighbor_id = if edge.from_id == curr_id {
                    &edge.to_id
                } else {
                    &edge.from_id
                };
                if primary_ids.contains(neighbor_id) {
                    continue;
                }
                let next_depth = depth + 1;
                let should_visit = match secondary_hops.get(neighbor_id) {
                    Some(&existing) => next_depth < existing,
                    None => true,
                };
                if should_visit {
                    secondary_hops.insert(neighbor_id.clone(), next_depth);
                    queue.push_back((neighbor_id.clone(), next_depth));
                }
            }
        }
    }

    // =========================================================================
    // Stage 3: Associative Lexical / Chinese-Bigram Recall (BACKGROUND)
    // =========================================================================
    let goal_tokens = tokenize_mixed(&cue.scene_goal);
    let mut background_scored: Vec<(usize, &MemoryNode)> = Vec::new();
    for (id, node) in &eligible_nodes {
        if primary_ids.contains(id) || secondary_hops.contains_key(id) {
            continue;
        }
        let score = lexical_overlap_score(node, &goal_tokens);
        if score > 0 {
            background_scored.push((score, *node));
        }
    }

    // Build deterministic candidate queue: PRIMARY -> SECONDARY (hop 1 then hop 2) -> BACKGROUND (score desc)
    let mut primary_nodes: Vec<&MemoryNode> = primary_ids
        .iter()
        .filter_map(|id| eligible_nodes.get(id).copied())
        .collect();
    primary_nodes.sort_by(|a, b| {
        b.story_seq
            .cmp(&a.story_seq)
            .then_with(|| a.id.cmp(&b.id))
    });

    let mut secondary_nodes: Vec<(u8, &MemoryNode)> = secondary_hops
        .iter()
        .filter_map(|(id, hop)| eligible_nodes.get(id).copied().map(|n| (*hop, n)))
        .collect();
    secondary_nodes.sort_by(|a, b| {
        a.0.cmp(&b.0)
            .then_with(|| b.1.story_seq.cmp(&a.1.story_seq))
            .then_with(|| a.1.id.cmp(&b.1.id))
    });

    background_scored.sort_by(|a, b| {
        b.0.cmp(&a.0)
            .then_with(|| b.1.story_seq.cmp(&a.1.story_seq))
            .then_with(|| a.1.id.cmp(&b.1.id))
    });

    let mut included_items: Vec<WorkingSetItem> = Vec::new();
    let mut included_ids: HashSet<String> = HashSet::new();
    let mut used_chars: usize = 0;

    let mut try_include = |node: &MemoryNode, tier: AttentionTier, reason: String| {
        let cost = estimate_node_chars(node);
        if used_chars + cost <= budget {
            used_chars += cost;
            included_ids.insert(node.id.clone());
            included_items.push(WorkingSetItem {
                node_id: node.id.clone(),
                kind: node.kind.clone(),
                open_thread_kind: node.open_thread_kind.clone(),
                tier,
                title: node.title.clone(),
                summary: node.summary.clone(),
                story_seq: node.story_seq,
                epistemic_layer: node.epistemic_layer.clone(),
                validity: node.validity.clone(),
                source_refs: node.source_refs.clone(),
            });
            manifest_entries.push(ManifestEntry {
                node_id: node.id.clone(),
                title: node.title.clone(),
                kind: node.kind.clone(),
                tier,
                reason,
                story_seq: node.story_seq,
                epistemic_layer: node.epistemic_layer.clone(),
                char_cost: cost,
            });
        } else {
            manifest_entries.push(ManifestEntry {
                node_id: node.id.clone(),
                title: node.title.clone(),
                kind: node.kind.clone(),
                tier: AttentionTier::Suppressed,
                reason: format!("char_budget_exceeded (wanted={tier:?}, cost={cost}, remaining={})", budget.saturating_sub(used_chars)),
                story_seq: node.story_seq,
                epistemic_layer: node.epistemic_layer.clone(),
                char_cost: cost,
            });
        }
    };

    for node in primary_nodes {
        try_include(node, AttentionTier::Primary, "focus_entity_match".to_owned());
    }
    for (hop, node) in secondary_nodes {
        try_include(
            node,
            AttentionTier::Secondary,
            format!("graph_adjacency_{hop}hop"),
        );
    }
    for (score, node) in background_scored {
        try_include(
            node,
            AttentionTier::Background,
            format!("associative_recall_score_{score}"),
        );
    }

    // Collect edges strictly between included nodes.
    let mut included_edges: Vec<WorkingSetEdge> = eligible_edges
        .into_iter()
        .filter(|e| included_ids.contains(&e.from_id) && included_ids.contains(&e.to_id))
        .map(|e| WorkingSetEdge {
            edge_id: e.id.clone(),
            kind: e.kind.clone(),
            from_id: e.from_id.clone(),
            to_id: e.to_id.clone(),
            confirmation: e.confirmation.clone(),
            rationale: e.rationale.clone(),
        })
        .collect();
    included_edges.sort_by(|a, b| a.edge_id.cmp(&b.edge_id));

    manifest_entries.sort_by(|a, b| {
        tier_sort_rank(a.tier)
            .cmp(&tier_sort_rank(b.tier))
            .then_with(|| a.node_id.cmp(&b.node_id))
    });

    let included_count = included_items.len();
    let suppressed_count = manifest_entries
        .iter()
        .filter(|e| e.tier == AttentionTier::Suppressed)
        .count();
    let forbidden_count = manifest_entries
        .iter()
        .filter(|e| e.tier == AttentionTier::Forbidden)
        .count();

    let author_memory_context = if role_allows_author_memory(&cue.role) {
        raw_author_memory.trim().chars().take(1200).collect::<String>()
    } else {
        String::new()
    };
    let post_prose_brief = build_post_prose_brief(&snap, &cue);
    let payload_sha256 = compute_packet_sha256(
        &included_items,
        &included_edges,
        &author_memory_context,
        &post_prose_brief,
    )?;
    let total_with_author =
        used_chars + author_memory_context.chars().count() + post_prose_brief.estimate_chars();
    let estimated_tokens = if total_with_author == 0 {
        0
    } else {
        (total_with_author / 2).max(1)
    };

    let manifest_id = next_id("mfst");
    let created_at = Utc::now().to_rfc3339();
    let story_package_id = cue.story_package_id.clone();

    let packet = WorkingSetPacket {
        manifest_id: manifest_id.clone(),
        role: cue.role.clone(),
        story_seq: cue.story_seq,
        scene_goal: cue.scene_goal.clone(),
        author_memory_context,
        items: included_items,
        edges: included_edges,
        total_chars: used_chars,
        estimated_tokens,
        payload_sha256: payload_sha256.clone(),
        story_package_id: story_package_id.clone(),
        curator_role: None,
        delivery_mode: PacketDeliveryMode::DeterministicFallback,
        post_prose_brief,
    };

    let manifest = ContextManifest {
        manifest_id,
        created_at,
        cue,
        entries: manifest_entries,
        included_count,
        suppressed_count,
        forbidden_count,
        total_chars: used_chars,
        estimated_tokens,
        payload_sha256,
        story_package_id,
        curator_role: None,
    };

    store.save_manifest(&manifest)?;
    store.save_packet(&packet)?;

    Ok(CompileResult { packet, manifest: manifest.model_view() })
}

fn is_epistemic_allowed(layer: &EpistemicLayer, cue: &CompileCue) -> bool {
    let role = cue.role.trim().to_lowercase();
    let role_allows = match role.as_str() {
        "editor"
        | "continuity"
        | "architect"
        | "author"
        | "director"
        | "planner"
        | "novel-upstream-lead"
        | "novel-memory-keeper"
        | "memory-keeper"
        | "memory_keeper" => true,
        "reader" | "blind_reader" | "beta_reader" => matches!(layer, EpistemicLayer::ReaderKnown),
        "writer" | "drafter" | "scene_writer" | "novel-downstream-lead" | "downstream" => match layer {
            EpistemicLayer::WorldFact | EpistemicLayer::ReaderKnown => true,
            EpistemicLayer::CharBelief(char_id) => cue
                .observer_character_id
                .as_deref()
                .is_some_and(|obs| obs.eq_ignore_ascii_case(char_id)),
            EpistemicLayer::AuthorPlan => false,
        },
        _ => matches!(
            layer,
            EpistemicLayer::WorldFact | EpistemicLayer::ReaderKnown
        ),
    };
    if !role_allows {
        return false;
    }
    if let Some(explicit) = cue.allowed_epistemic_layers.as_ref() {
        return explicit.contains(layer);
    }
    true
}

fn is_visibility_allowed(visibility: &[String], role: &str) -> bool {
    if visibility.is_empty() {
        return true;
    }
    let role_trim = role.trim();
    let role_norm = normalize_consumer_role(role_trim);
    visibility.iter().any(|v| {
        let vt = v.trim();
        vt == "*"
            || vt.eq_ignore_ascii_case(role_trim)
            || normalize_consumer_role(vt) == role_norm
    })
}

fn matches_focus(node: &MemoryNode, focus_lower: &[String]) -> bool {
    if focus_lower.is_empty() {
        return false;
    }
    let id_l = node.id.to_lowercase();
    let title_l = node.title.to_lowercase();
    for f in focus_lower {
        if &id_l == f || title_l.contains(f) {
            return true;
        }
        if node.entity_ids.iter().any(|e| e.to_lowercase() == *f) {
            return true;
        }
    }
    false
}

fn is_structural_edge(kind: &EdgeKind) -> bool {
    matches!(
        kind,
        EdgeKind::Causes
            | EdgeKind::Blocks
            | EdgeKind::DependsOn
            | EdgeKind::Contradicts
            | EdgeKind::Reinterprets
            | EdgeKind::Echoes
    )
}

fn estimate_node_chars(node: &MemoryNode) -> usize {
    node.title.chars().count() + node.summary.chars().count() + 24
}

fn tier_sort_rank(tier: AttentionTier) -> u8 {
    match tier {
        AttentionTier::Primary => 0,
        AttentionTier::Secondary => 1,
        AttentionTier::Background => 2,
        AttentionTier::Suppressed => 3,
        AttentionTier::Forbidden => 4,
    }
}

/// Tokenize mixed Chinese/English text into lowercase ASCII words and CJK bigrams.
pub fn tokenize_mixed(text: &str) -> HashSet<String> {
    let mut tokens = HashSet::new();
    let mut ascii_buf = String::new();
    let mut cjk_run: Vec<char> = Vec::new();

    let flush_ascii = |buf: &mut String, out: &mut HashSet<String>| {
        if buf.len() >= 2 {
            out.insert(buf.to_lowercase());
        }
        buf.clear();
    };
    let flush_cjk = |run: &mut Vec<char>, out: &mut HashSet<String>| {
        if run.len() == 1 {
            out.insert(run[0].to_string());
        } else if run.len() >= 2 {
            for win in run.windows(2) {
                let mut bg = String::with_capacity(6);
                bg.push(win[0]);
                bg.push(win[1]);
                out.insert(bg);
            }
        }
        run.clear();
    };

    for ch in text.chars() {
        if ch.is_ascii_alphanumeric() || ch == '_' {
            flush_cjk(&mut cjk_run, &mut tokens);
            ascii_buf.push(ch);
        } else if is_cjk(ch) {
            flush_ascii(&mut ascii_buf, &mut tokens);
            cjk_run.push(ch);
        } else {
            flush_ascii(&mut ascii_buf, &mut tokens);
            flush_cjk(&mut cjk_run, &mut tokens);
        }
    }
    flush_ascii(&mut ascii_buf, &mut tokens);
    flush_cjk(&mut cjk_run, &mut tokens);
    tokens
}

fn is_cjk(ch: char) -> bool {
    matches!(
        ch as u32,
        0x4E00..=0x9FFF | 0x3400..=0x4DBF | 0xF900..=0xFAFF
    )
}

fn lexical_overlap_score(node: &MemoryNode, goal_tokens: &HashSet<String>) -> usize {
    if goal_tokens.is_empty() {
        return 0;
    }
    let mut haystack = String::with_capacity(node.title.len() + node.summary.len() + 32);
    haystack.push_str(&node.title);
    haystack.push(' ');
    haystack.push_str(&node.summary);
    for t in &node.tags {
        haystack.push(' ');
        haystack.push_str(t);
    }
    let node_tokens = tokenize_mixed(&haystack);
    goal_tokens.intersection(&node_tokens).count()
}

/// Blind readers evaluate text strictly from `ReaderKnown` book canon without cross-book author memory.
/// Leads, planners, editors, continuity reviewers, and writers receive cross-book author preferences.
pub fn role_allows_author_memory(role: &str) -> bool {
    !matches!(
        role.trim().to_lowercase().as_str(),
        "reader" | "blind_reader" | "beta_reader"
    )
}

const DEFAULT_POOL_CHAR_BUDGET: usize = 12_000;

/// Phase 1 of two-phase hybrid Attention:
/// Rust deterministically enforces all hard gates (future story_seq, epistemic layer, role visibility,
/// stale nodes) and builds a wide, strictly legal candidate pool for `novel-memory-keeper` to curate.
pub fn prepare_candidate_pool(
    store: &dyn MemoryStore,
    cue: CompileCue,
    pool_char_budget: Option<usize>,
    story_package_id: Option<String>,
    author_memory_context: String,
) -> Result<CandidatePool, String> {
    if let Some(pkg_id) = story_package_id.as_deref() {
        let pkg = store.load_workspace_artifact(pkg_id)?;
        if pkg.kind != WorkspaceArtifactKind::StoryPackage {
            return Err(format!(
                "workspace artifact '{pkg_id}' has kind {:?}, expected StoryPackage",
                pkg.kind
            ));
        }
        if pkg.status != WorkspaceArtifactStatus::AuthorApproved {
            return Err(format!(
                "StoryPackage '{pkg_id}' is {:?}; only AuthorApproved StoryPackages can be bound to working memory",
                pkg.status
            ));
        }
    }
    let snap = store.snapshot_at(cue.story_seq)?;
    let pool_budget = pool_char_budget
        .filter(|&b| b > 0)
        .unwrap_or(DEFAULT_POOL_CHAR_BUDGET);

    let mut forbidden_entries: Vec<ManifestEntry> = Vec::new();
    let mut eligible_nodes: HashMap<String, &MemoryNode> = HashMap::new();

    for node in snap.nodes.values() {
        let char_cost = estimate_node_chars(node);
        match node.validity {
            Validity::Superseded | Validity::Archived => continue,
            Validity::Stale => {
                forbidden_entries.push(ManifestEntry {
                    node_id: node.id.clone(),
                    title: node.title.clone(),
                    kind: node.kind.clone(),
                    tier: AttentionTier::Forbidden,
                    reason: "stale_source_ref".to_owned(),
                    story_seq: node.story_seq,
                    epistemic_layer: node.epistemic_layer.clone(),
                    char_cost,
                });
                continue;
            }
            Validity::Active => {}
        }

        if node.story_seq > cue.story_seq {
            forbidden_entries.push(ManifestEntry {
                node_id: node.id.clone(),
                title: node.title.clone(),
                kind: node.kind.clone(),
                tier: AttentionTier::Forbidden,
                reason: format!(
                    "future_story_seq: node_seq={} > cue_seq={}",
                    node.story_seq, cue.story_seq
                ),
                story_seq: node.story_seq,
                epistemic_layer: node.epistemic_layer.clone(),
                char_cost,
            });
            continue;
        }

        if (normalize_consumer_role(&cue.role) == "blind_reader"
            && node.kind == NodeKind::AuthorExemption)
            || !is_epistemic_allowed(&node.epistemic_layer, &cue)
        {
            forbidden_entries.push(ManifestEntry {
                node_id: node.id.clone(),
                title: node.title.clone(),
                kind: node.kind.clone(),
                tier: AttentionTier::Forbidden,
                reason: format!(
                    "epistemic_layer_blocked: role='{}' cannot access '{}'",
                    cue.role,
                    node.epistemic_layer.as_wire_str()
                ),
                story_seq: node.story_seq,
                epistemic_layer: node.epistemic_layer.clone(),
                char_cost,
            });
            continue;
        }

        if !is_visibility_allowed(&node.visibility, &cue.role) {
            forbidden_entries.push(ManifestEntry {
                node_id: node.id.clone(),
                title: node.title.clone(),
                kind: node.kind.clone(),
                tier: AttentionTier::Forbidden,
                reason: format!("role_visibility_blocked: role='{}'", cue.role),
                story_seq: node.story_seq,
                epistemic_layer: node.epistemic_layer.clone(),
                char_cost,
            });
            continue;
        }

        eligible_nodes.insert(node.id.clone(), node);
    }

    let mut adj: HashMap<String, Vec<&MemoryEdge>> = HashMap::new();
    let mut eligible_edges: Vec<&MemoryEdge> = Vec::new();
    for edge in snap.edges.values() {
        if edge.validity != Validity::Active
            || edge.story_seq > cue.story_seq
            || !is_epistemic_allowed(&edge.epistemic_layer, &cue)
            || !is_visibility_allowed(&edge.visibility, &cue.role)
        {
            continue;
        }
        if !eligible_nodes.contains_key(&edge.from_id) || !eligible_nodes.contains_key(&edge.to_id) {
            continue;
        }
        eligible_edges.push(edge);
        adj.entry(edge.from_id.clone()).or_default().push(edge);
        adj.entry(edge.to_id.clone()).or_default().push(edge);
    }

    let focus_lower: Vec<String> = cue
        .focus_entities
        .iter()
        .map(|s| s.trim().to_lowercase())
        .filter(|s| !s.is_empty())
        .collect();

    let mut primary_ids: HashSet<String> = HashSet::new();
    for (id, node) in &eligible_nodes {
        if matches_focus(node, &focus_lower) {
            primary_ids.insert(id.clone());
        } else if node.kind == NodeKind::OpenThread
            && node.entity_ids.iter().any(|e| {
                let el = e.to_lowercase();
                focus_lower.iter().any(|f| f == &el)
            })
        {
            primary_ids.insert(id.clone());
        }
    }

    let mut secondary_hops: HashMap<String, u8> = HashMap::new();
    let mut queue: VecDeque<(String, u8)> = VecDeque::new();
    let mut sorted_primary: Vec<String> = primary_ids.iter().cloned().collect();
    sorted_primary.sort();
    for pid in &sorted_primary {
        queue.push_back((pid.clone(), 0));
    }
    while let Some((curr_id, depth)) = queue.pop_front() {
        if depth >= 2 {
            continue;
        }
        if let Some(edges) = adj.get(&curr_id) {
            for edge in edges {
                if !is_structural_edge(&edge.kind) {
                    continue;
                }
                let neighbor_id = if edge.from_id == curr_id {
                    &edge.to_id
                } else {
                    &edge.from_id
                };
                if primary_ids.contains(neighbor_id) {
                    continue;
                }
                let next_depth = depth + 1;
                let should_visit = match secondary_hops.get(neighbor_id) {
                    Some(&existing) => next_depth < existing,
                    None => true,
                };
                if should_visit {
                    secondary_hops.insert(neighbor_id.clone(), next_depth);
                    queue.push_back((neighbor_id.clone(), next_depth));
                }
            }
        }
    }

    let goal_tokens = tokenize_mixed(&cue.scene_goal);
    let mut background_scored: Vec<(usize, &MemoryNode)> = Vec::new();
    let mut remaining_nodes: Vec<&MemoryNode> = Vec::new();
    for (id, node) in &eligible_nodes {
        if primary_ids.contains(id) || secondary_hops.contains_key(id) {
            continue;
        }
        let score = lexical_overlap_score(node, &goal_tokens);
        if score > 0 {
            background_scored.push((score, *node));
        } else {
            remaining_nodes.push(*node);
        }
    }

    let mut primary_nodes: Vec<&MemoryNode> = primary_ids
        .iter()
        .filter_map(|id| eligible_nodes.get(id).copied())
        .collect();
    primary_nodes.sort_by(|a, b| b.story_seq.cmp(&a.story_seq).then_with(|| a.id.cmp(&b.id)));

    let mut secondary_nodes: Vec<(u8, &MemoryNode)> = secondary_hops
        .iter()
        .filter_map(|(id, hop)| eligible_nodes.get(id).copied().map(|n| (*hop, n)))
        .collect();
    secondary_nodes.sort_by(|a, b| {
        a.0.cmp(&b.0)
            .then_with(|| b.1.story_seq.cmp(&a.1.story_seq))
            .then_with(|| a.1.id.cmp(&b.1.id))
    });

    background_scored.sort_by(|a, b| {
        b.0.cmp(&a.0)
            .then_with(|| b.1.story_seq.cmp(&a.1.story_seq))
            .then_with(|| a.1.id.cmp(&b.1.id))
    });

    remaining_nodes.sort_by(|a, b| b.story_seq.cmp(&a.story_seq).then_with(|| a.id.cmp(&b.id)));

    let mut candidates: Vec<CandidatePoolItem> = Vec::new();
    let mut included_ids: HashSet<String> = HashSet::new();
    let mut used_chars: usize = 0;

    let mut push_candidate = |node: &MemoryNode, tier: AttentionTier, reason: String| {
        let cost = estimate_node_chars(node);
        if used_chars + cost > pool_budget {
            return;
        }
        used_chars += cost;
        included_ids.insert(node.id.clone());
        candidates.push(CandidatePoolItem {
            node_id: node.id.clone(),
            kind: node.kind.clone(),
            open_thread_kind: node.open_thread_kind.clone(),
            suggested_tier: tier,
            suggested_reason: reason,
            title: node.title.clone(),
            summary: node.summary.clone(),
            entity_ids: node.entity_ids.clone(),
            tags: node.tags.clone(),
            story_seq: node.story_seq,
            epistemic_layer: node.epistemic_layer.clone(),
            validity: node.validity.clone(),
            char_cost: cost,
            source_refs: node.source_refs.clone(),
        });
    };

    for node in primary_nodes {
        push_candidate(node, AttentionTier::Primary, "focus_entity_match".to_owned());
    }
    for (hop, node) in secondary_nodes {
        push_candidate(
            node,
            AttentionTier::Secondary,
            format!("graph_adjacency_{hop}hop"),
        );
    }
    for (score, node) in background_scored {
        push_candidate(
            node,
            AttentionTier::Background,
            format!("associative_recall_score_{score}"),
        );
    }
    for node in remaining_nodes {
        push_candidate(node, AttentionTier::Background, "recent_eligible_context".to_owned());
    }

    let mut pool_edges: Vec<WorkingSetEdge> = eligible_edges
        .into_iter()
        .filter(|e| included_ids.contains(&e.from_id) && included_ids.contains(&e.to_id))
        .map(|e| WorkingSetEdge {
            edge_id: e.id.clone(),
            kind: e.kind.clone(),
            from_id: e.from_id.clone(),
            to_id: e.to_id.clone(),
            confirmation: e.confirmation.clone(),
            rationale: e.rationale.clone(),
        })
        .collect();
    pool_edges.sort_by(|a, b| a.edge_id.cmp(&b.edge_id));

    let safe_author_mem = if role_allows_author_memory(&cue.role) {
        author_memory_context
    } else {
        String::new()
    };

    let forbidden_count = forbidden_entries.len();
    let pool = CandidatePool {
        pool_id: next_id("pool"),
        created_at: Utc::now().to_rfc3339(),
        cue,
        story_package_id,
        author_memory_context: safe_author_mem,
        candidates,
        edges: pool_edges,
        forbidden_entries,
        forbidden_count,
        pool_chars: used_chars,
    };

    store.save_pool(&pool)?;
    Ok(pool.model_view())
}

/// Phase 2 of two-phase hybrid Attention:
/// Validates `novel-memory-keeper`'s semantic selections strictly against the persisted legal
/// CandidatePool (rejecting any unknown/forbidden/future node ID), enforces the target char_budget,
/// and emits a verifiable WorkingSetPacket + ContextManifest.
pub fn finalize_curated_packet(
    store: &dyn MemoryStore,
    req: FinalizePacketRequest,
) -> Result<CompileResult, String> {
    let pool = store.load_pool(&req.pool_id)?;
    let budget = if pool.cue.char_budget == 0 {
        4000
    } else {
        pool.cue.char_budget
    };

    let pool_map: HashMap<&str, &CandidatePoolItem> = pool
        .candidates
        .iter()
        .map(|item| (item.node_id.as_str(), item))
        .collect();

    let mut seen_selected: HashSet<String> = HashSet::new();
    let mut validated_selections: Vec<(&CandidatePoolItem, AttentionTier, String, String)> =
        Vec::new();

    for sel in &req.selections {
        let Some(&cand) = pool_map.get(sel.node_id.as_str()) else {
            return Err(format!(
                "curator attempted to include node '{}' which is not in legal candidate pool '{}'",
                sel.node_id, pool.pool_id
            ));
        };
        if !matches!(
            sel.tier,
            AttentionTier::Primary | AttentionTier::Secondary | AttentionTier::Background
        ) {
            return Err(format!(
                "invalid curated tier {:?} for node '{}'; selections must be PRIMARY, SECONDARY, or BACKGROUND",
                sel.tier, sel.node_id
            ));
        }
        if !seen_selected.insert(sel.node_id.clone()) {
            continue;
        }
        let summary = sel
            .condensed_summary
            .as_deref()
            .map(str::trim)
            .filter(|s| !s.is_empty())
            .map(str::to_owned)
            .unwrap_or_else(|| cand.summary.clone());
        let reason = if sel.reason.trim().is_empty() {
            format!("curated_by_{}", req.curator_role)
        } else {
            sel.reason.trim().to_owned()
        };
        validated_selections.push((cand, sel.tier, reason, summary));
    }

    validated_selections.sort_by(|a, b| {
        tier_sort_rank(a.1)
            .cmp(&tier_sort_rank(b.1))
            .then_with(|| b.0.story_seq.cmp(&a.0.story_seq))
            .then_with(|| a.0.node_id.cmp(&b.0.node_id))
    });

    let suppression_reasons: HashMap<&str, &str> = req
        .suppressions
        .iter()
        .map(|s| (s.node_id.as_str(), s.reason.trim()))
        .collect();

    let mut manifest_entries: Vec<ManifestEntry> = pool.forbidden_entries.clone();
    let mut included_items: Vec<WorkingSetItem> = Vec::new();
    let mut included_ids: HashSet<String> = HashSet::new();
    let mut used_chars: usize = 0;

    for (cand, tier, reason, summary) in validated_selections {
        let cost = cand.title.chars().count() + summary.chars().count() + 24;
        if used_chars + cost <= budget {
            used_chars += cost;
            included_ids.insert(cand.node_id.clone());
            included_items.push(WorkingSetItem {
                node_id: cand.node_id.clone(),
                kind: cand.kind.clone(),
                open_thread_kind: cand.open_thread_kind.clone(),
                tier,
                title: cand.title.clone(),
                summary,
                story_seq: cand.story_seq,
                epistemic_layer: cand.epistemic_layer.clone(),
                validity: cand.validity.clone(),
                source_refs: cand.source_refs.clone(),
            });
            manifest_entries.push(ManifestEntry {
                node_id: cand.node_id.clone(),
                title: cand.title.clone(),
                kind: cand.kind.clone(),
                tier,
                reason,
                story_seq: cand.story_seq,
                epistemic_layer: cand.epistemic_layer.clone(),
                char_cost: cost,
            });
        } else {
            manifest_entries.push(ManifestEntry {
                node_id: cand.node_id.clone(),
                title: cand.title.clone(),
                kind: cand.kind.clone(),
                tier: AttentionTier::Suppressed,
                reason: format!(
                    "char_budget_exceeded (wanted={tier:?}, cost={cost}, remaining={})",
                    budget.saturating_sub(used_chars)
                ),
                story_seq: cand.story_seq,
                epistemic_layer: cand.epistemic_layer.clone(),
                char_cost: cost,
            });
        }
    }

    // Record all unselected pool candidates as Suppressed with explicit curator reason or default.
    for cand in &pool.candidates {
        if seen_selected.contains(&cand.node_id) {
            continue;
        }
        let reason = suppression_reasons
            .get(cand.node_id.as_str())
            .copied()
            .filter(|s| !s.is_empty())
            .unwrap_or("curator_omitted")
            .to_owned();
        manifest_entries.push(ManifestEntry {
            node_id: cand.node_id.clone(),
            title: cand.title.clone(),
            kind: cand.kind.clone(),
            tier: AttentionTier::Suppressed,
            reason,
            story_seq: cand.story_seq,
            epistemic_layer: cand.epistemic_layer.clone(),
            char_cost: cand.char_cost,
        });
    }

    let mut included_edges: Vec<WorkingSetEdge> = pool
        .edges
        .into_iter()
        .filter(|e| included_ids.contains(&e.from_id) && included_ids.contains(&e.to_id))
        .collect();
    included_edges.sort_by(|a, b| a.edge_id.cmp(&b.edge_id));

    manifest_entries.sort_by(|a, b| {
        tier_sort_rank(a.tier)
            .cmp(&tier_sort_rank(b.tier))
            .then_with(|| a.node_id.cmp(&b.node_id))
    });

    let author_memory_context = if role_allows_author_memory(&pool.cue.role) {
        req.author_memory_override
            .as_deref()
            .map(str::trim)
            .map(|s| s.chars().take(1200).collect::<String>())
            .unwrap_or(pool.author_memory_context)
    } else {
        String::new()
    };

    let included_count = included_items.len();
    let suppressed_count = manifest_entries
        .iter()
        .filter(|e| e.tier == AttentionTier::Suppressed)
        .count();
    let forbidden_count = manifest_entries
        .iter()
        .filter(|e| e.tier == AttentionTier::Forbidden)
        .count();

    let snap_for_brief = store.snapshot_at(pool.cue.story_seq)?;
    validate_live_working_set(&snap_for_brief, &included_items, &included_edges,
        &format!("candidate pool '{}'", pool.pool_id))?;
    let post_prose_brief = build_post_prose_brief(&snap_for_brief, &pool.cue);
    let payload_sha256 = compute_packet_sha256(
        &included_items,
        &included_edges,
        &author_memory_context,
        &post_prose_brief,
    )?;
    let total_with_author =
        used_chars + author_memory_context.chars().count() + post_prose_brief.estimate_chars();
    let estimated_tokens = if total_with_author == 0 {
        0
    } else {
        (total_with_author / 2).max(1)
    };

    let manifest_id = next_id("mfst");
    let created_at = Utc::now().to_rfc3339();
    let curator = Some(req.curator_role.clone());

    let packet = WorkingSetPacket {
        manifest_id: manifest_id.clone(),
        role: pool.cue.role.clone(),
        story_seq: pool.cue.story_seq,
        scene_goal: pool.cue.scene_goal.clone(),
        author_memory_context,
        items: included_items,
        edges: included_edges,
        total_chars: used_chars,
        estimated_tokens,
        payload_sha256: payload_sha256.clone(),
        story_package_id: pool.story_package_id.clone(),
        curator_role: curator.clone(),
        delivery_mode: PacketDeliveryMode::CuratedHandoff,
        post_prose_brief,
    };

    let manifest = ContextManifest {
        manifest_id,
        created_at,
        cue: pool.cue,
        entries: manifest_entries,
        included_count,
        suppressed_count,
        forbidden_count,
        total_chars: used_chars,
        estimated_tokens,
        payload_sha256,
        story_package_id: pool.story_package_id,
        curator_role: curator,
    };

    store.save_manifest(&manifest)?;
    store.save_packet(&packet)?;
    Ok(CompileResult {
        packet,
        manifest: manifest.model_view(),
    })
}

/// Historical packets remain immutable; current delivery/finalization must
/// not reuse members whose accepted source evidence has since been invalidated.
fn validate_live_working_set(
    live: &MemorySnapshot,
    items: &[WorkingSetItem],
    edges: &[WorkingSetEdge],
    label: &str,
) -> Result<(), String> {
    for item in items {
        match live.nodes.get(&item.node_id) {
            Some(node) if node.validity == Validity::Active => {}
            Some(node) => return Err(format!("{label} is stale: node '{}' is now {:?}", item.node_id, node.validity)),
            None => return Err(format!("{label} references missing node '{}'", item.node_id)),
        }
    }
    for edge in edges {
        match live.edges.get(&edge.edge_id) {
            Some(current) if current.validity == Validity::Active => {}
            Some(current) => return Err(format!("{label} is stale: edge '{}' is now {:?}", edge.edge_id, current.validity)),
            None => return Err(format!("{label} references missing edge '{}'", edge.edge_id)),
        }
    }
    Ok(())
}

/// Unified working-memory delivery entrypoint for consumers (`writer`, `novel-downstream-lead`,
/// `blind_reader`, etc.):
/// 1. If `cue.manifest_id` is explicitly specified, loads that exact curated packet after
///    enforcing consumer role-lock equality and `payload_sha256` integrity.
/// 2. Otherwise checks if `novel-memory-keeper` already finalized a curated packet for
///    `(normalized_role, story_seq, story_package_id, observer_character_id)` and delivers it.
/// 3. Falls back to deterministic `compile_working_memory_with_author` if no curated packet exists.
fn norm_opt(val: Option<&str>) -> Option<String> {
    val.map(str::trim)
        .filter(|s| !s.is_empty())
        .map(|s| s.to_lowercase())
}

pub fn deliver_working_memory(
    store: &dyn MemoryStore,
    cue: CompileCue,
    author_memory_context: String,
) -> Result<CompileResult, String> {
    let caller_norm = normalize_consumer_role(&cue.role);

    if let Some(mid) = cue
        .manifest_id
        .as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty())
    {
        let packet = store.load_packet(mid)?;
        let manifest = store.load_manifest(mid)?;
        if normalize_consumer_role(&packet.role) != caller_norm {
            return Err(format!(
                "role '{}' is not authorized to load packet '{}' curated for role '{}'",
                cue.role, mid, packet.role
            ));
        }
        if packet.story_seq > cue.story_seq {
            return Err(format!(
                "packet '{mid}' (story_seq={}) cannot be loaded at earlier story_seq={}",
                packet.story_seq, cue.story_seq
            ));
        }
        if norm_opt(manifest.cue.observer_character_id.as_deref())
            != norm_opt(cue.observer_character_id.as_deref())
        {
            return Err(format!(
                "packet '{mid}' POV mismatch: curated for {:?}, requested for {:?}",
                manifest.cue.observer_character_id, cue.observer_character_id
            ));
        }
        let recomputed =
            compute_packet_sha256(&packet.items, &packet.edges, &packet.author_memory_context, &packet.post_prose_brief)?;
        if recomputed != packet.payload_sha256 {
            return Err(format!(
                "working set packet '{mid}' failed payload_sha256 integrity check"
            ));
        }
        let live_snap = store.snapshot_at(cue.story_seq)?;
        validate_live_working_set(&live_snap, &packet.items, &packet.edges,
            &format!("curated packet '{mid}'"))?;
        return Ok(CompileResult {
            packet,
            manifest: manifest.model_view(),
        });
    }

    if let Some(packet) = store.find_curated_packet(
        &cue.role,
        cue.story_seq,
        cue.story_package_id.as_deref(),
        cue.observer_character_id.as_deref(),
    )? {
        let manifest = store.load_manifest(&packet.manifest_id)?;
        let recomputed =
            compute_packet_sha256(&packet.items, &packet.edges, &packet.author_memory_context, &packet.post_prose_brief)?;
        if recomputed != packet.payload_sha256 {
            return Err(format!(
                "curated packet '{}' failed payload_sha256 integrity check",
                packet.manifest_id
            ));
        }
        return Ok(CompileResult {
            packet,
            manifest: manifest.model_view(),
        });
    }

    compile_working_memory_with_author(store, cue, author_memory_context)
}

/// Deterministic Future-Leak & Isolation Canary verifier for any persisted `WorkingSetPacket`.
pub fn verify_packet_isolation(
    store: &dyn MemoryStore,
    manifest_id: &str,
    canary_substrings: &[String],
) -> Result<IsolationAuditReport, String> {
    let manifest = store.load_manifest(manifest_id)?;
    let packet = store.load_packet(manifest_id)?;
    let mut violations = Vec::new();

    let recomputed =
        compute_packet_sha256(&packet.items, &packet.edges, &packet.author_memory_context, &packet.post_prose_brief)?;
    if recomputed != packet.payload_sha256 || recomputed != manifest.payload_sha256 {
        violations.push(format!(
            "payload_sha256 mismatch: recomputed={recomputed}, packet={}, manifest={}",
            packet.payload_sha256, manifest.payload_sha256
        ));
    }

    if !role_allows_author_memory(&manifest.cue.role) && !packet.author_memory_context.trim().is_empty()
    {
        violations.push(format!(
            "author_memory_context leaked into restricted role '{}'",
            manifest.cue.role
        ));
    }

    let canaries: Vec<String> = canary_substrings
        .iter()
        .map(|c| c.trim().to_owned())
        .filter(|c| !c.is_empty())
        .collect();

    for canary in &canaries {
        if packet.author_memory_context.contains(canary.as_str()) {
            violations.push(format!("canary '{canary}' leaked in author_memory_context"));
        }
    }

    for item in &packet.items {
        if item.story_seq > manifest.cue.story_seq {
            violations.push(format!(
                "future leak: node '{}' has story_seq={} > cue.story_seq={}",
                item.node_id, item.story_seq, manifest.cue.story_seq
            ));
        }
        if item.validity != Validity::Active {
            violations.push(format!(
                "inactive node leak: node '{}' has validity={:?}",
                item.node_id, item.validity
            ));
        }
        if !is_epistemic_allowed(&item.epistemic_layer, &manifest.cue) {
            violations.push(format!(
                "epistemic leak: node '{}' has layer '{}' forbidden for role '{}'",
                item.node_id,
                item.epistemic_layer.as_wire_str(),
                manifest.cue.role
            ));
        }
        if normalize_consumer_role(&manifest.cue.role) == "blind_reader"
            && item.kind == NodeKind::AuthorExemption
        {
            violations.push(format!(
                "meta-exemption leak: author_exemption node '{}' exposed to blind_reader",
                item.node_id
            ));
        }
        for canary in &canaries {
            if item.title.contains(canary.as_str()) || item.summary.contains(canary.as_str()) {
                violations.push(format!(
                    "canary '{canary}' leaked in node '{}'",
                    item.node_id
                ));
            }
        }
    }

    // Cross-check live store validity for drift/staleness & audit edges
    if let Ok(live_snap) = store.snapshot_at(manifest.cue.story_seq) {
        for item in &packet.items {
            if let Some(live_node) = live_snap.nodes.get(&item.node_id) {
                if live_node.validity != Validity::Active {
                    violations.push(format!(
                        "live-store drift: node '{}' is now {:?} after packet curation",
                        item.node_id, live_node.validity
                    ));
                }
            }
        }
        for edge in &packet.edges {
            if let Some(live_edge) = live_snap.edges.get(&edge.edge_id) {
                if live_edge.validity != Validity::Active {
                    violations.push(format!("live-store drift: edge '{}' is now {:?} after packet curation",
                        edge.edge_id, live_edge.validity));
                }
                if live_edge.story_seq > manifest.cue.story_seq {
                    violations.push(format!(
                        "future edge leak: edge '{}' has story_seq={} > cue.story_seq={}",
                        edge.edge_id, live_edge.story_seq, manifest.cue.story_seq
                    ));
                }
                if !is_epistemic_allowed(&live_edge.epistemic_layer, &manifest.cue) {
                    violations.push(format!(
                        "epistemic edge leak: edge '{}' has layer '{}' forbidden for role '{}'",
                        edge.edge_id,
                        live_edge.epistemic_layer.as_wire_str(),
                        manifest.cue.role
                    ));
                }
            } else {
                violations.push(format!("live-store drift: edge '{}' is missing after packet curation", edge.edge_id));
            }
            for canary in &canaries {
                if edge.rationale.contains(canary.as_str()) {
                    violations.push(format!(
                        "canary '{canary}' leaked in edge '{}'",
                        edge.edge_id
                    ));
                }
            }
        }
    }

    // Audit PostProseBrief for future leaks, blind_reader foreshadowing leaks, cross-POV leaks, and canaries.
    let role_norm = normalize_consumer_role(&manifest.cue.role);
    let observer_lower = norm_opt(manifest.cue.observer_character_id.as_deref());
    if role_norm == "blind_reader" && !packet.post_prose_brief.open_foreshadowing.is_empty() {
        violations.push("foreshadowing leak: blind_reader packet must not include open_foreshadowing".to_owned());
    }
    for f in &packet.post_prose_brief.open_foreshadowing {
        if f.planted_seq > manifest.cue.story_seq {
            violations.push(format!(
                "future foreshadowing leak: '{}' planted_seq={} > cue.story_seq={}",
                f.id, f.planted_seq, manifest.cue.story_seq
            ));
        }
        for canary in &canaries {
            if f.cue.contains(canary.as_str())
                || f.payoff_note.as_deref().is_some_and(|n| n.contains(canary.as_str()))
            {
                violations.push(format!("canary '{canary}' leaked in foreshadowing '{}'", f.id));
            }
        }
    }
    for c in &packet.post_prose_brief.character_states {
        if c.story_seq > manifest.cue.story_seq {
            violations.push(format!(
                "future character_state leak: '{}' story_seq={} > cue.story_seq={}",
                c.character_id, c.story_seq, manifest.cue.story_seq
            ));
        }
        if matches!(role_norm.as_str(), "writer" | "blind_reader") {
            if let Some(ref obs) = observer_lower {
                if c.character_id.to_lowercase() != *obs {
                    violations.push(format!(
                        "cross-POV character_state leak: '{}' exposed to observer '{obs}'",
                        c.character_id
                    ));
                }
            }
        }
        for canary in &canaries {
            if c.arc_stage.contains(canary.as_str())
                || c.last_irreversible_action.contains(canary.as_str())
                || c.active_goal.contains(canary.as_str())
                || c.current_condition.contains(canary.as_str())
            {
                violations.push(format!(
                    "canary '{canary}' leaked in character_state '{}'",
                    c.character_id
                ));
            }
        }
    }
    for s in &packet.post_prose_brief.recent_cognitive_steps {
        if s.story_seq > manifest.cue.story_seq {
            violations.push(format!(
                "future cognitive_step leak: '{}' story_seq={} > cue.story_seq={}",
                s.id, s.story_seq, manifest.cue.story_seq
            ));
        }
        if matches!(role_norm.as_str(), "writer" | "blind_reader") {
            if let Some(ref obs) = observer_lower {
                if s.character_id.to_lowercase() != *obs {
                    violations.push(format!(
                        "cross-POV cognitive_step leak: '{}' (char '{}') exposed to observer '{obs}'",
                        s.id, s.character_id
                    ));
                }
            }
        }
        for canary in &canaries {
            if s.trigger.contains(canary.as_str())
                || s.local_conclusion.contains(canary.as_str())
                || s.psych_shift.contains(canary.as_str())
            {
                violations.push(format!("canary '{canary}' leaked in cognitive_step '{}'", s.id));
            }
        }
    }

    Ok(IsolationAuditReport {
        manifest_id: manifest.manifest_id,
        role: manifest.cue.role,
        story_seq: manifest.cue.story_seq,
        delivery_mode: packet.delivery_mode,
        passed: violations.is_empty(),
        checked_items: packet.items.len(),
        violations,
    })
}
