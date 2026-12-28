package com.agclio.ui.chat

import com.agclio.core.resources.R
import com.agclio.data.session.OfflineOutboxEntry
import com.agclio.data.session.OutboxPhase
import com.agclio.theme.AgclioDesign
import com.agclio.ui.designsystem.DsButton
import com.agclio.ui.designsystem.DsButtonKind
import com.agclio.ui.designsystem.DsExpandableContent
import com.agclio.ui.designsystem.DsGroupedCard
import com.agclio.ui.designsystem.DsInlineHint
import com.agclio.ui.designsystem.DsInsetDivider
import com.agclio.ui.designsystem.DsStatusTone
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

/** Local durable intents are not server-queued turns. Keep them beside the
 * existing input queue, with their own labels and native receipt semantics. */
@Composable
internal fun OfflineOutboxCard(
    rows:List<OfflineOutboxEntry>,error:String?,
    onRefresh:()->Unit,onRetry:(OfflineOutboxEntry)->Unit,onCancel:(OfflineOutboxEntry)->Unit,
) {
    DsExpandableContent(expanded=rows.isNotEmpty() || error!=null,
        modifier=Modifier.fillMaxWidth().padding(horizontal=12.dp)) {
        DsGroupedCard(modifier=Modifier.padding(bottom=4.dp)) {
            Row(Modifier.fillMaxWidth().padding(horizontal=14.dp,vertical=4.dp),
                verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.SpaceBetween) {
                Text(stringResource(R.string.outbox_local_title,rows.size),style=AgclioDesign.typography.rowTitle)
                DsButton(stringResource(R.string.outbox_refresh),onRefresh,kind=DsButtonKind.TEXT)
            }
            if (error != null) {
                DsInlineHint(
                    text = error.ifBlank { stringResource(R.string.outbox_storage_error) },
                    tone = DsStatusTone.DANGER,
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 6.dp),
                )
            }
            rows.forEach { row -> key(row.intentId) {
                DsInsetDivider(startIndent=14.dp)
                Column(Modifier.fillMaxWidth().padding(horizontal=14.dp,vertical=8.dp),
                    verticalArrangement=Arrangement.spacedBy(4.dp)) {
                    Text(row.text.ifBlank { pluralStringResource(R.plurals.queued_message_attachment_count,row.attachmentCount,row.attachmentCount) },
                        style=AgclioDesign.typography.rowTitle,maxLines=2,overflow=TextOverflow.Ellipsis)
                    Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically) {
                        Text(stringResource(if(row.awaitingEditorTransfer) R.string.outbox_transfer_pending else when(row.phase){
                            OutboxPhase.PENDING->R.string.outbox_pending
                            OutboxPhase.DISPATCHING->R.string.outbox_dispatching
                            OutboxPhase.UNKNOWN->R.string.outbox_unknown
                            OutboxPhase.REJECTED->R.string.outbox_rejected
                            OutboxPhase.ACCEPTED->R.string.outbox_accepted
                        }),modifier=Modifier.weight(1f),style=AgclioDesign.typography.rowSubtitle,
                            color=MaterialTheme.colorScheme.onSurfaceVariant)
                        if(!row.awaitingEditorTransfer && row.phase in setOf(OutboxPhase.PENDING,OutboxPhase.REJECTED)) {
                            DsButton(stringResource(R.string.outbox_retry),{onRetry(row)},kind=DsButtonKind.TEXT)
                            DsButton(stringResource(R.string.outbox_cancel),{onCancel(row)},kind=DsButtonKind.TEXT)
                        } else if(!row.awaitingEditorTransfer && row.phase == OutboxPhase.UNKNOWN) {
                            DsButton(stringResource(R.string.outbox_cancel),{onCancel(row)},kind=DsButtonKind.TEXT)
                        }
                    }
                    val rowError = row.error?.trim()?.takeIf { it.isNotEmpty() }
                    if (rowError != null && row.phase in setOf(
                            OutboxPhase.PENDING,
                            OutboxPhase.ACCEPTED,
                            OutboxPhase.REJECTED,
                            OutboxPhase.UNKNOWN,
                        )
                    ) {
                        val isErrorPhase = row.phase in setOf(OutboxPhase.REJECTED, OutboxPhase.UNKNOWN)
                        Text(
                            text = rowError,
                            style = AgclioDesign.typography.rowSubtitle,
                            color = if (isErrorPhase) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }}
        }
    }
}
