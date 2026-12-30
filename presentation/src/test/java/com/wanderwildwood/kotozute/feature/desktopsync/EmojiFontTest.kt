package com.wanderwildwood.kotozute.feature.desktopsync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File

/** Safari drew nothing for emoji when the phone's font was a color one. */
class EmojiFontTest {

    private val safari = "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/18.1 Safari/605.1.15"
    private val chromeOnIphone = "Mozilla/5.0 (iPhone; CPU iPhone OS 18_1 like Mac OS X) AppleWebKit/605.1.15 (KHTML, like Gecko) CriOS/131.0 Mobile/15E148 Safari/604.1"
    private val chrome = "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
    private val firefox = "Mozilla/5.0 (Macintosh; Intel Mac OS X 10.15; rv:133.0) Gecko/20100101 Firefox/133.0"

    /** A font of the named tables, each holding one 16-bit number. */
    private fun font(vararg tables: Pair<String, Int>): File {
        val out = ByteArrayOutputStream()
        val d = DataOutputStream(out)
        d.writeInt(0x00010000); d.writeShort(tables.size); repeat(3) { d.writeShort(0) }
        tables.forEachIndexed { i, (tag, _) ->
            d.writeBytes(tag); d.writeInt(0); d.writeInt(12 + 16 * tables.size + 2 * i); d.writeInt(2)
        }
        tables.forEach { (_, value) -> d.writeShort(value) }
        return File.createTempFile("font", ".ttf").apply { deleteOnExit(); writeBytes(out.toByteArray()) }
    }

    @Test
    fun `the color table's version is read, and its absence`() {
        assertEquals(1, colrVersion(font("CPAL" to 0, "COLR" to 1)))
        assertEquals(0, colrVersion(font("COLR" to 0)))
        assertNull(colrVersion(font("glyf" to 7)))
        assertNull(colrVersion(File("no/such/font.ttf")))
    }

    @Test
    fun `only Apple's browsers are refused, and only the color font`() {
        assertFalse(canDrawEmojiFont(safari, 1))
        assertFalse(canDrawEmojiFont(chromeOnIphone, 1))
        assertTrue(canDrawEmojiFont(chrome, 1))
        assertTrue(canDrawEmojiFont(firefox, 1))
        assertTrue(canDrawEmojiFont(null, 1))
        assertTrue(canDrawEmojiFont(safari, null))
        assertTrue(canDrawEmojiFont(safari, 0))
    }
}
