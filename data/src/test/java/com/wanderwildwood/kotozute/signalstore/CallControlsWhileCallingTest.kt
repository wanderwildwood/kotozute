package com.wanderwildwood.kotozute.signalstore

import com.wanderwildwood.kotozute.repository.AudioOutput
import com.wanderwildwood.kotozute.repository.CallAudioControls
import com.wanderwildwood.kotozute.repository.SignalCallState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Mute and Speaker from the moment a call is placed, as Signal shows them
 * (`WebRtcControls.isAtLeastOutgoing`), and never on the ringing screen.
 */
class CallControlsWhileCallingTest {

    private val peer = "11111111-2222-4333-8444-555555555555"
    private val both = listOf(AudioOutput.EARPIECE, AudioOutput.SPEAKER)

    @Test
    fun `placing a call is calling until it connects`() {
        assertEquals(
            SignalCallEngine.CallPhase.CALLING,
            SignalCallEngine.CallPhase.of(outgoing = true, accepted = true, connected = false, ended = false)
        )
        assertEquals(
            SignalCallEngine.CallPhase.CONNECTED,
            SignalCallEngine.CallPhase.of(outgoing = true, accepted = true, connected = true, ended = false)
        )
    }

    @Test
    fun `an incoming call has nothing to draw until it is accepted`() {
        assertEquals(
            SignalCallEngine.CallPhase.NONE,
            SignalCallEngine.CallPhase.of(outgoing = false, accepted = false, connected = false, ended = false)
        )
        assertEquals(
            SignalCallEngine.CallPhase.CONNECTING,
            SignalCallEngine.CallPhase.of(outgoing = false, accepted = true, connected = false, ended = false)
        )
    }

    @Test
    fun `an ended call draws nothing more`() {
        assertEquals(
            SignalCallEngine.CallPhase.NONE,
            SignalCallEngine.CallPhase.of(outgoing = true, accepted = true, connected = true, ended = true)
        )
    }

    @Test
    fun `calling and connecting carry the controls, ringing does not`() {
        val calling = CallAudioControls.of(SignalCallState.Calling(peer, ringing = true, muted = true, output = AudioOutput.SPEAKER, outputs = both))
        assertEquals(CallAudioControls(true, AudioOutput.SPEAKER, both), calling)
        val connecting = CallAudioControls.of(SignalCallState.Connecting(peer, muted = false, output = AudioOutput.EARPIECE, outputs = both))
        assertEquals(CallAudioControls(false, AudioOutput.EARPIECE, both), connecting)
        assertNull(CallAudioControls.of(SignalCallState.Ringing(peer, video = false)))
        assertNull(CallAudioControls.of(SignalCallState.Idle))
    }

    @Test
    fun `the output button goes round what there is`() {
        assertEquals(AudioOutput.SPEAKER, CallAudioControls(false, AudioOutput.EARPIECE, both).nextOutput())
        assertEquals(AudioOutput.EARPIECE, CallAudioControls(false, AudioOutput.SPEAKER, both).nextOutput())
        assertNull(CallAudioControls(false, AudioOutput.EARPIECE, listOf(AudioOutput.EARPIECE)).nextOutput())
    }
}
