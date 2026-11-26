# 基础控件 V1

设计基准：Agclio 现有主题令牌、高对比度主操作和分组设置语言。公共组件位于 core-designsystem，业务层提供内容、状态、校验与回调。

| 场景 | 公共入口 |
| --- | --- |
| 确认、危险操作、短表单 | DsConfirmDialog |
| 普通、数字、多行输入 | DsTextField（原生 keyboardOptions 与校验） |
| 搜索 | DsSearchField |
| 密码与密钥 | DsPasswordField |
| 开关、复选、单选、数值调节 | DsSwitch / DsCheckbox / DsRadioButton / DsSlider |

确认弹窗使用 sheet 圆角令牌、主题表面、左右等宽胶囊按钮，取消使用柔和表面色，确认使用黑白高对比度，危险确认使用 error/onError。原生 Dialog 处理窗口、返回、外部点击与键盘；保持平台过渡，暂不叠加第二套动效。确认是否允许及提交由业务层控制。

输入框使用 md 圆角、外置短标签、原生焦点与错误状态；搜索是胶囊形变体；密钥默认隐藏，显示状态只在当前 UI 内保留。数字输入通过键盘类型配置，不将格式校验塞入基础组件。

开关、复选框、单选框和滑块复用 Compose Material3 原生控件的手势、反馈与无障碍语义，选中状态使用当前主题 primary。具体滑块与开关几何形态以真机原生实现为准，避免另造交互引擎。单选行使用 selectableGroup，完整行可点击时控件可传 null 避免重复处理。

FoundationControlsPreview 提供浅色与深色交互样例；使用 Android Studio Interactive Mode。待验收：大字体、窄屏与横屏、键盘遮挡、错误与禁用态、长文本按钮、密码显隐、TalkBack、滑块拖动、主题色与减少动态效果。本阶段不迁移任何业务页面，构建和真机回归由既有构建流程完成。
