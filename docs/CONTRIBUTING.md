# 参与开发

本文件说明开发与提交规范；全局规则以 [AGENTS.md](../AGENTS.md) 为准。

## 1. 环境要求

开发人员无需配置编译构建工具链。

获取仓库：

```sh
git clone https://github.com/soda101401-coder/Agclio.git
cd Agclio
```

## 2. 提交规范

提交信息使用 `<类型>(<范围>): <说明>`，类型取以下集合（与现有历史一致）：

| 类型 | 用途 |
|---|---|
| `feat` | 新功能 |
| `fix` | 缺陷修复 |
| `refactor` | 不改变行为的重构 |
| `perf` | 性能优化 |
| `ui` | 交互与视觉调整 |
| `polish` | 细节打磨 |
| `docs` | 文档 |
| `chore` | 构建、依赖、杂项 |
| `style` | 格式调整 |

- 范围写模块或功能域，例如 `feat(dsh):`、`fix(linux):`、`polish(ui,live-update):`。
- 一个提交只做一件事；说明用中文或英文均可，正文写清验证结果。
- 提交前核对 `git status`，不要把临时脚本、构建产物、签名材料带入。

## 3. 静态检查

开发人员按改动范围执行静态检查，核对差异和文档；不执行编译、构建或发布。编译验证由专责人员按 [构建与验证规范](build-zh-cn.md#编译与验证矩阵) 执行。

- 公共功能按 CLI 原生声明和实际回读的能力提供，协议和运行环境的差异由适配层处理。
- 同一个操作由同一个入口执行，界面刷新、重绘或重新打开时只读取当前状态。
- 在每个受影响的 Agent 上验证同样的操作：点一次就执行一次，只打开菜单就只读取选项。

## 4. 版本与发布

版本、构建和发布流程见 [build-zh-cn.md](build-zh-cn.md)，签名规则见 [SIGNING.md](SIGNING.md)。

## 5. 文档约定

- 结构、模块或链路变化时同步更新 [ARCHITECTURE.md](ARCHITECTURE.md)。
- 用户可见行为变化时同步更新 `user_docs/` 对应章节。
- UI 迁移遵循 [ui-design-system-v1.md](ui-design-system-v1.md)。
