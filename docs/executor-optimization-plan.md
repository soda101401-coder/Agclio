# Linux 执行器优化与真机验收交接指南（Crest / Burrow）

本文档面向构建与真机测试团队（隔壁），汇总本轮 Crest 与 Burrow 执行器的兼容性/性能补丁清单、一键构建方式，以及在隔离设备上执行 Crest / Burrow 横向对比与速度基准测试的标准化命令。

[Xiaomi 17 Pro 三执行器历史测速与原始 JSON](benchmarks/linux-executors/2026-12/README.md)（应用内三轮、ADB 交错三轮及 Crest `-R` 对照）。

## 1. 补丁清单与修复目标

历史锁定源码及补丁见 [退休前 Git 归档 26c8b677](https://github.com/soda101401-coder/Agclio/tree/26c8b6773197fc4434b217430210f014972aaa6a/native) 中的 `native-executors-lock.json`（以下为历史记录，不再是 APP 的活跃构建入口）（Crest `libcrest_chroot.so`、Burrow `libburrow.so`）。本轮针对 Crest 与 Burrow 的核心修复与优化覆盖以下 6 个方向，并由新增加的 `guest-compat-extra.c`、`guest-runtime-signals.sh` 与 `guest-bench.sh` 逐项验证：

| 目标执行器 | 补丁/优化领域 | 解决的具体问题 | 对应验证探针 |
| --- | --- | --- | --- |
| Crest & Burrow | `openat2` 解析标志与 `O_TMPFILE` 处理 | 验证 `RESOLVE_BENEATH`、`RESOLVE_IN_ROOT`、`RESOLVE_NO_SYMLINKS`、`RESOLVE_NO_MAGICLINKS`、扩展 `open_how` 校验（尾部零填充放行、非零返回 `E2BIG`）以及 `O_TMPFILE` 语义/明确 `EOPNOTSUPP` 语义，逐项记录受限硬链接打开和越界拒绝结果 | `guest-compat-extra.c` (`compat.openat2`, `compat.openat2-tmpfile`) |
| Crest & Burrow | 只读挂载（RO bind/mount）强制语义 | 拦截对只读目录的 `open(O_WRONLY|O_CREAT)`、`unlink`、`chmod`、`rename` 并返回 `EROFS`，同时确保对既有文件的 `open(O_RDONLY)` 与 `open(O_RDONLY|O_CREAT)` 正常放行 | `guest-compat-extra.c` (`compat.ro-mount`) |
| Crest & Burrow | SysV 信号量与跨进程 IPC | 验证 `semget`/`semctl(SETVAL/IPC_RMID)` 与跨 `fork()` 的 `semop` 同步，配合已有 POSIX/SysV SHM、futex、memfd、Unix Socket 探针覆盖完整 IPC 矩阵 | `guest-compat-extra.c` (`compat.sysv-sem`) + `guest-ipc-probe.c` |
| Crest & Burrow | Android 16 KB 页大小与内存映射几何 | 除 `AT_PAGESZ` / `dlopen` / TLS 外，补充验证 `mremap(MREMAP_MAYMOVE)`、`madvise(MADV_DONTNEED)` 匿名页清零与 `mmap` 非整页尾部零填充，确保 16 KB 设备与 Android 17 无对齐异常 | `guest-compat-extra.c` (`compat.page-16k-extra`) + `guest-page-probe.c` |
| Crest & Burrow | 多语言运行时并发与信号转发 | 覆盖 Go (`GOMAXPROCS=2` + `SIGTERM`)、Node.js (`SIGTERM` + `SIGPIPE/EPIPE`)、Python 3 (`SIGTERM` + `multiprocessing`) 与 Rust (`std::thread` + `SIGPIPE`/`SIGTERM`)，防止 seccomp/ptrace 吞掉信号或导致死锁 | `guest-runtime-signals.sh` (`runtime.*`) |
| Crest & Burrow | 硬链接 `.l2s` 边界与路径翻译性能 | 保持 rootfs ↔ bind 边界严格 `EXDEV`、外部 bind 不产生非法符号链接转换；通过减少热路径 syscall 拦截与路径解析开销提升 `execve`/`stat`/`open+read+close`/目录遍历吞吐 | `guest-hardlink-probe.sh`、`guest-hardlink-boundary.c`、`guest-bench.sh` |

> 说明：静态编译通过与 Linux 主机测试结果不能替代 Android 真机验收；若某项为上游已知限制（例如返回 `enosys` 或 `eopnotsupp`），套测会明确标记为 `unsupported` 而非伪装为 `pass`。

## 2. 构建流程（`xtask` 统一编排）

在 Linux x86_64 构建机上（JDK 21、Android NDK `28.2.13676358`、仓库锁定 Rust、Python ≥ 3.12、make），从干净工作区执行：

```bash
export ANDROID_NDK_HOME="$ANDROID_HOME/ndk/28.2.13676358"
export RUST_JNI_DIR="/abs/path/to/out/rust-jni"

# 1. 一次编译全部原生执行器（Crest + Burrow + libtermux.so）并自动校验 ELF 16 KB 对齐与 SHA-256
cargo xtask native-executors build --component all

# 2. 若需打包私有覆盖安装 APK（与 docs/build-zh-cn.md 一致）
cargo xtask rust-android --component core --out-dir "$RUST_JNI_DIR"
cargo xtask apk --mode release-fast \
  --rust-jni-dir "$RUST_JNI_DIR" \
  --max-workers=2 --no-parallel --output-name Agclio-arm64-signed-fast.apk
```

构建完成后核对：
- `readelf -lW` 确认 `libcrest_chroot.so`、`libburrow.so` 均为 AArch64 且所有 `PT_LOAD` 段对齐 ≥ 16 KB。
- `native/native-executors-lock.json` 与输出目录内的清单/校验和一致。

## 3. 真机一键验收与横向测速流程

只用一次性测试环境、测试项目和独立测试 profile，不挂正式项目、账号或真实会话。把 `core-platform/src/test/resources/linux/` 复制到 guest 的 `/tmp/agclio-probes`。在宿主确认 APK、rootfs、实际启动的执行器（Crest 用常规模式）及项目、当前 profile 的数据挂载。分别启动 Crest、Burrow 后运行下例。`--executor` 只是记录标签，不会切换或证明执行器；脚本无法验证宿主来源，JSON 两项 verified 始终为 false。

```sh
(
  set -eu
  label=crest  # 按宿主实测填写
  : "${DSH_HOME:?未取得当前测试 profile 的 DSH_HOME，不要手动补路径}"
  case "$DSH_HOME" in /opt/agclio/agent-data/profiles/*/dsh) ;; *) exit 1 ;; esac
  p=$(mktemp -d /opt/agclio/projects/.agclio-probe-XXXXXX)
  a=
  trap 'rmdir "$p"; if [ -n "$a" ]; then rmdir "$a"; fi' EXIT
  a=$(mktemp -d "$DSH_HOME/.agclio-probe-XXXXXX")
  sh /tmp/agclio-probes/guest-executor-suite.sh --executor "$label" \
    --bind-dir "$p" --agent-data-dir "$a" --skip-bench \
    --json-out "/tmp/agclio-result-$label.json"
)
```

- `hardlink.rootfs-shell`、`project-publish`、`agent-data-publish` 分开看。后两项只用各自挂载下已有的独立空目录；数据探针只接受 DSH_HOME 直属的 `.agclio-probe-*`，不创建会话。指定目录不可用即失败，不降级到 /tmp。Shell 的 `*-cross` 只测跨目录拒绝，准确的 EXDEV 要看 C 探针 `boundary` 和 `agent-data-boundary`。缺失、未运行、不支持均不能算通过。
- 另测只读时用 `--ro-dir` 指定真实只读测试挂载，预置普通文件。还应实测 Go 静态工具、交互 PTY 调整尺寸和中断。4 KiB 与 16 KiB 设备分别记录。
- 上述探针不替代真实验收。用未修改的官方 CLI 从 App 正常发消息、调用工具用合法相对路径修改测试文件，停止并重启后重新打开原对话，核对历史和文件内容。

补充兼容性验收（不计入测速）：

- Node/Rust 的断管探针只有读端收到一个字节、写端确实返回预期的 EPIPE 才算通过；缺少可限时终止的 timeout 工具时记为 missing。额外兼容探针必须正常退出并输出结束标识，截断的结果不采信。
- `runtime.pty-foreground-sigint` 验证 guest 内真实 PTY 的 Ctrl+C 只停止前台命令，原 shell 仍可接收下一条命令并带预期状态退出。在 App 终端另走一遍真正的 Ctrl+C，再显式停止一个含子进程的测试任务并检查没有残留。键盘中断、关闭标签页和宿主停止是不同操作，不能相互替代。
- 每个页大小分开注明实际 guest 页大小，而非只看 APK 的 ELF 对齐。固定发行版版本和 ABI，记录 Debian/Ubuntu（glibc）、Alpine（musl）包事务的安装及升级后重开结果；需切换执行器时，先停掉该测试环境所有任务并核对文件内容/权限，且用一个确认没有 ELF 解释器的静态 ARM64 Go 程序实跑。
- 社区对照：[Haven ARM64 chroot-ng 实装](https://github.com/GlassHaven/Haven/issues/573)、[升级后跨引擎硬链接修复](https://github.com/GlassHaven/Haven/commit/c758a9d)、[PRoot Distro 任务停止与安装中断](https://github.com/termux/proot-distro)、[Android 16 KB 运行验证](https://developer.android.com/guide/practices/page-sizes)。

常用可选参数：
- `--skip-bench`：仅跑兼容性探针，跳过 64 MB 顺序 I/O 与循环压测（快速回归用）。
- `--direct-dns-approved`：仅在确认当前设备无 VPN / Private DNS 拦截且允许直连 DNS 时追加，启用 `guest-network-probe.sh`。

### 项目挂载目录测速

在 Agclio 仓库根目录使用[统一测速脚本](../scripts/bench_executors.py)。前三条命令分别在 App 切换到对应执行器后运行，参数仅标记当前执行器。三组都完成后运行第四条。

```sh
python3 scripts/bench_executors.py crest
python3 scripts/bench_executors.py burrow
python3 scripts/bench_executors.py compare > output/linux-executors/comparison.json
```

每组采集三轮，原始数据保存到 `output/linux-executors/<执行器>.json`。新一批请给四条命令追加相同的 `--output-dir 目录`，并同步调整重定向路径。汇总时核对版本、路径、页大小和指标，从原始读数重算中位数和倍率。Shizuku 可用时附带电量、电池温度和温控状态。

脚本直接复用套件的 [guest-bench.sh](../core-platform/src/test/resources/linux/guest-bench.sh)，默认在 `/tmp` 和实际项目根目录创建临时子目录，结束后清理。可用 `--work-dir` 和 `--bind-dir` 调整探针位置。Python 固定对比工作目录和仓库根目录，并在仓库中测量 `git status --porcelain`。三组请保持同一工作区和工具环境。有 `cc` 时使用 C 探针，没有时单列 Shell 数据，缺少 C 绑定目录指标。完整兼容性套件仍使用专用空目录。

保留原有七项，增加 `fstat_10k_ms` 及 `bind_stat_10k_ms`、`bind_fstat_10k_ms`、`bind_open_read_close_5k_ms`、`bind_tree_walk_ms`。检查 `bench.bind` 和 `bench.execution`，失败时不要采用残缺数据。按同一脚本、同一设备、同一挂载位置交错测新旧执行器至少三轮，分项比较中位数。调优时可另用上游 `-s` 配合 `tools/stats.py` 采样，正式计时关闭统计。

### 结果解读与对比标准

1. **标准输出协议**：
   - `agclio-suite:<category>.<check>=<pass|fail|unsupported|missing|skipped>`：逐项兼容性结果。
   - `agclio-bench:<metric>=<value>:<unit>`：7 组确定性速度指标（`exec_true_ms`、`stat_10k_ms`、`open_read_close_5k_ms`、`fork_pipe_200_ms`、`tree_walk_ms`、`seq_io_mbps`、`runtime_cold_ms` 及各语言冷启动分项）。
   - `agclio-suite:complete`：仅表示采集结束。缺失、退出码非 0 或关键项未通过均不可作为验收成功。
2. **JSON 横向对比**：
   - 收集 `/tmp/agclio-result-{crest,burrow}.json` 后，重点核对：
     - `summary.fail == 0` 且必测项逐条为 pass；
     - 对比 Crest 与 Burrow 的耗时、吞吐和逐项通过结果，不把旧三引擎成绩当作本次验收；
     - 在 16 KB 页大小真机上确认 `page_size == 16384` 且 `page.mapping-tls-dynamic=pass`、`compat.page-16k-extra=pass`。
3. **Android 侧独立复核**：
   - 执行完硬链接探针后，在 Android 宿主机侧对 `--bind-dir` 做 `lstat` 核查，确认无残留 `.l2s` backing 且普通文件未被静默转换为符号链接。

### 两执行器相对路径回归

Crest 和 Burrow 使用相同的 `guest-executor-suite.sh` 参数，`--bind-dir` 指向可写项目挂载下的独立空目录。对比 `compat.openat2-hardlink` 和 `compat.openat2-project-hardlink`。两个目录均先打开普通文件，再检查双成员、删除别名后的单成员、受限打开、inode、链接计数、内容、真实符号链接拒绝及独占创建。只有两项均为 pass 才能确认这一项一致。另保留 `compat.openat2` 对上级路径和逃逸链接的检查。

Crest 0005 的设备验收要覆盖内核直接解析和设置 `CNG_OPENAT2_DENY=1` 后的模拟解析。确认普通绝对链接仍被 BENEATH 拒绝，IN_ROOT 仍以目录描述符为根。同一设备核对 APK 的 Crest 0005 与 Burrow 0013 补丁哈希后再记录结果。

## 自研执行器入口预览（下一版诊断）

独立 [Agclio-Executor 3fb3235](https://github.com/soda101401-coder/Agclio-Executor/tree/3fb32353ce8ae9e7c7e0b123583a1bbb90f5c9d6) 已在真实 Linux 宿主验证原生文件、进程、PTY、Node/npm/Git、profile 独立发布及本地网络。其原生 Linux 入口依赖正常 Bubblewrap / Linux namespace，普通 Android APK 的 Bionic 进程并不因此获得客体 Linux 执行能力。

下一版在现有「Linux 环境 → 诊断 → 工具执行检测」结果增加 **自研执行器预览 · 来宾入口条件**。显式运行诊断才启动当前已有的 Crest/Burrow/其他经授权的 Linux 环境，使用一次性独立工作区、profile 和只读测试文件，实际检查自研 Linux runner 所需的 namespace、挂载、FD 参数和环境契约（正常可联网 CLI 使用的 host-network 模式；检测本身不发网络请求）。没有安装 bwrap 就记缺失，实际执行失败就记失败，不自动下载、申请 Root 或换执行器。本项即使通过也只说明当前 guest 报告的离线契约成立，不能证明它具有真实 Linux namespace、普通 Android 独立执行入口或 CLI 聊天能力。

当前不新增自研执行器切换选项，不替换默认 Crest/Burrow，不动现有 profile、rootfs 格式与数据。真机诊断后按[独立项目 CLI 验收矩阵](https://github.com/soda101401-coder/Agclio-Executor/blob/3fb32353ce8ae9e7c7e0b123583a1bbb90f5c9d6/docs/cli-acceptance.md) 确认官方支持的实际独立运行入口与五个原生 CLI 的安装、登录、发送、停止、恢复。未通过这条实际入口不注册为可用执行器。

### Ubuntu 26.04 多调用命令与 guest auxiliary vector

Ubuntu 的 Rust Coreutils 依据真实执行路径选择子命令；Android 新内核的
`prctl(PR_GET_AUXV)` 如果透出执行器 ELF 的 auxv，可能将 `env` / `tr`
误识别为 `chroot`。Crest 和 Burrow 通过各自锁定 native patch 返回已经
建立的客体 auxv（保留实际执行路径与 argv[0] 的区别），不修改系统包、
宿主授权或其他 prctl。

以下是**离线回归指令，不参与生产启动**。在已安装 gcc/cc 的独立临时
Linux 环境内，对相同 rootfs 的 Crest 和 Burrow 分别执行，不用真实账号：

```sh
work=$(mktemp -d)
cc -O2 guest-auxv-probe.c -o "$work/probe"
"$work/probe"
ln -s "$work/probe" "$work/alias"
"$work/alias"
/usr/bin/env python3 -c 'print("env-ok")'
printf '%s\n' 'a+b' | /usr/bin/tr -d '\n'
printf '%s\n' 'first' 'second' | /usr/bin/head -n 1
rm -rf "$work"
```

前两项检查 guest libc、/proc 和 PR_GET_AUXV 的实际执行路径、argv[0]
保留、短缓冲及错误语义；后三项核实真实 Ubuntu 工具，而非替身。
需要记录实际执行器、rootfs、设备内核、源码 SHA 及退出码。ARM64 链接或
原生 Linux 契约测试通过并不代替 Android guest 真机验收。
