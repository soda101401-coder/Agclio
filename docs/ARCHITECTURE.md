# Agclio 架构

## 架构目标

以精简、解耦、高性能和统一体验为目标，持续降低开发、运行与维护成本。

- **精简实现**：职责内聚，复用成熟组件和现有能力；每项业务、状态、生命周期由明确的责任方管理，其他层消费结果。避免重复管理、多余协议包装、无效中间层和轮询，保持完整功能与用户数据。
- **架构解耦**：应用业务、协议适配、进程执行、运行环境与持久化数据各自独立，通过稳定契约协作。会话及操作绑定所属环境，共享 `/opt/agclio/agent-data` 的独立 Linux 发行版之间可跨发行版接管空闲历史会话，Termux 与远程环境不跨环境接管或静默回退；执行器切换、CLI 更新与进程重启不破坏数据。共享项目文件独立于 Agent 启动与登录。
- **语言统一**：自研生产代码统一使用 Kotlin 与 Rust。Kotlin 负责 Android 界面、系统及应用业务；Rust 负责公共后端、进程与连接、原生协议适配和底层工具服务。第三方组件与用户工具保持原生实现。
- **原生能力驱动**：Agent CLI 的协议、能力目录及真实结果是认证、会话、配置、权限等能力的依据。统一公共能力入口和展示映射，保留原生 ID 与行为；以数据驱动 UI，未知能力和状态保持真实，避免为每个 Agent 重复实现。
- **UI 统一管理**：共用的视觉、组件、动效与交互规则在公共层定义一次，所有对应场景直接引用，改一处即同步所有使用方。专属布局、渲染和交互独立管理，复用可共享的基础令牌与组件。管理边界及具体标准见 [UI Design System V1](ui-design-system-v1.md)。
- **性能与体验**：缩短启动、发送及响应链路，必要任务并行，非必要读取按需执行；降低资源消耗和交互延迟，保持统一审美与现代、简洁、自然、流畅的交互体验。

## 当前状态

Agclio 是 Android 上的本地 AI 编程工作区，集成 Agent、运行环境、终端、工作区、编辑器及远程服务。

- `core-voice` 负责语音识别、朗读和实时会话。[语音接线](voice-architecture.md)由聊天页持有，前台生命周期及会话切换约束录音。离线模式不静默切云端。

### 会话上下文

App 首条消息按实际运行环境和启用的渲染能力提供简短用法，内容变更后更新。用户自定义条目按设置的频率发送。自动召回按会话和存储来源记录最近一次确认送达的内容，重复命中时省略。Codex 和 Claude 报告压缩完成、用户编辑首条消息时清除相应记录，下一轮重新提供当前上下文和相关记忆。

共享记忆以 Markdown 正文为准。本地自动召回和 MCP 搜索按命中段摘录，置顶规则优先。memory_read(id) 仍返回全文，可同时指定 start_line、end_line 读取正文行（从 1 起，包含两端，最多 64 行、4096 字符，不计文件头）。

### Kotlin 应用层

当前 18 个 Gradle 模块，以 [settings.gradle.kts](../settings.gradle.kts) 为准。

| 层 | 模块 | 职责 |
| --- | --- | --- |
| 应用宿主 | `app` | 应用装配、导航与生命周期 |
| 功能 | `feature-chat`、`feature-ide`、`feature-workspace`、`feature-settings` | 聊天、编辑器、工作区及设置 |
| Agent 与协议 | `agent-providers`、`agent-paseo`、`core-protocol`、`protocol-agy-proto` | Agent 适配、能力、协同及协议契约 |
| 核心 | `core-domain`、`core-prefs`、`core-platform`、`core-bridge` | 公共模型、设置、Android 系统与运行环境管理、后端连接与数据适配 |
| 公共 UI | `core-designsystem`、`core-ui-components`、`core-navigation`、`core-ui-resources`、`core-terminal-view` | 设计令牌、公共组件、导航、资源及终端渲染 |

### Rust 原生层

[Cargo Workspace](../native/Cargo.toml) 由以下三个 crate 组成。

| crate | 职责 |
| --- | --- |
| `native/runtime-core` | 轻量执行器：进程、PTY、信号、执行记录与资源回收 |
| `native/local-bridge` | 公共后端：CLI 宿主与协议适配、服务连接、组件下载部署、文件、Git 及工具服务；本地与受管远程服务复用 |
| `native/xtask` | 构建编排工具，独立于生产运行链路 |

### 运行与数据

- 本机外部 MCP 连通性验证使用独立临时回环端口和进程内 Bearer，不注册至 SSH 反向转发。只提供服务状态及用户逐项授权的本应用定时权限检查；无任务执行、历史、终端或手机工具入口。

- 聊天「本机组队」由 Rust 回环团队 MCP 和单一 Kotlin TeamOrchestrator 管理。模型只获当前会话凭据；注册、状态与回执不依赖 Agent 类型。首条实接为 Codex → AGY ACP，复用原生审批和原运行环境；未适配的成员不显示可用。退出或 Host 替换不重派、不跨会话补发。

- 团队岗位按当前配置隔离，启用记录绑定 Markdown 内容摘要。仅将已启用的岗位与现有会话可用的适配器和模型相交；岗位正文只随选中的子任务传递，不改变原生审批。

- DSH 的 APP 连接在首个 WebSocket 握手成功后才接管 mux；失败或取消时回收未接管的 socket 和待执行重试，已接管 mux 仍由原生命周期维护。停止同时使未接管的连接失效，晚到的认证或握手不能重新挂接。手动停止后的进程内状态不因自动刷新、预热或界面重建而重置；用户主动启动/重试仍能恢复。

- DSH 登录后优先使用 models/initializeDefaultModel，只有接口缺失时回退到旧 session 路由。会话写入兼容测试使用单独的本机组件版本和临时测试文件，不能自动选中或设为全局默认。切换和恢复仅作用于已停止的当前环境。准备和选用测试版须核对当前 rootfs 实例和执行器，切换后核对受管入口的版本与实际路径。选用成功不代表服务已启动或会话已写入。

- 本机 AGY ACP 仅在原生握手声明 HTTP MCP 后转发本适配器配置的 HTTP 服务及已授权的 App 内置能力；不继承通用 ACP 的配置，不变更原生审批。AGY 1.5.27 起在声明嵌入能力时，可随当前对话发送显式选中的 PDF/视频；仍按原运行环境解析文件，超限时保留原有附件引用行为。
- APP 负责环境、CLI 安装库存、用户操作与展示；通过公共桥接及 Agent 原生协议调用执行能力。Rust 负责底层执行与必要的连接管理；原生 CLI 负责自身业务及状态。
- 当前支持独立 Linux 和远程环境；本机提供 Burrow、Crest、PRoot。自动模式保留已有执行器归属和硬链接格式；无归属且格式中性的环境依次预检 Burrow、Crest、PRoot。Termux 和 rooted chroot 已退役，旧环境数据仍须保留或迁移。环境管理位于 `core-platform`，受管 daemon 按 `runtimeId` 隔离。
- Crest 的受限 `openat2` 在内核直接解析和逐级解析时均保留目录范围。末项指向当前 rootfs 私有硬链接存储时，校验普通文件、inode 与计数标记后通过固定的描述符打开。
- Burrow 在同一可写项目挂载内优先使用原生硬链接。宿主拒绝时，普通文件复用 rootfs 的 `/.l2s` 存储。项目目录只保留成员，环境更换前由 `recoverPersistentLinks` 还原。跨挂载仍返回 `EXDEV`。
- `AgentPersistentStorage` 按 profile 管理 Agent 持久数据，与 rootfs、执行器和 CLI 安装独立；`AttachedFiles` 管理会话附件，`CacheJanitor` 管理临时缓存。缓存清理与环境重装不触碰持久数据。独立 Linux 启动请求显式指定共享卷内的 Agent HOME、配置或 XDG 数据路径时，挂载准备失败即保留原因并中止启动，不能把同名路径当成 rootfs 内的另一份数据。普通维护终端仍可用于排查。附件按原生能力直接输入，必要时复用所属环境文件服务，不向 CLI 暴露 APP 私有路径。
- 聊天音视频由 core-ui-components 的 AgclioMedia3 统一播放，复用 HubMediaResolver 和所属连接的文件服务。单文件按环境缓存，HLS 分片按实际地址鉴权，不继承清单的请求头。

### 本机 Linux 与 Shizuku

用户在「ADB 与 Shizuku」单独授权后，主进程通过 Shizuku 服务事件和运行模式切换管理 Unix 域套接字。独立 Linux 从既有私有 PATH 挂载读取 `shizuku` 客户端。Android 校验对端 UID、本机模式和授权状态，再按命令绑定非守护 UserService，限定 shell UID 2000，按块传回标准输出和错误流。关闭开关、切换远程模式或服务消失时停止接收。权限覆盖同一应用 UID 下的所有本机 Linux 进程，不能隔离不同项目或 Agent。

该入口不注册到 MCP、SSH 或 ADB 隧道，不改无线调试状态。无障碍设置助手保留独立事务和确认。验证脚本为 `core-platform/src/test/resources/linux/test_shizuku_client.py`。新版授权后在本机 Linux 以 `AGCLIO_TEST_SHIZUKU=1` 运行同一脚本核对 UID、双流和退出码。真机验收需覆盖首次拒绝、授权、断网执行、服务重启恢复、切换远程模式、关闭后拒绝、超时及大输出。

### 本机定时任务

AlarmManager 只唤醒，已有 WorkManager 持久排队，每项通过原有运行宿主执行，限时 8 分钟。主进程串行读改写同一原子文件，先领取并记录运行标识，再启动；下次启动发现未结算项时标为结果未知并暂停，不盲重试。账户凭据快照变化或目录绑定不符需重新确认。外部副作用不承诺恰好一次；工作记录只保留最近 100 条。

### Android 自动化

Android MCP 的内置预设统一取 App 桥接实际监听的回环地址和设备请求头，通过本机 Codex 快捷入口或现有 MCP 入口显式接入。各客户端共用 `AutomationControl` 串行执行、风险判断和操作确认；切换策略、暂停、停止或解绑即撤销旧授权。全自动不改变客户端或 Android 系统审批；本机 Codex 只对当前会话的前台读取使用原生工具级适配。

现有 Android MCP 的 android_get_ui_tree 可显式请求前台紧凑快照及差分，复用原有授权和元素遍历，不在操作后自动抓屏。仅对同窗口、同筛选条件的上一份完整快照做差分；旧记录只含比对摘要和元素编号，权限策略变更即清空。每次读取都重新分配元素编号。

android_batch 仅接受最近一次完整、无筛选的前台紧凑快照，复用 AutomationControl 串行通道与用户模式。先校验全部步骤，需要时一次审核全表；逐步刷新目标，不以坐标替代过期节点。等待先检查条件，界面事件只唤醒复核。暂停、撤权、锁屏、换窗、超时或目标失效即停，不重放。只有请求且成功结束才读取一次当前界面，不走截图、系统命令、外部触发或通用工具分发。

系统命令单独选择 Shizuku，复用 shell UID 校验和流式回调。未启用或不可用时可使用已连接的 ADB。命令发出后不切换通道重试。Linux 终端的 Shizuku 授权与此开关独立。

### UI 管理

当前设计系统采用四层独立管理，公共实现集中在 `core-designsystem`，跨业务复合组件由 `core-ui-components` 管理。

| 管理层 | 职责 | 公共入口 |
| --- | --- | --- |
| 表面与材质 | 颜色、表面角色、透明度、模糊；区分画布、卡片、内嵌块与悬浮层 | `DsMaterial`、`ThemeManager` |
| 结构与排版 | 尺寸、圆角、间距、字体、图标与分割线 | `DesignTokens`、`Type`、`DsIcon` |
| 交互与动效 | 按压、手势、反馈、转场与减少动效 | `AppMotion`、`DsPressIndication` |
| 场景装配 | 组合前三层，统一公共页面壳、列表、卡片及浮层 | `DsPageFrame`、`DsSettingsGroup`、`DsContentSheet` |

业务页面引用公共令牌和组件，仅提供内容、状态与回调；修改公共实现同步所有使用方，各层独立调整。场景分为通用管理区、独立终端区和独立特化区（聊天主舞台、编辑器、媒体等），后两类仅复用适用的公共能力，保留专属布局和交互。具体标准与组件索引见 [UI Design System V1](ui-design-system-v1.md)。
