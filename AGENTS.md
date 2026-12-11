# Agclio 开发规则

## 硬性规则

- 唯一开发仓库：`soda101401-coder/Agclio`；所有开发成果直接提交并推送至 `main`。
- 开始前同步主线、核对现有改动；提交采用正常快进方式，不创建任务分支，不覆盖他人成果。常规 Git 操作无需重复确认。
- 修改前必读对应规范并检查现有实现，优先复用，解决根因，保留已确认功能与用户数据，清理失效和重复实现。
- 变更按职责归入对应模块；UI、架构、构建和签名必须遵循各自专项规范，同步维护受影响的文档。
- 按改动范围验证，如实区分静态检查、编译和真机验收；完成后提交推送。未经专项授权，不重置、强推、删除未整合分支、启动云端构建、APK 打包或正式发布。
- 保持正式应用 ID、签名证书和升级兼容性；密钥与凭据不得进入仓库。

## 专项规范

按任务读取对应文档，无需重复加载无关规范。

| 任务 | 规范 |
| --- | --- |
| 系统架构、模块、运行环境、Agent / CLI、数据 | [ARCHITECTURE.md](docs/ARCHITECTURE.md) |
| UI、公共组件、交互、动效、文案 | [UI Design System V1](docs/ui-design-system-v1.md) |
| 开发环境、提交、编译与验证 | [CONTRIBUTING.md](docs/CONTRIBUTING.md) |
| 构建、原生组件与发布流程 | [build-zh-cn.md](docs/build-zh-cn.md) |
| 应用签名 | [SIGNING.md](docs/SIGNING.md) |
| 用户可见功能 | [用户文档](user_docs/README.md) |
