//! OpenCode native Skill authoring uses the same archive transaction and
//! workspace destination as Codex, with the native tool and edit approvals.
use super::*;
use crate::services::skills_catalog::{AuthorAction, authored_skill_spec, execute_authored_skill};
use crate::session_runtime::{design_preview::Target, types::SessionDelta};
use sha2::{Digest, Sha256};
use std::path::Path;

const NATIVE_DIR: &str = ".agents/skills";

fn is_id(value: &str) -> bool {
    !value.is_empty()
        && value.len() <= 64
        && value.as_bytes()[0].is_ascii_alphanumeric()
        && value
            .bytes()
            .all(|b| b.is_ascii_alphanumeric() || b"._-".contains(&b))
}

fn eligible_path(projects: &Path, cwd: &str) -> bool {
    // Actual no-follow workspace mapping is verified by the shared authoring
    // core when executing. The catalog does not launch or probe a CLI.
    let path = Path::new(cwd);
    path.is_absolute()
        && (path.starts_with("/opt/agclio/projects") || path.starts_with(projects))
        && !path.components().any(|c| {
            matches!(
                c,
                std::path::Component::ParentDir | std::path::Component::CurDir
            )
        })
}

pub(super) fn catalog(
    owner: &ProviderHostScope,
    phone: &ProviderPhone,
    req: &Value,
    key: Option<&SessionKey>,
) -> Value {
    let Some(app) = crate::bootstrap::android() else {
        return json!([]);
    };
    let Some(cwd) = req["directory"].as_str() else {
        return json!([]);
    };
    if !eligible_path(&app.projects_dir(), cwd) || owner.provider != ProviderId::Opencode {
        return json!([]);
    }
    if let Some(key) = key {
        if !phone.owns(owner, key)
            || Target::from_native(&phone.host.owners, key, &owner.runtime)
                .is_none_or(|target| target.cwd != cwd)
        {
            return json!([]);
        }
    }
    // Only text authoring is exposed until native read permissions can cover
    // each external directory/ZIP source file. This projects the shared schema.
    let mut spec = authored_skill_spec();
    spec["description"] = json!(
        "Manage self-authored workspace Skills from SKILL.md markdown. No script execution or replacement of existing Skills."
    );
    if let Some(fields) = spec["inputSchema"]["properties"].as_object_mut() {
        fields.remove("sourcePath");
        fields.remove("paths");
    }
    json!([spec])
}

fn input(req: &Value, phase: &str) -> Option<(String, AuthorAction)> {
    let mut args = req["arguments"].clone();
    let action = args["action"].as_str()?.to_owned();
    let fields = args.as_object()?;
    if fields
        .keys()
        .any(|k| !matches!(k.as_str(), "action" | "markdown" | "id"))
    {
        return None;
    }
    match action.as_str() {
        "list" if fields.len() == 1 => {}
        "read" if fields.len() == 2 && args["id"].as_str().is_some_and(is_id) => {}
        "inspect" | "install" if fields.len() == 2 && args["markdown"].is_string() => {}
        _ => return None,
    }
    if phase == "extension-preview" {
        if action != "install" {
            return None;
        }
        args["action"] = json!("inspect");
    }
    Some((action, serde_json::from_value(args).ok()?))
}

fn exact_inventory(inventory: &Value, target: &Target, id: &str) -> bool {
    inventory["directory"].as_str() == Some(target.cwd.as_str())
        && inventory["skills"].as_array().is_some_and(|rows| {
            let mut matches = rows.iter().filter(|row| row["id"].as_str() == Some(id));
            let expected = Path::new(&target.cwd)
                .join(NATIVE_DIR)
                .join(id)
                .join("SKILL.md");
            matches.next().is_some_and(|row| {
                row["path"]
                    .as_str()
                    .is_some_and(|p| Path::new(p) == expected)
            }) && matches.next().is_none()
        })
}

fn execute_workspace(
    home: &Path,
    projects: &Path,
    cwd: &str,
    author_action: AuthorAction,
    installing: bool,
    approved: Option<&str>,
    still_current: impl Fn() -> bool,
) -> std::io::Result<Value> {
    if installing {
        // The native plugin approved this exact destination. Re-parse the
        // same immutable markdown using the common core before publishing.
        let AuthorAction::Install {
            markdown: Some(ref markdown),
            ..
        } = author_action
        else {
            return Err(std::io::Error::other("Invalid text Skill install"));
        };
        let preview = execute_authored_skill(
            home,
            projects,
            cwd,
            NATIVE_DIR,
            AuthorAction::Inspect {
                source_path: None,
                markdown: Some(markdown.clone()),
            },
            &still_current,
        )?;
        let id = preview["skills"]
            .as_array()
            .filter(|rows| rows.len() == 1)
            .and_then(|rows| rows[0]["id"].as_str());
        if id.is_none() || id != approved {
            return Err(std::io::Error::other(
                "Native approved Skill destination changed",
            ));
        }
    }
    execute_authored_skill(
        home,
        projects,
        cwd,
        NATIVE_DIR,
        author_action,
        still_current,
    )
}

async fn execute(
    owner: &ProviderHostScope,
    phone: &ProviderPhone,
    key: &SessionKey,
    req: &Value,
    target: Target,
    action: &str,
    call: &NativeCall,
    cancelled: &watch::Receiver<bool>,
) -> Option<Value> {
    if action == "extension-confirm" {
        let receipt_id = req["receiptId"].as_str()?;
        let mut result = phone
            .host
            .owners
            .inspect_snapshot(key, |s| s.native_ext["extensionReceipt"].clone())?;
        let id = result["installed"]
            .as_array()?
            .first()?
            .as_str()?
            .to_owned();
        if result["receiptId"].as_str() != Some(receipt_id)
            || result["scope"]["generation"].as_str() != Some(owner.generation.as_str())
            || result["scope"]["cwd"].as_str() != Some(target.cwd.as_str())
            || result["scope"]["messageId"].as_str() != Some(call.message.as_str())
            || result["scope"]["callId"].as_str() != Some(call.call.as_str())
            || !exact_inventory(&req["inventory"], &target, &id)
        {
            return None;
        }
        result["nativeInventoryConfirmed"] = json!(true);
        result["availability"] = json!("native-discovered");
        if !phone.owns(owner, key) || !target.is_current(&phone.host.owners) || *cancelled.borrow()
        {
            return None;
        }
        let changed = phone.host.owners.apply_delta_if(
            key,
            SessionDelta::NativeExtPatched {
                patch: json!({"extensionReceipt":result}),
            },
            |snapshot| {
                snapshot.is_some_and(|s| {
                    s.native_ext["extensionReceipt"]["receiptId"].as_str() == Some(receipt_id)
                        && s.canonical_meta.cwd.as_deref() == Some(target.cwd.as_str())
                        && s.bridge_epoch == target.bridge_epoch
                })
            },
        );
        if changed.is_none() {
            return None;
        }
        return Some(result);
    }
    let (operation, author_action) = input(req, action)?;
    let app = crate::bootstrap::android()?;
    let home = app.files_dir.clone();
    let projects = app.projects_dir();
    let guard = owner.guard.clone();
    let owners = phone.host.owners.clone();
    let runtime = owner.runtime.clone();
    let actual_key = key.clone();
    let scope = target.clone();
    let revoke = cancelled.clone();
    let approved = req["approvedId"]
        .as_str()
        .filter(|id| is_id(id))
        .map(str::to_owned);
    let installing = action == "extension-call" && operation == "install";
    let work = phone.host.broker.work_admission().acquire()?;
    let value = tokio::task::spawn_blocking(move || -> std::io::Result<Value> {
        let _work = work;
        let still_current = || {
            !(*revoke.borrow())
                && (guard)()
                && scope.is_current(&owners)
                && owners
                    .inspect_snapshot(&actual_key, |s| {
                        s.native_ext["openCodeRuntimeId"].as_str() == Some(runtime.as_str())
                    })
                    .unwrap_or(false)
        };
        execute_workspace(
            &home,
            &projects,
            &scope.cwd,
            author_action,
            installing,
            approved.as_deref(),
            still_current,
        )
    })
    .await
    .ok()?;
    let mut result = match value {
        Ok(value) => value,
        Err(e) => return Some(json!({"success":false,"error":e.to_string()})),
    };
    if !phone.owns(owner, key) || !target.is_current(&phone.host.owners) || *cancelled.borrow() {
        return None;
    }
    result["scope"] = json!({"profile":owner.profile,"runtimeId":owner.runtime,"conversationId":key.conversation_id,
        "cwd":target.cwd,"generation":owner.generation,"messageId":call.message,"callId":call.call});
    result["action"] = json!(if action == "extension-preview" {
        "inspect"
    } else {
        operation.as_str()
    });
    if installing {
        result["nativeInventoryConfirmed"] = json!(false);
        result["availability"] = json!("next-session");
        result["currentTurnRead"] = json!(true);
        let identity = json!({"scope":result["scope"],"source":result["authoredSource"],"installed":result["installed"]});
        result["receiptId"] = json!(hex::encode(Sha256::digest(identity.to_string())));
        let mut event = result.clone();
        event.as_object_mut()?.remove("skills");
        phone.host.owners.apply_delta_if(
            key,
            SessionDelta::NativeExtPatched {
                patch: json!({"extensionReceipt":event}),
            },
            |snapshot| {
                snapshot.is_some_and(|s| {
                    s.canonical_meta.cwd.as_deref() == Some(target.cwd.as_str())
                        && s.bridge_epoch == target.bridge_epoch
                        && s.native_ext["openCodeRuntimeId"].as_str()
                            == Some(owner.runtime.as_str())
                })
            },
        )?;
    }
    Some(result)
}

pub(super) async fn dispatch(
    owner: &ProviderHostScope,
    phone: &ProviderPhone,
    key: &SessionKey,
    req: &Value,
    action: &str,
) -> Response {
    let denied = || {
        (
            StatusCode::FORBIDDEN,
            Json(json!({"error":"Native workspace or tool owner changed"})),
        )
            .into_response()
    };
    let unavailable = || {
        (
            StatusCode::SERVICE_UNAVAILABLE,
            Json(json!({"error":"Extension outcome unconfirmed; inspect before retrying"})),
        )
            .into_response()
    };
    let Some(target) = Target::from_native(&phone.host.owners, key, &owner.runtime) else {
        return denied();
    };
    if req["directory"].as_str() != Some(target.cwd.as_str())
        || catalog(owner, phone, req, Some(key))
            .as_array()
            .is_none_or(Vec::is_empty)
    {
        return denied();
    }
    let Some(mut call) = NativeCall::from_request(req) else {
        return denied();
    };
    call.phase = match action {
        "extension-preview" => 1,
        "extension-call" => 2,
        "extension-confirm" => 3,
        _ => return denied(),
    };
    let Some(cancelled) = phone.start(&call) else {
        return unavailable();
    };
    let _finish = Finish {
        phone,
        call: call.clone(),
    };
    match execute(owner, phone, key, req, target, action, &call, &cancelled).await {
        Some(result) => Json(json!({"result":result})).into_response(),
        None => unavailable(),
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn actual_core_install_requires_approved_skill_id_and_current_workspace() {
        let tmp = tempfile::tempdir().unwrap();
        let home = tmp.path().join("home");
        let projects = tmp.path().join("projects");
        std::fs::create_dir_all(&home).unwrap();
        std::fs::create_dir_all(projects.join("a")).unwrap();
        std::fs::create_dir_all(projects.join("b")).unwrap();
        let cwd = "/opt/agclio/projects/a";
        let action = || AuthorAction::Install {
            source_path: None,
            markdown: Some("---\nname: review\ndescription: Review only\n---\nRead files.".into()),
            paths: vec![],
        };
        assert!(
            execute_workspace(&home, &projects, cwd, action(), true, Some("other"), || {
                true
            })
            .is_err()
        );
        assert!(
            execute_workspace(
                &home,
                &projects,
                cwd,
                action(),
                true,
                Some("review"),
                || false
            )
            .is_err()
        );
        assert!(!projects.join("a/.agents").exists());
        let installed = execute_workspace(
            &home,
            &projects,
            cwd,
            action(),
            true,
            Some("review"),
            || true,
        )
        .unwrap();
        assert_eq!(installed["installed"], json!(["review"]));
        assert!(projects.join("a/.agents/skills/review/SKILL.md").is_file());
        assert!(!projects.join("b/.agents").exists());
        assert!(
            execute_workspace(
                &home,
                &projects,
                cwd,
                action(),
                true,
                Some("review"),
                || true
            )
            .is_err()
        );
    }
    #[test]
    fn text_only_schema_and_confirmation_contract() {
        let req = json!({"arguments":{"action":"install","markdown":"text"}});
        assert!(input(&req, "extension-preview").is_some());
        let mut forged = req;
        forged["arguments"]["sourcePath"] = json!("other");
        assert!(input(&forged, "extension-call").is_none());
        assert!(is_id("review-1"));
        assert!(!is_id("../outside"));
        let target = Target {
            profile: "default".into(),
            provider: ProviderId::Opencode,
            conversation_id: "a".into(),
            runtime_id: "runtime".into(),
            cwd: "/opt/agclio/projects/a".into(),
            bridge_epoch: 1,
        };
        let mut receipt = json!({"directory":target.cwd,"skills":[{"id":"review","path":"/opt/agclio/projects/a/.agents/skills/review/SKILL.md"}]});
        assert!(exact_inventory(&receipt, &target, "review"));
        receipt["skills"][0]["path"] =
            json!("/opt/agclio/projects/b/.agents/skills/review/SKILL.md");
        assert!(!exact_inventory(&receipt, &target, "review"));
    }
}
