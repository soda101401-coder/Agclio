package ai.antigem.ui.chat

import ai.antigem.ui.team.DotWorkProfile
import ai.antigem.ui.team.TeamDotConfig
import ai.antigem.ui.team.TeamDotEffortPolicy
import ai.antigem.ui.team.agentDisplayName
import ai.antigem.ui.team.buildDotSoloSystemContext

internal fun ChatViewModel.sendCascadedVoiceTurn(
    content: String,
    directive: String?,
    dot: TeamDotConfig?,
    transactionId:String?=null,
    onBound:(String)->Unit={},
): Boolean = sendMessageImpl(
    content = content,
    voiceTurn = PhoneCallTurn(directive,transactionId,onBound),
    contextMode = if (dot == null) ChatViewModel.ChatContextMode.STANDARD else ChatViewModel.ChatContextMode.DOT_IM,
    dotSystemContext = dot?.let {
        buildDotSoloSystemContext(
            config = it,
            enabledPool = enabledAgents.value.ifEmpty { setOf(newChatAgent.value) }.joinToString { agentDisplayName(it) },
            isComplex = TeamDotEffortPolicy.isComplexTaskPrompt(content),
        )
    },
    dotDisableTools = dot?.dotWorkProfile == DotWorkProfile.PURE_CHAT,
) == SendMessageResult.SUBMITTED
