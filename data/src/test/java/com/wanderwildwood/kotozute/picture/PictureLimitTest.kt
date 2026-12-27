/*
 * Copyright 2026 Signal Messenger, LLC
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package com.wanderwildwood.kotozute.picture

import com.bumptech.glide.load.Options
import com.bumptech.glide.load.engine.GlideException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.io.RandomAccessFile

/** Signal's `ImageSizeLimitTest` and `OversizedImageDecoderTest`, without Robolectric. */
class PictureLimitTest {

    @Test
    fun `exactly MAX_PIXELS is too large and just under is not`() {
        assertTrue(PictureLimit.tooLarge(jpeg(15_000, 14_000)))
        assertFalse(PictureLimit.tooLarge(jpeg(15_000, 13_999)))
    }

    @Test
    fun `the largest phone cameras still open`() {
        assertFalse(PictureLimit.tooLarge(jpeg(16_320, 12_240)))
    }

    @Test
    fun `a format that needs the whole picture in memory has the smaller limit`() {
        assertFalse(PictureLimit.tooLarge(gif(8_000, 8_000)))
        assertTrue(PictureLimit.tooLarge(gif(9_000, 9_000)))
        assertFalse(PictureLimit.tooLarge(jpeg(9_000, 9_000)))
    }

    @Test
    fun `a type the header check does not know is judged by its bounds`() {
        val data = ByteArray(64) { it.toByte() }
        assertTrue(PictureLimit.tooLarge(ByteArrayInputStream(data)) { 20_000 to 20_000 })
        assertFalse(PictureLimit.tooLarge(ByteArrayInputStream(data)) { 4_000 to 3_000 })
    }

    @Test
    fun `bounds are read from the start of the picture`() {
        val data = ByteArray(64) { it.toByte() }
        var seen = byteArrayOf()
        PictureLimit.tooLarge(ByteArrayInputStream(data)) { seen = it.readBytes(); -1 to -1 }
        assertEquals(data.toList(), seen.toList())
    }

    @Test
    fun `one that cannot be checked within the read limit is too large`() {
        val data = ByteArray(64 * 1024)
        val readAll: (InputStream) -> Pair<Int, Int> = { it.readBytes(); -1 to -1 }
        assertFalse(PictureLimit.tooLarge(ByteArrayInputStream(data), readBounds = readAll))
        assertTrue(PictureLimit.tooLarge(ByteArrayInputStream(data), 32 * 1024, readAll))
    }

    @Test
    fun `a cut-off picture is not called too large`() {
        assertFalse(PictureLimit.tooLarge(ByteArrayInputStream(cutOff())) { -1 to -1 })
    }

    @Test
    fun `a descriptor is left where it was`() {
        val file = File.createTempFile("picture-limit", ".jpg")
        try {
            file.writeBytes(cutOff())
            RandomAccessFile(file, "r").use {
                it.seek(3)
                assertFalse(PictureLimit.tooLarge(it.fd) { -1 to -1 })
                assertTrue("closed", it.fd.valid())
                assertEquals(3L, FileInputStream(it.fd).channel.position())
            }
        } finally {
            file.delete()
        }
    }

    @Test
    fun `the decoder takes only a picture that is too large, and fails it by name`() {
        val decoder = OversizedPictureDecoder<InputStream, Any>({ PictureLimit.tooLarge(it) })
        assertFalse(decoder.blocks(ByteArrayInputStream(jpeg(640, 640)), own = false))
        assertTrue(decoder.blocks(ByteArrayInputStream(jpeg(35_500, 35_500)), own = false))
        val failed = assertThrows(GlideException::class.java) {
            decoder.decode(ByteArrayInputStream(jpeg(35_500, 35_500)), 1, 1, Options())
        }
        assertTrue(failed.rootCauses.any { it is PictureTooLargeException })
    }

    @Test
    fun `a picture picked on this phone to send is let through`() {
        val decoder = OversizedPictureDecoder<InputStream, Any>({ PictureLimit.tooLarge(it) })
        assertFalse(decoder.blocks(ByteArrayInputStream(jpeg(35_500, 35_500)), own = true))
    }

    @Test
    fun `a size check that breaks blocks the picture`() {
        val decoder = OversizedPictureDecoder<InputStream, Any>({ throw java.io.IOException("gone") })
        assertTrue(decoder.blocks(ByteArrayInputStream(ByteArray(4)), own = false))
    }

    /** A JPEG whose first segment claims more than the file holds. */
    private fun cutOff(): ByteArray = bytes(0xFF, 0xD8, 0xFF, 0xE0, 0x00, 0x40, 1, 2, 3, 4)

    private fun gif(width: Int, height: Int): ByteArray =
        "GIF89a".toByteArray() + bytes(width, width shr 8, height, height shr 8, 0, 0, 0)

    /** The header of a baseline 4:2:0 JPEG, up to its first scan. */
    private fun jpeg(width: Int, height: Int): ByteArray =
        bytes(0xFF, 0xD8) +
            bytes(0xFF, 0xC0, 0x00, 17, 8, height shr 8, height, width shr 8, width, 3, 1, 0x22, 0, 2, 0x11, 1, 3, 0x11, 1) +
            bytes(0xFF, 0xDA, 0x00, 12, 3, 1, 0, 2, 0x11, 3, 0x11, 0, 63, 0)

    private fun bytes(vararg values: Int): ByteArray = ByteArray(values.size) { values[it].toByte() }
}
