# 顶栏、列表与图标 V1

设计沿用已确认的设置分组、主题表面与黑白操作色。组件集中在 core-designsystem，交互动效集中在 AppMotion。

| 场景 | 标准 |
| --- | --- |
| 二级、工具、编辑、多选页面顶栏 | DsTopBar（左对齐标题、48dp 返回触控、右侧操作插槽） |
| 滚动联动 | DsTopBar 的 scrolled 参数；调用方由既有滚动状态驱动，背景平滑变化 |
| 设置导航与控件分组 | DsSettingsGroup + DsSettingsRow（保留第一批标准） |
| 文件、历史对话、工作区、智能体对象列表 | DsObjectRow，结合 DsSettingsGroup 或具稳定 key 的 LazyColumn 分组 |
| 文件树、紧凑条目 | DsCompactRow（48dp 触控下限，可由宿主增加缩进） |
| 多选操作 | DsObjectRow selectionMode + DsSelectionToolbar；宿主持有 ID 集合和操作回调 |
| 通用操作图标 | DsIconKind / DsIcon，复用现有 Material Outlined 资源 |
| 对象菜单 | DsAnchoredPopup / DsActionItem |

列表选中背景使用主题柔和表面；多选行整体可点击并具复选语义，右侧菜单切换为复选框。长按复用原生 combinedClickable 反馈，宿主决定打开菜单或进入多选。图标统一为语义映射，保留 Agent 品牌图标及文件类型识别色的内容插槽。顶栏与正文同属导航页面，预测返回由导航层管理；安全区域和固定顶栏由页面宿主统一提供，不重复施加 inset。

多选栏由 AppMotion 控制升起/收起；列表宿主使用稳定 key 和 dsObjectItemMotion 控制插入、删除淡出与位置变化回弹。拖拽排序的业务手势与持久化顺序在迁移具体列表时接入，不新增通用拖拽引擎；高度收缩与原生长按触感须实机核验。多选操作栏适合少量快捷操作，更多操作应进入锚点菜单。

ListControlsPreview 提供浅色、深色、滚动、搜索、长按、多选、菜单及模拟删除。图标使用现有 outlined 资源而非引入新图标库。验收：窄屏/大字体、RTL、TalkBack、长按/点击冲突、稳定 key、减少动效、选择栏与键盘/系统导航栏避让、列表滚动背景。此提交只新增或扩展公共标准，不迁移业务页面。
