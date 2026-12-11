# Agclio

Agclio 是 Android 上的 AI 编程工作区，可在手机的独立 Linux 环境或远程服务器使用 Agent、终端、编辑器、Git 和文件管理。

[下载安装包](https://github.com/soda101401-coder/Agclio/releases) · [用户手册](user_docs/README.md) · [服务器部署](docs/remote-server.md)

- 支持 Codex、Antigravity、Claude Code、OpenCode、DeepSeek DSH、Paseo，以及兼容 ACP v1 的自定义 Agent。
- 手机端可安装独立 Linux，使用 Crest、PRoot 或显式选择实验性 Burrow。旧 Termux / rooted chroot 不再作为新建运行环境；升级后先备份并检查旧资料，不要直接清除。
- 正式包名为 `ai.antigcn`，可与上游 `ai.antigem` 并存；两者不会自动共享数据。

## 项目文档

[开发准则](AGENTS.md) · [开发流程](docs/CONTRIBUTING.md) · [架构](docs/ARCHITECTURE.md) · [UI 标准](docs/ui-design-system-v1.md) · [构建](docs/build-zh-cn.md) · [签名](docs/SIGNING.md)

[GPLv3](LICENSE)
