package com.wanderwildwood.kotozute.common

import com.wanderwildwood.kotozute.util.QuietChats
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class QuietChatsTest {

    private val ada = QuietChats.signalKey("direct:ada")
    private val tomas = QuietChats.textKey(7)

    @Test
    fun `switched off, only a mute keeps a chat quiet`() {
        assertFalse(QuietChats.isQuiet(false, emptySet(), ada, muted = false))
        assertTrue(QuietChats.isQuiet(false, setOf(ada), ada, muted = true))
    }

    @Test
    fun `switched on, a chat nobody chose is quiet, a new one included`() {
        assertTrue(QuietChats.isQuiet(true, setOf(ada), tomas, muted = false))
        assertFalse(QuietChats.isQuiet(true, setOf(ada), ada, muted = false))
    }

    @Test
    fun `a mute still holds on a chosen chat`() {
        assertTrue(QuietChats.isQuiet(true, setOf(ada), ada, muted = true))
    }

    @Test
    fun `a text chat and a Signal chat never share a name`() {
        assertEquals("text:7", tomas)
        assertNotEquals(QuietChats.textKey(7), QuietChats.signalKey("7"))
    }
}
