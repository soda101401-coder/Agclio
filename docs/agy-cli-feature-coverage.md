# AGY CLI 功能覆盖与验收

基准：官方 AGY CLI 1.5.20 发布说明（2026-11-29）、当前 CLI Reference、ACP v1 协议；实际设备安装版本必须另行记录，不把文档能力视为已验证返回值。目标是完整功能可达，优先在统一前端呈现原生数据和操作；仅当 CLI 无结构化接口时保留真实 TUI。不得模拟模型、权限、执行结果、历史或额度；不为终端专属交互重复实现 TUI。

验收状态（2026-11-30）：七阶段主体源码已接入。本轮仅静态整改；除下文明确记载的既往独立 shell 冒烟检查外，未构建、未运行项目回归测试、未完成真机验收。

AGY Hub 是长期保留的可选兼容协议，既有会话与用户明确选择保持原所有权；ACP 与 Hub 各自按真实协议管理会话，不合并或转换未经验证的历史。新会话优先采用官方 ACP（在受支持的本地环境）。

## 原生优先与额度约束

- AGY 使用官方 `agy acp --disable-telemetry`（仅传入有明确用途的官方参数），不附加 `--agent`、软件侧工具或系统提示。官方内置 Agent、Rules、Skills 作为功能扩展路径。AGY Hub 独立保留兼容；自定义 AGY provider 不再作为执行选项，旧配置与历史保留，不自动转换原生会话。其他 Agent 的自定义 ACP 能力不受此约束。
- 官方 AGY 本身管理模型调用、原生工具、子 Agent、后台任务、上下文和权限。前端呈现真实事件、传送用户操作，不自行编排额外模型请求。
- MCP 优先通过官方 `/mcp`、`~/.gemini/config/mcp_config.json`、工作区 `.agents/mcp_config.json` 和原生插件管理；不删除用户原生配置。已有共享 MCP 分配仍保存在目录内，不再通过软件侧 ACP 注入；内置 AGY 的 session/new、load、resume 始终传递空 mcpServers，由 CLI 加载原生配置。旧分配不自动生效；共享 MCP 页面可显式将目录项分配至 AGY 官方全局或当前工作区文件。
- 原样传递用户输入和官方斜杠命令，不展开应用自定义命令，不自动重发旧历史。原生会话保持工作目录绑定；扩展工作目录依实际支持的官方命令处理，或新建独立会话。曾由旧版自动建立替代会话的本地历史仍保留，不伪装为当前原生上下文。
- 配置发现只使用无模型调用的官方 CLI 子命令、原生文件或实际会话声明。已移除通过额外模型请求探测工具目录及第三方工具过滤 metadata；权限由官方规则处理。旧过滤记录仅供核对，涉及旧限制的会话需用户确认改用原生权限后方可执行，不能静默放宽权限。
- 原生插件、Skills、Rules、Hooks 和子 Agent 的已接入入口及验收边界见下文。没有结构化接口的功能保留真实 TUI，不通过模型代执行配置操作。
- 官方仓库 issue #1890 中，协作者于 2026-11-27 确认自定义 Agent（包括插件 Agent 及其子 Agent）的较高额度计费是有意设计，默认与内置 Agent 计费不变，建议使用 Rules（AGENTS.md/GEMINI.md）或 Skills 扩展默认 Agent。报告中的约 4 倍为特定版本、模型与测试条件下的实测，不将其视为所有请求的固定倍率。禁止为实现功能改走自定义主 Agent 或自定义 Agent 编排。

依据：
- https://antigravity.google/docs/ide/extensions/acp
- https://antigravity.google/docs/cli/mcp/
- https://antigravity.google/docs/customization-discovery/
- https://antigravity.google/docs/learn/context-and-tokens/
- https://github.com/google-antigravity/antigravity-cli/issues/1890

## Hub 稳定性整改

- 公共 `withAgyHub` 从原 MCP 实例绑定实现提取，复用共享 OkHttp 连接池，按请求固定 Hub URL、Bridge URL、CSRF 及认证头，校验请求目标和配置变化，禁止自动重试及重定向。MCP 三个已有一元 RPC 继续使用该入口；其他旧 RPC、长流、账户切换和缓存隔离尚未迁移或验收。未构建、未执行测试。

- 会话历史读取、分叉、删除及回退迁移至公共绑定入口。分叉须成功读取非空历史，拒绝越界节点及空返回 ID；回退核实目标为原生用户消息，首条删除须取得成功 RPC 返回才报告 -1，普通回退保持 conversation_only。删除响应无业务成功字段，按 RPC 成功判定；原生历史刷新、归档缓存、长流隔离和调用侧状态仍待整改。未构建、未测试。

## 官方管理接口优先级

1. 优先使用 ACP 的能力声明、结构化事件和标准会话操作。
2. ACP 不提供的能力，调用官方 CLI 非模型子命令或原生配置，将真实结果接入前端。不得通过额外 prompt 模拟配置或后台管理。
3. 官方结构化接口不能满足时，使用已有 Hub 兼容能力（仅限身份及功能可确认的会话，不为调用而转换会话或另启模型）。
4. Hub 也不能提供时，开放官方 TUI。

## 功能覆盖总表

| 功能域 | 已接入源码 | 交付边界 |
| --- | --- | --- |
| 账号与模型 | ACP initialize/auth、会话 configOptions、model/mode/effort 选择、受控 /usage JSON 与完整原生额度组；复用原有账号和额度界面 | 已有源码，实际账号及模型待验收；自动 /usage 仅允许 1.5.12、1.5.14，1.5.18 优先验收 |
| 消息与执行 | ACP prompt/cancel/steering、文本/思考、工具输入输出、审批、附件能力协商（图片、音频及 AGY 声明 embeddedContext 时的 UTF-8 文本资源，总计最多 1 MiB）；AGY 1.5+ 原生 prompt 追加、请求交接、取消监管及迟到工具事件归属 | 源码已接入，正常回合结束保留原生未完成状态；后台全空闲判断、无前台请求的取消、原生错误分类已接入，实际结果待验收 |
| 计划、差异、用量 | ACP plan、tool content diff、有序结构化块、usage_update 与 prompt usage、会话累计接统一组件；迟到工具状态同步到原消息和 diff | 按返回字段区分未知值；追加指令前的原生请求结果保留在 trace 中，未合计未经确认的统计范围；单轮累计及缓存/思考重叠待实测 |
| 动态命令 | available_commands_update 提供名称、描述、参数提示；只将已协商命令送当前 ACP 会话 | 元数据已接入，逐命令待验收；未声明命令不视作 ACP 可执行 |
| 会话管理 | 新建、已有会话 load/resume、应用本地归档/名称及记录；官方 session/list 分页读取已接入 AGY ACP 账号页的主动同步，导入到现有历史列表；session_info_update 标题与时间、current_mode_update 已接入 | 仅导入支持 load 且账号、环境与 cwd 可确认的会话；真实历史恢复待验收；公共 ACP fork/close/load 能力协商接入，rename/rewind/delete 无可靠专用 RPC 时使用原生入口；官方 conversations list/clean/compact 已核对文档，保留原生入口，危险操作需确认，不将本地删除当原生删除 |
| 上下文管理 | 实时窗口使用已映射；/compact、/context 只依据动态声明及原生返回 | 待核实压缩通知、阈值、详细 token 分类；不能用独立新会话的数据替代当前会话 |
| 用户问答 | session/request_permission 保留；AGY 交互会话声明 elicitation.form，通过 elicitation/create 接入公共请求框架及单选、多选、文本、数字、布尔表单，提交前验证并按原请求返回 accept/decline/cancel | 不声明 URL 模式；暂不处理请求级表单或含 pattern 的 schema，拒绝不支持及凭据字段；真实 AGY ask_question 与后台取消待验收 |
| Agent 与后台任务 | ACP 原生子会话接收、独立历史、交互、取消及公共卡片已接入；仅内置 AGY 聊天连接声明 subagents | 待编译、真实协议样本与真机验证；已接入只读原生反馈；实际触发与后台任务完整性待验收 |
| 配置与权限 | 复用现有运行环境、官方 Agent 设置与权限；删除客户端工具过滤及探测，不注入软件侧 MCP，仅使用原生配置 | 原生全局 settings.json 逐项控件已接入；Project/Shared 权限保留 TUI，实际权限效果与 CLI 加载待验证 |
| 扩展 | 原生插件及 Skills/Rules/Hook 管理优先；SharedMcpManager 保留已有目录与 Hub 配置兼容，不向 AGY ACP 注入工具；插件 Agent 不作为应用功能执行路线 | 官方插件命令（Google 与合作伙伴市场）、全局及当前工作区 MCP、Skills/Rules/Hooks 标准路径和发现清单已接入；有效加载列表、实际运行状态待验收；保留用户私有设置 |
| 文件与工作区 | ACP 工具路径、附件及文件差异，复用 IDE/Git 和工作区 | 待验收 /add-dir、/open、/codesearch、/diff、/artifact；原生审阅能力不等同于文件浏览 |
| 推理与任务命令 | /plan、/goal、/grill-me、/boost、/btw、/learn、/schedule、/swarm、/teamwork、/run-workflow、/browser、/agy-customizations、/antigravity-guide | 按实际 ACP 命令及能力逐一接入；需要终端专属面板的保留真实终端入口；不能自行模拟调度、团队或浏览器 |
| 交互与外观 | 官方 TUI 的 /help、/config、/keybindings、/statusline、/title、/copy、/voice、/feedback、/changelog、/remote-control、/exit、全屏/编辑快捷键 | 现有 Android 同义操作优先复用；终端专属配置及操作保留 TUI，前端缺失能力必须明确标记；远程控制、语音、信用额度等另按实际原生接口核实 |

- 原生精细会话管理：ACP RFD session/fork（https://github.com/agentclientprotocol/agent-client-protocol/blob/main/docs/rfds/session-fork.mdx）按实际 agentCapabilities.sessionCapabilities.fork 对象开放；本应用一会话一执行器，额外要求 close/load 以释放新分叉再加载真实历史，不复制本地历史，不传 AGY MCP，不发 prompt。只对当前连接、目录和归属确认且无待决交互的会话开放，AGY 额外要求原生全部空闲。源会话不变；失败不重试，不直接接管未释放的分叉。Orca #38833 的 1.5.1 实测无 fork 且跨模式并行会覆盖历史，不采用隐藏 TUI；实际 AGY 新版能力待验收。重命名仍是本地标题，原生 rename/rewind 仅通过当前声明命令或独立官方 TUI，不猜测 RPC；Hub 原有管理链路不变。未构建/测试。

## ACP 原生子会话

子 Agent：依据 ACP v1，Client 通过 `clientCapabilities.subagents: {}` 声明接收能力，Agent 通过 `subagent_update` 公开原生子会话，不存在对应的 Agent initialize capability。内置 AGY 实际聊天连接已接入注册、独立事件、权限/问答、会话间消息、引用卡片与受限取消；身份只由原生声明建立。账号探测和其他 ACP 客户端保持不声明。真实 AGY CLI 是否公开子会话及具体事件字段仍待真机验证。原生本地只读记录入口继续作为独立兼容来源。参考 https://agentclientprotocol.com/protocol/v1/subagents 。

- 协议身份与消息：连接级 `AcpSubagentRegistry` 处理原生父子声明、嵌套、元数据 patch、能力撤销与 LOAD/RESUME/NEW/LIVE；`AcpSessionMessages` 根据外层 sessionId 与 messageId 独立投影消息，支持完整内容替换、增量、清空及参与者更新。子会话普通消息按各自原生 messageId 归并，迟到 chunk 和 toolCallId 更新只路由到所属会话。

- 连接边界：AcpChatBackend 接入 AcpConnection/AcpClient 有序 setup 回调和连接级 AcpSubagentProjection。NEW 响应前事件暂存并在返回根身份后路由；LOAD 响应前回放状态/能力无实时效力，响应后的事件按顺序进入实时 reducer；RESUME 无回放。setup 失败丢弃本次身份和授权，断开撤销实时状态并失效 revision。父会话回合结束仍可接收子会话更新和后台唤醒。
- 前端：复用 AgyNativeChildHistorySheet、SubagentActivityCard、ThinkingAccordion、PlanProgressCard、FileDiffCard，展示独立消息、工具、计划、配置和用量；根会话及嵌套工具的 session content 仅对已注册子会话生成引用卡片并导航至原生详情，不将 native ID 当应用 conversation ID。content 缺省保留引用，显式数组替换引用。会话间消息保留实际参与者，提供已知子会话导航、文本/资源/媒体类型展示，不自动加载媒体二进制。原生本地文件兼容来源保持独立。
- 原生交互及控制：权限与表单请求按外层 sessionId 登记，公共面板标明归属；传输层在 Main 线程登记或拒绝后才继续读取下一事件，不等待用户答复，保持 JSON-RPC 单次响应。仅在当前连接已声明 cancel capability 时发送 child cancel，处理目标待决请求；收到当前 cancelled 状态才更新其未完成工具的本地展示，允许后续真实结果修正。根回合取消不因超时强杀整个 AGY 进程，避免误杀其他子会话。禁止对子会话发送 prompt/load/resume/close 或更改配置。
- 历史：复用既有原子 Transcript 存储，流式快照合并写入，断开保存，持久化记录去除实时状态及权限。RESUME 仅在本次原生重新声明同子会话及父会话后恢复缓存的消息索引、工具及会话间消息；LOAD 独立回放，缺失历史保持可见，不将不同来源的不完整序列强行拼接。此前快照与当前记录分别展示，不把历史状态当作实时活动。
- 能力与验收：按官方 v1 声明条件进行源码复核，仅内置 AGY 实际聊天连接启用 clientCapabilities.subagents，认证、探测及其他 ACP 连接不声明。未实现的文件/终端等 Client 能力继续不声明。已新增注册、隔离、历史恢复、引用替换、交互顺序、取消状态与 initialize opt-in/opt-out 回归测试源码，修复了协议测试源码重复尾段，均未执行。实际 AGY 版本是否公开子会话、媒体完整预览及不完整 LOAD 的精确历史归并仍需验证。

### 本地原生记录只读兼容

- `AgyNativeChildHistory` 在当前 Rust 执行环境中按原生 UUID 定位父会话，仅检查已知默认数据布局 `.gemini/antigravity-cli/brain` 与 `.gemini/antigravity-acp/brain`；零匹配或多匹配均不猜测。自定义 data dir 尚未接入。
- 以父会话自己的 `.system_generated/subagents/<child>.json` 和子会话自己的 `.system_generated/messages/*.json` 中 sender、sourceMetadata.tool.conversationId（若有）、原生 toolCall.id/name 一致性确认身份；支持 invoke_subagent 和有明确 action=add 的 swarm，不根据普通工具输出推定归属。未确认的记录不展示详情；当前仅支持直接子会话。
- 只读读取已确认子会话的 `.system_generated/logs/transcript.jsonl` 或 transcript_full.jsonl，最多最近 64 KiB，区分截断及不可解析记录。限制身份扫描文件数量/大小，拒绝符号链接及歧义目录；当前路径检查为非原子 shell 检查，不声称能抵御并发路径置换。原生文件从不修改。
- `AcpChatBackend.inspectAgyNativeChildren` 要求当前已连接的官方 AGY 根会话、确认账户及运行环境，读取前后核对连接版本、会话及账户，不支持未经验证的离线历史。前端 `AgyNativeChildHistorySheet` 复用公共底部面板，手动刷新列表及独立历史，显示原生存活/终止记录；ALIVE 不等于正在执行，实时活动仍未知。
- 新增 `AgyNativeChildHistoryTest` 的身份关联、冲突、非法 ID、swarm action 与终止状态用例。上述 Kotlin 回归测试尚未执行；已在临时 Linux 合成目录进行独立 shell 冒烟检查（空列表、读取已关联记录、读取日志、64 KiB 截断、拒绝符号链接、拒绝歧义目录、拒绝超限记录，七项通过），未触发任何项目构建或 AGY 请求。AGY 1.5.18 真机验证仍未进行。该兼容来源是 T3 Code 的 `AntigravityChildWork.ts` 及其测试，不是官方稳定的文件协议。

## Statusline、Hooks 与公共运行状态

- 官方 TUI Statusline 接收 JSON（conversation_id、agent_state、model、quota、context_window、subagents、task_count、pending_input_count 等）。这是由 TUI 运行状态触发的脚本接口，不是 ACP 事件订阅或任务控制 API；不假定 ACP 会触发。已在独立 TUI 源码接入会话级 settings 与本地只读采集。https://antigravity.google/docs/cli/statusline/ 。

- Statusline 接收：现有 runtime-core 增加一次性 native-feedback-v1 statusline 接收入口，按启动独立私有目录、限制输入大小、校验 native conversation_id、保留全部原生 quota bucket/显式零值与 null，过滤原始 prompt/路径，非阻塞写锁及原子快照。失败不输出诊断或阻断 TUI。Android 已接入独立本机 Termux TUI 启动的显式本次会话启用选项、安装版 --help 检测、内联 --settings、私有目录快照读取及终端头部反馈；正常打开/退出清理 lease，不修改全局 statusLine；启用的标准命令已可在会话级 overlay 中转发，disabled/未知配置仍跳过；不支持或读取失败则原样打开终端。依据官方 Statusline 契约和 RimZ b73036e 的 stdin/快照机制；RimZ 1.5.14 实测 --settings 会话级参数，官方 CLI flag 表未列出，设备须检测实际 --help。

- Statusline 原命令兼容：参考 RimZ owned_statusline.rs 与 cli/statusline.rs 的原命令保留、原始 stdin 转发、stdout/退出码透传。不同于持久替换方案，本应用只在用户启用本次采集时构造 --settings 会话覆盖，保留原 statusLine 对象全部渲染键，仅替换 command；原命令只执行一次，Rust receiver 流式转发完整 stdin（即使超限或 JSON 损坏），有界采集，原命令 stdout/stderr/退出码保持。disabled、非命令、未知/符号链接配置和递归包装跳过。没有全局修改，因此退出无需恢复文件。仍需真机确认 --settings 合并语义、PTY profile 与配置文件一致性、转发效果及 CLI 超时。独立 Linux 暂不启用：当前 runtime-core 是 Android arm64 宿主二进制，Linux guest 没有已验收可运行的对应接收器，Crest/PRoot 的映射能力不同；不把宿主绝对路径假装成 guest 路径，不新增执行器。后续应通过现有 Rust runtime 组件的 guest 兼容产物和受控服务目录完成适配。

- 官方 Hooks 支持 SessionStart、PreToolUse、PostToolUse、PreInvocation、PostInvocation、Stop。可补充执行反馈，不能冒充完整任务状态，也不通过 Hook 修改提示或授权。不能全局注入未经用户确认的采集脚本。https://antigravity.google/docs/hooks 。

- Hooks 接收层源码：复用 runtime-core native-feedback-v1，五个事件按原生 conversationId、stepIdx/invocationNum/executionNum、工具 ID/name、fullyIdle、terminationReason；error 采用有界筛选的诊断投影；不记录原始 prompt、模型输出、工具参数与轨迹路径。每次进程独立有界原子事件环、序号及时间；锁冲突或读取/写入失败不干预执行。Stop 只返回空 decision，其余返回空对象，不注册 PreToolUse。官方明确 settings.json 的 hooks 不加载；禁止借 --add-dir 扩展工作区来注入。已接入官方插件管理页显式安装 hooks-only 插件（先 validate、再 install、最后检查 list --json 的组件及启用状态）；同名不覆盖，安装目录由 CLI 管理，停用/卸载复用原生操作。共享 AgyNativeFeedbackLease 管理私有快照，Hooks 只在本应用明确传入本次进程环境时采集；未绑定环境时返回官方无操作结果。TUI Statusline lease 复用同一目录和 Hook 环境，ACP 接入已完成源码接线，真机触发待验证。

- Hooks 错误投影：只保留已知诊断枚举、受限数值 code、严格形状的 quotaResetTimeStamp/quotaResetDelay/retryDelay 及错误存在标记。仅遍历 error/data/details/message 容器，最大递归深度 5、32 节点、每数组 8 项、投影 8 KiB；原始消息只提取已知诊断标记，不写入自由文本、提示、凭据或工具参数。未知非空错误保留存在标记，空/false/null 不制造错误。TUI 展示筛选后的诊断，旧快照不展示原始错误文本。

- ACP Hooks 接线：显式安装且启用原生观察插件后，仅官方 AGY 聊天进程注入私有 lease 环境；建立会话后读取有界事件环，按连接 revision、runtime、已核验账号、原生根会话及 ACP 已注册子会话过滤，序号去重。Hooks 不注册子会话、不授予权限、不修改工具结果。断开撤销实时标记、保留本次内存观测；重新连接使用新 lease。未核验账号不汇聚，ACP 是否实际触发 Hooks 待真机验证。

- 公共运行快照：AGY ACP 仅统计当前连接的已注册且明确 running/requires_action 子会话（去重），根工具只接受实时 in_progress/结束通知，不重用历史 RUNNING；审批/问答优先，主回合与后台分离，Stop.fullyIdle 仅作为新鲜且不早于 ACP 活动的辅助证据。未知全部空闲保持 null，idle 不产生成功结果；断连撤销实时证据。子会话数为已知下界，非完整枚举保证，后台任务总数 ACP 尚未知；有界原生记录及 Hook 可提供独立任务身份与结束观测。Hooks 30s 无更新标记过期，不推断结束。

- TUI 原生快照展示补齐：使用公共 AgentRunSnapshot 映射独立 TUI 状态（不并入 ACP 会话），展开可查看上下文窗口、累计/本次 token、缓存、全部额度组（含第三方、重置/禁用字段）、审批及版本。原生省略字段在本实现保守显示未知，显式 0 保留；过期快照不产生实时运行状态。Hooks 只展示同原生根会话、带账号快照后的观测，未建立子会话身份则不混入。

- TUI Hook 时间门槛：在原生会话 ID 或账号发生变化时才建立新身份时间边界；不随每次 Statusline 更新而清除同一身份下的早期 Hook 观测。仍不反向推断首次身份确认之前的事件。

- 后台任务精细反馈：复用既有账号/runtime/连接检查及只读原生记录目录，按固定 RimZ transcript fixture 的 MODEL/GENERIC/RUNNING 启动行（step 与 native task ID 一致）、SYSTEM/SYSTEM_MESSAGE 的 sender 与 TaskId 一致的结束/取消行，读取根会话最近 64 KiB，仅投影身份、时间和生命周期，不持久化命令、路径或输出。PostToolUse manage_task 只提取 Action 与同会话 TaskId；run_command 完成仅关联已发现任务。独立任务列表复用子 Agent 面板，支持手动刷新和 Hooks 更新；原生 /tasks 控制保留独立终端，未发现直接 ACP list/status/kill/send_input RPC。旧 RUNNING、task_count、fullyIdle 不证明具体任务状态。未构建或测试。

## 原生扩展、MCP 与权限

插件：本地 AGY ACP 的 Skills & Plugins 入口改为官方 `agy plugin list --json`，展示实际版本、来源、启用状态及 skills/agents/rules/mcpServers/hooks 名称；安装支持官方目录 `@antigravity-plugins-official` 与 `@antigravity-plugins-partners`，启停和卸载通过官方子命令，操作前后读取实际清单核对结果。其他协议继续使用已有 Hub 页面。独立 Skills、Rules、Hooks 已接入原生文件编辑；CLI 有效列表仍使用官方接口或终端；不能把插件内组件清单当作全部工具目录。尚无证据表明 ACP 提供完整工具定义枚举，不能通过猜测工具名或额外模型请求补齐。已删除手动模型探测入口及其实现。

原生扩展：Skills & Plugins 页面分为官方插件及原生扩展。按官方全局目录与明确选择的当前工作区读取一层 Skills/Rules，支持查看、编辑、新建相应 Markdown 文件；同时管理 AGENTS.md、GEMINI.md、hooks.json、skills.json、rules.json 和当前工作区 MCP 配置。复用原生配置读写器、环境/目标路径绑定、版本指纹与保存后核对；不执行 Hook，不生成自定义 Agent，不自动发 prompt。Hooks 摘要仅表示配置事件及启用值，不代表运行状态。Markdown 保留原文，由 CLI 验证 YAML frontmatter 和激活条件。发现清单由 AGY 解释，不另造继承、冲突裁决或有效技能枚举。标准目录列表不包含内置、插件、父目录及 manifest 引入的所有组件；准确的有效列表仍由官方 /skills、/hooks、/mcp 及 ACP 动态命令确认。/skills reload 为官方刷新路径。暂不支持删除整个技能目录、辅助资源编辑、父目录自动遍历和自定义 Agent 创建；这些不作为前端完整覆盖声明。参考 https://antigravity.google/docs/customization-discovery?tab=cli 、https://antigravity.google/docs/rules/ 、https://antigravity.google/docs/hooks?tab=cli 、https://antigravity.google/docs/skills 。

- 官方 `agy agents` 是可用 Agent 定义列表，不是当前会话的后台子 Agent 列表。原生扩展管理提供只读 Agent 页，按主目录或选定工作区执行真实命令，显示原始结果和失败反馈，不启动自定义 Agent，不消耗额外模型请求。当前采用文本输出，未假定 JSON 格式；结构化解析待实际版本验证。

原生配置：本地 AGY ACP 的 MCP 与 Commands & Permissions 入口读取当前运行环境官方全局 `~/.gemini/config/mcp_config.json` 和 `~/.gemini/antigravity-cli/settings.json`。展示配置服务器、传输类型、启用配置（不冒充实时连接状态），以及官方权限/执行模式/沙箱/AI Credits/队列等键和权限规则数量。完整文件编辑经用户确认、语法校验、版本指纹检查、私有临时文件替换及重新读取验证；MCP 支持 JSONC，不重写注释或未知字段，不通过模型修改配置，不启动额外 MCP 客户端。保存后是否加载由 CLI 确认。当前支持全局与明确选择的当前工作区 MCP 配置、原生文件编辑与摘要；逐项原生字段编辑与工具缓存已接入；实时 MCP 连接/可调用未知，保留官方 TUI；Hub 模式继续使用原页面。

原生工具定义：官方 headless stream-json 的 init.tools 是工具名称，不是完整参数 schema。删除 agy -p 'ping' 探测、静态工具名称及第三方 _meta.antigravity.disabledTools 注入。官方 MCP 的 disabled/disabledTools/enabledTools 与权限规则分别管理服务器工具可见性和执行授权，不能当成内置工具全局关闭接口。尚未找到官方 ACP 内置工具定义枚举；不构造替代目录。原生工具入口复用 settings.json 权限配置和官方文档；旧过滤存储及历史会话字段保留供核对，按运行环境明确确认迁移，未确认的旧限制阻止 ACP 执行。官方权限面板 /permissions 作为原生交互入口。

- SharedMcpManager 对官方 AGY ACP 使用 AgyNativeConfigManager 的原生配置快照/指纹/写后核对，支持显式选择全局和当前工作区。以 runtime + canonical config path 区分分配；旧 ACP 注入记录仅在全局显式分配/取消时迁移或清除。共享目录不向 session/new/load/resume 注入 MCP。冲突不覆盖；取消分配仅删除与目录投影完全一致的受管条目，外部定制须先人工核对。其他 Agent 与 Hub 路径未改。局部 JSONC 成员编辑保留其他字节及注释，拒绝重复键和删除目标内注释；保存沿用现有非原子 shell 路径检查和版本指纹。独立启停复用 disabled 字段，不取消分配；缺失/旧分配可显式同步。已分配定义支持当前运行环境内全部 AGY 原生作用域修改同步，先检查全部目标与指纹，保留其他字段；多文件不是原子事务，失败尽力按写后指纹回滚，进程崩溃可能留下冲突，需手动核对。不自动改其他运行环境/Agent；换传输类型须先取消分配。

- 原生 MCP 缓存：按官方默认 CLI 数据路径只读 instructions.md 及 name/description/parameters 工具 JSON；按配置指纹及运行环境前后核对，拒绝缓存目录组件和文件符号链接，限制总大小/文件数量，非原子路径检查。仅已配置服务器可手动读取；未发现不等于无工具，缓存发现不等于连接或当前可调用。RimZ 观察 initialize 失败时旧缓存可能保留。自定义 data dir 未接入。提供独立原生 /mcp、/permissions 终端查看入口，不自动发命令，不冒充当前 ACP 会话。

- 原生 MCP 字段与权限控件：全局/当前工作区 MCP 页按服务器编辑 disabled、enabledTools、disabledTools、timeoutSeconds、stdio command/args/env/cwd、HTTP url/headers/ADC/OAuth、tools.<name>.eager/background。结构化字段写入使用单成员 patch；数组/映射在字段级 JSON 编辑，OAuth 按子键编辑，摘要隐藏认证内容，默认不写 eager；未知字段保留。原生 settings 全局权限按 deny/ask/allow 列表编辑 action(target)，新规则只校验基本语法，不实现匹配与权限裁决；保留已有未知规则。支持执行模式、工具权限、沙箱、非工作区访问、Artifact 审阅、AI Credits 设置，显式确认写入；Project/Shared 权限实际合并及编辑留给 /permissions。

- Hub 兼容状态：MCP 三个 RPC 改为当前 Hub 地址及同次 bridge 状态返回的 CSRF 绑定，防止旧 lazy gRPC Client 固定地址；目标变更/认证未知时失败，不重定向或套用到 ACP。Hub 返回状态与配置来源分离，配置项无实际 RPC 状态时 UNKNOWN；刷新失败不显示旧实时状态，工具列表非连接证据，启停先核对 RPC 后重新读取。不能仅凭 Hub URL 证明本机 ACP 进程或账号相同；Hub 旧持久配置写入路径仍保留，未重写其独立实现。

- 非标准字段：非标准原生字段（含未知枚举、非字符串权限列表）禁用结构化编辑，保留原文件编辑入口，避免默认值替换导致权限变化。新增 JSONC 局部更新、注释保留、重复键拒绝、非标准权限规则回归用例源码，未运行。

官方定义：https://antigravity.google/docs/settings?tab=cli 、https://antigravity.google/docs/mcp?tab=cli 、https://antigravity.google/docs/permissions?tab=cli 、https://antigravity.google/docs/cli/headless/ 、https://antigravity.google/docs/customization-discovery?tab=cli 。

- MCP 实际调用反馈：官方 Lazy call_mcp_tool 仅按 ServerName/ToolName 识别，Eager mcp_<server>_<tool> 组合名不盲拆（归属未确认单列）。Hook 原生 PostToolUse 保存经过筛选的标识及结束/错误；ACP 仅接收当前连接、已归属根/子会话的准确 native title 与工具 ID/status，后续更新按 sessionId+toolCallId 合并，LOAD 不进入实时观测。Settings 复用原生缓存页面展示实际调用、最近观测时间、原生失败及会话归属，按当前核验账号/runtime/工作区筛选；不持久化新采集的参数与输出。配置/缓存/使用记录/当前连接四类证据分别展示；未找到 AGY ACP 实时 MCP 查询或 reload 专用契约，官方 /mcp 面板保留实时状态及手动 reload，Hub RPC 不混用。已修复原 MCP 缓存 shell 字符串损坏，原路径及大小限制保持。未构建或测试。

## 额度、Token、上下文与原生错误

- 原生额度投影保留所有 group/bucket ID、名称、比例、绝对剩余量、reset_time/reset_in_seconds、disabled、采集时间及 AI Credits 显式配置；缺失/异常比例不绘制假进度，停用/已到重置时间不画实时比例。公共模型卡展示所有组，包括第三方及无比例额度；不由 token 推算。使用官方独立 /usage、/credits 入口。Headless 命令按官方 headless/settings 契约，额外检查实际 --version（保守仅允许 RimZ b73036e 有 /usage 运行记录的 1.5.12、1.5.14）、默认 HOME、非 GEMINI_HOME/API key/ADC、自定义 provider 与 disableSlashCommands；只接受 SUCCESS command usage 响应。其他安装版本暂走 TUI，非真机通过证明；配置与执行之间仍非原子。

- 查询安全：已知 authenticated CLI 账号及同 runtime、默认 HOME/profile；原生 settings 的 disableSlashCommands 仅允许缺省或 false。结果绑定已观测账号/runtime，切换或历史归属不符不展示。独立命令尚无账号身份证明，配置检查与 CLI 启动非原子，外部并发变更无法完全排除。

- 1.5.18 证据：官方 [Headless](https://antigravity.google/docs/cli/headless/) 说明 /usage 等本地斜杠命令必须独立 print 调用，不能放进 stream-json 输入；[Settings](https://antigravity.google/docs/settings?tab=cli) 明确 disableSlashCommands 会将斜杠内容作为模型提示。[1.5.18 发布说明](https://github.com/google-antigravity/antigravity-cli/releases/tag/1.5.18)（2026-11-26）未提供本版 /usage 零调用的专项证据。固定 RimZ 的 1.5.12 实测为 num_turns=0、零 token、无 Hook/Statusline/会话；1.5.14 有 API key 拒绝路径记录，1.5.17 额度耗尽 Stop 样本不证明 1.5.18 headless 行为。白名单维持 1.5.12、1.5.14，未启动 CLI 或模型探测。

- 额度有效性：面板每秒核对重置时间，采集超过五分钟只作历史详情（客户端时效，不是服务端额度周期）。AI Credits 配置不代表余额。

- ACP Token 统计：ChatMessage 单独保留 prompt result 中已报告的原生非负整数（含显式 0、缺省保持缺省），消息底部复用用量入口展示全部字段及未知值，不将重叠缓存/思考重复相加；完整且可加的旧 TokenUsage 仍只用于保守累计，标为 LAST_KNOWN，部分统计不补零或参加累计。当前上下文从同原生会话 usage_update 独立提取 used/size，即使仅一个字段也保留，详细分组仍依赖官方 /context。无单独模型请求 ID/计数时显示未知。旧历史未存 nativeReportedTokens 的消息继续原显示；不重写历史记录。

- 原生错误：AGY 原生 RPC/result/已绑定根 Stop 事件分类；-32000 认证、1.5.20 -32002 会话不兼容，显式 QUOTA_EXHAUSTED 或带额度与恢复时间的 ResourceExhausted 才标订阅额度，普通 429 保留限流，403 保留权限拒绝；解析明确 reset 时间/Go duration，支持模型/上下文/服务错误、取消与未知。旧版正常结果包装错误优先由根 Stop 补充，不扫描普通聊天文本，不实现 SQLite 私有诊断。原生错误对象缺少明确原因时不推断。参考 RimZ payloads.rs、T3 AntigravityTurnOutcome.ts 与 1.5.20 release。未自动重试或重建会话。

- 原生终止原因 trim 后忽略大小写：MAX_INVOCATIONS、MAX_FORCED_INVOCATIONS、max_steps_exceeded、max_turn_requests、refusal 为中断；MAX_TOKEN_BUDGET_EXCEEDED、max_tokens 为 Token 限制，不等同订阅额度或上下文溢出。显式取消优先，已识别具体错误优先于泛化原因；未知错误不遮蔽明确限制。普通 TERMINAL_CUSTOM_HOOK 不自动判失败或推断成功。近期同根同轮 Stop 可补充正常 ACP 结束，保留真实终止原因。回归源码覆盖新枚举、大小写、结构化恢复、普通限流、隐私筛选及限额。

- Headless stream-json 输入不支持 control_request/control_response 和 CLI 自行处理的 slash commands；不把它当双向 TUI 控制协议。独立的官方本地命令可以单独查询，不额外发送模型 prompt。https://antigravity.google/docs/cli/headless/ 。

## 原生 TUI 与跨模式边界

- 独立官方终端：禁用 AGY 的通用同会话恢复标志（包括 Hub），构造与打开路径拒绝 AGY 非空会话 ID，ChatScreen 不传应用 ID、不在独立终端退出后自动重连/刷新原 ACP/Hub 会话；账号页提供统一官方终端入口及 /resume、/usage、/credits 操作说明。Statusline 展示采集时间/套餐/账号。官方 1.5.19 支持 conversations list/clean、1.5.20 支持 compact 并明确 ACP 拒绝其他应用保存的会话（-32002），不证明 ACP/TUI 双向兼容。独立 TUI 原样开放 /help、/context、/tasks、/swarm board、/permissions、/mcp、/plugin、/skills、/hooks、/resume 等，用户不得用 /resume 并行打开正在被其他客户端控制的会话。原生 PTY 无法拦截用户自行输入的恢复命令；不宣称全局互斥。待真机验证 native ID、账户、runtime、cwd、profile、全空闲与退出后的原生 load，再设计同会话接管，现阶段不复制数据库、不模拟会话、不重发历史。

- 官方 CLI 支持 --conversation <id>，但不能证明跨模式接管安全。独立 TUI 通过现有 PTY 原样承载，未发现官方独立 TUI widget SDK。

- Remote Control 官方支持浏览器控制 CLI，和 Remote Agents（云端执行）不同。现有 Hub 不等同于官方 Remote Control；尚无已核实的公开第三方控制 API。按用户主动操作开放官方网页，保留真实会话归属。https://antigravity.google/docs/remote-control/ 。

## 官方 CLI 命令逐项覆盖清单（2026-11-30）

依据当前 https://antigravity.google/docs/cli/reference 的 Core slash commands 表，共 48 行（别名不重复统计，/swarm board 单列）。以下按主要接入方式归类，不把动态命令框架或独立 TUI 等同于已验收的同会话功能。命令是否实际对 ACP 开放须由每个会话的 available_commands_update 确认；未声明的命令不得由应用自动发 prompt 来试探。应用本地操作不能当成官方会话操作。

| 接入类别 | 数量 | 官方命令 | 已有接入及剩余边界 |
| --- | ---: | --- | --- |
| 前端存在对应入口或原生数据 | 12 | /clear、/model、/effort、/logout、/resume、/usage、/context、/copy、/config、/permissions、/plugin、/diff | ACP 新建、选择、认证、历史同步及统计；插件管理支持两家官方目录，配置与权限使用 settings.json。上下文、差异、复制仅已有对应组件，不宣称完全等同 TUI 面板；退出账号能力取决于实际协议声明；自动 /usage 受版本白名单限制。 |
| 原生扩展配置部分覆盖 | 3 | /skills、/hooks、/mcp | 现有原生文件管理；缓存工具详情及实际调用观测已接入，缺有效加载清单与实时连接；动态命令或 TUI 查看。 |
| 动态命令候选（按服务器声明） | 13 | /agy-customizations、/antigravity-guide、/boost、/browser、/btw、/compact、/goal、/grill-me、/learn、/plan、/schedule、/swarm、/teamwork | 已有动态菜单和发送链路；未逐命令实测，不另写调度器、团队编排或浏览器。/plan 有 ACP 计划事件；压缩、后台执行、浏览器结果及调度状态仍需专项验收。 |
| 原生会话及工作区缺口 | 5 | /add-dir、/fork、/rename、/rewind、/open | 公共 ACP 分叉按 fork/close/load 声明开放；本地标题、工作区绑定及文件入口不等于原生重命名、回退或多目录。优先查实际 ACP 声明/Hub 会话契约；回退不得自动执行。 |
| TUI 专属或尚缺结构化面板 | 15 | /agents、/artifact、/changelog、/codesearch、/credits、/exit、/feedback、/help、/keybindings、/remote-control、/statusline、/tasks、/swarm board、/title、/voice | 独立原生终端提供官方操作入口，但同会话交接未验收；逐项判断 Hub 是否能提供真实数据、否则开放原生 TUI。 |

未列在上述官方 Core slash commands 表中的独立命令和能力（例如 /run-workflow、projects、远程 Agent、headless 和 ACP 参数）另按官方专题文档登记，不混入 48 行计数。

## 研究依据
- 社区参考 T3 Code（df2cbe39616c51c8b41c776edbec3bd59c3e3dea）：AntigravityAcpSupport.ts、AntigravityProtocol.ts、AntigravityAdapterV2.ts、AntigravityChildWork.ts 及 provider-acp/adapter.ts。AGY 1.5+ 通过后续 session/prompt 转移执行；按请求交接保留工具状态，不复制其自定义后台等待工具、系统提示或自动重发历史。子 Agent / Swarm 依实际原生记录只读补充，不硬编码 T3 自有 profile 目录，不写原生数据库。https://github.com/pingdotgg/t3code/tree/df2cbe39616c51c8b41c776edbec3bd59c3e3dea 。
- 社区参考 RimZ：https://github.com/rimio-ai/rimz/blob/b73036e37ed241ea17f2fdeb4b7fb3416d9412d4/docs/externals/agent-adapter/antigravity-reference.md 。其 1.5.12–1.5.17 的近期运行记录验证 TUI Statusline、Hooks、后台任务与子 Agent 的区别，task_count 不是子 Agent 数量。其私有 transcript / SQLite 及内部服务观察仅作为诊断线索，不作为稳定写入接口。
- 固定 RimZ：[payloads.rs](https://github.com/rimio-ai/rimz/blob/b73036e37ed241ea17f2fdeb4b7fb3416d9412d4/crates/rimz/src/agents/adapters/antigravity/payloads.rs)、[usage.rs](https://github.com/rimio-ai/rimz/blob/b73036e37ed241ea17f2fdeb4b7fb3416d9412d4/crates/rimz/src/agents/adapters/antigravity/usage.rs)。
- 官方 release notes：https://github.com/google-antigravity/antigravity-cli/releases 。新版修正 ACP 后台任务/子 Agent 尚在运行时过早结束 prompt 的问题；不通过重复发送 prompt 模拟后台唤醒。
参考：
- https://antigravity.google/docs/cli/reference
- https://antigravity.google/docs/cli/acp/
- https://github.com/google-antigravity/antigravity-cli/releases/tag/1.5.20
- https://github.com/agentclientprotocol/agent-client-protocol/tree/main/docs/protocol/v1
- https://github.com/agentclientprotocol/acp-tck
- https://agentclientprotocol.com/protocol/v1/content
- https://antigravity.google/docs/plugins
- https://antigravity.google/docs/marketplace/

## 最终验收清单

下列均未完成真机验收。编译及回归测试另获构建授权后执行；设备验收记录实际 CLI 版本、能力声明、运行环境、脱敏请求/响应、UI 操作及结果，不以源码接线代替验证。

| 优先级 | 验收域 | 通过条件 |
| --- | --- | --- |
| P0 | 1.5.18 自动额度查询 | 独立获准的设备验收中核实默认账号/profile、slash dispatch、SUCCESS command usage、num_turns=0、零 token、无模型调用/新增会话/Hook/Statusline；证据不足继续 TUI，不扩大白名单 |
| P0 | ACP 基础与原生身份 | 登录、认证失败、API key、模型/档位、会话新建、list/load/resume、声明 fork/close/load 的原生分叉、cwd、历史同步、账号/runtime 隔离 |
| P0 | 消息、工具及交互 | 文本/思考/附件、plan/diff、工具结果、审批/问答、prompt 追加、取消、迟到结果；不自动重发或强杀其他子任务 |
| P0 | 子会话与后台状态 | NEW/LOAD/RESUME、嵌套、ID 隔离、权限/问答归属、引用、取消、后台唤醒及 fullyIdle；任务身份、step/TaskId 关联、Hook 终止及历史与实时分离 |
| P0 | 错误反馈及隐私 | RPC、Stop、正常包装失败、迟到/重复、全部终止原因、取消、结构化及旧字符串错误、额度/429/403、恢复时间；快照无自由文本、凭据或工具参数 |
| P1 | 额度及统计 | 全部额度组、第三方、停用、重置、过期、绝对量、AI Credits；完整/部分/零 Token、上下文压缩及模型请求粒度 |
| P1 | MCP 与权限 | 全局/工作区分配、启停、同步/取消、外部修改、JSONC、冲突回滚、工具加载、实际调用时间/错误、配置/缓存/使用/连接四类证据、Lazy/Eager、原生权限及 Hub/ACP 分离 |
| P1 | Termux Statusline/Hooks | --settings 合并、profile、原命令、异常/超限输入、退出码、插件生命周期、实际触发、会话归属与全局配置不变 |
| P1 | 扩展与官方命令 | 插件、Skills/Rules/Hooks、Agent 定义、48 项命令逐一按能力核验；危险操作须确认 |
| 环境门槛 | 独立 Linux 反馈 | 等运行环境验收；验证现有 Rust guest 兼容产物、受控路径和 Crest/PRoot 执行能力，未验证前不启用 |
| 禁用门槛 | ACP/Hub 与 TUI 同会话接管 | native ID、账号、runtime、cwd、profile、跨模式兼容、后台/子会话/待决交互、单一控制权及退出后原生 load 全部通过方可开放；独立 TUI 手动恢复不提供全局互斥 |

当前会话 MCP 实际连接及可调用、完整上下文分类及压缩事件、模型请求明细、非默认数据目录、Project/Shared 权限及高级原生会话操作，按上文边界保留官方入口或未知状态，不追加模拟实现。

## Hub 原生命令发现补充

- 官方 CLI Reference 与 Slash commands overview 确认命令、Skills、工作区作用域；仓库 Wire 契约 `GetSlashCommands` 提供 cascade_id、workspace_uris、project_id、enable_personal 和结构化命令参数。现有 Hub `/` 菜单改用该原生 RPC，不通过 prompt 探测，不注入 custom_agent_spec；按真实会话/工作区/云项目及账户与宿主代次隔离缓存，复用公共菜单。成功空结果不补造命令；仅实际 UNIMPLEMENTED 时兼容 `GetAllSkills` 和有限官方文档命令，认证/网络错误不冒充可用。ACP 动态命令保持原路径。未构建、未测试；当前 CLI 实际支持及云项目作用域待真机验收。

- 官方 MCP 文档（https://antigravity.google/docs/mcp）明确由 AGY 处理 PKCE、客户端发现及令牌，前端浏览器授权后复制原生 code。Hub MCP 页面新增原生 `SubscribeToMcpServerStates`（按 endpoint/host generation/account revision 守卫并取消长流，页面离开即停止），保留 loading、READY、服务器版本、工具错误、auth 状态与插件登录边界；原生状态不与配置缺省行混同。原生 `CompleteMcpOAuth` 仅在用户主动打开且同一服务器 challenge/账户/实例可核实后提交一次授权码，不存储 code/令牌、不实现自有 OAuth、不自动重试；若插件专用登录则保留官方入口。`DisconnectMcpOAuth` 的 account 参数尚无可靠实际来源，暂不猜测。未构建、未测试、未完成真机验收。

- Hub 原生会话变更：依据官方 `/diff`（https://antigravity.google/docs/slash-commands/）及 Wire `GetTrajectoryFileDiffs` 的 conversation_id、original/modified 内容、unavailable_uris，现有会话统计面板增加只读审阅入口，复用 FileDiffCard/IDE 差异查看；仅已知本机/远程 Hub 非云会话，按实例与账户版本核验。采用有限单替换 hunk 前后预览（非最小编辑脚本），不推断新增/删除、行数统计或工作区干净，不执行回退；空列表与不可用内容明确展示，超限/重复 URI 拒绝。空 file_uris 是否返回完整会话差异仍需真实 CLI 验证。未构建、未测试。

- 原生模型配置：依据官方 Context windows and tokens 文档及仓库 `GetAvailableModels`/`GetCascadeModelConfigs` 定义，现有模型请求接入实例绑定 RPC，读取真实 default_agent_model_id、正数模型/输出 token 上限，按精确 model_id 关联原生 context_window_options、description 与 expensive 标记。现有模型面板显示原生可用选项（仅只读，不猜测设置接口），不把模型上限当会话有效窗口。原生配置查询失败保持已有模型数据，不凭标签/别名匹配；额度读取同样验证账户与宿主代次、拒绝无响应和非法比例。未构建、未测试；实际配置 RPC 支持、字段含义与当前上下文选择能力待设备验收。

- Hub 队列管理依据官方 settings `queuedMessages` 与官方仓库 issue #1260 社区实测：NEXT_INVOCATION 是下次模型调用边界插入，而非取消正在执行的工具。修复旧单项提升的隐藏状态、跨会话/实例/账户作用域与重复点击；保留原生队列行直到原生更新，提交不明确或后续删除失败不自动重发，明确提示可能存在旧队列项。原有单项重送再删除并非原子协议，仍无法保证在旧消息并发交付时绝无重复；`SendAllQueuedMessages` 仅有协议定义及社区方法清单，未确认实际请求/配置语义，暂不添加用户入口。删除和队列提升使用账户绑定 RPC。未构建、未测试。

- Hub 原生发现：官方 MCP Store/CLI MCP Manager（https://antigravity.google/docs/cli/mcp/）与 Remote Control（https://antigravity.google/docs/cli/features）确认各自功能边界；社区 RimZ、CAO 仍采用官方 CLI 能力，未确认 Hub 模板的自动安装和 Remote Control 的启停 RPC。新增 `GetMcpServerTemplates` 只读目录、搜索与平台命令/参数/变量说明，复用现有 MCP 设置，不执行模板，不展示环境变量值；新增 `GetRemoteControlInfo` 在当前已连接 Hub 读取官方启用/实例分配状态，不暴露实例 ID、不自动打开 companion_origin、不自动开启远程访问。仅绑定账户 RPC，失败明确未知；原生模板的实际返回和字段语义待设备确认。未构建、未测试。

- Hub 原生终端管理接入 `ListTerminals`/`CloseTerminal`：复用 Codex 后台终端面板的设计系统形式，显示仅明确归属当前非云 Hub 会话的终端，按账户及实例绑定，拒绝重复 ID、缺失归属及跨 project 项；关闭前重新核对 native terminal ID、PID、创建时间及当前清单，用户确认后非强制关闭，重新读取列表而非假装成功。与 Runtime/Android 的独立 PTY 分离。`CreateTerminal`、`StreamTerminalOutput`、`SendTerminalInput` 的输入流偏移/ACK 与重连输出语义尚未获实际验证；保留原生 TUI，不另造终端模拟器或猜测流协议。未构建、未测试。

- 云端项目资源管理：官方 Remote Agents 文档 https://antigravity.google/docs/remote-agents/ 明确 GitHub、Drive 资源与上传文件的区别。复用原云项目编辑器，新增 `ListResourceProviders` 与 `ListAvailableResources` 动态来源、搜索及跨来源选择，使用原生 type+resource_id 而非假定 GitHub 或全局 ID；不返回 picker OAuth token，不实现另一个上传器。创建/更新使用账户绑定 RPC，重读项目核验资源；编辑只增删相对于打开时的选择，保留其他原生 Resource、并行新增及未知字段，拒绝已变化的删除目标。协议无 CAS，读取至更新之间仍可能有外部并发写入。资源是否可列举（特别 Drive picker 专用流程）需设备验收；无法读取时使用官方网页，不假定所有来源可用。未构建、未测试。

- 云端插件连接：原有 `ListRemotePlugins` 仅投影首个连接，本轮保留同插件每个原生 connection_id、account、state；只有唯一且已连接的非空 account 才提供断开入口。`DisconnectRemotePlugin` 前后重读同一账户/实例清单并验证结果，不使用本地 MCP 账户标识猜测。原生 HTTPS 授权地址由用户显式打开；仅 Google Antigravity 官方域名进入 Google AccountChooser，不向第三方链接附加 Google 邮箱。不新增 OAuth 客户端、不存储 token。官方 https://antigravity.google/docs/remote-agents/ 与 /cli-features 说明云端插件独立于本地插件。未构建、未测试；原生多账户返回及断开语义待设备验收。
