# Agclio 架构

本文描述代码结构、模块依赖与运行链路，作为接手项目的第一份地图。规则约束以 [AGENTS.md](../AGENTS.md) 为准，构建步骤见 [build-zh-cn.md](build-zh-cn.md)，签名见 [SIGNING.md](SIGNING.md)。

## 1. 定位

Agclio 是面向 Android 的本地 AI 编程工作区：多智能体协同、Linux 运行环境、终端、代码编辑器与移动端开发工具集成在同一个 APP 内。自研生产代码只使用 Kotlin 与 Rust：

- **Kotlin**：Android 界面、应用业务、系统 API、宿主生命周期、运行环境与本地 CLI 组件管理。
- **Rust**：本地与远程公共后端、进程与连接管理、原生 CLI 协议适配及公共工具服务。

CLI 自身的认证、会话、权限、配置等能力以其原生接口和结果为准，APP 负责图形化展示，Rust 直接调用和适配。

## 2. 模块与依赖

Gradle 多模块工程，依赖方向自上而下，不允许底层反向依赖上层。

```
app
 ├─ feature-chat / feature-ide / feature-settings / feature-workspace
 │    └─ agent-paseo / agent-providers
 ├─ core-bridge ── core-platform ── core-prefs ── core-domain
 ├─ core-designsystem / core-navigation / core-ui-components / core-terminal-view
 └─ core-protocol / protocol-agy-proto / core-ui-resources / termux-am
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
| `:termux-am` | `third_party` 子模块（[TermuxAm](https://github.com/termux/TermuxAm)），用于 Termux:AM 启动；随 APK 构建 | 无 |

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

1. **启动装配**：`:app` 初始化 Application、导航与依赖；不等待账户、额度等非运行必要信息。
2. **环境准备**：`core-platform` 的 `LinuxEnvironmentManager` 根据所选环境构造 guest 环境变量（`PATH`、`JAVA_HOME`、原生 Git 的 `GIT_*`、代理与 CA）、准备执行器与组件绑定。原生 Git 不再覆盖便携版路径变量，旧便携版残留由执行前 `env -u` 清理。
3. **连接后端**：`core-bridge` 建立与 `local-bridge` 的连接；托管型 daemon（如 `dsh web`、OpenCode 运行时）由 `RustManagedDaemon` 在 loopback 上管理，按 `runtimeId` 隔离，不互相停止。
4. **会话执行**：会话与操作绑定所属环境；发送复用原生连接、会话标识与已选配置，必要的每轮参数随原生请求传递，默认继承。
5. **状态回传**：每项运行或任务状态由实际执行方维护，其他层消费结果并展示。

关键代码位置：

| 关注点 | 位置 |
|---|---|
| 环境与路径映射 | `core-platform/src/main/kotlin/ai/antigem/data/local/LinuxEnvironmentManager.kt` |
| 终端会话桥 | `core-platform/src/main/kotlin/ai/antigem/data/local/LocalTerminalBridge.kt` |
| 托管 daemon | `core-platform/src/main/kotlin/ai/antigem/data/local/RustManagedDaemon.kt` |
| Rust 宿主入口 | `native/local-bridge/src/main.rs`（参数表见 `--help`） |
| 原生执行器入口 | `native/runtime-core/src/main.rs` |

## 5. 版本与产物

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

## 6. 修改指引

- 新增 UI：先读 [ui-design-system-v1.md](ui-design-system-v1.md)，复用公共组件，提交前跑 `scripts/check_ui_design_system.py --base <基线条目>`。
- 新增 Agent 能力：汇入 `:agent-providers` 的公共能力入口，不按 Agent 复制 UI 或匹配规则。
- 新增原生能力：在 `native/local-bridge` 对应适配中实现，不新建后端服务；执行类能力走 `native/runtime-core`。
- 结构调整：同步更新本文档与 `README.md` 的模块列表。
