# Sourced by guest-executor-suite.sh. All writes are inside its owned scratch.
# No account/config reads, package-manager network, or live model requests.
emit_evidence() { printf '%s\n' "$1" >>"$EVIDENCE_FILE"; }
offline_home="$WORK_DIR/offline-home"
mkdir -p "$offline_home/home" "$offline_home/config" "$offline_home/cache" "$offline_home/data" "$offline_home/tmp"
offline() {
    env -i PATH="$PATH" LD_LIBRARY_PATH="${LD_LIBRARY_PATH:-}" HOME="$offline_home/home" \
        XDG_CONFIG_HOME="$offline_home/config" XDG_CACHE_HOME="$offline_home/cache" \
        XDG_DATA_HOME="$offline_home/data" TMPDIR="$offline_home/tmp" LC_ALL=C CI=1 \
        GIT_CONFIG_NOSYSTEM=1 GIT_CONFIG_GLOBAL=/dev/null GIT_TERMINAL_PROMPT=0 \
        NPM_CONFIG_USERCONFIG=/dev/null npm_config_offline=true npm_config_ignore_scripts=true \
        COREPACK_ENABLE_NETWORK=0 DO_NOT_TRACK=1 DISABLE_AUTOUPDATER=1 \
        timeout "$@"
}
tool_evidence() {
    tool=$1
    path=$(command -v "$tool" 2>/dev/null) || return
    if [ -f "$path" ] && command -v sha256sum >/dev/null 2>&1; then
        digest=$(sha256sum "$path" 2>/dev/null | awk '{print $1}')
        case "$digest" in *[!0-9a-f]*|'') ;; *) [ "${#digest}" -eq 64 ] && emit_evidence "tool_sha256 $tool $digest";; esac
    fi
}
check_cli() {
    tool=$1
    if ! command -v "$tool" >/dev/null 2>&1; then
        emit_check cli "$tool-version" missing; emit_check cli "$tool-help" missing; return
    fi
    tool_evidence "$tool"
    for flag in version help; do
        if offline 20 "$tool" "--$flag" >"$LOG_DIR/$tool-$flag.log" 2>&1; then
            emit_check cli "$tool-$flag" pass
            if [ "$flag" = version ]; then
                ver=$(grep -Eo '[0-9]+\.[0-9]+\.[0-9]+([.-][A-Za-z0-9.-]+)?' "$LOG_DIR/$tool-$flag.log" | head -n 1)
                [ -z "$ver" ] || emit_evidence "tool_version $tool $ver"
            fi
        else
            code=$?
            emit_check cli "$tool-$flag" fail
            emit_evidence "tool_exit $tool $flag $code"
        fi
    done
}
if ! command -v timeout >/dev/null 2>&1; then
    emit_check workload bounded-runner missing
else
    emit_check workload bounded-runner pass
    for tool in codex claude opencode dsh agy; do check_cli "$tool"; done
    # No test writes into a caller's project, even if --bind-dir was supplied.
    # In core/extended BIND_DIR is the suite's verified-created child scratch.
    workload_parent="$WORK_DIR"
    if [ "$PROFILE" != smoke ] && [ -n "$BIND_DIR" ]; then workload_parent="$BIND_DIR"; fi
    load_dir=$(mktemp -d "$workload_parent/real-workloads.XXXXXX") || load_dir=""
    if [ -z "$load_dir" ]; then
        emit_check workload scratch fail
    else
        if command -v git >/dev/null 2>&1; then
            tool_evidence git
            if (
                cd "$load_dir" &&
                offline 20 git init -q repository &&
                cd repository &&
                printf 'agclio\n' > probe.txt &&
                offline 20 git add probe.txt &&
                offline 20 git -c user.name=Agclio -c user.email=probe@example.invalid -c commit.gpgsign=false commit -qm probe &&
                cd .. &&
                offline 30 git clone -q --local repository clone &&
                test "$(cat clone/probe.txt)" = agclio &&
                test "$(cat repository/probe.txt)" = agclio &&
                cd clone && test -z "$(offline 20 git status --porcelain)"
            ) >"$LOG_DIR/real-git.log" 2>&1; then emit_check workload git-local-commit-clone pass
            else emit_check workload git-local-commit-clone fail; fi
        else emit_check workload git-local-commit-clone missing; fi
        if command -v node >/dev/null 2>&1; then
            tool_evidence node
            cat >"$load_dir/node-probe.cjs" <<'NODE'
const fs=require('node:fs'),assert=require('node:assert'),cp=require('node:child_process');
fs.writeFileSync('node-old','payload');fs.renameSync('node-old','node-new');
assert.strictEqual(fs.readFileSync('node-new','utf8'),'payload');
const child=cp.spawnSync(process.execPath,['-e','process.stdin.pipe(process.stdout)'],{input:'agclio',encoding:'utf8',timeout:4000});
assert.strictEqual(child.status,0);assert.strictEqual(child.stdout,'agclio');
NODE
            if (cd "$load_dir" && offline 25 node ./node-probe.cjs) >"$LOG_DIR/real-node.log" 2>&1; then
                emit_check workload node-fs-child-stdio pass
            else emit_check workload node-fs-child-stdio fail; fi
        else emit_check workload node-fs-child-stdio missing; fi
        if [ "$PROFILE" = smoke ]; then
            emit_check workload pnpm-local-install skipped
            emit_check workload dpkg-local-build-extract skipped
            emit_check workload dpkg-scratch-install skipped
            emit_check workload apt-offline-simulate skipped
        else
            if command -v pnpm >/dev/null 2>&1 && command -v node >/dev/null 2>&1; then
                tool_evidence pnpm
                mkdir -p "$load_dir/pnpm/dep" "$load_dir/pnpm/project"
                printf '%s\n' '{"name":"agclio-probe-dep","version":"1.0.0","main":"index.js"}' >"$load_dir/pnpm/dep/package.json"
                printf '%s\n' 'module.exports="agclio";' >"$load_dir/pnpm/dep/index.js"
                printf '%s\n' '{"name":"agclio-probe-project","version":"1.0.0","private":true,"dependencies":{"agclio-probe-dep":"file:../dep"}}' >"$load_dir/pnpm/project/package.json"
                if (cd "$load_dir/pnpm/project" &&
                    offline 90 pnpm install --offline --ignore-scripts --no-frozen-lockfile --store-dir "$load_dir/pnpm/store" &&
                    offline 15 node -e 'if(require("agclio-probe-dep")!=="agclio")process.exit(1)') >"$LOG_DIR/real-pnpm.log" 2>&1; then
                    emit_check workload pnpm-local-install pass
                else emit_check workload pnpm-local-install fail; fi
            else emit_check workload pnpm-local-install missing; fi
            if command -v dpkg-deb >/dev/null 2>&1; then
                tool_evidence dpkg-deb
                pkg="$load_dir/package"
                mkdir -p "$pkg/DEBIAN" "$pkg/usr/share/agclio-probe" "$load_dir/extract"
                printf '%s\n' 'Package: agclio-scratch-probe' 'Version: 1.0' 'Architecture: all' 'Maintainer: Probe <probe@example.invalid>' 'Description: local disposable fixture' >"$pkg/DEBIAN/control"
                printf 'agclio' >"$pkg/usr/share/agclio-probe/payload"
                deb="$load_dir/agclio-scratch-probe.deb"
                if offline 30 dpkg-deb --build "$pkg" "$deb" >"$LOG_DIR/real-dpkg-build.log" 2>&1 &&
                   offline 30 dpkg-deb --extract "$deb" "$load_dir/extract" >>"$LOG_DIR/real-dpkg-build.log" 2>&1 &&
                   [ "$(cat "$load_dir/extract/usr/share/agclio-probe/payload")" = agclio ]; then
                    emit_check workload dpkg-local-build-extract pass
                    if command -v dpkg >/dev/null 2>&1; then
                        inst="$load_dir/installed"
                        mkdir -p "$inst/var/lib/dpkg/info" "$inst/var/lib/dpkg/updates"
                        : >"$inst/var/lib/dpkg/status"
                        if offline 60 dpkg --root="$inst" --admindir="$inst/var/lib/dpkg" --force-not-root --log="$inst/dpkg.log" --install "$deb" >"$LOG_DIR/real-dpkg-install.log" 2>&1 &&
                            [ "$(cat "$inst/usr/share/agclio-probe/payload")" = agclio ]; then
                            emit_check workload dpkg-scratch-install pass
                        else emit_check workload dpkg-scratch-install fail; fi
                    else emit_check workload dpkg-scratch-install missing; fi
                    if command -v apt-get >/dev/null 2>&1; then
                        tool_evidence apt-get
                        mkdir -p "$load_dir/apt/lists/partial" "$load_dir/apt/cache/archives/partial" "$load_dir/apt/etc"
                        : >"$load_dir/apt/status"; : >"$load_dir/apt/etc/sources.list"
                        if offline 30 apt-get --simulate --no-download -o "Dir::Etc=$load_dir/apt/etc" \
                            -o "Dir::State=$load_dir/apt" -o "Dir::State::status=$load_dir/apt/status" \
                            -o "Dir::Cache=$load_dir/apt/cache" -o "Dir::Etc::sourceparts=-" \
                            install "$deb" >"$LOG_DIR/real-apt-simulate.log" 2>&1; then
                            emit_check workload apt-offline-simulate pass
                        else emit_check workload apt-offline-simulate fail; fi
                    else emit_check workload apt-offline-simulate missing; fi
                else
                    emit_check workload dpkg-local-build-extract fail
                    emit_check workload dpkg-scratch-install skipped
                    emit_check workload apt-offline-simulate skipped
                fi
            else
                emit_check workload dpkg-local-build-extract missing
                emit_check workload dpkg-scratch-install missing
                emit_check workload apt-offline-simulate missing
            fi
        fi
        # WORK_DIR is cleaned by the original trap; bind-owned child is too.
    fi
fi

# ABI fixtures extend the same reports; never install a binary into /bin or
# write fixed names in the tester's real /tmp or /workspace.
if [ "$PROFILE" != extended ]; then
    emit_check extended abi-suite skipped
elif [ "$HAS_CC" -ne 1 ] || ! command -v timeout >/dev/null 2>&1; then
    emit_check extended abi-suite missing
else
    abi="$WORK_DIR/abi"
    mkdir -p "$abi"
    abi_bind="$abi/no-bind"
    if [ -n "$BIND_DIR" ]; then
        abi_bind=$(mktemp -d "$BIND_DIR/abi.XXXXXX") || abi_bind="$abi/no-bind"
        if [ -d "$abi_bind" ]; then printf 'payload' >"$abi_bind/common_workspace_identity"; fi
    fi
    # Escape literal quotes and backslashes in a caller-authorized bind path.
    c_escape() { printf '%s' "$1" | sed 's/\\/\\\\/g; s/"/\\"/g'; }
    c_tmp=$(c_escape "$abi")
    c_bin=$(c_escape "$BIN_DIR")
    c_bind=$(c_escape "$abi_bind")
    abi_compile() {
        src="$SCRIPT_DIR/$1"; out="$BIN_DIR/$2"; shift 2
        [ -f "$src" ] || return 125
        cc -O2 "-DAGCLIO_TEST_TMP=\"$c_tmp\"" "-DAGCLIO_TEST_BIN=\"$c_bin\"" "-DAGCLIO_TEST_BIND=\"$c_bind\"" "$src" -o "$out" "$@" >"$LOG_DIR/$(basename "$out").compile.log" 2>&1
    }
    # Existing M4/M5 source contracts, parameterized paths only. Aggregate
    # result does not convert fixture's explicitly skipped subtests to evidence.
    for kind in m4 m5; do
        if abi_compile "guest-rt-$kind.c" "agclio-$kind" -pthread; then
            if offline 120 "$BIN_DIR/agclio-$kind" >"$LOG_DIR/$kind.log" 2>&1; then emit_check extended "$kind" pass
            else emit_check extended "$kind" fail; fi
            grep -E '^(BEGIN |END |PASS |FAIL |M[45]_.*ALL_PASS)' "$LOG_DIR/$kind.log" | sed 's/[^[:print:]]//g' | head -n 100 | while IFS= read -r line; do
                # Keep only the known static case label and optional numeric rc.
                item=$(printf '%s\n' "$line" | grep -E '^(BEGIN|END) [A-Za-z0-9_()]+( rc=[0-9]+)?$|^M[45]_[A-Z_]+ALL_PASS$') || item=
                if [ -n "$item" ]; then emit_evidence "$kind $item"; continue; fi
                item=$(printf '%s\n' "$line" | sed -n 's/^PASS \([A-Za-z0-9_][A-Za-z0-9_]*\).*$/\1/p')
                [ -n "$item" ] || continue
                case "$line" in
                    *skipped*) emit_evidence "$kind $item skipped_subcase" ;;
                    *kernel_unsupported*) emit_evidence "$kind $item native_unsupported" ;;
                    *) emit_evidence "$kind $item fixture_pass" ;;
                esac
            done
        else
            code=$?; [ "$code" -eq 125 ] && emit_check extended "$kind" missing || emit_check extended "$kind" fail
        fi
    done
    if abi_compile guest-rt-common.c agclio-common; then
        if offline 60 "$BIN_DIR/agclio-common" >"$LOG_DIR/common.log" 2>&1; then
            emit_check extended common-complete pass
        else emit_check extended common-complete fail; fi
        for common_case in dirfd_errno openat2_basic openat2_beneath unicode_path hardlink_identity_delete hardlink_nofollow tmpfile_io tmpfile_publish unix_name_readback unix_datagram workspace_publish workspace_link_dest_first sysv_shm; do
            line=$(grep -F "\"name\":\"$common_case\"" "$LOG_DIR/common.log" | tail -n 1)
            case "$line" in
                *'"status":"pass"'*) status=pass ;;
                *'"status":"fail"'*) status=fail ;;
                *'"status":"unavailable"'*) status=unsupported ;;
                *'"status":"not_run"'*) status=skipped ;;
                *) status=missing ;;
            esac
            emit_check common "$common_case" "$status"
            err=$(printf '%s\n' "$line" | sed -n 's/.*"errno":\([0-9][0-9]*\).*/\1/p')
            [ -z "$err" ] || emit_evidence "common $common_case errno=$err"
        done
    else emit_check extended common-complete fail; fi
    if abi_compile guest-rt-execveat.c agclio-execveat; then
        if offline 70 "$BIN_DIR/agclio-execveat" >"$LOG_DIR/execveat.log" 2>&1; then emit_check extended execveat pass
        else emit_check extended execveat fail; fi
        grep -E '^(PASS [a-z0-9_]+|FAIL [a-z0-9_]+ status=[0-9]+ expected_exit=[0-9]+|EXECVEAT_COMPAT_PASS)$' "$LOG_DIR/execveat.log" | while IFS= read -r l; do emit_evidence "execveat $l"; done
    else emit_check extended execveat fail; fi
    if abi_compile guest-rt-exec-input.c agclio-exec-input; then
        for inputmode in scoped full; do
            if [ "$inputmode" = scoped ]; then set -- --execveat-only; else set --; fi
            if offline 60 "$BIN_DIR/agclio-exec-input" "$@" >"$LOG_DIR/input-$inputmode.log" 2>&1; then emit_check extended "exec-input-$inputmode" pass
            else emit_check extended "exec-input-$inputmode" fail; fi
            grep -E '^(PASS [a-z0-9_]+|FAIL [a-z0-9_]+ status=[0-9]+ expected_exit=[0-9]+|EXEC_INPUT_COMPAT_PASS)$' "$LOG_DIR/input-$inputmode.log" | while IFS= read -r l; do emit_evidence "exec-input-$inputmode $l"; done
        done
    else emit_check extended exec-input-scoped fail;emit_check extended exec-input-full skipped;fi
    if abi_compile guest-rt-exec-reclaim.c agclio-reclaim-pie -fPIE -pie &&
       abi_compile guest-rt-exec-reclaim.c agclio-reclaim-fixed -fno-pie -no-pie; then
        for mode in rw-repeat-sparse rw-repeat; do
            if offline 120 "$BIN_DIR/agclio-reclaim-pie" "--$mode" 64 0 >"$LOG_DIR/$mode.log" 2>&1 &&
                grep -q '^RW_REPEAT round=64 ' "$LOG_DIR/$mode.log"; then
                emit_check extended "$mode-measurement" pass
            else emit_check extended "$mode-measurement" fail; fi
            grep -E '^RW_REPEAT round=(0|1|16|32|64) pid=[0-9]+ [a-z0-9_= ]+$' "$LOG_DIR/$mode.log" | while IFS= read -r l; do emit_evidence "$mode $l"; done
        done
        if command -v node >/dev/null 2>&1; then
            cat >"$abi/node-rx.cjs" <<'NODE'
const assert=require('node:assert'),fs=require('node:fs'),cp=require('node:child_process');
const node=process.execPath,ino=fs.statSync(node,{bigint:true}).ino.toString();
let bytes=0n;
for(const line of fs.readFileSync('/proc/self/maps','utf8').trim().split('\n')){
  const f=line.split(/\s+/);
  if(f[1]?.[2]!=='x'||f[4]!==ino)continue;
  const [lo,hi]=f[0].split('-').map(x=>BigInt('0x'+x));bytes+=hi-lo;
}
console.log('PARENT_NODE_RX_BYTES='+bytes);
if(bytes===0n)process.exit(77);
const r=cp.spawnSync(process.argv[2],['--require-absent',node],{encoding:'utf8',timeout:30000});
process.stdout.write(r.stdout||'');
assert.strictEqual(r.status,0);
assert((r.stdout||'').includes('OLD_IMAGE_RX_BYTES=0\n'));
NODE
            offline 45 node "$abi/node-rx.cjs" "$BIN_DIR/agclio-reclaim-fixed" >"$LOG_DIR/node-rx.log" 2>&1
            code=$?
            case "$code" in 0) emit_check extended node-old-rx pass;; 77) emit_check extended node-old-rx unsupported;; *) emit_check extended node-old-rx fail;; esac
            grep -E '^(PARENT_NODE_RX_BYTES|OLD_IMAGE_RX_BYTES)=[0-9]+$' "$LOG_DIR/node-rx.log" | while IFS= read -r l; do emit_evidence "$l"; done
        else emit_check extended node-old-rx missing;fi
        case "$EXECUTOR" in
            agclio_rt|agclio_rt_baseline)
                for mode in failed-exec shared-mm signal-exec; do
                    if offline 60 "$BIN_DIR/agclio-reclaim-pie" "--$mode" "$BIN_DIR/agclio-reclaim-pie" >"$LOG_DIR/$mode.log" 2>&1; then emit_check extended "rt-$mode" pass
                    else emit_check extended "rt-$mode" fail; fi
                done ;;
            *) emit_check extended rt-failed-exec skipped;emit_check extended rt-shared-mm skipped;emit_check extended rt-signal-exec skipped ;;
        esac
    else
        emit_check extended rw-repeat-sparse-measurement fail
        emit_check extended rw-repeat-measurement skipped
    fi
    if abi_compile guest-rt-exec-state.c agclio-exec-state -pthread; then
        case "$EXECUTOR" in agclio_rt) expectation=candidate;; agclio_rt_baseline) expectation=baseline;; *) expectation=native;; esac
        for mode in normal robust timer altstack failed; do
            if offline 60 "$BIN_DIR/agclio-exec-state" "$mode" "$expectation" >"$LOG_DIR/state-$mode.log" 2>&1; then emit_check extended "exec-state-$mode" pass
            else emit_check extended "exec-state-$mode" fail; fi
            grep -E '^EXEC_STATE mode=[a-z]+ engine=[a-z]+ [a-z0-9_= ]+$' "$LOG_DIR/state-$mode.log" | while IFS= read -r l; do emit_evidence "$l"; done
        done
    else emit_check extended exec-state fail;fi
    if abi_compile guest-rt-tmpfile-fd.c agclio-tmpfile-fd; then
        mkdir -p "$abi/tmpfile"
        fdmode=native; [ ! -d "$abi_bind" ] || fdmode=guest
        if offline 40 "$BIN_DIR/agclio-tmpfile-fd" "$abi/tmpfile" "$abi_bind" "$fdmode" >"$LOG_DIR/tmpfile-fd.log" 2>&1; then
            if grep -q '^TMPFILE_PUBLISH_ERRNO=0$' "$LOG_DIR/tmpfile-fd.log" && grep -q '^TMPFILE_INODE_IDENTITY=1$' "$LOG_DIR/tmpfile-fd.log"; then
                emit_check extended tmpfile-fd-identity pass
            elif grep -Eq '^TMPFILE_PUBLISH_ERRNO=(1|2|13|38|95)$' "$LOG_DIR/tmpfile-fd.log"; then
                emit_check extended tmpfile-fd-identity unsupported
            else emit_check extended tmpfile-fd-identity fail; fi
        else emit_check extended tmpfile-fd-identity fail;fi
        grep -E '^TMPFILE_[A-Z_]+=(unavailable|[0-9]+)$' "$LOG_DIR/tmpfile-fd.log" | while IFS= read -r l; do emit_evidence "$l"; done
    else emit_check extended tmpfile-fd-identity fail;fi
fi
