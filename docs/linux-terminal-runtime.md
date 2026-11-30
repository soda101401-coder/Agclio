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

### 第一阶段续接：Guest 身份及硬链接能力边界

独立 PRoot 统一以 -0 提供 guest UID/GID 0（非 Android root），从普通 guest passwd 的 root 记录读取默认 HOME/SHELL，补齐 USER/LOGNAME、LANG=C.UTF-8、XDG 配置/数据/缓存路径；显式请求环境优先，不修改 passwd、group、home、profile，时区继续由 guest libc 的 /etc/localtime 或显式 TZ 决定。启动时设置 umask 022，login shell 可覆盖。XDG_RUNTIME_DIR 的会话所有权待生命周期阶段，不伪造。Crest 与旧 Termux 启动不变。

PRoot 接入原生 --sysvipc；其 src/extension/sysvipc/sysvipc.c INITIALIZATION/INHERIT_CHILD 为单 tracer tree 创建/共享 namespace，不等于跨独立会话共享。原有 /dev/shm、proc、fd 语义保持；未扩大 /dev 或 /sys 绑定，不以目录可读或合成文件宣称真实 IPC/资源状态。POSIX shm、memfd、ashmem、futex、Unix socket、inotify、O_TMPFILE/linkat、mountinfo、uptime、pts 和 /sys 的实际语义待设备验收。

LinuxCompatibility 继续使用已有缓存和普通/兼容模式探测。区分真实硬链接、隔离模拟硬链接、guest 身份、文件权限、flock、APT/dpkg 前置条件；增加链接写入/重命名/删除、子进程退出及覆盖重命名检查。工具缺失为未知，不自动安装。APT/dpkg 前置条件不代表可实际安装软件。未执行编译或测试。

硬链接模拟仅进入隔离探测：原生链接不可用时使用 --link2symlink + PROOT_L2S_DIR，在 rootfs 同级 hardlink-probes 下每次独立目录中验证，不映射共享工程或 workspace，不使用 Android cache；成功后仅尝试删除空目录，失败或残余数据保留。正式会话不自动启用模拟或迁移 rootfs；独立 Crest 和普通 PRoot 都拒绝已有非空/不安全 .l2s 元数据，而不是将其作为普通符号链接处理。旧 Termux 容器保持原逻辑。当前无跨执行器会话独占协议，不能保证已经运行的不同执行器之间的转换安全。

上游依据：Termux PRoot 固定 52d65a4dc140ca554d241a1438ddd4f6b00c9813 的 src/cli/proot.c、proot.h、src/extension/link2symlink/link2symlink.c（get_l2s_directory、open_l2s_directory、link/rename/unlink 回调、linkat from fd、statx）及 src/extension/sysvipc/sysvipc.c。PRoot-Distro 的 proot_distro/commands/login/proot_cmd.py、proot_distro/l2s.py 和 proot_distro/shm.py 使用 -i、link2symlink、sysvipc、容器独立 backing 和 shm。Horus 固定 2537d3f535a95940d25c9d1ad383e03f24075dfd 的 ProotSessionLauncher.kt 和测试采用 -0/-i、同路径 backing bind，记录 npm 并发 link/unlink/chmod 失败；其 O_TMPFILE fallback 依赖自身补丁，不能直接当作当前 5.1.107.102 支持。参考均未整段移植。

第二阶段阻塞：link2symlink 对整个 tracer tree 生效，当前普通启动必绑定共享工程；需在 src/extension/link2symlink/link2symlink.c 比对路径范围、跨绑定 rename/EXDEV、并发引用计数与锁、fd/linkat 和 O_TMPFILE，再决定真实启用条件及持久 .l2s 元数据迁移/跨执行器互斥。不能用 Kotlin 复制文件替代硬链接。未替换预编译执行器。需真机验证 Ubuntu 24.04 apt update/install/remove/reinstall、_apt 权限、dpkg maintainer scripts、跨进程 fcntl/flock、共享内存跨进程实际读写、IPC 与进程退出回收；测试源码未运行。本次只完成第一阶段可安全落地的子集，不能声明完整包管理可用。

#### 独立原生验收源码

新增 `core-runtime/src/test/resources/linux/guest-ipc-probe.c`，供获准的 Ubuntu 真机验收使用，不集成到日常启动，也不自动安装工具。测试分别执行 POSIX shm 跨进程按名重新打开及读写、System V shm fork 共享映射、memfd 共享映射、futex syscall、Unix pathname socket 实际通信、inotify 创建事件、O_TMPFILE 通过 /proc/self/fd 的 linkat 提交、fcntl 记录锁的进程间冲突。各项独立输出 available/unavailable；整体退出码仅说明测试流程，不能替代逐项判断。System V 跨独立 tracer、futex 跨进程等待唤醒、ashmem 以及 mountinfo/uptime/pts 和 /sys 仍须另外验收。未执行编译、测试或构建。源码不改变执行器或默认策略。

### 第二阶段 A：硬链接存储与作用域（源码候选，未启用）

本轮保留预编译 PRoot 5.1.107.102 和默认 Crest 启动，正常启动不会创建正式 backing，不自动启用模拟、不迁移、不回收。LinuxSystemBindings 增加 CLEAR/LEGACY/MANAGED/UNKNOWN 检查：同时识别 rootfs/.l2s 和 rootfs 同级 proot-hardlinks-v1/{format,backing}；format 为 agclio-proot-l2s-v1、canonical root 和 backing 的绝对路径，未知版本、缺目录、符号链接、旧路径或两种元数据并存均拒绝。即使登记的 backing 为空也保留所有权。记录与 backing 需随同 rootfs 备份，迁移必须显式修复绝对链接。未登记的任意自定义 PROOT_L2S_DIR、历史散落链或不受应用管理的 Rootfs 不能由此证明安全，需离线完整清查。隔离探测的 hardlink-probes 仍独立保留，不纳入正式 backing 或自动删除。LinuxCompatibility 区分 native、simulation limited、unavailable、unknown 和 incompatible metadata；scoped accepted 参数仅用于未来验收契约，当前不传 true。两条独立正式执行路径复用元数据门禁。

原生候选补丁 native/proot/patches/0001-scoped-link2symlink-candidate.patch 基于 Termux 52d65a4dc140ca554d241a1438ddd4f6b00c9813 的真实文件生成，仅为源码交付，不进入现有预编译打包脚本。通过 AGCLIO_L2S_ROOT opt-in，依赖已经转换的宿主路径及 get_binding(GUEST/HOST) 判定、拒绝 rootfs/外部绑定及不同外部绑定之间的 link/rename，外部同一绑定保持原生操作；限定 backing 识别及 stat/statx 计数范围，禁止 scoped 模式使用 upstream proc-fd copy fallback（会先 unlink 目标），对 AT_EMPTY_PATH 返回 EOPNOTSUPP，真实 fd/linkat 及 O_TMPFILE 支持待专项验证。原生候选在打开 pinned backing dirfd 后以 .gc.lock POSIX shared lock 与未来回收器协调，以不同 .writer.lock 的独占锁拒绝第二个候选 tracer，失败不继续。该候选要求 launcher 校验 canonical root/store 及所有 bind 源不交叠、在环境租约持有时创建 version record，使用固定 backing 及同路径映射；本轮未接入正式 launcher、未创建正式存储，也未确认当前二进制支持 opt-in。候选不是强隔离边界。

静态研究依据：
- Termux PRoot 固定源码 src/extension/link2symlink/link2symlink.c 已有 dirfd+O_NOFOLLOW、独占 symlink 占位、失败后引用计数处理、rename/unlink exit 校验、fd cache/statx；其 count 仍通过 rename data + unlink/recreate intermediate 更新，读写窗口及回滚未完整解决，且 get_binding(HOST) 对 rootfs 内路径有特殊跳过规则，不能仅凭 guest 前缀过滤。
- Horus 2537d3f535a95940d25c9d1ad383e03f24075dfd native/patches/proot-android.patch:476-581 及 native/tests/hardlink_storage_lock_test.c：fcntl shared/exclusive GC 互斥，非修改事务锁；新 Termux 已含其中 errno 和 dangling-link 修复，本轮不重复移植。回收器具体 Android 实现未定位，不引入自动回收。
- PRoot-Distro f8abdd9957f80586fb184fdd7d558950b8e641db proot_distro/locking.py、l2s.py：容器全生命周期 flock 与镜像迁移处理；与 POSIX fcntl 锁不是同一命名空间。
- oonid/pr ddaeafd51e010616c32d23ea09d4bc0d1f5ca54e docs/plans/link2symlink-store.md 对占位、回滚和 exit 后计数进行审计，较新 Termux 已有部分改进，不直接覆盖。
- dsh-mobile-runtime e5112e158954aea64ee542823bff1876f34abbd3 scripts/build-proot-android.sh 具有固定源码、NDK、依赖及 ELF 检查的独立构建路线，尚未接入本项目。Crest 1ccad611c9c5156e3cdefcb3e2a569a01672fe47 include/cng/l2s.h、src/monitor/l2s.c 的 pr_chain/pr_find_data 能读取并维护部分 PRoot 两级链；其新组是 inode+marker 格式，PRoot 不读，Crest 还只接受四位计数而 Termux 支持九位；其 flock 不与 PRoot fcntl 互通。因此不能认为双向兼容或允许活跃切换。

未完成条件：同一 tracer 的多个 tracee 在 enter/exit 之间仍可能交叉，独占 writer 锁仅排斥其他候选 tracer，不解决内部竞争。需设计非阻塞、事件循环安全的操作调度或事务协议，防止阻塞 tracer 等待自身 tracee；需要 atomic intermediate replacement、失败回滚、崩溃恢复及引用关系核查。候选未证明绑定别名、目录 FD、符号链接竞态、fake-id 权限覆盖、getdents 隐藏及 statx 全语义；也没有贯穿现有 Rust owned PTY/stdio 的跨进程环境生命周期租约，旧 tracer/Crest 不参与候选锁。正式接入必须先补齐这些条件，再以真机验证 native/shared bind 保持原语义、raw linkat/renameat errno、dpkg 安装、异常中断后重开与 backup/restore。新增 guest-hardlink-probe.sh 供隔离设备验收，检查共享写入、失败保留、rename 覆盖、多子进程及 tar 解包；未执行。当前只完成第二阶段 A 的源码候选及现有路径防护，不声明包管理或硬链接模拟已正式可用。

候选 CLI 同时修改 src/cli/proot.c 的 handle_option_link2symlink：只有 AGCLIO_L2S_ROOT 显式存在时，扩展初始化失败才返回错误并拒绝继续；旧模式保持上游行为。否则 GC/writer 锁申请失败会被原生 CLI 降级为 warning，无法形成可靠契约。补充 guest-hardlink-boundary.c，用 raw dirfd-relative linkat/renameat 检验 EXDEV、stat/statx 的 inode/nlink、共享内容及宿主绑定内原生 link 行为，必须另行用 Android 宿主 lstat 核查，不能只依靠 PRoot 返回值。异常中断后的完整链一致性及多 tracer 生命周期测试尚未实现；禁止将候选视为已完成的生产补丁。

### 第二阶段 B：原生 syscall 覆盖审计及候选补丁（未启用）

固定 Termux PRoot 5.1.107.102 源码 52d65a4dc140ca554d241a1438ddd4f6b00c9813；实际 APK 仍使用 scripts/build-proot-executor.sh 的固定 deb、loader、talloc 2.5.0、libandroid-shmem 0.7。Termux Packages packages/proot/build.sh 当前同版本，PROOT_WITH_LIBANDROID_SHMEM=true；目录只含 build.sh 和 termux-chroot，无额外源码 patch。Horus 固定 2537d3f535a95940d25c9d1ad383e03f24075dfd 的 native/patches/proot-android.patch、native/tests（exit、socket、GC 锁）及 scripts/native/build-proot-runtime.sh 基于较老 5.1.107.92。PR 固定 ddaeafd51e010616c32d23ea09d4bc0d1f5ca54e docs/plans/proot-syscall-handling.md 及实际 src/proot/src/tracee/seccomp.c、src/proot/src/syscall/enter.c 的 faccessat2/renameat2/clone3 和 NOFOLLOW 路径；DSH 固定 e5112e158954aea64ee542823bff1876f34abbd3 scripts/build-proot-android.sh。候选独立于 0001，不应用到预编译打包，也不启用任何新环境变量。未修改 Android/Rust、Agent 或正常启动探测。

| 范围 | 固定上游实际源码覆盖 | 本轮处理 / 仍需验收 |
| --- | --- | --- |
| fork/vfork/clone/clone3、CLONE_VM | tracee.c:new_child/resolve_pending_child/adopt_held_children；按 syscall exit 真 PID 或 vfork 的 Tgid/PPid+stack 匹配，不按 PID 顺序猜测；enter.c:force_fork_sysexit、attach_child 共享 heap/fs；seccomp.c:fork→clone(SIGCHLD) | 不移植 Horus /proc 扫描任意线程策略；上游 issue https://github.com/termux/proot/issues/397 对应旧 .94；当前源码已覆盖恢复路径，设备实测仍未做 |
| 非 leader exec / 已退出或复用 TID | get_execve_tracee 保留 leader vpid，37f5cef73、ef54aad14、83c31d2d4、b27d81a68 | 不重复移植；GETEVENTMSG 对 exec 也缺失的设备仍需验证 |
| 主 Guest 退出码 | event.c:last_exit_status 被后退出子进程覆盖，signal 分支不记录退出码 | 0002：只记录 initial vpid=1，signal=128+signal，无主状态返回 EXIT_FAILURE；保留事件循环和现有监管。主 Guest 正常/信号/非 leader exec/晚退出 helper 验收 |
| faccessat2、renameat2 | enter.c 转换路径但 faccessat2 一律 REGULAR；seccomp.c 无这两个新 syscall 降级，默认 ENOSYS；已存在 access→faccessat、rename→renameat | 0003：NOFOLLOW 路径转换，SIGSYS 仅 flags==0 等效降级，其他 ENOSYS；不截获正常 kernel ENOSYS，不去掉 NOREPLACE/EXCHANGE/EACCESS/EMPTY_PATH |
| fchmodat、chmod/chown | chmod→fchmodat、chown→fchownat；fake_id0 非 USERLAND 权限错误对 fake-root 可被强制成功，但无持久 mode 元数据 | 0006：仅显式 AGCLIO_STRICT_CHMOD 的非 USERLAND chmod 家族保留真实 EPERM/EACCES；不采用 Horus blanket EACCES/success 或 SIGSYS chmod/access no-op；chown 虚拟身份/ownership 持久性仍待审计，未声称 _apt 沙箱等同真实权限 |
| chdir/fchdir/getcwd | enter.c 已模拟 cwd，exit.c 返回 cwd，检查目录及权限；重复绑定别名有上游明确限制 | 不移植 Horus SIGSYS 成功分支；测试缺失目录、非目录、dirfd 和 cwd 保持 |
| UID/GID、setfsuid/setfsgid | fake_id0 enter 将 ID 修改 PR_void，exit 的 SETXID/SETREXID/SETRESXID/SETFSXID 模拟状态及权限 | 不把 setuid/gid/seccomp 一律置成功；保留 -0，不扩大宿主权限；验证普通用户降权/不能恢复 root 和文件属主实际语义 |
| O_TMPFILE / linkat | 原生 open/openat，openat2 上游转 openat；l2s 旧 proc-fd fallback 是复制，非真实 inode 提交 | 0004：仅 AGCLIO_NO_LINKABLE_TMPFILE 存在且 O_TMPFILE 未带 O_EXCL 时，在成功路径转换后返回 EOPNOTSUPP；不隐藏 /proc/self/fd，不影响匿名不可链接文件。openat2 走同一 openat 分支；上游丢弃 resolve flags 属独立未解问题。候选不改变 0001 |
| Unix socket | socket.c 现有长路径临时映射、345dbd4a5 退出清理、sendto/sendmsg/sendmmsg、abstract 地址跳过；push 返回 1 而调用者总传 sizeof sockaddr_un | 0005：统一 push 返回准确 host addrlen，更新 bind/connect、旧 socketcall、datagram 调用链，保留无 NUL 的 108 字节合法路径。长路径别名仅 tracer tree，短 buffer 的 getsockname/getpeername 反向转换、独立 tracer、temp path 过长仍待验证 |
| SysV/POSIX shm | sysvipc.c INITIALIZATION/INHERIT_CHILD 独立 namespace + 线程共享 process；有 libandroid-shmem 时默认 shm_use_libandroid=true，PROOT_DONT_SHARE_LIBANDROID_SHMEM 禁止共享。libandroid-shmem v0.7 shm.h/exports.txt/shmem.c 使用 ashv_key 文件及 ashmem；README 明确创建者死亡时销毁，非标准 SysV 生命周期 | 纠正第一阶段“仅单 tracer namespace”的简化表述：共享库模式可能跨 tracer 共享 SHM，消息/信号量仍各 namespace；实际 packaged .so 的临时路径、IPC_RMID、跨 tracer 和进程死亡行为未验证；不改默认 env，不自动扩大 /dev。POSIX shm 的文件映射与 SysV 独立 |
| memfd/ashmem/mmap/mprotect | 可选 ashmem_memfd 扩展探测真实 syscall，按需转换 /dev/ashmem；当前普通启动未传 --ashmem-memfd；sysvipc_shm.c 的 WITH_LIBANDROID_SHMEM 使用 sys/shm.h，Termux 头宏已重定向 libandroid_* | 0007：增加明确声明头、reap probe helper、未知探测保留 native、拒绝不能用 ashmem 实现的 flags、修复 ftruncate 及 INHERIT_CHILD fallthrough，保留实际失败。独立候选构建须确认使用正确 v0.7 sys/shm.h，不重复 Horus 的低 API 声明补丁。真实 ashmem、seals、不同页大小、memfd fallback 未验收 |

O_TMPFILE 调查：Linux open/linkat 手册 https://www.man7.org/linux/man-pages/man2/openat.2.html 明确匿名文件可通过 AT_EMPTY_PATH 或 proc fd 链接，O_EXCL 排除提交；systemd https://github.com/systemd/systemd/blob/main/src/basic/tmpfile-util.c 提供命名临时文件 fallback，Horus 旧版以 PROOT_NO_O_TMPFILE 隐藏 proc fd access 会影响非临时文件调用，不采用。Ubuntu 24.04 同系列上游 APT 2.7.14 的 https://github.com/Debian/apt/blob/2.7.14/apt-pkg/contrib/fileutl.cc 中 GetTempFile 用 O_TMPFILE|O_EXCL（不提交匿名文件）并在失败时 mkstemp/mkstemps，Atomic FileFd 用 mkstemp 后 rename；dpkg 1.22.6 的 https://github.com/guillemj/dpkg/blob/1.22.6/src/main/archives.c 以 .dpkg-new 暂存再 rename；Alpine apk-tools v3.0.0 的 https://github.com/alpinelinux/apk-tools/blob/v3.0.0/src/database.c 含 .apk-new 保留分支。已确认这些源码路径不要求伪造匿名提交；未核实实际镜像内所有包版本、APK 全部解包调用、维护脚本或 Debian 13/Alpine 3.23 完整依赖，不能视为完整包管理器兼容。

新增 guest-process-probe.c（pthread 并发 fork、vfork、CLONE_VM、clone3/ENOSYS fallback、独立 exit31/thread-exec/signal/helper-exit 模式；分别从外部记录 tracer 31/143/23）；guest-filesystem-probe.c（真实 mode、ENOENT、raw faccessat2/renameat2 flags、cwd、fake-root 降权，可传实际 _apt UID/GID）。扩展 guest-ipc-probe.c：SysV 子进程重新 attach 与 IPC_RMID 最后 detach 后检查、跨进程 futex 实际 wake、mprotect、Unix 精确地址长度和 abstract datagram、O_TMPFILE 提交后的 inode 与双向可见写入、命名文件原子提交。全部是独立验收源码，不自动安装或运行；需分别运行稳定版和逐个候选、普通及 PROOT_NO_SECCOMP 模式、Ubuntu 24.04 glibc/Debian 13/Alpine musl，记录原始 errno 和 host 文件副作用。不同 tracer keyed SHM、真实 ashmem、socket 短 buffer/长 host/跨 tracer、Python/Node/Rust/Go/编译工具链、APT/dpkg/apk 安装及 Android 异常退出仍须真机；并发硬链接事务、GC 与环境生命周期租约仍属于第二阶段 A 未完成条件，0001 保持不变。本轮不构建、不测试、不换二进制、不进入 C。

补充独立 IPC 验收：memfd sealing（不接受不能实际限制文件增长的 ashmem 替身）、较长 guest socket 路径、O_TMPFILE 通过 proc-fd 和 AT_EMPTY_PATH 分别测试，先以已有目标验证 EEXIST 及原数据保持，再验证正常提交后的 inode 与共享写入。O_TMPFILE 被候选有条件拒绝时，报告相应 unavailable，而 named-temp-commit 应通过。AT_EMPTY_PATH 权限失败本身不视为模拟成功。仍未完成 keyed SHM 跨 tracer 协调、短 buffer socket 回读、完整 guest UID/GID ownership 及真实包安装。


### 第二阶段 C：原生源码构建契约（仅源码，未运行）

正式构建仍调用 scripts/build-proot-executor.sh 的单绝对路径参数，固定 Termux deb、JNI 四文件及 assets/proot/packages.tsv/SHA256SUMS 保持原样；Gradle、CI、Android 启动器和 Crest 默认不改。源码入口为 --source（scripts/build-proot-source.py），必须指定 profile、NDK 和仓库外全新输出路径，禁止覆盖 app/build/proot；失败无 deb 回退。native/proot/source-lock.json 固定 PRoot commit、talloc 2.5.0、libandroid-shmem v0.7、SHA-256、NDK r28c、ARM64、七候选的顺序、互斥、运行启用条件及验收状态。DSH e5112e158954aea64ee542823bff1876f34abbd3 的 versions.env 给出固定 commit tar.gz 摘要及 talloc 摘要；Termux packages/libtalloc、libandroid-shmem build.sh 提供一致的 talloc 摘要及 shmem archive 摘要；PRoot tag 已核对指向 52d65a4dc140ca554d241a1438ddd4f6b00c9813。未实际下载或核验上游 tarball 字节，构建时强制验证，摘要失配即终止。

实际 app minSdk=37，固定 r28c 采用显式较低 native API 35（检查 clang wrapper 存在），不改 Gradle 或 targetSdk。API 37 的 NDK sysroot 不能假定存在；API 35 native floor 可服务 API 37 宿主，仍须设备验收，两个 API 分别写入 provenance。只支持 Linux x86_64 构建宿主、Android ARM64。Android 官方 https://developer.android.com/guide/practices/page-sizes 说明 16KB ELF 对齐及打包要求；候选显式 max-page-size=16384，不以 NDK 版本代替产物验证。

依赖处理：采用 DSH 同版 talloc waf cross-answers + 两对象编译方式，但动态链接并设置最终 SONAME；Horus 固定 2537d3f535a95940d25c9d1ad383e03f24075dfd 的脚本提供 NDK/独立 loader/前缀映射参考，不引入旧完整补丁、静态库或其包名。libandroid-shmem v0.7 的 shm.h 必须放在 include/sys/shm.h，使 libandroid_* 宏与 exports.txt 一致；-include fcntl.h 补 stock NDK 头，链接 liblog/libandroid。上游 shmem.c 的 _PATH_TMP 字符串拼接不适配实际 app ID 变体 ai.antigcn/ai.antidev/ai.antexec。构建时对已验证的临时源码副本做窄范围适配：键文件使用现有 host PROOT_TMP_DIR，长度/缺失检查，非 EEXIST 的 symlink 失败返回真实 errno；helper 的 execl 继承该变量。该适配对所有源码 profile 生效并保留实际修改源码及摘要，不是第八个 PRoot 候选补丁，不声称与 Termux 原始 shmem 行为完全等同。现有 Kotlin scratch 按环境区分，跨 tracer 同环境与异环境行为、清理、权限和原有 libandroid-shmem keyed IPC 竞态仍待验证。

源码产物沿用 libagclio_proot.so、libagclio_proot_loader.so、libagclio_proot_talloc.so、libagclio_proot_shmem.so，使用同名 SONAME/DT_NEEDED，不依赖 patchelf 或固定社区私有路径。上游 GNUmakefile 的 PROOT_UNBUNDLE_LOADER 设不存在的占位目录，由 PROOT_LOADER 选择真实 64-bit loader；关闭 32-bit loader。编译时只为 ashmem_memfd.c 加 string.h，避免将 C 头传给汇编。保留许可证及源归档、补丁、实际 shmem 适配源码、构建器、锁与 verifier 供后续源码履约；PRoot GPL-2.0-or-later、talloc LGPL-3.0-or-later（Termux 包标注 GPL-3.0；须核查 release 内实际许可证和组合分发义务）、shmem BSD-3-Clause。此阶段不发布；许可证完整性、对应源码/修改和 LGPL 动态替换条件须在发布前检查，不能以动态链接自动断言合规。

profiles: upstream 不含七候选（仍含 shmem 构建适配）、selected 指定 ID、combined 0002–0007、hardlink 0001 独立。每个补丁按 SHA-256 验证，git apply --check 及 apply 失败即终止；0001 与其他候选互斥为本轮保守选择，不允许生产启用。源码输出使用独立临时目录及成功后发布目录，保留 SOURCE_DATE_EPOCH、固定版本、路径映射、build-id none、编译器/链接器版本、构建配置及四文件哈希；没有可归因于本轮的二进制。host make/git/Python 版本记录但未固定，未完成双构建比较，不能声明字节级可复现。

native/runtime-core/verify_elf.py 保留旧 PIE CLI，增加 proot/loader/shared 角色的 ELF64 AArch64、PT_LOAD、entry、interpreter、动态依赖、SONAME、RPATH/RUNPATH、应用私有路径和可选 APK 实际字节及压缩方式校验；loader 为无解释器/动态依赖的 freestanding ELF，不要求与 PIE 相同类型。新增合成 ELF 测试源码，未运行。16KB host ELF 不保证 Guest loader/ELF/运行时页大小正确。

native/proot/acceptance.md 记录手工矩阵、五个验收源码、结果 JSON、真实 errno/外部退出码/host 副作用及资源回收。候选 provenance origin/profile/patch hashes 与 acceptance=not-run 分离；未改变现有 LinuxEnvironmentManager 文件发现和正式 launch，未建立信任或自动选择候选。后续须用可信清单绑定完整四文件哈希与实际验收记录，不能仅检查版本名或环境变量。0001 仍需解决同 tracer 并发、元数据事务、异常恢复、跨执行器生命周期租约；第二阶段 B 原生语义与包管理器实际验收仍未完成。本轮只交付源码构建准备，不执行构建、编译、测试、打包、发布或 CI，不进入第三阶段。

源码构建完成前通过 scripts/verify-proot-bundle.py 的独立静态一致性校验，核对四个 ELF、source-lock、profile、实际源归档/补丁、构建材料及许可证摘要；可另带 APK 检查实际内容。其输出 consistent-not-accepted，不构成构建信任或验收授权。保留配置后的 cross-answers、构建 make fragment 及独立校验器源码。默认 deb 路径继续以 packages.tsv/SHA256SUMS 区分来源，不伪造 source provenance。


### 第三阶段 A：独立执行器选择与能力契约（源码，未验收）

DEFAULT 严格 Crest、KERNEL_EXEC 严格 APK PRoot；新增 LinuxExecutorPreference AUTO/CREST/PROOT、LinuxExecutorRequirements（只读映射、真实硬链接、指定共享工具、SDK）及 RuntimeEnvironments 独立 overload，不修改全局偏好或 Agent 业务。LinuxExecutorAvailability 分离 rootfs/image/libc、两种 APK 文件集合、Rust supervisor、设备 ABI/API/kernel/page size、硬链接元数据及原生产物路径/大小/mtime；supported 表示任一执行器已打包且满足宿主静态条件，canExecute(policy) 仍按旧严格策略，均不等于探测成功。旧 Termux PRoot-Distro 单独检查 Termux 的 proot/proot-distro，不依赖 APK PRoot；终端旧入口保持。Rootfs 安装状态不受执行器缺失影响。设置页仅修正只有 PRoot 可用时的打开策略及标识，两者都有仍选 Crest，不新增大规模 UI。

AUTO 仅按 Crest 优先、PRoot 次选执行固定预检，不接触用户 argv；显式策略无跨执行器回退。Crest 复用 seccomp 和 file-backed/normal shell 探测，记录实际 mode，正式计划直接使用选定模式；PRoot 复用普通/PROOT_NO_SECCOMP filesystemProbe 和隔离硬链接探测，要求完成标记加退出成功，避免旧 PRoot 子进程退出覆盖造成假成功。选择结果含各次尝试、原因与失败类别。RuntimeEnvironment 固定已选执行器及组件快照，后续每次 launchPlan 重新核查选定执行器的缓存身份而不跨执行器重选。用户命令仍只交给现有 Rust supervisor 一次，非零退出不参与选择。超时须确认 supervisor 退出及输出关闭，否则拒绝回退。全部非 CLEAR 元数据拒绝预检与启动，逐次复查；不启用 scoped link2symlink、不迁移、不声称已具备跨执行器生命周期租约，AUTO 不是活跃会话切换。真实硬链接要求只接受已探测 native。Crest 的 native hardlink 未验证，不能作为保证。

共享组件按实际执行器映射到原 DEFAULT/KERNEL_EXEC 契约，复用 SharedTools/ManagedCliProjection/SharedCliReuse；Crest 只读 mount 与 PRoot 私有投影不能混用，musl 不注入 glibc；新增入口 ELF ABI/libc 检查，脚本仍允许，传递依赖待验收。选择阶段先检查明确要求的共享工具/SDK 清单（只读库存，不投影）；缺失或不兼容时给出 COMPONENT_MAPPING，再在绑定及 launchPlan 核查真实投影。SDK 数据组件用 sharedSdk 要求，不以通用工具路径判断；SDK 不可降级为可写映射；Node 必需时探测失败拒绝，其他工具存在并通过入口检查不代表已验证运行。无重新下载或安装业务改动。组件投影失败不重新选择执行器，防止使用另一条路径重复修改。已有 Bridge 明确要求 Crest。

缓存增加 rootfs image/shell/env、常见 glibc/musl loader/libc 文件身份、路径/设备/inode/ctime、PRoot loader 与两共享库、supervisor 身份，沿用设备指纹/kernel/ABI/page size；Node 结果区分选定 mode，失败不缓存成功；预检并行排空输出、限制保留量及等待时间。诊断内含原生产物文件身份及 PRoot 已探测 hardlinks/identity/permissions/fileLocks/packagePrerequisites（Crest 未探测的能力保持未知），非加密来源认证；失败实际输出/退出记录在预检日志，结构化结果仍可能为概要。guest 绝对符号链接按 Rootfs 语义解析，检查 /bin/sh、/usr/bin/env 真实 ELF ABI/libc 和 PT_INTERP 对应 guest loader；静态入口允许，不宣称完整依赖验证。缓存改为实际 guest 目标文件身份，避免绝对链接指向 Android 宿主。分离执行器 host preflight（Crest --probe 实际 RET_ERRNO 行、固定 Termux PRoot -V 版本命令）和 Rootfs 预检，记录 HOST_PROBE_FAILED、EXECUTOR_INCOMPATIBLE、ROOTFS_INCOMPATIBLE、hostReady；Rootfs 静态不兼容停止跨执行器回退。Crest 两种映射模式各自经原 Rust supervisor 运行固定 marker 命令，不再在 shell 内部 timeout 后直接启动第二模式；结构化失败保留两模式退出及超时摘要，完成 marker 必须伴随成功退出。监管启动交接失败或中断无法确认清理时拒绝继续。LinuxRootfsIdentityTest 补充绝对/相对链接、循环、宿主路径、静态不兼容与 marker 测试源码。仍未验证缓存失效边界、包更新原子性、Android 16KB 实机加载及并发生命周期。未依据源码候选存在宣称功能，未修改 PRoot 补丁/锁/源码构建脚本。

社区核查：DSHAndroid 18eaee90616808455abb225a8ae8ce5ab37c7f40 RuntimeLauncher.java / RootfsReadiness.java 分离启动与 rootfs readiness；Crest 1ccad611c9c5156e3cdefcb3e2a569a01672fe47 和 fake-chroot-ng 869c42b705e889a487a9503e219fedfab71f4d88 src/probe.c 均以实际 RET_ERRNO filter 功能测试判断 seccomp；PRoot-Distro f8abdd9957f80586fb184fdd7d558950b8e641db proot_distro/commands/login/proot_cmd.py 保持容器启动配置，locking.py 生命周期设计参考第二阶段；Horus 2537d3f535a95940d25c9d1ad383e03f24075dfd ProotGuestProber.kt / ProotRuntimeLocator.kt 使用明确 loader、兼容模式、输出读取、有界探测及文件清单。不引入第三种执行器或新 Rust 监管。

LinuxExecutorSelectionTest 源码覆盖四种可用性组合、严格旧策略、预检失败/回退、cleanup uncertain、元数据门禁、缺失 rootfs/supervisor、能力及映射拒绝、文件身份变化和旧 Termux 命令。用户非零退出用纯选择器边界测试，真实监管执行次数仍须设备集成验证。后续优先 Ubuntu + PRoot，同时比较 Crest 两种模式，真实启动、设备缓存失效、组件依赖/投影、并发和异常回收；未建立跨进程租约，禁止共享数据迁移及 scoped 模拟。未运行构建、编译、测试、APK、发布或 CI。

### Agent tool execution diagnostics (native upstream contracts)

`RuntimeToolCompatibility.inspect(runtime, workingDirectory)` is an explicit offline check through the existing selected runtime's `executeArgv` and supervised stdio path. It checks physical cwd, shell/pipeline/exit status, temporary atomic replacement, actual ripgrep invocation, disposable Git worktree, and Python/Node child stdio JSON round trips. Missing tools are distinct from failures and incomplete probes. No package installation, network request, model turn, persistent configuration change or workspace write; Git uses an isolated temporary repository. The stdio fixture is a transport check, not an actual MCP initialization or Agent execution. No automatic launch gating or executor fallback. The current runtime command collector remains the owner of cancellation.

Official integration boundaries:
- Codex: [App Server command/exec protocol](https://github.com/openai/codex/blob/main/codex-rs/app-server-protocol/src/protocol/v2/command_exec.rs), [server implementation](https://github.com/openai/codex/blob/main/codex-rs/app-server/src/command_exec.rs). Native command/exec can test the real execution backend without a model turn, using the supported protocol and configured permissions. Do not select externalSandbox without real external isolation. App Server execution, streaming/cancel and sandbox denial tests are still separate pending acceptance.
- AGY: [official CLI settings](https://antigravity.google/docs/cli-settings) define request-review fallback on unsupported sandbox; use native reported state, not a fabricated successful namespace or custom run_command.
- Claude Code: [official troubleshooting](https://code.claude.com/docs/en/troubleshooting) supports external ripgrep via USE_BUILTIN_RIPGREP=0 when needed; preserve native settings, sandbox and hooks. Actual CLI Bash/hook acceptance remains pending.
- OpenCode: [native tools](https://opencode.ai/docs/tools) and [permissions](https://opencode.ai/docs/permissions/) remain the execution owners. Check the complete installed bundle and actual shell lifecycle separately.
- Termux PRoot [upstream comparison](https://github.com/termux/proot/compare/52d65a4dc140ca554d241a1438ddd4f6b00c9813...c0b2d098469a64a88c0a7e240b1a1dc252988cdb): FD mount, second pivot_root, long sockets, link2symlink fixes and signal status must be evaluated against the source candidate patches. Do not switch packaged executor or apply old patches mechanically. Bubblewrap/unshare presence is not proof of kernel isolation; the diagnostic intentionally reports isolation UNKNOWN.

This source delivery adds an explicit callable diagnostic and parser tests; no UI invocation, build, execution on Android or provider-native acceptance is claimed.

The independent Linux settings now expose the offline diagnostics for each installed distro and available explicit Crest/PRoot policy. This runs only on user request and does not change the selected Agent runtime. Added Bun child-stdio and separate Shell stdout/stderr/exit verification. npm/npx/pnpm are presence-only to avoid Corepack/package downloads; bwrap/unshare remain presence-only. AGY native settings explain the official v1.4.4+ request-review fallback (https://antigravity.google/docs/cli-settings) without rewriting settings. No real MCP server, sandbox isolation, actual Agent tool turn or Android execution has been verified. Claude's official external-ripgrep setting remains a user configuration option (https://code.claude.com/docs/en/troubleshooting); OpenCode uses its native shell/PTY APIs (https://opencode.ai/docs/api); neither is replaced by this probe.

The explicit diagnostic also invokes user-namespace and Bubblewrap helpers separately. `bwrap-launch` checks a fixed read-only shell fixture; `bwrap-readonly` attempts to write only to a disposable owned canary, confirms it was denied and the outside content did not change, or reports skipped when launch fails. These are behavioral compatibility checks, not proof of a security boundary or authorization to enable any Agent sandbox. `socat` is checked for presence (Claude dependency). No default sandbox or user permission changes.

The `mcp-legacy-stdio` diagnostic runs a disposable Python subprocess fixture implementing the [2025-11-25 lifecycle](https://modelcontextprotocol.io/specification/2025-11-25/basic/lifecycle): initialize, initialized, tools/list, tools/call, correlated response IDs, EOF shutdown and bounded child reaping. It is a protocol transport fixture, not a production MCP client or a test of the user's configured servers. No package install or external network. The [2026-07-28 stdio specification](https://modelcontextprotocol.io/specification/2026-07-28/basic/transports/stdio) changes discovery and metadata; modern MCP negotiation remains with the Agent's official client and is not claimed by this legacy probe.

OpenCode native PTY diagnostics: `OpenCodeBridgeClient.inspectNativePty()` uses the already-running generation and the official [PTY schema](https://github.com/anomalyco/opencode/blob/dev/packages/schema/src/pty.ts) and [HTTP routes](https://github.com/anomalyco/opencode/blob/dev/packages/protocol/src/groups/pty.ts). The fixed /bin/sh fixture checks terminal descriptors, a pipeline and exit 23. Poll native get, then remove only the exact owned ID; unconfirmed creation/removal is never replayed. This is explicit PTY execution evidence, not session shell/tool approval, streaming WebSocket acceptance, or proof of reaping all descendant processes. No UI call site yet.

OpenCode interactive PTY probe uses the upstream [PTY transport regression](https://github.com/anomalyco/opencode/blob/dev/packages/server/test/pty-transport.test.ts) and [wire protocol](https://github.com/anomalyco/opencode/blob/dev/packages/core/src/pty/protocol.ts): single-use location-scoped ticket, direct private loopback socket on the pinned generation, NUL-prefixed cursor, text and binary input, output, resize and clean close. The ordinary HTTP relay remains unchanged (it strips Upgrade by design); credentials are not copied to the socket. The command is bounded by guest timeout and client deadlines. No general terminal UI, reconnect/replay acceptance, or device execution is claimed.

Claude's advanced settings now expose the official [external ripgrep option](https://code.claude.com/docs/en/troubleshooting) through the existing settings.json path. The switch changes only env.USE_BUILTIN_RIPGREP on explicit user request; does not install dependencies, infer a failure, or alter permissions. Unsaved editor content and unsupported native values disable the switch. Verify the actual CLI path with claude doctor. This remains the existing Claude configuration bridge; no new execution service or actual Bash tool turn was tested.

### 第四阶段：独立 Linux 网络与 DNS（源码，未验收）

Android 默认网络观察由 applicationContext 持有，沿用 ACCESS_NETWORK_STATE/INTERNET。LinuxNetworkSnapshot 区分存在、VALIDATED、blocked、transport(Wi-Fi/Cellular/VPN/Ethernet)、Private DNS OFF/opportunistic/strict、接口名、地址族、NAT64 prefix 和被排除 DNS 地址数。一次初始快照在回调外获取，注册后只接收有序 onAvailable/onCapabilitiesChanged/onLinkPropertiesChanged/onBlockedStatusChanged/onLost；非当前 Network 的事件丢弃，新的 Network 先清空旧 DNS 和策略，磁盘更新队列读取最新状态而非捕获旧快照。未知/离线/blocked/active Private DNS/VPN 时不注入直接 nameserver，包括手动配置；不退回公共 DNS。监听失败保留诊断，不自动放开策略。MANUAL 设置保持，待普通网络恢复后重新应用；Guest 自主管理不自动改文件。系统 VALIDATED 不是 Guest HTTPS 证明。IPv6 全局地址保留，scope/link-local/unspecified/multicast 不注入；记录 NAT64 prefix 但不合成 DNS64 或改接口。系统 resolver 可能进行 DNS64，Guest direct DNS 不保证同样行为。网络切换原子更新文件并不强制其他进程重新解析。

LinuxGuestDnsFiles 继续使用 exact last-written receipt，新增 explicit takeover、Guest 模式及 restore。自动只接管缺失文件或已经证明的自有配置；原有普通文件和所有链接正常启动不改。通过 LinuxRootfsIdentity.resolve 只读识别断链/systemd stub，接管替换链接本身，保存原始 bytes/mode 或 symlink target 到环境目录；不跟随绝对链接写入 Android。已有旧版自有文件没有历史备份时不伪造原始数据。Guest 模式保留 receipt 作为恢复依据但暂停写入；restore 首先持久化 Guest 模式，避免自动重新接管缺失的原始文件。每次更新写 pending before/after，再变更 resolver 和 receipt；发现已完成的 exact after 可补记 receipt，exact before 则撤销 pending；不匹配保留修改及 journal，拒绝自动覆盖。first absent CREATE_NEW 防止覆盖竞争创建，现有文件使用 atomic move；force 文件内容，不声称断电时目录元数据事务完全持久或与同 UID Guest 并发无竞态。若已有原始备份且 Guest 又修改当前文件，二次接管拒绝，防止丢失新数据；不匹配的 pending 需人工核对，不自动删除。备份不包含扩展属性、ACL、owner/timestamps；同一 UID Guest 可以改变 app 文件，本功能不是隔离边界。

官方依据：ConnectivityManager.NetworkCallback https://developer.android.com/reference/android/net/ConnectivityManager.NetworkCallback （有序参数，禁止 callback 内同步 getter）；ConnectivityManager https://developer.android.com/reference/android/net/ConnectivityManager；LinkProperties https://developer.android.com/reference/android/net/LinkProperties（Private DNS strict hostname、opportunistic active 都应避免明文 DNS）；DnsResolver https://developer.android.com/reference/android/net/DnsResolver （typed A/AAAA、rawQuery、rcode、CancellationSignal）；Network https://developer.android.com/reference/android/net/Network （getAllByName/network socket 只影响该调用，不能替代 Guest libc）。AOSP https://source.android.com/docs/core/ota/modular-system/dns-resolver：Android Bionic 系统 DNS 经 dnsproxyd/模块，不读取 Guest /etc/resolv.conf。

实际社区源码：Horus 2537d3f535a95940d25c9d1ad383e03f24075dfd android/app/src/main/java/com/scariflabs/horus/terminal/ProotSessionLauncher.kt 使用 provider DNS、空地址不改、拒绝 resolver symlink；DSH Mobile Runtime e5112e158954aea64ee542823bff1876f34abbd3 scripts/build-layers.sh/README.md 写公共 DNS placeholder、启动时 LinkProperties 注入；DSHAndroid 18eaee90616808455abb225a8ae8ce5ab37c7f40 app/src/main/assets/dns-compat.cjs 仅在 Node dns.lookup family 未指定且 EAI_AGAIN/EAI_FAIL 时重试 IPv4，不是系统转发；Termux Packages 7ee7e8ffaff18b40ba523ecb578bb2f2fa133133 packages/resolv-conf/build.sh 写固定 DNS，c-ares/0001-disable-ares-android.patch 禁用 JNI 初始化；Termux app 8629e632fcb95da272221be327db653fb24befe9 未找到通用 Guest resolver 接管实现；PRoot-Distro f8abdd9957f80586fb184fdd7d558950b8e641db proot_distro/commands/install.py 对容器 DNS 修复，VPN issue https://github.com/termux/proot-distro/issues/574 区分 Android ping 和 Guest DNS。均不是通用 UDP/TCP Android 系统 DNS 代理，不照搬固定 DNS 或 IPv4 强制回退。

系统转发仍阻塞：DnsResolver.rawQuery 可接受 wire query 并异步提供响应，但不是 socket server；普通 glibc/musl resolver nameserver 访问 port 53，Android app 的低端口绑定、SELinux、端口占用及 loopback Guest 可达性尚未在目标设备验证。高端口没有通用 resolv.conf 接入，NSS/LD_PRELOAD 只覆盖部分动态程序，静态 Go/Rust、musl、c-ares、直接 UDP/TCP 不保证命中。不能新增 VPN 或绕过 Private DNS/VPN。故不部署伪代理、不写入未监听的 loopback 端点；无 nameserver 的文件可能触发 libc localhost 默认行为，不能作为防火墙或保证所有 Guest 查询均被禁止。后续需确认同 UID loopback UDP+TCP 53 绑定及 Guest 可达；若不可用则需授权的执行器端口重定向或受限明确的 libc 方案，再设计 DNS message ID/question 校验、CNAME、NXDOMAIN/NODATA、EDNS/TC、TCP framing、并发上限、IPv4/IPv6、DNS64、network generation、query cancel、服务停止/资源回收和防止其他 app 滥用，使用系统默认 Network 而非旧 Wi-Fi 或 bypassPrivateDns。此轮没有转发 wire server，因此也没有伪造转发协议测试通过。

LinuxNetworkDiagnostics.inspect 是显式操作：对固定 example.com 使用 Android DnsResolver typed A/AAAA（默认 Network、并行、no cache lookup/store、8s、CancellationSignal，rcode 与无地址分别报告）；诊断原子取得网络状态和 revision，网络 revision 变化时取消仍在进行的诊断（系统查询 CancellationSignal；Guest 经现有 collectRuntimeCommand 协程取消路径），旧结果作废；未验证设备端取消及资源回收。Guest getent hosts、HTTPS curl 通过已选 RuntimeEnvironment.executeArgv / 原 Rust 监管，缺工具单独标记，不下载；受限网络或失效 resolver 不主动启动 Guest DNS/HTTPS 测试。HTTPS 不关闭 TLS 验证；仅对测试域名、当前配置和时点有效，hosts/NSS 也可能满足 getent，不等价于观察到 wire DNS。设置页使用公共 DsSettingsRow/DsConfirmDialog/DsTextField，显示真实配置/网络/Private DNS 以及用户触发的系统 A/AAAA、Guest 与 HTTPS 独立结果；接管/恢复显式确认。无需每次启动运行网络探针。

观察生命周期：prepare 注册已安装环境，网络变动/prepare prune 已删除环境；unregisterDns/stopDnsObservation 提供显式注销并清理回调与状态，RuntimeEnvironments.onAppExit 接入 stop。没有改变 Rust 进程监管，也没有会话级租约；当前跟踪集合按环境而非会话引用计数，后续独立 Runtime Service 接管 app-context observer、会话引用及服务关闭，持久化配置和 journal 继续复用。回归源码 LinuxGuestDnsFilesTest/LinuxNetworkSnapshotTest 覆盖切换、旧事件、恢复、所有权、断链、异常 metadata、pending receipt、双栈过滤、Private DNS/VPN 与诊断状态。新增 core-runtime/src/test/resources/linux/guest-network-probe.sh 手工验收 fixture，显式 --direct-dns-approved（普通、非 VPN/active Private DNS 网络，由验收者确认）才执行；getent、可选 dig UDP/TCP A/AAAA/negative RCODE/TC、curl HTTPS，缺工具不安装，结束 marker 只代表采集完成。设备验收顺序：Ubuntu PRoot、Ubuntu Crest、Debian、Alpine；分别 Wi-Fi、移动、VPN、Private DNS、IPv6-only/NAT64、切换/断开恢复，记录配置、A/AAAA rcode、getent/curl 退出、是否有缺工具和实际 DNS 策略；未执行构建、编译、测试、APK、发布或 CI。PRoot/Crest 原生补丁及默认执行器保持原样。

第四阶段并行成果复核：固定 Termux PRoot 52d65a4dc140ca554d241a1438ddd4f6b00c9813 的 src/extension/port_switch/port_switch.c 实际将 1–1023 端口加 2000，故 loopback 53 理论映射 2053；但全局改变低端口 bind，connect/sendto 仅 localhost，未覆盖 sendmsg/sendmmsg，recvfrom 无实际逆向转换分支，IPv6 sendto 分支条件重复，write_data 使用指针大小而非 sockaddr 长度。不能据此认定 DNS UDP/TCP 完整可用，也不能为 DNS 默认开启 -p。后续需要独立限定目的地址/端口的双向转换及设备验证，或实际验证 app 53 绑定；仍不部署转发。另复核 Termux Go 路径补丁 packages/golang/patch-script/fix-hardcoded-etc-resolv-conf.diff（5210c1f），仅 Android 专用 resolv.conf，不是 Guest 通用系统 resolver。

在并行实现基础上收紧 resolver 事务：receipt 也检查权限，自动更新重新核对读出的原始条目，首次 CREATE_NEW 使用初始权限及 force，竞争创建失败清理本次尚未写 resolver 的 journal，写后检查 exact after 再提交 receipt；显式接管先保存 Guest 暂停状态。配置变更也推进诊断 revision，报告返回前网络/配置 revision 不一致时整份查询标为 STALE，而非混合旧网络成功与新网络失败。新增仅权限变更的保护测试源码。仍有同 UID 竞争与初始写入中断的保守拒绝边界，不声明强隔离或断电事务。未运行构建或测试。

### OpenCode execution policy
OpenCode serve, ACP and attached native TUI now share the explicit kernel-exec PRoot policy for the selected independent glibc distribution. This follows the existing ACP self-exec requirement and the community [opencode-android](https://github.com/LakoMoor/opencode-android) `RuntimeSmoke.java` integration fixture (Ubuntu ARM64/PRoot, native Shell API, filesystem, Git/Python and PTY). The user's global default and other Agent policies are unchanged. Reuse the existing private component projection, not a new runtime or download. If the managed release cannot be projected, refuse to silently run another guest version. No claim of Android device acceptance or sandbox isolation; PRoot is strictly required for this path.

### AGY retained release selection
Reuse the existing app-owned component inventory and Rust `--select` activation. The AGY ACP account page lists verified local releases and requires explicit confirmation; the existing AGY exclusive idle-session gate rejects active turns, closes idle ACP bindings and remains held until the component operation completes. No credentials, settings or transcript migration, no automatic rollback, no historical download guessing. Only retained versions are selectable; the publisher's latest manifest alone cannot verify arbitrary old releases. External standalone CLI/TUI processes are outside the ACP gate: close them before changing versions. Compatibility of native history across releases and actual selection remain device acceptance items.

Fix shared CLI binding lookup: the same `Binding.cliPath` now returns the exact managed executable for Crest read-only mounts and PRoot private versioned projections (including Codex bin/codex). OpenCode's strict managed-release startup now resolves a successful PRoot projection instead of misclassifying it as missing. Built-in AGY/OpenCode ACP launches pin the managed executable if present rather than falling back to an older guest CLI on projection failure. No global executor change, no native patch, no package download. Added pure binding regression tests; not run.

Managed CLI version consistency: validate the retained source marker at binding time, compare the concrete projection/mount version against the selected index for native startup, and use that exact path in AGY account checks, login, statusline lease and the managed Claude launch. In the independent environment only, the documented Claude `DISABLE_AUTOUPDATER=1` is provided when a managed Claude is bound, preserving app-owned background update policy without disabling manual updates or editing settings.json. Community [Claude Android setup](https://github.com/ferrumclaudepilgrim/claude-code-android) confirms standard Linux installation in PRoot; the [official environment reference](https://code.claude.com/docs/en/env-vars) distinguishes background update control from blocking all updates. Native bridge remains Crest because its read-only mount contract requires it; no claim of Claude tool parity with PRoot. No build/test/device execution.

### Termux PRoot upstream source integration (2026-11-30)
The current opt-in source lock and upstream profile now pin [c0b2d09](https://github.com/termux/proot/commit/c0b2d098469a64a88c0a7e240b1a1dc252988cdb), 46 commits ahead of the former baseline. Source builder and independent bundle verifier validate the pinned Git tree before extraction/acceptance, and record the actual archive digest. Legacy source and ten candidates remain separated in source-lock-legacy.json; no candidate is silently rebased or applied. See native/proot/acceptance.md for the affected upstream mount/socket/exit behavior and acceptance. The default APK extraction path stays on its pinned deb until an explicitly authorized build and device acceptance; no new sandbox isolation guarantee.

The new `enhanced` PRoot source profile contains the five rebased supplemental candidates 0003/0004/0006/0007/0009 on c0b2d09. Unresolved semantic overlaps and high-risk candidates remain separately listed in native/proot/acceptance.md. All source hunks matched uniquely in a static ordered-series check; no build, device test or default APK change.

### Complete supplemental source profiles
All ten original candidates have corresponding rebased sources on c0b2d09. The enhanced profile contains eight ordinary supplements; enhanced-hardlink adds the opt-in scoped hardlink candidate, also separately available as hardlink-review. 0005 is reviewed as redundant for ordinary Android/Linux pathname Socket semantics (zero-padded upstream pathname and kernel length normalization); socket-review is retained only for historical A/B comparison, not a recommended supplement. Reopen only on a reproducible length-specific failure. See native/proot/acceptance.md for source evidence and limits. Default IN_ROOT and upstream long socket behavior remain; strict openat2 and scoped hardlink modes require explicit activation. See native/proot/acceptance.md. No build, runtime test, APK promotion or sandbox guarantee.

## Phase 5 — independent Android runtime host (source delivery)

The private non-exported `:runtime` service owns explicitly requested noninteractive Android Native and independent Linux shell commands. Linux environments settings exposes a background command entry (explicit PRoot/Crest, no default change), status, bounded tail, stop and stop-all. Application skips main-process Agent, Bridge, preferences, database and background initialization in this process. TermuxService component, intents, notification and legacy cleanup stay in main process.

Service calls RuntimeEnvironment.Owned.startOwned -> AndroidHostRuntime -> RustProcessRuntime (stdio-v1). Rust receives actual service parent PID; native core unchanged. Existing optional registration directory and session-status-v1 reused for stdio, separate from PTY records. Service closes stdin, drains merged output with 4096-character tail, waits actual supervisor and checks registration. Exit 125 or missing/mismatched record is not proof of cleanup; 128+n alone cannot distinguish signal from explicit exit. Bounded JSON journal retains request/generation/environment/executor/PID/registration/phase/exit metadata, not commands/output. Previous-generation active entries become LOST, never replayed.

Messenger v1 control: register/unregister, query, subscription snapshots, stop, stop-all, DNS request/state; verify sending UID and version, Binder death recipients. Creation uses explicit foreground-service Intent from visible confirmation with same version, generation and UUID request ID. Reject stale generation and duplicate accepted IDs. No automatic resend after timeout/death/restart. Four active commands, 256 accepted IDs per generation, 8192-byte command limit, bounded snapshots. PTY master/resize/input/output and Agent protocol stdio retain existing owners; no interactive terminal migration.

Environment locks in noBackupFilesDir/linux-environment-leases-v1/<distro>, outside mutable rootfs. JVM FileChannel uses POSIX fcntl locks, not flock; separate from native session flock and PRoot .gc.lock/.writer.lock. One holder/channel per lock inode per process, refcount shared use, exclusive maintenance for provisioning. Additional exclusive process-owner lock prevents simultaneous execution across processes in same distro while component projection remains process-local. Owned Linux stdio and local independent PTY acquire before launch, arm persistent tickets before command handoff and release on supervisor exit/record agreement; uncertain tickets remain and block new use and maintenance. No auto stale-ticket removal. Preflight interruption before arming and component/backup access outside covered paths remain limitations. Independent delete/reset/restore/backup maintenance entry points are not established; future implementations must take same exclusive lease and reject untracked access. Android clear-app-data and arbitrary guest filesystem operations are noncooperative. Scoped link2symlink stays disabled.

Service owns DNS observer and resolver preference writer, including requests from old main-process launch planning and settings. Reuse existing LinuxGuestDns, transactional files, snapshots and diagnostics. Track active command environments and client references; prune unused observers, cancel client diagnostics on disconnect. Legacy sessions tracked at client/distro granularity, not individual session. UI consumes IPC state, not assumed shared StateFlow/SharedPreferences. Binder loss clears state; refresh rebinds. Private DNS forwarding remains separate.

Manifest keeps targetSdk 28/minSdk 37 and existing permissions. Foreground promotion before execution; START_NOT_STICKY; notification active count, partial WakeLock while active foreground work, release at final completion; stop started state when idle (bound-only service may remain for control/DNS). Client disconnect/recent-task removal is not stop-all. Legacy UI exit only cleans main-process work; service stop/all separate. Unexpected destruction signals known handles and kills only private process if uncertain work remains, preserving Rust parent-death guard. Android force-stop, update, Doze, phantom-process and OEM limits are not bypassed. No global settings/ADB changes.

References: [Horus service/supervisor/protocol/client/journal](https://github.com/scarif-labs/horus/tree/2537d3f535a95940d25c9d1ad383e03f24075dfd/android/app/src/main/java/com/scariflabs/horus/terminal) (Messenger registration, service ownership, bounded state and active-work foreground/wake policy); [Paseo terminal worker](https://github.com/getpaseo/paseo/blob/main/docs/terminal-worker.md) (controller/worker separation, no detached process adoption here); [PRoot-Distro locking.py](https://github.com/termux/proot-distro/blob/f8abdd9957f80586fb184fdd7d558950b8e641db/proot_distro/locking.py) (whole-lifecycle shared/exclusive locks, not its flock implementation); Android [bound services](https://developer.android.com/develop/background-work/services/bound-services), [foreground services](https://developer.android.com/develop/background-work/services/foreground-services), [Doze](https://developer.android.com/training/monitoring-device-state/doze-standby).

Regression sources: RuntimeHostContractTest dedupe, bounded output, phases, shared/exclusive and uncertain-ticket gates; RuntimeHostServiceTest bound-only process identity and idle WakeLock/foreground state. Device acceptance (not run): Native then Ubuntu/PRoot then Crest, finite/nonzero exits, multiple commands and stop one, notification/WakeLock release; leave/recreate UI/remove task/reconnect same ID; kill only UI PID (not package force-stop) and confirm runtime continues; kill runtime PID and verify LOST/actual tree cleanup; duplicate/stale generation and timeout; old Termux/PTy; environment lease contention and abnormal ticket retention; network switch/Private DNS/VPN and final reference release. Test service start denial and force-stop separately. No build, compilation, tests, packaging or CI triggered.

## Phase 6 — service-owned PTY transport (partial source delivery)

The private runtime host now accepts explicit Android Native and independent Linux interactive requests, using the existing Rust framed pty-v1 supervisor rather than terminal-v1's outer TTY. Service-side launch holds the real control/output streams, owned process supervision and Linux lease ticket. Raw input and resize frames share a bounded queue; independent output drainage writes a 256 KiB memory ring per session. Pull-based 32 KiB IPC chunks use absolute byte offsets, so a slow or disconnected reader cannot stop draining the guest. A truncated history reports a gap and skips the retained suffix instead of claiming an ANSI screen restore. At most four completed PTY rings remain in memory. Metadata only is persisted; transcripts and input are not written to disk. Prior generation remains LOST. Existing exclusive cross-process environment-owner lock is retained because component projection remains process-local; Agent stdio in the main process cannot concurrently use a service-owned distro until coordinated ownership is addressed. Existing Termux and SSH paths are unchanged. Terminal frontend attachment and complete reconnect/device acceptance are still outstanding at this commit. No build, compilation or test execution.
