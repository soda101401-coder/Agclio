package com.agclio.data.agent.team

/** Adds the Work communication policy to the native turn, not the visible transcript. */
internal fun dotWorkConversationPrompt(prompt: String, pureChat: Boolean): String =
    if (pureChat) prompt else
        "The user's latest question or correction takes priority over peer work. " +
            "If acting or replying, acknowledge the user briefly before tools, then communicate concise, meaningful progress while working and report verified results. " +
            "Answer new user questions promptly; do not invent progress or send filler. " +
            "Remain silent on delivery-only turns when you have no useful contribution.\n\n" + prompt
