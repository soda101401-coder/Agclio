

# Agclio 架构

本文为 `rust` 分支的当前架构与开发边界。旧 Kotlin 架构不再作为实现依据；专项能力和细则由对应模块与专项文档维护，不在此重复。

## 1. 核心原则

- 单一所有者：同一业务、状态、生命周期只有一个责任方；其他层通过接口消费结果，不维护镜像业务或临时备用链路。
- 原生能力优先：保留各 CLI 的账号、认证、会话、历史、工具、模型、权限和原生协议。以真实原生能力和回执驱动界面，不猜测成功、不代替原生所有者。
- 接口统一而非能力抹平：公共接口归并共性，原生差异通过协议适配表达；不为每个 Agent 重写聊天、设置和结果投影。
- 不允许加白名单：不自创 Provider、CLI、进程、命令准入名单，不增设冗余启动门禁。原生权限、用户授权、系统安全边界和会话归属仍必须遵守。
- 精简、解耦、高性能：优先复用现有接口和公共组件，删除失效与重复实现；缺失真实能力时补齐现有接口，不搭设第二套业务层。

## 2. Kotlin 与 Rust 的边界

| 层 | 职责 |
| --- | --- |
| Android APP 宿主（Kotlin） | 应用生命周期、环境安装与选定、Linux 执行器和实际进程启动、后台服务、系统权限、SAF/Shizuku/Root、文件与路径映射、浏览器授权回调、通知与语音等设备能力。 |
| Rust CLI 核心 | CLI 原生协议适配、连接与状态管理、会话/消息/回合、调度、原生能力和账号投影、模型/权限/推理配置、Team 编排及 CLI 相关 MCP/Skill 配置接口。 |
| 客户端 UI（Kotlin） | 接收用户意图、渲染统一接口与真实状态；不组装各 Provider 原生请求，不另存第二份会话、配置或结果。必要的 Android 宿主能力通过宿主接口调用。 |

Rust CLI 核心不扩展为 Android 系统服务；APP 控制系统进程与设备能力。现有 Rust 文件、Git、组件分发等下层公共服务保留各自既有边界，不作为扩大 CLI 核心职责的理由。其他平台可重用 Rust 契约，替换对应平台宿主及界面。

- 共享便携工具本体只存 APP files/components；支持该发行包 ABI 的 Linux guest 通过只读挂载及自身选定版本链接使用同一份文件。环境标记和 native 软件包保留真实运行归属；普通工具和 CLI 的在册状态依据同一 native PATH 快照解析真实可执行文件。批量离线导入仅链接目标环境仍缺失或不兼容的工具，不改变已有兼容工具或借用其他环境的安装回执；原生账号和配置仍使用既有共享 profile 挂载。
- APP 自有 Git 检查点的私有 shadow 仓库使用实际随 APK 分发的 Android 原生 Git（如存在），复用 Runtime Core 的进程监督及原有检查点租约、环境 HOME 和项目存储身份，不迁移记录或改变项目本身。真实项目发现、HEAD 与嵌套仓库枚举仍由原工作树的运行环境处理，保留已有 guest 绝对 gitfile；需要 Git 子程序的 gc 仍由完整 Git 发行版执行。普通共享 Git 工作台通过原绑定的同一真实执行器读取状态，porcelain v2 一次投射分支、上游、未提交与 stash，不再单独启动 repo 检查和 stash 进程。仅普通物理 .git 目录的原始历史 blob 与无上游纯对象可达性读取可复用 APK 原生 Git；已有 gitfile/commondir、replace ref 或原生无法确认的对象沿用原运行环境。工作树状态/差异（可能使用 clean filters）、用户 hooks、写操作、签名、SSH/HTTPS 和远端认证继续由真实原工作树环境执行；没有原生工具时沿用现有读取入口，不冒充原生可用。IDE HEAD 对照只接受 HEAD 或实际提交哈希，读取失败不以当前工作文件替代历史基准。

- Android 原生终端将共享项目的逻辑 Linux 路径映射回同一 APP 物理目录；已授权主存储的 `/mnt/android/sdcard` 路径与 Agent 共享同一文件树，聊天文件链接同样反向映射，无法直接读取时使用既有系统文件选择入口。Guest 私有路径仍按原环境归属处理，不把共享挂载路径误作私有根，也不改变 Agent 默认公共工作目录。

模块与构建清单以 [Gradle settings](../settings.gradle.kts) 和 [Cargo Workspace](../native/Cargo.toml) 为准，不在本文件另维护数量。

## 3. 本机启动与生命周期

> 单一生命周期主权模型：APP 统一决定 Linux 运行环境、Rust Bridge 与下挂 CLI 三者的存活与回收时机 → Rust Bridge 作为常驻控制与状态引擎负责协议连接、会话状态、休眠按需 `prepare` 唤醒兜底与原子忙检安全停机 → UI 消费接口。

- **APP 拥有全部生命周期主权**：Android APP 是 Linux 环境、Rust Bridge 与本地 CLI 启停/休眠策略的唯一所有者（包括启用模型开关、启动错峰预热、切模型/打字预热、焦点与管理页租约、以及前后台/内存压力回收触发）；Rust 在 Android 上**不运行独立的 CLI 空闲回收定时器**。宿主侧通过统一的 `ManagedCliLifecycleRegistry` 协调各受管本地 CLI 的恢复、退出清理、环境切换与 `prepare` 分派，并通过 `RustHostProcessLease` 复用统一的进程执行租约与启动日志脱敏链路，避免在 `LocalServerRustHost` 中按 CLI 散落硬编码分支。APP 发起的预热直接使用同一宿主协调器，旧 Bridge 预热路由已退役。
- **Rust 负责控制面、状态面与安全阀**：Rust Bridge 随本地模式常驻（不自杀）；当业务请求命中已休眠的 CLI 时，Rust 通过 `HostRequest { kind: "prepare" }` 回调 APP 拉起进程后继续执行（静态读盘接口保持直读不拉起）；当 APP 按自身策略决定回收某闲置 CLI 时，调用 Rust `POST /api/local/cli/stop-idle`，由 Rust 原子校验无活跃回合、WS/mux、登录/OAuth 及存储锁后再安全停机（忙则返回 `busy: true` 拒绝停机）。独立运行的 Bridge 保留原空闲策略，两种入口共用同一原生停机分派。Rust 原生工作入口统一借用本宿主的 NativeWorkAdmission RAII（真实工作开始前 acquire，收到终态或明确释放时 drop），Git、LSP、视频及 host request 复用同一计数及 idle-close 原子准入；产品 owner、授权、终态各自保留。Android 空闲策略检查同宿主、同 profile 的完整 native owner 库存，包含切换默认环境后仍存活的旧环境；每次回收固定到实际 runtime、generation、profile，焦点及租约保留实际环境归属。启动完成事件按安装/执行器代次收敛并通知空闲策略，旧代次回执不得覆盖新启动状态。
- 不添加仅用于预判启动的额外试跑或白名单。真实环境准备错误和原生进程错误照实反馈，不自动循环重试、不伪造已连接。
- 用户显式启停、重启及原生终态由实际所有者处理；取消回复只取消对应回合。共享进程、外部连接、远端服务与已绑定会话遵守自身原生所有权。
- Android 私有一代 Bootstrap 将真实路径、执行器、代次与凭据交付 Bridge，发布连接以实际能力和凭据回执为准；不通过读取临时启动文件推断运行状态。
- 真机日志与操作结果是启动、登录、消息发送是否可用的验收依据；编译和构建通过不等于真机可用。

## 4. 接口、会话和状态


- `native/local-bridge` 的统一 API 是客户端读取、提交 CLI 会话相关业务的入口。已迁移的 UI 经 `core-bridge` 消费统一接口；缺失能力必须由实际原生契约补齐，不保留双份业务回退。
- 普通发送、定时执行、方案对照及已确认的 GitHub CI 修复复用 SessionRuntime 的类型化提交和同一原生接单回执。各入口仍独立核验自己的授权、目标与产品意图；接单不等于任务完成，未知回执不自动重发。
- 已声明的 `session-runtime-v2` 会话目录、快照、命令、事件流、账号接口使用同一会话归属。 客户端消费统一快照和事件流；空重放以既有 Pong 帧携带真实会话、代次与版本的同步回执，断线保留正文与真实终态，但活跃状态降为重连中，不以旧焦点快照覆盖已同步的新代次。独立聊天界面投影与客户端注入原生事件的旧迁移入口已退役，事件只由原生适配器产生。快照及事件按 profile、Provider、conversationId 隔离，运行绑定及连接代次必须一致；不串账号或串环境。
- Codex 账号和额度走同一 Rust 原生认证接口。非默认运行环境、记忆编辑、后台回合及原生语音读取已绑定的真实账号回执，保持原生超时，不唤醒或切换运行环境；APP 仅投影结果并保留各自的会话归属校验。
- 模型、权限、推理、MCP、Skill 等显示 CLI 真实支持的选项和作用域。 模型目录由 SessionRuntime 按 profile、运行环境、账号和原生作用域保存；Codex、AGY 聊天和 Team 消费同一目录，不再维护旧的独立模型缓存。提交、排队、已接受、已完成、失败和未知结果分别表达；最终以原生回执及事件为准。
- 快捷面板以同一账号、Provider、运行环境和工作区的 Rust 原生控件目录为结构来源，已确认会话状态与用户明确的待提交选择分别作为值；APP 启动已启用 Provider 后按真实认证回执读取并落盘目录。CLI 休眠、唤醒、回合切换和额度刷新不得重建目录或清除选择；缓存不代表登录成功或配置已生效。真实原生能力、账号或安装版本变化按实际归属更新。
- 聊天与会话用量只展示带相应原生归属的 token/费用；账户额度窗口变化由 Rust 认证目录提供，APP 只在同账户和运行环境的额度行投影，不依据流式状态、固定延迟或最后一条消息推算回合用量。 AGY 的模型分组额度与统一窗口同批写入同一原生认证回执；模型选择器订阅实际所属账号的回执，旧已确认原生账号快照仅在缺少分组投影时兼容。
- 输入区仅在内存保留当前归属的只读展示快照，关闭弹窗不清空。账号、运行环境、工作区、会话或模型切换时隔离快照，草稿转正式会话须通过后端归属校验。旧快照不保留写入回调或账户链接，缺失窗口沿用原到期时间。
- 模型选择页与快捷卡片共用会话控件、草稿目录和绑定写入路径。独立智能体预设使用 `agent_preset` 语义，与模式、权限分离；ACP 保留原生配置 ID 和值类型。模型速度变体仍按模型 ID 提交。
- Dot 独立模型推理菜单使用实际 Team 宿主、profile、运行环境、账号及选定模型的同一 Rust 原生目录，不借普通开发会话的选中值。手动档位来自 Dot 自身配置，按真实目录展示并保留未知状态；OpenCode 默认变体不发送字面量。
- Dot 实际电话在麦克风授权后以原房间、运行环境和独立 call/member owner 进入 Team 原生执行，普通文字和听写不借电话 slot。电话结束/抢话只退休自身 slot；仍有已派工或未知原生后台工作时保留根，沿用真实 Team/native idle 回执及既有事件触发回收。
- AGY 模型目录按原生 ID 优先、唯一目录键其次匹配选中项。快捷面板按同组模型的原生档位展示，写入沿用模型选择和会话归属校验。
- ACP 全屏模型选择器、快捷面板和会话设置共用同一真实协商的会话控件（优先 `configOptions`，仅缺对应类别才兼容原生 `models` / `modes`）。已协商草稿以准确的 profile、ACP agent、运行环境、工作区、native session/draft 回执读取现有 Rust 会话快照，不依赖通用 ACP 缓存或额外唤醒；已有会话休眠仍保留已确认选项和真实待提交值，原生回执决定最终结果。未获得可验证账号标识时，默认选项仅限该真实会话/草稿归属，不将显示用账号字段或其他 agent 的目录作为依据。首次无真实目录时允许原生协商或使用智能体默认能力。
- ACP 官方安装目录与已注册 Provider 是独立数据源：Android 读取并缓存官方 Registry 发布的分发信息，安装仍由宿主执行并把真实注册结果交给 Rust；已安装配置、发现与原生认证继续走 Rust，同一账号入口保留宿主终端和凭据配置。目录刷新不唤醒 CLI，也不以目录或缓存推断安装和登录成功。
- Agent 账号与服务状态按同一 profile、实际运行环境、Rust 宿主及原生连接代次消费真实回执。AGY ACP 只在同 owner 合并认证目录；OpenCode 历史不借用当前选定环境的状态，读取现有已确认投影不另起探针。安装、休眠和原生认证错误各自表达，二进制已安装不能证明已登录或就绪；界面缺少状态不成为新的发送门禁。
- AGY 补充消息使用原生 NEXT_INVOCATION。发送 ACK 仅证明受理，不返回可绑定该消息的 invocation ID；补充卡片因此显示静态「接收未确认」，只有同一原生 owner、连接代次及精确 clientMessageId 的实际待处理项才由原生队列内容卡呈现，保留原生动作而不叠加第二张本地补充消息卡或常规排队提示。缺少该队列项仍为接收未确认，不表示已移除或失败；精确用户回显由公共轨迹合并收尾。Team 与额度继续依赖原生可核实的回合终态，不以普通 idle、时间或其他消息冒充本补充消息已读。
- 原生会话历史、认证凭据和工具配置由各 CLI 保有；Rust 维护必要的统一目录、投影、运行状态和有界回执，不建立第二份权威轨迹。 旧的 Kotlin 迁移期协议 HTTP 转译、独立轨迹投影入口已退役；原生协议编解码与 AGY 原生轨迹读取统一由 SessionRuntime 适配器使用。
- Claude 原生设置编辑使用实际读取的 revision 和用户意图；本地、远程复用 Rust 的同一差异计算及原生文件 CAS 写入，客户端只保存当前可编辑回执，不再缓存另一份配置权威。
- 本地浏览器、视频和小说记忆的公共内置 MCP 自动注册复用 Rust 现有共享 MCP 管理事务。固定 system ID 与实际服务路径仅标识系统注册来源；视频和小说记忆沿用各原生工作入口的同名合同。已存在且实际 endpoint、凭据、角色与启用合同精确相符的原生配置只返回 NATIVE_PRESENT（不写共享授权、不认领、不删除），ACP 已有原生同名或同一真实 endpoint 的显式会话配置优先（保留角色与凭据，不当作公共授权已生效）。历史未标注来源的随机 ID 仅观察已确认的授权，不自动转移、轮换或覆盖；未知原生结果不冒充完成。APP 仅提供监听地址、凭据封装及真实 owner/readiness 事件，OpenCode 复用实际离线配置范围，不唤醒 CLI；其他 Provider 在原生就绪时对账，不作定时轮询或重放。Rust 按 profile、运行环境和连接代次保持 CAS/真实回执，ACP 的授权仅表示下次会话可挂载；Codex 原生工具、DSH worker、AGY 原生工作区及会话限权角色/Team token 保留各自协议。
- 视频与小说工作流按 Rust 宿主代次、所属环境及原生连接就绪事件同步，独立于浏览器预览端口。剪辑服务由本机宿主统一提供，各后端按原生协议加载同一地址和鉴权头，不按模型名筛选，也不等待设置页或后台同步。Claude 在首条提示前合并原生 MCP，OpenCode 和 AGY 在启动前更新对应环境的私有配置，DSH 在已连接的 worker 首次发送前以原生版本号更新设置。ACP 在新建、恢复或分叉会话时按握手结果注入 HTTP MCP，未声明 HTTP 的客户端不降级为 SSE。
- Codex 本机宿主在原生 `thread/start`、`thread/resume`、`thread/fork` 和首次执行触发的隐式恢复时，向同一进程读取有效配置，按会话传入 `agclio-video` 的当前回环地址与鉴权头。普通聊天、目标、Dot 工作和 Team 共用这一入口，保留纯聊天、只读权限、显式工作流配置、禁用项和同名自定义服务。旧版内置传输只在当前会话更新，保留工具筛选。公共视频挂载不再改写 Codex 用户配置，实际可用工具以原生会话的 `mcpServerStatus/list` 为准。
- 原生浏览器操作沿同一 Android 宿主私有票据/WS 机制建立独立 browser 连接，不依赖手机无障碍或手机焦点；Rust 从真实原生会话与活动回合派发，宿主按 profile、Provider、runtimeId、conversationId、原生 generation 与实际 Rust Bridge generation 持有 WebView 会话。不同浏览器会话可并行操作，同一会话串行执行；取消只撤销原请求，返回未知不重发。新建本机 Codex 会话只在实际目录可用、原生创建回执确认后登记独立浏览器动态工具，复用既有 TurnGate、运行绑定与订阅校验。Android Browser 与 Run 复用同一预览协调器实现、探针及物理 WebView 能力，分别持有真实宿主和产品策略，原生 owner 会话不随开发预览页面选中而改变；Activity 重建后有效宿主实例仍由同一主进程持有。WebKit 若支持多 profile 则按逻辑 owner 隔离存储，实际不支持时据实显示，不声称 cookie 已隔离。聊天与 Dot 仅投射对应真实会话。旧会话、暂未完成原生挂载的 Provider 与开发预览兼容 MCP 保留原有入口，但 device-only HTTP 不具有可信调用者 ID，不能宣称其已按原生会话隔离；本机 ACP、DSH、OpenCode、Claude 已接入各自原生会话/回合授权路径；AGY Hub 仍按兼容路径使用，不冒充 owner 化覆盖。未经真机确认不得将宿主重挂、旋转或跨产品隔离记为已验收。
- Codex MCP 设置与共享 MCP 投影共用 Rust 的原生配置接口。 共享目录事务直接调用同一个已绑定的 Rust Codex 驱动，不经 Android 组装及回调到 Rust 的配置业务；宿主仅一次提供实际 profile/runtime 范围的 Keystore 解封，用户层 CAS、原生重载和最终回执共用同一原生事务。写入固定到同一 Codex 进程，按实际用户层版本提交，不覆盖其他配置层或当前编辑器不负责的字段。原生 reload 与用户配置回读确认后才返回完成，不把用户层已写入冒充为连接成功或授权完成；结果未知不自动重试。
- DSH 的用户 MCP 设置和共享挂载复用 Rust 同一原生 settings 事务，Android 仅保留必要凭据解封与进程准备。用户显式挂载/检查仍可准备真实 runtime；内置自动对账不唤醒休眠环境。Rust 以真实 namespace revision 和连接代次确认读写，不覆盖继承或隐藏用户配置，缺少完整原生写入回执时在同一代次只回读一次，未知写入不重放。
- OpenCode 共享 MCP 与用户设置复用同一个 Rust ConfigState 原生配置所有者及其文件写入锁。APP 只提供已迁移的物理目录、真实环境与凭据；Rust 持有同一环境的 owner/use 共享锁，读取两个兼容原生命名，缺少已保存声明时检查当前连接的原生目录，保留非共享配置、离线读写及同代次真实重载／回读。不使用只读请求启动 CLI，不重放未知写入。
- 受管 AGY Hub 的用户 MCP 设置与共享 MCP 挂载使用既有 `/api/mcp/config` 所属卷与原子配置比较写入；单项编辑由 Rust 的 `/api/mcp/config/edit` 完成，只刷新一次原生 Hub，并按原归属回读。离线保存可以落盘，但不伪造原生刷新成功。启停先提交真实原生操作，仅在对应配置尚未持久化时按原快照更新。受管授权由同一原生账户和 Hub 代次核对唯一服务及原挑战，APP 保留用户确认、授权浏览器及输入授权码；未知写入结果不重发。独立旧远端与原生实时订阅沿用已有协议。
- Claude 本地与远程 MCP/插件意图由 Rust 使用同一原生请求构造处理；Android 仅提供真实执行计划及独立监督租约。原生自动记忆目录由 Rust 根据宿主提供的真实路径映射统一解析，删除前复核目录和已读取的文件版本。
- Codex 冷历史及原生子会话预览由同一 Rust 原生分页读取层提供；子会话保留原生父子关系确认，普通历史与完整导出保留各自读取预算和元数据语义。只读不准备、恢复或唤醒 CLI，客户端保留已有历史展示缓存。
- Codex 子会话目录与后台终端由 Rust 按同一原生会话及运行代次分页读取、核对父子归属与停止对象；停止/清理交给原生 Codex，APP 仅保留展示和用户操作确认。旧独立远端未协商该接口时保留原生协议入口。
- Codex 的 `item/completed` 只结束单项，Rust 在 `turn/completed` 和历史回放中按原生回合标记最终回复，优先使用整轮 `durationMs`，其次使用原生起止时间差。客户端仅在同一桥接代次完整观察到运行起止事件时补算耗时，单项工具耗时不计作整轮耗时。
- 聊天内外部连接请求绑定原生工具及活动回合：现有 ACP/MCP URL elicitation 保持原生请求/回执；Codex 原生命令执行的 GitHub CLI 非交互设备授权挑战由 Rust 投影非敏感连接信息，APP 复用公共请求卡及浏览器入口，原 CLI 持有认证与完成回执。普通浏览器请求仍走宿主 opener；没有确切会话归属或明确挑战时不猜测，也不将普通链接或安装操作标记为登录。
- DSH 沿用现有连接的父会话 `subagentCatalog` 与子会话 `subagentTiming` 更新公共执行胶囊。目录只确定归属，子回合的活动和结束回执决定状态，普通工具记录与原生任务清单独立保留。
- AGY 的 `invokeSubagent`、`browserSubagent` 与后台步骤按原生启动步骤索引和批内位置更新 `SessionSubagent`，子会话 ID 到达后补齐。异步派发回执不代表子任务完成。任务清单从原生任务制品快照、检查点和已确认的完整写入投影到 `SessionPlan`，缺少清单时可显示当前 `taskBoundary`。聊天页沿用公共执行胶囊，普通命令不生成任务。
- AGY 原生文件编辑按同一工具步骤投影实时与历史；保留原生操作、位置、增删计数及前后代码（缺失计数保留未知）。累计原生会话审阅仍只是独立只读前后内容预览，不替代逐步骤变更。
- OpenCode 上下文与暂存回退视图复用 Rust 的原生会话读接口，不为查看唤醒 CLI；压缩通过同一原生入口，详情面板沿用真实会话忙闲、待办及回退检查，只有同请求 ID 的原生 compaction 回执才算已接收，不自动改走 summarize。
- OpenCode 历史移动由 Rust 按原生根会话和真实待处理状态作审阅与回读；原生接收不等于位置已变更。归档导出使用原生服务投影并限制原有 16 MiB 读取预算，Android 保留用户选择的物理文件保存、分享及审阅。没有等价接口的旧独立远端与原生导入维持其原合同，不重复提交。
- 本机 OpenCode 原生 browser/phone 工具复用同一进程私有 ToolContext、权限断言、会话目录读取和唯一 call ID 去重/取消。browser 目录来自独立真实宿主连接，不依赖手机就绪，执行经共同设备调用接口按该 native message、runtime 与 generation 派发；预览会话不由模型参数或 Team actor 决定。目录随原生 prompt 按需刷新并通过实际工具重载生效，旧开发预览 MCP 保留兼容，不能声称已迁移其所有历史会话。
- OpenCode MCP 列表由 Rust 配置接口读取已保存的原生声明，并在同一运行环境、配置所有者、代次和原生目录下合并已观察进程的状态；离线只读取已保存声明，不启动 CLI。新远端协商该接口后由同一 Rust 写入请求确认原生 reload；旧远端继续原协议，且不重放写入。
- DSH 原生 `user/message` 按原生 source 区分用户提交和内部模型上下文；投影不将注入提示显示成用户消息，也不修改原生日志。实时 assistant-stream 使用原生 attempt/index、turn/step 折叠，同一已提交 assistant/message 回填内容，不重复气泡；原生失败回执（包括真实 EXDEV）投影为失败而非 Idle。
- DSH 可选用量计量的物理目录归属验证由同一原生 follow 的后台任务完成，不延迟会话激活或发送。等待验证期间仅暂存同一原生代次的已观察、经同意的用量元数据；实际目录归属验证和同意代次复核后按原始回执补写，验证失败或归属变化不归属任何用量。
- AGY 插件市场只缓存官方目录与图标；是否安装、启用及操作结果仅以当前原生插件清单和回执为准，不另写市场安装状态。
- AGY 聊天原生终端由 Rust 按当前真实会话的 Hub 绑定读取；关闭使用已观察到的终端 ID、PID 与创建时间核对原生列表，再提交实际关闭并回读，不另依赖 Kotlin 会话归属表。
- AGY 原生 notifyUser 明确的 reviewAbsoluteUris 接统一交付卡，仅显示通过当前宿主共享工作区读文件验证的实际文件；未绑定到通知的可变 artifactSnapshotsUpdate 不伪装成回合交付凭证。
- 本地跨对话候选由 Rust 合并统一历史和同 profile 的原生会话快照，按 Provider 与原生会话 ID 区分。引用和跨模型续聊复用同一上下文接口。统一历史缺失时按需读取 Rust 快照，生成有界文本，无需唤醒源 CLI 或额外写入历史。DSH 原生引用保留原入口。
- 普通本机交互记忆召回随同冻结的发送意图进入 SessionRuntime；按同 profile、实际会话、记忆 namespace 和用户原文使用现有有界词法召回，保留常驻规则和相关项目片段，原生接单后才登记去重回执。UI 不先发独立记忆 HTTP、不串行阻塞其他会话；原生斜杠、执行中的补充消息、语音和既有离线队列不改变原意，独立远端与官方云服务沿用各自原协议。
- 发送绑定实际会话或唯一草稿、环境、工作区与连接代次。准确关联原生 ID 与回显；发送失败保留可恢复输入，不盲重发未知结果、不跨会话补发。
- AGY Cloud 的工作区、项目、环境、会话由原生云服务持有。客户端选中项目即保存真实原生项目归属，Rust 通过原生 Hub 传输请求到 `BACKEND_TYPE_REMOTE_AICODE`；本地 Hub 仅作为官方协议传输，不使用本地 cwd、文件管理或 Git 替代云端。云原生历史独立向该 backend 查询，并在统一投影中保留 cloud 标记（未知项目仍是 Cloud）。云项目管理显式操作可准备传输，背景缓存刷新不改变已选原生归属或成为派工门禁；用户设置的云入口开关独立持久化。 原生明确返回 `cloud conversations are not enabled` 的冷启动功能开关暂态时，仅对只读云目录有界等待并重新确认原生归属；本地历史独立返回，不重试创建或发送等写操作。云会话的旁问、分叉、VM 恢复与端口预览遵循其真实会话归属，不按当前焦点 Hub 或本地工作目录回退。
- 受管 AGY Cloud 仓库资源、云插件连接目录及授权通过 SessionRuntime 的 `cloud_extensions` 动作，与云项目共享同一 `CloudHubOwner`；连接目录可独立读取，不依赖项目列表。APP 只投影云连接回执并在用户操作时打开原生授权链接；断开准确核对原生插件、账号和连接 ID，写入后回读，未知结果不重放。云插件连接不与本地 CLI 插件混用，非受管旧远程 Hub 独立沿用原有协议。
- Team 与单 Agent 保持各自语义，复用同一宿主准备、原生适配器和用户授权；AGY 和 Codex Team/Dot 直接消费 Rust 统一会话快照和精确原生回合回执，不再由 Kotlin 解码原生流；界面正文取对应回合的完整消息而非有界状态摘要。后台认证观察不作为额外的派工前置条件，原生调用按实际回执确认。Team 活跃任务、待派工及未确认尝试纳入统一忙检，APP 空闲回收不得停止这些任务。SSH/远端连接不冒充本机环境。
- Dot Solo/群聊历史由 Rust 在同一锁与原子文件事务中处理增改删、清空与 writer/seq 回执，APP 只在物理存储保留即时展示快照和待提交操作，连接恢复按已确认序号补送，不重发已执行的清空操作或用整表覆盖并行新写。首次兼容导入仅补现有离线独有记录；附件清理同时保护原生已确认及本机待提交引用。打开历史不唤醒 CLI，不等待网络。
- Dot Solo/群聊和开发聊天消费相同原生回合与执行/请求回执，保留独立会话及产品呈现；Dot 默认轻信息，不铺开开发日志。Team 控制面按同一宿主和 epoch/seq 复用已覆盖的真实图快照，事件游标独立推进，不因较新快照跳过原生事件。APP 切换 Dot 房间时使用带房间身份的缓存时间线投影，迟到的其他房间结果不得串入当前画面。
- Solo 的话题推理强度、计数和活动时间由 Rust 对已确认原生完成的同 room/topic 回执计算，APP 仅将 Rust 决议与实际完成结果一同保存在现有历史 journal 中，未发送/失败/取消不推进；子任务状态直接使用 Rust Team 图，不再从 Compose 筛选结果推断。群聊本地待处理动画与阅读回执分开，仅当前原生回复事件、执行记录或实际完成才产生已读/发言，失败/取消不留假发言状态。
- 群聊派工由 Rust 在同一 Dot history journal 锁事务维护 room/message 队列、claim、多轮接力游标和每批 member attempt。首轮并发预留全部有效成员，@只决定责任与后续响应，用户插话阻止新的互聊轮次；实际 native Team dispatch 在发送前绑定 profile、Provider、运行环境、会话、generation/execution 与 bridge epoch，收到真实原生接单/终态才更新回执。APP 仅保留原始派工参数及附件的物理文件、消费已预留批次并即时显示用户气泡；不再分散预留或按可见文字推断接单/完成。新批次仅当所有预留均未绑定 native 所有者时才可确认未发送而恢复，已绑定且无明确终态为 unknown，已确认终态保留，后续批次回执丢失或取消时仍未绑定的预留标记为未发送，不误报 unknown，不自动重发已绑定尝试；取消仅当前 room 后续意图，不迁移系统权限、进程及界面职责。
- Dot 独立会话按用户实际选择的原生或 ACP provider ID 绑定；配置信息改变时不复用旧协议会话。已串行的后续消息按原生队列能力选择队列或直接 prompt；空回复和失败不能当作模型主动静默。
- 普通聊天和 Team 共用同一请求 ID 的通用选择、结构化回答（questionId/选项/补充内容/跳过）及取消意图；AGY Hub、Claude 与 Codex 原生回执由现有 Rust 请求适配器根据已发布请求生成，保留各自专属计划、权限建议、表单与旧原生协议路径。

### 外部扩展与能力登记

**现状与长期归属。** 用户上传、自制或安装的 Skill、原生插件、MCP 及其对 Agent 暴露的外部能力统一由 Rust 管理，而非由设置页、聊天页或各 Provider 各建一套目录。统一管理身份、来源（含本地目录/原生市场/仓库）、版本、作用域（profile、实际 runtime、Provider、工作区及必要的原生账号/会话）、安装/更新/卸载、刷新和真实回执；APP 持有物理存储、系统凭据与权限，UI 消费统一状态。不同原生事实仍由其所有者保有，不能通过汇总目录覆盖原生用户配置。不因后台具备能力就自动添加开关：明确需要操作的能力才有入口，同一用户意图可从设置或聊天发起并使用同一接口。

- **已实现的基础：** `services/skills_catalog.rs`、`skills_archive.rs` 已有同归属 Skill 目录、安装本地文件/更新/移除、原子发布和恢复；`services/shared_mcp_ops.rs` 与 `session_runtime/shared_mcp_native.rs` 已有共享 MCP 指派及真实原生回读。OpenCode/AGY 已有 Rust 原生插件操作（`opencode_plugin_install.rs` / `agy_plugin_actions.rs`）；Codex、Claude、DSH 保留自己的真实插件接口。三者不强制转成 MCP：Skill 是原生可发现的指令/资源，原生插件遵循相应 CLI manifest、安装与激活语义，MCP 保持 stdio/HTTP 等协议和原生工具发现。
- **本机 Codex 首个纵向闭环：** 新建已确认的原生工作会话注册 `agclio_extension`，回合与实际 workspace owner 校验和外部能力目录独立于手机/浏览器连接。`skills_authoring.rs` 复用既有 Skill 事务，按适配器提供的 native workspace Skill 目录（Codex 为 `.agents/skills`）安装用户明确请求的项目内目录、ZIP 或自制 `SKILL.md`。仅处理实际已映射共享项目；不猜测私有 guest 路径，不执行脚本、不覆盖已存在的 Skill。来源及版本随目录原子发布，真实 list/read 可本轮使用；native `skills/list(forceReload:true)` 同工作区回读 enabled 路径才标记 native-discovered（非模型上下文已激活），未确认则 next-session。`extensionReceipt` 仅发布同 owner 的动作回执，不另存目录。Codex 本地插件 preview 保留真实 native marketplace/plugin 元数据与原用户确认安装入口；工作区原生插件的独立安装动作如下，不代表全部 Provider 接入。隔离回归通过，尚未实际 CLI/Android 真机验收。
- **本机 Codex 自制项目插件：** 新会话 `agclio_extension(plugin_install)` 仅在用户明确要求时登记当前已映射项目内实际 `.codex-plugin/plugin.json` 源目录，核对目录文件、名称、版本和内容指纹；先核验实际 native `config/read` 返回同项目 `.codex` layer 且未被禁用、没有其他层同 ID 冲突，再复用原子发布机制/CAS 在 `.agents/plugins/marketplace.json` 登记来源并保留原有条目；真实 native 目录确认同一 identity/source，复核信任后使用 `toml_edit` 保留原项目 `.codex/config.toml` 字段和注释，仅启用所选 plugin key。不写全局配置、不修改项目 trust、不执行额外脚本；旧工具登记仅保留其原能力。未确认信任仅返回已核验 source 的 staged（不提前写 marketplace/config），已登记但未确认原生身份仍为 staged，项目已启用未获得 native 回执为 project-enabled-unconfirmed。强制 native `plugin/list` 刷新后核对 `plugin/installed` 的原生市场、来源、版本及 installed/enabled，源内容未变且首次安装或新 manifest 版本才确认 native-installed；原生缓存已有同版本不声称新源已更新（应提升 manifest 版本），也不声称当前模型上下文已激活。依据固定 [Codex v0.180 project marketplace/refresh regression](https://github.com/openai/codex/blob/rust-v0.180.0/codex-rs/app-server/tests/suite/v2/plugin_list.rs#L1118-L1238)、[project trust layer](https://github.com/openai/codex/blob/rust-v0.180.0/codex-rs/config/src/loader/project_trust_tests.rs#L392-L435) 与 [真实 cache refresh](https://github.com/openai/codex/blob/rust-v0.180.0/codex-rs/core-plugins/src/loader.rs#L546-L697)。隔离回归通过，实际 CLI/Android 真机验收仍待。
- **待实施的统一演进：** 现有安装和原生注册后端是统一扩展意图的执行者。允许 Agent 在会话中创建插件目录/manifest、测试、提交本地安装或开发加载（dev load），按源版本更新/reload、卸载/unload 并核验实际 provider inventory/工具目录。有效回执绑定当前所有者与代次；已安装、已登记、已激活/可调用、等待授权、失败、结果未知分开，支持立即重载的原生能力才返回本会话可用，否则说明下一会话生效；未知结果不重放，活跃插件调用保有真实 lease，不因刷新或空闲回收中断。此流程及全 Provider 热重载尚未作为统一接口实现，亦未完成真机验收。
- **部署与权限边界：** Skill、数据/声明、现有执行器可运行的脚本或 CLI 原生插件不应等待 APK 构建；调用已暴露宿主能力应复用现有协议和实际权限。需要新增 Android 系统 API、宿主权限、原生 UI 组件或未提供的二进制桥接时，才需要宿主更新。用户或 Agent 编写插件不等于授予系统权限；按实际执行环境、原生权限和真实授权执行，权限/代码变化按现有授权语义处理，不新增通用 CLI 启动白名单。
- **两个独立的按需机制：** 模型上下文只按 Provider 实际支持能力 deferred tool loading（已登记工具按需搜索/暴露 schema）或采用其原生目录；不支持则保留原生完整工具集。MCP server 的 lazy process startup 指缓存真实工具目录、首次需要时启动进程，不能将目录缓存当成在线/激活回执。两者可组合但不互相替代，配置/工具目录真实变化时更新，静态读取不为探测唤醒 CLI。
- **上游依据（2026-12-29 main 源码，只读对照）：** [Codex 原生 dynamicTools/deferLoading 测试](https://github.com/openai/codex/blob/cfbdbdcc4a6308425c91e70d30fca332f1bdd530/codex-rs/tui/src/app/tests/session_lifecycle_requests.rs#L6164-L6174)；T3 Code `6925883324ebe91ee05340027e7370416c42494b` 的 [原生工具投影](https://github.com/pingdotgg/t3code/blob/6925883324ebe91ee05340027e7370416c42494b/apps/server/src/mcp/resolveAgentTools.ts)、[deferred/deferred-proxy](https://github.com/pingdotgg/t3code/blob/6925883324ebe91ee05340027e7370416c42494b/packages/provider-core/src/server/mcpSession.ts)、[stdio 目录缓存与按需连接](https://github.com/pingdotgg/t3code/blob/6925883324ebe91ee05340027e7370416c42494b/apps/server/src/mcp/StdioMcp.ts)；Orca `8f039c87194707131f41c015218370a983353eb3` 的 [manifest](https://github.com/stablyai/orca/blob/8f039c87194707131f41c015218370a983353eb3/src/shared/plugins/manifest/plugin-manifest.ts)、[真实 devLoad/devUnload RPC](https://github.com/stablyai/orca/blob/8f039c87194707131f41c015218370a983353eb3/src/main/runtime/rpc/methods/plugins/plugins.ts) 与 [开发插件 CLI](https://github.com/stablyai/orca/blob/8f039c87194707131f41c015218370a983353eb3/src/cli/skills/guides/orca-plugin-authoring/references/cli.md)。借鉴目录投影、版本化加载与热更新/回执机制，不复制 Electron/Node 插件宿主或供应商专属审批机制。

### 内置浏览器操作

浏览器宿主在 Activity 注册，第一次需要后台渲染时才把 WebView 容器挂到 Activity 的原生内容层，放在 Compose 界面下方及屏幕外。可见 WebView 只挂到聊天预览或浏览器接管面板。关闭最后一个标签页或销毁宿主时移除后台容器。

各 Agent 通过本地 `/web-preview` 共用 WebView 操作。导航返回首屏控件，`web_preview_act` 可顺序执行最多 12 步（支持点击、输入及 `contenteditable`/`submit`、按键 `press_key`、滚动、历史 `back`/`forward`、刷新与等待）并统一回传一次快照或差异。点击或输入后紧跟显式等待、或批次中不带 `submit` 的中间输入步骤默认跳过额外静默等待，步骤中的 `settle=true` 可保留额外的页面稳定等待。`web_preview_screenshot` 保存 PNG 的同时默认随回执内联返回压缩 JPEG 图像，减少二次读图往返。

人工接管的画面和完成/取消回执必须属于实际接到请求的 WebView 宿主：后台浏览器使用原来的聊天实时卡和接管半屏；开发预览在原页面提供接管反馈和操作入口，不把后台浏览器的其他标签当作开发预览。接管确认同时核对宿主实例与请求 ID，关闭高亮偏好不能隐藏已暂停 Agent 的恢复入口。内置浏览器继续自动挂载，已退役的 MCP 总开关不再写入配置。当前旧 MCP 传输仅识别设备级请求，不能凭页面所处位置认定原生会话归属，尚不提供 room/turn 级浏览器隔离。

原生工具目录以独立 `dev_web_preview_*` 明确请求已打开的开发 Run 预览（单 WebView 不冒充多标签）。Rust 从真实原生 SessionKey、runtime 和 canonical workspace 构造 DesignTarget，直接查询当前有效 renderer lease 并在已授权的宿主调用意图中附带 id/revision；执行回执再次核对该 lease，模型参数不产生归属。APP 只有收到实际 attach 回执后才登记对应 Run 源、精确宿主、Bridge 代次和 lease；同一已核验 dev-server origin 内导航沿用真实 Run 归属，其他 origin 使用独立浏览器。Dev 与独立浏览器即使属于同一 native conversation，也分别串行各自的操作队列而不相互抢宿主；lease 撤销、宿主代次变更或 renderer 消失只取消对应结果，不切换到其他页面，也不重放未知动作。旧 device-only MCP 仍可使用原有开发预览，不因迁移新增门禁；完整跨 Provider 与 Android 实机效果须按真实 native 入口验收。

文字和选择器等待复用 DOM 变化通知，空闲等待按剩余静默时间和请求结束事件复查。通知只唤醒检查，结果以页面实查为准，缺少通知时由限时复查兜底。显式等待超时返回失败和批次中止位置；动作本身已成功而自动稳定等待超时则标记 `settleTimedOut`，保留动作回执。

### 本地 Agent 手机操控

Android 自动化设置提供 APP 自有独立副屏基础：用户显式开启后，Android 宿主通过公开 VirtualDisplay/PRESENTATION 创建仅本 APP 拥有的非交互副屏，实际绘制 APP 的 Presentation，常驻 ImageReader Surface 接收画面。只有收到本次 displayId / generation 的真实非空画面才发布已创建与预览；关闭开关、系统释放或窗口关闭均撤销该代次并释放窗口、显示器、图像缓冲与线程。该基础模式只呈现 APP 自身内容，不接 Agent 手机操作、跨 APP 启动、主屏输入或录屏；没有后台第三方 APP 权限，也不自动回落到主屏。

独立副屏另有用户显式选择的跨 APP 实验模式（不预设目标 APP）；副屏分辨率与 DPI 按主屏自然竖屏比例缩放，短边上限 720px，保持与主屏一致的逻辑宽度并声明触摸支持。设置页提供独立的「副屏应用静音」持久化开关（默认关闭）；开启后仅在后台线程异步调整非主屏前台应用实际生效的 `PLAY_AUDIO` AppOps（通过 Android 原生查询区分 package/UID 的原模式），不阻塞启动路径；已静音/已拒绝不改写。只记录本服务实际成功修改且原模式明确的层级，关闭开关、切回主屏、释放副屏时比较当前模式仍为本次设置的 `ignore` 才恢复其原模式，避免覆盖用户并发修改。通过现有主屏窗口事件立即尝试恢复同包/UID，不另开轮询。原生修改前必须经 owner Binder 同步确认 APP 私有恢复日志已落盘，记录包、UID、安装时间和原层级；正常释放、屏幕锁定及 Binder 死亡时尽力恢复，APP 启动/已授权 Shizuku 重连时仅有待补偿记录才恢复。失败保留；两端均死亡或权限不可用时只能等下次授权恢复。同值外部写及前台切换事件延时无法由全局 AppOps 完全区分，不能承诺真正显示器级静音。已授权的 Shizuku 系统服务负责独立显示器创建、同屏任务恢复、新任务启动、副屏定向按键注入、可选异步静音与释放，并核实系统返回的独立焦点及销毁任务策略。跨 APP 显示器在系统确认创建并校验真实显示器身份后即可等待 Agent 启动目标，首帧与占位 Presentation 不作为创建成功的前置条件；预览仅展示 ImageReader 实际收到的画面，未启动目标时显示等待状态。APP 自有预览模式仍依照真实 Presentation 首帧确认。常规 APP 无障碍服务按本次 displayId/generation 读取窗口、派发手势、节点文字和系统截图；Rust 继续复用现有手机 broker 及真实任务所有权、回执，不为每次操作启动 shell，不新增 MCP。实验模式无显示器或系统拒绝时原样报错，绝不自动落到主屏；仅主屏专属的系统动作仍返回不支持。退出、撤销或不再满足实际授权即释放。系统特权、ROM 和目标应用兼容性需真机验收，不保证普通 Android 授权可跨 APP。

实验副屏由 APP 主进程内的 ExperimentalPhoneSession 持有。设置页只提交开关操作并订阅状态，离开页面、切到后台、变更会话或结束 Agent 任务均不释放副屏。启动目标期间取消调用时，仅核实已发生的窗口变化并保留有效副屏，取消仍返回原调用方。进程结束后随 Binder 所有者释放，开关仅在本次进程内有效。默认关闭时按主屏执行；用户关闭开关立即撤销副屏代次并切回主屏，不等待异步释放完成。系统未确认释放时保留真实错误与未释放标记，重新开启仍须等待真实释放，已派发操作不会跨屏重放。

副屏启动先核实当前副屏窗口，目标应用已在前台时直接复用。切回本次副屏已启动过的入口时，Shizuku 查询系统当前任务，按副屏 ID、入口组件及栈顶包核实后在原任务栈内恢复。任务不可见或已消失时沿用新启动路径，调度后只验证结果。新启动指定 displayId，使用 NEW_TASK、MULTIPLE_TASK 与 EXCLUDE_FROM_RECENTS，不设静态 launchMode 拦截，交由系统按真实能力调度并以副屏窗口与目标包核实结果；具备系统强制新任务能力时附加 movableTaskRequired。启动及恢复后均在后台核实副屏窗口和目标包，分别记录调度和等待耗时。等待窗口和文本时使用副屏或显示器未知的事件唤醒，沿用有界条件等待处理静默窗口。

副屏 android_open_intent 通过 APP 自身权限解析并定向打开系统支持的链接或设置页，按目标窗口、expected_text 与实际回读核实结果。启动失败时保持有效副屏，重新核实原窗口，无法确认时回到待启动状态并清除旧元素。授权失效、锁屏或显示器丢失仍按生命周期释放。副屏首次渲染后，ImageReader 持续消费，只在预览被订阅时复制 Bitmap；工作线程最多保留一张待显示的原始帧，按本次切换归属取用，替换或退出即释放。

主副屏共享紧凑树与批量操作规则。默认紧凑树把无名称按钮的唯一纯标签子节点合并到按钮，沿用按钮 ID 和坐标；过滤、完整树和边界模式保留独立节点。批次按目标 ID 去重预检，逐步刷新并比对包含标签的快照指纹。批量输入支持 append 和 submit，滚动按控件动作选择方向或前后翻页。只需最终文字确认时，单步指定 expected_text 或批次以 android_wait_for 收尾，配合 include_final_snapshot=false 跳过最终遍历。

副屏同窗操作复用 android_batch，按任务、控制会话和显示器代次绑定默认紧凑快照，逐步校验窗口及目标。副屏 `android_global_action(back)` 与 `android_press_key`（含批次按键）优先对聚焦编辑器执行 `ACTION_IME_ENTER`，其余按键经 Shizuku 绑定当前 displayId 注入（`InputManager` 优先，`input -d` 兜底）。动作和批次默认回读一次，沿用 UiSnapshot 差异格式，窗口、读取范围变化或截断时返回完整格式。副屏截图沿用系统指定显示器截图及受保护窗口处理，预览帧仅用于预览。AndroidPhoneHost 记录树读取和截图各阶段耗时及计数。

主副屏共享应用操作记忆 `PhoneAppMemory`（`android_app_note` 工具，支持 `save`/`list`/`delete`）：按包名内存缓存并落盘至私有 JSON（每包上限 10 条语义路径/直达 Intent/避坑笔记，记录当时应用版本号）。调用 `android_launch_app`、`android_open_intent` 或本回合首次读到该包 UI 树时自动将笔记拼入回执，不增加额外工具轮次或磁盘阻塞。

普通文字请求由当前对话里的 Agent 直接调用已挂载的手机工具，沿用本回合模型和推理档位，结果随原对话返回。独立语音执行会话的档位规则见 [语音架构](voice-architecture.md)。

- 无障碍已连接、手机控制就绪且本地 Bridge 已运行时，Android 主进程预先建立一条本机 WebSocket，连接时发送工具目录。主进程通过私有 Binder 请 `:runtime` 按当前 profile、宿主代次向 Rust 申请一次性票据，票据 15 秒内有效。主进程不持有宿主管理密钥。暂停、停止、关闭无障碍、切换 profile 或离开本地模式时断开旧连接。断线后只重建连接，绝不重放操作。空闲时不采集画面、不唤醒 CLI、不阻止系统回收进程。
- 新建本地 Codex 会话时，Rust 在 `thread/start` 前消费 `agclioPhone`，注册一个常驻的轻量原生 `agclio_phone` 发现/调用工具，不以无障碍连接就绪为注册前提。已有实时目录时同时通过原生 namespace 注册延迟发现的直接 Android 工具；后续连接、重连可由轻量工具按需发现实际 schema。已有会话沿用原生工具集，`thread/resume` 不追加工具；从未注册的旧 Codex 会话须新建，不伪造原生能力。独立语音执行 worker 保留已确认的直接工具。Claude SDK、DSH/ACP scoped MCP、OpenCode ToolContext 复用同一稳定发现能力，保留原生权限、活动回合与当前真实目录。Claude 使用原生 SDK MCP 回调，OpenCode 使用原生进程私有工具上下文，DSH 在实际原生会话挂载 scoped MCP，支持 HTTP 的受管 ACP 在真实协商的会话创建/恢复中挂载 scoped MCP。它们共用 Rust 手机 broker、Android 声明的工具目录与真实回执；未确认原生挂载时保留有效的 app-owned `/android` 兼容入口（包括 AGY）。只在已确认的同一原生会话替换 app 自有旧入口，保留用户自定义 MCP。兼容入口按真实监听地址、授权、环境与后端生命周期事件同步，不进行定时重试、轮询端口或扫描无关的共享 MCP 定义。
- Rust 收到 `item/tool/call` 后按原生创建/恢复回执核对 SessionStore 中的真实运行绑定及代次，再核对订阅、权限和活动回合，经已认证 WebSocket 直达主进程；原生回合完成、用户中断、退订或 CLI 停止会撤销在途请求并取消旧连接上的执行，不重放已派发动作。主进程核对已认证的宿主连接、当前 profile、用户已开启的手机操控和 Android 权限；Rust 保持真实原生回合归属，不以 UI 当前选中会话为启动门禁，也不等待异步聊天快照或 UI 回合投影。宿主不再按动作、坐标或标签逐项审批。暂停、停止、批量中断、Android 权限、独立 Shizuku/ADB 授权和各 CLI 自身权限保持有效。操作可用 `include_final_snapshot` 一次返回前台精简控件树。截图用二进制帧传送，前四字节为大端 JSON 头长度，随后是 UTF-8 回执和 JPEG。Rust 写回 Codex 时生成图片数据 URL。
- 原生工具与兼容 MCP 共用 Android 控件树读取器。 目前普通手机操控的读树、批量窗口与元素归属均使用 Android 返回的默认显示器窗口，不从全局 active window 回落到其他显示器；无可读根节点时据实返回。读取前台根节点和遍历子节点时沿用系统混合预取策略，请求系统将每批预取结果与目标节点一起返回。批量操作已核验的根节点直接复用，不另建跨请求缓存。复测时固定页面和参数，分开统计首轮与后续轮次。对照 AndroidPhoneHost 的 hostMs、treeMs，按 rootsMs、childrenMs、walkOtherMs、finishMs 区分取根、读取子节点、其余遍历与结果生成。childCalls 包含系统缓存命中，不代表跨进程次数。对比时核对 rows 和 truncated，日志不记录节点内容。
- 手机工具说明与 MCP instructions 引导 Agent 首次按需读取 `compact=true`，使用动作回读的最新元素 ID 验证结果并继续操作。完整且使用默认选项的精简快照可用于 `android_batch`，仅合并同屏、目标已知且稳定的步骤，遇到导航或需要观察新内容时分步执行。显式刷新可用 `since_snapshot` 请求差异。工具默认参数不变。斜杠命令目录仅保留用户自定义与 Skill 绑定命令，不再内置 `/automation`，读取旧配置时自动清理未修改的旧内置 `/automation` 条目并保留自定义项。
- 只查前台包名、批量操作校验窗口和按文字查找时，取根不预取子树。批量操作最终回读才为根节点开启整树预取。单独等待文字和动作后的 expected_text 验证复用批量操作的事件等待机制，立即查询，界面变化时重新核实，缺少事件时每 250 ms 兜底。窗口按需读取，命中可见文字即停止。事件本身不能证明文字出现或消失。
- `AndroidPhoneHost` 记录 `connectMs`（建连至目录入队）、`hostMs`（单次处理至回执入队）、`idleMs`（等待界面稳定）和 JPEG 字节数。Rust 标准错误中的 `roundTripMs` 覆盖原生请求到写回，不含模型推理。耗时区间有重叠，不相加。日志不记录工具参数或画面。

### 本地视频剪辑

Agent 通过同一个内置 video MCP 与 Rust 编辑状态交互；APP 编辑器也调用同一原生编辑事务。每个工程的增量补丁、版本切换和撤销串行提交，先原子写入真实版本再发布该版本快照。媒体源、解码 PTS 与估计时戳由 Android 宿主提供，Rust 仅按实际媒体范围生成不可变 EditPlan。导出固定 planId/version 和字幕，使用已存在的私有宿主连接领取真实 job，APP Media3 实际编码并回报完成文件/失败/取消；Rust 不读取设备私有媒体、不伪造完成、不为每步新增 MCP 或轮询。仅工作中的真实原生视频任务占用现有宿主运行计数。导入媒体文件由 APP 保存，旧工程和新源不能混用。Agent 默认读取固定版本的紧凑时间轴范围（源时间与输出时间、片段 ID），批量增量编辑一次事务，不逐步调用；需要画面时以同一个 MCP 请求传输出时间点，Rust 直接映射真实源范围，通过同一私有视频宿主连接的独立短读取任务交给 Media3 FrameExtractor，一次创建解码器批量读取实际 PTS，回一张有时间标号的 JPEG 联系表。默认读取实际源帧。传入已完成的 exportJobId 时，Rust 核对工程和导出版本，Android 核对应用导出目录及 FileProvider URI，再按成片时间抽取实际 MP4 画面。读取超时撤销，不存图片历史。任意时间剪切/恢复和词级编辑复用同一 EDL 与事务，显式 source range 覆盖自动气口及词级规则，output 坐标在事务内依据固定版本转换为 source range，保留原版和撤销。镜头粗览复用同一 frames job，最多48个稀疏采样取最多12张真实PTS代表帧，返回近似而非帧精确场景边界；用户指定精剪再读邻近真实帧。导出按实际分辨率选择及 Media3 能力处理纯剪切、渲染和HDR；完成回执保存编码器实际报告的画质元数据。

字幕与字体面板的排版校准将口播和标题位置、字号与字形写入版本化的 `captionStyle.layout`。坐标从左上角归一化，竖屏 Y=-575、上下分屏 Y=0 以 1920 高中心为基准，横屏字幕下缘默认留 6%。分屏预设只定义排版。字号以短边 1080 为基准，字体沿用本地字体库，三个预设分别在设备保留最近保存的样式。校准只取一帧原片，示例文案不写入工程。所有口播使用固定字号单行和左闭右开区间。竖屏宽度上限 80%，横屏 70%。Android 按实际字体测宽，优先按词时码拆分，缺少词内时码时才按片段比例分时显示。校对稿和 SRT 使用计划级分段。标题允许多行，贴纸和其他独立图层保持原职责。MCP 增量事务在同一工程锁内保留已锁定模板，APP 通过带版本的补丁更新。未指定模板时由画幅选择默认口播排版。Agent 通过 captionSheet 获取编号、时码和词 ID，用 mergeTokenCorrections 校正词和标点，用 captionBreakBefore 指定断句。译文按词 ID 序列归属，关闭字幕保留锚点，剪辑后失配的译文会提示复核。

新增素材写入新版本，旧版本继续引用原快照。草稿摘要随工程文件原子写入，列表仅读摘要，旧格式按需读取并在下次保存时升级。Android 预览与导出共用 VideoPlanSources，按需解析授权文件、个人 BGM、内置音效、贴纸与空镜。空镜许可随来源展示，在线条目由宿主按供应商 ID 获取实时下载地址。视频画中画支持同一时刻一路，图片独立合成，视频层时间冲突由编辑事务返回具体错误。

切镜保留的原声携带源时间速度节点。逐句配音按导出时间写入独立音轨，合成结果仅可附加到发起时的版本。导出检查实际时长与音视频轨，最多抽取 8 帧，接近黑屏或连续抽样相同写入质检提示。

`video_session(action="listen_audio")` 复用 Android 转写队列，按素材或导出文件的时间戳定位并解码最多 15 秒。临时 16 kHz 单声道 WAV 仅用于本次请求，返回节拍、峰值和可用的离线 SenseVoice 转写与声音标签。默认随 MCP 文本附带独立音频块，`includeAudio=false` 仅返回分析。试听结束清理临时文件，保留工程原字幕和版本。

普通本地原生发送可为实际已绑定的共享工作区音视频或 APP 保留的原始 blob 生成 `media_listen(fileRef,startMs,endMs)` 引用，沿现有附件所有者事务保留，不用另建视频工程。引用仅代表所选的单文件，原生媒体输入仍直接传输；共用现有试听队列、真实 WAV 回执。Android 通过绑定文件身份和已打开 FD 解码，不将模型自报的会话、裸文件路径或其他 room 的广播当作公共媒体授权；普通媒体入口不改变编辑版本、字幕或素材。旧视频工程入口继续处理其实际素材和导出引用。

局部恒速和曲线变速由 Rust 按操作前的成片坐标解析。单段操作使用片段内时间，曲线节点相对选区起点。原始操作保存在 clipOps，片段的 speed 表示起始速度，speedChanges 记录素材绝对毫秒和倍率。平滑曲线分段采样，字幕、分割、抽帧、预览和 Media3 导出使用同一组变化点。独立配音和背景音乐保留自己的时间轴。

导出面板和 `video_export(aiInterpolation=true)` 共享一次性本地补帧选项，默认关闭。Rust 仅在导出任务中传递选择。Android 在存在帧率不足的慢放视频时校验并按需下载固定版本 RIFE v4.6 到应用私有目录。单片段 Media3 效果按变速后的真实帧间隔生成中间帧，遇流切换、长间隔或采样差异明显的切镜时跳过。仅支持 SDR 纹理，ncnn 优先使用 Vulkan，无 Vulkan 时走 CPU。推理使用带边界的分块，按帧回收纹理。下载、校验和推理失败均报告失败。完成回执 `quality.interpolatedFrames` 记录实际提交的合成帧数，最终编码帧数另见 `videoFrameCount`。不更改音轨、剪辑时长或预览，不上传素材。

## 5. 运行环境与数据

- 运行环境、执行器、CLI 安装、进程、项目及持久化各自独立，显式绑定真实所属环境；不因切换执行器、CLI 更新、进程重启破坏用户数据。
- OCI 仓库镜像按固定摘要及清单中的大小直接下载层，校验实际大小、摘要与格式后提取；无清单长度的归档仍先获取大小和格式，用于磁盘空间检查。独立终端按环境选出的执行器不重复检查 APK 组件；显式指定执行器仍校验实际宿主组件与环境归属。
- Agent 数据按 profile 管理，与 Linux rootfs、执行器及 CLI 安装解耦；受管独立 Linux 通过既有共享数据目录（如 `/opt/agclio/agent-data`）访问。缓存与持久数据分开，清理缓存不触碰账号、历史或附件。
- 公共用户工作根只提供默认 cwd。GET /api/projects?discover=true&q=... 按需从既有项目登记和 Development/Documents/Video 中列出实际子项目候选；原目录列表不变，不自动创建项目、不循环扫描。客户端项目管理打开时使用同一接口的无查询形式（discover=true）读取完整项目目录；目录分类本身不伪装为项目，显式登记除外。恢复本地项目选择与 AGENTS.md 编辑入口仅管理项目/IDE 展示，不绑定聊天或改变公共 cwd。Agent 使用现有原生目录/文件工具辨识、复用已有项目，开发核实实际 Git 身份，文档核实已有文件，视频依原生 planId/assetId，不以文件夹替代视频工程。目录归属是独立的可选会话目录元数据，仅由真实成功原生文件编辑或文件交付回执、实际存在的目录确认，允许同一会话关联多个项目；跨会话查询复用现有 catalog，未知关系不猜，不改变原生 cwd 或权限。
- APP 拥有物理存储目录、平台权限和生命周期；Rust 在宿主提供的路径上负责 CLI 业务事务及原生回执，原生 CLI 自有数据仍以 CLI 为准。全局上下文目录以 Rust 同 profile 的确认回执为源；APP 仅持久化同一所有者的已确认投影和明确未提交编辑，不因读取空目录上传旧镜像。旧无所属记录不自动迁移或删除。
- AGY 分享档案的原生 ZIP 导入/恢复不变。JSONL 回退导出使用 version 2 的 `step_json`；继续读取已有 version 1 的 JSON 步骤和 `chat_message`。仅含退役 `proto_step` 的旧档案明确提示不支持，不伪造空对话导入成功。
- 独立 Linux、Termux、远端等不静默跨环境切换。文件 URI、设备路径、挂载及权限由宿主提供实际映射；原生协议层不猜测 Android 私有路径。
- 文件管理器与编辑器的本地路由统一在 Android 宿主的 Rust 文件服务适配中维护。宿主绑定并复核环境，Rust 文件服务在执行时校验文件范围。
- IDE LSP 复用选定运行环境的原生 launch plan、Runtime Core stdio 执行票据与环境租约。Rust 按 profile、运行环境、实际安装/执行器代次、共享工作区和原生服务器配置复用实例，文档使用独立 owner ID 和 UTF-16 版本；诊断仅在该文档的 WS 投射。APP 负责实际安装发现、编辑器连接与路径映射；仅经原生握手能力提供补全、悬停和定义。初始共享本地工作区，不把远端或 Guest 私有文件伪作宿主路径；默认语言配方可扩展，不执行仓库提供的未经授权命令或自动应用 workspace edit。
- 共享项目、文件、记忆与组件下载各有独立所有者，客户端使用已有接口，同类功能不维护多份状态。
- 本地 CLI 显式记忆块沿原生发送回执与完成快照进入同一个 Rust 记忆事务，按已绑定 profile/namespace/project 及现有内容回执幂等提交，不要求开启自动提炼或启动其他 CLI。APP 保留物理目录、权限、文件变更观察与已确认投影；远端/官方云端的写入与用户选用的外部提炼沿独立原有链路。
- 公共组件仓库和环境内 CLI 安装分开统计。公共仓库激活仅更新其版本选择；各 guest 的零拷贝版本链接、已启动进程的 PATH 和 SDK 绝对路径必须保持有效，普通安装或激活不得删除旧 release 或已发布的版本视图。不同环境可同时选用不同版本，显式卸载沿用现有清理入口，不建立重复实体包。空间管理列出有来源标记且未选用的环境内版本及安装副本。更新后的自动回收以新版本执行验证为前提。Android 宿主取得环境独占维护租约后复核安装和启动器归属，在用环境保留待办，待执行租约释放后再尝试。
- 存储管理由 Android 提供清理范围、确认、统计与结果。统一历史正文和索引经 Rust 历史服务清理，按本机 profile 执行。中断时 Rust 在下次读取索引前完成已记录的删除，保留未列入清理的正文及旧记录的索引归属。其他 Agent 原生文件仍沿用宿主原有清理入口。
- 组件仓库由 Rust 在任务快照中发布当前文件序号 `part`、文件总数 `parts` 和当前文件的 `downloadedBytes`、`totalBytes`。切换文件清空上一文件的计数，旧回执缺少序号时沿用单文件显示。Android 在安装与恢复时读取同一快照，日志仅供诊断。

## 6. UI 管理

- 公共设计令牌、基础组件、动效、反馈、导航与布局规则集中定义，对应场景直接复用；专属布局和渲染只分离必要差异。
- 同类信息使用一致的层级、密度和视觉语法；MCP、Skill 等独立功能保留明确入口，避免重复页面。
- UI 不以连接状态遮蔽真实能力，也不能把未确认结果展示为成功。按既有公共反馈标准呈现必要提示及真实日志。 UI先行与只读快照刷新遵循 [反馈与状态](ui/feedback.md)：只保留精确所有者的真实只读投影，用户界面先展示、后台读取不阻塞，不构成第二权威状态。

## 7. 专项规范

- [开发规则](../AGENTS.md) · [开发与提交](CONTRIBUTING.md) · [架构静态棘轮](../scripts/check_architecture.py)
- [UI Design System V1](ui-design-system-v1.md)
- [本机 Linux 与 Root](root-ubuntu.md) · [语音接线](voice-architecture.md)
- [构建与发布](build-zh-cn.md) · [应用签名](SIGNING.md)
- 研究归档（非当前实现规范）：[长期记忆与跨章节创作](architecture/memory-research.md)

专项文档负责细节及兼容约束；架构职责冲突时以当前本文与用户明确指令为准，过时规范按实际实现同步修正。
