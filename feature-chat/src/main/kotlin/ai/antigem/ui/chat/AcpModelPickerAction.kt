package ai.antigem.ui.chat

import ai.antigem.data.agent.AgentConnection

internal fun canReconnectAcpModelPicker(nativeSessionId: String, connection: AgentConnection?): Boolean =
    nativeSessionId.isNotBlank() && connection != AgentConnection.CONNECTING && connection != AgentConnection.READY
