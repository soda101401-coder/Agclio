package ai.antigem.ui.settings

import ai.antigem.core.resources.R
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalResources

/**
 * Display-only translations of known upstream catalog metadata.
 * Keep identifiers, original instructions and unknown or changed descriptions intact.
 * No network request or model invocation is needed to display a catalog.
 */
internal object AgentCatalogText {
    // Use Android resource resolution, so the catalog follows the same locale and fallback as the page.
    @Composable
    fun current(): Display = if (LocalResources.current.getBoolean(R.bool.agclio_catalog_use_chinese)) Display.CHINESE else Display.ORIGINAL

    enum class Display {
        ORIGINAL, CHINESE;

        fun name(original: String): String = if (this == CHINESE) AgentCatalogText.name(original) else original
        fun category(original: String): String = if (this == CHINESE) AgentCatalogText.category(original) else original
        fun description(original: String): String = if (this == CHINESE) AgentCatalogText.description(original) else original
        fun trustLevel(original: String): String = if (this == CHINESE) AgentCatalogText.trustLevel(original) else original
    }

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
        "admin" to "管理员",
        "Outlook Email" to "Outlook 邮件",
        "Outlook Calendar" to "Outlook 日历",
        "Twilio Developer Kit" to "Twilio 开发工具包",
        "Datadog (Preview)" to "Datadog（预览）",
        "Life Sciences NGS Analysis" to "生命科学测序分析",
        "OpenAI Ads Conversions" to "OpenAI 广告转化",
        // AGY Google official plugins & categories
        "Data Agent Kit" to "数据智能体工具包",
        "Google Docs" to "Google 文档",
        "Google Sheets" to "Google 表格",
        "Google Slides" to "Google 幻灯片",
        "Android CLI" to "Android 命令行工具",
        "Chrome DevTools" to "Chrome 开发者工具",
        "Google Antigravity SDK" to "Google Antigravity 开发套件",
        "Google Developer Knowledge" to "Google 开发者知识库",
        "Google Maps Platform" to "Google 地图平台",
        "Google Cloud Developer" to "Google Cloud 开发者工具",
        "Google Health Developer" to "Google Health 开发者工具",
        "Google Home Developer" to "Google Home 开发者工具",
        "Modern Web Guidance" to "现代 Web 开发指南",
        "Chemistry" to "化学研究",
        "Genomics" to "基因组学",
        "Mass Spectrometry" to "质谱分析",
        "Science Overview" to "科研插件总览",
        "Scientific Literature" to "科研文献检索",
        "Structural Biology" to "结构生物学",
        "Elephant-Goldfish Model" to "上下文与文档评审模型",
        "Dart and Flutter" to "Dart 与 Flutter",
        "Robotics" to "机器人开发",
        "Cloud" to "云计算",
        "Databases" to "数据库",
        "Design" to "设计",
        "Legal" to "法律",
        "Marketing" to "营销",
        "Observability" to "可观测性",
        "Identity and Access Management" to "身份与访问管理",
        "research" to "科研",
        // AGY MCP catalog common names
        "Cloud Run" to "Google Cloud Run",
        "BigQuery" to "Google BigQuery",
        "Cloud Audit Manager" to "云审计管理器",
        "GitLab Orbit" to "GitLab Orbit 代码协作",
        "Midpage Legal Research" to "Midpage 法律检索",
        "DirectCase Legal Search" to "DirectCase 法律检索",
        "Descrybe Legal Engine" to "Descrybe 法律引擎",
        "Adspirer Marketing Analytics" to "Adspirer 营销分析",
        "Atlassian Teamwork Graph CLI" to "Atlassian 协作图谱工具",
        "CoreWeave Forge Agent Lens" to "CoreWeave Forge 追踪观测",
        "MongoDB Atlas (Managed MCP)" to "MongoDB Atlas（托管 MCP）",
        // Claude Code official plugin categories & common names
        "development" to "开发工具",
        "Development" to "开发工具",
        "productivity" to "效率工具",
        "learning" to "学习与引导",
        "Learning" to "学习与引导",
        "security" to "安全",
        "testing" to "测试",
        "Testing" to "测试",
        "deployment" to "部署运维",
        "Deployment" to "部署运维",
        "monitoring" to "监控可观测",
        "Monitoring" to "监控可观测",
        "database" to "数据库",
        "Database" to "数据库",
        "design" to "设计",
        "code-review" to "代码审查",
        "workflow" to "工作流",
        "Workflow" to "工作流",
        "documentation" to "文档",
        "Documentation" to "文档",
        "lsp" to "语言服务 (LSP)",
        "LSP" to "语言服务 (LSP)",
        "integrations" to "第三方集成",
        "Integrations" to "第三方集成",
        "utilities" to "实用工具",
        "Utilities" to "实用工具",
        "frontend" to "前端开发",
        "Frontend" to "前端开发",
        "backend" to "后端开发",
        "Backend" to "后端开发",
        "mobile" to "移动开发",
        "Mobile" to "移动开发",
        "devops" to "DevOps",
        "claude-plugins-official" to "Claude 官方插件市场",
        "anthropic-agent-skills" to "Anthropic 官方技能",
        "code-simplifier" to "代码精简器",
        "commit-commands" to "Git 提交工作流",
        "pr-review-toolkit" to "PR 审查工具包",
        "feature-dev" to "功能开发工作流",
        "frontend-design" to "前端界面设计",
        "plugin-dev" to "插件开发套件",
        "agent-sdk-dev" to "Agent SDK 开发",
        "security-guidance" to "安全编码指南",
        "explanatory-output-style" to "解释型输出风格",
        "learning-output-style" to "学习型输出风格",
        "claude-md-management" to "CLAUDE.md 管理",
        "claude-code-setup" to "Claude Code 环境配置",
        "typescript-lsp" to "TypeScript 语言服务",
        "pyright-lsp" to "Python (Pyright) 语言服务",
        "rust-analyzer-lsp" to "Rust 语言服务",
        "gopls-lsp" to "Go 语言服务",
        "swift-lsp" to "Swift 语言服务",
        "kotlin-lsp" to "Kotlin 语言服务",
        "clangd-lsp" to "C/C++ 语言服务",
        "jdtls-lsp" to "Java 语言服务",
        "csharp-lsp" to "C# 语言服务",
        "php-lsp" to "PHP 语言服务",
        "lua-lsp" to "Lua 语言服务",
        "Why Won't AI" to "AI 爬虫可见性检测"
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
        "Start from chat, then evaluate or benchmark locally" to "从聊天发起插件或技能评估，在本地进行基准测试",
        "Plan and build products" to "规划和开发产品",
        "Manage Jira and Confluence" to "管理 Jira 和 Confluence",
        "Read and manage Slack" to "阅读并管理 Slack 消息",
        "Summarize Teams and follow up" to "汇总 Teams 消息并跟进事项",
        "Summarize SharePoint content" to "总结 SharePoint 内容",
        "Triage Outlook inboxes" to "整理 Outlook 收件箱",
        "Manage Outlook schedules" to "管理 Outlook 日程",
        "Create, review, edit designs" to "创建、审查和编辑设计",
        "Accept payments. Grow revenue." to "接收付款并促进收入增长",
        "Build and deploy web apps and agents" to "开发并部署 Web 应用与 Agent",
        "Build, test, and deploy any application" to "构建、测试和部署应用",
        "Notion workflows for specs, research, meetings, and knowledge capture" to "在 Notion 中处理规格文档、研究、会议和知识沉淀",
        "Cloudflare platform guidance with official MCP" to "通过官方 MCP 获取 Cloudflare 平台开发指导",
        "Inspect recent Sentry issues and events" to "检查近期 Sentry 问题和事件",
        "Find papers and add citations from Zotero" to "在 Zotero 中查找论文并添加引用",
        "Build, deploy, upgrade, and debug Expo and React Native apps" to "构建、部署、升级和调试 Expo 与 React Native 应用",
        "Run AI-powered code review for your current changes" to "对当前代码改动进行 AI 审查",
        "Make videos agentically" to "借助 Agent 制作视频",
        "Manage and query databases" to "管理和查询数据库",
        "Access, save and share files" to "访问、保存和分享文件",
        "Add your meeting context" to "引入会议上下文",
        "Manage projects, tasks & CRM" to "管理项目、任务和客户关系",
        "Develop with Temporal" to "使用 Temporal 开发工作流",
        "Write HTML, render video" to "编写 HTML 并渲染视频",
        "Twilio Skills for building, debugging, and shipping on Twilio" to "使用 Twilio 技能开发、调试和发布应用",
        "Search and act on your data" to "查询数据并执行相关操作",
        "Smart meeting insights from Zoom" to "从 Zoom 会议中提取洞察",
        "Analyze Mixpanel data with Python" to "使用 Python 分析 Mixpanel 数据",
        "Add structured data to ChatGPT" to "将结构化数据引入 ChatGPT",
        "Guided help for NVIDIA AI, GPU, robotics, simulation, and 3D workflows." to "提供 NVIDIA AI、GPU、机器人、仿真与 3D 工作流指导",
        "Analyze your product data" to "分析产品数据",
        "Guided NGS routing and local execution for sequencing analysis" to "提供下一代测序分析的任务分流与本地执行指导",
        "Build and manage your store" to "创建和管理在线商店",
        "Find, install, and author MagicPath UI components from Codex" to "在 Codex 中查找、安装和创建 MagicPath UI 组件",
        "Set up OpenAI Ads Pixel and CAPI tracking" to "配置 OpenAI 广告像素与 CAPI 转化追踪",
        "Predict structures, screen molecules and proteins, and design binders" to "预测结构、筛选分子和蛋白质，以及设计结合分子",
        "Design, combine, and edit" to "设计、组合和编辑内容",
        "Build apps and websites" to "开发应用和网站",
        "Turn Codex into your ClickUp command center." to "在 Codex 中集中管理 ClickUp 工作",
        "Explore scientific research" to "探索科学研究",
        "Install and connect ChatCut" to "安装并连接 ChatCut",
        "Every image and video model" to "使用各类图片和视频模型",
        // AGY Google official plugin descriptions
        "This plugin provides a specialized suite of skills for data engineers and database practitioners working on Google Cloud. It acts as an expert assistant, allowing you to use natural language prompts in your preferred coding agent to architect complex data pipelines, transform data with dbt, write Spark and BigQuery SQL notebooks, and orchestrate end-to-end workflows across GCP's data ecosystem." to
            "面向 Google Cloud 数据工程师与数据库从业者的技能套件，支持设计数据管道、dbt 转换、Spark/BigQuery SQL 与端到端数据工作流。",
        "Check availability, schedule events, and RSVP." to "查看空闲时间、安排日程并回复邀请。",
        "Read, draft, and edit docs." to "阅读、起草和编辑 Google 文档。",
        "Search, upload, download, and share files." to "搜索、上传、下载和分享云端硬盘文件。",
        "Search, read, draft, and send emails in Gmail." to "搜索、阅读、起草并发送 Gmail 邮件。",
        "Read, write, and format spreadsheets." to "读取、写入并格式化 Google 表格。",
        "Read, edit, and export presentations." to "阅读、编辑并导出 Google 幻灯片。",
        "Core tools and knowledge required to develop for Android." to "Android 应用开发所需的核心工具与实践知识。",
        "Reliable automation, in-depth debugging, and performance analysis in Chrome using Chrome DevTools and Puppeteer" to
            "基于 Chrome DevTools 与 Puppeteer 的浏览器自动化、深度调试与性能分析。",
        "Prototype, build & run modern apps that users love with Firebase's backend, AI, and operational infrastructure." to
            "借助 Firebase 后端、AI 与运维基础设施快速原型设计、构建并运行现代应用。",
        "Using the Google Antigravity Python SDK to build AI agents" to "使用 Google Antigravity Python SDK 构建 AI 智能体。",
        "Search and retrieve official documentation across Google Cloud, Gemini, Android, Firebase, Flutter, and Web. Requires Google Cloud credentials (ADC) or an API key." to
            "检索 Google Cloud、Gemini、Android、Firebase、Flutter 与 Web 官方文档（需配置 ADC 凭证或 API Key）。",
        "Integration skill and tools for Google Maps Platform APIs" to "Google 地图平台 API 集成技能与开发工具。",
        "Build applications and shell workflows with the Gemini Interactions API, Decisions API, Live API, Genie 4 interactive worlds, and Gemini API CLI, including text, image, video, speech, and music generation, managed agents, and real-time multimodal streaming." to
            "使用 Gemini Interactions/Decisions/Live API 与 CLI 构建应用和工作流，支持文本、图像、视频、语音、音乐生成及实时多模态流。",
        "Google Cloud guidance for coding agents: first-project onboarding, authentication and credential selection, and safety-critical validation for gcloud CLI commands. Includes the Google Developer Knowledge MCP server for grounded, up-to-date Google Cloud documentation." to
            "Google Cloud 编码智能体指南：涵盖项目初始化、身份认证与 gcloud 命令安全校验，内置官方开发者知识库 MCP。",
        "Search and retrieve official Google Health API documentation on developers.google.com/health through the Google Health Developer MCP server." to
            "通过 Google Health Developer MCP 检索官方健康 API 文档。",
        "Search official Google Home, Matter, and OpenThread documentation and query Cloud-to-cloud user feedback integration diagnostics through the Google Home Developer MCP server." to
            "检索 Google Home、Matter 与 OpenThread 官方文档并查询云端集成诊断信息。",
        "Keep your coding agent up to date with the latest web best practices." to "让编码智能体始终遵循最新的现代 Web 开发最佳实践。",
        "Tools to work with molecules, their properties, and the data associated with them." to "用于分子结构、理化性质及相关数据分析的化学科研工具。",
        "AlphaGenome and major genetics databases to analyze DNA variants, gene regulation, and links between genes and disease." to
            "结合 AlphaGenome 与主流遗传数据库分析 DNA 变异、基因调控及疾病关联。",
        "Collection of tools for tandem mass spectrometry (MS/MS) analysis, including spectrum preprocessing, GNPS and MoNA spectral library search, SIRIUS formula prediction, and MetFrag and MAGMa fragment annotation." to
            "串联质谱（MS/MS）分析工具集，支持谱图预处理、GNPS/MoNA 谱库检索、SIRIUS 分子式预测与碎片注释。",
        "Antigravity for science highlights, and an overview of the main science plugins." to "Antigravity 科研能力亮点与核心科学插件总览。",
        "Search, synthesize, and review scientific literature, clinical trials, and preprints." to "检索、综合并评审科研文献、临床试验与预印本论文。",
        "Tools to analyze protein sequence, structure, function, interactions, and pathways." to "分析蛋白质序列、结构、功能、相互作用与代谢通路的工具集。",
        "Develop ideas with context and review documents with fresh eyes." to "结合上下文推进构思，并以全新视角审阅文档。",
        "Official plugin for Dart and Flutter that installs Flutter/Dart Skills, Rules, Custom Agents, and Dart MCP server for building natively compiled, visually stunning applications for mobile, web, desktop, and embedded devices from a single codebase" to
            "Dart 与 Flutter 官方插件，集成 Skills、Rules、Agent 与 Dart MCP，支持跨移动、Web、桌面与嵌入式原生开发。",
        "Connect to your managed Looker MCP server to explore data, run saved Looks, build dashboards, and validate LookML." to
            "连接托管 Looker MCP 服务，探索数据、运行报表、构建仪表盘并校验 LookML。",
        "Robotics skills for any robot: 3D perception, collision-free motion planning, visual servoing, robot bring-up, sim2real, agent iteration, MuJoCo simulation, SimReady 3D asset authoring and physics auditing, and a live MuJoCo Studio 3D web sidecar." to
            "通用机器人开发技能：涵盖 3D 感知、无碰撞运动规划、视觉伺服、MuJoCo 仿真与 Sim2Real 迭代。",
        // Popular AGY Partner plugins
        "Accept payments and grow your business. Stripe's official MCP server enables AI agents to manage customers, products, prices, payment links, invoices, subscriptions, and refunds, as well as search Stripe documentation." to
            "Stripe 官方 MCP 服务，支持管理客户、商品、价格、账单、订阅与退款，并检索官方文档。",
        "Official Supabase plugin for Antigravity with Supabase skills and MCP access for project management, database work, auth, storage, and Postgres best practices." to
            "Supabase 官方插件与 MCP，支持项目管理、数据库、认证、存储与 Postgres 最佳实践。",
        "Turn Figma designs into production code, map components with Code Connect, and create or edit Figma files in Antigravity." to
            "将 Figma 设计稿转化为生产代码，支持 Code Connect 组件映射及文件编辑。",
        "Connect Antigravity to your Notion workspace with the Notion MCP server, plus skills for research, documentation, meeting prep, specs, trackers, and project updates." to
            "通过 Notion MCP 连接工作区，支持调研、文档、会议准备、需求规格与项目进度管理。",
        "The product development system for teams and agents. Manage issues, projects, and documents across your Linear workspace from Antigravity." to
            "连接 Linear 工作区，直接管理议题、项目和文档。",
        "Build and deploy web apps and AI agents on Vercel with skills for Next.js, AI SDK, and cloud services, plus the official Vercel MCP server." to
            "通过 Vercel 官方 MCP 与技能构建并部署 Next.js 应用、AI SDK 与云服务。",
        "Build, deploy and manage apps on Cloudflare Workers, storage and AI, with platform skills and the Cloudflare API through one MCP server." to
            "通过 Cloudflare 官方 MCP 与技能构建、部署和管理 Workers、存储与 AI 应用。",
        "Set up Sentry monitoring, investigate production errors, and configure alerts and releases with expert skills and live context from your Sentry projects." to
            "配置 Sentry 监控、排查线上错误，并管理告警与发布版本。",
        "Use Datadog directly in Antigravity through a preconfigured Datadog MCP server. Query logs, metrics, traces, dashboards, and more through natural conversation." to
            "通过预配置的 Datadog MCP 直接查询日志、指标、链路追踪与仪表盘。",
        "Create, edit, review, resize, and brand-check Canva designs with the Canva MCP server." to
            "通过 Canva MCP 创建、编辑、审阅、调整尺寸并进行品牌规范检查。",
        "Up-to-date documentation lookup. Pull version-specific documentation and code examples directly from source repositories into your coding agent's context." to
            "实时检索最新版本的技术文档与代码示例，直接注入编码智能体上下文。",
        "Web search, content extraction, website crawling, URL discovery, and deep research for Antigravity via Tavily's hosted MCP server and skills." to
            "通过 Tavily 托管 MCP 提供联网搜索、网页抓取、内容提取与深度研究能力。",
        "Build, test, and manage n8n workflows and Agents through your instance MCP server. Use official skills for node setup, credentials, and debugging." to
            "通过 n8n MCP 构建、测试和管理自动化工作流与智能体。",
        "Give your AI agent 600,000+ real app screens, and the skills to use them. Includes the Mobbin MCP and a skill that redesigns your screen from patterns real apps ship, in your own design system, with the references behind every change." to
            "接入 60 万+ 真实应用界面参考（Mobbin MCP），按成熟产品设计模式优化界面。",
        "Build and deploy on Netlify: functions, edge functions, blobs, database, identity, forms, image CDN, caching, and AI Gateway, plus the Netlify MCP server." to
            "通过 Netlify MCP 构建与部署函数、边缘计算、数据库、认证与 AI 网关。",
        "Official Antigravity plugin for MongoDB Atlas (hosted MCP Server + Skills). Connect to the MongoDB-hosted Atlas MCP server, explore data, manage collections, optimize queries, generate reliable code, implement best practices, develop advanced features, and more." to
            "MongoDB Atlas 官方托管 MCP 与技能，支持数据探索、集合管理与查询优化。",
        "Equip Antigravity with specialized Postman skills for the complete API lifecycle. Discover, design, test, document, mock, monitor, and improve APIs through agent-friendly, filesystem-first workflows." to
            "Postman 全生命周期 API 开发技能，支持设计、测试、文档、Mock 与监控。",
        "Make your coding agent a better engineer" to "让编码智能体具备更系统的软件工程方法论。",
        "Develop, verify, deploy, and monitor mobile apps with Expo and React Native, from Expo docs to EAS builds, TestFlight, and app stores." to
            "使用 Expo 与 React Native 开发、构建、发布并监控移动应用。",
        "Automate workflows across 10,000+ apps. Run one-off actions or build automations for YouTube, Instagram, Gmail, Facebook Pages, LinkedIn, Slack, Pinterest." to
            "跨 10,000+ 应用的 Zapier 自动化工作流编排与执行。",
        // Claude Code official common plugin descriptions
        "GitHub integration for Claude Code" to "为 Claude Code 提供 GitHub 仓库、PR 与议题集成。",
        "GitLab integration for Claude Code" to "为 Claude Code 提供 GitLab 仓库与合并请求集成。",
        "Linear issue tracking integration" to "连接 Linear 管理议题、项目与研发进度。",
        "Notion workspace integration" to "连接 Notion 工作区读写文档与数据库。",
        "Figma design integration" to "连接 Figma 读取设计稿与组件规范。",
        "Slack workspace integration" to "连接 Slack 读取消息、频道与协作上下文。",
        "Sentry error monitoring integration" to "连接 Sentry 排查线上报错与事件追踪。",
        "Supabase integration for database and auth workflows" to "连接 Supabase 管理数据库、认证与存储工作流。",
        "Stripe payment and billing integration" to "连接 Stripe 处理支付、账单与文档检索。",
        "Vercel deployment and project integration" to "连接 Vercel 管理项目构建与部署流程。",
        "Playwright browser automation and testing" to "通过 Playwright 进行浏览器自动化操作与端到端测试。",
        "Up-to-date library documentation lookup via Context7" to "通过 Context7 实时检索最新开源库文档与代码示例。",
        "Automated code review for pull requests and local changes" to "对拉取请求与本地改动进行自动化代码审查。",
        "Streamlined git commit, push, and PR creation commands" to "一键完成 Git 提交、推送与创建 PR 的快捷命令集。",
        "Comprehensive feature development workflow with architecture and review agents" to "覆盖需求探索、架构设计与代码审查的完整功能开发工作流。",
        "Create distinctive, production-grade frontend interfaces" to "设计并构建高水准、富有表现力的生产级前端界面。",
        "Security best practices and vulnerability prevention hooks" to "提供安全编码最佳实践与潜在漏洞防护提示。",
        "TypeScript/JavaScript language server for code intelligence" to "TypeScript/JavaScript 语言服务，提供类型检查与跳转补全。",
        "Python language server (Pyright) for type checking and navigation" to "Python (Pyright) 语言服务，提供静态类型检查与代码导航。",
        "Rust language server (rust-analyzer) for code intelligence" to "Rust 语言服务（rust-analyzer），提供类型推导与符号导航。",
        "Go language server (gopls) for code intelligence" to "Go 语言服务（gopls），提供补全、诊断与跳转导航。"
    )

    private val trustLevels = mapOf(
        "TRUSTED" to "官方认证",
        "VERIFIED" to "已验证",
        "OFFICIAL" to "官方",
        "PARTNER" to "合作伙伴",
        "COMMUNITY" to "社区",
        "UNVERIFIED" to "未验证"
    )

    private val namesLower: Map<String, String> by lazy {
        names.entries.associate { (k, v) -> k.lowercase() to v }
    }

    private fun name(original: String): String {
        val trimmed = original.trim()
        names[trimmed]?.let { return it }
        namesLower[trimmed.lowercase()]?.let { return it }
        val parenIdx = trimmed.indexOf(" (")
        if (parenIdx > 0 && trimmed.endsWith(")")) {
            val base = trimmed.substring(0, parenIdx)
            val suffix = trimmed.substring(parenIdx)
            (names[base] ?: namesLower[base.lowercase()])?.let { return it + suffix }
        }
        return original
    }

    private fun category(original: String): String =
        original.split(" · ").joinToString(" · ") { part ->
            val t = part.trim()
            names[t] ?: namesLower[t.lowercase()] ?: t
        }

    private fun description(original: String): String = descriptions[original.trim()] ?: original

    private fun trustLevel(original: String): String = trustLevels[original.trim().uppercase()] ?: original
}
