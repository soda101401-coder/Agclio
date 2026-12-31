package com.agclio.data.agent

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.agclio.data.session.PendingApprovalNotificationBridge.Decision
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Non-exported receiver handling inline `Allow Once` / `Reject` taps from
 * [AgentApprovalNotification] without trampoline Activity launches.
 *
 * Uses [goAsync] with a bounded timeout so async Rust bridge approval POSTs complete
 * reliably before Android reclaims the broadcast receiver.
 */
class AgentApprovalActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != AgentApprovalNotification.ACTION_DECIDE) return
        val conversationId = intent.getStringExtra(AgentApprovalNotification.EXTRA_CONVERSATION_ID)
            ?.takeIf { it.isNotBlank() } ?: return
        val requestId = intent.getStringExtra(AgentApprovalNotification.EXTRA_REQUEST_ID)
            ?.takeIf { it.isNotBlank() } ?: return
        val alertIdentity = intent.getStringExtra(AgentApprovalNotification.EXTRA_ALERT_IDENTITY)
            ?.takeIf { it.isNotBlank() } ?: return
        val rawDecision = intent.getStringExtra(AgentApprovalNotification.EXTRA_DECISION) ?: return
        val decision = when (rawDecision) {
            Decision.ALLOW_ONCE.name -> Decision.ALLOW_ONCE
            Decision.REJECT.name -> Decision.REJECT
            else -> return
        }

        val pendingResult = goAsync()
        val appContext = context.applicationContext
        receiverScope.launch {
            try {
                withTimeoutOrNull(DISPATCH_TIMEOUT_MS) {
                    AgentApprovalNotification.resolveFromNotification(
                        context = appContext,
                        conversationId = conversationId,
                        requestId = requestId,
                        alertIdentity = alertIdentity,
                        decision = decision,
                    )
                }
            } finally {
                pendingResult.finish()
            }
        }
    }

    companion object {
        private const val DISPATCH_TIMEOUT_MS = 8_000L
        private val receiverScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }
}
