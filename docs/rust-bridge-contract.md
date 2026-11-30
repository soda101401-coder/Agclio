# Agclio Rust Local Bridge 接口契约与能力矩阵

本文档定义 `agclio-local-bridge`（打包产物 `libagclio_local_bridge.so`）在**本地 Rust 独立模式**下的启动协议、组件下载与版本仓库契约、公共服务 HTTP/WS 接口、能力矩阵及 `core-runtime` 公共接口变更清单，供 Android 前端与运行环境管理侧并行接入。

> **迁移目标**：本地服务完全不依赖 Go 进程或 Go 二进制；远程旧版 Go 服务（SSH / 远程端点）继续沿用既有协议，不做破坏性变更。

---

## 1. 独立启动协议（Standalone Startup）

### 1.1 命令行参数

```text
agclio-local-bridge \
  --port <0|1..65535> \
  [--server-managed] \
  [--token-file <ABS_PATH>] \
  [--home-dir <ABS_PATH>] \
  [--workspace-dir <ABS_PATH>] \
  [--projects-dir <ABS_PATH>] \
  [--components-dir <ABS_PATH>] \
  [--opencode-endpoint-file <ABS_PATH> | --opencode-port <PORT> --opencode-password-file <ABS_PATH>] \
  [--codex-stdio <RUNTIME_CORE> <CODEX> | --codex-launch-plan <RUNTIME_CORE> <PLAN_JSON>]
```

- Android 宿主额外设置 `AGCLIO_RUNTIME_CORE`，并通过 `/api/local/codex/bind` 和 `/api/local/codex/stop` 动态管理 Codex 子绑定；宿主不随 Agent 切换退出。该模式不能与 legacy relay 或固定 Codex launch plan 同时使用。
- 未传入 `--legacy-go-port` 时自动进入 `mode = "standalone"`，所有公共服务、组件管理与事件总线均由 Rust 进程本地直接提供。
- 环境变量 `AGCLIO_BRIDGE_READY_NONCE`（32 位十六进制）用于父进程防重放校验。
- 默认生命周期绑定：监听 `stdin` EOF（父进程管道断开自动退出）、`SIGTERM`/`SIGINT` 以及 `POST /api/shutdown`（750ms HTTP 优雅关闭上限）。
- Linux 服务管理器可显式传入 `--server-managed`，此时忽略 stdin EOF，由服务管理器监督前台进程；保留信号和鉴权关闭，要求 `--token-file`，仍只监听回环地址。就绪及状态能力包含 `server-managed-v1`。Android 不使用此选项。
- 该选项只解决远程进程生命周期，不代表旧 SSH Agent 管理、Hub 状态和全部远程业务协议已迁移。验收前继续保留旧远程服务。

### 1.2 就绪消息（Stdout 单行 JSON）

```json
{
  "protocol": "agclio-bridge-v1",
  "backend": "rust",
  "mode": "standalone",
  "port": 43123,
  "pid": 12345,
  "nonce": "0123456789abcdef0123456789abcdef",
  "capabilities": [
    "health", "status", "server-info", "shutdown",
    "components", "component-tool", "version-repo",
    "projects", "files", "fs-explorer", "git",
    "mcp-config", "memory-list", "checkpoint-settings-read", "agent-skills", "ws-hub"
  ]
}
```

### 1.3 鉴权与限流契约

- 仅绑定 `127.0.0.1` 回环地址。
- 除 `GET /api/health` 外，所有路由均校验自定义请求头 `x-ag<12-char-token>_9qx`（非空即通过）。
- 未授权返回 `401`：`{"error":"unauthorized","message":"Missing or invalid AntiGem security token header"}`。
- 5 分钟内累计 30 次失败触发 `429` + `Retry-After: 300`。

---

## 2. 组件下载器、CLI 安装更新与版本仓库

### 2.1 CLI 子命令契约（沿用原 Go `component-tool` 参数与输出约定，待实测兼容）

```text
agclio-local-bridge component-tool <ABS_STORE_ROOT> <TOOL_ID> [FLAG]
agclio-local-bridge component-tool <ABS_STORE_ROOT> --inventory
```

| 参数 | 行为 | 输出约定 | 退出码 |
| --- | --- | --- | --- |
| *(无)* | 下载校验并原子发布最新版本（非 SDK） | `AGCLIO_DOWNLOAD_BYTES <bytes>` / 日志 | `0` 成功 / `1` 失败 / `2` 参数错误 |
| `--list-versions` | 查询在线版本仓库（`node` / `go`，最多 20 个） | 每行 `AGCLIO_TOOL_VERSION <ver>` | `0` / `1` |
| `--version=<VER>` | 按官方索引解析并安装指定版本（`node` / `go`） | `AGCLIO_DOWNLOAD_BYTES <bytes>` / 日志 | `0` / `1` / `2` |
| `--accept-android-sdk-license` | Google SDK/NDK 数据包显式授权下载 | `AGCLIO_DOWNLOAD_BYTES <bytes>` / 日志 | `0` / `1` / `2` |
| `--clear-cache` | 清理该组件下载缓存（不删除已安装版本） | `Download cache cleared` | `0` / `1` |
| `--inventory`（不传 TOOL_ID） | 读取同一仓库的组件与 CLI 清单 | 单行 JSON，结构同库存 HTTP 接口 | `0` / `1` |
| `--select=VERSION` / `--deactivate` | 在同一文件锁下选择或停用已校验版本 | 退出码；失败输出错误 | `0` / `1` / `2` |

Android 宿主拥有组件操作入口、任务生命周期及仓库。以上为一次性安装器子命令，复用原有下载校验、版本索引和文件锁，不要求公共 Rust 服务、运行环境、Agent 或登录状态可用。HTTP 接口仅保留现有兼容用途，Android 本地组件管理不再调用它。

### 2.2 存储格式、锁与安全校验（完全复用既有约定）

- **版本目录**：`<store>/<tool>/linux-arm64/<version>/`，校验标记 `.agclio-source-sha256`，激活索引 `<store>/<tool>/linux-arm64/active`（临时文件 + 原子 `rename`）。
- **每工具文件锁与缓存恢复**：`<store>/.tool-work/<tool>/lock`（`flock(LOCK_EX | LOCK_NB)`）；中断时仅清理 `.stage-tool-<tool>--*` 与 `.partial-*`；校验通过后原子晋升至 `archive-<digest>`，解压失败可复用已校验归档。
- **安全机制**：纯 HTTPS（禁止降级 HTTP，最多 10 次重定向）；强校验官方 SHA-256 / SHA-1 / SHA-512 摘要；防路径穿越与符号链接逃逸；CLI 载荷仅静态校验 ELF64 AArch64 与 `ld-linux`，不执行下载载荷；NDK 精确锚点替换且拒绝脚本中夹带 ELF。

### 2.3 HTTP 组件管理接口

| 方法与路径 | 说明 | 请求 / 响应要点 |
| --- | --- | --- |
| `GET /api/components/inventory` | 全量组件与 CLI 清单 | 返回 `components[]`（`tool`, `active`, `releases[{version,bytes}]`, `bytes`, `cacheBytes`） |
| `GET /api/components/versions?tool=<id>` | 在线版本列表（`node`/`go`） | 返回 `versions: string[]` |
| `POST /api/components/select` | 切换或停用激活版本 | Body: `{"tool":"node","version":"v22.14.0" \| null}` |
| `POST /api/components/clear-cache` | 清理单组件缓存 | Body: `{"tool":"node"}` |
| `POST /api/components/install` | 异步安装/更新组件或 CLI | Body: `{"tool":"...","version":"...","acceptSdkLicense":false}` |
| `GET /api/components/jobs` | 查询所有组件任务状态 | 返回 `jobs[]` |
| `GET /api/components/jobs/{tool}` | 查询单组件任务进度与日志 | 返回 `job`（含 `running`, `exitCode`, `downloadedBytes`, `version`, `log`） |

---

## 3. 公共服务 HTTP / WebSocket 接口清单

| 领域 | 路由 | 方法 | 说明 |
| --- | --- | --- | --- |
| 生命周期 | `/api/health`, `/api/status`, `/api/server/info`, `/api/shutdown` | GET / POST | 健康检查、状态、元信息（含 `backend`/`mode`/`capabilities`）、优雅关闭 |
| 事件总线 | `/ws` | WS | 独立事件 Hub（`connected`、`ping`/`pong`、广播） |
| 项目管理 | `/api/projects`, `/api/projects/add`, `/api/projects/remove`, `/api/projects/create` | GET / POST | 扫描 `projectsDir` 与 `~/.antigem/custom_projects.json` |
| IDE 文件 | `/api/tree`, `/api/file/read`, `/api/file/save`, `/api/file/patch`, `/api/file/create`, `/api/file/delete`, `/api/file/rename`, `/api/file/copy`, `/api/search`, `/api/upload` | GET / POST | 工作区文件树、读写、文本替换、增删改查、搜索、Base64 上传 |
| 资源管理器 | `/api/fs/roots`, `/api/fs/browse`, `/api/fs/stat`, `/api/fs/mkdir`, `/api/fs/new`, `/api/fs/rename`, `/api/fs/chmod`, `/api/fs/transfer`, `/api/fs/delete`, `/api/fs/compress`, `/api/fs/extract`, `/api/fs/archive/list`, `/api/fs/search`, `/api/fs/raw`, `/api/fs/upload` | GET / POST | 通用文件浏览器、归档压缩/解压/预览、原始流读取 |
| 静态资源 | `/attachments/{*path}`, `/artifacts/{*path}` | GET | 读取 `~/.antigem/attachments` 与 `~/.antigem/artifacts` |
| Git 服务 | `/api/git/status`, `/init`, `/clone`, `/config`, `/branches`, `/checkout`, `/branch/create`, `/stage`, `/unstage`, `/discard`, `/commit`, `/push`, `/pull`, `/stash`, `/stash/pop`, `/diff`, `/log`, `/commit/details`, `/commit/diff`, `/commit/content` | GET / POST | 基于系统/托管 `git` 的完整仓库管理接口 |
| MCP 配置 | `/api/mcp/config` | GET / POST | 兼容 IDE 的 content 字符串契约；在明确绑定的 HOME 中优先 config 路径、仅缺失时回退 antigravity 路径，原子写入选中配置 |
| Memory | `/api/memory/{list,save,delete,search,context,sync,applied,undo,history/*}` | GET / POST | 已接入 Go 格式的只读列表（global/project、front matter）；其他接口明确返回 501 |
| Checkpoints | `/api/checkpoints/{settings,projects,project,history,lookup,turn,bind,preview,restore,diff,delete}` | GET / POST | 读取原 Go `~/.antigem_bridge/checkpoints/settings.json`；快照及写入接口返回 501 |
| Skills | `/api/agent-skills/{list}` | GET | 扫描 `~/.antigem/skills/*/SKILL.md` |

---

## 4. 代码覆盖矩阵（Local Rust Standalone vs Remote Legacy Go）

下表描述 Rust 模块实现范围，不代表前端已切换或测试通过。

| 能力项 | Local Rust Bridge（无 Go） | Remote Legacy Go | 备注 |
| --- | --- | --- | --- |
| 终端 PTY / stdio / 进程树回收 | **支持**（`agclio-runtime-core`） | 远端 SSH / Go | 本地零 Go 依赖 |
| Bridge 独立启动 / 鉴权 / 优雅退出 | **支持** | 支持 | 协议 `agclio-bridge-v1` |
| 组件下载器 / 校验 / 断点缓存恢复 | **支持**（CLI + HTTP） | 远端 Go | 20 共享工具 + 4 Agent CLI |
| 在线版本仓库（Node LTS / Go Stable） | **支持**（CLI + HTTP） | 远端 Go | 与 `SharedTools` 存储格式一致 |
| Projects / IDE Files / Explorer / Upload | **支持** | 支持 | 路径防穿越校验 |
| Git 完整操作 | **支持** | 支持 | 复用当前运行环境 `git` |
| MCP Config / Skills / WS | 已有初步 Rust 实现 | 支持 | 待对齐真实存储、事件和调用方 |
| Memory / Checkpoints | 部分只读；其余明确返回 501 | 支持 | 原 Go 写入、历史、同步、快照恢复等未迁移 |
| Codex 会话与附件 / Turn Meta | **代码已接入**（动态宿主绑定或 `--codex-launch-plan`） | 支持 | 已有独立 Rust 路径 |
| OpenCode 代理 | **支持**（`--opencode-endpoint-file`） | 支持 | 复用已有代理路径 |
| Claude Code / AGY 本地原生会话 | **待下一阶段接入** | 支持 | 复用同一监管与连接契约 |

---

## 5. `core-runtime` 公共接口变更记录（供并行侧对齐）

为避免与前端及运行环境管理侧产生并行冲突，本次对 `core-runtime` 仅做**向后兼容的增量调整**，**未修改 `feature-settings` 任何文件**：

1. **`RustLocalBridge.componentExecutable(context: Context): File`**（新增）
   - 返回 APK 内已校验的 `libagclio_local_bridge.so`，替代原 Go 二进制用于 `component-tool`。
2. **`RustLocalBridge.start(...)`**（向后兼容扩展默认参数）
   - 新增可选参数：`port: Int = 0`、`homeDir: File? = null`、`projectsDir: File? = null`、`componentsDir: File? = null`。
   - 保留现有调用方签名；尚未完成 Android 编译与设备验证。
3. **`RustLocalBridge.Session`**（向后兼容新增只读属性）
   - 新增 `val mode: String`（`"standalone"` / `"relay"`）与 `val capabilities: List<String>`。
4. **`SharedTools`**（外部签名零变更，内部实现切换）
   - `supported(context)` 增加 `RustLocalBridge.packaged(context)` 检查。
   - `installPortableCli`、`onlineVersions`、`install` 使用 `RustLocalBridge.componentExecutable(...)`；库存、选择和清缓存使用同一一次性 `component-tool` 子命令，本地组件下载与 CLI 安装更新不再调用 Go 二进制。


## 公共 MCP、Skills 与外部工具职责

Android 提供配置、导入、分配、授权入口与真实状态；Rust Bridge 持有公共目录、作用域、分配及配置投影契约，Rust Runtime 提供所选环境的执行计划及共享工具绑定；Agent CLI 原生 MCP Client 负责连接、认证、发现工具、执行、生命周期。不得另建通用 MCP Client 或强制 HTTP 请求代理。外部工具安装更新由 Android 宿主发起，不依赖 Agent 或公共服务。

公共定义与原生投影应有稳定管理标识，分配至少按运行环境、Agent、协议区分；已有私有配置不自动接管或覆盖。凭据应独立安全存储，原生 OAuth 交由 Agent 管理，不进入日志、会话历史或公共状态。配置存在、分配、依赖、连接和认证是独立状态；未知能力不得显示成功。环境切换不自动重放其他环境的分配。

本轮过渡：保留既有 SharedMcpManager 的 noBackupFilesDir/shared-mcp.json 真源和原生适配器，增加内置 AGY ACP 的独立作用域分配及会话 stdio 投影；新建和恢复会话通过 ACP mcpServers 参数传递，不依赖 Hub。HTTP MCP 需待实际 AGY 版本能力和状态验证后启用。现有会话不强制重启；分配只表示下次连接加载，不表示已连接。Rust 旧 IDE 配置路由只修正契约与原子存储，尚未绑定选中运行环境的真实 HOME。公共目录迁移与独立凭据存储尚未完成，不得创建第二个目录真源。Codex 继续复用 config/read、config/batchWrite、config/mcpServer/reload 和 mcpServerStatus/list；OpenCode 使用现有 HTTP API；Claude Code 保留旧实现。

Codex MCP 状态按原生分页响应读取，只有明确 runtimeStatus 才展示连接结果；authStatus 单列保留，重复名称的不同环境注册不推断连接。原生 HTTP MCP OAuth 通过 mcpServer/oauth/login 启动，由系统浏览器打开授权 URL，收到 mcpServer/oauthLogin/completed 后重新读取状态。此入口尚未验证目标 CLI 版本，授权尝试 loginId 关联及超时/取消管理仍待补齐。协议参考：https://github.com/openai/codex/tree/main/codex-rs/app-server-protocol/schema/json/v2 。
