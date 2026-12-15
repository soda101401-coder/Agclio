# Agclio：Android 原生 ACP 客户端与 AI 编程工作区

[English: Android ACP client & AI coding workspace](README.en.md) · [首次使用](user_docs/01-getting-started-and-onboarding.md) · [用户手册](user_docs/README.md)

**把不同的 AI 编程 Agent 接到手机上，在同一个工作区看执行、审改动、跑测试。** Agclio 是 Android 原生的 [Agent Client Protocol（ACP）v1](https://agentclientprotocol.com/protocol/v1/overview) 客户端，也是一套带本机独立 Linux、代码编辑器、终端和 Git 的 AI 编程工作区。本机运行 CLI 不用 Root，也不必给手机配一台电脑。

## 从聊天到提交

- **接入你已经在用的 Agent。** 可以从 [ACP 官方目录](https://agentclientprotocol.com/get-started/registry)挑选兼容的 Agent，也可以添加自己的 ACP 启动命令，不必等 App 为每家单独做页面。
- **知道 Agent 在做什么。** 在聊天里展开工具调用和执行记录；收到权限请求时，先看操作再决定允许或拒绝。
- **在手机上把改动验完。** 打开同一个项目，在编辑器和 Git 里看差异（diff），用 Linux 终端跑测试，再决定是否提交。需要加工具时，为支持的 Agent 配置 [MCP 服务](user_docs/09-mcp-servers-and-tools.md)与[技能、插件](user_docs/10-plugins-and-skills.md)。

## Agent 与连接兼容性

| 接入方式 | 适用范围 |
| --- | --- |
| 自定义 ACP v1 | 在设置的 **ACP 智能体 → 添加自定义智能体** 中填写启动命令。Agent 必须能在所选 Linux 环境运行，并通过 [标准输入输出（stdio）](https://agentclientprotocol.com/protocol/v1/transports)完成 v1 握手。 |
| ACP 官方目录 | 可浏览官方条目并安装适配当前环境的发行包。目录里有名字不等于手机上就能运行；架构、Linux 库、依赖与认证方式都可能影响接入。 |
| 内置 Agent 接入 | Codex、Antigravity（AGY）、Claude Code、OpenCode、DeepSeek Harness（DSH）。各家可用的连接方式与能力不同；Paseo 是单独的连接入口。 |
| 自有 Linux 服务器 | 可通过 [SSH 连接 Agclio 服务](docs/remote-server.md)。这不等于自定义 ACP 入口能直连任意 HTTP、WebSocket 或 TCP 服务。 |

## 安装

**还没有公开的 Android APK。** [GitHub Releases](https://github.com/soda101401-coder/Agclio/releases) 上的运行环境与执行器归档不是安装包。

安装包面向 **Android 15（API 35）及以上、ARM64** 设备。已有测试包时，按[首次使用](user_docs/01-getting-started-and-onboarding.md)选择运行环境，安装并登录一个 Agent，再打开项目。

## 常见问题

**“支持 ACP”是不是支持所有模型？** ACP 连接的是 Agent，不是直接调用模型的 API。可用模型、推理档位、运行模式和审批选项由该 Agent、登录账号及实际接入方式决定；不承诺每个 Agent 的能力一致。

**本机 Linux 意味着模型离线吗？** 不是。CLI 可以在手机上运行，模型仍可能通过网络由服务商提供。内置 Git、编辑器和终端不依赖模型运行。

**只提供网络地址的 ACP 服务能直接连吗？** 自定义入口接受 stdio 启动命令，不接受仅提供网络端点的 Agent；只有 v2 预览版的实现也不在当前 v1 接入范围内。

## 开发与来源

[参与开发](docs/CONTRIBUTING.md) · [开发规则](AGENTS.md) · [架构](docs/ARCHITECTURE.md) · [UI 标准](docs/ui-design-system-v1.md) · [构建](docs/build-zh-cn.md) · [签名](docs/SIGNING.md)

Agclio 基于 [AntiGem](https://github.com/antigem/antigem) 独立开发，采用 [GPLv3](LICENSE)。第三方组件保留各自的许可与声明，例如 [Kyant Backdrop](third_party/backdrop/README.md)、[Lobe Icons](third_party/lobe-icons/LICENSE) 和 [Simple Icons](third_party/simple-icons/NOTICE.md)。
