use super::*;
#[test]
fn actual_profile_native_skill_paths_and_private_generic_survive_assignment() {
    let tmp = tempfile::tempdir().unwrap();
    let root = tmp.path();
    let prepare = |profile: &str| {
        let p = root
            .join("agent-data/profiles")
            .join(profile)
            .join("runtime-skills/agclio-test/agents");
        fs::create_dir_all(p.join("skills")).unwrap();
        fs::write(p.join(".ready"), "").unwrap();
        Layout::profile(root, profile, "agclio-test").unwrap()
    };
    let a = prepare("default");
    let b = prepare("work");
    let shared = dir(&a, "shared", true).unwrap().join("lint");
    fs::create_dir(&shared).unwrap();
    fs::write(shared.join("SKILL.md"), "# lint").unwrap();
    assert_eq!(
        guest_path(&a, "codex").unwrap(),
        Path::new("/opt/agclio/agent-data/profiles/default/codex/skills")
    );
    assert_eq!(
        guest_path(&a, "agy").unwrap(),
        Path::new("/root/.gemini/antigravity/skills")
    );
    assert_eq!(
        guest_path(&a, "agents").unwrap(),
        Path::new("/root/.agents/skills")
    );
    let private = dir(&a, "agents", true).unwrap().join("private");
    fs::create_dir(&private).unwrap();
    fs::write(private.join("SKILL.md"), "native").unwrap();
    for agent in AGENTS {
        assign(&a, agent, "lint", true).unwrap();
        assert!(owned_link(&a, agent, "lint").unwrap());
    }
    assert!(!owned_link(&b, "agents", "lint").unwrap());
    assert!(assign(&a, "agents", "private", false).is_err());
    assert!(private.join("SKILL.md").is_file());
    for agent in AGENTS {
        assign(&a, agent, "lint", false).unwrap();
    }
    assert!(private.join("SKILL.md").is_file());
}
#[test]
fn shared_delete_requires_revoking_same_profile_other_runtime_native_link() {
    let tmp = tempfile::tempdir().unwrap();
    let root = tmp.path();
    let mount = |container: &str| {
        let p = root
            .join("agent-data/profiles/work/runtime-skills")
            .join(container)
            .join("agents");
        fs::create_dir_all(p.join("skills")).unwrap();
        fs::write(p.join(".ready"), "").unwrap();
        Layout::profile(root, "work", container).unwrap()
    };
    let a = mount("agclio-debian");
    let b = mount("agclio-fedora");
    let source = dir(&a, "shared", true).unwrap().join("lint");
    fs::create_dir(&source).unwrap();
    fs::write(source.join("SKILL.md"), "# Native link fixture").unwrap();
    assign(&b, "agents", "lint", true).unwrap();
    assert!(
        fs::symlink_metadata(dir(&b, "agents", false).unwrap().join("lint"))
            .unwrap()
            .file_type()
            .is_symlink()
    );
    assert!(!owned_link(&a, "agents", "lint").unwrap());
    assert!(archive::remove(&a, "shared", "lint").is_err());
    assert!(source.join("SKILL.md").is_file());
    assign(&b, "agents", "lint", false).unwrap();
    archive::remove(&a, "shared", "lint").unwrap();
    assert!(!source.exists());
}
#[test]
fn default_import_keeps_native_private_and_rebases_managed_links() {
    let tmp = tempfile::tempdir().unwrap();
    let root = tmp.path();
    let legacy = root.join("legacy-home");
    fs::create_dir_all(&legacy).unwrap();
    let old = Layout::independent(&legacy);
    let original = dir(&old, "shared", true).unwrap().join("lint");
    fs::create_dir(&original).unwrap();
    fs::write(original.join("SKILL.md"), "# lint").unwrap();
    assign(&old, "agents", "lint", true).unwrap();
    let ready = root.join("agent-data/profiles/default/runtime-skills/agclio-test/agents");
    fs::create_dir_all(ready.join("skills/private")).unwrap();
    fs::write(ready.join(".ready"), "").unwrap();
    fs::write(ready.join("skills/private/SKILL.md"), "native").unwrap();
    symlink(
        guest_path(&old, "shared").unwrap().join("lint"),
        ready.join("skills/lint"),
    )
    .unwrap();
    let new = Layout::profile(root, "default", "agclio-test").unwrap();
    import_default_skills(&old, &new, "agclio-test").unwrap();
    assert!(owned_link(&new, "agents", "lint").unwrap());
    assert!(original.join("SKILL.md").is_file());
    assign(&new, "agents", "lint", false).unwrap();
    import_default_skills(&old, &new, "agclio-test").unwrap();
    assert!(!owned_link(&new, "agents", "lint").unwrap());
    assert!(ready.join("skills/private/SKILL.md").is_file());
}
#[test]
fn chat_preview_reads_only_bounded_shared_skill_bytes() {
    let tmp = tempfile::tempdir().unwrap();
    let app = tmp.path();
    let home = app.join("linux-runtimes/agclio-test/rootfs/root");
    let shared = home.join(SHARED);
    let selected = shared.join("review");
    fs::create_dir_all(&selected).unwrap();
    let skill = "# Review

/trust and $ARGUMENTS
";
    fs::write(selected.join("SKILL.md"), skill).unwrap();
    let layout = Layout::independent(&home);
    let stamp = fs::metadata(&home).unwrap();
    let stamp = format!("{}:{}", stamp.dev(), stamp.ino());
    assert_eq!(
        preview_shared(app, &layout, "shared", "review", &stamp).unwrap(),
        skill
    );
    assert!(preview_shared(app, &layout, "codex", "review", &stamp).is_err());
    assert!(preview_shared(app, &layout, "shared", "../review", &stamp).is_err());
    assert!(preview_shared(app, &layout, "shared", "review", "0:0").is_err());
    symlink(&selected, shared.join("redirected-entry")).unwrap();
    assert!(preview_shared(app, &layout, "shared", "redirected-entry", &stamp).is_err());
    fs::write(selected.join("SKILL.md"), vec![b'x'; 32 * 1024 + 1]).unwrap();
    assert!(preview_shared(app, &layout, "shared", "review", &stamp).is_err());
    fs::remove_file(selected.join("SKILL.md")).unwrap();
    symlink(app.join("outside.md"), selected.join("SKILL.md")).unwrap();
    fs::write(app.join("outside.md"), "not a skill").unwrap();
    assert!(preview_shared(app, &layout, "shared", "review", &stamp).is_err());
}

#[test]
fn guest_inventory_and_assignment_keep_existing_private_skill() {
    let tmp = tempfile::tempdir().unwrap();
    let home = tmp.path();
    let shared = home.join(SHARED).join("one");
    let layout = Layout::independent(home);
    fs::create_dir_all(&shared).unwrap();
    fs::write(
        shared.join("SKILL.md"),
        "---\nname: First\ndescription: >\n  first line\n  second line\n---\n",
    )
    .unwrap();
    fs::write(
        shared.join(".antigem-source.json"),
        r#"{"repo":"owner/repo","ref":"main","path":"one","installed_at":"now"}"#,
    )
    .unwrap();
    assign(&layout, "codex", "one", true).unwrap();
    assert_eq!(
        fs::read_link(home.join(".codex/skills/one")).unwrap(),
        Path::new("/root/.agclio/skills/one")
    );
    let catalog = list(&layout, "shared").unwrap();
    assert_eq!(catalog[0]["assigned"], json!(["codex"]));
    assert_eq!(catalog[0]["description"], "first line second line");
    assert_eq!(list(&layout, "codex").unwrap()[0]["shared"], true);
    assign(&layout, "codex", "one", false).unwrap();
    fs::create_dir(home.join(".codex/skills/one")).unwrap();
    assert!(assign(&layout, "codex", "one", true).is_err());
    assert!(assign(&layout, "codex", "one", false).is_err());
    assert!(home.join(".codex/skills/one").is_dir());
}
#[test]
fn custom_config_roots_remain_in_selected_home() {
    let tmp = tempfile::tempdir().unwrap();
    let home = tmp.path();
    let mut layout = Layout::independent(home);
    let mut overrides = std::collections::BTreeMap::new();
    overrides.insert("CODEX_HOME".into(), "/root/config/codex".into());
    layout.configure(&overrides).unwrap();
    assert_eq!(
        guest_path(&layout, "codex").unwrap(),
        Path::new("/root/config/codex/skills")
    );
    assert_eq!(
        dir(&layout, "codex", true).unwrap(),
        home.join("config/codex/skills")
    );
    overrides.insert("CODEX_HOME".into(), "/tmp/other".into());
    assert!(layout.configure(&overrides).is_err());
    overrides.insert("CODEX_HOME".into(), "/root/.claude".into());
    assert!(layout.configure(&overrides).is_err());
}
#[test]
fn termux_preserves_legacy_component_library() {
    let tmp = tempfile::tempdir().unwrap();
    let app = tmp.path();
    fs::create_dir(app.join("home")).unwrap();
    let shared = app.join("components/skills/one");
    fs::create_dir_all(&shared).unwrap();
    fs::write(shared.join("SKILL.md"), "---\nname: One\n---").unwrap();
    let layout = Layout::termux(app).unwrap();
    assign(&layout, "codex", "one", true).unwrap();
    assert_eq!(
        fs::read_link(app.join("home/.codex/skills/one")).unwrap(),
        shared
    );
    assert_eq!(
        list(&layout, "shared").unwrap()[0]["assigned"],
        json!(["codex"])
    );
    assert_eq!(list(&layout, "codex").unwrap()[0]["shared"], true);
    assign(&layout, "codex", "one", false).unwrap();
    assert!(shared.is_dir());
}

#[test]
fn cross_client_agents_skills_dir_is_supported() {
    let tmp = tempfile::tempdir().unwrap();
    let home = tmp.path();
    let shared = home.join(SHARED).join("shared-skill");
    let layout = Layout::independent(home);
    fs::create_dir_all(&shared).unwrap();
    fs::write(
        shared.join("SKILL.md"),
        "---
name: Shared Skill
---
",
    )
    .unwrap();
    assign(&layout, "agents", "shared-skill", true).unwrap();
    assert_eq!(
        fs::read_link(home.join(".agents/skills/shared-skill")).unwrap(),
        Path::new("/root/.agclio/skills/shared-skill")
    );
    let listed = list(&layout, "agents").unwrap();
    assert_eq!(listed[0]["id"], "shared-skill");
    assert_eq!(listed[0]["shared"], true);
}

#[test]
fn agent_skills_six_field_frontmatter_and_trust_metadata() {
    let tmp = tempfile::tempdir().unwrap();
    let home = tmp.path();
    let skill_dir = home.join(SHARED).join("pdf-helper");
    let layout = Layout::independent(home);
    fs::create_dir_all(&skill_dir).unwrap();
    fs::write(
        skill_dir.join("SKILL.md"),
        r#"---
name: pdf-helper
description: Extract text from PDFs
license: Apache-2.0
compatibility: Requires poppler
allowed-tools: Bash(pdftotext:*) Read
metadata:
  author: agclio
  version: "1.0"
---
"#,
    )
    .unwrap();
    let listed = list(&layout, "shared").unwrap();
    assert_eq!(listed[0]["license"], "Apache-2.0");
    assert_eq!(listed[0]["compatibility"], "Requires poppler");
    assert_eq!(
        listed[0]["allowedTools"],
        json!(["Bash(pdftotext:*)", "Read"])
    );
    assert_eq!(listed[0]["metadata"]["author"], "agclio");
    assert_eq!(listed[0]["metadata"]["version"], "1.0");
    assert_eq!(listed[0]["trust"], "local");
    assert!(listed[0].get("validationWarnings").is_none());
}
