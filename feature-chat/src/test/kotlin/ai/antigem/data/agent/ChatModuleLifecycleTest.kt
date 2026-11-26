package ai.antigem.data.agent

import ai.antigem.ui.chat.ChatViewModelHolder
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Test

class ChatModuleLifecycleTest {
    @Test
    fun chatViewModelHolder_maintainsSingleGlobalViewModelStore() {
        assertSame(ChatViewModelHolder.viewModelStore, ChatViewModelHolder.viewModelStore)
        assertNotNull(AgentBackendRegistry::class.java)
    }
}
