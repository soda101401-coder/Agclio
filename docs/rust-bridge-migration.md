# Go Bridge 迁移验收

最终目标是由 Rust Bridge、Rust Runtime 与 Android 原生层完整承接本地 Go Bridge 的职责，APK 不再构建、打包或启动本地 Go Bridge。保留 AGY Hub 与 ACP 的原生业务和旧远程协议兼容；远程协议兼容不构成本地 Go 依赖。Hub 与 ACP 的选择遵循现有 Agent 和会话协议配置。完成各生产调用方及持久化所有权替换后才移除本地 Go 产物，保留用户数据和独立安装的 Go 开发工具。下文各阶段记录为当时的迁移状态，不替代本最终交付条件。

| 阶段 | 职责与目前状态 | 验收 |
| --- | --- | --- |
| 1 | Rust Runtime Core 负责 PTY、stdio、子进程回收，Rust Bridge 负责本地服务生命周期和事件传输。Codex 核心路径已有 Android 预览入口。 | 禁止启动本地 Go 后验证启动状态、RPC、事件恢复、CLI 异常退出与重启。 |
| 2 | Codex 历史用量、上传附件、Cloud 及 CLI 安装更新已接入独立路径。Cloud 复用官方 CLI 和已绑定的 Rust 进程监管。带两份 ARM64 Rust 二进制的构建可在已安装独立 Linux 被选中时使用此路径。参考 `pkg/codex` 与 `pkg/handlers`，复用现有组件索引和文件系统映射。 | 用预览 APK 完成官方授权，从前端发送并结束真实任务，验证审批、附件及重启后历史。 |
| 3 | 逐个接通 OpenCode、Claude Code 和 AGY，复用同一进程监管、连接与错误契约。AGY 由并行任务负责，在单独验收后接入。 | 每个 Agent 独立验证已安装组件、账号、任务及进程回收。 |
| 4 | 收口仍由 Go 提供的文件、Git、检查点、会话和其他共享服务。用路由清单和实际调用方核对覆盖，清理本地启动和打包依赖。 | 在不启动 Go 的 ACP/Codex/OpenCode 原生执行路径上验收，并单独回归启用 Hub 兼容模式及其他尚未迁移功能。 |

OpenCode Mobile 的 `engine/phone` 提供独立 Rust 守护进程，按模块管理启动、持久状态、调度和上游客户端。`startup.rs` 使用父进程管道监测所有者，并有独立生命周期测试。Agclio 复用自己的 Runtime Core 与运行环境规划，按职责迁移 Go 接口。参考 [OpenCode Mobile 的 Rust 引擎](https://github.com/Eslamasabry/opencode-mobile-next/tree/master/engine/phone)。

## 宿主与 Codex 绑定迁移（待验收）

Rust APK 在本地模式下由 LocalServerManager 持有 Android 宿主进程，不等待环境安装、Agent 选择或账号登录。Codex 使用同一个已认证宿主连接，通过 `POST /api/local/codex/bind` 传入现有 RuntimeEnvironment 生成的启动计划，通过 `POST /api/local/codex/stop` 释放子进程；RPC、事件、附件和历史元数据继续使用原协议。子进程退出、启动失败和环境切换不应退出宿主；启动和停止串行，重绑定使用新事件代次。宿主的状态与旧服务状态分别记录，最终须收口至公共状态接口。

本次没有迁移组件下载、其他 Agent 和公共服务路由，也没有去除旧本地 Bridge 的打包与启动。现有旧服务仍在为未迁移调用方工作，不代表 Go-free APK 已完成。新增 CI 以模拟 CLI 验证宿主存活、失败、退出、停止和重新绑定；Android 编译及真实账户、真实任务和设备环境切换须另行验证。

## CLI 与终端核心链路验收边界

依据现有 Go `pkg/codex/manager.go`、`pkg/opencode/manager.go` 与 Android 的 ACP、Codex、OpenCode 适配器，复用原生 CLI 协议和 Runtime Core。源码核对不代替真实设备验收。

- Codex：官方 app-server 默认 stdio JSONL；沿用 initialize/initialized、thread/start、thread/resume、turn/start、turn/interrupt、事件及审批。恢复原 Go 的线程订阅契约：只读历史不订阅，在需要订阅的操作之前按需恢复；成功 start/resume/fork 记录订阅，unsubscribe/archive/delete/revert 或进程退出清理。保留原通知 opt-out，服务端撤销审批事件携带对应请求 key。暂不迁移空闲线程定时回收策略，不自动卸载活跃或未保存会话。参考 [官方 App Server](https://developers.openai.com/codex/app-server)。
- OpenCode：保留原 Go 已使用的实验性 v2 `/api` HTTP/SSE，而非改成 v1 或自行实现模型协议；prompt 接受不等于任务结束，按 execution 事件及 active 查询确认。无 Go 的独立 glibc Linux 接入独立进程，已有 Go 环境保持兼容。参考 [官方 API](https://opencode.ai/docs/api)。
- AGY：现有 ACP v1 stdio 实现不声明客户端 terminal/fs 能力，由 Agent 自身执行并返回 session/update、工具结果及审批。客户端代执行 terminal/* 是独立可选能力，未验证需要时不新增。AGY ACP 的原生 TUI 入口独立使用，尚未证明同会话双向恢复。参考 [ACP v1](https://agentclientprotocol.com/protocol/v1/overview)、[Terminals](https://agentclientprotocol.com/protocol/v1/terminals)。
- 终端：复用原生 TerminalSession 与 Runtime Core PTY，传输原始字节、输入、窗口尺寸和真实退出结果；不把 ANSI 终端输出猜测为聊天协议事件。

停止条件：完成以下真实验收后才确认核心链路交付；目前全部为待设备验收，不因接口或源码存在而标记通过。固定 APK、运行环境、实际 CLI 版本及账号，禁用本地 Go 后验证，不新增外围功能，不继续无证据推测式修补。

| 验收对象 | 最小操作与通过条件 |
| --- | --- |
| AGY ACP | 真实登录、读取模型，发送请求并执行包含 stdout/stderr 的命令，收到工具调用与实际结果；需审批时可接受/拒绝；停止后收到终止结果，再打开原 ACP 会话恢复历史。 |
| Codex | 登录、选模型、新建线程，执行有输出和退出码的命令；验证审批拒绝/接受、turn/interrupt；重启 app-server 后从已保存线程继续，确认 thread/resume 及实时输出、最终状态和历史一致。 |
| OpenCode | 在无 Go 独立 Linux 启动 serve 并通过认证健康检查，使用支持当前 v2 API 的 CLI；发送 prompt，确认真实文本、工具进度、结果、审批和 interruption 事件；断开 SSE 后确认会话及审批恢复。 |
| PTY | 在选定环境与项目中运行各 CLI，确认实际 HOME/PATH/cwd、输入、Unicode/ANSI、尺寸变更、Ctrl-C、最后输出和退出码；返回聊天时仅对已验证的原生会话执行恢复。 |
| 隔离与退出 | 一个 Agent 退出不影响公共宿主及其他 Agent，旧连接审批不能进入新进程，环境切换后旧子进程已回收，错误与断线不被报告为正常完成。 |

本阶段已增加 Codex 订阅状态回归测试源码。尚未构建、运行测试或设备验收；Claude 原生协议、AGY Hub、OpenCode 旧自定义提供商等不属于本阶段最小执行闭环的交付声明。

## 接口覆盖核对（基准 main 6c7d15d；分支 ebb5ab4）

以下按 Go 的真实入口登记，而不是按界面数量估算。Rust 宿主与 Android 直连是已写入代码的实现；没有完成编译和设备验收前不能标记为完整交付。

| 接口族 / 原入口 | Android 调用方 / 所有者 | 当前迁移边界 |
| --- | --- | --- |
| /api/health, /api/status, /api/server/info, /api/shutdown | LocalServerManager, AgyBridgeService, BridgeInfo | Rust 已提供基本宿主 HTTP 和独立存活状态；旧公共连接和状态流仍未收口。 |
| /api/auth/{login-url,start-login,forward-callback}, /api/agy/accounts/**, /api/agy/hub/diag, /api/agy/cli/** | AgyAuthService, AgyAccounts, BridgeInfo, AGY 适配器 | 原生 AGY Hub 管理、认证和 CLI 仍有 Go 依赖。 |
| /api/models{,/refresh}, /api/quotas{,/refresh}, /api/instances/**, /api/abort, /api/conversations/**, /api/system-prompt, /ws | AGY 模型、聊天、会话服务及事件连接 | 未迁移完整状态机、事件、恢复、导入导出。 |
| /api/codex/{status,rpc,requests,requests/{key}/reply,ws,turns-meta} | CodexBridgeClient, RustCodexRuntime | 宿主动态绑定及原协议已接入；真实账号和任务未验收。start/restart 通过本地 bind/stop 完成；cloud 仍由既有独立入口处理；cli/{job,install,update} 由 Android 本地任务与共享安装器接管，实际安装待验收。 |
| /api/claude/{session,voice,auth/**,usage,settings,providers/**,memory/**,mcp,plugins/**,cli/**,attachments/**,sandbox,status,info,sessions/**} | ClaudeBridgeClient 及 Claude 设置、会话 | 尚未迁移原生服务。 |
| /api/opencode/{x/**,status,start,restart,oauth-callback,credentials,mcp/**,cli/**,custom-providers/**} | OpenCodeBridgeClient | 无 Go 的 glibc 独立 Linux 已接入监督进程、宿主 HTTP/SSE 转发、状态、重启及原生凭据列表；OAuth 回调兼容、旧自定义提供商、MCP 配置、全局附件和设备验收仍待完成。有 Go 环境保留原路径。 |
| /api/projects{,/add,/remove,/create} | IdeApiClient、AgyProjectService 及工作区 | 无 Go 的独立 Linux 已接通共享项目目录及空项目管理；模板、自定义父目录和其他调用方仍待迁移。 |
| /api/fs/{browse,mkdir,roots,stat,new,rename,chmod,transfer,delete,compress,extract,archive/list,search,raw,upload} | FileExplorerApi | 待迁移；需覆盖二进制流、权限、路径、符号链接、归档安全。 |
| /api/tree, /api/file/{read,save,patch,create,delete,rename,copy}, /api/search, /api/upload, /artifacts/**, /attachments/** | IdeApiClient、文件及附件客户端 | 无 Go 的独立 Linux 已接通共享项目内 IDE 文件树、读写、行补丁、创建、删除、重命名、复制及目录浏览；全局搜索、上传、附件和完整文件管理器仍待迁移。保存支持哈希冲突及原子替换。 |
| /api/git/{status,init,clone,config,branches,checkout,branch/create,stage,unstage,discard,commit,push,pull,stash,stash/pop,diff,log,commit/details,commit/diff,commit/content} | GitApiClient | 无 Go 的独立 Linux 已接通现有 GitApiClient 请求：通过宿主认证绑定执行计划，以绑定代次匹配请求，调用 Runtime Core 执行所选环境 Git；clone 和其他调用方未迁移，真实仓库、推拉及凭据未验收。 |
| /api/checkpoints/{settings,project,projects,history,turn,bind,lookup,preview,restore,diff,delete} | ProjectCheckpoints | Rust 已实现 standalone 全部主要操作；无 Go 独立 Linux 的共享项目接入除 restore 外的全部主要操作。Host 恢复、并发协调、构建/设备验收及所有权切换待完成。 |
| /api/memory/{context,sync,applied,undo,list,save,delete,search,history/list,history/get,history/save,history/delete,history/clear} | MemoryBridgeClient | 待核对本地历史/记忆的现行产品策略及存储兼容性。 |
| /api/mcp/config, /api/agent-skills/** | MCP 配置、AgentSkillsClient、各 Agent 配置页 | 待迁移共享配置、来源记录、下载、安装、更新、移除及 AGY 插件动作。 |
| component-tool | SharedTools、LocalCliJobs、RustCodexRuntime | Android 宿主通过一次性 component-tool 执行库存、选择、清缓存、下载、版本查询与 CLI 安装，共用同一目录和文件锁；不再启动或连接公共服务。HTTP 安装任务由 Android 拦截，SharedTools 与 LocalCliJobs 复用 ComponentTasks 任务注册、取消及独立安装进程；进度、取消、更新和实际安装仍待验收。 |
| 本地安装器、环境适配层、终端、Paseo | RuntimeEnvironments、AndroidHostRuntime、LocalTerminalManager 及相关设置 | 现有执行规划和 Rust Runtime 可复用；全部环境管理 API 尚未接入宿主。Paseo 独立运行需要实测。 |

本阶段历史基准下未迁移的本地 Go 路径包括 LocalServerManager 旧启动、RustBridgeRelay、TermuxBridgeAssets.componentCommandBinary、Go APK 产物、Go 内的 relocate 和各 Agent/共享服务；后续进展见对应阶段。最终须保留 Hub 业务与远程协议兼容，同时移除本地 Go 运行依赖和 APK 产物。

本轮组件库存和选择、清缓存通过实际 Rust HTTP fixture 检查；APK 构建与发布工作流保持仅手动触发，产物依然包含旧 Go，不能作为最终交付。设备验收应记录 APK SHA、环境/ABI/libc、CLI 来源及版本、认证与真实任务、切换及进程回收、公共文件/Git/检查点操作、无 Go 产物和进程证据。


## 双分支整合阶段

以 `bbd7d82` 的 components/services/Cargo 实现为基础，保留 `473afc9` 的动态宿主 Codex、Android 生命周期和安装状态。删除旧 component_store/component_sources/component_workspace；公共服务已挂载到 Rust standalone，但未完成 Android 所有调用方切换。Claude、AGY、OpenCode 运行绑定、公共服务路由/存储兼容、Go 打包和启动清理仍需独立验收。当前未执行编译、APK 打包或设备测试。

独立静态核查确认 Go Memory 需要 front matter、INDEX.md 和 `.antigem_bridge/memory/state.json`；Checkpoint 实际根目录为 `.antigem_bridge/checkpoints`，原 Rust 实现存在空成功响应。现仅暴露符合既有格式的 Memory 列表和 Checkpoint 设置读取，其余操作明确返回 501，避免覆盖真实数据或把未完成操作报告为成功。尚需迁移完整写入、历史和快照语义；未进行构建或运行验证。

## 本地组件管理职责整改

基于 e884ad7，Android SharedTools 的库存、版本选择和缓存清理改走现有宿主 stdio 安装器，不再调用 LocalServerManager.ensureRustHost。Rust 安装器复用 Store、ToolWorkspace 和现有 HTTP 兼容实现的存储操作；不新增仓库或下载逻辑。新增源码级 smoke 用例覆盖直接库存、非法版本、切换、停用和清缓存。未执行编译、smoke 或设备验收。公共服务生命周期、各 Agent 完整调用链和其余验收项仍待整改。


## 公共 MCP 过渡整改

内置 AGY ACP 的分配标识使用 runtimeId|AGY|acp，与既有 AGY 文件配置分配隔离。SharedMcpManager 继续维护同一目录和互斥锁，ACP 新建/恢复读取临时 stdio 投影，保留原有 provider 私有条目且名称冲突时拒绝覆盖。当前仅支持 stdio；HTTP 能力、原生工具发现与认证、已连接会话动态更新需实测。Codex reload RPC 失败向调用方传播。Rust MCP 配置处理兼容既有 IDE content 结构，对损坏配置拒绝读写、选择单一原有路径并原子保存。宿主 HOME 与 guest HOME 尚未完成绑定；不将旧 Rust 配置接口视作已接通的 AGY ACP 配置。

后续在统一服务连接和作用域绑定完成后迁移同一目录至 Rust，保留原有 ID、分配和配置格式，独立安全存储凭据；接通 Codex OAuth 与真实状态、OpenCode MCP 能力，并验证环境切换与共享工具。不得覆盖非应用管理配置。源码测试用例已增加，未运行构建、专项测试或设备验收。

Codex 原生 MCP 状态读取不再把存在配置或空错误推断为已连接；接通分页、认证字段、原生 OAuth 启动与完成事件刷新。远程端点继续保留原 ACP provider 参数，不读取本机共享分配。未执行构建或真实 CLI 授权验证。

## OpenCode 原生后端收口 · 第一阶段

- 独立 Linux Rust Runtime 的启动探针解析认证后的 `/api/info` v2 服务身份（版本、PID、URLs、paths），只有通过校验才发布原生端点；状态查询复查真实 HTTP 健康并显示服务自报版本，不再将已安装或仍存活的进程视作就绪。暂时探测失败不自动杀死可能仍在执行任务的进程，保留显式重启和现有死亡监管。
- SSE 接到 `location.shutdown` 后重新建立连接，复用已有会话、活动执行、权限及表单的 resync；不重放提交或审批。状态查询传播协程取消。旧远程接口和原生 PTY 不变。
- 参考 [官方 API](https://opencode.ai/docs/api) 与 [OpenCode Mobile OC2 driver](https://github.com/Eslamasabry/opencode-mobile-next/blob/master/engine/phone/src/opencode2.rs)。本阶段只核实基本 v2 身份字段，未完成完整 OpenAPI 契约协商；实际设备 CLI 版本及端到端鉴权仍待验收。
- 剩余本地 Go 路由：持久化 MCP 配置、自定义 provider CRUD/模型探测、兼容 CLI job 及上传调用方。官方实验 MCP 增删只作用于运行期，持久配置仍需保留原有 overlay 和用户原生配置边界。未构建、未运行测试、未合并 main。

## AGY Hub Rust 管理迁移（过渡阶段）

- 新增 `native/local-bridge/src/agy_hub.rs`，在现有 Rust Bridge 内定义独立 Hub 管理器，按 RuntimeEnvironment 的完整启动计划复用 `stdio-v1` 和 `owned_tree`。保留启动代次、串行启动/停止、端口占用拒绝、真实退出及停止确认；不接管或杀死外部 Hub，不把启动帧视为服务就绪。
- 移植 Go 的 CSRF 根页面发现格式（响应头、JSON、HTML），有界读取，禁止代理/重定向，不输出凭据。结果仅为候选。新增 `agy_hub_owner.rs`，记录监督器 PID/starttime、检查其子树及 `/proc` TCP/TCP6 监听 socket inode，HTTP 探测前后核对同一监听集合及代次。证据不可读、外部监听、代次失效均不发布候选。该检查是非原子快照，Android `/proc` 可见性及真实原生 RPC 鉴权仍需验证；不发布给现有 RPC。
- Go 兼容安全请求头转换已实现为输入长度不变的内存操作：验证 12 位 token，保持 20 字节长度，支持旧头轮换与幂等处理，缺失或混合锚点时拒绝修改。新增 `agy_hub_image.rs`：按应用私有目录、OS 文件锁、真实 ELF 与已知 SHA-256 核实源文件，将补丁写到独立私有副本（完整写入后才赋执行权限、禁止覆盖既有文件、退出清理），共享 CLI 保持原样。Rust 管理器持有租约至 Runtime 退出，清理不明确时拒绝重绑；Go 尚不参与该锁，必须由 Android 显式交接。该副本准备仍未与真实启动计划连接，launcher/loader、Android 执行权限与组件版本来源待确认。新增 `agy_hub_feedback.rs` 并接入进程输出：双管道有界读取、原生 Google 登录 URL 校验/一次性读取/过期/进程退出清理、崩溃分类及输出统计，不保留原始日志或将 OAuth URL 写入日志。暂不挂载路由或改变 Android 生产选择：下一阶段须将私有镜像与实际启动计划、Go 所有权交接、登录请求关联、原生 RPC 就绪/恢复及兼容状态 API 接入现有 Rust 宿主。未启动第二个 Hub，保留 Go 生产管理路径和远程 Hub。源码测试已添加但未运行；未构建。

- Rust 宿主已新增显式预览路由 `/api/local/agy/hub/{bind,stop,status,probe,diagnostics,login-url}`，仅在独立已认证 host 且设置 `AGCLIO_AGY_HUB_PREVIEW_DIR` 时挂载。复用已有宿主鉴权及关闭信号；绑定时核对原生 Hub 参数、准备私有 ELF、替换启动计划的直接可执行文件并持有镜像/租约至 Runtime 退出。所有响应禁止缓存，代次校验，CSRF 仍只是候选、`rpcReady=false`。不替换 `/api/status` 或旧 Go 路由；当前 Android 生产未启用此环境变量，需先完成 Go 交接。仅支持直接 ELF，不接管 Linux loader/wrapper；异常宿主退出后的私有副本清理仍待补充。未构建、未测试。

### 公共文件服务：IDE 搜索与项目模板

- `/api/search` 独立于 `/api/fs/search`，使用已有 regex 依赖匹配 UTF-8 内容，返回 IdeApiClient 所需 `path/lineNumber/lineText` 数组；RustPublicServices 映射共享项目路径。限制文件大小、扫描和返回量，跳过符号链接；未复刻 ripgrep 的 gitignore 规则，取消/截断提示尚未接入前端。
- `/api/projects/create` 接入空项目及 Python、Node、Web、C++、Kotlin 模板，共享项目树内自定义父目录；拒绝覆盖现有项目，原子保存自定义项目登记。外部目录及 Guest 私有目录仍未开放。
- 完整 `/api/fs/*`、二进制流、公共附件/Artifact、Git clone/凭据及其他调用方仍待完成契约适配、权限、进度和取消。保留 Go 路由。未构建、未运行测试。

### 公共持久化：旧数据只读接续

Rust standalone 路由现在直接读取既有 `.antigem_bridge/memory/state.json` 的 chats、excluded、applied 映射及 `.antigem/memory/history` Markdown；接通 history/list、history/get、applied 和 search。Checkpoint history/lookup 读取原 SHA-1 项目目录、project.json、records.json，按旧 Summary 形状返回真实数据，不生成新快照或替换 Git 对象库。损坏 JSON、路径越界、历史文件缺失均报错；历史搜索保留项目范围，但分词策略不是 Go 的完整同义实现。旧自动上下文注入和同步继续暂停。此阶段只读：未完成手动写入、删除、导入导出、项目绑定、快照、恢复、跨运行环境身份绑定及 Android 主动路由切换。不能据此移除 Go 数据服务。已添加源码 fixture，禁止构建和运行测试，待后续验收。

- Android 现有 Rust 宿主提供稳定私有预览目录和 `Session` Hub 接口；`RustAgyHubRuntime` 复用 Termux 环境与 CLI 解析，保留原 HOME、项目、上传/Memory 路径和 Go 的原生 Hub 参数，核对直接 ELF ABI/libc，旧 Go 停止后计算启动源内容 SHA-256（不是上游签名）。`LocalServerManager` 新增内部显式交接：串行停止旧 Go、核对端口释放、以 `--no-hub` 重启其余服务、绑定 Rust；明确停止后才反向恢复 Go。运行环境切换先停止预览。没有生产 UI 调用方、未切换既有 RPC/状态；进程内抑制不等于跨应用进程的所有权证明。独立 Linux、launcher/glibc、异常退出与原生 RPC 验证待处理。未构建、未测试。

### 公共文件服务：共享项目浏览及二进制流

- `FileExplorerApi` 普通请求和独立传输客户端通过 `ExplorerRequest` 接入既有宿主，当前仅无 Go 的独立 Linux 共享项目树；远程连接继续使用其原协议。`roots/browse/stat/search` 对齐 Android 返回字段，文件名搜索支持相对路径、隐藏项、仅文件、结果上限与截断标记。目录详情暂不递归统计，明确 partial；搜索后台扫描有上限但未实现客户端断开后立即停止。
- `/api/fs/raw` 与 `/api/fs/upload` 采用 Axum 二进制流，目录描述符逐级 O_NOFOLLOW，下载按打开时文件大小发送，短读报错；上传 8 GiB 上限、同目录独占临时文件、完成后按 rename/overwrite/fail 原子发布，错误/请求丢弃清理。Android 保留上传和下载字节反馈，下载校验长度且原子替换，取消检查仍不保证立即中断阻塞网络读取。`/attachments/**`、`/artifacts/**` 复用流式读取，尚未全面接通 Android 调用方。
- 批量移动复制删除、权限修改、归档及 Guest 私有目录仍待迁移，未开放其他路径。保留 Android PhoneSource 和 Go 兼容路由。未构建、未运行测试。

- Android 预览绑定新增只读原生 `GetAuthStatus` 验证（复用 Wire 生成协议和原有请求头，独立无代理、无重试、无重定向连接），Rust 归属/CSRF 候选探测前后比对同一代次与 token；有明确 AuthResult 才标记 READY，已登录与未登录分开表达，失败不保留旧登录状态。新增独立预览状态流及按 1s/10s 轮询、三次未确认标记不可达、退出终止观察。此为 Android 侧预览判断，Rust HTTP 路由仍不宣称 RPC 就绪；不写入正式 Hub 状态或 CSRF 缓存，不自动重启或退回 Go。尚未实测 Android proc、真实 CLI 或认证，未构建。

### 公共持久化：独占 standalone HOME 手动写入

新增旧格式 Memory 手动保存/删除、历史编辑/删除/清空、Checkpoint 设置/项目决定/消息 key 绑定，保留原 JSON 未知字段和 history tombstone。Rust 使用同 HOME 下 advisory lock、同目录私有临时文件、fsync/rename、可恢复事务日志及外部变更冲突检查；旧 Go 不参与锁，部署前必须完成独占写入交接。Android host 在明确运行环境 HOME 绑定前拒绝公共持久化路由，避免读写错误目录；远程 Go 与现有生产路由保持原状。自动 context/sync 及旧 block undo 暂不开放，Git 快照/恢复/清理和跨账户身份、导入导出仍未完成。fixture 仅新增未运行，无构建。

- `/api/fs/new`、`/api/fs/rename`、`/api/fs/chmod`、`/api/fs/delete`：原文件管理器 JSON 契约接入 RustPublicServices；新建独占、renameat2 NOREPLACE、描述符 fchmod、批量删除逐项结果与递归上限。权限仅普通 0777 位；不支持 renameat2 的环境直接报错，删除中途失败可能已删除部分子项，未接入 Git change 通知或即时取消。仍待复制/移动、归档、Android 手机文件及 Guest 私有路径完整接入。未构建、未运行测试。

- 过渡期 Go 与 Rust 使用同一 app-private `hub-owner.lock`：Android Termux 启动旧 Go 时提供 owner 目录，Go 在启用 Hub 时先校验目录和文件身份、获取非阻塞独占 flock 并持有至 Bridge 退出；`--no-hub` 不取锁，其他 Go 服务不受影响。Rust 复用原锁，Android 统一目录准备逻辑。未修改远程/独立 Linux Go 启动参数。此锁限制更新后的受管进程，不覆盖旧 APK、外部手工 Hub 或异常退出后残留子进程；端口与真实归属校验仍必须保留。未构建、未运行测试。

补齐 standalone Checkpoint projects 真实项目枚举、记录数量和存储体积；修复事务重复目标校验、历史身份冲突、空历史删除 tombstone，并将同步磁盘锁和读取移至 blocking worker。Android Host 仍待正确 HOME 绑定；未启用快照写入或恢复。旧 Go 与 Rust 不可并发写同一 HOME。源码变更未编译/运行。

- `/api/fs/transfer`：接入 FileExplorerApi 批量复制/移动契约及逐项结果；复制在目标目录私有暂存后发布，移动使用原子 rename；拒绝将目录移入自身、符号链接/特殊文件复制及越界，支持 rename/skip/overwrite，覆盖非空目录与跨设备移动暂明确报错，不删除原目标或原文件。复制大小/节点受限；实时进度与取消未接入。删除旧未使用的 Rust transfer handler，Go 兼容入口保留。未构建、未运行测试。

- `/api/fs/compress`、`/api/fs/extract`、`/api/fs/archive/list`：接入 FileExplorerApi 现有请求，生成 ZIP，支持 ZIP/JAR/APK/AAR/WHL/EPUB、TAR、TGZ、GZ 解压（GZ 单文件不可浏览），2000 项浏览上限；复用 Cargo 已有 zip/tar/flate2，暂未支持原 Go 的 bzip2。描述符约束源和目标，拒绝路径穿越、归档链接/特殊文件及重复文件名；归档全量检查后发布，默认新目录原子发布，显式已有目标按顶层项避让冲突、逐项发布（不保证全局事务），显式覆盖暂拒绝。8 GiB/10 万项限制，压缩目标不允许置于源目录内，尚无实时进度/即时取消。删除被替换的旧 Rust 归档 handler。未构建、未运行测试。

- Hub 宿主关闭现在等待独立的管理器清理任务（最多 6s），不再被原 HTTP 750ms 关闭窗口直接取消；Android 对具备 Hub 预览能力的宿主保留 8s 等待。Runtime 报告清理不明确时保留私有镜像作为恢复阻断标记，并在宿主存活时继续持有 owner 锁；更新后的本地 Go 也拒绝在锁内发现该镜像时启动 Hub。正常确认退出仍清理镜像并释放锁。未证明异常宿主退出的进程树已回收时不自动删除阻断标记；不声称 SIGKILL 后可自动恢复。未构建、未测试。

### Git clone（独立 Linux、无 Go）
- `GitCloneDialog` 优先 `LocalGitClone`；复用 `RuntimeEnvironment.start`/`collectRuntimeCommand` 及 Rust stdio 监管，使用当前 Guest 的 Git CLI、HOME、PATH 和原生 credential helper，真实 carriage-return 进度，协程取消终止进程树。克隆到共享项目暂存目录，完成后由已有 `/api/fs/transfer` 原子无覆盖移动；失败/取消不跟随仓库符号链接清理暂存目录。禁止 URL 内嵌凭据，仅支持 HTTPS，原远端及 Termux 兼容入口保留。
- 参考 https://git-scm.com/docs/git-clone 和 https://cli.github.com/manual/gh_auth_setup-git；现有 GitHubManager 仍固定 Termux，Guest 登录管理需另行接通，未自动复制账户密钥。Rust HTTP `/api/git/clone` 旧入口仍未迁移，独立 Linux 页面已绕过它。未构建、未运行测试。

- 对已通过原生 RPC 验证、Runtime 明确回收且非零退出的预览 Hub，Android 同一宿主/环境/端口/安全头/CLI 指纹下延迟 2s 最多自动重绑一次；未就绪、RPC 不可达、宿主丢失、清理不明确、环境或组件变化均不触发自动重启。显式重启可重新读取组件，复用已有 `stop`/`bind`；普通 Bridge 重启保留当前预览选择并在兼容服务健康后重绑，失败仍保持 Go Hub 抑制。Rust status 与 bind/stop 串行，避免丢失绑定响应时误判空闲。预览尚未接入正式 UI，未构建、未测试。

### 公共附件 JSON 兼容入口
- `/api/upload`：保留 Go/Android filename/base64Data/projectPath/ChatAttachment 契约，独立 Linux 无 Go 模式通过 AttachmentRequest 路由 Rust；16 MiB 原始内容上限、24 MiB JSON 上限、共享项目内 `.agclio/attachments`，描述符建目录与暂存原子发布，无 Agent 私有路径覆盖。
- `/attachments/project/**`：受认证保护，仅可访问 `.agclio/attachments` 下文件，复用二进制流；AgyBridgeService 将返回的相对 URL 转成逻辑桥地址，HubMediaResolver 识别公共附件并通过现有客户端获取。保留旧 `/attachments/**` Rust 目录读取和 Go 兼容，不迁移原 `.gemini` 历史附件。公共接口返回共享宿主路径，Agent 各自负责所选环境路径映射及附件协议；原生播放器/Coil 直连、Artifact 剩余调用、Range 和大附件专用二进制入口仍待补齐。未构建、未运行测试。

### APP 所有权与 Memory 环境绑定

APP 选择真实运行环境、确认 guest HOME、准备既有 LinuxEnvironmentLease 目录及绑定请求身份；Rust 按认证请求中的发行版 ID 解析现有 rootfs/root，持有与 Android 维护相互排斥的 POSIX shared use.lock 至操作完成，继续使用原 Memory 目录和事务引擎。仅无 Go 的独立 Linux 路径启用 Memory 手动管理，保留远程和已有 Go 路由；Checkpoint Host 路由继续关闭，待运行时 Git 接入。旧历史是按环境公共归档，不能推断原账户所有权。用户切换环境时旧编辑器应携带首次加载身份。暂限 guest HOME /root，其他环境不隐式迁移。未构建、未运行测试。

APP Memory 请求已接入既有公共路由分发，页面从首次加载到编辑/删除始终携带存储范围；本地 Go/Rust 后端归属变化同样要求重新打开。历史页通过 Android CreateDocument 导出已经读取的 Markdown 原文，不让 Rust 访问用户选择的外部文件位置，导出不修改归档。历史导入与多条导出尚未接入，未构建及运行测试。

同发行版重装/替换 HOME 也会使旧页面身份失效：APP 记录 HOME 的 dev/inode，Rust 获取环境 lease 后重新校验。此为文件系统身份隔离，不推断旧归档的 Agent 登录账户。

### GitHub 原生凭据与运行环境
- GitHubManager 的本地独立 Linux 操作绑定到当前选定 Guest；账户状态包含环境标识，切换环境清除旧状态并取消旧环境任务。登录、仓库列表、Git identity 和 gh auth setup-git 使用相同 Guest 的 HOME/原生凭据；Token 通过现有 Runtime 监管 stdin 管道传递，不复制 Termux 账户数据。旧 Termux/SSH 入口仍保留。
- 显式安装 gh 使用发行版已有包管理器（apt/dnf/apk；Termux pkg），未新增下载器或服务；GitHub 页面显示环境标签。独立 Linux 登录取消使用既有运行树监管。原生 CLI 的实际安装、登录和私有仓库访问需真机验收。参考 https://cli.github.com/manual/gh_auth_login 与 https://cli.github.com/manual/gh_auth_setup-git 。未构建、未运行测试。

### Checkpoint：独立 Git 对象库实际快照与预览

新增 Rust standalone turn/preview/diff：沿用旧 SHA-1 项目目录、git 对象库、refs/antigem/cp/<id> holder tree、records.json 和消息 key，使用独立临时索引，不写用户 Git index/分支；保留嵌套仓库单位、忽略规则、超限文件记录、late/mid_turn 及其他会话提示。Git 指令参照官方 https://git-scm.com/docs/git-update-index 和 https://git-scm.com/docs/git-ls-files 。为防误删，保留旧引用，暂不自动清理；超过容量/每会话数量上限明确拒绝新快照。预览生成临时索引及不可达对象但不修改工作区。当前独立 Git 执行只适用 standalone；Android Host 仍待 guest Git、HOME、project 三者绑定，恢复和删除未开放。新旧索引策略及全局忽略、filemode/ignoreCase、嵌套 worktree 细节尚未验收；未构建、未运行 fixture。

### Git 旧功能契约补齐
- `origin` 不存在时调用原生 `git remote add`，存在则 set-url；首次 push 使用原生 push.autoSetupRemote 默认行为（尊重显式用户配置，不修改持久配置）。未推送历史和无 upstream 的计数使用 rev-list，首次提交的 changedFiles 使用 --root/-z 并解析 rename/copy；新文件 diff、未出生分支的 unstage 接入 Git 原生命令。限定提交 hash 及字面路径匹配。push/pull 使用 600s Rust / 620s Android 超时，Android coroutine 取消对应 HTTP Call；服务端断开后的进程树回收仍需运行时验证。暂未实现流式 push/pull 日志及 discard untracked 完整兼容。参考 https://git-scm.com/docs/git-config 与 https://git-scm.com/docs/git-diff-tree 。未构建、未运行测试。

- 独立 Linux Hub 预览宿主增加 guest 绑定契约：从应用已存在的发行版 rootfs 和 runtime-stdio 执行记录推导路径，独立核实 guest ELF 源、私有目录和代次；保持原 Crest/PRoot 外层启动参数，只使用固定 guest 私有 Hub 镜像路径，不再假设 argv[0] 是 AGY。复用 Runtime Core 原生 `stdio-v1` 持久记录，只有外层回收凭据、退出码与 inactive lease 一致才确认 guest 停止并清理共享 blocker。Android 仍需接入此 guest 契约、使用既有 LinuxEnvironmentLease 持久票据，暂未开放 Linux 生产切换。未构建、未测试。

Checkpoint 手动删除已接通 standalone：按 ID/时间/全部选择，记录及待删引用列表通过同一持久化事务发布；引用删除和 Git GC 可在下一次打开对象库时续接，删除前核对不与现存记录冲突。全部删除清空公开快照记录但保留空仓库及旧 last/index 引用，实际剩余空间如实返回；未迁移自动保留策略和完整目录回收。恢复及 Host Git 绑定仍未开放。新增删除后保留后续快照 fixture，未构建或执行。

- Android guest 预览接线复用 `IndependentLinux.plan`、`prepareManagedAgy`/`resolveManagedCli`、共享组件投影和 `LinuxEnvironmentLease`：固定 guest 私有 ELF 路径，保留 Crest/PRoot 真实 host argv，绑定前创建并 arm 原生 stdio 票据。终止须由 `inspectStdio` 核实外层回收、inactive lease、退出码及版本，未确认则保留票据。可在已确认 Go 的 Crest 环境进行交接；没有已启动 Go 的独立 Linux 只在旧 Bridge 不可达且 Hub 端口空闲时允许显式预览，恢复不强制启动旧 Go。仅支持 glibc 直接 guest ELF，仍未接入正式 UI/RPC；旧 Go 的 Linux guest 启动不使用 Termux 共享 flock，依赖现有 Linux 运行票据和 Android 串行交接，未实测。未构建、未测试。

### 公共媒体流与 Range
- `/api/fs/raw`、`/attachments/project/**`、`/artifacts/**` 共用单字节区间流式读取，支持 206/416、Content-Range/Accept-Ranges、suffix/open-ended range，If-Range 无校验器时回退完整内容，多区间回退 200；补音视频 MIME。Android 认证 HTTP 客户端识别现有逻辑桥的 raw 与 artifact 入口；远端 Go 模式保持原路由。文件传输客户端仅向已配置桥地址发送凭据，并关闭自动重定向。仍需处理原生播放器/Coil 独立客户端接入、历史 AGY Brain Artifact 路径及 Guest 私有路径，不将其映射至公共宿主目录。未构建、未运行测试。

### Checkpoint 恢复与撤销（standalone）

restore 预检旧树与当前树的 literal blob、权限和文件类型，先持久化 pre-restore 撤销快照再执行修改。普通文件经同目录临时文件、fsync 和原子替换，重建采用不覆盖现有文件的硬链接发布；仅删除已核对的文件，忽略未捕获项、目录冲突和 Git 元数据。逐文件复核当前内容，失败通过原 errors/undo_id 合约返回，保留撤销入口。尚未实现跨文件工作区原子回滚，外部 Agent 并发写入需 APP 停止/协调；单次预检上限 128 MiB（单个 Git 输出 32 MiB），超限明确失败。新增 restore/undo fixture 未运行。Android Host Git 绑定仍待完成，未构建。

- ArtifactDownloadHelper 改为 HubMediaResolver.copySourceTo 的二进制流、唯一缓存暂存文件及 MediaStore IS_PENDING 发布，取消/失败清理未发布条目；旧 Android 下载不覆盖同名文件。共享 Guest 项目路径通过 RustPublicServices 的既有边界验证映射为宿主可读文件，原生视频可直接读共享文件；HTTP 下载隔离普通网站与认证桥，校验长度且原子缓存发布。旧 Agent 专属 data URI 仍允许内存解码，Guest 私有路径与独立播放器直连 Rust HTTP 尚未完成；未构建、未运行测试。

### Checkpoint 自动保留收口

快照 durable record/ref 发布后按年龄、Agent+chat 的数量及项目实际占用执行清理，保留本次最新快照和 24h 内 pre-restore，较老 undo 按原 20 条/保留天数策略清理；容量不足最多四轮按旧到新删除，先尝试回收不可达对象。手动/自动清理复用同一事务与 pending-delete 恢复，并在 GC 前验证每个存活记录与 holder ref 一致。清理失败不冒充新快照失败，通过 cleanup_error/存储超限字段报告。不同于旧 Go 周期全库扫描，本轮只在成功 turn 后执行，不主动清理从未打开的项目；Android 仍未读取新增清理反馈，未构建或运行 fixture。

### Rust 公共历史归档

新增 GET /api/memory/history/export（可选 chat_id）及 POST /api/memory/history/import，使用 agclio-history-v1 JSON 封装原会话 ID、旧 metadata、Markdown 原文及 SHA-1 内容完整性校验。只读已保存且未排除的历史，不包含账户凭据、原生会话数据库或 applied before-image；导入不恢复 Agent 原生会话、不重启自动注入。Rust 校验大小、身份、路径、校验值及重复，完全一致跳过，冲突/墓碑/孤立文件拒绝整批，现有数据不覆盖。复用既有事务、目录和 INDEX。上限 16 MiB/2048 条；已接入 Android 客户端方法及本地路由，尚未增加归档文件选择 UI，未构建测试。

历史页已增加批量 JSON 归档导入/导出入口：Android SAF 读写用户指定文件，限制 16 MiB，导入前确认并携带页面存储范围；Rust 负责归档内容和事务。旧 Go/不支持归档的远程服务返回明确错误，未静默模拟。新增往返/重复/校验失败 fixture，未运行、未构建。

### Guest HOME 公共只读入口
- 复用 persistence_scope 发行版/HOME dev:ino 身份及 Linux maintenance/use.lock；新增 `/api/fs/guest/{operation}`（roots/browse/stat/search/raw），根列表展示 Linux HOME，只读虚拟路径 `/@agclio-guest/<distro>/<dev:ino>/root`，不暴露宿主 rootfs 路径，不允许旧发行版/重置前路径映射到新 HOME。目录浏览和文件打开复用描述符约束，搜索限时/限量；文件流复用 Range。租约保护打开及目录/搜索过程，下载继续读取已打开 fd（不阻塞整个环境维护）。选择器排除虚拟根，不把它用作 Agent/项目路径。暂不支持 Guest HOME 写入、IDE 编辑、跨目录移动或任意 Guest 根挂载；共享项目保持原路径及读写能力。未构建、未运行测试。

### Checkpoint Host Git 接入准备

复用现有 GitRuntime stdio-v1/owned_tree，将内部监督执行抽取为二进制 stdin/stdout 路径，普通 Git 继续保持文本返回；Checkpoint 独立 binding 携带环境 ID/HOME identity，使用 guest env 执行 Git 专用变量，保持输入输出与超时上限。该能力尚未挂载 Checkpoint 绑定/业务路由，Android 未切换，Go 仍保留。未构建测试。

### 实际聊天大附件链路
- 核查 ChatViewModel.startCopy → FileExplorerApi.upload：旧目标 ~/.antigem/uploads 不在 Rust 公共共享根内。独立 Linux 无 Go 改为 `/opt/agclio/projects/.antigem/uploads/<16hex>/<name>`，复用既有共享挂载和上传生命周期标记；Rust 仅为该明确的目录结构按描述符建立缺失父目录，原子无覆盖发布，最大 8 GiB，返回宿主路径而聊天引用使用已知 Guest 路径。Android 保留原有进度及删除流程，上传改为 OkHttp one-shot + coroutine cancel Call；远端及旧 Termux 路径保留，Paseo/ACP 私有上传不变。旧 Base64 API 保留兼容，不作为大附件链路。历史旧路径不迁移。取消和服务端发布的竞争、跨连接清理以及真实设备验证仍待处理。未构建、未运行测试。

### Checkpoint Android Host 接入（非恢复操作）

独立 Linux 无 Go 模式下，ProjectCheckpoints 请求复用 Memory HOME identity/环境维护锁，并使用独立的 GitRuntime 绑定代次，运行时 `env` 内设置独立 GIT_DIR/WORK_TREE/INDEX，保留 guest project 原身份与 SHA-1。共享项目真实磁盘路径和 guest HOME 双向映射，拒绝任意 guest-private 项目写入。设置、history、lookup、bind 不需要 Git 进程；project/projects/turn/preview/diff/delete 经明确选择的 Git 运行计划。不允许 Host restore，须另行完成工作区写入并发协调和实际设备验收。旧 Go 环境与远程仍保留，尚未退出 Go 生产依赖。未构建或运行测试。

Checkpoint 客户端新增存储范围缓存失效、后台 turn 固定范围、响应范围复核与必要返回字段检查；普通 Git 与 Checkpoint Git 绑定入口分别验证计划类型。没有移除 Go 启动/打包，现有 Go 环境继续兼容。未构建、未运行测试。

### 公共路由收口核查
- 对照 Go main.go 的文件/IDE/项目/Git 路由与 Rust services/mod.rs、Android 调用方：公共基础路由均已有 Rust 对应实现；旧 HTTP clone 本地不使用（LocalGitClone），远端兼容仍保留。修复遗漏的 `/api/fs/mkdir` 描述符递归创建边界，删除无路由旧 chmod 实现。项目注册保留名称、兼容旧 Rust 字符串数组和共享根范围内的 Go projects.json（原文件不修改；外部项目不导入，损坏 JSON 不覆盖）。Git discard 按原生 tracked restore / 指定 untracked clean 区分，批量未暂存修改只恢复工作树，空 untracked 列表不触发全量恢复；不清理 ignored 或强删嵌套仓库。
- Go git_status_changed 事件未发现 Android 消费者，GitSourceControlView 已每 3 秒刷新状态且显式操作后刷新；不为无实际消费者增加一套通知系统。保留旧 Go 源码供 Termux/远端兼容，整机 Go 退役仍取决于运行环境和其他 Agent 负责人。Guest HOME 只读、跨设备移动和流式 Git 日志为增强项，不阻塞当前共享项目基础服务迁移。未构建、未运行测试。

### 公共持久化 Go 所有权退役准备

更新后的 Go 在初始化 Memory/Checkpoint 管理器前获取同 HOME `.antigem_bridge/.rust-persistence.lock` 独占 flock 并持有至退出；`--no-persistence` 或 `AGCLIO_DISABLE_PERSISTENCE=1` 不构造两管理器、不开启旧清理线程，认证路由返回 410 与 `X-Agclio-Persistence-Owner: rust-v1`、generation、home。锁冲突返回 409，不影响其他 Go 服务。Go 不接受尚有 Rust 事务/删除日志的目录；Rust 等待锁最多 3s 后明确返回冲突。旧二进制不具备该契约，必须通过认证所有权证明再切换；本轮不启用 Android 启动开关，不移除 Go。新增所有权 fixture 未运行，未构建。

### Android Host 恢复接入

恢复请求经 checkpoint 独立 Git binding 与选定 HOME；APP 预备所有已知发行版 lease 目录，Rust 在阻塞工作线程对所有既有发行版获取 owner/use 排他 POSIX 锁并检查未确认 execution ticket 和维护 journal，直至恢复结束。运行中的独立 Linux Agent/终端拒绝恢复，不自动停止任务；现有恢复前撤销快照、逐文件核对及原子写入机制继续复用。UI 阻止已知同项目其他任务活跃时文件恢复，部分恢复不触发聊天回退或显示撤销成功。该锁仅约束参与现有 Linux 租约机制的执行路径，不保证其他 Termux/远程/外部进程或未参加租约的宿主调用无写入，仍需用户停止外部编辑；非全工作区事务。仅无 Go 独立 Linux 共享项目路径启用，未编译与真机验收；未开启 Go 持久化禁用开关。

### Termux 公共服务接管（共享项目范围）
- 已安装 Termux 且现有 Rust stdio 开关启用、Rust 宿主及执行器可用时，复用公共文件/IDE/项目/附件路由；不以旧 Go 二进制是否存在为条件，其他 Agent 可继续兼容 Go。独立 Linux 原接管规则保持不变，远程和旧 Termux 模式保留。Termux roots 使用宿主共享根，拒绝旧 Guest 私有虚拟路径；聊天大附件使用实际 Termux 共享项目路径，不再把 Guest mount 写入提示。
- Git 复用现有 generation/bind/stdio-v1，Termux 使用原生 Bionic Git、原 HOME/PREFIX/PATH/环境变量和宿主 canonical projects 根；Rust 只额外接受与实际共享根精确相同的 native root，不扩大 checkpoint binding。Clone 复用已有原子发布，处理宿主别名。Memory/Checkpoint 仍由原 Guest 专用所有权条件独立决定，不随公共文件接管切换。旧 HOME 私有目录、历史附件和外部项目尚未完成独立于 Go 的访问；无自动删除/迁移或隐式绕过。未构建、未运行测试。

- Termux 原 HOME 只读兼容：复用 Guest HOME 的描述符读取、浏览、详情、限量搜索及 Range 下载，固定 app files/home 根并验证 dev:ino，保留实际宿主路径及旧 `~/.antigem/uploads` 文件。文件管理根列表展示 Termux HOME；项目/附件选择器不开放该只读根。共享项目的写入、Git、归档及上传仍走原公共服务。未开放任意宿主目录或旧 HOME 写入，未迁移历史数据。未构建、未运行测试。

### IDE 文件接口安全收口与 Git 错误透传
- `/api/file/*` 旧 IDE 兼容路由改用共享根目录 fd-relative `openat(O_NOFOLLOW)`、`renameat2(RENAME_NOREPLACE)` 和已有安全删除/复制暂存实现。读、写、patch、创建、删除、重命名、复制不再依赖路径式 `File::open`/`create_dir_all`/`remove_dir_all`/递归复制；文件树改为从已打开目录 fd 遍历，符号链接只作为叶节点展示。保存保留 SHA-256 冲突响应、原权限、临时文件 fsync 与父目录 fsync；patch 使用读取时哈希二次校验。复制使用 8GiB/100k 节点/128 层预算、拒绝符号链接和目标覆盖。
- Git 状态此前忽略 `stash list` 错误并报告无 stash；Git 配置读取此前把执行失败伪装为空配置。现在只有 Git 明确表示键不存在时才返回空值，其他错误透传。Git 官方 porcelain 状态接口保持不变。
- 参考：Rust std 文件系统 TOCTOU 说明 https://doc.rust-lang.org/std/fs/；Git restore/clean/status 官方文档 https://git-scm.com/docs/git-restore https://git-scm.com/docs/git-clean https://git-scm.com/docs/git-status；Termux HOME/PREFIX 布局 https://github.com/termux/termux-packages/wiki/Termux-file-system-layout 。未构建、未运行测试。

- 本轮远端静态复核发现并清理了接口替换时重复生成的声明，提交前重新核对 Rust 结构及路由入口；仍未执行构建或测试。

### Git 错误结果收口（官方命令语义）
- Git `branches`、`log`、commit details/content 不再把命令执行失败转成空列表或“commit not found”；只在 `rev-list @{upstream}` 明确报告无 upstream 时回退到本地未推送估算，其他错误透传。Git command 非零退出使用 422，执行器不可用使用 503；状态页解析错误并显示详细提示。固定 `LC_ALL/LANG=C`，使需识别的 Git 诊断保持稳定。
- 官方依据：`git config get` 在键不存在时退出码 1，配置文件损坏/不可读属于其他错误；porcelain v1 保证脚本兼容，`-z` 对重命名路径使用 NUL 分隔。https://git-scm.com/docs/git-config https://git-scm.com/docs/git-status 。

### 文件与 Git 兼容接口补充核查
- `/api/tree`、`/api/file/read|save|patch|create|delete|rename|copy`、`/api/fs/browse|stat|search` 及 `/api/search` 内容检索均在 Rust 路由中保留；文件树、名称检索、内容检索、浏览和详情改用已打开目录 fd 遍历，拒绝符号链接目录递归。IDE 文件写入通过同目录临时文件、文件/目录 fsync 与原子发布；patch 使用读取哈希二次检查。旧文件 API 的 copy/rename 现在拒绝覆盖目标，避免隐式数据丢失。
- Git 的 branches/log/commit details/content 不再把命令执行失败伪装为空列表或不存在的提交；命令退出失败返回 422，执行器不可用返回 503。状态页显示状态读取错误，并避免同一错误在轮询时反复弹出。
- 本阶段初始 Termux HOME 为只读入口；后续读写范围以本文 HOME 文件操作与编辑章节为准。跨 scope 文件传输以后文 HOME 文件操作与编辑章节为准，`$PREFIX` 管理仍未开放。未构建、未运行测试。

- 现有 AgyBridgeService 和两种 Wire transport 接入显式 Rust Hub 所有权：监控结果含 host/session generation、端口与已核实 RPC 凭据，Rust 选中时状态读取及请求使用该来源，不依赖 Go `hub_status` 或旧全局 CSRF；未确认或代次变化失败关闭。凭据不写全局缓存、不记录 token 片段。保留 Go WebSocket 的其他连接职责；当前 Rust 路径仍为内部显式预览，尚未提供用户入口。长流跨代取消、独立无 Go 时的监控、账户监听及登录事件接线仍待补齐。未构建、未测试。

- 官方 CLI 文档明确原生浏览器认证、系统凭据、远程授权 URL 与 `/logout`；CodexBar 的账户匹配经验用于后续状态核实，不引入第三方 OAuth。Rust 登录反馈现由显式 Login 尝试 arm、同实例 attempt 一次性读取，旧启动日志/旧 Go 登录事件不再触发 Rust 认证页面。Android 复用现有 `loginUrlEvents`、原生 Login/AuthLogout RPC 和登录轮询；退出 RPC 失败不再假装成功。登录凭据保存和切换继续由现有实现负责，未修改账户文件。未构建、未测试。

- Rust Hub 原生账户变化观察复用 `GetAuthStatus`/`GetUserStatus`，仅在已认证时读取账户身份，内存中使用规范化 email 摘要，不读取/复制 OAuth 凭据；未知身份不冒充切换事件。状态流按明确 Rust 所有权切换来源，独立 Linux 不再依赖 Go WebSocket 存活；复用原账户变化事件重新核实身份/模型/额度。Login 使用绑定的 Wire RPC（允许 120s 浏览器交互）；其他认证 RPC 在 Rust 选中时也使用同一代次验证。保存/切换账户旧文件管理仍未替换；官方未验证的新登录模式不自动推断。未构建、未测试。

- Rust Hub 本地账户兼容服务复用旧 Go 的 `.gemini/antigem-accounts` 格式与现有登录文件，不重写 OAuth，不迁移/导出凭据。账户作用域由已绑定的 Termux/发行版 HOME 推导并校验目录身份，接口仅返回公开账户元数据；拒绝符号链接、硬链接、非私有或异常格式文件，写入采用 0600 原子替换。save 要求已验证原生账户身份；switch/clear 先只读 preflight，真正修改必须确认 Hub 已回收并重新取得 owner 锁，不自动丢弃未保存的当前登录。账户服务仍需 Android 调用、原生身份复核及其他 CLI 活动防护；仅适用于已存在的旧文件型账户存储，不声称系统 keyring 支持。未构建、未运行测试。

- Android `AgyAccounts` 复用原 UI、NotSavedException 与回调，Rust 所有权期间不再调用 Go 账户端点；读取当前文件型账户与原生认证对照。切换/添加新账号由 LocalServerManager 串行预检、停止、原子修改、重新启动同一 CLI，并在 30s 内用原生账户身份或退出状态确认后返回成功；保留 Linux 环境租约贯穿事务。对已知执行中 AGY（包括 ACP）拒绝切换，不覆盖系统 keyring 未确认账户，不自动重试写入或回退 Go。手动外部 CLI 并发写入尚无完整互斥保证；真机验收未完成。未构建、未测试。

- 账户事件递增执行身份版本，失效旧异步账户读取；Rust 选中时账户页不再提示在已知 AGY/ACP 任务运行中强制切换，要求先停止任务。恢复观察器保留刚确认的原生就绪结果。远程/旧 Go 行为保持兼容。未构建、未测试。

### Hub transport convergence
- 共同开发分支 2b3df10 已整合到 Hub 暂存分支，保留原生 Linux lease 统一确认、Claude/OpenCode 变更与公共服务。普通聊天 StartCascade/SendUserCascadeMessage/Cancel/HandleInteraction/ResolveOutstandingSteps 均复用账户绑定 RPC，StreamAgentStateUpdates 使用实例与账户守卫流；移除发送队列专用传输分支。审批失败不再自动扩大为 ResolveOutstandingSteps。剩余兼容 Wire getter 按当前 URL 生成客户端，保留共享连接池，禁用自动重试和重定向；非聊天旧流的逐帧身份保护仍待统一。未构建、未测试。

- Hub 生命周期收口：显式宿主启停按 operationLock→rustHostLock 顺序，与账户切换串行；Rust Hub 选中时禁止直接停止/重启整个宿主，需使用 Hub 自身重启或先返回兼容所有权。停止确认不只看端口，还核实共享私有镜像/owner blocker 不存在；丢失绑定响应仍走状态查询和清理保护。连接设置新增显式 Rust Hub 接管、返回 Go 与独立重启入口，保留默认兼容模式，仅当前应用运行有效；已知运行任务禁止 UI 切换。尚未真机验收，未默认启用，不退役 Go。未构建、未测试。

### 公共文件传输实时反馈
- 现有 `/api/fs/transfer` 保持 JSON 响应，供 clone 原子发布及旧客户端使用；Android 本地 Rust 文件管理器通过 `Accept: application/x-ndjson` 协商同一接口的进度/最终结果流，不新增任务服务或依赖。进度显示真实写入暂存文件的字节数、已处理顶层项目数；目录总字节未预扫描，不伪造百分比。Tokio `spawn_blocking` 无法直接中止，流关闭通过有界 mpsc receiver 断开通知，复制每 64 KiB、目录递归及发布前协作检查；未发布暂存由 Stage 清理，已发布项保留。取消不是事务回滚，阻塞 I/O、fsync 或已进入 rename 的操作不能立即中止。旧 Go、远程与 PhoneSource 保留既有协议行为。
- 参考 https://docs.rs/tokio/latest/tokio/task/fn.spawn_blocking.html 和 https://github.com/rclone/rclone/blob/master/docs/content/docs.md 。未构建、未运行测试。

- 复核补充：项目注册原 `shared_project_path` 引用改为共享目录描述符校验；模板在私有 Stage 内完整写入并同步后以不覆盖的原子 rename 发布，登记失败时明确返回已创建路径，避免删除可能已经被 Agent 打开的项目。进度流请求环境发生切换时拒绝降级到旧 Go 写操作；迟到的进度只更新所属 UI Job。未构建、未运行测试。

### 公共归档操作反馈收口
- `/api/fs/compress`、`/api/fs/extract` 复用 `/api/fs/transfer` 已有的 NDJSON 进度响应、阻塞任务执行、连接关闭取消及 Android 文件操作浮层。保持非流式 JSON 合约、现有 ZIP/TAR/GZ 实现、路径/链接验证、8 GiB/100k 条目预算；按实际处理原始文件字节和完成文件数反馈，不预估百分比。压缩完成 finish/sync 后、解压全部验证后再发布；向既有目录逐项发布时取消可能保留已发布项，不是整个目录事务。归档解析及阻塞系统调用无法立即中断。未构建、未运行测试。

### 跨挂载点移动收口
- 同文件系统继续使用 renameat/renameat2；仅 EXDEV 时，普通单硬链接文件复用现有 Stage、64KiB 进度及取消，保留模式、所有权一致性及时间戳检查，拒绝无法保留的扩展属性/特殊权限。完整复制并同步、原子发布、目标目录同步后才尝试移除源；比较 dev/ino/size/mtime/ctime 等，先将源原子移入同文件系统私有暂存再核对、删除，失败尝试无覆盖恢复原名，若恢复冲突则保留并报告恢复路径。取消或源变化时已发布的副本可能保留。运行中的 Agent 持有打开 fd 时仍存在最后检查与删除间的并发修改窗口，不宣称事务保证。跨挂载目录、符号链接、硬链接及复杂元数据暂不自动删除源，保留明确错误和手动复制路径。参考 https://www.gnu.org/software/coreutils/manual/html_node/mv-invocation.html 与 https://man7.org/linux/man-pages/man2/renameat2.2.html 。未构建、未运行测试。

### Git 原生远程操作实时输出
- Push/Pull 在原 HTTP 接口通过 `Accept: application/x-ndjson` 协商原生 stdout/stderr 输出与最终结果；`--progress` 强制 Git 在非 TTY 输出真实进度，保留 push.autoSetupRemote 及用户配置。捕获既有 runtime generation/binding，复用 stdio-v1 监管、并发读双流、有界输出、600s 超时及 SIGTERM 清理；连接关闭触发同一清理流程，不另建执行器。Android 使用独立无响应体日志的流式 transport、现有 Git 结果窗口和取消操作，旧 Go/远端客户端 JSON 不变。取消不代表撤销远端已完成的 push 或 pull，需刷新核对。输出按 CR/LF 分割，超长行分片，UI 保留最近 24k 字符，不持久化。参考 https://git-scm.com/docs/git-push https://git-scm.com/docs/git-pull https://docs.rs/tokio/latest/tokio/sync/mpsc/struct.Sender.html 。未构建、未运行测试。

### HOME 文件操作与编辑
- Guest/Termux HOME 复用共享文件服务的 create/rename/chmod/delete、transfer、compress/extract、archive-list、IDE 文件读取/保存、目录树、内容搜索、补丁、IDE 新建/删除/重命名/复制及流式上传。沿用环境身份、Guest use.lock、描述符路径与批量校验；复制/归档保持原 JSON/NDJSON 进度和取消协议；IDE 保持原哈希冲突与原子保存协议，树与搜索结果返回 Guest 虚拟路径；上传复用临时文件、长度限制和冲突策略，并在同一阻塞工作线程持有租约，HTTP 取消关闭传输。
- HOME 与共享 projects 可通过同一 transfer 执行器双向复制/移动，源和目标分别使用独立的描述符根；单批次来源必须同一 scope。复用同文件系统 rename、跨文件系统普通文件安全复制后删除的既有语义，跨文件系统目录移动仍明确拒绝。生成目标亦须通过保护检查。共享 projects 不作为 HOME 子树直接写入，独立 Linux 系统 scope 保持只读；应用管理目录、storage、内部临时名称和 HOME 嵌套 mount 不开放写入。普通项目/附件选择器仍限定共享工作区；文件操作目标选择器允许 HOME。IDE 单文件重命名/复制和解压仍限定同一 scope，不隐式扩大项目范围。
- Termux 写请求在发起时绑定 HOME dev:ino；路由时检查环境、连接与身份，绝对私有 HOME 路径切换到其他环境或远程连接时直接拒绝。Guest 路径携带环境及 HOME 身份。租约阻止维护替换而非隔离所有 Agent 写入。尚未构建、未运行测试或真机验收。

### Termux 公共持久化兼容路径

Rust Host 支持固定 app-private HOME、HOME inode/dev 核对和 Termux 原生 env/Git 监督执行，保留原项目路径/hash。Termux 与独立 Linux 的存储请求现复用同一环境租约目录；恢复排他锁使用与 Runtime Core 兼容的 OFD 锁，避免同进程其他描述符关闭导致误释放。普通 stdio/PTY、OpenCode、Codex app-server、Claude 会话及管理命令、AGY Hub 接入持久执行票据和原生退出确认。Hub Guest 记录允许唯一的 environment-use 绑定文件，不再错误要求空目录。旧持久 tmux 客户端受共享准入锁保护，恢复时拒绝仍存在的旧服务端 socket；客户端退出不证明脱离监管的 daemon 或后台任务已清理。后续应通过受管前台服务端（tmux -D，客户端 -N；参见 https://github.com/tmux/tmux/blob/master/tmux.1）完成真实生命周期监管并保留已有会话，不能以 socket 消失作为清理证明。

当前仍保留 Termux 恢复限制及旧本地 Go 持久化兼容路径，未宣称退役。待完成持久终端服务端所有权、异常未启动票据回收和实际生产路由交接后才删除回退。新增源码回归用例覆盖 OFD 锁、跨环境租约冲突及旧 tmux socket 阻塞；未构建、未运行测试或真机验收。原生 Memory 的 provenance/revision 校验及旧 HOME 数据保留。

- Hub 非聊天流收口：会话摘要、Jetbox 全局状态、项目发现及音频转写使用同一账户/实例绑定 Wire transport；项目发现与后续 ReadProjects 共用同一绑定，保留旧项目 ID 兼容回退，不跨账户重建请求。摘要注解缓存附原流的身份校验，取消异常向上传播；项目、媒体及音频 unary 使用账户绑定。暂留旧兼容 getter 供其余云端及认证调用，未构建、未运行测试。

- 云端项目列表、详情、改名、删除、GitHub 资源及预览端口统一使用账户绑定 RPC；列表与详情共用原绑定，预热重试限定同账户与同 Hub 的只读操作，切换后拒绝发布旧列表。改名/删除校验原生云端项目身份，保留错误原因供现有 UI 解释。不新增功能，未构建、未测试。

- 认证收口：Go/远程兼容登录、退出及状态改用同一绑定 transport；登录/退出仍允许预期身份变化，认证详情的 GetAuthStatus、GetUserStatus、GetLocalUserInfo 在同一严格账户绑定内读取，空认证响应不再当作未登录。MCP 状态、授权、启停及历史 diff 读取采用严格账户绑定；OkHttp 在请求前和响应头后核验连接，绑定失败以 IOException 传播。未构建、未测试。

- 插件 RPC 收口：目录、已安装插件、Skills、Google 插件安装/卸载与文件写入改用账户绑定；安装/卸载后的 MCP 刷新复用原连接。旧 Cascade MCP 配置安装不再复用跨会话缓存路径、向多路径重复写入或在读取失败时以空 JSON 覆盖；Rust/远程禁用本地 IDE 配置写入。仍保留旧手工安装入口供后续与原生 CLI/配置管理核对，远程无可确认配置 URI 时失败关闭。官方 Marketplace 文档：https://antigravity.google/docs/marketplace?tab=cli 。未构建、未测试。

- 登录 UI 生命周期：认证检查绑定发起时账户/Hub 及读序号，重试和发布前校验；登录轮询允许正常账户变化但拒绝跨宿主代次，取消后旧 RPC 结果不再回写，禁止重叠 Login RPC。Rust 明确登录失败且未收到浏览器授权地址时显示失败；超时不再无限显示登录中。取消仅终止本应用反馈与轮询，不声称撤销 CLI 原生 OAuth。未构建、未测试。

- Hub 独立运行收口：Termux 与独立 Linux 均可在未启动 Go Bridge 时显式接管；CLI 路径直接来自运行环境和现有组件配置，不依赖 Go 可执行文件或安装状态。独立 Hub 停止、启动、重启和 CLI 更新重绑不再启动/停止 Go；丢失绑定后仍须确认旧 owner marker 与端口清理。已有 Go 公共服务时保留 --no-hub 兼容进程。仍为显式选择，不默认启用、不移除 Go 兼容回退；未构建、未测试。

- 移除已核对调用方的旧 Wire getter、executeSafely/asFlowSafely 与动态全局认证拦截器；仅保留实例/账户绑定 transport，OkHttp 基础客户端只共享资源，按实际目标配置 HTTP 协议及心跳。Go/远程兼容模式仍通过原状态接口取得该连接的 token，不移除共享 CSRF 管理或旧 Go 服务。仓库默认分支代码索引与暂存分支实际调用文件交叉核查，完整构建验证待后续。未构建、未测试。

- 构建前 AGY 收口：对齐共同分支新增 sendMessageWithReceipt 接口（仅原生确认成功且非队列消息回执）；Rust Hub 状态监听不再主动查询 Go 版本，启动态清除旧 online；模型/额度刷新与延迟刷新检查原账户及请求序号，退出登录清空旧额度并废弃在途刷新，释放 backend 时终止认证反馈。未构建、未运行测试。

- 构建前同步公共 AgentChatBackend 发送确认契约，与共同分支 fd9e63d 的内容一致；保留默认实现以兼容未接入回执的其他 Agent。将额度请求序号初始化提前到认证状态字段区。未构建。

- AGY Hub 本地生产切换：本地 endpoint 从初始状态即采用 Rust Hub 认证及状态来源，不再以显式预览或 Go 可执行文件存在为启动条件；本地兼容 Bridge 命令始终禁止 Hub，仍保留其他 Agent 的兼容服务。升级仅在 Hub 端口被占用且旧 Bridge 健康接口可达时尝试既有关停流程，未知占用拒绝接管；移除返回 Go 的设置入口，独立启动/停止/重启继续使用原所有权标记、Runtime lease、代次 RPC 和账户文件。远程 endpoint 保留原兼容状态与 RPC。Termux 直接 Bionic ELF、独立 Linux glibc guest ELF 的限制不变；实际登录、冷启动、所有权和工具执行尚待构建及真机验收。未构建、未运行测试。

- 生产路径补充：首次 Agent 选择涉及 AGY 时不再因无 Go 可执行文件提前返回；AGY 健康检测使用当前已确认的原生 RPC 绑定；项目变更不再请求旧 Go 的占位 prewarm。本地单 Hub 不虚构 Go 进程池实例，取消任务走原生 CancelCascadeInvocation。绑定请求发出前的启动失败允许重试，发出后仍遵循原所有权清理保护。旧 .antigem 二进制会话包导入/导出仍有真实 Go 文件操作依赖，区别于已原生化的普通会话管理与 Markdown/HTML 导出；尚未迁移，不能宣称整个本地 AGY 功能完全无 Go。未构建、未运行测试。

- 旧 .antigem 原生 ZIP 兼容：本地导入导出不请求 Go，复用 Rust Hub 已确认的停止、选定环境 HOME、Linux lease、同代次重新绑定；Android 原生 ZIP/SQLite 负责应用文件交换及原摘要索引更新，避免引入新的 SQLite 运行时或重写 CLI。仅接受单会话白名单目录及数据库/摘要注解，限制输入、展开大小、条目及深度，拒绝覆盖已有会话、重定向路径、硬链接及重复条目。先暂存完整内容，再写入摘要事务并发布；失败尽量回滚本次发布，进程强杀/设备掉电跨文件与数据库原子性尚待验收。JSONL 分享预览与旧远程 ZIP HTTP 路径保留。未构建、未运行测试。

- 原生会话包临界区追加 Rust 宿主 generation 绑定 reserve/release-store，持有原 Hub 内核 flock 直到 Android ZIP/SQLite 操作结束；期间禁止重新绑定或 Go 管理所有权竞争。释放失败不假定成功，不重复数据写入。外部用户自行启动且不遵守所有权锁的 CLI 不在应用监管范围内。未构建、未运行测试。

- AGY Hub 正式启动补漏：Termux 默认 ~/.local/bin/agy 先展开已选 HOME，再按实际 ELF ABI/libc 解析。复用共同分支已有 glibcStdioPlan（含 LD_PRELOAD/LD_AUDIT 清理和已验证 loader/shim），不新增 loader 或执行器；Rust bind 仅允许直接 ELF 或固定 Termux ld-linux --library-path 前缀，并只校验/复制/补丁实际 AGY ELF 参数，Linux guest 仍走原租约和固定镜像路径。未构建、未运行测试，实际 Android loader 与监听归属仍待真机验收。

- **正式版运行阻塞（待解决）**：AGY Hub 当前 `agy_hub_owner::owned_listeners` 通过 `/proc/<pid>/net/tcp{,6}` 确认监听 socket 属于受管进程树；Android 10+ 普通应用存在平台级 proc 网络表访问限制（官方：https://developer.android.com/about/versions/10/privacy/changes#proc-net-filesystem；AOSP 策略：https://android.googlesource.com/platform/system/sepolicy/+/refs/heads/android14-qpr3-s9-release/public/app.te；Termux Android 13 实例：https://github.com/termux/termux-app/issues/4138）。即使 CLI 启动成功，probe 也可能始终失败，Termux 和非 root guest 均不能假定可读取。正式版必须验证替代的进程绑定认证契约；社区观察到 `--csrf_token` 与原生 daemon discovery 元数据，但当前目标 AGY 版本的 Hub 支持、文件生成及身份绑定尚未验证。不以端口可连、普通 HTTP 200 或未经绑定的 CSRF 候选作为所有权证明，不以 Go 回退掩盖。未构建、未运行真机测试。

- Android Hub 就绪兼容：保留可用的 proc socket inode 归属检查；仅在 proc 返回权限拒绝时采用 AGY 原生私有 daemon discovery（参考 https://github.com/pingdotgg/t3code/issues/34327 与 https://github.com/AGI-is-going-to-arrive/Antigravity-Context-Window-Monitor/blob/main/docs/technical_implementation.md）。限定选定 HOME、精确 hub_<port>.json、0600 类权限、当前 UID、单链接、无重定向、启动后时间戳及受管进程树 PID/starttime，重复读取确认一致。仍由 Android 原生 RPC 验证认证协议，拒绝无证据的端口/旧记录；不新增 Go 回退。不强制传旧版 --csrf_token。社区证实新 Hub lsVersion 独立于 CLI 版本，但当前 Termux/guest 目标版本生成记录、PID 命名空间与实际 RPC 尚待真机确认；若无记录或权限错误以外的归属异常，继续拒绝就绪。未构建、未执行测试。

- AGY CLI Hub/ACP 共享组件版本：Termux 默认路径优先选择已验证的 app 组件，显式 Hub 自定义路径保留；独立 Linux 继续私有投影。已有安装、更新、回退走同一组件仓库。更新/切换尝试经 AGY 空闲会话门禁、原生 Hub 重绑定；任务忙或绑定失败保留已下载版本并允许稍后应用，不把下载成功视为运行成功。状态展示已绑定组件版本、经当前原生 RPC 双重核验的 lsVersion（发现文件未提供则不显示）。没有独立 Hub Server 下载器；未构建、未执行测试。
