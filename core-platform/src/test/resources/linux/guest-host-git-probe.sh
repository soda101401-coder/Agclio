#!/bin/sh
# Pass the absolute pathname of a fixture/packaged Git executable. Isolated
# native smoke only; never used for production startup or permission.
set -eu
git_bin=$1
case "$git_bin" in /*) ;; *) exit 2 ;; esac
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
mkdir "$work/home" "$work/empty-path" "$work/repo"
(
  export HOME="$work/home" PATH="$work/empty-path" GIT_CONFIG_NOSYSTEM=1
  cd "$work/repo"
  "$git_bin" --version
  "$git_bin" init --template= -q
  "$git_bin" read-tree --empty
  printf 'before\n' > sample
  printf 'sample\0' | "$git_bin" update-index --add --replace -z --stdin
  tree=$("$git_bin" write-tree)
  oid=$("$git_bin" -c user.name=Fixture -c user.email=fixture@example.test commit-tree "$tree" -m fixture)
  "$git_bin" update-ref refs/heads/checkpoint "$oid"
  "$git_bin" read-tree "$oid"
  [ "$("$git_bin" ls-files)" = sample ]
  [ "$("$git_bin" show "$oid:sample")" = before ]
  # No PATH executable can satisfy Git's internal child commands.
  "$git_bin" -c pack.threads=1 gc --quiet --prune=now
  [ "$("$git_bin" show "$oid:sample")" = before ]
  printf 'native-git-local=pass\n'
)
