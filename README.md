<div align="center">

<img src="docs/readme/icon.svg" alt="Agclio 图标" width="104">

# Agclio

**面向 Android 的本地 AI 编程工作区：多智能体协同、Linux 运行环境、终端、代码编辑器与移动端开发工具，一站集成。**

[![Kotlin](https://img.shields.io/badge/Kotlin-Jetpack%20Compose-7F52FF?style=flat-square&logo=kotlin&logoColor=white)](https://developer.android.com/jetpack/compose)
[![Rust](https://img.shields.io/badge/Local%20Backend-Rust-000000?style=flat-square&logo=rust&logoColor=white)](https://www.rust-lang.org/)
[![License](https://img.shields.io/badge/License-GPLv3-blue?style=flat-square)](LICENSE)
[![Releases](https://img.shields.io/github/v/release/soda101401-coder/Agclio?style=flat-square&label=Releases)](https://github.com/soda101401-coder/Agclio/releases)

[下载安装包](https://github.com/soda101401-coder/Agclio/releases) · [用户手册](user_docs/README.md)

</div>

> [!IMPORTANT]
> **Agclio 独立安装说明**：应用包名为 **`ai.antigcn`**，数据目录独立。

---

## 分支说明

- **`main`**：本仓库（`soda101401-coder/Agclio`）的共同开发主线。协作与发布边界见 [AGENTS.md](AGENTS.md)。
- 开发仓库、发布渠道与应用内更新统一指向 `soda101401-coder/Agclio`；旧开发账号已停用，不再作为基线或发布来源。

---

## 核心能力

### 1. 多智能体与统一协议
- **多 Agent 支持**：内置 Antigravity（AGY）、Claude Code、OpenCode、Codex 与 Paseo。
- **ACP 协议接入**：支持标准 ACP v1 stdio 协议与自定义 ACP Provider，可按 Agent 独立切换原生或 ACP 执行协议。
- **Paseo 协同**：支持本地 Daemon 自动发现与连接、多 Host 切换、默认模型/Profile 配置及工作区/团队协同。
- **上下文与记忆**：支持全局上下文（内置运行环境说明 + 自定义指令）、Agent 原生学习与记忆、可检索的公共记忆和历史归档、全局及项目知识分发、自定义斜杠命令。公共记忆由用户选择后发布原生索引，按需读取 Markdown 正文；全局与项目、运行环境分别隔离，保留各 CLI 自身的记忆机制，不在发送时重复注入或自动同步历史。

### 2. 运行环境与终端
- **Termux 环境**：提供本地命令行执行、`pkg` 包管理与工具安装。
- **独立 Linux 环境**：支持发行版安装及 Crest、PRoot 执行器，CLI 可在兼容环境间复用；保留已有 Ubuntu chroot 支持。
- **远程服务器**：支持通过 HTTP / SSH 隧道连接外部主机运行智能体。
- **内置终端**：支持多标签、SSH、字体/光标/配色/滚动缓冲区自定义。

### 3. 移动开发与设备工具
- **开发环境**：通过所选 Linux 环境、共享工具及用户安装的工具链进行开发和构建。
- **设备自动化与调试**：集成无线调试 ADB 连接、Android 自动化无障碍控制、GitHub CLI 与 Termux:API。

### 4. 工作区与扩展生态
- **多工作区视图**：聊天、代码编辑器（IDE / Git 视图）、文件管理、运行面板。
- **扩展系统**：支持全局与 Agent 作用域的 MCP 服务器、Skills及 Agent 原生 Plugins。
- **数据安全**：提供项目检查点（文件级回退预览）、环境与聊天备份恢复、防卸载/防清除数据保护。

---

## 设置系统信息架构

设置按现有功能组织，主要入口包括：

1. **外观**：主题模式、主题库、聊天字号滑块与实时预览、桌面终端图标
2. **聊天**：工具步骤折叠、按工作区归类历史、全局上下文、Agent 记忆、斜杠命令、STEM 与图表渲染
3. **通知与反馈**：任务完成振动反馈、系统通知权限管理
4. **Agent**：已启用 Agent 管理、ACP 协议与自定义 Provider、各启用 Agent 与 Paseo 专属配置
5. **运行环境**：本机 Linux/Termux 与远程服务器、环境安装和共享工具
6. **扩展**：MCP、Skills & Plugins
7. **终端**：终端字体、光标、配色、缓冲区与 SSH
8. **开发工具**：GitHub、ADB 连接、Android 自动化、Termux:API
9. **数据与安全**：备份与恢复、项目检查点、数据保护
10. **关于**：应用版本、检查更新、更新日志与项目仓库

**找历史或指令：**继续对话用[聊天侧栏](user_docs/02-chat-and-ai-conversations.md)；「记忆与历史记录 → 已保存聊天」管理旧版档案，不是第二个会话列表。OpenCode 原生 JSON 归档在 OpenCode 设置导入。全局指令在[聊天设置](user_docs/13-settings-reference.md#4-chat-history-context-and-instructions)，项目指令在项目选择器，作用域不同。

---

## 模块化工程结构

自研生产架构采用 Kotlin + Rust：Kotlin 负责 Android UI、应用业务、系统 API、宿主生命周期、运行环境与本地 CLI 组件管理；Rust 负责 CLI 执行与原生协议适配、必要的进程和连接管理，以及可复用的文件、Git、持久化等底层服务。APP 统一管理工作区、文件、编辑器、预览、备份、扩展和用户操作；共享项目文件服务独立于 Agent CLI 启动及登录状态。本地 APK 与受管 SSH 服务统一使用 Rust Bridge；旧 Go 工程从现行源码树退役，历史实现可通过 Git 历史查阅。保留已部署旧服务器的协议兼容，远程功能与真机验收仍按实际结果记录。第三方原生组件、用户开发工具及必要构建验证脚本独立于自研生产语言约束。

项目采用多模块 Gradle 架构，职责边界清晰：

- **核心层**：`:core-domain`、`:core-prefs`、`:core-platform`、`:core-bridge`
  - `:core-platform` 统一 Android 系统能力、运行环境、路径映射与 SSH 等网络能力及 Android 宿主回调；`:core-bridge` 统一后端连接、应用侧协议适配与数据转换；`:core-prefs` 独立维护用户设置和持久化配置。
- **协议与 Agent 层**：`:core-protocol`、`:protocol-agy-proto`、`:agent-paseo`、`:agent-providers`
- **UI 基础层**：`:core-ui-resources`、`:core-designsystem`、`:core-navigation`、`:core-ui-components`、`:core-terminal-view`
- **功能模块层**：`:feature-chat`、`:feature-settings`、`:feature-ide`、`:feature-workspace`
- **宿主壳工程**：`:app`
- **第三方子模块**：`:termux-am`（TermuxAm，随 APK 构建）

完整的模块依赖、原生层职责与运行链路见 [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md)；开发环境、提交规范与验证矩阵见 [docs/CONTRIBUTING.md](docs/CONTRIBUTING.md)。

---

## 开源许可

本项目基于 [GPLv3](LICENSE) 协议开源。
