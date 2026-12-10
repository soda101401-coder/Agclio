# Burrow Linux 执行器接入实施计划
> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:executing-plans (or subagent-driven-development when independent work is delegated) to execute this plan task-by-task.

**Goal:** 在 Agclio 最新 `main` 上锁定并构建 Burrow `a41d53cb6e45ae5050e0a3b3e2753b5a413a5cce`，接入为显式实验性 Linux 执行器；复用现有 rootfs、映射、PTY、Rust 监管和持久化接口，保持 Crest/PRoot 与自动模式不变。

**Architecture:** 新增 Burrow executor/policy/mode 只落在现有 Linux 执行器选择与 launch plan 中。Burrow 使用已有路径映射快照和执行记录，不新增环境管理、进程状态机、持久化或探测缓存体系。PRoot/Burrow `.l2s` 只有在源码对照、隔离夹具和设备证据都满足时才共享；其余硬链接 metadata 拒绝启动且不转换。

**Tech Stack:** Kotlin/JUnit（`core-platform` 与现有设置 UI）、Rust `cargo xtask`、Android Gradle/CI、Burrow ARM64 freestanding ELF、现有 PRoot source-lock/patch/diagnostic fixtures。

**Spec:** `docs/superpowers/specs/2026-12-10-burrow-linux-executor-design.md`

## Global Constraints

- 直接在 `main` 工作；不创建任务分支/worktree，不重置、不强推；保全现有 DSH 未提交改动。
- 只修改 Linux 执行器层、native executor 构建/打包、对应设置展示和验证文档；不重构无关模块。
- `AUTO` 候选固定为 Crest→PRoot，Burrow 只能显式选择。
- Burrow 不伪造只读挂载、PID/user namespace、`O_TMPFILE` 或 `openat2(resolve)` 能力；只读映射要求直接拒绝。
- 硬链接格式不能因 README 或静态名称相似而注册兼容；清晰区分主机/隔离夹具/设备验证结果。
- 每次验证使用独立临时 rootfs/profile；不得触碰正式账户、聊天、附件、登录数据。
- 不把静态检查或主机编译写成真机兼容性通过。

## Review Focus

- Burrow `src/l2s.c`、锁定 Termux PRoot 和 Agclio 当前激活补丁的语义差异：创建、读取/stat、删除、重命名、成员 link、并发、rootfs/bind 边界。
- `LinuxExecutorSelector` 的自动顺序、metadata 门禁、只读映射约束和 explicit-only 行为。
- launch 只传递 Burrow 已验证参数；host probe 使用最小命令而非不存在的 `--probe`，完整 guest 诊断不进入日常启动。
- 16 KB ELF segment alignment、guest ELF loader、seccomp/SIGSYS、PTY/子进程退出及 Android 17 未验证项是否被准确记录。
- APK 包名 `ai.antigcn`、既有签名配置和 Crest/PRoot 资源未改变。

---

## Task 1: 固化上游锁和 xtask Burrow bundle

**Files:** `native/native-executors-lock.json`, `native/xtask/src/executors.rs`, `native/xtask/src/main.rs`, `native/xtask/src/elf.rs`（仅必要时）、`native/xtask/src/*` tests。

- [ ] 先新增锁文件解析、Burrow source/revision、manifest 字段和 freestanding loader 角色的失败测试；运行 `cargo test -p agclio-xtask`，确认新测试先失败。
- [ ] 增加 Burrow lock（仓库、完整 SHA、`libburrow.so`），让 fingerprint 包含 Burrow 锁和必要源身份。
- [ ] 复用现有 `ElfRole::Loader` 语义校验 Burrow：AArch64、无 interpreter/DT_NEEDED、可执行入口和 16 KB 对齐；构建时用 NDK clang 执行上游 Makefile，不改写 Burrow 生产源。
- [ ] 扩展 build/verify/package/prepare 的 Burrow 输入、tar、manifest、SHA256 和统一 bundle；保留 Crest、Termux JNI、PRoot 的现有校验。
- [ ] 运行 Rust 单元测试、fingerprint 和无 NDK 的参数/fixture 验证；记录实际缺失的构建工具或网络依赖，不伪造 source build 结果。

**Expected:** `cargo xtask native-executors` 能识别并校验四类输入；Burrow 产物以 `libburrow.so` 进入既有 ARM64 native 资源布局。

## Task 2: Gradle/CI 输入和 APK 包装

**Files:** `app/build.gradle.kts`, `.github/workflows/native-executors.yml`, `.github/workflows/android-apk.yml` 及必要的 workflow 调用处。

- [ ] 先补 native input/manifest/bundle 文件名检查测试或可执行脚本断言，覆盖 Burrow 资源缺失和 SHA mismatch。
- [ ] 将 Burrow jniLibs 与 debug-symbol 保留规则接入既有 source set/packaging；不改变 applicationId、ABI、签名配置和现有 Crest/PRoot 规则。
- [ ] 将 Burrow 纳入 fingerprint/cache/build/package/prepare/artifact 流程；保持正式发布仍由现有发布门禁控制，本次只准备测试 APK。
- [ ] 运行 Gradle 配置检查和 `cargo xtask apk`/现有 APK 输入校验；若缺少云端 native bundle，明确标记 APK 尚未实际构建。

**Expected:** 在已准备的 locked bundle 下，Gradle 能把 Burrow 放入 `lib/arm64-v8a/libburrow.so`，不加载为 JNI；现有三类 native 输入仍被验证。

## Task 3: 先写选择和硬链接兼容门禁测试

**Files:** `core-platform/src/test/kotlin/ai/antigem/data/local/LinuxExecutorSelectionTest.kt`, `LinuxSystemBindingsTest.kt`, `LinuxCompatibilityTest.kt`（如已存在）。

- [ ] 新增失败测试：AUTO 永不返回 Burrow；显式 Burrow 只尝试 Burrow；policy/executor/mode 映射完整。
- [ ] 新增失败测试：Burrow 只接受 `CLEAR` 和通过证据登记的普通 PRoot metadata；`CREST`、`LEGACY`、`MANAGED`、`UNKNOWN`、scoped/跨绑定 metadata 均在 probe 前拒绝。
- [ ] 新增失败测试：Burrow 对只读映射、需要真实 native hardlink 的请求拒绝或按现有能力契约失败；shared component mapping 不放宽。
- [ ] 新增失败测试：现有 `.l2s` 链在 isolated fixture 中覆盖创建/读取/stat/删除/重命名/成员 link/并发和 bind 边界；双向切换保持 backing、内容和 rootfs digest，不触碰 profile 外文件。
- [ ] 运行相关 Kotlin 单测，确认失败原因来自尚未实现的 Burrow 分支，而不是测试夹具错误。

**Expected:** 测试把“格式相似”与“已验证可共享”分开，并锁住不转换、不污染、不自动回退的行为。

## Task 4: 实现 Burrow executor、最小 host probe 和 launch plan

**Files:** `core-platform/src/main/kotlin/ai/antigem/data/local/LinuxTerminalRuntime.kt`, `LinuxExecutorSelection.kt`, `LinuxEnvironmentManager.kt`, `LinuxCompatibility.kt`, `LinuxSystemBindings.kt`, `SharedTools.kt`。

- [ ] 增加 `BURROW` executor、preference、policy、normal mode、artifact 列表和实际身份传播；补齐所有 `when`，未知持久化 executor 不回退到 PRoot。
- [ ] 将 Burrow 加入显式选择和 availability，明确实验性标题；AUTO 仍只生成 Crest/PRoot。
- [ ] 复用现有 PRoot 普通 `.l2s` store 解析和 owner 语义，但把格式兼容性封装成一次明确门禁；禁止接受 unaccepted scoped/managed/unknown marker，禁止为 Burrow 新建转换或永久阻塞式重复探测。
- [ ] 复用现有 mapping/guest identity/proc/device/PTY 输入快照生成 Burrow launch args；不传 PRoot 专属 loader、seccomp 开关或假的只读 mount。
- [ ] 对 Burrow host probe 使用独立缓存键和最小隔离命令（例如 `-r` 空 rootfs 后执行 `/bin/true`）；绝不调用 `--probe`，完整 guest diagnostics 仅在显式 diagnostics 路径执行。
- [ ] 将 Burrow 的限制映射到现有 `LinuxExecPolicy`/`SharedTools.Binding` 约束，确保跨绑定目录的硬链接只在验证夹具中测试，失败即拒绝。
- [ ] 运行 Task 3 单测和新增 launch-plan 单测；用 `git diff --check` 检查修改。

**Expected:** Burrow 共享现有公共接口和监管链路，选择/启动不创建第二套状态体系，显式执行器失败可诊断，正常启动不执行完整诊断。

## Task 5: 设置显示、运行时恢复和切换隔离

**Files:** `feature-settings/src/main/kotlin/ai/antigem/ui/settings/IndependentLinuxSettings.kt`, `IndependentLinuxNetworkSettings.kt`, `RuntimeHostSettings.kt`, `core-ui-resources/src/main/res/values*/linux_runtime_strings.xml`, `RuntimeEnvironment.kt`, `RuntimeHostService.kt`, `RuntimeHostClient.kt`, `LocalTerminalManager.kt`。

- [ ] 先补现有设置/恢复相关单测或静态契约断言，覆盖实验性 label、限制文案、policy 保存与恢复。
- [ ] 复用现有设置 selector/radio/card 组件加入 Burrow；仅增加实验性标题和已知限制说明，不新增环境管理页面或重复状态。
- [ ] 保持 executor switch 只停止目标 distro 的运行任务、切换 owner/preference、重启；不复制/迁移 Agent 对话、附件、登录或 profile 数据。
- [ ] 运行 UI design-system 检查：`scripts/check_ui_design_system.py --base 567b9161e`，并执行相关 Kotlin tests。

**Expected:** UI 能显式选择 Burrow 且不会暗示它是自动默认或安全隔离；切换行为保持现有数据归属。

## Task 6: 受控构建、隔离验收和交付

**Files:** `docs/burrow-linux-executor-acceptance.md`, `docs/superpowers/specs/2026-12-10-burrow-linux-executor-design.md`（仅补实际结果）、必要的 native acceptance fixture。

- [ ] 在临时目录建立独立 rootfs/profile，运行已有诊断的最小命令，验证 host ELF load、guest ELF、seccomp/SIGSYS、PTY、SIGTERM/子进程退出。
- [ ] 在同一隔离环境实际验证 APT/DPKG/Git/Node.js/Python/Rust 及主要 Agent CLI；逐项记录成功、失败、未安装和已知上游限制。
- [ ] 运行 PRoot→Burrow→PRoot 与 Burrow→PRoot→Burrow hardlink fixture，覆盖创建、读取、删除、重命名、并发修改、跨 bind 目录 EXDEV/无污染；不修改正式数据。
- [ ] 运行 Rust 单元测试、core-platform/feature-settings 单元测试、Gradle 编译和 test APK 构建；检查 APK package name、签名配置、native ELF/16 KB segment alignment 和 Burrow SHA256。
- [ ] 使用 GitHub CLI 检查现有同类构建后，触发/监控测试 APK workflow；不触发正式发布或云端 release。
- [ ] 完成 `git status`/`git diff --check`/变更清单核对，确认 DSH 用户改动未被纳入；提交并推送 `main`，记录最终 SHA、构建提交和所有未验证项目。

**Expected:** 交付报告区分静态检查、主机编译、APK 构建和真机回归；只有实际证据支持的兼容能力才进入“通过”。
