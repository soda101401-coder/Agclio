#!/usr/bin/env python3
"""Static architecture guardrails and ratchets for Agclio (`rust` branch).

Enforces AGENTS.md and docs/ARCHITECTURE.md invariants mechanically:
  1. `max-lines` ratchet: main Kotlin/Rust source files target 300-600 lines,
     soft cap 800, hard red line 1,000. Existing files >800 lines are tracked
     in `scripts/architecture_ratchet_baseline.json` and may only shrink; no
     new file may exceed 800 lines.
  2. `host-boundary` strict check: `core-platform` may not import UI, provider
     business layers, or Wire/Protobuf types; `LocalServerRustHost.kt` and
     `LocalServerHostBridge.kt` must dispatch per-CLI lifecycle through
     `ManagedCliLifecycleRegistry` instead of referencing per-CLI singletons.
  3. `ui-proto-boundary` ratchet: tracks UI modules depending on
     `:protocol-agy-proto` or importing `exa.*` / `com.squareup.wire` so that
     legacy protobuf usage only decreases until retired.
  4. `proto-retirement` ratchet: tracks repo-wide `:protocol-agy-proto` Gradle
     dependencies and main Kotlin files referencing `exa.*_pb` / `com.squareup.wire`
     so protobuf retirement only moves forward across every module.
  5. `provider-branch-leak` ratchet: tracks `ProviderId.*` branches in
     `RustAgentChatBackend.kt` and per-provider backend references in
     `ChatViewModel.kt` so UI/bridge branching only shrinks.
  6. `workspace-manifest` strict check: verifies Gradle modules and Cargo
     workspace crates exist on disk.

Usage:
  python3 scripts/check_architecture.py                 # CI / dev ratchet check
  python3 scripts/check_architecture.py --summary       # Print metrics + check
  python3 scripts/check_architecture.py --prune         # Shrink baseline after cleanup
"""

from __future__ import annotations

import argparse
import json
import os
import pathlib
import re
import sys
from typing import Any

ROOT = pathlib.Path(__file__).resolve().parent.parent
BASELINE_PATH = ROOT / "scripts" / "architecture_ratchet_baseline.json"

SOFT_LINE_LIMIT = 800
HARD_LINE_LIMIT = 1000

SKIP_DIRS = {"build", ".gradle", "target", ".git", "third_party", "generated", "output"}

UI_MODULE_PREFIXES = ("feature-",)
UI_EXTRA_MODULES = {"core-ui-components", "core-designsystem"}

HOST_FORBIDDEN_IMPORTS = re.compile(
    r"^\s*import\s+(?:"
    r"exa\.|"
    r"com\.squareup\.wire\.|"
    r"ai\.antigem\.ui\.|"
    r"ai\.antigem\.data\.agent\.(?:agy|claude|codex|dsh|opencode|team|paseo|acp)\."
    r")",
    re.MULTILINE,
)

HOST_CLI_SINGLETONS = re.compile(
    r"\b(?:RustCodexRuntime|RustOpenCodeRuntime|RustClaudeRuntime|"
    r"DshLocalRuntime|RustPaseoRuntime|RustAgyHubRuntime|RustAcpRuntime)\b"
)

UI_PROTO_REF = re.compile(
    r"(?:^\s*import\s+(?:exa\.|com\.squareup\.wire\.)|\bexa\.[a-z0-9_]+_pb\.)",
    re.MULTILINE,
)
GRADLE_PROTO_DEP = re.compile(r'project\(\s*":protocol-agy-proto"\s*\)')

RUST_BACKEND_PATH = "core-bridge/src/main/kotlin/ai/antigem/data/session/RustAgentChatBackend.kt"
CHAT_VM_PATH = "feature-chat/src/main/kotlin/ai/antigem/ui/chat/ChatViewModel.kt"
PROVIDER_ID_REF = re.compile(r"\bProviderId\.(?:AGY|CLAUDE|CODEX|OPENCODE|DSH|ACP|PASEO)\b")
CHAT_VM_BACKEND_REF = re.compile(
    r"\b(?:codexBackend|claudeBackend|openCodeBackend|dshBackend|acpBackend|paseoBackend|agyBackend)\b"
)


def strip_kotlin_comments(text: str) -> str:
    text = re.sub(r"/\*.*?\*/", "", text, flags=re.DOTALL)
    return re.sub(r"//[^\n]*", "", text)


def strip_kotlin_comments_and_strings(text: str) -> str:
    text = strip_kotlin_comments(text)
    text = re.sub(r'""".*?"""', '""', text, flags=re.DOTALL)
    return re.sub(r'"(?:\\.|[^"\\\n])*"', '""', text)


def is_main_source(rel: str) -> bool:
    if "/test/" in rel or "/androidTest/" in rel:
        return False
    name = pathlib.Path(rel).name
    if name.endswith("_tests.rs") or name == "tests.rs" or "/tests/" in rel:
        return False
    return rel.endswith(".kt") or rel.endswith(".rs")


def iter_main_sources() -> list[tuple[str, pathlib.Path]]:
    found: list[tuple[str, pathlib.Path]] = []
    for dirpath, dirnames, filenames in os.walk(ROOT):
        dirnames[:] = sorted(d for d in dirnames if d not in SKIP_DIRS)
        base = pathlib.Path(dirpath)
        for name in sorted(filenames):
            if not (name.endswith(".kt") or name.endswith(".rs")):
                continue
            path = base / name
            rel = path.relative_to(ROOT).as_posix()
            if is_main_source(rel):
                found.append((rel, path))
    return found


def collect_max_lines() -> dict[str, int]:
    oversized: dict[str, int] = {}
    for rel, path in iter_main_sources():
        lines = sum(1 for _ in path.open("r", encoding="utf-8", errors="ignore"))
        if lines > SOFT_LINE_LIMIT:
            oversized[rel] = lines
    return dict(sorted(oversized.items()))


def check_host_boundary() -> list[str]:
    violations: list[str] = []
    platform_main = ROOT / "core-platform" / "src" / "main"
    if platform_main.is_dir():
        for kt in sorted(platform_main.rglob("*.kt")):
            rel = kt.relative_to(ROOT).as_posix()
            text = kt.read_text(encoding="utf-8", errors="ignore")
            for match in HOST_FORBIDDEN_IMPORTS.finditer(text):
                lineno = text.count("\n", 0, match.start()) + 1
                violations.append(f"{rel}:{lineno}: forbidden host import `{match.group(0).strip()}`")

    for guarded in (
        "core-platform/src/main/kotlin/ai/antigem/data/local/LocalServerRustHost.kt",
        "core-platform/src/main/kotlin/ai/antigem/data/local/LocalServerHostBridge.kt",
    ):
        path = ROOT / guarded
        if not path.is_file():
            continue
        code = strip_kotlin_comments(path.read_text(encoding="utf-8", errors="ignore"))
        for match in HOST_CLI_SINGLETONS.finditer(code):
            violations.append(
                f"{guarded}: direct per-CLI runtime reference `{match.group(0)}`; "
                f"route through ManagedCliLifecycleRegistry instead"
            )
    return violations


def collect_ui_proto_boundary() -> dict[str, Any]:
    gradle_deps: list[str] = []
    kotlin_files: list[str] = []
    for child in sorted(ROOT.iterdir()):
        if not child.is_dir():
            continue
        mod = child.name
        if not (mod.startswith(UI_MODULE_PREFIXES) or mod in UI_EXTRA_MODULES):
            continue
        gradle_file = child / "build.gradle.kts"
        if gradle_file.is_file():
            gtext = gradle_file.read_text(encoding="utf-8", errors="ignore")
            if GRADLE_PROTO_DEP.search(gtext):
                gradle_deps.append(gradle_file.relative_to(ROOT).as_posix())
        main_dir = child / "src" / "main"
        if main_dir.is_dir():
            for kt in sorted(main_dir.rglob("*.kt")):
                code = strip_kotlin_comments_and_strings(kt.read_text(encoding="utf-8", errors="ignore"))
                if UI_PROTO_REF.search(code):
                    kotlin_files.append(kt.relative_to(ROOT).as_posix())
    return {
        "gradle_deps": sorted(gradle_deps),
        "kotlin_files": sorted(kotlin_files),
    }


def collect_proto_retirement() -> dict[str, Any]:
    gradle_deps: list[str] = []
    kotlin_files: list[str] = []
    for child in sorted(ROOT.iterdir()):
        if not child.is_dir() or child.name in SKIP_DIRS or child.name == "protocol-agy-proto":
            continue
        gradle_file = child / "build.gradle.kts"
        if gradle_file.is_file():
            gtext = gradle_file.read_text(encoding="utf-8", errors="ignore")
            if GRADLE_PROTO_DEP.search(gtext):
                gradle_deps.append(gradle_file.relative_to(ROOT).as_posix())
        main_dir = child / "src" / "main"
        if main_dir.is_dir():
            for kt in sorted(main_dir.rglob("*.kt")):
                code = strip_kotlin_comments_and_strings(kt.read_text(encoding="utf-8", errors="ignore"))
                if UI_PROTO_REF.search(code):
                    kotlin_files.append(kt.relative_to(ROOT).as_posix())
    return {
        "gradle_deps": sorted(gradle_deps),
        "kotlin_files": sorted(kotlin_files),
    }


def collect_provider_branch_leak() -> dict[str, int]:
    counts: dict[str, int] = {}
    rb = ROOT / RUST_BACKEND_PATH
    if rb.is_file():
        code = strip_kotlin_comments(rb.read_text(encoding="utf-8", errors="ignore"))
        counts[RUST_BACKEND_PATH] = len(PROVIDER_ID_REF.findall(code))
    vm = ROOT / CHAT_VM_PATH
    if vm.is_file():
        code = strip_kotlin_comments(vm.read_text(encoding="utf-8", errors="ignore"))
        counts[CHAT_VM_PATH] = len(CHAT_VM_BACKEND_REF.findall(code))
    return counts


def check_workspace_manifests() -> list[str]:
    violations: list[str] = []
    settings = ROOT / "settings.gradle.kts"
    if settings.is_file():
        text = settings.read_text(encoding="utf-8", errors="ignore")
        overrides = dict(
            re.findall(r'project\(":([^"]+)"\)\.projectDir\s*=\s*file\("([^"]+)"\)', text)
        )
        for mod in re.findall(r'include\(":([^"]+)"\)', text):
            target = ROOT / overrides.get(mod, mod)
            if not target.is_dir():
                violations.append(f"settings.gradle.kts: declared module `:{mod}` missing at `{target.relative_to(ROOT)}`")

    cargo = ROOT / "native" / "Cargo.toml"
    if cargo.is_file():
        text = cargo.read_text(encoding="utf-8", errors="ignore")
        m = re.search(r"members\s*=\s*\[([^\]]+)\]", text, flags=re.DOTALL)
        if m:
            for member in re.findall(r'"([^"]+)"', m.group(1)):
                crate_dir = ROOT / "native" / member
                if not (crate_dir / "Cargo.toml").is_file():
                    violations.append(f"native/Cargo.toml: workspace member `{member}` missing Cargo.toml")
    return violations


def build_snapshot() -> dict[str, Any]:
    return {
        "schema_version": 1,
        "soft_line_limit": SOFT_LINE_LIMIT,
        "hard_line_limit": HARD_LINE_LIMIT,
        "max_lines": collect_max_lines(),
        "ui_proto_boundary": collect_ui_proto_boundary(),
        "proto_retirement": collect_proto_retirement(),
        "provider_branch_leak": collect_provider_branch_leak(),
    }


def compare_with_baseline(current: dict[str, Any], baseline: dict[str, Any]) -> tuple[list[str], list[str]]:
    errors: list[str] = []
    prunable: list[str] = []

    # 1. max-lines ratchet
    base_lines: dict[str, int] = baseline.get("max_lines", {})
    curr_lines: dict[str, int] = current["max_lines"]
    for rel, count in curr_lines.items():
        if rel not in base_lines:
            severity = "HARD RED-LINE (>1000)" if count > HARD_LINE_LIMIT else "soft cap (>800)"
            errors.append(f"[max-lines] NEW file exceeds {severity}: {rel} ({count} lines)")
        elif count > base_lines[rel]:
            errors.append(
                f"[max-lines] File grew above baseline: {rel} ({base_lines[rel]} -> {count} lines); "
                f"split by responsibility instead of growing oversized files"
            )
        elif count < base_lines[rel]:
            prunable.append(f"[max-lines] {rel}: {base_lines[rel]} -> {count} lines")
    for rel in sorted(set(base_lines) - set(curr_lines)):
        prunable.append(f"[max-lines] {rel}: retired from >800 list (was {base_lines[rel]} lines)")

    # 2. ui-proto-boundary ratchet
    base_ui = baseline.get("ui_proto_boundary", {})
    curr_ui = current["ui_proto_boundary"]
    for field in ("gradle_deps", "kotlin_files"):
        bset = set(base_ui.get(field, []))
        cset = set(curr_ui.get(field, []))
        for added in sorted(cset - bset):
            errors.append(f"[ui-proto-boundary:{field}] NEW protobuf coupling in UI: {added}")
        for removed in sorted(bset - cset):
            prunable.append(f"[ui-proto-boundary:{field}] removed: {removed}")

    # 3. repo-wide proto-retirement ratchet
    if "proto_retirement" in baseline:
        base_proto = baseline["proto_retirement"]
        curr_proto = current["proto_retirement"]
        for field in ("gradle_deps", "kotlin_files"):
            bset = set(base_proto.get(field, []))
            cset = set(curr_proto.get(field, []))
            for added in sorted(cset - bset):
                errors.append(f"[proto-retirement:{field}] NEW protobuf coupling: {added}")
            for removed in sorted(bset - cset):
                prunable.append(f"[proto-retirement:{field}] retired: {removed}")

    # 4. provider-branch-leak ratchet
    base_pb: dict[str, int] = baseline.get("provider_branch_leak", {})
    curr_pb: dict[str, int] = current["provider_branch_leak"]
    for rel, count in curr_pb.items():
        limit = base_pb.get(rel, 0)
        if count > limit:
            errors.append(f"[provider-branch-leak] {rel} increased: {limit} -> {count}")
        elif count < limit:
            prunable.append(f"[provider-branch-leak] {rel} decreased: {limit} -> {count}")

    return errors, prunable


def prune_baseline(current: dict[str, Any], baseline: dict[str, Any]) -> dict[str, Any]:
    """Shrink baseline entries toward current values without ever raising limits."""
    base_lines: dict[str, int] = baseline.get("max_lines", {})
    curr_lines: dict[str, int] = current["max_lines"]
    pruned_lines = {
        rel: min(base_lines[rel], curr_lines[rel])
        for rel in sorted(curr_lines)
        if rel in base_lines
    }

    base_ui = baseline.get("ui_proto_boundary", {})
    curr_ui = current["ui_proto_boundary"]
    pruned_ui = {
        field: sorted(set(base_ui.get(field, [])) & set(curr_ui.get(field, [])))
        for field in ("gradle_deps", "kotlin_files")
    }

    curr_proto = current["proto_retirement"]
    if "proto_retirement" in baseline:
        base_proto = baseline["proto_retirement"]
        pruned_proto = {
            field: sorted(set(base_proto.get(field, [])) & set(curr_proto.get(field, [])))
            for field in ("gradle_deps", "kotlin_files")
        }
    else:
        pruned_proto = curr_proto

    base_pb: dict[str, int] = baseline.get("provider_branch_leak", {})
    curr_pb: dict[str, int] = current["provider_branch_leak"]
    pruned_pb = {
        rel: min(base_pb.get(rel, 0), curr_pb[rel])
        for rel in sorted(curr_pb)
    }

    return {
        "schema_version": 1,
        "soft_line_limit": SOFT_LINE_LIMIT,
        "hard_line_limit": HARD_LINE_LIMIT,
        "max_lines": pruned_lines,
        "ui_proto_boundary": pruned_ui,
        "proto_retirement": pruned_proto,
        "provider_branch_leak": pruned_pb,
    }


def print_summary(snapshot: dict[str, Any]) -> None:
    lines = snapshot["max_lines"]
    kt_over800 = [k for k in lines if k.endswith(".kt")]
    rs_over800 = [k for k in lines if k.endswith(".rs")]
    kt_over1000 = [k for k in kt_over800 if lines[k] > HARD_LINE_LIMIT]
    rs_over1000 = [k for k in rs_over800 if lines[k] > HARD_LINE_LIMIT]
    print("=== Agclio Architecture Audit Summary ===")
    print(f"  Kotlin main files >800 / >1000: {len(kt_over800)} / {len(kt_over1000)}")
    print(f"  Rust   main files >800 / >1000: {len(rs_over800)} / {len(rs_over1000)}")
    ui = snapshot["ui_proto_boundary"]
    print(f"  UI modules depending on :protocol-agy-proto: {len(ui['gradle_deps'])} gradle, {len(ui['kotlin_files'])} kotlin files")
    repo_proto = snapshot["proto_retirement"]
    print(f"  Repo-wide :protocol-agy-proto usage: {len(repo_proto['gradle_deps'])} gradle, {len(repo_proto['kotlin_files'])} kotlin files")
    for rel, count in snapshot["provider_branch_leak"].items():
        print(f"  Provider branch count ({pathlib.Path(rel).name}): {count}")


def main() -> int:
    parser = argparse.ArgumentParser(description="Agclio static architecture ratchet check.")
    parser.add_argument("--summary", action="store_true", help="Print current architecture metrics.")
    parser.add_argument("--prune", action="store_true", help="Shrink baseline for fixed items (never raises caps).")
    parser.add_argument("--init-baseline", action="store_true", help="Write initial baseline snapshot.")
    args = parser.parse_args()

    snapshot = build_snapshot()
    strict_errors = check_host_boundary() + check_workspace_manifests()

    if args.init_baseline:
        if strict_errors:
            print("Cannot initialize baseline while strict boundary checks fail:", file=sys.stderr)
            for err in strict_errors:
                print(f"  ERROR: {err}", file=sys.stderr)
            return 1
        BASELINE_PATH.write_text(json.dumps(snapshot, indent=2, ensure_ascii=False) + "\n", encoding="utf-8")
        print(f"Initialized baseline at {BASELINE_PATH.relative_to(ROOT).as_posix()}")
        print_summary(snapshot)
        return 0

    if not BASELINE_PATH.is_file():
        print(f"Missing baseline: {BASELINE_PATH.relative_to(ROOT).as_posix()} (run with --init-baseline)", file=sys.stderr)
        return 1

    baseline = json.loads(BASELINE_PATH.read_text(encoding="utf-8"))
    if args.prune:
        updated = prune_baseline(snapshot, baseline)
        BASELINE_PATH.write_text(json.dumps(updated, indent=2, ensure_ascii=False) + "\n", encoding="utf-8")
        print(f"Pruned baseline at {BASELINE_PATH.relative_to(ROOT).as_posix()}")
        baseline = updated

    ratchet_errors, prunable = compare_with_baseline(snapshot, baseline)
    all_errors = strict_errors + ratchet_errors

    if args.summary or all_errors:
        print_summary(snapshot)

    if prunable:
        print("\nPrunable improvements (run `python3 scripts/check_architecture.py --prune` to lock in):")
        for item in prunable[:20]:
            print(f"  OK: {item}")
        if len(prunable) > 20:
            print(f"  ... +{len(prunable) - 20} more")

    if all_errors:
        print(f"\nArchitecture check FAILED ({len(all_errors)} violation(s)):", file=sys.stderr)
        for err in all_errors:
            print(f"  ERROR: {err}", file=sys.stderr)
        return 1

    print("Architecture check PASSED (0 strict violations, 0 ratchet regressions).")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
