//! Apply the completed native assistant's explicit memory blocks through the
//! existing shared profile store and the same content receipts as /memory/sync.
use super::{legacy_persistence, persistence_scope, sanitize_memory_namespace, SharedStoreState};
use serde_json::json;
use sha1::{Digest, Sha1};
use std::{collections::HashMap, io, path::Path};

pub(crate) fn explicit_memory_blocks(text: &str) -> Vec<String> {
    legacy_persistence::extract_memory_blocks(text)
}

pub(super) fn fenced_blocks(blocks: &[String]) -> String {
    let mut text = String::new();
    for block in blocks {
        // Preserve model text containing nested code fences.
        let mut longest = 0;
        let mut run = 0;
        for ch in block.chars() {
            if ch == '`' {
                run += 1;
                longest = longest.max(run);
            } else {
                run = 0;
            }
        }
        let fence = "`".repeat((longest + 1).max(3));
        text.push_str(&format!("{fence}agclio-memory\n{block}\n{fence}\n"));
    }
    text
}

/// The original native admission identifies profile and project. Retrying a
/// committed job only reads its existing content receipts; it never overwrites
/// a subsequently edited memory or reapplies an already rejected block.
pub(crate) fn apply_explicit_memory(
    home: &Path, profile: &str, namespace: &str, agent: &str, project: &str, blocks: &[String],
) -> io::Result<(usize, usize)> {
    let state = SharedStoreState {
        home_dir: home.to_owned(),
        memory_namespace: sanitize_memory_namespace(Some(namespace)),
    };
    let mut headers = axum::http::HeaderMap::new();
    headers.insert("x-agclio-persistence-environment",
        format!("shared:{profile}").parse().map_err(io::Error::other)?);
    persistence_scope::with_scope(&state, &headers, |state| legacy_persistence::locked(state, || {
        legacy_persistence::memory_write(state, "sync", &json!({
            "write_only":true,"agent":agent,"project":project,
            "turns":[{"role":"assistant","text":fenced_blocks(blocks)}]
        }))?;
        let mut saved = 0;
        let mut errors = 0;
        let mut seen = std::collections::HashSet::new();
        for block in blocks {
            if block.trim().is_empty() { continue }
            let key = hex::encode(Sha1::digest(block.replace('\r',"").trim().as_bytes()));
            if !seen.insert(key.clone()) { continue }
            let receipt = legacy_persistence::memory_read(state, "applied", &HashMap::from([("key".to_owned(),key)]))?;
            let item = &receipt["applied"];
            match item["action"].as_str() {
                Some("saved" | "updated") if item["found"] == true => saved += 1,
                _ => errors += 1,
            }
        }
        Ok((saved, errors))
    }))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn exact_fences_and_shared_receipts_survive_replay_and_keep_namespaces_separate() {
        let raw = "Example:\n````md\n```agclio-memory\nnot a real block\n```\n````\n\n```agclio-memory\nfile: real.md\nscope: global\n---\nRemember this\n```";
        let blocks=explicit_memory_blocks(raw);
        assert_eq!(blocks.len(),1);
        let home=tempfile::tempdir().unwrap();
        let apply=||apply_explicit_memory(home.path(),"work","dot","codex","",&blocks).unwrap();
        assert_eq!(apply(),(1,0));
        let (before,notes)=super::super::extract_inventory(home.path(),"work","dot").unwrap();
        assert_eq!(notes.len(),1);
        assert_eq!(apply(),(1,0));
        assert_eq!(super::super::extract_inventory(home.path(),"work","dot").unwrap().0,before);
        assert!(super::super::extract_inventory(home.path(),"work","default").unwrap().1.is_empty());
    }
}
