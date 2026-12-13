#!/bin/sh
# Explicit device acceptance only. Run in disposable guest rootfs.
# Usage: sh guest-hardlink-probe.sh [dedicated shared guest test directory]
# An external directory must be a caller-provisioned empty test directory,
# never a live project. Inspect it independently on the Android side.
set -eu
d=$(mktemp -d /tmp/agclio-hardlink.XXXXXX)
trap 'rm -rf "$d"' EXIT
cd "$d"
printf first > original
ln original alias
test "$(stat -c '%i:%h' original)" = "$(stat -c '%i:%h' alias)"
test "$(stat -c %h original)" = 2
printf changed > alias
test "$(cat original)" = changed
# Failed link must not lose either file.
printf keep > occupied
if ln original occupied; then exit 1; fi
test "$(cat occupied)" = keep
test "$(cat original)" = changed
mv alias moved
rm original
test "$(cat moved)" = changed
test "$(stat -c %h moved)" = 1
# Overwrite one member while retaining the old group's other name.
ln moved survivor
printf replacement > new
mv -f new moved
test "$(cat survivor)" = changed
test "$(cat moved)" = replacement
test "$(stat -c %h survivor)" = 1
# Different child processes race on independent names of the same group.
pids=""
for n in 1 2 3 4 5 6 7 8; do
    (i=0; while test "$i" -lt 20; do
        ln survivor "child-$n" && rm "child-$n" || exit 1
        i=$((i + 1))
    done) &
    pids="$pids $!"
done
for pid in $pids; do wait "$pid"; done
test "$(cat survivor)" = changed
test "$(stat -c %h survivor)" = 1
# dpkg-like data.tar hardlink ordering, without changing the package database.
mkdir payload extracted
printf package > payload/data
ln payload/data payload/other
tar -cf payload.tar payload
tar -xf payload.tar -C extracted
printf changed > extracted/payload/other
test "$(cat extracted/payload/data)" = changed
test "$(stat -c %h extracted/payload/data)" = 2
if test "$#" -gt 0; then
    shared=$1
    test -d "$shared"
    test -z "$(ls -A "$shared")"
    printf shared > "$shared/source"
    if ln survivor "$shared/cross-link"; then exit 1; fi
    case "$shared" in
        /opt/agclio/projects/*|/workspace/*)
            ln "$shared/source" "$shared/alias"
            test "$(stat -c '%d:%i:%h' "$shared/source")" = "$(stat -c '%d:%i:%h' "$shared/alias")"
            test "$(stat -c %h "$shared/source")" = 2
            printf changed > "$shared/alias"
            test "$(cat "$shared/source")" = changed
            rm "$shared/alias" "$shared/source"
            test -z "$(ls -A "$shared")"
            ;;
        *)
            ln "$shared/source" "$shared/native-link" || :
            test ! -L "$shared/source"
            test ! -L "$shared/native-link"
            ;;
    esac
fi
printf '%s\n' 'guest hardlink fixture passed; host and restart checks still required'
