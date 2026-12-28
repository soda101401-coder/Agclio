package com.agclio.data.local

import kotlinx.coroutines.CancellationException

/** Evidence from the selected Linux runtime, not from an Agent model or its sandbox. */
enum class ToolProbeState { PASSED, FAILED, MISSING, PRESENT, SKIPPED, UNKNOWN }

data class RuntimeToolReport(
    val runtime: RuntimeEnvironmentIdentity,
    val checks: Map<String, ToolProbeState>,
    val complete: Boolean,
    val exitCode: Int?,
    val failure: String? = null
) {
    // Crest/Burrow may emulate namespace syscalls. Helper presence never proves isolation.
    val sandboxIsolation: ToolProbeState get() = ToolProbeState.UNKNOWN
}

/** Explicit, offline diagnostics. Never runs on Agent startup or changes executor selection. */
object RuntimeToolCompatibility {
    internal val checkNames = listOf("cwd", "shell", "atomic-file", "ripgrep", "git-worktree",
        "python-stdio", "mcp-legacy-stdio", "node-stdio", "bun-stdio", "shell-streams", "npm", "npx", "pnpm", "socat", "bwrap", "unshare",
        "userns-launch", "bwrap-launch", "bwrap-readonly", "native-runner-guest-contract")
    private val helpers = setOf("npm", "npx", "pnpm", "socat", "bwrap", "unshare")
    private val mandatory = setOf("cwd", "shell", "atomic-file", "shell-streams")

    suspend fun inspect(runtime: RuntimeEnvironment, workingDirectory: String = runtime.homePath): RuntimeToolReport {
        require(runtime.identity.type == RuntimeEnvironmentType.INDEPENDENT_LINUX) {
            "Tool diagnostics require a selected independent Linux runtime"
        }
        require(workingDirectory.startsWith("/") && '\u0000' !in workingDirectory)
        return try {
            val result = runtime.executeArgv(listOf("/bin/sh", "-c", probe, "agclio-tool-probe", workingDirectory),
                timeoutSeconds = 30, workingDir = workingDirectory)
            parse(runtime.identity, result.output, result.exitCode)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            RuntimeToolReport(runtime.identity, checkNames.associateWith { ToolProbeState.UNKNOWN },
                false, null, LinuxCompatibility.failureDetail("Guest tool probe", failure).take(1024))
        }
    }

    internal fun parse(runtime: RuntimeEnvironmentIdentity, output: String, exitCode: Int): RuntimeToolReport {
        val lines = output.lineSequence().toList()
        val states = checkNames.associateWith { name ->
            val prefix = "agclio-tool:$name="
            val values = lines.filter { it.startsWith(prefix) }.map { it.removePrefix(prefix) }
            when (values.singleOrNull()) {
                "passed" -> if (name in helpers) ToolProbeState.UNKNOWN else ToolProbeState.PASSED
                "failed" -> if (name in helpers) ToolProbeState.UNKNOWN else ToolProbeState.FAILED
                "missing" -> if (name in mandatory) ToolProbeState.UNKNOWN else ToolProbeState.MISSING
                "present" -> if (name in helpers) ToolProbeState.PRESENT else ToolProbeState.UNKNOWN
                "skipped" -> if (name == "bwrap-readonly") ToolProbeState.SKIPPED else ToolProbeState.UNKNOWN
                else -> ToolProbeState.UNKNOWN
            }
        }
        val complete = exitCode == 0 && lines.count { it == "agclio-tool:complete" } == 1 &&
            states.values.none { it == ToolProbeState.UNKNOWN }
        return RuntimeToolReport(runtime, states, complete, exitCode,
            if (complete) null else "Incomplete tool execution probe")
    }

    internal val probe = """
        set -u
        mark() { printf 'agclio-tool:%s=%s\n' "${'$'}1" "${'$'}2"; }
        check() { name="${'$'}1"; shift; if "${'$'}@" >/dev/null 2>&1; then mark "${'$'}name" passed; else mark "${'$'}name" failed; fi; }
        optional() { name="${'$'}1"; executable="${'$'}2"; shift 2; if command -v "${'$'}executable" >/dev/null 2>&1; then check "${'$'}name" "${'$'}@"; else mark "${'$'}name" missing; fi; }
        expected="${'$'}(cd "${'$'}1" && pwd -P)" || exit 1
        actual="${'$'}(pwd -P)" || exit 1
        check cwd test "${'$'}expected" = "${'$'}actual"
        check shell /bin/sh -c 'test "${'$'}(printf agent | cat)" = agent && (exit 23); test "${'$'}?" = 23'
        d="${'$'}(mktemp -d /tmp/agclio-tools.XXXXXX)" || exit 1
        trap 'rm -rf "${'$'}d"' EXIT
        trap 'exit 130' INT
        trap 'exit 143' TERM
        atomic_file() {
            printf old > "${'$'}d/file" &&
            printf agclio-probe > "${'$'}d/replacement" &&
            mv -f "${'$'}d/replacement" "${'$'}d/file" &&
            test "${'$'}(cat "${'$'}d/file")" = agclio-probe
        }
        check atomic-file atomic_file
        optional ripgrep rg rg --no-config -F -q agclio-probe "${'$'}d/file"
        git_worktree() (
            unset GIT_DIR GIT_WORK_TREE GIT_INDEX_FILE GIT_COMMON_DIR GIT_OBJECT_DIRECTORY GIT_ALTERNATE_OBJECT_DIRECTORIES GIT_CONFIG_PARAMETERS GIT_CONFIG
            export GIT_CONFIG_NOSYSTEM=1 GIT_CONFIG_GLOBAL=/dev/null GIT_CONFIG_COUNT=0
            export GIT_AUTHOR_NAME=Agclio GIT_AUTHOR_EMAIL=probe@localhost GIT_COMMITTER_NAME=Agclio GIT_COMMITTER_EMAIL=probe@localhost
            git init -q --template= "${'$'}d/repo" &&
            git -C "${'$'}d/repo" -c core.hooksPath=/dev/null -c commit.gpgsign=false commit -q --allow-empty -m probe &&
            git -C "${'$'}d/repo" -c core.hooksPath=/dev/null worktree add -q --detach "${'$'}d/worktree" HEAD &&
            test "${'$'}(git -C "${'$'}d/repo" rev-parse HEAD)" = "${'$'}(git -C "${'$'}d/worktree" rev-parse HEAD)" &&
            git -C "${'$'}d/repo" worktree remove "${'$'}d/worktree"
        )
        optional git-worktree git git_worktree
        optional python-stdio python3 python3 -c 'import subprocess,json; msg={"jsonrpc":"2.0","id":1,"method":"ping"}; child=subprocess.run(["python3","-c","import sys,json; print(json.dumps(json.loads(sys.stdin.readline())))"],input=json.dumps(msg)+"\n",text=True,capture_output=True,timeout=4,check=True); assert json.loads(child.stdout)==msg'
        mcp_legacy_stdio() {
            python3 - <<'AGCLIO_MCP_PY'
        import json, os, selectors, subprocess, sys
        server = '''
        import json, sys
        phase = 0
        for line in sys.stdin:
            request = json.loads(line)
            method = request["method"]
            if method == "initialize" and phase == 0:
                assert request["params"]["protocolVersion"] == "2025-11-25"
                result = {"protocolVersion":"2025-11-25","capabilities":{"tools":{}},"serverInfo":{"name":"agclio-fixture","version":"1"}}
                phase = 1
            elif method == "notifications/initialized" and phase == 1:
                phase = 2
                continue
            elif method == "tools/list" and phase == 2:
                result = {"tools":[{"name":"echo","inputSchema":{"type":"object","properties":{"text":{"type":"string"}},"required":["text"]}}]}
                phase = 3
            elif method == "tools/call" and phase == 3:
                assert request["params"]["name"] == "echo"
                result = {"content":[{"type":"text","text":request["params"]["arguments"]["text"]}]}
                phase = 4
            else:
                raise RuntimeError("invalid fixture lifecycle")
            print(json.dumps({"jsonrpc":"2.0","id":request["id"],"result":result}), flush=True)
        sys.exit(0 if phase == 4 else 1)
        '''
        p = subprocess.Popen([sys.executable, "-u", "-c", server], stdin=subprocess.PIPE,
                             stdout=subprocess.PIPE, stderr=subprocess.DEVNULL)
        selector = selectors.DefaultSelector()
        selector.register(p.stdout, selectors.EVENT_READ)
        def send(method, params=None, request_id=None):
            obj = {"jsonrpc":"2.0","method":method}
            if params is not None:
                obj["params"] = params
            if request_id is not None:
                obj["id"] = request_id
            p.stdin.write((json.dumps(obj)+"\n").encode())
            p.stdin.flush()
        def receive(request_id):
            # Single byte reads avoid BufferedReader hiding data from select.
            import time
            deadline = time.monotonic() + 3
            line = bytearray()
            while len(line) < 8192:
                remaining = deadline - time.monotonic()
                assert remaining > 0 and selector.select(remaining)
                byte = os.read(p.stdout.fileno(), 1)
                assert byte
                if byte == b"\n":
                    break
                line.extend(byte)
            else:
                raise RuntimeError("oversized MCP frame")
            response = json.loads(line)
            assert response["jsonrpc"] == "2.0" and response["id"] == request_id
            return response["result"]
        try:
            send("initialize", {"protocolVersion":"2025-11-25","capabilities":{},"clientInfo":{"name":"agclio-probe","version":"1"}}, 1)
            assert receive(1)["protocolVersion"] == "2025-11-25"
            send("notifications/initialized")
            send("tools/list", {}, 2)
            assert receive(2)["tools"][0]["name"] == "echo"
            send("tools/call", {"name":"echo","arguments":{"text":"agclio-mcp"}}, 3)
            assert receive(3)["content"] == [{"type":"text","text":"agclio-mcp"}]
            p.stdin.close()
            assert p.wait(timeout=3) == 0
        finally:
            selector.close()
            if p.poll() is None:
                p.kill()
                p.wait(timeout=3)
            if not p.stdin.closed:
                p.stdin.close()
            p.stdout.close()
        AGCLIO_MCP_PY
        }
        optional mcp-legacy-stdio python3 mcp_legacy_stdio
        optional node-stdio node node -e 'const {spawnSync}=require("node:child_process");const msg={jsonrpc:"2.0",id:1,method:"ping"};const child=spawnSync(process.execPath,["-e","process.stdin.pipe(process.stdout)"],{input:JSON.stringify(msg)+"\n",encoding:"utf8",timeout:4000});if(child.status!==0||JSON.parse(child.stdout).id!==msg.id)process.exit(1)'
        optional bun-stdio bun bun -e 'const {spawnSync}=require("node:child_process");const child=spawnSync(process.execPath,["-e","process.stdin.pipe(process.stdout)"],{input:"agclio-bun",encoding:"utf8",timeout:4000});if(child.status!==0||child.stdout!=="agclio-bun")process.exit(1)'
        shell_streams() {
            /bin/sh -c 'printf out; printf err >&2; exit 23' > "${'$'}d/stdout" 2> "${'$'}d/stderr"
            code="${'$'}?"
            test "${'$'}code" = 23 && test "${'$'}(cat "${'$'}d/stdout")" = out && test "${'$'}(cat "${'$'}d/stderr")" = err
        }
        check shell-streams shell_streams
        for helper in npm npx pnpm socat bwrap unshare; do
            if command -v "${'$'}helper" >/dev/null 2>&1; then mark "${'$'}helper" present; else mark "${'$'}helper" missing; fi
        done
        userns_launch() {
            result="${'$'}(unshare --user --map-root-user /bin/sh -c 'printf agclio-userns' 2>/dev/null)" &&
                test "${'$'}result" = agclio-userns
        }
        optional userns-launch unshare userns_launch
        bwrap_launch() {
            result="${'$'}(bwrap --unshare-user --die-with-parent --ro-bind / / --ro-bind "${'$'}d" "${'$'}d" --chdir "${'$'}d" -- /bin/sh -c 'test "${'$'}(cat "${'$'}1")" = original && printf agclio-bwrap' agclio "${'$'}d/bwrap-canary" 2>/dev/null)" &&
                test "${'$'}result" = agclio-bwrap
        }
        bwrap_readonly() {
            result="${'$'}(bwrap --unshare-user --die-with-parent --ro-bind / / --ro-bind "${'$'}d" "${'$'}d" --chdir "${'$'}d" -- /bin/sh -c 'test "${'$'}(cat "${'$'}1")" = original || exit 10; if (printf changed > "${'$'}1") 2>/dev/null; then exit 11; fi; printf agclio-denied' agclio "${'$'}d/bwrap-canary" 2>/dev/null)" &&
                test "${'$'}result" = agclio-denied && test "${'$'}(cat "${'$'}d/bwrap-canary")" = original
        }
        if command -v bwrap >/dev/null 2>&1; then
            if printf original > "${'$'}d/bwrap-canary" && test -w "${'$'}d/bwrap-canary" && bwrap_launch; then
                mark bwrap-launch passed
                check bwrap-readonly bwrap_readonly
            else
                mark bwrap-launch failed
                mark bwrap-readonly skipped
            fi
        else
            mark bwrap-launch missing
            mark bwrap-readonly missing
        fi
        # Match the separately verified Linux runner's host-network CLI profile,
        # not a weaker fallback for its isolated network profile. A successful
        # guest check is still not a native Android executor result.
        native_runner_guest_contract() (
            mkdir "${'$'}d/native-project" "${'$'}d/native-profile" "${'$'}d/native-ro" "${'$'}d/native-root" || exit 1
            for anchor in dev proc tmp run mnt bin lib lib64 usr; do
                mkdir "${'$'}d/native-root/${'$'}anchor" || exit 1
            done
            printf original > "${'$'}d/native-ro/canary" || exit 1
            printf '%s\0' --setenv AGCLIO_PREVIEW_VALUE "literal ; --bind" > "${'$'}d/native-args" || exit 1
            wrapper="${'$'}(command -v bwrap)" || exit 1
            result="${'$'}(env -i PATH=/usr/local/bin:/usr/bin:/bin "${'$'}wrapper" \
                --unshare-user --disable-userns --unshare-pid --unshare-ipc --unshare-uts \
                --cap-drop ALL --new-session --die-with-parent --ro-bind "${'$'}d/native-root" / \
                --ro-bind /bin /bin --ro-bind /usr /usr --ro-bind /lib /lib --ro-bind-try /lib64 /lib64 \
                --dev /dev --proc /proc --perms 1777 --size 67108864 --tmpfs /tmp \
                --size 16777216 --tmpfs /run --size 1048576 --tmpfs /mnt \
                --dir /mnt/agclio --bind "${'$'}d/native-project" /mnt/agclio \
                --dir /mnt/agclio-profile --bind "${'$'}d/native-profile" /mnt/agclio-profile \
                --dir /mnt/agclio-ro --ro-bind "${'$'}d/native-ro" /mnt/agclio-ro \
                --clearenv --setenv PATH /mnt/agclio-profile/.local/bin:/mnt/agclio-profile/.npm-global/bin:/usr/local/bin:/usr/bin:/bin \
                --setenv HOME /mnt/agclio-profile --setenv NPM_CONFIG_PREFIX /mnt/agclio-profile/.npm-global \
                --setenv LANG C --setenv TMPDIR /tmp --chdir /mnt/agclio --args 3 -- \
                /bin/sh -c \
                'test "${'$'}(pwd -P)" = /mnt/agclio && test "${'$'}HOME" = /mnt/agclio-profile &&
                 test "${'$'}NPM_CONFIG_PREFIX" = /mnt/agclio-profile/.npm-global &&
                 test "${'$'}AGCLIO_PREVIEW_VALUE" = "literal ; --bind" &&
                 test "${'$'}(cat /mnt/agclio-ro/canary)" = original || exit 10
                 if (printf changed > /mnt/agclio-ro/canary) 2>/dev/null; then exit 11; fi
                 printf project > /mnt/agclio/result && printf profile > "${'$'}HOME/result" &&
                 printf agclio-native-contract' 3< "${'$'}d/native-args" 2>/dev/null)" &&
            test "${'$'}result" = agclio-native-contract &&
            test "${'$'}(cat "${'$'}d/native-ro/canary")" = original &&
            test "${'$'}(cat "${'$'}d/native-project/result")" = project &&
            test "${'$'}(cat "${'$'}d/native-profile/result")" = profile
        )
        optional native-runner-guest-contract bwrap native_runner_guest_contract
        printf '%s\n' 'agclio-tool:complete'
    """.trimIndent()
}
