# 本机组队

- 在新建原生聊天的既有「运行方式」选择本机组队。父聊状态行跳现有子会话审批；取消只先显示请求状态，原生确认后才显示完成取消。
- Rust 自有回环 Host 暴露团队 MCP；模型只获得当前会话凭据。注册、撤销和响应 API 保留 App 桥认证。Kotlin 复用已有 WebSocket，收到团队事件后交同一 TeamOrchestrator，不启第二个 Node 或 Android MCP 服务。
- 首条实接 Codex 父会话 → AGY ACP 子会话；同一父工作区及执行器，审批不绕开。各 Agent 只适配原生能力，尚无已验能力的不显示可用。
- 派工按父会话和请求去重；终态只回原父会话一次，Codex 用原生队列。Host 停止或换代不重派。无实际权限时不接受单靠提示词的只读或另开 worktree。
- 正常链路、拒绝、取消和退出仍需真机验收。正式出包遵循 [构建 Agclio](build-zh-cn.md)。

The parent chat keeps the original child link. If the host connection or binding is lost, it shows the last confirmed phase and its time as unconfirmed, not a confirmed remote failure. A later explicit child completion can update the display without waking the retired parent. The app keeps a bounded private journal of task/attempt IDs, provider phase and result queue evidence (not prompts, summaries, approval decisions or tokens). After restart, the same local profile, runtime, workspace and parent chat can see the previous receipt. It is read-only: the app does not re-dispatch, re-send results, reattach to an unknown process or retry a stop. A result queued in the parent is not evidence the parent resumed or read it.
