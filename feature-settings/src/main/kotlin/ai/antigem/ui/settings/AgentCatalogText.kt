package ai.antigem.ui.settings

/**
 * Display-only translations of known upstream catalog metadata.
 * Keep identifiers, original instructions and unknown or changed descriptions intact.
 * No network request or model invocation is needed to display a catalog.
 */
internal object AgentCatalogText {
    private val names = mapOf(
        "skill-creator" to "创建技能",
        "skill-installer" to "安装技能",
        "plugin-creator" to "创建插件",
        "imagegen" to "图片生成",
        "pdf" to "PDF 文档",
        "doc" to "Word 文档",
        "spreadsheet" to "电子表格",
        "slides" to "演示文稿",
        "create-plan" to "制定计划",
        "gh-address-comments" to "处理 GitHub 审查意见",
        "gh-fix-ci" to "修复 GitHub CI",
        "Google Drive" to "Google 云端硬盘",
        "Google Calendar" to "Google 日历",
        "Build Web Apps" to "Web 应用开发",
        "Build iOS Apps" to "iOS 应用开发",
        "Build macOS Apps" to "macOS 应用开发",
        "Test Android Apps" to "Android 应用测试",
        "OpenAI Developers" to "OpenAI 开发者工具",
        "Codex Security" to "Codex 安全扫描",
        "Game Studio" to "游戏开发工作室",
        "Data Analytics" to "数据分析",
        "Product Design" to "产品设计",
        "Creative Production" to "创意制作",
        "Public Equity Investing" to "上市股票投资研究",
        "Build Web Data Visualization" to "Web 数据可视化",
        "Life Science Research" to "生命科学研究",
        "Plugin Eval" to "插件评估",
        "Codex official" to "Codex 官方插件",
        "openai-curated" to "Codex 官方插件",
        "Productivity" to "效率工具",
        "Communication" to "沟通协作",
        "Creativity" to "创意设计",
        "Finance" to "金融",
        "Developer Tools" to "开发工具",
        "Education & Research" to "教育与研究",
        "Security" to "安全",
        "Data & Analytics" to "数据与分析",
        "Business & Operations" to "商业与运营",
        "Scientific Research" to "科学研究",
        "system" to "系统",
        "user" to "用户",
        "repo" to "项目",
        "admin" to "管理员"
    )

    private val descriptions = mapOf(
        "Guide for creating effective skills. This skill should be used when users want to create a new skill (or update an existing skill) that extends Codex's capabilities with specialized knowledge, workflows, or tool integrations." to
            "指导创建或更新技能，通过专业知识、工作流程和工具集成扩展 Codex 能力。",
        "Install Codex skills into \$CODEX_HOME/skills from a curated list or a GitHub repo path. Use when a user asks to list installable skills, install a curated skill, or install a skill from another repo (including private repos)." to
            "查看可安装技能，并从官方精选列表或 GitHub 仓库（包括私有仓库）安装至 Codex 技能目录。",
        "Create and scaffold plugin directories for Codex with a required `.codex-plugin/plugin.json`, optional plugin folders/files, and baseline placeholders you can edit before publishing or testing. Use when Codex needs to create a new local plugin, add optional plugin structure, or generate or update repo-root `.agents/plugins/marketplace.json` entries for plugin ordering and availability metadata." to
            "创建 Codex 插件目录与基础文件，生成插件清单、可选结构及插件市场配置，供后续编辑、测试和发布。",
        "Create or update a skill" to "创建或更新技能",
        "Install curated skills from openai/skills or other repos" to "从官方精选列表或其他仓库安装技能",
        "Triage PRs, issues, CI, and publish flows" to "处理拉取请求、议题、持续集成与发布流程",
        "Drive, Docs, Sheets or Slides" to "管理云端硬盘、文档、表格和幻灯片",
        "Read and manage Gmail" to "阅读并管理 Gmail 邮件",
        "Manage Google Calendar events" to "管理 Google 日历日程",
        "Figma design-to-code workflows" to "将 Figma 设计转化为代码",
        "Build frontend-focused web apps with generated assets, browser testing, payments, and databases" to "开发面向前端的 Web 应用，支持素材生成、浏览器测试、支付和数据库",
        "Build, refine, and debug iOS apps with App Intents, SwiftUI, and Xcode workflows" to "使用 App Intents、SwiftUI 和 Xcode 开发、优化及调试 iOS 应用",
        "Build, debug, instrument, and implement macOS apps with SwiftUI and AppKit guidance" to "使用 SwiftUI 和 AppKit 开发、调试及分析 macOS 应用",
        "Reproduce issues, inspect UI, and capture performance evidence from Android emulators" to "在 Android 模拟器复现问题、检查界面并收集性能数据",
        "Plan, develop, and debug code" to "规划、开发和调试代码",
        "Develop AI apps, agents, and ChatGPT Apps with OpenAI best practices" to "遵循 OpenAI 最佳实践开发 AI 应用、Agent 和 ChatGPT 应用",
        "Security scanning for your codebase" to "扫描代码库中的安全问题",
        "Design, prototype, and ship browser games" to "设计、制作原型并发布浏览器游戏",
        "Answer product and business questions with data" to "通过数据分析解答产品与业务问题",
        "Explore and prototype ideas" to "探索设计方向并制作原型",
        "Create marketing visuals from a brief or product image." to "根据需求简报或产品图片制作营销视觉素材",
        "Public equity PM research, long/short, earnings, ETF/index diligence, and memos" to "上市股票研究、多空策略、财报分析、ETF 与指数尽调及投资备忘录",
        "Design, build, test, and export web data visualizations" to "设计、开发、测试和导出 Web 数据可视化",
        "General life-sciences research with routing, evidence synthesis, and optional parallel subagent analysis" to "生命科学研究、任务分流、证据综合及可选的并行子 Agent 分析",
        "Start from chat, then evaluate or benchmark locally" to "从聊天发起插件或技能评估，在本地进行基准测试"
    )

    fun name(original: String): String = names[original] ?: original

    fun description(original: String): String = descriptions[original.trim()] ?: original
}
