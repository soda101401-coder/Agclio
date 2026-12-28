package com.agclio.data.files

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import org.junit.Assert.*
import org.junit.Test

class ImageShrinkerTest {
    @Test
    fun sniffMimeTypeDetectsCommonContainersAndIgnoresUnknownBytes() {
        assertEquals(
            "image/png",
            ImageContainerGuard.sniffMimeType(
                byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 0x00),
            ),
        )
        assertEquals(
            "image/jpeg",
            ImageContainerGuard.sniffMimeType(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte())),
        )
        assertEquals("image/gif", ImageContainerGuard.sniffMimeType("GIF89a\u0001\u0000".toByteArray(Charsets.US_ASCII)))
        assertEquals("image/webp", ImageContainerGuard.sniffMimeType("RIFF\u0024\u0000\u0000\u0000WEBPVP8 ".toByteArray(Charsets.US_ASCII)))
        assertEquals("image/bmp", ImageContainerGuard.sniffMimeType("BM\u0036\u0000".toByteArray(Charsets.US_ASCII)))
        assertEquals("image/tiff", ImageContainerGuard.sniffMimeType(byteArrayOf(0x49, 0x49, 0x2A, 0x00)))
        assertEquals("image/tiff", ImageContainerGuard.sniffMimeType(byteArrayOf(0x4D, 0x4D, 0x00, 0x2A)))
        assertNull(ImageContainerGuard.sniffMimeType("not an image".toByteArray(Charsets.UTF_8)))
        assertNull(ImageContainerGuard.sniffMimeType(byteArrayOf()))
    }

    @Test
    fun sniffMimeTypeDetectsIsoBmffHeicHeifAvifWithinBoundedFtyp() {
        val heic = ftypBox(major = "heic", compat = listOf("mif1", "heic"))
        assertEquals("image/heic", ImageContainerGuard.sniffMimeType(heic))

        val mif1WithHeicCompat = ftypBox(major = "mif1", compat = listOf("msf1", "heic"))
        assertEquals("image/heic", ImageContainerGuard.sniffMimeType(mif1WithHeicCompat))

        val plainHeif = ftypBox(major = "mif1", compat = listOf("msf1"))
        assertEquals("image/heif", ImageContainerGuard.sniffMimeType(plainHeif))

        val avif = ftypBox(major = "avif", compat = listOf("mif1", "miaf"))
        assertEquals("image/avif", ImageContainerGuard.sniffMimeType(avif))

        val mp4 = ftypBox(major = "isom", compat = listOf("iso2", "mp41"))
        assertNull(ImageContainerGuard.sniffMimeType(mp4))
    }

    @Test
    fun isMultiPageTiffDistinguishesSingleAndMultiPageClassicAndBigTiff() {
        val singleClassicLe = buildClassicTiff(littleEndian = true, nextIfdOffset = 0)
        val multiClassicLe = buildClassicTiff(littleEndian = true, nextIfdOffset = 64)
        val singleClassicBe = buildClassicTiff(littleEndian = false, nextIfdOffset = 0)
        val multiClassicBe = buildClassicTiff(littleEndian = false, nextIfdOffset = 128)

        assertFalse(ImageContainerGuard.isMultiPageTiff(ByteArrayInputStream(singleClassicLe)))
        assertTrue(ImageContainerGuard.isMultiPageTiff(ByteArrayInputStream(multiClassicLe)))
        assertFalse(ImageContainerGuard.isMultiPageTiff(ByteArrayInputStream(singleClassicBe)))
        assertTrue(ImageContainerGuard.isMultiPageTiff(ByteArrayInputStream(multiClassicBe)))

        val singleBigLe = buildBigTiff(littleEndian = true, nextIfdOffset = 0L)
        val multiBigLe = buildBigTiff(littleEndian = true, nextIfdOffset = 256L)
        val singleBigBe = buildBigTiff(littleEndian = false, nextIfdOffset = 0L)
        val multiBigBe = buildBigTiff(littleEndian = false, nextIfdOffset = 256L)
        assertFalse(ImageContainerGuard.isMultiPageTiff(ByteArrayInputStream(singleBigLe)))
        assertTrue(ImageContainerGuard.isMultiPageTiff(ByteArrayInputStream(multiBigLe)))
        assertFalse(ImageContainerGuard.isMultiPageTiff(ByteArrayInputStream(singleBigBe)))
        assertTrue(ImageContainerGuard.isMultiPageTiff(ByteArrayInputStream(multiBigBe)))

        // Truncated or non-TIFF streams never throw and return false.
        assertFalse(ImageContainerGuard.isMultiPageTiff(ByteArrayInputStream(byteArrayOf(0x49, 0x49, 0x2A, 0x00))))
        assertFalse(ImageContainerGuard.isMultiPageTiff(ByteArrayInputStream("PNG".toByteArray())))
    }

    @Test
    fun computeTileSlicesTriggersOnlyForTallScreenshotsWithOverlapAndCap() {
        // Normal portrait/square/landscape images are not tiled.
        assertTrue(ImageContainerGuard.computeTileSlices(1080, 2400).isEmpty())
        assertTrue(ImageContainerGuard.computeTileSlices(1920, 1080).isEmpty())
        // Narrow strip below 700 px width is not tiled.
        assertTrue(ImageContainerGuard.computeTileSlices(500, 4000).isEmpty())

        // Standard 1080 x 5000 scrolling phone screenshot -> 3 overlapping slices.
        val slices = ImageContainerGuard.computeTileSlices(1080, 5000, maxSide = 2000)
        assertEquals(3, slices.size)
        assertEquals(0, slices.first().top)
        assertEquals(2000, slices[0].bottom)
        assertEquals(1900, slices[1].top)
        assertEquals(3900, slices[1].bottom)
        assertEquals(3800, slices[2].top)
        assertEquals(5000, slices.last().bottom)

        // Extremely tall screenshot is capped at TILE_MAX_COUNT (6) while covering 0..height.
        val capped = ImageContainerGuard.computeTileSlices(1080, 20000, maxSide = 2000)
        assertEquals(ImageContainerGuard.TILE_MAX_COUNT, capped.size)
        assertEquals(0, capped.first().top)
        assertEquals(20000, capped.last().bottom)
        for (i in 1 until capped.size) {
            assertTrue("Adjacent tiles must overlap at seam $i", capped[i].top < capped[i - 1].bottom)
        }
    }

    @Test
    fun computeAdaptiveScaleFactorAndNamesFollowBudgetAndMimeRules() {
        assertEquals(1f, ImageContainerGuard.computeAdaptiveScaleFactor(2_000_000, ImageShrinker.MAX_ENCODED_BYTES), 0.0001f)
        val moderate = ImageContainerGuard.computeAdaptiveScaleFactor(5_000_000, ImageShrinker.MAX_ENCODED_BYTES)
        assertTrue("Moderate overflow should shrink smoothly ($moderate)", moderate in 0.65f..0.85f)
        val extreme = ImageContainerGuard.computeAdaptiveScaleFactor(50_000_000, ImageShrinker.MAX_ENCODED_BYTES)
        assertEquals(0.45f, extreme, 0.0001f)

        assertEquals("IMG_1.jpg", ImageContainerGuard.nameForMime("IMG_1.heic", "image/jpeg"))
        assertEquals("IMG_1.jpeg", ImageContainerGuard.nameForMime("IMG_1.jpeg", "image/jpeg"))
        assertEquals("photo.png", ImageContainerGuard.nameForMime("photo.jpg", "image/png"))
        assertEquals("clip.webp", ImageContainerGuard.nameForMime("clip", "image/webp"))

        assertEquals("scroll.jpg", ImageContainerGuard.nameForTile("scroll.png", "image/jpeg", 0, 1))
        assertEquals("scroll_part1.jpg", ImageContainerGuard.nameForTile("scroll.png", "image/jpeg", 0, 3))
        assertEquals("scroll_part3.jpg", ImageContainerGuard.nameForTile("scroll.png", "image/jpeg", 2, 3))
    }

    @Test
    fun pixelBudgetAndPerTileBudgetStayWithinSafeBounds() {
        assertEquals(2000, ImageShrinker.MAX_SIDE)
        assertTrue(ImageShrinker.MAX_ENCODED_BYTES < 3_500_000)

        assertFalse(ImageContainerGuard.exceedsPixelBudget(8192, 6144)) // ~50 MP photo
        assertFalse(ImageContainerGuard.exceedsPixelBudget(10000, 10000)) // exact 100 MP boundary
        assertTrue(ImageContainerGuard.exceedsPixelBudget(10001, 10000))
        assertTrue(ImageContainerGuard.exceedsPixelBudget(60000, 60000))

        assertEquals(ImageShrinker.MAX_ENCODED_BYTES, ImageContainerGuard.tileByteBudget(1))
        assertEquals(ImageShrinker.MAX_ENCODED_BYTES, ImageContainerGuard.tileByteBudget(2))
        assertEquals(2_500_000, ImageContainerGuard.tileByteBudget(3))
        assertEquals(1_250_000, ImageContainerGuard.tileByteBudget(6))
        assertTrue(ImageContainerGuard.tileByteBudget(6) * 6 <= ImageContainerGuard.MAX_TILED_TOTAL_BYTES)
    }

    private fun ftypBox(major: String, compat: List<String>): ByteArray {
        val totalSize = 16 + compat.size * 4
        val out = ByteArrayOutputStream(totalSize)
        out.write(byteArrayOf(
            ((totalSize ushr 24) and 0xFF).toByte(),
            ((totalSize ushr 16) and 0xFF).toByte(),
            ((totalSize ushr 8) and 0xFF).toByte(),
            (totalSize and 0xFF).toByte(),
        ))
        out.write("ftyp".toByteArray(Charsets.US_ASCII))
        out.write(major.toByteArray(Charsets.US_ASCII))
        out.write(byteArrayOf(0, 0, 0, 0))
        compat.forEach { out.write(it.toByteArray(Charsets.US_ASCII)) }
        return out.toByteArray()
    }

    private fun buildClassicTiff(littleEndian: Boolean, nextIfdOffset: Int): ByteArray {
        val out = ByteArrayOutputStream()
        if (littleEndian) {
            out.write(byteArrayOf(0x49, 0x49, 0x2A, 0x00))
            writeU32(out, 8, true) // IFD0 immediately at offset 8
            writeU16(out, 1, true) // 1 IFD entry
            out.write(ByteArray(12)) // 12-byte dummy entry
            writeU32(out, nextIfdOffset, true)
        } else {
            out.write(byteArrayOf(0x4D, 0x4D, 0x00, 0x2A))
            writeU32(out, 8, false)
            writeU16(out, 1, false)
            out.write(ByteArray(12))
            writeU32(out, nextIfdOffset, false)
        }
        return out.toByteArray()
    }

    private fun buildBigTiff(littleEndian: Boolean, nextIfdOffset: Long): ByteArray {
        val out = ByteArrayOutputStream()
        if (littleEndian) {
            out.write(byteArrayOf(0x49, 0x49, 0x2B, 0x00))
        } else {
            out.write(byteArrayOf(0x4D, 0x4D, 0x00, 0x2B))
        }
        writeU16(out, 8, littleEndian) // offset size = 8
        writeU16(out, 0, littleEndian) // reserved = 0
        writeU64(out, 16L, littleEndian) // IFD0 at offset 16
        writeU64(out, 1L, littleEndian) // 1 entry
        out.write(ByteArray(20)) // 20-byte BigTIFF entry
        writeU64(out, nextIfdOffset, littleEndian)
        return out.toByteArray()
    }

    private fun writeU16(out: ByteArrayOutputStream, value: Int, le: Boolean) {
        if (le) {
            out.write(value and 0xFF)
            out.write((value ushr 8) and 0xFF)
        } else {
            out.write((value ushr 8) and 0xFF)
            out.write(value and 0xFF)
        }
    }

    private fun writeU32(out: ByteArrayOutputStream, value: Int, le: Boolean) {
        if (le) {
            for (i in 0 until 4) out.write((value ushr (i * 8)) and 0xFF)
        } else {
            for (i in 3 downTo 0) out.write((value ushr (i * 8)) and 0xFF)
        }
    }

    private fun writeU64(out: ByteArrayOutputStream, value: Long, le: Boolean) {
        if (le) {
            for (i in 0 until 8) out.write(((value ushr (i * 8)) and 0xFF).toInt())
        } else {
            for (i in 7 downTo 0) out.write(((value ushr (i * 8)) and 0xFF).toInt())
        }
    }
}
