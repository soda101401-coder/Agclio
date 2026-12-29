# 本机组队

- 在新建原生聊天的既有「运行方式」选择本机组队。父聊状态行跳现有子会话审批；取消只先显示请求状态，原生确认后才显示完成取消。
- Rust 自有回环 Host 暴露团队 MCP；模型只获得当前会话凭据。注册、撤销和响应 API 保留 App 桥认证。Kotlin 复用已有 WebSocket，收到团队事件后交同一 TeamOrchestrator，不启第二个 Node 或 Android MCP 服务。
- Codex 父会话可派给 AGY ACP，或通过资格检查的 OpenCode 内置 ACP。共用父工作区和运行环境；审批不绕开。不启用独立工作树、提示词只读或普通 OpenCode HTTP 后端。
- 派工按父会话和请求去重；终态只回原父会话一次，Codex 用原生队列。原生回合状态观察到完成、失败、取消等实际结果后立即入同一持久邮箱，落盘确认后才发布送达意图；阻塞/待回答等关键通知不等待合并窗口，仅低优先状态采用 2 秒安静 / 最长 10 秒批处理。邮箱满时按原回合保留结果，不覆盖下一轮。Host 停止或换代不重派。无实际权限时不接受单靠提示词的只读或另开 worktree。
- 已完成的普通 Codex 子会话仅在同一活跃 Team root、同一已确认原生运行代次与账号观察下接受显式后续派工。保留原作用域句柄而不延长进程寿命，原生 `thread/read` 回读已存在会话、原订阅仍在且 idle 后走既有原生队列；只在真实接单后开始下一轮，未知不重发，原终态和既有历史不改。其他未经证实的原生释放/换代路径不强行复用。
- 正常链路、拒绝、取消和退出仍需真机验收。正式出包遵循 [构建 Agclio](build-zh-cn.md)。

OpenCode 需先手动启用内置 ACP，使用「询问」权限档，并在同一项目、同一运行环境成功完成一轮普通 OpenCode ACP。只有仍连接、原生模型已确认的会话作为资格证据；派工另建会话，通过实际模型核对才发送，不更改 OpenCode 的全局或仓库权限规则。客户端不加全自动覆盖；CLI 发出的审批仍在子会话由用户处理。OpenCode 取消时若没有原生停止回执，就显示待核对，不将本地关连接当成确认停止。暂不接 OpenCode 原生内嵌子会话。

The parent chat keeps the original child link. If the host connection or binding is lost, it shows the last confirmed phase and its time as unconfirmed, not a confirmed remote failure. A later explicit child completion can update the display without waking the retired parent. The app keeps a bounded private journal of task/attempt IDs, provider phase and result queue evidence (not prompts, summaries, approval decisions or tokens). After restart, the same local profile, runtime, workspace and parent chat can see the previous receipt. It is read-only: the app does not re-dispatch, re-send results, reattach to an unknown process or retry a stop. A result queued in the parent is not evidence the parent resumed or read it.

## 群聊执行展示

- Codex、AGY、Claude、DSH 和 OpenCode 的干活回合复用原生 turn 观察：同一份会话快照同时投射工具、待处理请求和原生终态；没有展示回调时不额外观察。断流不重发原生消息，各协议保留自己的原生回执、状态和断流语义。
- 待处理请求只能由仍有效的当前成员、原生实例与会话代次响应；用户点选后仍向原生复核。终态快照先投射工具记录，再结束该成员回合。Claude 的原生回执可能先于同一事件的工具投射，结束时仍补读原会话。ACP 保留其原生 stopReason 观察。

## 手动审阅工作树

Git 工作台可从用户确认时看到的完整提交新建 detached 审阅工作树。限定本机共享项目，保留原工作区和分支，不自动分配给 Agent。绑定核对 Linux 代次、Git common directory 和实际 checkout。只读预览按固定基准比较，未跟踪文件只列路径，不读内容；不是可应用补丁，不自动提交、推送或删除。创建时跳过 Git 外部检出过滤器与 hooks，不主动联网；含 LFS 等过滤内容可显示原始指针而非还原结果。没有准确状态回执时先刷新核对，不重复建树。
