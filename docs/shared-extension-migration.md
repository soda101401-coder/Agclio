# 公共扩展迁移记录

## MCP 目录

Android 保留现有 SharedMcpManager 和各 Agent 原生配置投影，Rust 宿主通过 `/api/local/shared-mcp/catalog` 管理原 noBackupFilesDir/shared-mcp.json，启动时由 Android 显式指定文件；旧 AtomicFile 恢复后读取，不迁移到第二个目录。GET 返回 catalog 与 revision，POST 使用 revision 比较并原子替换，冲突时必须重新读取。原配置 ID、分配及现有字段不变。Rust 不执行 MCP 或连接第三方服务。远程及无 Rust 产物的 APK 保留原本地目录读取写入；已选择 Rust 的请求出错不得自动切换写入者。公共目录 headers/env 现由 Android Keystore 加密并与目录同一事务保存，原生投影需要时在 Android 解密。

## 剩余服务依赖（待后续核对实际环境与调用）

- Skills: AgentSkillsClient / AgentSkillsPanel / ChatViewModel -> /api/agent-skills/{inspect,install,update,remove,assign,agy-plugin} 及根列表；Go 使用 AGCLIO_COMPONENTS_DIR/skills 或 ~/.agclio/skills，按原生 Agent HOME 和配置环境变量投影，保留 .antigem-source.json。独立 Linux 与 Termux 无 Go 模式改走已认证 Rust 私有扩展路由；旧 `/api/agent-skills/` 保留兼容。
- AGY Hub: AgyBridgeService 及原生 Hub 客户端 -> /api/status、/ws、账户、模型、额度、会话等。保留本地 Go 兼容及远程 Go；独立迁移任务负责原生 RPC。
- RustBridgeRelay: 预览代理保留独立上游；其 /api/status、/api/server/info、/ws、Agent 专属路由尚未由统一连接管理替代。
- 公共项目/文件/Git/Memory/Checkpoint 与其他 Agent 路由由各自并行任务收口。不得通过公共目录迁移宣称全部 Go 依赖已清除。
- Android LocalServerManager 继续持有独立 Rust 宿主及 legacy 状态；已提供宿主代次和公共绑定，旧 Go/SSH 与 Agent 专属状态仍独立，保留真实健康结果，未完成前不清理 Go 打包或启动。
- 禁止构建；本次仅增加源码及未执行的回归用例。

## 独立 Linux Skills 过渡

在已安装独立 Linux 无 Go 或受管 Go 明确交接后启用 guest-skills-catalog-v1。Android 按选定环境获取租约，并检查宿主身份和运行环境；Rust 读取现有 guest /root/.agclio/skills、各 Agent 原生技能目录、来源记录及 Claude 旧插件 manifest。绝不从 Android HOME 猜测 guest 目录。分配使用原共享链接约定，禁止覆盖或移除未管理的原生目录，不建立新库。其他环境仍走原 Go。无法安全解析的原生链接或不同 guest HOME 明确报告错误，而非显示空安装状态。

GitHub inspect/install/update/remove 已接通 Android 临时归档下载与 Rust 目录服务（待编译和设备验收）；AGY 插件安装已接通官方管理器；Termux 共用 Rust 目录服务，root chroot 和远程保留原完整实现。Rules 的 Agent 原生管理继续保留，不建立重复规则目录。新增用例仅源码，未执行。

## GitHub Skills 安装实现

Android 发起有界 HTTPS 归档下载，Rust 解析、检查、安装、更新及删除现有 guest 目录。保留原 .antigem-source.json、共享链接及 ID；完整暂存后检查冲突，通过同一文件系统 renameat2 排他发布或原子交换；回滚失败保留备份。禁止归档路径穿越、特殊文件、超限解压及覆盖原生链接。更新按原来源及元数据比对。适用于受支持的本地环境及明确的所有权交接；旧 GitHub tree/raw 优化暂不迁移，使用 codeload 归档，未验证实际服务、文件系统及 Android 取消边界。新增源码测试未运行。

## 公共宿主连接契约

RustLocalBridge.Session 使用启动 nonce 作为本次宿主代次；认证 /api/status 验证 backend、mode 和能力集合，禁止宿主客户端重定向。LocalServerManager 继续唯一持有宿主和健康状态，公开不含凭据的代次、能力及状态快照。活着但短暂失联的宿主不因新公共请求自动重启，避免杀死已有 Agent；手动重启和真实进程退出保留原流程。PublicServiceBinding 复用现有所有权和运行环境身份，MCP 目录与 Skills 请求前后校验同一宿主代次，Skills 额外校验运行环境。不统一旧 Go /ws 或 Agent 原生状态，也不迁移其他并行模块的路由。源码未构建或运行测试。

## Termux 目录兼容

与独立 Linux 共用一套 Rust Skills 管理逻辑。Termux 无 Go 模式读取原 files/home 下各 Agent 目录及 files/components/skills 公共库，保留 Android 两种常用应用路径别名的共享链接；不新建目录仓库。独立 Linux 继续使用 guest /root 布局与环境租约。受管本地 Go 可以明确停用旧 Skills 路由；旧版本未确认交接时保留原服务。root chroot 与远程保持原 Go。受管 Go 交接时保留 CLAUDE_CONFIG_DIR、CODEX_HOME、XDG_CONFIG_HOME；仅支持当前 HOME 内非重叠、无重定向的目录。

## AGY 原生插件安装

Google 官方文档 https://antigravity.google/docs/plugins?app=antigravity 已列出 `agy plugin install https://github.com/<owner>/<repo>` 及 `agy plugin list --json`。本地仓库根链接走现有 AgyNativePluginManager 的串行管理、原生运行环境和安装后列表核验；不新增插件执行器，不通过 AI 提示词代替安装，失败后不自动重试 Go。远程与 root chroot 保留旧 Go 接口。Termux/独立 Linux 指定分支/子目录使用现有 Android 下载、Rust 有界归档解包暂存及 AGY 官方本地目录安装，保留原 ref 和路径语义。

## Go 入口与 Android 调用方清单

以本轮静态核查基准 `47599a5` 的 agy_ide_bridge/main.go、Rust services/mod.rs、RustPublicServices、RustBridgeRelay 以及客户端源码为准。下表覆盖 Go 主路由注册族；Agent 子路由的逐方法、动态路径和设备调用验收仍由对应任务补齐。Rust 存在同名路由不等于 Android 已切换。

| Go 注册路径 | 已核查的调用方 / 路由所有者 | 剩余依赖及处置 |
| --- | --- | --- |
| /api/health, /api/status, /api/server/info, /api/shutdown, /ws, / | AgyBridgeService、BridgeInfo、RemoteServerManager、LocalServerManager、RustBridgeRelay | Rust 认证宿主状态独立；旧 Hub/SSH 状态、WS、代理和 Go 根页兼容保留；不把 Rust 空状态替换成 Hub 实际状态。 |
| /api/auth/{login-url,start-login,forward-callback}, /api/agy/accounts/**, /api/agy/hub/diag | AgyBridgeService、RustBridgeRelay、AGY 账户及 Hub 管理 | 由 AGY 原生/Hub 迁移任务核对；远程与旧 Hub 继续兼容。 |
| /api/agy/cli{,/install,/update} | BridgeInfo、LocalCliJobs | 本地组件任务独立管理；旧远程 CLI 管理入口仍保留。 |
| /api/models{,/refresh}, /api/quotas{,/refresh}, /api/instances/**, /api/abort, /api/conversations/**, /api/system-prompt | AgyBridgeService、AGY Hub 客户端及会话设置 | AGY 特有协议，不归公共目录迁移；继续兼容，待原生路径验收。 |
| /api/projects{,/add,/remove,/create}, /api/tree, /api/file/{read,save,patch,create,delete,rename,copy}, /api/search | IdeApiClient、RustPublicServices | 无 Go 独立 Linux 的共享项目路径由并行文件任务接入；未覆盖运行环境/调用继续兼容。 |
| /api/fs/{browse,mkdir,roots,stat,new,rename,chmod,transfer,delete,compress,extract,archive/list,search,raw,upload} | FileExplorerApi、IdeApiClient、RustPublicServices | 文件任务负责真实路径权限、传输/归档契约及未迁移环境。 |
| /api/upload, /attachments/**, /artifacts/** | AgyBridgeService、CodexBridgeClient、OpenCodeBridgeClient、附件和产物展示 | 公共文件任务负责剩余调用方与流式读取鉴权；存在旧路径。 |
| /api/git/{status,init,clone,config,branches,checkout,branch/create,stage,unstage,discard,commit,push,pull,stash,stash/pop,diff,log,commit/details,commit/diff,commit/content} | GitApiClient、AgyBridgeService、RustPublicServices、本地克隆入口 | Git 任务负责剩余调用方、凭据、环境覆盖和兼容。 |
| /api/checkpoints/**, /api/memory/** | ProjectCheckpoints、MemoryBridgeClient | 持久化任务负责真实 HOME、独占写入、历史/快照及调用切换。 |
| /api/mcp/config | IdeApiClient、SharedMcpManager（旧 AGY 投影） | 公共目录已迁移；原生配置与旧 Hub 仍分开，不把宿主 HOME 当作 Agent HOME。 |
| /api/agent-skills/** | AgentSkillsClient、AgentSkillsPanel、ChatViewModel | 无 Go 独立 Linux 和 Termux 的 list/inspect/install/update/remove/assign 已接入 Rust；AGY 仓库根插件走官方 CLI；旧 Go、root chroot、远端仍保留兼容；本地 Termux/独立 Linux 指定 ref/子路径插件接入官方本地目录安装。 |
| /api/claude/**, /api/codex/**, /api/opencode/** | ClaudeBridgeClient、CodexBridgeClient、OpenCodeBridgeClient、RustBridgeRelay | 各 Agent 任务负责原生协议和全部实际调用；保留兼容。 |

保留 Go 注册与远程兼容，不执行旧产物删除。当前仅静态清点了注册族及核心客户端，不能据此认定所有动态调用已迁移或全部产品功能验收通过。

## AGY 指定来源安装

参考 https://antigravity.google/docs/marketplace 及原 Go installAgyPlugin。指定 ref/子目录沿用 Skills 归档下载与解析，在选定 Agent HOME 的私有 .agclio/plugin-staging/<token>/<原目录名> 暂存，保持环境租约及宿主绑定直至原生 `agy plugin install <local-path>` 和列表核验完成；通过同一认证宿主清理临时目录。直接 argv 使用既有 Rust stdio 进程监管，不再走 shell 拼接。异常退出/宿主更换时可能留下隔离暂存目录，未自动跨代次删除；root chroot 保留旧 Go 安装入口。未构建、未运行测试或 CLI 实测。

## 公共 MCP 目录边界校验

Rust 目录服务补齐与 Kotlin SharedMcpDefinition 一致的字段类型、命令/HTTP transport 互斥及 URL 基本检查，拒绝非 HTTP(S)、用户信息、混合 transport、非法字段和硬链接目录文件。原 ID、分配、headers/env 及旧默认字段仍兼容，失败不覆盖原目录；错误不返回配置内容。原生 Agent 认证仍由原生客户端负责；后续凭据保护见下文。源码回归用例未执行。

## 受管本地 Skills 写入权交接

在打包 Rust 的 Termux/独立 Linux 受管 Go 前台启动计划中设置 AGCLIO_DISABLE_AGENT_SKILLS=1；新 Go 仅将 /api/agent-skills/ 路由族替换为鉴权后 410 ownership 标记，不启动 Skills 管理器，其他服务不变。Android 在旧 Go 产物存在时，只有同一 loopback 地址的明确 410 + X-Agclio-Skills-Owner: rust-v1 响应才走已认证 Rust 路由。超时、404、旧版本或未交接 Go 继续保留旧接口；选定 Rust 后不对失败操作重试 Go。远程与 root chroot 不设置停用标记。交接须在新受管 Go 重启后生效；旧 APK/手动启动的 Go 不受该标记约束，不能据此认定所有外部写入已隔离。未构建、未运行测试及真机验收。

## 公共 MCP 凭据保护

复用 SIWC 的 AndroidKeyStore AES-256-GCM 模式，独立密钥别名 agclio-shared-mcp-v1；headers/env 使用绑定服务器 ID 与传输类型的认证密文 credential_v1，继续写入同一 shared-mcp.json、同一 CAS 原子事务，不新增第二个目录或密钥文件。旧明文目录首次读取先完整解密/校验凭据，再经原写入者和 revision 迁移；失败不覆盖原文件。Rust 允许读旧明文供迁移，拒绝新增明文凭据写入；已选 Rust 不回退旧写入者。Android 在原生配置投影时恢复字段，不替换 Agent 自己的 OAuth 或凭据存储。URL/命令参数不在本轮加密范围，原生 Agent 必须使用的配置仍可能按官方格式保存。含密文的新目录不支持旧 APK 编辑（旧严格 JSON 解析拒绝未知字段）；不自动降级、删除密文或重新生成丢失的密钥。Android Keystore 丢失时需用户重新配置凭据，原文件保留。未构建、未运行测试或设备密钥验证。

## 自定义 Skills 目录兼容

Go 的受管交接响应返回原配置目录环境变量、HOME 与原生 BridgeGeneration；Android 核对 HOME，下载完成后每次 Rust 调用前再校验同一 Go 代次和配置。Rust 只接受旧 Go 已支持的 CLAUDE_CONFIG_DIR、CODEX_HOME、XDG_CONFIG_HOME，映射到当前 runtime HOME 内路径，拒绝越界、重叠、共享库冲突及中间符号链接。无 Go 时只使用受管 runtime 明确提供的环境默认值，不读取或执行用户 shell 配置来猜测其他会话的环境；非受管 CLI 自行设置的环境和 HOME 外自定义目录需由原生 CLI 管理。没有改变远程或 root chroot。源码测试未运行。

## Skills 安装事务恢复

新安装使用独立 v2 暂存命名空间，发布前将每个目标及新目录的 inode/dev 写入同步落盘的计划，发布使用已有 renameat2，成功后持久化 commit marker，再转移到独立可清理命名空间。普通失败、进程退出后的下次查询/操作复用同一恢复逻辑：未提交按目录身份反向交换，已提交只清理已确认的旧备份；发现外部变更或无效计划时保留目录并报错。旧版无计划备份不会自动删除；AGY 原生安装进程是否已退出不能由 Skills 文件事务判断，异常退出的插件暂存保留待原生执行清理证据。无跨外部进程修改的原子保证，未构建或执行源码回归用例。

## 构建前静态整改

Skills 的独立 Linux 阻塞操作复用 Memory/Checkpoint 已有 persistence_scope POSIX 锁及 HOME dev/inode 身份校验；Android 提供实际 HOME 身份和现有租约目录，Rust 工作线程持有锁直至操作退出，即使 HTTP 客户端超时。Termux 同样验证 HOME 身份。较大解包请求使用现有 Session.call 可配置超时（240 秒）。禁止 replace 覆盖不含常规 SKILL.md 的原生目录或插件。新能力 guest-skills-scope-v1 防止旧宿主误接新请求。仍需统一构建和设备验收，未运行测试。
