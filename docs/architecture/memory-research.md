# 长期记忆与跨章节创作：研究记录与演进方案

> **状态：研究归档，尚未安排实现。** 2026-12-28；对照 Agclio 私有 `rust` 分支 `98dd1b0`。本记录不代表已引入 SQLite、向量检索、知识图谱或小说管理功能，不改变现行开发规则和运行架构。后续按实际需求拆项验证，不要求一次做完。
>
> 目标：保留现有跨 Agent 共享记忆能力，同时能支撑长篇小说的跨卷、跨章、重写、伏笔回收和角色状态连续性。前端保持无感体验；不依赖额外付费模型、每次全量注入、独立数据库服务或新守护进程。

## 1. 当前 Agclio 已经实现了什么

| 环节 | 真实实现与边界 |
| --- | --- |
| 存储 | APP 提供物理目录、系统权限和生命周期；Rust 在宿主路径上负责记忆业务事务。当前共享记忆以 profile 隔离，默认与 Dot 私人记忆使用不同 namespace，项目记忆与全局记忆分开。物理目录为 `agent-data/profiles/<profile>/memory/.antigem/memory[-<namespace>]`，Markdown 是内容权威。各 CLI 原生记忆独立保留。 |
| 召回 | [memory_context.rs](../../native/local-bridge/src/services/memory_context.rs) 使用词法匹配而非向量：英文有效词、中文连续字符双字组，标题命中或正文至少两项相关命中。项目条目仅命中同项目；常驻规则优先，约 1000 字符；相关被动记忆至多 3 条（用户设置有效范围 0–3），单片段最多 600 字符，合计约 2400 字符，长条目可通过现有 `memory_read` 读取具体行。 |
| 发送 | [memory_recall.rs](../../native/local-bridge/src/session_runtime/memory_recall.rs)、[memory_turn_recall.rs](../../native/local-bridge/src/services/memory_turn_recall.rs)、[turn_submission.rs](../../native/local-bridge/src/session_runtime/turn_submission.rs) 已把普通本机记忆召回放进现有 SessionRuntime 类型化发送事务，原生接单后才登记作用域和内容去重回执。可选读取预算 500ms；不再为普通本地发送先走 APP 独立 HTTP 或全局发送锁。当前原生斜杠、主动工作中的补充、语音、离线队列不附加本路径的隐式召回；ACP 专属发送与独立远端、官方云端遵循各自现有协议。 |
| 写入 | [memory_jobs.rs](../../native/local-bridge/src/session_runtime/memory_jobs.rs)、[memory_explicit.rs](../../native/local-bridge/src/services/memory_explicit.rs)、[MemoryAutoExtractor.kt](../../core-bridge/src/main/kotlin/com/agclio/data/memory/MemoryAutoExtractor.kt)：仅在用户允许写入时邀请模型输出结构化记忆；本地原生回合须匹配真实接单、会话/运行环境/代次、完整回复和终态。顶层闭合显式记忆块优先，原子事务及内容回执防重复；自动提炼关闭仍可显式写。失败、取消、未确认回合不当作持久事实。 |
| 自动提炼 | 已选 OpenCode 免费池的本地任务归 Rust 所有，汇总已确认回合，按设置每 1–10 轮、跳过琐碎内容、至多 3 条，并在同版本库存上提交；可独立配置云轻量模型，沿原 APP 完成回调及凭据链路。不能将可选提炼误说成所有 Agent 默认都会自动总结。打开历史、普通只读查询不触发提炼。 |
| 私人与团队 | [DotPersonalMemoryTurn.kt](../../agent-providers/src/main/kotlin/com/agclio/data/agent/team/DotPersonalMemoryTurn.kt) 当前使用真实私人用户输入、不使用生成的群编排提示，Dot namespace 无项目记忆；私人提炼按明确配置和原生 Team owner 提交。一般团队派工不自动继承私人回忆。该专属路径不能与普通本机召回迁移混为一谈。 |

已有必要机制不应为了升级存储而重写：用户读写权限、原生回合所有权、模型共享配置、隐式提示隐藏、真实回执和 UI 已确认缓存均保留。历史消息、原生 CLI 日志、稿件和记忆条目不是同一种数据。

**不足（源码事实或研究判断）：**

- 现有 `recall_context` 会在同一共享记忆范围调用 `collect_memories` 收集 Markdown 条目，再逐项计算相关度。条目多时存在重复目录和文件读取。代码没有 SQLite/FTS5 索引；当前 [Cargo Workspace](../../native/Cargo.toml)、[local-bridge dependencies](../../native/local-bridge/Cargo.toml) 与 Cargo.lock 均未引入 rusqlite/sqlite。尚无大规模真机召回性能测量，不能直接声称数据库能提升多少倍。
- 当前三条相关记忆与固定字符预算适合日常偏好/规则，不足以保证百万字连续叙事。仅把条数调大或把整章塞进模型，不能解决人物别名、过去/未来真值、草稿分支、秘密可见性与伏笔状态。
- 模型的完成回执代表实际生成成功，不代表作者已经接受作品设定。显式记忆写入与小说正史（canon）发布需要不同的产品语义，避免把尝试、假设、废稿写成既定事实。

## 2. 可借鉴的社区项目：存储、检索与统一管理

下列版本/源码截至研究日实际查阅。对标优先看成熟桌面端/本地工作台的实际核心：QMD 的本地检索和数据库、Letta Code 的 CLI 记忆管理、novelWriter 的桌面写作组织、OpenClaw 的运行端记忆服务；SillyTavern 的自托管上下文策略、Graphiti/论文及社区样例仅提供相应机制。不是以移动端外壳、截图或缺少原生能力的客户端声称已有长篇能力。参考机制不意味着采用其语言、框架、全部依赖或许可代码。外部项目发布状况不是 Agclio 的真机测试结论。Agclio APP 是类似 PowerShell 的宿主：设备权限、生命周期和私有物理存储属于 APP；可跨平台重用的记忆业务检索、事务和 CLI 原生回执属于 Rust。

| 项目、核实版本/来源 | 值得借鉴的机制 | 不宜照搬及限制 |
| --- | --- | --- |
| **OpenClaw** [v2026.12.22](https://github.com/openclaw/openclaw/releases/tag/v2026.12.22)（12-28 发布）；[内置记忆](https://github.com/openclaw/openclaw/blob/main/docs/concepts/memory-builtin.md)、[配置](https://github.com/openclaw/openclaw/blob/main/docs/reference/memory-config.md)、[数据库源码](https://github.com/openclaw/openclaw/blob/main/extensions/memory-core/src/memory/manager-db.ts) | Markdown 作为真实内容，SQLite 作为可重建索引；按文件变更增量更新，默认约 400 token 块、80 token 重叠；关键词与向量可组合，embedding 失败仍可关键词查找；索引未完成可明示陈旧状态。 | 不运行 OpenClaw 网关，不照搬高频轮询、自动 embedding、长历史索引或额外 Node 服务。原有 QMD 后端已被它移除，避免将过时双后端当现行实现。 |
| **QMD** [v2.9.0](https://github.com/tobi/qmd/releases/tag/v2.9.0)（11-18）；[store.ts](https://github.com/tobi/qmd/blob/main/src/store.ts#L935-L973)、[Schema/本地模型](https://github.com/tobi/qmd#gguf-models-via-node-llama-cpp) | 内容 hash 与路径映射、FTS5/BM25、可选向量搜索、RRF（倒数排名融合）和证据定位。特别是其 CJK 归一化：逐字分词、查询用连续短语，避免普通 unicode61 无法切中文词的问题。 | 完整 hybrid 流程默认需本地 embedding、reranker、query expansion 三个模型，约 300MB、640MB、1.1GB 下载体积，不适合 Android 首版。其向量模型变更须重建索引。只借 FTS 与增量事务思想。 |
| **Letta Code / MemFS** [v0.34.127](https://github.com/letta-ai/letta-code/releases/tag/v0.34.127)（12-28）；[MemFS 结构与版本](https://github.com/letta-ai/letta-docs-md/blob/main/concepts/memfs/index.md)、[本地记忆提示](https://github.com/letta-ai/letta-code/blob/main/src/agent/prompts/letta_local_memfs.md) | 热记忆小块与冷档案层级、可编辑 Markdown、明确保存/版本冲突，普通关键词查找默认无需向量；不要重复记已有原文能恢复的信息。 | 旧 Letta V1 API server 已转 archive，[当前项目](https://github.com/letta-ai/letta) 指向 letta-code。无需迁入其独立 Agent harness、Git 云同步或后台 dreaming 模型。 |
| **Graphiti** [v1.0.1](https://github.com/getzep/graphiti/releases/tag/v1.0.1)（12-17）、[MCP v2.0.0](https://github.com/getzep/graphiti/releases/tag/mcp-v2.0.0)（12-27）；[EntityEdge](https://github.com/getzep/graphiti/blob/main/graphiti_core/edges.py#L76-L104)、[项目与论文](https://github.com/getzep/graphiti) | 给事实保留来源事件、有效起止与被替代时间；查询某一时点真实状态而非只看最新版。小说人物关系、物品归属、死亡/受伤、秘密可见性都需类似语义。 | 其完整框架需 Python、图数据库、LLM 和 embedding；不引入图服务器。简单实体与关系表、时间条件及有界遍历即可表达第一版。 |
| **SQLite / sqlite-vec** [FTS5 官方](https://sqlite.org/fts5.html)、[WAL 官方](https://sqlite.org/wal.html)、[rusqlite bundled 构建源码](https://github.com/rusqlite/rusqlite/blob/master/libsqlite3-sys/build.rs#L215)、[sqlite-vec releases](https://github.com/asg017/sqlite-vec/releases) | SQLite 一文件、事务、FTS5 排名/片段、适合宿主私有存储。Rust bundled 方案实际启用 FTS5，并针对 Android 配置临时存储；sqlite-vec 支持轻量本地向量扩展，有 Android ARM64 历史分发资产。 | sqlite-vec 仍为 pre-v1（可见最新 alpha v0.1.10-alpha.4）；默认只做 FTS5，不为未来能力扩大包体。新增依赖的真实 ABI、包体、数据库恢复与真机速度必须测量，不链接 Android 非公开系统 SQLite API。 |

另：T3 Code `8ac4eb3` [Composer](https://github.com/pingdotgg/t3code/blob/8ac4eb3/docs/user/composer.md#L101) 保留 Provider 独立记忆与主动上下文附件；[讨论 #15858](https://github.com/pingdotgg/t3code/discussions/15858) 提议跨模型项目共享记忆，已见 [第三方插件 v0.1.0](https://github.com/digitalxero/t3-project-memory/releases/tag/v0.1.0)（11-10）是 prototype host fork、项目作用域、pull-only 关键词、可见修订记录，并非 T3 原生自动记忆。Zed `51241d4` [Instructions](https://github.com/zed-industries/zed/blob/51241d4/docs/src/ai/instructions.md) 主要为个人/项目规则文件与原生 CLI 自有记忆；Vibe Kanban `09576b3` [Sessions](https://github.com/BloopAI/vibe-kanban/blob/09576b3e6589abe3ee11d090fc1abd506bc39272/docs/workspaces/sessions.mdx) 明确会话共享文件而非会话上下文。三者产品边界更轻，不代表 Agclio 应砍掉其跨模型、个人及项目主动记忆。

## 3. 长篇小说专项对照

| 参考 | 可复用的思想及限制 |
| --- | --- |
| **novelWriter** [v26.3](https://github.com/saga-soft/novelWriter/releases/tag/v26.3)（11-30），[Tags and References](https://novelwriter.saga-soft.io/docs/usage/tags_and_references.html) | 稿件与作者维护的项目笔记分开；卷/章/场景结构和 POV、角色、地点、物品、时间、情节等标签/引用，由项目索引生成跨章视图。它是成熟写作组织法，不是自动长期记忆模型。 |
| **SillyTavern** [1.20.1](https://github.com/SillyTavern/SillyTavern/releases/tag/1.20.1)（12-20），[World Info/Lorebook](https://docs.sillytavern.app/usage/core-concepts/worldinfo/) | 常驻条目与关键词/条件激活、关联递归、有限 token 预算、可选向量，说明上下文触发应可解释、可控。不是有版本和作者确认的小说事实库；不要复制复杂激活条件或默认无限递归。 |
| **DOME** [NAACL 2025](https://aclanthology.org/2025.naacl-long.63/)（论文） | 动态层次纲要与时序知识记忆配合，按计划、写作、回写逐步更新，利用时间化关系减少上下文冲突。论文实验/局限包含多次 LLM 调用，不意味着手机上应照搬稠密图谱或推理开销。 |
| **DOC** [ACL 2023](https://aclanthology.org/2023.acl-long.190/)，[beam_candidate.py](https://github.com/yangkevin2/doc-story-generation/blob/main/story_generation/draft_module/beam_candidate.py) | 更详细的层次纲要与段落生成约束；源码结合实体、前段摘要、本段目标及后续提纲。数千词故事的人评中相较 Re3 情节连贯性提高 22.5 个百分点，不是百万字创作或 Agclio 的性能保证。 |
| **AI_NovelGenerator** `3f1ce0f`，[chapter_record_service.py](https://github.com/YILING0013/AI_NovelGenerator/blob/3f1ce0f0028f35b29dafbfac6c9ea0646c153f2d/backend/services/novel/chapter_record_service.py#L201-L264)、[chapter_check_service.py](https://github.com/YILING0013/AI_NovelGenerator/blob/3f1ce0f0028f35b29dafbfac6c9ea0646c153f2d/backend/services/novel/chapter_check_service.py) | 有作者审阅/保存、正文 revision/hash、expected_version 的事务语义，建模角色心理、物品归属、世界规则等证据。上游无正式 GitHub Release，使用固定源码版本作案例，不迁入其完整 MongoDB/桌面生成架构。 |
| **Novel Studio AI** `9b690ae`，[hybridRetrieval.ts](https://github.com/YfengJ/novel-studio-ai/blob/9b690ae2e2f6921f9bd2782b42cef53c1662ad3b/src/lib/retrieval/hybridRetrieval.ts#L36-L88)、[memoryService.ts](https://github.com/YfengJ/novel-studio-ai/blob/9b690ae2e2f6921f9bd2782b42cef53c1662ad3b/src/lib/memory/memoryService.ts) | SQLite/角色 as-of 状态、知识与秘密、物品、事件等方向有参考性。但该新项目不是成熟基线；审阅发现近期 500 条候选可能漏早章，向量未限章可能剧透，先标 accepted 再异步 persist 有真实风险，不抄其写入/排名实现。 |
| **ConStory-Bench** [Findings ACL 2026](https://aclanthology.org/2026.findings-acl.410/) | 约 2000 prompts、5 大类 19 子类的一致性研究；事实与时间冲突应纳入验收，不只测词语相似度。论文数据不替代本项目的中文长篇实测。 |

## 4. 推荐两阶段路线

### 阶段一：原有记忆的增量索引（优先验证，保持产品语义）

只替换当前 Rust 记忆服务的检索实现，保持现有 MCP/API、常驻规则策略、读写权限、普通记忆管理、原生提交回执及 Markdown 数据权威。原 APP 不维护新的数据库业务状态，也不修改快捷面板缓存。

- **物理存储**：APP 提供现有 profile 的私有记忆路径及文件变更观察；Rust 在其路径内打开数据库。一 profile 的索引面对多个 Agent 和 namespace，以已核实 owner 限定查询；不是按单个 CLI 各建一份语义数据库。远端服务不静默使用本机库。
- **检索索引**：存原条目 ID、namespace、project、mode、来源文件/内容 revision/hash、更新时间、片段位置；FTS5 对标题/标签/实体/正文片段建立索引，用 BM25、准确别名和现有常驻优先级排序。索引可存必要检索文本和定位，不能作为独立的可编辑事实副本。原文通过现有读接口按需获取，不复制全部 CLI 历史或稿件。
- **中文检索**：FTS5 官方 trigram 的 MATCH 无法命中不足 3 个 Unicode 字符；unicode61 也不自动切中文词。不能只换 tokenizer 就宣布支持中文。参考 QMD 逐字归一化+连续短语检索、复用目前中文双字匹配，测试两字姓名、别名、英文符号及混合文字。对作者维护的实体别名单独做精确匹配。
- **索引一致性**：已有 Rust 写、修改、删除原子事务确认后，以实际文件 revision/hash 增量更新或标记未完成，保证被删除/覆盖的旧版本不再作为当前记忆返回。外部文件变动由已有观察入口消费，冷启动/异常恢复仅做必要重建；无每次全库扫描，无专属新轮询。Markdown 与索引不能跨两种存储假称同一原子操作；用现有收据/索引版本恢复，失败保留内容权威并显式表达索引状态。旧检索保底如迁移期确有必要，仍走同一服务，验证后退役，而非长期维持双检索。
- **并发和备份**：Rust 同一服务管理短读事务、单写者、WAL、合理 checkpoint 与连接生命周期；不让内存任务拖住发送。WAL 工作期间不可仅复制主 .db 当一致备份，使用一致的 SQLite backup 或已清晰关闭/检查点的快照。恢复、清理缓存不得删真实记忆/原稿。
- **成本**：先用 `rusqlite` bundled + FTS5 的实际目标 ABI 编译测量包体/性能（依赖尚未引入），不绑定 Android 非公开系统库、拉数据库服务或下载模型。可选向量/embedding 仅在中文同义召回实测不足、明确用户同意后考虑；用 SQLite 轻量扩展实现时向量带 model fingerprint，模型改变仅重建派生索引，不覆盖原文。

### 阶段二：长篇创作的结构化记忆（后续独立设计与验证）

不要把小说正文当私人偏好，也不要强迫每个项目变成小说。利用用户明确选择的创作 workspace/作品来启用同一记忆服务的专属作用域。作品应有稳定 ID，避免仅凭可移动 cwd 作为长久归属；正文、作者笔记与状态使用真实工作区及物理文件授权。

建议四层（候选结构，不是已定 schema）：

1. **作者正史/创作约束**：世界规则、时代、角色基本设定、语调、视角、文体、当前纲要约束。极小热记忆，只把与当前章节相关且已确认的必要条目传给模型。
2. **卷／章节／场景档案**：大纲和章节摘要，来源原文文件、正文 revision/hash、段落/行区间；近一场景尾、当前计划优先，过去全文留在可按需查找的稿件，不另复制整本小说。
3. **时间化事实与实体**：作品/分支/修订版内稳定实体 ID、姓名及别名；人物角色、地点、关系、物品归属、状态、能力、知道或不知道的信息、重要事件及因果。事实包括来源章节/原文证据、故事时间或章序、有效起止、作者确认状态、被何项修订替换。作品发生时间、叙述顺序以及人物视角知道的时间应区分，倒叙不能借用未来知识。
4. **伏笔与计划**：铺设、推进、回收、未解决/取消；保留关联实体、预计/实际发生位置、来源和修订历史。大纲中的未来事件是计划，不是已发生的正史。

存储原则：原稿/既有作者文件保持其真实权威。新结构化事实若选择 SQLite 为权威，则只通过统一 Rust API 更新；Markdown 仅为一次导入的来源或可见导出，不与 DB 成为可双向随意写的第二份事实库。已有普通记忆的 Markdown 权威不因专属小说表而自动迁移；未来若真要统一存储，需明确一次迁移、校验内容和回滚，再退役旧写路径，不做双写。实体/事实/关系用普通 SQLite 关系表及有界遍历足够，不必先装图数据库。

**写入/更新：**

- 日常 explicit memory 写入机制保持；小说生成在真实原生回合确认后可得到结构化建议，但模型完成不等于作者定稿。
- 章节或场景明确保存为正史时才提交本章的摘要、状态变化和伏笔差异。草稿、未采纳尝试、工具输出、失败/取消不会污染正史；作者明确的纠正优先于自动提取推断。
- 每项变更带 `bookId / branch / baseRevision / sourceRef / contentHash` 及真实回执。在同一事务核对来源版本，幂等写入并记录修订/被替代关系；多 Agent 冲突保留待审建议及证据，不拿最后写入者暗中覆盖。作者修改旧章时仅重建受影响证据和相关状态，标注可能影响的后续章节，无需全书重新提炼。
- 优先复用已选择的现有订阅模型在原回合输出结构化 delta，或作者明确章末需要时使用现有可选提炼。默认不启动另一个贵模型、不把全部原稿发送给第三方服务，也不把普通 CLI 正史外的数据用于私人提炼。

**召回/注入：**

- 普通记忆仍维持原行为。用户打开/切换明确的章节或场景时，由同一 Rust 业务服务按需要预备小范围快照，UI/动画不等待；发送事务使用其实际 revision，缺失可选结果也不阻塞真正的原生发送，不对 CLI 添加门禁。
- 章前包优先包含必要世界规则/作者约束、当前细纲、上一场景末尾、相关及 POV 角色在本时点状态、到期伏笔，再按别名、FTS、关系补充带证据的原文片段。所有检索都约束作品、分支、正史 revision 与场景时间；作者若明确为规划可读未来提纲，但不能混入叙事当下真值。
- 初始试验注入量可调 2–4k tokens（并非硬性新限制或已实测最优值），按需要与目标模型窗口调整。后续回合只在状态变化、章节切换或确实相关时提供必要信息，按 ID/行范围让模型主动读取原文；不要每句话重新塞全部记忆。检索显示来源、修订及角色可见性；需要的复杂条件由数据所有权和作者意图表达，避免硬编码 provider 白名单。

## 5. 风险、验收及取舍

研究阶段未运行 Android/长篇生成实测；以下皆为未来专项验收建议，不构成已通过或构建授权。

| 目标 | 应验证的真实行为 |
| --- | --- |
| 基线与性能 | 对同机现有 Markdown 扫描与 FTS 新入口，在 1 万条/百万字中文语料测冷/热查询 p50/p95、是否符合现有 500ms 可选发送预算、CPU/内存、APK 实际增量、索引磁盘量和电量；同时测 Recall@K、错误入选率和真实注入 token，不只看条数。比较 FTS 归一化/别名方案，向量仅在显著收益后试验。 |
| 中文长篇一致性 | 100 章测试例：第 3 章灰衣人埋下线索，第 70 章确认其两字姓名，第 90 章必须回收钥匙；在第 80 章倒叙不能泄露未来死亡、未来身份或 POV 尚未知的信息。人物同名、移居、受伤恢复及物品转手皆有时间状态；章内/跨卷别名不能误判。 |
| 修订与冲突 | 修改第 5 章旧事实后，索引旧片段立即失效或明确标为历史；相关后续冲突标注且允许作者回看。两个 Agent 基于不同 baseRevision 修改同一事实时不能覆盖未确认的新稿，即使回执顺序反转。用户明确撤销/删除后不得从失效缓存再次注入。 |
| 数据与故障 | profile、默认与 Dot namespace、作品/分支、项目路径与远端隔离；不同书有同名人物也不混。首次迁移、并行写/删、断电/Bridge 重启、WAL 恢复与索引重建均不能丢 Markdown/原稿、重放已提交写入或制造重复事实；备份还原、离线证据定位、原文移位及内容 hash 变化均验收。 |
| 用户体验与费用 | 页面用同一 owner 已确认快照，保留动画优先和正常状态，不新增刷新跳动或启动探测。旧独立远端、官方云会话、普通聊天/Team/Dot 的原权限与发送语义不回归。默认全程不额外启动或购买模型；缺少 embedding 部件时关键词和原文读取仍可用。 |

**实施先后建议：**先评估现有存储热路径与 FTS5 的实际收益；若阶段一成立再实现最小的作品作用域、已确认章节事务和事实版本。随后有用户实际需要才补关系/伏笔界面、同义向量检索与长篇一致性评估。研究文档是后续开发输入，不是需要立即迁移的强制标准。
