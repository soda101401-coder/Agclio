# Agclio: Native Android ACP client and AI coding workspace

[简体中文](README.md) · [First launch](user_docs/01-getting-started-and-onboarding.md) · [User guide](user_docs/README.md)

**Connect different coding agents on your phone. See what they ran, review their edits and run tests in one workspace.** Agclio is a native Android [Agent Client Protocol (ACP) v1](https://agentclientprotocol.com/protocol/v1/overview) client and AI coding workspace with local Linux, a code editor, a terminal and Git. Running a CLI on the phone does not require root or a separate computer.

## From chat to commit

- **Connect the agent you already use.** Pick a compatible agent from the [official ACP Registry](https://agentclientprotocol.com/get-started/registry) or add your own ACP launch command without waiting for a separate app integration.
- **See what the agent is doing.** Expand tool calls and execution history in chat. When an agent requests permission, review the action before allowing or denying it.
- **Check the changes on your phone.** Open the same project in the editor, review Git diffs, run tests in the Linux terminal, then decide what to commit. Configure [MCP servers](user_docs/09-mcp-servers-and-tools.md), [skills and plugins](user_docs/10-plugins-and-skills.md) for the agents that support them.

## Agent and connection compatibility

| Connection | What works |
| --- | --- |
| Custom ACP v1 | In settings, open **ACP agents → Add custom agent** and enter a launch command. The agent must run in the selected Linux environment and complete the v1 handshake over [standard input/output (stdio)](https://agentclientprotocol.com/protocol/v1/transports). |
| Official ACP Registry | Browse the registry and install packages that match the current environment. Being listed does not make an agent runnable on every phone: architecture, Linux libraries, dependencies and sign-in methods matter. |
| Built-in agent integrations | Codex, Antigravity (AGY), Claude Code, OpenCode and DeepSeek Harness (DSH). Connection modes and capabilities vary by agent. Paseo has a separate connection. |
| Your own Linux server | Connect to an [Agclio service over SSH](docs/remote-server.md). The custom ACP entry does not take arbitrary HTTP, WebSocket or TCP endpoints. |

## Installation

**No public Android APK yet.** The runtime and executor archives on [GitHub Releases](https://github.com/soda101401-coder/Agclio/releases) are not Android installers.

The APK targets **ARM64 devices running Android 15 (API 35) or later**. If you have a test build, follow [First launch](user_docs/01-getting-started-and-onboarding.md) to choose a runtime, install and sign in to one agent, and open a project.

## FAQ

**Does ACP support mean access to every model?** ACP connects the app to agents, not directly to model APIs. Models, reasoning levels, modes and approval options depend on the agent, the signed-in account and the integration. They are not the same across all agents.

**Does local Linux mean the model runs offline?** No. The CLI can run on the phone and still use a model over the network. The built-in editor, Git and terminal do not require a running model.

**Can I connect to an ACP server that only gives me a network address?** The custom agent entry takes a stdio launch command, not a network endpoint. Implementations that only support the v2 preview are also outside the current v1 integration.

## Development and attribution

[Contributing](docs/CONTRIBUTING.md) · [Development rules](AGENTS.md) · [Architecture](docs/ARCHITECTURE.md) · [UI standards](docs/ui-design-system-v1.md) · [Build](docs/build-zh-cn.md) · [Signing](docs/SIGNING.md) (in Chinese)

Agclio is an independent derivative of [AntiGem](https://github.com/antigem/antigem), licensed under [GPLv3](LICENSE). Third-party components retain their own licenses and notices, including [Kyant Backdrop](third_party/backdrop/README.md), [Lobe Icons](third_party/lobe-icons/LICENSE) and [Simple Icons](third_party/simple-icons/NOTICE.md).
