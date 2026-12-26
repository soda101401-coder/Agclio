package ai.antigem.ui.run

import ai.antigem.data.webpreview.DesignTarget

/** User-initiated handoffs do not register a renderer or implicitly attach a manual URL. */
internal fun canHandoffRenderedWebPreview(
    owner: DesignTarget?,
    stillSelected: (DesignTarget) -> Boolean,
    documentCurrent: Boolean,
    runOwner: DesignTarget?,
    runCurrent: Boolean,
    requireRunSource: Boolean,
): Boolean = owner != null && documentCurrent && stillSelected(owner) &&
    if (runOwner == null) !requireRunSource else runCurrent && runOwner == owner
