package com.agclio.ui.chat

import com.agclio.data.agent.AgentConnection

internal fun canReconnectAcpModelPicker(nativeSessionId: String, connection: AgentConnection?): Boolean =
    nativeSessionId.isNotBlank() && connection != AgentConnection.CONNECTING && connection != AgentConnection.READY
