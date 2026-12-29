use super::model::*;
use super::store::{next_id, sha256_hex, MemoryStore};
use chrono::Utc;
use std::collections::{HashMap, HashSet, VecDeque};

pub fn compile_working_memory(
    store: &dyn MemoryStore,
    cue: CompileCue,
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

        if !is_epistemic_allowed(&node.epistemic_layer, &cue) {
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

    let payload_bytes = serde_json::to_vec(&(&included_items, &included_edges))
        .map_err(|e| format!("failed to hash working set payload: {e}"))?;
    let payload_sha256 = sha256_hex(&payload_bytes);
    let estimated_tokens = if used_chars == 0 {
        0
    } else {
        (used_chars / 2).max(1)
    };

    let manifest_id = next_id("mfst");
    let created_at = Utc::now().to_rfc3339();

    let packet = WorkingSetPacket {
        manifest_id: manifest_id.clone(),
        role: cue.role.clone(),
        story_seq: cue.story_seq,
        scene_goal: cue.scene_goal.clone(),
        author_memory_context: String::new(),
        items: included_items,
        edges: included_edges,
        total_chars: used_chars,
        estimated_tokens,
        payload_sha256: payload_sha256.clone(),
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
    };

    store.save_manifest(&manifest)?;

    Ok(CompileResult { packet, manifest: manifest.model_view() })
}

fn is_epistemic_allowed(layer: &EpistemicLayer, cue: &CompileCue) -> bool {
    let role = cue.role.trim().to_lowercase();
    let role_allows = match role.as_str() {
        "editor" | "continuity" | "architect" | "author" | "director" | "planner" => true,
        "reader" | "blind_reader" | "beta_reader" => matches!(layer, EpistemicLayer::ReaderKnown),
        "writer" | "drafter" | "scene_writer" => match layer {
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
    visibility
        .iter()
        .any(|v| v.trim() == "*" || v.trim().eq_ignore_ascii_case(role_trim))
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
