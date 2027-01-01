//! Profile-scoped catalog storage, row normalization, and native list merging.

use super::{
    CatalogTombstone, ConversationCatalogRow, ConversationCatalogSnapshot, ConversationMutation, NativeDirectoryEvidence,
    MutateConversationRowRequest, UpsertCatalogRowsRequest,
};
use crate::{services::app_db, session_runtime::types::ProviderId};
use rusqlite::{Connection, TransactionBehavior};
#[path = "conversation_catalog_sqlite.rs"]
mod sqlite;
use chrono::Utc;
use std::{
    collections::{BTreeMap, HashMap, HashSet},
    fs, io,
    path::{Path, PathBuf},
};

static CATALOG_WRITE_LOCK: std::sync::Mutex<()> = std::sync::Mutex::new(());
// Transient ordering only: a native list started before a catalog mutation must not
// resurrect the deleted entry or overwrite a newer explicit rename/archive.
static CATALOG_MUTATION_EPOCHS: std::sync::LazyLock<std::sync::Mutex<HashMap<PathBuf, u64>>> =
    std::sync::LazyLock::new(|| std::sync::Mutex::new(HashMap::new()));

fn advance_epoch(path: &Path) {
    let mut epochs=CATALOG_MUTATION_EPOCHS.lock().unwrap_or_else(|e|e.into_inner());
    let epoch=epochs.entry(path.to_path_buf()).or_default();
    *epoch=epoch.saturating_add(1);
}

fn mutation_epoch(path: &Path) -> u64 {
    *CATALOG_MUTATION_EPOCHS.lock().unwrap_or_else(|e| e.into_inner())
        .get(path).unwrap_or(&0)
}

/// Explicit sidebar/list reads reconcile the existing transcript index into the
/// existing catalog. Live message persistence never repeatedly walks the index.
pub(crate) fn read_reconciled_snapshot(home:&Path,profile:&str)->io::Result<ConversationCatalogSnapshot>{
    let path=resolve_catalog_path(home,profile)?;
    let root=path.parent().ok_or_else(||io::Error::new(io::ErrorKind::InvalidInput,"missing profile path"))?.join("conversations");
    let indexed=crate::services::unified_history::cold_catalog_rows(&root,profile);
    let _guard=CATALOG_WRITE_LOCK.lock().unwrap_or_else(|err|err.into_inner());
    let mut conn=app_db::open_write(profile_dir(&path)?)?;
    let tx=conn.transaction_with_behavior(TransactionBehavior::Immediate).map_err(sqlite::sql)?;
    let (mut snapshot,exists)=load_for_write(&tx,&path,profile)?;
    let old=snapshot.clone();
    let indexed=match indexed{
        Ok(rows)=>rows,
        Err(err)=>{eprintln!("agclio: offline history index unavailable: {:?}",err.kind());tx.commit().map_err(sqlite::sql)?;return Ok(snapshot);}
    };
    let mut keys:HashSet<_>=snapshot.rows.iter().map(catalog_key).collect();
    let mut changed=false;
    for raw in indexed{
        let Ok(row)=normalize_row(raw,false,true)else{continue;};
        if tombstoned(&snapshot.tombstones,&row) || !keys.insert(catalog_key(&row)){continue;}
        snapshot.rows.push(row);changed=true;
    }
    if changed || (!exists && !snapshot.rows.is_empty()){
        sort_and_cap_rows(&mut snapshot.rows);
        snapshot.revision=snapshot.revision.saturating_add(1);
        snapshot.updated_at_ms=Utc::now().timestamp_millis();
        sqlite::save(&tx,exists.then_some(&old),&snapshot)?;
        tx.commit().map_err(sqlite::sql)?;
        advance_epoch(&path);
    } else { tx.commit().map_err(sqlite::sql)?; }
    Ok(snapshot)
}

pub(crate) fn begin_session_list(home: &Path, profile: &str) -> io::Result<u64> {
    read_reconciled_snapshot(home,profile)?;
    Ok(mutation_epoch(&resolve_catalog_path(home, profile)?))
}

pub(crate) fn seed_session_rows(
    home: &Path, profile: &str, rows: Vec<ConversationCatalogRow>, expected_epoch: u64,
    native_times: &HashMap<(ProviderId,String),NativeDirectoryEvidence>,
) -> io::Result<ConversationCatalogSnapshot> {
    let path = resolve_catalog_path(home, profile)?;
    let _disk_guard = CATALOG_WRITE_LOCK.lock().unwrap_or_else(|e| e.into_inner());
    let mut conn=app_db::open_write(profile_dir(&path)?)?;
    let tx=conn.transaction_with_behavior(TransactionBehavior::Immediate).map_err(sqlite::sql)?;
    let (mut snapshot,existing)=load_for_write(&tx,&path,profile)?;
    let old=snapshot.clone();
    if rows.is_empty() || mutation_epoch(&path) != expected_epoch { tx.commit().map_err(sqlite::sql)?; return Ok(snapshot); }
    let mut by_id: BTreeMap<_, _> = snapshot.rows.into_iter().map(|r| (catalog_key(&r), r)).collect();
    let mut changed = false;
    for raw in rows {
        // One malformed provider row cannot lose valid summaries from another.
        let Ok(mut row) = normalize_row(raw, false, true) else { continue; };
        if tombstoned(&snapshot.tombstones,&row){continue;}
        let key = catalog_key(&row);
        let time_evidence=inferred_provider(&row).and_then(|p|native_times.get(&(p,row.id.clone())));
        if let Some(existing) = by_id.get_mut(&key) {
            // A list supplies metadata only. Keep richer snapshot fields and do not
            // infer deletion from an absent entry (native pagination may be partial).
            let before = existing.clone();
            if existing.local_optimistic || row.updated_at_ms > existing.updated_at_ms {
                if !is_default_title(&row.title) { existing.title = row.title; }
                if !row.workspace_uri.is_empty() { existing.workspace_uri = row.workspace_uri; }
                if !row.preview.is_empty() { existing.preview = row.preview; }
                existing.updated_at_ms = existing.updated_at_ms.max(row.updated_at_ms);
                existing.archived = row.archived;
                existing.pinned |= row.pinned;
                existing.local_optimistic = false;
                existing.parent_conversation_id = row.parent_conversation_id.or(existing.parent_conversation_id.take());
                existing.subagent_role = row.subagent_role.or(existing.subagent_role.take());
                existing.hide_from_conversation_list |= row.hide_from_conversation_list;
            }
            // A fenced native directory can repair legacy receipt-clock or
            // seconds-as-ms metadata. Never replace live activity with stale
            // inventory or touch explicit mutation metadata.
            if time_evidence.is_some_and(|evidence|evidence.cold_at_rest) && !existing.local_optimistic {
                // The provider certified this native DB row has no current
                // runtime owner. Repair only the stale display projection.
                existing.is_running=false;
            }
            if !existing.is_running && !existing.local_optimistic {
                if let Some(evidence)=time_evidence {
                    if let Some(created)=evidence.created_at_ms { existing.created_at_ms=created; }
                    if let Some(updated)=evidence.updated_at_ms { existing.updated_at_ms=updated; }
                }
            }
            if let Some(archived)=time_evidence.and_then(|evidence|evidence.archived){
                if !existing.local_optimistic{existing.archived=archived;}
            }
            existing.hide_from_conversation_list |= row.hide_from_conversation_list;
            if *existing != before {
                existing.revision = existing.revision.saturating_add(1);
                changed = true;
            }
        } else {
            if row.title.is_empty() { row.title = DEFAULT_TITLE.to_owned(); }
            row.revision = row.revision.max(1);
            by_id.insert(key, row);
            changed = true;
        }
    }
    snapshot.rows = by_id.into_values().collect();
    sort_and_cap_rows(&mut snapshot.rows);
    if changed {
        snapshot.updated_at_ms = Utc::now().timestamp_millis();
        snapshot.revision = snapshot.revision.saturating_add(1);
        sqlite::save(&tx,existing.then_some(&old),&snapshot)?;
        tx.commit().map_err(sqlite::sql)?;
        advance_epoch(&path);
    } else { tx.commit().map_err(sqlite::sql)?; }
    Ok(snapshot)
}

const DEFAULT_TITLE: &str = "New Chat";
const MAX_CATALOG_ROWS: usize = 2_000;
const MAX_ID_LEN: usize = 256;
const MAX_PREVIEW_CHARS: usize = 160;

pub(crate) fn sync_session_row(
    home_dir: &Path,
    profile: &str,
    row: ConversationCatalogRow,
) -> io::Result<ConversationCatalogSnapshot> {
    let path = resolve_catalog_path(home_dir, profile)?;
    upsert_in_path_with_receipt(
        &path,
        profile,
        UpsertCatalogRowsRequest {
            source: Some("native".to_owned()),
            rows: vec![row],
            acknowledge_ids: Vec::new(),
            updated_at_ms: None,
        },
        true,
    )
}

/// Runtime hot path needs only the deletion receipt, not the whole sidebar.
pub(crate) fn sync_native_receipt(
    home:&Path, profile:&str, row:ConversationCatalogRow,
)->io::Result<bool>{
    let path=resolve_catalog_path(home,profile)?;
    let incoming=normalize_row(row,false,false)?;
    let provider=incoming.provider.ok_or_else(||io::Error::new(io::ErrorKind::InvalidInput,"native receipt missing provider"))?;
    let key=catalog_key(&incoming);
    {
        let _guard=CATALOG_WRITE_LOCK.lock().unwrap_or_else(|e|e.into_inner());
        let mut conn=app_db::open_write(profile_dir(&path)?)?;
        let tx=conn.transaction_with_behavior(TransactionBehavior::Immediate).map_err(sqlite::sql)?;
        if let Some((_updated,revision))=sqlite::metadata(&tx,profile)? {
            if sqlite::point_deleted(&tx,provider,&incoming.id)? {
                tx.commit().map_err(sqlite::sql)?;
                return Ok(true);
            }
            let existing=sqlite::point_row(&tx,&key)?;
            let inserted=existing.is_none();
            let merged=if let Some(existing)=existing {
                let mut merged=merge_row(existing.clone(),incoming.clone(),true);
                // Same fast-path receipt semantics: publication cursor alone is
                // not a visible row change, but an in-flight list must be fenced.
                merged.revision=existing.revision;
                if merged==existing {
                    tx.commit().map_err(sqlite::sql)?;
                    advance_epoch(&path);
                    return Ok(false);
                }
                merged.revision=existing.revision.saturating_add(1);
                merged
            }else{
                let mut row=incoming.clone();
                if row.title.is_empty(){row.title=DEFAULT_TITLE.to_owned();}
                row.revision=row.revision.max(1);
                row
            };
            sqlite::save_point(&tx,profile,revision.saturating_add(1),Utc::now().timestamp_millis(),&merged,inserted,MAX_CATALOG_ROWS)?;
            tx.commit().map_err(sqlite::sql)?;
            advance_epoch(&path);
            return Ok(false);
        }
        // First migration/bootstrap retains the original whole-catalog path.
        // Release both transaction and lock before calling that path.
        tx.commit().map_err(sqlite::sql)?;
    }
    let id=incoming.id.clone();
    let snapshot=sync_session_row(home,profile,incoming)?;
    Ok(snapshot.is_deleted(provider,&id))
}

pub(crate) fn sync_mutate_row(
    home_dir: &Path,
    profile: &str,
    provider: ProviderId,
    id: String,
    mutation: ConversationMutation,
) -> io::Result<()> {
    let path = resolve_catalog_path(home_dir, profile)?;
    let _ = mutate_in_path(
        &path,
        profile,
        MutateConversationRowRequest {
            id,
            provider:Some(provider),
            mutation,
            updated_at_ms: None,
        },
    )?;
    Ok(())
}

pub(super) fn resolve_catalog_path(base: &Path, profile: &str) -> io::Result<PathBuf> {
    if !crate::services::mcp_memory::persistence_scope::shared_profile(profile){return Err(io::Error::new(io::ErrorKind::InvalidInput,"invalid catalog profile"));}
    let dir = base
        .canonicalize()
        .unwrap_or_else(|_| base.to_path_buf())
        .join("agent-data")
        .join("profiles")
        .join(profile);
    fs::create_dir_all(&dir)?;
    Ok(dir.join("conversation_catalog.json"))
}

pub(super) fn sanitize_id(raw: &str) -> io::Result<String> {
    let trimmed = raw.trim();
    if trimmed.is_empty() || trimmed.len() > MAX_ID_LEN || trimmed.chars().any(|c| c.is_control()) {
        return Err(io::Error::new(
            io::ErrorKind::InvalidInput,
            "invalid conversation id",
        ));
    }
    Ok(trimmed.to_owned())
}

fn truncate_chars(s: &str, max_chars: usize) -> String {
    s.chars().take(max_chars).collect()
}

fn normalize_single_line(raw: &str, max_chars: usize) -> String {
    let collapsed = raw.split_whitespace().collect::<Vec<_>>().join(" ");
    truncate_chars(&collapsed, max_chars)
}

fn normalize_opt_str(raw: Option<String>) -> Option<String> {
    raw.map(|s| s.trim().to_owned()).filter(|s| !s.is_empty())
}

fn dedup_engines(
    primary_agent: &str,
    acp_provider: Option<&str>,
    incoming: Vec<String>,
) -> Vec<String> {
    let mut seen = HashSet::new();
    let mut out = Vec::new();
    for raw in incoming {
        let lower = raw.trim().to_ascii_lowercase();
        if !lower.is_empty() && seen.insert(lower.clone()) {
            out.push(lower);
        }
    }
    let canonical_engine = acp_provider
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map(|p| format!("acp:{}", p.to_ascii_lowercase()))
        .or_else(|| {
            let p = primary_agent.trim().to_ascii_lowercase();
            if p.is_empty() { None } else { Some(p) }
        });
    if let Some(eng) = canonical_engine {
        if seen.insert(eng.clone()) {
            out.push(eng);
        }
    }
    out
}

fn inferred_provider(row:&ConversationCatalogRow)->Option<ProviderId>{
    row.provider.or_else(|| if row.acp_provider.as_deref().is_some_and(|p|!p.trim().is_empty()) || row.primary_agent.starts_with("acp:"){Some(ProviderId::Acp)}else{ProviderId::parse(&row.primary_agent)})
}
fn catalog_key(row:&ConversationCatalogRow)->(String,String){
    (inferred_provider(row).map(|p|p.as_str().to_owned()).unwrap_or_else(||format!("legacy:{}",row.primary_agent.to_ascii_lowercase())),row.id.clone())
}
fn tombstoned(tombstones:&[CatalogTombstone],row:&ConversationCatalogRow)->bool{
    inferred_provider(row).is_some_and(|provider|tombstones.iter().any(|entry|entry.provider==provider && entry.id==row.id))
}
fn normalize_row(
    mut row: ConversationCatalogRow,
    source_is_local: bool,
    acknowledged: bool,
) -> io::Result<ConversationCatalogRow> {
    row.id = sanitize_id(&row.id)?;
    row.primary_agent = row.primary_agent.trim().to_ascii_lowercase();
    row.acp_provider = normalize_opt_str(row.acp_provider);
    row.provider=inferred_provider(&row);
    row.workspace_uri = row.workspace_uri.trim().to_owned();
    row.title = row.title.trim().to_owned();
    row.preview = normalize_single_line(&row.preview, MAX_PREVIEW_CHARS);
    row.parent_conversation_id = normalize_opt_str(row.parent_conversation_id);
    row.subagent_role = normalize_opt_str(row.subagent_role);
    row.engines = dedup_engines(
        &row.primary_agent,
        row.acp_provider.as_deref(),
        row.engines,
    );
    row.local_optimistic = if acknowledged {
        false
    } else {
        row.local_optimistic || source_is_local
    };
    Ok(row)
}

fn is_default_title(title: &str) -> bool {
    let t = title.trim();
    t.is_empty() || t.eq_ignore_ascii_case(DEFAULT_TITLE)
}

fn merge_row(existing: ConversationCatalogRow, incoming: ConversationCatalogRow, session_receipt: bool) -> ConversationCatalogRow {
    let mut engines = existing.engines.clone();
    engines.extend(incoming.engines.clone());
    let primary_agent = if !incoming.primary_agent.is_empty() {
        incoming.primary_agent.clone()
    } else {
        existing.primary_agent.clone()
    };
    let acp_provider = incoming.acp_provider.clone().or_else(|| existing.acp_provider.clone());
    let merged_engines = dedup_engines(&primary_agent, acp_provider.as_deref(), engines);

    // Local arriving while native already exists: only let local overlay if timestamp is >= native.
    if !existing.local_optimistic && incoming.local_optimistic && incoming.updated_at_ms < existing.updated_at_ms {
        return existing;
    }

    let promoted_to_native = existing.local_optimistic && !incoming.local_optimistic;
    let incoming_newer_or_equal = incoming.updated_at_ms >= existing.updated_at_ms;

    let created_at_ms = if existing.created_at_ms > 0 {
        existing.created_at_ms
    } else {
        incoming.created_at_ms
    };
    let updated_at_ms = existing.updated_at_ms.max(incoming.updated_at_ms);

    let title = if !is_default_title(&incoming.title) && (incoming_newer_or_equal || is_default_title(&existing.title)) {
        incoming.title
    } else if !existing.title.is_empty() {
        existing.title
    } else {
        DEFAULT_TITLE.to_owned()
    };

    // Only actual Rust session receipts may add organization references. A normal
    // client upsert or a cold provider list cannot clear or claim them.
    let mut organization_project_refs = existing.organization_project_refs;
    if session_receipt {
        for project in incoming.organization_project_refs {
            if !organization_project_refs.contains(&project) {
                organization_project_refs.push(project);
            }
        }
    }
    organization_project_refs.sort();
    let workspace_uri = if !incoming.workspace_uri.is_empty() {
        incoming.workspace_uri
    } else {
        existing.workspace_uri
    };
    let preview = if !incoming.preview.is_empty() {
        incoming.preview
    } else {
        existing.preview
    };
    let is_running = if session_receipt || incoming_newer_or_equal || promoted_to_native {
        incoming.is_running
    } else {
        existing.is_running
    };
    let archived = if incoming_newer_or_equal {
        incoming.archived
    } else if promoted_to_native {
        existing.archived || incoming.archived
    } else {
        existing.archived
    };
    let local_optimistic = if promoted_to_native {
        false
    } else {
        incoming.local_optimistic && existing.local_optimistic
    };

    ConversationCatalogRow {
        id: existing.id,
        provider: existing.provider.or(incoming.provider),
        title,
        primary_agent,
        acp_provider,
        workspace_uri,
        organization_project_refs,
        created_at_ms,
        updated_at_ms,
        is_running,
        archived,
        pinned: existing.pinned || incoming.pinned,
        preview,
        engines: merged_engines,
        local_optimistic,
        revision: existing.revision.saturating_add(1),
        parent_conversation_id: incoming
            .parent_conversation_id
            .or(existing.parent_conversation_id),
        subagent_role: incoming.subagent_role.or(existing.subagent_role),
        hide_from_conversation_list: incoming.hide_from_conversation_list
            || existing.hide_from_conversation_list,
    }
}

fn sort_and_cap_rows(rows: &mut Vec<ConversationCatalogRow>) {
    rows.sort_by(|a, b| {
        b.updated_at_ms
            .cmp(&a.updated_at_ms)
            .then_with(|| b.is_running.cmp(&a.is_running))
            .then_with(|| a.id.cmp(&b.id))
            .then_with(|| catalog_key(a).0.cmp(&catalog_key(b).0))
    });
    if rows.len() > MAX_CATALOG_ROWS {
        rows.truncate(MAX_CATALOG_ROWS);
    }
}

/// Search consumes only a materialized catalog and its deletion receipts.
/// Missing legacy catalogs do not force an all-transcript bootstrap on every page.
pub(crate) fn read_existing_snapshot(home: &Path, profile: &str) -> io::Result<Option<ConversationCatalogSnapshot>> {
    let path = resolve_catalog_path(home, profile)?;
    read_materialized(&path, profile)
}

fn decode_snapshot(bytes: &[u8], profile: &str) -> io::Result<ConversationCatalogSnapshot> {
    let mut snap: ConversationCatalogSnapshot = serde_json::from_slice(bytes)
        .map_err(|e| io::Error::new(io::ErrorKind::InvalidData, e))?;
    if snap.profile.is_empty() {
        snap.profile = profile.to_owned();
    }
    if snap.profile != profile {return Err(io::Error::new(io::ErrorKind::InvalidData,"catalog profile mismatch"));}
    for row in &mut snap.rows {row.provider=inferred_provider(row);}
    snap.rows.retain(|row|!tombstoned(&snap.tombstones,row));
    Ok(snap)
}

fn profile_dir(path:&Path)->io::Result<&Path>{
    path.parent().ok_or_else(||io::Error::new(io::ErrorKind::InvalidInput,"missing profile path"))
}
fn read_legacy(path:&Path,profile:&str)->io::Result<Option<ConversationCatalogSnapshot>>{
    match fs::read(path){
        Ok(bytes)=>decode_snapshot(&bytes,profile).map(Some),
        Err(err) if err.kind()==io::ErrorKind::NotFound=>Ok(None),
        Err(err)=>Err(err),
    }
}
fn read_materialized(path:&Path,profile:&str)->io::Result<Option<ConversationCatalogSnapshot>>{
    if let Some(mut conn)=app_db::open_read(profile_dir(path)?)?{
        let tx=conn.transaction().map_err(sqlite::sql)?;
        let result=sqlite::read(&tx,profile)?;
        tx.commit().map_err(sqlite::sql)?;
        if result.is_some(){return Ok(result);}
    }
    read_legacy(path,profile)
}
fn cold_bootstrap(path:&Path,profile:&str)->io::Result<ConversationCatalogSnapshot>{
    let mut snapshot=ConversationCatalogSnapshot::empty(profile.to_owned());
    let root=profile_dir(path)?.join("conversations");
    snapshot.rows=crate::services::unified_history::cold_catalog_rows(&root,profile)?;
    sort_and_cap_rows(&mut snapshot.rows);
    Ok(snapshot)
}
#[cfg(test)]
pub(super) fn read_snapshot(path:&Path,profile:&str)->io::Result<ConversationCatalogSnapshot>{
    match read_materialized(path,profile)?{Some(saved)=>Ok(saved),None=>cold_bootstrap(path,profile)}
}

// Existing metadata, imported JSON and mutation all use the same IMMEDIATE transaction.
// A committed empty snapshot is never treated as missing.
fn load_for_write(conn:&Connection,path:&Path,profile:&str)->io::Result<(ConversationCatalogSnapshot,bool)>{
    if let Some(saved)=sqlite::read(conn,profile)?{return Ok((saved,true));}
    if let Some(mut legacy)=read_legacy(path,profile)?{
        let rows:BTreeMap<_,_>=legacy.rows.drain(..).map(|row|(catalog_key(&row),row)).collect();
        legacy.rows=rows.into_values().collect();
        sort_and_cap_rows(&mut legacy.rows);
        legacy.tombstones.sort_by(|a,b|a.provider.as_str().cmp(b.provider.as_str()).then_with(||a.id.cmp(&b.id)));
        legacy.tombstones.dedup();
        sqlite::save(conn,None,&legacy)?;
        if sqlite::read(conn,profile)?.as_ref()!=Some(&legacy){
            return Err(io::Error::new(io::ErrorKind::InvalidData,"catalog migration mismatch"));
        }
        return Ok((legacy,true));
    }
    Ok((cold_bootstrap(path,profile)?,false))
}

pub(super) fn upsert_in_path(
    path: &Path, profile: &str, req: UpsertCatalogRowsRequest,
) -> io::Result<ConversationCatalogSnapshot> {
    upsert_in_path_with_receipt(path,profile,req,false)
}

fn upsert_in_path_with_receipt(
    path: &Path,
    profile: &str,
    req: UpsertCatalogRowsRequest,
    session_receipt: bool,
) -> io::Result<ConversationCatalogSnapshot> {
    let _disk_guard=CATALOG_WRITE_LOCK.lock().unwrap_or_else(|e|e.into_inner());
    let mut conn=app_db::open_write(profile_dir(path)?)?;
    let tx=conn.transaction_with_behavior(TransactionBehavior::Immediate).map_err(sqlite::sql)?;
    let (mut snapshot,existing)=load_for_write(&tx,path,profile)?;
    let old=snapshot.clone();
    if session_receipt && req.acknowledge_ids.is_empty() &&
        req.rows.iter().all(|row|tombstoned(&snapshot.tombstones,row)){
        tx.commit().map_err(sqlite::sql)?;
        return Ok(snapshot); // no late native publication can resurrect a deletion
    }
    // Fast path for an unchanged native row. Its publication revision is a
    // session cursor, not a change to persisted sidebar metadata. Keep the
    // native inventory fence, but avoid rebuilding/sorting/writing every row.
    // An absent catalog must still be materialized from the offline index.
    if session_receipt && req.rows.len() == 1 && req.acknowledge_ids.is_empty()
        && existing && snapshot.rows.len() <= MAX_CATALOG_ROWS
    {
        let incoming = normalize_row(req.rows[0].clone(), false, false)?;
        let key = catalog_key(&incoming);
        let mut matches = snapshot.rows.iter().filter(|row| row.id == key.1 && catalog_key(row) == key);
        if let Some(existing) = matches.next() {
            let mut merged = merge_row(existing.clone(), incoming, true);
            merged.revision = existing.revision;
            if merged == *existing && matches.next().is_none() {
                tx.commit().map_err(sqlite::sql)?;
                advance_epoch(path);
                return Ok(snapshot);
            }
        }
    }
    let source_is_local = req
        .source
        .as_deref()
        .map(|s| s.eq_ignore_ascii_case("local"))
        .unwrap_or(false);
    let ack_set: HashSet<String> = req
        .acknowledge_ids
        .into_iter()
        .filter_map(|id| sanitize_id(&id).ok())
        .collect();

    let mut by_id:BTreeMap<(String,String),ConversationCatalogRow>=snapshot.rows.into_iter().map(|r|(catalog_key(&r),r)).collect();
    let incoming_keys:HashSet<(String,String)>=req.rows.iter().filter_map(|raw|sanitize_id(&raw.id).ok().map(|id|{let mut key=catalog_key(raw);key.1=id;key})).collect();
    let ack_is_unique=|id:&str,rows:&BTreeMap<(String,String),ConversationCatalogRow>|rows.keys().chain(incoming_keys.iter()).filter(|k|k.1==id).collect::<HashSet<_>>().len()==1;
    for ack_id in &ack_set {
        if incoming_keys.iter().any(|k|k.1==*ack_id) || !ack_is_unique(ack_id,&by_id){continue;}
        if let Some(row)=by_id.values_mut().find(|row|row.id==*ack_id && row.local_optimistic){row.local_optimistic=false;row.revision=row.revision.saturating_add(1);}
    }
    for raw in req.rows {
        let id=sanitize_id(&raw.id)?;
        let acked=ack_set.contains(&id)&&ack_is_unique(&id,&by_id);
        let mut normalized=normalize_row(raw,source_is_local,acked)?;
        if !session_receipt { normalized.organization_project_refs.clear(); }
        if tombstoned(&snapshot.tombstones,&normalized){continue;}
        let key=catalog_key(&normalized);
        if let Some(existing)=by_id.remove(&key){by_id.insert(key,merge_row(existing,normalized,session_receipt));}
        else{if normalized.title.is_empty(){normalized.title=DEFAULT_TITLE.to_owned();}normalized.revision=normalized.revision.max(1);by_id.insert(key,normalized);}
    }

    let mut rows: Vec<ConversationCatalogRow> = by_id.into_values().collect();
    sort_and_cap_rows(&mut rows);
    snapshot.rows = rows;
    snapshot.updated_at_ms = req
        .updated_at_ms
        .filter(|&ts| ts > 0)
        .unwrap_or_else(|| Utc::now().timestamp_millis());
    snapshot.revision = snapshot.revision.saturating_add(1);

    sqlite::save(&tx,existing.then_some(&old),&snapshot)?;
    tx.commit().map_err(sqlite::sql)?;
    // Re-use the existing native-list fence. A list started before a newer
    // actual session publication must not replace established business time.
    if session_receipt { advance_epoch(path); }
    Ok(snapshot)
}

pub(super) fn mutate_in_path(
    path: &Path,
    profile: &str,
    req: MutateConversationRowRequest,
) -> io::Result<(ConversationCatalogSnapshot, bool, bool)> {
    let id = sanitize_id(&req.id)?;
    let _disk_guard=CATALOG_WRITE_LOCK.lock().unwrap_or_else(|e|e.into_inner());
    advance_epoch(path);
    let mut conn=app_db::open_write(profile_dir(path)?)?;
    let tx=conn.transaction_with_behavior(TransactionBehavior::Immediate).map_err(sqlite::sql)?;
    let (mut snapshot,existing)=load_for_write(&tx,path,profile)?;
    let old=snapshot.clone();
    let now = req
        .updated_at_ms
        .filter(|&ts| ts > 0)
        .unwrap_or_else(|| Utc::now().timestamp_millis());

    let matches = |r:&ConversationCatalogRow|r.id==id && req.provider.is_none_or(|p|inferred_provider(r)==Some(p));
    if snapshot.rows.iter().filter(|r|matches(r)).count()>1 {return Err(io::Error::new(io::ErrorKind::InvalidInput,"ambiguous conversation; select provider"));}
    let mut deleted = false;
    let mut changed = false;

    match req.mutation {
        ConversationMutation::Delete => {
            let provider=req.provider.or_else(||snapshot.rows.iter().find(|row|matches(row)).and_then(inferred_provider));
            let before = snapshot.rows.len();
            snapshot.rows.retain(|r| !matches(r));
            deleted = snapshot.rows.len() < before;
            changed = deleted;
            // Even a native-confirmed delete with no cached row must not
            // reappear on a later native index/SQLite read.
            if let Some(provider)=provider{
                if !snapshot.is_deleted(provider,&id){
                    snapshot.tombstones.push(CatalogTombstone{provider,id:id.clone()});
                    changed=true;
                }
            }
        }
        ConversationMutation::Rename { title } => {
            let clean = title.trim().to_owned();
            if clean.is_empty() {
                return Err(io::Error::new(
                    io::ErrorKind::InvalidInput,
                    "title cannot be blank",
                ));
            }
            let row = snapshot
                .rows
                .iter_mut()
                .find(|r| matches(r))
                .ok_or_else(|| io::Error::new(io::ErrorKind::NotFound, "conversation not found"))?;
            row.title = clean;
            row.updated_at_ms = row.updated_at_ms.max(now);
            row.revision = row.revision.saturating_add(1);
            changed = true;
        }
        ConversationMutation::Archive { archived } => {
            let row = snapshot
                .rows
                .iter_mut()
                .find(|r| matches(r))
                .ok_or_else(|| io::Error::new(io::ErrorKind::NotFound, "conversation not found"))?;
            row.archived = archived;
            row.updated_at_ms = row.updated_at_ms.max(now);
            row.revision = row.revision.saturating_add(1);
            changed = true;
        }
        ConversationMutation::Pin { pinned } => {
            let row = snapshot
                .rows
                .iter_mut()
                .find(|r| matches(r))
                .ok_or_else(|| io::Error::new(io::ErrorKind::NotFound, "conversation not found"))?;
            row.pinned = pinned;
            row.updated_at_ms = row.updated_at_ms.max(now);
            row.revision = row.revision.saturating_add(1);
            changed = true;
        }
        ConversationMutation::SetRunning { is_running } => {
            let row = snapshot
                .rows
                .iter_mut()
                .find(|r| matches(r))
                .ok_or_else(|| io::Error::new(io::ErrorKind::NotFound, "conversation not found"))?;
            row.is_running = is_running;
            row.updated_at_ms = row.updated_at_ms.max(now);
            row.revision = row.revision.saturating_add(1);
            changed = true;
        }
    }

    if changed {
        sort_and_cap_rows(&mut snapshot.rows);
        snapshot.updated_at_ms = now;
        snapshot.revision = snapshot.revision.saturating_add(1);
        snapshot.tombstones.sort_by(|a,b|a.provider.as_str().cmp(b.provider.as_str()).then_with(||a.id.cmp(&b.id)));
        sqlite::save(&tx,existing.then_some(&old),&snapshot)?;
    }
    tx.commit().map_err(sqlite::sql)?;
    Ok((snapshot, deleted, changed))
}
