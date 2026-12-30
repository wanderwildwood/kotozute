package com.wanderwildwood.kotozute.feature.desktopsync

import java.io.File
import java.io.RandomAccessFile

/**
 * Whether the browser that asked can draw the phone's own emoji font.
 *
 * MuditaOS ships a line-art font of plain outlines, which every browser draws. Another system
 * on the same phone may ship Google's color font, whose pictures are in a version 1 `COLR`
 * table. Safari, and every browser on an iPhone, does not read that version: it takes the font,
 * finds a glyph for each emoji and draws nothing, so emoji were blank gaps. Such a browser is
 * told there is no font and uses its own emoji.
 */
internal fun canDrawEmojiFont(userAgent: String?, colrVersion: Int?): Boolean =
    colrVersion == null || colrVersion < 1 || !isAppleEngine(userAgent)

/** WebKit as Apple ships it. Chrome and Edge also say "Safari", beside their own "Chrome". */
internal fun isAppleEngine(userAgent: String?): Boolean {
    val agent = userAgent.orEmpty()
    return agent.contains("AppleWebKit/") && !agent.contains("Chrome/") && !agent.contains("Chromium/")
}

/** The version of a font's `COLR` table, or null when it has none or cannot be read. */
internal fun colrVersion(font: File): Int? = runCatching {
    RandomAccessFile(font, "r").use { f ->
        f.seek(4)
        val tables = f.readUnsignedShort()
        for (i in 0 until tables) {
            f.seek(12L + 16L * i)
            val tag = ByteArray(4).also(f::readFully)
            if (String(tag, Charsets.US_ASCII) != "COLR") continue
            f.readInt() // checksum
            f.seek(f.readInt().toLong() and 0xFFFFFFFFL)
            return@use f.readUnsignedShort()
        }
        null
    }
}.getOrNull()
