#!/bin/sh
# Host-only regression: no Android, compiler, CLI, or live session directory.
set -eu
here=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
t=$(mktemp -d /tmp/agclio-mount-check.XXXXXX)
external=
trap 'rm -rf "$t"; if [ -n "$external" ]; then rmdir "$external"; fi' EXIT
trap 'exit 1' INT TERM
cp "$here/guest-executor-suite.sh" "$here/guest-hardlink-probe.sh" "$t/"
export DSH_HOME="$t/dsh home"
agent="$DSH_HOME/.agclio-probe-isolated"
mkdir -p "$agent" "$t/project"
printf keep >"$t/file"
run() {
    rc=0
    sh "$t/guest-executor-suite.sh" --executor crest --skip-bench \
        --json-out "$t/report.json" "$@" >"$t/checks" || rc=$?
    test "$rc" = "$expected" || { cat "$t/checks"; exit 1; }
}
check() { grep -Fx "agclio-suite:hardlink.$1=$2" "$t/checks" >/dev/null; }
expected=1
for invalid in "$t/file" "$t/missing"; do
    run --bind-dir "$invalid"
    check shell-semantics fail
    check rootfs-shell pass
    check project-publish fail
done
test ! -e "$t/missing"
test "$(cat "$t/file")" = keep

# Same filesystem: local links work, but rootfs crossing is not rejected.
run --bind-dir "$t/project" --agent-data-dir "$agent"
check shell-semantics fail
check project-publish pass
check agent-data-publish pass
check project-cross fail
check agent-data-cross fail
check boundary missing
check agent-data-boundary missing
test -z "$(ls -A "$t/project")"
test -z "$(ls -A "$agent")"
run --agent-data-dir "$t/project"
check agent-data-publish fail
ln -s "$agent" "$DSH_HOME/.agclio-probe-alias"
run --agent-data-dir "$DSH_HOME/.agclio-probe-alias"
check agent-data-publish fail
printf keep >"$agent/real"
run --agent-data-dir "$agent"
check agent-data-publish fail
test "$(cat "$agent/real")" = keep
run --agent-data-dir "$DSH_HOME/sessions"
check agent-data-publish fail
test ! -e "$DSH_HOME/sessions"

expected=0
run
check shell-semantics pass
check project-publish skipped
check agent-data-publish skipped
grep -q '"executor_verified": false' "$t/report.json"
grep -q '"mounts_verified": false' "$t/report.json"
if [ -d /dev/shm ] && [ -w /dev/shm ] && [ "$(stat -c %d /dev/shm)" != "$(stat -c %d "$t")" ]; then
    external=$(mktemp -d /dev/shm/agclio-mount-check.XXXXXX)
    run --bind-dir "$external"
    check project-publish pass
    check project-cross pass
    check shell-semantics pass
    check boundary missing
fi
# Exercise the real IPC result collector without compiling or starting a CLI.
# The fake compiler provides a disposable probe with controlled output/status.
: >"$t/guest-ipc-probe.c"
cat >"$t/cc" <<'CC'
#!/bin/sh
set -eu
test "$3" = -o
cat >"$4" <<'PROBE'
#!/bin/sh
if [ -n "${COMPAT_RESULT:-}" ]; then
    if [ "$COMPAT_RESULT" != marker_only ]; then echo 'openat2-hardlink=available'; fi
    case "$COMPAT_RESULT" in
        early) exit 0 ;;
        failed) echo 'agclio-compat-extra=complete'; exit 2 ;;
        marker_only) echo 'agclio-compat-extra=complete'; exit 0 ;;
        complete) echo 'sysv-sem=unsupported'; echo 'agclio-compat-extra=complete'; exit 0 ;;
    esac
fi
case "$IPC_RESULT" in
    empty) exit 0 ;;
    short) echo 'named-temp-commit=available'; exit 0 ;;
    failed) echo 'fcntl-record-lock=available'; exit 2 ;;
    complete) echo 'fcntl-record-lock=unavailable'; exit 0 ;;
esac
PROBE
chmod +x "$4"
CC
chmod +x "$t/cc"
(
    export PATH="$t:$PATH"
    export IPC_RESULT
    expected=1
    for IPC_RESULT in empty short failed; do
        run
        grep -Fx 'agclio-suite:ipc.suite=fail' "$t/checks" >/dev/null
    done
    expected=0
    IPC_RESULT=complete
    run
    grep -Fx 'agclio-suite:ipc.fcntl-record-lock=unsupported' "$t/checks" >/dev/null
)
rm "$t/guest-ipc-probe.c"
: >"$t/guest-compat-extra.c"
(
    export PATH="$t:$PATH"
    export COMPAT_RESULT
    expected=1
    for COMPAT_RESULT in early failed marker_only; do
        run
        grep -Fx 'agclio-suite:compat.suite=fail' "$t/checks" >/dev/null
    done
    expected=0
    COMPAT_RESULT=complete
    run
    grep -Fx 'agclio-suite:compat.sysv-sem=unsupported' "$t/checks" >/dev/null
)
rm "$t/guest-compat-extra.c"
# A partial runtime collector must not look like a successful run.
printf '%s\n' 'exit 0' >"$t/guest-runtime-signals.sh"
expected=1
run
grep -Fx 'agclio-suite:runtime.suite=fail' "$t/checks" >/dev/null
printf '%s\n' 'guest suite mount regression passed (host shell only)'
