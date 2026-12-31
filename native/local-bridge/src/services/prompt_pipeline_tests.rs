use super::*;
use crate::services::storage::ENV_HEADER;
use axum::http::HeaderValue;

fn expand_req(raw_text: &str, provider: Option<&str>, is_first_turn: bool, memory: &[&str]) -> ExpandPromptRequest {
    ExpandPromptRequest {
        profile: None, provider: provider.map(str::to_owned), conversation_id: Some("conv-1".to_owned()),
        raw_text: raw_text.to_owned(), is_first_turn, memory_snippets: memory.iter().map(|s| (*s).to_owned()).collect(),
    }
}

fn ctx(id: &str, title: &str, content: &str, enabled: bool, frequency: ContextFrequency) -> GlobalContextEntry {
    GlobalContextEntry { id: id.to_owned(), title: title.to_owned(), content: content.to_owned(), enabled, frequency, updated_at_ms: 1000, native_only: Some(false) }
}

#[test]
fn legacy_context_delivery_is_unknown_until_explicit_edit() {
    let row: GlobalContextEntry = serde_json::from_value(json!({"id":"old","content":"body"})).unwrap();
    assert_eq!(row.native_only, None);
    let row: GlobalContextEntry = serde_json::from_value(json!({"id":"old","content":"body","native_only":false})).unwrap();
    assert_eq!(row.native_only, Some(false));
}

#[tokio::test]
async fn native_file_context_is_persisted_but_not_injected_into_composer() {
    let dir = tempfile::tempdir().unwrap();
    let svc = PromptPipelineService::new(dir.path().to_owned());
    let mut native = ctx("file", "", "native file only", true, ContextFrequency::EveryTurn);
    native.native_only = Some(true);
    svc.mutate_context("default", ContextMutationRequest::Direct(native)).await.unwrap();
    assert_eq!(svc.list_context("default").await.unwrap()[0].native_only, Some(true));
    assert!(!svc.expand("default", &expand_req("hello", None, true, &[])).await.unwrap().expanded_text.contains("native file only"));
}

#[tokio::test]
async fn composer_native_command_owns_exact_text_before_shortcuts_and_context() {
    let dir = tempfile::tempdir().unwrap();
    let svc = PromptPipelineService::new(dir.path().to_owned());
    svc.mutate_context("default", ContextMutationRequest::Direct(ctx(
        "global", "", "do not prefix a native command", true, ContextFrequency::EveryTurn,
    ))).await.unwrap();
    svc.mutate_slash("default", SlashMutationRequest::Direct(SlashCommandEntry {
        name: "review".to_owned(), description: "Review patch".to_owned(),
        template: "Inspect carefully: $ARGUMENTS".to_owned(), builtin: false, provider_scope: None,
        plugin_id: String::new(), skill: String::new(),
    })).await.unwrap();
    let raw = "  /review  line one\nline two  ";
    let prepare = |text, name| prepare_composer_text(Some(dir.path()), "default", "acp", text, true, name, &[]);
    assert_eq!(prepare(raw, Some("review")).await.unwrap().text, raw);
    let ordinary = prepare(raw, None).await.unwrap().text;
    assert!(ordinary.contains("do not prefix a native command"));
    assert!(ordinary.contains("Inspect carefully: line one\nline two"));
    assert_ne!(ordinary, raw);
    assert!(prepare(raw, Some("different")).await.is_err());
    assert!(prepare("/home/work file", Some("home")).await.is_err());
}

#[test]
fn prune_only_stock_retired_automation_command() {
    let stock = |template: &str| SlashCommandEntry {
        name: "automation".to_owned(),
        description: "old builtin".to_owned(),
        template: template.to_owned(),
        builtin: true,
        provider_scope: None,
        plugin_id: String::new(),
        skill: String::new(),
    };
    let mut custom = stock(AUTOMATION);
    custom.template.push_str(" Custom instructions.");
    let mut scoped = stock(LEGACY_AUTOMATION);
    scoped.provider_scope = Some("codex".to_owned());
    let mut with_skill = stock(AUTOMATION);
    with_skill.skill = "/skills/phone/SKILL.md".to_owned();
    let mut commands = vec![
        stock(LEGACY_AUTOMATION),
        stock(PREVIOUS_AUTOMATION),
        stock(PREVIOUS_AUTOMATION_V2),
        stock(PREVIOUS_AUTOMATION_V3),
        stock(AUTOMATION),
        custom.clone(),
        scoped.clone(),
        with_skill.clone(),
    ];
    prune_retired_builtin_automation(&mut commands);
    assert_eq!(commands, vec![custom, scoped, with_skill]);
}

#[tokio::test]
async fn slash_expansion_replaces_arguments_and_respects_provider_scope() {
    let dir = tempfile::tempdir().unwrap();
    let svc = PromptPipelineService::new(dir.path().to_path_buf());

    assert!(builtin_slash_commands().is_empty());
    let not_builtin = svc.expand("default", &expand_req("/automation open wifi settings", Some("codex"), false, &[])).await.unwrap();
    assert_eq!(not_builtin.matched_slash, None);
    assert_eq!(not_builtin.expanded_text, "/automation open wifi settings");

    svc.mutate_slash("default", SlashMutationRequest::Direct(SlashCommandEntry {
        name: "fix".to_owned(), description: "Fix issue".to_owned(),
        template: "Fix cleanly: $ARGUMENTS".to_owned(), builtin: false, provider_scope: None,
        plugin_id: String::new(), skill: String::new(),
    })).await.unwrap();
    let global = svc.expand("default", &expand_req("/fix crash on startup", Some("codex"), false, &[])).await.unwrap();
    assert_eq!(global.matched_slash.as_deref(), Some("fix"));
    assert!(global.expanded_text.contains("Fix cleanly: crash on startup"));
    assert!(!global.expanded_text.contains("$ARGUMENTS"));

    svc.mutate_slash("default", SlashMutationRequest::Direct(SlashCommandEntry {
        name: "review".to_owned(), description: "Review patch".to_owned(),
        template: "Inspect carefully: {{args}}".to_owned(), builtin: false, provider_scope: Some("claude".to_owned()),
        plugin_id: String::new(), skill: String::new(),
    })).await.unwrap();

    let matched = svc.expand("default", &expand_req("/review src/main.rs", Some("claude"), false, &[])).await.unwrap();
    assert_eq!(matched.matched_slash.as_deref(), Some("review"));
    assert!(matched.expanded_text.contains("Inspect carefully: src/main.rs"));
    assert!(!matched.expanded_text.contains("{{args}}"));

    let wrong = svc.expand("default", &expand_req("/review src/main.rs", Some("codex"), false, &[])).await.unwrap();
    assert_eq!(wrong.matched_slash, None);
    assert_eq!(wrong.expanded_text, "/review src/main.rs");
}

#[tokio::test]
async fn context_frequency_filters_first_vs_subsequent_turns_and_merges_memory() {
    let dir = tempfile::tempdir().unwrap();
    let svc = PromptPipelineService::new(dir.path().to_path_buf());

    svc.mutate_context("default", ContextMutationRequest::Replace {
        entries: vec![
            ctx("ctx-first", "Intro", "Only on first turn", true, ContextFrequency::FirstTurn),
            ctx("ctx-every", "Rule", "Always concise", true, ContextFrequency::EveryTurn),
            ctx("ctx-manual", "Manual", "Do not auto inject", true, ContextFrequency::Manual),
            ctx("ctx-disabled", "Off", "Disabled content", false, ContextFrequency::EveryTurn),
        ],
    }).await.unwrap();

    let first = svc.expand("default", &expand_req("hello", None, true, &["User prefers Rust", "  "])).await.unwrap();
    assert_eq!(first.injected_context_ids, vec!["ctx-first", "ctx-every"]);
    assert!(first.expanded_text.contains("Only on first turn"));
    assert!(first.expanded_text.contains("Always concise"));
    assert!(first.expanded_text.contains("User prefers Rust"));
    assert!(!first.expanded_text.contains("Do not auto inject"));
    assert!(!first.expanded_text.contains("Disabled content"));

    let next = svc.expand("default", &expand_req("follow up", None, false, &[])).await.unwrap();
    assert_eq!(next.injected_context_ids, vec!["ctx-every"]);
    assert!(!next.expanded_text.contains("Only on first turn"));
    assert!(next.expanded_text.contains("Always concise"));
    assert!(next.expanded_text.ends_with("follow up"));
}

#[tokio::test]
async fn profile_isolation_persists_separately_and_rejects_invalid_profiles() {
    let dir = tempfile::tempdir().unwrap();
    let svc = PromptPipelineService::new(dir.path().to_path_buf());

    svc.mutate_context("work", ContextMutationRequest::Direct(
        ctx("w1", "Work", "Work guidelines", true, ContextFrequency::EveryTurn),
    )).await.unwrap();
    svc.mutate_context("personal", ContextMutationRequest::Direct(
        ctx("p1", "Personal", "Personal notes", true, ContextFrequency::EveryTurn),
    )).await.unwrap();

    assert!(dir.path().join(".agclio/prompts/work.json").is_file());
    assert!(dir.path().join(".agclio/prompts/personal.json").is_file());
    assert_eq!(svc.list_context("work").await.unwrap()[0].id, "w1");
    assert_eq!(svc.list_context("personal").await.unwrap()[0].id, "p1");

    let mut headers = HeaderMap::new();
    headers.insert(ENV_HEADER, HeaderValue::from_static("shared:work"));
    assert_eq!(resolve_request_profile(&headers, None).unwrap(), "work");
    assert!(svc.list_context("../escape").await.is_err());
    assert!(svc.list_context("").await.is_err());
}

#[tokio::test]
async fn slash_catalog_owns_plugin_metadata_and_commits_renames_atomically() {
    let dir = tempfile::tempdir().unwrap();
    let svc = PromptPipelineService::new(dir.path().to_path_buf());
    let mutation = |payload| serde_json::from_value::<SlashMutationRequest>(payload).unwrap();
    let original = json!({"name":"deploy","description":"Preview","template":"",
        "plugin_id":"dev@local","skill":"/skills/deploy/SKILL.md"});
    let occupied = json!({"name":"review","template":"Review the changes"});

    svc.mutate_slash("work", mutation(json!({"save_command":original}))).await.unwrap();
    svc.mutate_slash("work", mutation(json!({"save_command":occupied}))).await.unwrap();
    let mut renamed = original.clone();
    renamed["name"] = json!("review");
    assert!(svc.mutate_slash("work", mutation(json!({
        "save_command":renamed, "previous_name":"deploy"
    }))).await.is_err());
    assert!(svc.list_slash("work").await.unwrap().iter().any(|entry| entry.name == "deploy"));

    renamed["name"] = json!("ship");
    let commands = svc.mutate_slash("work", mutation(json!({
        "save_command":renamed, "previous_name":"deploy"
    }))).await.unwrap();
    assert!(commands.iter().all(|entry| entry.name != "deploy"));
    let reopened = PromptPipelineService::new(dir.path().to_path_buf());
    let actual = reopened.list_slash("work").await.unwrap();
    let serialized = serde_json::to_value(actual.iter().find(|entry| entry.name == "ship").unwrap()).unwrap();
    assert_eq!(serialized["plugin_id"], "dev@local");
    assert_eq!(serialized["skill"], "/skills/deploy/SKILL.md");
    assert!(reopened.list_slash("default").await.unwrap().iter().all(|entry| entry.name != "ship"));
}

#[tokio::test]
async fn slash_legacy_import_preserves_intentional_deletions_and_native_records() {
    let dir = tempfile::tempdir().unwrap();
    let svc = PromptPipelineService::new(dir.path().to_path_buf());
    let mutation = |payload| serde_json::from_value::<SlashMutationRequest>(payload).unwrap();
    let backup = json!([
        {"name":"automation","template":AUTOMATION,"builtin":true},
        {"name":"retained","template":"legacy"}
    ]);
    svc.mutate_slash("work", mutation(json!({"import_legacy":backup}))).await.unwrap();
    assert_eq!(svc.list_slash("work").await.unwrap().iter().map(|c| c.name.as_str()).collect::<Vec<_>>(),
        vec!["retained"]);
    svc.mutate_slash("work", mutation(json!({"delete_command":{"name":"retained"}}))).await.unwrap();
    svc.mutate_slash("work", mutation(json!({"import_legacy":backup}))).await.unwrap();
    assert!(svc.list_slash("work").await.unwrap().is_empty());

    svc.mutate_slash("main", mutation(json!({"commands":[
        {"name":"existing","template":"native","description":"Reference"},
        {"name":"scoped","template":"another profile tool","provider_scope":"codex"}
    ]}))).await.unwrap();
    svc.mutate_slash("main", mutation(json!({"import_legacy":[
        {"name":"existing","template":"native","description":"Reference","plugin_id":"local"},
        {"name":"removed","template":"stale"}
    ]}))).await.unwrap();
    let commands = svc.mutate_slash("main", mutation(json!({"restore_defaults":true}))).await.unwrap();
    assert!(commands.iter().all(|entry| entry.name != "automation"));
    assert!(commands.iter().any(|entry| entry.name == "scoped"));
    assert!(commands.iter().all(|entry| entry.name != "removed"));
    let entry = commands.iter().find(|entry| entry.name == "existing").unwrap();
    assert_eq!(serde_json::to_value(entry).unwrap()["plugin_id"], "local");
}

#[tokio::test]
async fn composer_expands_mid_sentence_commands_outside_hidden_blocks_and_binds_codex_and_agy() {
    let dir = tempfile::tempdir().unwrap();
    let svc = PromptPipelineService::new(dir.path().to_path_buf());
    let mutation = |payload| serde_json::from_value::<SlashMutationRequest>(payload).unwrap();
    svc.mutate_slash("default", mutation(json!({"commands": [
        {"name": "fix", "template": "Fix this bug: $ARGUMENTS"},
        {"name": "review", "template": "Review carefully."},
        {"name": "codexbind", "template": "Run task", "plugin_id": "greet@market", "skill": "/one/SKILL.md"},
        {"name": "codexbad", "template": "Run task", "plugin_id": "legacy"},
        {"name": "mine", "template": "focus on $ARGUMENTS", "skill": "deploy"}
    ]}))).await.unwrap();

    // Hidden context + attachment blocks must not block visible slash expansion.
    let wrapped = "<antigem-expansion command=\"\">\nctx\n</antigem-expansion>\nplease /fix login crash\n\n<antigem-expansion command=\"\">\n<attached-files>a.txt</attached-files>\n</antigem-expansion>";
    let prepared = prepare_composer_text(Some(dir.path()), "default", "claude", wrapped, false, None, &[]).await.unwrap();
    assert!(!prepared.agy_native_slash);
    assert!(prepared.text.contains("<antigem-expansion command=\"/fix login crash\">\nFix this bug: login crash\n</antigem-expansion>"));
    assert!(prepared.text.contains("<attached-files>a.txt</attached-files>"));

    // Re-running prepare_composer_text on already-expanded output is idempotent.
    let again = prepare_composer_text(Some(dir.path()), "default", "claude", &prepared.text, false, None, &[]).await.unwrap();
    assert_eq!(again.text, prepared.text);

    // Codex plugin + skill binding expands into structured markdown links.
    let codex = prepare_composer_text(Some(dir.path()), "default", "codex", "/codexbind", false, None, &[]).await.unwrap();
    assert!(codex.text.contains("[$greet](plugin://greet@market)"));
    assert!(codex.text.contains("[$skill](skill:///one/SKILL.md)"));
    assert!(codex.text.contains("Run task"));

    // Legacy Codex plugin ID is rejected explicitly.
    assert!(prepare_composer_text(Some(dir.path()), "default", "codex", "/codexbad", false, None, &[]).await.is_err());

    // AGY skill-bound leading command promotes to a raw native slash command.
    let agy = prepare_composer_text(
        Some(dir.path()), "default", "agy", "/mine workspace", false, None, &["/deploy".to_owned()]
    ).await.unwrap();
    assert!(agy.agy_native_slash);
    assert_eq!(agy.text, "/deploy focus on workspace");

    // Advertised native command owns its arguments even when a custom command shares the name.
    let native_keep = prepare_composer_text(
        Some(dir.path()), "default", "claude", "/fix keep args", false, None, &["/fix".to_owned()]
    ).await.unwrap();
    assert_eq!(native_keep.text, "/fix keep args");
}

#[tokio::test]
async fn local_composer_renders_one_catalog_and_preserves_host_offline_and_pending() {
    let dir = tempfile::tempdir().unwrap();
    let svc = PromptPipelineService::new(dir.path().to_owned());
    for row in [
        ctx("first", "", "FIRST_MARKER", true, ContextFrequency::FirstTurn),
        ctx("every", "", "EVERY_MARKER", true, ContextFrequency::EveryTurn),
        ctx("manual", "", "MANUAL_MARKER", true, ContextFrequency::Manual),
    ] {
        svc.mutate_context("default", ContextMutationRequest::Direct(row)).await.unwrap();
    }
    // Reproduce the former live path: Kotlin prefixed the same persisted user block,
    // then Rust prefixed it again. The new intent sends raw text instead.
    let previous = prepare_composer_text(Some(dir.path()),"default","codex",
        "<antigem-expansion>EVERY_MARKER</antigem-expansion>
hello",false,None,&[]).await.unwrap().text;
    assert_eq!(previous.matches("EVERY_MARKER").count(), 2);
    let mut legacy = ctx("legacy", "", "NATIVE_MARKER", true, ContextFrequency::EveryTurn);
    legacy.native_only = None;
    svc.mutate_context("default", ContextMutationRequest::Direct(legacy.clone())).await.unwrap();
    legacy.native_only = Some(true);
    let intent: ComposerContextDelivery = serde_json::from_value(json!({
        "profile":"default","sendFirst":true,"replaceFirst":true,
        "hostBefore":"HOST_MARKER","hostAfter":["MEMORY_WRITE_MARKER"],
        "legacyNativeOnly":[legacy],
        "pending":[{"id":"every","entry":ctx("every","","PENDING_MARKER",true,ContextFrequency::EveryTurn)}]
    })).unwrap();
    let prepared = prepare_composer_with_context(Some(dir.path()), "default", "codex", "hello", false, None, &[], Some(&intent)).await.unwrap().text;
    for marker in ["HOST_MARKER","FIRST_MARKER","MEMORY_WRITE_MARKER","PENDING_MARKER","hello"] { assert_eq!(prepared.matches(marker).count(),1); }
    for marker in ["EVERY_MARKER","MANUAL_MARKER","NATIVE_MARKER"] { assert!(!prepared.contains(marker)); }
    assert!(svc.list_context("default").await.unwrap().iter().any(|row|row.content=="EVERY_MARKER"));
    let frozen: ComposerContextDelivery = serde_json::from_value(json!({
        "profile":"default","catalog":[ctx("every","","FROZEN_MARKER",true,ContextFrequency::EveryTurn)]
    })).unwrap();
    let queued = prepare_composer_with_context(Some(dir.path()),"default","codex","hello",false,None,&[],Some(&frozen)).await.unwrap().text;
    assert_eq!(queued.matches("FROZEN_MARKER").count(),1);
    assert!(!queued.contains("EVERY_MARKER"));
    let clear: ComposerContextDelivery = serde_json::from_value(json!({
        "profile":"default","sendFirst":true,"clearFirst":true,"pending":[{"id":"legacy","entry":null}]
    })).unwrap();
    let cleared = prepare_composer_with_context(Some(dir.path()),"default","acp","hello",false,None,&[],Some(&clear)).await.unwrap().text;
    assert!(cleared.contains("app context cleared"));
    assert!(!cleared.contains("FIRST_MARKER"));
    assert_eq!(cleared.matches("EVERY_MARKER").count(),1);
    let native = prepare_composer_with_context(Some(dir.path()),"default","acp","/compact",false,Some("compact"),&[],Some(&intent)).await.unwrap().text;
    assert_eq!(native,"/compact");
    let unrelated = prepare_composer_with_context(Some(dir.path()),"other","codex","hello",true,None,&[],Some(&intent)).await.unwrap().text;
    assert_eq!(unrelated,"hello");
}

#[tokio::test]
async fn scoped_remote_composer_has_one_renderer_and_preserves_slash_and_voice_input() {
    let dir = tempfile::tempdir().unwrap();
    let svc = PromptPipelineService::new(dir.path().to_owned());
    for row in [
        ctx("first", "", "REMOTE_FIRST", true, ContextFrequency::FirstTurn),
        ctx("every", "", "REMOTE_EVERY", true, ContextFrequency::EveryTurn),
        ctx("manual", "", "REMOTE_MANUAL", true, ContextFrequency::Manual),
    ] {
        svc.mutate_context("default", ContextMutationRequest::Direct(row)).await.unwrap();
    }
    svc.mutate_slash("default", SlashMutationRequest::Direct(SlashCommandEntry {
        name: "review".to_owned(), description: String::new(),
        template: "Review $ARGUMENTS".to_owned(), builtin: false, provider_scope: None,
        plugin_id: String::new(), skill: String::new(),
    })).await.unwrap();
    let native: ComposerContextDelivery = serde_json::from_value(json!({
        "profile":"default","renderMode":"native","sendFirst":true
    })).unwrap();
    let native_text = prepare_composer_with_context(Some(dir.path()), "default", "codex", "hello", true, None, &[], Some(&native)).await.unwrap().text;
    assert_eq!(native_text.matches("REMOTE_FIRST").count(), 1);
    assert_eq!(native_text.matches("REMOTE_EVERY").count(), 1);
    assert!(!native_text.contains("REMOTE_MANUAL"));
    let next: ComposerContextDelivery = serde_json::from_value(json!({
        "profile":"default","renderMode":"native","sendFirst":false
    })).unwrap();
    let next_text = prepare_composer_with_context(Some(dir.path()), "default", "codex", "next", false, None, &[], Some(&next)).await.unwrap().text;
    assert!(!next_text.contains("REMOTE_FIRST"));
    assert_eq!(next_text.matches("REMOTE_EVERY").count(), 1);

    let previously_rendered = format!("{}\n/review this", expansion_block("", "## User instructions\nREMOTE_FIRST\nREMOTE_EVERY"));
    // Old client without the new render-mode field sends already-rendered text.
    // The compatibility catalog field must also work on a bridge that ignores renderMode.
    for mode in [json!("already_rendered"), serde_json::Value::Null] {
        let mut wire = json!({"profile":"default","catalog":[]});
        if !mode.is_null() { wire["renderMode"] = mode; }
        let intent: ComposerContextDelivery = serde_json::from_value(wire).unwrap();
        for first in [true, false] {
            let prepared = prepare_composer_with_context(Some(dir.path()), "default", "codex", &previously_rendered, first, None, &[], Some(&intent)).await.unwrap().text;
            assert_eq!(prepared.matches("REMOTE_FIRST").count(), 1);
            assert_eq!(prepared.matches("REMOTE_EVERY").count(), 1);
            assert!(prepared.contains("Review this"));
            assert!(!prepared.contains("REMOTE_MANUAL"));
        }
    }
    let unmarked = prepare_composer_text(Some(dir.path()), "default", "codex", &previously_rendered, true, None, &[]).await.unwrap().text;
    // No text matching: legacy unmarked input remains under the old renderer.
    assert_eq!(unmarked.matches("REMOTE_EVERY").count(), 2);
    let omit: ComposerContextDelivery = serde_json::from_value(json!({
        "profile":"default","renderMode":"omit","catalog":[ctx("unexpected","","NO_RENDER",true,ContextFrequency::EveryTurn)]
    })).unwrap();
    for provider in ["codex","acp","agy","claude","opencode","dsh"] {
        let voice_or_dot = format!("{}\nhello", expansion_block("", "REAL_VOICE_OR_DOT_CONTEXT"));
        let prepared = prepare_composer_with_context(Some(dir.path()), "default", provider, &voice_or_dot, true, None, &[], Some(&omit)).await.unwrap().text;
        assert_eq!(prepared, voice_or_dot);
        let native_slash = prepare_composer_with_context(Some(dir.path()), "default", provider, "/compact", true, Some("compact"), &[], Some(&omit)).await.unwrap().text;
        assert_eq!(native_slash, "/compact");
    }
    assert!(prepare_composer_with_context(Some(dir.path()), "other", "codex", "hello", true, None, &[], Some(&omit)).await.is_err());
    // Renderer changes do not mutate or erase the durable user catalog.
    assert_eq!(svc.list_context("default").await.unwrap().len(), 3);
}
