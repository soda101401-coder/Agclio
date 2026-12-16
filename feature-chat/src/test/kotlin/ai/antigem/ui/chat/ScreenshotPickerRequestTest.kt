package ai.antigem.ui.chat

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ScreenshotPickerRequestTest {
    private val origin = SendOriginSnapshot("same-id", "CODEX", false, "host", "/repo")
    private val target = ScreenshotDraftTarget(
        "same-id" to 2L, origin, "session", 1L, "/repo", null, null, null, null, true,
    )
    private val request = ScreenshotPickerRequest(token = "saved", target = target)

    @Test fun matchingRetainedRequestContinues() = assertTrue(request.matches("saved", target))

    @Test fun wrongOrMissingTokenAndReplacedOrMovedTargetCannotAttach() {
        assertFalse(request.matches(null, target))
        assertFalse(request.matches("different", target))
        assertFalse(request.matches("saved", target.copy(focus = "same-id" to 3L)))
        assertFalse(request.matches("saved", target.copy(createdAt = 2L)))
        assertFalse(request.matches("saved", target.copy(destination = origin.copy(workspaceUri = "/other"))))
        assertFalse(request.matches("saved", target.copy(workingDirectory = "/other")))
        assertFalse(request.matches("saved", target.copy(writable = false)))
    }
}
