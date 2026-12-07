#!/bin/sh
# Offline acceptance fixture. Run inside a disposable Ubuntu/Debian guest.
# Every dpkg operation is redirected to a new scratch root, never /var/lib/dpkg.
set -eu
case ${1-} in
    '') force= ;;
    --host-only) force=--force-not-root ;;
    *) echo "Usage: $0 [--host-only]" >&2; exit 2 ;;
esac
if [ -z "$force" ] && [ "$(id -u)" != 0 ]; then
    echo 'Run with guest root identity (PRoot -0); Android root is not required.' >&2
    exit 2
fi
for cmd in dpkg dpkg-deb stat ln cmp; do command -v "$cmd" >/dev/null; done
work=$(mktemp -d "${TMPDIR:-/tmp}/agclio-dpkg.XXXXXX")
trap 'rm -rf -- "$work"' EXIT
trap 'exit 130' HUP INT TERM
root="$work/root"
pkg="$work/package"
mkdir -p "$root/var/lib/dpkg" "$pkg/DEBIAN" "$pkg/usr/share/agclio-package-fixture"
: > "$root/var/lib/dpkg/status"
cat > "$pkg/DEBIAN/control" <<'CONTROL'
Package: agclio-package-fixture
Version: 1.0
Architecture: all
Maintainer: Agclio acceptance fixture <fixture@invalid.example>
Description: Disposable offline package transaction fixture
CONTROL
file="$pkg/usr/share/agclio-package-fixture/value"
printf 'agclio-v1\n' > "$file"
build_deb() {
    if [ -n "$force" ]; then dpkg-deb --build "$pkg" "$1" >/dev/null
    else dpkg-deb --root-owner-group --build "$pkg" "$1" >/dev/null; fi
}
build_deb "$work/v1.deb"
# dpkg's --root option sets both instdir and admindir; use no maintainer scripts.
run_dpkg() { dpkg --root="$root" --log="$work/dpkg.log" ${force:+$force} "$@"; }
run_dpkg --install "$work/v1.deb"
installed="$root/usr/share/agclio-package-fixture/value"
cmp "$file" "$installed"
test -f "$root/var/lib/dpkg/status-old"
# Reproduce the exact status-old checkpoint from an interrupted transaction.
run_dpkg --configure -a
sed 's/^Version: 1.0$/Version: 2.0/' "$pkg/DEBIAN/control" > "$work/control"
mv "$work/control" "$pkg/DEBIAN/control"
printf 'agclio-v2\n' > "$file"
ln "$file" "$file.link"
build_deb "$work/v2.deb"
run_dpkg --install "$work/v2.deb"
cmp "$file" "$installed"
test "$(stat -c %i "$installed")" = "$(stat -c %i "$installed.link")"
test "$(stat -c %h "$installed")" -eq 2
run_dpkg --purge agclio-package-fixture
test ! -e "$installed"
test ! -e "$installed.link"
printf '%s\n' 'agclio-dpkg=ready'
