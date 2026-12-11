# Agclio 架构

本文是系统架构与职责边界的统一规范。仓库协作见 [AGENTS.md](../AGENTS.md)，构建与发布见 [build-zh-cn.md](build-zh-cn.md)。

## 1. 定位

Agclio 是面向 Android 的本地 AI 编程工作区：多智能体协同、Linux 运行环境、终端、代码编辑器与移动端开发工具集成在同一个 APP 内。自研生产代码只使用 Kotlin 与 Rust：

- **Kotlin**：Android 界面、应用业务、系统 API、宿主生命周期、运行环境与本地 CLI 组件管理。
- **Rust**：本地与远程公共后端、进程与连接管理、原生 CLI 协议适配及公共工具服务。

CLI 自身的认证、会话、权限、配置等能力以原生接口和结果为准，APP 负责图形化展示，Rust 直接调用和适配。自研本地与 SSH 服务统一使用 Rust，旧 Go 工程仅作历史参考；保留已部署旧服务的协议兼容。第三方原生组件、用户开发工具及必要构建验证脚本不受自研语言约束。

### 原生能力驱动客户端

- 当前 Agent、会话、模型、账户和环境的实际能力目录与协议结果是唯一业务数据源。同类能力汇入公共入口，统一名称、品牌、模型族、权限、选项类型和分组；保留已验证映射，展示标识与原生操作 ID/值分离。未知能力使用原生名称及通用控件，未知状态保持未知。
- 前端使用统一数据驱动控件，专用交互按必要性独立适配并复用设计系统。用户下一轮选择与原生确认状态分别表达，动态更新消费最新目录。
- 协议缺少结构化字段时依据官方契约、上游实现及已验证映射转换；JSON 和二进制 gRPC 以真实字段与语义为准。按 Agent 验证公共入口、映射、操作、回传和能力变化，不复制同类 UI、状态或匹配规则。参考 [ACP Session Config Options](https://agentclientprotocol.com/protocol/v1/session-config-options)、[Zed 外部 Agent](https://github.com/zed-industries/zed/blob/main/docs/src/ai/external-agents.md) 与 [Codex App Server](https://github.com/openai/codex/tree/main/codex-rs/app-server)。

### 应用与执行环境

- Linux/Termux 是独立外接执行环境，提供执行、路径和环境能力。APP 管理本地 CLI 安装、更新、库存、版本与跨环境导入；共享组件按 ABI、依赖和路径复用，Rust 只提供必要下载、解包、部署、执行能力。远程部署在服务器侧执行，APP 发起并展示结果。
- APP 组织工作区、文件、编辑器、预览、Git、备份、检查点、扩展、设置与界面状态；Rust 复用已有跨环境底层服务，不另建应用业务管理体系。Android 可直接访问的缓存、系统文档、媒体走平台能力；受管项目与环境文件走统一文件服务，按所属环境解析引用。共享文件管理独立于 Agent/CLI/Hub 启动及登录，私有文件依赖所属环境和访问隔离。
- 模块以职责内聚、稳定契约、单向依赖及实际编译隔离收益决定粒度；复用现有接口，清理重复包装、无效中间层和已确认失效的实现，不以模块数量或行数为目标。

## 2. 模块与依赖

Gradle 工程当前包含 18 个模块（以 `settings.gradle.kts` 为准），依赖方向自上而下。纯公共契约与协议优先使用 Kotlin/JVM；内部依赖使用 `implementation`，仅公开 ABI 所需依赖使用 `api`。

```
app
 ├─ feature-chat / feature-ide / feature-settings / feature-workspace
 │    └─ agent-paseo / agent-providers
 ├─ core-bridge ── core-platform ── core-prefs ── core-domain
 ├─ core-designsystem / core-navigation / core-ui-components / core-terminal-view
 └─ core-protocol / protocol-agy-proto / core-ui-resources
```

| 模块 | 职责 | 直接依赖 |
|---|---|---|
| `:core-domain` | 共享领域模型与纯逻辑，不依赖 Android | 无 |
| `:core-prefs` | 用户设置与持久化配置 | core-domain |
| `:core-platform` | Android 系统能力、运行环境（Linux/Termux/远程）、路径映射、SSH 与网络、宿主回调、Bridge 进程管理 | core-prefs |
| `:core-bridge` | 后端连接、应用侧协议适配与数据转换（文件、检查点、记忆、Skills、GitHub、远程、渲染、守护进程） | core-domain、core-platform、core-prefs、core-ui-resources、protocol-agy-proto |
| `:core-protocol` | Agent/CLI 协议契约与数据模型 | 无 |
| `:protocol-agy-proto` | Antigravity proto 定义与生成代码 | 无 |
| `:agent-providers` | Agent 能力目录、模型映射与统一操作入口 | core-bridge、core-domain、core-platform、core-prefs、core-protocol、core-ui-resources、protocol-agy-proto |
| `:agent-paseo` | Paseo 协同：daemon 发现与连接、多 Host、Profile 配置 | core-domain、core-platform、core-prefs、core-protocol |
| `:core-ui-resources` | 字符串、图标等资源 | 无 |
| `:core-designsystem` | 设计系统：颜色、排版、材质、语义色与动效（AppMotion） | core-domain、core-prefs、core-ui-resources |
| `:core-navigation` | 导航图与路由 | core-designsystem、core-domain |
| `:core-ui-components` | 公共 UI 组件 | core-bridge、core-designsystem、core-domain、core-platform、core-prefs、core-ui-resources、protocol-agy-proto |
| `:core-terminal-view` | 终端渲染视图 | core-designsystem、core-domain、core-platform、core-prefs、core-ui-resources |
| `:feature-chat` | 聊天、会话、附件、消息渲染 | agent-paseo、agent-providers、core-bridge、core-navigation、core-platform、core-protocol、core-terminal-view、feature-settings、feature-workspace 等 |
| `:feature-ide` | 代码编辑器、Git 视图、预览 | core-bridge、core-platform、core-terminal-view、feature-workspace 等 |
| `:feature-workspace` | 工作区、文件管理 | core-bridge、core-platform、core-terminal-view 等 |
| `:feature-settings` | 设置、更新、指南 | agent-paseo、agent-providers、core-bridge、core-navigation、core-protocol 等 |
| `:app` | 宿主壳：Application、导航装配、依赖装配 | 全部 feature 与 core 模块 |

注意：`:feature-chat` 直接依赖 `:feature-settings` 与 `:feature-workspace`，修改这两个模块的公共 API 时需要回归聊天入口。

## 3. 原生层（`native/`）

Cargo workspace 成员固定为三个 crate，edition 2024，Rust 版本继承根目录 [rust-toolchain.toml](../rust-toolchain.toml)。

| 目录 | 职责 |
|---|---|
| `native/runtime-core` | APP 与 CLI 宿主共用的轻量执行器：进程、PTY、信号、执行记录与终端资源回收（`process.rs`、`pty.rs`、`session.rs`、`terminal.rs`）。不承载 Agent 协议适配。 |
| `native/local-bridge` | 唯一 Rust 后端。直接实现 CLI 回调适配（Claude/Codex/OpenCode/Antigravity Hub 的 stdio 与宿主）、loopback HTTP/WS 服务、组件下载与部署、认证、文件与执行服务。CLI 回调命令直接调用对应适配，不额外启动后端服务。 |
| `native/xtask` | 构建编排入口：`verify-elf`、`rust-android`、`rust-test`、`rust-validate`、`linux-server`、`native-executors`、`apk`。Android 交叉编译只走这里，不另建构建脚本。 |

其余原生相关目录：

- `native/proot/`：PRoot 执行器源码与来源锁定。
- `native/termux-jni/`：Termux JNI 组件。
- `native/native-executors-lock.json`：原生执行器版本与指纹锁定，供 `native-executors` 工作流复用预构建产物。

## 4. 运行链路

一次会话从启动到执行的主路径：

1. **启动装配**：`:app` 初始化 Application、导航与依赖；Rust 宿主与已启用 CLI 的必要准备并行，复用所选环境和组件绑定，各自反馈结果；不等待账户、额度等非运行必要信息。
2. **环境准备**：`core-platform` 的 `LinuxEnvironmentManager` 根据所选环境构造 guest 环境变量（`PATH`、`JAVA_HOME`、原生 Git 的 `GIT_*`、代理与 CA）、准备执行器与组件绑定。原生 Git 不再覆盖便携版路径变量，旧便携版残留由执行前 `env -u` 清理。
3. **连接后端**：`core-bridge` 建立与 `local-bridge` 的连接；托管型 daemon（如 `dsh web`、OpenCode 运行时）由 `RustManagedDaemon` 在 loopback 上管理，按 `runtimeId` 隔离，不互相停止。
4. **会话执行**：会话与操作绑定所属环境；发送复用原生连接、会话标识与已选配置，必要的每轮参数随原生请求传递，默认继承，不发空映射请求；工作目录变化通过原生操作或参数表达，外围读取不无条件阻塞发送。
5. **状态回传**：每项运行或任务状态由实际执行方维护，其他层消费结果并展示；保留必要的执行、连接、映射与资源清理，避免重复调度、状态机、探测和协议包装。

关键代码位置：

| 关注点 | 位置 |
|---|---|
| 环境与路径映射 | `core-platform/src/main/kotlin/ai/antigem/data/local/LinuxEnvironmentManager.kt` |
| 终端会话桥 | `core-platform/src/main/kotlin/ai/antigem/data/local/LocalTerminalBridge.kt` |
| 托管 daemon | `core-platform/src/main/kotlin/ai/antigem/data/local/RustManagedDaemon.kt` |
| Rust 宿主入口 | `native/local-bridge/src/main.rs`（参数表见 `--help`） |
| 原生执行器入口 | `native/runtime-core/src/main.rs` |

## 5. 持久化存储、附件与缓存职责边界

执行器、Linux 运行环境、Agent 进程、持久化数据与附件缓存严格按生命周期解耦：

| 层级 | 宿主路径 / 机制 | 生命周期与职责边界 |
|---|---|---|
| **执行器（PRoot / Crest / Burrow）** | 仅负责进程与 rootfs 虚拟化 | 不承载用户会话、认证或配置；切换执行器前释放当前环境绑定，不影响持久化数据。 |
| **Linux 运行环境（rootfs）** | `filesDir/linux-runtimes/<distro>/rootfs` | 可随时停止、重启、重装或备份；`/opt/agclio/agent-data`、`/opt/agclio/agent-cache` 与 `/root/.gemini` 通过 bind mount 挂载，且从 rootfs 快照与备份归档中排除。 |
| **Agent 进程与 CLI 安装** | `filesDir/components/`、`RustManagedDaemon` | 由 `LocalServerManager` 与 `local-bridge` 按 `runtimeId` 管理；升级 CLI 或重启进程不修改持久化数据目录结构。 |
| **持久化 Agent 数据** | `filesDir/agent-data/profiles/<profile>/{codex,claude,dsh,paseo,agy-home,xdg}` | 由 `AgentPersistentStorage` 统一分配并按 `profile` 隔离；通过 `CODEX_HOME`、`CLAUDE_CONFIG_DIR`、`DSH_HOME`、`PASEO_HOME`、`XDG_{CONFIG,DATA,STATE}_HOME` 与固定 guest 挂载点 `/opt/agclio/agent-data` 注入，原生数据读写完全由各 CLI 负责。宿主机侧写配置通过 `withAgentLock` 串行化；历史旧目录一次性无损迁移并写入完成标记后退出日常启动链路（SQLite `-wal`/`-shm`/`-journal` 仅随新迁移主库成对复制，禁止覆盖已有目标库）。 |
| **持久化聊天附件** | `filesDir/chat_attachments/blobs/` | 由 `AttachedFiles` 按 SHA-256 内容哈希去重，并同时受持久化会话引用表（`chat_uploads`）与内存草稿引用表（`draftHolds`）保护；仅在最后一条会话引用与草稿引用均释放后回收，孤立文件扫描遵守宽限期与活跃草稿保护。原生历史中已保存的附件按需预览，不重复持久化。 |
| **临时缓存与预览** | `cacheDir/{attachment-preview,image_cache,shared_open,bridge-media,agent-xdg-cache,...}` | 由 `CacheJanitor` 统一统计与清理；清理缓存绝不触碰持久化数据、有效附件、`lx/`、`linux-image-cache-v1/` 与 `rust-bridge-*.token`。当本地 CLI 或终端活跃运行时，安全清理自动跳过 `agent-xdg-cache` 及 60 秒内活跃中转文件。 |

### 聊天数据与附件

- 日常恢复会话统一走聊天侧栏；旧版副本的查看、导出及迁移与原生会话导入分开，入口收口不删除旧数据。全局指令与项目指令按作用域管理；候选路径、文件存在和 CLI 已加载是不同状态。
- APP 统一读取附件，按 CLI、会话、模型原生能力直接输入图片、音频、文本、文档或嵌入资源。仅在不支持原生输入、超出合理传输限制或用户需要实际文件时，通过现有文件服务提供准确所属环境路径，不插入多余隐藏路径提示。
- 手机直接输入的附件使用 APP 私有持久文件及现有会话引用；原生历史附件按需预览，不将私有路径交给 CLI、不因预览启动运行环境。保持真实失败反馈、传输限制和会话归属，不另建附件管理体系。

## 6. 版本与产物

| 文件 | 用途 |
|---|---|
| `version.json` | APK 版本：`version_code`（单调递增，作为 `versionCode`）、`version_name`、`release_tag`、`changelog`、`min_supported_version_code`、`is_critical` |
| `runtime.json` | Linux rootfs 运行环境清单：`runtime_version`、`release_tag`、`min_apk_version_code`、各架构产物的校验信息 |
| `native/native-executors-lock.json` | 原生执行器锁定指纹与发布标签 |

发布标签格式（按现有产物）：

- APK：`v<version_name>-zh-cn.<序号>`，例如 `v2.0.2-zh-cn.31`
- Linux 运行环境：`runtime-YYYY.MM.DD-arm64`
- 原生执行器：`native-executors-arm64-<指纹>`

应用内更新从 `soda101401-coder/Agclio` 的 releases 读取，版本清单来自 `raw.githubusercontent.com/soda101401-coder/Agclio/main/version.json`。

## 7. 修改指引

- UI 变更按 [UI Design System V1](ui-design-system-v1.md) 执行。
- 新增 Agent 能力：汇入 `:agent-providers` 的公共能力入口，不按 Agent 复制 UI 或匹配规则。
- 新增原生能力：在 `native/local-bridge` 对应适配中实现，不新建后端服务；执行类能力走 `native/runtime-core`。
- 结构调整：同步更新本文档与 `README.md` 的模块列表。
