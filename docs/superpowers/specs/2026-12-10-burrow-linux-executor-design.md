# Burrow Linux 执行器

- Burrow 供 ARM64 独立 Linux 显式试用，不替代 Crest / PRoot 或进入自动选用。
- 复用现有 rootfs、目录映射、PTY 和 Rust 进程监管。遇不兼容的硬链接格式须明确阻止或经确认转换，不静默回退或改写持久数据。
- 上游锁与构建入口见 [原生组件锁](../../../native/native-executors-lock.json) 和 [构建说明](../../build-zh-cn.md)。已知限制、隔离测试和真机待验项统一看 [验收记录](../../burrow-linux-executor-acceptance.md)。

[原设计记录](https://github.com/soda101401-coder/Agclio/blob/bddb9894fa5619d5d3d1c51f977b6329e0f7243b/docs/superpowers/specs/2026-12-10-burrow-linux-executor-design.md)
