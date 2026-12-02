#!/usr/bin/env python3
"""Static UI Design System V1 compliance audit for Agclio.

Scans retained UI modules for raw Material3 primitives that have V1 Ds* equivalents
and reports per-module counts plus documented exceptions.
"""

from __future__ import annotations

import argparse
from collections import Counter
import pathlib
import re
import subprocess
import sys

ROOT = pathlib.Path(__file__).resolve().parent.parent

# Discover production modules, including new features; do not depend on a frozen list.
RETAINED_MODULES = sorted(
    p.name for p in ROOT.iterdir()
    if (p / "build.gradle.kts").is_file() and (p / "src" / "main").is_dir()
)

# Documented exceptions (each justified by platform/engine/IME constraints):
# - LocalTerminalDialog.kt: non-focusable DropdownMenu preserves native PTY IME focus.
# - ChoiceQuestionnaireCard.kt: OutlinedTextField(TextFieldState) preserves Chinese IME composing state.
# - ExplorerDialogs.kt: OutlinedTextField(TextFieldValue) pre-selects filename stem without extension.
# - ModelChoiceSheet.kt: ModalBottomSheet uses composerWidth sheetMaxWidth & zero contentWindowInsets.
# - ChatTopBar.kt / CodeBlock.kt / IdeScreen.kt: specialized custom top bars with bespoke layouts.
DOCUMENTED_EXCEPTIONS = {
    "core-terminal-view/src/main/kotlin/ai/antigem/ui/components/LocalTerminalDialog.kt": {"DropdownMenu"},
    "core-ui-components/src/main/kotlin/ai/antigem/ui/components/ChoiceQuestionnaireCard.kt": {"OutlinedTextField"},
    "core-ui-components/src/main/kotlin/ai/antigem/ui/components/CodeBlock.kt": {"TopAppBar"},
    "feature-chat/src/main/kotlin/ai/antigem/ui/chat/ChatTopBar.kt": {"TopAppBar"},
    "feature-files/src/main/kotlin/ai/antigem/ui/files/ExplorerDialogs.kt": {"OutlinedTextField"},
    "feature-ide/src/main/kotlin/ai/antigem/ui/ide/IdeScreen.kt": {"TopAppBar"},
    "feature-settings/src/main/kotlin/ai/antigem/ui/models/ModelChoiceSheet.kt": {"ModalBottomSheet"},
}

LEGACY_PATTERN = re.compile(
    r"(?<!Ds)(?<!fun\s)\b(AlertDialog|ModalBottomSheet|DropdownMenu|OutlinedTextField|FilledTonalButton|OutlinedButton|TextButton|Button|Switch|Checkbox|RadioButton|Slider|TopAppBar|CenterAlignedTopAppBar)\s*\("
)


# Review candidates, not automatic violations: branding, native renderers and semantic colors may be intentional.
COLOR_REVIEW_PATTERN = re.compile(
    r"\b(?:contentColor|containerColor|textColor|selectedContentColor|unselectedContentColor|tint|color)\s*=\s*"
    r"(?:Color\.(?:White|Black|Gray|Transparent)|Color\(0x[0-9A-Fa-f]+\)|AppColors\.[A-Za-z_][A-Za-z_0-9]*)"
)

def scan_color_review() -> None:
    print("\n=== Explicit foreground/background color review candidates ===")
    for mod in RETAINED_MODULES:
        for kt in sorted((ROOT / mod / "src" / "main").rglob("*.kt")):
            for lineno, line in enumerate(kt.read_text(encoding="utf-8", errors="ignore").splitlines(), 1):
                if line.strip().startswith(("//", "*", "import ")):
                    continue
                for match in COLOR_REVIEW_PATTERN.finditer(line):
                    print(f"  {kt.relative_to(ROOT).as_posix()}:{lineno}: {match.group(0)}")

# Motion calls are review candidates, not violations: native gestures, media, and
# the approved Agent execution renderer can legitimately use dedicated animation.
MOTION_REVIEW_PATTERN = re.compile(
    r"\b(?:AnimatedVisibility|AnimatedContent|animateContentSize|animate\w+AsState|"
    r"rememberInfiniteTransition|tween|spring|keyframes|CircularProgressIndicator|LinearProgressIndicator)\s*\("
)

def scan_motion_review() -> None:
    print("\n=== Motion review candidates ===")
    for mod in RETAINED_MODULES + ["core-ui-theme", "core-navigation"]:
        for kt in sorted((ROOT / mod / "src" / "main").rglob("*.kt")):
            text = kt.read_text(encoding="utf-8", errors="ignore")
            matches = [
                f"{lineno}:{match.group(0).strip()}"
                for lineno, line in enumerate(text.splitlines(), 1)
                if not line.strip().startswith(("//", "*", "import "))
                for match in MOTION_REVIEW_PATTERN.finditer(line)
            ]
            if matches:
                common = "AppMotion" in text
                reduced = "reducedMotion" in text or "LocalReducedMotion" in text
                print(f"  {kt.relative_to(ROOT).as_posix()}: shared={common}, reduced={reduced}; " + ", ".join(matches))

def scan() -> int:
    total = 0
    for mod in RETAINED_MODULES:
        if mod == "core-designsystem":
            continue
        src = ROOT / mod / "src" / "main"
        if not src.exists():
            continue
        hits: list[tuple[str, str, int]] = []
        for kt in sorted(src.rglob("*.kt")):
            rel = kt.relative_to(ROOT).as_posix()
            text = kt.read_text(encoding="utf-8", errors="ignore")
            allowed = DOCUMENTED_EXCEPTIONS.get(rel, set())
            for lineno, line in enumerate(text.splitlines(), 1):
                stripped = line.strip()
                if stripped.startswith("//") or stripped.startswith("*") or stripped.startswith("import "):
                    continue
                for m in LEGACY_PATTERN.finditer(line):
                    sym = m.group(1)
                    if sym in allowed:
                        continue
                    hits.append((rel, sym, lineno))
        print(f"=== {mod}: {len(hits)} remaining raw Material3 primitive calls ===")
        by_file: dict[str, list[str]] = {}
        for rel, sym, lineno in hits:
            by_file.setdefault(rel, []).append(f"{sym}:{lineno}")
        for rel, items in sorted(by_file.items(), key=lambda kv: -len(kv[1])):
            preview = ", ".join(items[:8])
            suffix = f" (+{len(items) - 8} more)" if len(items) > 8 else ""
            print(f"  {len(items):3d}  {rel}  [{preview}{suffix}]")
        total += len(hits)
    print(f"\nTOTAL remaining raw Material3 primitive calls (excluding documented exceptions): {total}")
    scan_color_review()
    scan_motion_review()
    return 0



# New call sites outside the design system must reuse its components, or explain
# a genuinely different native/rendering contract on the call site itself.
SURFACE_PATTERN = re.compile(r"\b(Surface|Card|ElevatedCard|OutlinedCard|Dialog|Popup)\s*(?:\(|\{)")
EMOJI_PATTERN = re.compile(
    r"[\U0001F300-\U0001FAFF\u2600-\u26FF\u2700-\u27BF\uFE0F]"
)
NATIVE_REASON = re.compile(r"//\s*ui-native:\s*\S")
LOG_PATTERN = re.compile(r"\b(?:Log\.[vdiew]|logger\.\w+)\s*\(")

# Review-only: specialized feature compositions and native renderers can be legitimate.
# Report local composite declarations and direct semantic color assignments so migration
# candidates remain visible beyond raw Material3 calls.
COMPOSITE_REVIEW_PATTERN = re.compile(
    r"\bfun\s+([A-Z]\w*(?:Card|Dialog|Sheet|Selector|StatusPill|Badge|Progress|Spinner|Indicator|Popover|Toolbar|Header))\s*\("
)
SEMANTIC_REVIEW_PATTERN = re.compile(
    r"\b(?:AppColors\.(?:success|danger|warning|error)|QuotaGreen|"
    r"(?:AgentRunPhase|ExecutionState|LocalServerStatus|RuntimeHostPhase|ToolSemanticCategory)\.\w+"
    r"[^\n]*->[^\n]*(?:Color|colorScheme|\.success|\.error|\.warning|\.interaction))\b"
)
CANONICAL_STATUS_FILES = {"RuntimeStatusPresentation.kt", "AgentExecutionGroup.kt"}


def source_kind(path: str) -> str | None:
    if "/src/main/" not in path:
        return None
    if path.endswith(".xml") and re.search(r"/res/values[^/]*/", path):
        return "resource"
    if path.endswith(".kt"):
        return "ui" if "/ui/" in path or path.startswith("app/") else "backend"
    return None


def findings(path: str, source: str) -> list[tuple[str, str, int]]:
    kind = source_kind(path)
    if kind is None:
        return []
    result = []
    previous = ""
    for number, line in enumerate(source.splitlines(), 1):
        stripped = line.strip()
        native = bool(NATIVE_REASON.search(line) or (previous.strip().startswith("//") and NATIVE_REASON.search(previous)))
        previous = line
        if not stripped or stripped.startswith(("//", "*", "/*", "import ", "<!--")):
            continue
        if kind == "ui" and not path.startswith(("core-designsystem/", "core-ui-theme/")) and not native:
            # Remove quoted strings and trailing comments before matching ordinary Kotlin calls.
            code = re.sub(r'"(?:\\.|[^"\\])*"', '""', line).split("//", 1)[0]
            for pattern in (LEGACY_PATTERN, SURFACE_PATTERN):
                for match in pattern.finditer(code):
                    if re.search(r"\bfun\s*$", code[:match.start()]):
                        continue
                    result.append(("component:" + match.group(1), stripped, number))
            if not path.startswith("core-navigation/"):
                for match in COMPOSITE_REVIEW_PATTERN.finditer(code):
                    result.append(("review:composite:" + match.group(1), stripped, number))
                if pathlib.PurePosixPath(path).name not in CANONICAL_STATUS_FILES:
                    if SEMANTIC_REVIEW_PATTERN.search(code) or COLOR_REVIEW_PATTERN.search(code):
                        result.append(("review:semantic-color", stripped, number))
        # Backend strings may be protocol data, raw logs or generated messages;
        # report separately rather than treating them as known UI violations.
        if EMOJI_PATTERN.search(line) and not LOG_PATTERN.search(line) and not native:
            if kind == "resource" or (kind in ("ui", "backend") and '"' in line):
                result.append(("emoji:" + kind, stripped, number))
    return result


def new_findings(path: str, old: str, new: str) -> list[tuple[str, str, int]]:
    previous = Counter((kind, line) for kind, line, _ in findings(path, old))
    added = []
    for kind, line, number in findings(path, new):
        key = kind, line
        if previous[key]:
            previous[key] -= 1
        else:
            added.append((kind, line, number))
    return added


def git(*args: str) -> bytes:
    return subprocess.check_output(["git", *args], cwd=ROOT)


def check_regressions(base: str) -> int:
    # Fail on an invalid baseline instead of silently passing.
    git("rev-parse", "--verify", base + "^{commit}")
    paths = git("diff", "--name-only", "-z", "--no-renames", base, "HEAD").decode("utf-8").split("\0")
    failures = 0
    for path in paths:
        if not source_kind(path):
            continue
        file = ROOT / path
        if not file.is_file():
            continue
        old = subprocess.run(["git", "show", f"{base}:{path}"], cwd=ROOT,
                             stdout=subprocess.PIPE, stderr=subprocess.DEVNULL)
        if old.returncode and git("ls-tree", "-r", "--name-only", base, "--", path).strip():
            raise RuntimeError(f"Cannot read baseline: {path}")
        for kind, line, number in new_findings(path, old.stdout.decode("utf-8"),
                                               file.read_text(encoding="utf-8")):
            review = kind == "emoji:backend" or kind.startswith("review:")
            print(f"{'REVIEW' if review else 'FAIL'} {path}:{number}: {kind}: {line}")
            if not review:
                failures += 1
    print(f"New UI violations: {failures}")
    return int(failures > 0)


def scan_extended() -> None:
    print("\n=== Direct surfaces and embedded pictograph review (including backend / resources) ===")
    for mod in RETAINED_MODULES:
        for file in sorted((ROOT / mod / "src" / "main").rglob("*")):
            if not file.is_file():
                continue
            path = file.relative_to(ROOT).as_posix()
            if not source_kind(path):
                continue
            for kind, line, number in findings(path, file.read_text(encoding="utf-8")):
                if kind.startswith(("emoji:", "review:")) or kind in (
                    "component:Surface", "component:Card", "component:ElevatedCard",
                    "component:OutlinedCard", "component:Dialog", "component:Popup"
                ):
                    print(f"  {path}:{number}: {kind}: {line}")


def self_test() -> None:
    path = "feature-chat/src/main/kotlin/ai/antigem/ui/Test.kt"
    assert not findings(path, "DsButton(text = label, onClick = action)")
    assert len(findings(path, "Surface { Text(label) }\nButton(onClick = action) {}")) == 2
    assert len(findings(path, "Surface(color = fill) {}")) == 1
    assert not findings(path, "// ui-native: preserve platform window lifecycle\nDialog(onDismissRequest = close) {}")
    assert not findings(path, 'Log.d("TEST", "🔧")')
    assert not findings(path, 'val label = "Surface("')
    assert len(findings(path, 'Text("💬 Conversation")')) == 1
    assert not new_findings(path, "Button(onClick = action) {}", "\nButton(onClick = action) {}")
    assert len(new_findings(path, "", "Card() {}")) == 1
    assert findings(path, "private fun LocalStatusCard() {}")[0][0] == "review:composite:LocalStatusCard"
    assert findings(path, "val color = AppColors.success")[0][0] == "review:semantic-color"
    assert not new_findings(path, "val color = AppColors.success", "val color = AppColors.success")
    assert not findings(path, "// ui-native: preserve ANSI palette\nval color = AppColors.success")
    resource = "core-ui-resources/src/main/res/values/strings.xml"
    assert len(findings(resource, '<string name="example">✅ Done</string>')) == 1
    assert findings("agent-providers/src/main/kotlin/Backend.kt", 'val text = "⚠️ Error"')[0][0] == "emoji:backend"
    print("UI check self-tests passed")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--base", help="Fail on newly introduced UI violations relative to this Git commit")
    parser.add_argument("--self-test", action="store_true")
    parser.add_argument("--review", action="store_true", help="Report existing composite and semantic review candidates without failing")
    args = parser.parse_args()
    if args.self_test:
        self_test()
    if args.base:
        sys.exit(check_regressions(args.base))
    if args.review:
        scan_extended()
    elif not args.self_test:
        scan()
        scan_extended()

