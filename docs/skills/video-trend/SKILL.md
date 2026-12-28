---
name: video-trend
description: Discover vertical niche short-form video breakouts using locally captured Trend Browser snapshots (e.g. logged-in Douyin Hotspots, Xiaohongshu, Bilibili, TikTok, YouTube) with web-search fallback, distill viral structure and pacing blueprints, and hand off directly into Agclio's `video-edit` workflow.
---
<!-- agclio-builtin-skill: video-trend -->

# Agclio 垂类爆款雷达与结构拆解工作流

聚焦**垂直赛道异常爆款**（低粉爆款、同赛道近期飙升话题、评论区高频痛点），**拒绝泛新闻热榜**。将用户在内置「热点浏览器」中一键提取的真实页面快照（以及必要时的定向联网检索结果）转化为可直接落地的短视频选题与剪辑蓝图，并无缝衔接 `video-edit` 完成成片剪辑。

## 核心原则

1. **先读本地采集快照，再决定是否联网补全**：
   - 第一步总是调用 `video_trends(action="list")` 查看用户在内置热点浏览器中刚提取的页面快照（例如已登录的抖音热点宝、小红书、B 站、TikTok、YouTube 页面）。
   - 找到相关快照后调用 `video_trends(action="get", snapshotId="<id>")` 读取其中的结构化榜单条目、互动指标、链接与页面摘录。
   - 只有当本地没有近期快照，或需要补充某条选题的评论区痛点/细分社区讨论时，才用联网检索定向补查（限定垂类词 + 近 7–14 天 + 具体痛点/争议词，绝不拿泛社会/国际新闻充数）。
2. **筛真爆款（Outlier 优先），不看虚高大盘**：
   - 优先挑选**相对爆款**：小号跑出高播放/高点赞、上升趋势陡峭、或评论/收藏相对点赞比例明显偏高的条目。
   - 剔除与用户垂类无关的大众热搜和头部大号的常规日常更新。
3. **只复刻骨架与节奏，绝不照搬文案和画面**：
   - 将爆款拆解为可复用的**剪辑蓝图**：前 3 秒钩子类型（视觉冲击 / 反常识结论 / 痛点直击）、整体时长与平均切镜节奏、B-roll 穿插节点、字幕/花字与转场落点、BGM 情绪。
   - 文案、观点案例和全部画面素材必须替换为用户自己的原创内容或素材池镜头。
4. **一键衔接 `video-edit`**：
   - 如果用户当前已打开视频剪辑工程（可用 `video_session(action="latest")` 确认），或希望按某条参考视频直接剪辑：
     1. 参考视频已导入素材池时，先用 `video_inspect(assetId="<id>", sceneOverview=true)` 看真实源帧联系表，再用 `video_transcript` 读口播节奏；
     2. 直接将拆解出的节奏、画幅、字幕风格、切镜与动效策略映射到 `video_plan`（选用合适的 `shortFormPreset`、通过 `insert_broll` / `addOverlays` / `set_clip_effects` 落地），生成新版本 `EditPlan`。

## `video_trends` 工具用法

- `video_trends(action="list")`：列出本地保存的垂类网页采集快照摘要（`snapshotId`、来源域名、标题、采集时间、条目数、标签）。
- `video_trends(action="get", snapshotId="<id>")`：读取指定快照的完整条目列表（标题、互动指标、作者、链接、标签）及正文摘录。省略 `snapshotId` 时自动返回最新一条快照。
- `video_trends(action="delete", snapshotId="<id>")`：删除用户明确要求清理的旧快照。

## 标准输出结构

1. **高潜垂类选题（2–3 个）**：每个标清来源依据、为什么在当前垂类能跑出高讨论度、以及推荐的前 3 秒开场句式。
2. **可直接套用的剪辑蓝图**：明确 `shortFormPreset` 建议（`feed_ad` / `talking_head` / `commentary_montage`）、节奏切镜点、花字/转场落点与 BGM 风格。
3. **下一步衔接**：如果已有活跃剪辑会话，直接说明可按选定方案执行 `video_plan`；如果尚未导入素材，提示用户选定选题后导入实拍或参考视频即可开工。
