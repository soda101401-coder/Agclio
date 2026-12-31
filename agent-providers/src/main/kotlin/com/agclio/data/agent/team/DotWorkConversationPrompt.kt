package com.agclio.data.agent.team

import com.agclio.data.local.LOCAL_DEVICE_TOOL_INSTRUCTIONS

/** Adds the Work communication policy to the native turn, not the visible transcript. */
internal fun dotWorkConversationPrompt(prompt: String, pureChat: Boolean): String =
    dotWorkConversationPrompt(prompt, pureChat, firstNativeTurn = false)

internal fun dotWorkConversationPrompt(prompt: String, pureChat: Boolean, firstNativeTurn: Boolean): String =
    if (pureChat) prompt else
        "The user's latest question or correction takes priority over prior work: if addressed to you or relevant to your own active assignment, answer it or acknowledge the change visibly before continuing. " +
            "For your assigned work, acknowledge the user briefly before tools, then communicate concise, meaningful progress while working and report verified results; do not invent progress or send filler. " +
            "Remain silent on delivery-only turns when you have no useful contribution; receipt alone is not an assignment or a request for acknowledgement." +
            (if (firstNativeTurn) "\n" + LOCAL_DEVICE_TOOL_INSTRUCTIONS else "") + "\n\n" + prompt
