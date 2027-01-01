package com.agclio.ui.video

import com.agclio.core.resources.R
import android.net.Uri
import com.agclio.core.video.AspectRatio
import com.agclio.core.video.CaptionPreset
import com.agclio.core.video.CaptionStyleConfig
import com.agclio.core.video.EditPatch
import com.agclio.core.video.EditRequest
import com.agclio.core.video.EditStyle
import com.agclio.core.video.ShortFormPreset
import com.agclio.core.video.TokenKind
import com.agclio.core.video.VideoFontLibrary
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal fun VideoStudioController.toggleQuoteToken(tokenId: Int) {
    val next = state.quotedTokenIds.toMutableSet()
    if (!next.add(tokenId)) {
        next.remove(tokenId)
    }
    state = state.copy(quotedTokenIds = next)
}

internal fun VideoStudioController.clearQuotedTokens() {
    if (state.quotedTokenIds.isNotEmpty()) {
        state = state.copy(quotedTokenIds = emptySet())
    }
}

internal fun VideoStudioController.dismissSyncBanner() {
    if (state.syncBannerMessage != null) {
        state = state.copy(syncBannerMessage = null)
    }
}

internal fun VideoStudioController.toggleTokenCut(tokenId: Int, currentlyDeleted: Boolean) {
    val patch = if (currentlyDeleted) {
        EditPatch(addRestoreTokenIds = listOf(tokenId))
    } else {
        EditPatch(addCutTokenIds = listOf(tokenId))
    }
    applyPatch(patch)
}

internal fun VideoStudioController.restoreAllFillers() {
    val plan = state.plan ?: return
    val fillerIds = plan.tokens
        .filter { it.kind == TokenKind.FILLER && it.deleted }
        .map { it.id }
    if (fillerIds.isEmpty()) return
    applyPatch(
        patch = EditPatch(
            removeFillers = false,
            addRestoreTokenIds = fillerIds,
        ),
    )
}

internal fun VideoStudioController.resetEdits() {
    state = state.copy(quotedTokenIds = emptySet())
    val defaultReq = EditRequest()
    applyPatch(
        patch = EditPatch(
            shortFormPreset = ShortFormPreset.NONE,
            style = defaultReq.style,
            aspectRatio = defaultReq.aspectRatio,
            captionPreset = defaultReq.captionPreset,
            removeFillers = defaultReq.removeFillers,
            removeRetakes = defaultReq.removeRetakes,
            removePauses = defaultReq.removePauses,
            punchIn = defaultReq.punchIn,
            cutTokenIds = emptyList(),
            restoreTokenIds = emptyList(),
            replaceTerms = emptyMap(),
            tokenCorrections = emptyMap(),
            captionBreakBefore = emptySet(),
            clearOverridePauseMs = true,
            clearOverrideMinCutMs = true,
            clearOverrideMaxCaptionChars = true,
            clearRangeEdits = true,
            clearClipOps = true,
            clearAudioTracks = true,
            clearOverlays = true,
            clearPipTracks = true,
            ducking = defaultReq.ducking,
            clearCaptionFontId = true,
            clearCaptionStyle = true,
            clearCaptionTranslations = true,
            applyFontToTitles = defaultReq.applyFontToTitles,
        ),
    )
}

internal fun VideoStudioController.setAspectRatio(ratio: AspectRatio) {
    applyPatch(
        patch = EditPatch(aspectRatio = ratio),
    )
}

internal fun VideoStudioController.setCaptionPreset(preset: CaptionPreset) {
    applyPatch(
        patch = EditPatch(captionPreset = preset),
    )
}

internal fun VideoStudioController.setShowBilingualCaptions(enabled: Boolean) {
    applyPatch(
        patch = EditPatch(showBilingualCaptions = enabled),
    )
}

internal fun VideoStudioController.setCaptionTranslations(translations: Map<Int, String>) {
    applyPatch(
        patch = EditPatch(
            captionTranslations = translations,
            showBilingualCaptions = translations.isNotEmpty(),
        ),
    )
}

internal fun VideoStudioController.clearCaptionTranslations() {
    applyPatch(
        patch = EditPatch(clearCaptionTranslations = true),
    )
}

internal fun VideoStudioController.openVoiceoverWithTranslatedCaptions() {
    val captions = state.plan?.captions.orEmpty()
    val translated = captions
        .mapNotNull { cue ->
            cue.secondaryText?.trim()?.takeIf { it.isNotEmpty() }
                ?: state.request.captionTranslations[cue.index]?.trim()?.takeIf { it.isNotEmpty() }
        }
        .joinToString("\n")
    if (captions.isEmpty() || translated.lines().size != captions.size) {
        state = state.copy(errorMessage = str(R.string.video_caption_translate_incomplete))
        return
    }
    state = state.copy(
        voiceoverDraftScript = translated,
        activeSheet = VideoStudioSheet.VOICEOVER,
    )
}

internal fun VideoStudioController.refreshImportedFonts() {
    scope.launch {
        val fonts = withContext(Dispatchers.IO) { VideoFontLibrary.listFonts(appContext) }
        state = state.copy(importedFonts = fonts)
    }
}

internal fun VideoStudioController.importCaptionFont(uri: Uri) {
    if (state.isImportingFont) return
    state = state.copy(isImportingFont = true, errorMessage = null)
    scope.launch {
        val imported = withContext(Dispatchers.IO) { VideoFontLibrary.importFont(appContext, uri) }
        val fonts = withContext(Dispatchers.IO) { VideoFontLibrary.listFonts(appContext) }
        imported.onSuccess { font ->
            state = state.copy(
                importedFonts = fonts,
                isImportingFont = false,
                syncBannerMessage = str(R.string.video_caption_font_imported_fmt, font.displayName),
            )
            if (state.plan != null) {
                selectCaptionFont(font.fontId)
            }
        }.onFailure { err ->
            state = state.copy(
                importedFonts = fonts,
                isImportingFont = false,
                errorMessage = err.message ?: str(R.string.video_caption_font_import_failed),
            )
        }
    }
}

internal fun VideoStudioController.selectCaptionFont(fontId: String?) {
    val clean = fontId?.trim()?.takeIf { it.isNotEmpty() }
    applyPatch(
        patch = if (clean == null) {
            EditPatch(clearCaptionFontId = true)
        } else {
            EditPatch(captionFontId = clean)
        },
    )
}

internal fun VideoStudioController.deleteCaptionFont(fontId: String) {
    scope.launch {
        val remaining = withContext(Dispatchers.IO) { VideoFontLibrary.deleteFont(appContext, fontId) }
        val wasActive = state.plan?.captionFontId == fontId || state.request.captionFontId == fontId
        state = state.copy(importedFonts = remaining)
        if (wasActive && state.plan != null) {
            applyPatch(EditPatch(clearCaptionFontId = true))
        }
    }
}

internal fun VideoStudioController.setApplyFontToTitles(enabled: Boolean) {
    applyPatch(EditPatch(applyFontToTitles = enabled))
}

internal fun VideoStudioController.setCaptionStyle(style: CaptionStyleConfig) {
    val autoEnable = state.request.captionPreset == CaptionPreset.OFF && style.background != null
    applyPatch(
        EditPatch(
            captionPreset = if (autoEnable) CaptionPreset.CLEAN else null,
            captionStyle = style,
        ),
    )
}

internal fun VideoStudioController.setStyle(style: EditStyle) {
    applyPatch(
        patch = EditPatch(style = style),
    )
}

internal fun VideoStudioController.setRemovePauses(enabled: Boolean) {
    applyPatch(
        patch = EditPatch(removePauses = enabled),
    )
}

internal fun VideoStudioController.setRemoveFillers(enabled: Boolean) {
    applyPatch(
        patch = EditPatch(removeFillers = enabled),
    )
}

internal fun VideoStudioController.setRemoveRetakes(enabled: Boolean) {
    applyPatch(
        patch = EditPatch(removeRetakes = enabled),
    )
}

internal fun VideoStudioController.setPunchIn(enabled: Boolean) {
    applyPatch(
        patch = EditPatch(punchIn = enabled),
    )
}

internal fun VideoStudioController.setWorkspaceTab(tab: VideoStudioWorkspaceTab) {
    state = state.copy(workspaceTab = tab)
}

internal fun VideoStudioController.setShortFormPreset(preset: ShortFormPreset) {
    applyPatch(EditPatch(shortFormPreset = preset))
}

internal fun VideoStudioController.setDuckingEnabled(enabled: Boolean) {
    applyPatch(EditPatch(ducking = state.request.ducking.copy(enabled = enabled)))
}

internal fun VideoStudioController.setVoiceDenoiseEnabled(enabled: Boolean) {
    applyPatch(EditPatch(voiceDenoise = enabled))
}

internal fun VideoStudioController.setVoiceDenoiseStrength(strength: Float) {
    applyPatch(EditPatch(voiceDenoise = true, voiceDenoiseStrength = strength.coerceIn(0f, 1f)))
}
