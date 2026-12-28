package com.wanderwildwood.kotozute.feature.signal

import com.wanderwildwood.kotozute.repository.AudioOutput
import com.wanderwildwood.kotozute.repository.SignalCallState
import com.wanderwildwood.kotozute.repository.darkAtTheEar
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceSpeedTest {

    @Test
    fun `the button goes round all four and comes back`() {
        val seen = generateSequence(1f) { VoiceSpeed.after(it) }.take(5).toList()
        assertEquals(listOf(1f, 1.5f, 2f, 0.5f, 1f), seen)
    }

    @Test
    fun `a speed that is not one of them plays as it was spoken`() {
        assertEquals(1f, VoiceSpeed.orNormal(7f))
        assertEquals(1.5f, VoiceSpeed.orNormal(15 / 10f))
    }
}

class DarkAtTheEarTest {

    @Test
    fun `on the earpiece, from the moment it is placed`() {
        assertTrue(SignalCallState.Calling("ada", ringing = false).darkAtTheEar())
        assertTrue(SignalCallState.Connecting("ada").darkAtTheEar())
    }

    @Test
    fun `never on the speaker, while ringing here, or with no call`() {
        assertFalse(SignalCallState.Connecting("ada", output = AudioOutput.SPEAKER).darkAtTheEar())
        assertFalse(SignalCallState.Ringing("ada", video = false).darkAtTheEar())
        assertFalse(SignalCallState.Idle.darkAtTheEar())
    }
}
