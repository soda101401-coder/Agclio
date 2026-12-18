package ai.antigem.ui.components

import org.junit.Assert.assertEquals
import org.junit.Test

class UnifiedAttachmentAppearanceTest {
    @Test fun recognizesBareNamesInBadges() {
        assertEquals("PDF", attachmentTypeTag("report.pdf"))
        assertEquals("IMG", attachmentTypeTag("preview.PNG"))
        assertEquals("XLS", attachmentTypeTag("scores.csv"))
        assertEquals("DIFF", attachmentTypeTag("update.patch"))
        assertEquals("ZIP", attachmentTypeTag("source.tar.gz"))
    }

    @Test fun usesUrlOnlyWhenTheDisplayNameIsMissing() {
        assertEquals("DOC", attachmentTypeTag("", "https://example.com/project/notes.txt?preview=1"))
        assertEquals("PDF", attachmentTypeTag("report.pdf", "https://example.com/delivery"))
        assertEquals("IMG", attachmentTypeTag("", "C:\\project\\preview.jpg"))
        assertEquals("FILE", attachmentTypeTag("README"))
    }
}
