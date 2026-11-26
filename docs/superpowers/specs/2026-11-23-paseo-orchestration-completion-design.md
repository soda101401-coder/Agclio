# Paseo 主机、编排与启动绑定补齐设计

## 意图

解决当前 AntiGem Paseo 只能完成基础连接和单 Agent 执行、无法稳定使用多 Agent 团队的问题。设置页升级为真正的 Paseo Host/能力配置入口，并让 Android 客户端使用官方 Paseo 编排协议，而不是继续维护一个缩减版团队协议。

## 目标

- 设置页支持 Host 列表、添加、编辑、删除、连接和诊断；保留自动发现与手动 Daemon 连接。
- 同步官方工作区、Provider、模型、Agent Profile、Profile notes、mode/features 与 Daemon capabilities。
- 支持官方团队闭环：创建工作区/worktree、创建 Agent、指定 provider/model/profile、发送后续提示、查看状态/活动、权限审批、停止、恢复、归档、detach/kill（协议支持时）。
- 支持 Agent 主动使用 Paseo tools 的配置诊断，并明确提示 Daemon 未注入时的限制。
- 增加“随 AntiGem 启动 Paseo”策略。默认仍为自动发现/按需连接；只有用户明确打开托管启动时才启动官方 Daemon，并记录实例身份，不接管用户已有进程。
- 不影响 AGY、Codex、Claude Code、OpenCode、Termux、Bridge、Jarvis、发布机制或旧版独立团队 UI。

## 非目标与约束

- 不把官方 Paseo app 签进 AntiGem；本轮只复用官方运行时/Daemon 和协议。
- 不静默修改用户既有 Paseo 配置，不静默降级认证，不用硬编码 claude。
- 不在连接测试中创建任务；真实执行验证必须由用户主动触发。
- 不构建 APK；仅做静态检查、协议/单元测试和提交推送。

## 方案

1. 增量扩展现有 Kotlin 协议适配器（采用）：按官方消息/工具语义补齐 Host、workspace、agent orchestration 和 capability 映射，复用现有时间线与 Compose 设置入口。
2. 嵌入官方 Paseo TypeScript client/server：协议覆盖更完整，但会引入新的 Android runtime/打包边界，违反本轮不重构运行环境的约束。
3. 继续扩展当前自定义缩减协议：改动表面较小，但会继续与官方能力漂移，不能解决团队不可用，排除。

## 生命周期决定

AntiGem 启动时先启动自己的 Bridge；若 Paseo 设置为“随 AntiGem 启动”，再通过官方 runner 启动 Paseo Daemon。启动前必须发现并复用匹配的现有实例；仅在本次由 AntiGem 成功启动且 PID/home/lock 仍匹配时记录 ownership。用户手动停止的实例不得被后台重启，AntiGem 退出默认不停止 Paseo。

## 验收重点

- 远程/本机 Host 可以独立保存和切换，手动 Host 不依赖 `.verified-install`。
- Provider/model/profile 选择真实出现在 Agent 创建请求中，Profile 的 mode/features 不丢失。
- Agent 能创建子 Agent、向子 Agent 发后续提示、读取活动/结果，并在树上停止和恢复。
- 工作区为空、Provider 不可用、工具未注入、认证失败、协议不兼容分别诊断。
- 随 AntiGem 启动只启动自己拥有的 Paseo 实例，不覆盖用户 Daemon。
