# APP SQLite 后续迁移规划

本文件记录分阶段实施顺序，不把尚未通过验收的设计当成现有能力；数据库归属及共同规则以 [架构](../ARCHITECTURE.md#app-持久化与-sqlite-管理原则) 为准。

| 阶段 | 数据 | 事务/所有权 | 关键验收 |
|---|---|---|---|
| 1 | 历史目录、消息镜像、用量、Dot/Team、发送回执、附件引用、素材视觉记忆、安装部署 | 既有 profile / 宿主 / 业务域；原生 CLI 与实体文件不动 | 首次迁移、重启、隔离、故障恢复、显式清理与旧数据不复活 |
| 2A | 普通开发对话离线发送 | Android noBackup 现有目录；metadata 与唯一冻结 body 分行；claim/ack CAS | 重启、丢 ack、并发 claim、未知不重发、附件租约、冷目录存在检查、容量 |
| 2B | 记忆后台任务与回执 | 宿主库；任务 ID、终态/状态同事务，interval 为原 SessionKey + namespace，去重保留最近128条 | 原生完成凭证、旧 epoch、崩溃中断、显式记忆冲突、跨 profile / room |
| 2C | 记忆任务调度 | 原事件和期限唤醒；不新增周期扫描，不用合成 Idle 认定完成 | 已 Idle 后晚到真实回复、启动恢复、原生拒绝与超时，未知不重复调用 |
| 3 | Runtime SessionSnapshot | 独立完成增量消息行、原生 ID、版本与耐久回执；冷读轻量头数据 | replay、epoch、revision、原生恢复、streaming、搜索及 workspace claims；与历史镜像去重复 |
| 4 | 视频项目版本/导出回执及小说事件索引 | 按原 project/root 归属保存；单工程版本树/事件账本可重放，原始媒体、小说正文不入库 | undo/redo、CAS、rollback、导出/预览同源、小说顺序及审计 |

## 重要限制

- 普通离线 outbox 仅由 Android 写入，数据库损坏不得视为队列为空；状态/回执变化不重写大型冻结 body。原生 fingerprint 仍按原冻结输入、附件、参数和发送模式计算，不能假定所有 base64 附件均有物理文件或擅自重新生成指纹。
- 记忆任务必须以真实 native reply/turn/epoch/generation 为依据。未确认、Dispatching 中断及 Unknown 保留原不重复执行语义；不得持有 SQL 事务跨越记忆文件写入或模型 RPC。先单独验证存储，再用实测事件覆盖取消现有扫描。
- 运行会话不采用整张 JSON 换 BLOB 的伪优化。事件环仍在内存；元数据只记录实际变化，消息按实际 dirty ID 更新，terminal 原子封存 streaming，durable revision 仅在提交后发布。原生断点及镜像不能互相覆盖。
  1. 先收口现有 JSON 后端、冷启动 header、raw completion、跨 profile workspace claims 及引用搜索接口，不改变恢复语义。
  2. 独立 per-profile SQL schema：session header/revision/raw epoch、状态分块、message ordinal、block ordinal、tool ordinal；完整保留未知原生字段，不能因重复 ID 丢行。
  3. reducer 按实际变化标脏，原有 4KiB/2s checkpoint 仅提交脏行；native receipts 与 revision 同事务，提交失败保留 dirty，stale checkpoint 不复活已删会话。
  4. 原生会话的可见历史投影改成 lightweight 引用与必要 sanitized override，避免正文重复；孤立/独立产品历史继续 materialized。公开消息才可跨模型引用，隐藏工具、expanded prompt、私有字段不可进入共享上下文。
- 安装包/缓存和实体文件、原生 CLI、低频设置、Keystore、日志及执行器热状态不强迁。其他低频目录只有实际写放大或检索收益才继续迁移。
- 每阶段单独编译、直接运行回归并检查真机；不同时运行多个重编译，不把编译通过等同设备可用或性能提升。

## 性能验证与后续收口

- 已收口的目录更新使用主键 point query，history identity 使用两个实际命中索引的查询；附件普通 mutation 只返回确认，GC 才读取完整引用。2000 行合成 SQLite 指令计数验证从全量目录读取 16026→42、旧 OR 历史查找 14029→30；这不是 Android 耗时倍数。
- 下一步先缩短每次操作打开连接的数量、记录 transaction/open/close/commit 开销，使用 [SQLite 查询计划](https://sqlite.org/eqp.html) 验证实际索引。WAL 页面可复用，保留明确的 FULL 持久语义；不无意义反复 VACUUM 或盲加连接池。[SQLite WAL](https://sqlite.org/wal.html)。
- 目录/Catalog、历史、Team、DOT 仍可能在内存中全量编码；下一步只提交真实 dirty 行，保持原生 receipt、writer 序号及终态一致。参考 [T3 Code #57494](https://github.com/pingdotgg/t3code/pull/57494) 的独立更新时间列、[重复写入问题](https://github.com/pingdotgg/t3code/issues/63054)；不要用每条流式事件的全快照写入替代旧 JSON。
- 冷启动性能采用实际瀑布计时：发送→bridge receipt/context→CLI spawn/init/load→native dispatch→首可见文本→Rust revision→客户端首帧，区分本地开销与原生/API等待。真实设备按同模型/同设置、冷热和长短历史记录 P50/P95；不保存正文，不增加后台计时轮询。可参考 [Verre 的原始测量方法](https://github.com/EveningStudy/verre/blob/24099b2ae45948be0b120fb033d72e63e8d4ba44/docs/native/performance.md)。
- 迁移后的旧 JSON 仅恢复备份，后续版本逐模块确认覆盖后回收；用户明确删除时按 owner 精确清除已迁移的旧副本。独立活跃的统计周期记录、群公告目录等不是废代码，另评估是否有足够收益。
