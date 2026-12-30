package com.wanderwildwood.kotozute.feature.desktopsync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** What the computer's microphone sends, read before anything is made of it. */
class RecordedVoiceTest {

    private fun wav(rate: Int = 24000, channels: Int = 1, bits: Int = 16, data: Int = 48000, said: Int = data): ByteArray =
        ByteBuffer.allocate(44 + data).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray()); putInt(36 + data); put("WAVEfmt ".toByteArray())
            putInt(16); putShort(1); putShort(channels.toShort()); putInt(rate)
            putInt(rate * channels * bits / 8); putShort((channels * bits / 8).toShort()); putShort(bits.toShort())
            put("data".toByteArray()); putInt(said)
        }.array()

    @Test
    fun `a recording's rate and length are read`() {
        val sound = readWav(wav())!!
        assertEquals(24000, sound.rate)
        assertEquals(44, sound.offset)
        assertEquals(1000L, sound.millis)
    }

    @Test
    fun `a length past the end of the file is cut to it`() = assertEquals(48000, readWav(wav(said = 1 shl 24))!!.length)

    @Test
    fun `anything else is refused`() {
        assertNull(readWav(wav(channels = 2)))
        assertNull(readWav(wav(bits = 8)))
        assertNull(readWav(wav(data = 0)))
        assertNull(readWav(ByteArray(10)))
        assertNull(readWav(ByteArray(100)))
        assertNull(readWav(wav(said = -1).copyOf(50)))
    }

    @Test
    fun `the frame header says one channel, the rate and the length`() {
        val h = adtsHeader(24000, 200)!!.map { it.toInt() and 0xFF }
        assertEquals(0xFF, h[0]); assertEquals(0xF1, h[1])
        assertEquals(1, h[2] shr 6) // AAC-LC
        assertEquals(6, (h[2] shr 2) and 0xF) // 24 kHz
        assertEquals(1, ((h[2] and 1) shl 2) or (h[3] shr 6)) // one channel
        assertEquals(207, ((h[3] and 3) shl 11) or (h[4] shl 3) or (h[5] shr 5))
        assertNull(adtsHeader(12345, 200))
    }
}
