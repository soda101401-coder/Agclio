package com.agclio.ui.components

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.util.Log
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHostState
import androidx.core.content.FileProvider
import com.agclio.data.remote.AgyHubClient
import com.agclio.domain.chat.AgyTrajectoryArchiveCodec
import com.agclio.domain.model.ChatMessage
import com.agclio.domain.model.MessageRole
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.BufferedReader
import java.io.File
import java.io.InputStream
import java.io.InputStreamReader
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Export and sharing use the same message-selection and legacy AGY fallback.
 * Preserve raw steps for native archive compatibility; text exports consume only messages.
 */
internal suspend fun resolveConversationExportContent(
    context: Context,
    conversationId: String,
    activeMessages: List<ChatMessage>?,
    allowAgyFallback: Boolean,
    agyHubClient: AgyHubClient
): Pair<List<String>?, List<ChatMessage>>? {
    if (!allowAgyFallback || !activeMessages.isNullOrEmpty()) {
        return null to activeMessages.orEmpty()
    }
    val fallbackRes = AgyTrajectoryArchiveCodec.loadTrajectoryFallback(agyHubClient, conversationId)
    if (fallbackRes.isFailure) {
        withContext(Dispatchers.Main) {
            AppToastHelper.showToast(
                context.getString(com.agclio.core.resources.R.string.conversation_export_failed_load, fallbackRes.exceptionOrNull()?.message.orEmpty()),
                ChatToastType.ERROR
            )
        }
        return null
    }
    val fallback = fallbackRes.getOrThrow()
    return fallback.stepJsonEntries to fallback.messages
}

data class SharedConversationData(
    val title: String,
    val conversationId: String,
    val exportedAt: String,
    val modelId: String = "gemini",
    val messages: List<ChatMessage>,
    val rawStepCount: Int = 0
)

/** The retired raw protobuf format cannot be decoded as JSON. */
class UnsupportedLegacyConversationArchiveException :
    IllegalArgumentException("Legacy protobuf trajectory archive is not supported")

object ConversationShareHelper {
    private const val TAG = "ConversationShare"

    suspend fun shareConversation(
        context: Context,
        conversationId: String,
        title: String,
        activeMessages: List<ChatMessage>? = null,
        agyHubClient: AgyHubClient = AgyHubClient(),
        snackbarHostState: SnackbarHostState? = null,
        allowAgyFallback: Boolean = true
    ) = withContext(Dispatchers.IO) {
        try {
            // Prefer the complete native archive; remote servers retain their legacy transport.
            val bridgeArchiveRes = if (allowAgyFallback)
                com.agclio.data.remote.AgyBridgeService.instance.downloadConversationArchive(conversationId) else null
            val (bytes, fileName) = if (bridgeArchiveRes?.isSuccess == true && bridgeArchiveRes.getOrNull()?.bytes?.isNotEmpty() == true) {
                val res = bridgeArchiveRes.getOrThrow()
                Pair(res.bytes, res.filename)
            } else {
                // Fallback to client-side trajectory assembly if bridge server is unreachable.
                val (rawSteps, messages) = resolveConversationExportContent(
                    context, conversationId, activeMessages, allowAgyFallback, agyHubClient
                ) ?: return@withContext

                if (messages.isEmpty()) {
                    withContext(Dispatchers.Main) {
                        AppToastHelper.showToast(context.getString(com.agclio.core.resources.R.string.conversation_share_no_messages), ChatToastType.INFO)
                    }
                    return@withContext
                }

                val sanitizedTitle = title.replace(Regex("[^a-zA-Z0-9._-]"), "_").take(40).ifBlank { "conversation" }
                val timeStamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
                val fn = "${sanitizedTitle}_${timeStamp}.antigem"
                val content = generateAntigemJsonl(title, conversationId, rawSteps, messages)
                Pair(content.toByteArray(Charsets.UTF_8), fn)
            }

            // 1. Auto-save the explicitly shared conversation to Downloads/Agclio/Exports
            val savedFileName = saveToDownloadsExports(context, fileName, bytes)

            // 2. Save a copy to cache for sharing via FileProvider
            val cacheDir = File(context.cacheDir, "shared_chats")
            if (!cacheDir.exists()) cacheDir.mkdirs()
            val shareFile = File(cacheDir, fileName)
            shareFile.writeBytes(bytes)

            val shareUri = try {
                FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", shareFile)
            } catch (e: Exception) {
                Log.e(TAG, "FileProvider error: ${e.message}", e)
                Uri.fromFile(shareFile)
            }

            withContext(Dispatchers.Main) {
                launchShareChooser(context, shareUri, title)

                if (savedFileName == null) return@withContext
                if (snackbarHostState != null) {
                    kotlinx.coroutines.CoroutineScope(Dispatchers.Main).launch {
                        snackbarHostState.showSnackbar(
                            message = context.getString(com.agclio.core.resources.R.string.conversation_export_saved, savedFileName),
                            duration = SnackbarDuration.Short
                        )
                    }
                } else {
                    AppToastHelper.showToast(context.getString(com.agclio.core.resources.R.string.conversation_export_saved, savedFileName), ChatToastType.SUCCESS)
                }
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Share failed: ${e.message}", e)
            withContext(Dispatchers.Main) {
                AppToastHelper.showToast(context.getString(com.agclio.core.resources.R.string.conversation_share_error, e.message.orEmpty()), ChatToastType.ERROR)
            }
        }
    }

    private fun launchShareChooser(context: Context, uri: Uri, title: String) {
        try {
            val shareIntent = Intent(Intent.ACTION_SEND).apply {
                type = "application/octet-stream"
                putExtra(Intent.EXTRA_STREAM, uri)
                putExtra(Intent.EXTRA_SUBJECT, "$title (Agclio Trajectory)")
                putExtra(Intent.EXTRA_TEXT, "Agclio 聊天轨迹：$title")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            val chooser = Intent.createChooser(shareIntent, context.getString(com.agclio.core.resources.R.string.conversation_share_chooser_title)).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(chooser)
        } catch (e: Exception) {
            Log.w(TAG, "Failed to launch share chooser: ${e.message}")
            AppToastHelper.showToast(context.getString(com.agclio.core.resources.R.string.conversation_share_no_chooser), ChatToastType.ERROR)
        }
    }

    private suspend fun saveToDownloadsExports(context: Context, fileName: String, bytes: ByteArray): String? =
        try {
            writePublicDownload(context, fileName, "application/octet-stream", export = true) { out ->
                out.write(bytes)
                out.flush()
            }?.displayName
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Failed saving to Downloads/Agclio/Exports: ${e.message}", e)
            null
        }

    internal fun generateAntigemJsonl(
        title: String,
        conversationId: String,
        encodedSteps: List<String>?,
        messages: List<ChatMessage>
    ): String {
        val sb = StringBuilder()
        val dateStr = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US)
            .apply { timeZone = TimeZone.getTimeZone("UTC") }
            .format(Date())

        // Header Line
        val header = JSONObject().apply {
            put("version", if (encodedSteps.isNullOrEmpty()) 1 else 2)
            put("format", "antigem_trajectory")
            put("title", title)
            put("conversation_id", conversationId)
            put("exported_at", dateStr)
            put("step_count", encodedSteps?.size ?: messages.size)
        }
        sb.append(header.toString()).append("\n")

        if (!encodedSteps.isNullOrEmpty()) {
            encodedSteps.forEachIndexed { idx, stepJson ->
                val lineObj = JSONObject().apply {
                    put("type", "step_json")
                    put("index", idx)
                    put("data", stepJson)
                }
                sb.append(lineObj.toString()).append("\n")
            }
        } else {
            for (msg in messages) {
                val lineObj = JSONObject().apply {
                    put("type", "chat_message")
                    put("id", msg.id)
                    put("role", msg.role.name)
                    put("content", msg.content)
                    put("createdAt", msg.createdAt)
                }
                sb.append(lineObj.toString()).append("\n")
            }
        }

        return sb.toString()
    }

    /**
     * Parses an incoming .antigem or .jsonl stream into SharedConversationData.
     */
    fun parseSharedConversation(inputStream: InputStream): SharedConversationData {
        val reader = BufferedReader(InputStreamReader(inputStream, Charsets.UTF_8))
        var title = "分享的对话"
        var conversationId = "shared_${System.currentTimeMillis()}"
        var exportedAt = ""
        val encodedSteps = mutableListOf<String>()
        var legacyProtoSteps = false
        val fallbackMessages = mutableListOf<ChatMessage>()

        reader.useLines { lines ->
            for (line in lines) {
                val trimmed = line.trim()
                if (trimmed.isEmpty()) continue
                try {
                    val json = JSONObject(trimmed)
                    if (json.optString("format") == "antigem_trajectory" || json.has("version")) {
                        title = json.optString("title", title)
                        conversationId = json.optString("conversation_id", conversationId)
                        exportedAt = json.optString("exported_at", "")
                        continue
                    }

                    val type = json.optString("type")
                    if (type == "proto_step") {
                        legacyProtoSteps = true
                    } else if (type == "step_json" && json.has("data")) {
                        encodedSteps.add(json.getString("data"))
                    } else if (type == "chat_message" || json.has("role")) {
                        val id = json.optString("id", "msg_${System.currentTimeMillis()}_${fallbackMessages.size}")
                        val roleStr = json.optString("role", "ASSISTANT")
                        val role = try { MessageRole.valueOf(roleStr) } catch (_: Exception) { MessageRole.ASSISTANT }
                        val content = json.optString("content", json.optString("text", ""))
                        val createdAt = json.optLong("createdAt", json.optLong("timestamp", System.currentTimeMillis()))
                        fallbackMessages.add(
                            ChatMessage(
                                id = id,
                                conversationId = conversationId,
                                role = role,
                                content = content,
                                createdAt = createdAt
                            )
                        )
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "Error parsing jsonl line: ${e.message}")
                }
            }
        }

        // Version 1 was also used by protobuf-only archives. They have no
        // readable transcript without the retired codec; never report an empty import as success.
        val messages = if (legacyProtoSteps) {
            if (fallbackMessages.isEmpty()) throw UnsupportedLegacyConversationArchiveException()
            fallbackMessages
        } else if (encodedSteps.isNotEmpty()) {
            AgyTrajectoryArchiveCodec.decodeJsonStepsToMessages(encodedSteps, conversationId)
                .ifEmpty { fallbackMessages }
        } else {
            fallbackMessages
        }

        return SharedConversationData(
            title = title,
            conversationId = conversationId,
            exportedAt = exportedAt,
            messages = messages,
            rawStepCount = encodedSteps.size
        )
    }
}
