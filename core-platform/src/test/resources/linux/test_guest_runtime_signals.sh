#!/bin/sh
# Host regression: synthetic producer outcomes exercise the real guest signal script.
set -eu

SCRIPT_DIR=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
WORK=$(mktemp -d)
trap 'rm -rf -- "$WORK"' EXIT
TOOLS="$WORK/tools"
mkdir -p "$TOOLS"
for name in sh dirname mktemp rm mkdir cat tr sleep grep head wc; do
    ln -s "$(command -v "$name")" "$TOOLS/$name"
done

cat >"$TOOLS/node" <<'NODE'
#!/bin/sh
# SIGTERM lives in a separate probe; keep the actual SIGPIPE result isolated.
if [ "$#" -eq 3 ]; then
    trap 'echo CAUGHT_SIGTERM; exit 0' TERM
    echo "$$" >"$3"
    while :; do sleep 0.1; done
fi
[ "${TEST_PIPE_BYTES:-}" = yes ] && printf x
exit "$TEST_PIPE_STATUS"
NODE
chmod +x "$TOOLS/node"

assert_result() {
    name=$1
    status=$2
    bytes=$3
    expected=$4
    TEST_PIPE_STATUS="$status" TEST_PIPE_BYTES="$bytes" PATH="$TOOLS" \
        sh "$SCRIPT_DIR/guest-runtime-signals.sh" >"$WORK/result"
    if ! grep -Fxq "node-sigpipe=$expected" "$WORK/result"; then
        printf '%s: expected node-sigpipe=%s\n' "$name" "$expected" >&2
        cat "$WORK/result" >&2
        return 1
    fi
    grep -Fxq 'agclio-runtime-signals=complete' "$WORK/result"
    printf '%s: ok\n' "$name"
}

ln -s "$(command -v timeout)" "$TOOLS/timeout"
assert_result failed_producer 2 yes fail
assert_result missing_producer 127 no fail
assert_result no_epipe 0 yes fail
assert_result no_bytes 42 no fail
assert_result epipe_after_byte 42 yes pass
rm "$TOOLS/timeout"
assert_result no_bounded_timeout 42 yes missing
