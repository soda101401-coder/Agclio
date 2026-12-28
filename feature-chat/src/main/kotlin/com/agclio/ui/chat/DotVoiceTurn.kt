package com.agclio.ui.chat

import com.agclio.ui.team.DotWorkProfile
import com.agclio.ui.team.TeamDotConfig
import com.agclio.ui.team.TeamDotEffortPolicy
import com.agclio.ui.team.agentDisplayName
import com.agclio.ui.team.buildDotSoloSystemContext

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
