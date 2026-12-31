# 图标规范

[UI 标准索引](../ui-design-system-v1.md)

## Agclio Icon System V2

自有图标用 [`DsIconKind` / `DsRoundedIcons`](../../core-designsystem/src/main/kotlin/com/agclio/ui/designsystem/DsIcon.kt)，几何和尺寸以实现为准。

- **前导矢量图标着色**：`DsIcon`、`DsSettingsRow` 与 `SettingsRow` 默认将前导矢量图标着色对齐 `MaterialTheme.colorScheme.onSurface`（与主行文字同色），危险项用 `AppColors.danger`，禁用态叠 `AgclioDesign.alpha.disabled`，品牌色项仅在 `useBrandTint = true` 时保留品牌色。
- **可选填充色块前导图标**：常态下普通图标无独立底色或阴影；当用户开启 `ThemeManager.filledPrefixIcons` 时，`SettingsRow` 前导图标按 `SettingsGlyphTone`（`CONNECTION` / `DATA` / `SETTINGS` / `SYSTEM` / `NEUTRAL`，由 `deriveSettingsGlyphPalette` 保障对比度 `≥4.5:1`）渲染在 `30dp`、`9dp` 圆角语义底块内，同时组内分割线左缩进自动扩至 `60dp`。
- **品牌注册表与 ACP 图标**：品牌标识统一经 `BrandMarks` / `BrandLogo`（`AgentBrandLogo`、`ModelBrandLogo`、`ProviderBrandLogo`、`LinuxDistroBrandLogo` 与 `BrandLogoTone`：`BrandColor` / `AdaptiveMonochrome`）渲染，未知品牌返回 `null` 仅显纯文本，彩色品牌不覆盖 tint，Linux 发行版不另加底板。`AcpAgentIcon` 采用「本地彩色 `BrandMarks` → 远程 ACP Registry 单色 SVG + 品牌强调色 → 本地单色 `BrandMarks` → 中性 `DsRoundedIcons.Agent`」四级回退（默认 `36dp` 轻染底块，支持 `showContainer = false`）。

## 语义与特殊几何

- 折叠用旋转的 `Right`，导航与折叠箭头不混用；方向适配 RTL。侧栏共用外框，读屏名称表达下一动作。
- 仅文件管理列表和网格用双层雾蓝文件夹（`DsFolderIcon`）。失败用 `ExecutionFailed`，风险用 `Warning`。MCP、网络节点、运行环境和物理服务器各用对应图标。
- 聊天执行与思考明细行采用 `16dp` 动作语义图标：思考用 `Reasoning`，改代码用 `Edit`，命令用 `Terminal`，读文件用 `File`，列目录用 `FolderOpen`，代码搜索用 `Search`，联网/网页用 `Globe` / `Link`，生图用 `Image`，MCP 用 `Mcp`，计算用 `Code`，系统通知用 `Notifications`，兜底工具用 `Wrench`；运行中与成功态保留动作图标并以语义色区分结果，仅失败/终止/取消/等待态切换为 `ExecutionFailed` / `Stop` / `Close` / `Clock`。
- Markdown 正文中由状态 Emoji 转换的行内矢量图标使用 `1em` 方形占位，随该处字号缩放，并与所在行居中对齐。复制和读屏保留原字符。
- 指南用 Skills，环境修复用 AutoFix，自动模式用 Bolt。上传/下载、全屏/退出全屏及快进/快退保持同族。
- 系统通知可用同几何的专用 XML，品牌及专业状态保留专用矢量。补充 Lucide 沿用[许可](../licenses/lucide.txt)，不引入运行时图标库。
