# 图标规范

[返回 UI 标准索引](../ui-design-system-v1.md)

## Agclio Icon System V2

- 自有图标统一引用 [DsIcon.kt / DsIconKind / DsRoundedIcons](../../core-designsystem/src/main/kotlin/ai/antigem/ui/designsystem/DsIcon.kt)，矢量路径以源码为唯一来源。标准画布 24×24，线宽 1.9，圆端圆角、空心轮廓；更多菜单为三个 r=1.65 实心圆点。设置为八齿对称轮廓与同心圆，MCP 为插接结构；扩展图标采用均匀模块间距。
- 功能图标浅色 #111111、深色 #F7F7F7；实色按钮按配对前景取色，保留状态、危险、禁用、选中及文件类型语义。普通图标不附加底色或阴影。
- 品牌使用 BrandMarks / BrandLogo，尺寸由 BrandLogoSizes 管理；Agent、模型、Provider 彩色 SVG 不受选中 tint 覆盖，单色资源适配背景。Linux 使用 LinuxDistroBrandLogo / Simple Icons，不加独立底板。

| 场景 | 功能图标 | 品牌图标 |
| --- | --- | --- |
| 紧凑胶囊 | 按公共组件 | 16dp |
| 标题 | 按公共组件 | 18dp |
| 浮层 / 菜单 | 20dp | 20dp |
| 设置行 | 23dp | 23dp |
| 工具栏 | 22–24dp | — |
| 消息操作 / 文件树 | 18–20dp | — |
| 文件列表 | 28–29dp | — |
| 详情 | 按公共组件 | 32dp |

## 语义与特殊几何

- 折叠/展开用 Right 旋转 90°（M03），独立方向箭头同族并保留 RTL 镜像；导航 ArrowUp/ArrowDown 与折叠 Up/Down 分开。ArrowUp/Send、Menu/List、Connection/Hub 共用矢量。
- 通用文件夹使用 30×28、2.0 线宽；仅文件管理列表/网格使用双层雾蓝专用图形。文件、打开、全屏、下载、上传、复制、编辑等直接引用公共定稿；上传/下载共用托盘，全屏/退出全屏保持同族。Android 通知 XML 保持同一几何，允许专用尺寸、定位和线宽。
- Attachment 为绕中心旋转 42° 的同心弧，间距 4；WrapText 以 24×24 居中，不拉伸原 24×25 预览；AutoFix 棒身与头部分离，线宽 1.9；RouteSwitch 交叉处留断口；DragHandle 为两列三行实心圆（r=1.65）。
- ExecutionFailed 使用圆角断环 ×、error 色、无底色；Warning 表达风险警告。暂停为双实心圆角矩形，快进/快退水平镜像；播放速度无多余刻度、底线或圆点；前进/后退 10 秒外框镜像、数字正向（数字线宽 1.1）；Headset 耳罩线宽 3.8。
- SidebarCollapsed/Expanded 共用外框，以内侧圆杆宽度表达实际状态，AppMotion 平滑过渡，减少动效时即时切换；右侧镜像，无障碍名称表达下一动作。
- MCP (Mcp)、普通网络节点 (Hub)、运行环境 (Runtime)、物理服务器 (Server)、设置、模型、Skills、记忆、上下文与历史按语义区分。Reasoning 使用脑电路，自动模式复用 Bolt，指南复用 Skills，环境修复复用 AutoFix。

Lucide 补充矢量沿用公共轮廓与线宽，不引入运行时图标库；[许可证](../licenses/lucide.txt)。直接 Material 图标按真实语义替换，保留专业文件类型、第三方标识和专用状态。公共矢量按需初始化，核对 18/20/24dp 显示、RTL、对比度、无障碍及触控区域。
