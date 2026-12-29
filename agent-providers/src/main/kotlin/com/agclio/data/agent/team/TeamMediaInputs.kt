package com.agclio.data.agent.team

import android.content.Context
import com.agclio.data.files.AttachedFiles
import com.agclio.domain.model.ChatAttachment
import com.agclio.data.session.toSessionAttachment
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive

/** Keep native media metadata in the common Send contract; only existing physical keys are retained. */
internal fun ChatAttachment.isTeamNativeMedia(): Boolean =
    AttachedFiles.isNativeMediaMime(mimeType.orEmpty())

internal fun List<ChatAttachment>.teamNativeMediaInputs() =
    filter { it.isTeamNativeMedia() }.map { it.toSessionAttachment() }

internal fun JsonObjectBuilder.retainTeamMediaResources(context: Context, attachments: List<ChatAttachment>) {
    val keys = AttachedFiles.existingNativeMediaResourceKeys(context, attachments)
    if (keys.isNotEmpty()) put("hostResourceKeys", JsonArray(keys.map(::JsonPrimitive)))
}
