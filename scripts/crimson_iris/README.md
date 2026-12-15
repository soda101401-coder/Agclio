# Crimson Iris · 桌宠动画

每个状态有 6 张不同的关键帧，顺序从左到右。所有状态的座位和鞋底对齐。每个包独立使用，以包内 `manifest.json` 的 `states` 数组为准，所有路径都相对于该文件。

| 状态 | 等速循环 | 建议用法 |
| --- | --- | --- |
| `idle` | 8 fps · 750 ms | 用 `ticks` 复用 6 帧，每 3 秒眨一次眼 |
| `thinking` | 8 fps · 750 ms | 托腮、抬头，轨道黑点持续转动 |
| `working` | 10 fps · 600 ms | 左右手交替敲击，多次工具调用之间连续播放 |
| `error` | 10 fps · 600 ms | 眼瞳和线团抖动，建议两圈后停在第 0 帧，保留错误提示 |
| `done` | 8 fps · 750 ms | 比耶一次，任务仍已完成时可停在第 1 帧 |
| `surprised` | 10 fps · 600 ms | 点击后播放一次，结束时回到当前真实任务状态 |

文件均可无限循环。表内的停止与回切属于宿主策略。点击是短暂反馈，不能覆盖执行中的错误或完成事件。

## 文件

- `sprites/*_sheet.png` 是透明 RGBA 横图。原版每格 512 × 512，整图 3072 × 512。轻量版每格 256 × 256，整图 1536 × 256。
- `webp/*.webp` 为等速、无损、透明、无限循环的 Animated WebP。与横图的对应帧具有相同的可见像素和 Alpha。等速待机每 750 ms 眨眼，Compose 使用 `ticks` 可获得自然节奏。
- `extras/idle_natural.webp` 按相同的 24 个时钟节拍复用待机画面，3 秒一圈，适合原生预览或直接替代等速待机 WebP。
- 原版另含 `white/` 纯白底校样、`preview.gif` 和可离线使用的 `preview.html`。页面演示轻量图，支持慢放、逐帧和深色背景。模拟输入栏里的 68 CSS 像素仅用于比例参考。

## Android 接入

68 dp 优先用轻量版。将指定尺寸的一套 `manifest.json` 与 `sprites/` 放到同一个 assets 子目录。选用原生动画方案时可改为只带 `webp/` 和清单。校样、预览和双份尺寸无需打进 APK。

**定位**　坐标从左上角起算，已按单帧宽高归一化。通用底部锚点 `anchor = [0.5, 0.92]`。输入栏上沿用 `seatAnchor = [0.5, 0.80078125]`，对应 512 图的 (256, 410) 和 256 图的 (128, 205)。绘制左上角为 `(中心 x − 0.5 × 边长, 栏顶 y − 0.80078125 × 边长)`。这样双腿会自然垂到栏前。不要给单帧各自裁掉透明边距。

**播放**　在后台解码一次，缓存整张横图，调用 `ImageBitmap.prepareToDraw()`，进入绘制阶段后只切换源矩形。按 ARGB_8888 估算，6 张横图的像素占用为轻量版 9 MiB、原版 36 MiB，未计解码暂存和 GPU 开销。内存紧张时可只缓存当前状态和下一状态。新图就绪前保留原画面。

以下片段供 Agclio 的 Compose 组件参考。参数 `sheet` 是已经解码的 ImageBitmap，`ticks` 是清单中的帧号列表，`id`、`fps` 取自同一状态。只有状态 ID 真正改变才重新计时。将 `visible` 绑定到页面和前台可见性。减弱动效时使用首帧。

```kotlin
key(id) {
    val cycleMs = ticks.size * 1000 / fps
    val phase = AppMotion.repeatingPhase(visible, cycleMs, "crimson-iris")
    val width = sheet.width / frameCount
    val sourceSize = IntSize(width, sheet.height)
    Canvas(Modifier.size(68.dp)) {
        val tick = ((phase?.value ?: 0f) * ticks.size).toInt() % ticks.size
        val side = size.minDimension.roundToInt()
        drawImage(
            image = sheet,
            srcOffset = IntOffset(ticks[tick] * width, 0),
            srcSize = sourceSize,
            dstSize = IntSize(side, side),
            filterQuality = FilterQuality.Low
        )
    }
}
```

原生播放可用 Android 9 及以上的 [AnimatedImageDrawable](https://developer.android.com/reference/android/graphics/drawable/AnimatedImageDrawable)，通过 ImageDecoder 解码，挂到可见宿主后调用 start()，离屏 stop()。WebP 文件的 loop=0 表示无限循环，Android 的 repeatCount=0 表示只播一次。原生播放不会自动读取 JSON 的 ticks。

性能依据见 [Compose 位图优化](https://developer.android.com/develop/ui/compose/graphics/images/optimization) 和 [延后状态读取](https://developer.android.com/develop/ui/compose/performance/bestpractices)。接入后应在目标设备同时测试消息流式刷新、滚动、输入法升降和状态切换。

## 重新导出

仓库内的 `scripts/crimson_iris/reference.png` 是唯一角色底稿。导出程序按原图坐标拆出分层，在预乘 Alpha 下做动作插值，使用同一组画面同时输出白底和透明底，避免反复抠图损伤发丝。运行下列命令会在工作区 `output/crimson-iris/` 写入两种尺寸、校样及预览，并在 `output/` 生成两个 ZIP。脚本会解码检查尺寸、循环、每帧时长、透明度、像素、边距和坐姿稳定性。

```sh
uv run --no-project --with pillow==13.0.0 --with numpy==2.5.5 --with opencv-python-headless==5.1.0.95 python scripts/crimson_iris/export.py
```
