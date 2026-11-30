# OpenCode Rust 后端迁移覆盖

基于 dfb2e5e。仅独立 glibc Linux 原生 OpenCode：Rust host 新增认证 `/api/local/opencode/config`，Android 通过现有宿主、运行环境锁及 Linux 租约调用。原环境 `/root/.antigem_bridge/opencode/{custom_providers.json,mcp_servers.json,opencode.json}` 格式保留，不导入至其他环境；未修改原生用户配置。Rust 串行读写，拒绝损坏 JSON、目录重定向与未管理 overlay 条目冲突，使用私有临时文件、fsync、原子替换及 redo 记录恢复三文件更新。启动先恢复记录和准备 overlay；设置保存后仅重载当前绑定，不启动新服务，不自动重发失败变更。旧远程 Go 原路由保留；本地 config-only 模式拒绝旧 CRUD，只保留状态和模型探测。MCP 仍由 OpenCode 原生 client 执行。

提供商 CRUD 移植原 v2 package/settings/models/capabilities/compatibility、密钥留存/清除和 ID 生成，旧 overlay 其他字段及其他未管理 provider/MCP 保留。尚未移植 Go models.dev 动态 catalog ID 保留集合及模型探测/能力识别，现阶段仍走旧只读兼容入口；不声明全功能等价。旧版已经运行的 Go binary 不会热更新，安装新 APK 后需验证其配置写入已停用。Guest rootfs 的 canonical 检查非原子，仍需设备验证权限及实际映射。未构建、未运行测试、未合并 main。已添加 Rust 源码用例覆盖旧数据/密钥保留、非法 JSON 拒绝覆盖。后续补模型能力发现、原生 MCP OAuth 与公共附件调用。

## 阶段三：模型发现迁移

本地模型列表和能力探测由 Rust 接管：OpenAI/Anthropic `/models`、端点显式能力字段、Ollama 有界并发 `/api/show`、models.dev 缓存与模型 ID 归一化/多数决策/额度众数，保留原来的来源标记。旧目录及缓存文件继续读取；创建 provider 也避开缓存目录中的内置 ID。保留的 key 只允许用于原 base URL 与认证类型，禁用 HTTP 重定向，不回传密钥或远端错误正文。Android 复用同一配置接口，模型探测不重载服务。config-only Go 仅保留 status，远程和非独立 Linux 路径保留旧行为。HTTP 探测发生于 Rust 宿主网络，代理与 TLS 行为可能不同于旧 guest Go；未知能力按旧逻辑保留缺省值，未做真机对照。未构建、未运行测试、未合并 main。

## 阶段四：本地 Go 管理入口收口

基于 56be666：OpenCode 客户端直接调用既有 LocalCliJobs 和 SharedTools 公共组件管理，不再依赖 Go HTTP 路由或 HTTP interceptor 转换。保持本地任务所有权、日志及完成状态、共享组件仓库及其他 Agent 独立；远程与非原生环境保留原有兼容路径。独立 glibc Linux 的原生路由不再允许任何未知管理请求回落到 Go（包括旧 base64 /api/upload）；设置、模型发现、身份认证与 HTTP/SSE 均使用前述 Rust 或 CLI 路径。任务轮询在任务不可用时退出并提示，不无限等待。

实际附件上传由 ChatViewModel.startCopy → FileExplorerApi.upload → AttachedFiles.UPLOADS_DIR（~/.antigem/uploads）完成；OpenCodeChatBackend 使用公共引用及图片 inline part。旧 OpenCodeBridgeClient.upload 不在该实际发送路径中，保留旧连接兼容。当前公共 RustPublicServices.explorerRoute/projectPath 只接受共享项目树，且仍受 hasServerScript 条件控制；HOME 附件目录映射、guest 可访问路径及清理需要公共文件服务分支完成，不能宣称附件无 Go 可用。这里不新建附件仓库或私有上传实现。未构建、未运行测试、未合并 main。

## 阶段五：原生 MCP 连接与认证

基于 335dc63，核对官方 OpenCode dev 7badd5f 的 [MCP protocol](https://github.com/anomalyco/opencode/blob/7badd5f1ff817201dc1f46e6fe59b90d72dea32b/packages/protocol/src/groups/mcp.ts)、[MCP schema](https://github.com/anomalyco/opencode/blob/7badd5f1ff817201dc1f46e6fe59b90d72dea32b/packages/schema/src/mcp.ts) 与 [官方 Web 客户端](https://github.com/anomalyco/opencode/blob/7badd5f1ff817201dc1f46e6fe59b90d72dea32b/packages/app/src/providers/connect/mcp.tsx)。使用 location[directory] 与原生 experimental connect/disconnect，不修改持久分配；MCP 认证通过服务返回 integrationID 获取原生 integration，复用既有 OAuth/表单登录页。原生操作绑定当前 Rust 代次，远程检查连接地址；禁止按名称猜 integrationID。不把 HTTP 成功当作 MCP 已连接，重新读取服务状态。复用现有 SSE 的 mcp.status/tools/resources.changed 事件及重连通知，页面显示工作区、未知状态及连接操作。旧无相关 API 的服务会显示错误，不回落 v1。资源目录详情已在阶段十四接入；跨工作区持久启停仍待公共配置管理层完成。原生工具清单没有稳定公开 REST 接口，继续由 OpenCode 内部工具注册表管理；远程地址相同的服务更换尚无代次证明。未构建、未运行测试、未合并 main。

阶段五静态复核：跨模块 nullable integrationID 使用本地快照；运行态操作明确锁定所选传输，不因远程/本地切换而改走另一条路径；认证轮询识别位置代次失效并结束，运行态动作完成后刷新。未构建或运行测试。

## 阶段六：退役独立 Linux 本地 OpenCode Go 管理器

基于 4e7f149。LocalServerManager 原生 OpenCode 路径使用已存在且由 Go main.go 支持的 `--no-opencode`，不再传入 OpenCode CLI 路径或 `AGCLIO_OPENCODE_CONFIG_ONLY`。Agent 启用设置仍归 Android；启用 OpenCode 时仅停用 Go 内部 manager，不停用原生 Agent。旧远程、Termux/非原生环境、无 Rust APK 保持原管理器及原数据兼容，不删 Go 源码和历史配置。已运行的旧兼容桥须下次正常重启才能应用启动参数，不在迁移提交中强制停止用户任务。原生 status、配置、模型发现、MCP、认证、SSE、PTY 和 app-owned CLI 管理不依赖旧 OpenCode 路由。

不宣称全 APK Go-free：公共 RustPublicServices 仍受无 Go bridge asset 门控，ChatViewModel 的 HOME 附件上传/清理及其他 Agent 兼容尚需各所有者收口。禁止在 OpenCode 专项中直接删除公共 Go bridge 或绕开公共服务门控。未构建、未运行测试、未合并 main；需在设备验收禁用旧 manager 后的原生服务、账户、会话、工具、MCP 与附件。

## 阶段七：会话/子 Agent 与原生任务所有权

基于 d4573c6。对照 [官方 Session v2 协议](https://github.com/anomalyco/opencode/blob/7badd5f1ff817201dc1f46e6fe59b90d72dea32b/packages/protocol/src/groups/session.ts)、[社区 OpenCode Mobile 功能映射](https://github.com/Eslamasabry/opencode-mobile-next/blob/4bb9832422b0788d5b8670f30cc8baab1a0aa9c1/docs/opencode-command-feature-map.md) 和 [v2 迁移矩阵](https://github.com/Eslamasabry/opencode-mobile-next/blob/4bb9832422b0788d5b8670f30cc8baab1a0aa9c1/docs/opencode2-port-matrix.md)（后者是历史 beta 文档，接口以当前官方为准）。统一原生 cursor 分页读取，保留 parentID，不再分别截断根/子列表；最多 20 页并补读最多 64 个不在窗口内的活跃 session，部分结果不抹掉同一服务此前缓存。绑定当前服务代次，防止跨环境分页混用；导出读取最多 50 页，未完整则提示而非导出截断结果。取消 Android 的 90 秒自动 interrupt 和三次重试强制 interrupt（包括后台子会话）；仅观察原生重试与等待状态，用户仍可主动停止。现有 SSE 与子会话树复用，不增设任务调度器。仍需验收分页边界和真机重连；inbox、回退预览及资源目录另阶段补齐。未构建、未运行测试、未合并 main。

## 阶段八：原生 Inbox 恢复及控制

参考 [官方 Inbox 定义](https://github.com/anomalyco/opencode/blob/7badd5f1ff817201dc1f46e6fe59b90d72dea32b/packages/schema/src/session-inbox.ts) 与 [社区实际 ChatInboxViewModel](https://github.com/Eslamasabry/opencode-mobile-next/blob/4bb9832422b0788d5b8670f30cc8baab1a0aa9c1/native/feature/chat/src/commonMain/kotlin/io/github/eslamasabry/oc/feature/chat/inbox/presentation/ChatInboxViewModel.kt)。重连/打开历史及 inbox/execution 事件后从原生 GET /session/{id}/inbox 恢复真实待处理条目；在现有输入区显示独立的原生待处理列表，按服务代次和会话绑定用户消息的提前发送（PATCH delivery=steer）、取消（DELETE）及再读取。不复建社区设备离线队列，不代替 CLI 调度；读取失败保留已有状态并停止操作。分页保留 limit 参数，更新原本固定三次重试的测试断言。未构建、未运行测试、未合并 main；真实 Inbox 与旧 transcript 乐观消息的展示去重及跨客户端并发仍待设备验证。

## 阶段九：原生协议能力协商

对照 [社区实际 OC2 driver validate_openapi](https://github.com/Eslamasabry/opencode-mobile-next/blob/4bb9832422b0788d5b8670f30cc8baab1a0aa9c1/engine/phone/src/opencode2.rs) 与官方 v2 协议源文件，独立 Linux 启动在原有 /api/info 身份检查之后，对同一私有认证端点读取 /openapi.json（8 MiB 上限），按精确路径、方法及 operationId 验证基本会话协议；不符合时拒绝发布连接。已验证的原生操作集合绑定服务代次；Inbox、回退、MCP 控制等可选能力在调用前检查，不按版本号推断，不回退 Go 或 v1。旧远程和非原生环境兼容路径保留。当前已对 MCP 列表和资源目录补充关键响应结构校验，其余能力仍未覆盖全部请求/响应 schema，也不将所有未声明功能从 UI 隐藏；CLI 版本及实际 schema 需真机核验。未构建、未运行测试、未合并 main。

## 阶段十：原生回退安全与恢复

复核 [官方 SessionRevert.stage/clear/commit](https://github.com/anomalyco/opencode/blob/7badd5f1ff817201dc1f46e6fe59b90d72dea32b/packages/core/src/session/revert.ts) 及 [官方 Web 回退实现](https://github.com/anomalyco/opencode/blob/7badd5f1ff817201dc1f46e6fe59b90d72dea32b/packages/app/src/session/revert.ts)：files=true 的 stage 已执行可逆文件恢复，不是社区历史 beta 文档所描述的只读预览。因此保留公共 Checkpoint 的预览入口，不为预览调用 stage。原有编辑/重试回退先确认原生会话没有其他暂存边界，绑定代次、阶段响应与当前边界相符才 commit；失败不自动 DELETE，避免清除其他客户端的回退。恢复时读取服务端 revert，订阅回退事件并在现有输入区提供待确认状态、文件差异（复用 Checkpoint DiffBlock）、显式确认/撤销。清除可能覆盖后续编辑，必须明确确认；读失败不当作清除。原生接口无 CAS，跨客户端在最后读取与 mutation 之间仍存在竞争窗口；未宣称原子防护。文件预览仍是服务返回的已暂存变更，不宣称原生非破坏性预览。未构建、未运行测试、未合并 main。

## 阶段十一：回退事务前置能力与审阅边界

核对官方 SessionRevert.stage/clear/commit（7badd5f1）：stage 会变更文件，clear 可能覆盖后续编辑，commit 只提交原生边界。新的独立 Rust 运行环境回退必须预先具备 stage、commit、clear 三项能力；缺任一项不发起 stage。待确认面板的审阅标识绑定完整原生 revert 记录和服务代次，记录变化时旧确认失效，即使 messageID 不变。拒绝格式异常的已有回退记录；提交成功后再次读取原生会话，未确认回退清除时不继续重试/编辑消息。仍非跨客户端原子 CAS；不改官方快照实现，不额外生成文件预览。未构建、未运行测试。

## 阶段十二：关键请求结构协商

复核官方 [session 协议](https://github.com/anomalyco/opencode/blob/7badd5f1ff817201dc1f46e6fe59b90d72dea32b/packages/protocol/src/groups/session.ts)、[permission 协议](https://github.com/anomalyco/opencode/blob/7badd5f1ff817201dc1f46e6fe59b90d72dea32b/packages/protocol/src/groups/permission.ts)、社区 [OC2 driver](https://github.com/Eslamasabry/opencode-mobile-next/blob/4bb9832422b0788d5b8670f30cc8baab1a0aa9c1/engine/phone/src/opencode2.rs)。在 Rust 原生运行环境现有 Android 启动握手中，除 operationId 外核对回退 messageID/files、Inbox delivery 枚举、审批 decision/message 结构；支持文档内 schema 引用及 anyOf/oneOf，无法证明的结构不开放能力。尤其不允许把未声明 files 布尔字段的 stage 作为仅历史回退。审批 reply 纳入核心契约；旧 reply 字段不猜测映射。此处仍由现有 Kotlin 启动协调层探测，Rust 维持认证转发职责；并非 Rust 内新增独立探测器。未覆盖全部 OpenAPI 请求响应、未构建或运行测试，真实发行版 schema 仍需核验。

## 阶段十三：原生上下文和主动压缩

对照官方 session.context / session.compact 及 PublicSessionMessage 定义（7badd5f1）。共享上下文用量面板增加可刷新原生记录数量及最近 20 条简短预览，不将原生消息列表冒充最终模型输入，也不改写原有 token 统计。主动压缩仅在已协商能力的原生服务开放，绑定已读取快照的服务代次及会话；确认当前空闲、无待处理 inbox、无暂存回退后提交带唯一 ID 的 native compact 请求，验证 compaction 回应；由原生 Inbox 和事件呈现执行，不自动重试、不模拟提示词。尚无跨客户端原子锁；不保证队列执行成功，需实际服务和 UI 验证。未构建、未运行测试。


## 阶段十四：OpenCode 原生 MCP 资源目录与工具发现边界

依据 OpenCode 当前官方 packages/protocol/src/groups/mcp.ts、packages/schema/src/mcp.ts：
- GET /api/mcp 返回服务器连接状态。
- GET /api/mcp/resource 返回资源目录；当前 schema 包含 resources 与 templates。
- 当前公开 HTTP MCP 路由没有 tools/list 或资源内容读取路由。OpenCode 内部 McpResourceTools.Plugin 提供 list_mcp_resources / read_mcp_resource，由原生 Agent 工具系统调用，不应由 Android 另建 MCP Client 模拟。

社区 OpenCode Mobile Next 的 OC2 Oc2Mcp 也只接入服务器状态、资源目录及 connect/disconnect；其协议矩阵确认 /api/mcp/resource 是资源目录映射，未提供独立工具目录或 OAuth 兼容接口。

Agclio 在设置页展示原生资源与 URI 模板，提供 URI 复制；资源目录按 MCP 事件版本变更刷新。工具清单明确标注 API 边界，不伪造工具数、Schema 或工具可用状态。能力协商同时检查 mcp.list 与 mcp.resource.catalog 的实际响应 envelope 和关键字段；旧版本缺少模板字段时按空列表兼容。资源内容读取继续由 OpenCode 原生 Agent 工具完成。

参考：
- https://github.com/anomalyco/opencode/blob/aae0bc81a85ce1bc09fe71e70dcd245b3440ab20/packages/protocol/src/groups/mcp.ts
- https://github.com/anomalyco/opencode/blob/1da00e92a3ea947f5fdc2ad551b78c802f2cf94b/packages/schema/src/mcp.ts
- https://github.com/anomalyco/opencode/blob/9cf20e4a1f1201d33a816c8c7913e605d5f332be/packages/core/src/tool/plugin/mcp-resource.ts
- https://github.com/Eslamasabry/opencode-mobile-next/blob/e42a1425e14e3ea68c5cb3be73eef1c0db3ea085/native/protocol/oc2/src/commonMain/kotlin/io/github/eslamasabry/oc/protocol/oc2/live/Oc2Mcp.kt
- https://github.com/Eslamasabry/opencode-mobile-next/blob/9aea530249b93798edb71cf8d08feb6c3f37643a/docs/opencode2-port-matrix.md


## 阶段十五：项目级原生权限规则管理

核对 OpenCode 当前官方 permission group、PermissionSaved schema/service/handler：GET /api/permission/saved 按当前 location 的 projectID 返回项目级已保存规则；PATCH /api/permission/saved/{id} 只允许修改 action/resource；DELETE /api/permission/saved/{id} 撤销。没有独立 create 路由，规则由审批时选择 always 写入；Config.Info.permissions 可读取，但当前公开 config.update 仅支持 shell，不能把全局/项目配置写入误作规则编辑接口。

在 OpenCode 默认设置页保留原有 Ask/Auto/Default 会话权限模式，并增加项目级已保存规则面板。面板读取当前项目的 saved permissions，支持编辑操作/资源匹配和显式确认撤销；空 resource 显示为全部资源。没有 create 假入口，新增仍通过原生审批的 always 决策。修改/删除按当前服务代次绑定，响应失败或冲突保留原记录并提示。能力协商新增 permission.saved.list/update/remove，并核对列表/更新响应字段与 204 删除响应；旧版本缺失某项能力时禁用对应操作，不回退 Go/v1。未构建、未运行测试。

参考：
- https://github.com/anomalyco/opencode/blob/16b96db34f749c33aaac4d794c10a7da4d46b4f6/packages/protocol/src/groups/permission.ts
- https://github.com/anomalyco/opencode/blob/29a31d0ca4b5f995ee500a9baa6988f0fcc88917/packages/schema/src/permission-saved.ts
- https://github.com/anomalyco/opencode/blob/58cd16bb6c8472c9c31da247fcc4943100f6d11f/packages/core/src/permission/saved.ts
- https://github.com/Eslamasabry/opencode-mobile-next/blob/48a5f946d7f8c74d477d7ed739557faa99345ae1/native/feature/servers/src/commonMain/kotlin/io/github/eslamasabry/oc/feature/servers/ui/SavedPermissionsScreen.kt

## 阶段十六：原生会话 JSON 导出与公共分享隔离

复用历史菜单及 ConversationExportHelper。依据当前官方 [Session API](https://github.com/anomalyco/opencode/blob/dev/packages/protocol/src/groups/session.ts)、[SessionTransfer](https://github.com/anomalyco/opencode/blob/dev/packages/core/src/session/transfer.ts) 与社区 [导出验证](https://github.com/Eslamasabry/opencode-mobile-next/blob/master/docs/verification/export-beta-18600.md)，接入 GET /api/experimental/session/{sessionID}/export，operationId 为 experimental.session.export（不是旧 beta 路径）。核对 sanitize query 及 data.info/messages，绑定原生会话列表所在服务代次，限制响应 16 MiB，保留完整官方 envelope。脱敏与原始 JSON 分别明确确认，脱敏文件名不包含原始标题；不宣称可恢复工作区、快照或子会话树。公共 Markdown/HTML/分享收到非 AGY 会话时不再回退 AGY Hub/Go 归档，即使历史读取失败或空列表；AGY 原路径保留。复用 Downloads 写入并处理流失败及 pending 文件清理。未构建、未运行测试。原生导入及跨项目移动仍待目标选择与原生状态核验。

## 阶段十七：原生会话导入

按 [官方 SessionTransfer](https://github.com/anomalyco/opencode/blob/dev/packages/core/src/session/transfer.ts)、[协议](https://github.com/anomalyco/opencode/blob/dev/packages/protocol/src/groups/session.ts) 与 [社区双服务验证](https://github.com/Eslamasabry/opencode-mobile-next/blob/master/docs/verification/import-beta-18600.md) 接入 POST /api/experimental/session/import。复用现有历史过滤器、SAF 文件选择、工作区项目入口与确认组件；OpenCode 历史筛选下新增导入。接受官方 data envelope 或裸 info/messages，保留原生字段和 ID，16 MiB 上限，审阅目标为当前选中项目的运行环境路径，提交前再核对目标和服务代次。提示父会话先导入、权限配置可信来源、脱敏不可还原及工作区文件/快照不随导入恢复。由官方服务负责冲突、解码及事务；不复制数据库、不自动生成 ID、不自动重试、不切换正在使用的聊天。响应身份和位置核验后刷新原生历史。未构建、未运行测试，跨项目移动另处理。

## 阶段十八：原生跨项目会话移动

对照 [官方 Session API](https://github.com/anomalyco/opencode/blob/dev/packages/protocol/src/groups/session.ts)、[SessionMove 服务](https://github.com/anomalyco/opencode/blob/dev/packages/core/src/session/move.ts)、[原生 Inbox](https://github.com/anomalyco/opencode/blob/dev/packages/core/src/session/inbox.ts) 和 [社区迁移矩阵](https://github.com/Eslamasabry/opencode-mobile-next/blob/master/docs/opencode2-port-matrix.md)。使用 POST /api/session/{sessionID}/move，能力协商验证 directory、delivery 及 204。复用项目选择、历史菜单和原生待处理队列；先选择目标工作区，从非当前、空闲根会话发起移动，审阅源/目标及服务代次，确认前再读原生状态并排除暂存回退、待处理任务。提交 queue 由官方运行边界执行，204 不冒充位置已改变；重新读取根会话确认或提示待处理，SSE session.moved 触发历史刷新及当前会话位置同步。原生服务可能递归移动子会话但对子会话失败仅记录日志，故不宣称整体成功。不移动项目文件、公共快照、数据库或附件仓库，不自动重试。仅在已读到 pending move 的当前会话阻止新输入；跨客户端仍无 CAS，进入尚未同步的会话存在竞争窗口，需真机验证。未构建、未运行测试。

## 阶段十九：OpenCode 原生插件库存与更新

核对 [官方插件协议](https://github.com/anomalyco/opencode/blob/dev/packages/protocol/src/groups/plugin.ts)、[插件状态 schema](https://github.com/anomalyco/opencode/blob/dev/packages/schema/src/plugin.ts)、[handler](https://github.com/anomalyco/opencode/blob/dev/packages/server/src/handlers/plugin.ts) 与 [更新服务](https://github.com/anomalyco/opencode/blob/dev/packages/core/src/plugin/update.ts)；社区迁移矩阵将 plugin.list 列为诊断能力。公共扩展已有 Skills/AGY 插件安装，OpenCode native plugin inventory 未接入。本阶段复用 OpenCode Skills 页面并区分原生插件库存，接入 plugin.list/check/update 及 plugin.updated 事件。绑定显式项目目录及原生代次，显示来源/版本/加载状态/能力；仅更新库存已声明且过期的包目标，复核状态并确认当前无活动会话，官方执行包更新及 reload。不执行桌面 GUI CommonJS、不新增包安装器、不绕过配置实现 install/remove。官方 check 可能在注册表查询失败时返回缓存值，不把未标记 outdated 视为已证实最新。无跨客户端原子锁，且更新可能影响其他位置；需真机核验。未构建、未运行测试。

## 阶段二十：协议收口与交互确认

对照官方 session、permission、form、config 协议及社区 OC2 validate_openapi，将现有会话更新/删除/分叉、模型与 Agent 切换、命令、表单、配置读取和标题生成纳入原生能力检查。审批与表单依赖原生读取的服务代次，发送前重新核对待处理记录与当前会话，同一请求本地防重复提交，成功后才移除，失败重新同步而非自动重试。当前 config.get 返回从低到高优先级的配置文档列表，按官方 Config.latest 读取 compaction/warming，保留旧对象兼容；新版 config.update 仅支持 shell，不再发送旧 warming patch 或乐观报告成功。参考 https://github.com/anomalyco/opencode/blob/dev/packages/core/src/config.ts 与 https://github.com/anomalyco/opencode/blob/dev/packages/protocol/src/groups/config.ts 。仍无跨客户端原子 CAS；未构建、未运行测试。独立 glibc Linux 的 OpenCode 专属 Go manager 已退役，Termux、其他旧环境及远程仍保留旧路径；公共服务不在本专项删除范围。

阶段二十静态复核：Permission 原本不是 data class，重新读取的审批对象不能按值匹配，改为结构相等；SSE 建立时捕获并校验实际原生连接代次，首轮新会话的审批/表单事件可直接建立来源绑定；切换会话清除旧绑定，响应后的历史恢复固定原来源。未执行构建或测试。

## 阶段二十二：Termux 原生执行前置兼容

核对公共服务 Termux 接管记录、原 Go OpenCode manager.command 与 TermuxProcessEnvironment、TermuxStdioBackends。独立 Linux 之外的真实阻塞是共享 Rust stdio 明确拒绝 glibc ELF；原 Go 已通过随 APK 提供的 glibc loader 执行官方 CLI。复用现有 RuntimeElf PT_INTERP/ABI 检查及随应用安装的 loader、x86_64 audit shim，将 legacy/Rust stdio 的 glibc argv 和环境处理统一；caller overrides 应用后清除 Bionic LD_PRELOAD 和不适用 LD_AUDIT，Rust 仍由原进程监管器执行、保持 ownedTree 语义。不下载或改写 CLI，不引入新的 supervisor。仅对选用现有 Rust stdio 的执行路径生效；OpenCode Termux manager、配置 HOME 绑定和 Go 所有权切换本轮未启用，避免同一 HOME 的并发写入。社区 https://github.com/termux/glibc-packages 与 https://github.com/anomalyco/opencode/issues/12515 记录 loader 兼容及 Bun /proc/self/exe 问题，不能据此保证官方 OpenCode 的 native serve、自执行及工具运行已通过验证。新增环境清理源码用例，未构建、未运行测试；需统一设备验收后再接管 Termux OpenCode 服务。

## 阶段二十三：Termux 配置 HOME 与受管 Go 所有权前置

复用原 Go `~/.antigem_bridge/opencode` 三文件 overlay 与 Rust 原子 redo 实现。Rust host 固定解析 app files/home 并核对 dev:ino，不接受调用方任意 HOME；新能力 opencode-termux-config-v1 与原 Linux distro 路由分离。Android configLocked 可表达 Termux scope，独立 Linux 租约不变；受管 Termux Go 在启动 OpenCode manager 前持有同一 .opencode-owner.lock，冲突仅禁用 OpenCode 而非整个 Bridge；Go 拒绝未完成 Rust redo，Rust 配置操作（包括异步模型探测）持有互斥锁。复用既有 Hub/persistenceowner 的 flock 交接方式，不改公共文件管理及 Agent 通用执行器。此阶段未启用 Termux OpenCode Rust 路由，不宣称完成进程生命周期交接：操作级锁不能替代原生 server 生命周期独占、旧版本 Go 兼容检查和退出回收证明。无外部手工客户端互斥保证。新增 scope/lock 用例源码；未构建、未运行测试。

## 阶段二十四：Termux 服务级所有权前置与共享 CLI 绑定

基于现有 runtime-stdio 的 session-status-v1/cleanup_confirmed/lease_inactive 记录，扩展原 OpenCode config 服务支持 owner.acquire/release。服务级 flock 由 Rust host 持有；操作必须提供对应 record ID，异步模型请求保留同一锁。原子持久化 owner marker，Go 即使在 host 死亡导致 flock 释放后也拒绝接管。释放及 host 重启后的再次认领需原生 stdio 清理证据（非 125、正确 transport/id、确认清理且 lease inactive）；无法确认则拒绝，未引入新的监管器。Android config 请求可传 owner record，新增共享 OpenCode CLI 版本解析，优先 app 组件库，显式自定义路径仍可用。不启用默认 Termux 服务路由：尚需将已有 Rust supervisor 的带记录启动、停止及同一所有权绑定接入 session/status，且必须核实旧 Go 是否已真正停用。启动尚未登记就中断可能留下需要显式恢复的 marker；本轮保守阻断而非自动清除。未构建、未运行测试。

## 阶段二十五：Termux 原生启停链路

沿用 Termux Rust stdio 既有选择（默认 Go 不变），受管 Go 由 --no-opencode 禁用并提供鉴权后的 410 ownership 证明；旧 Go、错误 HOME、未重启的 bridge 均拒绝接管。复用 RustProcessRuntime 的 stdio-v1 记录，先完成 supervisor 握手，再调用 owner.acquire（验证 launching + 活动 lease、准备原配置并持久化 marker），最后才提交启动 frame，避免未登记执行留下 marker。无 frame 的 EOF/取消产生无子进程清理证据；正常停止需原生 cleanup receipt 后释放。配置请求携带 active record，复用原生代理、OpenAPI、TUI target 与共享 CLI 解析。未经证实的中断保持所有权阻断，不自动退回 Go；当前要求更新且运行中的受管 Go 证明（纯 Rust 无 Go 环境尚未接入该预览），切换执行后端后需重启旧 Bridge。未构建、未运行测试，Termux 真机的 Bun/工具/退出行为仍待验证。

阶段二十五静态复核：原 host 已退出时，当前 authenticated host 可使用相同记录确认释放；stop 在发送终止前记录 pending owner；prepare 完成后重新核实 supervisor 仍处于 admission。启动帧超时未启动 CLI，按原生 prelaunch cancelled 记录清理，避免永久留下无子进程 marker。未构建或运行测试。

## 阶段二十六：纯 Rust Termux OpenCode 接管

复用 LocalServerManager 的受管 Bridge 跟踪状态、TermuxBridgeAssets 及 Rust HOME 所有权。明确没有已安装或随 APK 提供的 Go Bridge、没有受管启动/会话/旧 endpoint、配置端口的 loopback 监听可用时，允许 Termux Rust 模式直接接管，不为获取 410 额外启动 Go。资产查询错误或不可确认时拒绝；Go 仍存在则保留鉴权后的明确 410 + HOME 校验。配置操作与启动发布前继续检查，Host 代次变化时先终止旧原生服务并凭清理记录恢复所有权；服务级 flock 与持久化 marker 在两种路径均有效。仅适用于 App 受管服务，不证明外部手动启动的任意端口进程不存在。当前 APK 的 Go Bridge 打包/其他 Agent 与公共组件安装职责不在本轮删除范围；没有 Go 资产且没有遗留进程的部署可走独立路径。未构建、未运行测试。

## 构建前收口：执行后端切换与启动异常

复核 TermuxStdioBackendSettings 与 ServersSettingsScreen：旧即时写 preference 会使 OpenCode native/Go 路由先切换而旧服务仍在运行，造成 ownership 410 失败。改为复用 applyLocalRuntimeSelection 停止旧服务、确认原生清理、保存偏好及现有重新打开应用提示；仅在实际当前 Termux 本地环境可操作，异常展示原因，不提前显示已切换。Rust OpenCode 启动在 supervisor 返回 handle 前失败时尝试凭原生 receipt 恢复所有权；复用活跃绑定同时核对实际 executable 与当前 host。未构建、未运行测试。

## 本地 Go 退役调用链对齐

核对第三组将 OpenCodeBridgeClient.usesRustRuntime 改为所有本地请求走 Rust 后，移除 RustOpenCodeRuntime 对旧全局 stdio 选择偏好的限制，Termux 的 OpenCode 受管进程明确绑定 Rust 执行器；旧 Go Bridge 如仍随包存在，仍须通过退役证明，不回退本地 Go manager。启动前复用 Android 的 glibc 准备逻辑，避免纯 Rust 安装依赖 Go Bridge.prepare 才能补齐运行库。远程协议保留，未改变其他 Agent/终端偏好或 APK 打包。未构建、未运行测试。
