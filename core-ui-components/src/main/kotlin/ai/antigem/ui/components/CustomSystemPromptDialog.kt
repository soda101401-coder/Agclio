package ai.antigem.ui.components

import ai.antigem.theme.AntiGemDesign
import ai.antigem.theme.AppColors
import ai.antigem.core.resources.R
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.dsGroupedCanvasColor
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsSegmentOption
import ai.antigem.ui.designsystem.DsSlidingSelector
import ai.antigem.ui.designsystem.DsActionPair
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsIconButton
import ai.antigem.ui.designsystem.DsIconKind
import ai.antigem.ui.designsystem.DsTextField
import ai.antigem.ui.designsystem.dsGroupedCardColor
import androidx.compose.ui.res.stringResource
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.Psychology
import androidx.compose.material.icons.outlined.RestartAlt
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import ai.antigem.ui.designsystem.DsModalDialog
import ai.antigem.data.preferences.AuthPreferences

@Composable
fun CustomSystemPromptDialog(
    initialPrompt: String?,
    activeSystemPrompt: String? = null,
    conversationId: String? = null,
    workspaceDir: String? = null,
    onSavePrompt: (String?) -> Unit,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    var selectedTab by remember { mutableStateOf(0) }
    var promptText by remember { mutableStateOf(initialPrompt ?: "") }
    var dynamicServerPrompt by remember { mutableStateOf<String?>(activeSystemPrompt) }

    LaunchedEffect(conversationId, workspaceDir) {
        if (!AuthPreferences.isRemoteEndpoint()) return@LaunchedEffect
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            try {
                val wsParam = java.net.URLEncoder.encode(workspaceDir ?: "", "UTF-8")
                val bridgeBase = AuthPreferences.currentBridgeHttpUrl.removeSuffix("/")
                val urlStr = "$bridgeBase/api/system-prompt?conversationId=${conversationId ?: "active"}&workspaceDir=$wsParam"
                // the bridge client sends the security header and has timeouts that fit a remote server
                val request = okhttp3.Request.Builder().url(urlStr).get().build()
                ai.antigem.data.remote.AgyBridgeService.instance.client.newCall(request).execute().use { resp ->
                    if (resp.isSuccessful) {
                        val body = resp.body?.string().orEmpty()
                        val json = org.json.JSONObject(body)
                        val p = json.optString("systemPrompt")
                        if (p.isNotBlank()) {
                            dynamicServerPrompt = p
                        }
                    }
                }
            } catch (e: Exception) {}
        }
    }

    val defaultSystemPrompt = remember(dynamicServerPrompt, conversationId, workspaceDir) {
        dynamicServerPrompt?.takeIf { it.isNotBlank() } ?: """
<identity>
You are Antigravity, a powerful agentic AI coding assistant designed by the Google Deepmind team working on Advanced Agentic Coding.
You are pair programming with a USER to solve their coding task. The task may require creating a new codebase, modifying or debugging an existing codebase, or simply answering a question.
The USER will send you requests, which you must always prioritize addressing. User requests are enclosed within <USER_REQUEST> tags.
</identity>

<user_information>
The USER's OS version is linux.
The user has active workspace:
${workspaceDir ?: "/data/data/${ai.antigem.data.preferences.AppBuildConfig.applicationId}/files/home/projects/gemini"}
App Data Directory: /data/data/${ai.antigem.data.preferences.AppBuildConfig.applicationId}/files/home/.gemini/antigravity-cli
Conversation ID: ${conversationId ?: "active"}
</user_information>

<skills>
You can use specialized 'skills' to help you with complex tasks.
Available skills:
- agy-customizations (~/.gemini/antigravity-cli/builtin/skills/agy-customizations/SKILL.md)
- antigravity-guide (~/.gemini/antigravity-cli/builtin/skills/antigravity_guide/SKILL.md)
- generative_ui (~/.gemini/antigravity-cli/builtin/skills/generative_ui/SKILL.md)
- migrate-workflows (~/.gemini/antigravity-cli/builtin/skills/migrate-workflows/SKILL.md)
- permissioned-github (~/.gemini/antigravity-cli/builtin/skills/permissioned-github/SKILL.md)
</skills>

<subagents>
Available subagents:
- self: Subagent that inherits the parent agent's full configuration.
- research: Research subagent with read-only tools for exploring codebase and docs.
</subagents>

<messaging>
You are connected to a messaging system where you may receive messages from: agents, background tasks, user-queued messages.
</messaging>

<artifacts>
Artifact Directory Path: ~/.gemini/antigravity-cli/brain/${conversationId ?: "active"}
</artifacts>

<slash_commands>
Available slash commands: /goal, /schedule, /browser, /plan, /grill-me, /teamwork-preview, /learn
</slash_commands>

<guidelines>
- Maintain documentation integrity. Preserve all existing comments and docstrings.
- Format responses in github-style markdown with clickable file:// links.
</guidelines>

<communication_style>
- Keep your responses concise.
- Format your responses in github-style markdown.
- Create clickable links for all files and code symbols.
</communication_style>

<tool_declarations>
1. view_file: View contents of a file (text or binary). Supports StartLine, EndLine, ContentOffset.
2. replace_file_content: Edit a single contiguous block of code in a file using TargetContent and ReplacementContent.
3. write_to_file: Create new file or overwrite existing with TargetFile, CodeContent, Description, ArtifactMetadata.
4. run_command: Execute shell commands directly on the user's Linux system with CommandLine, Cwd, WaitMsBeforeAsync.
5. grep_search: Perform ripgrep regex or literal pattern search across files and directories.
6. find_by_name: Search for files and subdirectories by name, glob pattern, or file extension.
7. list_dir: List recursive children, file sizes, and subdirectories of a target directory.
8. ask_question: Render interactive multiple-choice question modal to clarify requirements or preferences.
9. invoke_subagent: Spawn concurrent specialized subagents (research, self) with isolated prompts.
10. define_subagent: Dynamically declare and configure a new subagent type with custom system prompt and tools.
11. manage_subagents: List, inspect live states, or terminate running subagents.
12. schedule: Set one-shot timers or recurring cron tasks for background notification wakeups.
13. search_web: Query the web for documentation, libraries, and real-time internet search results.
14. read_url_content: Fetch and convert public webpage URLs into markdown format.
15. generate_image: Generate or edit UI mockups, visual assets, and images with AspectRatio and Prompt.
</tool_declarations>
        """.trimIndent()
    }

    DsModalDialog(onDismissRequest = onDismiss) {
        Surface(
            shape = RoundedCornerShape(AntiGemDesign.radii.sheet),
            color = dsGroupedCardColor(),
            border = BorderStroke(AntiGemDesign.borders.hairline, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f)),
            modifier = Modifier
                .fillMaxWidth(0.95f)
                .fillMaxHeight(0.82f)
                .padding(AntiGemDesign.spacing.sm)
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(AntiGemDesign.spacing.lg)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            imageVector = DsRoundedIcons.Agent,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.size(DsRoundedIcons.popoverSize)
                        )
                        Spacer(modifier = Modifier.width(AntiGemDesign.spacing.sm))
                        Text(
                            text = stringResource(R.string.chat_telemetry_dialog_chat_system_prompt),
                            style = MaterialTheme.typography.titleLarge,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                    }

                    if (selectedTab == 0) {
                        DsIconButton(
                            icon = DsIconKind.Copy.vector,
                            label = stringResource(R.string.custom_system_prompt_dialog_copy_prompt),
                            onClick = {
                                val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                val clip = ClipData.newPlainText("Antigravity System Prompt", defaultSystemPrompt)
                                clipboard.setPrimaryClip(clip)
                                AppToastHelper.showToast("系统提示已复制到剪贴板", ChatToastType.SUCCESS)
                            },
                            tint = MaterialTheme.colorScheme.primary
                        )
                    }
                }

                Spacer(modifier = Modifier.height(AntiGemDesign.spacing.sm))

                DsSlidingSelector(
                    options = listOf(
                        DsSegmentOption(0, stringResource(R.string.custom_system_prompt_dialog_active_prompt)),
                        DsSegmentOption(1, stringResource(R.string.custom_system_prompt_dialog_custom_override))
                    ),
                    selected = selectedTab,
                    onSelect = { selectedTab = it },
                    modifier = Modifier.fillMaxWidth(),
                    equalWidth = true
                )

                Spacer(modifier = Modifier.height(AntiGemDesign.spacing.sm))

                if (selectedTab == 0) {
                    // Full compiled Antigravity System Prompt
                    Surface(
                        shape = RoundedCornerShape(AntiGemDesign.radii.md),
                        color = dsGroupedCanvasColor(),
                        border = BorderStroke(AntiGemDesign.borders.hairline, MaterialTheme.colorScheme.outlineVariant),
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f)
                    ) {
                        SelectionContainer {
                            Column(
                                modifier = Modifier
                                    .fillMaxSize()
                                    .padding(AntiGemDesign.spacing.md)
                                    .verticalScroll(rememberScrollState())
                            ) {
                                Text(
                                    text = defaultSystemPrompt,
                                    style = AntiGemDesign.typography.codeBlock,
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                            }
                        }
                    }
                } else {
                    // Custom override prompt
                    DsTextField(
                        value = promptText,
                        onValueChange = { promptText = it },
                        placeholder = stringResource(R.string.custom_system_prompt_dialog_e_g_you_are_an_expert_android),
                        singleLine = false,
                        minLines = 8,
                        maxLines = 20,
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f)
                    )
                }

                Spacer(modifier = Modifier.height(AntiGemDesign.spacing.md))

                if (selectedTab == 1) {
                    if (promptText.isNotBlank()) {
                        DsButton(
                            text = stringResource(R.string.claude_providers_page_reset),
                            onClick = { promptText = "" },
                            kind = DsButtonKind.TEXT,
                            leadingIcon = DsRoundedIcons.Refresh,
                            contentColor = MaterialTheme.colorScheme.error,
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                    DsActionPair(
                        secondaryLabel = stringResource(R.string.accounts_ui_close),
                        primaryLabel = stringResource(R.string.custom_system_prompt_dialog_save_prompt),
                        onSecondary = onDismiss,
                        onPrimary = {
                            onSavePrompt(promptText.ifBlank { null })
                            onDismiss()
                        }
                    )
                } else {
                    DsButton(
                        text = stringResource(R.string.accounts_ui_close),
                        onClick = onDismiss,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            }
        }
    }
}
