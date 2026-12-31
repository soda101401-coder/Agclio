use super::*;
fn change(name: &str, markdown: &str, enabled: bool) -> Draft {
    Draft {
        display_name: name.into(),
        summary: String::new(),
        agent_kind: "AGY".into(),
        model_id: "native".into(),
        enabled,
        markdown: markdown.into(),
        acp_provider_id: Some("acp-docs".into()),
    }
}

#[test]
fn existing_approved_role_is_rehydrated_and_external_edits_disable_it() {
    let d = tempfile::tempdir().unwrap();
    let home = d.path();
    let dir = home.join("agclio_team/work/roles");
    fs::create_dir_all(&dir).unwrap();
    let body = "# Existing\n\nOriginal";
    let md = dir.join("docs.md");
    fs::write(&md, body).unwrap();
    fs::write(dir.parent().unwrap().join("roles.json"), serde_json::to_vec(&json!({
        "version":1,"settings":{"maxDepth":4},"roles":[{"id":"docs","displayName":"Docs",
        "agentKind":"AGY","enabled":true,"approvedContent":digest(body),"acpProviderId":"acp-docs"}],
    })).unwrap()).unwrap();
    assert_eq!(
        run(home, "work", Action::Lookup, 1).unwrap()["roles"][0]["markdown"],
        body
    );
    fs::write(&md, "# Edited\nDifferent").unwrap();
    assert_eq!(
        run(home, "work", Action::Lookup, 2).unwrap()["roles"],
        json!([])
    );
    fs::write(&md, body).unwrap(); // restoring bytes is not a new user approval
    assert_eq!(
        run(home, "work", Action::Lookup, 3).unwrap()["roles"],
        json!([])
    );
    assert_eq!(
        run(home, "work", Action::Depth, 4).unwrap()["settings"]["maxDepth"],
        4
    );
    assert_eq!(
        run(home, "personal", Action::Lookup, 5).unwrap()["roles"],
        json!([])
    );
}

#[test]
fn edit_toggle_and_delete_are_bound_to_the_viewed_markdown() {
    let d = tempfile::tempdir().unwrap();
    let home = d.path();
    let a = run(
        home,
        "work",
        Action::Create {
            id: "Docs Writer".into(),
            draft: change("Docs", "# First", false),
        },
        1,
    )
    .unwrap();
    assert_eq!(a["changedId"], "docs-writer");
    let md = home.join("agclio_team/work/roles/docs-writer.md");
    fs::write(&md, "# Changed").unwrap();
    assert_eq!(
        run(
            home,
            "work",
            Action::Enable {
                id: "docs-writer".into(),
                enabled: true,
                viewed_markdown: Some("# First".into())
            },
            2
        )
        .unwrap_err()
        .kind(),
        io::ErrorKind::AlreadyExists
    );
    assert_eq!(
        run(
            home,
            "work",
            Action::Update {
                id: "docs-writer".into(),
                expected_markdown: "# First".into(),
                draft: change("Docs", "# Loss", true)
            },
            3
        )
        .unwrap_err()
        .kind(),
        io::ErrorKind::AlreadyExists
    );
    assert_eq!(fs::read_to_string(&md).unwrap(), "# Changed");
    run(
        home,
        "work",
        Action::Enable {
            id: "docs-writer".into(),
            enabled: true,
            viewed_markdown: Some("# Changed".into()),
        },
        4,
    )
    .unwrap();
    let rows = run(home, "work", Action::Lookup, 5).unwrap();
    assert_eq!(rows["roles"][0]["config"]["acpProviderId"], "acp-docs");
    run(
        home,
        "work",
        Action::Delete {
            id: "docs-writer".into(),
            expected_markdown: "# Changed".into(),
        },
        6,
    )
    .unwrap();
    assert!(!md.exists());
    assert_eq!(
        run(home, "work", Action::Lookup, 7).unwrap()["roles"],
        json!([])
    );
}

#[test]
fn starts_empty_discovers_external_disabled_and_preserves_settings() {
    let d = tempfile::tempdir().unwrap();
    let home = d.path();
    let rows = run(home, "work", Action::List, 1).unwrap();
    assert_eq!(rows["roles"].as_array().unwrap().len(), 0);
    assert_eq!(rows["settings"]["maxDepth"], 3);
    assert!(
        rows["draftTemplate"]
            .as_str()
            .unwrap()
            .contains("Core Responsibilities")
    );
    run(home, "work", Action::SetDepth { max_depth: 8 }, 2).unwrap();
    let md = home.join("agclio_team/work/roles/external.md");
    fs::write(md, "# External\n\n> Imported").unwrap();
    let rows = run(home, "work", Action::List, 3).unwrap();
    let external = rows["roles"].as_array().unwrap().last().unwrap();
    assert_eq!(external["config"]["displayName"], "External");
    assert_eq!(external["config"]["enabled"], false);
    assert_eq!(rows["settings"]["maxDepth"], 5);
    assert_eq!(
        run(home, "personal", Action::Depth, 4).unwrap()["settings"]["maxDepth"],
        3
    );
}

#[cfg(unix)]
#[test]
fn refuses_symlink_role_files_without_touching_the_target() {
    let d = tempfile::tempdir().unwrap();
    let home = d.path();
    run(
        home,
        "work",
        Action::Create {
            id: "test".into(),
            draft: change("Test", "# Test", true),
        },
        1,
    )
    .unwrap();
    let md = home.join("agclio_team/work/roles/test.md");
    let outside = home.join("outside.md");
    fs::write(&outside, "private").unwrap();
    fs::remove_file(&md).unwrap();
    std::os::unix::fs::symlink(&outside, &md).unwrap();
    assert!(run(home, "work", Action::Lookup, 2).is_err());
    assert_eq!(fs::read_to_string(outside).unwrap(), "private");
}

#[test]
fn prunes_untouched_retired_presets_and_keeps_user_modified_roles() {
    let d = tempfile::tempdir().unwrap();
    let home = d.path();
    let dir = home.join("agclio_team/work/roles");
    fs::create_dir_all(&dir).unwrap();
    let mut legacy_roles = Vec::new();
    for (id, name, summary, body) in RETIRED_PRESETS {
        let mut role = preset(id, name, summary, 1);
        if id == "reviewer" {
            let custom_body = "# Code Reviewer\n\nCustom user checklist.";
            fs::write(dir.join(format!("{id}.md")), custom_body).unwrap();
            role.enabled = true;
            role.approved_content = Some(digest(custom_body));
        } else {
            fs::write(dir.join(format!("{id}.md")), body).unwrap();
        }
        legacy_roles.push(role);
    }
    fs::write(
        dir.parent().unwrap().join("roles.json"),
        serde_json::to_vec(&Registry {
            version: 1,
            roles: legacy_roles,
            settings: Settings::default(),
        })
        .unwrap(),
    )
    .unwrap();

    let listed = run(home, "work", Action::List, 2).unwrap();
    let roles = listed["roles"].as_array().expect("roles array");
    assert_eq!(roles.len(), 1);
    assert_eq!(roles[0]["config"]["id"], "reviewer");
    assert_eq!(roles[0]["config"]["enabled"], true);
    assert_eq!(roles[0]["config"]["builtIn"], false);
    assert!(!dir.join("architect.md").exists());
    assert!(!dir.join("novel-upstream-lead.md").exists());
    assert!(!dir.join("novel-downstream-lead.md").exists());
    assert!(dir.join("reviewer.md").exists());
}

#[test]
fn seed_novel_team_creates_three_pillar_roles_idempotently() {
    let d = tempfile::tempdir().unwrap();
    let home = d.path();

    let first = run(home, "work", Action::SeedNovelTeam, 10).unwrap();
    let roles = first["roles"].as_array().expect("roles array");
    let ids: Vec<&str> = roles
        .iter()
        .filter_map(|r| r["config"]["id"].as_str())
        .collect();
    assert!(ids.contains(&"novel-upstream-lead"));
    assert!(ids.contains(&"novel-memory-keeper"));
    assert!(ids.contains(&"novel-downstream-lead"));
    for role in roles {
        assert_eq!(role["config"]["enabled"], true);
    }

    // Customize novel-memory-keeper markdown and re-seed: custom edit must be preserved.
    let md = home.join("agclio_team/work/roles/novel-memory-keeper.md");
    let custom = "# Novel Memory Keeper\n\nCustom project rules.";
    fs::write(&md, custom).unwrap();
    let second = run(home, "work", Action::SeedNovelTeam, 20).unwrap();
    assert_eq!(second["roles"].as_array().unwrap().len(), 3);
    assert_eq!(fs::read_to_string(&md).unwrap(), custom);
}
