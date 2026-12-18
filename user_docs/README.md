# Agclio User Guide

Start with [First launch](01-getting-started-and-onboarding.md). For errors, open [Troubleshooting](14-troubleshooting-and-diagnostics.md).

| I want to… | Guide |
| --- | --- |
| Set up Agclio on my phone | [First launch](01-getting-started-and-onboarding.md) |
| Chat, send files or find a conversation | [Chat](02-chat-and-ai-conversations.md) |
| Sign in or choose a model | [Agents & models](03-agents-and-models.md) |
| Edit, run or commit a project | [Editor & Git](04-projects-and-ide.md) |
| Use a shell or SSH | [Terminal](05-terminal-and-shell.md) |
| Open a development server on my phone | [Web preview](06-browser-and-web-preview.md) |
| Browse or import files | [Files](07-files-and-notes.md) |
| Connect GitHub | [GitHub](08-github-integration.md) |
| Connect tools or add skills | [MCP](09-mcp-servers-and-tools.md) · [Skills & plugins](10-plugins-and-skills.md) |
| Connect to a remote server | [Remote access](12-server-mode-and-remote-access.md) |
| Find a setting or manage backups | [Settings](13-settings-reference.md) |
| Look up a term | [FAQ](15-faq-and-glossary.md) |

### 本机 ACP 适配器

在当前 Linux 环境中用终端安装适配器，或从 Agclio 的 ACP 安装目录安装。进入 ACP 设置后，应用会自动检测已知启动命令和已全局安装的目录 npm 软件包，并显示在可用列表里。留在设置页时也可以手动重新检测。未收录的适配器可用「配置启动命令」设置。

### 本机组队

在新建的普通本机 Codex 聊天中，直接告诉 Agent 想如何分工。团队服务和成员可用时，Agent 可在原聊天里派工。子任务在同一工作区运行，需要审批时从父聊天状态点进对应原生会话。取消后等原生会话确认；重开原聊天可查看上次记录；状态待核对不代表已失败或已停止，App 不会自动重复派工或补发。

快捷面板的「运行方式」用于在可切换的草稿中选择「原生」或「Paseo」。AGY 的 Hub 和 ACP 在「连接方式」选择。模式、推理、权限和速度按当前 Agent 与模型支持的能力分行显示。Claude Code 从计划切回执行时恢复该会话原选的权限，也可在计划期间先选好执行权限。 可直接切换的「持续执行」和「后台继续」也在快捷面板中。Codex 的 `/plan`、快捷面板和计划状态条使用同一会话模式；`/plan 任务` 会按计划模式发送任务。Codex 的「下一轮速度」优先显示手动选择，否则显示当前会话或草稿工作区配置与模型目录确认的档位。快捷面板和 Codex 完整模型面板使用同一份速度状态。已生效档位按 CLI 回读显示；下轮选择与继承默认单独标注，不冒充已生效。Codex 草稿记住已选模型和推理档位，新聊天沿用此前保存的普通权限偏好；原生命名权限配置只用于当前会话。需要配置的 ACP 会话选项从输入框加号打开。支持 `/plan` 的 DSH 会话在快捷面板内切换执行和计划，Agent 预设独立选择。

可以在聊天中指定每个成员的职责。主 Agent 可以在派工时设置职责，也可以在子会话仍运行且支持接收跟进时调整这次分工。设置里的岗位模板单独保存。

Codex 聊天的子任务数量按实际创建的子 Agent 计算。等待结果、查询状态和发送消息会记录在执行过程里。

OpenCode 也可以作为子 Agent：在连接方式里手动选内置 ACP、权限设为「询问」，并在同一个项目成功发过一条消息。同一项目中仍连接且已成功执行过的多个模型可以分别列入候选，子会话启动时会核对所选模型；不回退到普通 OpenCode，也不会替你通过审批。

需要先隔离查看代码时，在 Git 工作台的 Worktrees 里点「创建审阅工作树」。它从当前提交开一个独立目录，不新建分支，也不派 Agent；「审阅」只显示与创建时提交的差异，不会自动合入或清理。

**设置 → Agent 团队**：为当前配置创建或编辑 Markdown 岗位，查看内容后手动启用。同步时如果职责文件已变更，需重新确认。现有自定义岗位供已登录、可用的 AGY ACP 使用；不添加账号、不改变审批方式，也不赋予新权限。
