//! Provider-visible Team tool description and schema.
use serde_json::{Value,json};

pub(super) fn mcp_team_instructions(allow_spawn: bool) -> &'static str {
    if allow_spawn {
        concat!(
            "agclio-team: coordinate specialist agents with list_profiles, create_child_agent, ",
            "send_to_agent, get_agent_status, and cancel_agent. Prefer ad-hoc cross-model workers by ",
            "picking any live engine/model from list_profiles and passing a focused name plus ",
            "role_instructions to create_child_agent; also use any user-configured persistent roles ",
            "when listed. Check profile capabilities in list_profiles ",
            "before setting read_only or choosing steer/interrupt delivery. Pass handoff_context for structured ",
            "cross-model handoffs, set a unique idempotency_key for each new child (reuse it after an uncertain ",
            "response to recover the original receipt without starting another child), and wait for automatic ",
            "[Team Child Update] delivery instead of polling get_agent_status in a loop."
        )
    } else {
        concat!(
            "agclio-team: inspect profiles and coordinate existing agents with list_profiles, ",
            "send_to_agent, get_agent_status, and cancel_agent. Check profile capabilities in list_profiles ",
            "before choosing steer or interrupt delivery, and rely on automatic [Team Child Update] delivery ",
            "instead of polling get_agent_status in a loop. Spawning child agents is disabled for this session."
        )
    }
}

pub(super) fn mcp_team_tools_schema(allow_spawn: bool) -> Value {
    let mut tools = vec![json!({
        "name": "list_profiles",
        "description": "List available agent profiles configured for team orchestration.",
        "annotations": {
            "readOnlyHint": true,
            "destructiveHint": false,
            "idempotentHint": true,
            "openWorldHint": false
        },
        "inputSchema": {
            "type": "object",
            "properties": {
                "provider": {
                    "type": "string",
                    "description": "Optional AgentKind filter (e.g. CODEX, CLAUDE, OPENCODE, DSH, AGY)"
                },
                "include_unavailable": {
                    "type": "boolean",
                    "description": "Whether to include currently unavailable profiles (default false)"
                }
            }
        }
    })];

    if allow_spawn {
        tools.push(json!({
            "name": "create_child_agent",
            "description": "Spawn a new child agent session from a profile with an initial task.",
            "annotations": {
                "readOnlyHint": false,
                "destructiveHint": true,
                "idempotentHint": false,
                "openWorldHint": true
            },
            "inputSchema": {
                "type": "object",
                "properties": {
                    "profile_id": {
                        "type": "string",
                        "description": "Profile identifier returned by list_profiles"
                    },
                    "task": {
                        "type": "string",
                        "description": "Initial task prompt for the child agent"
                    },
                    "name": {
                        "type": "string",
                        "description": "Optional display name for the child agent"
                    },
                    "role_instructions": {
                        "type": "string",
                        "description": "Optional responsibilities for this child. Overrides the profile instructions for this session only."
                    },
                    "handoff_context": {
                        "type": ["string", "object"],
                        "description": "Optional structured handoff context for cross-model delegation (plain string or JSON object with summary, decisions, files, constraints, open_questions)"
                    },
                    "workspace": {
                        "type": "string",
                        "description": "Optional working directory or worktree path"
                    },
                    "workspace_strategy": {
                        "type": "string",
                        "enum": ["shared", "new_worktree"],
                        "description": "Share the parent working directory by default. Request new_worktree only for explicitly isolated parallel edits; a real managed Git worktree is created at the parent checkout HEAD. Uncommitted edits stay in the parent checkout; it is never automatically merged or deleted."
                    },
                    "worktree_path": {
                        "type": "string",
                        "description": "Alias for workspace: optional working directory or git worktree path"
                    },
                    "idempotency_key": {
                        "type": "string",
                        "pattern": "^[A-Za-z0-9._-]{1,128}$",
                        "description": "Stable key for this dispatch. Reusing it returns the original receipt without starting another child, even after restart."
                    },
                    "read_only": {
                        "type": "boolean",
                        "description": "When true, restricts the child agent to read-only inspection (requires capabilities.read_only = true)"
                    }
                },
                "required": ["profile_id", "task"]
            }
        }));
    }

    tools.push(json!({
        "name": "send_to_agent",
        "description": "Send a message or follow-up instruction to an existing team agent session.",
        "annotations": {
            "readOnlyHint": false,
            "destructiveHint": true,
            "idempotentHint": false,
            "openWorldHint": true
        },
        "inputSchema": {
            "type": "object",
            "properties": {
                "agent_id": {
                    "type": "string",
                    "description": "Target agent session identifier"
                },
                "message": {
                    "type": "string",
                    "description": "Message content to deliver to the agent. Required unless role_instructions is supplied."
                },
                "role_instructions": {
                    "type": "string",
                    "description": "Replace this active descendant's responsibilities for the current team session. An empty string clears them."
                },
                "mode": {
                    "type": "string",
                    "enum": ["steer", "queue", "interrupt"],
                    "description": "Delivery mode (default queue, or steer for a role update). Unsupported steer/interrupt automatically falls back to queue when supported."
                }
            },
            "required": ["agent_id"],
            "anyOf": [{"required": ["message"]}, {"required": ["role_instructions"]}]
        }
    }));

    tools.push(json!({
        "name": "get_agent_status",
        "description": "Retrieve the status and summary of a team agent, or the full team tree when agent_id is omitted.",
        "annotations": {
            "readOnlyHint": true,
            "destructiveHint": false,
            "idempotentHint": true,
            "openWorldHint": false
        },
        "inputSchema": {
            "type": "object",
            "properties": {
                "agent_id": {
                    "type": "string",
                    "description": "Optional target agent session identifier; omit to inspect the whole team tree"
                }
            }
        }
    }));

    tools.push(json!({
        "name": "cancel_agent",
        "description": "Cancel a running team agent session.",
        "annotations": {
            "readOnlyHint": false,
            "destructiveHint": true,
            "idempotentHint": true,
            "openWorldHint": false
        },
        "inputSchema": {
            "type": "object",
            "properties": {
                "agent_id": {
                    "type": "string",
                    "description": "Target agent session identifier"
                },
                "reason": {
                    "type": "string",
                    "description": "Optional cancellation reason"
                }
            },
            "required": ["agent_id"]
        }
    }));

    json!({ "tools": tools })
}

