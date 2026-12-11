# 表面与材质

[返回 UI 标准索引](../ui-design-system-v1.md)

## 表面角色

公共材质由 `DsMaterial.kt`、`ThemeManager.kt`、`dsGroupedCanvasColor`、`dsGroupedCardColor`、`dsEdgeMaterial` 管理。

| 角色 | 适用场景 |
| --- | --- |
| Canvas | 页面画布 |
| Card | 静态实色卡片 |
| Inset | 卡内嵌块，静态实色 |
| Floating | 悬浮胶囊、浮层、顶底边缘 |

仅 Floating 层使用毛玻璃、透明度与模糊；Card、Inset 不因材质设置变化而改变实色表面。

## 统一界面材质

ThemeManager 持久化标准/磨砂玻璃、模糊半径 0–32dp（0 关闭采样）、卡片透明度 0–60%（0 不透明）。DsCard、DsGroupedCard、DsSettingsGroup、DsFloatingPopover 按自身表面角色消费统一材质；DsMaterialHost/dsMaterialSource 提供背景源，DsMaterialBackdrop 使用 Haze 2.1，不自采样或重复采样。无有效来源或关闭磨砂时使用可读实体表面；前景和交互不随透明度淡化，半透明卡片不绘制实体阴影。

**独立胶囊与分离区域材质。** 独立胶囊、圆形快捷按钮、分离的顶部导航、底部操作区和悬浮区域按各自轮廓裁剪和交互，由页面宿主独立放置，统一处理正文避让、安全区域与 IME；普通布局保留合理占位。相邻控件共享有效背景源，顶部滚动遮罩沿内容方向自然模糊渐隐，不覆盖独立按钮前景或合成整块实色底板；滚动、键盘和页面过渡保持层级连续。

普通表单、连续内容卡、选中块及专业渲染保留原有布局，不因形状相似改为浮动胶囊。终端操作界面及 IDE 深色编辑器的标签、侧栏使用局部深色主题；终端设置跟随全局主题，终端浮层保留深色实体表面。大型底部面板使用 DsBottomSheet 的实体阅读表面；正文、终端及编辑器不直接施加模糊。验收 Haze、窗口切换与渲染负载。
