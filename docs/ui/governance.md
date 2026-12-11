# 公共组件管理与验收

[UI 标准索引](../ui-design-system-v1.md) · [模块职责](../ARCHITECTURE.md#ui-管理)

## 公共组件管理与预览

改公共行为去组件或令牌；业务只传内容、真实状态和回调。测量、绘制共用规格。查入口用 `python3 scripts/check_ui_design_system.py --catalog`，预览复用现有实现。

## 适用边界

按[场景管理](../ui-design-system-v1.md#场景管理)选规范。Navigation 3 和路由归 `core-navigation`，不进通用视觉层。

## 公共组件治理与验收范围

提交前执行 `python3 scripts/check_ui_design_system.py --base <基线提交>`。必要平台例外在调用处写 `// ui-native: 具体原因`。编译、构建及人工验收分工见[开发规范](../CONTRIBUTING.md)。
