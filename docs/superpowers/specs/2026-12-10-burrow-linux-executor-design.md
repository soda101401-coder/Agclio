# Burrow Linux 执行器接入设计

## Intent

在当前 Agclio `main` 上接入 Burrow `RickyTr99/burrow@a41d53c`，作为 ARM64 Linux rootfs 的实验性执行器。目标是让用户能够在现有 Linux 执行器选择界面中显式选择 Burrow，并复用当前 rootfs、路径映射、PTY、Rust 进程监管、运行记录和持久化接口；Burrow 不参与自动模式，不改变 Crest 或 PRoot 的默认行为。

成功标准是：锁定并可复现构建 Burrow；APK 能以现有包名、签名和 native 资源布局打包；Burrow 能在独立 Linux 环境中启动交互式 shell、命令和 Agent CLI；只有在源码对照、隔离运行夹具和目标设备回归三者都证明兼容后，才允许 PRoot 与 Burrow 直接共用模拟硬链接元数据；在证据不足或发现格式差异时拒绝启动，不做隐式转换；执行器切换只停止目标环境的运行进程并重新启动，不迁移聊天、附件、登录或账户数据。

## Goals

- 在 `native/native-executors-lock.json` 中锁定 Burrow 仓库和完整提交 `a41d53cb6e45ae5050e0a3b3e2753b5a413a5cce`。
- 复用 `cargo xtask native-executors` 的 fingerprint、构建、校验、打包和 prepare 流程，保留 Crest、PRoot 和 Termux JNI。
- 新增独立的 `BURROW` executor、preference、execution policy 和 launch mode；显示名称明确包含实验性标记。
- `AUTO` 只保留当前 Crest→PRoot 的自动顺序，绝不自动选择 Burrow 或从其他执行器自动回退到 Burrow。
- Burrow 与 PRoot 的 `.l2s` 语义只作为待验证兼容性假设，不在接入前预先登记为相同格式。清洁 rootfs 可在兼容性门禁通过后复用现有 PRoot owner marker；在门禁未通过时不写入 `BURROW` marker、不创造第三种格式，也不做文件转换。
- 复用现有 `LinuxEnvironmentManager` 的环境租约、rootfs 目录、路径映射、guest identity、DNS/证书环境、PTY 宿主、`RuntimeHostService` 监管和执行记录。
- 在代码与测试中明确 Burrow 的已知限制，尤其是 `O_TMPFILE`、带 resolve flags 的 `openat2`、只读挂载和 Android 17/16 KB native ELF 兼容性。
- 在隔离的独立 Linux 环境中验证 APT、DPKG、Git、Node.js、Python、Rust 和主要 Agent CLI；构建测试 APK，不改变现有 applicationId、签名配置或发布渠道。

## Non-goals and anti-goals

- 不把 Burrow 加入自动模式默认候选，不替换 Crest 或 PRoot，不删除任何旧执行器。
- 不建立第二套 Linux 环境、rootfs、组件库存、会话管理、登录数据、附件存储、进程状态机或协议包装。
- 不在 PRoot 与 Burrow 之间迁移或转换聊天、附件、Agent 登录、账户数据或工作区数据。
- 不把 Burrow 宣称为安全沙箱；上游明确说明它与 PRoot 一样不是安全边界。
- 不伪造 Burrow 对只读挂载、PID namespace、user namespace、`O_TMPFILE` 或 `openat2` resolve flags 的支持。
- 不以 Android 17 版本号推断兼容；未在目标 Android 17/16 KB 设备上运行的项目只记录为待验收。
- 不启动正式发布、创建发布标签或发布 native bundle；本次只构建并验证测试 APK。

## Constraints and verified upstream facts

Burrow `a41d53c` 的 README 和源码确认：它是 ARM64 freestanding static binary，固定映射地址运行，没有 libc 依赖；要求 Linux 5.10+，并在 Android 上依赖包含 `openat2`、`faccessat2` 等能力的内核。它通过 seccomp + `SIGSYS` 在 guest 进程内处理路径、exec、身份、部分 socket/IPC 和 mount 行为，子进程树由 Burrow 监管，收到 `SIGTERM` 时清理残留进程并返回 guest 状态。

Burrow `src/l2s.c` 明确针对 PRoot 的 `link2symlink` 形态，但这不是 Agclio 当前锁定 PRoot 源码和补丁的充分兼容证明。源码初步对照发现：两者都使用 `.l2s.` 中间链和四位计数后缀，但 PRoot 的前缀、`PROOT_L2S_DIR` fd 锁定、计数上限、空闲槽选择、路径保护和补丁行为仍需逐项核对。因此接入必须先通过兼容性门禁和夹具，Agclio 不新增转换流程，也不把 README 的声明当作格式注册依据。

上游明确的限制如下：

- `O_TMPFILE` 返回 `EOPNOTSUPP`。
- 带 resolve flags 的 `openat2()` 返回 `ENOSYS`，调用方需要 fallback。
- bind mount 可用，但只读 mount 和 tmpfs 大小不被强制；因此需要拒绝要求只读映射的 Burrow launch，并把普通只读组件映射视为实验性风险而不是安全隔离。
- 没有 PID/user namespace；Chromium/Electron 等只能依赖现有 helper 或兼容模式。
- 上游没有独立 PTY 实现；PTY 创建、resize、输入输出和生命周期继续由 Agclio 现有 `RuntimeHostPty`/Rust runtime-core 负责。
- 上游 README 只提供 Android 16 的实测描述；Android 17 的 16 KB native ELF 强制行为需通过 APK 校验和目标设备回归确认。

外部核查依据：

- Burrow README：https://github.com/RickyTr99/burrow/blob/a41d53cb6e45ae5050e0a3b3e2753b5a413a5cce/README.md
- Burrow 固定提交：https://github.com/RickyTr99/burrow/commit/a41d53cb6e45ae5050e0a3b3e2753b5a413a5cce
- Android 16 KB page size：https://developer.android.com/guide/practices/page-sizes
- Android 17 概览：https://developer.android.com/about/versions/17/overview
- Android 17 CDD：https://source.android.com/docs/compatibility/17/android-17-cdd

## Selected approach

采用独立 `BURROW` executor/policy/mode，但共享 PRoot 的 rootfs 硬链接格式。这保留了用户可见的实验性选择和独立能力探测，又避免把 Burrow 的限制伪装成 PRoot 的能力。

### Executor identity and automatic selection

- `LinuxExecutor` 增加 `BURROW`，展示名为 `Burrow（实验性）`。
- `LinuxExecutorPreference` 增加 `BURROW`，设置页显示独立选项；已有 `AUTO`、`CREST`、`PROOT` 的序列化名字不变。
- `LinuxExecPolicy` 增加 `BURROW`，使运行环境、host service、终端恢复、系统管理和 Agent runtime 能保留实际执行器身份。
- `LinuxExecutorMode` 增加 `BURROW_NORMAL`。
- policy/executor 映射保持一一对应；恢复旧终端记录时按保存的 executor id 识别 Burrow，未知值按失败处理，不回退到 PRoot。
- `AUTO` 的候选只生成 `[CREST, PROOT]`；即使 Burrow 已打包、rootfs 已使用 Burrow，自动模式也不主动选择 Burrow。显式 Burrow 只探测 Burrow 自身。

### Hardlink format compatibility

- 兼容性门禁先对照锁定的 Termux PRoot `c0b2d098469a64a88c0a7e240b1a1dc252988cdb`、Agclio 当前激活补丁和 Burrow `src/l2s.c`，覆盖创建、读取/stat、删除、重命名、已有成员再次 link、并发创建/修改，以及 rootfs 与 bind 目录边界。
- 门禁再在独立 rootfs 和独立 profile 中用现有诊断机制运行最小命令，分别验证 PRoot 写→Burrow 读、Burrow 写→PRoot 读、删除/重命名后重启和双向切换；夹具必须确认 `.l2s` backing 不落入 rootfs 外的持久化目录、不穿越 bind 边界污染宿主文件。
- 只有上述验证结果和格式签名完全匹配时，`BURROW` 才接受 `CLEAR` 及现有 PRoot `PROOT` metadata。`CREST`、`LEGACY`、`MANAGED`、`UNKNOWN`、未验收的 scoped hardlink marker 和任何格式差异均拒绝；不自动转换、不将未知格式标记为 `BURROW`。
- 兼容后 Burrow 复用 `.l2s` store 和现有 `PROOT` owner marker，不写入新的 `BURROW` owner 或第三种硬链接格式；`PROOT`↔`BURROW` 切换不触发 `dematerializeHardlinkMetadata`，不删除 `.l2s`，不复制文件。
- Crest 仍独占 Crest 格式；Crest↔Burrow 仍需要既有的显式硬链接迁移确认。
- 加入测试覆盖：PRoot 写入的模拟硬链接由 Burrow 直接读取；Burrow 生成的模拟硬链接由 PRoot 读取；切换过程保持链接目标、内容和 metadata 不变。

### Launch and supervision

Burrow launch plan 复用现有路径映射、guest identity 和进程监管输入快照，但只生成 Burrow 已确认支持的参数：rootfs、现有 `/dev`/`/proc`/fallback 绑定、项目/工作区/浏览器绑定、guest cwd，以及 `/usr/bin/env -i ... /bin/sh -c ...`。共享组件沿用现有 Binding 和 capability 检查；Burrow 不接受需要只读 mount 的要求，不伪造只读能力，也不把 `:ro` 当作 Burrow 的安全约束。

PTY、终止、执行记录和持久化仍由 `RuntimeHostService`、Rust runtime-core 及现有 lease/receipt 体系维护。切换只调用当前环境的 release/stop/retry 流程；不调用聊天迁移、附件复制、认证导出或其他跨环境数据操作。

### Native build and APK packaging

- lock 增加 Burrow repository/revision/binary name。
- `native/xtask/src/executors.rs` 增加 Burrow clone-at-revision、Makefile build、freestanding ELF 校验、source/license/hash 记录、bundle/package/prepare 支持。
- Burrow binary 使用现有 `ElfRole::Loader` 语义校验：AArch64、无 interpreter、无 DT_NEEDED、可执行入口；APK 中继续放在 `lib/arm64-v8a/`，文件名为 `libburrow.so`，只通过路径执行，不由 Android linker 当作 JNI 库加载。
- manifest、SHA256、fingerprint、CI cache key 和 Gradle source set 增加 Burrow；现有 Crest/PRoot 产物与校验不改变。
- Gradle 保持现有 `applicationId`、signing config、ABI、versionCode/versionName 逻辑不变。

## Files and responsibilities

- `native/native-executors-lock.json`：Burrow 上游仓库与提交锁定。
- `native/xtask/src/executors.rs`、`native/xtask/src/elf.rs`、`native/xtask/src/main.rs`：构建、校验、manifest、bundle 和用法输出。
- `native/xtask/src/*` 测试：锁文件解析、fingerprint、Burrow freestanding ELF 角色和 bundle 完整性。
- `app/build.gradle.kts`、`.github/workflows/native-executors.yml`、`.github/workflows/android-apk.yml`：native 资源输入、缓存、APK 流程。
- `core-platform/src/main/kotlin/ai/antigem/data/local/LinuxTerminalRuntime.kt`：executor/policy/mode 与 Burrow launch 参数。
- `core-platform/src/main/kotlin/ai/antigem/data/local/LinuxExecutorSelection.kt`：选择顺序、可用性、shared PRoot format 规则、实验性非自动规则。
- `core-platform/src/main/kotlin/ai/antigem/data/local/LinuxEnvironmentManager.kt`：artifact、host probe、Burrow launch plan、格式 claim 和切换行为。
- `core-platform/src/main/kotlin/ai/antigem/data/local/LinuxSystemBindings.kt`、`SharedTools.kt`：硬链接 owner/metadata 与 Burrow capability 约束。
- `core-platform/src/main/kotlin/ai/antigem/data/local/RuntimeEnvironment.kt`、`RuntimeHostService.kt`、`RuntimeHostClient.kt`、`LocalTerminalManager.kt`、相关 system/network 文件：补齐 policy 穷举和恢复显示，不新增状态体系。
- `core-platform/src/test/kotlin/ai/antigem/data/local/LinuxExecutorSelectionTest.kt` 及相关运行时测试：选择、格式、切换隔离和 launch 参数回归。
- `feature-settings/src/main/kotlin/ai/antigem/ui/settings/IndependentLinuxSettings.kt`、`core-ui-resources/src/main/res/values*/linux_runtime_strings.xml`：实验性选项、限制说明和不可用原因。
- `docs/burrow-linux-executor-acceptance.md`：设备验收矩阵和已知限制记录。

## Acceptance matrix

静态/主机验证：

1. `cargo test -p agclio-xtask`、`cargo xtask native-executors fingerprint`、Burrow source build/verify/package/prepare。
2. Burrow binary 与 APK 中 `libburrow.so` 的 SHA-256、AArch64、freestanding ELF、16 KB segment alignment 一致。
3. Kotlin unit tests 覆盖自动模式不选 Burrow、显式 Burrow、未验证/跨绑定 hardlink metadata 拒绝、只读要求拒绝、切换不迁移数据。
4. PRoot/Burrow hardlink fixture 覆盖创建、读取、删除、重命名、并发修改和双向切换；在实际设备前不把静态或主机结果写成设备兼容结论。
4. `scripts/check_ui_design_system.py --base <基线提交>` 覆盖新增设置界面差异。

隔离设备环境：

1. 新安装 Debian/Ubuntu 独立 rootfs，只启用 Burrow，不使用现有 Agent 会话或登录资料。
2. 启动交互式 PTY、resize、Ctrl-C、SIGTERM、后台子进程清理，确认 Rust execution receipt 正常结束。
3. 在同一 rootfs 运行 APT、DPKG、Git、Node.js、Python、Rust；分别测试包安装、临时文件 fallback、Git checkout、Node/Python/Rust 构建和 `/proc`/网络访问。
4. 用主要 Agent CLI 完成一次登录前 CLI 检查和一次已登录测试；登录数据只留在该隔离环境。
5. 在 PRoot 创建/更新模拟硬链接后切换 Burrow，再切回 PRoot，检查内容、link2symlink 目标、`.l2s` store 和 rootfs digest；确认没有文件转换；反向执行 Burrow 创建后切回 PRoot。
6. 验证 Burrow 下 `O_TMPFILE`/`openat2(resolve)` 的真实 fallback 行为、只读映射的已知限制，以及 Android 17/16 KB 设备上的启动和 PTY 回归。

## Open risks to record, not silently fix

- 若目标设备内核缺少或限制 `openat2`/`faccessat2`/seccomp/SIGSYS，Burrow 必须在 host probe 中失败并明确显示，不得自动改用 Burrow 或修改 rootfs。
- 若某个 Agent CLI 强依赖 `O_TMPFILE`、`openat2` resolve flags、只读 mount、PID/user namespace 或受限 Chromium sandbox，记录为 Burrow 不兼容并保留 PRoot/Crest 路径。
- Android 17 的兼容性需要真实设备/模拟器证据；静态 ELF 检查通过不等于 Burrow 在目标内核可运行。
- 上游 GPL-3.0 许可证和源码/NOTICE 记录必须随 APK/native bundle 的现有许可证检查一起保留；不得把 Burrow 代码改写成 Agclio 的 Rust 生产后端。
