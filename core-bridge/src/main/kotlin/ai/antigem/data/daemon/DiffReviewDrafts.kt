package ai.antigem.data.daemon

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Local unsent drafts, addressed to the exact originating conversation. */
object DiffReviewDrafts {
    private val revision = MutableStateFlow(0L)
    val changes = revision.asStateFlow()

    @Synchronized
    fun offer(context: Context, conversationId: String, text: String) {
        require(conversationId.isNotBlank() && text.isNotBlank())
        val store = store(context)
        val combined = listOfNotNull(store.getString(conversationId, null), text).joinToString("\n\n")
        store.edit().putString(conversationId, combined).apply()
        revision.value++
    }

    @Synchronized
    fun consume(context: Context, conversationId: String, receive: (String) -> Unit) {
        val store = store(context)
        val text = store.getString(conversationId, null) ?: return
        receive(text)
        store.edit().remove(conversationId).apply()
    }

    private fun store(context: Context) = context.getSharedPreferences("ide_diff_review_pending", Context.MODE_PRIVATE)
}
