/*
 * Copyright 2026 Signal Messenger, LLC
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package com.wanderwildwood.kotozute.picture

import android.graphics.BitmapFactory
import timber.log.Timber
import java.io.BufferedInputStream
import java.io.ByteArrayInputStream
import java.io.FileDescriptor
import java.io.FileInputStream
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream

/**
 * How large a picture this app will open, decided from the picture's header.
 *
 * Signal Android's `ImageSizeLimit` (commit 2649478c08), with its two limits unchanged. Some
 * formats need memory for the whole picture even when it is asked for small, so sampling down is
 * not enough by itself: this has to run before decoding starts.
 *
 * Ours are the two edges below, which scale a picture that passes down to what a screen needs.
 */
object PictureLimit {

    const val MAX_PIXELS = 210_000_000L
    const val MAX_DECODE_BYTES = 256L * 1024 * 1024

    /** The full-screen viewer: 64 MB at the most. Android stops an app that draws 100 MB. */
    const val VIEWER_EDGE = 4096

    /** A picture in a conversation, drawn at 280dp. */
    const val BUBBLE_EDGE = 2048

    private const val MAX_HEADER_BYTES = 1024 * 1024

    /**
     * Whether the picture in [input] is too large to open. [input] is read but not closed. A
     * picture whose size cannot be read is not too large.
     *
     * @param maxBytesRead for a caller that can only rewind so far. A picture that cannot be
     *   checked within that counts as too large.
     */
    @Throws(IOException::class)
    fun tooLarge(
        input: InputStream,
        maxBytesRead: Long = Long.MAX_VALUE,
        readBounds: (InputStream) -> Pair<Int, Int> = ::boundsOf
    ): Boolean {
        val limited = LimitedInputStream(input, maxBytesRead)
        val stream = BufferedInputStream(limited)
        stream.mark(MAX_HEADER_BYTES)

        val estimate = ImageDecodeCost.estimate(stream)
        if (limited.limitReached) return true

        if (estimate is ImageDecodeCost.Result.Known) {
            return tooLarge(estimate.width, estimate.height, estimate.workingBytes)
        }

        try {
            stream.reset()
        } catch (e: IOException) {
            Timber.w("picture header was too long to check")
            return true
        }
        val (width, height) = readBounds(stream)
        if (limited.limitReached) return true
        val perPixel = (estimate as? ImageDecodeCost.Result.Malformed)?.worstCaseBytesPerPixel ?: 0
        return tooLarge(width, height, width.toLong() * height * perPixel)
    }

    fun tooLarge(bytes: ByteArray): Boolean = tooLarge(ByteArrayInputStream(bytes))

    /** Leaves the descriptor open, and where it was. */
    @Throws(IOException::class)
    fun tooLarge(
        descriptor: FileDescriptor,
        readBounds: (InputStream) -> Pair<Int, Int> = ::boundsOf
    ): Boolean {
        val stream = FileInputStream(descriptor)
        val start = try {
            stream.channel.position()
        } catch (e: IOException) {
            null
        }
        try {
            return tooLarge(stream, readBounds = readBounds)
        } finally {
            if (start != null) stream.channel.position(start)
        }
    }

    private fun tooLarge(width: Int, height: Int, workingBytes: Long): Boolean {
        if (width <= 0 || height <= 0) return false
        val tooLarge = width.toLong() * height >= MAX_PIXELS || workingBytes > MAX_DECODE_BYTES
        if (tooLarge) Timber.w("picture too large to open: ${width}x$height, $workingBytes bytes")
        return tooLarge
    }

    private fun boundsOf(input: InputStream): Pair<Int, Int> {
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeStream(input, null, options)
        return options.outWidth to options.outHeight
    }

    private class LimitedInputStream(source: InputStream, private val maxBytes: Long) : FilterInputStream(source) {
        private var count = 0L

        var limitReached = false
            private set

        override fun read(): Int {
            if (count >= maxBytes) {
                limitReached = true
                return -1
            }
            val value = super.read()
            if (value != -1) count++
            return value
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            if (count >= maxBytes) {
                limitReached = true
                return -1
            }
            val read = super.read(b, off, minOf(len.toLong(), maxBytes - count).toInt())
            if (read > 0) count += read
            return read
        }

        override fun skip(n: Long): Long {
            if (count >= maxBytes) {
                limitReached = true
                return 0
            }
            val skipped = super.skip(minOf(n, maxBytes - count))
            count += skipped
            return skipped
        }

        override fun markSupported(): Boolean = false
    }
}
