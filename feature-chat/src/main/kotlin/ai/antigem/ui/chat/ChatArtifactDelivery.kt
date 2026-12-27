package ai.antigem.ui.chat

import ai.antigem.data.files.FileKinds
import ai.antigem.data.files.FileOpener
import ai.antigem.data.local.RustPublicServices
import ai.antigem.data.session.ArtifactDeliveryRoute
import ai.antigem.data.session.artifactDeliveryScope
import ai.antigem.core.resources.R
import androidx.compose.ui.res.stringResource
import ai.antigem.domain.model.Conversation
import ai.antigem.domain.model.StructuredBlock
import ai.antigem.ui.components.ArtifactDeliveryCard
import ai.antigem.ui.components.FileLinkHandler
import ai.antigem.ui.components.VerifiedDeliveryFile
import android.net.Uri
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.FileProvider
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
internal fun ChatArtifactDelivery(
    viewModel: ChatViewModel,
    conversation: Conversation?,
    messageId: String,
    block: StructuredBlock.ArtifactDelivery,
    links: FileLinkHandler,
) {
    if (!block.userFacing || block.status != ai.antigem.domain.model.ExecutionState.SUCCESS) return
    val attachment = block.nativeAttachment
    if (attachment == null && !block.requiresWorkspaceVerification) {
        ArtifactDeliveryCard(block = block, onOpenUri = links.onOpenFile)
        return
    }

    val backend = viewModel.backendRegistry.rustBackendFor(conversation) ?: return
    val access = backend.artifactDeliveryScope(messageId, block) ?: return
    val unavailableLabel = when (access.route) {
        ArtifactDeliveryRoute.AGY_CLOUD_REFERENCE -> stringResource(R.string.agclio_delivery_cloud_unavailable)
        ArtifactDeliveryRoute.AGY_REMOTE_REFERENCE -> stringResource(R.string.agclio_delivery_remote_unavailable)
        else -> null
    }
    if (unavailableLabel != null) {
        ArtifactDeliveryCard(block = block, verifiedOwner = access.ownerToken, unavailableLabel = unavailableLabel)
        return
    }
    val context = LocalContext.current
    val shownFile by androidx.compose.runtime.key(access.ownerToken, block) {
        produceState<Pair<File, Long>?>(null) {
            if (access.route == ArtifactDeliveryRoute.LOCAL_WORKSPACE && access.isCurrent()) {
                val file = withContext(Dispatchers.IO) {
                    RustPublicServices.sharedReadableFile(block.uri)?.let { it to it.length() }
                }
                if (access.isCurrent()) value = file
            }
        }
    }
    val workspaceFile = shownFile?.first
    // Neither unverified DSH references nor a missing file can masquerade as available output.
    if (block.requiresWorkspaceVerification && workspaceFile == null) return

    ArtifactDeliveryCard(
        block = block,
        verifiedSize = shownFile?.second,
        verifiedOwner = access.ownerToken,
        loadVerifiedFile = load@{
            val current = { access.isCurrent() && viewModel.currentConversation.value?.let { live ->
                live.id == conversation?.id && viewModel.backendRegistry.rustBackendFor(live) === backend
            } == true }
            if (!current()) return@load null
            if (attachment != null) {
                val liveAttachment = access.currentNativeAttachment() ?: return@load null
                val local = backend.readAttachmentPreview(liveAttachment) ?: return@load null
                val uri = local.localUri?.let(Uri::parse)?.takeIf { it.scheme == "content" } ?: return@load null
                VerifiedDeliveryFile(uri, local.mimeType ?: FileKinds.mimeOf(block.name), local.size, current)
            } else {
                if (access.route != ArtifactDeliveryRoute.LOCAL_WORKSPACE) return@load null
                val file = withContext(Dispatchers.IO) { if (current()) RustPublicServices.sharedReadableFile(block.uri) else null }
                    ?.takeIf { current() && it == workspaceFile } ?: return@load null
                // Use the existing scoped Rust read to materialize a fresh Android cache file.
                // Do not grant another app a live share of an Agent-writable workspace path.
                val copy = FileOpener.materializeScoped(
                    context, file.absolutePath, homeMarker = null, size = shownFile?.second ?: -1L,
                    editorScope = RustPublicServices.editorConnectionScope(),
                ).getOrNull()?.takeIf { current() } ?: return@load null
                val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", copy)
                VerifiedDeliveryFile(uri, FileKinds.mimeOf(block.name), withContext(Dispatchers.IO) { copy.length() }, current)
            }
        },
        onShareVerifiedFile = { uri ->
            FileOpener.share(context, listOf(uri to block.name))?.let { message ->
                ai.antigem.ui.components.AppToastHelper.showToast(message, ai.antigem.ui.components.ChatToastType.ERROR)
            }
        },
    )
}
