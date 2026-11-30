# Native memory integration

The Android app manages shared instructions and explicit memory sharing. The CLI owns its native memory generation, history, compaction and file formats. The existing Rust public memory service remains the owner of persisted public memories.

## Implemented

- `GlobalContext.prepare` separates prompt construction from delivery bookkeeping. Normal backend behavior remains compatible.
- ACP ordinary prompts receive configured global context at the native send boundary; raw slash commands, attachment-only prompts and steering are not rewritten. The local transcript keeps the original user text. Delivery state is scoped by runtime/provider/app session/native session and recorded after an end-turn result.
- Paseo ordinary prompts receive explicit global user instructions only, not Android runtime/file facts. Delivery state is scoped by server and formal conversation ID; rejected or queued sends do not mark delivery.
- The public memory screen links to Claude Code's existing native memory page. A user can explicitly copy a visible native note to the same local project's public memory store. The source is fetched again, checked for changes and scope, kept unchanged, and the copy is passive. Identical existing project text is skipped. No automatic private memory transfer or extra model invocation is enabled.

- Codex memory settings now expose explicit local native `memory/status` and `thread/memory/read` queries using the existing App Server binding. Older CLI RPC errors remain visible; missing summaries are not treated as disabled with certainty. No memory reset, generation, file rewriting, or automatic summary sharing. The summary may include knowledge beyond the active project and is not automatically classified as project memory.

- Public project memory can be explicitly published as a bounded reference-only managed block in the project's native AGENTS.md. Reuses the existing runtime-aware native configuration reader and compare-and-write path; no note body, global memory, model call, MCP server, automatic Git commit, or automatic distribution. The user selects references and previews the old and new block, including removal. Source records, local runtime HOME readability and destination revision are checked again at publication. Native discovery, permissions and refresh remain CLI-owned; Claude requires an explicit native import where applicable. Filenames may still be visible in Git, and published references are not an access-control boundary.

- Project publication now reads existing managed references to restore the selection, exposes missing references for cleanup, and permits reopening the current project even if all notes were deleted. An additive AGY-specific GEMINI.md target reuses the same preview/CAS writer; duplicated managed references across AGENTS.md and GEMINI.md are rejected before writing. This is native instruction routing, not file access control. AGY loads both files; cross-file edits are not a single transaction.

- Claude-specific knowledge is now published to the fixed project-local `.claude/rules/agclio-project-memory.md` using the existing native file snapshot/CAS writer. The project binding is required, symlinked parent directories are rejected on inspection and before save, and public-versus-dedicated duplicate references are checked on preview and publication. Neither CLAUDE.md nor the native automatic memory store is rewritten. Claude's AGENTS.md loading depends on version and project-instruction settings; the UI points to the native @AGENTS.md import where needed. Codex override files are intentionally not created because they replace the normal AGENTS.md for that directory. OpenCode supports additive configured instructions, but its CLAUDE.md fallback is not a private Claude-only route.

## Further work

Codex native memory controls and selective export, AGY learning import, OpenCode additive configured instruction management, optional Claude native import management, remaining per-Agent distribution and automatic index refresh, account-level provenance, conflict-aware syncing, and a complete unified UI remain separate tasks. Do not turn on legacy auto-injection or sync to simulate these capabilities. Existing public memory storage is environment-scoped, not proof of native account ownership; no automatic cross-account copying.

References: https://github.com/dyoshikawa/rulesync ; https://github.com/basicmachines-co/basic-memory ; https://code.claude.com/docs/en/memory ; https://github.com/openai/codex/tree/main/codex-rs/memories .

No build, CI or runtime test was initiated. The added source test covers prepare, delivery bookkeeping, user-text collapse and changed instructions; ACP/Paseo and storage integration still require device verification.
