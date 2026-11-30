package ai.antigem.data.local

import kotlinx.coroutines.CancellationException

/** Evidence from the selected Linux runtime, not from an Agent model or its sandbox. */
enum class ToolProbeState { PASSED, FAILED, MISSING, PRESENT, UNKNOWN }

data class RuntimeToolReport(
    val runtime: RuntimeEnvironmentIdentity,
    val checks: Map<String, ToolProbeState>,
    val complete: Boolean,
    val exitCode: Int?,
    val failure: String? = null
) {
    // PRoot/Crest may emulate namespace syscalls. Helper presence never proves isolation.
    val sandboxIsolation: ToolProbeState get() = ToolProbeState.UNKNOWN
}

/** Explicit, offline diagnostics. Never runs on Agent startup or changes executor selection. */
object RuntimeToolCompatibility {
    internal val checkNames = listOf("cwd", "shell", "atomic-file", "ripgrep", "git-worktree",
        "python-stdio", "node-stdio", "bwrap", "unshare")
    private val helpers = setOf("bwrap", "unshare")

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
                false, null, failure.javaClass.simpleName)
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
                "missing" -> ToolProbeState.MISSING
                "present" -> if (name in helpers) ToolProbeState.PRESENT else ToolProbeState.UNKNOWN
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
        mark() { printf 'agclio-tool:%s=%s\n' "${'1" "$2"; }
        check() { name="$1"; shift; if "$@" >/dev/null 2>&1; then mark "$name" passed; else mark "$name" failed; fi; }
        optional() { name="$1"; executable="$2"; shift 2; if command -v "$executable" >/dev/null 2>&1; then check "$name" "$@"; else mark "$name" missing; fi; }
        expected="$(cd "$1" && pwd -P)" || exit 1
        actual="$(pwd -P)" || exit 1
        check cwd test "$expected" = "$actual"
        check shell /bin/sh -c 'test "$(printf agent | cat)" = agent && (exit 23); test "$?" = 23'
        d="$(mktemp -d /tmp/agclio-tools.XXXXXX)" || exit 1
        trap 'rm -rf "$d"' EXIT
        trap 'exit 130' INT
        trap 'exit 143' TERM
        atomic_file() {
            printf old > "$d/file" &&
            printf agclio-probe > "$d/replacement" &&
            mv -f "$d/replacement" "$d/file" &&
            test "$(cat "$d/file")" = agclio-probe
        }
        check atomic-file atomic_file
        optional ripgrep rg rg --no-config -F -q agclio-probe "$d/file"
        git_worktree() (
            unset GIT_DIR GIT_WORK_TREE GIT_INDEX_FILE GIT_COMMON_DIR GIT_OBJECT_DIRECTORY GIT_ALTERNATE_OBJECT_DIRECTORIES GIT_CONFIG_PARAMETERS
            export GIT_CONFIG_NOSYSTEM=1 GIT_CONFIG_GLOBAL=/dev/null GIT_CONFIG_COUNT=0
            export GIT_AUTHOR_NAME=Agclio GIT_AUTHOR_EMAIL=probe@localhost GIT_COMMITTER_NAME=Agclio GIT_COMMITTER_EMAIL=probe@localhost
            git init -q --template= "$d/repo" &&
            git -C "$d/repo" -c core.hooksPath=/dev/null -c commit.gpgsign=false commit -q --allow-empty -m probe &&
            git -C "$d/repo" -c core.hooksPath=/dev/null worktree add -q --detach "$d/worktree" HEAD &&
            test "$(git -C "$d/repo" rev-parse HEAD)" = "$(git -C "$d/worktree" rev-parse HEAD)" &&
            git -C "$d/repo" worktree remove "$d/worktree"
        )
        optional git-worktree git git_worktree
        optional python-stdio python3 python3 -c 'import subprocess,json; msg={"jsonrpc":"2.0","id":1,"method":"ping"}; child=subprocess.run(["python3","-c","import sys,json; print(json.dumps(json.loads(sys.stdin.readline())))"],input=json.dumps(msg)+"\n",text=True,capture_output=True,timeout=4,check=True); assert json.loads(child.stdout)==msg'
        optional node-stdio node node -e 'const {spawnSync}=require("node:child_process"); const msg={jsonrpc:"2.0",id:1,method:"ping"};const child=spawnSync(process.execPath,["-e","process.stdin.once(\x27data\x27,d=>process.stdout.write(d))"],{input:JSON.stringify(msg)+"\n",encoding:"utf8",timeout:4000}); if(child.status!==0||JSON.parse(child.stdout).id!==msg.id)process.exit(1)'
        for helper in bwrap unshare; do
            if command -v "$helper" >/dev/null 2>&1; then mark "$helper" present; else mark "$helper" missing; fi
        done
        printf '%s\n' 'agclio-tool:complete'
        }1" "${'2"; }
        check() { name="$1"; shift; if "$@" >/dev/null 2>&1; then mark "$name" passed; else mark "$name" failed; fi; }
        optional() { name="$1"; executable="$2"; shift 2; if command -v "$executable" >/dev/null 2>&1; then check "$name" "$@"; else mark "$name" missing; fi; }
        expected="$(cd "$1" && pwd -P)" || exit 1
        actual="$(pwd -P)" || exit 1
        check cwd test "$expected" = "$actual"
        check shell /bin/sh -c 'test "$(printf agent | cat)" = agent && (exit 23); test "$?" = 23'
        d="$(mktemp -d /tmp/agclio-tools.XXXXXX)" || exit 1
        trap 'rm -rf "$d"' EXIT
        trap 'exit 130' INT
        trap 'exit 143' TERM
        atomic_file() {
            printf old > "$d/file" &&
            printf agclio-probe > "$d/replacement" &&
            mv -f "$d/replacement" "$d/file" &&
            test "$(cat "$d/file")" = agclio-probe
        }
        check atomic-file atomic_file
        optional ripgrep rg rg --no-config -F -q agclio-probe "$d/file"
        git_worktree() (
            unset GIT_DIR GIT_WORK_TREE GIT_INDEX_FILE GIT_COMMON_DIR GIT_OBJECT_DIRECTORY GIT_ALTERNATE_OBJECT_DIRECTORIES GIT_CONFIG_PARAMETERS
            export GIT_CONFIG_NOSYSTEM=1 GIT_CONFIG_GLOBAL=/dev/null GIT_CONFIG_COUNT=0
            export GIT_AUTHOR_NAME=Agclio GIT_AUTHOR_EMAIL=probe@localhost GIT_COMMITTER_NAME=Agclio GIT_COMMITTER_EMAIL=probe@localhost
            git init -q --template= "$d/repo" &&
            git -C "$d/repo" -c core.hooksPath=/dev/null -c commit.gpgsign=false commit -q --allow-empty -m probe &&
            git -C "$d/repo" -c core.hooksPath=/dev/null worktree add -q --detach "$d/worktree" HEAD &&
            test "$(git -C "$d/repo" rev-parse HEAD)" = "$(git -C "$d/worktree" rev-parse HEAD)" &&
            git -C "$d/repo" worktree remove "$d/worktree"
        )
        optional git-worktree git git_worktree
        optional python-stdio python3 python3 -c 'import subprocess,json; msg={"jsonrpc":"2.0","id":1,"method":"ping"}; child=subprocess.run(["python3","-c","import sys,json; print(json.dumps(json.loads(sys.stdin.readline())))"],input=json.dumps(msg)+"\n",text=True,capture_output=True,timeout=4,check=True); assert json.loads(child.stdout)==msg'
        optional node-stdio node node -e 'const {spawnSync}=require("node:child_process"); const msg={jsonrpc:"2.0",id:1,method:"ping"};const child=spawnSync(process.execPath,["-e","process.stdin.once(\x27data\x27,d=>process.stdout.write(d))"],{input:JSON.stringify(msg)+"\n",encoding:"utf8",timeout:4000}); if(child.status!==0||JSON.parse(child.stdout).id!==msg.id)process.exit(1)'
        for helper in bwrap unshare; do
            if command -v "$helper" >/dev/null 2>&1; then mark "$helper" present; else mark "$helper" missing; fi
        done
        printf '%s\n' 'agclio-tool:complete'
        }2"; }
        check() { name="${'1"; shift; if "$@" >/dev/null 2>&1; then mark "$name" passed; else mark "$name" failed; fi; }
        optional() { name="$1"; executable="$2"; shift 2; if command -v "$executable" >/dev/null 2>&1; then check "$name" "$@"; else mark "$name" missing; fi; }
        expected="$(cd "$1" && pwd -P)" || exit 1
        actual="$(pwd -P)" || exit 1
        check cwd test "$expected" = "$actual"
        check shell /bin/sh -c 'test "$(printf agent | cat)" = agent && (exit 23); test "$?" = 23'
        d="$(mktemp -d /tmp/agclio-tools.XXXXXX)" || exit 1
        trap 'rm -rf "$d"' EXIT
        trap 'exit 130' INT
        trap 'exit 143' TERM
        atomic_file() {
            printf old > "$d/file" &&
            printf agclio-probe > "$d/replacement" &&
            mv -f "$d/replacement" "$d/file" &&
            test "$(cat "$d/file")" = agclio-probe
        }
        check atomic-file atomic_file
        optional ripgrep rg rg --no-config -F -q agclio-probe "$d/file"
        git_worktree() (
            unset GIT_DIR GIT_WORK_TREE GIT_INDEX_FILE GIT_COMMON_DIR GIT_OBJECT_DIRECTORY GIT_ALTERNATE_OBJECT_DIRECTORIES GIT_CONFIG_PARAMETERS
            export GIT_CONFIG_NOSYSTEM=1 GIT_CONFIG_GLOBAL=/dev/null GIT_CONFIG_COUNT=0
            export GIT_AUTHOR_NAME=Agclio GIT_AUTHOR_EMAIL=probe@localhost GIT_COMMITTER_NAME=Agclio GIT_COMMITTER_EMAIL=probe@localhost
            git init -q --template= "$d/repo" &&
            git -C "$d/repo" -c core.hooksPath=/dev/null -c commit.gpgsign=false commit -q --allow-empty -m probe &&
            git -C "$d/repo" -c core.hooksPath=/dev/null worktree add -q --detach "$d/worktree" HEAD &&
            test "$(git -C "$d/repo" rev-parse HEAD)" = "$(git -C "$d/worktree" rev-parse HEAD)" &&
            git -C "$d/repo" worktree remove "$d/worktree"
        )
        optional git-worktree git git_worktree
        optional python-stdio python3 python3 -c 'import subprocess,json; msg={"jsonrpc":"2.0","id":1,"method":"ping"}; child=subprocess.run(["python3","-c","import sys,json; print(json.dumps(json.loads(sys.stdin.readline())))"],input=json.dumps(msg)+"\n",text=True,capture_output=True,timeout=4,check=True); assert json.loads(child.stdout)==msg'
        optional node-stdio node node -e 'const {spawnSync}=require("node:child_process"); const msg={jsonrpc:"2.0",id:1,method:"ping"};const child=spawnSync(process.execPath,["-e","process.stdin.once(\x27data\x27,d=>process.stdout.write(d))"],{input:JSON.stringify(msg)+"\n",encoding:"utf8",timeout:4000}); if(child.status!==0||JSON.parse(child.stdout).id!==msg.id)process.exit(1)'
        for helper in bwrap unshare; do
            if command -v "$helper" >/dev/null 2>&1; then mark "$helper" present; else mark "$helper" missing; fi
        done
        printf '%s\n' 'agclio-tool:complete'
        }1"; shift; if "${'@" >/dev/null 2>&1; then mark "$name" passed; else mark "$name" failed; fi; }
        optional() { name="$1"; executable="$2"; shift 2; if command -v "$executable" >/dev/null 2>&1; then check "$name" "$@"; else mark "$name" missing; fi; }
        expected="$(cd "$1" && pwd -P)" || exit 1
        actual="$(pwd -P)" || exit 1
        check cwd test "$expected" = "$actual"
        check shell /bin/sh -c 'test "$(printf agent | cat)" = agent && (exit 23); test "$?" = 23'
        d="$(mktemp -d /tmp/agclio-tools.XXXXXX)" || exit 1
        trap 'rm -rf "$d"' EXIT
        trap 'exit 130' INT
        trap 'exit 143' TERM
        atomic_file() {
            printf old > "$d/file" &&
            printf agclio-probe > "$d/replacement" &&
            mv -f "$d/replacement" "$d/file" &&
            test "$(cat "$d/file")" = agclio-probe
        }
        check atomic-file atomic_file
        optional ripgrep rg rg --no-config -F -q agclio-probe "$d/file"
        git_worktree() (
            unset GIT_DIR GIT_WORK_TREE GIT_INDEX_FILE GIT_COMMON_DIR GIT_OBJECT_DIRECTORY GIT_ALTERNATE_OBJECT_DIRECTORIES GIT_CONFIG_PARAMETERS
            export GIT_CONFIG_NOSYSTEM=1 GIT_CONFIG_GLOBAL=/dev/null GIT_CONFIG_COUNT=0
            export GIT_AUTHOR_NAME=Agclio GIT_AUTHOR_EMAIL=probe@localhost GIT_COMMITTER_NAME=Agclio GIT_COMMITTER_EMAIL=probe@localhost
            git init -q --template= "$d/repo" &&
            git -C "$d/repo" -c core.hooksPath=/dev/null -c commit.gpgsign=false commit -q --allow-empty -m probe &&
            git -C "$d/repo" -c core.hooksPath=/dev/null worktree add -q --detach "$d/worktree" HEAD &&
            test "$(git -C "$d/repo" rev-parse HEAD)" = "$(git -C "$d/worktree" rev-parse HEAD)" &&
            git -C "$d/repo" worktree remove "$d/worktree"
        )
        optional git-worktree git git_worktree
        optional python-stdio python3 python3 -c 'import subprocess,json; msg={"jsonrpc":"2.0","id":1,"method":"ping"}; child=subprocess.run(["python3","-c","import sys,json; print(json.dumps(json.loads(sys.stdin.readline())))"],input=json.dumps(msg)+"\n",text=True,capture_output=True,timeout=4,check=True); assert json.loads(child.stdout)==msg'
        optional node-stdio node node -e 'const {spawnSync}=require("node:child_process"); const msg={jsonrpc:"2.0",id:1,method:"ping"};const child=spawnSync(process.execPath,["-e","process.stdin.once(\x27data\x27,d=>process.stdout.write(d))"],{input:JSON.stringify(msg)+"\n",encoding:"utf8",timeout:4000}); if(child.status!==0||JSON.parse(child.stdout).id!==msg.id)process.exit(1)'
        for helper in bwrap unshare; do
            if command -v "$helper" >/dev/null 2>&1; then mark "$helper" present; else mark "$helper" missing; fi
        done
        printf '%s\n' 'agclio-tool:complete'
        }@" >/dev/null 2>&1; then mark "${'name" passed; else mark "$name" failed; fi; }
        optional() { name="$1"; executable="$2"; shift 2; if command -v "$executable" >/dev/null 2>&1; then check "$name" "$@"; else mark "$name" missing; fi; }
        expected="$(cd "$1" && pwd -P)" || exit 1
        actual="$(pwd -P)" || exit 1
        check cwd test "$expected" = "$actual"
        check shell /bin/sh -c 'test "$(printf agent | cat)" = agent && (exit 23); test "$?" = 23'
        d="$(mktemp -d /tmp/agclio-tools.XXXXXX)" || exit 1
        trap 'rm -rf "$d"' EXIT
        trap 'exit 130' INT
        trap 'exit 143' TERM
        atomic_file() {
            printf old > "$d/file" &&
            printf agclio-probe > "$d/replacement" &&
            mv -f "$d/replacement" "$d/file" &&
            test "$(cat "$d/file")" = agclio-probe
        }
        check atomic-file atomic_file
        optional ripgrep rg rg --no-config -F -q agclio-probe "$d/file"
        git_worktree() (
            unset GIT_DIR GIT_WORK_TREE GIT_INDEX_FILE GIT_COMMON_DIR GIT_OBJECT_DIRECTORY GIT_ALTERNATE_OBJECT_DIRECTORIES GIT_CONFIG_PARAMETERS
            export GIT_CONFIG_NOSYSTEM=1 GIT_CONFIG_GLOBAL=/dev/null GIT_CONFIG_COUNT=0
            export GIT_AUTHOR_NAME=Agclio GIT_AUTHOR_EMAIL=probe@localhost GIT_COMMITTER_NAME=Agclio GIT_COMMITTER_EMAIL=probe@localhost
            git init -q --template= "$d/repo" &&
            git -C "$d/repo" -c core.hooksPath=/dev/null -c commit.gpgsign=false commit -q --allow-empty -m probe &&
            git -C "$d/repo" -c core.hooksPath=/dev/null worktree add -q --detach "$d/worktree" HEAD &&
            test "$(git -C "$d/repo" rev-parse HEAD)" = "$(git -C "$d/worktree" rev-parse HEAD)" &&
            git -C "$d/repo" worktree remove "$d/worktree"
        )
        optional git-worktree git git_worktree
        optional python-stdio python3 python3 -c 'import subprocess,json; msg={"jsonrpc":"2.0","id":1,"method":"ping"}; child=subprocess.run(["python3","-c","import sys,json; print(json.dumps(json.loads(sys.stdin.readline())))"],input=json.dumps(msg)+"\n",text=True,capture_output=True,timeout=4,check=True); assert json.loads(child.stdout)==msg'
        optional node-stdio node node -e 'const {spawnSync}=require("node:child_process"); const msg={jsonrpc:"2.0",id:1,method:"ping"};const child=spawnSync(process.execPath,["-e","process.stdin.once(\x27data\x27,d=>process.stdout.write(d))"],{input:JSON.stringify(msg)+"\n",encoding:"utf8",timeout:4000}); if(child.status!==0||JSON.parse(child.stdout).id!==msg.id)process.exit(1)'
        for helper in bwrap unshare; do
            if command -v "$helper" >/dev/null 2>&1; then mark "$helper" present; else mark "$helper" missing; fi
        done
        printf '%s\n' 'agclio-tool:complete'
        }name" passed; else mark "${'name" failed; fi; }
        optional() { name="$1"; executable="$2"; shift 2; if command -v "$executable" >/dev/null 2>&1; then check "$name" "$@"; else mark "$name" missing; fi; }
        expected="$(cd "$1" && pwd -P)" || exit 1
        actual="$(pwd -P)" || exit 1
        check cwd test "$expected" = "$actual"
        check shell /bin/sh -c 'test "$(printf agent | cat)" = agent && (exit 23); test "$?" = 23'
        d="$(mktemp -d /tmp/agclio-tools.XXXXXX)" || exit 1
        trap 'rm -rf "$d"' EXIT
        trap 'exit 130' INT
        trap 'exit 143' TERM
        atomic_file() {
            printf old > "$d/file" &&
            printf agclio-probe > "$d/replacement" &&
            mv -f "$d/replacement" "$d/file" &&
            test "$(cat "$d/file")" = agclio-probe
        }
        check atomic-file atomic_file
        optional ripgrep rg rg --no-config -F -q agclio-probe "$d/file"
        git_worktree() (
            unset GIT_DIR GIT_WORK_TREE GIT_INDEX_FILE GIT_COMMON_DIR GIT_OBJECT_DIRECTORY GIT_ALTERNATE_OBJECT_DIRECTORIES GIT_CONFIG_PARAMETERS
            export GIT_CONFIG_NOSYSTEM=1 GIT_CONFIG_GLOBAL=/dev/null GIT_CONFIG_COUNT=0
            export GIT_AUTHOR_NAME=Agclio GIT_AUTHOR_EMAIL=probe@localhost GIT_COMMITTER_NAME=Agclio GIT_COMMITTER_EMAIL=probe@localhost
            git init -q --template= "$d/repo" &&
            git -C "$d/repo" -c core.hooksPath=/dev/null -c commit.gpgsign=false commit -q --allow-empty -m probe &&
            git -C "$d/repo" -c core.hooksPath=/dev/null worktree add -q --detach "$d/worktree" HEAD &&
            test "$(git -C "$d/repo" rev-parse HEAD)" = "$(git -C "$d/worktree" rev-parse HEAD)" &&
            git -C "$d/repo" worktree remove "$d/worktree"
        )
        optional git-worktree git git_worktree
        optional python-stdio python3 python3 -c 'import subprocess,json; msg={"jsonrpc":"2.0","id":1,"method":"ping"}; child=subprocess.run(["python3","-c","import sys,json; print(json.dumps(json.loads(sys.stdin.readline())))"],input=json.dumps(msg)+"\n",text=True,capture_output=True,timeout=4,check=True); assert json.loads(child.stdout)==msg'
        optional node-stdio node node -e 'const {spawnSync}=require("node:child_process"); const msg={jsonrpc:"2.0",id:1,method:"ping"};const child=spawnSync(process.execPath,["-e","process.stdin.once(\x27data\x27,d=>process.stdout.write(d))"],{input:JSON.stringify(msg)+"\n",encoding:"utf8",timeout:4000}); if(child.status!==0||JSON.parse(child.stdout).id!==msg.id)process.exit(1)'
        for helper in bwrap unshare; do
            if command -v "$helper" >/dev/null 2>&1; then mark "$helper" present; else mark "$helper" missing; fi
        done
        printf '%s\n' 'agclio-tool:complete'
        }name" failed; fi; }
        optional() { name="${'1"; executable="$2"; shift 2; if command -v "$executable" >/dev/null 2>&1; then check "$name" "$@"; else mark "$name" missing; fi; }
        expected="$(cd "$1" && pwd -P)" || exit 1
        actual="$(pwd -P)" || exit 1
        check cwd test "$expected" = "$actual"
        check shell /bin/sh -c 'test "$(printf agent | cat)" = agent && (exit 23); test "$?" = 23'
        d="$(mktemp -d /tmp/agclio-tools.XXXXXX)" || exit 1
        trap 'rm -rf "$d"' EXIT
        trap 'exit 130' INT
        trap 'exit 143' TERM
        atomic_file() {
            printf old > "$d/file" &&
            printf agclio-probe > "$d/replacement" &&
            mv -f "$d/replacement" "$d/file" &&
            test "$(cat "$d/file")" = agclio-probe
        }
        check atomic-file atomic_file
        optional ripgrep rg rg --no-config -F -q agclio-probe "$d/file"
        git_worktree() (
            unset GIT_DIR GIT_WORK_TREE GIT_INDEX_FILE GIT_COMMON_DIR GIT_OBJECT_DIRECTORY GIT_ALTERNATE_OBJECT_DIRECTORIES GIT_CONFIG_PARAMETERS
            export GIT_CONFIG_NOSYSTEM=1 GIT_CONFIG_GLOBAL=/dev/null GIT_CONFIG_COUNT=0
            export GIT_AUTHOR_NAME=Agclio GIT_AUTHOR_EMAIL=probe@localhost GIT_COMMITTER_NAME=Agclio GIT_COMMITTER_EMAIL=probe@localhost
            git init -q --template= "$d/repo" &&
            git -C "$d/repo" -c core.hooksPath=/dev/null -c commit.gpgsign=false commit -q --allow-empty -m probe &&
            git -C "$d/repo" -c core.hooksPath=/dev/null worktree add -q --detach "$d/worktree" HEAD &&
            test "$(git -C "$d/repo" rev-parse HEAD)" = "$(git -C "$d/worktree" rev-parse HEAD)" &&
            git -C "$d/repo" worktree remove "$d/worktree"
        )
        optional git-worktree git git_worktree
        optional python-stdio python3 python3 -c 'import subprocess,json; msg={"jsonrpc":"2.0","id":1,"method":"ping"}; child=subprocess.run(["python3","-c","import sys,json; print(json.dumps(json.loads(sys.stdin.readline())))"],input=json.dumps(msg)+"\n",text=True,capture_output=True,timeout=4,check=True); assert json.loads(child.stdout)==msg'
        optional node-stdio node node -e 'const {spawnSync}=require("node:child_process"); const msg={jsonrpc:"2.0",id:1,method:"ping"};const child=spawnSync(process.execPath,["-e","process.stdin.once(\x27data\x27,d=>process.stdout.write(d))"],{input:JSON.stringify(msg)+"\n",encoding:"utf8",timeout:4000}); if(child.status!==0||JSON.parse(child.stdout).id!==msg.id)process.exit(1)'
        for helper in bwrap unshare; do
            if command -v "$helper" >/dev/null 2>&1; then mark "$helper" present; else mark "$helper" missing; fi
        done
        printf '%s\n' 'agclio-tool:complete'
        }1"; executable="${'2"; shift 2; if command -v "$executable" >/dev/null 2>&1; then check "$name" "$@"; else mark "$name" missing; fi; }
        expected="$(cd "$1" && pwd -P)" || exit 1
        actual="$(pwd -P)" || exit 1
        check cwd test "$expected" = "$actual"
        check shell /bin/sh -c 'test "$(printf agent | cat)" = agent && (exit 23); test "$?" = 23'
        d="$(mktemp -d /tmp/agclio-tools.XXXXXX)" || exit 1
        trap 'rm -rf "$d"' EXIT
        trap 'exit 130' INT
        trap 'exit 143' TERM
        atomic_file() {
            printf old > "$d/file" &&
            printf agclio-probe > "$d/replacement" &&
            mv -f "$d/replacement" "$d/file" &&
            test "$(cat "$d/file")" = agclio-probe
        }
        check atomic-file atomic_file
        optional ripgrep rg rg --no-config -F -q agclio-probe "$d/file"
        git_worktree() (
            unset GIT_DIR GIT_WORK_TREE GIT_INDEX_FILE GIT_COMMON_DIR GIT_OBJECT_DIRECTORY GIT_ALTERNATE_OBJECT_DIRECTORIES GIT_CONFIG_PARAMETERS
            export GIT_CONFIG_NOSYSTEM=1 GIT_CONFIG_GLOBAL=/dev/null GIT_CONFIG_COUNT=0
            export GIT_AUTHOR_NAME=Agclio GIT_AUTHOR_EMAIL=probe@localhost GIT_COMMITTER_NAME=Agclio GIT_COMMITTER_EMAIL=probe@localhost
            git init -q --template= "$d/repo" &&
            git -C "$d/repo" -c core.hooksPath=/dev/null -c commit.gpgsign=false commit -q --allow-empty -m probe &&
            git -C "$d/repo" -c core.hooksPath=/dev/null worktree add -q --detach "$d/worktree" HEAD &&
            test "$(git -C "$d/repo" rev-parse HEAD)" = "$(git -C "$d/worktree" rev-parse HEAD)" &&
            git -C "$d/repo" worktree remove "$d/worktree"
        )
        optional git-worktree git git_worktree
        optional python-stdio python3 python3 -c 'import subprocess,json; msg={"jsonrpc":"2.0","id":1,"method":"ping"}; child=subprocess.run(["python3","-c","import sys,json; print(json.dumps(json.loads(sys.stdin.readline())))"],input=json.dumps(msg)+"\n",text=True,capture_output=True,timeout=4,check=True); assert json.loads(child.stdout)==msg'
        optional node-stdio node node -e 'const {spawnSync}=require("node:child_process"); const msg={jsonrpc:"2.0",id:1,method:"ping"};const child=spawnSync(process.execPath,["-e","process.stdin.once(\x27data\x27,d=>process.stdout.write(d))"],{input:JSON.stringify(msg)+"\n",encoding:"utf8",timeout:4000}); if(child.status!==0||JSON.parse(child.stdout).id!==msg.id)process.exit(1)'
        for helper in bwrap unshare; do
            if command -v "$helper" >/dev/null 2>&1; then mark "$helper" present; else mark "$helper" missing; fi
        done
        printf '%s\n' 'agclio-tool:complete'
        }2"; shift 2; if command -v "${'executable" >/dev/null 2>&1; then check "$name" "$@"; else mark "$name" missing; fi; }
        expected="$(cd "$1" && pwd -P)" || exit 1
        actual="$(pwd -P)" || exit 1
        check cwd test "$expected" = "$actual"
        check shell /bin/sh -c 'test "$(printf agent | cat)" = agent && (exit 23); test "$?" = 23'
        d="$(mktemp -d /tmp/agclio-tools.XXXXXX)" || exit 1
        trap 'rm -rf "$d"' EXIT
        trap 'exit 130' INT
        trap 'exit 143' TERM
        atomic_file() {
            printf old > "$d/file" &&
            printf agclio-probe > "$d/replacement" &&
            mv -f "$d/replacement" "$d/file" &&
            test "$(cat "$d/file")" = agclio-probe
        }
        check atomic-file atomic_file
        optional ripgrep rg rg --no-config -F -q agclio-probe "$d/file"
        git_worktree() (
            unset GIT_DIR GIT_WORK_TREE GIT_INDEX_FILE GIT_COMMON_DIR GIT_OBJECT_DIRECTORY GIT_ALTERNATE_OBJECT_DIRECTORIES GIT_CONFIG_PARAMETERS
            export GIT_CONFIG_NOSYSTEM=1 GIT_CONFIG_GLOBAL=/dev/null GIT_CONFIG_COUNT=0
            export GIT_AUTHOR_NAME=Agclio GIT_AUTHOR_EMAIL=probe@localhost GIT_COMMITTER_NAME=Agclio GIT_COMMITTER_EMAIL=probe@localhost
            git init -q --template= "$d/repo" &&
            git -C "$d/repo" -c core.hooksPath=/dev/null -c commit.gpgsign=false commit -q --allow-empty -m probe &&
            git -C "$d/repo" -c core.hooksPath=/dev/null worktree add -q --detach "$d/worktree" HEAD &&
            test "$(git -C "$d/repo" rev-parse HEAD)" = "$(git -C "$d/worktree" rev-parse HEAD)" &&
            git -C "$d/repo" worktree remove "$d/worktree"
        )
        optional git-worktree git git_worktree
        optional python-stdio python3 python3 -c 'import subprocess,json; msg={"jsonrpc":"2.0","id":1,"method":"ping"}; child=subprocess.run(["python3","-c","import sys,json; print(json.dumps(json.loads(sys.stdin.readline())))"],input=json.dumps(msg)+"\n",text=True,capture_output=True,timeout=4,check=True); assert json.loads(child.stdout)==msg'
        optional node-stdio node node -e 'const {spawnSync}=require("node:child_process"); const msg={jsonrpc:"2.0",id:1,method:"ping"};const child=spawnSync(process.execPath,["-e","process.stdin.once(\x27data\x27,d=>process.stdout.write(d))"],{input:JSON.stringify(msg)+"\n",encoding:"utf8",timeout:4000}); if(child.status!==0||JSON.parse(child.stdout).id!==msg.id)process.exit(1)'
        for helper in bwrap unshare; do
            if command -v "$helper" >/dev/null 2>&1; then mark "$helper" present; else mark "$helper" missing; fi
        done
        printf '%s\n' 'agclio-tool:complete'
        }executable" >/dev/null 2>&1; then check "${'name" "$@"; else mark "$name" missing; fi; }
        expected="$(cd "$1" && pwd -P)" || exit 1
        actual="$(pwd -P)" || exit 1
        check cwd test "$expected" = "$actual"
        check shell /bin/sh -c 'test "$(printf agent | cat)" = agent && (exit 23); test "$?" = 23'
        d="$(mktemp -d /tmp/agclio-tools.XXXXXX)" || exit 1
        trap 'rm -rf "$d"' EXIT
        trap 'exit 130' INT
        trap 'exit 143' TERM
        atomic_file() {
            printf old > "$d/file" &&
            printf agclio-probe > "$d/replacement" &&
            mv -f "$d/replacement" "$d/file" &&
            test "$(cat "$d/file")" = agclio-probe
        }
        check atomic-file atomic_file
        optional ripgrep rg rg --no-config -F -q agclio-probe "$d/file"
        git_worktree() (
            unset GIT_DIR GIT_WORK_TREE GIT_INDEX_FILE GIT_COMMON_DIR GIT_OBJECT_DIRECTORY GIT_ALTERNATE_OBJECT_DIRECTORIES GIT_CONFIG_PARAMETERS
            export GIT_CONFIG_NOSYSTEM=1 GIT_CONFIG_GLOBAL=/dev/null GIT_CONFIG_COUNT=0
            export GIT_AUTHOR_NAME=Agclio GIT_AUTHOR_EMAIL=probe@localhost GIT_COMMITTER_NAME=Agclio GIT_COMMITTER_EMAIL=probe@localhost
            git init -q --template= "$d/repo" &&
            git -C "$d/repo" -c core.hooksPath=/dev/null -c commit.gpgsign=false commit -q --allow-empty -m probe &&
            git -C "$d/repo" -c core.hooksPath=/dev/null worktree add -q --detach "$d/worktree" HEAD &&
            test "$(git -C "$d/repo" rev-parse HEAD)" = "$(git -C "$d/worktree" rev-parse HEAD)" &&
            git -C "$d/repo" worktree remove "$d/worktree"
        )
        optional git-worktree git git_worktree
        optional python-stdio python3 python3 -c 'import subprocess,json; msg={"jsonrpc":"2.0","id":1,"method":"ping"}; child=subprocess.run(["python3","-c","import sys,json; print(json.dumps(json.loads(sys.stdin.readline())))"],input=json.dumps(msg)+"\n",text=True,capture_output=True,timeout=4,check=True); assert json.loads(child.stdout)==msg'
        optional node-stdio node node -e 'const {spawnSync}=require("node:child_process"); const msg={jsonrpc:"2.0",id:1,method:"ping"};const child=spawnSync(process.execPath,["-e","process.stdin.once(\x27data\x27,d=>process.stdout.write(d))"],{input:JSON.stringify(msg)+"\n",encoding:"utf8",timeout:4000}); if(child.status!==0||JSON.parse(child.stdout).id!==msg.id)process.exit(1)'
        for helper in bwrap unshare; do
            if command -v "$helper" >/dev/null 2>&1; then mark "$helper" present; else mark "$helper" missing; fi
        done
        printf '%s\n' 'agclio-tool:complete'
        }name" "${'@"; else mark "$name" missing; fi; }
        expected="$(cd "$1" && pwd -P)" || exit 1
        actual="$(pwd -P)" || exit 1
        check cwd test "$expected" = "$actual"
        check shell /bin/sh -c 'test "$(printf agent | cat)" = agent && (exit 23); test "$?" = 23'
        d="$(mktemp -d /tmp/agclio-tools.XXXXXX)" || exit 1
        trap 'rm -rf "$d"' EXIT
        trap 'exit 130' INT
        trap 'exit 143' TERM
        atomic_file() {
            printf old > "$d/file" &&
            printf agclio-probe > "$d/replacement" &&
            mv -f "$d/replacement" "$d/file" &&
            test "$(cat "$d/file")" = agclio-probe
        }
        check atomic-file atomic_file
        optional ripgrep rg rg --no-config -F -q agclio-probe "$d/file"
        git_worktree() (
            unset GIT_DIR GIT_WORK_TREE GIT_INDEX_FILE GIT_COMMON_DIR GIT_OBJECT_DIRECTORY GIT_ALTERNATE_OBJECT_DIRECTORIES GIT_CONFIG_PARAMETERS
            export GIT_CONFIG_NOSYSTEM=1 GIT_CONFIG_GLOBAL=/dev/null GIT_CONFIG_COUNT=0
            export GIT_AUTHOR_NAME=Agclio GIT_AUTHOR_EMAIL=probe@localhost GIT_COMMITTER_NAME=Agclio GIT_COMMITTER_EMAIL=probe@localhost
            git init -q --template= "$d/repo" &&
            git -C "$d/repo" -c core.hooksPath=/dev/null -c commit.gpgsign=false commit -q --allow-empty -m probe &&
            git -C "$d/repo" -c core.hooksPath=/dev/null worktree add -q --detach "$d/worktree" HEAD &&
            test "$(git -C "$d/repo" rev-parse HEAD)" = "$(git -C "$d/worktree" rev-parse HEAD)" &&
            git -C "$d/repo" worktree remove "$d/worktree"
        )
        optional git-worktree git git_worktree
        optional python-stdio python3 python3 -c 'import subprocess,json; msg={"jsonrpc":"2.0","id":1,"method":"ping"}; child=subprocess.run(["python3","-c","import sys,json; print(json.dumps(json.loads(sys.stdin.readline())))"],input=json.dumps(msg)+"\n",text=True,capture_output=True,timeout=4,check=True); assert json.loads(child.stdout)==msg'
        optional node-stdio node node -e 'const {spawnSync}=require("node:child_process"); const msg={jsonrpc:"2.0",id:1,method:"ping"};const child=spawnSync(process.execPath,["-e","process.stdin.once(\x27data\x27,d=>process.stdout.write(d))"],{input:JSON.stringify(msg)+"\n",encoding:"utf8",timeout:4000}); if(child.status!==0||JSON.parse(child.stdout).id!==msg.id)process.exit(1)'
        for helper in bwrap unshare; do
            if command -v "$helper" >/dev/null 2>&1; then mark "$helper" present; else mark "$helper" missing; fi
        done
        printf '%s\n' 'agclio-tool:complete'
        }@"; else mark "${'name" missing; fi; }
        expected="$(cd "$1" && pwd -P)" || exit 1
        actual="$(pwd -P)" || exit 1
        check cwd test "$expected" = "$actual"
        check shell /bin/sh -c 'test "$(printf agent | cat)" = agent && (exit 23); test "$?" = 23'
        d="$(mktemp -d /tmp/agclio-tools.XXXXXX)" || exit 1
        trap 'rm -rf "$d"' EXIT
        trap 'exit 130' INT
        trap 'exit 143' TERM
        atomic_file() {
            printf old > "$d/file" &&
            printf agclio-probe > "$d/replacement" &&
            mv -f "$d/replacement" "$d/file" &&
            test "$(cat "$d/file")" = agclio-probe
        }
        check atomic-file atomic_file
        optional ripgrep rg rg --no-config -F -q agclio-probe "$d/file"
        git_worktree() (
            unset GIT_DIR GIT_WORK_TREE GIT_INDEX_FILE GIT_COMMON_DIR GIT_OBJECT_DIRECTORY GIT_ALTERNATE_OBJECT_DIRECTORIES GIT_CONFIG_PARAMETERS
            export GIT_CONFIG_NOSYSTEM=1 GIT_CONFIG_GLOBAL=/dev/null GIT_CONFIG_COUNT=0
            export GIT_AUTHOR_NAME=Agclio GIT_AUTHOR_EMAIL=probe@localhost GIT_COMMITTER_NAME=Agclio GIT_COMMITTER_EMAIL=probe@localhost
            git init -q --template= "$d/repo" &&
            git -C "$d/repo" -c core.hooksPath=/dev/null -c commit.gpgsign=false commit -q --allow-empty -m probe &&
            git -C "$d/repo" -c core.hooksPath=/dev/null worktree add -q --detach "$d/worktree" HEAD &&
            test "$(git -C "$d/repo" rev-parse HEAD)" = "$(git -C "$d/worktree" rev-parse HEAD)" &&
            git -C "$d/repo" worktree remove "$d/worktree"
        )
        optional git-worktree git git_worktree
        optional python-stdio python3 python3 -c 'import subprocess,json; msg={"jsonrpc":"2.0","id":1,"method":"ping"}; child=subprocess.run(["python3","-c","import sys,json; print(json.dumps(json.loads(sys.stdin.readline())))"],input=json.dumps(msg)+"\n",text=True,capture_output=True,timeout=4,check=True); assert json.loads(child.stdout)==msg'
        optional node-stdio node node -e 'const {spawnSync}=require("node:child_process"); const msg={jsonrpc:"2.0",id:1,method:"ping"};const child=spawnSync(process.execPath,["-e","process.stdin.once(\x27data\x27,d=>process.stdout.write(d))"],{input:JSON.stringify(msg)+"\n",encoding:"utf8",timeout:4000}); if(child.status!==0||JSON.parse(child.stdout).id!==msg.id)process.exit(1)'
        for helper in bwrap unshare; do
            if command -v "$helper" >/dev/null 2>&1; then mark "$helper" present; else mark "$helper" missing; fi
        done
        printf '%s\n' 'agclio-tool:complete'
        }name" missing; fi; }
        expected="${'(cd "$1" && pwd -P)" || exit 1
        actual="$(pwd -P)" || exit 1
        check cwd test "$expected" = "$actual"
        check shell /bin/sh -c 'test "$(printf agent | cat)" = agent && (exit 23); test "$?" = 23'
        d="$(mktemp -d /tmp/agclio-tools.XXXXXX)" || exit 1
        trap 'rm -rf "$d"' EXIT
        trap 'exit 130' INT
        trap 'exit 143' TERM
        atomic_file() {
            printf old > "$d/file" &&
            printf agclio-probe > "$d/replacement" &&
            mv -f "$d/replacement" "$d/file" &&
            test "$(cat "$d/file")" = agclio-probe
        }
        check atomic-file atomic_file
        optional ripgrep rg rg --no-config -F -q agclio-probe "$d/file"
        git_worktree() (
            unset GIT_DIR GIT_WORK_TREE GIT_INDEX_FILE GIT_COMMON_DIR GIT_OBJECT_DIRECTORY GIT_ALTERNATE_OBJECT_DIRECTORIES GIT_CONFIG_PARAMETERS
            export GIT_CONFIG_NOSYSTEM=1 GIT_CONFIG_GLOBAL=/dev/null GIT_CONFIG_COUNT=0
            export GIT_AUTHOR_NAME=Agclio GIT_AUTHOR_EMAIL=probe@localhost GIT_COMMITTER_NAME=Agclio GIT_COMMITTER_EMAIL=probe@localhost
            git init -q --template= "$d/repo" &&
            git -C "$d/repo" -c core.hooksPath=/dev/null -c commit.gpgsign=false commit -q --allow-empty -m probe &&
            git -C "$d/repo" -c core.hooksPath=/dev/null worktree add -q --detach "$d/worktree" HEAD &&
            test "$(git -C "$d/repo" rev-parse HEAD)" = "$(git -C "$d/worktree" rev-parse HEAD)" &&
            git -C "$d/repo" worktree remove "$d/worktree"
        )
        optional git-worktree git git_worktree
        optional python-stdio python3 python3 -c 'import subprocess,json; msg={"jsonrpc":"2.0","id":1,"method":"ping"}; child=subprocess.run(["python3","-c","import sys,json; print(json.dumps(json.loads(sys.stdin.readline())))"],input=json.dumps(msg)+"\n",text=True,capture_output=True,timeout=4,check=True); assert json.loads(child.stdout)==msg'
        optional node-stdio node node -e 'const {spawnSync}=require("node:child_process"); const msg={jsonrpc:"2.0",id:1,method:"ping"};const child=spawnSync(process.execPath,["-e","process.stdin.once(\x27data\x27,d=>process.stdout.write(d))"],{input:JSON.stringify(msg)+"\n",encoding:"utf8",timeout:4000}); if(child.status!==0||JSON.parse(child.stdout).id!==msg.id)process.exit(1)'
        for helper in bwrap unshare; do
            if command -v "$helper" >/dev/null 2>&1; then mark "$helper" present; else mark "$helper" missing; fi
        done
        printf '%s\n' 'agclio-tool:complete'
        }(cd "${'1" && pwd -P)" || exit 1
        actual="$(pwd -P)" || exit 1
        check cwd test "$expected" = "$actual"
        check shell /bin/sh -c 'test "$(printf agent | cat)" = agent && (exit 23); test "$?" = 23'
        d="$(mktemp -d /tmp/agclio-tools.XXXXXX)" || exit 1
        trap 'rm -rf "$d"' EXIT
        trap 'exit 130' INT
        trap 'exit 143' TERM
        atomic_file() {
            printf old > "$d/file" &&
            printf agclio-probe > "$d/replacement" &&
            mv -f "$d/replacement" "$d/file" &&
            test "$(cat "$d/file")" = agclio-probe
        }
        check atomic-file atomic_file
        optional ripgrep rg rg --no-config -F -q agclio-probe "$d/file"
        git_worktree() (
            unset GIT_DIR GIT_WORK_TREE GIT_INDEX_FILE GIT_COMMON_DIR GIT_OBJECT_DIRECTORY GIT_ALTERNATE_OBJECT_DIRECTORIES GIT_CONFIG_PARAMETERS
            export GIT_CONFIG_NOSYSTEM=1 GIT_CONFIG_GLOBAL=/dev/null GIT_CONFIG_COUNT=0
            export GIT_AUTHOR_NAME=Agclio GIT_AUTHOR_EMAIL=probe@localhost GIT_COMMITTER_NAME=Agclio GIT_COMMITTER_EMAIL=probe@localhost
            git init -q --template= "$d/repo" &&
            git -C "$d/repo" -c core.hooksPath=/dev/null -c commit.gpgsign=false commit -q --allow-empty -m probe &&
            git -C "$d/repo" -c core.hooksPath=/dev/null worktree add -q --detach "$d/worktree" HEAD &&
            test "$(git -C "$d/repo" rev-parse HEAD)" = "$(git -C "$d/worktree" rev-parse HEAD)" &&
            git -C "$d/repo" worktree remove "$d/worktree"
        )
        optional git-worktree git git_worktree
        optional python-stdio python3 python3 -c 'import subprocess,json; msg={"jsonrpc":"2.0","id":1,"method":"ping"}; child=subprocess.run(["python3","-c","import sys,json; print(json.dumps(json.loads(sys.stdin.readline())))"],input=json.dumps(msg)+"\n",text=True,capture_output=True,timeout=4,check=True); assert json.loads(child.stdout)==msg'
        optional node-stdio node node -e 'const {spawnSync}=require("node:child_process"); const msg={jsonrpc:"2.0",id:1,method:"ping"};const child=spawnSync(process.execPath,["-e","process.stdin.once(\x27data\x27,d=>process.stdout.write(d))"],{input:JSON.stringify(msg)+"\n",encoding:"utf8",timeout:4000}); if(child.status!==0||JSON.parse(child.stdout).id!==msg.id)process.exit(1)'
        for helper in bwrap unshare; do
            if command -v "$helper" >/dev/null 2>&1; then mark "$helper" present; else mark "$helper" missing; fi
        done
        printf '%s\n' 'agclio-tool:complete'
        }1" && pwd -P)" || exit 1
        actual="${'(pwd -P)" || exit 1
        check cwd test "$expected" = "$actual"
        check shell /bin/sh -c 'test "$(printf agent | cat)" = agent && (exit 23); test "$?" = 23'
        d="$(mktemp -d /tmp/agclio-tools.XXXXXX)" || exit 1
        trap 'rm -rf "$d"' EXIT
        trap 'exit 130' INT
        trap 'exit 143' TERM
        atomic_file() {
            printf old > "$d/file" &&
            printf agclio-probe > "$d/replacement" &&
            mv -f "$d/replacement" "$d/file" &&
            test "$(cat "$d/file")" = agclio-probe
        }
        check atomic-file atomic_file
        optional ripgrep rg rg --no-config -F -q agclio-probe "$d/file"
        git_worktree() (
            unset GIT_DIR GIT_WORK_TREE GIT_INDEX_FILE GIT_COMMON_DIR GIT_OBJECT_DIRECTORY GIT_ALTERNATE_OBJECT_DIRECTORIES GIT_CONFIG_PARAMETERS
            export GIT_CONFIG_NOSYSTEM=1 GIT_CONFIG_GLOBAL=/dev/null GIT_CONFIG_COUNT=0
            export GIT_AUTHOR_NAME=Agclio GIT_AUTHOR_EMAIL=probe@localhost GIT_COMMITTER_NAME=Agclio GIT_COMMITTER_EMAIL=probe@localhost
            git init -q --template= "$d/repo" &&
            git -C "$d/repo" -c core.hooksPath=/dev/null -c commit.gpgsign=false commit -q --allow-empty -m probe &&
            git -C "$d/repo" -c core.hooksPath=/dev/null worktree add -q --detach "$d/worktree" HEAD &&
            test "$(git -C "$d/repo" rev-parse HEAD)" = "$(git -C "$d/worktree" rev-parse HEAD)" &&
            git -C "$d/repo" worktree remove "$d/worktree"
        )
        optional git-worktree git git_worktree
        optional python-stdio python3 python3 -c 'import subprocess,json; msg={"jsonrpc":"2.0","id":1,"method":"ping"}; child=subprocess.run(["python3","-c","import sys,json; print(json.dumps(json.loads(sys.stdin.readline())))"],input=json.dumps(msg)+"\n",text=True,capture_output=True,timeout=4,check=True); assert json.loads(child.stdout)==msg'
        optional node-stdio node node -e 'const {spawnSync}=require("node:child_process"); const msg={jsonrpc:"2.0",id:1,method:"ping"};const child=spawnSync(process.execPath,["-e","process.stdin.once(\x27data\x27,d=>process.stdout.write(d))"],{input:JSON.stringify(msg)+"\n",encoding:"utf8",timeout:4000}); if(child.status!==0||JSON.parse(child.stdout).id!==msg.id)process.exit(1)'
        for helper in bwrap unshare; do
            if command -v "$helper" >/dev/null 2>&1; then mark "$helper" present; else mark "$helper" missing; fi
        done
        printf '%s\n' 'agclio-tool:complete'
        }(pwd -P)" || exit 1
        check cwd test "${'expected" = "$actual"
        check shell /bin/sh -c 'test "$(printf agent | cat)" = agent && (exit 23); test "$?" = 23'
        d="$(mktemp -d /tmp/agclio-tools.XXXXXX)" || exit 1
        trap 'rm -rf "$d"' EXIT
        trap 'exit 130' INT
        trap 'exit 143' TERM
        atomic_file() {
            printf old > "$d/file" &&
            printf agclio-probe > "$d/replacement" &&
            mv -f "$d/replacement" "$d/file" &&
            test "$(cat "$d/file")" = agclio-probe
        }
        check atomic-file atomic_file
        optional ripgrep rg rg --no-config -F -q agclio-probe "$d/file"
        git_worktree() (
            unset GIT_DIR GIT_WORK_TREE GIT_INDEX_FILE GIT_COMMON_DIR GIT_OBJECT_DIRECTORY GIT_ALTERNATE_OBJECT_DIRECTORIES GIT_CONFIG_PARAMETERS
            export GIT_CONFIG_NOSYSTEM=1 GIT_CONFIG_GLOBAL=/dev/null GIT_CONFIG_COUNT=0
            export GIT_AUTHOR_NAME=Agclio GIT_AUTHOR_EMAIL=probe@localhost GIT_COMMITTER_NAME=Agclio GIT_COMMITTER_EMAIL=probe@localhost
            git init -q --template= "$d/repo" &&
            git -C "$d/repo" -c core.hooksPath=/dev/null -c commit.gpgsign=false commit -q --allow-empty -m probe &&
            git -C "$d/repo" -c core.hooksPath=/dev/null worktree add -q --detach "$d/worktree" HEAD &&
            test "$(git -C "$d/repo" rev-parse HEAD)" = "$(git -C "$d/worktree" rev-parse HEAD)" &&
            git -C "$d/repo" worktree remove "$d/worktree"
        )
        optional git-worktree git git_worktree
        optional python-stdio python3 python3 -c 'import subprocess,json; msg={"jsonrpc":"2.0","id":1,"method":"ping"}; child=subprocess.run(["python3","-c","import sys,json; print(json.dumps(json.loads(sys.stdin.readline())))"],input=json.dumps(msg)+"\n",text=True,capture_output=True,timeout=4,check=True); assert json.loads(child.stdout)==msg'
        optional node-stdio node node -e 'const {spawnSync}=require("node:child_process"); const msg={jsonrpc:"2.0",id:1,method:"ping"};const child=spawnSync(process.execPath,["-e","process.stdin.once(\x27data\x27,d=>process.stdout.write(d))"],{input:JSON.stringify(msg)+"\n",encoding:"utf8",timeout:4000}); if(child.status!==0||JSON.parse(child.stdout).id!==msg.id)process.exit(1)'
        for helper in bwrap unshare; do
            if command -v "$helper" >/dev/null 2>&1; then mark "$helper" present; else mark "$helper" missing; fi
        done
        printf '%s\n' 'agclio-tool:complete'
        }expected" = "${'actual"
        check shell /bin/sh -c 'test "$(printf agent | cat)" = agent && (exit 23); test "$?" = 23'
        d="$(mktemp -d /tmp/agclio-tools.XXXXXX)" || exit 1
        trap 'rm -rf "$d"' EXIT
        trap 'exit 130' INT
        trap 'exit 143' TERM
        atomic_file() {
            printf old > "$d/file" &&
            printf agclio-probe > "$d/replacement" &&
            mv -f "$d/replacement" "$d/file" &&
            test "$(cat "$d/file")" = agclio-probe
        }
        check atomic-file atomic_file
        optional ripgrep rg rg --no-config -F -q agclio-probe "$d/file"
        git_worktree() (
            unset GIT_DIR GIT_WORK_TREE GIT_INDEX_FILE GIT_COMMON_DIR GIT_OBJECT_DIRECTORY GIT_ALTERNATE_OBJECT_DIRECTORIES GIT_CONFIG_PARAMETERS
            export GIT_CONFIG_NOSYSTEM=1 GIT_CONFIG_GLOBAL=/dev/null GIT_CONFIG_COUNT=0
            export GIT_AUTHOR_NAME=Agclio GIT_AUTHOR_EMAIL=probe@localhost GIT_COMMITTER_NAME=Agclio GIT_COMMITTER_EMAIL=probe@localhost
            git init -q --template= "$d/repo" &&
            git -C "$d/repo" -c core.hooksPath=/dev/null -c commit.gpgsign=false commit -q --allow-empty -m probe &&
            git -C "$d/repo" -c core.hooksPath=/dev/null worktree add -q --detach "$d/worktree" HEAD &&
            test "$(git -C "$d/repo" rev-parse HEAD)" = "$(git -C "$d/worktree" rev-parse HEAD)" &&
            git -C "$d/repo" worktree remove "$d/worktree"
        )
        optional git-worktree git git_worktree
        optional python-stdio python3 python3 -c 'import subprocess,json; msg={"jsonrpc":"2.0","id":1,"method":"ping"}; child=subprocess.run(["python3","-c","import sys,json; print(json.dumps(json.loads(sys.stdin.readline())))"],input=json.dumps(msg)+"\n",text=True,capture_output=True,timeout=4,check=True); assert json.loads(child.stdout)==msg'
        optional node-stdio node node -e 'const {spawnSync}=require("node:child_process"); const msg={jsonrpc:"2.0",id:1,method:"ping"};const child=spawnSync(process.execPath,["-e","process.stdin.once(\x27data\x27,d=>process.stdout.write(d))"],{input:JSON.stringify(msg)+"\n",encoding:"utf8",timeout:4000}); if(child.status!==0||JSON.parse(child.stdout).id!==msg.id)process.exit(1)'
        for helper in bwrap unshare; do
            if command -v "$helper" >/dev/null 2>&1; then mark "$helper" present; else mark "$helper" missing; fi
        done
        printf '%s\n' 'agclio-tool:complete'
        }actual"
        check shell /bin/sh -c 'test "${'(printf agent | cat)" = agent && (exit 23); test "$?" = 23'
        d="$(mktemp -d /tmp/agclio-tools.XXXXXX)" || exit 1
        trap 'rm -rf "$d"' EXIT
        trap 'exit 130' INT
        trap 'exit 143' TERM
        atomic_file() {
            printf old > "$d/file" &&
            printf agclio-probe > "$d/replacement" &&
            mv -f "$d/replacement" "$d/file" &&
            test "$(cat "$d/file")" = agclio-probe
        }
        check atomic-file atomic_file
        optional ripgrep rg rg --no-config -F -q agclio-probe "$d/file"
        git_worktree() (
            unset GIT_DIR GIT_WORK_TREE GIT_INDEX_FILE GIT_COMMON_DIR GIT_OBJECT_DIRECTORY GIT_ALTERNATE_OBJECT_DIRECTORIES GIT_CONFIG_PARAMETERS
            export GIT_CONFIG_NOSYSTEM=1 GIT_CONFIG_GLOBAL=/dev/null GIT_CONFIG_COUNT=0
            export GIT_AUTHOR_NAME=Agclio GIT_AUTHOR_EMAIL=probe@localhost GIT_COMMITTER_NAME=Agclio GIT_COMMITTER_EMAIL=probe@localhost
            git init -q --template= "$d/repo" &&
            git -C "$d/repo" -c core.hooksPath=/dev/null -c commit.gpgsign=false commit -q --allow-empty -m probe &&
            git -C "$d/repo" -c core.hooksPath=/dev/null worktree add -q --detach "$d/worktree" HEAD &&
            test "$(git -C "$d/repo" rev-parse HEAD)" = "$(git -C "$d/worktree" rev-parse HEAD)" &&
            git -C "$d/repo" worktree remove "$d/worktree"
        )
        optional git-worktree git git_worktree
        optional python-stdio python3 python3 -c 'import subprocess,json; msg={"jsonrpc":"2.0","id":1,"method":"ping"}; child=subprocess.run(["python3","-c","import sys,json; print(json.dumps(json.loads(sys.stdin.readline())))"],input=json.dumps(msg)+"\n",text=True,capture_output=True,timeout=4,check=True); assert json.loads(child.stdout)==msg'
        optional node-stdio node node -e 'const {spawnSync}=require("node:child_process"); const msg={jsonrpc:"2.0",id:1,method:"ping"};const child=spawnSync(process.execPath,["-e","process.stdin.once(\x27data\x27,d=>process.stdout.write(d))"],{input:JSON.stringify(msg)+"\n",encoding:"utf8",timeout:4000}); if(child.status!==0||JSON.parse(child.stdout).id!==msg.id)process.exit(1)'
        for helper in bwrap unshare; do
            if command -v "$helper" >/dev/null 2>&1; then mark "$helper" present; else mark "$helper" missing; fi
        done
        printf '%s\n' 'agclio-tool:complete'
        }(printf agent | cat)" = agent && (exit 23); test "${'?" = 23'
        d="$(mktemp -d /tmp/agclio-tools.XXXXXX)" || exit 1
        trap 'rm -rf "$d"' EXIT
        trap 'exit 130' INT
        trap 'exit 143' TERM
        atomic_file() {
            printf old > "$d/file" &&
            printf agclio-probe > "$d/replacement" &&
            mv -f "$d/replacement" "$d/file" &&
            test "$(cat "$d/file")" = agclio-probe
        }
        check atomic-file atomic_file
        optional ripgrep rg rg --no-config -F -q agclio-probe "$d/file"
        git_worktree() (
            unset GIT_DIR GIT_WORK_TREE GIT_INDEX_FILE GIT_COMMON_DIR GIT_OBJECT_DIRECTORY GIT_ALTERNATE_OBJECT_DIRECTORIES GIT_CONFIG_PARAMETERS
            export GIT_CONFIG_NOSYSTEM=1 GIT_CONFIG_GLOBAL=/dev/null GIT_CONFIG_COUNT=0
            export GIT_AUTHOR_NAME=Agclio GIT_AUTHOR_EMAIL=probe@localhost GIT_COMMITTER_NAME=Agclio GIT_COMMITTER_EMAIL=probe@localhost
            git init -q --template= "$d/repo" &&
            git -C "$d/repo" -c core.hooksPath=/dev/null -c commit.gpgsign=false commit -q --allow-empty -m probe &&
            git -C "$d/repo" -c core.hooksPath=/dev/null worktree add -q --detach "$d/worktree" HEAD &&
            test "$(git -C "$d/repo" rev-parse HEAD)" = "$(git -C "$d/worktree" rev-parse HEAD)" &&
            git -C "$d/repo" worktree remove "$d/worktree"
        )
        optional git-worktree git git_worktree
        optional python-stdio python3 python3 -c 'import subprocess,json; msg={"jsonrpc":"2.0","id":1,"method":"ping"}; child=subprocess.run(["python3","-c","import sys,json; print(json.dumps(json.loads(sys.stdin.readline())))"],input=json.dumps(msg)+"\n",text=True,capture_output=True,timeout=4,check=True); assert json.loads(child.stdout)==msg'
        optional node-stdio node node -e 'const {spawnSync}=require("node:child_process"); const msg={jsonrpc:"2.0",id:1,method:"ping"};const child=spawnSync(process.execPath,["-e","process.stdin.once(\x27data\x27,d=>process.stdout.write(d))"],{input:JSON.stringify(msg)+"\n",encoding:"utf8",timeout:4000}); if(child.status!==0||JSON.parse(child.stdout).id!==msg.id)process.exit(1)'
        for helper in bwrap unshare; do
            if command -v "$helper" >/dev/null 2>&1; then mark "$helper" present; else mark "$helper" missing; fi
        done
        printf '%s\n' 'agclio-tool:complete'
        }?" = 23'
        d="${'(mktemp -d /tmp/agclio-tools.XXXXXX)" || exit 1
        trap 'rm -rf "$d"' EXIT
        trap 'exit 130' INT
        trap 'exit 143' TERM
        atomic_file() {
            printf old > "$d/file" &&
            printf agclio-probe > "$d/replacement" &&
            mv -f "$d/replacement" "$d/file" &&
            test "$(cat "$d/file")" = agclio-probe
        }
        check atomic-file atomic_file
        optional ripgrep rg rg --no-config -F -q agclio-probe "$d/file"
        git_worktree() (
            unset GIT_DIR GIT_WORK_TREE GIT_INDEX_FILE GIT_COMMON_DIR GIT_OBJECT_DIRECTORY GIT_ALTERNATE_OBJECT_DIRECTORIES GIT_CONFIG_PARAMETERS
            export GIT_CONFIG_NOSYSTEM=1 GIT_CONFIG_GLOBAL=/dev/null GIT_CONFIG_COUNT=0
            export GIT_AUTHOR_NAME=Agclio GIT_AUTHOR_EMAIL=probe@localhost GIT_COMMITTER_NAME=Agclio GIT_COMMITTER_EMAIL=probe@localhost
            git init -q --template= "$d/repo" &&
            git -C "$d/repo" -c core.hooksPath=/dev/null -c commit.gpgsign=false commit -q --allow-empty -m probe &&
            git -C "$d/repo" -c core.hooksPath=/dev/null worktree add -q --detach "$d/worktree" HEAD &&
            test "$(git -C "$d/repo" rev-parse HEAD)" = "$(git -C "$d/worktree" rev-parse HEAD)" &&
            git -C "$d/repo" worktree remove "$d/worktree"
        )
        optional git-worktree git git_worktree
        optional python-stdio python3 python3 -c 'import subprocess,json; msg={"jsonrpc":"2.0","id":1,"method":"ping"}; child=subprocess.run(["python3","-c","import sys,json; print(json.dumps(json.loads(sys.stdin.readline())))"],input=json.dumps(msg)+"\n",text=True,capture_output=True,timeout=4,check=True); assert json.loads(child.stdout)==msg'
        optional node-stdio node node -e 'const {spawnSync}=require("node:child_process"); const msg={jsonrpc:"2.0",id:1,method:"ping"};const child=spawnSync(process.execPath,["-e","process.stdin.once(\x27data\x27,d=>process.stdout.write(d))"],{input:JSON.stringify(msg)+"\n",encoding:"utf8",timeout:4000}); if(child.status!==0||JSON.parse(child.stdout).id!==msg.id)process.exit(1)'
        for helper in bwrap unshare; do
            if command -v "$helper" >/dev/null 2>&1; then mark "$helper" present; else mark "$helper" missing; fi
        done
        printf '%s\n' 'agclio-tool:complete'
        }(mktemp -d /tmp/agclio-tools.XXXXXX)" || exit 1
        trap 'rm -rf "${'d"' EXIT
        trap 'exit 130' INT
        trap 'exit 143' TERM
        atomic_file() {
            printf old > "$d/file" &&
            printf agclio-probe > "$d/replacement" &&
            mv -f "$d/replacement" "$d/file" &&
            test "$(cat "$d/file")" = agclio-probe
        }
        check atomic-file atomic_file
        optional ripgrep rg rg --no-config -F -q agclio-probe "$d/file"
        git_worktree() (
            unset GIT_DIR GIT_WORK_TREE GIT_INDEX_FILE GIT_COMMON_DIR GIT_OBJECT_DIRECTORY GIT_ALTERNATE_OBJECT_DIRECTORIES GIT_CONFIG_PARAMETERS
            export GIT_CONFIG_NOSYSTEM=1 GIT_CONFIG_GLOBAL=/dev/null GIT_CONFIG_COUNT=0
            export GIT_AUTHOR_NAME=Agclio GIT_AUTHOR_EMAIL=probe@localhost GIT_COMMITTER_NAME=Agclio GIT_COMMITTER_EMAIL=probe@localhost
            git init -q --template= "$d/repo" &&
            git -C "$d/repo" -c core.hooksPath=/dev/null -c commit.gpgsign=false commit -q --allow-empty -m probe &&
            git -C "$d/repo" -c core.hooksPath=/dev/null worktree add -q --detach "$d/worktree" HEAD &&
            test "$(git -C "$d/repo" rev-parse HEAD)" = "$(git -C "$d/worktree" rev-parse HEAD)" &&
            git -C "$d/repo" worktree remove "$d/worktree"
        )
        optional git-worktree git git_worktree
        optional python-stdio python3 python3 -c 'import subprocess,json; msg={"jsonrpc":"2.0","id":1,"method":"ping"}; child=subprocess.run(["python3","-c","import sys,json; print(json.dumps(json.loads(sys.stdin.readline())))"],input=json.dumps(msg)+"\n",text=True,capture_output=True,timeout=4,check=True); assert json.loads(child.stdout)==msg'
        optional node-stdio node node -e 'const {spawnSync}=require("node:child_process"); const msg={jsonrpc:"2.0",id:1,method:"ping"};const child=spawnSync(process.execPath,["-e","process.stdin.once(\x27data\x27,d=>process.stdout.write(d))"],{input:JSON.stringify(msg)+"\n",encoding:"utf8",timeout:4000}); if(child.status!==0||JSON.parse(child.stdout).id!==msg.id)process.exit(1)'
        for helper in bwrap unshare; do
            if command -v "$helper" >/dev/null 2>&1; then mark "$helper" present; else mark "$helper" missing; fi
        done
        printf '%s\n' 'agclio-tool:complete'
        }d"' EXIT
        trap 'exit 130' INT
        trap 'exit 143' TERM
        atomic_file() {
            printf old > "${'d/file" &&
            printf agclio-probe > "$d/replacement" &&
            mv -f "$d/replacement" "$d/file" &&
            test "$(cat "$d/file")" = agclio-probe
        }
        check atomic-file atomic_file
        optional ripgrep rg rg --no-config -F -q agclio-probe "$d/file"
        git_worktree() (
            unset GIT_DIR GIT_WORK_TREE GIT_INDEX_FILE GIT_COMMON_DIR GIT_OBJECT_DIRECTORY GIT_ALTERNATE_OBJECT_DIRECTORIES GIT_CONFIG_PARAMETERS
            export GIT_CONFIG_NOSYSTEM=1 GIT_CONFIG_GLOBAL=/dev/null GIT_CONFIG_COUNT=0
            export GIT_AUTHOR_NAME=Agclio GIT_AUTHOR_EMAIL=probe@localhost GIT_COMMITTER_NAME=Agclio GIT_COMMITTER_EMAIL=probe@localhost
            git init -q --template= "$d/repo" &&
            git -C "$d/repo" -c core.hooksPath=/dev/null -c commit.gpgsign=false commit -q --allow-empty -m probe &&
            git -C "$d/repo" -c core.hooksPath=/dev/null worktree add -q --detach "$d/worktree" HEAD &&
            test "$(git -C "$d/repo" rev-parse HEAD)" = "$(git -C "$d/worktree" rev-parse HEAD)" &&
            git -C "$d/repo" worktree remove "$d/worktree"
        )
        optional git-worktree git git_worktree
        optional python-stdio python3 python3 -c 'import subprocess,json; msg={"jsonrpc":"2.0","id":1,"method":"ping"}; child=subprocess.run(["python3","-c","import sys,json; print(json.dumps(json.loads(sys.stdin.readline())))"],input=json.dumps(msg)+"\n",text=True,capture_output=True,timeout=4,check=True); assert json.loads(child.stdout)==msg'
        optional node-stdio node node -e 'const {spawnSync}=require("node:child_process"); const msg={jsonrpc:"2.0",id:1,method:"ping"};const child=spawnSync(process.execPath,["-e","process.stdin.once(\x27data\x27,d=>process.stdout.write(d))"],{input:JSON.stringify(msg)+"\n",encoding:"utf8",timeout:4000}); if(child.status!==0||JSON.parse(child.stdout).id!==msg.id)process.exit(1)'
        for helper in bwrap unshare; do
            if command -v "$helper" >/dev/null 2>&1; then mark "$helper" present; else mark "$helper" missing; fi
        done
        printf '%s\n' 'agclio-tool:complete'
        }d/file" &&
            printf agclio-probe > "${'d/replacement" &&
            mv -f "$d/replacement" "$d/file" &&
            test "$(cat "$d/file")" = agclio-probe
        }
        check atomic-file atomic_file
        optional ripgrep rg rg --no-config -F -q agclio-probe "$d/file"
        git_worktree() (
            unset GIT_DIR GIT_WORK_TREE GIT_INDEX_FILE GIT_COMMON_DIR GIT_OBJECT_DIRECTORY GIT_ALTERNATE_OBJECT_DIRECTORIES GIT_CONFIG_PARAMETERS
            export GIT_CONFIG_NOSYSTEM=1 GIT_CONFIG_GLOBAL=/dev/null GIT_CONFIG_COUNT=0
            export GIT_AUTHOR_NAME=Agclio GIT_AUTHOR_EMAIL=probe@localhost GIT_COMMITTER_NAME=Agclio GIT_COMMITTER_EMAIL=probe@localhost
            git init -q --template= "$d/repo" &&
            git -C "$d/repo" -c core.hooksPath=/dev/null -c commit.gpgsign=false commit -q --allow-empty -m probe &&
            git -C "$d/repo" -c core.hooksPath=/dev/null worktree add -q --detach "$d/worktree" HEAD &&
            test "$(git -C "$d/repo" rev-parse HEAD)" = "$(git -C "$d/worktree" rev-parse HEAD)" &&
            git -C "$d/repo" worktree remove "$d/worktree"
        )
        optional git-worktree git git_worktree
        optional python-stdio python3 python3 -c 'import subprocess,json; msg={"jsonrpc":"2.0","id":1,"method":"ping"}; child=subprocess.run(["python3","-c","import sys,json; print(json.dumps(json.loads(sys.stdin.readline())))"],input=json.dumps(msg)+"\n",text=True,capture_output=True,timeout=4,check=True); assert json.loads(child.stdout)==msg'
        optional node-stdio node node -e 'const {spawnSync}=require("node:child_process"); const msg={jsonrpc:"2.0",id:1,method:"ping"};const child=spawnSync(process.execPath,["-e","process.stdin.once(\x27data\x27,d=>process.stdout.write(d))"],{input:JSON.stringify(msg)+"\n",encoding:"utf8",timeout:4000}); if(child.status!==0||JSON.parse(child.stdout).id!==msg.id)process.exit(1)'
        for helper in bwrap unshare; do
            if command -v "$helper" >/dev/null 2>&1; then mark "$helper" present; else mark "$helper" missing; fi
        done
        printf '%s\n' 'agclio-tool:complete'
        }d/replacement" &&
            mv -f "${'d/replacement" "$d/file" &&
            test "$(cat "$d/file")" = agclio-probe
        }
        check atomic-file atomic_file
        optional ripgrep rg rg --no-config -F -q agclio-probe "$d/file"
        git_worktree() (
            unset GIT_DIR GIT_WORK_TREE GIT_INDEX_FILE GIT_COMMON_DIR GIT_OBJECT_DIRECTORY GIT_ALTERNATE_OBJECT_DIRECTORIES GIT_CONFIG_PARAMETERS
            export GIT_CONFIG_NOSYSTEM=1 GIT_CONFIG_GLOBAL=/dev/null GIT_CONFIG_COUNT=0
            export GIT_AUTHOR_NAME=Agclio GIT_AUTHOR_EMAIL=probe@localhost GIT_COMMITTER_NAME=Agclio GIT_COMMITTER_EMAIL=probe@localhost
            git init -q --template= "$d/repo" &&
            git -C "$d/repo" -c core.hooksPath=/dev/null -c commit.gpgsign=false commit -q --allow-empty -m probe &&
            git -C "$d/repo" -c core.hooksPath=/dev/null worktree add -q --detach "$d/worktree" HEAD &&
            test "$(git -C "$d/repo" rev-parse HEAD)" = "$(git -C "$d/worktree" rev-parse HEAD)" &&
            git -C "$d/repo" worktree remove "$d/worktree"
        )
        optional git-worktree git git_worktree
        optional python-stdio python3 python3 -c 'import subprocess,json; msg={"jsonrpc":"2.0","id":1,"method":"ping"}; child=subprocess.run(["python3","-c","import sys,json; print(json.dumps(json.loads(sys.stdin.readline())))"],input=json.dumps(msg)+"\n",text=True,capture_output=True,timeout=4,check=True); assert json.loads(child.stdout)==msg'
        optional node-stdio node node -e 'const {spawnSync}=require("node:child_process"); const msg={jsonrpc:"2.0",id:1,method:"ping"};const child=spawnSync(process.execPath,["-e","process.stdin.once(\x27data\x27,d=>process.stdout.write(d))"],{input:JSON.stringify(msg)+"\n",encoding:"utf8",timeout:4000}); if(child.status!==0||JSON.parse(child.stdout).id!==msg.id)process.exit(1)'
        for helper in bwrap unshare; do
            if command -v "$helper" >/dev/null 2>&1; then mark "$helper" present; else mark "$helper" missing; fi
        done
        printf '%s\n' 'agclio-tool:complete'
        }d/replacement" "${'d/file" &&
            test "$(cat "$d/file")" = agclio-probe
        }
        check atomic-file atomic_file
        optional ripgrep rg rg --no-config -F -q agclio-probe "$d/file"
        git_worktree() (
            unset GIT_DIR GIT_WORK_TREE GIT_INDEX_FILE GIT_COMMON_DIR GIT_OBJECT_DIRECTORY GIT_ALTERNATE_OBJECT_DIRECTORIES GIT_CONFIG_PARAMETERS
            export GIT_CONFIG_NOSYSTEM=1 GIT_CONFIG_GLOBAL=/dev/null GIT_CONFIG_COUNT=0
            export GIT_AUTHOR_NAME=Agclio GIT_AUTHOR_EMAIL=probe@localhost GIT_COMMITTER_NAME=Agclio GIT_COMMITTER_EMAIL=probe@localhost
            git init -q --template= "$d/repo" &&
            git -C "$d/repo" -c core.hooksPath=/dev/null -c commit.gpgsign=false commit -q --allow-empty -m probe &&
            git -C "$d/repo" -c core.hooksPath=/dev/null worktree add -q --detach "$d/worktree" HEAD &&
            test "$(git -C "$d/repo" rev-parse HEAD)" = "$(git -C "$d/worktree" rev-parse HEAD)" &&
            git -C "$d/repo" worktree remove "$d/worktree"
        )
        optional git-worktree git git_worktree
        optional python-stdio python3 python3 -c 'import subprocess,json; msg={"jsonrpc":"2.0","id":1,"method":"ping"}; child=subprocess.run(["python3","-c","import sys,json; print(json.dumps(json.loads(sys.stdin.readline())))"],input=json.dumps(msg)+"\n",text=True,capture_output=True,timeout=4,check=True); assert json.loads(child.stdout)==msg'
        optional node-stdio node node -e 'const {spawnSync}=require("node:child_process"); const msg={jsonrpc:"2.0",id:1,method:"ping"};const child=spawnSync(process.execPath,["-e","process.stdin.once(\x27data\x27,d=>process.stdout.write(d))"],{input:JSON.stringify(msg)+"\n",encoding:"utf8",timeout:4000}); if(child.status!==0||JSON.parse(child.stdout).id!==msg.id)process.exit(1)'
        for helper in bwrap unshare; do
            if command -v "$helper" >/dev/null 2>&1; then mark "$helper" present; else mark "$helper" missing; fi
        done
        printf '%s\n' 'agclio-tool:complete'
        }d/file" &&
            test "${'(cat "$d/file")" = agclio-probe
        }
        check atomic-file atomic_file
        optional ripgrep rg rg --no-config -F -q agclio-probe "$d/file"
        git_worktree() (
            unset GIT_DIR GIT_WORK_TREE GIT_INDEX_FILE GIT_COMMON_DIR GIT_OBJECT_DIRECTORY GIT_ALTERNATE_OBJECT_DIRECTORIES GIT_CONFIG_PARAMETERS
            export GIT_CONFIG_NOSYSTEM=1 GIT_CONFIG_GLOBAL=/dev/null GIT_CONFIG_COUNT=0
            export GIT_AUTHOR_NAME=Agclio GIT_AUTHOR_EMAIL=probe@localhost GIT_COMMITTER_NAME=Agclio GIT_COMMITTER_EMAIL=probe@localhost
            git init -q --template= "$d/repo" &&
            git -C "$d/repo" -c core.hooksPath=/dev/null -c commit.gpgsign=false commit -q --allow-empty -m probe &&
            git -C "$d/repo" -c core.hooksPath=/dev/null worktree add -q --detach "$d/worktree" HEAD &&
            test "$(git -C "$d/repo" rev-parse HEAD)" = "$(git -C "$d/worktree" rev-parse HEAD)" &&
            git -C "$d/repo" worktree remove "$d/worktree"
        )
        optional git-worktree git git_worktree
        optional python-stdio python3 python3 -c 'import subprocess,json; msg={"jsonrpc":"2.0","id":1,"method":"ping"}; child=subprocess.run(["python3","-c","import sys,json; print(json.dumps(json.loads(sys.stdin.readline())))"],input=json.dumps(msg)+"\n",text=True,capture_output=True,timeout=4,check=True); assert json.loads(child.stdout)==msg'
        optional node-stdio node node -e 'const {spawnSync}=require("node:child_process"); const msg={jsonrpc:"2.0",id:1,method:"ping"};const child=spawnSync(process.execPath,["-e","process.stdin.once(\x27data\x27,d=>process.stdout.write(d))"],{input:JSON.stringify(msg)+"\n",encoding:"utf8",timeout:4000}); if(child.status!==0||JSON.parse(child.stdout).id!==msg.id)process.exit(1)'
        for helper in bwrap unshare; do
            if command -v "$helper" >/dev/null 2>&1; then mark "$helper" present; else mark "$helper" missing; fi
        done
        printf '%s\n' 'agclio-tool:complete'
        }(cat "${'d/file")" = agclio-probe
        }
        check atomic-file atomic_file
        optional ripgrep rg rg --no-config -F -q agclio-probe "$d/file"
        git_worktree() (
            unset GIT_DIR GIT_WORK_TREE GIT_INDEX_FILE GIT_COMMON_DIR GIT_OBJECT_DIRECTORY GIT_ALTERNATE_OBJECT_DIRECTORIES GIT_CONFIG_PARAMETERS
            export GIT_CONFIG_NOSYSTEM=1 GIT_CONFIG_GLOBAL=/dev/null GIT_CONFIG_COUNT=0
            export GIT_AUTHOR_NAME=Agclio GIT_AUTHOR_EMAIL=probe@localhost GIT_COMMITTER_NAME=Agclio GIT_COMMITTER_EMAIL=probe@localhost
            git init -q --template= "$d/repo" &&
            git -C "$d/repo" -c core.hooksPath=/dev/null -c commit.gpgsign=false commit -q --allow-empty -m probe &&
            git -C "$d/repo" -c core.hooksPath=/dev/null worktree add -q --detach "$d/worktree" HEAD &&
            test "$(git -C "$d/repo" rev-parse HEAD)" = "$(git -C "$d/worktree" rev-parse HEAD)" &&
            git -C "$d/repo" worktree remove "$d/worktree"
        )
        optional git-worktree git git_worktree
        optional python-stdio python3 python3 -c 'import subprocess,json; msg={"jsonrpc":"2.0","id":1,"method":"ping"}; child=subprocess.run(["python3","-c","import sys,json; print(json.dumps(json.loads(sys.stdin.readline())))"],input=json.dumps(msg)+"\n",text=True,capture_output=True,timeout=4,check=True); assert json.loads(child.stdout)==msg'
        optional node-stdio node node -e 'const {spawnSync}=require("node:child_process"); const msg={jsonrpc:"2.0",id:1,method:"ping"};const child=spawnSync(process.execPath,["-e","process.stdin.once(\x27data\x27,d=>process.stdout.write(d))"],{input:JSON.stringify(msg)+"\n",encoding:"utf8",timeout:4000}); if(child.status!==0||JSON.parse(child.stdout).id!==msg.id)process.exit(1)'
        for helper in bwrap unshare; do
            if command -v "$helper" >/dev/null 2>&1; then mark "$helper" present; else mark "$helper" missing; fi
        done
        printf '%s\n' 'agclio-tool:complete'
        }d/file")" = agclio-probe
        }
        check atomic-file atomic_file
        optional ripgrep rg rg --no-config -F -q agclio-probe "${'d/file"
        git_worktree() (
            unset GIT_DIR GIT_WORK_TREE GIT_INDEX_FILE GIT_COMMON_DIR GIT_OBJECT_DIRECTORY GIT_ALTERNATE_OBJECT_DIRECTORIES GIT_CONFIG_PARAMETERS
            export GIT_CONFIG_NOSYSTEM=1 GIT_CONFIG_GLOBAL=/dev/null GIT_CONFIG_COUNT=0
            export GIT_AUTHOR_NAME=Agclio GIT_AUTHOR_EMAIL=probe@localhost GIT_COMMITTER_NAME=Agclio GIT_COMMITTER_EMAIL=probe@localhost
            git init -q --template= "$d/repo" &&
            git -C "$d/repo" -c core.hooksPath=/dev/null -c commit.gpgsign=false commit -q --allow-empty -m probe &&
            git -C "$d/repo" -c core.hooksPath=/dev/null worktree add -q --detach "$d/worktree" HEAD &&
            test "$(git -C "$d/repo" rev-parse HEAD)" = "$(git -C "$d/worktree" rev-parse HEAD)" &&
            git -C "$d/repo" worktree remove "$d/worktree"
        )
        optional git-worktree git git_worktree
        optional python-stdio python3 python3 -c 'import subprocess,json; msg={"jsonrpc":"2.0","id":1,"method":"ping"}; child=subprocess.run(["python3","-c","import sys,json; print(json.dumps(json.loads(sys.stdin.readline())))"],input=json.dumps(msg)+"\n",text=True,capture_output=True,timeout=4,check=True); assert json.loads(child.stdout)==msg'
        optional node-stdio node node -e 'const {spawnSync}=require("node:child_process"); const msg={jsonrpc:"2.0",id:1,method:"ping"};const child=spawnSync(process.execPath,["-e","process.stdin.once(\x27data\x27,d=>process.stdout.write(d))"],{input:JSON.stringify(msg)+"\n",encoding:"utf8",timeout:4000}); if(child.status!==0||JSON.parse(child.stdout).id!==msg.id)process.exit(1)'
        for helper in bwrap unshare; do
            if command -v "$helper" >/dev/null 2>&1; then mark "$helper" present; else mark "$helper" missing; fi
        done
        printf '%s\n' 'agclio-tool:complete'
        }d/file"
        git_worktree() (
            unset GIT_DIR GIT_WORK_TREE GIT_INDEX_FILE GIT_COMMON_DIR GIT_OBJECT_DIRECTORY GIT_ALTERNATE_OBJECT_DIRECTORIES GIT_CONFIG_PARAMETERS
            export GIT_CONFIG_NOSYSTEM=1 GIT_CONFIG_GLOBAL=/dev/null GIT_CONFIG_COUNT=0
            export GIT_AUTHOR_NAME=Agclio GIT_AUTHOR_EMAIL=probe@localhost GIT_COMMITTER_NAME=Agclio GIT_COMMITTER_EMAIL=probe@localhost
            git init -q --template= "${'d/repo" &&
            git -C "$d/repo" -c core.hooksPath=/dev/null -c commit.gpgsign=false commit -q --allow-empty -m probe &&
            git -C "$d/repo" -c core.hooksPath=/dev/null worktree add -q --detach "$d/worktree" HEAD &&
            test "$(git -C "$d/repo" rev-parse HEAD)" = "$(git -C "$d/worktree" rev-parse HEAD)" &&
            git -C "$d/repo" worktree remove "$d/worktree"
        )
        optional git-worktree git git_worktree
        optional python-stdio python3 python3 -c 'import subprocess,json; msg={"jsonrpc":"2.0","id":1,"method":"ping"}; child=subprocess.run(["python3","-c","import sys,json; print(json.dumps(json.loads(sys.stdin.readline())))"],input=json.dumps(msg)+"\n",text=True,capture_output=True,timeout=4,check=True); assert json.loads(child.stdout)==msg'
        optional node-stdio node node -e 'const {spawnSync}=require("node:child_process"); const msg={jsonrpc:"2.0",id:1,method:"ping"};const child=spawnSync(process.execPath,["-e","process.stdin.once(\x27data\x27,d=>process.stdout.write(d))"],{input:JSON.stringify(msg)+"\n",encoding:"utf8",timeout:4000}); if(child.status!==0||JSON.parse(child.stdout).id!==msg.id)process.exit(1)'
        for helper in bwrap unshare; do
            if command -v "$helper" >/dev/null 2>&1; then mark "$helper" present; else mark "$helper" missing; fi
        done
        printf '%s\n' 'agclio-tool:complete'
        }d/repo" &&
            git -C "${'d/repo" -c core.hooksPath=/dev/null -c commit.gpgsign=false commit -q --allow-empty -m probe &&
            git -C "$d/repo" -c core.hooksPath=/dev/null worktree add -q --detach "$d/worktree" HEAD &&
            test "$(git -C "$d/repo" rev-parse HEAD)" = "$(git -C "$d/worktree" rev-parse HEAD)" &&
            git -C "$d/repo" worktree remove "$d/worktree"
        )
        optional git-worktree git git_worktree
        optional python-stdio python3 python3 -c 'import subprocess,json; msg={"jsonrpc":"2.0","id":1,"method":"ping"}; child=subprocess.run(["python3","-c","import sys,json; print(json.dumps(json.loads(sys.stdin.readline())))"],input=json.dumps(msg)+"\n",text=True,capture_output=True,timeout=4,check=True); assert json.loads(child.stdout)==msg'
        optional node-stdio node node -e 'const {spawnSync}=require("node:child_process"); const msg={jsonrpc:"2.0",id:1,method:"ping"};const child=spawnSync(process.execPath,["-e","process.stdin.once(\x27data\x27,d=>process.stdout.write(d))"],{input:JSON.stringify(msg)+"\n",encoding:"utf8",timeout:4000}); if(child.status!==0||JSON.parse(child.stdout).id!==msg.id)process.exit(1)'
        for helper in bwrap unshare; do
            if command -v "$helper" >/dev/null 2>&1; then mark "$helper" present; else mark "$helper" missing; fi
        done
        printf '%s\n' 'agclio-tool:complete'
        }d/repo" -c core.hooksPath=/dev/null -c commit.gpgsign=false commit -q --allow-empty -m probe &&
            git -C "${'d/repo" -c core.hooksPath=/dev/null worktree add -q --detach "$d/worktree" HEAD &&
            test "$(git -C "$d/repo" rev-parse HEAD)" = "$(git -C "$d/worktree" rev-parse HEAD)" &&
            git -C "$d/repo" worktree remove "$d/worktree"
        )
        optional git-worktree git git_worktree
        optional python-stdio python3 python3 -c 'import subprocess,json; msg={"jsonrpc":"2.0","id":1,"method":"ping"}; child=subprocess.run(["python3","-c","import sys,json; print(json.dumps(json.loads(sys.stdin.readline())))"],input=json.dumps(msg)+"\n",text=True,capture_output=True,timeout=4,check=True); assert json.loads(child.stdout)==msg'
        optional node-stdio node node -e 'const {spawnSync}=require("node:child_process"); const msg={jsonrpc:"2.0",id:1,method:"ping"};const child=spawnSync(process.execPath,["-e","process.stdin.once(\x27data\x27,d=>process.stdout.write(d))"],{input:JSON.stringify(msg)+"\n",encoding:"utf8",timeout:4000}); if(child.status!==0||JSON.parse(child.stdout).id!==msg.id)process.exit(1)'
        for helper in bwrap unshare; do
            if command -v "$helper" >/dev/null 2>&1; then mark "$helper" present; else mark "$helper" missing; fi
        done
        printf '%s\n' 'agclio-tool:complete'
        }d/repo" -c core.hooksPath=/dev/null worktree add -q --detach "${'d/worktree" HEAD &&
            test "$(git -C "$d/repo" rev-parse HEAD)" = "$(git -C "$d/worktree" rev-parse HEAD)" &&
            git -C "$d/repo" worktree remove "$d/worktree"
        )
        optional git-worktree git git_worktree
        optional python-stdio python3 python3 -c 'import subprocess,json; msg={"jsonrpc":"2.0","id":1,"method":"ping"}; child=subprocess.run(["python3","-c","import sys,json; print(json.dumps(json.loads(sys.stdin.readline())))"],input=json.dumps(msg)+"\n",text=True,capture_output=True,timeout=4,check=True); assert json.loads(child.stdout)==msg'
        optional node-stdio node node -e 'const {spawnSync}=require("node:child_process"); const msg={jsonrpc:"2.0",id:1,method:"ping"};const child=spawnSync(process.execPath,["-e","process.stdin.once(\x27data\x27,d=>process.stdout.write(d))"],{input:JSON.stringify(msg)+"\n",encoding:"utf8",timeout:4000}); if(child.status!==0||JSON.parse(child.stdout).id!==msg.id)process.exit(1)'
        for helper in bwrap unshare; do
            if command -v "$helper" >/dev/null 2>&1; then mark "$helper" present; else mark "$helper" missing; fi
        done
        printf '%s\n' 'agclio-tool:complete'
        }d/worktree" HEAD &&
            test "${'(git -C "$d/repo" rev-parse HEAD)" = "$(git -C "$d/worktree" rev-parse HEAD)" &&
            git -C "$d/repo" worktree remove "$d/worktree"
        )
        optional git-worktree git git_worktree
        optional python-stdio python3 python3 -c 'import subprocess,json; msg={"jsonrpc":"2.0","id":1,"method":"ping"}; child=subprocess.run(["python3","-c","import sys,json; print(json.dumps(json.loads(sys.stdin.readline())))"],input=json.dumps(msg)+"\n",text=True,capture_output=True,timeout=4,check=True); assert json.loads(child.stdout)==msg'
        optional node-stdio node node -e 'const {spawnSync}=require("node:child_process"); const msg={jsonrpc:"2.0",id:1,method:"ping"};const child=spawnSync(process.execPath,["-e","process.stdin.once(\x27data\x27,d=>process.stdout.write(d))"],{input:JSON.stringify(msg)+"\n",encoding:"utf8",timeout:4000}); if(child.status!==0||JSON.parse(child.stdout).id!==msg.id)process.exit(1)'
        for helper in bwrap unshare; do
            if command -v "$helper" >/dev/null 2>&1; then mark "$helper" present; else mark "$helper" missing; fi
        done
        printf '%s\n' 'agclio-tool:complete'
        }(git -C "${'d/repo" rev-parse HEAD)" = "$(git -C "$d/worktree" rev-parse HEAD)" &&
            git -C "$d/repo" worktree remove "$d/worktree"
        )
        optional git-worktree git git_worktree
        optional python-stdio python3 python3 -c 'import subprocess,json; msg={"jsonrpc":"2.0","id":1,"method":"ping"}; child=subprocess.run(["python3","-c","import sys,json; print(json.dumps(json.loads(sys.stdin.readline())))"],input=json.dumps(msg)+"\n",text=True,capture_output=True,timeout=4,check=True); assert json.loads(child.stdout)==msg'
        optional node-stdio node node -e 'const {spawnSync}=require("node:child_process"); const msg={jsonrpc:"2.0",id:1,method:"ping"};const child=spawnSync(process.execPath,["-e","process.stdin.once(\x27data\x27,d=>process.stdout.write(d))"],{input:JSON.stringify(msg)+"\n",encoding:"utf8",timeout:4000}); if(child.status!==0||JSON.parse(child.stdout).id!==msg.id)process.exit(1)'
        for helper in bwrap unshare; do
            if command -v "$helper" >/dev/null 2>&1; then mark "$helper" present; else mark "$helper" missing; fi
        done
        printf '%s\n' 'agclio-tool:complete'
        }d/repo" rev-parse HEAD)" = "${'(git -C "$d/worktree" rev-parse HEAD)" &&
            git -C "$d/repo" worktree remove "$d/worktree"
        )
        optional git-worktree git git_worktree
        optional python-stdio python3 python3 -c 'import subprocess,json; msg={"jsonrpc":"2.0","id":1,"method":"ping"}; child=subprocess.run(["python3","-c","import sys,json; print(json.dumps(json.loads(sys.stdin.readline())))"],input=json.dumps(msg)+"\n",text=True,capture_output=True,timeout=4,check=True); assert json.loads(child.stdout)==msg'
        optional node-stdio node node -e 'const {spawnSync}=require("node:child_process"); const msg={jsonrpc:"2.0",id:1,method:"ping"};const child=spawnSync(process.execPath,["-e","process.stdin.once(\x27data\x27,d=>process.stdout.write(d))"],{input:JSON.stringify(msg)+"\n",encoding:"utf8",timeout:4000}); if(child.status!==0||JSON.parse(child.stdout).id!==msg.id)process.exit(1)'
        for helper in bwrap unshare; do
            if command -v "$helper" >/dev/null 2>&1; then mark "$helper" present; else mark "$helper" missing; fi
        done
        printf '%s\n' 'agclio-tool:complete'
        }(git -C "${'d/worktree" rev-parse HEAD)" &&
            git -C "$d/repo" worktree remove "$d/worktree"
        )
        optional git-worktree git git_worktree
        optional python-stdio python3 python3 -c 'import subprocess,json; msg={"jsonrpc":"2.0","id":1,"method":"ping"}; child=subprocess.run(["python3","-c","import sys,json; print(json.dumps(json.loads(sys.stdin.readline())))"],input=json.dumps(msg)+"\n",text=True,capture_output=True,timeout=4,check=True); assert json.loads(child.stdout)==msg'
        optional node-stdio node node -e 'const {spawnSync}=require("node:child_process"); const msg={jsonrpc:"2.0",id:1,method:"ping"};const child=spawnSync(process.execPath,["-e","process.stdin.once(\x27data\x27,d=>process.stdout.write(d))"],{input:JSON.stringify(msg)+"\n",encoding:"utf8",timeout:4000}); if(child.status!==0||JSON.parse(child.stdout).id!==msg.id)process.exit(1)'
        for helper in bwrap unshare; do
            if command -v "$helper" >/dev/null 2>&1; then mark "$helper" present; else mark "$helper" missing; fi
        done
        printf '%s\n' 'agclio-tool:complete'
        }d/worktree" rev-parse HEAD)" &&
            git -C "${'d/repo" worktree remove "$d/worktree"
        )
        optional git-worktree git git_worktree
        optional python-stdio python3 python3 -c 'import subprocess,json; msg={"jsonrpc":"2.0","id":1,"method":"ping"}; child=subprocess.run(["python3","-c","import sys,json; print(json.dumps(json.loads(sys.stdin.readline())))"],input=json.dumps(msg)+"\n",text=True,capture_output=True,timeout=4,check=True); assert json.loads(child.stdout)==msg'
        optional node-stdio node node -e 'const {spawnSync}=require("node:child_process"); const msg={jsonrpc:"2.0",id:1,method:"ping"};const child=spawnSync(process.execPath,["-e","process.stdin.once(\x27data\x27,d=>process.stdout.write(d))"],{input:JSON.stringify(msg)+"\n",encoding:"utf8",timeout:4000}); if(child.status!==0||JSON.parse(child.stdout).id!==msg.id)process.exit(1)'
        for helper in bwrap unshare; do
            if command -v "$helper" >/dev/null 2>&1; then mark "$helper" present; else mark "$helper" missing; fi
        done
        printf '%s\n' 'agclio-tool:complete'
        }d/repo" worktree remove "${'d/worktree"
        )
        optional git-worktree git git_worktree
        optional python-stdio python3 python3 -c 'import subprocess,json; msg={"jsonrpc":"2.0","id":1,"method":"ping"}; child=subprocess.run(["python3","-c","import sys,json; print(json.dumps(json.loads(sys.stdin.readline())))"],input=json.dumps(msg)+"\n",text=True,capture_output=True,timeout=4,check=True); assert json.loads(child.stdout)==msg'
        optional node-stdio node node -e 'const {spawnSync}=require("node:child_process"); const msg={jsonrpc:"2.0",id:1,method:"ping"};const child=spawnSync(process.execPath,["-e","process.stdin.once(\x27data\x27,d=>process.stdout.write(d))"],{input:JSON.stringify(msg)+"\n",encoding:"utf8",timeout:4000}); if(child.status!==0||JSON.parse(child.stdout).id!==msg.id)process.exit(1)'
        for helper in bwrap unshare; do
            if command -v "$helper" >/dev/null 2>&1; then mark "$helper" present; else mark "$helper" missing; fi
        done
        printf '%s\n' 'agclio-tool:complete'
        }d/worktree"
        )
        optional git-worktree git git_worktree
        optional python-stdio python3 python3 -c 'import subprocess,json; msg={"jsonrpc":"2.0","id":1,"method":"ping"}; child=subprocess.run(["python3","-c","import sys,json; print(json.dumps(json.loads(sys.stdin.readline())))"],input=json.dumps(msg)+"\n",text=True,capture_output=True,timeout=4,check=True); assert json.loads(child.stdout)==msg'
        optional node-stdio node node -e 'const {spawnSync}=require("node:child_process"); const msg={jsonrpc:"2.0",id:1,method:"ping"};const child=spawnSync(process.execPath,["-e","process.stdin.once(\x27data\x27,d=>process.stdout.write(d))"],{input:JSON.stringify(msg)+"\n",encoding:"utf8",timeout:4000}); if(child.status!==0||JSON.parse(child.stdout).id!==msg.id)process.exit(1)'
        for helper in bwrap unshare; do
            if command -v "${'helper" >/dev/null 2>&1; then mark "$helper" present; else mark "$helper" missing; fi
        done
        printf '%s\n' 'agclio-tool:complete'
        }helper" >/dev/null 2>&1; then mark "${'helper" present; else mark "$helper" missing; fi
        done
        printf '%s\n' 'agclio-tool:complete'
        }helper" present; else mark "${'helper" missing; fi
        done
        printf '%s\n' 'agclio-tool:complete'
        }helper" missing; fi
        done
        printf '%s\n' 'agclio-tool:complete'
    """.trimIndent()
}
