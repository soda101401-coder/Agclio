#!/usr/bin/env python3
"""Static UI Design System V1 compliance audit for Agclio.

Scans retained UI modules for raw Material3 primitives that have V1 Ds* equivalents
and reports per-module counts.
"""

from __future__ import annotations

import argparse
from collections import Counter, defaultdict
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

LEGACY_PATTERN = re.compile(
    r"(?<!Ds)(?<!fun\s)\b(AlertDialog|ModalBottomSheet|DropdownMenu|OutlinedTextField|FilledTonalButton|OutlinedButton|TextButton|Button|Switch|Checkbox|RadioButton|Slider|TopAppBar|CenterAlignedTopAppBar|SmallTopAppBar|MediumTopAppBar|LargeTopAppBar|HorizontalDivider)\s*\("
)

RETIRED_WRAPPER_PATTERN = re.compile(
    r"\b(SettingsFormDialog|SettingsDetailRow|SettingsRadioGroup|SettingsGroupCard|"
    r"SettingsKeyValueCard|SettingsInsetBlock|SettingsSegments|SettingsSectionTitle|"
    r"AgentModeSetting|DsContentSheet|DsUsageMeter|DsCollapsibleSearchBar|"
    r"DsJellyCollapsibleSearchBar|DsIndeterminateProgress|"
    r"dsCardElevationShadow|dsFloatingControlBorder|dsSubtleSpecularHighlight|dsFloatingInnerRim)\s*(?:\(|\{)"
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
    r"rememberInfiniteTransition|animateItem|withFrameMillis|withFrameNanos|animateTo|animateScrollTo|"
    r"tween|spring|keyframes|CubicBezierEasing|fadeIn|fadeOut|scaleIn|scaleOut|slideIn\w*|slideOut\w*|"
    r"expandVertically|shrinkVertically|CircularProgressIndicator|LinearProgressIndicator)"
    r"\s*(?:<[^>\n]+>)?\s*(?:\(|\{)"
)

# Narrow guard for duplicate local motion parameters. Native/custom renderers
# may document exceptions; other primitives remain review candidates.
LOCAL_MOTION_SPEC = re.compile(
    r"\b(?:tween\s*(?:<[^>\n]+>)?\s*\(\s*(?:durationMillis\s*=\s*)?\d[\d_]*\b|"
    r"CubicBezierEasing\s*\(\s*[-+]?(?:\d+(?:\.\d*)?|\.\d+)[fF]?|"
    r"spring\s*(?:<[^>\n]+>)?\s*\(\s*(?:dampingRatio|stiffness)\s*=\s*[-+]?(?:\d+(?:\.\d*)?|\.\d+)[fF]?)"
)
MOTION_REFERENCE = re.compile(r"\bAppMotion\.((?:Durations|Easings|Springs|Transitions)\.\w+|\w+)\b")
MOTION_OWNER = "core-designsystem/src/main/kotlin/com/agclio/theme/AppMotion.kt"


def motion_findings(path: str, source: str) -> list[tuple[str, str, int]]:
    if path == MOTION_OWNER or not path.endswith(".kt"):
        return []
    if source_kind(path) != "ui" and path.split("/", 1)[0] not in PUBLIC_UI_MODULES:
        return []
    code = kotlin_code(source)
    lines = source.splitlines()
    local = {m.start(): m for m in LOCAL_MOTION_SPEC.finditer(code)}
    result = []
    for match in MOTION_REVIEW_PATTERN.finditer(code):
        number = code.count("\n", 0, match.start()) + 1
        current = lines[number - 1]
        previous = lines[number - 2] if number > 1 else ""
        if current.strip().startswith("import ") or NATIVE_REASON.search(current) or (
            previous.strip().startswith("//") and NATIVE_REASON.search(previous)
        ):
            continue
        spec = local.get(match.start())
        if spec is not None:
            # Normalize line breaks so formatting alone is not a new violation.
            snippet = re.sub(r"\s+", "", spec.group())
            result.append(("motion:local-spec", snippet, number))
        else:
            result.append(("review:motion", match.group().strip(), number))
    return result


def scan_motion_review() -> None:
    print("\n=== Motion audit (lexical candidates; counts are not migration percentages) ===")
    totals = Counter()
    for mod in RETAINED_MODULES:
        counts = Counter()
        for kt in sorted((ROOT / mod / "src" / "main").rglob("*.kt")):
            path = kt.relative_to(ROOT).as_posix()
            source = kt.read_text(encoding="utf-8", errors="ignore")
            if source_kind(path) != "ui" and mod not in PUBLIC_UI_MODULES:
                continue
            counts["files"] += 1
            refs = MOTION_REFERENCE.findall(kotlin_code(source)) if path != MOTION_OWNER else []
            if refs:
                counts["direct_ref_files"] += 1
                counts["direct_refs"] += len(refs)
            hits = motion_findings(path, source)
            if hits:
                counts["candidate_files"] += 1
            for kind, snippet, number in hits:
                counts[kind] += 1
                print(f"  {path}:{number}: {kind}: {snippet}")
        if counts:
            print(f"{mod}: {counts['files']} files; {counts['direct_ref_files']} direct-reference files; "
                  f"{counts['direct_refs']} references; {counts['candidate_files']} candidate files; "
                  f"{counts['motion:local-spec']} local specs; {counts['review:motion']} review calls")
            totals.update(counts)
    print("TOTAL: " + ", ".join(f"{key}={value}" for key, value in sorted(totals.items())))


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
            for lineno, line in enumerate(text.splitlines(), 1):
                stripped = line.strip()
                if stripped.startswith("//") or stripped.startswith("*") or stripped.startswith("import "):
                    continue
                for m in LEGACY_PATTERN.finditer(line):
                    sym = m.group(1)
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
    print(f"\nTOTAL remaining raw Material3 primitive calls: {total}")
    scan_color_review()
    scan_motion_review()
    return 0



# New call sites outside the design system must reuse its components, or explain
# a genuinely different native/rendering contract on the call site itself.
# Raw Dialog( / androidx.compose.ui.window.Dialog( outside core-designsystem/ must use
# DsFullScreenDialog or DsModalDialog; deprecated DsContentDialog( must use DsBottomSheet or DsConfirmDialog.
SURFACE_PATTERN = re.compile(r"\b(Surface|Card|ElevatedCard|OutlinedCard|Dialog|Popup)\s*(?:\(|\{)")
DEPRECATED_DIALOG_PATTERN = re.compile(r"\b(DsContentDialog)\s*\(")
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



ROW_START_PATTERN = re.compile(r"\bRow\s*(?:\(|\{)")
DS_BUTTON_PATTERN = re.compile(r"\bDsButton\s*\(")
SHEET_START_PATTERN = re.compile(r"\b(?:DsBottomSheet|SettingsSheet|DsSnapBottomSheet|DsContentSheet)\s*\(")
CLOSE_BUTTON_PATTERN = re.compile(r"""(?:text\s*=\s*"关闭"|R\.string\.accounts_ui_close)""")


def settings_layout_findings(path: str, source: str) -> list[tuple[str, str, int]]:
    """Enforce settings overlay & button-budget guardrails (diff-gated for new violations)."""
    if not path.endswith(".kt") or path.startswith("core-designsystem/"):
        return []
    lines = source.splitlines()
    hits: list[tuple[str, str, int]] = []
    is_settings = path.startswith("feature-settings/") and "/ui/" in path

    # 1. Forbid piling 2+ DsButton calls inside a single Row in feature-settings.
    if is_settings:
        i = 0
        while i < len(lines):
            line = lines[i]
            prev = lines[i - 1] if i > 0 else ""
            native = bool(NATIVE_REASON.search(line) or (prev.strip().startswith("//") and NATIVE_REASON.search(prev)))
            stripped = line.strip()
            if not stripped.startswith(("//", "*", "import ")) and not native and ROW_START_PATTERN.search(stripped):
                depth = 0
                started = False
                btn_lines: list[tuple[int, str]] = []
                j = i
                while j < len(lines) and j - i < 80:
                    cur = lines[j].split("//", 1)[0]
                    for ch in cur:
                        if ch == "{":
                            depth += 1
                            started = True
                        elif ch == "}":
                            depth -= 1
                    if DS_BUTTON_PATTERN.search(cur):
                        btn_lines.append((j + 1, lines[j].strip()))
                    if started and depth <= 0:
                        break
                    j += 1
                if len(btn_lines) >= 2:
                    hits.append(("settings:button-pile", btn_lines[1][1], btn_lines[1][0]))
                    i = j + 1
                    continue
            i += 1

    # 3. Forbid redundant Close DsButton directly inside DsBottomSheet / SettingsSheet.
    if "/ui/" in path:
        i = 0
        while i < len(lines):
            stripped = lines[i].strip()
            if not stripped.startswith(("//", "*", "import ")) and SHEET_START_PATTERN.search(stripped):
                depth = 0
                started = False
                j = i
                while j < len(lines) and j - i < 120:
                    cur = lines[j]
                    for ch in cur.split("//", 1)[0]:
                        if ch == "{":
                            depth += 1
                            started = True
                        elif ch == "}":
                            depth -= 1
                    if DS_BUTTON_PATTERN.search(cur):
                        window = "\n".join(lines[j:min(len(lines), j + 6)])
                        if CLOSE_BUTTON_PATTERN.search(window):
                            hits.append(("sheet:close-button", cur.strip(), j + 1))
                    if started and depth <= 0:
                        break
                    j += 1
                i = j + 1
                continue
            i += 1

    return hits


TOPBAR_EDGE_CALL = re.compile(r"\b(dsTopEdgeMaterial|dsEdgeMaterial)\s*\(")
PAGE_FRAME_CALL = re.compile(r"\bDsPageFrame\s*\(")
BACKDROP_FALSE = re.compile(r"\bbackdrop\s*=\s*false\b")
EDGE_TOP = re.compile(r"\bedge\s*=\s*DsEdge\.Top\b")
OVERLAY_HEADER_FALSE = re.compile(r"\boverlayHeader\s*=\s*false\b")


def _extract_call_args(code: str, open_paren: int) -> tuple[str, int]:
    depth = 0
    for idx in range(open_paren, len(code)):
        ch = code[idx]
        if ch == "(":
            depth += 1
        elif ch == ")":
            depth -= 1
            if depth == 0:
                return code[open_paren + 1:idx], idx
    return code[open_paren + 1:], len(code) - 1


def _has_native_exemption(lines: list[str], start_line: int, end_line: int) -> bool:
    if start_line > 1:
        prev = lines[start_line - 2]
        if prev.strip().startswith("//") and NATIVE_REASON.search(prev):
            return True
    for line in lines[start_line - 1:end_line]:
        if NATIVE_REASON.search(line):
            return True
    return False


EXPANDABLE_SELECTOR_DEPRECATED = re.compile(r"\bChatExpandableSelectorRow\s*\(")
EXPANDABLE_SETTINGS_ROW = re.compile(r"\bDsExpandableSettingsRow\s*\(")
SINGLE_CHOICE_CONTROL = re.compile(
    r"\b(?:DsAdaptiveSlidingSelector|DsSlidingSelector|SettingsSegments|AgentModeSetting|DsAnchoredChoiceRow|DsOptionRow|DsSelectionSheet|DsRadioButton)\s*\("
)
DS_RADIO_BUTTON = re.compile(r"\bDsRadioButton\s*\(")
SLIDING_SELECTOR_CALL = re.compile(r"\b(?:DsAdaptiveSlidingSelector|DsSlidingSelector)\s*\(")
SLIDER_SEPARATOR = re.compile(
    r"\b(?:Text|DsSectionHeader|SettingsSection|DsHairlineDivider|DsInsetDivider|DsSettingsDivider|DsToggleRow|DsSwitch|DsTextField|DsAnchoredChoiceRow|DsOptionRow|DsSettingsRow)\s*\("
)
FLOW_ROW_START = re.compile(r"\bFlowRow\s*(?:\(|\{)")
DS_PRESET_CHIP = re.compile(r"\bDsPresetChip\s*\(")


def single_choice_findings(path: str, source: str) -> list[tuple[str, str, int]]:
    """Enforce the FlClash-aligned single-choice standard (2-5 DsOptionRow / anchored menu, >=6 DsSelectionSheet)."""
    if source_kind(path) != "ui" or path.startswith("core-designsystem/"):
        return []
    code_lines = kotlin_code(source).splitlines()
    lines = source.splitlines()
    hits: list[tuple[str, str, int]] = []
    is_settings = path.startswith("feature-settings/") and "/ui/" in path

    # 1. Deprecated folding single-choice wrapper & settings radio single-choice ban.
    for idx, cline in enumerate(code_lines, 1):
        if EXPANDABLE_SELECTOR_DEPRECATED.search(cline) and not _has_native_exemption(lines, idx, idx):
            hits.append(("choice:accordion-selector", lines[idx - 1].strip(), idx))
        if is_settings and DS_RADIO_BUTTON.search(cline) and not _has_native_exemption(lines, idx, idx):
            hits.append(("choice:settings-radio", lines[idx - 1].strip(), idx))

    # 2. Forbid DsExpandableSettingsRow wrapping a single-choice control, and flag FlowRow + DsPresetChip for review.
    for start_pat, inner_pat, kind, max_span in (
        (EXPANDABLE_SETTINGS_ROW, SINGLE_CHOICE_CONTROL, "choice:accordion-selector", 60),
        (FLOW_ROW_START, DS_PRESET_CHIP, "review:choice-preset-chip", 40),
    ):
        i = 0
        while i < len(code_lines):
            if start_pat.search(code_lines[i]):
                depth = 0
                started = False
                j = i
                while j < len(code_lines) and j - i < max_span:
                    for ch in code_lines[j]:
                        if ch == "{":
                            depth += 1
                            started = True
                        elif ch == "}":
                            depth -= 1
                    if j > i and inner_pat.search(code_lines[j]):
                        if not _has_native_exemption(lines, i + 1, j + 1):
                            hits.append((kind, lines[j].strip(), j + 1))
                        break
                    if started and depth <= 0:
                        break
                    j += 1
                i = j + 1
                continue
            i += 1

    # 3. Forbid stacking 2+ sliding selectors back-to-back in the same container without an intervening label/divider.
    depth = 0
    slider_at_depth: dict[int, int] = {}
    for idx, cline in enumerate(code_lines, 1):
        if SLIDING_SELECTOR_CALL.search(cline):
            if depth in slider_at_depth and not _has_native_exemption(lines, idx, idx):
                hits.append(("choice:stacked-sliders", lines[idx - 1].strip(), idx))
            slider_at_depth[depth] = idx
        elif SLIDER_SEPARATOR.search(cline):
            slider_at_depth.pop(depth, None)
        for ch in cline:
            if ch == "{":
                depth += 1
            elif ch == "}":
                slider_at_depth.pop(depth, None)
                depth = max(0, depth - 1)

    return hits


def topbar_findings(path: str, source: str) -> list[tuple[str, str, int]]:
    """Diff-gated guardrails for Telegram-style progressive top bars and scrims."""
    if source_kind(path) != "ui" or path.startswith("core-designsystem/"):
        return []
    code = kotlin_code(source)
    lines = source.splitlines()
    hits: list[tuple[str, str, int]] = []

    for match in TOPBAR_EDGE_CALL.finditer(code):
        name = match.group(1)
        args, end_idx = _extract_call_args(code, match.end() - 1)
        if not BACKDROP_FALSE.search(args):
            continue
        if name == "dsEdgeMaterial" and not EDGE_TOP.search(args):
            continue
        start_line = code.count("\n", 0, match.start()) + 1
        end_line = code.count("\n", 0, end_idx) + 1
        if _has_native_exemption(lines, start_line, end_line):
            continue
        hits.append(("topbar:opaque-scrim", lines[start_line - 1].strip(), start_line))

    for match in PAGE_FRAME_CALL.finditer(code):
        args, end_idx = _extract_call_args(code, match.end() - 1)
        if not OVERLAY_HEADER_FALSE.search(args):
            continue
        start_line = code.count("\n", 0, match.start()) + 1
        end_line = code.count("\n", 0, end_idx) + 1
        if _has_native_exemption(lines, start_line, end_line):
            continue
        hits.append(("topbar:non-overlay-frame", lines[start_line - 1].strip(), start_line))

    return hits


CONFIRM_DIALOG_CALL = re.compile(r"\bDsConfirmDialog\s*\(")
CONFIRM_FORM_CONTROL = re.compile(
    r"\b(?:DsTextField|DsPasswordField|DsStateTextField|DsFormFieldRow|DsPasswordFormFieldRow|"
    r"DsSearchField|DsCompactSearchField|DsAdaptiveSlidingSelector|DsSlidingSelector|"
    r"DsAnchoredChoiceRow|DsOptionRow|DsCheckbox|DsSwitch|DsSlider|DsNumberPicker)\s*\("
)
ANY_SHEET_CALL = re.compile(
    r"\b(?:DsBottomSheet|SettingsSheet|DsContentSheet|DsSnapBottomSheet|DsSelectionSheet|SettingsFormDialog)\s*\("
)
EXPANDABLE_CALL = re.compile(r"\b(?:DsExpandableContent|DsExpandableSettingsRow)\s*\(")
NAMED_CONTENT_LAMBDA = re.compile(r"\bcontent\s*=\s*\{")


def _extract_balanced_block(code: str, open_brace: int) -> tuple[str, int]:
    depth = 0
    for idx in range(open_brace, len(code)):
        ch = code[idx]
        if ch == "{":
            depth += 1
        elif ch == "}":
            depth -= 1
            if depth == 0:
                return code[open_brace + 1:idx], idx
    return code[open_brace + 1:], len(code) - 1


def _find_call_body(code: str, args: str, args_start: int, close_paren: int) -> tuple[str, int, int] | None:
    pos = close_paren + 1
    while pos < len(code) and code[pos].isspace():
        pos += 1
    if pos < len(code) and code[pos] == "{":
        body, end_pos = _extract_balanced_block(code, pos)
        return body, pos + 1, end_pos
    named = NAMED_CONTENT_LAMBDA.search(args)
    if named:
        brace_idx = args_start + named.end() - 1
        body, end_pos = _extract_balanced_block(code, brace_idx)
        return body, brace_idx + 1, end_pos
    return None


def _split_top_level_args(text: str) -> list[str]:
    items: list[str] = []
    depth = 0
    start = 0
    for idx, ch in enumerate(text):
        if ch in "([{":
            depth += 1
        elif ch in ")]}":
            depth = max(0, depth - 1)
        elif ch == "," and depth == 0:
            part = text[start:idx].strip()
            if part:
                items.append(part)
            start = idx + 1
    tail = text[start:].strip()
    if tail:
        items.append(tail)
    return items


def hierarchy_findings(path: str, source: str) -> list[tuple[str, str, int]]:
    """Enforce L0-L5 information hierarchy & container routing guardrails."""
    if source_kind(path) != "ui" or path.startswith("core-designsystem/"):
        return []
    code = kotlin_code(source)
    lines = source.splitlines()
    hits: list[tuple[str, str, int]] = []

    # 1. L2 vs L3: DsConfirmDialog allows 0-1 input field; >=2 form controls must move to a Sheet.
    for match in CONFIRM_DIALOG_CALL.finditer(code):
        open_paren = match.end() - 1
        args, close_paren = _extract_call_args(code, open_paren)
        body_info = _find_call_body(code, args, open_paren + 1, close_paren)
        if body_info is None:
            continue
        body, _, body_end = body_info
        controls = list(CONFIRM_FORM_CONTROL.finditer(body))
        if len(controls) >= 2:
            start_line = code.count("\n", 0, match.start()) + 1
            end_line = code.count("\n", 0, body_end) + 1
            if not _has_native_exemption(lines, start_line, end_line):
                hits.append(("confirm:form-content", lines[start_line - 1].strip(), start_line))

    # 2. L3/L4: Forbid uncontrolled nested Sheet stacking inside another Sheet body.
    reported_sheets: set[int] = set()
    for match in ANY_SHEET_CALL.finditer(code):
        if re.search(r"\bfun\s+$", code[max(0, match.start() - 16):match.start()]):
            continue
        open_paren = match.end() - 1
        args, close_paren = _extract_call_args(code, open_paren)
        body_info = _find_call_body(code, args, open_paren + 1, close_paren)
        if body_info is None:
            continue
        body, body_start, _ = body_info
        outer_line = code.count("\n", 0, match.start()) + 1
        for inner in ANY_SHEET_CALL.finditer(body):
            abs_pos = body_start + inner.start()
            if abs_pos in reported_sheets:
                continue
            inner_line = code.count("\n", 0, abs_pos) + 1
            if _has_native_exemption(lines, inner_line, inner_line) or _has_native_exemption(lines, outer_line, outer_line):
                continue
            reported_sheets.add(abs_pos)
            hits.append(("sheet:nested-sheet", lines[inner_line - 1].strip(), inner_line))

    # 3. L0: Forbid nested DsExpandableContent / DsExpandableSettingsRow (max 1 accordion level).
    reported_expandables: set[int] = set()
    for match in EXPANDABLE_CALL.finditer(code):
        if re.search(r"\bfun\s+$", code[max(0, match.start() - 16):match.start()]):
            continue
        open_paren = match.end() - 1
        args, close_paren = _extract_call_args(code, open_paren)
        body_info = _find_call_body(code, args, open_paren + 1, close_paren)
        if body_info is None:
            continue
        body, body_start, _ = body_info
        outer_line = code.count("\n", 0, match.start()) + 1
        for inner in EXPANDABLE_CALL.finditer(body):
            abs_pos = body_start + inner.start()
            if abs_pos in reported_expandables:
                continue
            inner_line = code.count("\n", 0, abs_pos) + 1
            if _has_native_exemption(lines, inner_line, inner_line) or _has_native_exemption(lines, outer_line, outer_line):
                continue
            reported_expandables.add(abs_pos)
            hits.append(("expandable:nested", lines[inner_line - 1].strip(), inner_line))

    # Note: Former rule 4 (choice:anchored-row-few-options) is retired under the FlClash-aligned
    # interaction grammar where 2-5 settings enums use DsOptionRow / anchored menus.

    return hits


def source_kind(path: str) -> str | None:
    if "/src/main/" not in path:
        return None
    if path.endswith(".xml") and re.search(r"/res/values[^/]*/", path):
        return "resource"
    if path.endswith(".kt"):
        return "ui" if "/ui/" in path or path.startswith("app/") else "backend"
    return None


HOST_EXECUTION_SYMBOLS = (
    "executeArgv", "executeArgvLive", "executeArgvWithInput",
    "executeCommand", "executeCommandLive", "executeScriptLive", "ProcessBuilder",
)
HOST_UI_MODULES = {"core-designsystem", "core-ui-components", "core-navigation", "core-terminal-view"}


def direct_host_execution(path: str, source: str) -> list[tuple[str, str, int]]:
    # Feature/UI modules issue Host/Rust intents, never spawn directly.
    # App also wires platform services, so distinguish UI entries rather than
    # treating an actual Android OS host as an Activity.
    module = path.split("/", 1)[0]
    if "/src/main/" not in path or not path.endswith(".kt"):
        return []
    code = kotlin_code(source)
    app_ui = module == "app" and (
        re.search(r"(?:Activity|Fragment|ViewModel|Screen|Dialog|Panel|Layout)\.kt$", path)
        or re.search(r"@(?:androidx\.compose\.runtime\.)?Composable\b|\b(?:ComponentActivity|AppCompatActivity|AndroidViewModel)\b", code)
    )
    if not (module.startswith("feature-") or module in HOST_UI_MODULES or "/ui/" in path or app_ui):
        return []
    symbols = {name: name for name in HOST_EXECUTION_SYMBOLS}
    runtimes = {"Runtime"}
    # An imported alias is not itself execution; its eventual call/reference is.
    for original, alias in re.findall(r"(?m)^\s*import\s+[\w.]+\.([\w]+)\s+as\s+([\w]+)\s*$", code):
        if original in symbols:
            symbols[alias] = symbols[original]
        if original == "Runtime":
            runtimes.add(alias)
    names = "|".join(re.escape(name) for name in sorted(symbols, key=len, reverse=True))
    call_pattern = re.compile(r"\b(" + names + r")\b\s*(?=\()|::\s*(" + names + r")\b")
    hits = []
    for match in call_pattern.finditer(code):
        symbol = symbols[match.group(1) or match.group(2)]
        if match.group(1) and re.search(r"\bfun\s+(?:[\w.]+\.)?$", code[:match.start()]):
            continue  # declaration, not execution
        hits.append(("host:ui-direct-exec", symbol, code.count("\n", 0, match.start()) + 1))
    runtime_names = "|".join(re.escape(name) for name in sorted(runtimes, key=len, reverse=True))
    runtime_exec = re.compile(
        r"\b(?:" + runtime_names + r")\s*\.\s*getRuntime\s*\(\s*\)"
        r"\s*(?:\.\s*exec\s*(?=\()|::\s*exec\b)"
    )
    for match in runtime_exec.finditer(code):
        hits.append(("host:ui-direct-exec", "Runtime.getRuntime().exec", code.count("\n", 0, match.start()) + 1))
    return sorted(hits, key=lambda hit: hit[2])


def check_host_boundary() -> int:
    # Full production tree every time, independent of the incremental UI rule.
    violations = 0
    scanned = 0
    for module in RETAINED_MODULES:
        for file in sorted((ROOT / module / "src" / "main").rglob("*.kt")):
            path = file.relative_to(ROOT).as_posix()
            scanned += 1
            for kind, symbol, line in direct_host_execution(path, file.read_text(encoding="utf-8")):
                print(f"{path}:{line}: {kind}: {symbol}")
                violations += 1
    print(f"Host execution boundary: {violations} violations across {scanned} production Kotlin files")
    return 1 if violations else 0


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
        if kind == "ui" and not path.startswith(("core-designsystem/",)) and not native:
            # Remove quoted strings and trailing comments before matching ordinary Kotlin calls.
            code = re.sub(r'"(?:\\.|[^"\\])*"', '""', line).split("//", 1)[0]
            for pattern in (LEGACY_PATTERN, SURFACE_PATTERN, DEPRECATED_DIALOG_PATTERN, RETIRED_WRAPPER_PATTERN):
                for match in pattern.finditer(code):
                    if re.search(r"\bfun\s*$", code[:match.start()]):
                        continue
                    if match.group(1) == "Surface" and re.search(r"android\.view\.$", code[:match.start()]):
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
    result.extend(direct_host_execution(path, source))
    result.extend(settings_layout_findings(path, source))
    result.extend(single_choice_findings(path, source))
    result.extend(topbar_findings(path, source))
    result.extend(hierarchy_findings(path, source))
    result.extend(motion_findings(path, source))
    return result


def new_findings(path: str, old: str, new: str, *, old_path: str | None = None) -> list[tuple[str, str, int]]:
    previous = Counter((kind, line) for kind, line, _ in findings(old_path or path, old))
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
    # Module moves are compared to their original path; unchanged UI is not a new violation.
    fields = iter(git("diff", "--name-status", "-z", "--find-renames", base, "HEAD").decode("utf-8").rstrip("\0").split("\0"))
    failures = 0
    for status in fields:
        if not status:
            continue
        old_path = path = next(fields)
        if status.startswith("R"):
            path = next(fields)
        if not source_kind(path):
            continue
        file = ROOT / path
        if not file.is_file():
            continue
        old = subprocess.run(["git", "show", f"{base}:{old_path}"], cwd=ROOT,
                             stdout=subprocess.PIPE, stderr=subprocess.DEVNULL)
        if old.returncode and git("ls-tree", "-r", "--name-only", base, "--", old_path).strip():
            raise RuntimeError(f"Cannot read baseline: {old_path}")
        for kind, line, number in new_findings(path, old.stdout.decode("utf-8"),
                                               file.read_text(encoding="utf-8"), old_path=old_path):
            review = kind == "emoji:backend" or kind.startswith("review:")
            print(f"{'REVIEW' if review else 'FAIL'} {path}:{number}: {kind}: {line}")
            if not review:
                failures += 1
    print(f"New UI violations: {failures}")
    return int(failures > 0)


def scan_extended() -> None:
    print("\n=== Existing UI component, semantic color and pictograph review ===")
    for mod in RETAINED_MODULES:
        for file in sorted((ROOT / mod / "src" / "main").rglob("*")):
            if not file.is_file():
                continue
            path = file.relative_to(ROOT).as_posix()
            if not source_kind(path):
                continue
            for kind, line, number in findings(path, file.read_text(encoding="utf-8")):
                print(f"  {path}:{number}: {kind}: {line}")


# A source-derived catalogue, not a parallel registration system. The scan is
# intentionally lexical: Kotlin overloads share a name and aliases / indirect
# calls need source review. No Gradle invocation or runtime instrumentation.
PUBLIC_UI_MODULES = {"core-designsystem", "core-ui-components", "core-navigation"}
COMPOSABLE_DECL = re.compile(
    r"(?m)^[ \t]*(?:(?:public|internal|private|protected|inline|suspend|tailrec|operator|infix|actual|expect)\s+)*"
    r"fun\s+(?:<[^>\n]+>\s+)?(?:[\w.]+\.)?([A-Z]\w*)\s*\("
)
ANY_DECL = re.compile(
    r"\bfun\s+(?:<[^>\n]+>\s+)?(?:[\w.]+\.)?([A-Z]\w*)\s*\("
)
PREVIEW_ANNOTATION = re.compile(r"(?m)^[ \t]*@(?:androidx\.compose\.ui\.tooling\.preview\.)?Preview\s*\(")
KOTLIN_NON_CODE = re.compile(
    r'"""[\s\S]*?"""|"(?:\\.|[^"\\])*"|' + r"'(?:\\.|[^'\\])'|//[^\n]*|/\*[\s\S]*?\*/"
)


def kotlin_code(source: str) -> str:
    # Preserve offsets / line numbers for navigation while masking literals and comments.
    return KOTLIN_NON_CODE.sub(lambda m: re.sub(r"[^\n]", " ", m.group()), source)


def component_declarations(source: str) -> list[tuple[str, int]]:
    code = kotlin_code(source)
    result = []
    for match in COMPOSABLE_DECL.finditer(code):
        declaration = match.group()
        if re.search(r"\b(?:private|internal|protected)\b", declaration):
            continue
        # The immediately preceding annotation block belongs to this declaration.
        before = code[:match.start()].rstrip()
        annotations = []
        for line in reversed(before.splitlines()):
            stripped = line.strip()
            if stripped.startswith("@"):
                annotations.append(stripped)
            elif stripped:
                break
        if any(re.match(r"@(?:androidx\.compose\.runtime\.)?Composable\b", a) for a in annotations):
            result.append((match.group(1), code.count("\n", 0, match.start()) + 1))
    return result


def component_references(source: str, names: set[str]) -> Counter:
    code = kotlin_code(source)
    # Declarations are not calls. Include fully-qualified and trailing-lambda calls.
    code = ANY_DECL.sub(lambda m: " " * len(m.group()), code)
    matches = re.finditer(r"\b([A-Z]\w*)\s*(?:\(|\{)", code)
    return Counter(m.group(1) for m in matches if m.group(1) in names)


def component_catalog() -> None:
    sources = {}
    definitions = defaultdict(list)
    previews = []
    for mod in RETAINED_MODULES:
        for file in sorted((ROOT / mod / "src" / "main").rglob("*.kt")):
            path = file.relative_to(ROOT).as_posix()
            source = file.read_text(encoding="utf-8")
            sources[path] = source
            if mod in PUBLIC_UI_MODULES:
                for name, line in component_declarations(source):
                    definitions[name].append((path, line))
        if mod in PUBLIC_UI_MODULES:
            for file in sorted((ROOT / mod / "src").rglob("*.kt")):
                path = file.relative_to(ROOT).as_posix()
                source = file.read_text(encoding="utf-8")
                count = len(PREVIEW_ANNOTATION.findall(kotlin_code(source)))
                if count:
                    previews.append((path, count))

    usages = defaultdict(Counter)
    names = set(definitions)
    for path, source in sources.items():
        for name, count in component_references(source, names).items():
            usages[name][path] += count

    print("\n=== Public UI component catalogue (source-derived; lexical references) ===")
    print(f"Public component names: {len(definitions)}")
    for name in sorted(definitions):
        refs = usages[name]
        owners = ", ".join(f"{path}:{line}" for path, line in definitions[name])
        modules = Counter()
        for path, count in refs.items():
            modules[path.split("/", 1)[0]] += count
        print(f"{name} | {sum(refs.values())} reference candidates in {len(refs)} files | {owners}")
        for mod, count in sorted(modules.items()):
            print(f"  {mod}: {count}")
        for path, count in sorted(refs.items()):
            print(f"    {path}: {count}")
    print("\n=== Motion standard references (source-derived; lexical, direct references only) ===")
    motion_refs = defaultdict(Counter)
    for path, source in sources.items():
        if path == MOTION_OWNER:
            continue
        for match in MOTION_REFERENCE.finditer(kotlin_code(source)):
            motion_refs[match.group(1)][path] += 1
    for symbol, refs in sorted(motion_refs.items()):
        print(f"AppMotion.{symbol} | {sum(refs.values())} references in {len(refs)} files")
        for path, count in sorted(refs.items()):
            print(f"    {path}: {count}")
    print("\n=== Existing Compose previews (open in Android Studio; no production entry) ===")
    for path, count in sorted(previews):
        print(f"  {path}: {count} @Preview annotations")
    print(f"Preview files: {len(previews)}; annotations: {sum(c for _, c in previews)}")


def self_test() -> None:
    path = "feature-chat/src/main/kotlin/com/agclio/ui/Test.kt"
    assert not findings(path, "DsButton(text = label, onClick = action)")
    assert len(findings(path, "val start = runtime::executeArgv")) == 1
    for symbol in ("executeArgvLive", "executeArgvWithInput", "executeCommandLive", "executeScriptLive"):
        assert direct_host_execution(path, f"runtime.{symbol}(args)"), symbol
        assert direct_host_execution(path, f"val operation = runtime::{symbol}"), symbol
    assert direct_host_execution(path, "java.lang.Runtime . getRuntime()\n.exec(argv)")
    assert direct_host_execution(path, "Runtime.getRuntime()::exec")
    assert not direct_host_execution(path, "val mem = Runtime.getRuntime().maxMemory()")
    assert not direct_host_execution(path, "fun accepts(builder: ProcessBuilder) {}")
    assert direct_host_execution(path, "import java.lang.ProcessBuilder as MyProcess\nMyProcess(argv)")
    assert not direct_host_execution(path, "import java.lang.ProcessBuilder as MyProcess\nfun accepts(builder: MyProcess) {}")
    assert direct_host_execution("core-terminal-view/src/main/kotlin/Terminal.kt", "runtime.executeArgvLive(argv)")
    assert direct_host_execution("app/src/main/java/com/agclio/MainActivity.kt", "class MainActivity : ComponentActivity() { fun f() = ProcessBuilder(argv) }")
    assert not direct_host_execution("app/src/main/java/com/agclio/AndroidCliHost.kt", "object AndroidCliHost { fun f() = runtime.executeArgv(argv) }")
    assert not direct_host_execution("feature-chat/src/test/kotlin/Test.kt", "ProcessBuilder(argv)")
    assert findings(path, "java.lang.ProcessBuilder(\nargv)")[0][:2] == ("host:ui-direct-exec", "ProcessBuilder")
    assert len(findings("feature-settings/src/main/kotlin/data/Installer.kt", "runtime.executeCommand(cmd)")) == 1
    assert len(findings(path, "import java.lang.ProcessBuilder as NativeProcess\nNativeProcess(argv)")) == 1
    assert findings(path, "// ui-native: unrelated\nruntime.executeArgv(argv)")[0][0] == "host:ui-direct-exec"
    assert not findings(path, '// executeCommand()\nval label = "ProcessBuilder"')
    assert not findings("core-platform/src/main/kotlin/data/WorkspaceGitHost.kt", "runtime.executeArgv(argv)")
    assert not new_findings(path, "runtime.executeArgv(argv)", "\nruntime.executeArgv(\nargv)")
    assert len(new_findings(path, "runtime.executeArgv(argv)", "runtime.executeArgv(old)\nruntime.executeArgv(new)")) == 1
    assert len(new_findings(path, "runtime.executeArgv(argv)", "runtime.executeArgv(argv)",
                            old_path="core-platform/src/main/kotlin/data/NativeHost.kt")) == 1
    assert len(findings(path, "Surface { Text(label) }\nButton(onClick = action) {}")) == 2
    assert len(findings(path, "Surface(color = fill) {}")) == 1
    assert not findings(path, "// ui-native: preserve platform window lifecycle\nDialog(onDismissRequest = close) {}")
    assert not findings(path, 'Log.d("TEST", "🔧")')
    assert not findings(path, 'val label = "Surface("')
    assert len(findings(path, 'Text("💬 Conversation")')) == 1
    assert not new_findings(path, "Button(onClick = action) {}", "\nButton(onClick = action) {}")
    assert len(new_findings(path, "", "Card() {}")) == 1
    assert not new_findings(path, "Card() {}", "Card() {}", old_path="core-terminal-view/src/main/kotlin/com/agclio/ui/components/Old.kt")
    assert len(new_findings(path, "Card() {}", "Card() {}\nButton(onClick = action) {}", old_path="core-terminal-view/src/main/kotlin/com/agclio/ui/components/Old.kt")) == 1
    assert len(new_findings(path, "Card() {}", "Card() {}", old_path="core-designsystem/src/main/kotlin/com/agclio/ui/designsystem/Old.kt")) == 1
    assert findings(path, "private fun LocalStatusCard() {}")[0][0] == "review:composite:LocalStatusCard"
    assert findings(path, "val color = AppColors.success")[0][0] == "review:semantic-color"
    assert not new_findings(path, "val color = AppColors.success", "val color = AppColors.success")
    assert not findings(path, "// ui-native: preserve ANSI palette\nval color = AppColors.success")
    resource = "core-ui-resources/src/main/res/values/strings.xml"
    assert len(findings(resource, '<string name="example">✅ Done</string>')) == 1
    assert findings("agent-providers/src/main/kotlin/Backend.kt", 'val text = "⚠️ Error"')[0][0] == "emoji:backend"
    sample = '@Composable\nfun DsExample() {}\n@Composable\nprivate fun LocalExample() {}\n// DsExample()\nval text = "DsExample()"\nDsExample()\nDsExample { }'
    assert component_declarations(sample) == [("DsExample", 2)]
    assert component_references(sample, {"DsExample"}) == Counter({"DsExample": 2})
    assert len(PREVIEW_ANNOTATION.findall(kotlin_code('@Preview(name = "Dark")\n@Composable\nfun Sample() {}'))) == 1
    assert findings(path, "val spec = tween(220)")[0][0] == "motion:local-spec"
    assert findings(path, "val spec = tween(durationMillis = 160)")[0][0] == "motion:local-spec"
    assert findings(path, "val spec = CubicBezierEasing(0.2f, 0f, 0f, 1f)")[0][0] == "motion:local-spec"
    assert findings(path, "val spec = spring(dampingRatio = 0.8f)")[0][0] == "motion:local-spec"
    assert findings(path, "val spec = tween(AppMotion.Durations.FAST)")[0][0] == "review:motion"
    assert not findings(path, "// ui-native: preserve platform gesture\nval spec = tween(220)")
    assert not findings(MOTION_OWNER, "val spec = tween(220)")
    assert not new_findings(path, "val spec = tween(220)", "\nval spec = tween(220)")
    assert MOTION_REFERENCE.findall(kotlin_code('AppMotion.Transitions.expand(false)\nAppMotion.disclosureRotation(true)\n// AppMotion.Durations.FAST')) == ["Transitions.expand", "disclosureRotation"]
    assert findings(path, "val spec = tween<Float>(\n    durationMillis = 220\n)")[0][0] == "motion:local-spec"
    assert findings(path, "val spec = spring<Float>(\n    dampingRatio = 0.8f\n)")[0][0] == "motion:local-spec"
    assert not new_findings(path, "val spec = tween(220)", "val spec = tween(\n 220\n)")
    assert findings(path, "modifier.animateItem()")[0][0] == "review:motion"
    assert findings(path, "withFrameMillis { clock = it }")[0][0] == "review:motion"
    assert not findings(path, 'val label = "tween(220)"')
    # Guardrails for DsContentDialog, raw Dialog / androidx.compose.ui.window.Dialog, and HorizontalDivider.
    ds_path = "core-designsystem/src/main/kotlin/com/agclio/ui/designsystem/Sample.kt"
    assert findings(path, "DsContentDialog(onDismiss = close) {}")[0][0] == "component:DsContentDialog"
    assert not findings(path, "// ui-native: legacy modal contract\nDsContentDialog(onDismiss = close) {}")
    assert not findings(ds_path, "DsContentDialog(onDismiss = close) {}")
    assert findings(path, "androidx.compose.ui.window.Dialog(onDismissRequest = close) {}")[0][0] == "component:Dialog"
    assert not findings(path, "DsFullScreenDialog(onDismissRequest = close) {}")
    assert not findings(path, "DsModalDialog(onDismissRequest = close) {}")
    assert not findings(ds_path, "androidx.compose.ui.window.Dialog(onDismissRequest = close) {}")
    assert findings(path, "HorizontalDivider()")[0][0] == "component:HorizontalDivider"
    assert findings(path, "androidx.compose.material3.HorizontalDivider()")[0][0] == "component:HorizontalDivider"
    assert not findings(path, "// ui-native: custom divider\nHorizontalDivider()")
    assert not findings(path, "DsHairlineDivider()\nDsInsetDivider()")
    assert not findings(ds_path, "HorizontalDivider()")
    # Guardrails for legacy Material3 top bars and progressive top-bar/scrim standard.
    assert findings(path, "SmallTopAppBar(title = { Text(label) })")[0][0] == "component:SmallTopAppBar"
    assert findings(path, "MediumTopAppBar(title = { Text(label) })")[0][0] == "component:MediumTopAppBar"
    assert findings(path, "LargeTopAppBar(title = { Text(label) })")[0][0] == "component:LargeTopAppBar"
    assert findings(path, "Modifier.dsTopEdgeMaterial(base = bg, backdrop = false)")[0][0] == "topbar:opaque-scrim"
    assert findings(path, "Modifier.dsEdgeMaterial(base = bg, edge = DsEdge.Top, backdrop = false)")[0][0] == "topbar:opaque-scrim"
    assert not findings(path, "Modifier.dsTopEdgeMaterial(base = bg, backdrop = true)")
    assert not findings(path, "Modifier.dsEdgeMaterial(base = bg, edge = DsEdge.Bottom, backdrop = false)")
    assert not findings(path, "// ui-native: opaque terminal header\nModifier.dsTopEdgeMaterial(base = bg, backdrop = false)")
    assert not findings(ds_path, "Modifier.dsTopEdgeMaterial(base = bg, backdrop = false)")
    assert findings(path, "DsPageFrame(overlayHeader = false) {}")[0][0] == "topbar:non-overlay-frame"
    assert findings(path, "DsPageFrame(\n    containerColor = bg,\n    overlayHeader = false\n) {}")[0][0] == "topbar:non-overlay-frame"
    assert not findings(path, "DsPageFrame(overlayHeader = true) {}")
    assert not findings(path, "// ui-native: WebView/canvas\nDsPageFrame(overlayHeader = false) {}")
    assert not findings(ds_path, "DsPageFrame(overlayHeader = false) {}")
    # Guardrails for the two-control single-choice iron rule.
    settings_path = "feature-settings/src/main/kotlin/com/agclio/ui/settings/SampleSettings.kt"
    assert findings(path, "ChatExpandableSelectorRow(title = t) {}")[0][0] == "choice:accordion-selector"
    assert not findings(path, "// ui-native: legacy compat\nChatExpandableSelectorRow(title = t) {}")
    assert findings(settings_path, "DsExpandableSettingsRow(title = t) {\n    DsAdaptiveSlidingSelector(items = list)\n}")[0][0] == "choice:accordion-selector"
    assert not findings(settings_path, "DsExpandableSettingsRow(title = t) {\n    DsToggleRow(title = a)\n}")
    assert not findings(settings_path, "// ui-native: custom accordion\nDsExpandableSettingsRow(title = t) {\n    DsAdaptiveSlidingSelector(items = list)\n}")
    assert findings(settings_path, "DsRadioButton(selected = true, onClick = onSelect)")[0][0] == "choice:settings-radio"
    assert not findings(settings_path, "// ui-native: radio needed\nDsRadioButton(selected = true, onClick = onSelect)")
    assert not findings(path, "DsRadioButton(selected = true, onClick = onSelect)")
    assert not findings(ds_path, "DsRadioButton(selected = true, onClick = onSelect)")
    stacked_src = "Column {\n    DsAdaptiveSlidingSelector(items = a)\n    DsAdaptiveSlidingSelector(items = b)\n}"
    assert findings(settings_path, stacked_src)[0][0] == "choice:stacked-sliders"
    separated_src = 'Column {\n    DsAdaptiveSlidingSelector(items = a)\n    Text("Second")\n    DsAdaptiveSlidingSelector(items = b)\n}'
    assert not findings(settings_path, separated_src)
    assert not findings(settings_path, "Column {\n    DsAdaptiveSlidingSelector(items = a)\n    // ui-native: independent rows\n    DsAdaptiveSlidingSelector(items = b)\n}")
    assert findings(settings_path, "FlowRow {\n    DsPresetChip(label = a)\n}")[0][0] == "review:choice-preset-chip"
    assert not findings(settings_path, "// ui-native: multi-tag filter\nFlowRow {\n    DsPresetChip(label = a)\n}")
    # Guardrails for L0-L5 information hierarchy & container routing standard.
    confirm_single_field = 'DsConfirmDialog(title = t, onConfirm = ok, onDismiss = close) {\n    DsTextField(value = v, onValueChange = set)\n}'
    assert not findings(path, confirm_single_field)
    confirm_multi_field = 'DsConfirmDialog(title = t, onConfirm = ok, onDismiss = close) {\n    DsTextField(value = a, onValueChange = setA)\n    DsTextField(value = b, onValueChange = setB)\n}'
    assert findings(path, confirm_multi_field)[0][0] == "confirm:form-content"
    confirm_mixed_field = 'DsConfirmDialog(title = t, onConfirm = ok, onDismiss = close) {\n    DsTextField(value = a, onValueChange = setA)\n    DsCheckbox(checked = c, onCheckedChange = setC)\n}'
    assert findings(path, confirm_mixed_field)[0][0] == "confirm:form-content"
    assert not findings(path, "// ui-native: legacy form dialog\n" + confirm_multi_field)
    assert not findings(ds_path, confirm_multi_field)
    nested_sheet = 'DsBottomSheet(onDismissRequest = close) {\n    DsBottomSheet(onDismissRequest = close2) { Text("x") }\n}'
    assert findings(path, nested_sheet)[0][0] == "sheet:nested-sheet"
    assert not any(k == "sheet:nested-sheet" for k, _, _ in findings(settings_path, 'internal fun SettingsSheet(onDismiss: () -> Unit) {\n    DsBottomSheet(onDismiss = onDismiss) { Text("x") }\n}'))
    assert not findings(path, 'DsBottomSheet(onDismissRequest = close) {\n    // ui-native: 2-layer independent modal edit task\n    DsSnapBottomSheet(onDismissRequest = close2) { Text("x") }\n}')
    assert findings(path, 'DsSnapBottomSheet(onDismissRequest = close) {\n    DsButton(text = "关闭", onClick = close)\n}')[0][0] == "sheet:close-button"
    nested_expandable = 'DsExpandableContent(expanded = a) {\n    DsExpandableContent(expanded = b) { Text("x") }\n}'
    assert findings(path, nested_expandable)[0][0] == "expandable:nested"
    assert not findings(path, 'DsExpandableContent(expanded = a) {\n    Text("x")\n}')
    assert not findings(path, 'DsExpandableContent(expanded = a) {\n    // ui-native: dynamic nested preview\n    DsExpandableContent(expanded = b) { Text("x") }\n}')
    few_anchored = 'DsAnchoredChoiceRow(title = t, options = listOf(DsSegmentOption("a", "A"), DsSegmentOption("b", "B"), DsSegmentOption("c", "C")), selected = s, onSelect = set)'
    assert not findings(settings_path, few_anchored)
    five_anchored = 'DsAnchoredChoiceRow(title = t, options = listOf(DsSegmentOption("a", "A"), DsSegmentOption("b", "B"), DsSegmentOption("c", "C"), DsSegmentOption("d", "D"), DsSegmentOption("e", "E")), selected = s, onSelect = set)'
    assert not findings(settings_path, five_anchored)
    dynamic_anchored = 'DsAnchoredChoiceRow(title = t, options = items.map { DsSegmentOption(it, it) }, selected = s, onSelect = set)'
    assert not findings(settings_path, dynamic_anchored)
    option_row = 'DsOptionRow(title = t, selectedLabel = "A", options = listOf(DsOptionItem("a", "A"), DsOptionItem("b", "B"), DsOptionItem("c", "C")), selected = s, onSelect = set)'
    assert not findings(settings_path, option_row)
    assert findings(settings_path, "DsExpandableSettingsRow(title = t) {\n    " + option_row + "\n}")[0][0] == "choice:accordion-selector"
    assert not findings(settings_path, 'Column {\n    DsAdaptiveSlidingSelector(items = a)\n    ' + option_row + '\n    DsAdaptiveSlidingSelector(items = b)\n}')
    confirm_with_option_row = 'DsConfirmDialog(title = t, onConfirm = ok, onDismiss = close) {\n    DsTextField(value = a, onValueChange = setA)\n    DsOptionRow(title = t, selectedLabel = "A", options = opts, selected = s, onSelect = set)\n}'
    assert findings(path, confirm_with_option_row)[0][0] == "confirm:form-content"
    assert findings(settings_path, "DsExpandableSettingsRow(title = t) {\n    DsSelectionSheet(title = t, items = items, onSelect = set, onDismiss = close)\n}")[0][0] == "choice:accordion-selector"
    assert findings(path, 'DsBottomSheet(onDismissRequest = close) {\n    DsSelectionSheet(title = t, items = items, onSelect = set, onDismiss = close2)\n}')[0][0] == "sheet:nested-sheet"
    assert findings(settings_path, 'SettingsFormDialog(title = t, onDismiss = close) { Text("x") }')[0][0] == "component:SettingsFormDialog"
    assert findings(settings_path, 'SettingsSegments(opts, selected) {}')[0][0] == "component:SettingsSegments"
    assert findings(path, 'DsContentSheet(title = t, closeLabel = c, onDismiss = close) { Text("x") }')[0][0] == "component:DsContentSheet"
    print("UI check self-tests passed")




DOC_SYMBOL_PATTERN = re.compile(
    r"\b(?:Modifier\.)?((?:Ds|ds|Settings|AppMotion|AppColors|Local|AgclioDesign|Chat|TopBar)[A-Za-z0-9_]*(?:\.[A-Za-z0-9_]+)*)\b"
)
DOC_BACKTICK_PATTERN = re.compile(r"`([^`\n]+)`")
DOC_LINK_PATTERN = re.compile(r"\[[^\]]+\]\(([^)\s]+)\)")
DOC_HEADING_PATTERN = re.compile(r"^#{1,6}\s+(.+?)\s*$")
DOC_BANNED_ALLOWLIST = {
    "DsContentDialog",
    "TopAppBar",
    "CenterAlignedTopAppBar",
    "SmallTopAppBar",
    "MediumTopAppBar",
    "LargeTopAppBar",
    "AlertDialog",
    "ModalBottomSheet",
    "Dialog",
    "Popup",
    "Surface",
}


def _github_heading_slug(heading: str) -> str:
    # GitHub-compatible slug for ASCII + CJK headings
    cleaned = re.sub(r"`", "", heading).strip().lower()
    cleaned = re.sub(r"[^\w\s\-\u4e00-\u9fff]", "", cleaned)
    cleaned = re.sub(r"\s+", "-", cleaned)
    return cleaned


def _collect_doc_headings(md_path: Path) -> set[str]:
    slugs: set[str] = set()
    counts: Counter = Counter()
    for line in md_path.read_text(encoding="utf-8").splitlines():
        m = DOC_HEADING_PATTERN.match(line)
        if not m:
            continue
        base = _github_heading_slug(m.group(1))
        if not base:
            continue
        idx = counts[base]
        counts[base] += 1
        slugs.add(base if idx == 0 else f"{base}-{idx}")
    return slugs


def _collect_kotlin_identifiers() -> tuple[set[str], set[str]]:
    file_stems: set[str] = set()
    code_tokens: set[str] = set()
    token_re = re.compile(r"\b[A-Za-z_][A-Za-z0-9_]*\b")
    for kt in ROOT.rglob("*.kt"):
        if "/build/" in kt.as_posix():
            continue
        file_stems.add(kt.stem)
        cleaned = kotlin_code(kt.read_text(encoding="utf-8", errors="ignore"))
        code_tokens.update(token_re.findall(cleaned))
    return file_stems, code_tokens


def check_docs() -> int:
    doc_files = [ROOT / "docs/ui-design-system-v1.md"] + sorted((ROOT / "docs/ui").glob("*.md"))
    link_files = [ROOT / "AGENTS.md"] + doc_files
    file_stems, code_tokens = _collect_kotlin_identifiers()

    symbol_errors: list[str] = []
    for md in doc_files:
        rel = md.relative_to(ROOT).as_posix()
        for lineno, line in enumerate(md.read_text(encoding="utf-8").splitlines(), 1):
            for span in DOC_BACKTICK_PATTERN.findall(line):
                for raw in DOC_SYMBOL_PATTERN.findall(span):
                    if raw.endswith("_"):
                        continue
                    parts = raw.split(".")
                    root_sym = parts[0]
                    leaf_sym = parts[-1]
                    if root_sym in DOC_BANNED_ALLOWLIST or leaf_sym in DOC_BANNED_ALLOWLIST:
                        continue
                    root_ok = root_sym in code_tokens or root_sym in file_stems
                    leaf_ok = leaf_sym in code_tokens or leaf_sym in file_stems
                    if not (root_ok and leaf_ok):
                        symbol_errors.append(f"{rel}:{lineno}: unresolved UI doc symbol `{raw}`")

    heading_cache: dict[Path, set[str]] = {}
    link_errors: list[str] = []
    for md in link_files:
        rel = md.relative_to(ROOT).as_posix()
        for lineno, line in enumerate(md.read_text(encoding="utf-8").splitlines(), 1):
            for target in DOC_LINK_PATTERN.findall(line):
                if target.startswith(("http://", "https://", "mailto:")):
                    continue
                path_part, _, anchor = target.partition("#")
                resolved = (md.parent / path_part).resolve() if path_part else md.resolve()
                if not resolved.exists():
                    link_errors.append(f"{rel}:{lineno}: broken link target `{target}`")
                    continue
                if anchor and resolved.suffix == ".md":
                    slugs = heading_cache.setdefault(resolved, _collect_doc_headings(resolved))
                    if anchor not in slugs:
                        link_errors.append(f"{rel}:{lineno}: broken anchor `#{anchor}` in `{target}`")

    if symbol_errors or link_errors:
        for err in symbol_errors + link_errors:
            print(f"FAIL {err}")
        print(f"UI doc check failed: {len(symbol_errors)} symbol error(s), {len(link_errors)} link error(s)")
        return 1
    print(f"UI doc check passed: {len(doc_files)} UI docs verified (0 dead symbols, 0 broken links)")
    return 0


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--base", help="Fail on newly introduced UI violations relative to this Git commit")
    parser.add_argument("--self-test", action="store_true")
    parser.add_argument("--host-only", action="store_true", help="Fail on direct UI/feature execution anywhere in the production tree")
    parser.add_argument("--review", action="store_true", help="Report existing composite and semantic review candidates without failing")
    parser.add_argument("--catalog", action="store_true", help="Print public component definitions, reference candidates and preview locations")
    parser.add_argument("--motion", action="store_true", help="Print per-module motion candidates and direct reference counts")
    parser.add_argument("--check-docs", action="store_true", help="Verify UI doc symbols against Kotlin sources and validate Markdown links/anchors")
    args = parser.parse_args()
    if args.self_test:
        self_test()
    if args.host_only:
        sys.exit(check_host_boundary())
    if args.check_docs:
        sys.exit(check_docs())
    if args.base:
        sys.exit(check_regressions(args.base))
    if args.catalog:
        component_catalog()
    if args.motion:
        scan_motion_review()
    if args.review:
        scan_extended()
    elif not args.self_test and not args.catalog and not args.motion and not args.check_docs:
        scan()
        scan_extended()

