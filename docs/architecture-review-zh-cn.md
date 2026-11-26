# AntiGem zh-cn 架构审视

基线为 `Soda14615/antigem` 的 `zh-cn` 提交 `d07f6b75dd00bd22c65422ca6bb81cc3e6a14c0b`，APK 版本码 148。评估以 Android 17/ARM64 为主要环境。证据来自工作流和源代码调用关系、GitHub 已发布 APK 元数据，以及当前 AntiGem 环境中已有的 Paseo 日志及进程锁。

## 职责边界

| 组件 | 现有职责及保留理由 |
| --- | --- |
| AntiGem Android / Termux | 应用和前台服务生命周期、终端与 PTY、文件和设备能力、运行环境安装修复、凭据及 Android 打包。独立更新由 `version.json` 和 `runtime.json` 两条渠道承载。 |
| Go IDE Bridge / Antigravity Hub | 既有直连 Provider 会话以及 Git、文件、编辑器和 MCP 等能力。Android 的 `ChatViewModel` 仍实例化 Agy、Claude、OpenCode 和 Codex 后端，Paseo 适配器没有替代这些历史会话及其服务端模式。 |
| Paseo Daemon / 官方 CLI | Paseo Agent 的执行、目录、工作区、父子关系、权限及恢复。AntiGem 通过会话 WebSocket 读取快照和下发请求，用现有聊天界面呈现；官方 Web console 提供更完整的管理入口。 |

本机自动发现仍校验监听配置、PID 锁、进程 UID、Boot ID 和本机凭据。Termux 修复继续沿用现有 staging、回滚和保留 home 的规则。Termux:AM 由 Gradle 显式构建并作为 `bin/am.apk` 打入 APK，属于真实宿主依赖。

## 已提交

| 发现 | 处理与验证依据 |
| --- | --- |
| **P0：发布任务与在线更新契约脱节** | 基线 `release.yml` 发布裸 `v<version>` 和旧附件名。线上 `v2.0.2-zh-cn.15` 实际附件是 `AntiGem-v2.0.2-zh-CN-arm64.apk`，与 `AppUpdateManager.expectedApkAssetName` 一致。发布任务现在从 `version.json` 读取标签、版本码和更新说明，并验证正式 APK 的包名、版本、ABI 和证书。清除了预览任务单项矩阵及恒为 false 的签名路径。正式自动发布聚焦标准 ARM64，chroot 与 x86_64 仍保留本地构建参数。 |
| **P1：运行环境完整性和回退兼容条件不一致** | 基线允许缺 SHA-256 的完整运行环境清单，也会在找不到匹配 ABI 时回落到硬编码 ARM64 包。现在校验 SHA-256，并在启动安装、停止既有服务之前确认有兼容包。已校验的内置快照继续承担离线回退。手工 ZIP、直接 URL 和最小 Termux 环境是仍有界面调用的独立路径。新增缺失 SHA-256 的回归用例。 |
| **P1：Paseo 默认选择和启动入口有多份状态** | 默认 Provider、模型和 Profile 改为读取同一份连接配置，聊天与设置消费同一状态源，连接字段保存保留最新选择。启动时和首次使用共用发现与启动路径并串行进入，移除了仅测试读取的所有权状态机及其专属测试。已有实例复用、历史停止标记、启动参数与凭据校验继续由本机适配器负责。 |
| **P2：打包脚本持有可漂移副本** | `backup_projects`、`restore_projects`、`git_clone` 的 APK asset 与 `scripts/` 源文件逐字节相同，Gradle 的 `copyScriptsToAssets` 已从 `scripts/` 复制到同名资产路径。仅保留脚本源文件。 |

## 后续调整边界

1. **P1：先固定 Paseo 本机运行时，再收缩旧安装器。** `PaseoLocalDaemonAccess.findPaseoCli` 当前兼容源码 checkout、`~/.local/bin` 和 Termux 安装路径。APK 仍打包 `paseo-team`，其 CI 检查覆盖 npm 版 0.17.0-beta.1 和 Android PTY 包元数据。现有启动优先使用 Paseo checkout 的 Android runner 时，CI 路径和实际使用路径已经分叉。旧脚本含安装、回滚、Provider/Profile 配置和 PTY 修补，继续保留其用户入口、数据目录和停止标记。接下来以实际分发的 runtime 在 Android 17/ARM64 上验证首次启动、冷重连、PTY、手动停止和旧目录迁移，再移除已被 Paseo 正式接管的功能。日志中的关闭事件依赖文案和有限日志窗口，若 Paseo 提供稳定的停止意图接口，直接使用它。
2. **P1：明确工作区绑定及团队操作的权威。** `syncAgents` 可能在空目录中创建工作区，并把未绑定草稿回退到首个工作区。检查本地项目路径误用于手动远程 Daemon 的情况，工作区应按连接端及明确的目录匹配。当前 `stopTeam` 在客户端遍历父子关系、逐个取消并重新同步；先核对所分发 Paseo 版本是否提供等价官方团队操作。如提供则调用官方接口，如暂缺则保留并验证子 Agent 动态加入、归档及部分停止失败时的结果。Native UI 适合保留常用 Agent 操作，较少用的 Host 和团队管理应优先复用官方 console。
3. **P2：减少快照同步的派生状态和重复加载。** `PaseoChatBackend.syncAgents` 在一把锁下拉工作区、Host、Provider、Profile、Agent 分页和 timeline。列表与 `_runningAgentIds` 同时描述运行状态，但事件路径可能先于快照更新。先测重连请求次数、慢响应和活跃会话状态，再根据协议事件语义合并可派生数据。单独收敛项目选择、协议适配与 Compose 的职责，优先经过现有入口验证；仅按文件行数拆分 `SettingsDialog` 或 `ChatScreen` 的收益有限。
4. **P2：收敛构建写入和已验证运行环境描述。** 三个脚本已归一。后续可把脚本与 Android Bridge 资产生成纳入同一 build 目录策略，参考现有 `bundleBrowserExtensions` 和 variant 资产生成方式。迁移时需处理旧 checkout 的生成文件。在线 runtime 清单和 APK 内置离线快照用途不同，可以从发布清单在构建时固化一份离线快照，避免手工维护版本、URL、大小、摘要。ARM64 正式渠道已收敛，仍需明确是否持续维护缺少对应在线运行环境的 x86_64。
5. **P2：按依赖用途核查更新与 SDK 迁移。** Gradle 已从版本目录、Wrapper 和 Go 模块固定关键工具链。直接依赖中仍有单独固定的终端模拟器、Commons Compress、XZ、JSoup、Coil 和 SSH 库，分别涉及终端行为、归档、内容渲染和远程模式。先按实际制品和使用路径核对版本与安全公告，优先处理归档和远程连接边界，无证据的批量升级容易引入安装和会话回归。主应用的 `minSdk=37` 与 `targetSdk=28` 是不同约束，Termux:AM 又有独立 SDK 声明。提高 targetSdk 会改变 Android 平台行为，应单独验证后台执行、存储、通知和 companion IPC。
6. **P3：保留仍有实际调用或分发契约的外围能力。** 备份恢复、SSH/Server、浏览器、mini apps、编辑器、签名及 Termux:API 需要各自的验证范围。历史子模块和原型生成工具的保留成本可按实际构建依赖、文档入口和维护者使用情况分别判断。此前已移除 Jarvis、旧 Paseo 团队 UI 和退役兼容路径，本次未重复改动这些已完成的清理。

## 验证范围

- GitHub APK 标签与基线提交一致，附件名称与更新器契约一致。远端运行环境 Release API 返回 403，运行环境版本和摘要来自仓库清单。
- 本机现有 `~/.paseo-android/daemon.log` 中有 Supervisor 启动和 Worker 就绪记录。现存 PID 锁对应进程已经退出。这批日志只证明此前出现过启动记录。
- 执行了工作流 YAML 解析、所有 `run` 区块的 Bash 语法检查、真实 APK 清单的发布元数据生成、无效 runtime 标签拒绝、资源 XML 解析、已删除脚本副本与源文件的字节比对、引用检查和 Git 补丁检查。按要求跳过构建、编译型单测、设备回归和发布执行。


## 第二阶段复核

- 工作区同步只读取当前 Daemon 的目录。自动发现且已完成握手的本机连接可以在首次发送、手动绑定或执行验证时登记 AntiGem 项目。手动连接使用 Daemon 工作区 ID，匹配不到已明确选择的工作区时返回错误。创建使用 Daemon 返回的描述，子 Agent 按界面明确选择的工作区创建。
- 改动连接地址、模式或数据目录会清理客户端目录、Agent 和时间线缓存。现有 Daemon 的持久化内容由 Paseo 管理。Provider/Profile 的旧文件回退仅用于自动发现的本机连接。
- APK 的本机启动统一调用 Paseo CLI。Android runner、旧安装脚本和既有运行环境可继续用于初始化、维护和恢复。当前已验证 checkout 中的 CLI 可直接启动；发给用户的全新运行环境还需单独验证安装与迁移。
- 团队停止沿用 Paseo 单 Agent 取消及结束确认。0.17.0-beta.1 只提供按 Agent、全部或按目录停止；后两者的范围可能覆盖无关 Agent。团队操作限制在发起时的 Daemon，并检查父子关系中的循环。
- Android API 37、ARM64 上，以一次性目录启动了现有 Paseo 0.17.0-beta.1。验证了标准 CLI 启动、健康检查、本机凭据 WebSocket 握手、空工作区目录、创建响应中的正式工作区描述、PTY 命令回显、显式停止和 PID 锁清理。宿主 APK Kotlin 集成路径仍待构建和设备回归。

## 发布前收尾复核

远端 `zh-cn` 的 `227a2a2` 已合入审查分支，保留 `all_providers` 和 Provider 刷新能力。Paseo 0.17.0-beta.1 的服务端在刷新结束后返回 ACK，客户端确认该响应，再读取同一工作区的快照。旧 Daemon 仍使用现有目录读取路径。

Android API 37 / ARM64 上使用现成 Paseo checkout 和隔离数据目录，验证了冷启动、凭据握手、空目录读取、工作区创建、指定目录的 Provider 刷新、立即回读，以及停止并使用原数据目录重启后工作区保留。已安装宿主的版本码仍为 148。该验证覆盖 Paseo 协议和运行时，APK 首次安装、真实历史环境迁移和原地升级仍需对新制品验收。

发布以 [Google Docs 构建发布流程](https://docs.google.com/document/d/1-AAZEOPT-K3UwOGrKVvrwU7uOBsxetcSneo9zuvzMxU/edit) 为依据。工作流从候选分支构建，验签后核对 Release 草稿的提交和 APK 附件，再公开 Release。确认附件可下载之后，发布者才将同一提交快进推送到 `zh-cn`。已执行 YAML 和 Bash 语法检查，并用临时样本验证版本递增、草稿提交和 APK 附件检查。没有构建或发布 APK。
