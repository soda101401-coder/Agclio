<div align="center">

<img src="docs/readme/icon.svg" alt="Agclio 图标" width="104">

# Agclio

**面向 Android 的本地 AI 编程工作区：多智能体协同、原生 Linux 终端、代码编辑器、可控浏览器与移动端开发工具链，一站集成。**

[![Kotlin](https://img.shields.io/badge/Kotlin-Jetpack%20Compose-7F52FF?style=flat-square&logo=kotlin&logoColor=white)](https://developer.android.com/jetpack/compose)
[![Rust](https://img.shields.io/badge/Local%20Backend-Rust-000000?style=flat-square&logo=rust&logoColor=white)](https://www.rust-lang.org/)
[![License](https://img.shields.io/badge/License-GPLv3-blue?style=flat-square)](LICENSE)
[![Releases](https://img.shields.io/github/v/release/Soda14615/Agclio?style=flat-square&label=Releases)](https://github.com/Soda14615/Agclio/releases)

[下载安装包](https://github.com/Soda14615/Agclio/releases) · [插件开发文档](extension_docs/README.md) · [用户手册](user_docs/README.md)

</div>

> [!IMPORTANT]
> **Agclio 独立安装说明**：应用包名为 **`ai.antigcn`**，数据目录独立。

---

## 分支说明

- **`main`**：Agclio 独立仓库起始主干，基于最新 UI 重设计、设计系统、导航架构、设置精简与遥测能力整合构建。

---

## 核心能力

### 1. 多智能体与统一协议
- **多 Agent 支持**：内置 Antigravity（AGY）、Claude Code、OpenCode、Codex 与 Paseo。
- **ACP 协议接入**：支持标准 ACP v1 stdio 协议与自定义 ACP Provider，可按 Agent 独立切换原生或 ACP 执行协议。
- **Paseo 协同**：支持本地 Daemon 自动发现与连接、多 Host 切换、默认模型/Profile 配置及工作区/团队协同。
- **上下文与记忆**：支持全局上下文（内置运行环境说明 + 自定义指令）、跨对话 Agent 记忆、可检索的历史归档与自定义斜杠命令。

### 2. 运行环境与终端
- **本机原生 Linux 环境**：基于内置 Termux 运行时（无需 proot），支持 `pkg` 包管理与离线部署。
- **Ubuntu chroot（可选）**：支持在已 Root 设备上管理 Ubuntu chroot 运行环境。
- **远程服务器**：支持通过 HTTP / SSH 隧道连接外部主机运行智能体。
- **内置终端**：支持多标签、SSH、字体/光标/配色/滚动缓冲区自定义及悬浮终端检查器。

### 3. 移动开发、逆向与设备工具
- **Android 开发环境**：支持在手机本地构建 Kotlin / Compose、Flutter 与 React Native 项目，状态驱动管理组件安装、更新与健康检查。
- **REA（逆向工程工具链）**：支持 APK、Flutter、React Native 与原生二进制分析及工具分组管理。
- **设备自动化与调试**：集成无线调试 ADB 连接、Android 自动化无障碍控制、GitHub CLI 与 Termux:API。

### 4. 工作区与扩展生态
- **多工作区视图**：聊天、代码编辑器（IDE / Git 视图）、文件管理、运行面板、笔记。
- **扩展系统**：支持全局与 Agent 作用域的 MCP 服务器、Skills、Plugins 与自定义 AntiGem 插件。
- **数据安全**：提供项目检查点（文件级回退预览）、环境与聊天备份恢复、防卸载/防清除数据保护。

---

## 设置系统信息架构

设置系统经重构收敛为 **11 个一级分类**：

1. **外观**：主题模式、主题库、聊天字号滑块与实时预览、桌面终端图标
2. **聊天**：工具步骤折叠、按工作区归类历史、全局上下文、Agent 记忆与归档、斜杠命令、STEM 与图表渲染
3. **通知与反馈**：任务完成振动反馈、系统通知权限管理
4. **Agent**：已启用 Agent 管理、ACP 协议与自定义 Provider、各启用 Agent 与 Paseo 专属配置
5. **运行环境**：本机（AntiGem / Ubuntu chroot）与远程服务器切换、环境安装与高级参数
6. **扩展**：自定义 AntiGem 插件、全局 MCP、全局 Skills & Plugins
7. **终端**：终端字体、光标、配色、缓冲区与 SSH
8. **开发工具**：GitHub、ADB 连接、Android 自动化、REA、Android 开发、Termux:API
9. **数据与安全**：备份与恢复、项目检查点、数据保护
10. **高级与诊断**：网络检查器、性能悬浮 HUD、应用包与 Bridge 运行信息
11. **关于**：应用版本、检查更新、更新日志与项目仓库

---

## 模块化工程结构

自研生产架构以 Kotlin + Rust 为目标：Kotlin 负责 Android UI、系统 API 与宿主生命周期，Rust 负责公共后端、Linux 运行管理、进程监管、协议、持久化和工具服务。本地 APK 与受管 SSH 服务统一使用 Rust Bridge；旧 Go 工程从现行源码树退役，历史实现可通过 Git 历史查阅。保留已部署旧服务器的协议兼容，远程功能与真机验收仍按实际结果记录。第三方原生组件、用户开发工具及必要构建验证脚本独立于自研生产语言约束。

项目采用多模块 Gradle 架构，职责边界清晰：

- **核心层**：`:core-domain`、`:core-prefs`、`:core-network`、`:core-runtime`、`:core-device`、`:core-engine`、`:core-bridge-api`、`:core-bridge`
- **协议与 Agent 层**：`:protocol-acp`、`:protocol-paseo`、`:protocol-agy-proto`、`:core-agent-api`、`:agent-paseo`、`:agent-providers`
- **UI 基础层**：`:core-ui-resources`、`:core-ui-theme`、`:core-designsystem`、`:core-navigation`、`:core-ui-components`、`:core-terminal-view`
- **功能模块层**：`:feature-chat`、`:feature-settings`、`:feature-ide`、`:feature-files`、`:feature-run`、`:feature-notes`
- **宿主壳工程**：`:app`

---

## 开源许可

本项目基于 [GPLv3](LICENSE) 协议开源。
