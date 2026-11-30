# 可选 Linux 终端环境

在本地 ARM64 终端的标签菜单选择 Ubuntu 24.04 LTS、Debian 13、Alpine 3.23、Fedora 44 或 Rocky Linux 10。
首次使用由现有 Termux 宿主的 PRoot-Distro 下载、校验及安装官方 ARM64 OCI 镜像，随后打开交互 Shell。
镜像固定到单架构 SHA-256 摘要；不自行构建、不在仓库托管 rootfs，不额外安装 Node、Python、Git 或 Agent CLI；发行版基础镜像本身的必要依赖保留。
宿主若缺少支持 OCI 摘要的 PRoot-Distro 5.10.1+，仅按需安装该执行依赖及其必要依赖。
后续同一入口复用原有容器，不自动重置；同一发行版仅有一个活动标签。

各发行版的用户空间独立于现有 Termux。Alpine 使用 musl，其余使用 glibc；Agent 二进制兼容性需分别验证。PRoot 不提供强安全隔离，--isolated 仅用于减少默认宿主绑定。
当前入口只用于本地终端，不切换全局 RuntimeEnvironment、不修改 Go/Rust 后端或 Agent 账号/会话绑定。
还需真机确认：Termux 重定位后的官方 pkg 安装、PRoot-Distro 版本及 Android 17 ptrace/SELinux 兼容性、下载和解压、Shell/各发行版包管理器、退出清理，以及断点失败后的再次进入。
后续再将已验证的 Linux 运行时能力纳入全局 Agent RuntimeEnvironment。

来源：
- https://github.com/termux/proot-distro
- https://github.com/docker-library/repo-info/blob/master/repos/ubuntu/remote/24.04.md
- https://github.com/docker-library/repo-info/blob/master/repos/debian/remote/13-slim.md
- https://github.com/docker-library/repo-info/blob/master/repos/alpine/remote/3.23.md
- https://github.com/docker-library/repo-info/blob/master/repos/fedora/remote/44.md
- https://github.com/docker-library/repo-info/blob/master/repos/rockylinux/remote/10.md

## Crest-Chroot 实验执行器

预览 APK 同时包含 Crest ARM64 启动器与 Rust 监管程序时，终端标签菜单会为发行版显示 Crest 入口。启动先探测设备，再复用 PRoot-Distro 已安装的同名 rootfs。仅缺镜像时使用原有 APP 内 OCI 安装入口。执行器固定在本次标签和 stdio 启动请求，Agent 不随标签选择切换。Crest 保持默认 SIGSYS 模式，使用其合成 proc/dev。

已实测同一个 Ubuntu 目录在 Crest → PRoot → Crest 间保留文件写入、重命名、相对符号链接及 Git。Android 应用域拒绝真实 hardlink。含 PRoot 私有 .l2s 状态的已使用镜像会在 Crest 启动前报错，保留用 PRoot 打开的路径。两套 hardlink 存储协议需要独立迁移设计。

Crest 原生构建使用 scripts/build-crest-executor.sh。它检查上游 SHA，输出 ARM64 ELF、许可证、上游版本与 SHA-256 清单。CI 核对 APK 实际携带的 ELF。现阶段更新原生启动器通过重新打包并签名 APK，镜像的安装和更新继续走原有入口。

Shroot 的进程管理结合独立 supervisor、pidfd、任务登记、subreaper 和 ptrace EXITKILL。Agclio 的 Rust 监管复用子进程归属与收养机制。在 Crest 的终端和 stdio 路径选择 owned 生命周期，退出或取消会处理被收养的后代，双重 fork 和 setsid 用例已在 Android 真机通过。常驻 tmux 和现有 Agent 继续使用各自既有策略。应用进程死亡与监管进程强杀后的完整回归仍需验证。

Android 17 上按 Default / file-backed / PRoot 交替测量，各运行 10 次。Node 版本查询为 92.8 / 17.4 / 14.2 ms，Bun 为 88.2 / 12.0 / 15.3 ms。包含子进程的 Node 为 132.3 / 46.3 / 54.2 ms，Bun 为 117.5 / 37.8 / 40.6 ms。Crest 的默认 ELF 装载会预读 PT_LOAD 到匿名内存并切换页保护，预读是大二进制启动的主要成本候选。file-backed 走私有文件映射，在此设备消除了大部分差距。先验证应用分发目录与新 Android 策略对可执行文件映射的限制，再考虑启用。实验入口目前沿用默认模式。

## 独立 Linux 安装试验

设置 → 运行环境 → Linux 运行环境直接拉取已固定 SHA-256 的官方单层 OCI 镜像，不依赖 Termux 安装或 PRoot-Distro。校验 manifest、config、ARM64 架构、单层压缩数据长度与摘要；私有 staging 解包完成后原子发布。仅接受现有五个官方镜像。安装可取消，失败不覆盖已安装目录。独立目录为 files/linux-runtimes/<container>/rootfs，旧容器保持原路径。终端从 Android /system/bin/sh 直接调用打包的 Crest 默认模式，经 Rust owned PTY 管理；不改变 Agent 默认执行器。禁止路径穿越、whiteout 和特殊文件；归档符号链接最后创建，硬链接转换为文件副本，不能保证共享 inode。多层 OCI、现有容器迁移、独立 PRoot、备份/删除/更新及包管理器和网络的 APK 真机验收仍待后续。PRoot/Crest 均不是强隔离边界。当前独立入口只用于终端，未宣称 Agent 或完整发行版兼容性。

### 宿主执行与兼容性分工

独立 ARM64 镜像安装不再依赖任何兼容执行器是否存在。AndroidHostRuntime 提供系统 Shell、明确的宿主环境变量与原生 stdio；RustProcessRuntime 负责通用监管、握手及管道，Termux 仅负责自身的路径及环境适配。独立 Linux 的 PTY 和 stdio 共享同一个启动计划，Crest 默认模式只是现阶段实验适配，后续替换兼容组件无需更改镜像安装器和进程管理。Android 原生 Shell 使用 APP UID；没有 Termux 时优先进入系统 Shell，已安装 Termux 时原默认路径不变。旧版无 Rust 的 APK 仍可使用 JNI 直接启动系统 Shell；打包 Rust 时使用 owned PTY。独立 Linux 仍须 Rust/Crest 都可用才允许启动。新增终端不是全局 Agent 切换。待真机核对纯净安装、系统 Shell、独立 Linux 及旧 Termux 路径。


## 独立 Linux 系统适配：现行开发记录

本节覆盖上文早期试验描述中已变化的独立环境行为。独立 rootfs 不依赖 Termux；默认执行策略使用 Crest，要求 kernel-exec 的命令使用 APK 内固定 PRoot。PTY 与 stdio 共享 AndroidHostRuntime/Rust 监管和 LinuxEnvironmentManager 启动计划。共享组件及旧 Termux 容器继续使用既有路径。PRoot/Crest 共享应用 UID 和宿主内核，设备映射白名单不是强隔离边界。

### 第一阶段：本轮实际实现

- PRoot 仅映射 null、zero、random、urandom、tty、ptmx、pts 中存在的宿主设备；不再默认绑定整个 /dev。保留真实 /proc 及进程目录。仅在 stat/loadavg 无法读取时按环境在 rootfs 同级 proc-compat 生成兼容文件。btime 由 Android elapsedRealtime 推导，CPU/load 等字段为合成占位，不可用于资源监控。未迁入任何第三方补丁。Crest 保持原有合成 proc/dev 行为。
- 兼容探测缓存增加内核、ABI、页面大小维度，继续使用原有文件元数据和设备指纹，不引入第二套探测器。
- 安装标记按发行版与标签、合法摘要识别；同标签旧摘要仍算已安装。实际旧镜像信息通过 installedImage 返回，未实现升级事务或完整 UI。
- 新增 LinuxSystemBindingsTest：设备白名单、按需 proc overlay、符号链接目录拒绝、旧镜像识别。测试源码尚未运行。

### 上游依据与版本

- Horus MIT（Copyright 2026 0x1379）：https://github.com/scarif-labs/horus/tree/2537d3f535a95940d25c9d1ad383e03f24075dfd ，已阅读 ProotSessionLauncher 的设备映射、proc 读取检测、resolver 写入及 TerminalSessionService 默认网络回调，及 ProotSessionLauncherTest 中相应测试；本轮独立实现白名单及必要 proc 补偿，不逐字迁入源码。Horus PRoot patch 已查看涉及 tracee、syscall、seccomp、fake_id0、link2symlink、sysvipc、socket、exit_status 的文件范围，尚未逐项与当前版本比对，不作为已迁入补丁。
- Termux PRoot CLI： https://github.com/termux/proot/tree/c0b2d098469a64a88c0a7e240b1a1dc252988cdb ，检查 src/cli/cli.c 的绑定初始化。APK 实际基准仍是 scripts/build-proot-executor.sh 中固定 5.1.107.102、talloc 2.5.0、android-shmem 0.7，未替换预编译执行器。
- Android 官方： https://developer.android.com/reference/android/net/ConnectivityManager.NetworkCallback 、https://developer.android.com/reference/android/net/LinkProperties 、https://developer.android.com/guide/practices/page-sizes 、https://developer.android.com/about/versions/10/behavior-changes-10 。高 targetSdk 和 16KB 尚未完成专项验证。

### 剩余事项与验收

优先继续处理 DNS 所有权及默认网络变化、Guest /dev/shm 与 /tmp、fd 链接语义、身份与硬链接能力检测。DNS 不能把原有用户 resolver 当作应用托管，也不能直接用原子替换更新正在单文件 bind 的 inode。进一步比较 Termux PRoot 与 Horus 补丁并固定源码构建条件；Crest 合成系统文件与映射机制独立审查。然后处理独立前台运行服务、会话重连与恢复、安装维护事务和 UI。未执行任何编译、构建、打包、CI 或 Android 真机测试。

后续统一验收：Ubuntu 24.04、Debian 13、Alpine musl 分别覆盖 PRoot/Crest；验证 PTY 交互、Ctrl-C、/dev/fd、/proc/self/fd、ps/top、真实与合成 proc 区分、软件包硬链接、网络变化、进程退出与回收；记录设备 API、内核、页大小、执行器/loader、Rootfs 摘要。尤其确认 PRoot 5.1.107.102 单设备绑定与 overlay 在 Android 17 上的真实行为。


### DNS 网络变化与配置所有权

本轮替换独立 Linux 的 resolverOverride 单文件绑定。首次启动时仅为没有 resolver 和所有权记录的环境创建 Guest /etc/resolv.conf；后续仅当文件与 rootfs 外的最后写入记录完全相等才刷新。现有文件、被用户修改的文件、符号链接（包括失效的 systemd-resolved 链接）及不安全目录均保留并报告，不隐式接管。应用在当前进程中监听默认网络变化，IPv4/IPv6 数字地址从 LinkProperties 获取；无默认网络时清除应用托管配置中的旧 nameserver。手动 DNS 配置通过 LinuxEnvironmentManager.setDnsServers 按发行版持久化（null 恢复自动），dnsStates 提供真实状态；管理 UI 尚未接入。遇到严格 Android Private DNS 不向自动或手动配置注入原始 DNS 地址，保留诊断；完整遵循 Android DNS 策略需要后续系统 resolver 转发方案。IPv6 link-local 带 scope 地址当前不注入。不是强制网络隔离或 DNS 泄漏保护。

采用 Horus 对 Guest 普通文件原子替换的思路，而非单文件 bind；固定 Crest 1ccad611c9c5156e3cdefcb3e2a569a01672fe47（Apache-2.0）的 src/path/path.c 前缀绑定与 tests/m11_proc.sh、m12_shm.sh、m14_dev.sh、m20_sysvipc.sh 表明现有执行器已含 proc/dev/IPC 适配，不额外覆盖其原生机制。跨绑定符号链接未验证，因此不依赖该行为。正在运行的旧单文件 bind 会话需重开；新会话由 libc 按其缓存行为重读 Guest 路径，不保证每个程序立刻刷新。网络回调暂与当前应用进程同寿命，第三阶段需绑定独立运行服务。Guest 同 UID 的并发修改不存在强隔离保证；原子写入不等于对任意 Guest 修改的 CAS。新增 LinuxGuestDnsFilesTest 测试源码（未运行）。修正 proc-compat 路径校验避免 Android /data/user/0 和 /data/data 等合法宿主别名被拒绝。

尚未实现针对失效 systemd-resolved 链接的显式修复、完整 DNS 转发、网络验证状态及配置 UI；后续真机需覆盖 Wi-Fi/移动网络/VPN切换、离线恢复、IPv6、严格 Private DNS、用户手动 resolver 与旧会话迁移。

### PRoot system paths and filesystem capability
- Executor scratch is private and scoped to the installed environment under cache/lx. Guest tmp, run and shm paths are initialized only when absent; existing guest links are preserved. PRoot supplies fd/stdin/stdout/stderr links when missing. A shm directory does not establish IPC capability. Scratch cleanup must wait for all owning sessions; no live-session directory is deleted.
- The startup probe checks that changing a hard link changes its original, and records that result separately from basic shell compatibility. The cache exposes the latest matching capability; package-manager validation and UI wiring remain pending. No implicit link2symlink migration.
- Managed DNS replacements retain guest-readable permissions.
- Termux PRoot 5.1.107.102 ([source](https://github.com/termux/proot/tree/52d65a4dc140ca554d241a1438ddd4f6b00c9813)) already contains child-event recovery, syscall compatibility and directory-FD handling for link2symlink. Horus uses 5.1.107.92; its patches must be compared individually rather than imported wholesale. Crest already has optional fake-id/link2symlink and built-in proc/dev emulation; do not duplicate these.
- Static review and test sources only; build, tests, APK and device acceptance deferred.

### Terminal lifecycle: preserve unknown records
The existing Rust supervisor uses a per-execution lease and session-status-v1; a released lease with a running snapshot is reported LOST. Android previously pruned records even when the status query returned null. Cleanup now requires an explicit terminal state with matching identity; discovery and inspection reject symbolic-link record directories and status files. Missing supervisor/status is unknown, not proof of exit. Foreground notifications count non-exited terminal sessions and read actual wake-lock held state. Regression test sources added; not executed.

The current TermuxService/AntiGemService is in the application process and the Rust owned PTY launch passes that process's PID. The PTY relay treats input EOF as cancellation. Cross-process session ownership, detached output buffering/replay and authenticated IPC must therefore be designed together before moving process ownership to a separate Android service. Do not remove parent-death checks or treat session-status as a reconnect protocol. Existing Termux tmux restoration remains intact.
