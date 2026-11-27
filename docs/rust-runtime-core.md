# Agclio Rust 执行内核

第一阶段覆盖 ARM64 Android 上的新建 Termux stdio 进程。设置中的 Go 选项保留现有执行路径。Rust 选项由 ARM64 预览 APK 提供，设置页先检查握手和空请求退出，再保存选择。已启动的 ACP 和浏览器扩展进程保留原执行句柄。一个 stdio 请求只启动一个后端，失败由调用方报告。

| 能力 | 现有 Go 路径 | Rust 第一阶段 |
| --- | --- | --- |
| Termux ACP 与浏览器扩展 stdio | 现有 Termux 启动器 | Rust 监督进程，复用现有路径和配置解析 |
| Go Bridge、Paseo、终端、远程与 Ubuntu chroot | 各自的现有入口 | 由各自入口处理 |
| Bionic 与 glibc | 使用现有兼容路径 | 支持 Bionic，检测到需要现有 glibc loader 时提示切回 Go |
| Agent 协议、会话与配置 | 现有实现 | stdio 字节透传，由现有 Agent 适配层处理 |

## 进程与协议

Android 从安装目录执行内核，每个任务有独立的监督进程和匿名管道。控制进程以空环境启动。协议 v1 校验宿主 PID 和随机握手挑战，随后读取一个四字节大端长度加 UTF-8 JSON 请求（上限 256 KiB），内容为 argv 和显式环境变量。CLI 获得原始 stdin、stdout、stderr，工作目录由 RuntimeEnvironment 指定。健康探测使用同一握手，随后关闭 stdin，等待正常退出。

监督器使用专属进程组，在取消、宿主死亡或 CLI 退出时发送组信号并回收直接子进程。直接 CLI 还注册了 Linux 父进程死亡信号。主动变更进程组的后代与监督器被强杀时的间接后代需要后续机制。控制进程和 CLI 使用同一应用 UID，文件访问受 Android 应用权限及 SELinux 约束。此阶段未验证 APK 进程域的设备行为，也未提供工具级隔离、PTY、Socket、会话恢复或 glibc 执行。

## 构建与验证

内核源码版本由 Cargo 管理，控制协议单独版本化。第一阶段通过 APK 安装到签名保护的 nativeLibraryDir。Termux 环境和 Agent CLI 继续各自更新。预览 CI 使用 Rust 1.92.0 和 NDK 28.2.13676358，验证 AArch64 Android PIE、16 KB PT_LOAD 对齐，以及 APK 中的内核字节与原产物一致。APK 使用安装时 native library 解包。现有正式发版流程与正式安装包需要独立验收。

外部构建环境可运行以下命令。Android 打包仍沿用项目的 JDK、SDK 和签名约定。

```sh
cargo build --locked --manifest-path native/runtime-core/Cargo.toml
python3 native/runtime-core/smoke.py native/runtime-core/target/debug/agclio-runtime-core
bash native/runtime-core/build-android.sh "$RUNNER_TEMP/agclio-rust-jni"
./gradlew :app:assembleDebug -PrustRuntimeJniDir="$RUNNER_TEMP/agclio-rust-jni"
```

设备验收需要验证安装后的 APK 进程可以执行内核，Go 与 Rust 两个选择可运行同一个 Termux ACP CLI，切换期间已有会话可继续并能取消，以及真实 16 KB 页设备的加载和运行。Shell 中的 Bionic 测试覆盖内核进程和管道，APK 设备验收另行记录。

## 第二阶段内核能力

`stdio-v1` 保持现有 Android 接口兼容。启动请求必须在握手后 3 秒内收齐，部分请求、非法长度或 JSON 错误返回 125。取消和宿主死亡返回 143。监督器采用 subreaper 回收同一进程组中被收养的后代，清理有 1 秒期限。主动离开进程组的后代由相应的宿主或会话服务管理。监督器被强杀时，直接 CLI 的父死亡信号仍有效。

`pty-v1` 使用相同握手和启动帧，启动请求额外包含 `"terminal":{"rows":24,"cols":80}`。内核分配控制终端，以独立 session 启动 CLI，原始终端输出从 stdout 返回，CLI 的 stderr 与 stdout 在终端内合流。后续 stdin 帧采用四字节大端长度，正文上限 16 KiB，首字节标识操作。

| 操作 | 正文 |
| --- | --- |
| `01` | 随后的原始按键字节，包括 Ctrl-D |
| `02` | 两个大端无符号 16 位整数，依次为行数和列数 |
| `03` | 无额外字段，关闭终端并取消当前执行 |

stdin EOF 会关闭 PTY 会话。宿主也可用 SIGTERM 中断背压中的进程。PTY 正常退出后最多排空 1 秒，超时作为错误报告。Android 的 Termux JNI、终端 UI 和 Go 默认选择保持沿用现有入口。接入 Rust PTY 时，终端侧应复用现有工作目录、会话和 tmux 路由，消费内核传出的终端字节，转发尺寸变化，并同时读取独立的监督器 stderr。

会话恢复沿用会话所有者的标识。已在设备上验证新 Rust PTY 能重连同一个 tmux socket 和 session，并保留窗格 PID 和状态。tmux 的独立服务器由调用方创建和回收。Agent 会话恢复继续由各协议适配层使用原生会话 ID 发起。Android 会话恢复入口与 Rust PTY 的联调，以及 App 被重启后的设备回归，留到集中集成阶段。

新增模块验证可在手机 Termux 运行，`tmux_smoke.py` 需要已安装的 tmux，使用独立临时 socket。

```sh
cargo test --locked --manifest-path native/runtime-core/Cargo.toml
cargo build --locked --manifest-path native/runtime-core/Cargo.toml
binary=native/runtime-core/target/debug/agclio-runtime-core
python3 native/runtime-core/pty_smoke.py "$binary"
python3 native/runtime-core/tmux_smoke.py "$binary"
```

## Go Bridge 与 Memory Core 接入边界

Go Bridge 的通用职责包括服务健康、连接及鉴权、文件、Git、项目、模型目录与工具配置。Claude、Codex 与 OpenCode 管理器同时承担进程启动和各自协议解析。Hub 有自己的发现及服务生命周期。拆分时以 `RuntimeEnvironment` 和执行句柄为入口，共用 cwd、argv、环境、stdio/PTY、取消与退出状态。Claude stream-json、Codex JSON-RPC、OpenCode 服务事件以及 Hub 发现继续交由各适配层。Go 的现有 HTTP 和协议实现可与 Rust 执行模块逐个对接，本阶段保留 Go Bridge 源码。

Memory Core 的未来接口放在 Agent 会话编排侧。上层以工作区和会话标识查询可用上下文，并把经确认的记忆事件交给独立服务。执行内核的启动帧只承载进程参数和显式环境变量。现有 Go `/api/memory/` 和 `~/.antigem/memory` 保留给原路径，Rust 内核未接入它们。

## 第三阶段执行登记与恢复

Android 的 Go 和 Rust Termux stdio 入口都返回 `RuntimeExecutionHandle`。原有调用仍通过同一个 `RuntimeStdioProcess` 使用管道和取消。新句柄提供 UUID 和进程状态，`RuntimeExecutions.inspect` 与 `cancel` 在本次应用进程内按 UUID 操作。应用主动退出时拒绝新登记，停止仍存活的任务，并继续执行各运行环境已有的退出策略。

Rust 的 stdio 与 PTY 可在原有启动参数后传入一个绝对登记目录。目录必须由调用方创建，归应用 UID 所有、权限为 0700，末级目录名为 32 位小写十六进制执行 ID。一个 ID 只能登记一次，同目录的排他租约阻止并发重复执行。调用方应保留所需的终态记录，并在确认无任务持有目录后回收。状态目录只写执行 ID、传输类型、阶段、修订号和退出码，不写 argv、环境、Agent 会话或输出。

`agclio-runtime-core session-status-v1 <登记目录>` 可从另一连接读取状态。状态依次经过 `launching`、`running` 和终态 `exited`、`cancelled` 或 `failed`。如果尚处活动状态但租约已释放，查询返回 `lost`。修订号用于判断是否发生变化，轮询可能跳过中间阶段。执行 ID 标识一次尝试。恢复前先核对终态，再由适配层用原 Agent 会话 ID 或 tmux 会话重新建立连接，新的执行使用新 ID。已有匿名管道不能从另一进程重新打开。

启动帧可选 `"owned_tree":true`。仅独占进程树的调用方应启用它。监督器结束任务时清理原进程组及已被收养的脱组后代。Android 内核缺少 `/proc/.../children` 时使用可见的进程元数据，在发送信号前以 `waitid` 验证直接亲子关系。默认仍按进程组清理，允许 tmux 等调用方管理持久服务。监督器被强杀后，可报告失联且直接 CLI 受父死亡信号保护。已经脱组的后代需要独立于单个监督器的所有者，集中集成时需验证 Android 进程域下的可见性和回收策略。

Go Bridge 可优先抽出可执行文件解析、工作目录、显式环境、启动和取消、退出状态这些通用职责。先在现有 CLI 适配入口接入，逐个核对 Bionic、glibc 和远程实现，再收敛 Bridge 内的子进程包装。保留 Agent 的原生协议、认证、缓存、工具配置和会话恢复。此阶段的共享入口覆盖现有 Android Termux stdio，Rust PTY 和可跨连接查询的登记协议由内核提供，Android 终端和跨进程登记消费留到集成。Memory Core 接入点仍在 Agent 编排层。

并发、崩溃和脱组回归可直接运行 `python3 native/runtime-core/session_smoke.py "$binary"`。测试同时运行多组 stdio 与 PTY 任务，覆盖重复登记拒绝、取消、强杀后可查询失联和独占树回收。

## 第四阶段 Android 终端与本地命令接入

选择 Rust 后，`LocalTerminalManager` 创建的本机 Termux 标签页仍使用现有 `TerminalSession` 和终端 UI。它启动 `terminal-v1`，通过现有 JNI PTY 转交按键和尺寸，实际 CLI 由共享的 Rust PTY 监督机制运行。SSH、Ubuntu、Go Bridge 服务日志，以及其他用于运行或 IDE 的专用入口保留各自的终端路径。退出 Rust 标签页时给监督器发 SIGTERM，以便回收子进程并写入终态。

| 使用方式 | 持有者与回收 |
| --- | --- |
| 普通交互标签页，Termux 已安装 tmux | 使用本机私有 socket 下对应的 tmux 会话。关闭应用只停止连接，明确关闭标签页才删除对应会话 |
| 指定命令、指定 shell 的本机标签页，或 tmux 不可用的交互标签页 | 由 Rust 监督器独占。取消和宿主退出时清理组内进程及可确认的已收养后代 |
| Agent 或调用方自有的持久服务 | 由对应 Agent、服务或 tmux 持有。执行层只负责它自己启动的连接及进程组 |

应用重新打开终端时查询私有 tmux socket，只恢复仍存在的会话。已丢失的任务和会话不自动重放。恢复依赖 tmux 服务仍在运行，Android 强行停止应用、重启设备或系统杀死服务后可能无法恢复。Rust 连接的执行 ID 独立于 tmux 会话 ID。Android 可用 `RuntimeExecutions.recentTerminalExecutionIds` 发现最近的记录，并用 `inspectPersistedTerminal` 独立查询状态。打开终端时会清理七天前已结束或失联的旧记录，活动租约保留。

`RuntimeEnvironment.Termux.executeCommand` 已在 Rust 被选中时走共享执行句柄，复用现有工作目录、shell 选择、超时和输出行回调。能力检测按当前执行后端判断 stdio 可用性。Go Bridge 侧继续负责 HTTP 服务和 Agent 专属协议、认证、缓存、模型、工具与会话。下一批可替换项是本机持续命令与脚本执行，需要按调用方区分工具安装、交互终端和持久服务的退出语义 后迁移。现有 Go Bridge 路由未裁撤。

终端适配可用 `python3 native/runtime-core/terminal_smoke.py "$binary" --tmux` 验证，覆盖外层真实 TTY 的尺寸和输入转发，以及重建连接后恢复相同的 tmux 窗格。APK 内 JNI 进程启动、Android 权限域与重启后的完整 UI 仍需集中整合时验证。

## 第五阶段职责收口

`RuntimeEnvironment` 是本机业务的执行入口。受管命令和 stdio 使用 `RuntimeExecutionHandle`，由 `RuntimeExecutions` 登记、查询和取消。命令、实时输出、脚本以及 tmux 控制查询共用命令收集器。输出管道在等待退出前持续排空，静默进程支持协程取消，退出时间使用单调时钟，超时通过退出码 124 反馈。实时调用保留 CR、CRLF 和尾行的既有回调语义。当前命令输出仍按既有接口累积到内存，日志型长任务需要调用方控制输出规模。

| 路径 | 接入和所有权 |
| --- | --- |
| Termux 协议 stdio | 后端适配器共用句柄。Go 默认选项沿用 setsid 启动器，Rust 以 Bionic 监督器执行 |
| 有界本机命令、工具脚本 | 统一登记与收集。已安装环境选择 Rust 后使用 Rust 监督。Go 默认和安装引导使用现有命令启动器 |
| 实时 shell 命令 | 共用登记、读取和取消。Paseo 等可启动独立服务的入口沿用调用方所有权，底层仍使用直接命令启动器 |
| 本机交互终端 | 保留 Termux JNI 外壳。Rust 选项下，普通标签页接入 Rust PTY，持久会话归 tmux |
| 专用 Run/IDE 终端、服务日志、SSH 与 Ubuntu | 各自持有终端或服务生命周期，属于集中整合的独立入口 |
| 环境安装、二进制迁移、ssh-keygen、chroot 特权命令、ADB 与 Shizuku | 环境或设备控制入口。保留各自的执行权限和恢复策略 |
| Go Bridge | 继续持有 HTTP、Hub、Agent 原生协议、账号、模型、缓存、工具和专属会话。通用执行替换已覆盖本机调用侧，Bridge 内的专用进程仍独立 |

Rust 执行路径只依赖本机文件、进程及应用提供的环境，在 Go Bridge 停止时仍可启动本机 CLI。现有 Agent 适配层按各自协议处理认证、会话及工具。Memory Core 继续位于编排边界，运行时不读取旧记忆存储。持久执行记录与应用内状态使用同一阶段枚举，原生记录额外提供修订号和失联状态。Go 原有直接命令只取消本身持有的进程，Rust 监督器根据所有权回收进程组或独占子树。

### Termux 对照实测

同一台 ARM64 手机，以本地 CLI 回放 Go 默认 stdio 的实际 `setsid + bash + exec` 启动序列，与 Rust stdio 握手、执行并等待退出的端到端时长对比。单位为毫秒，列为中位数 / P95。

| 场景 | Go 默认启动序列 | Rust |
| --- | ---: | ---: |
| `true`，各 40 次 | 26.65 / 39.10 | 31.71 / 62.93 |
| `codex --version`，各 20 次 | 66.04 / 76.73 | 51.03 / 71.30 |
| `true`，8 路并发，各 64 次 | 59.12 / 108.24 | 59.84 / 83.16 |

Rust 上一阶段短命令中位数为 66.01 ms，本轮 31.71 ms。允许时用 pidfd 在子进程退出后立即唤醒，受限内核保留定期检查。8 个挂起任务观察 20 秒，Go 默认启动后的 CLI 进程 RSS 中位数为 6,352 KiB、3 个描述符，Rust 监督器 RSS 中位数为 3,950 KiB、4 个描述符，监督器还持有独立 CLI 子进程。两列属于不同进程角色，不能相减得到整机内存收益。观察期间 Go CLI 共 0 个 CPU tick，Rust 监督器共 5 个 tick。本组数据不含 JVM、Go Bridge HTTP 服务、Android 前后台调度或整包开销。 另一个 60 秒并发运行中，8 个挂起的 Rust 监督器描述符数量保持稳定，同时完成 1,728 次短 CLI 启动，最后成功取消并回收挂起任务。

### 集中集成核对项

1. 在实际安装的 ARM64 APK 中验证 nativeLibraryDir 提取与执行、JNI 的父 PID 和 argv0、终端尺寸调整、输入及退出状态。
2. 分别核对前台、后台、从最近任务移除、显式退出和系统强停。显式退出先停应用持有的连接与任务；tmux 能否恢复取决于它的服务是否存活。系统整 UID 回收后应显示会话丢失。
3. 真机回归 Go/Rust 切换与活动会话共存、服务启动、Termux 重新安装、脚本取消、带 glibc 的 CLI 及常用 Agent 启动。核对 Go Bridge 停止时本机 CLI 和终端可独立运行。
4. 在长时间前后台切换、多终端与 Agent 混合负载下测量 RSS/PSS、描述符和耗电。确认 Android 权限域内脱组回收可用，并验证监督器被强杀时的失联提示。
5. 核对既有构建注入点和测试边界。Rust 模块测试覆盖协议、并发、PTY、失联和 tmux 恢复。本地 Kotlin 源码可独立编译，APK 安装、签名和整包设备验收属于集中整合。

## 第六阶段宿主执行解耦

通用 RustProcessRuntime 不再解析 Termux 路径、glibc 或初始化 Termux。调用方提供绝对宿主可执行路径、工作目录及明确环境；TermuxStdioBackend 仅作为原有策略适配。AndroidHostRuntime 提供系统 Shell 和 stdio 入口；独立 Linux 兼容执行器经相同 owned PTY/stdio 监管。两种宿主路径不依赖已安装 Termux，保留旧 Termux/Go 选择及 Agent 默认行为。兼容执行器研究不改变内核协议。未通过 APK 真机验证前不更换 Agent 默认执行器。
