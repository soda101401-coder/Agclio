package com.agclio.ui.chat

import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import com.agclio.core.resources.R
import com.agclio.data.session.displayConversationTitle
import com.agclio.domain.model.Conversation

@Composable
internal fun conversationDisplayTitle(conversation: Conversation): String =
    conversation.displayConversationTitle(
        stringResource(R.string.main_ui_new_chat_title),
        stringResource(R.string.main_ui_conversation_title),
    )
