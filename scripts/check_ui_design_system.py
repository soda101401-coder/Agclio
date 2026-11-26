#!/usr/bin/env python3
"""Static UI Design System V1 compliance audit for Agclio.

Scans retained UI modules for raw Material3 primitives that have V1 Ds* equivalents
and reports per-module counts plus documented exceptions.
"""

from __future__ import annotations

import pathlib
import re
import sys

ROOT = pathlib.Path(__file__).resolve().parent.parent

RETAINED_MODULES = [
    "app",
    "core-ui-components",
    "core-terminal-view",
    "feature-chat",
    "feature-settings",
    "feature-files",
    "feature-ide",
    "feature-run",
    "feature-notes",
]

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


def scan() -> int:
    total = 0
    for mod in RETAINED_MODULES:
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
    return 0


if __name__ == "__main__":
    sys.exit(scan())
