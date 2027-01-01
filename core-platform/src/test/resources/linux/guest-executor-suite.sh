#!/bin/sh
# Unified Linux guest verification and benchmark entrypoint for Agclio APP.
# --executor only labels the current guest. Verify the active executor and host
# bindings separately; a local file probe cannot validate CLI chat or restart.
# Provide existing, empty, disposable directories. For the agent probe, export
# the active DSH_HOME and use: mktemp -d "$DSH_HOME/.agclio-probe-XXXXXX"
# Usage:
#   sh guest-executor-suite.sh --executor <agclio_rt|agclio_rt_baseline|crest|burrow|root|proot> \
#       [--bind-dir <empty-dir>] [--agent-data-dir <empty-dir>] [--ro-dir <ro-dir>] \
#       [--profile smoke|core|extended] [--skip-bench] [--direct-dns-approved] [--json-out <file>]
set -u

SCRIPT_DIR=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
EXECUTOR=""
BIND_DIR=""
AGENT_DIR=""
RO_DIR=""
SKIP_BENCH=0
DIRECT_DNS=0
JSON_OUT=""
PROFILE=core

usage() {
    cat >&2 <<'EOF'
Usage: sh guest-executor-suite.sh --executor <agclio_rt|crest|burrow|root|proot>
       [--bind-dir <empty-dir>] [--agent-data-dir <empty-dir>] [--ro-dir <ro-dir>]
       [--profile smoke|core|extended] [--skip-bench] [--direct-dns-approved] [--json-out <file>]
EOF
    exit 2
}

while [ "$#" -gt 0 ]; do
    case "$1" in
        --executor)
            shift
            [ "$#" -gt 0 ] || usage
            EXECUTOR=$1
            ;;
        --bind-dir)
            shift
            [ "$#" -gt 0 ] && [ -n "$1" ] || usage
            BIND_DIR=$1
            ;;
        --agent-data-dir)
            shift
            [ "$#" -gt 0 ] && [ -n "$1" ] || usage
            AGENT_DIR=$1
            ;;
        --ro-dir)
            shift
            [ "$#" -gt 0 ] || usage
            RO_DIR=$1
            ;;
        --profile)
            shift
            [ "$#" -gt 0 ] || usage
            PROFILE=$1
            ;;
        --skip-bench)
            SKIP_BENCH=1
            ;;
        --direct-dns-approved)
            DIRECT_DNS=1
            ;;
        --json-out)
            shift
            [ "$#" -gt 0 ] || usage
            JSON_OUT=$1
            ;;
        -h|--help)
            usage
            ;;
        *)
            printf 'Unknown option: %s\n' "$1" >&2
            usage
            ;;
    esac
    shift
done

case "$EXECUTOR" in
    agclio-rt|rt) EXECUTOR=agclio_rt ;;
    agclio_rt|agclio_rt_baseline|crest|burrow|root|proot) ;;
    *)
        printf 'Error: unknown executor label\n' >&2
        usage
        ;;
esac

case "$PROFILE" in smoke|core|extended) ;; *) usage;; esac

WORK_DIR=$(mktemp -d /tmp/agclio-suite.XXXXXX) || exit 1
project_scratch=
agent_scratch=
cleanup() {
    rm -rf "$WORK_DIR"
    if [ -n "$project_scratch" ]; then rm -rf "$project_scratch"; fi
    if [ -n "$agent_scratch" ]; then rm -rf "$agent_scratch"; fi
}
trap cleanup EXIT
trap 'exit 1' INT TERM
printf '%s\n' "Executor label: $EXECUTOR; active executor and host mounts not verified." >&2
BIN_DIR="$WORK_DIR/bin"
LOG_DIR="$WORK_DIR/logs"
CHECKS_FILE="$WORK_DIR/checks.tsv"
BENCH_FILE="$WORK_DIR/bench.tsv"
EVIDENCE_FILE="$WORK_DIR/evidence.txt"
mkdir -p "$BIN_DIR" "$LOG_DIR"
: >"$CHECKS_FILE"
: >"$BENCH_FILE"
: >"$EVIDENCE_FILE"

PASS_COUNT=0
FAIL_COUNT=0
UNSUPPORTED_COUNT=0
MISSING_COUNT=0
SKIPPED_COUNT=0

emit_check() {
    category=$1
    check=$2
    status=$3
    case "$status" in
        pass) PASS_COUNT=$((PASS_COUNT + 1)) ;;
        fail) FAIL_COUNT=$((FAIL_COUNT + 1)) ;;
        unsupported) UNSUPPORTED_COUNT=$((UNSUPPORTED_COUNT + 1)) ;;
        missing) MISSING_COUNT=$((MISSING_COUNT + 1)) ;;
        skipped) SKIPPED_COUNT=$((SKIPPED_COUNT + 1)) ;;
        *) status="fail"; FAIL_COUNT=$((FAIL_COUNT + 1)) ;;
    esac
    printf 'agclio-suite:%s.%s=%s\n' "$category" "$check" "$status"
    printf '%s.%s\t%s\n' "$category" "$check" "$status" >>"$CHECKS_FILE"
}

emit_bench_line() {
    metric=$1
    value=$2
    unit=$3
    printf 'agclio-bench:%s=%s:%s\n' "$metric" "$value" "$unit"
    printf '%s\t%s\t%s\n' "$metric" "$value" "$unit" >>"$BENCH_FILE"
}

map_compat_status() {
    case "$1" in
        available|pass) printf '%s' 'pass' ;;
        enosys|eopnotsupp|unavailable|unsupported) printf '%s' 'unsupported' ;;
        skipped) printf '%s' 'skipped' ;;
        missing) printf '%s' 'missing' ;;
        *) printf '%s' 'fail' ;;
    esac
}

HAS_CC=0
if command -v cc >/dev/null 2>&1; then
    HAS_CC=1
fi

compile_c() {
    src=$1
    out=$2
    shift 2
    if [ "$HAS_CC" -ne 1 ] || [ ! -f "$src" ]; then
        return 1
    fi
    cc -O2 "$src" -o "$out" "$@" 2>"$LOG_DIR/$(basename "$out").compile.log"
}

# Historical case IDs and measurements stay unchanged for core/extended.
PAGE_SIZE_VAL=""
if [ "$PROFILE" != smoke ]; then
# 1. Filesystem probe
if [ ! -f "$SCRIPT_DIR/guest-filesystem-probe.c" ] || [ "$HAS_CC" -ne 1 ]; then
    emit_check "filesystem" "core" "missing"
elif compile_c "$SCRIPT_DIR/guest-filesystem-probe.c" "$BIN_DIR/guest-filesystem-probe"; then
    if "$BIN_DIR/guest-filesystem-probe" >"$LOG_DIR/filesystem.log" 2>&1; then
        emit_check "filesystem" "core" "pass"
    else
        emit_check "filesystem" "core" "fail"
    fi
else
    emit_check "filesystem" "core" "fail"
fi

# 2. IPC probe
if [ ! -f "$SCRIPT_DIR/guest-ipc-probe.c" ] || [ "$HAS_CC" -ne 1 ]; then
    emit_check "ipc" "suite" "missing"
else
    ipc_compiled=0
    if compile_c "$SCRIPT_DIR/guest-ipc-probe.c" "$BIN_DIR/guest-ipc-probe" -pthread -lrt; then
        ipc_compiled=1
    elif compile_c "$SCRIPT_DIR/guest-ipc-probe.c" "$BIN_DIR/guest-ipc-probe" -pthread; then
        ipc_compiled=1
    fi
    if [ "$ipc_compiled" -eq 1 ]; then
        "$BIN_DIR/guest-ipc-probe" >"$LOG_DIR/ipc.log" 2>&1
        ipc_rc=$?
        while IFS= read -r line; do
            case "$line" in
                *=*)
                    k=${line%%=*}
                    v=${line#*=}
                    emit_check "ipc" "$k" "$(map_compat_status "$v")"
                    ;;
            esac
        done <"$LOG_DIR/ipc.log"
        # fcntl-record-lock is the final report of guest-ipc-probe.c.
        # Earlier successful checks do not certify completion or cleanup.
        if [ "$ipc_rc" -ne 0 ] || ! grep -q '^fcntl-record-lock=' "$LOG_DIR/ipc.log"; then
            emit_check "ipc" "suite" "fail"
        fi
    else
        emit_check "ipc" "suite" "fail"
    fi
fi

# 3. Page / auxv / TLS / dlopen probe
if [ ! -f "$SCRIPT_DIR/guest-page-probe.c" ] || [ ! -f "$SCRIPT_DIR/guest-page-fixture.c" ] || [ "$HAS_CC" -ne 1 ]; then
    emit_check "page" "mapping-tls-dynamic" "missing"
else
    if cc -O2 -shared -fPIC "$SCRIPT_DIR/guest-page-fixture.c" -o "$BIN_DIR/libagclio-page-fixture.so" 2>"$LOG_DIR/page-fixture.compile.log" && \
       compile_c "$SCRIPT_DIR/guest-page-probe.c" "$BIN_DIR/guest-page-probe" -pthread -ldl; then
        if "$BIN_DIR/guest-page-probe" "$BIN_DIR/libagclio-page-fixture.so" >"$LOG_DIR/page.log" 2>&1; then
            emit_check "page" "mapping-tls-dynamic" "pass"
        else
            emit_check "page" "mapping-tls-dynamic" "fail"
        fi
    else
        emit_check "page" "mapping-tls-dynamic" "fail"
    fi
fi

# 4. /proc probe
if [ ! -f "$SCRIPT_DIR/guest-proc-probe.c" ] || [ "$HAS_CC" -ne 1 ]; then
    emit_check "proc" "self-exe-ns" "missing"
elif compile_c "$SCRIPT_DIR/guest-proc-probe.c" "$BIN_DIR/guest-proc-probe" -pthread; then
    if "$BIN_DIR/guest-proc-probe" "$BIN_DIR/guest-proc-probe" >"$LOG_DIR/proc.log" 2>&1; then
        emit_check "proc" "self-exe-ns" "pass"
    else
        emit_check "proc" "self-exe-ns" "fail"
    fi
else
    emit_check "proc" "self-exe-ns" "fail"
fi

# 5. Process / thread / clone3 / signal probe
if [ ! -f "$SCRIPT_DIR/guest-process-probe.c" ] || [ "$HAS_CC" -ne 1 ]; then
    emit_check "process" "thread-fork-clone" "missing"
    emit_check "process" "thread-exec" "missing"
    emit_check "process" "signal-sigterm" "missing"
    emit_check "process" "helper-exit" "missing"
    emit_check "process" "clone3-trace-fork" "missing"
    emit_check "process" "clone3-trace-clone" "missing"
elif compile_c "$SCRIPT_DIR/guest-process-probe.c" "$BIN_DIR/guest-process-probe" -pthread; then
    if "$BIN_DIR/guest-process-probe" >"$LOG_DIR/proc-main.log" 2>&1; then
        emit_check "process" "thread-fork-clone" "pass"
    else
        emit_check "process" "thread-fork-clone" "fail"
    fi

    "$BIN_DIR/guest-process-probe" thread-exec >"$LOG_DIR/proc-texec.log" 2>&1
    rc=$?
    emit_check "process" "thread-exec" "$([ "$rc" -eq 31 ] && printf pass || printf fail)"

    "$BIN_DIR/guest-process-probe" signal >"$LOG_DIR/proc-sig.log" 2>&1
    rc=$?
    emit_check "process" "signal-sigterm" "$([ "$rc" -eq 143 ] && printf pass || printf fail)"

    "$BIN_DIR/guest-process-probe" helper-exit >"$LOG_DIR/proc-helper.log" 2>&1
    rc=$?
    emit_check "process" "helper-exit" "$([ "$rc" -eq 23 ] && printf pass || printf fail)"

    "$BIN_DIR/guest-process-probe" clone3-trace-fork >"$LOG_DIR/proc-c3f.log" 2>&1
    rc=$?
    if [ "$rc" -eq 0 ]; then
        emit_check "process" "clone3-trace-fork" "pass"
    elif [ "$rc" -eq 77 ]; then
        emit_check "process" "clone3-trace-fork" "unsupported"
    else
        emit_check "process" "clone3-trace-fork" "fail"
    fi

    "$BIN_DIR/guest-process-probe" clone3-trace-clone >"$LOG_DIR/proc-c3c.log" 2>&1
    rc=$?
    if [ "$rc" -eq 0 ]; then
        emit_check "process" "clone3-trace-clone" "pass"
    elif [ "$rc" -eq 77 ]; then
        emit_check "process" "clone3-trace-clone" "unsupported"
    else
        emit_check "process" "clone3-trace-clone" "fail"
    fi
else
    emit_check "process" "thread-fork-clone" "fail"
    emit_check "process" "thread-exec" "fail"
    emit_check "process" "signal-sigterm" "fail"
    emit_check "process" "helper-exit" "fail"
    emit_check "process" "clone3-trace-fork" "fail"
    emit_check "process" "clone3-trace-clone" "fail"
fi

# 6. Never retry a failed bind or agent-data check in /tmp. Only clean up
# directories we created atomically, never a caller's directory or its peers.
make_scratch() (
    case "$1" in /*) ;; *) exit 1 ;; esac
    CDPATH= cd -P -- "$1" || exit 1
    [ "$(pwd -P)" = "${1%/}" ] || exit 1
    [ -r . ] || exit 1
    for name in ./* ./.[!.]* ./..?*; do
        if [ -e "$name" ] || [ -L "$name" ]; then exit 1; fi
    done
    if [ "$2" = agent-data ]; then
        [ -n "${DSH_HOME:-}" ] && [ "${1%/*}" = "${DSH_HOME%/}" ] || exit 1
        case "${1##*/}" in .agclio-probe-?*) ;; *) exit 1 ;; esac
    fi
    mktemp -d "${1%/}/.agclio-suite.XXXXXX"
)

# Exercise both absolute publication and relative reads after unlink; a
# policy that correctly denies external hardlinks still cannot publish here.
publish_probe() (
    cd "$1" || exit 1
    mkdir child &&
        printf first > payload.tmp &&
        ln "$1/payload.tmp" "$1/published" &&
        test ! -L payload.tmp && test ! -L published || exit 1
    identity=$(stat -c '%d:%i:%h' payload.tmp) || exit 1
    test "$identity" = "$(stat -c '%d:%i:%h' published)" &&
        test "$(stat -c %h published)" = 2 &&
        printf changed > child/../published &&
        test "$(cat payload.tmp)" = changed &&
        printf keep > occupied || exit 1
    if ln payload.tmp occupied; then exit 1; fi
    test "$(cat occupied)" = keep &&
        rm payload.tmp &&
        test "$(cat ./published)" = changed &&
        test "$(stat -c %h published)" = 1
)

check_scope() {
    if [ -z "$2" ]; then
        emit_check hardlink "$1-publish" skipped
        emit_check hardlink "$1-cross" skipped
        return
    fi
    if [ -z "$3" ]; then
        printf '%s\n' "$1: expected an existing, empty, writable probe directory; no fallback" >&2
        emit_check hardlink "$1-publish" fail
        emit_check hardlink "$1-cross" skipped
        hl_status=fail
        return
    fi
    if ! command -v ln >/dev/null 2>&1; then
        emit_check hardlink "$1-publish" missing
        emit_check hardlink "$1-cross" missing
        hl_status=fail
        return
    fi
    if publish_probe "$3" >"$LOG_DIR/$1-publish.log" 2>&1; then
        emit_check hardlink "$1-publish" pass
    else
        emit_check hardlink "$1-publish" fail
        hl_status=fail
    fi
    # Exclude a plain rootfs directory mislabeled as a bind. Only the C
    # fixture below checks the exact errno for linkat and renameat.
    if printf source >"$WORK_DIR/$1-src" && printf target >"$3/target" &&
       ! ln "$WORK_DIR/$1-src" "$3/cross" 2>/dev/null &&
       ! ln "$3/target" "$WORK_DIR/$1-cross" 2>/dev/null; then
        emit_check hardlink "$1-cross" pass
    else
        emit_check hardlink "$1-cross" fail
        hl_status=fail
    fi
}

if [ ! -f "$SCRIPT_DIR/guest-hardlink-probe.sh" ]; then
    hl_status=missing
elif sh "$SCRIPT_DIR/guest-hardlink-probe.sh" >"$LOG_DIR/hardlink-sh.log" 2>&1; then
    hl_status=pass
else
    hl_status=fail
fi
emit_check hardlink rootfs-shell "$hl_status"
if [ -n "$BIND_DIR" ]; then project_scratch=$(make_scratch "$BIND_DIR" project) || project_scratch=; fi
if [ -n "$AGENT_DIR" ]; then agent_scratch=$(make_scratch "$AGENT_DIR" agent-data) || agent_scratch=; fi
check_scope project "$BIND_DIR" "$project_scratch"
check_scope agent-data "$AGENT_DIR" "$agent_scratch"
emit_check hardlink shell-semantics "$hl_status"

boundary_status=missing
if [ -n "$project_scratch$agent_scratch" ] && [ "$HAS_CC" -eq 1 ] && [ -f "$SCRIPT_DIR/guest-hardlink-boundary.c" ]; then
    if compile_c "$SCRIPT_DIR/guest-hardlink-boundary.c" "$BIN_DIR/guest-hardlink-boundary"; then
        boundary_status=ready
    else
        boundary_status=fail
    fi
fi
check_boundary() {
    if [ -z "$2" ]; then
        emit_check hardlink "$1" skipped
    elif [ "$boundary_status" != ready ]; then
        emit_check hardlink "$1" "$boundary_status"
    elif mkdir "$WORK_DIR/$1" "$2/boundary" &&
         "$BIN_DIR/guest-hardlink-boundary" "$WORK_DIR/$1" "$2/boundary" >"$LOG_DIR/$1.log" 2>&1; then
        emit_check hardlink "$1" pass
    else
        emit_check hardlink "$1" fail
    fi
}
check_boundary boundary "$project_scratch"
check_boundary agent-data-boundary "$agent_scratch"

# Downstream probes must not recreate or write to a rejected bind path.
if [ -n "$BIND_DIR" ] && [ -z "$project_scratch" ]; then
    emit_check compat openat2-project-hardlink skipped
    if [ "$SKIP_BENCH" -eq 0 ]; then emit_check bench bind skipped; fi
fi
BIND_DIR=$project_scratch

# 7. Network probe (opt-in via --direct-dns-approved)
if [ "$DIRECT_DNS" -ne 1 ]; then
    emit_check "network" "direct-dns" "skipped"
elif [ ! -f "$SCRIPT_DIR/guest-network-probe.sh" ]; then
    emit_check "network" "direct-dns" "missing"
else
    if sh "$SCRIPT_DIR/guest-network-probe.sh" --direct-dns-approved >"$LOG_DIR/network.log" 2>&1 && \
       grep -q "agclio-network-collection=complete" "$LOG_DIR/network.log" 2>/dev/null; then
        emit_check "network" "direct-dns" "pass"
    else
        emit_check "network" "direct-dns" "fail"
    fi
fi

# 8. Extra compatibility probe (openat2, ro-mount, sysv-sem, page-16k-extra)
PAGE_SIZE_VAL=""
if [ ! -f "$SCRIPT_DIR/guest-compat-extra.c" ] || [ "$HAS_CC" -ne 1 ]; then
    emit_check "compat" "openat2" "missing"
    emit_check "compat" "openat2-hardlink" "missing"
    if [ -n "$BIND_DIR" ]; then emit_check "compat" "openat2-project-hardlink" "missing"; fi
    emit_check "compat" "openat2-tmpfile" "missing"
    emit_check "compat" "ro-mount" "missing"
    emit_check "compat" "sysv-sem" "missing"
    emit_check "compat" "page-16k-extra" "missing"
elif compile_c "$SCRIPT_DIR/guest-compat-extra.c" "$BIN_DIR/guest-compat-extra" -pthread; then
    set --
    if [ -n "$RO_DIR" ]; then set -- "$@" --ro-dir "$RO_DIR"; fi
    if [ -n "$BIND_DIR" ]; then set -- "$@" --bind-dir "$BIND_DIR"; fi
    if ! "$BIN_DIR/guest-compat-extra" "$@" >"$LOG_DIR/compat-extra.log" 2>&1 ||
        ! grep -q '^openat2-hardlink=' "$LOG_DIR/compat-extra.log" ||
        ! grep -Fxq 'agclio-compat-extra=complete' "$LOG_DIR/compat-extra.log"; then
        emit_check compat suite fail
    else
        if [ -n "$BIND_DIR" ] && ! grep -q '^openat2-project-hardlink=' "$LOG_DIR/compat-extra.log"; then
            emit_check "compat" "openat2-project-hardlink" "fail"
        fi
        while IFS= read -r line; do
            case "$line" in
                agclio-compat-extra=complete) ;;
                page-size=*)
                    PAGE_SIZE_VAL=${line#*=}
                    ;;
                *=*)
                    k=${line%%=*}
                    v=${line#*=}
                    emit_check "compat" "$k" "$(map_compat_status "$v")"
                    ;;
            esac
        done <"$LOG_DIR/compat-extra.log"
    fi
else
    emit_check "compat" "openat2" "fail"
    emit_check "compat" "openat2-hardlink" "fail"
    if [ -n "$BIND_DIR" ]; then emit_check "compat" "openat2-project-hardlink" "fail"; fi
    emit_check "compat" "openat2-tmpfile" "fail"
    emit_check "compat" "ro-mount" "fail"
    emit_check "compat" "sysv-sem" "fail"
    emit_check "compat" "page-16k-extra" "fail"
fi

# 9. Guest runtime signal / concurrency probe
if [ ! -f "$SCRIPT_DIR/guest-runtime-signals.sh" ]; then
    emit_check "runtime" "suite" "missing"
else
    if ! sh "$SCRIPT_DIR/guest-runtime-signals.sh" >"$LOG_DIR/runtime-signals.log" 2>&1 ||
        ! grep -q '^agclio-runtime-signals=complete$' "$LOG_DIR/runtime-signals.log"; then
        emit_check runtime suite fail
    fi
    while IFS= read -r line; do
        case "$line" in
            agclio-runtime-signals=*) ;;
            *=*)
                k=${line%%=*}
                v=${line#*=}
                emit_check "runtime" "$k" "$(map_compat_status "$v")"
                ;;
        esac
    done <"$LOG_DIR/runtime-signals.log"
fi

# 10. Deterministic speed benchmark
if [ "$SKIP_BENCH" -eq 0 ] && [ -f "$SCRIPT_DIR/guest-bench.sh" ]; then
    set --
    if [ -n "$BIND_DIR" ]; then set -- --bind-dir "$BIND_DIR"; fi
    sh "$SCRIPT_DIR/guest-bench.sh" "$@" >"$LOG_DIR/bench.log" 2>&1
    bench_rc=$?
    bind_metrics=0
    while IFS= read -r line; do
        case "$line" in
            agclio-bench:*=*:*)
                body=${line#agclio-bench:}
                metric=${body%%=*}
                rest=${body#*=}
                val=${rest%%:*}
                unit=${rest#*:}
                case "$metric" in bind_*) bind_metrics=$((bind_metrics + 1)) ;; esac
                emit_bench_line "$metric" "$val" "$unit"
                ;;
        esac
    done <"$LOG_DIR/bench.log"
    if [ "$bench_rc" -ne 0 ]; then
        emit_check "bench" "execution" "fail"
    elif [ -n "$BIND_DIR" ]; then
        if [ "$HAS_CC" -ne 1 ]; then
            emit_check "bench" "bind" "missing"
        elif [ "$bind_metrics" -eq 4 ]; then
            emit_check "bench" "bind" "pass"
        else
            emit_check "bench" "bind" "fail"
        fi
    fi
fi

else
    emit_check profile historical-core skipped
fi

# Real offline workloads, in scratch only. This helper is sourced to reuse
# the existing suite's status/output/cleanup contract, not a second runner.
if [ -f "$SCRIPT_DIR/guest-app-workloads.sh" ]; then
    . "$SCRIPT_DIR/guest-app-workloads.sh"
else
    emit_check workload offline-suite missing
fi

# 11. Optional JSON summary output
json_escape() {
    printf '%s' "$1" | sed 's/\\/\\\\/g; s/"/\\"/g'
}

if [ -n "$JSON_OUT" ]; then
    out_dir=$(dirname "$JSON_OUT")
    [ -d "$out_dir" ] || mkdir -p "$out_dir"
    ts=$(date -u +%Y-%m-%dT%H:%M:%SZ 2>/dev/null || printf 'unknown')
    un=$(uname -srm 2>/dev/null || printf 'unknown')
    if [ -z "$PAGE_SIZE_VAL" ]; then
        PAGE_SIZE_VAL=$(getconf PAGESIZE 2>/dev/null || printf '0')
    fi
    case "$PAGE_SIZE_VAL" in
        ''|*[!0-9]*) PAGE_SIZE_VAL=0 ;;
    esac

    {
        printf '{\n'
        printf '  "schema": 2,\n'
        printf '  "profile": "%s",\n' "$PROFILE"
        printf '  "source": "guest-only; host execution receipt required",\n'
        printf '  "executor": "%s",\n' "$(json_escape "$EXECUTOR")"
        printf '  "executor_verified": false,\n'
        printf '  "mounts_verified": false,\n'
        printf '  "timestamp": "%s",\n' "$(json_escape "$ts")"
        printf '  "uname": "%s",\n' "$(json_escape "$un")"
        printf '  "page_size": %s,\n' "$PAGE_SIZE_VAL"
        for identity_file in guest-executor-suite.sh guest-bench.sh guest-app-workloads.sh; do
            digest=$(sha256sum "$SCRIPT_DIR/$identity_file" 2>/dev/null | awk '{print $1}')
            case "$digest" in ''|*[!0-9a-f]*) digest=unknown;; esac
            printf '  "%s_sha256": "%s",\n' "$identity_file" "$digest"
        done
        fixture_digest=$(cd "$SCRIPT_DIR" && sha256sum guest-*.c guest-*.sh guest-*.py 2>/dev/null | LC_ALL=C sort | sha256sum | awk '{print $1}')
        case "$fixture_digest" in ''|*[!0-9a-f]*) fixture_digest=unknown;; esac
        printf '  "fixture_set_sha256": "%s",\n' "$fixture_digest"
        printf '  "summary": {\n'
        printf '    "pass": %d,\n' "$PASS_COUNT"
        printf '    "fail": %d,\n' "$FAIL_COUNT"
        printf '    "unsupported": %d,\n' "$UNSUPPORTED_COUNT"
        printf '    "missing": %d,\n' "$MISSING_COUNT"
        printf '    "skipped": %d\n' "$SKIPPED_COUNT"
        printf '  },\n'
        printf '  "checks": {\n'
        first=1
        while IFS='	' read -r ck st; do
            [ -n "$ck" ] || continue
            if [ "$first" -eq 0 ]; then printf ',\n'; fi
            printf '    "%s": "%s"' "$(json_escape "$ck")" "$(json_escape "$st")"
            first=0
        done <"$CHECKS_FILE"
        printf '\n  },\n'
        printf '  "benchmarks": {\n'
        first=1
        while IFS='	' read -r bm bv bu; do
            [ -n "$bm" ] || continue
            if [ "$first" -eq 0 ]; then printf ',\n'; fi
            printf '    "%s": { "value": %s, "unit": "%s" }' \
                "$(json_escape "$bm")" "$bv" "$(json_escape "$bu")"
            first=0
        done <"$BENCH_FILE"
        printf '\n  },\n'
        printf '  "evidence": ['
        first=1
        while IFS= read -r item; do
            [ -n "$item" ] || continue
            if [ "$first" -eq 0 ]; then printf ',\n'; fi
            printf '\n    "%s"' "$(json_escape "$item")"
            first=0
        done <"$EVIDENCE_FILE"
        printf '\n  ]\n'
        printf '}\n'
    } >"$JSON_OUT"
fi

printf '%s\n' 'agclio-suite:complete'
[ "$FAIL_COUNT" -eq 0 ]
