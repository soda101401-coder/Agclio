# AGY CLI 功能覆盖与验收

基准：官方 AGY CLI 1.5.20 发布说明（2026-11-29）、当前 CLI Reference、ACP v1 协议；实际设备安装版本必须另行记录，不把文档能力视为已验证返回值。目标是完整功能可达，优先在统一前端呈现原生数据和操作；仅当 CLI 无结构化接口时保留真实 TUI。不得模拟模型、权限、执行结果、历史或额度；不为终端专属交互重复实现 TUI。

AGY Hub 是长期保留的可选兼容协议，既有会话与用户明确选择保持原所有权；ACP 与 Hub 各自按真实协议管理会话，不合并或转换未经验证的历史。新会话优先采用官方 ACP（在受支持的本地环境）。

## 原生优先与额度约束

- AGY 使用官方默认 `agy acp`（仅传入有明确用途的官方参数），不附加 `--agent`、软件侧工具或系统提示。官方内置 Agent、Rules、Skills 作为功能扩展路径。AGY Hub 独立保留兼容；自定义 AGY provider 不再作为执行选项，旧配置与历史保留，不自动转换原生会话。其他 Agent 的自定义 ACP 能力不受此约束。
- 官方 AGY 本身管理模型调用、原生工具、子 Agent、后台任务、上下文和权限。前端呈现真实事件、传送用户操作，不自行编排额外模型请求。
- MCP 优先通过官方 `/mcp`、`~/.gemini/config/mcp_config.json`、工作区 `.agents/mcp_config.json` 和原生插件管理；不删除用户原生配置。已有共享 MCP 分配仍保存在目录内，不再通过软件侧 ACP 注入；内置 AGY 的 session/new、load、resume 始终传递空 mcpServers，由 CLI 加载原生配置。未迁移到原生文件的分配不自动生效。
- 原样传递用户输入和官方斜杠命令，不展开应用自定义命令，不自动重发旧历史。原生会话保持工作目录绑定；扩展工作目录依实际支持的官方命令处理，或新建独立会话。曾由旧版自动建立替代会话的本地历史仍保留，不伪装为当前原生上下文。
- 配置发现只使用无模型调用的官方 CLI 子命令、原生文件或实际会话声明。已移除通过额外模型请求探测工具目录及第三方工具过滤 metadata；权限由官方规则处理。旧过滤记录仅供核对，涉及旧限制的会话需用户确认改用原生权限后方可执行，不能静默放宽权限。
- 原生插件、Skills、Rules、Hooks 和子 Agent 仍须逐项核对官方接口与前端入口。没有结构化接口的功能保留真实 TUI，不通过模型代执行配置操作。
- 官方仓库 issue #1890 中，协作者于 2026-11-27 确认自定义 Agent（包括插件 Agent 及其子 Agent）的较高额度计费是有意设计，默认与内置 Agent 计费不变，建议使用 Rules（AGENTS.md/GEMINI.md）或 Skills 扩展默认 Agent。报告中的约 4 倍为特定版本、模型与测试条件下的实测，不将其视为所有请求的固定倍率。禁止为实现功能改走自定义主 Agent 或自定义 Agent 编排。

依据：
- https://antigravity.google/docs/ide/extensions/acp
- https://antigravity.google/docs/cli/mcp/
- https://antigravity.google/docs/customization-discovery/
- https://antigravity.google/docs/learn/context-and-tokens/
- https://github.com/google-antigravity/antigravity-cli/issues/1890

## 官方管理接口优先级

1. 优先使用 ACP 的能力声明、结构化事件和标准会话操作。
2. ACP 不提供的能力，调用官方 CLI 非模型子命令或原生配置，将真实结果接入前端。不得通过额外 prompt 模拟配置或后台管理。
3. 官方结构化接口不能满足时，使用已有 Hub 兼容能力（仅限身份及功能可确认的会话，不为调用而转换会话或另启模型）。
4. Hub 也不能提供时，开放官方 TUI。

插件：本地 AGY ACP 的 Skills & Plugins 入口改为官方 `agy plugin list --json`，展示实际版本、来源、启用状态及 skills/agents/rules/mcpServers/hooks 名称；安装限定 `@antigravity-plugins-official`，启停和卸载通过官方子命令，操作前后读取实际清单核对结果。其他协议继续使用已有 Hub 页面。独立 Skills、Rules、Hooks 已接入原生文件编辑；CLI 有效列表仍使用官方接口或终端；不能把插件内组件清单当作全部工具目录。尚无证据表明 ACP 提供完整工具定义枚举，不能通过猜测工具名或额外模型请求补齐。已删除手动模型探测入口及其实现。

TUI：依据官方 CLI Reference，启动指定会话使用 `--conversation <id>`；AGY ACP 与 TUI 同会话交接仍待设备验证，当前 ACP 入口仍启动独立 TUI。不要在 ACP 活跃时并行接管同一原生会话。

官方参考：https://antigravity.google/docs/plugins 、https://antigravity.google/docs/cli/reference 、https://antigravity.google/docs/ide/extensions/acp 。

原生配置：本地 AGY ACP 的 MCP 与 Commands & Permissions 入口读取当前运行环境官方全局 `~/.gemini/config/mcp_config.json` 和 `~/.gemini/antigravity-cli/settings.json`。展示配置服务器、传输类型、启用配置（不冒充实时连接状态），以及官方权限/执行模式/沙箱/AI Credits/队列等键和权限规则数量。完整文件编辑经用户确认、语法校验、版本指纹检查、私有临时文件替换及重新读取验证；MCP 支持 JSONC，不重写注释或未知字段，不通过模型修改配置，不启动额外 MCP 客户端。保存后是否加载由 CLI 确认。当前支持全局与明确选择的当前工作区 MCP 配置、原生文件编辑与摘要；逐项结构化编辑和实时 MCP 状态仍待接入，保留官方 TUI；Hub 模式继续使用原页面。

原生工具定义：官方 headless stream-json 的 init.tools 是工具名称，不是完整参数 schema。删除 agy -p 'ping' 探测、静态工具名称及第三方 _meta.antigravity.disabledTools 注入。官方 MCP 的 disabled/disabledTools/enabledTools 与权限规则分别管理服务器工具可见性和执行授权，不能当成内置工具全局关闭接口。尚未找到官方 ACP 内置工具定义枚举；不构造替代目录。原生工具入口复用 settings.json 权限配置和官方文档；旧过滤存储及历史会话字段保留供核对，按运行环境明确确认迁移，未确认的旧限制阻止 ACP 执行。官方权限面板 /permissions 作为原生交互入口。

官方定义：https://antigravity.google/docs/settings?tab=cli 、https://antigravity.google/docs/mcp?tab=cli 、https://antigravity.google/docs/permissions?tab=cli 、https://antigravity.google/docs/cli/headless/ 、https://antigravity.google/docs/customization-discovery?tab=cli 。

原生扩展：Skills & Plugins 页面分为官方插件及原生扩展。按官方全局目录与明确选择的当前工作区读取一层 Skills/Rules，支持查看、编辑、新建相应 Markdown 文件；同时管理 AGENTS.md、GEMINI.md、hooks.json、skills.json、rules.json 和当前工作区 MCP 配置。复用原生配置读写器、环境/目标路径绑定、版本指纹与保存后核对；不执行 Hook，不生成自定义 Agent，不自动发 prompt。Hooks 摘要仅表示配置事件及启用值，不代表运行状态。Markdown 保留原文，由 CLI 验证 YAML frontmatter 和激活条件。发现清单由 AGY 解释，不另造继承、冲突裁决或有效技能枚举。标准目录列表不包含内置、插件、父目录及 manifest 引入的所有组件；准确的有效列表仍由官方 /skills、/hooks、/mcp 及 ACP 动态命令确认。/skills reload 为官方刷新路径。暂不支持删除整个技能目录、辅助资源编辑、父目录自动遍历和自定义 Agent 创建；这些不作为前端完整覆盖声明。参考 https://antigravity.google/docs/customization-discovery?tab=cli 、https://antigravity.google/docs/rules/ 、https://antigravity.google/docs/hooks?tab=cli 、https://antigravity.google/docs/skills 。

## 路径与状态

| 功能域 | 当前实现 / 下一步 | 交付边界 |
| --- | --- | --- |
| 账号与模型 | ACP initialize/auth、会话 configOptions、model/mode/effort 选择、/usage JSON；复用原有账号和额度界面 | 已有源码，真实账号、全部模型、各档位、重置窗口、API key 无额度场景需实测 |
| 消息与执行 | ACP prompt/cancel/steering、文本/思考、工具输入输出、审批、附件能力协商 | 已有源码，原生错误、停止、后台工作与输出完整性待实测 |
| 计划、差异、用量 | ACP plan、tool content diff、有序结构化块、usage_update 与 prompt usage、会话累计接统一组件 | 本轮接入，按返回字段区分未知值；单轮累计范围和缓存/思考重叠待实测 |
| 动态命令 | available_commands_update 提供名称、描述、参数提示；只将已协商命令送当前 ACP 会话 | 本轮补全元数据，逐命令确认官方支持；未声明命令不视作 ACP 可执行 |
| 会话管理 | 新建、已有会话 load/resume、应用本地归档/名称及记录；官方 session/list 分页读取已接入 AGY ACP 账号页的主动同步，导入到现有历史列表；session_info_update 标题与时间、current_mode_update 已接入 | 仅导入支持 load 且账号、环境与 cwd 可确认的会话；真实历史恢复待验收，fork/rewind/delete 与 conversations list/clean/compact 待核查，危险操作需确认，不将本地删除当原生删除 |
| 上下文管理 | 实时窗口使用已映射；/compact、/context 只依据动态声明及原生返回 | 待核实压缩通知、阈值、详细 token 分类；不能用独立新会话的数据替代当前会话 |
| 用户问答 | session/request_permission 保留；AGY 交互会话声明 elicitation.form，通过 elicitation/create 接入公共请求框架及单选、多选、文本、数字、布尔表单，提交前验证并按原请求返回 accept/decline/cancel | 不声明 URL 模式；暂不处理请求级表单或含 pattern 的 schema，拒绝不支持及凭据字段；真实 AGY ask_question 与后台取消待验收 |
| Agent 与后台任务 | 现有工具输出与后台唤醒事件已接入 | 待查实际 subagent/task 协议、状态、日志、切换、取消；/agents、/tasks、/swarm board 原生 TUI 保底 |
| 配置与权限 | 复用现有运行环境、官方 Agent 设置与权限；删除客户端工具过滤及探测，不注入软件侧 MCP，仅使用原生配置 | 原生全局 settings.json 摘要及确认编辑已接入；逐项控件、作用域、实际权限效果与 CLI 加载待验证 |
| 扩展 | 原生插件及 Skills/Rules/Hook 管理优先；SharedMcpManager 保留已有目录与 Hub 配置兼容，不向 AGY ACP 注入工具；插件 Agent 不作为应用功能执行路线 | 官方插件命令、全局及当前工作区 MCP、Skills/Rules/Hooks 标准路径和发现清单已接入；有效加载列表、逐项控件及实际运行状态待验收；保留用户私有设置 |
| 文件与工作区 | ACP 工具路径、附件及文件差异，复用 IDE/Git 和工作区 | 待验收 /add-dir、/open、/codesearch、/diff、/artifact；原生审阅能力不等同于文件浏览 |
| 推理与任务命令 | /plan、/goal、/grill-me、/boost、/btw、/learn、/schedule、/swarm、/teamwork、/run-workflow、/browser、/agy-customizations、/antigravity-guide | 按实际 ACP 命令及能力逐一接入；需要终端专属面板的保留真实终端入口；不能自行模拟调度、团队或浏览器 |
| 交互与外观 | 官方 TUI 的 /help、/config、/keybindings、/statusline、/title、/copy、/voice、/feedback、/changelog、/remote-control、/exit、全屏/编辑快捷键 | 现有 Android 同义操作优先复用；终端专属配置及操作保留 TUI，前端缺失能力必须明确标记；远程控制、语音、信用额度等另按实际原生接口核实 |

## 验收次序

1. ACP 真机：登录、真实模型/档位、消息、计划、工具输出、diff、审批、取消、后台唤醒、上下文和统计。
2. 原生会话操作：目录、同一会话恢复、分叉、重命名、回退、管理；建立 ACP 与 TUI 的真实会话身份映射。
3. 配置与扩展：优先现有 Agent 管理和官方配置/CLI 命令，不另造管理库。
4. 官方全部命令逐项核对：能结构化执行者在统一聊天或对应设置页操作；仅 TUI 可执行者明确提供原生入口及操作说明，当前独立终端不是同会话交接的验收通过。
5. 每项记录实际 CLI 版本、能力声明、请求与返回样本（去除凭据）、前端入口、操作结果与失败处理。源码覆盖、测试通过与真机通过分开登记。

参考：
- https://antigravity.google/docs/cli/reference
- https://antigravity.google/docs/cli/acp/
- https://github.com/google-antigravity/antigravity-cli/releases/tag/1.5.20
- https://github.com/agentclientprotocol/agent-client-protocol/tree/main/docs/protocol/v1
- https://github.com/agentclientprotocol/acp-tck

已接入结构化事件投影及原生扩展管理源码，移除旧工具探测、静态目录及第三方过滤协议。未构建、未运行测试、未完成真机验收；不宣称 AGY 全功能已完成。
