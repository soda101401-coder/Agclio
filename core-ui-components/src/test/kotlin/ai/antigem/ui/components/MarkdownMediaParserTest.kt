package ai.antigem.ui.components

import org.junit.Assert.assertEquals
import org.junit.Test

class MarkdownMediaParserTest {

    @Test
    fun parsesHtmlAudioWithSrcAttribute() {
        val md = """<audio controls src="https://example.com/voice.mp3" title="Voice Memo"></audio>"""
        assertEquals(
            listOf(MarkdownBlock.Audio(alt = "Voice Memo", url = "https://example.com/voice.mp3")),
            parseMarkdownBlocks(md)
        )
    }

    @Test
    fun parsesHtmlAudioWithNestedSourceTag() {
        val singleLine = """<audio><source src="clip.wav" type="audio/wav"></audio>"""
        assertEquals(
            listOf(MarkdownBlock.Audio(alt = "", url = "clip.wav")),
            parseMarkdownBlocks(singleLine)
        )

        val multiLine = """
            <audio controls title="Podcast Episode">
              <source src="https://example.com/ep1.m4a" type="audio/mp4">
            </audio>
        """.trimIndent()
        assertEquals(
            listOf(MarkdownBlock.Audio(alt = "Podcast Episode", url = "https://example.com/ep1.m4a")),
            parseMarkdownBlocks(multiLine)
        )
    }

    @Test
    fun parsesStandaloneMarkdownAudioFilesAndDataUri() {
        val md = """
            ![Voice](clip.mp3)
            ![Song](https://example.com/a.wav)
            ![Memo](file:///storage/emulated/0/voice.m4a?t=12)
            ![Ogg](tracks/a.ogg)
            ![Oga](tracks/b.oga)
            ![Opus](tracks/c.opus)
            ![Flac](tracks/d.flac)
            ![Aac](tracks/e.aac)
            ![Inline](data:audio/mpeg;base64,SUQzAw==)
        """.trimIndent()

        assertEquals(
            listOf(
                MarkdownBlock.Audio(alt = "Voice", url = "clip.mp3"),
                MarkdownBlock.Audio(alt = "Song", url = "https://example.com/a.wav"),
                MarkdownBlock.Audio(alt = "Memo", url = "file:///storage/emulated/0/voice.m4a?t=12"),
                MarkdownBlock.Audio(alt = "Ogg", url = "tracks/a.ogg"),
                MarkdownBlock.Audio(alt = "Oga", url = "tracks/b.oga"),
                MarkdownBlock.Audio(alt = "Opus", url = "tracks/c.opus"),
                MarkdownBlock.Audio(alt = "Flac", url = "tracks/d.flac"),
                MarkdownBlock.Audio(alt = "Aac", url = "tracks/e.aac"),
                MarkdownBlock.Audio(alt = "Inline", url = "data:audio/mpeg;base64,SUQzAw=="),
            ),
            parseMarkdownBlocks(md)
        )
    }

    @Test
    fun parsesMkvVideoFiles() {
        val md = """
            ![Clip](demo.mkv)
            ![Remote](https://example.com/movie.mkv?token=abc)
        """.trimIndent()

        assertEquals(
            listOf(
                MarkdownBlock.Video(alt = "Clip", url = "demo.mkv"),
                MarkdownBlock.Video(alt = "Remote", url = "https://example.com/movie.mkv?token=abc"),
            ),
            parseMarkdownBlocks(md)
        )
    }

    @Test
    fun keepsRegularImagesAsImageAndPlainAudioLinksAsParagraph() {
        val md = """
            ![Photo](https://example.com/pic.png)
            ![Local](images/photo.jpg)
            ![DataImg](data:image/png;base64,iVBORw0KGgo=)

            [Download audio](clip.mp3)
        """.trimIndent()

        assertEquals(
            listOf(
                MarkdownBlock.Image(alt = "Photo", url = "https://example.com/pic.png"),
                MarkdownBlock.Image(alt = "Local", url = "images/photo.jpg"),
                MarkdownBlock.Image(alt = "DataImg", url = "data:image/png;base64,iVBORw0KGgo="),
                MarkdownBlock.Paragraph("[Download audio](clip.mp3)"),
            ),
            parseMarkdownBlocks(md)
        )
    }
}
