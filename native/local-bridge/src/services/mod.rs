pub mod fs;
mod lsp_host;
mod lsp_rpc;
pub(crate) mod acp_discovery;
pub(crate) mod acp_history;
pub(crate) mod prompt_pipeline;
pub(crate) mod workspace_policy;
pub(crate) mod unified_history;
pub(crate) mod usage_ledger;
pub(crate) mod storage;
pub(crate) mod app_db;
pub(crate) mod conversation_catalog;
mod fs_stream;
mod fs_actions;
pub(crate) mod upload_janitor;
pub(crate) mod runtime_storage_lease;
pub(crate) use fs_actions::rename_entry;
pub(crate) mod fs_archive;
pub(crate) mod project_backup;
pub(crate) mod agy_extras;
pub(crate) mod pricing_catalog;
pub(crate) mod provider_extras;
mod claude_voice_token;
pub(crate) mod extensions_gateway;
mod fs_guest;
pub mod git;
mod git_runtime;
mod git_clone;
mod git_workbench;
mod git_review;
pub(crate) mod worktrees;
pub(crate) mod comparison;
pub mod mcp_memory;
pub mod novel_memory;
mod agy_mcp_config;
pub(crate) mod mcp_protocol;
pub mod mcp_team;
pub mod team_control;
pub(crate) mod attachment_resources;
pub(crate) mod shared_mcp;
pub(crate) mod mcp_oauth;
pub(crate) mod skills_catalog;
pub(crate) mod paseo_hosts;
pub mod projects;
pub(crate) mod video_studio;
pub(crate) mod video_transport;
pub(crate) mod ws_hub;

use axum::{
    routing::{any, get, post},
    Router,
};
use std::path::PathBuf;

#[derive(Clone)]
pub struct PublicServices {
    pub home_dir: PathBuf,
    pub workspace_dir: PathBuf,
    pub projects_dir: PathBuf,
    pub ws_hub: ws_hub::WsHub,
    pub(crate) host_requests: Option<crate::session_runtime::host_requests::HostRequests>,
    pub(crate) auth_catalog: Option<crate::session_runtime::auth_catalog::AuthCatalog>,
    pub(crate) pricing_service: Option<pricing_catalog::PricingService>,
    pub(crate) native_work: crate::session_runtime::work_admission::NativeWorkAdmission,
}

impl PublicServices {
    pub fn new(home_dir: PathBuf, workspace_dir: PathBuf, projects_dir: PathBuf) -> Self {
        Self {
            home_dir,
            workspace_dir,
            projects_dir,
            ws_hub: ws_hub::WsHub::new(),
            host_requests: None,
            auth_catalog: None,
            pricing_service: None,
            native_work: Default::default(),
        }
    }

    pub fn team_routes<S: Clone + Send + Sync + 'static>(&self) -> (Router<S>, Router<S>, mcp_team::TeamMcpState) {
        let state = mcp_team::TeamMcpState::new(self.ws_hub.clone());
        (mcp_team::model_routes(state.clone()), mcp_team::app_routes(state.clone()), state)
    }

    pub fn routes<S>(self, managed_profiles: bool, session_store: crate::session_runtime::store::SessionStore) -> (Router<S>, video_studio::VideoStudioState)
    where
        S: Clone + Send + Sync + 'static,
    {
        let projects_state = projects::ProjectsState {
            home_dir: self.home_dir.clone(),
            projects_dir: self.projects_dir.clone(),
        };
        let fs_state = fs::FsState {
            home_dir: self.home_dir.clone(),
            workspace_dir: self.workspace_dir.clone(),
            projects_dir: self.projects_dir.clone(),
        };
        let shared_state = mcp_memory::SharedStoreState {
            home_dir: self.home_dir.clone(),
            memory_namespace: None,
        };
        let acp_history_router = acp_history::routes(shared_state.clone());
        let unified_history_router = unified_history::routes(shared_state.clone(), session_store.clone());

        let projects_router = Router::new()
            .route("/api/projects", get(projects::list_projects))
            .route("/api/projects/add", post(projects::add_project))
            .route("/api/projects/remove", post(projects::remove_project))
            .route("/api/projects/create", post(projects::create_project))
            .with_state(projects_state);

        let fs_router = Router::new()
            .route("/api/tree", get(fs::file_tree))
            .route("/api/file/read", get(fs::file_read))
            .route("/api/file/save", post(fs::file_save).layer(axum::extract::DefaultBodyLimit::max(32 * 1024 * 1024)))
            .route("/api/file/patch", post(fs::file_patch).layer(axum::extract::DefaultBodyLimit::max(32 * 1024 * 1024)))
            .route("/api/file/create", post(fs::file_create))
            .route("/api/file/delete", post(fs::file_delete))
            .route("/api/file/rename", post(fs::file_rename))
            .route("/api/file/copy", post(fs::file_copy))
            .route("/api/search", get(fs::content_search))
            .route("/api/upload", post(fs::upload_base64).layer(axum::extract::DefaultBodyLimit::max(24 * 1024 * 1024)))
            .route("/api/fs/roots", get(fs::fs_roots))
            .route("/api/fs/guest/{operation}", get(fs_guest::read).post(fs_guest::write))
            .route("/api/fs/termux/{operation}", get(fs_guest::read_termux).post(fs_guest::write_termux))
            .route("/api/fs/guest/upload", post(fs_guest::upload))
            .route("/api/fs/termux/upload", post(fs_guest::upload_termux))
            .route("/api/fs/guest/ide-save", post(fs_guest::save_ide).layer(axum::extract::DefaultBodyLimit::max(32 * 1024 * 1024)))
            .route("/api/fs/guest/ide-patch", post(fs_guest::patch_ide).layer(axum::extract::DefaultBodyLimit::max(32 * 1024 * 1024)))
            .route("/api/fs/termux/ide-save", post(fs_guest::save_ide_termux).layer(axum::extract::DefaultBodyLimit::max(32 * 1024 * 1024)))
            .route("/api/fs/termux/ide-patch", post(fs_guest::patch_ide_termux).layer(axum::extract::DefaultBodyLimit::max(32 * 1024 * 1024)))
            .route("/api/fs/browse", get(fs::fs_browse))
            .route("/api/fs/stat", get(fs::fs_stat))
            .route("/api/fs/mkdir", post(fs::fs_mkdir))
            .route("/api/fs/new", post(fs_actions::create))
            .route("/api/fs/rename", post(fs_actions::rename))
            .route("/api/fs/chmod", post(fs_actions::chmod))
            .route("/api/fs/transfer", post(fs_actions::transfer))
            .route("/api/fs/delete", post(fs_actions::delete))
            .route("/api/fs/compress", post(fs_archive::compress))
            .route("/api/fs/extract", post(fs_archive::extract))
            .route("/api/fs/archive/list", get(fs_archive::list))
            .route("/api/fs/search", get(fs::file_search))
            .route("/api/fs/raw", get(fs_stream::download))
            .route("/api/claude/attachments/raw", get(fs_stream::download_claude_attachment))
            .route("/api/fs/upload", post(fs_stream::upload))
            .route("/api/fs/uploads/claim", post(upload_janitor::claim_endpoint))
            .route("/api/fs/uploads/sweep", post(upload_janitor::sweep_endpoint))
            .route("/attachments/{*path}", get(fs::serve_attachment))
            .route("/artifacts/{*path}", get(fs::serve_artifact))
            .with_state(fs_state);

        let git_runtime = git_runtime::GitRuntime::new(self.projects_dir.clone()).with_host_requests(self.host_requests.clone()).with_work_admission(self.native_work.clone());
        let git_router = Router::new()
            .route("/api/git/status", get(git::git_status))
            .route("/api/git/init", post(git::git_init))
            .route("/api/git/clone", post(git_clone::route))
            .route(
                "/api/git/config",
                get(git::git_config_get).post(git::git_config_set),
            )
            .route("/api/git/branches", get(git::git_branches))
            .route("/api/git/checkout", post(git::git_checkout))
            .route("/api/git/branch/create", post(git::git_checkout))
            .route("/api/git/branch/delete", post(git::git_branch_delete))
            .route("/api/git/branch/rename", post(git::git_branch_rename))
            .route("/api/git/branch/merge", post(git::git_branch_merge))
            .route("/api/git/tags", get(git::git_tags))
            .route("/api/git/tag/create", post(git::git_tag_create))
            .route("/api/git/tag/delete", post(git::git_tag_delete))
            .route("/api/git/stage", post(git::git_stage))
            .route("/api/git/unstage", post(git::git_unstage))
            .route("/api/git/discard", post(git::git_discard))
            .route("/api/git/commit", post(git::git_commit))
            .route("/api/git/push", post(git::git_push))
            .route("/api/git/pull", post(git::git_pull))
            .route("/api/git/stashes", get(git::git_stashes))
            .route("/api/git/stash", post(git::git_stash))
            .route("/api/git/stash/apply", post(git::git_stash_apply))
            .route("/api/git/stash/pop", post(git::git_stash_pop))
            .route("/api/git/stash/drop", post(git::git_stash_drop))
            .route("/api/git/diff", get(git::git_diff))
            .route("/api/git/log", get(git::git_log))
            .route("/api/git/commit/details", get(git::git_commit_details))
            .route("/api/git/commit/diff", get(git::git_commit_diff))
            .route("/api/git/commit/content", get(git::git_commit_content))
            .route("/api/git/review/create", post(git_review::review_create))
            .route("/api/git/review/open", post(git_review::review_open))
            .route("/api/git/review/inspect", post(git_review::review_inspect))
            .route("/api/git/review/diff", post(git_review::review_diff))
            .route_layer(axum::middleware::from_fn_with_state(git_runtime.clone(), git_runtime::GitRuntime::route));
        let git_binding_router = Router::new()
            .route("/api/local/git/bind", post(git_runtime::GitRuntime::bind))
            .with_state(git_runtime);

        let checkpoint_runtime=git_runtime::GitRuntime::new(self.projects_dir.clone()).with_work_admission(self.native_work.clone());
        checkpoint_runtime.start_checkpoint_maintenance(shared_state.clone());
        let checkpoint_router=Router::new()
            .route("/api/checkpoints/{*route}",any(mcp_memory::checkpoints_dispatch))
            .route_layer(axum::middleware::from_fn_with_state(checkpoint_runtime.clone(),git_runtime::GitRuntime::checkpoint_route))
            .with_state(shared_state.clone());
        let checkpoint_binding_router=Router::new()
            .route("/api/local/checkpoint/git/bind",post(git_runtime::GitRuntime::bind_checkpoint)).with_state(checkpoint_runtime);
        let shared_router = Router::new()
            .route("/api/local/archive/restore", post(mcp_memory::archive_restore))
            .route("/api/mcp/memory", post(mcp_memory::memory_mcp))
            .route("/api/memory/{*route}", any(mcp_memory::memory_dispatch)
                .layer(axum::extract::DefaultBodyLimit::max(32 * 1024 * 1024)))
            .route("/api/agent-skills", any(skills_catalog::remote_root_dispatch))
            .route("/api/agent-skills/", any(skills_catalog::remote_root_dispatch))
            .route(
                "/api/agent-skills/{*route}",
                any(skills_catalog::remote_subroute_dispatch),
            )
            .with_state(shared_state);

        let usage_ledger_router =
            usage_ledger::routes(self.home_dir.clone(), self.ws_hub.clone());
        let pricing_service = self
            .pricing_service
            .unwrap_or_else(|| pricing_catalog::PricingService::new(self.home_dir.clone()));
        pricing_service.spawn_background_refresh();
        let device_usage_router = match (managed_profiles, crate::bootstrap::usage_statistics_no_backup(), self.host_requests.clone()) {
            (true, Some(no_backup), Some(host)) if host.has_android_binding() =>
                usage_ledger::period_http::routes_with_pricing(no_backup, host, pricing_service.clone()),
            (_, None, host) if !host.as_ref().is_some_and(|h| h.has_android_binding()) => {
                let root = self
                    .home_dir
                    .canonicalize()
                    .unwrap_or_else(|_| self.home_dir.clone())
                    .join("agent-data");
                usage_ledger::period_http::routes_local_with_pricing(root, pricing_service.clone())
            }
            _ => Router::new(),
        };
        let conversation_catalog_router =
            conversation_catalog::routes(self.home_dir.clone(), self.ws_hub.clone());

        let (video_router, video_state) = video_studio::routes(self.home_dir.clone(), self.projects_dir.clone(), self.ws_hub.clone(), self.host_requests.clone(), self.native_work.clone());

        let ws_router = Router::new()
            .route("/ws", get(ws_hub::serve_ws))
            .with_state(self.ws_hub);

        (Router::new()
            .merge(projects_router)
            .merge(fs_router)
            .merge(lsp_host::routes(self.projects_dir.clone(), self.host_requests.clone(), self.native_work.clone()))
            .merge(git_router)
            .merge(git_binding_router)
            .merge(shared_router)
            .merge(agy_mcp_config::routes(self.home_dir.clone(), self.host_requests.clone()))
            .merge(acp_history_router)
            .merge(unified_history_router)
            .merge(usage_ledger_router)
            .merge(device_usage_router)
            .merge(conversation_catalog_router)
            .merge(checkpoint_router)
            .merge(checkpoint_binding_router)
            .merge(acp_discovery::routes(self.home_dir.clone()))
            .merge(prompt_pipeline::routes(self.home_dir.clone()))
            .merge(agy_extras::routes(self.home_dir.clone(), self.host_requests.clone(), self.auth_catalog.clone()))
            .merge(pricing_catalog::routes_with_service(pricing_service))
            .merge(provider_extras::routes(self.home_dir.clone()))
            .merge(claude_voice_token::routes(self.home_dir.clone(), managed_profiles))
            .merge(extensions_gateway::routes(self.home_dir.clone(), session_store, self.host_requests.clone()))
            .merge(novel_memory::routes_with_home(self.projects_dir.clone(), self.home_dir.clone()))
            .merge(paseo_hosts::routes(self.home_dir.clone()))
            .merge(skills_catalog::routes(self.home_dir))
            .merge(video_router)
            .merge(ws_router), video_state)
    }
}
