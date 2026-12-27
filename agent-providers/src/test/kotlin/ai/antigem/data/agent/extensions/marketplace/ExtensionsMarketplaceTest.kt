package ai.antigem.data.agent.extensions.marketplace

import ai.antigem.domain.model.AgentKind
import java.net.URI
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ExtensionsMarketplaceTest {

    private val slugRegex = Regex("[A-Za-z0-9][A-Za-z0-9_-]{0,63}")

    @Test
    fun registryActionsUseTheSameTransportAsSharedDefinitions() {
        val sse = McpRegistryRemote("sse", "https://example.org/sse")
        val http = McpRegistryRemote("HTTP", "https://example.org/mcp")
        val entry = McpRegistryEntry("x", "x", "x", "", source = "registry", remotes = listOf(sse))
        assertFalse(entry.canConfigureOrInstall(false))
        assertTrue(entry.canConfigureOrInstall(true))
        assertTrue(runCatching { McpPlazaCatalog.buildDefinitionFromRemote("x", sse) }.isFailure)
        val mixed = entry.copy(remotes = listOf(sse, http))
        assertEquals(http, mixed.preferredRemote)
        assertTrue(mixed.canConfigureOrInstall(false))
        assertEquals(http.url, McpPlazaCatalog.buildDefinitionFromRemote("x", mixed.preferredRemote!!).url)
        assertTrue(entry.copy(remotes = emptyList(), isHostedPersonal = true).canConfigureOrInstall(false))
    }

    @Test
    fun communityMcpPicksNeedNoCredentialsAndAreNotAssignedByDefault() {
        val presets = McpPlazaCatalog.allPresets.associateBy { it.id }
        val endpoints = mapOf(
            "astro-docs" to "https://mcp.docs.astro.build/mcp",
            "nuxt-ui" to "https://ui.nuxt.com/mcp",
            "aihot" to "https://aihot.news/api/mcp"
        )
        endpoints.forEach { (id, expected) ->
            val preset = presets.getValue(id)
            assertEquals(McpPlazaAuthType.NONE, preset.authType)
            assertEquals("streamable-http", preset.transport)
            val definition = McpPlazaCatalog.buildDefinition(preset, "must-not-be-sent")
            assertEquals(expected, definition.url)
            assertTrue(definition.assignments.isEmpty())
            assertTrue(definition.headers.isEmpty() && definition.command.isEmpty())
        }
    }

    @Test
    fun aPickCanOnlyInstallItsReviewedFolderAndRevision() {
        for (pin in listOf(PlazaPicks.frontendDesign, PlazaPicks.verifyWork, PlazaPicks.marpSlides)) {
            assertTrue(pin.revision.matches(Regex("[0-9a-f]{40}")))
            assertEquals("https://github.com/${pin.repo}/tree/${pin.revision}/skills/${pin.id}", pin.source)
            assertTrue(pin.matches(pin.repo, pin.revision, pin.path, pin.id))
            assertFalse(pin.matches(pin.repo, "main", pin.path, pin.id))
            assertFalse(pin.matches(pin.repo, pin.revision, "other/${pin.id}", pin.id))
            assertFalse(pin.matches("other/repo", pin.revision, pin.path, pin.id))
        }
    }

    @Test
    fun claudeRecommendationsRequireTheRightAgentAndMarketplace() {
        for (key in listOf(PlazaPicks.SETUP, PlazaPicks.SIMPLIFIER)) {
            val name = key.substringBefore('@')
            assertEquals(key, PlazaPicks.claudeKey(name, PlazaPicks.CLAUDE_MARKET))
            assertEquals(name, PlazaPicks.claudeKey(name, null))
            val plugin = UnifiedPluginItem(
                "claude:$key", name, name, "", "", targetAgent = AgentKind.CLAUDE,
                sourceLabel = PlazaPicks.CLAUDE_MARKET, installSpec = key
            )
            assertTrue(PlazaPicks.isPick(plugin))
            assertFalse(PlazaPicks.isPick(plugin.copy(installSpec = "$name@another-market")))
            assertFalse(PlazaPicks.isPick(plugin.copy(targetAgent = AgentKind.CODEX)))
        }
    }

    @Test
    fun wholeMarketDiscoveryCannotGrantInstallationOrChangeTheTarget() {
        val index = """
            {"name":"claude-plugins-official","plugins":[
              {"name":"a","category":"design","description":"Button layouts","source":"./plugins/a"},
              {"name":"b","source":{"source":"command","command":"unused"}},
              {"name":"bad@another-market","source":"./plugins/a"},
              {"name":"a","source":"./plugins/duplicate"},
              {"name":"c","source":{"source":"git-subdir"}}
            ]}
        """.trimIndent()
        val entries = ClaudePlazaDirectory.parse(index)
        assertEquals(listOf("a","b","c"), entries.map { it.name })
        assertTrue(entries.first().matches("LAYOUTS"))
        assertTrue(entries.first().matches("design"))
        assertTrue(runCatching {
            ClaudePlazaDirectory.parse(index.replace("claude-plugins-official", "other"))
        }.isFailure)
        entries.forEach { entry ->
            val candidate = entry.resolve(emptyMap())
            assertFalse(candidate.canInstall)
            assertFalse(candidate.installed)
            val available = candidate.copy(canInstall = true)
            assertEquals(entry.name != "b", entry.resolve(mapOf(entry.spec to available)).canInstall)
            assertFalse(entry.resolve(mapOf(entry.spec to available.copy(targetAgent = AgentKind.CODEX))).canInstall)
            assertFalse(entry.resolve(mapOf(entry.spec to available.copy(installSpec = "a@other"))).canInstall)
            assertTrue(entry.resolve(mapOf(entry.spec to candidate.copy(installed = true))).installed)
        }
    }

    @Test
    fun pinnedChinesePicksSelectOnlyTheReviewedRootSkill() {
        for (pin in listOf(PlazaPicks.chineseEditing, PlazaPicks.htmlSlides, PlazaPicks.posterGenerator)) {
            assertTrue(pin.revision.matches(Regex("[0-9a-f]{40}")))
            assertEquals("https://github.com/${pin.repo}/tree/${pin.revision}", pin.source)
            assertTrue(pin.matches(pin.repo, pin.revision, "", pin.id))
            assertFalse(pin.matches(pin.repo, pin.revision, "skills/${pin.id}", pin.id))
            assertFalse(pin.matches(pin.repo, pin.revision, "", "other"))
        }
        val uiUx = PlazaPicks.uiUxProMax
        assertTrue(uiUx.revision.matches(Regex("[0-9a-f]{40}")))
        assertEquals("https://github.com/${uiUx.repo}/tree/${uiUx.revision}/.claude/skills/${uiUx.id}", uiUx.source)
        assertTrue(uiUx.matches(uiUx.repo, uiUx.revision, ".claude/skills/${uiUx.id}", uiUx.id))
        assertFalse(uiUx.matches(uiUx.repo, uiUx.revision, "skills/${uiUx.id}", uiUx.id))
        assertFalse(uiUx.matches(uiUx.repo, "main", uiUx.path, uiUx.id))
    }

    @Test
    fun allMcpPresetsBuildValidDefinitions() {
        assertEquals(15, McpPlazaCatalog.domesticPresets.size)
        assertEquals(17, McpPlazaCatalog.globalPresets.size)
        assertEquals(32, McpPlazaCatalog.allPresets.size)

        val uniqueIds = McpPlazaCatalog.allPresets.map { it.id }.toSet()
        val uniqueSlugs = McpPlazaCatalog.allPresets.map { it.slug }.toSet()
        assertEquals(32, uniqueIds.size)
        assertEquals(32, uniqueSlugs.size)

        for (preset in McpPlazaCatalog.allPresets) {
            assertTrue("Invalid slug for ${preset.id}: ${preset.slug}", slugRegex.matches(preset.slug))
            assertTrue("Preset URL must be https for ${preset.id}", preset.url.startsWith("https://"))

            val withoutKey = McpPlazaCatalog.buildDefinition(preset, apiKey = null)
            withoutKey.validate()
            assertEquals(preset.slug, withoutKey.name)
            assertEquals(preset.url, withoutKey.url)
            assertTrue("Headers should be empty when key is null for ${preset.id}", withoutKey.headers.isEmpty())

            val withKey = McpPlazaCatalog.buildDefinition(preset, apiKey = "  test-secret+key/1  ")
            withKey.validate()
            val uri = URI(withKey.url)
            assertEquals("https", uri.scheme)

            when (preset.authType) {
                McpPlazaAuthType.API_KEY_QUERY -> {
                    assertTrue(
                        "Expected query param ${preset.authParamName} in ${withKey.url}",
                        withKey.url.contains("${preset.authParamName}=test-secret%2Bkey%2F1")
                    )
                    assertTrue(withKey.headers.isEmpty())
                }
                McpPlazaAuthType.API_KEY_HEADER -> {
                    assertEquals(preset.url, withKey.url)
                    assertEquals(
                        "${preset.authValuePrefix}test-secret+key/1",
                        withKey.headers[preset.authParamName]
                    )
                }
                McpPlazaAuthType.NONE -> {
                    assertEquals(preset.url, withKey.url)
                    if (preset.authParamName.isNotBlank()) {
                        assertEquals(
                            "${preset.authValuePrefix}test-secret+key/1",
                            withKey.headers[preset.authParamName]
                        )
                    } else {
                        assertTrue(withKey.headers.isEmpty())
                    }
                }
                McpPlazaAuthType.OAUTH -> {
                    assertEquals(preset.url, withKey.url)
                    assertTrue(withKey.headers.isEmpty())
                }
            }
        }
    }

    @Test
    fun sanitizeSlugAndBuildDefinitionFromRemoteHandleEdgeCases() {
        assertEquals("io-github-my_server", McpPlazaCatalog.sanitizeSlug("@@io.github/my_server!!"))
        assertEquals("mcp-server", McpPlazaCatalog.sanitizeSlug("___---"))
        assertTrue(slugRegex.matches(McpPlazaCatalog.sanitizeSlug("a".repeat(100))))

        val remote = McpRegistryRemote(
            type = "streamable-http",
            url = "https://example.com/mcp",
            requiredHeaders = listOf(
                McpHeaderSpec(
                    name = "Authorization",
                    description = "API token",
                    isRequired = true,
                    isSecret = true,
                    valueTemplate = "Bearer {token}"
                )
            )
        )
        val def = McpPlazaCatalog.buildDefinitionFromRemote(
            name = "com.example/my-remote",
            remote = remote,
            headerValues = mapOf("Authorization" to "abc123", "X-Custom" to "val")
        )
        def.validate()
        assertEquals("com-example-my-remote", def.name)
        assertEquals("Bearer abc123", def.headers["Authorization"])
        assertEquals("val", def.headers["X-Custom"])
    }

    @Test
    fun parseOfficialRegistryJsonFiltersRemoteOnlyAndExtractsHeadersAndCursor() {
        val sampleJson = """
            {
              "servers": [
                {
                  "server": {
                    "name": "io.github.example/remote-search",
                    "title": "Remote Search",
                    "description": "Fast search over streamable HTTP.",
                    "version": "1.2.0",
                    "websiteUrl": "https://example.com/docs",
                    "remotes": [
                      {
                        "type": "streamable-http",
                        "url": "https://api.example.com/mcp",
                        "headers": [
                          {
                            "name": "Authorization",
                            "description": "Bearer token",
                            "isRequired": true,
                            "isSecret": true,
                            "value": "Bearer {api_key}"
                          }
                        ]
                      }
                    ]
                  }
                },
                {
                  "server": {
                    "name": "io.github.example/stdio-only",
                    "title": "Stdio Only",
                    "description": "No remote endpoints.",
                    "version": "0.1.0",
                    "remotes": []
                  }
                }
              ],
              "metadata": {
                "nextCursor": "cursor-page-2"
              }
            }
        """.trimIndent()

        val remoteOnlyPage = McpPlazaClient.parseOfficialRegistryJson(sampleJson, remoteOnly = true)
        assertEquals("cursor-page-2", remoteOnlyPage.nextCursor)
        assertEquals(1, remoteOnlyPage.entries.size)
        val entry = remoteOnlyPage.entries.single()
        assertEquals("io.github.example/remote-search", entry.name)
        assertEquals("Remote Search", entry.title)
        assertEquals("1.2.0", entry.version)
        assertEquals("official-registry", entry.source)
        assertEquals("https://example.com/docs", entry.docsUrl)
        assertEquals(1, entry.remotes.size)
        assertEquals("streamable-http", entry.remotes.single().type)
        assertEquals("https://api.example.com/mcp", entry.remotes.single().url)
        val header = entry.remotes.single().requiredHeaders.single()
        assertEquals("Authorization", header.name)
        assertTrue(header.isRequired)
        assertTrue(header.isSecret)
        assertEquals("Bearer {api_key}", header.valueTemplate)

        val allPage = McpPlazaClient.parseOfficialRegistryJson(sampleJson, remoteOnly = false)
        assertEquals(2, allPage.entries.size)
    }

    @Test
    fun parseModelScopeJsonExtractsChineseMetadataHostedFlagAndFiltersLocally() {
        val sampleJson = """
            {
              "Code": 200,
              "Success": true,
              "Data": {
                "McpServers": [
                  {
                    "Id": "amap-123",
                    "Name": "amap-maps",
                    "ChineseName": "高德地图",
                    "AbstractCN": "提供高德地理编码与路径规划能力",
                    "Hosted": true,
                    "Url": "https://mcp.amap.com/mcp"
                  },
                  {
                    "Id": "fetch-456",
                    "Name": "web-fetch",
                    "ChineseName": "网页抓取",
                    "AbstractCN": "抓取任意网页正文",
                    "Hosted": false
                  }
                ]
              }
            }
        """.trimIndent()

        val all = McpPlazaClient.parseModelScopeJson(sampleJson)
        assertEquals(2, all.size)
        assertEquals("高德地图", all[0].title)
        assertEquals("提供高德地理编码与路径规划能力", all[0].description)
        assertTrue(all[0].isHostedPersonal)
        assertEquals("https://mcp.amap.com/mcp", all[0].remotes.single().url)
        assertFalse(all[1].isHostedPersonal)

        val filtered = McpPlazaClient.parseModelScopeJson(sampleJson, query = "高德")
        assertEquals(1, filtered.size)
        assertEquals("amap-maps", filtered.single().name)
    }

    @Test
    fun parseSkillsShJsonHandlesBothSearchAndTrendingShapes() {
        val searchJson = """
            {
              "skills": [
                {
                  "id": "anthropics/skills/pdf",
                  "source": "anthropics/skills",
                  "skillId": "pdf",
                  "name": "PDF Toolkit",
                  "installs": 12450
                },
                {
                  "id": "JimLiu/baoyu-skills/translate",
                  "source": "JimLiu/baoyu-skills",
                  "skillId": "translate",
                  "name": "Baoyu Translate",
                  "installs": 3200,
                  "isOfficial": false
                }
              ]
            }
        """.trimIndent()

        val searchItems = SkillsPlazaClient.parseSkillsShJson(searchJson)
        assertEquals(2, searchItems.size)
        assertEquals("anthropics/skills", searchItems[0].sourceRepo)
        assertEquals("pdf", searchItems[0].skillId)
        assertEquals(12450L, searchItems[0].installs)
        assertTrue(searchItems[0].isOfficial)
        assertFalse(searchItems[1].isOfficial)

        val trendingArrayJson = """
            [
              {
                "id": "vercel-labs/agent-skills/react-best-practices",
                "name": "React Best Practices",
                "installs": 8900
              }
            ]
        """.trimIndent()

        val trendingItems = SkillsPlazaClient.parseSkillsShJson(trendingArrayJson)
        assertEquals(1, trendingItems.size)
        assertEquals("vercel-labs/agent-skills", trendingItems.single().sourceRepo)
        assertEquals("react-best-practices", trendingItems.single().skillId)
        assertTrue(trendingItems.single().isOfficial)
    }

    @Test
    fun parseNpmSearchJsonExtractsOpenCodePlugins() {
        val npmJson = """
            {
              "objects": [
                {
                  "package": {
                    "name": "opencode-plugin-memory",
                    "version": "0.4.2",
                    "description": "Persistent memory plugin for OpenCode",
                    "links": {
                      "npm": "https://www.npmjs.com/package/opencode-plugin-memory"
                    }
                  }
                },
                {
                  "package": {
                    "name": "opencode-plugin-git",
                    "version": "1.0.0",
                    "description": "Git helpers"
                  }
                }
              ]
            }
        """.trimIndent()

        val items = PluginsPlazaClient.parseNpmSearchJson(npmJson)
        assertEquals(2, items.size)
        assertEquals("opencode-plugin-memory", items[0].packageName)
        assertEquals("0.4.2", items[0].version)
        assertEquals("https://www.npmjs.com/package/opencode-plugin-memory", items[0].npmUrl)
        assertEquals("https://www.npmjs.com/package/opencode-plugin-git", items[1].npmUrl)
    }

    @Test
    fun curatedCatalogCountsAndTargetsMatchSpec() {
        assertEquals(11, SkillsPlazaCatalog.curatedRepos.size)
        assertEquals(5, SkillsPlazaCatalog.curatedRepos.count { it.category == SkillsPlazaCategory.OFFICIAL })
        assertEquals(6, SkillsPlazaCatalog.curatedRepos.count { it.category == SkillsPlazaCategory.CN_DEV })

        assertEquals(8, PluginsPlazaCatalog.curatedMarketplaceSources.size)
        assertTrue(
            PluginsPlazaCatalog.curatedMarketplaceSources.any {
                it.repo == "openai/plugins" && AgentKind.CODEX in it.targetAgents
            }
        )
        assertTrue(
            PluginsPlazaCatalog.curatedMarketplaceSources.any {
                it.repo == "anthropics/claude-plugins-official" && AgentKind.CLAUDE in it.targetAgents
            }
        )
        assertNull(McpPlazaClient.parseOfficialRegistryJson("{\"servers\":[]}").nextCursor)
    }

    @Test fun namedSkillNeverFallsBackToEverythingOrSuffix() {
        assertFalse(plazaSelectSkill("lint","other","other","tools/not-lint"))
        assertFalse(plazaSelectSkill(null,"other","other","tools/other"))
        assertTrue(plazaSelectSkill("lint","other","other","tools/lint/SKILL.md"))
        assertTrue(plazaSelectSkill("lint","LINT","other","tools/other"))
    }

    @Test fun noImplicitTransportOrMissingRequiredSecret() {
        val remote = McpRegistryRemote("sse","https://example.com/mcp")
        assertTrue(runCatching { McpPlazaCatalog.buildDefinitionFromRemote("a",remote) }.isFailure)
        val http = remote.copy(type="streamable-http",requiredHeaders=listOf(McpHeaderSpec("Api-Key",isRequired=true)))
        assertTrue(runCatching { McpPlazaCatalog.buildDefinitionFromRemote("a",http) }.isFailure)
        assertTrue(McpPlazaCatalog.buildDefinitionFromRemote("a",http,mapOf("Api-Key" to "ok")).assignments.isEmpty())
    }

    @Test fun npmAllowsPackagesNotFlagsCommandsOrUrls() {
        assertTrue(validPlazaNpm("@tools/my-plugin"))
        assertTrue(validPlazaNpm("opencode-test"))
        listOf("--global", "-g", "x;id", "a/b", "https://example.com", "x y", "file:/tmp/x", "../x")
            .forEach { assertFalse(it, validPlazaNpm(it)) }
    }
}
