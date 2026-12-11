# 图标规范

[UI 标准索引](../ui-design-system-v1.md)

## Agclio Icon System V2

自有图标用 [`DsIconKind` / `DsRoundedIcons`](../../core-designsystem/src/main/kotlin/ai/antigem/ui/designsystem/DsIcon.kt)，几何和尺寸以实现为准。普通图标无独立底色或阴影，状态和危险使用语义色。品牌用 `BrandLogo` / `BrandLogoSizes`，彩色品牌不覆盖 tint；Linux 发行版不另加底板。

## 语义与特殊几何

- 折叠用旋转的 `Right`，导航与折叠箭头不混用；方向适配 RTL。侧栏共用外框，读屏名称表达下一动作。
- 仅文件管理列表和网格用双层雾蓝文件夹。失败用 `ExecutionFailed`，风险用 `Warning`。MCP、网络节点、运行环境和物理服务器各用对应图标。
- 指南用 Skills，环境修复用 AutoFix，自动模式用 Bolt。上传/下载、全屏/退出全屏及快进/快退保持同族。
- 系统通知可用同几何的专用 XML，品牌及专业状态保留专用矢量。补充 Lucide 沿用[许可](../licenses/lucide.txt)，不引入运行时图标库。
